package com.btcusd.alerts.data

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.util.concurrent.TimeUnit
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlin.math.abs

/**
 * Read-only Bybit V5 Private API client for inspecting open positions & active TP/SL orders.
 * Uses HMAC-SHA256 signing and supports Mainnet, Testnet, Inverse (BTCUSD), and Linear (BTCUSDT).
 */
object BybitPrivateApi {
    private const val MAINNET = "https://api.bybit.com"
    private const val TESTNET = "https://api-testnet.bybit.com"
    private const val RECV_WINDOW = "10000"

    private val client = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(12, TimeUnit.SECONDS)
        .build()

    @Volatile
    private var serverOffsetMs: Long = 0L

    data class PositionTpsl(
        val category: String,
        val symbol: String,
        val side: String,
        val size: Double,
        val avgPrice: Double,
        val takeProfit: Double,
        val stopLoss: Double,
        val positionIdx: Int
    )

    data class OrderTpsl(
        val category: String,
        val symbol: String,
        val orderId: String,
        val stopOrderType: String,
        val triggerPrice: Double,
        val price: Double,
        val reduceOnly: Boolean
    )

    data class TradeSnapshot(
        val positions: List<PositionTpsl>,
        val orders: List<OrderTpsl>
    )

    data class DesiredTradeAlert(
        val syncId: String,
        val marketId: String,
        val alertType: String,
        val targetPrice: Double,
        val summary: String
    )

    fun sign(
        timestampMs: Long,
        apiKey: String,
        apiSecret: String,
        recvWindow: String = RECV_WINDOW,
        queryString: String = ""
    ): String {
        val payload = "$timestampMs$apiKey$recvWindow$queryString"
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(apiSecret.toByteArray(Charsets.UTF_8), "HmacSHA256"))
        val bytes = mac.doFinal(payload.toByteArray(Charsets.UTF_8))
        return bytes.joinToString("") { "%02x".format(it) }
    }

    private fun syncTimeOffset(baseUrl: String) {
        runCatching {
            val req = Request.Builder().url("$baseUrl/v5/market/time").build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return
                val root = JSONObject(resp.body?.string() ?: return)
                val sec = root.optJSONObject("result")?.optString("timeSecond")?.toLongOrNull() ?: return
                serverOffsetMs = (sec * 1000L) - System.currentTimeMillis()
            }
        }
    }

    private fun signedGet(
        baseUrl: String,
        path: String,
        queryString: String,
        apiKey: String,
        apiSecret: String
    ): JSONObject {
        repeat(2) { attempt ->
            val ts = System.currentTimeMillis() + serverOffsetMs
            val sig = sign(ts, apiKey, apiSecret, RECV_WINDOW, queryString)
            val fullUrl = if (queryString.isNotEmpty()) "$baseUrl$path?$queryString" else "$baseUrl$path"
            val req = Request.Builder()
                .url(fullUrl)
                .header("X-BAPI-API-KEY", apiKey)
                .header("X-BAPI-TIMESTAMP", ts.toString())
                .header("X-BAPI-SIGN", sig)
                .header("X-BAPI-RECV-WINDOW", RECV_WINDOW)
                .build()
            client.newCall(req).execute().use { resp ->
                val raw = resp.body?.string() ?: error("Empty response (${resp.code})")
                if (!resp.isSuccessful) error("HTTP ${resp.code}: ${raw.take(120)}")
                val json = JSONObject(raw)
                val retCode = json.optInt("retCode", -1)
                if (retCode == 10002 && attempt == 0) {
                    syncTimeOffset(baseUrl)
                    return@repeat
                }
                if (retCode != 0) {
                    val msg = json.optString("retMsg", "Bybit error $retCode")
                    error("Bybit $retCode: $msg")
                }
                return json
            }
        }
        error("Bybit request failed")
    }

    internal fun parsePositions(json: JSONObject, category: String): List<PositionTpsl> {
        val list = json.optJSONObject("result")?.optJSONArray("list") ?: return emptyList()
        val out = mutableListOf<PositionTpsl>()
        for (i in 0 until list.length()) {
            val item = list.optJSONObject(i) ?: continue
            val size = item.optString("size", "0").toDoubleOrNull() ?: 0.0
            if (size <= 0.0) continue
            out += PositionTpsl(
                category = category,
                symbol = item.optString("symbol", ""),
                side = item.optString("side", ""),
                size = size,
                avgPrice = item.optString("avgPrice", "0").toDoubleOrNull() ?: 0.0,
                takeProfit = item.optString("takeProfit", "0").toDoubleOrNull() ?: 0.0,
                stopLoss = item.optString("stopLoss", "0").toDoubleOrNull() ?: 0.0,
                positionIdx = item.optInt("positionIdx", 0)
            )
        }
        return out
    }

    internal fun parseOrders(json: JSONObject, category: String): List<OrderTpsl> {
        val list = json.optJSONObject("result")?.optJSONArray("list") ?: return emptyList()
        val out = mutableListOf<OrderTpsl>()
        for (i in 0 until list.length()) {
            val item = list.optJSONObject(i) ?: continue
            out += OrderTpsl(
                category = category,
                symbol = item.optString("symbol", ""),
                orderId = item.optString("orderId", ""),
                stopOrderType = item.optString("stopOrderType", ""),
                triggerPrice = item.optString("triggerPrice", "0").toDoubleOrNull() ?: 0.0,
                price = item.optString("price", "0").toDoubleOrNull() ?: 0.0,
                reduceOnly = item.optBoolean("reduceOnly", false)
            )
        }
        return out
    }

    /**
     * Converts open positions and conditional/reduce-only TP/SL orders into desired TP/SL alerts
     * deduplicated by (alertType, targetPrice).
     */
    fun extractDesiredAlerts(snapshot: TradeSnapshot): List<DesiredTradeAlert> {
        val out = mutableListOf<DesiredTradeAlert>()
        val seen = mutableSetOf<Pair<String, Long>>() // (type, rounded price * 100)
        val openPairs = snapshot.positions.map { it.category to it.symbol }.toSet()

        fun addIfUnique(syncId: String, type: String, price: Double, summary: String) {
            if (price <= 0.0) return
            val key = type to kotlin.math.round(price * 100.0).toLong()
            if (seen.add(key)) {
                out += DesiredTradeAlert(
                    syncId = syncId,
                    marketId = "BTCUSD",
                    alertType = type,
                    targetPrice = price,
                    summary = summary
                )
            }
        }

        for (p in snapshot.positions) {
            if (p.takeProfit > 0.0) {
                addIfUnique(
                    syncId = "bybit_pos_tp_${p.category}_${p.symbol}_${p.positionIdx}",
                    type = "TP",
                    price = p.takeProfit,
                    summary = "${p.symbol} ${p.side} TP"
                )
            }
            if (p.stopLoss > 0.0) {
                addIfUnique(
                    syncId = "bybit_pos_sl_${p.category}_${p.symbol}_${p.positionIdx}",
                    type = "SL",
                    price = p.stopLoss,
                    summary = "${p.symbol} ${p.side} SL"
                )
            }
        }

        for (o in snapshot.orders) {
            if ((o.category to o.symbol) !in openPairs) continue
            val st = o.stopOrderType.lowercase()
            when {
                st.contains("takeprofit") && o.triggerPrice > 0.0 -> {
                    addIfUnique("bybit_ord_tp_${o.orderId}", "TP", o.triggerPrice, "${o.symbol} TP Order")
                }
                st.contains("stoploss") && o.triggerPrice > 0.0 -> {
                    addIfUnique("bybit_ord_sl_${o.orderId}", "SL", o.triggerPrice, "${o.symbol} SL Order")
                }
                st == "stop" && o.reduceOnly && o.triggerPrice > 0.0 -> {
                    addIfUnique("bybit_ord_sl_${o.orderId}", "SL", o.triggerPrice, "${o.symbol} Stop Order")
                }
                o.reduceOnly && st.isEmpty() && o.price > 0.0 -> {
                    // Reduce-only limit order on an open position is a partial/full Take Profit limit order
                    addIfUnique("bybit_lim_tp_${o.orderId}", "TP", o.price, "${o.symbol} Limit TP")
                }
            }
        }

        return out
    }

    suspend fun fetchTradeSnapshot(
        apiKey: String,
        apiSecret: String,
        useTestnet: Boolean = false,
        contractMode: String = "INVERSE",
        baseUrlOverride: String? = null
    ): Result<TradeSnapshot> = withContext(Dispatchers.IO) {
        runCatching {
            val cleanKey = apiKey.trim()
            val cleanSecret = apiSecret.trim()
            require(cleanKey.isNotEmpty() && cleanSecret.isNotEmpty()) { "Enter API Key and Secret" }

            val baseUrl = baseUrlOverride ?: if (useTestnet) TESTNET else MAINNET
            val targets = when (contractMode.uppercase()) {
                "LINEAR" -> listOf("linear" to "BTCUSDT")
                "BOTH" -> listOf("inverse" to "BTCUSD", "linear" to "BTCUSDT")
                else -> listOf("inverse" to "BTCUSD")
            }

            val positions = mutableListOf<PositionTpsl>()
            val orders = mutableListOf<OrderTpsl>()

            for ((cat, sym) in targets) {
                val posJson = signedGet(baseUrl, "/v5/position/list", "category=$cat&symbol=$sym", cleanKey, cleanSecret)
                positions += parsePositions(posJson, cat)

                val stopOrdJson = signedGet(
                    baseUrl,
                    "/v5/order/realtime",
                    "category=$cat&orderFilter=StopOrder&symbol=$sym",
                    cleanKey,
                    cleanSecret
                )
                orders += parseOrders(stopOrdJson, cat)

                val limitOrdJson = signedGet(
                    baseUrl,
                    "/v5/order/realtime",
                    "category=$cat&orderFilter=Order&symbol=$sym",
                    cleanKey,
                    cleanSecret
                )
                orders += parseOrders(limitOrdJson, cat)
            }

            // Ensure no nearly-identical duplicates if same order appears twice
            val distinctOrders = orders.distinctBy { it.orderId to it.stopOrderType }
            TradeSnapshot(positions = positions, orders = distinctOrders)
        }
    }
}

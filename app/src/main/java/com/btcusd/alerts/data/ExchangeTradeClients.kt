package com.btcusd.alerts.data

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Base64
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.TimeUnit
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlin.math.round

enum class TradeProvider(
    val id: String,
    val label: String,
    val requiresKey: Boolean,
    val requiresPassphrase: Boolean,
    val supportsTestnet: Boolean,
    val keyHint: String
) {
    BYBIT(
        id = "BYBIT",
        label = "Bybit",
        requiresKey = true,
        requiresPassphrase = false,
        supportsTestnet = true,
        keyHint = "Read-only API key with Contract Orders & Positions read permission."
    ),
    DELTA(
        id = "DELTA",
        label = "Delta India",
        requiresKey = true,
        requiresPassphrase = false,
        supportsTestnet = true,
        keyHint = "Read-only API key on Delta Exchange India (Positions & Orders read permission)."
    ),
    BINANCE(
        id = "BINANCE",
        label = "Binance Futures",
        requiresKey = true,
        requiresPassphrase = false,
        supportsTestnet = true,
        keyHint = "Read-only Binance API key with Enable Reading (USD-M & Coin-M Futures)."
    ),
    OKX(
        id = "OKX",
        label = "OKX",
        requiresKey = true,
        requiresPassphrase = true,
        supportsTestnet = true,
        keyHint = "Read-only OKX V5 API key + Secret + Passphrase (Account & Trade Read)."
    ),
    WEBHOOK(
        id = "WEBHOOK",
        label = "Any / MT5",
        requiresKey = false,
        requiresPassphrase = false,
        supportsTestnet = false,
        keyHint = "Works with ANY exchange, MT4/MT5 Gold broker, or TradingView via ntfy topic or JSON URL."
    );

    companion object {
        fun fromId(id: String?): TradeProvider =
            entries.firstOrNull { it.id.equals(id?.trim(), ignoreCase = true) } ?: BYBIT
    }
}

data class ExchangeSyncSnapshot(
    val provider: TradeProvider,
    val openPositionCount: Int,
    val positionLabels: List<String>,
    val desiredAlerts: List<BybitPrivateApi.DesiredTradeAlert>
)

/**
 * Multi-exchange read-only SL/TP fetcher supporting Bybit, Delta India, Binance Futures, OKX,
 * and a universal Webhook/ntfy bridge for MT4/MT5, TradingView, or any other broker/exchange.
 */
object ExchangeTradeClients {
    private const val DELTA_MAINNET = "https://api.india.delta.exchange"
    private const val DELTA_TESTNET = "https://cdn-ind.testnet.deltaex.org"
    private const val BINANCE_FAPI_MAINNET = "https://fapi.binance.com"
    private const val BINANCE_DAPI_MAINNET = "https://dapi.binance.com"
    private const val BINANCE_FAPI_TESTNET = "https://testnet.binancefuture.com"
    private const val OKX_MAINNET = "https://www.okx.com"

    private val client = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(12, TimeUnit.SECONDS)
        .build()

    @Volatile
    private var binanceOffsetMs: Long = 0L

    fun resolveMarketId(rawSymbol: String): String? {
        val u = rawSymbol.uppercase().replace("/", "").replace("-", "").replace("_", "").trim()
        if (u.isEmpty()) return null
        return when {
            u.startsWith("BTC") || u.startsWith("XBT") -> "BTCUSD"
            u.contains("XAU") || u.contains("PAXG") || u.contains("GOLD") -> "XAUUSD"
            else -> null
        }
    }

    internal fun hmacSha256Bytes(secret: String, payload: String): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(secret.toByteArray(Charsets.UTF_8), "HmacSHA256"))
        return mac.doFinal(payload.toByteArray(Charsets.UTF_8))
    }

    internal fun hmacSha256Hex(secret: String, payload: String): String =
        hmacSha256Bytes(secret, payload).joinToString("") { "%02x".format(it) }

    internal fun hmacSha256Base64(secret: String, payload: String): String =
        Base64.getEncoder().encodeToString(hmacSha256Bytes(secret, payload))

    fun signDelta(
        method: String,
        timestampSec: Long,
        path: String,
        queryWithQuestionMark: String,
        body: String,
        apiSecret: String
    ): String = hmacSha256Hex(apiSecret, "$method$timestampSec$path$queryWithQuestionMark$body")

    fun signBinance(queryString: String, apiSecret: String): String =
        hmacSha256Hex(apiSecret, queryString)

    fun signOkx(
        isoTimestamp: String,
        method: String,
        requestPathWithQuery: String,
        body: String,
        apiSecret: String
    ): String = hmacSha256Base64(apiSecret, "$isoTimestamp${method.uppercase()}$requestPathWithQuery$body")

    internal fun formatOkxIsoTimestamp(epochMs: Long): String {
        val sdf = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US)
        sdf.timeZone = TimeZone.getTimeZone("UTC")
        return sdf.format(Date(epochMs))
    }

    private fun dedupAdd(
        out: MutableList<BybitPrivateApi.DesiredTradeAlert>,
        seen: MutableSet<Triple<String, String, Long>>,
        syncId: String,
        marketId: String,
        alertType: String,
        price: Double,
        summary: String
    ) {
        if (price <= 0.0 || price.isNaN() || price.isInfinite()) return
        val key = Triple(marketId, alertType, round(price * 100.0).toLong())
        if (seen.add(key)) {
            out += BybitPrivateApi.DesiredTradeAlert(
                syncId = syncId,
                marketId = marketId,
                alertType = alertType,
                targetPrice = price,
                summary = summary
            )
        }
    }

    suspend fun fetchSnapshot(
        provider: TradeProvider,
        apiKey: String,
        apiSecret: String,
        passphrase: String = "",
        webhookTarget: String = "",
        useTestnet: Boolean = false,
        contractMode: String = "INVERSE",
        baseUrlOverride: String? = null
    ): Result<ExchangeSyncSnapshot> = withContext(Dispatchers.IO) {
        when (provider) {
            TradeProvider.BYBIT -> {
                BybitPrivateApi.fetchTradeSnapshot(
                    apiKey = apiKey,
                    apiSecret = apiSecret,
                    useTestnet = useTestnet,
                    contractMode = contractMode,
                    baseUrlOverride = baseUrlOverride
                ).map { snap ->
                    ExchangeSyncSnapshot(
                        provider = TradeProvider.BYBIT,
                        openPositionCount = snap.positions.size,
                        positionLabels = snap.positions.map { "${it.symbol} ${it.side}" },
                        desiredAlerts = BybitPrivateApi.extractDesiredAlerts(snap)
                    )
                }
            }
            TradeProvider.DELTA -> fetchDeltaSnapshot(apiKey, apiSecret, useTestnet, baseUrlOverride)
            TradeProvider.BINANCE -> fetchBinanceSnapshot(apiKey, apiSecret, useTestnet, contractMode, baseUrlOverride)
            TradeProvider.OKX -> fetchOkxSnapshot(apiKey, apiSecret, passphrase, useTestnet, baseUrlOverride)
            TradeProvider.WEBHOOK -> fetchWebhookSnapshot(webhookTarget, baseUrlOverride)
        }
    }

    // ---- Delta Exchange India V2 ----

    private fun deltaGet(
        baseUrl: String,
        path: String,
        queryWithQuestionMark: String,
        apiKey: String,
        apiSecret: String
    ): JSONObject {
        val tsSec = System.currentTimeMillis() / 1000L
        val sig = signDelta("GET", tsSec, path, queryWithQuestionMark, "", apiSecret)
        val req = Request.Builder()
            .url("$baseUrl$path$queryWithQuestionMark")
            .header("api-key", apiKey)
            .header("timestamp", tsSec.toString())
            .header("signature", sig)
            .header("Accept", "application/json")
            .build()
        client.newCall(req).execute().use { resp ->
            val raw = resp.body?.string() ?: error("Empty Delta response (${resp.code})")
            if (!resp.isSuccessful) error("Delta HTTP ${resp.code}: ${raw.take(120)}")
            val json = JSONObject(raw)
            if (!json.optBoolean("success", true)) {
                val msg = json.optJSONObject("error")?.optString("code") ?: raw.take(100)
                error("Delta error: $msg")
            }
            return json
        }
    }

    internal fun parseDeltaAlerts(posJson: JSONObject, ordJson: JSONObject): ExchangeSyncSnapshot {
        val positions = posJson.optJSONArray("result") ?: JSONArray()
        val orders = ordJson.optJSONArray("result") ?: JSONArray()
        val desired = mutableListOf<BybitPrivateApi.DesiredTradeAlert>()
        val seen = mutableSetOf<Triple<String, String, Long>>()
        val labels = mutableListOf<String>()
        val openMarkets = mutableSetOf<String>()

        for (i in 0 until positions.length()) {
            val p = positions.optJSONObject(i) ?: continue
            val size = p.optString("size", p.optDouble("size", 0.0).toString()).toDoubleOrNull() ?: 0.0
            if (size == 0.0) continue
            val sym = p.optString("product_symbol", "").ifBlank {
                p.optJSONObject("product")?.optString("symbol", "") ?: ""
            }
            val marketId = resolveMarketId(sym) ?: continue
            openMarkets += marketId
            val sideLabel = if (size > 0.0) "Long" else "Short"
            labels += "$sym $sideLabel"

            val tp = p.optString("bracket_take_profit_price", "").toDoubleOrNull()
                ?: p.optDouble("bracket_take_profit_price", 0.0).let { if (it.isNaN()) 0.0 else it }
            val sl = p.optString("bracket_stop_loss_price", "").toDoubleOrNull()
                ?: p.optDouble("bracket_stop_loss_price", 0.0).let { if (it.isNaN()) 0.0 else it }

            if (tp > 0.0) {
                dedupAdd(desired, seen, "auto_delta_pos_tp_${sym}_$sideLabel", marketId, "TP", tp, "$sym $sideLabel TP")
            }
            if (sl > 0.0) {
                dedupAdd(desired, seen, "auto_delta_pos_sl_${sym}_$sideLabel", marketId, "SL", sl, "$sym $sideLabel SL")
            }
        }

        for (i in 0 until orders.length()) {
            val o = orders.optJSONObject(i) ?: continue
            val sym = o.optString("product_symbol", "")
            val marketId = resolveMarketId(sym) ?: continue
            if (openMarkets.isNotEmpty() && marketId !in openMarkets) continue
            val id = o.optString("id", "").ifBlank { o.optLong("id", 0L).toString() }
            val stopType = o.optString("stop_order_type", "").lowercase()
            val stopPx = o.optString("stop_price", "").toDoubleOrNull() ?: 0.0
            val limitPx = o.optString("limit_price", "").toDoubleOrNull() ?: 0.0
            val reduceOnly = o.optBoolean("reduce_only", false)
            val brTp = o.optString("bracket_take_profit_price", "").toDoubleOrNull() ?: 0.0
            val brSl = o.optString("bracket_stop_loss_price", "").toDoubleOrNull() ?: 0.0

            if (brTp > 0.0) dedupAdd(desired, seen, "auto_delta_ord_brtp_$id", marketId, "TP", brTp, "$sym Bracket TP")
            if (brSl > 0.0) dedupAdd(desired, seen, "auto_delta_ord_brsl_$id", marketId, "SL", brSl, "$sym Bracket SL")

            when {
                stopType.contains("take_profit") && stopPx > 0.0 ->
                    dedupAdd(desired, seen, "auto_delta_ord_tp_$id", marketId, "TP", stopPx, "$sym TP Order")
                (stopType.contains("stop_loss") || stopType.contains("trailing") || (reduceOnly && stopPx > 0.0)) && stopPx > 0.0 ->
                    dedupAdd(desired, seen, "auto_delta_ord_sl_$id", marketId, "SL", stopPx, "$sym SL Order")
                reduceOnly && stopType.isEmpty() && limitPx > 0.0 ->
                    dedupAdd(desired, seen, "auto_delta_lim_tp_$id", marketId, "TP", limitPx, "$sym Limit TP")
            }
        }

        return ExchangeSyncSnapshot(TradeProvider.DELTA, labels.size, labels, desired)
    }

    private fun fetchDeltaSnapshot(
        apiKey: String,
        apiSecret: String,
        useTestnet: Boolean,
        baseUrlOverride: String?
    ): Result<ExchangeSyncSnapshot> = runCatching {
        val k = apiKey.trim()
        val s = apiSecret.trim()
        require(k.isNotEmpty() && s.isNotEmpty()) { "Enter Delta API Key and Secret" }
        val baseUrl = baseUrlOverride ?: if (useTestnet) DELTA_TESTNET else DELTA_MAINNET
        val posJson = deltaGet(baseUrl, "/v2/positions/margined", "", k, s)
        val ordJson = deltaGet(baseUrl, "/v2/orders", "?state=open", k, s)
        parseDeltaAlerts(posJson, ordJson)
    }

    // ---- Binance Futures (USD-M & Coin-M) ----

    private fun syncBinanceTimeOffset(baseUrl: String) {
        runCatching {
            val req = Request.Builder().url("$baseUrl/fapi/v1/time").build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return
                val serverMs = JSONObject(resp.body?.string() ?: return).optLong("serverTime", 0L)
                if (serverMs > 0L) binanceOffsetMs = serverMs - System.currentTimeMillis()
            }
        }
    }

    private fun binanceSignedGetArray(
        baseUrl: String,
        path: String,
        apiKey: String,
        apiSecret: String,
        extraQuery: String = ""
    ): JSONArray {
        repeat(2) { attempt ->
            val ts = System.currentTimeMillis() + binanceOffsetMs
            val q = buildString {
                if (extraQuery.isNotEmpty()) append(extraQuery).append("&")
                append("timestamp=").append(ts).append("&recvWindow=10000")
            }
            val sig = signBinance(q, apiSecret)
            val req = Request.Builder()
                .url("$baseUrl$path?$q&signature=$sig")
                .header("X-MBX-APIKEY", apiKey)
                .build()
            client.newCall(req).execute().use { resp ->
                val raw = resp.body?.string() ?: error("Empty Binance response (${resp.code})")
                if (!resp.isSuccessful) {
                    if (raw.contains("-1021") && attempt == 0) {
                        syncBinanceTimeOffset(baseUrl)
                        return@repeat
                    }
                    error("Binance HTTP ${resp.code}: ${raw.take(120)}")
                }
                val trimmed = raw.trim()
                if (trimmed.startsWith("{")) {
                    val obj = JSONObject(trimmed)
                    val code = obj.optInt("code", 0)
                    if (code == -1021 && attempt == 0) {
                        syncBinanceTimeOffset(baseUrl)
                        return@repeat
                    }
                    error("Binance $code: ${obj.optString("msg", raw.take(100))}")
                }
                return JSONArray(trimmed)
            }
        }
        error("Binance request failed")
    }

    internal fun parseBinanceAlerts(positionsArr: JSONArray, ordersArr: JSONArray): ExchangeSyncSnapshot {
        val desired = mutableListOf<BybitPrivateApi.DesiredTradeAlert>()
        val seen = mutableSetOf<Triple<String, String, Long>>()
        val labels = mutableListOf<String>()
        val openMarkets = mutableSetOf<String>()

        for (i in 0 until positionsArr.length()) {
            val p = positionsArr.optJSONObject(i) ?: continue
            val amt = p.optString("positionAmt", "0").toDoubleOrNull() ?: 0.0
            if (amt == 0.0) continue
            val sym = p.optString("symbol", "")
            val marketId = resolveMarketId(sym) ?: continue
            openMarkets += marketId
            val side = if (amt > 0.0) "Long" else "Short"
            labels += "$sym $side"
        }

        for (i in 0 until ordersArr.length()) {
            val o = ordersArr.optJSONObject(i) ?: continue
            val sym = o.optString("symbol", "")
            val marketId = resolveMarketId(sym) ?: continue
            if (openMarkets.isNotEmpty() && marketId !in openMarkets) continue

            val oid = o.optString("orderId", "").ifBlank { o.optLong("orderId", 0L).toString() }
            val type = o.optString("type", "").uppercase()
            val stopPx = o.optString("stopPrice", "0").toDoubleOrNull() ?: 0.0
            val price = o.optString("price", "0").toDoubleOrNull() ?: 0.0
            val reduceOnly = o.optBoolean("reduceOnly", false) || o.optBoolean("closePosition", false)

            when {
                type.contains("TAKE_PROFIT") && stopPx > 0.0 ->
                    dedupAdd(desired, seen, "auto_binance_tp_$oid", marketId, "TP", stopPx, "$sym TP")
                (type == "STOP" || type == "STOP_MARKET" || type == "TRAILING_STOP_MARKET") && stopPx > 0.0 ->
                    dedupAdd(desired, seen, "auto_binance_sl_$oid", marketId, "SL", stopPx, "$sym SL")
                type == "LIMIT" && reduceOnly && price > 0.0 ->
                    dedupAdd(desired, seen, "auto_binance_lim_tp_$oid", marketId, "TP", price, "$sym Limit TP")
            }
        }
        return ExchangeSyncSnapshot(TradeProvider.BINANCE, labels.size, labels, desired)
    }

    private fun fetchBinanceSnapshot(
        apiKey: String,
        apiSecret: String,
        useTestnet: Boolean,
        contractMode: String,
        baseUrlOverride: String?
    ): Result<ExchangeSyncSnapshot> = runCatching {
        val k = apiKey.trim()
        val s = apiSecret.trim()
        require(k.isNotEmpty() && s.isNotEmpty()) { "Enter Binance API Key and Secret" }
        val fapiBase = baseUrlOverride ?: if (useTestnet) BINANCE_FAPI_TESTNET else BINANCE_FAPI_MAINNET
        val fPos = binanceSignedGetArray(fapiBase, "/fapi/v2/positionRisk", k, s)
        val fOrd = binanceSignedGetArray(fapiBase, "/fapi/v1/openOrders", k, s)

        val fSnap = parseBinanceAlerts(fPos, fOrd)
        if (!useTestnet && baseUrlOverride == null && (contractMode == "INVERSE" || contractMode == "BOTH")) {
            val dSnap = runCatching {
                val dPos = binanceSignedGetArray(BINANCE_DAPI_MAINNET, "/dapi/v1/positionRisk", k, s)
                val dOrd = binanceSignedGetArray(BINANCE_DAPI_MAINNET, "/dapi/v1/openOrders", k, s)
                parseBinanceAlerts(dPos, dOrd)
            }.getOrNull()
            if (dSnap != null && (dSnap.openPositionCount > 0 || dSnap.desiredAlerts.isNotEmpty())) {
                return@runCatching ExchangeSyncSnapshot(
                    provider = TradeProvider.BINANCE,
                    openPositionCount = fSnap.openPositionCount + dSnap.openPositionCount,
                    positionLabels = fSnap.positionLabels + dSnap.positionLabels,
                    desiredAlerts = fSnap.desiredAlerts + dSnap.desiredAlerts
                )
            }
        }
        fSnap
    }

    // ---- OKX V5 ----

    private fun okxGet(
        baseUrl: String,
        path: String,
        queryWithQuestionMark: String,
        apiKey: String,
        apiSecret: String,
        passphrase: String,
        useTestnet: Boolean
    ): JSONObject {
        val reqPath = "$path$queryWithQuestionMark"
        val isoTs = formatOkxIsoTimestamp(System.currentTimeMillis())
        val sig = signOkx(isoTs, "GET", reqPath, "", apiSecret)
        val builder = Request.Builder()
            .url("$baseUrl$reqPath")
            .header("OK-ACCESS-KEY", apiKey)
            .header("OK-ACCESS-SIGN", sig)
            .header("OK-ACCESS-TIMESTAMP", isoTs)
            .header("OK-ACCESS-PASSPHRASE", passphrase)
            .header("Accept", "application/json")
        if (useTestnet) builder.header("x-simulated-trading", "1")
        client.newCall(builder.build()).execute().use { resp ->
            val raw = resp.body?.string() ?: error("Empty OKX response (${resp.code})")
            if (!resp.isSuccessful) error("OKX HTTP ${resp.code}: ${raw.take(120)}")
            val json = JSONObject(raw)
            val code = json.optString("code", "-1")
            if (code != "0") error("OKX $code: ${json.optString("msg", raw.take(100))}")
            return json
        }
    }

    internal fun parseOkxAlerts(posJson: JSONObject, algoObjects: List<JSONObject>): ExchangeSyncSnapshot {
        val posArr = posJson.optJSONArray("data") ?: JSONArray()
        val desired = mutableListOf<BybitPrivateApi.DesiredTradeAlert>()
        val seen = mutableSetOf<Triple<String, String, Long>>()
        val labels = mutableListOf<String>()
        val openInstIds = mutableSetOf<String>()

        for (i in 0 until posArr.length()) {
            val p = posArr.optJSONObject(i) ?: continue
            val posAmt = p.optString("pos", "0").toDoubleOrNull() ?: 0.0
            if (posAmt == 0.0) continue
            val instId = p.optString("instId", "")
            val marketId = resolveMarketId(instId) ?: continue
            openInstIds += instId
            val side = when (val ps = p.optString("posSide", "").lowercase()) {
                "long" -> "Long"
                "short" -> "Short"
                else -> if (posAmt > 0.0) "Long" else "Short"
            }
            labels += "$instId $side"

            val attached = p.optJSONArray("closeOrderAlgo")
            if (attached != null) {
                for (j in 0 until attached.length()) {
                    val a = attached.optJSONObject(j) ?: continue
                    val aid = a.optString("algoId", "$i-$j")
                    val tp = a.optString("tpTriggerPx", "").toDoubleOrNull() ?: 0.0
                    val sl = a.optString("slTriggerPx", "").toDoubleOrNull() ?: 0.0
                    if (tp > 0.0) dedupAdd(desired, seen, "auto_okx_tp_$aid", marketId, "TP", tp, "$instId TP")
                    if (sl > 0.0) dedupAdd(desired, seen, "auto_okx_sl_$aid", marketId, "SL", sl, "$instId SL")
                }
            }
        }

        for (algoJson in algoObjects) {
            val data = algoJson.optJSONArray("data") ?: continue
            for (i in 0 until data.length()) {
                val a = data.optJSONObject(i) ?: continue
                val instId = a.optString("instId", "")
                val marketId = resolveMarketId(instId) ?: continue
                val reduceOnly = a.optString("reduceOnly", "false").equals("true", ignoreCase = true)
                if (openInstIds.isNotEmpty() && instId !in openInstIds && !reduceOnly) continue

                val aid = a.optString("algoId", "algo_$i")
                val tp = a.optString("tpTriggerPx", "").toDoubleOrNull() ?: 0.0
                val sl = a.optString("slTriggerPx", "").toDoubleOrNull() ?: 0.0
                val trig = a.optString("triggerPx", "").toDoubleOrNull() ?: 0.0

                if (tp > 0.0) dedupAdd(desired, seen, "auto_okx_tp_$aid", marketId, "TP", tp, "$instId TP")
                if (sl > 0.0) dedupAdd(desired, seen, "auto_okx_sl_$aid", marketId, "SL", sl, "$instId SL")
                if (tp <= 0.0 && sl <= 0.0 && trig > 0.0 && reduceOnly) {
                    val triggerType = a.optString("triggerPxType", "").lowercase()
                    val t = if (triggerType.contains("tp")) "TP" else "SL"
                    dedupAdd(desired, seen, "auto_okx_${t.lowercase()}_$aid", marketId, t, trig, "$instId $t")
                }
            }
        }

        return ExchangeSyncSnapshot(TradeProvider.OKX, labels.size, labels, desired)
    }

    private fun fetchOkxSnapshot(
        apiKey: String,
        apiSecret: String,
        passphrase: String,
        useTestnet: Boolean,
        baseUrlOverride: String?
    ): Result<ExchangeSyncSnapshot> = runCatching {
        val k = apiKey.trim()
        val s = apiSecret.trim()
        val pp = passphrase.trim()
        require(k.isNotEmpty() && s.isNotEmpty() && pp.isNotEmpty()) {
            "Enter OKX API Key, Secret, and Passphrase"
        }
        val baseUrl = baseUrlOverride ?: OKX_MAINNET
        val posJson = okxGet(baseUrl, "/api/v5/account/positions", "?instType=SWAP", k, s, pp, useTestnet)
        val algoCond = runCatching { okxGet(baseUrl, "/api/v5/trade/orders-algo-pending", "?ordType=conditional", k, s, pp, useTestnet) }.getOrNull()
        val algoOco = runCatching { okxGet(baseUrl, "/api/v5/trade/orders-algo-pending", "?ordType=oco", k, s, pp, useTestnet) }.getOrNull()
        val algoTrig = runCatching { okxGet(baseUrl, "/api/v5/trade/orders-algo-pending", "?ordType=trigger", k, s, pp, useTestnet) }.getOrNull()
        parseOkxAlerts(posJson, listOfNotNull(algoCond, algoOco, algoTrig))
    }

    // ---- Universal Webhook / Bridge (MT4/MT5, TradingView, Any Exchange) ----

    internal fun buildWebhookUrl(target: String, baseUrlOverride: String? = null): String {
        val t = target.trim()
        require(t.isNotEmpty()) { "Enter ntfy topic or webhook URL" }
        if (t.startsWith("http://", ignoreCase = true) || t.startsWith("https://", ignoreCase = true)) {
            return t
        }
        val cleanTopic = t.trimStart('/')
        val base = (baseUrlOverride ?: "https://ntfy.sh").trimEnd('/')
        return "$base/${URLEncoder.encode(cleanTopic, "UTF-8")}/json?poll=1&since=12h"
    }

    internal fun parseWebhookPayload(rawBody: String): ExchangeSyncSnapshot {
        val trimmed = rawBody.trim()
        if (trimmed.isEmpty()) {
            return ExchangeSyncSnapshot(TradeProvider.WEBHOOK, 0, emptyList(), emptyList())
        }

        val tradePayloads = mutableListOf<String>()
        val lines = trimmed.lines().map { it.trim() }.filter { it.isNotEmpty() }
        val looksLikeNdjson = lines.size > 1 || (lines.size == 1 && runCatching {
            val o = JSONObject(lines[0])
            o.has("event") && o.has("message")
        }.getOrDefault(false))

        if (looksLikeNdjson) {
            for (line in lines) {
                val env = runCatching { JSONObject(line) }.getOrNull() ?: continue
                if (env.has("event")) {
                    if (env.optString("event") != "message") continue
                    val msg = env.optString("message", "").trim()
                    if (msg.startsWith("{") || msg.startsWith("[")) tradePayloads += msg
                } else {
                    tradePayloads += line
                }
            }
        } else {
            tradePayloads += trimmed
        }

        // Track active state by tradeKey across chronological messages so later "closed":true removes it
        val activeTrades = linkedMapOf<String, List<BybitPrivateApi.DesiredTradeAlert>>()
        val activeLabels = linkedMapOf<String, String>()

        fun processItem(obj: JSONObject, fallbackIdx: Int) {
            val rawId = listOf("tradeId", "id", "ticket", "orderId")
                .firstNotNullOfOrNull { k -> obj.optString(k, "").trim().takeIf { it.isNotEmpty() } }
            val sym = listOf("symbol", "market", "pair", "instrument")
                .firstNotNullOfOrNull { k -> obj.optString(k, "").trim().takeIf { it.isNotEmpty() } }
                ?: "BTCUSD"
            val marketId = resolveMarketId(sym) ?: return
            val tradeKey = (rawId ?: "pos_$marketId").replace(Regex("[^A-Za-z0-9_-]"), "_")

            val isClosed = obj.optBoolean("closed", false) ||
                obj.optString("status", "").equals("closed", ignoreCase = true) ||
                obj.optString("action", "").equals("close", ignoreCase = true)
            if (isClosed) {
                activeTrades.remove(tradeKey)
                activeLabels.remove(tradeKey)
                return
            }

            val alertsForTrade = mutableListOf<BybitPrivateApi.DesiredTradeAlert>()
            val singleType = obj.optString("type", "").trim().uppercase()
            val singlePrice = obj.optDouble("price", 0.0).let { if (it.isNaN()) 0.0 else it }
            if ((singleType == "SL" || singleType == "TP") && singlePrice > 0.0) {
                alertsForTrade += BybitPrivateApi.DesiredTradeAlert(
                    syncId = "auto_webhook_${tradeKey}_${singleType.lowercase()}",
                    marketId = marketId,
                    alertType = singleType,
                    targetPrice = singlePrice,
                    summary = "$sym $singleType"
                )
            } else {
                val sl = listOf("sl", "stopLoss", "stop_loss")
                    .firstNotNullOfOrNull { k -> obj.optDouble(k, Double.NaN).takeIf { !it.isNaN() && it > 0.0 } } ?: 0.0
                val tp = listOf("tp", "takeProfit", "take_profit")
                    .firstNotNullOfOrNull { k -> obj.optDouble(k, Double.NaN).takeIf { !it.isNaN() && it > 0.0 } } ?: 0.0
                val tp2 = obj.optDouble("tp2", Double.NaN).takeIf { !it.isNaN() && it > 0.0 } ?: 0.0

                if (tp > 0.0) {
                    alertsForTrade += BybitPrivateApi.DesiredTradeAlert(
                        syncId = "auto_webhook_${tradeKey}_tp",
                        marketId = marketId,
                        alertType = "TP",
                        targetPrice = tp,
                        summary = "$sym TP"
                    )
                }
                if (tp2 > 0.0) {
                    alertsForTrade += BybitPrivateApi.DesiredTradeAlert(
                        syncId = "auto_webhook_${tradeKey}_tp2",
                        marketId = marketId,
                        alertType = "TP",
                        targetPrice = tp2,
                        summary = "$sym TP2"
                    )
                }
                if (sl > 0.0) {
                    alertsForTrade += BybitPrivateApi.DesiredTradeAlert(
                        syncId = "auto_webhook_${tradeKey}_sl",
                        marketId = marketId,
                        alertType = "SL",
                        targetPrice = sl,
                        summary = "$sym SL"
                    )
                }
            }

            if (alertsForTrade.isNotEmpty()) {
                activeTrades[tradeKey] = alertsForTrade
                val side = obj.optString("side", "").trim().replaceFirstChar { it.uppercase() }
                activeLabels[tradeKey] = if (side.isNotEmpty()) "$sym $side" else sym
            }
        }

        for (payload in tradePayloads) {
            if (payload.startsWith("[")) {
                val arr = runCatching { JSONArray(payload) }.getOrNull() ?: continue
                activeTrades.clear()
                activeLabels.clear()
                for (i in 0 until arr.length()) {
                    arr.optJSONObject(i)?.let { processItem(it, i) }
                }
            } else {
                val obj = runCatching { JSONObject(payload) }.getOrNull() ?: continue
                val listArr = obj.optJSONArray("alerts") ?: obj.optJSONArray("trades")
                if (listArr != null) {
                    activeTrades.clear()
                    activeLabels.clear()
                    for (i in 0 until listArr.length()) {
                        listArr.optJSONObject(i)?.let { processItem(it, i) }
                    }
                } else {
                    processItem(obj, 0)
                }
            }
        }

        val desired = mutableListOf<BybitPrivateApi.DesiredTradeAlert>()
        val seen = mutableSetOf<Triple<String, String, Long>>()
        for (group in activeTrades.values) {
            for (a in group) {
                dedupAdd(desired, seen, a.syncId, a.marketId, a.alertType, a.targetPrice, a.summary)
            }
        }

        return ExchangeSyncSnapshot(
            provider = TradeProvider.WEBHOOK,
            openPositionCount = activeLabels.size,
            positionLabels = activeLabels.values.toList(),
            desiredAlerts = desired
        )
    }

    private fun fetchWebhookSnapshot(
        webhookTarget: String,
        baseUrlOverride: String?
    ): Result<ExchangeSyncSnapshot> = runCatching {
        val url = buildWebhookUrl(webhookTarget, baseUrlOverride)
        val req = Request.Builder()
            .url(url)
            .header("Accept", "application/json")
            .build()
        client.newCall(req).execute().use { resp ->
            val raw = resp.body?.string() ?: error("Empty webhook response (${resp.code})")
            if (!resp.isSuccessful) error("Webhook HTTP ${resp.code}: ${raw.take(120)}")
            parseWebhookPayload(raw)
        }
    }
}

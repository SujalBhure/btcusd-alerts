package com.btcusd.alerts.data

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.concurrent.TimeUnit

/**
 * Receives real-time chart webhook alerts (e.g. from Pravex or TradingView) via ntfy.sh or a
 * compatible ntfy JSON endpoint, classifies the alert type from the message text or JSON payload,
 * and triggers an immediate lock-screen alarm with the corresponding type/universal ringtone.
 */
object WebhookAlertClient {
    private const val PREFS = "btc_webhook_alerts"
    private const val KEY_ENABLED = "enabled"
    private const val KEY_TARGET = "target"
    private const val KEY_ENABLED_AT_SEC = "enabled_at_sec"
    private const val KEY_SEEN_IDS = "seen_ids"
    private const val KEY_LAST_STATUS = "last_status"
    private const val KEY_LAST_MESSAGE = "last_message"
    private const val KEY_RECENT_ALERTS = "recent_alerts"
    private const val MAX_SEEN_IDS = 200
    private const val MAX_RECENT_ALERTS = 15

    private val client = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .build()

    data class WebhookAlertEvent(
        val id: String,
        val symbol: String,
        val alertType: String,
        val price: Double,
        val rawMessage: String,
        val timeSec: Long
    )

    data class RecentWebhookEntry(
        val id: String,
        val symbol: String,
        val alertType: String,
        val price: Double,
        val message: String,
        val timeMs: Long
    )

    // ---- Settings ----

    fun isEnabled(ctx: Context): Boolean =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_ENABLED, false)

    fun getTarget(ctx: Context): String =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_TARGET, "") ?: ""

    fun getLastStatus(ctx: Context): String =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_LAST_STATUS, "Off") ?: "Off"

    fun getLastMessage(ctx: Context): String =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_LAST_MESSAGE, "") ?: ""

    fun getRecentAlerts(ctx: Context): List<RecentWebhookEntry> {
        val raw = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_RECENT_ALERTS, "[]") ?: "[]"
        return runCatching {
            val arr = JSONArray(raw)
            buildList {
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    add(
                        RecentWebhookEntry(
                            id = o.optString("id"),
                            symbol = o.optString("symbol", "BTCUSD"),
                            alertType = o.optString("alertType", "LEVEL"),
                            price = o.optDouble("price", 0.0),
                            message = o.optString("message", ""),
                            timeMs = o.optLong("timeMs", 0L)
                        )
                    )
                }
            }
        }.getOrDefault(emptyList())
    }

    fun clearRecentAlerts(ctx: Context) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .remove(KEY_RECENT_ALERTS)
            .remove(KEY_LAST_MESSAGE)
            .apply()
    }

    fun ensureDefaultTopic(ctx: Context): String {
        val existing = getTarget(ctx).trim()
        if (existing.isNotEmpty()) return existing
        val generated = generateNewTopic()
        saveSettings(ctx, enabled = isEnabled(ctx), target = generated)
        return generated
    }

    fun generateNewTopic(): String =
        "btcalerts-${UUID.randomUUID().toString().replace("-", "").take(10)}"

    fun saveSettings(ctx: Context, enabled: Boolean, target: String) {
        val prefs = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val trimmed = target.trim()
        val prevEnabled = prefs.getBoolean(KEY_ENABLED, false)
        val prevTarget = prefs.getString(KEY_TARGET, "") ?: ""
        val editor = prefs.edit()
            .putBoolean(KEY_ENABLED, enabled)
            .putString(KEY_TARGET, trimmed)

        if (enabled && (!prevEnabled || prevTarget != trimmed)) {
            val nowSec = System.currentTimeMillis() / 1000L
            editor.putLong(KEY_ENABLED_AT_SEC, nowSec)
            editor.putString(KEY_LAST_STATUS, "Listening...")
        } else if (!enabled) {
            editor.putString(KEY_LAST_STATUS, "Off")
        }
        editor.apply()
    }

    /**
     * Returns the full https:// URL the user should paste into Pravex / TradingView's Webhook box.
     */
    fun displayWebhookPostUrl(target: String): String {
        val t = target.trim()
        if (t.isEmpty()) return ""
        if (t.startsWith("http://", ignoreCase = true) || t.startsWith("https://", ignoreCase = true)) {
            return t.replace(Regex("/json(\\?.*)?$", RegexOption.IGNORE_CASE), "").trimEnd('/')
        }
        val cleanTopic = t.trimStart('/')
        return "https://ntfy.sh/$cleanTopic"
    }

    internal fun buildPollUrl(target: String, sinceParam: String = "10m", baseUrlOverride: String? = null): String {
        val t = target.trim()
        require(t.isNotEmpty()) { "Enter webhook topic or URL" }
        val postUrl = if (t.startsWith("http://", ignoreCase = true) || t.startsWith("https://", ignoreCase = true)) {
            t.replace(Regex("/json(\\?.*)?$", RegexOption.IGNORE_CASE), "").trimEnd('/')
        } else {
            val cleanTopic = t.trimStart('/')
            val base = (baseUrlOverride ?: "https://ntfy.sh").trimEnd('/')
            "$base/${URLEncoder.encode(cleanTopic, "UTF-8")}"
        }
        return "$postUrl/json?poll=1&since=$sinceParam"
    }

    // ---- Polling & Sending (always off Main thread) ----

    suspend fun pollNewAlerts(
        ctx: Context,
        baseUrlOverride: String? = null
    ): List<WebhookAlertEvent> = withContext(Dispatchers.IO) {
        val prefs = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (!prefs.getBoolean(KEY_ENABLED, false)) return@withContext emptyList()
        val target = prefs.getString(KEY_TARGET, "")?.trim().orEmpty()
        if (target.isEmpty()) return@withContext emptyList()

        val url = buildPollUrl(target, sinceParam = "10m", baseUrlOverride = baseUrlOverride)
        val req = Request.Builder()
            .url(url)
            .header("Accept", "application/x-ndjson, application/json")
            .header("User-Agent", "BTCAlertsAndroid/1.0")
            .build()

        val rawBody = runCatching {
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    prefs.edit().putString(KEY_LAST_STATUS, "HTTP ${resp.code}").apply()
                    return@withContext emptyList()
                }
                resp.body?.string().orEmpty()
            }
        }.getOrElse { err ->
            val msg = err.message?.takeIf { it.isNotBlank() } ?: err.javaClass.simpleName
            prefs.edit().putString(KEY_LAST_STATUS, "Net error: ${msg.take(30)}").apply()
            return@withContext emptyList()
        }

        val seenRaw = prefs.getString(KEY_SEEN_IDS, "") ?: ""
        val seenList = seenRaw.split(",").filter { it.isNotEmpty() }.toMutableList()
        val seenSet = seenList.toMutableSet()
        // Allow 120s tolerance for phone vs ntfy.sh clock skew so fresh alerts right after enabling are never dropped.
        val enabledAtSec = prefs.getLong(KEY_ENABLED_AT_SEC, 0L)
        val minAcceptTimeSec = if (enabledAtSec > 0L) (enabledAtSec - 120L).coerceAtLeast(0L) else 0L

        val parsed = parseNtfyNdjson(rawBody)
        val newEvents = mutableListOf<WebhookAlertEvent>()

        for (ev in parsed) {
            if (ev.id in seenSet) continue
            seenSet.add(ev.id)
            seenList.add(ev.id)
            if (minAcceptTimeSec > 0L && ev.timeSec > 0L && ev.timeSec < minAcceptTimeSec) {
                continue
            }
            newEvents.add(ev)
        }

        val editor = prefs.edit()
        val trimmedSeen = if (seenList.size > MAX_SEEN_IDS) seenList.takeLast(MAX_SEEN_IDS) else seenList
        if (seenList.isNotEmpty()) {
            editor.putString(KEY_SEEN_IDS, trimmedSeen.joinToString(","))
        }

        if (newEvents.isNotEmpty()) {
            val last = newEvents.last()
            editor.putString(KEY_LAST_STATUS, "Last: ${last.alertType} (${last.symbol})")
            editor.putString(KEY_LAST_MESSAGE, last.rawMessage.take(80))
            saveRecentAlertsLocked(prefs, editor, newEvents)
        } else {
            val curStatus = prefs.getString(KEY_LAST_STATUS, "") ?: ""
            if (curStatus.isEmpty() || curStatus == "Off" || curStatus == "Listening..." || curStatus.startsWith("Net error") || curStatus.startsWith("HTTP ")) {
                editor.putString(KEY_LAST_STATUS, "Listening")
            }
        }
        editor.apply()

        newEvents
    }

    private fun saveRecentAlertsLocked(
        prefs: android.content.SharedPreferences,
        editor: android.content.SharedPreferences.Editor,
        newEvents: List<WebhookAlertEvent>
    ) {
        val existing = runCatching {
            JSONArray(prefs.getString(KEY_RECENT_ALERTS, "[]") ?: "[]")
        }.getOrDefault(JSONArray())

        val combined = mutableListOf<JSONObject>()
        for (ev in newEvents.reversed()) {
            combined += JSONObject().apply {
                put("id", ev.id)
                put("symbol", ev.symbol)
                put("alertType", ev.alertType)
                put("price", ev.price)
                put("message", ev.rawMessage.take(120))
                put("timeMs", if (ev.timeSec > 0L) ev.timeSec * 1000L else System.currentTimeMillis())
            }
        }
        for (i in 0 until existing.length()) {
            val o = existing.optJSONObject(i) ?: continue
            if (combined.size >= MAX_RECENT_ALERTS) break
            combined += o
        }
        val out = JSONArray()
        combined.take(MAX_RECENT_ALERTS).forEach { out.put(it) }
        editor.putString(KEY_RECENT_ALERTS, out.toString())
    }

    suspend fun sendTestWebhook(
        ctx: Context,
        message: String = "BTCUSD.P Crosses 95,000.00 tp1",
        baseUrlOverride: String? = null
    ): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            val target = getTarget(ctx).trim()
            require(target.isNotEmpty()) { "Enter a webhook topic or URL first" }
            val postUrl = if (baseUrlOverride != null && !target.startsWith("http", ignoreCase = true)) {
                "${baseUrlOverride.trimEnd('/')}/${URLEncoder.encode(target.trimStart('/'), "UTF-8")}"
            } else {
                displayWebhookPostUrl(target)
            }
            val req = Request.Builder()
                .url(postUrl)
                .post(message.toRequestBody("text/plain; charset=utf-8".toMediaType()))
                .build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    error("HTTP ${resp.code}")
                }
            }
        }
    }

    fun formatTime(timeMs: Long): String {
        if (timeMs <= 0L) return ""
        return SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date(timeMs))
    }

    // ---- Parsing & Classification ----

    internal fun parseNtfyNdjson(rawBody: String): List<WebhookAlertEvent> {
        val trimmed = rawBody.trim()
        if (trimmed.isEmpty()) return emptyList()

        val events = mutableListOf<WebhookAlertEvent>()
        for (line in trimmed.lines()) {
            val l = line.trim()
            if (l.isEmpty()) continue
            val env = runCatching { JSONObject(l) }.getOrNull() ?: continue
            if (env.has("event")) {
                if (env.optString("event") != "message") continue
                val id = env.optString("id", "").ifEmpty { UUID.randomUUID().toString() }
                val timeSec = env.optLong("time", System.currentTimeMillis() / 1000L)
                val msg = env.optString("message", "").trim()
                if (msg.isEmpty()) continue
                events += parseAlertMessage(id = id, rawMessage = msg, timeSec = timeSec)
            } else {
                // Direct JSON object (non-ntfy)
                val id = env.optString("id", "").ifEmpty { l.hashCode().toString() }
                events += parseAlertMessage(id = id, rawMessage = l, timeSec = System.currentTimeMillis() / 1000L)
            }
        }
        return events
    }

    internal fun parseAlertMessage(
        id: String,
        rawMessage: String,
        timeSec: Long = System.currentTimeMillis() / 1000L
    ): WebhookAlertEvent {
        val trimmed = rawMessage.trim()
        var explicitType: String? = null
        var symbolText: String? = null
        var explicitPrice = 0.0
        var displayText = trimmed

        if (trimmed.startsWith("{")) {
            val obj = runCatching { JSONObject(trimmed) }.getOrNull()
            if (obj != null) {
                explicitType = listOf("alertType", "type", "category", "kind")
                    .firstNotNullOfOrNull { k -> obj.optString(k, "").trim().takeIf { it.isNotEmpty() } }

                symbolText = listOf("symbol", "ticker", "market", "pair", "instrument")
                    .firstNotNullOfOrNull { k -> obj.optString(k, "").trim().takeIf { it.isNotEmpty() } }

                explicitPrice = listOf("price", "close", "last", "value", "targetPrice")
                    .firstNotNullOfOrNull { k ->
                        obj.optDouble(k, Double.NaN).takeIf { !it.isNaN() && it > 0.0 }
                    } ?: 0.0

                val innerMsg = listOf("message", "msg", "text", "body", "title", "comment")
                    .firstNotNullOfOrNull { k -> obj.optString(k, "").trim().takeIf { it.isNotEmpty() } }
                if (innerMsg != null) {
                    displayText = innerMsg
                }
            }
        }

        val resolvedType = classifyAlertType(explicitType ?: displayText)
        val resolvedSymbol = extractSymbol(symbolText ?: displayText)
        val resolvedPrice = if (explicitPrice > 0.0) explicitPrice else extractPrice(displayText)

        return WebhookAlertEvent(
            id = id,
            symbol = resolvedSymbol,
            alertType = resolvedType,
            price = resolvedPrice,
            rawMessage = displayText,
            timeSec = timeSec
        )
    }

    /**
     * Classifies the alert type from a message or explicit type string:
     * - "tp", "tp1", "tp2", "target", "take profit" -> "TP"
     * - "sl", "sl1", "stop loss", "stop" -> "SL"
     * - "entry", "enter" -> "ENTRY"
     * - "level", "vwap", "support", "resistance", or fallback -> "LEVEL"
     */
    internal fun classifyAlertType(text: String): String {
        val norm = text.trim().lowercase()
        if (norm.isEmpty()) return "LEVEL"

        val tpRegex = Regex("""\b(tp\d*|target\d*|take[\s_-]*profit|profit[\s_-]*target)\b""")
        val slRegex = Regex("""\b(sl\d*|stop[\s_-]*loss|stop)\b""")
        val entryRegex = Regex("""\b(entry\d*|enter)\b""")

        return when {
            tpRegex.containsMatchIn(norm) -> "TP"
            slRegex.containsMatchIn(norm) -> "SL"
            entryRegex.containsMatchIn(norm) -> "ENTRY"
            else -> "LEVEL"
        }
    }

    internal fun extractSymbol(text: String): String {
        val u = text.uppercase()
        return when {
            u.contains("XAU") || u.contains("PAXG") || u.contains("GOLD") -> "XAUUSD"
            u.contains("BTC") -> "BTCUSD"
            else -> "BTCUSD"
        }
    }

    internal fun extractPrice(text: String): Double {
        val numRegex = Regex("""(?<![a-zA-Z0-9.])\d{1,3}(?:,\d{3})*(?:\.\d+)?(?![a-zA-Z0-9.])|(?<![a-zA-Z0-9.])\d+(?:\.\d+)?(?![a-zA-Z0-9.])""")
        val candidates = numRegex.findAll(text)
            .mapNotNull { m -> m.value.replace(",", "").toDoubleOrNull() }
            .filter { it >= 10.0 }
            .toList()
        return candidates.lastOrNull() ?: 0.0
    }
}

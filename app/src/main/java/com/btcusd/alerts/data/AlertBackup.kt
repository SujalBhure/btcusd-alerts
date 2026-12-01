package com.btcusd.alerts.data

import android.content.Context
import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

/**
 * Local JSON backup & restore for saved alerts so alerts remain safe across updates
 * and can be exported/imported manually anytime.
 */
object AlertBackup {
    private const val MIRROR_FILE = "alerts_backup.json"

    fun serialize(alerts: List<Alert>): String {
        val arr = JSONArray()
        for (a in alerts) {
            arr.put(JSONObject().apply {
                put("symbol", a.symbol)
                put("targetPrice", a.targetPrice)
                put("direction", a.direction)
                put("oneShot", a.oneShot)
                put("active", a.active)
                put("alertType", a.alertType)
                put("triggerCondition", a.triggerCondition)
                put("timeframe", a.timeframe)
                put("syncId", a.syncId.ifBlank { UUID.randomUUID().toString().replace("-", "") })
                put("updatedAtMs", if (a.updatedAtMs > 0L) a.updatedAtMs else System.currentTimeMillis())
            })
        }
        return JSONObject().apply {
            put("version", 1)
            put("exportedAtMs", System.currentTimeMillis())
            put("alerts", arr)
        }.toString(2)
    }

    fun parse(jsonText: String): List<Alert> {
        val root = JSONObject(jsonText)
        val arr = root.optJSONArray("alerts") ?: return emptyList()
        val out = mutableListOf<Alert>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val symbol = o.optString("symbol", "BTCUSD")
            if (!isSupportedMarket(symbol)) continue
            out += Alert(
                symbol = symbol,
                targetPrice = o.optDouble("targetPrice", 0.0),
                direction = o.optString("direction", "cross"),
                oneShot = o.optBoolean("oneShot", true),
                active = o.optBoolean("active", true),
                alertType = o.optString("alertType", "LEVEL"),
                triggerCondition = o.optString("triggerCondition", TriggerDetector.COND_CROSS),
                timeframe = o.optString("timeframe", "15"),
                syncId = o.optString("syncId", "").ifBlank { UUID.randomUUID().toString().replace("-", "") },
                updatedAtMs = o.optLong("updatedAtMs", System.currentTimeMillis())
            )
        }
        return out
    }

    suspend fun saveInternalMirror(ctx: Context, db: AlertDb) = withContext(Dispatchers.IO) {
        runCatching {
            val alerts = db.dao().getAllList()
            File(ctx.filesDir, MIRROR_FILE).writeText(serialize(alerts))
        }
    }

    suspend fun exportToUri(ctx: Context, db: AlertDb, uri: Uri): Result<Int> = withContext(Dispatchers.IO) {
        runCatching {
            val alerts = db.dao().getAllList()
            val json = serialize(alerts)
            ctx.contentResolver.openOutputStream(uri)?.use { out ->
                out.write(json.toByteArray(Charsets.UTF_8))
                out.flush()
            } ?: error("Cannot open destination file")
            alerts.size
        }
    }

    suspend fun importFromUri(ctx: Context, db: AlertDb, uri: Uri): Result<Int> = withContext(Dispatchers.IO) {
        runCatching {
            val text = ctx.contentResolver.openInputStream(uri)?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }
                ?: error("Cannot read selected backup file")
            val parsed = parse(text)
            var imported = 0
            for (a in parsed) {
                val existing = if (a.syncId.isNotBlank()) db.dao().getBySyncId(a.syncId) else null
                if (existing == null) {
                    if (a.syncId.isNotBlank()) db.dao().clearDeleted(a.syncId)
                    db.dao().insert(a)
                    imported++
                }
            }
            saveInternalMirror(ctx, db)
            imported
        }
    }
}

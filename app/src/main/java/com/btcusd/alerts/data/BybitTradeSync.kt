package com.btcusd.alerts.data

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject
import kotlin.math.abs

/**
 * Watches your exchange account (Bybit, Delta India, Binance Futures, OKX, or universal MT5/Webhook)
 * and automatically places SL & TP alerts for open trades.
 *
 * Zero-lock design: users can freely edit price, switch to VWAP, add candle confirmations/timeframes,
 * customize sound, toggle off, or delete any auto-created alert without sync overwriting their edits.
 */
object BybitTradeSync {
    private const val PREFS = "bybit_trade_sync"
    private const val KEY_ENABLED = "enabled"
    private const val KEY_PROVIDER = "provider"
    private const val KEY_API_KEY = "api_key"
    private const val KEY_API_SECRET = "api_secret"
    private const val KEY_PASSPHRASE = "api_passphrase"
    private const val KEY_WEBHOOK_TARGET = "webhook_target"
    private const val KEY_TESTNET = "use_testnet"
    private const val KEY_CONTRACT_MODE = "contract_mode"
    private const val KEY_AUTO_CLEAN = "auto_clean"
    private const val KEY_STATUS = "last_status"
    private const val KEY_LAST_SYNC_MS = "last_sync_ms"
    private const val KEY_USER_EDITED_IDS = "user_edited_ids"
    private const val KEY_USER_EDITED_PRICE_IDS = "user_edited_price_ids"
    private const val KEY_LAST_PRICES_JSON = "last_synced_prices_json"

    private val mutex = Mutex()
    private val suppressedUntilPriceChange = mutableMapOf<String, Double>()

    fun isAutoTradeSyncId(syncId: String): Boolean =
        syncId.startsWith("bybit_") || syncId.startsWith("auto_")

    fun providerTagForSyncId(syncId: String): String = when {
        syncId.startsWith("bybit_") -> "Bybit"
        syncId.startsWith("auto_delta_") -> "Delta"
        syncId.startsWith("auto_binance_") -> "Binance"
        syncId.startsWith("auto_okx_") -> "OKX"
        syncId.startsWith("auto_webhook_") -> "Webhook"
        syncId.startsWith("auto_") -> "Trade"
        else -> ""
    }

    fun isEnabled(ctx: Context): Boolean =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_ENABLED, false)

    fun setEnabled(ctx: Context, on: Boolean) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(KEY_ENABLED, on).apply()
    }

    fun getProvider(ctx: Context): TradeProvider =
        TradeProvider.fromId(ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_PROVIDER, "BYBIT"))

    fun getApiKey(ctx: Context): String =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_API_KEY, "") ?: ""

    fun getApiSecret(ctx: Context): String =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_API_SECRET, "") ?: ""

    fun getPassphrase(ctx: Context): String =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_PASSPHRASE, "") ?: ""

    fun getWebhookTarget(ctx: Context): String =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_WEBHOOK_TARGET, "") ?: ""

    fun isTestnet(ctx: Context): Boolean =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_TESTNET, false)

    fun getContractMode(ctx: Context): String =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_CONTRACT_MODE, "INVERSE") ?: "INVERSE"

    fun isAutoClean(ctx: Context): Boolean =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_AUTO_CLEAN, true)

    fun getStatus(ctx: Context): String =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_STATUS, "Off") ?: "Off"

    fun saveConfig(
        ctx: Context,
        enabled: Boolean,
        provider: TradeProvider = TradeProvider.BYBIT,
        apiKey: String,
        apiSecret: String,
        passphrase: String = "",
        webhookTarget: String = "",
        testnet: Boolean,
        contractMode: String,
        autoClean: Boolean
    ) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putBoolean(KEY_ENABLED, enabled)
            .putString(KEY_PROVIDER, provider.id)
            .putString(KEY_API_KEY, apiKey.trim())
            .putString(KEY_API_SECRET, apiSecret.trim())
            .putString(KEY_PASSPHRASE, passphrase.trim())
            .putString(KEY_WEBHOOK_TARGET, webhookTarget.trim())
            .putBoolean(KEY_TESTNET, testnet)
            .putString(KEY_CONTRACT_MODE, contractMode)
            .putBoolean(KEY_AUTO_CLEAN, autoClean)
            .apply()
    }

    /** Backwards-compatible helper overload for Bybit callers. */
    fun saveConfig(
        ctx: Context,
        enabled: Boolean,
        apiKey: String,
        apiSecret: String,
        testnet: Boolean,
        contractMode: String,
        autoClean: Boolean
    ) {
        saveConfig(
            ctx = ctx,
            enabled = enabled,
            provider = getProvider(ctx),
            apiKey = apiKey,
            apiSecret = apiSecret,
            passphrase = getPassphrase(ctx),
            webhookTarget = getWebhookTarget(ctx),
            testnet = testnet,
            contractMode = contractMode,
            autoClean = autoClean
        )
    }

    private fun setStatus(ctx: Context, status: String, ok: Boolean = false) {
        val e = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY_STATUS, status)
        if (ok) e.putLong(KEY_LAST_SYNC_MS, System.currentTimeMillis())
        e.apply()
    }

    /** Remember manual deletion so polling doesn't recreate the exact same level for the open trade. */
    fun noteManualDismiss(syncId: String, targetPrice: Double) {
        if (isAutoTradeSyncId(syncId)) {
            suppressedUntilPriceChange[syncId] = targetPrice
        }
    }

    /**
     * Record that the user manually edited an auto-created SL/TP alert so future exchange polling
     * never locks or overwrites their customization.
     */
    fun markUserEdited(ctx: Context, syncId: String, newTargetPrice: Double? = null) {
        if (!isAutoTradeSyncId(syncId)) return
        val prefs = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val edited = (prefs.getStringSet(KEY_USER_EDITED_IDS, emptySet()) ?: emptySet()).toMutableSet()
        edited += syncId

        val editedPrices = (prefs.getStringSet(KEY_USER_EDITED_PRICE_IDS, emptySet()) ?: emptySet()).toMutableSet()
        val lastPrices = loadLastPrices(prefs.getString(KEY_LAST_PRICES_JSON, "{}"))
        if (newTargetPrice != null) {
            val prevSynced = lastPrices[syncId]
            if (newTargetPrice <= 0.0 || (prevSynced != null && abs(newTargetPrice - prevSynced) >= 0.01)) {
                editedPrices += syncId
            }
        }
        prefs.edit()
            .putStringSet(KEY_USER_EDITED_IDS, edited)
            .putStringSet(KEY_USER_EDITED_PRICE_IDS, editedPrices)
            .apply()
    }

    internal fun loadLastPrices(jsonStr: String?): MutableMap<String, Double> {
        val out = mutableMapOf<String, Double>()
        if (jsonStr.isNullOrBlank()) return out
        runCatching {
            val obj = JSONObject(jsonStr)
            val keys = obj.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                val v = obj.optDouble(k, Double.NaN)
                if (!v.isNaN() && v > 0.0) out[k] = v
            }
        }
        return out
    }

    internal fun serializeLastPrices(map: Map<String, Double>): String {
        val obj = JSONObject()
        for ((k, v) in map) obj.put(k, v)
        return obj.toString()
    }

    internal data class ReconcilePlan(
        val clearDeletedSyncIds: List<String>,
        val inserts: List<Alert>,
        val updates: List<Alert>,
        val deletes: List<Alert>
    ) {
        val hasDbChanges: Boolean
            get() = inserts.isNotEmpty() || updates.isNotEmpty() || deletes.isNotEmpty()
    }

    /**
     * Pure reconciliation algorithm enforcing zero user lock:
     * - New exchange SL/TP levels insert active alerts.
     * - Deleted levels stay suppressed until exchange price changes or trade closes.
     * - Existing alerts preserve user customizations (confirmations, timeframes, sound, once/repeat,
     *   active/paused, VWAP) and NEVER overwrite price if user edited it.
     * - Closed trades auto-clean only unmodified alerts (if autoClean=true).
     */
    internal fun reconcileAutoAlerts(
        desired: List<BybitPrivateApi.DesiredTradeAlert>,
        existingAuto: List<Alert>,
        userEditedIds: MutableSet<String>,
        userEditedPriceIds: MutableSet<String>,
        lastSyncedPrices: MutableMap<String, Double>,
        suppressedPrices: MutableMap<String, Double>,
        autoClean: Boolean,
        now: Long
    ): ReconcilePlan {
        val desiredMap = desired.associateBy { it.syncId }
        val existingMap = existingAuto.associateBy { it.syncId }

        val clearDeleted = mutableListOf<String>()
        val inserts = mutableListOf<Alert>()
        val updates = mutableListOf<Alert>()
        val deletes = mutableListOf<Alert>()

        // Clear suppression for levels that disappeared from the exchange (trade closed)
        val closedSuppressed = suppressedPrices.keys.filter { it !in desiredMap }
        closedSuppressed.forEach { suppressedPrices.remove(it) }

        for (d in desired) {
            val suppressedPrice = suppressedPrices[d.syncId]
            if (suppressedPrice != null && abs(suppressedPrice - d.targetPrice) < 0.05) {
                continue
            } else if (suppressedPrice != null) {
                suppressedPrices.remove(d.syncId)
            }

            val cur = existingMap[d.syncId]
            if (cur == null) {
                clearDeleted += d.syncId
                userEditedIds.remove(d.syncId)
                userEditedPriceIds.remove(d.syncId)
                lastSyncedPrices[d.syncId] = d.targetPrice
                inserts += Alert(
                    symbol = d.marketId,
                    targetPrice = d.targetPrice,
                    direction = "cross",
                    oneShot = true,
                    active = true,
                    alertType = d.alertType,
                    triggerCondition = TriggerDetector.COND_CROSS,
                    timeframe = "15",
                    syncId = d.syncId,
                    updatedAtMs = now
                )
            } else {
                val prevSynced = lastSyncedPrices[d.syncId]
                val priceChangedLocally = cur.targetPrice <= 0.0 ||
                    (prevSynced != null && abs(cur.targetPrice - prevSynced) >= 0.05)
                if (priceChangedLocally) {
                    userEditedIds += d.syncId
                    userEditedPriceIds += d.syncId
                }

                val isPriceLockedByUser = d.syncId in userEditedPriceIds || priceChangedLocally
                if (isPriceLockedByUser) {
                    // User manually edited this price or switched to Dynamic VWAP -> never overwrite!
                    lastSyncedPrices[d.syncId] = d.targetPrice
                    continue
                }

                // If user didn't customize the price and exchange moved/trailed SL or TP,
                // update targetPrice while strictly preserving user's confirmations/TF/sound/once/active state.
                if (abs(cur.targetPrice - d.targetPrice) >= 0.05) {
                    lastSyncedPrices[d.syncId] = d.targetPrice
                    updates += cur.copy(
                        targetPrice = d.targetPrice,
                        alertType = d.alertType,
                        snoozeUntilMs = 0L,
                        lastFiredMs = 0L,
                        updatedAtMs = now
                    )
                } else if (prevSynced == null) {
                    lastSyncedPrices[d.syncId] = d.targetPrice
                }
            }
        }

        if (autoClean) {
            for (cur in existingAuto) {
                if (cur.syncId !in desiredMap) {
                    val userCustomized = cur.syncId in userEditedIds ||
                        cur.syncId in userEditedPriceIds ||
                        cur.targetPrice <= 0.0 ||
                        cur.triggerCondition != TriggerDetector.COND_CROSS ||
                        !cur.active ||
                        (lastSyncedPrices[cur.syncId]?.let { abs(cur.targetPrice - it) >= 0.05 } == true)
                    if (!userCustomized) {
                        deletes += cur
                        lastSyncedPrices.remove(cur.syncId)
                        userEditedIds.remove(cur.syncId)
                        userEditedPriceIds.remove(cur.syncId)
                    }
                }
            }
        }

        return ReconcilePlan(clearDeleted, inserts, updates, deletes)
    }

    suspend fun syncNow(ctx: Context, db: AlertDb, forceTest: Boolean = false): Result<String> = withContext(Dispatchers.IO) {
        mutex.withLock {
            if (!forceTest && !isEnabled(ctx)) {
                setStatus(ctx, "Off")
                return@withLock Result.success("Off")
            }

            val provider = getProvider(ctx)
            val apiKey = getApiKey(ctx)
            val apiSecret = getApiSecret(ctx)
            val passphrase = getPassphrase(ctx)
            val webhookTarget = getWebhookTarget(ctx)

            if (provider.requiresKey && (apiKey.isBlank() || apiSecret.isBlank())) {
                val msg = "Missing ${provider.label} API Key/Secret"
                setStatus(ctx, msg)
                return@withLock Result.failure(IllegalStateException(msg))
            }
            if (provider.requiresPassphrase && passphrase.isBlank()) {
                val msg = "Missing ${provider.label} Passphrase"
                setStatus(ctx, msg)
                return@withLock Result.failure(IllegalStateException(msg))
            }
            if (provider == TradeProvider.WEBHOOK && webhookTarget.isBlank()) {
                val msg = "Missing Webhook / ntfy topic"
                setStatus(ctx, msg)
                return@withLock Result.failure(IllegalStateException(msg))
            }

            val snapResult = ExchangeTradeClients.fetchSnapshot(
                provider = provider,
                apiKey = apiKey,
                apiSecret = apiSecret,
                passphrase = passphrase,
                webhookTarget = webhookTarget,
                useTestnet = isTestnet(ctx),
                contractMode = getContractMode(ctx)
            )
            if (snapResult.isFailure) {
                val err = snapResult.exceptionOrNull()?.message ?: "${provider.label} sync failed"
                setStatus(ctx, err.take(80))
                return@withLock Result.failure(snapResult.exceptionOrNull() ?: Exception(err))
            }

            val snap = snapResult.getOrThrow()
            val desired = snap.desiredAlerts
            val existingAuto = db.dao().getAllList().filter { isAutoTradeSyncId(it.syncId) }
            val prefs = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val editedIds = (prefs.getStringSet(KEY_USER_EDITED_IDS, emptySet()) ?: emptySet()).toMutableSet()
            val editedPriceIds = (prefs.getStringSet(KEY_USER_EDITED_PRICE_IDS, emptySet()) ?: emptySet()).toMutableSet()
            val lastPrices = loadLastPrices(prefs.getString(KEY_LAST_PRICES_JSON, "{}"))
            val now = System.currentTimeMillis()

            val plan = reconcileAutoAlerts(
                desired = desired,
                existingAuto = existingAuto,
                userEditedIds = editedIds,
                userEditedPriceIds = editedPriceIds,
                lastSyncedPrices = lastPrices,
                suppressedPrices = suppressedUntilPriceChange,
                autoClean = isAutoClean(ctx),
                now = now
            )

            for (sId in plan.clearDeletedSyncIds) {
                db.dao().clearDeleted(sId)
            }
            for (ins in plan.inserts) {
                db.dao().insert(ins)
            }
            for (upd in plan.updates) {
                db.dao().update(upd)
            }
            for (del in plan.deletes) {
                db.dao().recordDeleted(del.syncId, now)
                db.dao().delete(del)
            }

            prefs.edit()
                .putStringSet(KEY_USER_EDITED_IDS, editedIds)
                .putStringSet(KEY_USER_EDITED_PRICE_IDS, editedPriceIds)
                .putString(KEY_LAST_PRICES_JSON, serializeLastPrices(lastPrices))
                .apply()

            if (plan.hasDbChanges) {
                AlertBackup.saveInternalMirror(ctx, db)
                SyncManager.pushState(ctx, db)
            }

            val summary = if (snap.positionLabels.isEmpty() && desired.isEmpty()) {
                "Connected (${provider.label}) • No open trade"
            } else {
                val labelText = snap.positionLabels.ifEmpty { listOf("${desired.size} SL/TP") }.joinToString(", ")
                "Live (${provider.label}) • $labelText"
            }
            setStatus(ctx, summary, ok = true)
            Result.success(summary)
        }
    }
}

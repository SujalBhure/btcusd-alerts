package com.btcusd.alerts.data

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import android.media.RingtoneManager
import android.os.Build
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.lifecycle.LifecycleService
import androidx.lifecycle.lifecycleScope
import com.btcusd.alerts.MainActivity
import com.btcusd.alerts.alarm.AlarmActivity
import com.btcusd.alerts.alarm.SoundSettings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.WebSocket
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs

/**
 * Sticky foreground service: watches every market that has an active alert.
 * Bybit inverse markets share one WebSocket; Swissquote/Delta markets are REST-polled.
 *
 * Supports:
 * 1. Real-time Crossing alerts (instant on tick), including Dynamic Session VWAP tracking.
 * 2. Multi-condition & Multi-timeframe candle confirmations (Pin Bar, Engulfing, Retest, Any Pattern)
 *    evaluated strictly on closed candles across selected timeframes (5m, 15m, 1h, 4h).
 */
class PriceMonitorService : LifecycleService() {

    private lateinit var db: AlertDb
    private var ws: WebSocket? = null
    private var watchJob: Job? = null
    private var pollJob: Job? = null
    private var candleJob: Job? = null
    private var vwapJob: Job? = null
    private var syncJob: Job? = null
    private var tradeSyncJob: Job? = null
    private var webhookJob: Job? = null
    private var wakeLock: PowerManager.WakeLock? = null

    private val tickMutex = Mutex()
    private val candleMutex = Mutex()
    private val webhookMutex = Mutex()

    private val prev = mutableMapOf<String, Double>()
    private val lastTick = mutableMapOf<String, Long>()
    private val lastFiredCandleMs = mutableMapOf<Pair<Long, String>, Long>()
    private val lastDiffPerAlert = mutableMapOf<Long, Pair<Long, Double>>()
    private val vwapCache = ConcurrentHashMap<String, Double>()
    private val lastVwapFetchMs = ConcurrentHashMap<String, Long>()

    override fun onCreate() {
        super.onCreate()
        ensureAlertChannel(this)
        db = AlertDb.get(this)
        wakeLock = (getSystemService(POWER_SERVICE) as PowerManager)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "BTCAlerts:monitor")
            .apply { runCatching { acquire() } }
        startForeground(1, persistentNotification())
        lifecycleScope.launch { refreshFeeds() }
        startWatchdog()
        startPollLoop()
        startVwapUpdater()
        startCandleWatcher()
        startSyncLoop()
        startBybitTradeSyncLoop()
        startWebhookAlertLoop()
    }

    private fun persistentNotification(): Notification {
        val ch = "monitor"
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(ch, "Price monitor", NotificationManager.IMPORTANCE_LOW)
        )
        val pi = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return NotificationCompat.Builder(this, ch)
            .setSmallIcon(android.R.drawable.stat_notify_sync)
            .setContentTitle("Watching alerts • BTC & Gold")
            .setContentText("Tap to open BTC Alerts")
            .setContentIntent(pi)
            .setOngoing(true)
            .build()
    }

    /** Bybit symbols currently needing live ticks (have active alerts, default BTCUSD). */
    private suspend fun bybitSyms(): Set<String> {
        val ids = db.dao().active().map { it.symbol }.filter { isSupportedMarket(it) }.ifEmpty { listOf("BTCUSD") }
        return ids.mapNotNull { id ->
            (marketOf(id).kind as? Market.Kind.BybitInverse)?.symbol
        }.toSet()
    }

    private suspend fun restMarkets(): List<Market> {
        val ids = db.dao().active().map { it.symbol }.filter { isSupportedMarket(it) }.ifEmpty { listOf("BTCUSD") }
        return ids.map { marketOf(it) }.filter { it.kind !is Market.Kind.BybitInverse }.distinctBy { it.id }
    }

    private suspend fun refreshFeeds() {
        connectWs()
        pollAll()
    }

    private fun connectWs() {
        lifecycleScope.launch {
            runCatching { ws?.cancel() }
            val syms = bybitSyms().ifEmpty { setOf("BTCUSD") }
            ws = BybitApi.subscribePrices(
                syms,
                onPrice = { s, p -> lifecycleScope.launch { onTick(s, p) } },
                onDown = { }
            )
        }
    }

    /** If the socket goes silent (Doze/OEM kill/network), reconnect + REST tick. */
    private fun startWatchdog() {
        watchJob?.cancel()
        watchJob = lifecycleScope.launch {
            while (isActive) {
                delay(30_000)
                val stale = bybitSyms().any { (lastTick[it] ?: 0) < System.currentTimeMillis() - 45_000 }
                if (stale) {
                    connectWs()
                    pollAll()
                }
            }
        }
    }

    /** Non-Bybit markets (Swissquote Gold, Delta) are REST-polled every 10s when active. */
    private fun startPollLoop() {
        pollJob?.cancel()
        pollJob = lifecycleScope.launch {
            while (isActive) {
                delay(10_000)
                for (m in restMarkets()) {
                    Feed.quote(m)?.let { onTick(m.id, it.last) }
                }
            }
        }
    }

    private suspend fun pollAll() {
        for (s in bybitSyms()) BybitApi.tickerFor(s)?.let { onTick(s, it.lastPrice) }
        for (m in restMarkets()) {
            Feed.quote(m)?.let { onTick(m.id, it.last) }
        }
    }

    /**
     * Periodically refreshes UTC session VWAP (every 30s) exclusively for markets that have
     * active Dynamic VWAP alerts (targetPrice <= 0.0), so dynamic VWAP moves with price & volume.
     */
    private fun startVwapUpdater() {
        vwapJob?.cancel()
        vwapJob = lifecycleScope.launch {
            while (isActive) {
                runCatching {
                    val vwapSymbols = db.dao().active()
                        .filter { it.targetPrice <= 0.0 && isSupportedMarket(it.symbol) }
                        .map { it.symbol }
                        .distinct()
                    for (sym in vwapSymbols) {
                        val freshVwap = Feed.vwap(marketOf(sym))
                        if (freshVwap > 0.0) {
                            vwapCache[sym] = freshVwap
                            lastVwapFetchMs[sym] = System.currentTimeMillis()
                            // Re-evaluate latest tick against updated dynamic VWAP
                            val latestPrice = tickMutex.withLock { prev[sym] }
                            if (latestPrice != null && latestPrice > 0.0) {
                                onTick(sym, latestPrice)
                            }
                        }
                    }
                }
                delay(30_000)
            }
        }
    }

    private fun startSyncLoop() {
        syncJob?.cancel()
        syncJob = lifecycleScope.launch {
            delay(3000)
            SyncManager.syncNow(this@PriceMonitorService, db)
            while (isActive) {
                delay(20_000)
                SyncManager.syncNow(this@PriceMonitorService, db)
            }
        }
    }

    private fun startBybitTradeSyncLoop() {
        tradeSyncJob?.cancel()
        tradeSyncJob = lifecycleScope.launch {
            delay(2000)
            while (isActive) {
                if (BybitTradeSync.isEnabled(this@PriceMonitorService)) {
                    runCatching { BybitTradeSync.syncNow(this@PriceMonitorService, db) }
                    delay(6_000)
                } else {
                    delay(10_000)
                }
            }
        }
    }

    private fun startWebhookAlertLoop() {
        webhookJob?.cancel()
        webhookJob = lifecycleScope.launch {
            delay(500)
            while (isActive) {
                if (WebhookAlertClient.isEnabled(this@PriceMonitorService)) {
                    pollWebhookOnce()
                    delay(2_500)
                } else {
                    delay(2_000)
                }
            }
        }
    }

    private suspend fun pollWebhookOnce() {
        webhookMutex.withLock {
            if (!WebhookAlertClient.isEnabled(this@PriceMonitorService)) return
            val events = runCatching {
                WebhookAlertClient.pollNewAlerts(this@PriceMonitorService)
            }.getOrDefault(emptyList())
            for (ev in events) {
                val livePrice = if (ev.price > 0.0) {
                    ev.price
                } else {
                    tickMutex.withLock { prev[ev.symbol] } ?: 0.0
                }
                withContext(Dispatchers.Main) {
                    fireWebhookAlarm(ev, livePrice)
                }
            }
        }
    }

    private suspend fun getSessionVwap(symbol: String): Double {
        val now = System.currentTimeMillis()
        val cached = vwapCache[symbol] ?: 0.0
        val lastAt = lastVwapFetchMs[symbol] ?: 0L
        if (cached > 0.0 && now - lastAt < 30_000L) return cached

        val fresh = Feed.vwap(marketOf(symbol))
        if (fresh > 0.0) {
            vwapCache[symbol] = fresh
            lastVwapFetchMs[symbol] = now
            return fresh
        }
        return cached
    }

    /**
     * Watches closed candles for active alerts with candle conditions (RETEST, PINBAR, ENGULFING, ANY_TRIGGER).
     * Evaluates strictly on completed/closed candles to prevent repainting and false signals.
     */
    private fun startCandleWatcher() {
        candleJob?.cancel()
        candleJob = lifecycleScope.launch {
            while (isActive) {
                delay(12_000)
                candleMutex.withLock {
                    runCatching {
                        val activeAlerts = db.dao().active().filter { isSupportedMarket(it.symbol) }
                        val pairs = mutableSetOf<Pair<String, String>>()
                        for (a in activeAlerts) {
                            val conds = TriggerDetector.parseConditions(a.triggerCondition)
                                .filter { it != TriggerDetector.COND_CROSS }
                            if (conds.isEmpty()) continue
                            val tfs = TriggerDetector.parseTimeframes(a.timeframe)
                            for (tf in tfs) {
                                pairs.add(a.symbol to tf)
                            }
                        }
                        if (pairs.isEmpty()) return@runCatching

                        val firedInPass = mutableSetOf<Long>()

                        for ((symbol, tf) in pairs) {
                            val market = marketOf(symbol)
                            val candles = Feed.candles(market, interval = tf, limit = 60)
                            if (candles.size < 2) continue

                            val tfMinutes = tf.toLongOrNull() ?: 15L
                            val tfMs = tfMinutes * 60_000L
                            val now = System.currentTimeMillis()

                            // Pick the most recent candle whose full bar window has actually completed.
                            val closedIdx = candles.indexOfLast { (it.startMs + tfMs) <= now }
                            if (closedIdx < 0) continue

                            val closed = candles[closedIdx]
                            val prevCandle = candles.getOrNull(closedIdx - 1)
                            val prevPrevCandle = candles.getOrNull(closedIdx - 2)
                            val closedEndMs = closed.startMs + tfMs
                            val tfLabel = TriggerDetector.formatTimeframe(tf)

                            val symbolAlerts = activeAlerts.filter { it.symbol == symbol }
                            val needsVwap = symbolAlerts.any { it.targetPrice <= 0.0 }
                            val sessionVwap = if (needsVwap) getSessionVwap(symbol) else 0.0

                            for (a in symbolAlerts) {
                                if (a.id in firedInPass) continue

                                val alertTfs = TriggerDetector.parseTimeframes(a.timeframe)
                                if (tf !in alertTfs) continue

                                val alertConds = TriggerDetector.parseConditions(a.triggerCondition)
                                    .filter { it != TriggerDetector.COND_CROSS }
                                if (alertConds.isEmpty()) continue

                                if (now < a.snoozeUntilMs) continue
                                if (now - a.lastFiredMs < 60_000L) continue
                                // Do not misfire on historical candles that already closed before the alert was created/updated.
                                if (a.updatedAtMs > 0L && closedEndMs <= a.updatedAtMs) continue

                                val key = a.id to tf
                                if (lastFiredCandleMs[key] == closed.startMs) continue

                                val isVwap = a.targetPrice <= 0.0
                                val effectiveTarget = if (isVwap) sessionVwap else a.targetPrice
                                if (effectiveTarget <= 0.0) continue

                                for (cond in alertConds) {
                                    val match = TriggerDetector.evaluate(
                                        condition = cond,
                                        candle = closed,
                                        prevCandle = prevCandle,
                                        targetPrice = effectiveTarget,
                                        prevPrevCandle = prevPrevCandle
                                    )
                                    if (match != null) {
                                        lastFiredCandleMs[key] = closed.startMs
                                        firedInPass += a.id
                                        db.dao().markFired(a.id, now)
                                        val vwapTag = if (isVwap) " at VWAP" else ""
                                        val descSuffix = if (isVwap) " (VWAP: $${fmtPrice(market, effectiveTarget)})" else ""
                                        fireAlarm(
                                            a = a,
                                            price = closed.close,
                                            resolvedTarget = effectiveTarget,
                                            isVwap = isVwap,
                                            triggerTitle = "${match.title}$vwapTag ($tfLabel)",
                                            triggerDesc = "${match.description}$descSuffix"
                                        )
                                        break
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    private suspend fun onTick(marketId: String, price: Double) {
        if (!price.isFinite() || price <= 0.0) return

        // Pre-warm VWAP outside tickMutex if any active VWAP alert lacks cached VWAP
        val activeForMarket = db.dao().active().filter { it.symbol == marketId }
        if (activeForMarket.any { it.targetPrice <= 0.0 } && (vwapCache[marketId] ?: 0.0) <= 0.0) {
            getSessionVwap(marketId)
        }

        tickMutex.withLock {
            val p = prev[marketId]
            prev[marketId] = price
            val now = System.currentTimeMillis()
            lastTick[marketId] = now
            if (p == null || p <= 0.0) return@withLock

            val currentAlerts = db.dao().active().filter { it.symbol == marketId }
            val activeIds = currentAlerts.map { it.id }.toSet()
            lastDiffPerAlert.keys.retainAll(activeIds)

            for (a in currentAlerts) {
                val trigConds = TriggerDetector.parseConditions(a.triggerCondition)
                if (TriggerDetector.COND_CROSS !in trigConds) continue
                if (now < a.snoozeUntilMs) continue
                if (now - a.lastFiredMs < 60_000L) continue

                val isVwap = a.targetPrice <= 0.0
                val targetP = if (isVwap) (vwapCache[marketId] ?: 0.0) else a.targetPrice
                if (targetP <= 0.0) continue

                val currDiff = price - targetP
                val prevEntry = lastDiffPerAlert[a.id]
                val prevDiff = if (prevEntry != null && prevEntry.first == a.updatedAtMs) {
                    prevEntry.second
                } else {
                    p - targetP
                }
                lastDiffPerAlert[a.id] = a.updatedAtMs to currDiff

                val crossed = (prevDiff > 0.0 && currDiff <= 0.0) || (prevDiff < 0.0 && currDiff >= 0.0)
                val touchedVwap = isVwap &&
                    abs(prevDiff) > targetP * 0.0005 &&
                    abs(currDiff) <= targetP * 0.0002

                if (crossed || touchedVwap) {
                    db.dao().markFired(a.id, now)
                    val m = marketOf(a.symbol)
                    val title = if (isVwap) "Price Touched VWAP" else "Price Crossed Target"
                    val desc = if (isVwap) {
                        "Live price reached dynamic VWAP ($${fmtPrice(m, targetP)})"
                    } else {
                        "Live price crossed $${fmtPrice(m, targetP)}"
                    }
                    fireAlarm(
                        a = a,
                        price = price,
                        resolvedTarget = targetP,
                        isVwap = isVwap,
                        triggerTitle = title,
                        triggerDesc = desc
                    )
                }
            }
        }
    }

    private fun fireAlarm(
        a: Alert,
        price: Double,
        resolvedTarget: Double = a.targetPrice,
        isVwap: Boolean = a.targetPrice <= 0.0,
        triggerTitle: String? = null,
        triggerDesc: String? = null
    ) {
        ensureAlertChannel(this)
        val m = marketOf(a.symbol)
        val full = Intent(this, AlarmActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            putExtra("alertId", a.id)
            putExtra("oneShot", a.oneShot)
            putExtra("symbol", m.id)
            putExtra("target", resolvedTarget)
            putExtra("isVwap", isVwap)
            putExtra("price", price)
            putExtra("ringtone", a.ringtoneUri)
            putExtra("alertType", a.alertType)
            putExtra("triggerTitle", triggerTitle)
            putExtra("triggerDesc", triggerDesc)
            putExtra("triggerCondition", a.triggerCondition)
            putExtra("timeframe", a.timeframe)
        }
        val pi = PendingIntent.getActivity(
            this, a.id.toInt(), full,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val sound = SoundSettings.resolveEffectiveUri(this, a.ringtoneUri, a.alertType)
            ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM)

        val notifTitle = if (triggerTitle != null) {
            "${m.id} • $triggerTitle"
        } else {
            "${m.id} crossed $${fmtPrice(m, resolvedTarget)}"
        }

        val notifText = if (triggerDesc != null) {
            "$triggerDesc • Now $${fmtPrice(m, price)}"
        } else {
            "Now $${fmtPrice(m, price)} • Tap to open"
        }

        val notif = NotificationCompat.Builder(this, ALERT_CHANNEL)
            .setSmallIcon(android.R.drawable.stat_sys_warning)
            .setContentTitle(notifTitle)
            .setContentText(notifText)
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setCategory(NotificationCompat.CATEGORY_ALARM)
            .setFullScreenIntent(pi, true)
            .setContentIntent(pi)
            .setAutoCancel(true)
            .setSound(sound)
            .setVibrate(longArrayOf(0, 500, 250, 500))
            .build()
        getSystemService(NotificationManager::class.java).notify(a.id.toInt(), notif)
        // Works when app is in foreground; the full-screen notification covers background/lock.
        runCatching { startActivity(full) }
    }

    private fun fireWebhookAlarm(
        event: WebhookAlertClient.WebhookAlertEvent,
        resolvedPrice: Double
    ) {
        ensureAlertChannel(this)
        val m = marketOf(event.symbol)
        val notifId = 100_000 + ((event.id.hashCode() and 0x7FFF) % 50_000)
        val title = "Chart Webhook • ${event.alertType}"
        val desc = event.rawMessage

        val full = Intent(this, AlarmActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            putExtra("alertId", 0L)
            putExtra("oneShot", true)
            putExtra("isWebhook", true)
            putExtra("symbol", m.id)
            putExtra("target", resolvedPrice)
            putExtra("isVwap", false)
            putExtra("price", resolvedPrice)
            putExtra("ringtone", null as String?)
            putExtra("alertType", event.alertType)
            putExtra("triggerTitle", title)
            putExtra("triggerDesc", desc)
        }
        val pi = PendingIntent.getActivity(
            this, notifId, full,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val sound = SoundSettings.resolveEffectiveUri(this, null, event.alertType)
            ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM)

        val priceSuffix = if (resolvedPrice > 0.0) " • $${fmtPrice(m, resolvedPrice)}" else ""
        val notif = NotificationCompat.Builder(this, ALERT_CHANNEL)
            .setSmallIcon(android.R.drawable.stat_sys_warning)
            .setContentTitle("${m.id} • $title")
            .setContentText("$desc$priceSuffix")
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setCategory(NotificationCompat.CATEGORY_ALARM)
            .setFullScreenIntent(pi, true)
            .setContentIntent(pi)
            .setAutoCancel(true)
            .setSound(sound)
            .setVibrate(longArrayOf(0, 500, 250, 500))
            .build()
        getSystemService(NotificationManager::class.java).notify(notifId, notif)
        runCatching { startActivity(full) }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        if (intent?.action == ACTION_POLL_WEBHOOK) {
            lifecycleScope.launch { pollWebhookOnce() }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        runCatching { ws?.cancel() }
        watchJob?.cancel()
        pollJob?.cancel()
        candleJob?.cancel()
        vwapJob?.cancel()
        syncJob?.cancel()
        tradeSyncJob?.cancel()
        webhookJob?.cancel()
        runCatching { if (wakeLock?.isHeld == true) wakeLock?.release() }
        super.onDestroy()
    }

    companion object {
        const val ALERT_CHANNEL = "btc_alerts"
        const val ACTION_POLL_WEBHOOK = "com.btcusd.alerts.ACTION_POLL_WEBHOOK"

        fun triggerWebhookPoll(ctx: android.content.Context) {
            val svc = Intent(ctx, PriceMonitorService::class.java).setAction(ACTION_POLL_WEBHOOK)
            runCatching {
                if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(svc) else ctx.startService(svc)
            }
        }

        fun ensureAlertChannel(ctx: android.content.Context) {
            if (Build.VERSION.SDK_INT >= 26) {
                ctx.getSystemService(NotificationManager::class.java).createNotificationChannel(
                    NotificationChannel(ALERT_CHANNEL, "Price alerts", NotificationManager.IMPORTANCE_HIGH).apply {
                        lockscreenVisibility = Notification.VISIBILITY_PUBLIC
                        enableVibration(true)
                    }
                )
            }
        }
    }
}

package com.btcusd.alerts.data

import java.util.Calendar
import java.util.TimeZone

/** Unified quote and candle provider for all supported markets. */
object Feed {
    data class Quote(val last: Double, val absChange: Double, val chgPct: Double)

    suspend fun quote(m: Market): Quote? = when (val k = m.kind) {
        is Market.Kind.BybitInverse -> BybitApi.tickerFor(k.symbol)?.let {
            Quote(it.lastPrice, it.lastPrice - it.prev24h, it.price24hPcnt * 100)
        }
        is Market.Kind.Delta -> DeltaApi.ticker(k.symbol)?.let {
            Quote(it.last, it.last * it.chgPct / 100, it.chgPct)
        }
        is Market.Kind.Swissquote -> {
            val spot = SwissquoteApi.spot(k.pair) ?: return null
            // Swissquote quotes carry no day stats -> 24h change proxied from Delta symbol.
            val pct = DeltaApi.ticker(k.proxyDeltaSymbol)?.chgPct ?: 0.0
            Quote(spot.mid, spot.mid * pct / 100, pct)
        }
    }

    suspend fun candles(m: Market, interval: String = "15", limit: Int = 100): List<BybitApi.Candle> =
        when (val k = m.kind) {
            is Market.Kind.BybitInverse -> BybitApi.klinesFor(k.symbol, interval, limit)
            is Market.Kind.Delta -> DeltaApi.klines(k.symbol, interval, limit)
            is Market.Kind.Swissquote -> DeltaApi.klines(k.proxyDeltaSymbol, interval, limit)
        }

    /**
     * Computes daily UTC session VWAP from candles anchored to 00:00 UTC.
     * Falls back to recent candles only during the first 2 bars of a new UTC session.
     */
    fun calculateVwap(candles: List<BybitApi.Candle>, nowMs: Long = System.currentTimeMillis()): Double {
        if (candles.isEmpty()) return 0.0
        val cal = Calendar.getInstance(TimeZone.getTimeZone("UTC")).apply {
            timeInMillis = nowMs
            set(Calendar.HOUR_OF_DAY, 0)
            set(Calendar.MINUTE, 0)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }
        val sodMs = cal.timeInMillis
        var sessionCandles = candles.filter { it.startMs >= sodMs }
        if (sessionCandles.size < 2) {
            sessionCandles = if (candles.size >= 24) candles.takeLast(24) else candles
        }
        var totalVp = 0.0
        var totalVol = 0.0
        var totalTp = 0.0
        for (c in sessionCandles) {
            val tp = (c.high + c.low + c.close) / 3.0
            totalTp += tp
            if (c.volume > 0.0) {
                totalVp += tp * c.volume
                totalVol += c.volume
            }
        }
        return when {
            totalVol > 0.0 -> totalVp / totalVol
            sessionCandles.isNotEmpty() -> totalTp / sessionCandles.size
            else -> candles.last().close
        }
    }

    /** Fetches full-day 15m candles (100 bars = 25h) to compute consistent UTC session VWAP. */
    suspend fun vwap(m: Market): Double {
        val cdls = candles(m, interval = "15", limit = 100)
        return calculateVwap(cdls)
    }
}

package com.btcusd.alerts.data

import org.junit.Assert.assertEquals
import org.junit.Test

class FeedVwapTest {

    @Test
    fun testCalculateVwapWeightsByUtcSessionVolume() {
        // 2026-12-01T00:00:00Z = 1796083200000L
        val sodUtc = 1796083200000L
        val candles = listOf(
            // Yesterday's candle (must be excluded from today's session VWAP)
            BybitApi.Candle(sodUtc - 900_000L, 50000.0, 50000.0, 50000.0, 50000.0, 99999.0),
            // Today candle 1: tp = (60300+59700+60000)/3 = 60000, vol = 100
            BybitApi.Candle(sodUtc, 59800.0, 60300.0, 59700.0, 60000.0, 100.0),
            // Today candle 2: tp = (61200+60600+60900)/3 = 60900, vol = 300
            BybitApi.Candle(sodUtc + 900_000L, 60600.0, 61200.0, 60600.0, 60900.0, 300.0)
        )
        // Weighted VWAP = (60000*100 + 60900*300) / 400 = 60675.0
        val vwap = Feed.calculateVwap(candles, nowMs = sodUtc + 1800_000L)
        assertEquals(60675.0, vwap, 0.01)
    }

    @Test
    fun testCalculateVwapZeroVolumeFallback() {
        val sodUtc = 1796083200000L
        val candles = listOf(
            BybitApi.Candle(sodUtc, 80.0, 82.0, 78.0, 80.0, 0.0),
            BybitApi.Candle(sodUtc + 900_000L, 84.0, 86.0, 82.0, 84.0, 0.0)
        )
        val vwap = Feed.calculateVwap(candles, nowMs = sodUtc + 1800_000L)
        assertEquals(82.0, vwap, 0.01)
    }
}

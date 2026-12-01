package com.btcusd.alerts.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TriggerDetectorTest {

    @Test
    fun testBullishPinBarHammer() {
        val target = 95000.0
        val candle = BybitApi.Candle(
            startMs = 1700000000000L,
            open = 95200.0,
            high = 95280.0,
            low = 94920.0,
            close = 95250.0
        )

        val match = TriggerDetector.checkPinBar(candle, target)
        assertNotNull("Should detect bullish pin bar", match)
        assertTrue(match!!.isBullish)
        assertTrue(match.title.contains("Bullish Pin Bar"))
    }

    @Test
    fun testBearishPinBarShootingStar() {
        val target = 95000.0
        val candle = BybitApi.Candle(
            startMs = 1700000000000L,
            open = 94800.0,
            high = 95180.0,
            low = 94720.0,
            close = 94750.0
        )

        val match = TriggerDetector.checkPinBar(candle, target)
        assertNotNull("Should detect bearish pin bar", match)
        assertFalse(match!!.isBullish)
        assertTrue(match.title.contains("Bearish Pin Bar"))
    }

    @Test
    fun testBullishEngulfing() {
        val target = 95000.0
        val prev = BybitApi.Candle(
            startMs = 1700000000000L,
            open = 95100.0,
            high = 95120.0,
            low = 95000.0,
            close = 95020.0
        )
        val curr = BybitApi.Candle(
            startMs = 1700000900000L,
            open = 95000.0,
            high = 95220.0,
            low = 94980.0,
            close = 95180.0
        )

        val match = TriggerDetector.checkEngulfing(curr, prev, target)
        assertNotNull("Should detect bullish engulfing", match)
        assertTrue(match!!.isBullish)
        assertEquals("Bullish Engulfing", match.title)
    }

    @Test
    fun testBearishEngulfing() {
        val target = 95000.0
        val prev = BybitApi.Candle(
            startMs = 1700000000000L,
            open = 94900.0,
            high = 95020.0,
            low = 94880.0,
            close = 94990.0
        )
        val curr = BybitApi.Candle(
            startMs = 1700000900000L,
            open = 95010.0,
            high = 95030.0,
            low = 94800.0,
            close = 94820.0
        )

        val match = TriggerDetector.evaluate(TriggerDetector.COND_ENGULF_BEAR, curr, prev, target)
        assertNotNull("Should detect bearish engulfing", match)
        assertFalse(match!!.isBullish)
        assertEquals("Bearish Engulfing", match.title)
    }

    @Test
    fun testLevelRetestSupportBounce() {
        val target = 95000.0
        val prev = BybitApi.Candle(
            startMs = 1699999100000L,
            open = 95150.0,
            high = 95220.0,
            low = 95080.0,
            close = 95100.0
        )
        val candle = BybitApi.Candle(
            startMs = 1700000000000L,
            open = 95100.0,
            high = 95200.0,
            low = 94990.0,
            close = 95160.0
        )

        val match = TriggerDetector.evaluate(TriggerDetector.COND_RETEST_BOUNCE, candle, prev, target)
        assertNotNull("Should detect support retest bounce", match)
        assertTrue(match!!.isBullish)
        assertTrue(match.title.contains("Support Retest"))
    }

    @Test
    fun testLevelRetestResistanceRejection() {
        val target = 95000.0
        val prev = BybitApi.Candle(
            startMs = 1699999100000L,
            open = 94750.0,
            high = 94880.0,
            low = 94700.0,
            close = 94850.0
        )
        val candle = BybitApi.Candle(
            startMs = 1700000000000L,
            open = 94850.0,
            high = 95020.0,
            low = 94740.0,
            close = 94780.0
        )

        val match = TriggerDetector.evaluate(TriggerDetector.COND_RETEST_REJECT, candle, prev, target)
        assertNotNull("Should detect resistance retest rejection", match)
        assertFalse(match!!.isBullish)
        assertTrue(match.title.contains("Resistance Retest"))
    }

    @Test
    fun testRetestRejectsInitialBreakoutFromBelow() {
        val target = 95000.0
        val prev = BybitApi.Candle(1699999100000L, 94400.0, 94600.0, 94350.0, 94550.0)
        // Straight upward breakout candle rallying from 94550 through 95000 to 95250
        val breakout = BybitApi.Candle(1700000000000L, 94550.0, 95280.0, 94520.0, 95250.0)

        assertNull("Breakout must NOT fire RETEST_BOUNCE", TriggerDetector.evaluate(TriggerDetector.COND_RETEST_BOUNCE, breakout, prev, target))
        assertNull("Breakout must NOT fire RETEST_REJECT", TriggerDetector.evaluate(TriggerDetector.COND_RETEST_REJECT, breakout, prev, target))
        assertNull("Breakout must NOT fire RETEST", TriggerDetector.evaluate(TriggerDetector.COND_RETEST, breakout, prev, target))
    }

    @Test
    fun testRetestRejectsInitialBreakdownFromAbove() {
        val target = 95000.0
        val prev = BybitApi.Candle(1699999100000L, 95600.0, 95650.0, 95400.0, 95450.0)
        // Straight downward breakdown candle crashing from 95450 through 95000 to 94700
        val breakdown = BybitApi.Candle(1700000000000L, 95450.0, 95480.0, 94680.0, 94700.0)

        assertNull("Breakdown must NOT fire RETEST_BOUNCE", TriggerDetector.evaluate(TriggerDetector.COND_RETEST_BOUNCE, breakdown, prev, target))
        assertNull("Breakdown must NOT fire RETEST_REJECT", TriggerDetector.evaluate(TriggerDetector.COND_RETEST_REJECT, breakdown, prev, target))
        assertNull("Breakdown must NOT fire RETEST", TriggerDetector.evaluate(TriggerDetector.COND_RETEST, breakdown, prev, target))
    }

    @Test
    fun testRetestDirectionIsolationAndNoGenericFallback() {
        val target = 95000.0
        val prevAbove = BybitApi.Candle(1699999100000L, 95200.0, 95250.0, 95050.0, 95100.0)
        // Price tests support and bounces -> must NOT fire RETEST_REJECT
        val bounce = BybitApi.Candle(1700000000000L, 95100.0, 95240.0, 94980.0, 95210.0)
        assertNull(TriggerDetector.evaluate(TriggerDetector.COND_RETEST_REJECT, bounce, prevAbove, target))

        // Price tests support and closes weak red right near the bottom -> must NOT fall back to generic match
        val weakHold = BybitApi.Candle(1700000000000L, 95120.0, 95150.0, 95000.0, 95015.0)
        assertNull(TriggerDetector.evaluate(TriggerDetector.COND_RETEST, weakHold, prevAbove, target))
        assertNull(TriggerDetector.evaluate(TriggerDetector.COND_RETEST_BOUNCE, weakHold, prevAbove, target))
    }

    @Test
    fun testRetestRejectsDeadFlatChop() {
        val target = 95000.0
        val prev = BybitApi.Candle(1699999100000L, 95010.0, 95020.0, 94995.0, 95005.0)
        // Range is only 20 (0.021% < 0.04% minimum threshold)
        val tiny = BybitApi.Candle(1700000000000L, 95005.0, 95020.0, 95000.0, 95018.0)

        assertNull("Tiny noise chop must not trigger retest", TriggerDetector.evaluate(TriggerDetector.COND_RETEST_BOUNCE, tiny, prev, target))
    }

    @Test
    fun testTwoCandleSupportRetestConfirmation() {
        val target = 95000.0
        val prevPrev = BybitApi.Candle(1699998200000L, 95200.0, 95250.0, 95080.0, 95120.0)
        // prev dips to support and holds neutrally near bottom (so prev itself didn't trigger single-bar bounce)
        val prevTouch = BybitApi.Candle(1699999100000L, 95120.0, 95130.0, 94990.0, 95025.0)
        // curr doesn't dip all the way back to 95000, but confirms bounce above prev.high
        val confirm = BybitApi.Candle(1700000000000L, 95030.0, 95260.0, 95015.0, 95240.0)

        val match = TriggerDetector.evaluate(
            TriggerDetector.COND_RETEST_BOUNCE,
            confirm,
            prevTouch,
            target,
            prevPrevCandle = prevPrev
        )
        assertNotNull("2-bar retest confirmation should trigger", match)
        assertTrue(match!!.isBullish)
    }

    @Test
    fun testTwoCandleResistanceRetestConfirmation() {
        val target = 95000.0
        val prevPrev = BybitApi.Candle(1699998200000L, 94800.0, 94900.0, 94750.0, 94880.0)
        // prev spikes to resistance and holds weakly near high (didn't trigger single-bar reject)
        val prevTouch = BybitApi.Candle(1699999100000L, 94880.0, 95010.0, 94870.0, 94975.0)
        // curr breaks below prev.low confirming resistance rejection
        val confirm = BybitApi.Candle(1700000000000L, 94970.0, 94985.0, 94750.0, 94780.0)

        val match = TriggerDetector.evaluate(
            TriggerDetector.COND_RETEST_REJECT,
            confirm,
            prevTouch,
            target,
            prevPrevCandle = prevPrev
        )
        assertNotNull("2-bar resistance retest confirmation should trigger", match)
        assertFalse(match!!.isBullish)
    }

    @Test
    fun testAnyTriggerMatchesPinBarOrEngulfing() {
        val target = 95000.0
        val hammer = BybitApi.Candle(
            startMs = 1700000000000L,
            open = 95200.0,
            high = 95280.0,
            low = 94920.0,
            close = 95250.0
        )
        val match = TriggerDetector.evaluate(TriggerDetector.COND_ANY_TRIGGER, hammer, null, target)
        assertNotNull("ANY_TRIGGER should match pin bar", match)
        assertTrue(match!!.title.contains("Pin Bar"))
    }

    @Test
    fun testZeroTargetNeverMatches() {
        val candle = BybitApi.Candle(1700000000000L, 95200.0, 95280.0, 94920.0, 95250.0)
        assertNull(TriggerDetector.evaluate(TriggerDetector.COND_PINBAR_BULL, candle, null, 0.0))
        assertNull(TriggerDetector.evaluate(TriggerDetector.COND_RETEST_BOUNCE, candle, null, -1.0))
        assertFalse(TriggerDetector.testsLevel(candle, 0.0))
    }

    @Test
    fun testNormalCandleDoesNotTrigger() {
        val target = 95000.0
        val candle = BybitApi.Candle(
            startMs = 1700000000000L,
            open = 96000.0,
            high = 96200.0,
            low = 95900.0,
            close = 96100.0
        )

        val match = TriggerDetector.evaluate(TriggerDetector.COND_PINBAR, candle, null, target)
        assertNull("Should not match pin bar when away from level", match)
    }

    @Test
    fun testMultiConditionAndTimeframeHelpers() {
        val conds = TriggerDetector.parseConditions("PINBAR_BULL, ENGULF_BULL , RETEST_BOUNCE")
        assertEquals(listOf("PINBAR_BULL", "ENGULF_BULL", "RETEST_BOUNCE"), conds)

        val tfs = TriggerDetector.parseTimeframes("5, 15, 60")
        assertEquals(listOf("5", "15", "60"), tfs)
        assertEquals("5m", TriggerDetector.formatTimeframe("5"))
        assertEquals("15m", TriggerDetector.formatTimeframe("15"))
        assertEquals("1h", TriggerDetector.formatTimeframe("60"))
        assertEquals("4h", TriggerDetector.formatTimeframe("240"))
    }
}

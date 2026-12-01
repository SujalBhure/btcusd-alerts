package com.btcusd.alerts.data

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Technical analysis pattern & entry trigger detection on closed candles:
 * - Pin Bar (Bullish Hammer / Bearish Shooting Star): Long rejection wick (>= 55% of range) at the level
 * - Engulfing Bar (Bullish / Bearish): Directional body engulfing prior opposite candle at the level
 * - Level Retest (Support Bounce / Resistance Rejection): True directional pullback & hold at the level
 *   (supports both single-candle rejections and 2-bar touch-and-confirm setups; rejects initial breakouts/breakdowns)
 * - Any Trigger: Evaluates Pin Bar, Engulfing, or Retest at the level
 */
object TriggerDetector {

    const val COND_CROSS = "CROSS"
    const val COND_RETEST = "RETEST"
    const val COND_RETEST_BOUNCE = "RETEST_BOUNCE"
    const val COND_RETEST_REJECT = "RETEST_REJECT"
    const val COND_PINBAR = "PINBAR"
    const val COND_PINBAR_BULL = "PINBAR_BULL"
    const val COND_PINBAR_BEAR = "PINBAR_BEAR"
    const val COND_ENGULFING = "ENGULFING"
    const val COND_ENGULF_BULL = "ENGULF_BULL"
    const val COND_ENGULF_BEAR = "ENGULF_BEAR"
    const val COND_ANY_TRIGGER = "ANY_TRIGGER"

    private const val LEVEL_ZONE_TOL = 0.002       // 0.20% zone for Pin Bar / Engulfing / approach side
    private const val RETEST_TOUCH_TOL = 0.0015    // 0.15% touch distance to qualify as testing the level
    private const val RETEST_OPEN_TOL = 0.001      // 0.10% gap/open leeway around level
    private const val RETEST_HOLD_TOL = 0.0005     // 0.05% close hold tolerance for 2-bar neutral touch
    private const val MIN_CANDLE_RANGE_PCT = 0.0004 // 0.04% minimum candle range to ignore flat chop

    data class TriggerMatch(
        val title: String,        // e.g. "Bullish Pin Bar (Hammer)", "Support Retest & Bounce"
        val description: String,  // Human-readable explanation shown in notification & alarm UI
        val isBullish: Boolean
    )

    fun parseConditions(raw: String?): List<String> =
        (raw ?: COND_CROSS)
            .split(",")
            .map { it.trim().uppercase() }
            .filter { it.isNotEmpty() }
            .distinct()
            .ifEmpty { listOf(COND_CROSS) }

    fun parseTimeframes(raw: String?): List<String> =
        (raw ?: "15")
            .split(",")
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
            .ifEmpty { listOf("15") }

    fun formatTimeframe(tf: String): String {
        val mins = tf.toIntOrNull() ?: return tf
        return when {
            mins < 60 -> "${mins}m"
            mins % 1440 == 0 -> "${mins / 1440}d"
            else -> "${mins / 60}h"
        }
    }

    /**
     * Checks if a candle's price range [low, high] reached/tested the target price
     * within the given relative tolerance. Returns false if target <= 0.
     */
    fun testsLevel(c: BybitApi.Candle, target: Double, tolerance: Double = LEVEL_ZONE_TOL): Boolean {
        if (target <= 0.0) return false
        val minTarget = target * (1.0 - tolerance)
        val maxTarget = target * (1.0 + tolerance)
        return c.high >= minTarget && c.low <= maxTarget
    }

    /**
     * Detects Pin Bar (Hammer or Shooting Star) testing the target level.
     * Rejection shadow must be >= 55% of total candle range with small body (<= 35%).
     * specific: "BULL" for hammer only, "BEAR" for shooting star only, null for either.
     */
    fun checkPinBar(c: BybitApi.Candle, target: Double, specific: String? = null): TriggerMatch? {
        if (target <= 0.0) return null
        val totalRange = c.high - c.low
        if (totalRange <= 0.0 || totalRange < target * 0.0003) return null
        if (!testsLevel(c, target)) return null

        val body = abs(c.close - c.open)
        val upperShadow = c.high - max(c.open, c.close)
        val lowerShadow = min(c.open, c.close) - c.low

        // Bullish Pin Bar (Hammer) - long lower wick rejecting lower prices
        if (lowerShadow >= 0.55 * totalRange && body <= 0.35 * totalRange && upperShadow <= 0.25 * totalRange) {
            if (specific == "BEAR") return null
            return TriggerMatch(
                title = "Bullish Pin Bar (Hammer)",
                description = "Long lower rejection wick (${(lowerShadow / totalRange * 100).toInt()}%) tested level",
                isBullish = true
            )
        }

        // Bearish Pin Bar (Shooting Star) - long upper wick rejecting higher prices
        if (upperShadow >= 0.55 * totalRange && body <= 0.35 * totalRange && lowerShadow <= 0.25 * totalRange) {
            if (specific == "BULL") return null
            return TriggerMatch(
                title = "Bearish Pin Bar (Shooting Star)",
                description = "Long upper rejection wick (${(upperShadow / totalRange * 100).toInt()}%) tested level",
                isBullish = false
            )
        }

        return null
    }

    /**
     * Detects Bullish or Bearish Engulfing candle at the target level.
     * Requires a meaningful engulfing body (>= 30% of candle range and >= 95% of prior body).
     * specific: "BULL" for bullish engulfing only, "BEAR" for bearish engulfing only, null for either.
     */
    fun checkEngulfing(
        c: BybitApi.Candle,
        prev: BybitApi.Candle?,
        target: Double,
        specific: String? = null
    ): TriggerMatch? {
        if (prev == null || target <= 0.0) return null
        if (!testsLevel(c, target) && !testsLevel(prev, target)) return null

        val totalRange = c.high - c.low
        if (totalRange <= 0.0 || totalRange < target * 0.0003) return null

        val currBody = abs(c.close - c.open)
        val prevBody = abs(prev.close - prev.open)
        if (currBody <= 0.0 || prevBody <= 0.0) return null
        if (currBody < prevBody * 0.95 || currBody < totalRange * 0.30) return null

        val prevBearish = prev.close < prev.open
        val currBullish = c.close > c.open
        if (prevBearish && currBullish) {
            if (c.close >= prev.open * 0.999 && c.open <= prev.close * 1.001 && c.close > target * 0.997) {
                if (specific == "BEAR") return null
                return TriggerMatch(
                    title = "Bullish Engulfing",
                    description = "Bullish body fully engulfed prior red candle at level",
                    isBullish = true
                )
            }
        }

        val prevBullish = prev.close > prev.open
        val currBearish = c.close < c.open
        if (prevBullish && currBearish) {
            if (c.close <= prev.open * 1.001 && c.open >= prev.close * 0.999 && c.close < target * 1.003) {
                if (specific == "BULL") return null
                return TriggerMatch(
                    title = "Bearish Engulfing",
                    description = "Bearish body fully engulfed prior green candle at level",
                    isBullish = false
                )
            }
        }

        return null
    }

    /**
     * Evaluates single-candle directional retest:
     * - Support Bounce: approached from above, dipped into support zone, closed holding above with bounce
     * - Resistance Rejection: approached from below, spiked into resistance zone, closed holding below with rejection
     * Never falls back to an unconfirmed generic match.
     */
    private fun checkSingleCandleRetest(
        c: BybitApi.Candle,
        prev: BybitApi.Candle?,
        target: Double,
        specific: String?
    ): TriggerMatch? {
        if (target <= 0.0) return null
        val totalRange = c.high - c.low
        if (totalRange <= 0.0 || totalRange < target * MIN_CANDLE_RANGE_PCT) return null

        // 1. Support Retest & Bounce (price came from above, dipped into support, closed strictly above target)
        if (specific != "BEAR") {
            val fromAbove = (c.open >= target * (1.0 - RETEST_OPEN_TOL) && (prev == null || prev.close >= target * (1.0 - RETEST_OPEN_TOL))) ||
                (prev != null && prev.close > target && c.open >= target * (1.0 - RETEST_OPEN_TOL))
            val touchedSupport = c.low <= target * (1.0 + RETEST_TOUCH_TOL)
            val closedAbove = c.close > target
            val closePos = (c.close - c.low) / totalRange
            val bounced = (c.close > c.open && closePos >= 0.45) || closePos >= 0.60

            if (fromAbove && touchedSupport && closedAbove && bounced) {
                return TriggerMatch(
                    title = "Support Retest & Bounce",
                    description = "Level retested from above; buyers defended and closed above support",
                    isBullish = true
                )
            }
        }

        // 2. Resistance Retest & Rejection (price came from below, spiked into resistance, closed strictly below target)
        if (specific != "BULL") {
            val fromBelow = (c.open <= target * (1.0 + RETEST_OPEN_TOL) && (prev == null || prev.close <= target * (1.0 + RETEST_OPEN_TOL))) ||
                (prev != null && prev.close < target && c.open <= target * (1.0 + RETEST_OPEN_TOL))
            val touchedResistance = c.high >= target * (1.0 - RETEST_TOUCH_TOL)
            val closedBelow = c.close < target
            val closeFromHigh = (c.high - c.close) / totalRange
            val rejected = (c.close < c.open && closeFromHigh >= 0.45) || closeFromHigh >= 0.60

            if (fromBelow && touchedResistance && closedBelow && rejected) {
                return TriggerMatch(
                    title = "Resistance Retest & Rejection",
                    description = "Level retested from below; sellers rejected and closed below resistance",
                    isBullish = false
                )
            }
        }

        return null
    }

    /**
     * Detects Level Retest (1-candle bounce/rejection or 2-candle touch-and-confirm):
     * - Rejects straight breakouts/breakdowns that merely sliced through the level.
     * - Rejects tiny dead-flat chop candles.
     * - Strictly respects specific = "BULL" (Bounce) or "BEAR" (Rejection).
     */
    fun checkRetest(
        c: BybitApi.Candle,
        target: Double,
        specific: String? = null,
        prev: BybitApi.Candle? = null,
        prevPrev: BybitApi.Candle? = null
    ): TriggerMatch? {
        if (target <= 0.0) return null

        // 1. Direct single-candle confirmed retest
        checkSingleCandleRetest(c, prev, target, specific)?.let { return it }

        // 2. Two-candle retest: prev touched and held level without confirming; c confirms continuation
        if (prev == null) return null
        val currRange = c.high - c.low
        if (currRange < target * MIN_CANDLE_RANGE_PCT) return null

        // Only evaluate 2-candle continuation if prev itself did not already trigger single-candle retest
        val prevAlreadyTriggered = checkSingleCandleRetest(prev, prevPrev, target, specific) != null
        if (prevAlreadyTriggered) return null

        if (specific != "BEAR") {
            val prevFromAbove = prev.open >= target * (1.0 - LEVEL_ZONE_TOL) ||
                (prevPrev != null && prevPrev.close >= target * (1.0 - LEVEL_ZONE_TOL))
            val prevTouchedSupport = prev.low <= target * (1.0 + RETEST_TOUCH_TOL)
            val prevHeldSupport = prev.close >= target * (1.0 - RETEST_HOLD_TOL)
            val currConfirmedBounce = c.close > c.open &&
                c.close > target &&
                c.close > prev.high &&
                c.low >= min(prev.low, target * 0.997)

            if (prevFromAbove && prevTouchedSupport && prevHeldSupport && currConfirmedBounce) {
                return TriggerMatch(
                    title = "Support Retest & Bounce",
                    description = "2-bar support retest held level and broke above prior candle high",
                    isBullish = true
                )
            }
        }

        if (specific != "BULL") {
            val prevFromBelow = prev.open <= target * (1.0 + LEVEL_ZONE_TOL) ||
                (prevPrev != null && prevPrev.close <= target * (1.0 + LEVEL_ZONE_TOL))
            val prevTouchedResistance = prev.high >= target * (1.0 - RETEST_TOUCH_TOL)
            val prevHeldResistance = prev.close <= target * (1.0 + RETEST_HOLD_TOL)
            val currConfirmedReject = c.close < c.open &&
                c.close < target &&
                c.close < prev.low &&
                c.high <= max(prev.high, target * 1.003)

            if (prevFromBelow && prevTouchedResistance && prevHeldResistance && currConfirmedReject) {
                return TriggerMatch(
                    title = "Resistance Retest & Rejection",
                    description = "2-bar resistance retest held level and broke below prior candle low",
                    isBullish = false
                )
            }
        }

        return null
    }

    /**
     * Evaluates whether closed candle(s) match the alert's trigger condition.
     */
    fun evaluate(
        condition: String,
        candle: BybitApi.Candle,
        prevCandle: BybitApi.Candle?,
        targetPrice: Double,
        prevPrevCandle: BybitApi.Candle? = null
    ): TriggerMatch? {
        if (targetPrice <= 0.0) return null
        val c = condition.uppercase()
        return when (c) {
            COND_PINBAR -> checkPinBar(candle, targetPrice)
            COND_PINBAR_BULL -> checkPinBar(candle, targetPrice, specific = "BULL")
            COND_PINBAR_BEAR -> checkPinBar(candle, targetPrice, specific = "BEAR")
            COND_ENGULFING -> checkEngulfing(candle, prevCandle, targetPrice)
            COND_ENGULF_BULL -> checkEngulfing(candle, prevCandle, targetPrice, specific = "BULL")
            COND_ENGULF_BEAR -> checkEngulfing(candle, prevCandle, targetPrice, specific = "BEAR")
            COND_RETEST -> checkRetest(candle, targetPrice, specific = null, prev = prevCandle, prevPrev = prevPrevCandle)
            COND_RETEST_BOUNCE -> checkRetest(candle, targetPrice, specific = "BULL", prev = prevCandle, prevPrev = prevPrevCandle)
            COND_RETEST_REJECT -> checkRetest(candle, targetPrice, specific = "BEAR", prev = prevCandle, prevPrev = prevPrevCandle)
            COND_ANY_TRIGGER -> {
                checkPinBar(candle, targetPrice)
                    ?: checkEngulfing(candle, prevCandle, targetPrice)
                    ?: checkRetest(candle, targetPrice, specific = null, prev = prevCandle, prevPrev = prevPrevCandle)
            }
            else -> null
        }
    }
}

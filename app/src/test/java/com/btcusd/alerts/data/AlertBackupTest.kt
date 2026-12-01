package com.btcusd.alerts.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AlertBackupTest {

    @Test
    fun testSerializeAndParseRoundTripPreservesVwapAndMultiConditions() {
        val original = listOf(
            Alert(
                symbol = "BTCUSD",
                targetPrice = -1.0,
                oneShot = false,
                active = true,
                alertType = "ENTRY",
                triggerCondition = "${TriggerDetector.COND_PINBAR_BULL},${TriggerDetector.COND_ENGULF_BULL}",
                timeframe = "5,15",
                syncId = "abc123",
                updatedAtMs = 1796083200000L
            ),
            Alert(
                symbol = "XAUUSD",
                targetPrice = 3645.5,
                oneShot = true,
                active = true,
                alertType = "TP",
                triggerCondition = TriggerDetector.COND_CROSS,
                timeframe = "15",
                syncId = "xyz789",
                updatedAtMs = 1796083200500L
            )
        )
        val json = AlertBackup.serialize(original)
        val parsed = AlertBackup.parse(json)
        assertEquals(2, parsed.size)
        assertEquals(-1.0, parsed[0].targetPrice, 0.0001)
        assertEquals("PINBAR_BULL,ENGULF_BULL", parsed[0].triggerCondition)
        assertEquals("5,15", parsed[0].timeframe)
        assertEquals("abc123", parsed[0].syncId)
        assertEquals(3645.5, parsed[1].targetPrice, 0.0001)
        assertEquals("XAUUSD", parsed[1].symbol)
    }

    @Test
    fun testParseSkipsRemovedUnsupportedMarkets() {
        val json = """
            {
              "version": 1,
              "alerts": [
                {"symbol": "USOIL", "targetPrice": 84.0, "syncId": "oil1"},
                {"symbol": "BTCUSD", "targetPrice": 60000.0, "syncId": "btc1"}
              ]
            }
        """.trimIndent()
        val parsed = AlertBackup.parse(json)
        assertEquals(1, parsed.size)
        assertTrue(parsed[0].symbol == "BTCUSD")
    }
}

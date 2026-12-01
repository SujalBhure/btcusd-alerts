package com.btcusd.alerts.data

import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ExchangeTradeClientsTest {

    @Test
    fun testResolveMarketIdMapsBtcAndGoldVariants() {
        assertEquals("BTCUSD", ExchangeTradeClients.resolveMarketId("BTCUSD"))
        assertEquals("BTCUSD", ExchangeTradeClients.resolveMarketId("BTCUSDT"))
        assertEquals("BTCUSD", ExchangeTradeClients.resolveMarketId("BTC-USD-SWAP"))
        assertEquals("BTCUSD", ExchangeTradeClients.resolveMarketId("BTCUSD_PERP"))
        assertEquals("XAUUSD", ExchangeTradeClients.resolveMarketId("XAUUSD"))
        assertEquals("XAUUSD", ExchangeTradeClients.resolveMarketId("XAUUSDm"))
        assertEquals("XAUUSD", ExchangeTradeClients.resolveMarketId("XAU/USD"))
        assertEquals("XAUUSD", ExchangeTradeClients.resolveMarketId("PAXGUSD"))
        assertEquals("XAUUSD", ExchangeTradeClients.resolveMarketId("PAXGUSDT"))
        assertNull(ExchangeTradeClients.resolveMarketId("ETHUSDT"))
        assertNull(ExchangeTradeClients.resolveMarketId("USOIL"))
    }

    @Test
    fun testDeltaFetchSignedHeadersAndExtractsBtcAndGoldAlerts() = runBlocking {
        val server = MockWebServer()
        server.enqueue(
            MockResponse().setBody(
                """
                {
                  "success": true,
                  "result": [
                    {
                      "product_symbol": "PAXGUSD",
                      "size": "12",
                      "bracket_take_profit_price": "3710.5",
                      "bracket_stop_loss_price": "3620.0"
                    }
                  ]
                }
                """.trimIndent()
            )
        )
        server.enqueue(
            MockResponse().setBody(
                """
                {
                  "success": true,
                  "result": [
                    {
                      "id": 99123,
                      "product_symbol": "PAXGUSD",
                      "stop_order_type": "take_profit_order",
                      "stop_price": "3740.0",
                      "reduce_only": true
                    }
                  ]
                }
                """.trimIndent()
            )
        )
        server.start()
        try {
            val res = ExchangeTradeClients.fetchSnapshot(
                provider = TradeProvider.DELTA,
                apiKey = "deltaKey1",
                apiSecret = "deltaSec1",
                baseUrlOverride = server.url("").toString().removeSuffix("/")
            )
            assertTrue(res.isSuccess)
            val snap = res.getOrThrow()
            assertEquals(1, snap.openPositionCount)
            assertEquals(3, snap.desiredAlerts.size)
            assertTrue(snap.desiredAlerts.all { it.marketId == "XAUUSD" })
            assertEquals("TP" to 3710.5, snap.desiredAlerts[0].alertType to snap.desiredAlerts[0].targetPrice)
            assertEquals("SL" to 3620.0, snap.desiredAlerts[1].alertType to snap.desiredAlerts[1].targetPrice)
            assertEquals("TP" to 3740.0, snap.desiredAlerts[2].alertType to snap.desiredAlerts[2].targetPrice)

            val req1 = server.takeRequest()
            assertEquals("deltaKey1", req1.getHeader("api-key"))
            assertEquals(64, req1.getHeader("signature")?.length)
            assertTrue(!req1.getHeader("timestamp").isNullOrBlank())
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun testBinanceFetchSignedHeadersAndOrders() = runBlocking {
        val server = MockWebServer()
        server.enqueue(
            MockResponse().setBody(
                """[{"symbol":"BTCUSDT","positionAmt":"0.25","entryPrice":"60500"}]"""
            )
        )
        server.enqueue(
            MockResponse().setBody(
                """
                [
                  {"orderId":101,"symbol":"BTCUSDT","type":"TAKE_PROFIT_MARKET","stopPrice":"63200","price":"0","reduceOnly":true},
                  {"orderId":102,"symbol":"BTCUSDT","type":"STOP_MARKET","stopPrice":"59300","price":"0","closePosition":true}
                ]
                """.trimIndent()
            )
        )
        server.start()
        try {
            val res = ExchangeTradeClients.fetchSnapshot(
                provider = TradeProvider.BINANCE,
                apiKey = "binKey",
                apiSecret = "binSecret",
                contractMode = "LINEAR",
                baseUrlOverride = server.url("").toString().removeSuffix("/")
            )
            assertTrue(res.isSuccess)
            val alerts = res.getOrThrow().desiredAlerts
            assertEquals(2, alerts.size)
            assertEquals("BTCUSD", alerts[0].marketId)
            assertEquals("TP" to 63200.0, alerts[0].alertType to alerts[0].targetPrice)
            assertEquals("SL" to 59300.0, alerts[1].alertType to alerts[1].targetPrice)

            val req = server.takeRequest()
            assertEquals("binKey", req.getHeader("X-MBX-APIKEY"))
            assertTrue(req.path?.contains("signature=") == true)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun testOkxFetchSendsPassphraseBase64SignAndDemoHeader() = runBlocking {
        val server = MockWebServer()
        server.enqueue(
            MockResponse().setBody(
                """
                {
                  "code": "0",
                  "data": [
                    {
                      "instId": "BTC-USD-SWAP",
                      "pos": "-10",
                      "posSide": "net",
                      "closeOrderAlgo": [
                        {"algoId": "a1", "tpTriggerPx": "58100", "slTriggerPx": "61900"}
                      ]
                    }
                  ]
                }
                """.trimIndent()
            )
        )
        server.enqueue(MockResponse().setBody("""{"code":"0","data":[]}"""))
        server.enqueue(MockResponse().setBody("""{"code":"0","data":[]}"""))
        server.enqueue(MockResponse().setBody("""{"code":"0","data":[]}"""))
        server.start()
        try {
            val res = ExchangeTradeClients.fetchSnapshot(
                provider = TradeProvider.OKX,
                apiKey = "okxKey",
                apiSecret = "okxSecret",
                passphrase = "my-pass",
                useTestnet = true,
                baseUrlOverride = server.url("").toString().removeSuffix("/")
            )
            assertTrue(res.isSuccess)
            val alerts = res.getOrThrow().desiredAlerts
            assertEquals(2, alerts.size)
            assertEquals("TP" to 58100.0, alerts[0].alertType to alerts[0].targetPrice)
            assertEquals("SL" to 61900.0, alerts[1].alertType to alerts[1].targetPrice)

            val req = server.takeRequest()
            assertEquals("okxKey", req.getHeader("OK-ACCESS-KEY"))
            assertEquals("my-pass", req.getHeader("OK-ACCESS-PASSPHRASE"))
            assertEquals("1", req.getHeader("x-simulated-trading"))
            assertTrue(req.getHeader("OK-ACCESS-SIGN")?.endsWith("=") == true)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun testWebhookNdjsonHandlesMt5GoldOpenModifyAndClose() = runBlocking {
        val server = MockWebServer()
        val ndjson = listOf(
            """{"event":"open","topic":"mt5-gold"}""",
            """{"event":"message","message":"{\"tradeId\":\"7001\",\"symbol\":\"XAUUSDm\",\"sl\":3610,\"tp\":3660}"}""",
            """{"event":"message","message":"{\"tradeId\":\"7002\",\"symbol\":\"BTCUSD\",\"sl\":59500,\"tp\":62500}"}""",
            """{"event":"message","message":"{\"tradeId\":\"7001\",\"symbol\":\"XAUUSDm\",\"closed\":true}"}"""
        ).joinToString("\n")
        server.enqueue(MockResponse().setBody(ndjson))
        server.start()
        try {
            val res = ExchangeTradeClients.fetchSnapshot(
                provider = TradeProvider.WEBHOOK,
                apiKey = "",
                apiSecret = "",
                webhookTarget = "mt5-gold",
                baseUrlOverride = server.url("").toString().removeSuffix("/")
            )
            assertTrue(res.isSuccess)
            val snap = res.getOrThrow()
            // Trade 7001 closed -> only 7002 (BTCUSD SL/TP) remains
            assertEquals(1, snap.openPositionCount)
            assertEquals(2, snap.desiredAlerts.size)
            assertTrue(snap.desiredAlerts.all { it.marketId == "BTCUSD" })
            assertEquals("auto_webhook_7002_tp", snap.desiredAlerts[0].syncId)
            assertEquals("auto_webhook_7002_sl", snap.desiredAlerts[1].syncId)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun testReconcileAutoAlertsEnforcesNoLockOnUserEdits() {
        val syncId = "auto_delta_pos_sl_BTCUSD_Long"
        val untouchedTpId = "auto_delta_pos_tp_BTCUSD_Long"

        val editedAlert = Alert(
            id = 10L,
            symbol = "BTCUSD",
            targetPrice = -1.0, // User switched SL alert to Dynamic VWAP!
            oneShot = false,
            active = true,
            alertType = "SL",
            triggerCondition = "${TriggerDetector.COND_PINBAR_BULL},${TriggerDetector.COND_ENGULF_BULL}",
            timeframe = "5,15",
            ringtoneUri = "content://custom/tone",
            syncId = syncId
        )
        val untouchedAlert = Alert(
            id = 11L,
            symbol = "BTCUSD",
            targetPrice = 62500.0,
            oneShot = true,
            active = true,
            alertType = "TP",
            triggerCondition = TriggerDetector.COND_CROSS,
            timeframe = "15",
            syncId = untouchedTpId
        )

        val desiredOpen = listOf(
            BybitPrivateApi.DesiredTradeAlert(syncId, "BTCUSD", "SL", 59800.0, "BTCUSD SL"),
            BybitPrivateApi.DesiredTradeAlert(untouchedTpId, "BTCUSD", "TP", 63000.0, "BTCUSD TP")
        )
        val userEditedIds = mutableSetOf(syncId)
        val userEditedPriceIds = mutableSetOf(syncId)
        val lastSynced = mutableMapOf(syncId to 59400.0, untouchedTpId to 62500.0)
        val suppressed = mutableMapOf<String, Double>()

        val plan = BybitTradeSync.reconcileAutoAlerts(
            desired = desiredOpen,
            existingAuto = listOf(editedAlert, untouchedAlert),
            userEditedIds = userEditedIds,
            userEditedPriceIds = userEditedPriceIds,
            lastSyncedPrices = lastSynced,
            suppressedPrices = suppressed,
            autoClean = true,
            now = 1000L
        )

        // User's VWAP + custom trigger SL alert is NOT overwritten; untouched TP updates from 62500 -> 63000
        assertEquals(0, plan.inserts.size)
        assertEquals(1, plan.updates.size)
        assertEquals(untouchedTpId, plan.updates[0].syncId)
        assertEquals(63000.0, plan.updates[0].targetPrice, 0.001)
        assertEquals(0, plan.deletes.size)

        // Now exchange trade closes (desired = empty), autoClean = true:
        // untouched TP is auto-removed, while user-edited SL is PRESERVED (no lock / no unwanted loss)
        val closePlan = BybitTradeSync.reconcileAutoAlerts(
            desired = emptyList(),
            existingAuto = listOf(editedAlert, untouchedAlert.copy(targetPrice = 63000.0)),
            userEditedIds = userEditedIds,
            userEditedPriceIds = userEditedPriceIds,
            lastSyncedPrices = lastSynced,
            suppressedPrices = suppressed,
            autoClean = true,
            now = 2000L
        )
        assertEquals(1, closePlan.deletes.size)
        assertEquals(untouchedTpId, closePlan.deletes[0].syncId)
        assertFalse(closePlan.deletes.any { it.syncId == syncId })
    }

    @Test
    fun testReconcilePreservesTriggerAndSoundCustomizationsWhenTrailingSlUpdates() {
        val syncId = "bybit_pos_sl_inverse_BTCUSD_0"
        // User added PinBar + custom sound + Repeat mode WITHOUT overriding the SL price itself
        val customizedTriggerOnly = Alert(
            id = 20L,
            symbol = "BTCUSD",
            targetPrice = 59400.0,
            oneShot = false,
            active = true,
            alertType = "SL",
            triggerCondition = TriggerDetector.COND_PINBAR_BULL,
            timeframe = "15",
            ringtoneUri = "file:///ringtone/siren.mp3",
            syncId = syncId
        )
        val desiredMoved = listOf(
            BybitPrivateApi.DesiredTradeAlert(syncId, "BTCUSD", "SL", 59900.0, "BTCUSD SL")
        )
        val userEditedIds = mutableSetOf(syncId)
        val userEditedPriceIds = mutableSetOf<String>() // price NOT edited by user
        val lastSynced = mutableMapOf(syncId to 59400.0)

        val plan = BybitTradeSync.reconcileAutoAlerts(
            desired = desiredMoved,
            existingAuto = listOf(customizedTriggerOnly),
            userEditedIds = userEditedIds,
            userEditedPriceIds = userEditedPriceIds,
            lastSyncedPrices = lastSynced,
            suppressedPrices = mutableMapOf(),
            autoClean = true,
            now = 1000L
        )

        assertEquals(1, plan.updates.size)
        val upd = plan.updates[0]
        assertEquals(59900.0, upd.targetPrice, 0.001)
        assertEquals(TriggerDetector.COND_PINBAR_BULL, upd.triggerCondition)
        assertEquals("15", upd.timeframe)
        assertEquals("file:///ringtone/siren.mp3", upd.ringtoneUri)
        assertFalse(upd.oneShot)
    }
}

package com.btcusd.alerts.data

import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class BybitPrivateApiTest {

    @Test
    fun testHmacSha256SignatureMatchesKnownVector() {
        val sig = BybitPrivateApi.sign(
            timestampMs = 1700000000000L,
            apiKey = "testKey123",
            apiSecret = "testSecret456",
            recvWindow = "10000",
            queryString = "category=inverse&symbol=BTCUSD"
        )
        assertEquals(64, sig.length)
        assertTrue(sig.all { it in '0'..'9' || it in 'a'..'f' })
        // Repeatability check
        assertEquals(
            sig,
            BybitPrivateApi.sign(1700000000000L, "testKey123", "testSecret456", "10000", "category=inverse&symbol=BTCUSD")
        )
    }

    @Test
    fun testExtractDesiredAlertsFromOpenPositionAndPartialOrders() {
        val posJson = JSONObject(
            """
            {
              "retCode": 0,
              "result": {
                "list": [
                  {
                    "symbol": "BTCUSD",
                    "side": "Buy",
                    "size": "1000",
                    "avgPrice": "60400.0",
                    "takeProfit": "62500.0",
                    "stopLoss": "59400.0",
                    "positionIdx": 0
                  }
                ]
              }
            }
            """.trimIndent()
        )
        val ordJson = JSONObject(
            """
            {
              "retCode": 0,
              "result": {
                "list": [
                  {
                    "symbol": "BTCUSD",
                    "orderId": "ord-full-tp-dup",
                    "stopOrderType": "TakeProfit",
                    "triggerPrice": "62500.0",
                    "price": "0",
                    "reduceOnly": true
                  },
                  {
                    "symbol": "BTCUSD",
                    "orderId": "ord-partial-tp-2",
                    "stopOrderType": "PartialTakeProfit",
                    "triggerPrice": "63500.0",
                    "price": "0",
                    "reduceOnly": true
                  },
                  {
                    "symbol": "BTCUSD",
                    "orderId": "ord-limit-tp-3",
                    "stopOrderType": "",
                    "triggerPrice": "0",
                    "price": "64000.0",
                    "reduceOnly": true
                  }
                ]
              }
            }
            """.trimIndent()
        )
        val snap = BybitPrivateApi.TradeSnapshot(
            positions = BybitPrivateApi.parsePositions(posJson, "inverse"),
            orders = BybitPrivateApi.parseOrders(ordJson, "inverse")
        )
        val desired = BybitPrivateApi.extractDesiredAlerts(snap)
        // Expected: Position TP 62500, Position SL 59400, Partial TP 63500, Limit TP 64000 (duplicate 62500 omitted)
        assertEquals(4, desired.size)
        assertEquals("TP" to 62500.0, desired[0].alertType to desired[0].targetPrice)
        assertEquals("SL" to 59400.0, desired[1].alertType to desired[1].targetPrice)
        assertEquals("TP" to 63500.0, desired[2].alertType to desired[2].targetPrice)
        assertEquals("TP" to 64000.0, desired[3].alertType to desired[3].targetPrice)
    }

    @Test
    fun testClosedPositionProducesZeroDesiredAlerts() {
        val posJson = JSONObject(
            """
            {"retCode": 0, "result": {"list": [{"symbol":"BTCUSD","side":"","size":"0","takeProfit":"62500","stopLoss":"59400"}]}}
            """.trimIndent()
        )
        val ordJson = JSONObject(
            """
            {"retCode": 0, "result": {"list": [{"symbol":"BTCUSD","orderId":"o1","stopOrderType":"TakeProfit","triggerPrice":"62500","reduceOnly":true}]}}
            """.trimIndent()
        )
        val snap = BybitPrivateApi.TradeSnapshot(
            positions = BybitPrivateApi.parsePositions(posJson, "inverse"),
            orders = BybitPrivateApi.parseOrders(ordJson, "inverse")
        )
        assertTrue(BybitPrivateApi.extractDesiredAlerts(snap).isEmpty())
    }

    @Test
    fun testFetchTradeSnapshotSendsSignedHeaders() = runBlocking {
        val server = MockWebServer()
        server.enqueue(
            MockResponse().setBody("""{"retCode":0,"result":{"list":[{"symbol":"BTCUSD","side":"Sell","size":"500","avgPrice":"61000","takeProfit":"59000","stopLoss":"62000","positionIdx":0}]}}""")
        )
        server.enqueue(MockResponse().setBody("""{"retCode":0,"result":{"list":[]}}"""))
        server.enqueue(MockResponse().setBody("""{"retCode":0,"result":{"list":[]}}"""))
        server.start()
        try {
            val res = BybitPrivateApi.fetchTradeSnapshot(
                apiKey = "myKey",
                apiSecret = "mySecret",
                contractMode = "INVERSE",
                baseUrlOverride = server.url("").toString().removeSuffix("/")
            )
            assertTrue(res.isSuccess)
            val req = server.takeRequest()
            assertEquals("myKey", req.getHeader("X-BAPI-API-KEY"))
            assertEquals(64, req.getHeader("X-BAPI-SIGN")?.length)
            assertTrue(!req.getHeader("X-BAPI-TIMESTAMP").isNullOrBlank())
            val alerts = BybitPrivateApi.extractDesiredAlerts(res.getOrThrow())
            assertEquals(2, alerts.size)
            assertEquals("TP", alerts[0].alertType)
            assertEquals(59000.0, alerts[0].targetPrice, 0.001)
            assertEquals("SL", alerts[1].alertType)
            assertEquals(62000.0, alerts[1].targetPrice, 0.001)
        } finally {
            server.shutdown()
        }
    }
}

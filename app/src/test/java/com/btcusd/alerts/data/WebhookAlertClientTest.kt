package com.btcusd.alerts.data

import org.junit.Assert.assertEquals
import org.junit.Test

class WebhookAlertClientTest {

    @Test
    fun classifyAlertType_tpVariants() {
        assertEquals("TP", WebhookAlertClient.classifyAlertType("tp"))
        assertEquals("TP", WebhookAlertClient.classifyAlertType("tp1"))
        assertEquals("TP", WebhookAlertClient.classifyAlertType("TP2"))
        assertEquals("TP", WebhookAlertClient.classifyAlertType("target"))
        assertEquals("TP", WebhookAlertClient.classifyAlertType("Target 1"))
        assertEquals("TP", WebhookAlertClient.classifyAlertType("take profit"))
        assertEquals("TP", WebhookAlertClient.classifyAlertType("BTCUSD.P Crosses 44,683.90 tp1"))
        assertEquals("TP", WebhookAlertClient.classifyAlertType("BTCUSD.P Crosses 44,683.90 - target"))
    }

    @Test
    fun classifyAlertType_slVariants() {
        assertEquals("SL", WebhookAlertClient.classifyAlertType("sl"))
        assertEquals("SL", WebhookAlertClient.classifyAlertType("SL1"))
        assertEquals("SL", WebhookAlertClient.classifyAlertType("stop loss"))
        assertEquals("SL", WebhookAlertClient.classifyAlertType("Stop-Loss hit"))
        assertEquals("SL", WebhookAlertClient.classifyAlertType("stop"))
        assertEquals("SL", WebhookAlertClient.classifyAlertType("XAUUSD Crosses 3,620.00 sl"))
    }

    @Test
    fun classifyAlertType_entryAndFallback() {
        assertEquals("ENTRY", WebhookAlertClient.classifyAlertType("entry"))
        assertEquals("ENTRY", WebhookAlertClient.classifyAlertType("ENTRY1"))
        assertEquals("ENTRY", WebhookAlertClient.classifyAlertType("enter long"))
        assertEquals("ENTRY", WebhookAlertClient.classifyAlertType("BTCUSD.P Crosses 44,500.00 entry"))
        assertEquals("LEVEL", WebhookAlertClient.classifyAlertType("BTCUSD.P Crosses 44,683.90"))
        assertEquals("LEVEL", WebhookAlertClient.classifyAlertType("key level"))
    }

    @Test
    fun extractSymbol_mapsSupportedMarkets() {
        assertEquals("BTCUSD", WebhookAlertClient.extractSymbol("BTCUSD.P Crosses 44,683.90 tp1"))
        assertEquals("XAUUSD", WebhookAlertClient.extractSymbol("XAUUSD sl"))
        assertEquals("XAUUSD", WebhookAlertClient.extractSymbol("Gold target hit"))
        assertEquals("XAUUSD", WebhookAlertClient.extractSymbol("PAXGUSD entry"))
        assertEquals("BTCUSD", WebhookAlertClient.extractSymbol("tp1"))
    }

    @Test
    fun extractPrice_ignoresSmallTypeDigits() {
        assertEquals(44683.9, WebhookAlertClient.extractPrice("BTCUSD.P Crosses 44,683.90 tp1"), 0.001)
        assertEquals(3620.5, WebhookAlertClient.extractPrice("XAUUSD 3620.5 sl"), 0.001)
        assertEquals(0.0, WebhookAlertClient.extractPrice("tp1"), 0.001)
        assertEquals(0.0, WebhookAlertClient.extractPrice("stop loss"), 0.001)
    }

    @Test
    fun parseAlertMessage_jsonAndText() {
        val jsonEv = WebhookAlertClient.parseAlertMessage(
            id = "m1",
            rawMessage = """{"type":"tp2","symbol":"XAUUSD","price":3680.25,"message":"TP2 reached"}"""
        )
        assertEquals("TP", jsonEv.alertType)
        assertEquals("XAUUSD", jsonEv.symbol)
        assertEquals(3680.25, jsonEv.price, 0.001)
        assertEquals("TP2 reached", jsonEv.rawMessage)

        val textEv = WebhookAlertClient.parseAlertMessage(
            id = "m2",
            rawMessage = "BTCUSD.P Crosses 44,683.90 stop loss"
        )
        assertEquals("SL", textEv.alertType)
        assertEquals("BTCUSD", textEv.symbol)
        assertEquals(44683.9, textEv.price, 0.001)
    }

    @Test
    fun parseNtfyNdjson_ignoresKeepaliveAndParsesMessages() {
        val ndjson = """
            {"id":"o1","time":1700000000,"event":"open","topic":"my-topic"}
            {"id":"k1","time":1700000005,"event":"keepalive","topic":"my-topic"}
            {"id":"m1","time":1700000010,"event":"message","topic":"my-topic","message":"tp1"}
            {"id":"m2","time":1700000012,"event":"message","topic":"my-topic","message":"XAUUSD stop loss 3620"}
        """.trimIndent()

        val events = WebhookAlertClient.parseNtfyNdjson(ndjson)
        assertEquals(2, events.size)
        assertEquals("m1", events[0].id)
        assertEquals("TP", events[0].alertType)
        assertEquals("m2", events[1].id)
        assertEquals("SL", events[1].alertType)
        assertEquals("XAUUSD", events[1].symbol)
        assertEquals(3620.0, events[1].price, 0.001)
    }

    @Test
    fun buildPollUrl_handlesTopicAndFullUrl() {
        assertEquals(
            "https://ntfy.sh/my-topic",
            WebhookAlertClient.displayWebhookPostUrl("my-topic")
        )
        assertEquals(
            "https://ntfy.sh/my-topic/json?poll=1&since=1700000000",
            WebhookAlertClient.buildPollUrl("my-topic", 1700000000L)
        )
        assertEquals(
            "https://ntfy.example.com/custom/json?poll=1&since=1700000000",
            WebhookAlertClient.buildPollUrl("https://ntfy.example.com/custom", 1700000000L)
        )
    }
}

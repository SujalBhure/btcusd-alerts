package com.btcusd.alerts.data

import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UpdateCheckerTest {

    private val sampleReleasesJson = """
        [
          {
            "tag_name": "latest",
            "draft": false,
            "prerelease": false,
            "body": "Rolling build",
            "assets": [
              {"name": "app-release.apk", "size": 5000000, "browser_download_url": "https://example.com/latest/app-release.apk"}
            ]
          },
          {
            "tag_name": "v1.0.0-beta.1",
            "draft": false,
            "prerelease": true,
            "body": "Beta",
            "assets": [
              {"name": "btc-alerts-v1.0.0-beta.1.apk", "size": 5000000, "browser_download_url": "https://example.com/beta.apk"}
            ]
          },
          {
            "tag_name": "v0.9.0",
            "draft": false,
            "prerelease": false,
            "body": "In-app update fix & refined retest alerts",
            "assets": [
              {"name": "app-debug.apk", "size": 6200000, "browser_download_url": "https://example.com/v0.9.0/app-debug.apk"},
              {"name": "app-release.apk", "size": 5100000, "browser_download_url": "https://example.com/v0.9.0/app-release.apk"},
              {"name": "btc-alerts-v0.9.0.apk", "size": 5100000, "browser_download_url": "https://example.com/v0.9.0/btc-alerts-v0.9.0.apk"}
            ]
          },
          {
            "tag_name": "v0.8.0",
            "draft": false,
            "prerelease": false,
            "body": "Older release",
            "assets": [
              {"name": "btc-alerts-v0.8.0.apk", "size": 4900000, "browser_download_url": "https://example.com/v0.8.0/btc-alerts-v0.8.0.apk"}
            ]
          }
        ]
    """.trimIndent()

    @Test
    fun testParseSelectsReleaseApkForReleaseBuild() {
        val upd = UpdateChecker.parseLatestUpdate(sampleReleasesJson, currentVersion = "0.8.0", isDebugBuild = false)
        assertNotNull(upd)
        assertEquals("v0.9.0", upd!!.tag)
        assertEquals("btc-alerts-v0.9.0.apk", upd.assetName)
        assertTrue(upd.apkUrl.endsWith("btc-alerts-v0.9.0.apk"))
        assertTrue(upd.releaseNotes.contains("In-app update"))
    }

    @Test
    fun testParseSelectsDebugApkForDebugBuild() {
        val upd = UpdateChecker.parseLatestUpdate(sampleReleasesJson, currentVersion = "0.8.0", isDebugBuild = true)
        assertNotNull(upd)
        assertEquals("v0.9.0", upd!!.tag)
        assertEquals("app-debug.apk", upd.assetName)
        assertTrue(upd.apkUrl.endsWith("app-debug.apk"))
    }

    @Test
    fun testParseReturnsNullWhenUpToDate() {
        val upd = UpdateChecker.parseLatestUpdate(sampleReleasesJson, currentVersion = "0.9.0", isDebugBuild = false)
        assertNull(upd)
    }

    @Test
    fun testCheckForUpdateLiveHttpViaMockServer() = runBlocking {
        val server = MockWebServer()
        server.enqueue(MockResponse().setResponseCode(200).setBody(sampleReleasesJson))
        server.enqueue(MockResponse().setResponseCode(403).setBody("rate limit"))
        server.start()
        try {
            val url = server.url("/releases").toString()
            val ok = UpdateChecker.checkForUpdate(listUrl = url, currentVersion = "0.8.0", isDebugBuild = false)
            assertTrue(ok is UpdateChecker.CheckResult.Available)
            val avail = ok as UpdateChecker.CheckResult.Available
            assertEquals("v0.9.0", avail.update.tag)
            assertEquals("btc-alerts-v0.9.0.apk", avail.update.assetName)

            val err = UpdateChecker.checkForUpdate(listUrl = url, currentVersion = "0.8.0", isDebugBuild = false)
            assertTrue(err is UpdateChecker.CheckResult.Error)
        } finally {
            server.shutdown()
        }
    }
}

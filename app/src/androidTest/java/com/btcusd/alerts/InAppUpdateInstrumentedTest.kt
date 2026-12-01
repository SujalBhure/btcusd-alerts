package com.btcusd.alerts

import android.content.Context
import android.content.pm.PackageManager
import androidx.core.content.FileProvider
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.btcusd.alerts.data.Alert
import com.btcusd.alerts.data.AlertDb
import com.btcusd.alerts.data.TriggerDetector
import com.btcusd.alerts.data.UpdateChecker
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

@RunWith(AndroidJUnit4::class)
class InAppUpdateInstrumentedTest {

    @Test
    fun testFullInAppUpdateDownloadValidationAndInstallerLaunch() = runBlocking {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val installedApk = File(ctx.applicationInfo.sourceDir)
        assertTrue("Installed APK must exist at sourceDir", installedApk.exists() && installedApk.length() > 100_000L)

        val server = MockWebServer()
        server.start()
        try {
            val apkUrl = server.url("/download/app-debug.apk").toString()
            val releasesJson = """
                [
                  {
                    "tag_name": "v0.9.9",
                    "draft": false,
                    "prerelease": false,
                    "body": "Instrumented test release",
                    "assets": [
                      {
                        "name": "app-debug.apk",
                        "size": ${installedApk.length()},
                        "browser_download_url": "$apkUrl"
                      }
                    ]
                  }
                ]
            """.trimIndent()

            val apkBuffer = Buffer()
            installedApk.inputStream().use { input ->
                apkBuffer.readFrom(input)
            }

            server.enqueue(MockResponse().setResponseCode(200).setBody(releasesJson))
            server.enqueue(
                MockResponse()
                    .setResponseCode(200)
                    .setHeader("Content-Type", "application/vnd.android.package-archive")
                    .setBody(apkBuffer)
            )

            // 1. Check for update against server
            val checkRes = UpdateChecker.checkForUpdate(
                listUrl = server.url("/releases").toString(),
                currentVersion = "0.9.0",
                isDebugBuild = true
            )
            assertTrue("Expected Update available", checkRes is UpdateChecker.CheckResult.Available)
            val update = (checkRes as UpdateChecker.CheckResult.Available).update
            assertEquals("v0.9.9", update.tag)
            assertEquals("app-debug.apk", update.assetName)

            // 2. Stream APK download and validate package
            var lastPercent = -1
            val dlRes = UpdateChecker.downloadUpdate(ctx, update) { p ->
                if (p.percent >= 0) lastPercent = p.percent
            }
            assertTrue("Expected DownloadResult.Ready, got $dlRes", dlRes is UpdateChecker.DownloadResult.Ready)
            val downloadedFile = (dlRes as UpdateChecker.DownloadResult.Ready).file
            assertTrue(downloadedFile.exists())
            assertEquals(installedApk.length(), downloadedFile.length())
            assertEquals(100, lastPercent)

            // 3. Verify FileProvider URI resolution & PackageInstaller intent dispatch
            val contentUri = FileProvider.getUriForFile(ctx, "${ctx.packageName}.fileprovider", downloadedFile)
            assertEquals("${ctx.packageName}.fileprovider", contentUri.authority)

            val resolved = ctx.packageManager.queryIntentActivities(
                android.content.Intent(android.content.Intent.ACTION_VIEW).apply {
                    setDataAndType(contentUri, "application/vnd.android.package-archive")
                    addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
                },
                PackageManager.MATCH_DEFAULT_ONLY
            )
            assertTrue("System package installer must resolve APK intent", resolved.isNotEmpty())

            val launched = UpdateChecker.launchInstaller(ctx, downloadedFile)
            assertTrue("launchInstaller must succeed without SecurityException or FileUriExposedException", launched)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun testRoomAlertDbPersistsVwapAndMultiConfirmations() = runBlocking {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val db = Room.inMemoryDatabaseBuilder(ctx, AlertDb::class.java).build()
        try {
            val id = db.dao().insert(
                Alert(
                    symbol = "BTCUSD",
                    targetPrice = -1.0,
                    oneShot = true,
                    alertType = "ENTRY",
                    triggerCondition = "${TriggerDetector.COND_PINBAR_BULL},${TriggerDetector.COND_ENGULF_BULL},${TriggerDetector.COND_RETEST_BOUNCE}",
                    timeframe = "5,15",
                    syncId = "sync123",
                    updatedAtMs = 1000L
                )
            )
            val loaded = db.dao().getById(id)
            assertNotNull(loaded)
            assertEquals(-1.0, loaded!!.targetPrice, 0.0001)
            assertEquals("5,15", loaded.timeframe)
            assertEquals(
                listOf("PINBAR_BULL", "ENGULF_BULL", "RETEST_BOUNCE"),
                TriggerDetector.parseConditions(loaded.triggerCondition)
            )
            db.dao().markFired(id, 2000L)
            val afterFire = db.dao().getById(id)
            assertEquals(false, afterFire!!.active)
        } finally {
            db.close()
        }
    }
}

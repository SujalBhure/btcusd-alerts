package com.btcusd.alerts.data

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import com.btcusd.alerts.BuildConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.util.concurrent.TimeUnit

/**
 * Checks github.com/SujalBhure/btcusd-alerts releases for a newer semantic tag (vX.Y.Z),
 * streams the matching APK directly in-app with real-time progress, verifies the APK package,
 * handles Android 8+ "Install unknown apps" permission, and launches the system installer.
 */
object UpdateChecker {
    private const val LIST_URL =
        "https://api.github.com/repos/SujalBhure/btcusd-alerts/releases?per_page=30"
    private const val PREFS = "btc_settings"
    private const val KEY_SNOOZE = "update_snooze_until"

    private val client = OkHttpClient.Builder()
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .build()

    data class Update(
        val tag: String,
        val apkUrl: String,
        val assetName: String,
        val sizeBytes: Long,
        val releaseNotes: String,
        val fallbackUrls: List<String> = emptyList()
    )

    sealed interface CheckResult {
        data class Available(val update: Update) : CheckResult
        data object UpToDate : CheckResult
        data class Error(val message: String) : CheckResult
    }

    data class DownloadProgress(val bytesRead: Long, val totalBytes: Long) {
        val percent: Int
            get() = if (totalBytes > 0L) ((bytesRead * 100L) / totalBytes).toInt().coerceIn(0, 100) else -1
    }

    sealed interface DownloadResult {
        data class Ready(val file: File) : DownloadResult
        data class Error(val message: String) : DownloadResult
    }

    private fun norm(v: String): String = v.trim().removePrefix("v").removePrefix("V")

    internal fun semver(tag: String): Triple<Int, Int, Int>? {
        val clean = norm(tag).substringBefore("-")
        val parts = clean.split(".")
        if (parts.size != 3) return null
        val nums = parts.map { it.toIntOrNull() ?: return null }
        return Triple(nums[0], nums[1], nums[2])
    }

    internal fun cmpSemver(a: Triple<Int, Int, Int>, b: Triple<Int, Int, Int>): Int =
        compareValuesBy(a, b, { it.first }, { it.second }, { it.third })

    /**
     * Parses a GitHub releases JSON array and returns the newest non-draft, non-prerelease
     * semver release strictly higher than [currentVersion], choosing the APK matching [isDebugBuild].
     */
    internal fun parseLatestUpdate(
        releasesJson: String,
        currentVersion: String = BuildConfig.VERSION_NAME,
        isDebugBuild: Boolean = BuildConfig.DEBUG
    ): Update? {
        val cur = semver(currentVersion) ?: return null
        val arr = JSONArray(releasesJson)
        var best: JSONObject? = null
        var bestVer: Triple<Int, Int, Int>? = null
        for (i in 0 until arr.length()) {
            val r = arr.getJSONObject(i)
            if (r.optBoolean("draft", false) || r.optBoolean("prerelease", false)) continue
            val v = semver(r.optString("tag_name", "")) ?: continue
            if (cmpSemver(v, cur) > 0 && (bestVer == null || cmpSemver(v, bestVer) > 0)) {
                bestVer = v
                best = r
            }
        }
        val rel = best ?: return null
        val tag = rel.getString("tag_name")
        val notes = rel.optString("body", "").trim()
        val assets = rel.optJSONArray("assets") ?: return null

        data class ApkAsset(val name: String, val url: String, val size: Long)
        val apks = mutableListOf<ApkAsset>()
        for (i in 0 until assets.length()) {
            val a = assets.getJSONObject(i)
            val name = a.optString("name", "")
            val url = a.optString("browser_download_url", "")
            val size = a.optLong("size", 0L)
            if (name.endsWith(".apk", ignoreCase = true) || url.endsWith(".apk", ignoreCase = true)) {
                apks += ApkAsset(name, url, size)
            }
        }
        if (apks.isEmpty()) return null

        val ordered = if (isDebugBuild) {
            apks.sortedBy {
                when {
                    it.name.equals("app-debug.apk", ignoreCase = true) -> 0
                    it.name.startsWith("btc-alerts-", ignoreCase = true) -> 1
                    it.name.equals("app-release.apk", ignoreCase = true) -> 2
                    else -> 3
                }
            }
        } else {
            apks.sortedBy {
                when {
                    it.name.startsWith("btc-alerts-", ignoreCase = true) -> 0
                    it.name.equals("app-release.apk", ignoreCase = true) -> 1
                    it.name.equals("app-debug.apk", ignoreCase = true) -> 3
                    else -> 2
                }
            }
        }
        val primary = ordered.first()
        return Update(
            tag = tag,
            apkUrl = primary.url,
            assetName = primary.name,
            sizeBytes = primary.size,
            releaseNotes = notes,
            fallbackUrls = ordered.drop(1).map { it.url }
        )
    }

    /** Checks GitHub releases; distinguishes available update, up-to-date, and network/API errors. */
    suspend fun checkForUpdate(
        listUrl: String = LIST_URL,
        currentVersion: String = BuildConfig.VERSION_NAME,
        isDebugBuild: Boolean = BuildConfig.DEBUG
    ): CheckResult = withContext(Dispatchers.IO) {
        try {
            val req = Request.Builder()
                .url(listUrl)
                .header("Accept", "application/vnd.github+json")
                .header("User-Agent", "BTCAlertsAndroid/$currentVersion")
                .build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    val hint = if (resp.code == 403 || resp.code == 429) "GitHub rate limit reached. Try again shortly."
                    else "Server returned HTTP ${resp.code}"
                    return@withContext CheckResult.Error(hint)
                }
                val body = resp.body?.string() ?: return@withContext CheckResult.Error("Empty response from server")
                val upd = parseLatestUpdate(body, currentVersion, isDebugBuild)
                if (upd != null) CheckResult.Available(upd) else CheckResult.UpToDate
            }
        } catch (e: Exception) {
            CheckResult.Error(e.message ?: "Network error while checking updates")
        }
    }

    /** Convenience wrapper for auto-check on startup. */
    suspend fun check(): Update? = (checkForUpdate() as? CheckResult.Available)?.update

    fun snoozed(ctx: Context): Boolean =
        System.currentTimeMillis() < ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getLong(KEY_SNOOZE, 0)

    fun snooze24h(ctx: Context) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putLong(KEY_SNOOZE, System.currentTimeMillis() + 24 * 60 * 60_000).apply()
    }

    fun clearSnooze(ctx: Context) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().remove(KEY_SNOOZE).apply()
    }

    fun canInstallPackages(ctx: Context): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            ctx.packageManager.canRequestPackageInstalls()
        } else {
            true
        }

    fun openUnknownSourcesSettings(ctx: Context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val intent = Intent(
                Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.parse("package:${ctx.packageName}")
            ).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            runCatching { ctx.startActivity(intent) }
        }
    }

    /**
     * Downloads the APK directly into app-internal `files/updates/` via OkHttp,
     * verifies ZIP/APK magic bytes and Android PackageManager archive metadata,
     * and returns [DownloadResult.Ready] or [DownloadResult.Error].
     */
    suspend fun downloadUpdate(
        ctx: Context,
        update: Update,
        onProgress: (DownloadProgress) -> Unit = {}
    ): DownloadResult = withContext(Dispatchers.IO) {
        val updatesDir = File(ctx.filesDir, "updates").apply { mkdirs() }
        // Clean up any stale APKs or partial files
        updatesDir.listFiles()?.forEach { runCatching { it.delete() } }

        val safeTag = update.tag.replace(Regex("[^a-zA-Z0-9._-]"), "_")
        val partFile = File(updatesDir, "btc-alerts-$safeTag.apk.part")
        val destFile = File(updatesDir, "btc-alerts-$safeTag.apk")

        val candidates = listOf(update.apkUrl) + update.fallbackUrls
        var lastError = "Download failed"

        for (url in candidates) {
            runCatching { if (partFile.exists()) partFile.delete() }
            try {
                val req = Request.Builder()
                    .url(url)
                    .header("User-Agent", "BTCAlertsAndroid/${BuildConfig.VERSION_NAME}")
                    .build()
                client.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) {
                        lastError = "Download HTTP ${resp.code}"
                        return@use
                    }
                    val body = resp.body ?: run {
                        lastError = "Empty download stream"
                        return@use
                    }
                    val total = body.contentLength().let { if (it > 0L) it else update.sizeBytes }
                    var readTotal = 0L
                    var lastReported = 0L

                    body.byteStream().use { input ->
                        partFile.outputStream().use { output ->
                            val buf = ByteArray(16 * 1024)
                            while (true) {
                                val n = input.read(buf)
                                if (n <= 0) break
                                output.write(buf, 0, n)
                                readTotal += n
                                if (readTotal - lastReported >= 32_768L || (total > 0L && readTotal >= total)) {
                                    lastReported = readTotal
                                    withContext(Dispatchers.Main) {
                                        onProgress(DownloadProgress(readTotal, total))
                                    }
                                }
                            }
                            output.flush()
                        }
                    }

                    withContext(Dispatchers.Main) {
                        onProgress(DownloadProgress(readTotal, if (total > 0L) total else readTotal))
                    }

                    if (!isValidZipHeader(partFile) || partFile.length() < 100_000L) {
                        lastError = "Downloaded file is corrupted or incomplete (${partFile.length()} bytes)"
                        runCatching { partFile.delete() }
                        return@use
                    }

                    val pkgInfo = runCatching {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                            ctx.packageManager.getPackageArchiveInfo(
                                partFile.absolutePath,
                                PackageManager.PackageInfoFlags.of(PackageManager.GET_ACTIVITIES.toLong())
                            )
                        } else {
                            @Suppress("DEPRECATION")
                            ctx.packageManager.getPackageArchiveInfo(partFile.absolutePath, PackageManager.GET_ACTIVITIES)
                        }
                    }.getOrNull()

                    if (pkgInfo == null) {
                        lastError = "Downloaded APK could not be parsed"
                        runCatching { partFile.delete() }
                        return@use
                    }

                    if (pkgInfo.packageName != ctx.packageName && candidates.size > 1 && url != candidates.last()) {
                        lastError = "Package ID mismatch (${pkgInfo.packageName} vs ${ctx.packageName}), trying next asset"
                        runCatching { partFile.delete() }
                        return@use
                    }

                    if (pkgInfo.packageName != ctx.packageName) {
                        lastError = "APK package (${pkgInfo.packageName}) doesn't match installed (${ctx.packageName})"
                        runCatching { partFile.delete() }
                        return@use
                    }

                    if (destFile.exists()) destFile.delete()
                    if (!partFile.renameTo(destFile)) {
                        partFile.copyTo(destFile, overwrite = true)
                        partFile.delete()
                    }
                    return@withContext DownloadResult.Ready(destFile)
                }
            } catch (e: Exception) {
                lastError = e.message ?: "Network error during download"
            }
        }

        DownloadResult.Error(lastError)
    }

    private fun isValidZipHeader(file: File): Boolean {
        if (!file.exists() || file.length() < 4) return false
        return runCatching {
            FileInputStream(file).use { fis ->
                val b0 = fis.read()
                val b1 = fis.read()
                b0 == 0x50 && b1 == 0x4B // 'P', 'K'
            }
        }.getOrDefault(false)
    }

    /** Launches the system APK installer using this build's FileProvider authority. */
    fun launchInstaller(ctx: Context, apkFile: File): Boolean {
        return runCatching {
            val uri = FileProvider.getUriForFile(ctx, "${ctx.packageName}.fileprovider", apkFile)
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            ctx.startActivity(intent)
            true
        }.getOrDefault(false)
    }
}

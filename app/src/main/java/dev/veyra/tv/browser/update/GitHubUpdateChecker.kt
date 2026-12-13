package dev.veyra.tv.browser.update

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.core.content.FileProvider
import dev.veyra.tv.browser.BuildConfig
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors

/**
 * Lightweight, zero-dependency GitHub Releases update checker and APK installer
 * for Android TV, Fire OS, and AOSP devices.
 */
object GitHubUpdateChecker {

    private const val TAG = "GitHubUpdateChecker"
    private const val RELEASES_LATEST_API =
        "https://api.github.com/repos/saikumargudelly/streamsurf_tv/releases/latest"
    const val RELEASES_PAGE_URL =
        "https://github.com/saikumargudelly/streamsurf_tv/releases/latest"

    private const val PREFS_NAME = "veyra_update_prefs"
    private const val KEY_LAST_CHECK_MS = "last_update_check_ms"
    private const val CHECK_INTERVAL_MS = 12L * 60L * 60L * 1000L // 12 hours

    private val ioExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "VeyraUpdateIO").apply { isDaemon = true }
    }
    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile
    private var hasCheckedThisSession = false

    data class ReleaseInfo(
        val versionName: String,
        val tagName: String,
        val releaseNotes: String,
        val apkDownloadUrl: String,
        val htmlUrl: String
    )

    fun checkForUpdateOnStartup(
        context: Context,
        onUpdateAvailable: (ReleaseInfo) -> Unit
    ) {
        if (hasCheckedThisSession) return
        hasCheckedThisSession = true

        val appContext = context.applicationContext
        val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val now = System.currentTimeMillis()
        val lastCheck = prefs.getLong(KEY_LAST_CHECK_MS, 0L)
        if (now - lastCheck < CHECK_INTERVAL_MS) {
            return
        }

        ioExecutor.execute {
            try {
                val release = fetchLatestRelease()
                prefs.edit().putLong(KEY_LAST_CHECK_MS, System.currentTimeMillis()).apply()
                if (release != null && isNewerVersion(release.versionName, BuildConfig.VERSION_NAME)) {
                    mainHandler.post { onUpdateAvailable(release) }
                }
            } catch (t: Throwable) {
                hasCheckedThisSession = false
                Log.w(TAG, "Update check skipped: ${t.message}")
            }
        }
    }

    private fun fetchLatestRelease(): ReleaseInfo? {
        var connection: HttpURLConnection? = null
        return try {
            connection = (URL(RELEASES_LATEST_API).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 5000
                readTimeout = 5000
                setRequestProperty("Accept", "application/vnd.github+json")
                setRequestProperty("User-Agent", "StreamSurfTV/${BuildConfig.VERSION_NAME}")
            }

            if (connection.responseCode != HttpURLConnection.HTTP_OK) {
                return null
            }

            val body = connection.inputStream.bufferedReader().use { it.readText() }
            val json = JSONObject(body)
            if (json.optBoolean("draft", false) || json.optBoolean("prerelease", false)) {
                return null
            }

            val tagName = json.optString("tag_name", "").trim()
            val versionName = tagName.removePrefix("v").removePrefix("V").trim()
            if (versionName.isBlank()) return null

            val assets = json.optJSONArray("assets") ?: return null
            var preferredApkUrl: String? = null
            var fallbackApkUrl: String? = null
            for (i in 0 until assets.length()) {
                val asset = assets.optJSONObject(i) ?: continue
                val name = asset.optString("name", "")
                val downloadUrl = asset.optString("browser_download_url", "")
                if (downloadUrl.isBlank() || !name.endsWith(".apk", ignoreCase = true)) continue
                if (name.equals("veyra-tv-latest.apk", ignoreCase = true)) {
                    preferredApkUrl = downloadUrl
                    break
                } else if (fallbackApkUrl == null) {
                    fallbackApkUrl = downloadUrl
                }
            }

            val apkUrl = preferredApkUrl ?: fallbackApkUrl ?: return null
            val releaseNotes = json.optString("body", "").trim()
            val htmlUrl = json.optString("html_url", RELEASES_PAGE_URL).ifBlank { RELEASES_PAGE_URL }

            ReleaseInfo(
                versionName = versionName,
                tagName = tagName,
                releaseNotes = releaseNotes,
                apkDownloadUrl = apkUrl,
                htmlUrl = htmlUrl
            )
        } finally {
            connection?.disconnect()
        }
    }

    internal fun isNewerVersion(remote: String, current: String): Boolean {
        val remoteParts = parseSemVerParts(remote)
        val currentParts = parseSemVerParts(current)
        val maxLen = maxOf(remoteParts.size, currentParts.size)
        for (i in 0 until maxLen) {
            val r = remoteParts.getOrElse(i) { 0 }
            val c = currentParts.getOrElse(i) { 0 }
            if (r != c) return r > c
        }
        return false
    }

    private fun parseSemVerParts(version: String): List<Int> {
        val clean = version.trim().removePrefix("v").removePrefix("V").substringBefore("-")
        return clean.split(".").map { segment ->
            segment.takeWhile { it.isDigit() }.toIntOrNull() ?: 0
        }
    }

    fun downloadAndInstallUpdate(
        activity: Activity,
        release: ReleaseInfo,
        onStatusChanged: (isDownloading: Boolean, errorMessage: String?) -> Unit
    ) {
        onStatusChanged(true, null)

        ioExecutor.execute {
            var connection: HttpURLConnection? = null
            try {
                val updatesDir = File(activity.cacheDir, "updates").apply { mkdirs() }
                // Clean old cached APKs before downloading
                updatesDir.listFiles()?.forEach { file ->
                    if (file.isFile && file.name.endsWith(".apk", ignoreCase = true)) {
                        file.delete()
                    }
                }

                val targetApk = File(updatesDir, "veyra-tv-${release.versionName}.apk")
                connection = (URL(release.apkDownloadUrl).openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"
                    instanceFollowRedirects = true
                    connectTimeout = 10_000
                    readTimeout = 30_000
                    setRequestProperty("User-Agent", "StreamSurfTV/${BuildConfig.VERSION_NAME}")
                }

                if (connection.responseCode !in 200..299) {
                    throw IllegalStateException("HTTP ${connection.responseCode}")
                }

                connection.inputStream.use { input ->
                    FileOutputStream(targetApk).use { output ->
                        val buffer = ByteArray(16 * 1024)
                        while (true) {
                            val read = input.read(buffer)
                            if (read <= 0) break
                            output.write(buffer, 0, read)
                        }
                        output.flush()
                    }
                }

                mainHandler.post {
                    onStatusChanged(false, null)
                    launchApkInstaller(activity, targetApk, release)
                }
            } catch (t: Throwable) {
                Log.e(TAG, "APK download failed: ${t.message}", t)
                mainHandler.post {
                    onStatusChanged(false, t.message ?: "Download failed")
                    showFallbackReleaseDialog(activity, release)
                }
            } finally {
                connection?.disconnect()
            }
        }
    }

    private fun launchApkInstaller(activity: Activity, apkFile: File, release: ReleaseInfo) {
        if (activity.isFinishing || activity.isDestroyed) return

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            !activity.packageManager.canRequestPackageInstalls()
        ) {
            Toast.makeText(
                activity,
                "Allow StreamSurf TV to install updates, then press Download & Install again.",
                Toast.LENGTH_LONG
            ).show()
            try {
                val settingsIntent = Intent(
                    Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                    Uri.parse("package:${activity.packageName}")
                )
                activity.startActivity(settingsIntent)
            } catch (_: Throwable) {
                showFallbackReleaseDialog(activity, release)
            }
            return
        }

        try {
            val contentUri = FileProvider.getUriForFile(
                activity,
                "${activity.packageName}.fileprovider",
                apkFile
            )
            val installIntent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(contentUri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            activity.startActivity(installIntent)
        } catch (_: ActivityNotFoundException) {
            showFallbackReleaseDialog(activity, release)
        } catch (t: Throwable) {
            Log.e(TAG, "Failed to launch installer: ${t.message}", t)
            showFallbackReleaseDialog(activity, release)
        }
    }

    private fun showFallbackReleaseDialog(activity: Activity, release: ReleaseInfo) {
        if (activity.isFinishing || activity.isDestroyed) return
        Toast.makeText(
            activity,
            "Package installer unavailable. Download update from: ${release.htmlUrl}",
            Toast.LENGTH_LONG
        ).show()
        try {
            AlertDialog.Builder(activity)
                .setTitle("Manual Update Required")
                .setMessage(
                    "Your TV device does not support in-app APK installation.\n\n" +
                        "Download ${release.tagName} from:\n${release.htmlUrl}"
                )
                .setPositiveButton("OK", null)
                .show()
        } catch (_: Throwable) {}
    }
}

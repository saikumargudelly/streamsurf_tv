package dev.veyra.tv.browser.storage

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.webkit.CookieManager
import android.webkit.WebStorage
import android.webkit.WebView
import java.io.File
import java.util.concurrent.Executors

/**
 * Manages two-tier cache deletion and playback-safe background auto-trimming
 * for low-storage Android TV / Fire TV devices.
 */
object CacheManager {

    private const val TAG = "CacheManager"
    private const val PREFS_NAME = "veyra_cache_prefs"
    private const val KEY_LAST_AUTO_TRIM_MS = "last_auto_trim_ms"
    private const val AUTO_TRIM_INTERVAL_MS = 24L * 60L * 60L * 1000L // 24 hours
    private const val AUTO_TRIM_THRESHOLD_BYTES = 200L * 1024L * 1024L // 200 MB
    private const val STALE_FILE_MAX_AGE_MS = 14L * 24L * 60L * 60L * 1000L // 14 days

    private val ioExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "VeyraCacheIO").apply { isDaemon = true }
    }
    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile
    private var hasCheckedAutoTrimThisSession = false

    /**
     * Tier 1 — Safe Cache Purge (Keep Logins):
     * Clears Chromium HTTP/GPU disk cache and stale app caches without touching
     * CookieManager, WebStorage, or ServiceWorker data.
     */
    fun clearSafeCache(
        context: Context,
        webView: WebView?,
        isFullscreenPlaying: () -> Boolean,
        onComplete: (freedBytes: Long) -> Unit
    ) {
        val appContext = context.applicationContext
        val beforeBytes = measureTotalCacheBytes(appContext)

        if (!isFullscreenPlaying()) {
            try {
                webView?.clearCache(true)
            } catch (t: Throwable) {
                Log.w(TAG, "webView.clearCache(true) failed: ${t.message}")
            }
        }

        ioExecutor.execute {
            HeroThumbnailCache.clear(appContext)
            pruneAppCaches(appContext, deleteAllUpdates = true)
            val afterBytes = measureTotalCacheBytes(appContext)
            val freed = (beforeBytes - afterBytes).coerceAtLeast(0L)
            mainHandler.post { onComplete(freed) }
        }
    }

    /**
     * Tier 2 — Full Site Reset (Sign Out Everywhere):
     * Runs Tier 1 cleanup plus wipes all cookies, WebStorage (localStorage/IndexedDB),
     * and ServiceWorker storage.
     */
    fun resetAllSiteData(
        context: Context,
        webView: WebView?,
        isFullscreenPlaying: () -> Boolean,
        onComplete: () -> Unit
    ) {
        val appContext = context.applicationContext
        if (!isFullscreenPlaying()) {
            try {
                webView?.clearCache(true)
                webView?.clearHistory()
                webView?.clearFormData()
            } catch (t: Throwable) {
                Log.w(TAG, "WebView reset calls failed: ${t.message}")
            }
        }

        try {
            val cookieManager = CookieManager.getInstance()
            cookieManager.removeAllCookies(null)
            cookieManager.flush()
        } catch (t: Throwable) {
            Log.w(TAG, "CookieManager reset failed: ${t.message}")
        }

        try {
            WebStorage.getInstance().deleteAllData()
        } catch (t: Throwable) {
            Log.w(TAG, "WebStorage.deleteAllData() failed: ${t.message}")
        }

        ioExecutor.execute {
            HeroThumbnailCache.clear(appContext)
            pruneAppCaches(appContext, deleteAllUpdates = true)
            // Also wipe ServiceWorker storage directory if present
            val webViewDir = File(appContext.dataDir, "app_webview")
            deleteDirContents(File(webViewDir, "Default/Service Worker"))
            deleteDirContents(File(webViewDir, "Service Worker"))
            mainHandler.post { onComplete() }
        }
    }

    /**
     * Smart Auto-Trim Guard:
     * Runs at most once every 24 hours on startup; if total WebView + app cache exceeds 200 MB
     * and video is not playing fullscreen, prunes stale app files and clears WebView disk cache
     * while preserving logins (CookieManager / WebStorage).
     */
    fun autoTrimIfNeeded(
        context: Context,
        webViewProvider: () -> WebView?,
        isFullscreenPlaying: () -> Boolean
    ) {
        if (hasCheckedAutoTrimThisSession) return
        hasCheckedAutoTrimThisSession = true

        val appContext = context.applicationContext
        val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val now = System.currentTimeMillis()
        val lastTrim = prefs.getLong(KEY_LAST_AUTO_TRIM_MS, 0L)
        if (now - lastTrim < AUTO_TRIM_INTERVAL_MS) return

        ioExecutor.execute {
            try {
                prefs.edit().putLong(KEY_LAST_AUTO_TRIM_MS, System.currentTimeMillis()).apply()
                val totalBytes = measureTotalCacheBytes(appContext)
                if (totalBytes > AUTO_TRIM_THRESHOLD_BYTES && !isFullscreenPlaying()) {
                    Log.i(TAG, "Auto-trimming cache (${formatSize(totalBytes)} > 200 MB)")
                    pruneAppCaches(appContext, deleteAllUpdates = true)
                    mainHandler.post {
                        if (!isFullscreenPlaying()) {
                            try {
                                webViewProvider()?.clearCache(true)
                            } catch (_: Throwable) {}
                        }
                    }
                }
            } catch (t: Throwable) {
                Log.w(TAG, "Auto-trim skipped: ${t.message}")
            }
        }
    }

    fun measureTotalCacheBytes(context: Context): Long {
        val appContext = context.applicationContext
        val webViewDir = File(appContext.dataDir, "app_webview")
        val targets = listOf(
            File(webViewDir, "Default/Cache"),
            File(webViewDir, "Default/Code Cache"),
            File(webViewDir, "Default/GPUCache"),
            File(webViewDir, "Cache"),
            File(webViewDir, "Code Cache"),
            File(webViewDir, "GPUCache"),
            appContext.cacheDir
        )
        var total = 0L
        for (dir in targets) {
            total += dirSizeBytes(dir)
        }
        return total
    }

    fun formatSize(bytes: Long): String {
        val kb = bytes / 1024.0
        val mb = kb / 1024.0
        return when {
            mb >= 1.0 -> "${mb.toInt()} MB"
            kb >= 1.0 -> "${kb.toInt()} KB"
            else -> "$bytes B"
        }
    }

    private fun pruneAppCaches(context: Context, deleteAllUpdates: Boolean) {
        if (deleteAllUpdates) {
            deleteDirContents(File(context.cacheDir, "updates"))
        }
        val cutoffMs = System.currentTimeMillis() - STALE_FILE_MAX_AGE_MS
        pruneStaleFiles(File(context.cacheDir, "favicons"), cutoffMs)
        pruneStaleFiles(File(context.cacheDir, "hero_thumbnails"), cutoffMs)
    }

    private fun pruneStaleFiles(dir: File, cutoffMs: Long) {
        if (!dir.exists() || !dir.isDirectory) return
        dir.listFiles()?.forEach { file ->
            if (file.isFile && file.lastModified() < cutoffMs) {
                file.delete()
            }
        }
    }

    private fun deleteDirContents(dir: File) {
        if (!dir.exists() || !dir.isDirectory) return
        dir.listFiles()?.forEach { child ->
            if (child.isDirectory) {
                deleteDirContents(child)
            }
            child.delete()
        }
    }

    private fun dirSizeBytes(file: File): Long {
        if (!file.exists()) return 0L
        if (file.isFile) return file.length()
        var sum = 0L
        file.listFiles()?.forEach { child ->
            sum += dirSizeBytes(child)
        }
        return sum
    }
}

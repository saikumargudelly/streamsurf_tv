package dev.veyra.tv.browser

import android.app.Application
import android.content.ComponentCallbacks2
import android.util.Log
import java.io.File

/**
 * Application class for Veyra TV.
 * Responsible for process-wide WebView initialization, safe crash logging,
 * and fail-safe ad blocker setup.
 */
class VeyraApplication : Application() {

    companion object {
        private const val TAG = "VeyraApplication"
    }

    override fun onCreate() {
        super.onCreate()

        // 1. Install global uncaught exception handler to prevent silent native/runtime termination
        installCrashHandler()

        // 2. Initialize persistent ContentBlocker preferences and allowlist (synchronous ESSENTIAL_RULES)
        try {
            dev.veyra.tv.browser.filter.ContentBlocker.initialize(this)
        } catch (t: Throwable) {
            Log.e(TAG, "Error initializing ContentBlocker: ${t.message}", t)
        }

        // 2b. Warm up BrowserPreferences SharedPreferences XML off the main thread
        Thread({
            try {
                dev.veyra.tv.browser.storage.BrowserPreferences.warmUp(this)
            } catch (t: Throwable) {
                Log.w(TAG, "BrowserPreferences warmUp failed: ${t.message}")
            }
        }, "VeyraPrefsWarmup").apply { isDaemon = true }.start()

        // WebView, ProxyController, SafeBrowsing, and SpeculativeLoadManager are initialized
        // lazily on the first loadWebPage() so cold-start Home spawns zero renderer processes.
    }

    @Suppress("DEPRECATION")
    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW ||
            level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL ||
            level >= ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN
        ) {
            dev.veyra.tv.browser.engine.SpeculativeLoadManager.cancelPendingPrefetch()
            dev.veyra.tv.browser.storage.HeroThumbnailCache.evictMemoryCache()
            dev.veyra.tv.browser.storage.FaviconCache.evictMemoryCache()
            dev.veyra.tv.browser.storage.ContinueWatchingThumbCache.evictMemoryCache()
        }
    }

    private fun installCrashHandler() {
        val defaultHandler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            try {
                Log.e("VeyraCrash", "FATAL UNCAUGHT EXCEPTION in thread '${thread.name}': ${throwable.message}", throwable)
                val crashFile = File(filesDir, "last_crash.txt")
                crashFile.writeText(
                    "Timestamp: ${System.currentTimeMillis()}\n" +
                    "Thread: ${thread.name}\n" +
                    "Exception: ${throwable.javaClass.name}: ${throwable.message}\n" +
                    "Stacktrace:\n${throwable.stackTraceToString()}\n"
                )
            } catch (_: Throwable) {
            } finally {
                defaultHandler?.uncaughtException(thread, throwable)
            }
        }
    }
}

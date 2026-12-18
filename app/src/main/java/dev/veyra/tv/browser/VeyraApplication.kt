package dev.veyra.tv.browser

import android.app.Application
import android.util.Log
import android.webkit.WebView
import androidx.webkit.ProxyController
import androidx.webkit.WebViewFeature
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
            } catch (_: Throwable) {}
        }, "VeyraPrefsWarmup").apply { isDaemon = true }.start()

        // 3. Kick off asynchronous Chromium startup off the main thread
        dev.veyra.tv.browser.engine.SpeculativeLoadManager.startUpAsync(this)

        // 4. Ensure WebView uses native Chromium networking and system DNS directly
        try {
            if (WebViewFeature.isFeatureSupported(WebViewFeature.PROXY_OVERRIDE)) {
                ProxyController.getInstance().clearProxyOverride({}, {})
            }
        } catch (t: Throwable) {
            Log.w(TAG, "Failed to clear proxy override: ${t.message}")
        }

        // 4. Safe web contents debugging toggle
        try {
            val isDebuggable = (applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0
            WebView.setWebContentsDebuggingEnabled(isDebuggable)
        } catch (t: Throwable) {
            Log.w(TAG, "Could not set web contents debugging: ${t.message}")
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

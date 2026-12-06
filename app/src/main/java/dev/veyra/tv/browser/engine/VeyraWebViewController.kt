package dev.veyra.tv.browser.engine

import android.content.Context
import android.media.AudioManager
import android.os.Bundle
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.view.ViewGroup
import android.webkit.JavascriptInterface
import android.webkit.WebView
import android.widget.FrameLayout
import android.widget.Toast
import androidx.annotation.Keep
import dev.veyra.tv.browser.security.SecurityPolicy

/**
 * Manages the single active WebView instance, enforcing memory optimization,
 * session persistence, and lifecycle transitions.
 */
class VeyraWebViewController(
    private val context: Context,
    private val container: FrameLayout
) {
    var webView: WebView? = null
        private set

    var isDesktopMode: Boolean = dev.veyra.tv.browser.storage.BrowserPreferences.isDesktopMode(context)
        private set

    var currentUrl: String? = null
        private set
    var lastTvEntryUrl: String? = null
        private set
    private var onExitToHomeRequested: (() -> Unit)? = null

    fun setOnExitToHomeRequested(callback: () -> Unit) {
        onExitToHomeRequested = callback
    }
    private var cachedClient: VeyraWebViewClient? = null
    private var cachedChromeClient: VeyraWebChromeClient? = null

    @Keep
    private inner class VeyraJsBridge {
        @Keep
        @JavascriptInterface
        fun log(msg: String) {
            android.util.Log.d("VeyraBridgeJS", msg)
        }

        @Keep
        @JavascriptInterface
        fun volumeUp() {
            val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            audioManager?.adjustStreamVolume(
                AudioManager.STREAM_MUSIC,
                AudioManager.ADJUST_RAISE,
                AudioManager.FLAG_SHOW_UI
            )
        }

        @Keep
        @JavascriptInterface
        fun volumeDown() {
            val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            audioManager?.adjustStreamVolume(
                AudioManager.STREAM_MUSIC,
                AudioManager.ADJUST_LOWER,
                AudioManager.FLAG_SHOW_UI
            )
        }

        @Keep
        @JavascriptInterface
        fun exitToBrowserHome() {
            android.os.Handler(android.os.Looper.getMainLooper()).post {
                onExitToHomeRequested?.invoke()
            }
        }
    }

    fun initializeWebView(
        client: VeyraWebViewClient,
        chromeClient: VeyraWebChromeClient
    ): WebView? {
        cachedClient = client
        cachedChromeClient = chromeClient

        // Recycle existing webview if already allocated
        val targetWebView = webView ?: try {
            WebView(context)
        } catch (t: Throwable) {
            android.util.Log.e("VeyraWebView", "WebView provider unavailable: ${t.message}", t)
            Toast.makeText(
                context,
                "System WebView is updating or unavailable. Please try again shortly.",
                Toast.LENGTH_LONG
            ).show()
            return null
        }.also { wv ->
            wv.id = dev.veyra.tv.browser.R.id.activeWebView
            wv.layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            wv.setBackgroundColor(android.graphics.Color.BLACK)
            SecurityPolicy.applySecurityDefaults(wv, isDesktopMode)
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
                wv.setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_IMPORTANT, false)
            }
            wv.isFocusable = true
            wv.isFocusableInTouchMode = true
            wv.addJavascriptInterface(VeyraJsBridge(), "VeyraBridge")
            container.addView(wv)
            webView = wv
        }

        targetWebView.webViewClient = client
        targetWebView.webChromeClient = chromeClient

        return targetWebView
    }

    fun toggleDesktopMode(): Boolean {
        isDesktopMode = !isDesktopMode
        dev.veyra.tv.browser.storage.BrowserPreferences.setDesktopMode(context, isDesktopMode)
        webView?.let { wv ->
            wv.settings.userAgentString = if (isDesktopMode) {
                SecurityPolicy.DESKTOP_USER_AGENT
            } else {
                null // Revert to system default mobile user agent
            }
            wv.reload()
        }
        return isDesktopMode
    }

    var currentZoomPercent: Int = dev.veyra.tv.browser.storage.BrowserPreferences.getZoomLevel(context)
        private set

    fun zoomIn(): Int {
        if (currentZoomPercent < 200) {
            currentZoomPercent = (currentZoomPercent + 15).coerceAtMost(200)
            applyZoom()
        }
        return currentZoomPercent
    }

    fun zoomOut(): Int {
        if (currentZoomPercent > 70) {
            currentZoomPercent = (currentZoomPercent - 15).coerceAtLeast(70)
            applyZoom()
        }
        return currentZoomPercent
    }

    fun resetZoom(): Int {
        currentZoomPercent = dev.veyra.tv.browser.storage.BrowserPreferences.DEFAULT_ZOOM_LEVEL
        applyZoom()
        return currentZoomPercent
    }

    fun applyZoom() {
        dev.veyra.tv.browser.storage.BrowserPreferences.setZoomLevel(context, currentZoomPercent)
        webView?.let { wv ->
            wv.settings.textZoom = currentZoomPercent
            // Preserve 1080p canvas alignment for YouTube TV Leanback
            if (currentUrl?.contains("youtube.com/tv") == true || wv.url?.contains("youtube.com/tv") == true) {
                return
            }
            val zoomRatio = currentZoomPercent / 100.0
            wv.evaluateJavascript(
                "(function() { if (document.body) { document.body.style.zoom = '$zoomRatio'; } })();",
                null
            )
        }
    }

    /**
     * Smoothly scrolls the active WebView horizontally and/or vertically using a tri-layer strategy:
     * 1. Native View scrollBy(dx, dy)
     * 2. Synthetic MotionEvent.ACTION_SCROLL (mouse wheel) at cursor or center
     * 3. DOM scrollBy on window, scrollingElement, and activeElement for SPAs
     */
    fun scrollWebBy(dx: Int, dy: Int, cursorX: Float = -1f, cursorY: Float = -1f) {
        val wv = webView ?: return
        if (dx == 0 && dy == 0) return

        // 1. Native Android view scroll
        wv.scrollBy(dx, dy)

        // 2. Synthesize mouse wheel ACTION_SCROLL event
        try {
            val now = SystemClock.uptimeMillis()
            val locX = if (cursorX >= 0) cursorX else (wv.width / 2f)
            val locY = if (cursorY >= 0) cursorY else (wv.height / 2f)

            val props = arrayOf(MotionEvent.PointerProperties().apply {
                id = 0
                toolType = MotionEvent.TOOL_TYPE_MOUSE
            })
            val coords = arrayOf(MotionEvent.PointerCoords().apply {
                x = locX
                y = locY
                setAxisValue(MotionEvent.AXIS_VSCROLL, if (dy > 0) -1f else if (dy < 0) 1f else 0f)
                setAxisValue(MotionEvent.AXIS_HSCROLL, if (dx > 0) 1f else if (dx < 0) -1f else 0f)
            })

            val scrollEvent = MotionEvent.obtain(
                now, now,
                MotionEvent.ACTION_SCROLL,
                1, props, coords,
                0, 0, 1.0f, 1.0f,
                0, 0,
                InputDevice.SOURCE_MOUSE,
                0
            )
            wv.dispatchGenericMotionEvent(scrollEvent)
            scrollEvent.recycle()
        } catch (_: Exception) {}

        // 3. Fallback JavaScript DOM scroll for SPAs and custom scrollable containers
        val js = "(function() { " +
                "try { " +
                "  window.scrollBy({ left: $dx, top: $dy, behavior: 'instant' }); " +
                "  var target = document.activeElement; " +
                "  while (target && target !== document.body && target !== document.documentElement) { " +
                "    if ((target.scrollHeight > target.clientHeight && $dy !== 0) || " +
                "        (target.scrollWidth > target.clientWidth && $dx !== 0)) { " +
                "      target.scrollTop += $dy; " +
                "      target.scrollLeft += $dx; " +
                "      break; " +
                "    } " +
                "    target = target.parentElement; " +
                "  } " +
                "  var doc = document.scrollingElement || document.documentElement || document.body; " +
                "  if (doc) { " +
                "    doc.scrollTop += $dy; " +
                "    doc.scrollLeft += $dx; " +
                "  } " +
                "} catch (e) {} " +
                "})();"
        wv.evaluateJavascript(js, null)
    }

    /**
     * Performs a page-down scroll across native view and DOM.
     */
    fun pageWebDown() {
        val wv = webView ?: return
        wv.pageDown(false)
        val pageAmount = (wv.height * 0.75f).toInt().coerceAtLeast(300)
        scrollWebBy(0, pageAmount)
    }

    /**
     * Performs a page-up scroll across native view and DOM.
     */
    fun pageWebUp() {
        val wv = webView ?: return
        wv.pageUp(false)
        val pageAmount = (wv.height * 0.75f).toInt().coerceAtLeast(300)
        scrollWebBy(0, -pageAmount)
    }


    fun loadUrl(url: String) {
        currentUrl = url
        if (url.contains("youtube.com/tv")) {
            lastTvEntryUrl = url
        } else if (!isAuthOrTrapUrl(url)) {
            lastTvEntryUrl = null
        }
        cachedClient?.setCurrentMainUrl(url)
        webView?.let { wv ->
            try { wv.stopLoading() } catch (_: Exception) {}
            if (url.contains("youtube.com/tv")) {
                wv.settings.userAgentString = SecurityPolicy.TV_LEANBACK_USER_AGENT
            } else {
                wv.settings.userAgentString = if (isDesktopMode) SecurityPolicy.DESKTOP_USER_AGENT else null
            }
            wv.loadUrl(url)
        }
    }

    fun reload() {
        webView?.reload()
    }

    fun goBack(): Boolean {
        return if (webView?.canGoBack() == true) {
            webView?.goBack()
            true
        } else {
            false
        }
    }

    fun isAuthOrTrapUrl(url: String?): Boolean {
        val lower = url?.lowercase() ?: return false
        return lower.contains("accounts.google.com") ||
               lower.contains("myaccount.google.com") ||
               lower.contains("consent.youtube.com") ||
               lower.contains("support.google.com") ||
               lower.contains("policies.google.com")
    }

    fun goBackSkippingAuth(): Boolean {
        val wv = webView ?: return false
        val list = wv.copyBackForwardList()
        for (i in (list.currentIndex - 1) downTo 0) {
            val itemUrl = list.getItemAtIndex(i)?.url ?: continue
            if (!isAuthOrTrapUrl(itemUrl)) {
                wv.goBackOrForward(i - list.currentIndex)
                return true
            }
        }
        return false
    }

    fun handleBackOrExitInWebView(onFallbackNotHandled: (() -> Unit)? = null) {
        val wv = webView ?: run {
            onFallbackNotHandled?.invoke()
            return
        }
        wv.evaluateJavascript(
            "window.__veyraHandleBackOrExit ? window.__veyraHandleBackOrExit() : false;"
        ) { result ->
            if (result != "true") {
                onFallbackNotHandled?.invoke()
            }
        }
    }

    fun dispatchEscapeToWebView(onResult: ((handled: Boolean) -> Unit)? = null) {
        val wv = webView ?: run {
            onResult?.invoke(false)
            return
        }
        wv.evaluateJavascript(
            "window.__veyraDispatchEscape ? window.__veyraDispatchEscape() : false;"
        ) { result ->
            onResult?.invoke(result == "true")
        }
    }

    fun dispatchMediaKeyToWebView(key: String, code: String, keyCode: Int, shiftKey: Boolean = false) {
        val js = "window.__veyraDispatchMediaKey && window.__veyraDispatchMediaKey('$key', '$code', $keyCode, $shiftKey);"
        webView?.evaluateJavascript(js, null)
    }

    fun goForward(): Boolean {
        return if (webView?.canGoForward() == true) {
            webView?.goForward()
            true
        } else {
            false
        }
    }

    fun canGoBack(): Boolean = webView?.canGoBack() == true

    fun canGoForward(): Boolean = webView?.canGoForward() == true

    var isPaused: Boolean = false
        private set

    fun onPause() {
        if (!isPaused) {
            isPaused = true
            SecurityPolicy.flushCookies()
            webView?.onPause()
            webView?.pauseTimers()
        }
    }

    fun onResume() {
        if (isPaused) {
            isPaused = false
            webView?.onResume()
            webView?.resumeTimers()
        }
    }

    private var lastCrashTimestamp: Long = 0L
    private var lastCrashUrl: String? = null
    private var consecutiveRendererCrashes: Int = 0

    @Volatile
    var isIdleParkingInProgress: Boolean = false
        private set
    private val parkHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private var parkPauseFallbackRunnable: Runnable? = null

    fun setRendererActive(active: Boolean) {
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
            try {
                webView?.setRendererPriorityPolicy(
                    if (active) WebView.RENDERER_PRIORITY_IMPORTANT else WebView.RENDERER_PRIORITY_WAIVED,
                    !active
                )
            } catch (_: Throwable) {}
        }
    }

    fun cancelIdleParking() {
        isIdleParkingInProgress = false
        parkPauseFallbackRunnable?.let { parkHandler.removeCallbacks(it) }
        parkPauseFallbackRunnable = null
    }

    /**
     * Parks the idle WebView by cleanly removing and destroying it when idle on Home
     * so Chromium releases the entire sandboxed renderer process (160+ MB PartitionAlloc heap).
     * Cookies, localStorage, and Resume URL persist; loadWebPage() lazily recreates WebView on demand.
     */
    fun parkIdleWebView(isStillOnHome: () -> Boolean) {
        if (webView == null || !isStillOnHome()) return
        cancelIdleParking()
        try {
            destroyWebView(isDeadProcess = false)
        } catch (_: Throwable) {}
    }

    fun onIdleBlankCommitted(isStillOnHome: () -> Boolean) {
        if (!isIdleParkingInProgress) return
        completeIdleParking(isStillOnHome)
    }

    private fun completeIdleParking(isStillOnHome: () -> Boolean) {
        if (!isIdleParkingInProgress) return
        isIdleParkingInProgress = false
        parkPauseFallbackRunnable?.let { parkHandler.removeCallbacks(it) }
        parkPauseFallbackRunnable = null
        if (isStillOnHome()) {
            try {
                webView?.onPause()
            } catch (_: Throwable) {}
        }
    }

    /**
     * Clears stale WebView reference after onRenderProcessGone already removed/destroyed it.
     */
    fun clearDeadWebViewReference() {
        webView = null
    }

    /**
     * Recovers from renderer process termination by tearing down the invalid
     * native WebView and re-instantiating a fresh active WebView.
     * Prevents infinite crash loops if the current URL repeatedly crashes the renderer.
     */
    fun recoverRenderer(
        client: VeyraWebViewClient? = null,
        chromeClient: VeyraWebChromeClient? = null,
        didCrash: Boolean = true,
        onRepeatedCrash: (() -> Unit)? = null
    ) {
        val targetClient = client ?: cachedClient ?: return
        val targetChromeClient = chromeClient ?: cachedChromeClient ?: return
        val lastUrl = currentUrl ?: webView?.url
        val restoreUrl = if (isAuthOrTrapUrl(lastUrl) && !lastTvEntryUrl.isNullOrBlank()) {
            lastTvEntryUrl
        } else {
            lastUrl
        }

        val now = System.currentTimeMillis()
        if (didCrash && restoreUrl == lastCrashUrl && (now - lastCrashTimestamp < 60_000L)) {
            consecutiveRendererCrashes++
        } else if (didCrash) {
            consecutiveRendererCrashes = 1
        } else {
            consecutiveRendererCrashes = 0
        }
        lastCrashUrl = restoreUrl
        lastCrashTimestamp = now

        destroyWebView(isDeadProcess = true)

        if (didCrash && consecutiveRendererCrashes > 2) {
            consecutiveRendererCrashes = 0
            onRepeatedCrash?.invoke()
            return
        }

        if (initializeWebView(targetClient, targetChromeClient) == null) {
            return
        }

        if (!restoreUrl.isNullOrEmpty()) {
            loadUrl(restoreUrl)
        }
    }

    fun saveState(outState: Bundle) {
        webView?.saveState(outState)
    }

    fun restoreState(inState: Bundle) {
        webView?.restoreState(inState)
    }

    /**
     * Cleans up and destroys the active WebView.
     * When isDeadProcess is true (called from onRenderProcessGone), avoids calling
     * any WebView methods other than removeView and destroy() per Android WebView API contract.
     */
    fun destroyWebView(isDeadProcess: Boolean = false) {
        webView?.let { wv ->
            container.removeView(wv)
            if (!isDeadProcess) {
                SecurityPolicy.flushCookies()
                wv.stopLoading()
                wv.loadUrl("about:blank")
                wv.clearHistory()
                wv.removeAllViews()
            }
            wv.destroy()
        }
        webView = null
    }
}

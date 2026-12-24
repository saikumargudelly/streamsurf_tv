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

    fun updateCurrentUrl(url: String?) {
        if (!url.isNullOrBlank() && url != "about:blank") {
            currentUrl = url
        SecurityPolicy.activeDocumentUrl = url.takeIf { it != "about:blank" }
        }
    }
    var lastTvEntryUrl: String? = null
        private set
    private var onExitToHomeRequested: (() -> Unit)? = null
    private var onSponsorBlockVideoChangedCallback: ((String) -> Unit)? = null
    private var onSponsorBlockSkippedCallback: ((String) -> Unit)? = null

    fun setOnExitToHomeRequested(callback: () -> Unit) {
        onExitToHomeRequested = callback
    }

    fun setSponsorBlockCallbacks(
        onVideoChanged: (String) -> Unit,
        onSkipped: (String) -> Unit
    ) {
        onSponsorBlockVideoChangedCallback = onVideoChanged
        onSponsorBlockSkippedCallback = onSkipped
    }
    private var cachedClient: VeyraWebViewClient? = null
    private var cachedChromeClient: VeyraWebChromeClient? = null
    private var globalWebViewConfigured: Boolean = false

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

        @Keep
        @JavascriptInterface
        fun onSponsorBlockVideoChanged(videoId: String) {
            onSponsorBlockVideoChangedCallback?.invoke(videoId)
        }

        @Keep
        @JavascriptInterface
        fun onSponsorBlockSkipped(category: String) {
            android.os.Handler(android.os.Looper.getMainLooper()).post {
                onSponsorBlockSkippedCallback?.invoke(category)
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
            ensureGlobalWebViewConfig()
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
            wv.overScrollMode = android.view.View.OVER_SCROLL_NEVER
            wv.isVerticalScrollBarEnabled = false
            wv.isHorizontalScrollBarEnabled = false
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
            // Preserve 1080p canvas alignment for YouTube TV Leanback
            if (currentUrl?.contains("youtube.com/tv") == true || wv.url?.contains("youtube.com/tv") == true) {
                wv.settings.textZoom = 100
                return
            }
            wv.settings.textZoom = currentZoomPercent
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
        val effectiveUrl = cachedClient?.prepareMainFrameUrl(url, context) ?: url
        val previousUrl = webView?.url ?: currentUrl
        currentUrl = effectiveUrl
        SecurityPolicy.activeDocumentUrl = effectiveUrl.takeIf { it != "about:blank" }
        if (effectiveUrl.contains("youtube.com/tv")) {
            lastTvEntryUrl = effectiveUrl
        } else if (!isAuthOrTrapUrl(effectiveUrl)) {
            lastTvEntryUrl = null
        }
        cachedClient?.setCurrentMainUrl(effectiveUrl)
        webView?.let { wv ->
            val prevHost = dev.veyra.tv.browser.filter.ContentBlocker.extractHostFromUrl(previousUrl)
            val nextHost = dev.veyra.tv.browser.filter.ContentBlocker.extractHostFromUrl(effectiveUrl)
            val isCrossSiteSwitch = !prevHost.isNullOrBlank() && !nextHost.isNullOrBlank() && !prevHost.equals(nextHost, ignoreCase = true)
            if (isCrossSiteSwitch) {
                try {
                    wv.evaluateJavascript(
                        """
                        (function() {
                            try {
                                var media = document.querySelectorAll('video, audio');
                                for (var i = 0; i < media.length; i++) {
                                    try { media[i].pause(); media[i].removeAttribute('src'); media[i].load(); } catch(e) {}
                                }
                                var frames = document.querySelectorAll('iframe');
                                for (var j = 0; j < frames.length; j++) {
                                    try { frames[j].src = 'about:blank'; frames[j].remove(); } catch(e) {}
                                }
                                window.stop();
                            } catch(e) {}
                        })();
                        """.trimIndent(),
                        null
                    )
                } catch (_: Throwable) {}
            }
            try { wv.stopLoading() } catch (_: Exception) {}
            if (effectiveUrl.contains("youtube.com/tv")) {
                wv.settings.userAgentString = SecurityPolicy.TV_LEANBACK_USER_AGENT
            } else {
                wv.settings.userAgentString = if (isDesktopMode) SecurityPolicy.DESKTOP_USER_AGENT else null
            }
            wv.loadUrl(effectiveUrl)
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
        val wv = webView ?: return
        if (!isPaused) {
            isPaused = true
            SecurityPolicy.flushCookies()
            wv.onPause()
            wv.pauseTimers()
        }
    }

    fun onResume() {
        val wv = webView ?: return
        if (isPaused) {
            isPaused = false
            wv.onResume()
            wv.resumeTimers()
        }
    }

    private var lastCrashTimestamp: Long = 0L
    private var lastCrashUrl: String? = null
    private var consecutiveRendererCrashes: Int = 0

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

    /**
     * Releases heavy media decoders and child iframes when returning to Home, then resets
     * to about:blank while keeping the warmed WebView process reusable for 75s.
     * Direct site-to-site switches in loadUrl() intentionally skip about:blank so browser
     * back-button history stays clean.
     */
    fun resetForHome() {
        SecurityPolicy.activeDocumentUrl = null
        val wv = webView ?: return
        try {
            wv.evaluateJavascript(
                """
                (function() {
                    try {
                        var media = document.querySelectorAll('video, audio');
                        for (var i = 0; i < media.length; i++) {
                            try { media[i].pause(); media[i].removeAttribute('src'); media[i].load(); } catch(e) {}
                        }
                        var frames = document.querySelectorAll('iframe');
                        for (var j = 0; j < frames.length; j++) {
                            try { frames[j].src = 'about:blank'; frames[j].remove(); } catch(e) {}
                        }
                        window.stop();
                    } catch(e) {}
                })();
                """.trimIndent(),
                null
            )
        } catch (_: Throwable) {}
        try {
            wv.stopLoading()
            if (wv.url != "about:blank") {
                wv.loadUrl("about:blank")
            }
        } catch (_: Throwable) {}
    }

    private fun ensureGlobalWebViewConfig() {
        if (globalWebViewConfigured) return
        globalWebViewConfigured = true
        val appContext = context.applicationContext
        try {
            val isDebuggable = (appContext.applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0
            WebView.setWebContentsDebuggingEnabled(isDebuggable)
        } catch (_: Throwable) {}
        try {
            if (androidx.webkit.WebViewFeature.isFeatureSupported(androidx.webkit.WebViewFeature.PROXY_OVERRIDE)) {
                androidx.webkit.ProxyController.getInstance().clearProxyOverride({}, {})
            }
        } catch (_: Throwable) {}
        try {
            if (androidx.webkit.WebViewFeature.isFeatureSupported(androidx.webkit.WebViewFeature.START_SAFE_BROWSING)) {
                androidx.webkit.WebViewCompat.startSafeBrowsing(appContext) { _ -> }
            }
        } catch (_: Throwable) {}
        SpeculativeLoadManager.markStarted()
    }

    /**
     * Parks the idle WebView by cleanly removing and destroying it when idle on Home
     * so Chromium releases the sandboxed renderer and GL buffers.
     * Cookies, localStorage, and Resume URL persist; loadWebPage() lazily recreates WebView on demand.
     */
    fun parkIdleWebView(isStillOnHome: () -> Boolean) {
        if (webView == null || !isStillOnHome()) return
        if (dev.veyra.tv.browser.BuildConfig.DEBUG) {
            android.util.Log.i("VeyraPark", "parkIdleWebView destroying idle WebView")
        }
        try {
            destroyWebView(isDeadProcess = false)
        } catch (_: Throwable) {}
        dev.veyra.tv.browser.storage.HeroThumbnailCache.evictMemoryCache()
        dev.veyra.tv.browser.storage.FaviconCache.evictMemoryCache()
        dev.veyra.tv.browser.storage.ContinueWatchingThumbCache.evictMemoryCache()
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
        SecurityPolicy.activeDocumentUrl = null
        isPaused = false
        webView?.let { wv ->
            SecurityPolicy.clearScriptHandlers(wv)
            container.removeView(wv)
            if (!isDeadProcess) {
                SecurityPolicy.flushCookies()
                try { wv.stopLoading() } catch (_: Throwable) {}
                try { wv.loadUrl("about:blank") } catch (_: Throwable) {}
                try { wv.clearHistory() } catch (_: Throwable) {}
                try { wv.clearCache(false) } catch (_: Throwable) {}
                try { wv.removeJavascriptInterface("VeyraBridge") } catch (_: Throwable) {}
                try { wv.webViewClient = android.webkit.WebViewClient() } catch (_: Throwable) {}
                try { wv.webChromeClient = null } catch (_: Throwable) {}
                try { wv.removeAllViews() } catch (_: Throwable) {}
            }
            wv.destroy()
        }
        webView = null
    }
}

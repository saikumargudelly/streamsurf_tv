package dev.veyra.tv.browser.engine

import android.os.Message
import android.view.View
import android.webkit.JsPromptResult
import android.webkit.JsResult
import android.webkit.PermissionRequest
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.widget.FrameLayout

/**
 * Custom WebChromeClient managing page progress, title updates, HTML5 video fullscreen transitions,
 * protected media DRM permissions for OTT streaming services, and popup suppression.
 */
class VeyraWebChromeClient(
    private val fullscreenContainer: FrameLayout,
    private val mainContainer: View,
    private val onProgressChangedCallback: (progress: Int) -> Unit,
    private val onTitleReceivedCallback: (title: String?) -> Unit,
    private val onFullscreenStateChanged: (isFullscreen: Boolean) -> Unit,
    private val onFaviconReceivedCallback: ((favicon: android.graphics.Bitmap) -> Unit)? = null,
    private val onCloseWindowCallback: (() -> Unit)? = null,
    private val onBlockedPopupCallback: ((targetUrl: String) -> Unit)? = null
) : WebChromeClient() {

    private var customView: View? = null
    private var customViewCallback: CustomViewCallback? = null
    private val transparentVideoPoster: android.graphics.Bitmap by lazy {
        android.graphics.Bitmap.createBitmap(1, 1, android.graphics.Bitmap.Config.ARGB_8888)
    }

    val isFullscreen: Boolean
        get() = customView != null

    override fun getDefaultVideoPoster(): android.graphics.Bitmap? = transparentVideoPoster

    override fun onReceivedIcon(view: WebView?, icon: android.graphics.Bitmap?) {
        super.onReceivedIcon(view, icon)
        if (icon != null && !icon.isRecycled) {
            onFaviconReceivedCallback?.invoke(icon)
        }
    }

    override fun onPermissionRequest(request: PermissionRequest?) {
        if (request == null) return
        val grantAction = {
            try {
                val requestedResources = request.resources ?: emptyArray()
                val grantedResources = mutableListOf<String>()

                for (resource in requestedResources) {
                    when (resource) {
                        PermissionRequest.RESOURCE_PROTECTED_MEDIA_ID -> {
                            // Grant access to DRM / Widevine protected media identifiers for OTT playback (Hotstar, Prime Video, etc.)
                            grantedResources.add(resource)
                        }
                    }
                }

                if (grantedResources.isNotEmpty()) {
                    request.grant(grantedResources.toTypedArray())
                } else {
                    request.deny()
                }
            } catch (_: Exception) {
                try { request.deny() } catch (_: Exception) {}
            }
        }

        if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) {
            grantAction()
        } else {
            mainContainer.post(grantAction)
        }
    }

    override fun onCreateWindow(
        view: WebView?,
        isDialog: Boolean,
        isUserGesture: Boolean,
        resultMsg: Message?
    ): Boolean {
        // Unsolicited popups and script-initiated popunders are blocked immediately (zero-allocation)
        if ((!isUserGesture && !RedirectGuard.hasRecentUserGesture()) || view == null) {
            return false
        }
        val currentUrl = view.url
        // In 10-foot YouTube TV Leanback mode, block target="_blank" / window.open() traps
        if (currentUrl?.contains("youtube.com/tv") == true) {
            return false
        }

        // Zero-allocation URL extraction from HitTestResult or focused node href
        val hit = view.hitTestResult
        var targetUrl: String? = if (hit.type == WebView.HitTestResult.SRC_ANCHOR_TYPE ||
            hit.type == WebView.HitTestResult.SRC_IMAGE_ANCHOR_TYPE
        ) {
            hit.extra
        } else {
            null
        }
        if (targetUrl.isNullOrBlank()) {
            val hrefMsg = view.handler?.obtainMessage()
            view.requestFocusNodeHref(hrefMsg)
            targetUrl = hrefMsg?.data?.getString("url")
        }

        if (targetUrl.isNullOrBlank()) {
            val transport = resultMsg?.obj as? WebView.WebViewTransport ?: return false
            val helper = try {
                WebView(view.context).apply {
                    settings.javaScriptEnabled = false
                    settings.domStorageEnabled = false
                }
            } catch (t: Throwable) {
                if (dev.veyra.tv.browser.BuildConfig.DEBUG) {
                    android.util.Log.w("VeyraPopup", "helper WebView alloc failed: ${t.message}")
                }
                return false
            }
            if (dev.veyra.tv.browser.BuildConfig.DEBUG) {
                android.util.Log.i(
                    "VeyraPopup",
                    "onCreateWindow helper allocated (gesture=$isUserGesture, hitType=${hit.type}, from=$currentUrl)"
                )
            }
            var handled = false
            var destroyed = false
            val destroyHelper = object : Runnable {
                override fun run() {
                    if (destroyed) return
                    destroyed = true
                    mainContainer.removeCallbacks(this)
                    if (!handled && dev.veyra.tv.browser.BuildConfig.DEBUG) {
                        android.util.Log.i("VeyraPopup", "helper timed out after 1500ms")
                    }
                    try { helper.stopLoading() } catch (_: Throwable) {}
                    try { helper.webViewClient = SafeTeardownWebViewClient } catch (_: Throwable) {}
                    try { helper.webChromeClient = null } catch (_: Throwable) {}
                    try { helper.removeAllViews() } catch (_: Throwable) {}
                    try { helper.destroy() } catch (_: Throwable) {}
                    if (dev.veyra.tv.browser.BuildConfig.DEBUG) {
                        android.util.Log.i("VeyraPopup", "helper destroyed (handled=$handled)")
                    }
                }
            }
            fun handoffAndDestroyDeferred(source: String, url: String?) {
                if (handled) return
                handled = true
                if (dev.veyra.tv.browser.BuildConfig.DEBUG) {
                    android.util.Log.i("VeyraPopup", "$source url=$url")
                }
                mainContainer.removeCallbacks(destroyHelper)
                mainContainer.post {
                    if (!url.isNullOrBlank() && url != "about:blank") {
                        handleExtractedPopupUrl(view, currentUrl, url)
                    }
                    destroyHelper.run()
                }
            }
            helper.webViewClient = object : android.webkit.WebViewClient() {
                override fun shouldOverrideUrlLoading(
                    w: WebView?,
                    request: android.webkit.WebResourceRequest?
                ): Boolean {
                    handoffAndDestroyDeferred("shouldOverrideUrlLoading", request?.url?.toString())
                    return true
                }

                override fun onPageStarted(
                    w: WebView?,
                    url: String?,
                    favicon: android.graphics.Bitmap?
                ) {
                    handoffAndDestroyDeferred("onPageStarted", url)
                }

                override fun onRenderProcessGone(
                    w: WebView?,
                    detail: android.webkit.RenderProcessGoneDetail?
                ): Boolean {
                    handled = true
                    mainContainer.removeCallbacks(destroyHelper)
                    mainContainer.post(destroyHelper)
                    return true
                }
            }
            mainContainer.postDelayed(destroyHelper, 1500L)
            return try {
                transport.webView = helper
                resultMsg.sendToTarget()
                true
            } catch (t: Throwable) {
                if (dev.veyra.tv.browser.BuildConfig.DEBUG) {
                    android.util.Log.w("VeyraPopup", "resultMsg.sendToTarget failed: ${t.message}")
                }
                mainContainer.post(destroyHelper)
                false
            }
        }
        if (dev.veyra.tv.browser.BuildConfig.DEBUG) {
            android.util.Log.i("VeyraPopup", "onCreateWindow fast-path url=$targetUrl (hitType=${hit.type})")
        }
        handleExtractedPopupUrl(view, currentUrl, targetUrl)
        return false
    }

    private fun handleExtractedPopupUrl(view: WebView, currentUrl: String?, targetUrl: String) {
        // Always reject non-HTTP(S) hijack schemes (intent://, market://, data:, javascript:, etc.)
        if (!dev.veyra.tv.browser.navigation.UrlHandler.isAllowedScheme(targetUrl)) {
            return
        }
        val shieldActive = dev.veyra.tv.browser.filter.ContentBlocker.isShieldActiveForUrl(currentUrl)
        if (shieldActive && dev.veyra.tv.browser.filter.ContentBlocker.shouldBlockNavigation(targetUrl)) {
            return
        }

        // Allow only same-site (eTLD+1) user-gesture links into the single active WebView;
        // notify MainActivity for cross-origin popups when Shield is active.
        if (RedirectGuard.isSameSite(currentUrl, targetUrl) || !shieldActive) {
            view.loadUrl(targetUrl)
        } else {
            onBlockedPopupCallback?.invoke(targetUrl)
        }
    }

    override fun onJsAlert(
        view: WebView?,
        url: String?,
        message: String?,
        result: JsResult?
    ): Boolean {
        // Suppress nuisance alert popups from shady ad networks
        result?.confirm()
        return true
    }

    override fun onJsConfirm(
        view: WebView?,
        url: String?,
        message: String?,
        result: JsResult?
    ): Boolean {
        // Cancel confirm dialogs to avoid auto-confirming destructive actions on OTT sites.
        // Ad/scam networks abuse confirm() as navigation traps; canceling is the safe default.
        result?.cancel()
        return true
    }

    override fun onJsPrompt(
        view: WebView?,
        url: String?,
        message: String?,
        defaultValue: String?,
        result: JsPromptResult?
    ): Boolean {
        result?.cancel()
        return true
    }

    override fun onProgressChanged(view: WebView?, newProgress: Int) {
        super.onProgressChanged(view, newProgress)
        onProgressChangedCallback(newProgress)
    }

    override fun onReceivedTitle(view: WebView?, title: String?) {
        super.onReceivedTitle(view, title)
        onTitleReceivedCallback(title)
    }

    override fun onConsoleMessage(consoleMessage: android.webkit.ConsoleMessage?): Boolean {
        if (consoleMessage != null && VeyraWebViewClient.DEBUG_AD_SKIP) {
            val msg = consoleMessage.message() ?: ""
            if (msg.contains("[ADSKIP-JS]")) {
                android.util.Log.d("[ADSKIP-JS]", "${consoleMessage.sourceId()}:${consoleMessage.lineNumber()} - $msg")
                return true
            }
        }
        return super.onConsoleMessage(consoleMessage)
    }

    override fun onShowCustomView(view: View?, callback: CustomViewCallback?) {
        if (customView != null) {
            callback?.onCustomViewHidden()
            return
        }

        customView = view
        customViewCallback = callback

        // DO NOT set mainContainer.visibility = View.GONE!
        // Setting the host WebView or its parent container to GONE signals Chromium's compositor
        // that the page is hidden, which suspends media decoding and causes video freezing or black screens.
        // Instead, bring fullscreenContainer to the front directly over the WebView.
        fullscreenContainer.setBackgroundColor(android.graphics.Color.BLACK)
        fullscreenContainer.visibility = View.VISIBLE
        fullscreenContainer.bringToFront()
        fullscreenContainer.removeAllViews()
        fullscreenContainer.addView(
            view,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        )

        // Request focus on fullscreen view for TV remote controls
        view?.isFocusable = true
        view?.isFocusableInTouchMode = true
        view?.requestFocus()

        onFullscreenStateChanged(true)
    }

    @Deprecated("Deprecated in Java")
    @Suppress("DEPRECATION")
    override fun onShowCustomView(view: View?, requestedOrientation: Int, callback: CustomViewCallback?) {
        onShowCustomView(view, callback)
    }

    override fun onHideCustomView() {
        if (customView == null) return

        // Hide custom view and restore standard UI
        fullscreenContainer.removeAllViews()
        fullscreenContainer.visibility = View.GONE
        customView = null

        customViewCallback?.onCustomViewHidden()
        customViewCallback = null

        onFullscreenStateChanged(false)
    }

    override fun onCloseWindow(window: WebView?) {
        super.onCloseWindow(window)
        onCloseWindowCallback?.invoke()
    }
}

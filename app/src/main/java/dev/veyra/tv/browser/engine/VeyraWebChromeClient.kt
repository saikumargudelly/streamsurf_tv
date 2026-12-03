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
    private val onCloseWindowCallback: (() -> Unit)? = null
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
        // Unsolicited popups and script-initiated popunders are blocked immediately
        if (!isUserGesture) {
            return false
        }
        // In 10-foot YouTube TV Leanback mode, block target="_blank" / window.open() traps
        if (view?.url?.contains("youtube.com/tv") == true) {
            return false
        }

        // Direct user gestures (e.g. user clicked a link with window.open or target="_blank")
        // Route to the single active WebView without opening rogue new windows
        if (resultMsg != null && view != null) {
            val hrefMsg = view.handler?.obtainMessage()
            view.requestFocusNodeHref(hrefMsg)
            val url = hrefMsg?.data?.getString("url")
            if (!url.isNullOrBlank() && !dev.veyra.tv.browser.filter.ContentBlocker.shouldBlockNavigation(url)) {
                view.loadUrl(url)
                return false
            }
        }
        return false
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

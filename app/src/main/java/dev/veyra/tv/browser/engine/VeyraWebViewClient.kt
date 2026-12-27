package dev.veyra.tv.browser.engine

import android.graphics.Bitmap
import android.net.Uri
import android.net.http.SslError
import android.os.Build
import android.webkit.RenderProcessGoneDetail
import android.webkit.SslErrorHandler
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import dev.veyra.tv.browser.BuildConfig
import dev.veyra.tv.browser.filter.ContentBlocker
import dev.veyra.tv.browser.navigation.UrlHandler
import dev.veyra.tv.browser.security.SecurityPolicy

/**
 * Custom WebViewClient with SSL verification enforcement, renderer crash recovery,
 * mobile-to-desktop URL normalization, dynamic user-agent handling, and advanced
 * ad/popup/redirect filtering.
 */
class VeyraWebViewClient(
    private val onPageStartedCallback: (url: String) -> Unit,
    private val onPageFinishedCallback: (url: String) -> Unit,
    private val onSslErrorCallback: (url: String, error: SslError) -> Unit,
    private val onRendererCrashCallback: (didCrash: Boolean) -> Unit,
    private val isDesktopModeSupplier: () -> Boolean = { true },
    private val onHistoryUpdatedCallback: ((url: String) -> Unit)? = null,
    private val onPageErrorCallback: (() -> Unit)? = null,
    private val onPageCommitVisibleCallback: ((url: String) -> Unit)? = null,
    private val isOnlineSupplier: () -> Boolean = { true },
    private val onMainFrameErrorCallback: ((errorCode: Int, description: String?, failingUrl: String) -> Unit)? = null,
    private val onUserGestureNavigationCallback: (() -> Unit)? = null
) : WebViewClient() {

    @Volatile
    private var currentMainUrl: String? = null

    @Volatile
    private var isTvSession: Boolean = false

    @Volatile
    var hasNetworkError: Boolean = false
        internal set

    @Volatile
    var lastFailedUrl: String? = null
        internal set

    @Volatile
    var errorInCurrentLoad: Boolean = false
        internal set

    private val httpFallbackHosts = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    private val pendingHttpsUpgrades = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    /**
     * Applies HTTPS-First upgrade for direct main-frame loads and records intentional navigation
     * in [RedirectGuard] so scheme transitions are never treated as unsolicited redirects.
     */
    fun prepareMainFrameUrl(url: String, context: android.content.Context?): String {
        val enabled = context?.let {
            dev.veyra.tv.browser.storage.BrowserPreferences.isHttpsFirstEnabled(it)
        } ?: true
        if (!enabled || !UrlHandler.shouldUpgradeToHttps(url, httpFallbackHosts)) {
            return url
        }
        val upgraded = UrlHandler.upgradeToHttpsIfNeeded(url, httpFallbackHosts)
        val host = ContentBlocker.extractHostFromUrl(upgraded)
        if (!host.isNullOrBlank()) {
            pendingHttpsUpgrades.add(host)
        }
        RedirectGuard.recordIntentionalLoad(upgraded)
        return upgraded
    }

    private fun tryFallbackToHttp(view: WebView?, failingUrl: String?): Boolean {
        val candidate = failingUrl?.takeIf { it.isNotBlank() } ?: currentMainUrl ?: return false
        if (!candidate.startsWith("https://", ignoreCase = true)) return false
        val host = ContentBlocker.extractHostFromUrl(candidate) ?: return false
        if (!pendingHttpsUpgrades.remove(host)) return false
        httpFallbackHosts.add(host)
        val fallbackUrl = UrlHandler.downgradeToHttp(candidate)
        currentMainUrl = fallbackUrl
        RedirectGuard.recordIntentionalLoad(fallbackUrl)
        if (BuildConfig.DEBUG) android.util.Log.d("VeyraNav", "HTTPS-First fallback to HTTP: $fallbackUrl")
        view?.post { view.loadUrl(fallbackUrl) }
        return true
    }

    fun setCurrentMainUrl(url: String?) {
        currentMainUrl = url
        SecurityPolicy.activeDocumentUrl = url?.takeIf { it != "about:blank" }
        if (url?.contains("youtube.com/tv") == true) {
            isTvSession = true
        } else if (url != null && !isYouTubeOrAuthHost(ContentBlocker.extractHostFromUrl(url))) {
            isTvSession = false
        }
    }

    private fun isYouTubeOrAuthHost(host: String?): Boolean {
        val h = host?.lowercase() ?: return false
        return h == "youtube.com" || h.endsWith(".youtube.com") ||
               h == "youtu.be" || h == "accounts.google.com"
    }

    private fun isNonTvProfileTrapHost(host: String?): Boolean {
        val h = host?.lowercase() ?: return false
        return h == "myaccount.google.com" ||
               h == "support.google.com" ||
               h == "policies.google.com"
    }

    private fun isFastPathMediaHost(host: String, mainHost: String? = null): Boolean {
        if (host == "googlevideo.com" || host.endsWith(".googlevideo.com") ||
            host == "ytimg.com" || host.endsWith(".ytimg.com") ||
            host == "ggpht.com" || host.endsWith(".ggpht.com")
        ) {
            return true
        }
        if ((host.startsWith("img") || host.startsWith("media")) &&
            (host.endsWith(".hotstar.com") || host.endsWith(".jiohotstar.com"))
        ) {
            return true
        }
        if (host.endsWith(".akamaized.net") &&
            !host.startsWith("hesads.") &&
            !host.startsWith("ads.") &&
            isOttMainHost(mainHost)
        ) {
            return true
        }
        return false
    }

    private fun isOttMainHost(host: String?): Boolean {
        if (host.isNullOrBlank()) return false
        val h = host.lowercase()
        return h == "hotstar.com" || h.endsWith(".hotstar.com") ||
            h == "jiohotstar.com" || h.endsWith(".jiohotstar.com") ||
            h == "jiocinema.com" || h.endsWith(".jiocinema.com") ||
            h == "sonyliv.com" || h.endsWith(".sonyliv.com") ||
            h == "zee5.com" || h.endsWith(".zee5.com")
    }

    override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
        val url = request?.url?.toString() ?: return true
        return handleUrlNavigation(view, url, request)
    }

    @Deprecated("Deprecated in Java")
    override fun shouldOverrideUrlLoading(view: WebView?, url: String?): Boolean {
        if (url == null) return true
        return handleUrlNavigation(view, url, null)
    }

    private fun handleUrlNavigation(view: WebView?, url: String, request: WebResourceRequest? = null): Boolean {
        val isMainFrame = request == null || request.isForMainFrame
        if (!isMainFrame) {
            return !UrlHandler.isAllowedScheme(url)
        }
        if (BuildConfig.DEBUG) android.util.Log.d("VeyraNav", "handleUrlNavigation: $url")
        // Enforce desktop YouTube when coming from m.youtube.com.
        // Post to defer out of the shouldOverrideUrlLoading callback to prevent double-navigation.
        if (url.startsWith("https://m.youtube.com")) {
            val desktopUrl = url.replace("https://m.youtube.com", "https://www.youtube.com")
            currentMainUrl = desktopUrl
            view?.post { view.loadUrl(desktopUrl) }
            return true
        }

        val targetHost = ContentBlocker.extractHostFromUrl(url)

        if (isTvSession) {
            if (isNonTvProfileTrapHost(targetHost)) {
                return true
            }
            val lowerUrl = url.lowercase()
            val isYoutubeHost = targetHost?.lowercase()?.let { it == "youtube.com" || it.endsWith(".youtube.com") } == true
            if (isYoutubeHost &&
                !lowerUrl.contains("youtube.com/tv") &&
                !lowerUrl.contains("/signin") &&
                !lowerUrl.contains("/logout") &&
                !lowerUrl.contains("consent.youtube.com")
            ) {
                val tvUrl = "https://www.youtube.com/tv"
                currentMainUrl = tvUrl
                view?.post {
                    view.settings.userAgentString = SecurityPolicy.TV_LEANBACK_USER_AGENT
                    view.loadUrl(tvUrl)
                }
                return true
            }
        }

        // UA is authoritatively set by VeyraWebViewController.loadUrl() and onPageStarted().
        // No UA mutation here to avoid triple-assignment per navigation.

        // Behavioral redirect, popunder, hijack-scheme, and filter-list navigation defense
        val isShieldActive = ContentBlocker.isShieldActiveForUrl(currentMainUrl)
        val isRedirect = request?.isRedirect == true
        val hasWebViewGesture = request?.hasGesture() == true
        if (hasWebViewGesture && !isRedirect) {
            onUserGestureNavigationCallback?.invoke()
        }
        if (RedirectGuard.shouldBlockNavigation(
                currentUrl = currentMainUrl,
                targetUrl = url,
                isRedirect = isRedirect,
                hasWebViewGesture = hasWebViewGesture,
                isShieldActive = isShieldActive
            )
        ) {
            if (BuildConfig.DEBUG) android.util.Log.d("VeyraNav", "Blocked by RedirectGuard/Shield: $url")
            return true
        }

        // Allow normal HTTPS/HTTP navigation within WebView and sync per-site Shield script immediately
        if (UrlHandler.isAllowedScheme(url)) {
            val httpsFirstEnabled = view?.context?.let {
                dev.veyra.tv.browser.storage.BrowserPreferences.isHttpsFirstEnabled(it)
            } ?: true
            if (isMainFrame && httpsFirstEnabled && UrlHandler.shouldUpgradeToHttps(url, httpFallbackHosts)) {
                val upgraded = UrlHandler.upgradeToHttpsIfNeeded(url, httpFallbackHosts)
                val upgradedHost = ContentBlocker.extractHostFromUrl(upgraded)
                if (!upgradedHost.isNullOrBlank()) {
                    pendingHttpsUpgrades.add(upgradedHost)
                }
                RedirectGuard.recordIntentionalLoad(upgraded)
                currentMainUrl = upgraded
                if (BuildConfig.DEBUG) android.util.Log.d("VeyraNav", "HTTPS-First upgrade: $url -> $upgraded")
                view?.post { view.loadUrl(upgraded) }
                return true
            }

            currentMainUrl = url
            val level = view?.context?.let {
                dev.veyra.tv.browser.storage.BrowserPreferences.getShieldLevel(it)
            } ?: dev.veyra.tv.browser.storage.BrowserPreferences.ShieldLevel.STANDARD
            SecurityPolicy.syncShieldDocumentStartScript(view, ContentBlocker.isShieldActiveForUrl(url), level)
            return false
        }

        // Block unsafe schemes or custom app intents
        if (BuildConfig.DEBUG) android.util.Log.d("VeyraNav", "Blocked unsafe scheme: $url")
        return true
    }

    override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
        super.onPageStarted(view, url, favicon)
        if (WebErrorRecovery.isErrorPageUrl(url)) {
            if (BuildConfig.DEBUG) android.util.Log.d("VeyraNav", "Ignoring Chromium error page start: $url")
            return
        }
        if (BuildConfig.DEBUG) android.util.Log.d("VeyraNav", "onPageStarted: $url")
        errorInCurrentLoad = false
        currentMainUrl = url
        if (url != null && url != "about:blank") {
            ContentBlocker.resetPageBlockedCount()
            SecurityPolicy.activeDocumentUrl = url
            dev.veyra.tv.browser.media.ExternalMediaLauncher.clearDetectedStreams()
        }
        if (url?.contains("youtube.com/tv") == true) {
            isTvSession = true
        } else if (url != null && !isYouTubeOrAuthHost(ContentBlocker.extractHostFromUrl(url))) {
            isTvSession = false
        }
        val targetUa = if (url?.contains("youtube.com/tv") == true ||
            (isTvSession && url?.contains("youtube.com") == true && url.contains("/signin") != true && url.contains("/logout") != true)
        ) {
            SecurityPolicy.TV_LEANBACK_USER_AGENT
        } else if (isDesktopModeSupplier()) {
            SecurityPolicy.DESKTOP_USER_AGENT
        } else {
            null
        }
        if (view?.settings?.userAgentString != targetUa) {
            view?.settings?.userAgentString = targetUa
        }
        // Keep per-site Shield document-start script synchronized on every main-frame load
        val level = view?.context?.let {
            dev.veyra.tv.browser.storage.BrowserPreferences.getShieldLevel(it)
        } ?: dev.veyra.tv.browser.storage.BrowserPreferences.ShieldLevel.STANDARD
        SecurityPolicy.syncShieldDocumentStartScript(view, ContentBlocker.isShieldActiveForUrl(url), level)
        // injectDesktopEnvironment only when DOCUMENT_START_SCRIPT is unavailable (checked inside).
        injectDesktopEnvironment(view, url)
        // Cosmetic rules are applied once in onPageCommitVisible — not here — to avoid triple injection.
        url?.let { onPageStartedCallback(it) }
    }

    override fun shouldInterceptRequest(
        view: WebView?,
        request: WebResourceRequest?
    ): WebResourceResponse? {
        try {
            if (request != null && !request.isForMainFrame) {
                val url = request.url?.toString() ?: ""
                val requestHost = request.url?.host?.lowercase() ?: ""
                if (url.isNotEmpty()) {
                    dev.veyra.tv.browser.media.ExternalMediaLauncher.recordMediaOrSubtitle(
                        url = url,
                        requestHeaders = request.requestHeaders
                    )
                }

                // O(1) fast-path for high-frequency media CDNs and trusted static JS/CSS/thumbnail chunks
                val mainHost = ContentBlocker.extractHostFromUrl(currentMainUrl)
                if (isFastPathMediaHost(requestHost, mainHost) ||
                    url.contains("/_next/static/") ||
                    url.contains("/assets-x/")
                ) {
                    return null
                }

                // Fast-path bypass for live HLS/DASH streaming chunks when not an ad-stitching host
                val isAdStitchHost = requestHost.contains("doubleclick.net") ||
                    requestHost.contains("googlesyndication.com") ||
                    requestHost.contains("googleadservices.com") ||
                    requestHost.contains("pubads") ||
                    requestHost.contains("hesads")
                if (!isAdStitchHost) {
                    val qIdx = url.indexOf('?')
                    val pathPart = if (qIdx > 0) url.substring(0, qIdx) else url
                    if (pathPart.endsWith(".m4s", ignoreCase = true) ||
                        pathPart.endsWith(".ts", ignoreCase = true) ||
                        pathPart.endsWith(".aac", ignoreCase = true)
                    ) {
                        return null
                    }
                    if (pathPart.endsWith(".m3u8", ignoreCase = true)) {
                        if (ContentBlocker.isShieldActiveForUrl(currentMainUrl)) {
                            val stripped = dev.veyra.tv.browser.filter.HlsAdStripper.maybeStripManifest(
                                url = url,
                                request = request,
                                mainUrl = currentMainUrl
                            )
                            if (stripped != null) return stripped
                        }
                        return null
                    }
                    if (pathPart.endsWith(".mpd", ignoreCase = true)) {
                        if (ContentBlocker.isShieldActiveForUrl(currentMainUrl)) {
                            val stripped = dev.veyra.tv.browser.filter.DashAdStripper.maybeStripManifest(
                                url = url,
                                request = request,
                                mainUrl = currentMainUrl
                            )
                            if (stripped != null) return stripped
                        }
                        return null
                    }
                }

                // Intercept network ads, surrogates, and tracking requests using filter engine
                val blockedResponse = ContentBlocker.shouldIntercept(view, request, currentMainUrl)
                if (blockedResponse != null) {
                    if (DEBUG_AD_SKIP) {
                        val lowerUrl = url.lowercase()
                        if (lowerUrl.contains("youtube") ||
                            lowerUrl.contains("googlevideo") ||
                            lowerUrl.contains("doubleclick") ||
                            lowerUrl.contains("hotstar") ||
                            lowerUrl.contains("akamai") ||
                            lowerUrl.contains(".m3u8") ||
                            lowerUrl.contains(".mpd") ||
                            lowerUrl.contains(".ts") ||
                            lowerUrl.contains(".m4s")
                        ) {
                            android.util.Log.d("[ADBLOCK-NET]", "BLOCKED: method=${request.method} status=${blockedResponse.statusCode} mime=${blockedResponse.mimeType} url=$url")
                        }
                    }
                    return blockedResponse
                }

                // For legitimate streaming subresources (DRM licenses, media manifests .m3u8/.mpd, video segments .mp4/.m4s/.ts),
                // pass through cleanly
                if (dev.veyra.tv.browser.filter.FilterListAdBlockingEngine.isMediaOrStreamingResource(url, requestHost, request)) {
                    return super.shouldInterceptRequest(view, request)
                }
            }
        } catch (_: Throwable) {
            return super.shouldInterceptRequest(view, request)
        }
        return super.shouldInterceptRequest(view, request)
    }

    @Deprecated("Deprecated in Java")
    override fun shouldInterceptRequest(view: WebView?, url: String?): WebResourceResponse? {
        try {
            if (url != null) {
                val host = ContentBlocker.extractHostFromUrl(url) ?: ""
                val mainHost = ContentBlocker.extractHostFromUrl(currentMainUrl)
                if (isFastPathMediaHost(host, mainHost) ||
                    url.contains("/_next/static/") ||
                    url.contains("/assets-x/")
                ) {
                    return null
                }
                val blockedResponse = ContentBlocker.shouldInterceptUrl(url, currentMainUrl)
                if (blockedResponse != null) {
                    if (DEBUG_AD_SKIP) {
                        val lowerUrl = url.lowercase()
                        if (lowerUrl.contains("youtube") ||
                            lowerUrl.contains("googlevideo") ||
                            lowerUrl.contains("doubleclick") ||
                            lowerUrl.contains("hotstar") ||
                            lowerUrl.contains("akamai") ||
                            lowerUrl.contains(".m3u8") ||
                            lowerUrl.contains(".mpd") ||
                            lowerUrl.contains(".ts") ||
                            lowerUrl.contains(".m4s")
                        ) {
                            android.util.Log.d("[ADBLOCK-NET]", "BLOCKED: status=${blockedResponse.statusCode} mime=${blockedResponse.mimeType} url=$url")
                        }
                    }
                    return blockedResponse
                }

                if (dev.veyra.tv.browser.filter.FilterListAdBlockingEngine.isMediaOrStreamingResource(url, host)) {
                    return super.shouldInterceptRequest(view, url)
                }
            }
        } catch (_: Throwable) {
            return super.shouldInterceptRequest(view, url)
        }
        return super.shouldInterceptRequest(view, url)
    }

    companion object {
        const val DEBUG_AD_SKIP = false
        /**
         * Returns true if the given URL string belongs to a known OTT streaming platform.
         * Used internally for streaming protection decisions and tested by unit tests.
         * Note: OttPlatformRegistry.findByUrl() is the richer equivalent for production navigation.
         */
        @JvmStatic
        fun isOttPlatform(text: String): Boolean {
            val lower = text.lowercase()
            return lower.contains("hotstar") ||
                   lower.contains("jiohotstar") ||
                   lower.contains("starott") ||
                   lower.contains("disney") ||
                   lower.contains("netflix") ||
                   lower.contains("primevideo") ||
                   lower.contains("amazon.") ||
                   lower.contains("akamaized.net") ||
                   lower.contains("boltdns.net") ||
                   lower.contains("conviva") ||
                   lower.contains("widevine")
        }
    }

    private fun injectFallbackSiteScripts(view: WebView?, url: String?) {
        if (SecurityPolicy.documentStartScriptsRegistered) return
        if (url?.contains("youtube.com") == true) {
            view?.evaluateJavascript(SecurityPolicy.YOUTUBE_AD_SHIELD_SCRIPT.trimIndent(), null)
        } else if (url?.contains("hotstar.com") == true || url?.contains("jiohotstar.com") == true) {
            view?.evaluateJavascript(SecurityPolicy.DESKTOP_INJECTION_SCRIPT.trimIndent(), null)
        } else if (url?.contains("primevideo.com") == true || url?.contains("amazon.in") == true || url?.contains("amazon.com") == true) {
            view?.evaluateJavascript(SecurityPolicy.PRIME_VIDEO_AD_SHIELD_SCRIPT.trimIndent(), null)
        }
    }

    override fun onPageCommitVisible(view: WebView?, url: String?) {
        super.onPageCommitVisible(view, url)
        if (WebErrorRecovery.isErrorPageUrl(url) || errorInCurrentLoad) {
            return
        }
        ContentBlocker.applyCosmeticRules(view, url)
        injectFallbackSiteScripts(view, url)
        url?.let { onPageCommitVisibleCallback?.invoke(it) }
    }

    override fun onPageFinished(view: WebView?, url: String?) {
        super.onPageFinished(view, url)
        if (WebErrorRecovery.isErrorPageUrl(url) || errorInCurrentLoad) {
            if (BuildConfig.DEBUG) android.util.Log.d("VeyraNav", "Ignoring failed/error page finish: $url")
            return
        }
        if (BuildConfig.DEBUG) android.util.Log.d("VeyraNav", "onPageFinished: $url")
        if (!errorInCurrentLoad && url != "about:blank") {
            hasNetworkError = false
            lastFailedUrl = null
            if (url?.startsWith("https://", ignoreCase = true) == true) {
                ContentBlocker.extractHostFromUrl(url)?.let { pendingHttpsUpgrades.remove(it) }
            }
        }
        injectFallbackSiteScripts(view, url)
        if (url?.contains("youtube.com/tv", ignoreCase = true) == true &&
            view?.context?.let { dev.veyra.tv.browser.storage.BrowserPreferences.isSponsorBlockEnabled(it) } == true
        ) {
            view.evaluateJavascript(dev.veyra.tv.browser.filter.SponsorBlockClient.buildYouTubeTvBridgeScript(), null)
        }
        url?.let { onPageFinishedCallback(it) }
    }

    override fun doUpdateVisitedHistory(view: WebView?, url: String?, isReload: Boolean) {
        super.doUpdateVisitedHistory(view, url, isReload)
        if (BuildConfig.DEBUG) android.util.Log.d("VeyraNav", "doUpdateVisitedHistory: $url")
        url?.let { onHistoryUpdatedCallback?.invoke(it) }
    }

    override fun onReceivedError(view: WebView?, request: WebResourceRequest?, error: WebResourceError?) {
        if (request?.isForMainFrame == true) {
            val code = error?.errorCode ?: ERROR_UNKNOWN
            val desc = error?.description?.toString()
            val rawUrl = request.url?.toString()
            handleMainFrameError(view, code, desc, rawUrl)
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onReceivedError(view: WebView?, errorCode: Int, description: String?, failingUrl: String?) {
        if (failingUrl == null || failingUrl == currentMainUrl || failingUrl == view?.url) {
            handleMainFrameError(view, errorCode, description, failingUrl)
        }
    }

    private fun handleMainFrameError(view: WebView?, errorCode: Int, description: String?, failingUrl: String?) {
        val targetUrl = failingUrl
            ?.takeIf { it.isNotBlank() && !WebErrorRecovery.isErrorPageUrl(it) }
            ?: currentMainUrl?.takeUnless { WebErrorRecovery.isErrorPageUrl(it) }
            ?: view?.url?.takeUnless { WebErrorRecovery.isErrorPageUrl(it) }
            ?: ""
        android.util.Log.e("VeyraNav", "onReceivedError ($errorCode): $description for host=${UrlHandler.extractHostForLog(targetUrl)}")

        if (WebErrorRecovery.isBenignError(errorCode, description)) {
            return
        }

        val isOnline = isOnlineSupplier()
        if (WebErrorRecovery.shouldAttemptHttpsFallback(targetUrl, errorCode, isOnline) &&
            tryFallbackToHttp(view, targetUrl)
        ) {
            return
        }

        errorInCurrentLoad = true
        if (isRecoverableNetworkError(errorCode) || WebErrorRecovery.isOfflineError(isOnline, description)) {
            hasNetworkError = true
            lastFailedUrl = targetUrl.ifBlank { lastFailedUrl }
        }
        val callback = onMainFrameErrorCallback
        if (callback != null) {
            callback.invoke(errorCode, description, targetUrl)
        } else {
            onPageErrorCallback?.invoke()
        }
    }

    private fun isRecoverableNetworkError(errorCode: Int): Boolean {
        return errorCode == ERROR_HOST_LOOKUP ||
            errorCode == ERROR_CONNECT ||
            errorCode == ERROR_TIMEOUT ||
            errorCode == ERROR_IO ||
            errorCode == ERROR_UNKNOWN
    }

    override fun onReceivedHttpError(view: WebView?, request: WebResourceRequest?, errorResponse: WebResourceResponse?) {
        super.onReceivedHttpError(view, request, errorResponse)
        if (request?.isForMainFrame == true) {
            val statusCode = errorResponse?.statusCode ?: 0
            android.util.Log.e("VeyraNav", "onReceivedHttpError ($statusCode): host=${UrlHandler.extractHostForLog(request.url?.toString())}")
            if (statusCode >= 500) {
                onPageErrorCallback?.invoke()
            }
        }
    }

    /**
     * Injects scriptlet runtime and environment protections at page start if document-start
     * script injection is not supported by the platform WebView, ensuring Widevine fallback,
     * client hints, and declarative ad pruners are active.
     */
    private fun injectDesktopEnvironment(view: WebView?, currentUrl: String?) {
        if (!androidx.webkit.WebViewFeature.isFeatureSupported(androidx.webkit.WebViewFeature.DOCUMENT_START_SCRIPT)) {
            if (ContentBlocker.isShieldActiveForUrl(currentUrl)) {
                val level = view?.context?.let {
                    dev.veyra.tv.browser.storage.BrowserPreferences.getShieldLevel(it)
                } ?: dev.veyra.tv.browser.storage.BrowserPreferences.ShieldLevel.STANDARD
                view?.evaluateJavascript(SecurityPolicy.buildShieldDocumentStartScript(level), null)
            }
            view?.evaluateJavascript(SecurityPolicy.DESKTOP_INJECTION_SCRIPT.trimIndent(), null)
            if (currentUrl?.contains("youtube.com") == true) {
                view?.evaluateJavascript(SecurityPolicy.YOUTUBE_AD_SHIELD_SCRIPT.trimIndent(), null)
            }
        }
    }

    /**
     * Strict SSL error handling. Rejects invalid TLS certificates.
     * Cancels the request immediately without ever proceeding.
     * Main-frame TLS failures notify the activity to display a security warning;
     * subresource TLS failures are canceled silently to protect the main browsing session.
     */
    override fun onReceivedSslError(view: WebView?, handler: SslErrorHandler?, error: SslError?) {
        handler?.cancel()
        val failingUrl = error?.url ?: ""
        val mainUrl = currentMainUrl ?: ""

        val isMainFrame = failingUrl.isBlank() ||
                mainUrl.isBlank() ||
                isMatchingMainUrl(failingUrl, mainUrl)

        if (isMainFrame && error != null) {
            val targetUrl = failingUrl.ifBlank { mainUrl }
            if (tryFallbackToHttp(view, targetUrl)) {
                return
            }
            onSslErrorCallback(targetUrl, error)
        }
    }

    private fun isMatchingMainUrl(failingUrl: String, mainUrl: String): Boolean {
        if (failingUrl.equals(mainUrl, ignoreCase = true)) return true
        val failingClean = failingUrl.trimEnd('/')
        val mainClean = mainUrl.trimEnd('/')
        if (failingClean.equals(mainClean, ignoreCase = true)) return true
        return try {
            val failingUri = Uri.parse(failingUrl)
            val mainUri = Uri.parse(mainUrl)
            failingUri.scheme.equals(mainUri.scheme, ignoreCase = true) &&
                    failingUri.host.equals(mainUri.host, ignoreCase = true) &&
                    failingUri.path == mainUri.path
        } catch (_: Exception) {
            false
        }
    }

    override fun onRenderProcessGone(view: WebView?, detail: RenderProcessGoneDetail?): Boolean {
        val didCrash = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            detail?.didCrash() ?: false
        } else {
            true
        }
        try {
            (view?.parent as? android.view.ViewGroup)?.removeView(view)
            view?.destroy()
        } catch (_: Throwable) {}
        onRendererCrashCallback(didCrash)
        return true
    }
}

/**
 * Shared, allocation-free placeholder client attached right before WebView.destroy()
 * so late renderer termination cannot crash the host process.
 */
internal object SafeTeardownWebViewClient : WebViewClient() {
    override fun onRenderProcessGone(view: WebView?, detail: RenderProcessGoneDetail?): Boolean {
        try {
            (view?.parent as? android.view.ViewGroup)?.removeView(view)
            view?.destroy()
        } catch (_: Throwable) {}
        return true
    }
}

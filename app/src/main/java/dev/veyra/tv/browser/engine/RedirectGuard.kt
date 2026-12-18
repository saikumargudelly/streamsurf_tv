package dev.veyra.tv.browser.engine

import dev.veyra.tv.browser.filter.ContentBlocker
import dev.veyra.tv.browser.navigation.UrlHandler

/**
 * Pure-Kotlin behavioral redirect, popunder, and hijack-scheme guard.
 * Zero Android dependencies so all heuristics are directly JVM unit-testable.
 */
object RedirectGuard {

    const val USER_GESTURE_WINDOW_MS = 2_500L
    const val REDIRECT_CHAIN_WINDOW_MS = 2_000L
    const val INTENTIONAL_LOAD_WINDOW_MS = 4_000L
    const val MAX_CROSS_ORIGIN_REDIRECT_HOPS = 2

    @Volatile
    private var lastUserGestureMs: Long = 0L

    @Volatile
    private var lastIntentionalLoadMs: Long = 0L

    @Volatile
    private var lastIntentionalHost: String? = null

    @Volatile
    private var lastRedirectHopMs: Long = 0L

    @Volatile
    private var crossOriginRedirectCount: Int = 0

    fun recordUserGesture(nowMs: Long = System.currentTimeMillis()) {
        lastUserGestureMs = nowMs
    }

    fun recordIntentionalLoad(url: String?, nowMs: Long = System.currentTimeMillis()) {
        lastIntentionalLoadMs = nowMs
        lastIntentionalHost = UrlHandler.extractRegistrableDomain(url).takeIf { it.isNotBlank() }
        crossOriginRedirectCount = 0
        lastRedirectHopMs = 0L
    }

    fun hasRecentUserGesture(nowMs: Long = System.currentTimeMillis()): Boolean {
        val last = lastUserGestureMs
        return last > 0L && (nowMs - last) in 0L..USER_GESTURE_WINDOW_MS
    }

    fun isRecentIntentionalLoad(nowMs: Long = System.currentTimeMillis()): Boolean {
        val last = lastIntentionalLoadMs
        return last > 0L && (nowMs - last) in 0L..INTENTIONAL_LOAD_WINDOW_MS
    }

    internal fun resetForTest() {
        lastUserGestureMs = 0L
        lastIntentionalLoadMs = 0L
        lastIntentionalHost = null
        lastRedirectHopMs = 0L
        crossOriginRedirectCount = 0
    }

    fun isAuthOrSsoUrl(url: String?): Boolean {
        val lower = url?.lowercase() ?: return false
        return lower.contains("accounts.google.") ||
            lower.contains("/oauth") ||
            lower.contains("/signin") ||
            lower.contains("/sign-in") ||
            lower.contains("/login") ||
            lower.contains("/auth") ||
            lower.contains("consent.youtube.com")
    }

    fun isSameSite(urlA: String?, urlB: String?): Boolean {
        val domA = UrlHandler.extractRegistrableDomain(urlA)
        val domB = UrlHandler.extractRegistrableDomain(urlB)
        return domA.isNotBlank() && domB.isNotBlank() && domA.equals(domB, ignoreCase = true)
    }

    /**
     * Evaluates whether a main-frame navigation should be blocked.
     *
     * Returns true to block (cancel) the navigation.
     */
    fun shouldBlockNavigation(
        currentUrl: String?,
        targetUrl: String,
        isRedirect: Boolean,
        hasWebViewGesture: Boolean,
        nowMs: Long = System.currentTimeMillis(),
        isShieldActive: Boolean = true,
        navFilterMatches: (String) -> Boolean = { ContentBlocker.shouldBlockNavigation(it) }
    ): Boolean {
        // 1. Always reject non-HTTP(S) hijack schemes (intent://, market://, data:, javascript:, etc.)
        if (!UrlHandler.isAllowedScheme(targetUrl)) {
            return true
        }

        // 2. Respect per-site Shield bypass for HTTP(S) navigations
        if (!isShieldActive) {
            return false
        }

        val isCrossOrigin = !currentUrl.isNullOrBlank() && !isSameSite(currentUrl, targetUrl)
        val hasGesture = hasWebViewGesture || hasRecentUserGesture(nowMs)
        val isIntentional = isRecentIntentionalLoad(nowMs)
        val isAuth = isAuthOrSsoUrl(targetUrl) || isAuthOrSsoUrl(currentUrl)

        // 3. Multi-hop cross-origin redirect chain guard (exempt auth/SSO and intentional loads)
        if (isRedirect && isCrossOrigin && !isAuth && !isIntentional) {
            if (nowMs - lastRedirectHopMs <= REDIRECT_CHAIN_WINDOW_MS) {
                crossOriginRedirectCount++
            } else {
                crossOriginRedirectCount = 1
            }
            lastRedirectHopMs = nowMs
            if (crossOriginRedirectCount >= MAX_CROSS_ORIGIN_REDIRECT_HOPS) {
                return true
            }
        } else if (!isRedirect) {
            crossOriginRedirectCount = 0
        }

        // 4. Filter-list / popup-pattern check on redirect, non-gesture, or cross-origin navigations
        if ((isRedirect || !hasGesture || isCrossOrigin) && navFilterMatches(targetUrl)) {
            return true
        }

        // 5. Block unsolicited cross-origin navigations with no user gesture and no intentional load
        if (isCrossOrigin && !hasGesture && !isIntentional && !isAuth) {
            return true
        }

        return false
    }
}

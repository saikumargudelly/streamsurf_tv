package dev.veyra.tv.browser.engine

import java.net.URI

/**
 * Snapshot of one entry in WebView's back/forward list.
 */
data class HistoryEntry(
    val index: Int,
    val url: String
)

/**
 * Pure input state for deciding how BACK should behave in the browser screen.
 */
data class BackDecisionContext(
    val isOverlayOpen: Boolean = false,
    val isToolbarVisible: Boolean = false,
    val isFullscreen: Boolean = false,
    val isErrorOverlayVisible: Boolean = false,
    val isInTvApp: Boolean = false,
    val isLongPress: Boolean = false,
    val currentUrl: String? = null,
    val history: List<HistoryEntry> = emptyList(),
    val currentIndex: Int = -1,
    val sessionStartIndex: Int = 0,
    val sessionRedirectUrls: Set<String> = emptySet(),
    val sessionRedirectIndices: Set<Int> = emptySet(),
    val isAuthOrTrapUrl: (String) -> Boolean = { false }
)

/**
 * Action produced by [BackNavigationDecider.decide].
 */
sealed class BackDecision {
    data object DismissOverlay : BackDecision()
    data object HideToolbar : BackDecision()
    data object ExitFullscreen : BackDecision()
    data object ShowToolbar : BackDecision()
    data object DelegateToWebViewBackOrExit : BackDecision()
    data class GoBackTo(val targetIndex: Int, val targetUrl: String) : BackDecision()
    data object ExitToHome : BackDecision()
}

/**
 * Pure Kotlin decision engine for browser BACK navigation.
 *
 * Guarantees:
 * - Overlays, toolbar, fullscreen player, and error overlay are handled before history navigation.
 * - Never navigates to an entry earlier than [BackDecisionContext.sessionStartIndex] (no leaking
 *   into previous Home-launched sessions).
 * - Skips blank/internal URLs, auth/trap pages, initial pre-gesture redirect stubs, and
 *   normalized duplicate entries matching the current URL.
 */
object BackNavigationDecider {

    fun decide(ctx: BackDecisionContext): BackDecision {
        if (ctx.isOverlayOpen) return BackDecision.DismissOverlay
        if (ctx.isToolbarVisible) return BackDecision.HideToolbar
        if (ctx.isFullscreen && !ctx.isInTvApp) return BackDecision.ExitFullscreen
        if (ctx.isErrorOverlayVisible) return BackDecision.ExitToHome

        if (ctx.isInTvApp) {
            return if (ctx.isLongPress) {
                BackDecision.ShowToolbar
            } else {
                BackDecision.DelegateToWebViewBackOrExit
            }
        }

        val target = findBackTarget(
            history = ctx.history,
            currentIndex = ctx.currentIndex,
            sessionStartIndex = ctx.sessionStartIndex,
            currentUrl = ctx.currentUrl,
            sessionRedirectUrls = ctx.sessionRedirectUrls,
            sessionRedirectIndices = ctx.sessionRedirectIndices,
            isAuthOrTrapUrl = ctx.isAuthOrTrapUrl
        )
        return if (target != null) {
            BackDecision.GoBackTo(target.index, target.url)
        } else {
            BackDecision.ExitToHome
        }
    }

    /**
     * Finds the nearest valid history entry to step back to within the current session,
     * or returns null if BACK should exit to Home.
     */
    fun findBackTarget(
        history: List<HistoryEntry>,
        currentIndex: Int,
        sessionStartIndex: Int,
        currentUrl: String? = null,
        sessionRedirectUrls: Set<String> = emptySet(),
        sessionRedirectIndices: Set<Int> = emptySet(),
        isAuthOrTrapUrl: (String) -> Boolean = { false }
    ): HistoryEntry? {
        if (history.isEmpty() || currentIndex <= 0) return null
        val lowerBound = sessionStartIndex.coerceAtLeast(0)
        if (currentIndex <= lowerBound) return null

        val normalizedCurrent = normalizeForComparison(
            currentUrl ?: history.getOrNull(currentIndex)?.url
        )
        val normalizedRedirects = if (sessionRedirectUrls.isEmpty()) {
            emptySet()
        } else {
            sessionRedirectUrls.mapNotNull { normalizeForComparison(it) }.toSet()
        }
        val upperBound = minOf(currentIndex - 1, history.lastIndex)
        val leadingRedirectEndIndex = if (normalizedRedirects.isEmpty()) {
            lowerBound - 1
        } else {
            var idx = lowerBound
            while (idx <= upperBound) {
                val entryUrl = history[idx].url
                if (isSkippableBlankUrl(entryUrl)) {
                    idx++
                    continue
                }
                val norm = normalizeForComparison(entryUrl)
                if (norm != null && norm in normalizedRedirects) {
                    idx++
                } else {
                    break
                }
            }
            idx - 1
        }

        for (i in upperBound downTo lowerBound) {
            if (i in sessionRedirectIndices) continue
            val entry = history[i]
            val url = entry.url
            if (isSkippableBlankUrl(url)) continue
            if (isAuthOrTrapUrl(url)) continue
            val normalizedEntry = normalizeForComparison(url) ?: continue
            if (i <= leadingRedirectEndIndex && normalizedEntry in normalizedRedirects) continue
            if (normalizedCurrent != null && normalizedEntry == normalizedCurrent) continue
            return entry
        }
        return null
    }

    fun isSkippableBlankUrl(url: String?): Boolean {
        if (url.isNullOrBlank()) return true
        val lower = url.trim().lowercase()
        return lower == "about:blank" ||
            lower.startsWith("about:") ||
            lower.startsWith("data:") ||
            lower.startsWith("javascript:")
    }

    /**
     * Normalizes a URL for duplicate/redirect comparison while preserving distinct paths,
     * query strings, and non-empty SPA hash routes (e.g., `#/watch` vs `#/`).
     */
    fun normalizeForComparison(rawUrl: String?): String? {
        if (rawUrl.isNullOrBlank()) return null
        val trimmed = rawUrl.trim()
        if (isSkippableBlankUrl(trimmed)) return null
        return try {
            val uri = URI(trimmed)
            val scheme = (uri.scheme ?: "").lowercase()
            val rawHost = (uri.host ?: "").lowercase()
            val host = if (rawHost.startsWith("www.")) rawHost.removePrefix("www.") else rawHost
            val port = when {
                uri.port == -1 -> ""
                scheme == "https" && uri.port == 443 -> ""
                scheme == "http" && uri.port == 80 -> ""
                else -> ":${uri.port}"
            }
            val rawPath = uri.rawPath.orEmpty()
            val path = when {
                rawPath.isEmpty() -> "/"
                rawPath.length > 1 && rawPath.endsWith("/") -> rawPath.trimEnd('/')
                else -> rawPath
            }
            val query = uri.rawQuery?.takeIf { it.isNotEmpty() }?.let { "?$it" }.orEmpty()
            val fragment = uri.rawFragment?.takeIf { it.isNotEmpty() && it != "/" }?.let { "#$it" }.orEmpty()
            if (scheme.isNotEmpty() && host.isNotEmpty()) {
                "$scheme://$host$port$path$query$fragment"
            } else {
                trimmed.lowercase().trimEnd('/')
            }
        } catch (_: Throwable) {
            trimmed.lowercase().trimEnd('/')
        }
    }
}

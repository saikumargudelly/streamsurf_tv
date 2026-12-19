package dev.veyra.tv.browser.engine

import dev.veyra.tv.browser.navigation.UrlHandler

/**
 * Pure-Kotlin error classification, copy mapping, HTTPS-First fallback gating,
 * and 2-step backoff retry state machine. Zero Android dependencies so all rules
 * are directly JVM unit-testable.
 */
object WebErrorRecovery {

    val RETRY_DELAYS_MS: LongArray = longArrayOf(600L, 1_500L)

    const val ERROR_PAGE_SCHEME = "chrome-error://"

    // Matches android.webkit.WebViewClient error constants for pure-JVM testability.
    const val ERROR_UNKNOWN = -1
    const val ERROR_HOST_LOOKUP = -2
    const val ERROR_CONNECT = -6
    const val ERROR_IO = -7
    const val ERROR_TIMEOUT = -8
    const val ERROR_UNSUPPORTED_SCHEME = -10
    const val ERROR_FAILED_SSL_HANDSHAKE = -11

    fun isErrorPageUrl(url: String?): Boolean {
        if (url.isNullOrBlank()) return false
        return url.trim().startsWith(ERROR_PAGE_SCHEME, ignoreCase = true)
    }

    fun isBenignError(errorCode: Int, description: String?): Boolean {
        if (errorCode == ERROR_UNSUPPORTED_SCHEME) return true
        if (!description.isNullOrBlank() && description.contains("ERR_ABORTED", ignoreCase = true)) {
            return true
        }
        return false
    }

    fun isOfflineError(isOnline: Boolean, description: String?): Boolean {
        if (!isOnline) return true
        return !description.isNullOrBlank() &&
            description.contains("ERR_INTERNET_DISCONNECTED", ignoreCase = true)
    }

    fun isTransientError(errorCode: Int): Boolean {
        return errorCode == ERROR_HOST_LOOKUP ||
            errorCode == ERROR_CONNECT ||
            errorCode == ERROR_TIMEOUT
    }

    /**
     * Widened HTTPS-First fallback gate: allows downgrading pending `https://` upgrades
     * on `ERROR_HOST_LOOKUP` and `ERROR_CONNECT` (e.g., port 443 refused on HTTP-only mirrors),
     * `ERROR_TIMEOUT`, and `ERROR_FAILED_SSL_HANDSHAKE`, but only when online so offline errors
     * never poison `httpFallbackHosts`.
     */
    fun shouldAttemptHttpsFallback(url: String?, errorCode: Int, isOnline: Boolean): Boolean {
        if (!isOnline || url.isNullOrBlank()) return false
        if (!url.trim().startsWith("https://", ignoreCase = true)) return false
        return errorCode == ERROR_HOST_LOOKUP ||
            errorCode == ERROR_CONNECT ||
            errorCode == ERROR_TIMEOUT ||
            errorCode == ERROR_FAILED_SSL_HANDSHAKE
    }

    fun resolveCopy(
        errorCode: Int,
        description: String?,
        failedUrl: String?,
        isOnline: Boolean
    ): WebErrorCopy {
        val displayHost = UrlHandler.extractHostFromUrl(failedUrl)
            ?.removePrefix("www.")
            ?.takeIf { it.isNotBlank() }

        if (isOfflineError(isOnline, description)) {
            return WebErrorCopy(
                title = "No Internet Connection",
                subtitle = "Check your Wi-Fi or Ethernet connection and try again.",
                detail = displayHost
            )
        }

        return when (errorCode) {
            ERROR_HOST_LOOKUP -> WebErrorCopy(
                title = "Site Unreachable",
                subtitle = "DNS lookup failed or this streaming mirror is temporarily down.",
                detail = displayHost
            )
            ERROR_TIMEOUT, ERROR_CONNECT -> WebErrorCopy(
                title = "Connection Timed Out",
                subtitle = "The server took too long to respond.",
                detail = displayHost
            )
            ERROR_FAILED_SSL_HANDSHAKE -> WebErrorCopy(
                title = "Secure Connection Failed",
                subtitle = "Could not establish a safe HTTPS connection.",
                detail = displayHost
            )
            else -> {
                val codeLabel = description
                    ?.trim()
                    ?.removePrefix("net::")
                    ?.takeIf { it.isNotBlank() }
                    ?: "Error $errorCode"
                val detail = listOfNotNull(codeLabel, displayHost).joinToString(" • ").ifBlank { null }
                WebErrorCopy(
                    title = "Couldn't Load Page",
                    subtitle = "The page could not be displayed right now. Try again or return home.",
                    detail = detail
                )
            }
        }
    }
}

data class WebErrorCopy(
    val title: String,
    val subtitle: String,
    val detail: String?
)

sealed interface WebErrorDecision {
    data object Ignore : WebErrorDecision
    data class ScheduleAutoRetry(val attemptNumber: Int, val delayMs: Long) : WebErrorDecision
    data class ShowOverlay(val copy: WebErrorCopy) : WebErrorDecision
}

class WebErrorRetryTracker {

    var attemptCount: Int = 0
        private set

    fun nextAction(
        errorCode: Int,
        description: String?,
        failedUrl: String?,
        isOnline: Boolean
    ): WebErrorDecision {
        if (WebErrorRecovery.isBenignError(errorCode, description)) {
            return WebErrorDecision.Ignore
        }
        if (WebErrorRecovery.isOfflineError(isOnline, description)) {
            return WebErrorDecision.ShowOverlay(
                WebErrorRecovery.resolveCopy(errorCode, description, failedUrl, isOnline = false)
            )
        }
        if (WebErrorRecovery.isTransientError(errorCode) &&
            attemptCount < WebErrorRecovery.RETRY_DELAYS_MS.size
        ) {
            val idx = attemptCount
            attemptCount++
            return WebErrorDecision.ScheduleAutoRetry(
                attemptNumber = idx + 1,
                delayMs = WebErrorRecovery.RETRY_DELAYS_MS[idx]
            )
        }
        return WebErrorDecision.ShowOverlay(
            WebErrorRecovery.resolveCopy(errorCode, description, failedUrl, isOnline = true)
        )
    }

    fun reset() {
        attemptCount = 0
    }
}

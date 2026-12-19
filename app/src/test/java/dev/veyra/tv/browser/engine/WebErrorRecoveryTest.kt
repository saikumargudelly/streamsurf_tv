package dev.veyra.tv.browser.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WebErrorRecoveryTest {

    @Test
    fun testTwoAttemptBackoffScheduleThenOverlay() {
        val tracker = WebErrorRetryTracker()
        val url = "https://mirror.example.com/watch"

        val first = tracker.nextAction(WebErrorRecovery.ERROR_TIMEOUT, "net::ERR_TIMED_OUT", url, isOnline = true)
        assertTrue(first is WebErrorDecision.ScheduleAutoRetry)
        first as WebErrorDecision.ScheduleAutoRetry
        assertEquals(1, first.attemptNumber)
        assertEquals(600L, first.delayMs)

        val second = tracker.nextAction(WebErrorRecovery.ERROR_CONNECT, "net::ERR_CONNECTION_REFUSED", url, isOnline = true)
        assertTrue(second is WebErrorDecision.ScheduleAutoRetry)
        second as WebErrorDecision.ScheduleAutoRetry
        assertEquals(2, second.attemptNumber)
        assertEquals(1_500L, second.delayMs)

        val third = tracker.nextAction(WebErrorRecovery.ERROR_HOST_LOOKUP, "net::ERR_NAME_NOT_RESOLVED", url, isOnline = true)
        assertTrue(third is WebErrorDecision.ShowOverlay)
        assertEquals("Site Unreachable", (third as WebErrorDecision.ShowOverlay).copy.title)

        // Never loops past 2 automatic retries
        val fourth = tracker.nextAction(WebErrorRecovery.ERROR_TIMEOUT, "net::ERR_TIMED_OUT", url, isOnline = true)
        assertTrue(fourth is WebErrorDecision.ShowOverlay)
        assertEquals(2, tracker.attemptCount)

        // Reset restores the 2-step backoff budget
        tracker.reset()
        assertEquals(0, tracker.attemptCount)
        val afterReset = tracker.nextAction(WebErrorRecovery.ERROR_HOST_LOOKUP, null, url, isOnline = true)
        assertEquals(WebErrorDecision.ScheduleAutoRetry(attemptNumber = 1, delayMs = 600L), afterReset)
    }

    @Test
    fun testImmediateOfflineOverlayWithoutBackoffRetries() {
        val tracker = WebErrorRetryTracker()

        val offlineDecision = tracker.nextAction(
            errorCode = WebErrorRecovery.ERROR_HOST_LOOKUP,
            description = "net::ERR_NAME_NOT_RESOLVED",
            failedUrl = "https://www.youtube.com/tv",
            isOnline = false
        )
        assertTrue(offlineDecision is WebErrorDecision.ShowOverlay)
        val offlineCopy = (offlineDecision as WebErrorDecision.ShowOverlay).copy
        assertEquals("No Internet Connection", offlineCopy.title)
        assertEquals("Check your Wi-Fi or Ethernet connection and try again.", offlineCopy.subtitle)
        assertEquals(0, tracker.attemptCount)

        val disconnectedDescDecision = tracker.nextAction(
            errorCode = WebErrorRecovery.ERROR_CONNECT,
            description = "net::ERR_INTERNET_DISCONNECTED",
            failedUrl = "https://www.hotstar.com",
            isOnline = true
        )
        assertTrue(disconnectedDescDecision is WebErrorDecision.ShowOverlay)
        assertEquals("No Internet Connection", (disconnectedDescDecision as WebErrorDecision.ShowOverlay).copy.title)
        assertEquals(0, tracker.attemptCount)
    }

    @Test
    fun testErrorMessageMappingAndBenignAborts() {
        val hostCopy = WebErrorRecovery.resolveCopy(
            errorCode = WebErrorRecovery.ERROR_HOST_LOOKUP,
            description = "net::ERR_NAME_NOT_RESOLVED",
            failedUrl = "https://www.mirror.invalid/home",
            isOnline = true
        )
        assertEquals("Site Unreachable", hostCopy.title)
        assertEquals("DNS lookup failed or this streaming mirror is temporarily down.", hostCopy.subtitle)
        assertEquals("mirror.invalid", hostCopy.detail)

        val timeoutCopy = WebErrorRecovery.resolveCopy(
            errorCode = WebErrorRecovery.ERROR_TIMEOUT,
            description = "net::ERR_TIMED_OUT",
            failedUrl = "https://slow.example.com",
            isOnline = true
        )
        assertEquals("Connection Timed Out", timeoutCopy.title)
        assertEquals("The server took too long to respond.", timeoutCopy.subtitle)

        val connectCopy = WebErrorRecovery.resolveCopy(
            errorCode = WebErrorRecovery.ERROR_CONNECT,
            description = "net::ERR_CONNECTION_REFUSED",
            failedUrl = "https://down.example.com",
            isOnline = true
        )
        assertEquals("Connection Timed Out", connectCopy.title)

        val sslCopy = WebErrorRecovery.resolveCopy(
            errorCode = WebErrorRecovery.ERROR_FAILED_SSL_HANDSHAKE,
            description = "net::ERR_SSL_PROTOCOL_ERROR",
            failedUrl = "https://badtls.example.com",
            isOnline = true
        )
        assertEquals("Secure Connection Failed", sslCopy.title)
        assertEquals("Could not establish a safe HTTPS connection.", sslCopy.subtitle)

        val fallbackCopy = WebErrorRecovery.resolveCopy(
            errorCode = WebErrorRecovery.ERROR_IO,
            description = "net::ERR_HTTP2_PROTOCOL_ERROR",
            failedUrl = "https://www.weird.example.com/path",
            isOnline = true
        )
        assertEquals("Couldn't Load Page", fallbackCopy.title)
        assertTrue(fallbackCopy.detail?.contains("ERR_HTTP2_PROTOCOL_ERROR") == true)
        assertTrue(fallbackCopy.detail?.contains("weird.example.com") == true)

        val tracker = WebErrorRetryTracker()
        assertEquals(
            WebErrorDecision.Ignore,
            tracker.nextAction(WebErrorRecovery.ERROR_UNKNOWN, "net::ERR_ABORTED", "https://example.com", isOnline = true)
        )
        assertEquals(
            WebErrorDecision.Ignore,
            tracker.nextAction(WebErrorRecovery.ERROR_UNSUPPORTED_SCHEME, null, "intent://open", isOnline = true)
        )
        assertEquals(0, tracker.attemptCount)

        assertTrue(WebErrorRecovery.isErrorPageUrl("chrome-error://chromewebdata/"))
        assertTrue(WebErrorRecovery.isErrorPageUrl("CHROME-ERROR://chromewebdata/"))
        assertFalse(WebErrorRecovery.isErrorPageUrl("https://example.com"))
    }

    @Test
    fun testWidenedHttpsFirstFallbackBeforeRetry() {
        assertTrue(
            WebErrorRecovery.shouldAttemptHttpsFallback(
                url = "https://http-only.example.com",
                errorCode = WebErrorRecovery.ERROR_HOST_LOOKUP,
                isOnline = true
            )
        )
        assertTrue(
            WebErrorRecovery.shouldAttemptHttpsFallback(
                url = "https://http-only.example.com",
                errorCode = WebErrorRecovery.ERROR_CONNECT,
                isOnline = true
            )
        )
        assertTrue(
            WebErrorRecovery.shouldAttemptHttpsFallback(
                url = "https://http-only.example.com",
                errorCode = WebErrorRecovery.ERROR_FAILED_SSL_HANDSHAKE,
                isOnline = true
            )
        )
        // Must not poison httpFallbackHosts when offline
        assertFalse(
            WebErrorRecovery.shouldAttemptHttpsFallback(
                url = "https://example.com",
                errorCode = WebErrorRecovery.ERROR_HOST_LOOKUP,
                isOnline = false
            )
        )
        // Must not attempt fallback on already-HTTP URLs
        assertFalse(
            WebErrorRecovery.shouldAttemptHttpsFallback(
                url = "http://http-only.example.com",
                errorCode = WebErrorRecovery.ERROR_CONNECT,
                isOnline = true
            )
        )
    }
}

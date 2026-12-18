package dev.veyra.tv.browser.engine

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class RedirectGuardTest {

    @Before
    fun setUp() {
        RedirectGuard.resetForTest()
    }

    @Test
    fun testBlocksUnsafeSchemesEvenWhenShieldOff() {
        val schemes = listOf(
            "intent://scan/#Intent;scheme=zxing;end",
            "market://details?id=com.spam.app",
            "data:text/html,<script>alert(1)</script>",
            "javascript:window.open('https://evil.com')",
            "file:///etc/passwd"
        )
        for (url in schemes) {
            assertTrue(
                "Unsafe scheme must always be blocked: $url",
                RedirectGuard.shouldBlockNavigation(
                    currentUrl = "https://example.com",
                    targetUrl = url,
                    isRedirect = false,
                    hasWebViewGesture = true,
                    nowMs = 1000L,
                    isShieldActive = false,
                    navFilterMatches = { false }
                )
            )
        }
    }

    @Test
    fun testGestureWindowAndCrossOriginNonGestureBlock() {
        // Cross-origin navigation with NO gesture must be blocked
        assertTrue(
            RedirectGuard.shouldBlockNavigation(
                currentUrl = "https://stream.example.com/watch",
                targetUrl = "https://random-pop.xyz/offer",
                isRedirect = false,
                hasWebViewGesture = false,
                nowMs = 10_000L,
                isShieldActive = true,
                navFilterMatches = { false }
            )
        )

        // Record gesture -> allowed within 2,500 ms window
        RedirectGuard.recordUserGesture(10_000L)
        assertFalse(
            RedirectGuard.shouldBlockNavigation(
                currentUrl = "https://stream.example.com/watch",
                targetUrl = "https://legit-partner.org/page",
                isRedirect = false,
                hasWebViewGesture = false,
                nowMs = 12_400L,
                isShieldActive = true,
                navFilterMatches = { false }
            )
        )

        // After 2,500 ms expires -> blocked again
        assertTrue(
            RedirectGuard.shouldBlockNavigation(
                currentUrl = "https://stream.example.com/watch",
                targetUrl = "https://random-pop.xyz/offer",
                isRedirect = false,
                hasWebViewGesture = false,
                nowMs = 13_000L,
                isShieldActive = true,
                navFilterMatches = { false }
            )
        )
    }

    @Test
    fun testMultiHopCrossOriginRedirectChainBlocked() {
        // First cross-origin hop allowed (could be legitimate shortlink/mirror)
        assertFalse(
            RedirectGuard.shouldBlockNavigation(
                currentUrl = "https://site-a.com",
                targetUrl = "https://hop-1.net/go",
                isRedirect = true,
                hasWebViewGesture = true,
                nowMs = 5_000L,
                isShieldActive = true,
                navFilterMatches = { false }
            )
        )
        // Second cross-origin redirect hop within 2,000 ms -> BLOCKED
        assertTrue(
            RedirectGuard.shouldBlockNavigation(
                currentUrl = "https://hop-1.net/go",
                targetUrl = "https://hop-2.org/landing",
                isRedirect = true,
                hasWebViewGesture = true,
                nowMs = 5_800L,
                isShieldActive = true,
                navFilterMatches = { false }
            )
        )
    }

    @Test
    fun testIntentionalLoadAndAuthExemptFromRedirectBlock() {
        RedirectGuard.recordIntentionalLoad("https://mirror-a.com", nowMs = 1_000L)
        assertFalse(
            RedirectGuard.shouldBlockNavigation(
                currentUrl = "https://mirror-a.com",
                targetUrl = "https://mirror-b.com",
                isRedirect = true,
                hasWebViewGesture = false,
                nowMs = 1_500L,
                isShieldActive = true,
                navFilterMatches = { false }
            )
        )

        // Auth/OAuth multi-hop redirects must remain unblocked
        RedirectGuard.resetForTest()
        assertFalse(
            RedirectGuard.shouldBlockNavigation(
                currentUrl = "https://www.youtube.com/tv",
                targetUrl = "https://accounts.google.com/o/oauth2/auth",
                isRedirect = true,
                hasWebViewGesture = false,
                nowMs = 20_000L,
                isShieldActive = true,
                navFilterMatches = { false }
            )
        )
        assertFalse(
            RedirectGuard.shouldBlockNavigation(
                currentUrl = "https://accounts.google.com/o/oauth2/auth",
                targetUrl = "https://www.youtube.com/signin",
                isRedirect = true,
                hasWebViewGesture = false,
                nowMs = 20_400L,
                isShieldActive = true,
                navFilterMatches = { false }
            )
        )
    }

    @Test
    fun testSameSiteUsesRegistrableDomain() {
        assertTrue(RedirectGuard.isSameSite("https://a.example.com", "https://b.example.com"))
        assertTrue(RedirectGuard.isSameSite("https://m.shop.co.uk", "https://www.shop.co.uk"))
        assertFalse(RedirectGuard.isSameSite("https://shop.co.uk", "https://evil.co.uk"))
    }
}

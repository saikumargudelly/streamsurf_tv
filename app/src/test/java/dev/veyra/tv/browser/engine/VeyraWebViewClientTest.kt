package dev.veyra.tv.browser.engine

import dev.veyra.tv.browser.filter.ContentBlocker
import dev.veyra.tv.browser.navigation.UrlHandler
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VeyraWebViewClientTest {

    @Test
    fun testNavigationFilteringDecisions() {
        // Safe legitimate streaming URLs must be allowed to navigate
        val legitimateUrls = listOf(
            "https://www.youtube.com/tv",
            "https://www.netflix.com/browse",
            "https://www.hotstar.com/in",
            "https://www.primevideo.com",
            "https://duckduckgo.com"
        )
        for (url in legitimateUrls) {
            val host = ContentBlocker.extractHostFromUrl(url)
            assertFalse("Legitimate URL $url must not be blocked", ContentBlocker.isBlocked(host))
            assertFalse("Legitimate URL $url must not trigger popup blocking", ContentBlocker.isRedirectOrPopupUrl(url))
        }

        // Malicious / popup ad URLs must be blocked
        val maliciousUrls = listOf(
            "https://popads.net/serve/pop.php",
            "https://sub.propellerclick.com/jump",
            "https://adcash.com/redirect",
            "https://landing.bet365.com/affiliate"
        )
        for (url in maliciousUrls) {
            val host = ContentBlocker.extractHostFromUrl(url)
            val isBlocked = ContentBlocker.isBlocked(host) || ContentBlocker.isRedirectOrPopupUrl(url)
            assertTrue("Spam/ad URL $url must be blocked from navigation", isBlocked)
        }
    }

    @Test
    fun testUnsafeSchemeRejection() {
        // Only HTTP and HTTPS are permitted for navigation
        assertTrue(UrlHandler.isAllowedScheme("https://example.com"))
        assertTrue(UrlHandler.isAllowedScheme("http://example.com"))

        // Exploitative / local file / code execution schemes must be rejected
        assertFalse(UrlHandler.isAllowedScheme("javascript:alert(document.cookie)"))
        assertFalse(UrlHandler.isAllowedScheme("file:///android_asset/filters/easylist_core.txt"))
        assertFalse(UrlHandler.isAllowedScheme("data:text/html,<h1>PWNED</h1>"))
        assertFalse(UrlHandler.isAllowedScheme("content://media/external/file/1"))
    }
}


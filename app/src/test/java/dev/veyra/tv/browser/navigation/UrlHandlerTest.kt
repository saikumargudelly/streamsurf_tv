package dev.veyra.tv.browser.navigation

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UrlHandlerTest {

    @Test
    fun testDirectHttpsUrlPreserved() {
        val input = "https://www.netflix.com/browse"
        val result = UrlHandler.resolveInput(input)
        assertEquals("https://www.netflix.com/browse", result)
    }

    @Test
    fun testDirectHttpUrlPreserved() {
        val input = "http://example.com"
        val result = UrlHandler.resolveInput(input)
        assertEquals("http://example.com", result)
    }

    @Test
    fun testDomainWithoutSchemeAddsHttps() {
        val input = "youtube.com"
        val result = UrlHandler.resolveInput(input)
        assertEquals("https://youtube.com", result)
    }

    @Test
    fun testSubdomainWithoutSchemeAddsHttps() {
        val input = "m.hotstar.com/in"
        val result = UrlHandler.resolveInput(input)
        assertEquals("https://m.hotstar.com/in", result)
    }

    @Test
    fun testSearchQueryFallback() {
        val input = "android tv privacy browser"
        val result = UrlHandler.resolveInput(input)
        assertTrue(result.startsWith("https://duckduckgo.com/?q="))
        assertTrue(result.contains("android+tv+privacy+browser") || result.contains("android%20tv%20privacy%20browser"))
    }

    @Test
    fun testEmptyInputFallsBackToDefaultSearch() {
        val input = "   "
        val result = UrlHandler.resolveInput(input)
        assertEquals("https://duckduckgo.com", result)
    }

    @Test
    fun testAllowedSchemes() {
        assertTrue(UrlHandler.isAllowedScheme("https://example.com"))
        assertTrue(UrlHandler.isAllowedScheme("http://example.com"))
        assertFalse(UrlHandler.isAllowedScheme("javascript:alert(1)"))
        assertFalse(UrlHandler.isAllowedScheme("file:///etc/hosts"))
        assertFalse(UrlHandler.isAllowedScheme("content://media/external/images"))
        assertFalse(UrlHandler.isAllowedScheme("data:text/html,<h1>Hello</h1>"))
    }

    @Test
    fun testOttPlatformDetection() {
        assertTrue(dev.veyra.tv.browser.engine.VeyraWebViewClient.isOttPlatform("www.hotstar.com"))
        assertTrue(dev.veyra.tv.browser.engine.VeyraWebViewClient.isOttPlatform("hotstar.com"))
        assertTrue(dev.veyra.tv.browser.engine.VeyraWebViewClient.isOttPlatform("api.hotstar.com"))
        assertTrue(dev.veyra.tv.browser.engine.VeyraWebViewClient.isOttPlatform("jiohotstar.com"))
        assertTrue(dev.veyra.tv.browser.engine.VeyraWebViewClient.isOttPlatform("www.disneyplus.com"))
        assertTrue(dev.veyra.tv.browser.engine.VeyraWebViewClient.isOttPlatform("www.netflix.com"))
        assertTrue(dev.veyra.tv.browser.engine.VeyraWebViewClient.isOttPlatform("www.primevideo.com"))

        assertFalse(dev.veyra.tv.browser.engine.VeyraWebViewClient.isOttPlatform("duckduckgo.com"))
        assertFalse(dev.veyra.tv.browser.engine.VeyraWebViewClient.isOttPlatform("google.com"))
        assertFalse(dev.veyra.tv.browser.engine.VeyraWebViewClient.isOttPlatform("wikipedia.org"))
    }

    @Test
    fun testExtractRegistrableDomain() {
        assertEquals("hotstar.com", UrlHandler.extractRegistrableDomain("https://www.hotstar.com/in/shows"))
        assertEquals("example.com", UrlHandler.extractRegistrableDomain("https://a.b.example.com/path"))
        assertEquals("example.co.uk", UrlHandler.extractRegistrableDomain("https://m.sub.example.co.uk/watch"))
        assertEquals("amazon.in", UrlHandler.extractRegistrableDomain("www.amazon.in"))
        assertEquals("flipkart.com", UrlHandler.extractRegistrableDomain("dl.flipkart.com:443"))
        assertEquals("site.com.au", UrlHandler.extractRegistrableDomain("cdn.site.com.au"))
        assertEquals("127.0.0.1", UrlHandler.extractRegistrableDomain("http://127.0.0.1:8080/test"))
        assertEquals("localhost", UrlHandler.extractRegistrableDomain("http://localhost:3000"))
        assertEquals("", UrlHandler.extractRegistrableDomain(""))
        assertEquals("", UrlHandler.extractRegistrableDomain(null))
    }

    @Test
    fun testStripTrackingParamsRemovesTrackersAndPreservesFunctionalParams() {
        assertEquals(
            "https://example.com/article?id=42#section",
            UrlHandler.stripTrackingParams("https://example.com/article?utm_source=x&id=42&utm_medium=social&fbclid=abc#section")
        )
        assertEquals(
            "https://example.com/page",
            UrlHandler.stripTrackingParams("https://example.com/page?gclid=1&yclid=2&mc_cid=3&mc_eid=4&igshid=5&ref_src=twsrc")
        )
        assertEquals(
            "https://example.com/page#top",
            UrlHandler.stripTrackingParams("https://example.com/page?utm_campaign=launch#top")
        )
        // Fast-path no-query & no-tracker returns exact input
        val clean = "https://www.youtube.com/watch?v=abc123&t=45s"
        assertEquals(clean, UrlHandler.stripTrackingParams(clean))
        assertEquals("https://example.com/plain", UrlHandler.stripTrackingParams("https://example.com/plain"))
        // Preserves non-tracking encoded values and uppercase keys stripped case-insensitively
        assertEquals(
            "https://example.com/search?q=hello%20world",
            UrlHandler.stripTrackingParams("https://example.com/search?UTM_TERM=x&q=hello%20world")
        )
    }

    @Test
    fun testStripTrackingParamsRespectsAuthPathsAndSiHostAllowlist() {
        // Auth / OAuth URLs must NEVER be modified
        val oauth = "https://example.com/oauth/authorize?code=1&state=2&utm_source=keep&fbclid=keep"
        assertEquals(oauth, UrlHandler.stripTrackingParams(oauth))
        val signin = "https://example.com/signin?utm_source=keep&si=keep"
        assertEquals(signin, UrlHandler.stripTrackingParams(signin))
        val login = "https://example.com/login?ref_src=keep"
        assertEquals(login, UrlHandler.stripTrackingParams(login))
        val auth = "https://example.com/auth/callback?token=xyz&utm_campaign=keep"
        assertEquals(auth, UrlHandler.stripTrackingParams(auth))
        val googleAccounts = "https://accounts.google.com/ServiceLogin?continue=https://youtube.com&utm_source=keep"
        assertEquals(googleAccounts, UrlHandler.stripTrackingParams(googleAccounts))

        // `si` stripped ONLY on youtube.com, youtu.be, open.spotify.com
        assertEquals(
            "https://www.youtube.com/watch?v=dQw4w9WgXcQ",
            UrlHandler.stripTrackingParams("https://www.youtube.com/watch?v=dQw4w9WgXcQ&si=shareToken123")
        )
        assertEquals(
            "https://youtu.be/dQw4w9WgXcQ?t=10",
            UrlHandler.stripTrackingParams("https://youtu.be/dQw4w9WgXcQ?si=abc&t=10")
        )
        assertEquals(
            "https://open.spotify.com/track/123",
            UrlHandler.stripTrackingParams("https://open.spotify.com/track/123?si=xyz")
        )
        // `si` MUST be preserved on unrelated hosts (may be a session ID)
        val otherSi = "https://portal.example.org/view?si=session999&id=7"
        assertEquals(otherSi, UrlHandler.stripTrackingParams(otherSi))
    }

    @Test
    fun testHttpsFirstUpgradeExclusionsAndFallback() {
        // Eligible public HTTP URLs upgrade cleanly
        assertTrue(UrlHandler.shouldUpgradeToHttps("http://example.com/news?a=1#top"))
        assertEquals(
            "https://example.com/news?a=1#top",
            UrlHandler.upgradeToHttpsIfNeeded("http://example.com/news?a=1#top")
        )
        assertEquals(
            "https://example.com/path",
            UrlHandler.upgradeToHttpsIfNeeded("http://example.com:80/path")
        )

        // Already HTTPS or non-HTTP schemes are untouched
        assertFalse(UrlHandler.shouldUpgradeToHttps("https://example.com"))
        assertFalse(UrlHandler.shouldUpgradeToHttps("file:///etc/hosts"))
        assertFalse(UrlHandler.shouldUpgradeToHttps(null))

        // Localhost, .local, loopback, private LAN, link-local, IPv6 loopback, non-80 ports excluded
        val excluded = listOf(
            "http://localhost/admin",
            "http://localhost:3000",
            "http://router.local/status",
            "http://127.0.0.1/test",
            "http://192.168.1.1/login",
            "http://10.0.0.5/dashboard",
            "http://172.16.4.2/app",
            "http://169.254.1.1/info",
            "http://[::1]:8080/dev",
            "http://[::1]/dev",
            "http://example.com:8080/alt"
        )
        for (url in excluded) {
            assertFalse("Expected $url to be excluded from HTTPS-First upgrade", UrlHandler.shouldUpgradeToHttps(url))
            assertEquals(url, UrlHandler.upgradeToHttpsIfNeeded(url))
        }

        // Public IPv4 in 172.32.x.x IS eligible
        assertTrue(UrlHandler.shouldUpgradeToHttps("http://172.32.1.1/page"))

        // Fallback host suppresses upgrade (prevents redirect loops)
        val fallbacks = setOf("legacy.example.com")
        assertFalse(UrlHandler.shouldUpgradeToHttps("http://legacy.example.com/index.html", fallbacks))
        assertEquals(
            "http://legacy.example.com/index.html",
            UrlHandler.upgradeToHttpsIfNeeded("http://legacy.example.com/index.html", fallbacks)
        )
        assertEquals(
            "http://legacy.example.com/index.html",
            UrlHandler.downgradeToHttp("https://legacy.example.com/index.html")
        )
    }

    @Test
    fun testSanitizeTitleStripsWatchHdripAndLanguageTags() {
        assertEquals(
            "Harry Potter and the Philosopher's Stone",
            UrlHandler.sanitizeTitle("Watch Harry Potter and the Philosopher's Stone - JioHotstar")
        )
        assertEquals(
            "Brand New Show",
            UrlHandler.sanitizeTitle("Watching Brand New Show on Prime Video")
        )
        assertEquals(
            "Attack on Titan",
            UrlHandler.sanitizeTitle("Attack on Titan")
        )
        assertEquals(
            "Murder on the Orient Express",
            UrlHandler.sanitizeTitle("Murder on the Orient Express")
        )
        assertEquals(
            "My Show",
            UrlHandler.sanitizeTitle("My Show on Prime Video")
        )
        assertEquals(
            "My Show",
            UrlHandler.sanitizeTitle("Watch My Show on JioHotstar")
        )
        assertEquals(
            "Example Title (2026)",
            UrlHandler.sanitizeTitle("Example Title (2026) HDRip [Telugu] | Watch Online")
        )
        assertEquals(
            "Sample Movie",
            UrlHandler.sanitizeTitle("Sample Movie HDRip")
        )
        assertEquals(
            "Movie",
            UrlHandler.sanitizeTitle("Movie [Telugu] (1080p WEB-DL) - Watch Online")
        )
        assertEquals(
            "Tom & Jerry's \"Adventure\"",
            UrlHandler.sanitizeTitle("Tom &amp; Jerry&#39;s &quot;Adventure&quot; - YouTube")
        )
        assertEquals(
            "Master",
            UrlHandler.sanitizeTitle("Prime Video: Master (Telugu)")
        )
        assertEquals(
            "example.com",
            UrlHandler.sanitizeTitle("   ", fallback = "example.com")
        )
        val longTitle = "A".repeat(80)
        val truncated = UrlHandler.sanitizeTitle(longTitle)
        assertEquals(70, truncated.length)
        assertTrue(truncated.endsWith("..."))
    }

    @Test
    fun testExtractHostForLogStripsPathQueryAndUserinfo() {
        assertEquals(
            "www.hotstar.com",
            UrlHandler.extractHostForLog("https://www.hotstar.com/in/shows/x?token=secret#frag")
        )
        assertEquals(
            "cdn.example.com",
            UrlHandler.extractHostForLog("https://user:pass@cdn.example.com:8443/v1/stream.m3u8?sig=abc")
        )
        assertEquals("about:blank", UrlHandler.extractHostForLog("about:blank"))
        assertEquals("unknown", UrlHandler.extractHostForLog("data:text/html,secret?x=1"))
        assertEquals("unknown", UrlHandler.extractHostForLog("file:///sdcard/secret.html"))
        assertEquals("unknown", UrlHandler.extractHostForLog(null))
        assertEquals("unknown", UrlHandler.extractHostForLog("   "))
    }
}


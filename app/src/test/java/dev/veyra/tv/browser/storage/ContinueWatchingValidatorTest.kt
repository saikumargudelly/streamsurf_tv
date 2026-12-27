package dev.veyra.tv.browser.storage

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress

class ContinueWatchingValidatorTest {

    private fun ip(vararg octets: Int): InetAddress =
        InetAddress.getByAddress(ByteArray(octets.size) { octets[it].toByte() })

    private fun publicDns(host: String): Array<InetAddress> = arrayOf(ip(93, 184, 216, 34))

    @Test
    fun acceptsValidPlaybackArgsAndNormalizesTitleAndBounds() {
        val result = ContinueWatchingValidator.validatePlaybackArgs(
            rawTitle = "  My\nShow\tTitle\u0000  ",
            currentTimeSec = 120.7,
            durationSec = 3600.0,
            posterUrl = "https://cdn.example.com/poster.jpg",
            relX = 0.1,
            relY = 0.2,
            relW = 0.8,
            relH = 0.6
        )
        assertNotNull(result)
        assertEquals("My Show Title", result!!.sanitizedTitle)
        assertEquals(120L, result.progressSeconds)
        assertEquals(3600L, result.durationSeconds)
        assertEquals("https://cdn.example.com/poster.jpg", result.posterUrl)
    }

    @Test
    fun truncatesOversizedTitleAndDropsInvalidPosterUrl() {
        val longTitle = "A".repeat(500)
        val longPoster = "https://cdn.example.com/" + "x".repeat(2100)
        val result = ContinueWatchingValidator.validatePlaybackArgs(
            rawTitle = longTitle,
            currentTimeSec = 30.0,
            durationSec = 120.0,
            posterUrl = longPoster,
            relX = 0.0,
            relY = 0.0,
            relW = 1.0,
            relH = 1.0
        )
        assertNotNull(result)
        assertEquals(ContinueWatchingValidator.MAX_TITLE_LENGTH, result!!.sanitizedTitle!!.length)
        assertNull(result.posterUrl)
    }

    @Test
    fun rejectsNonHttpSchemesAndUserinfoUrls() {
        val badUrls = listOf(
            "javascript:alert(1)",
            "data:image/png;base64,abc",
            "file:///etc/passwd",
            "content://media/external/images/1",
            "about:blank",
            "ftp://example.com/a.jpg",
            "https://user:pass@example.com/a.jpg",
            "https://example.com/a\n.jpg",
            "https://example.com/" + "a".repeat(2100)
        )
        for (url in badUrls) {
            assertNull("Expected reject for $url", ContinueWatchingValidator.sanitizeHttpUrl(url))
        }
        assertNotNull(ContinueWatchingValidator.sanitizeHttpUrl("https://i.ytimg.com/vi/abc/mqdefault.jpg"))
        assertNotNull(ContinueWatchingValidator.sanitizeHttpUrl("http://cdn.example.com/thumb.png"))
    }

    @Test
    fun rejectsInvalidAndExtremeNumbers() {
        // Below minimum progress (5s)
        assertNull(ContinueWatchingValidator.validatePlaybackArgs("T", 4.9, 100.0, null, 0.0, 0.0, 1.0, 1.0))
        // NaN / Infinity
        assertNull(ContinueWatchingValidator.validatePlaybackArgs("T", Double.NaN, 100.0, null, 0.0, 0.0, 1.0, 1.0))
        assertNull(ContinueWatchingValidator.validatePlaybackArgs("T", 10.0, Double.POSITIVE_INFINITY, null, 0.0, 0.0, 1.0, 1.0))
        assertNull(ContinueWatchingValidator.validatePlaybackArgs("T", 10.0, 100.0, null, Double.NaN, 0.0, 1.0, 1.0))
        assertNull(ContinueWatchingValidator.validatePlaybackArgs("T", 10.0, 100.0, null, 0.0, 0.0, Double.NEGATIVE_INFINITY, 1.0))
        // Negative duration / absurdly large values (> 24h)
        assertNull(ContinueWatchingValidator.validatePlaybackArgs("T", 10.0, -5.0, null, 0.0, 0.0, 1.0, 1.0))
        assertNull(ContinueWatchingValidator.validatePlaybackArgs("T", 100_000.0, 100_000.0, null, 0.0, 0.0, 1.0, 1.0))
        assertNull(ContinueWatchingValidator.validatePlaybackArgs("T", 10.0, 100_000.0, null, 0.0, 0.0, 1.0, 1.0))
        // Progress wildly exceeds duration
        assertNull(ContinueWatchingValidator.validatePlaybackArgs("T", 500.0, 60.0, null, 0.0, 0.0, 1.0, 1.0))
        // Within grace clamps to duration
        val clamped = ContinueWatchingValidator.validatePlaybackArgs("T", 75.0, 60.0, null, 0.0, 0.0, 1.0, 1.0)
        assertNotNull(clamped)
        assertEquals(60L, clamped!!.progressSeconds)
        // Unknown duration (0) allowed for live/streaming
        val live = ContinueWatchingValidator.validatePlaybackArgs("Live", 30.0, 0.0, null, 0.0, 0.0, 1.0, 1.0)
        assertNotNull(live)
        assertEquals(30L, live!!.progressSeconds)
    }

    @Test
    fun enforcesGlobalAndPerUrlRateLimits() {
        val limiter = ContinueWatchingValidator.RateLimiter(
            maxGlobalPerWindow = 3,
            globalWindowMs = 10_000L,
            minPerUrlIntervalMs = 2_000L
        )
        assertTrue(limiter.allowGlobal(nowMs = 1_000L))
        assertTrue(limiter.allowGlobal(nowMs = 2_000L))
        assertTrue(limiter.allowGlobal(nowMs = 3_000L))
        assertFalse(limiter.allowGlobal(nowMs = 4_000L))
        // After window elapses, allowed again
        assertTrue(limiter.allowGlobal(nowMs = 11_001L))

        assertTrue(limiter.allowUrl("https://site.example/video1", nowMs = 1_000L))
        assertFalse(limiter.allowUrl("https://site.example/video1", nowMs = 2_500L))
        assertTrue(limiter.allowUrl("https://site.example/video2", nowMs = 2_500L))
        assertTrue(limiter.allowUrl("https://site.example/video1", nowMs = 3_000L))
    }

    @Test
    fun blocksPrivateLoopbackLanMetadataAndReservedAddresses() {
        val blockedIps = listOf(
            ip(0, 0, 0, 0),
            ip(10, 0, 0, 1),
            ip(100, 64, 0, 1),
            ip(127, 0, 0, 1),
            ip(127, 5, 6, 7),
            ip(169, 254, 169, 254),
            ip(172, 16, 0, 1),
            ip(172, 31, 255, 254),
            ip(192, 0, 2, 1),
            ip(192, 168, 1, 1),
            ip(192, 168, 1, 12),
            ip(198, 18, 0, 1),
            ip(198, 51, 100, 5),
            ip(203, 0, 113, 9),
            ip(224, 0, 0, 1),
            ip(240, 0, 0, 1),
            InetAddress.getByName("::1"),
            InetAddress.getByName("fe80::1"),
            InetAddress.getByName("fc00::1"),
            InetAddress.getByName("fd12:3456::1"),
            InetAddress.getByName("2001:db8::1"),
            // IPv4-mapped IPv6 wrapping private/loopback
            InetAddress.getByAddress(byteArrayOf(0, 0, 0, 0, 0, 0, 0, 0, 0, 0, -1, -1, 127, 0, 0, 1)),
            InetAddress.getByAddress(byteArrayOf(0, 0, 0, 0, 0, 0, 0, 0, 0, 0, -1, -1, -64, -88, 1, 1))
        )
        for (addr in blockedIps) {
            assertFalse("Expected blocked: $addr", ContinueWatchingValidator.isPublicAddress(addr))
        }
        assertTrue(ContinueWatchingValidator.isPublicAddress(ip(93, 184, 216, 34)))
        assertTrue(ContinueWatchingValidator.isPublicAddress(ip(1, 1, 1, 1)))
        assertTrue(ContinueWatchingValidator.isPublicAddress(ip(8, 8, 8, 8)))
        assertTrue(ContinueWatchingValidator.isPublicAddress(ip(172, 32, 0, 1)))
    }

    @Test
    fun blocksLocalHostnamesAndMixedPublicPrivateDnsRecords() {
        assertNull(ContinueWatchingValidator.validateAndResolvePublicUrl("http://localhost/a.jpg", ::publicDns))
        assertNull(ContinueWatchingValidator.validateAndResolvePublicUrl("http://tv.local/a.jpg", ::publicDns))
        assertNull(ContinueWatchingValidator.validateAndResolvePublicUrl("http://metadata.internal/a.jpg", ::publicDns))
        assertNull(ContinueWatchingValidator.validateAndResolvePublicUrl("http://router.home.arpa/a.jpg", ::publicDns))
        // If ANY DNS record is non-public, reject
        assertNull(
            ContinueWatchingValidator.validateAndResolvePublicUrl("https://dual.example.com/a.jpg") {
                arrayOf(ip(93, 184, 216, 34), ip(192, 168, 1, 5))
            }
        )
        assertEquals(
            "https://cdn.example.com/a.jpg",
            ContinueWatchingValidator.validateAndResolvePublicUrl("https://cdn.example.com/a.jpg", ::publicDns)
        )
    }

    @Test
    fun fetchPublicImageBytesBlocksRedirectToLoopbackOrLanAndAllowsPublicRedirect() {
        val sampleImg = byteArrayOf(1, 2, 3, 4)
        val dns: (String) -> Array<InetAddress> = { host ->
            when (host) {
                "public.example" -> arrayOf(ip(93, 184, 216, 34))
                "cdn.example" -> arrayOf(ip(1, 1, 1, 1))
                "lan.example" -> arrayOf(ip(192, 168, 1, 1))
                else -> arrayOf(ip(127, 0, 0, 1))
            }
        }

        // Redirect to loopback blocked (target never requested)
        val requestedLoopback = mutableListOf<String>()
        val res1 = ContinueWatchingValidator.fetchPublicImageBytes(
            initialUrl = "https://public.example/thumb.jpg",
            dnsResolver = dns
        ) { url ->
            requestedLoopback.add(url)
            ContinueWatchingValidator.HttpImageResponse(
                statusCode = 302,
                location = "http://127.0.0.1:8080/secret.png"
            )
        }
        assertNull(res1)
        assertEquals(listOf("https://public.example/thumb.jpg"), requestedLoopback)

        // Redirect to LAN DNS blocked
        val requestedLan = mutableListOf<String>()
        val res2 = ContinueWatchingValidator.fetchPublicImageBytes(
            initialUrl = "https://public.example/thumb.jpg",
            dnsResolver = dns
        ) { url ->
            requestedLan.add(url)
            ContinueWatchingValidator.HttpImageResponse(
                statusCode = 301,
                location = "https://lan.example/admin.jpg"
            )
        }
        assertNull(res2)
        assertEquals(listOf("https://public.example/thumb.jpg"), requestedLan)

        // Relative redirect to public CDN allowed
        val res3 = ContinueWatchingValidator.fetchPublicImageBytes(
            initialUrl = "https://public.example/old.jpg",
            dnsResolver = dns
        ) { url ->
            if (url == "https://public.example/old.jpg") {
                ContinueWatchingValidator.HttpImageResponse(
                    statusCode = 302,
                    location = "https://cdn.example/new.jpg"
                )
            } else {
                ContinueWatchingValidator.HttpImageResponse(
                    statusCode = 200,
                    contentType = "image/jpeg",
                    readBodyBounded = { sampleImg }
                )
            }
        }
        assertArrayEquals(sampleImg, res3)

        // Non-image content-type rejected
        val res4 = ContinueWatchingValidator.fetchPublicImageBytes(
            initialUrl = "https://public.example/page",
            dnsResolver = dns
        ) {
            ContinueWatchingValidator.HttpImageResponse(
                statusCode = 200,
                contentType = "text/html",
                readBodyBounded = { sampleImg }
            )
        }
        assertNull(res4)

        // Too many redirects rejected
        val res5 = ContinueWatchingValidator.fetchPublicImageBytes(
            initialUrl = "https://public.example/loop",
            maxRedirects = 2,
            dnsResolver = dns
        ) {
            ContinueWatchingValidator.HttpImageResponse(
                statusCode = 302,
                location = "/loop"
            )
        }
        assertNull(res5)
    }
}

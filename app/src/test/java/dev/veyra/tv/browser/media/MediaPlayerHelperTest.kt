package dev.veyra.tv.browser.media

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class MediaPlayerHelperTest {

    @Test
    fun validateStreamUrl_acceptsHttpAndHttps() {
        assertNotNull(MediaPlayerHelper.validateStreamUrl("https://cdn.example.com/video/master.m3u8"))
        assertNotNull(MediaPlayerHelper.validateStreamUrl("http://192.168.1.10:8080/test.mp4"))
    }

    @Test
    fun validateStreamUrl_rejectsUnsafeAndBlankSchemes() {
        assertNull(MediaPlayerHelper.validateStreamUrl(null))
        assertNull(MediaPlayerHelper.validateStreamUrl(""))
        assertNull(MediaPlayerHelper.validateStreamUrl("file:///sdcard/movie.mp4"))
        assertNull(MediaPlayerHelper.validateStreamUrl("content://media/external/video/1"))
        assertNull(MediaPlayerHelper.validateStreamUrl("javascript:alert(1)"))
        assertNull(MediaPlayerHelper.validateStreamUrl("data:video/mp4;base64,AAAA"))
        assertNull(MediaPlayerHelper.validateStreamUrl("intent://example.com#Intent;end"))
        assertNull(MediaPlayerHelper.validateStreamUrl("https:///no-host.mp4"))
    }

    @Test
    fun redactUrlForLog_stripsQueryAndFragment() {
        val raw = "https://cdn.example.com/live/master.m3u8?token=secret123&hdnea=abc#pos=10"
        assertEquals("https://cdn.example.com/live/master.m3u8?<redacted>", MediaPlayerHelper.redactUrlForLog(raw))
        assertEquals("https://cdn.example.com/a.mp4", MediaPlayerHelper.redactUrlForLog("https://cdn.example.com/a.mp4"))
    }

    @Test
    fun resolveMimeTypeHint_mapsCommonFormats() {
        assertEquals("application/vnd.apple.mpegurl", MediaPlayerHelper.resolveMimeTypeHint("https://x.com/v.m3u8?sig=1"))
        assertEquals("application/dash+xml", MediaPlayerHelper.resolveMimeTypeHint("https://x.com/v.mpd"))
        assertEquals("video/mp4", MediaPlayerHelper.resolveMimeTypeHint("https://x.com/v.mp4"))
        assertNull(MediaPlayerHelper.resolveMimeTypeHint("https://x.com/seg_001.ts"))
    }

    @Test
    fun formatTimeMs_formatsMinutesAndHours() {
        assertEquals("00:00", MediaPlayerHelper.formatTimeMs(0L))
        assertEquals("01:05", MediaPlayerHelper.formatTimeMs(65_000L))
        assertEquals("1:02:03", MediaPlayerHelper.formatTimeMs(3_723_000L))
    }

    @Test
    fun getLatestDetectedStream_prefersMasterOverAudioSubPlaylist() {
        val tabKey = "test-master-pref"
        ExternalMediaLauncher.clearDetectedStreams(tabKey)
        ExternalMediaLauncher.recordDetectedStream("https://cdn.example.com/hls/master.m3u8", tabKey)
        ExternalMediaLauncher.recordDetectedStream("https://cdn.example.com/hls/video_1600p.m3u8", tabKey)
        ExternalMediaLauncher.recordDetectedStream("https://cdn.example.com/hls/audio_1.m3u8", tabKey)
        assertEquals(
            "https://cdn.example.com/hls/master.m3u8",
            ExternalMediaLauncher.getLatestDetectedStream(tabKey)
        )
        ExternalMediaLauncher.clearDetectedStreams(tabKey)
    }

    @Test
    fun findAudioFallbackUrl_pairsSameDirectoryAudioPlaylist() {
        val tabKey = "test-audio-fallback"
        ExternalMediaLauncher.clearDetectedStreams(tabKey)
        val video = "https://cdn.example.com/hls/12345/video_1600p.m3u8?sig=abc"
        val audio = "https://cdn.example.com/hls/12345/audio_1.m3u8?sig=xyz"
        ExternalMediaLauncher.recordDetectedStream(video, tabKey)
        ExternalMediaLauncher.recordDetectedStream(audio, tabKey)
        assertEquals(audio, ExternalMediaLauncher.findAudioFallbackUrl(video, tabKey))
        assertNull(
            ExternalMediaLauncher.findAudioFallbackUrl(
                "https://cdn.example.com/hls/99999/video_1600p.m3u8",
                tabKey
            )
        )
        ExternalMediaLauncher.clearDetectedStreams(tabKey)
    }

    @Test
    fun clampStartPositionMs_enforcesBounds() {
        assertEquals(0L, MediaPlayerHelper.clampStartPositionMs(1_500L, 120_000L))
        assertEquals(0L, MediaPlayerHelper.clampStartPositionMs(116_000L, 120_000L))
        assertEquals(45_000L, MediaPlayerHelper.clampStartPositionMs(45_000L, 120_000L))
        assertEquals(15_000L, MediaPlayerHelper.clampStartPositionMs(15_000L, 0L))
    }

    @Test
    fun formatHttpStatusError_formatsCommonCodes() {
        assertEquals("HTTP 403 (access denied / headers or cookies required)", MediaPlayerHelper.formatHttpStatusError(403))
        assertEquals("HTTP 404 (stream link expired or removed)", MediaPlayerHelper.formatHttpStatusError(404))
        assertEquals("HTTP 502", MediaPlayerHelper.formatHttpStatusError(502))
    }

    @Test
    fun subtitleRingBuffer_capturesVttAndSrtAndClears() {
        val tabKey = "test-subs"
        ExternalMediaLauncher.clearDetectedStreams(tabKey)
        assertEquals(true, ExternalMediaLauncher.recordIfSubtitle("https://cdn.example.com/en.vtt?sig=1", tabKey))
        assertEquals(true, ExternalMediaLauncher.recordIfSubtitle("https://cdn.example.com/es.srt", tabKey))
        assertEquals(false, ExternalMediaLauncher.recordIfSubtitle("https://cdn.example.com/seg.ts", tabKey))
        assertEquals(2, ExternalMediaLauncher.getSubtitleCandidates(tabKey).size)
        ExternalMediaLauncher.clearDetectedStreams(tabKey)
        assertEquals(0, ExternalMediaLauncher.getSubtitleCandidates(tabKey).size)
    }

    @Test
    fun formatSpeedLabel_formatsKnownSpeeds() {
        assertEquals("1.25×", MediaPlayerHelper.formatSpeedLabel(1.25f))
        assertEquals("2.0×", MediaPlayerHelper.formatSpeedLabel(2.0f))
    }

    @Test
    fun trackLabelFormatters_formatVideoAudioSubtitle() {
        assertEquals(
            "4K · HEVC · 24fps · HDR",
            MediaPlayerHelper.formatVideoTrackLabel(3840, 2160, "video/hevc", "hvc1", 23.976f, isHdr = true)
        )
        assertEquals(
            "EN · E-AC-3 5.1",
            MediaPlayerHelper.formatAudioTrackLabel("en", "audio/eac3", 6)
        )
        assertEquals(
            "English (Ext)",
            MediaPlayerHelper.formatSubtitleTrackLabel("en", "English", isExternal = true)
        )
    }

    @Test
    fun computeSurfaceSize_handles240To1On1080p() {
        assertEquals(
            MediaPlayerHelper.SurfaceSize(1920, 800),
            MediaPlayerHelper.computeSurfaceSize(1920, 1080, 3840, 1600, 1f, MediaPlayerHelper.AspectMode.FIT)
        )
        assertEquals(
            MediaPlayerHelper.SurfaceSize(1920, 802),
            MediaPlayerHelper.computeSurfaceSize(1920, 1080, 1916, 800, 1f, MediaPlayerHelper.AspectMode.FIT)
        )
        assertEquals(
            MediaPlayerHelper.SurfaceSize(1920, 802),
            MediaPlayerHelper.computeSurfaceSize(1920, 1080, 1278, 534, 1f, MediaPlayerHelper.AspectMode.FIT)
        )
        assertEquals(
            MediaPlayerHelper.SurfaceSize(2592, 1080),
            MediaPlayerHelper.computeSurfaceSize(1920, 1080, 3840, 1600, 1f, MediaPlayerHelper.AspectMode.FILL)
        )
        assertEquals(
            MediaPlayerHelper.SurfaceSize(1920, 1080),
            MediaPlayerHelper.computeSurfaceSize(1920, 1080, 3840, 1600, 1f, MediaPlayerHelper.AspectMode.STRETCH)
        )
        assertEquals(
            MediaPlayerHelper.SurfaceSize(1920, 1080),
            MediaPlayerHelper.computeSurfaceSize(1920, 1080, 3840, 1600, 1f, MediaPlayerHelper.AspectMode.RATIO_16_9)
        )
        assertEquals(
            MediaPlayerHelper.SurfaceSize(1440, 1080),
            MediaPlayerHelper.computeSurfaceSize(1920, 1080, 3840, 1600, 1f, MediaPlayerHelper.AspectMode.RATIO_4_3)
        )
        assertEquals(
            MediaPlayerHelper.SurfaceSize(1280, 720),
            MediaPlayerHelper.computeSurfaceSize(1920, 1080, 1280, 720, 1f, MediaPlayerHelper.AspectMode.ORIGINAL)
        )
    }

    @Test
    fun computeSurfaceSize_handles4To3PortraitAnamorphicAndInvalid() {
        assertEquals(
            MediaPlayerHelper.SurfaceSize(1440, 1080),
            MediaPlayerHelper.computeSurfaceSize(1920, 1080, 1440, 1080, 1f, MediaPlayerHelper.AspectMode.FIT)
        )
        assertEquals(
            MediaPlayerHelper.SurfaceSize(608, 1080),
            MediaPlayerHelper.computeSurfaceSize(1920, 1080, 1080, 1920, 1f, MediaPlayerHelper.AspectMode.FIT)
        )
        val anamorphic = MediaPlayerHelper.computeSurfaceSize(1920, 1080, 720, 576, 1.33f, MediaPlayerHelper.AspectMode.FIT)
        assertEquals(1080, anamorphic.height)
        assertEquals(1796, anamorphic.width)
        assertEquals(
            MediaPlayerHelper.SurfaceSize(1920, 1080),
            MediaPlayerHelper.computeSurfaceSize(1920, 1080, 0, 0, Float.NaN, MediaPlayerHelper.AspectMode.FIT)
        )
        assertEquals(
            MediaPlayerHelper.SurfaceSize(0, 0),
            MediaPlayerHelper.computeSurfaceSize(-1, 0, 1920, 1080, 1f, MediaPlayerHelper.AspectMode.FIT)
        )
    }

    @Test
    fun aspectMode_cyclesCorrectly() {
        assertEquals(MediaPlayerHelper.AspectMode.FILL, MediaPlayerHelper.AspectMode.FIT.next())
        assertEquals(MediaPlayerHelper.AspectMode.STRETCH, MediaPlayerHelper.AspectMode.FILL.next())
        assertEquals(MediaPlayerHelper.AspectMode.ORIGINAL, MediaPlayerHelper.AspectMode.STRETCH.next())
        assertEquals(MediaPlayerHelper.AspectMode.RATIO_16_9, MediaPlayerHelper.AspectMode.ORIGINAL.next())
        assertEquals(MediaPlayerHelper.AspectMode.RATIO_16_10, MediaPlayerHelper.AspectMode.RATIO_16_9.next())
        assertEquals(MediaPlayerHelper.AspectMode.RATIO_4_3, MediaPlayerHelper.AspectMode.RATIO_16_10.next())
        assertEquals(MediaPlayerHelper.AspectMode.RATIO_18_9, MediaPlayerHelper.AspectMode.RATIO_4_3.next())
        assertEquals(MediaPlayerHelper.AspectMode.RATIO_1_85, MediaPlayerHelper.AspectMode.RATIO_18_9.next())
        assertEquals(MediaPlayerHelper.AspectMode.RATIO_21_9, MediaPlayerHelper.AspectMode.RATIO_1_85.next())
        assertEquals(MediaPlayerHelper.AspectMode.FIT, MediaPlayerHelper.AspectMode.RATIO_21_9.next())
    }

    @Test
    fun parseRetryAfterMs_parsesSecondsHttpDateAndRejectsInvalid() {
        assertEquals(5_000L, MediaPlayerHelper.parseRetryAfterMs(mapOf("Retry-After" to listOf("5"))))
        assertEquals(12_000L, MediaPlayerHelper.parseRetryAfterMs(mapOf("retry-after" to listOf("12"))))
        assertEquals(-1L, MediaPlayerHelper.parseRetryAfterMs(mapOf("Retry-After" to listOf("-3"))))
        assertEquals(-1L, MediaPlayerHelper.parseRetryAfterMs(mapOf("Retry-After" to listOf("invalid"))))
        assertEquals(-1L, MediaPlayerHelper.parseRetryAfterMs(emptyMap()))
        assertEquals(-1L, MediaPlayerHelper.parseRetryAfterMs(null))

        val now = 1_700_000_000_000L
        val fmt = java.text.SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss zzz", java.util.Locale.US)
        val futureHeader = fmt.format(java.util.Date(now + 10_000L))
        val parsed = MediaPlayerHelper.parseRetryAfterMs(mapOf("RETRY-AFTER" to listOf(futureHeader)), nowEpochMs = now)
        assertEquals(true, parsed in 9_000L..11_000L)
    }

    @Test
    fun computeRateLimitBackoffMs_failFastWithoutHeaderAndHonorsRetryAfter() {
        // Absent Retry-After: at most 1 retry (2500..2900ms), never 0ms, fail-fast on attempt 2
        assertEquals(2_500L, MediaPlayerHelper.computeRateLimitBackoffMs(errorCount = 1, retryAfterMs = -1L, jitterMs = 0L))
        assertEquals(2_900L, MediaPlayerHelper.computeRateLimitBackoffMs(errorCount = 1, retryAfterMs = -1L, jitterMs = 500L))
        assertEquals(-1L, MediaPlayerHelper.computeRateLimitBackoffMs(errorCount = 2, retryAfterMs = -1L, jitterMs = 0L))

        // Present Retry-After <= 30s: honors max(retryAfterMs, 2000ms) + jitter, max 2 retries
        assertEquals(5_100L, MediaPlayerHelper.computeRateLimitBackoffMs(errorCount = 1, retryAfterMs = 5_000L, jitterMs = 100L))
        assertEquals(5_000L, MediaPlayerHelper.computeRateLimitBackoffMs(errorCount = 2, retryAfterMs = 5_000L, jitterMs = 0L))
        assertEquals(-1L, MediaPlayerHelper.computeRateLimitBackoffMs(errorCount = 3, retryAfterMs = 5_000L, jitterMs = 0L))

        // Present Retry-After < 2000ms still enforces >= 2000ms floor
        assertEquals(2_000L, MediaPlayerHelper.computeRateLimitBackoffMs(errorCount = 1, retryAfterMs = 0L, jitterMs = 0L))

        // Retry-After > 30s -> immediate fail fast
        assertEquals(-1L, MediaPlayerHelper.computeRateLimitBackoffMs(errorCount = 1, retryAfterMs = 31_000L, jitterMs = 0L))
    }

    @Test
    fun capturedRequestHeaders_lookupClearEvictionAndRefererHost() {
        val tabKey = "test-headers"
        ExternalMediaLauncher.clearDetectedStreams(tabKey)
        val url = "https://cdn.example.com/media/video.mp4?token=secret"
        ExternalMediaLauncher.recordMediaOrSubtitle(
            url = url,
            tabKey = tabKey,
            requestHeaders = mapOf(
                "referer" to "https://embed.example.org/player/123?foo=bar",
                "Origin" to "https://embed.example.org",
                "User-Agent" to "Mozilla/5.0 Test",
                "Accept-Language" to "en-US,en;q=0.9"
            )
        )
        val captured = ExternalMediaLauncher.getCapturedHeaders(url)
        assertNotNull(captured)
        assertEquals("https://embed.example.org/player/123?foo=bar", captured?.referer)
        assertEquals("https://embed.example.org", captured?.origin)
        assertEquals("Mozilla/5.0 Test", captured?.userAgent)
        assertEquals("en-US,en;q=0.9", captured?.acceptLanguage)
        assertEquals("embed.example.org", ExternalMediaLauncher.extractRefererHost(captured?.referer))
        assertEquals("none", ExternalMediaLauncher.extractRefererHost(null))

        // Bounded eviction (MAX_CAPTURED_HEADERS = 32)
        for (i in 0 until 40) {
            ExternalMediaLauncher.recordCapturedHeaders(
                "https://cdn.example.com/media/v$i.mp4",
                mapOf("Referer" to "https://ref$i.example.org/")
            )
        }
        assertNull(ExternalMediaLauncher.getCapturedHeaders(url))
        assertNotNull(ExternalMediaLauncher.getCapturedHeaders("https://cdn.example.com/media/v39.mp4"))

        // Clear removes all captured headers
        ExternalMediaLauncher.clearDetectedStreams(tabKey)
        assertNull(ExternalMediaLauncher.getCapturedHeaders("https://cdn.example.com/media/v39.mp4"))
    }
}

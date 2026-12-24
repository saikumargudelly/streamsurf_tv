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
    fun formatStatusPill_formats4kHdrAndDolby() {
        assertEquals(
            "4K · HEVC · E-AC-3 5.1 · HDR",
            MediaPlayerHelper.formatStatusPill(
                width = 3840,
                height = 2160,
                videoMime = "video/hevc",
                videoCodecs = "hvc1.2.4.L153",
                audioMime = "audio/eac3",
                audioChannels = 6,
                isHdr = true,
                isDolbyVision = false
            )
        )
        assertEquals(
            "1080p · H.264 · AAC 2.0 · SDR",
            MediaPlayerHelper.formatStatusPill(
                width = 1920,
                height = 1080,
                videoMime = "video/avc",
                videoCodecs = "avc1.640028",
                audioMime = "audio/mp4a-latm",
                audioChannels = 2,
                isHdr = false,
                isDolbyVision = false
            )
        )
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
}

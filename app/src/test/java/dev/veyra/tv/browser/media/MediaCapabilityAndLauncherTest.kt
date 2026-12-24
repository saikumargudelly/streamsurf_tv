package dev.veyra.tv.browser.media

import android.view.Display
import dev.veyra.tv.browser.security.SecurityPolicy
import dev.veyra.tv.browser.storage.BrowserPreferences.VideoQualityMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MediaCapabilityAndLauncherTest {

    private val tv4kFull = DeviceMediaCapability(
        physicalWidth = 3840,
        physicalHeight = 2160,
        maxRefreshRateFps = 60.0f,
        supportedHdrTypes = setOf(
            Display.HdrCapabilities.HDR_TYPE_DOLBY_VISION,
            Display.HdrCapabilities.HDR_TYPE_HDR10,
            Display.HdrCapabilities.HDR_TYPE_HLG
        ),
        hwVp94k = true,
        hwHevc4k = true,
        hwAv14k = true,
        isLowRamDevice = false,
        totalMemBytes = 2L * 1024L * 1024L * 1024L
    )

    @Test
    fun testFormatCapabilityBadge() {
        assertEquals(
            "4K60 · DV/HDR10/HLG · HEVC/VP9/AV1 HW",
            tv4kFull.formatCapabilityBadge()
        )
        val hdOnly = tv4kFull.copy(
            physicalWidth = 1920,
            physicalHeight = 1080,
            supportedHdrTypes = emptySet(),
            hwVp94k = false,
            hwHevc4k = false,
            hwAv14k = false
        )
        assertEquals("1080p · No 4K HW", hdOnly.formatCapabilityBadge())
    }

    @Test
    fun testShouldCapDisplayTo1080pMatrix() {
        val tv4kRam4Gb = tv4kFull.copy(totalMemBytes = 4L * 1024L * 1024L * 1024L)
        // 2 GB TV defaults AUTO to 1080p cap; 4 GB TV allows HW 4K in AUTO
        assertTrue(SecurityPolicy.shouldCapDisplayTo1080p(VideoQualityMode.AUTO, tv4kFull))
        assertFalse(SecurityPolicy.shouldCapDisplayTo1080p(VideoQualityMode.AUTO, tv4kRam4Gb))
        assertTrue(SecurityPolicy.shouldCapDisplayTo1080p(VideoQualityMode.CAP_1080P, tv4kRam4Gb))
        assertFalse(SecurityPolicy.shouldCapDisplayTo1080p(VideoQualityMode.FORCE_4K_EXPERIMENTAL, tv4kFull))

        val lowRam4k = tv4kRam4Gb.copy(isLowRamDevice = true)
        assertTrue(SecurityPolicy.shouldCapDisplayTo1080p(VideoQualityMode.AUTO, lowRam4k))
        assertFalse(SecurityPolicy.shouldCapDisplayTo1080p(VideoQualityMode.FORCE_4K_EXPERIMENTAL, lowRam4k))

        val noHw4k = tv4kRam4Gb.copy(hwVp94k = false, hwHevc4k = false, hwAv14k = false)
        assertTrue(SecurityPolicy.shouldCapDisplayTo1080p(VideoQualityMode.AUTO, noHw4k))

        val panel1080p = tv4kRam4Gb.copy(physicalWidth = 1920, physicalHeight = 1080)
        assertTrue(SecurityPolicy.shouldCapDisplayTo1080p(VideoQualityMode.AUTO, panel1080p))

        assertTrue(SecurityPolicy.buildCodecPolicyJson(VideoQualityMode.AUTO, tv4kFull).contains("\"cap1080p\":true"))
        assertTrue(SecurityPolicy.buildCodecPolicyJson(VideoQualityMode.AUTO, tv4kRam4Gb).contains("\"cap1080p\":false"))
        assertTrue(SecurityPolicy.buildCodecPolicyJson(VideoQualityMode.FORCE_4K_EXPERIMENTAL, tv4kFull).contains("\"cap1080p\":false"))
    }

    @Test
    fun testShouldBlockAv1() {
        assertFalse(SecurityPolicy.shouldBlockAv1(VideoQualityMode.AUTO, tv4kFull))
        assertTrue(SecurityPolicy.shouldBlockAv1(VideoQualityMode.AUTO, tv4kFull.copy(hwAv14k = false)))
        assertTrue(SecurityPolicy.shouldBlockAv1(VideoQualityMode.AUTO, tv4kFull.copy(isLowRamDevice = true)))
        assertFalse(SecurityPolicy.shouldBlockAv1(VideoQualityMode.FORCE_4K_EXPERIMENTAL, tv4kFull.copy(isLowRamDevice = true)))
    }

    @Test
    fun testResolveMediaMimeType() {
        assertEquals("video/mp4", ExternalMediaLauncher.resolveMediaMimeType("https://cdn.example.com/movie.mp4?token=abc"))
        assertEquals("video/mp4", ExternalMediaLauncher.resolveMediaMimeType("https://cdn.example.com/movie.m4v"))
        assertEquals("video/x-matroska", ExternalMediaLauncher.resolveMediaMimeType("https://cdn.example.com/movie.mkv"))
        assertEquals("video/webm", ExternalMediaLauncher.resolveMediaMimeType("https://cdn.example.com/movie.webm"))
        assertEquals("video/quicktime", ExternalMediaLauncher.resolveMediaMimeType("https://cdn.example.com/movie.mov"))
        assertEquals("video/x-msvideo", ExternalMediaLauncher.resolveMediaMimeType("https://cdn.example.com/movie.avi"))
        assertEquals("video/x-flv", ExternalMediaLauncher.resolveMediaMimeType("https://cdn.example.com/movie.flv"))
        assertEquals("application/vnd.apple.mpegurl", ExternalMediaLauncher.resolveMediaMimeType("https://cdn.example.com/master.m3u8#t=10"))
        assertEquals("application/dash+xml", ExternalMediaLauncher.resolveMediaMimeType("https://cdn.example.com/manifest.mpd"))
        // Segments must be skipped
        assertNull(ExternalMediaLauncher.resolveMediaMimeType("https://cdn.example.com/seg_001.ts"))
        assertNull(ExternalMediaLauncher.resolveMediaMimeType("https://cdn.example.com/chunk.m4s"))
        assertNull(ExternalMediaLauncher.resolveMediaMimeType("https://cdn.example.com/video.cmfv"))
        assertNull(ExternalMediaLauncher.resolveMediaMimeType("https://cdn.example.com/audio.cmfa"))
        assertNull(ExternalMediaLauncher.resolveMediaMimeType("https://www.youtube.com/tv"))
        assertNull(ExternalMediaLauncher.resolveMediaMimeType(null))
    }

    @Test
    fun testProfileAwareCodecPolicyJson() {
        val capWithProfiles = tv4kFull.copy(
            videoProfiles = mapOf(
                MediaCapabilityProbe.MIME_AVC to VideoCodecProfile(
                    mimeType = MediaCapabilityProbe.MIME_AVC,
                    hasHardware = true,
                    maxWidth = 3840,
                    maxHeight = 2160,
                    maxFpsAt4k = 30,
                    maxBitrateBps = 50_000_000L,
                    supports8Bit = true,
                    supportsHi10p = false
                ),
                MediaCapabilityProbe.MIME_AV1 to VideoCodecProfile(
                    mimeType = MediaCapabilityProbe.MIME_AV1,
                    hasHardware = true,
                    maxWidth = 3840,
                    maxHeight = 2160,
                    maxFpsAt4k = 60,
                    maxBitrateBps = 60_000_000L,
                    supports8Bit = true,
                    supports10Bit = false
                )
            ),
            audioProfiles = mapOf(
                "audio/eac3" to AudioCodecProfile("audio/eac3", supported = true, hasHardware = true, codecName = "OMX.realtek.audio.dolby.eac3.decoder")
            )
        )
        val json = SecurityPolicy.buildCodecPolicyJson(VideoQualityMode.AUTO, capWithProfiles)
        assertTrue(json.contains("\"blockAv1\":false"))
        assertTrue(json.contains("\"blockAv1_10\":true"))
        assertTrue(json.contains("\"hwMaxW\":3840"))
        assertTrue(json.contains("\"hwMaxH\":2160"))
        assertTrue(json.contains("\"avcMax4kFps\":30"))
        assertTrue(json.contains("\"avcHi10p\":false"))
        assertTrue(json.contains("\"maxBitrate\":60000000"))
        assertTrue(capWithProfiles.audioProfile("audio/eac3")?.hasHardware == true)
    }

    @Test
    fun testSecureVsClearAnd8kCap() {
        val secProfile = VideoCodecProfile(
            mimeType = MediaCapabilityProbe.MIME_HEVC,
            hasHardware = true,
            supportsSecurePlayback = true,
            maxWidth = 3840,
            maxHeight = 2160,
            secureMaxWidth = 1920,
            secureMaxHeight = 1080
        )
        assertTrue(secProfile.supports4k)
        assertFalse(secProfile.supports8k)
        assertEquals(1920, secProfile.secureMaxWidth)
        assertTrue(secProfile.supportsSecurePlayback)
    }

    @Test
    fun testVideoActiveBlurGuardGating() {
        assertTrue(SecurityPolicy.shouldEnableVideoActiveBlurGuard(VideoQualityMode.AUTO, tv4kFull))
        assertTrue(SecurityPolicy.shouldEnableVideoActiveBlurGuard(VideoQualityMode.FORCE_4K_EXPERIMENTAL, tv4kFull))
        assertFalse(SecurityPolicy.shouldEnableVideoActiveBlurGuard(VideoQualityMode.CAP_1080P, tv4kFull))
        val ram4Gb = tv4kFull.copy(totalMemBytes = 4L * 1024L * 1024L * 1024L)
        assertFalse(SecurityPolicy.shouldEnableVideoActiveBlurGuard(VideoQualityMode.AUTO, ram4Gb))
    }

    @Test
    fun testDetectedStreamRingBuffer() {
        ExternalMediaLauncher.clearDetectedStreams("tab1")
        ExternalMediaLauncher.recordDetectedStream("https://cdn.example.com/seg_001.ts", "tab1")
        assertNull(ExternalMediaLauncher.getLatestDetectedStream("tab1"))
        ExternalMediaLauncher.recordDetectedStream("https://cdn.example.com/master.m3u8", "tab1")
        assertEquals("https://cdn.example.com/master.m3u8", ExternalMediaLauncher.getLatestDetectedStream("tab1"))
        ExternalMediaLauncher.recordDetectedStream("https://cdn.example.com/movie.mp4", "tab1")
        // Master playlist remains highest priority over a plain progressive .mp4
        assertEquals("https://cdn.example.com/master.m3u8", ExternalMediaLauncher.getLatestDetectedStream("tab1"))
        ExternalMediaLauncher.clearDetectedStreams("tab1")
        assertNull(ExternalMediaLauncher.getLatestDetectedStream("tab1"))
    }

    @Test
    fun testSpoofScreenOnlyInForce4kExperimental() {
        val autoJson = SecurityPolicy.buildCodecPolicyJson(VideoQualityMode.AUTO, tv4kFull)
        val expJson = SecurityPolicy.buildCodecPolicyJson(VideoQualityMode.FORCE_4K_EXPERIMENTAL, tv4kFull)
        assertTrue(autoJson.contains("\"spoofScreen\":false"))
        assertTrue(expJson.contains("\"spoofScreen\":true"))
        assertTrue(expJson.contains("\"physW\":3840"))
        assertTrue(expJson.contains("\"physH\":2160"))
        assertTrue(autoJson.contains("\"av1P2\":false"))
    }
}

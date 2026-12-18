package dev.veyra.tv.browser.filter

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HlsAdStripperTest {

    @Test
    fun testStripsMidrollCueOutToCueInAndPreservesRelativeUrls() {
        val manifest = """
            #EXTM3U
            #EXT-X-VERSION:3
            #EXT-X-TARGETDURATION:6
            #EXT-X-MEDIA-SEQUENCE:100
            #EXTINF:6.0,
            seg_100.ts
            #EXT-X-DISCONTINUITY
            #EXT-X-CUE-OUT:12.0
            #EXTINF:6.0,
            ads/preroll_1.ts
            #EXT-X-CUE-OUT-CONT:6.0/12.0
            #EXTINF:6.0,
            ads/preroll_2.ts
            #EXT-X-CUE-IN
            #EXT-X-DISCONTINUITY
            #EXTINF:6.0,
            seg_101.ts
            #EXT-X-ENDLIST
        """.trimIndent()

        val result = HlsAdStripper.stripAds(manifest)
        assertTrue(result.changed)
        assertEquals(2, result.strippedSegments)
        assertEquals(0, result.leadingSegmentsRemoved)
        assertFalse(result.content.contains("ads/preroll_1.ts"))
        assertFalse(result.content.contains("ads/preroll_2.ts"))
        assertFalse(result.content.contains("#EXT-X-CUE-OUT"))
        assertFalse(result.content.contains("#EXT-X-CUE-IN"))
        // Relative segment URLs and single discontinuity preserved
        assertTrue(result.content.contains("seg_100.ts"))
        assertTrue(result.content.contains("seg_101.ts"))
        assertEquals(1, result.content.lines().count { it == "#EXT-X-DISCONTINUITY" })
        // Media sequence untouched when no leading segments stripped
        assertTrue(result.content.contains("#EXT-X-MEDIA-SEQUENCE:100"))
    }

    @Test
    fun testLeadingAdBreakIncrementsMediaSequence() {
        val manifest = """
            #EXTM3U
            #EXT-X-VERSION:3
            #EXT-X-TARGETDURATION:4
            #EXT-X-MEDIA-SEQUENCE:50
            #EXT-X-CUE-OUT:8.0
            #EXTINF:4.0,
            ad_0.ts
            #EXTINF:4.0,
            ad_1.ts
            #EXT-X-CUE-IN
            #EXTINF:4.0,
            live_52.ts
            #EXTINF:4.0,
            live_53.ts
        """.trimIndent()

        val result = HlsAdStripper.stripAds(manifest)
        assertTrue(result.changed)
        assertEquals(2, result.strippedSegments)
        assertEquals(2, result.leadingSegmentsRemoved)
        assertTrue(result.content.contains("#EXT-X-MEDIA-SEQUENCE:52"))
        assertFalse(result.content.contains("ad_0.ts"))
        assertTrue(result.content.contains("live_52.ts"))
        assertFalse(result.content.contains("#EXT-X-DISCONTINUITY"))
    }

    @Test
    fun testDateRangeScte35OutAndInStripped() {
        val manifest = """
            #EXTM3U
            #EXT-X-VERSION:6
            #EXT-X-TARGETDURATION:6
            #EXT-X-MEDIA-SEQUENCE:1
            #EXTINF:6.0,
            content_1.ts
            #EXT-X-DATERANGE:ID="ad-1",START-DATE="2026-01-01T00:00:06Z",SCTE35-OUT=0xFC30
            #EXTINF:6.0,
            ssai_ad_1.ts
            #EXT-X-DATERANGE:ID="ad-1",START-DATE="2026-01-01T00:00:12Z",SCTE35-IN=0xFC30
            #EXTINF:6.0,
            content_2.ts
        """.trimIndent()

        val result = HlsAdStripper.stripAds(manifest)
        assertTrue(result.changed)
        assertEquals(1, result.strippedSegments)
        assertFalse(result.content.contains("ssai_ad_1.ts"))
        assertFalse(result.content.contains("SCTE35-OUT"))
        assertTrue(result.content.contains("content_1.ts"))
        assertTrue(result.content.contains("content_2.ts"))
    }

    @Test
    fun testOatclsScte35BlockAndStickyKeyPreserved() {
        val manifest = """
            #EXTM3U
            #EXT-X-VERSION:3
            #EXT-X-TARGETDURATION:6
            #EXT-X-MEDIA-SEQUENCE:10
            #EXTINF:6.0,
            c1.ts
            #EXT-OATCLS-SCTE35:/DAlAAAAAAAAAP/wFAUAAAABf+/+AAAAADgAAAA=
            #EXT-X-KEY:METHOD=AES-128,URI="https://example.com/content.key"
            #EXTINF:6.0,
            ad_break.ts
            #EXT-X-DISCONTINUITY
            #EXTINF:6.0,
            c2.ts
        """.trimIndent()

        val result = HlsAdStripper.stripAds(manifest)
        assertTrue(result.changed)
        assertEquals(1, result.strippedSegments)
        assertFalse(result.content.contains("ad_break.ts"))
        assertTrue(result.content.contains("#EXT-X-KEY:METHOD=AES-128,URI=\"https://example.com/content.key\""))
        assertTrue(result.content.contains("c2.ts"))
    }

    @Test
    fun testSkipsMasterDrmEmptyAndMalformedPlaylists() {
        val master = """
            #EXTM3U
            #EXT-X-STREAM-INF:BANDWIDTH=1280000
            720p.m3u8
        """.trimIndent()
        assertFalse(HlsAdStripper.stripAds(master).changed)

        val drm = """
            #EXTM3U
            #EXT-X-KEY:METHOD=SAMPLE-AES,URI="data:text/plain;base64,AAA",KEYFORMAT="urn:uuid:edef8ba9-79d6-4ace-a3c8-27dcd51d21ed"
            #EXT-X-CUE-OUT:10
            #EXTINF:5.0,
            ad.ts
            #EXT-X-CUE-IN
            #EXTINF:5.0,
            main.ts
        """.trimIndent()
        assertFalse(HlsAdStripper.stripAds(drm).changed)

        val allAds = """
            #EXTM3U
            #EXT-X-CUE-OUT:10
            #EXTINF:5.0,
            ad1.ts
            #EXT-X-CUE-IN
            #EXT-X-ENDLIST
        """.trimIndent()
        assertFalse(HlsAdStripper.stripAds(allAds).changed)

        assertFalse(HlsAdStripper.stripAds("not a playlist").changed)
    }

    @Test
    fun testEligibilityChecksOttAndAuthorizationHeader() {
        assertTrue(
            HlsAdStripper.isEligibleManifestRequest(
                url = "https://cdn.example.org/stream/index.m3u8?token=abc",
                requestHost = "cdn.example.org",
                mainUrl = "https://news.example.org/live",
                method = "GET",
                requestHeaders = mapOf("Accept" to "*/*")
            )
        )
        // Custom Authorization header MUST fail open
        assertFalse(
            HlsAdStripper.isEligibleManifestRequest(
                url = "https://cdn.example.org/stream/index.m3u8",
                requestHost = "cdn.example.org",
                mainUrl = "https://news.example.org/live",
                method = "GET",
                requestHeaders = mapOf("authorization" to "Bearer secret")
            )
        )
        // OTT hosts excluded
        assertFalse(
            HlsAdStripper.isEligibleManifestRequest(
                url = "https://stream.hotstar.com/live/master.m3u8",
                requestHost = "stream.hotstar.com",
                mainUrl = "https://www.hotstar.com/in",
                method = "GET"
            )
        )
        assertFalse(
            HlsAdStripper.isEligibleManifestRequest(
                url = "https://cdn.example.org/manifest.m3u8",
                requestHost = "cdn.example.org",
                mainUrl = "https://www.youtube.com/tv",
                method = "GET"
            )
        )
        // Non-GET excluded
        assertFalse(
            HlsAdStripper.isEligibleManifestRequest(
                url = "https://cdn.example.org/stream/index.m3u8",
                requestHost = "cdn.example.org",
                mainUrl = "https://news.example.org/live",
                method = "HEAD"
            )
        )
    }
}

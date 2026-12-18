package dev.veyra.tv.browser.filter

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SponsorBlockClientTest {

    @After
    fun tearDown() {
        SponsorBlockClient.clearCacheForTest()
    }

    @Test
    fun testExtractYouTubeVideoIdAcrossUrlFormats() {
        assertEquals("dQw4w9WgXcQ", SponsorBlockClient.extractYouTubeVideoId("https://www.youtube.com/tv#/watch?v=dQw4w9WgXcQ"))
        assertEquals("dQw4w9WgXcQ", SponsorBlockClient.extractYouTubeVideoId("https://www.youtube.com/tv?v=dQw4w9WgXcQ&list=PL123"))
        assertEquals("dQw4w9WgXcQ", SponsorBlockClient.extractYouTubeVideoId("https://www.youtube.com/watch?v=dQw4w9WgXcQ&t=42s"))
        assertEquals("dQw4w9WgXcQ", SponsorBlockClient.extractYouTubeVideoId("https://www.youtube.com/shorts/dQw4w9WgXcQ"))
        assertEquals("dQw4w9WgXcQ", SponsorBlockClient.extractYouTubeVideoId("https://youtu.be/dQw4w9WgXcQ?si=abc"))
        assertEquals("dQw4w9WgXcQ", SponsorBlockClient.extractYouTubeVideoId("dQw4w9WgXcQ"))
        assertNull(SponsorBlockClient.extractYouTubeVideoId("https://www.youtube.com/tv#/browse"))
        assertNull(SponsorBlockClient.extractYouTubeVideoId("https://example.com"))
    }

    @Test
    fun testSha256PrefixIsFourLowercaseHexChars() {
        // Known SHA-256("dQw4w9WgXcQ") starts with "8f12..." -> verify determinism & format
        val p1 = SponsorBlockClient.sha256HexPrefix("dQw4w9WgXcQ", 4)
        val p2 = SponsorBlockClient.sha256HexPrefix("dQw4w9WgXcQ", 4)
        assertEquals(4, p1.length)
        assertEquals(p1, p2)
        assertTrue(p1.all { it in '0'..'9' || it in 'a'..'f' })
        // Empty string SHA-256 starts with e3b0c442...
        assertEquals("e3b0", SponsorBlockClient.sha256HexPrefix("", 4))
    }

    @Test
    fun testParseSkipSegmentsMatchesExactVideoIdAndFiltersInvalid() {
        val json = """
            [
              {
                "videoID": "OTHER_VID11",
                "segments": [
                  { "category": "sponsor", "segment": [0.0, 40.0] }
                ]
              },
              {
                "videoID": "dQw4w9WgXcQ",
                "segments": [
                  { "category": "outro", "segment": [200.0, 212.5] },
                  { "category": "music_offtopic", "segment": [10.0, 20.0] },
                  { "category": "intro", "segment": [15.0, 15.4] },
                  { "category": "sponsor", "segment": [30.0, 55.2] },
                  { "category": "selfpromo", "segment": [120.0, 110.0] }
                ]
              }
            ]
        """.trimIndent()

        val parsed = SponsorBlockClient.parseSkipSegments(json, "dQw4w9WgXcQ")
        assertEquals(2, parsed.size)
        assertEquals("sponsor", parsed[0].category)
        assertEquals(30.0, parsed[0].startSeconds, 0.001)
        assertEquals(55.2, parsed[0].endSeconds, 0.001)
        assertEquals("outro", parsed[1].category)
        assertEquals(200.0, parsed[1].startSeconds, 0.001)
    }

    @Test
    fun testLruCacheBoundedAt32Entries() {
        SponsorBlockClient.clearCacheForTest()
        for (i in 1..35) {
            val id = String.format("vid%08d", i)
            SponsorBlockClient.putCachedForTest(id, emptyList())
        }
        assertEquals(SponsorBlockClient.MAX_CACHE_ENTRIES, SponsorBlockClient.cacheSizeForTest())
        assertNull(SponsorBlockClient.getCachedForTest("vid00000001"))
        assertNull(SponsorBlockClient.getCachedForTest("vid00000002"))
        assertNull(SponsorBlockClient.getCachedForTest("vid00000003"))
        assertNotNull(SponsorBlockClient.getCachedForTest("vid00000035"))
    }

    @Test
    fun testBridgeScriptGuardsDurationAndClampsOutroSeek() {
        val script = SponsorBlockClient.buildYouTubeTvBridgeScript()
        assertTrue(script.contains("Number.isFinite(v.duration)"))
        assertTrue(script.contains("Math.min(seg.end, v.duration - 0.5)"))
        assertTrue(script.contains("onSponsorBlockVideoChanged"))
        assertTrue(script.contains("onSponsorBlockSkipped"))
    }
}

package dev.veyra.tv.browser.filter

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DashAdStripperTest {

    @Test
    fun testStripsAdPeriodsAndScte35EventStream() {
        val mpd = """
            <?xml version="1.0" encoding="UTF-8"?>
            <MPD xmlns="urn:mpeg:dash:schema:mpd:2011" type="static">
              <Period id="preroll-ad-1" duration="PT15S">
                <AdaptationSet mimeType="video/mp4"><Representation id="v1"/></AdaptationSet>
              </Period>
              <Period id="content-1" duration="PT300S">
                <AdaptationSet mimeType="video/mp4"><Representation id="v2"/></AdaptationSet>
              </Period>
              <Period id="p-break-2" duration="PT30S">
                <EventStream schemeIdUri="urn:scte:scte35:2014:xml+bin"/>
                <AdaptationSet mimeType="video/mp4"><Representation id="v3"/></AdaptationSet>
              </Period>
              <Period id="content-2" duration="PT600S">
                <AdaptationSet mimeType="video/mp4"><Representation id="v4"/></AdaptationSet>
              </Period>
            </MPD>
        """.trimIndent()

        val result = DashAdStripper.stripAds(mpd)
        assertTrue(result.changed)
        assertEquals(2, result.strippedPeriods)
        assertEquals(2, result.keptPeriods)
        assertFalse(result.content.contains("preroll-ad-1"))
        assertFalse(result.content.contains("p-break-2"))
        assertTrue(result.content.contains("content-1"))
        assertTrue(result.content.contains("content-2"))
    }

    @Test
    fun testFailsOpenOnDrmAllAdAndMalformedManifests() {
        val drmMpd = """
            <?xml version="1.0" encoding="UTF-8"?>
            <MPD xmlns="urn:mpeg:dash:schema:mpd:2011">
              <Period id="ad-1">
                <AdaptationSet>
                  <ContentProtection schemeIdUri="urn:uuid:edef8ba9-79d6-4ace-a3c8-27dcd51d21ed"/>
                </AdaptationSet>
              </Period>
              <Period id="content-1"/>
            </MPD>
        """.trimIndent()
        val drmRes = DashAdStripper.stripAds(drmMpd)
        assertFalse(drmRes.changed)
        assertEquals(drmMpd, drmRes.content)

        val allAdMpd = """
            <?xml version="1.0" encoding="UTF-8"?>
            <MPD xmlns="urn:mpeg:dash:schema:mpd:2011">
              <Period id="preroll-ad-1"/>
              <Period id="midroll-ad-2"/>
            </MPD>
        """.trimIndent()
        val allAdRes = DashAdStripper.stripAds(allAdMpd)
        assertFalse(allAdRes.changed)
        assertEquals(allAdMpd, allAdRes.content)

        val malformed = "<MPD><Period id=\"ad-1\"><unclosed>"
        val malformedRes = DashAdStripper.stripAds(malformed)
        assertFalse(malformedRes.changed)
        assertEquals(malformed, malformedRes.content)
    }

    @Test
    fun testEligibilityBypassesOttAuthAndNonGet() {
        assertTrue(
            DashAdStripper.isEligibleManifestRequest(
                url = "https://cdn.example.com/live/stream.mpd?token=abc",
                requestHost = "cdn.example.com",
                mainUrl = "https://stream.example.com/watch",
                method = "GET"
            )
        )
        assertFalse(
            DashAdStripper.isEligibleManifestRequest(
                url = "https://cdn.example.com/live/stream.mpd",
                requestHost = "cdn.example.com",
                mainUrl = "https://stream.example.com/watch",
                method = "POST"
            )
        )
        assertFalse(
            DashAdStripper.isEligibleManifestRequest(
                url = "https://cdn.example.com/live/stream.mpd",
                requestHost = "cdn.example.com",
                mainUrl = "https://stream.example.com/watch",
                method = "GET",
                requestHeaders = mapOf("Authorization" to "Bearer secret")
            )
        )
        assertFalse(
            DashAdStripper.isEligibleManifestRequest(
                url = "https://cdn.hotstar.com/live/stream.mpd",
                requestHost = "cdn.hotstar.com",
                mainUrl = "https://www.hotstar.com/in",
                method = "GET"
            )
        )
    }
}

package dev.veyra.tv.browser.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class YouTubeBridgeValidatorTest {

    @Test
    fun allowsOnlyHttpsYouTubeOrigins() {
        assertTrue(VeyraWebViewController.isAllowedYouTubeOrigin("https://youtube.com"))
        assertTrue(VeyraWebViewController.isAllowedYouTubeOrigin("https://www.youtube.com"))
        assertTrue(VeyraWebViewController.isAllowedYouTubeOrigin("https://m.youtube.com"))
        assertTrue(VeyraWebViewController.isAllowedYouTubeOrigin("https://www.youtube.com:443"))

        assertFalse(VeyraWebViewController.isAllowedYouTubeOrigin(null))
        assertFalse(VeyraWebViewController.isAllowedYouTubeOrigin(""))
        assertFalse(VeyraWebViewController.isAllowedYouTubeOrigin("null"))
        assertFalse(VeyraWebViewController.isAllowedYouTubeOrigin("http://www.youtube.com"))
        assertFalse(VeyraWebViewController.isAllowedYouTubeOrigin("https://evil-youtube.com"))
        assertFalse(VeyraWebViewController.isAllowedYouTubeOrigin("https://youtube.com.evil.com"))
        assertFalse(VeyraWebViewController.isAllowedYouTubeOrigin("https://www.youtube.com:8443"))
        assertFalse(VeyraWebViewController.isAllowedYouTubeOrigin("https://user@www.youtube.com"))
        assertFalse(VeyraWebViewController.isAllowedYouTubeOrigin("https://www.hotstar.com"))
    }

    @Test
    fun parsesValidYouTubeBridgeMessages() {
        assertEquals(
            VeyraWebViewController.YouTubeBridgeAction.ExitToBrowserHome,
            VeyraWebViewController.parseYouTubeBridgeMessage("""{"type":"exitToBrowserHome"}""")
        )
        assertEquals(
            VeyraWebViewController.YouTubeBridgeAction.SponsorBlockVideoChanged("RiLJYEMbptg"),
            VeyraWebViewController.parseYouTubeBridgeMessage(
                """{"type":"onSponsorBlockVideoChanged","videoId":"RiLJYEMbptg"}"""
            )
        )
        assertEquals(
            VeyraWebViewController.YouTubeBridgeAction.SponsorBlockSkipped("sponsor"),
            VeyraWebViewController.parseYouTubeBridgeMessage(
                """{"type":"onSponsorBlockSkipped","category":"sponsor"}"""
            )
        )
    }

    @Test
    fun rejectsMalformedUnknownOrOversizedMessages() {
        assertNull(VeyraWebViewController.parseYouTubeBridgeMessage(null))
        assertNull(VeyraWebViewController.parseYouTubeBridgeMessage("not-json"))
        assertNull(VeyraWebViewController.parseYouTubeBridgeMessage("""{"type":"volumeUp"}"""))
        assertNull(VeyraWebViewController.parseYouTubeBridgeMessage("""{"type":"volumeDown"}"""))
        assertNull(VeyraWebViewController.parseYouTubeBridgeMessage("""{"type":"log","msg":"hi"}"""))
        assertNull(
            VeyraWebViewController.parseYouTubeBridgeMessage(
                """{"type":"onSponsorBlockVideoChanged","videoId":"bad"}"""
            )
        )
        assertNull(
            VeyraWebViewController.parseYouTubeBridgeMessage(
                """{"type":"onSponsorBlockVideoChanged","videoId":"https://youtu.be/RiLJYEMbptg"}"""
            )
        )
        assertNull(
            VeyraWebViewController.parseYouTubeBridgeMessage(
                """{"type":"onSponsorBlockSkipped","category":"arbitrary toast"}"""
            )
        )
        assertNull(
            VeyraWebViewController.parseYouTubeBridgeMessage(
                """{"type":"exitToBrowserHome","pad":"${"x".repeat(300)}"}"""
            )
        )
    }
}

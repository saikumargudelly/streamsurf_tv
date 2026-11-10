package dev.veyra.tv.browser.ui.ott

import dev.veyra.tv.browser.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class OttPlatformRegistryTest {

    @Test
    fun testAllPlatformsHaveValidIconsAndUrls() {
        val platforms = OttPlatformRegistry.getAllPlatforms()
        assertEquals(8, platforms.size)

        for (platform in platforms) {
            assertNotNull(platform.id)
            assertNotNull(platform.displayName)
            assertNotEquals(0, platform.iconResId)
            assertNotNull(platform.defaultUrl)
            assert(platform.domains.isNotEmpty())
        }
    }

    @Test
    fun testYouTubeMatching() {
        assertEquals(OttPlatform.YOUTUBE, OttPlatformRegistry.findByUrl("https://www.youtube.com"))
        assertEquals(OttPlatform.YOUTUBE, OttPlatformRegistry.findByUrl("https://youtube.com/tv"))
        assertEquals(OttPlatform.YOUTUBE, OttPlatformRegistry.findByUrl("https://youtu.be/abcdef123"))
        assertEquals(OttPlatform.YOUTUBE, OttPlatformRegistry.findByUrl("https://m.youtube.com/watch?v=xyz"))
        assertEquals(R.drawable.ic_ott_youtube, OttPlatformRegistry.getIconRes("https://youtube.com"))
    }

    @Test
    fun testPrimeVideoMatching() {
        assertEquals(OttPlatform.PRIME_VIDEO, OttPlatformRegistry.findByUrl("https://www.primevideo.com"))
        assertEquals(OttPlatform.PRIME_VIDEO, OttPlatformRegistry.findByUrl("https://primevideo.com/detail/123"))
        assertEquals(OttPlatform.PRIME_VIDEO, OttPlatformRegistry.findByUrl("https://www.amazon.com/primevideo"))
        assertEquals(OttPlatform.PRIME_VIDEO, OttPlatformRegistry.findByUrl("https://www.amazon.in/primevideo"))
        assertEquals(OttPlatform.PRIME_VIDEO, OttPlatformRegistry.findByUrl("https://www.amazon.in/gp/video/storefront"))
        assertEquals(R.drawable.ic_ott_prime, OttPlatformRegistry.getIconRes("https://www.primevideo.com"))
    }

    @Test
    fun testHotstarUnifiedMatching() {
        // Hotstar and Disney+ Hotstar are merged into a single Hotstar identity with the latest JioHotstar production icon
        assertEquals(OttPlatform.HOTSTAR, OttPlatformRegistry.findByUrl("https://www.hotstar.com"))
        assertEquals(OttPlatform.HOTSTAR, OttPlatformRegistry.findByUrl("https://hotstar.com/in/movies"))
        assertEquals(OttPlatform.HOTSTAR, OttPlatformRegistry.findByUrl("https://www.jiohotstar.com"))
        assertEquals(OttPlatform.HOTSTAR, OttPlatformRegistry.findByUrl("https://jiohotstar.com"))
        assertEquals(OttPlatform.HOTSTAR, OttPlatformRegistry.findByUrl("https://www.disneyplus.com"))
        assertEquals(OttPlatform.HOTSTAR, OttPlatformRegistry.findByUrl("https://disneyplus.com/browse"))
        assertEquals(R.drawable.ic_ott_hotstar, OttPlatformRegistry.getIconRes("https://www.hotstar.com"))
        assertEquals(R.drawable.ic_ott_hotstar, OttPlatformRegistry.getIconRes("https://jiohotstar.com"))
    }

    @Test
    fun testNetflixMatching() {
        assertEquals(OttPlatform.NETFLIX, OttPlatformRegistry.findByUrl("https://www.netflix.com"))
        assertEquals(OttPlatform.NETFLIX, OttPlatformRegistry.findByUrl("https://netflix.com/browse"))
        assertEquals(R.drawable.ic_ott_netflix, OttPlatformRegistry.getIconRes("https://netflix.com"))
    }

    @Test
    fun testSonyLivMatching() {
        assertEquals(OttPlatform.SONYLIV, OttPlatformRegistry.findByUrl("https://www.sonyliv.com"))
        assertEquals(OttPlatform.SONYLIV, OttPlatformRegistry.findByUrl("https://sonyliv.com/shows"))
        assertEquals(R.drawable.ic_ott_sonyliv, OttPlatformRegistry.getIconRes("https://sonyliv.com"))
    }

    @Test
    fun testZee5Matching() {
        assertEquals(OttPlatform.ZEE5, OttPlatformRegistry.findByUrl("https://www.zee5.com"))
        assertEquals(OttPlatform.ZEE5, OttPlatformRegistry.findByUrl("https://zee5.com/movies"))
        assertEquals(R.drawable.ic_ott_zee5, OttPlatformRegistry.getIconRes("https://zee5.com"))
    }

    @Test
    fun testJioCinemaMatching() {
        assertEquals(OttPlatform.JIOCINEMA, OttPlatformRegistry.findByUrl("https://www.jiocinema.com"))
        assertEquals(OttPlatform.JIOCINEMA, OttPlatformRegistry.findByUrl("https://jiocinema.com/sports"))
        assertEquals(R.drawable.ic_ott_jiocinema, OttPlatformRegistry.getIconRes("https://jiocinema.com"))
    }

    @Test
    fun testAppleTvMatching() {
        assertEquals(OttPlatform.APPLE_TV, OttPlatformRegistry.findByUrl("https://tv.apple.com"))
        assertEquals(OttPlatform.APPLE_TV, OttPlatformRegistry.findByUrl("https://www.apple.com/tv"))
        assertEquals(OttPlatform.APPLE_TV, OttPlatformRegistry.findByUrl("https://apple.com/apple-tv-plus"))
        assertEquals(R.drawable.ic_ott_appletv, OttPlatformRegistry.getIconRes("https://tv.apple.com"))
    }

    @Test
    fun testUnrelatedWebsitesDoNotMatchOttPlatform() {
        assertNull(OttPlatformRegistry.findByUrl("https://www.google.com"))
        assertNull(OttPlatformRegistry.findByUrl("https://en.wikipedia.org/wiki/Streaming"))
        assertNull(OttPlatformRegistry.findByUrl("https://github.com/torvalds/linux"))
        assertNull(OttPlatformRegistry.findByUrl("https://www.cricbuzz.com"))
        assertNull(OttPlatformRegistry.findByUrl("https://fake-netflix.com"))
        assertNull(OttPlatformRegistry.findByUrl("https://notyoutube.com"))
        assertNull(OttPlatformRegistry.findByUrl("https://hotstar-fake.xyz"))
        assertNull(OttPlatformRegistry.findByUrl(null))
        assertNull(OttPlatformRegistry.findByUrl(""))
        assertNull(OttPlatformRegistry.findByUrl("   "))

        assertEquals(R.drawable.ic_ref_globe, OttPlatformRegistry.getIconRes("https://www.google.com"))
        assertEquals(R.drawable.ic_ref_globe, OttPlatformRegistry.getIconRes(null))
    }
}


package dev.veyra.tv.browser.storage

import org.junit.Assert.assertEquals
import org.junit.Test

class FaviconCacheTest {

    @Test
    fun testNormalizeKey() {
        assertEquals("google.com", FaviconCache.normalizeKey("https://www.google.com"))
        assertEquals("google.com", FaviconCache.normalizeKey("https://google.com/search?q=test"))
        assertEquals("hotstar.com", FaviconCache.normalizeKey("https://www.hotstar.com/in"))
        assertEquals("github.com", FaviconCache.normalizeKey("http://github.com/repo"))
        assertEquals("en.wikipedia.org", FaviconCache.normalizeKey("https://en.wikipedia.org/wiki/Main_Page"))
        assertEquals("netflix.com", FaviconCache.normalizeKey("www.netflix.com"))
        assertEquals("youtube.com", FaviconCache.normalizeKey("youtube.com"))
        assertEquals("", FaviconCache.normalizeKey(null))
        assertEquals("", FaviconCache.normalizeKey("   "))
    }
}


package dev.veyra.tv.browser.storage

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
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

    @Test
    fun testComputeScaledDimensionsPreservesAspectRatio() {
        assertEquals(16 to 16, FaviconCache.computeScaledDimensions(16, 16, 44))
        assertEquals(44 to 44, FaviconCache.computeScaledDimensions(44, 44, 44))
        assertEquals(44 to 44, FaviconCache.computeScaledDimensions(128, 128, 44))
        assertEquals(44 to 22, FaviconCache.computeScaledDimensions(128, 64, 44))
        assertEquals(22 to 44, FaviconCache.computeScaledDimensions(64, 128, 44))
        assertEquals(44 to 15, FaviconCache.computeScaledDimensions(100, 33, 44))
        assertEquals(1 to 1, FaviconCache.computeScaledDimensions(0, 100, 44))
    }

    @Test
    fun testOnCacheEntryRemovedOnlyRemovesWhenEvictedOrCleared() {
        val keys = mutableSetOf("a.com", "b.com")
        FaviconCache.onCacheEntryRemoved(keys, "a.com", newValueIsNull = false)
        assertTrue(keys.contains("a.com"))

        FaviconCache.onCacheEntryRemoved(keys, "a.com", newValueIsNull = true)
        assertFalse(keys.contains("a.com"))
        assertTrue(keys.contains("b.com"))
    }
}


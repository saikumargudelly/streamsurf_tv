package dev.veyra.tv.browser.storage

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HeroThumbnailCacheTest {

    @Test
    fun testHashKeyDeterministicAndNormalized() {
        val h1 = HeroThumbnailCache.hashKey("https://www.youtube.com/watch?v=dQw4w9WgXcQ")
        val h2 = HeroThumbnailCache.hashKey("https://www.youtube.com/watch?v=dQw4w9WgXcQ  ")
        val h3 = HeroThumbnailCache.hashKey("HTTPS://WWW.YOUTUBE.COM/WATCH?V=DQW4W9WGXCQ")
        assertEquals(h1, h2)
        assertEquals(h1, h3)
        assertNotNull(h1)
        assertEquals(32, h1.length) // MD5 hex length

        val hotstarHash = HeroThumbnailCache.hashKey("https://www.hotstar.com/in/movies/126017")
        assertNotEquals(h1, hotstarHash)
    }

    @Test
    fun testShouldRecycleAfterPersistNeverRecyclesCallerBitmap() {
        assertFalse(HeroThumbnailCache.shouldRecycleAfterPersist(cacheInMemory = false, ownsScaledBitmap = false))
        assertFalse(HeroThumbnailCache.shouldRecycleAfterPersist(cacheInMemory = true, ownsScaledBitmap = false))
        assertFalse(HeroThumbnailCache.shouldRecycleAfterPersist(cacheInMemory = true, ownsScaledBitmap = true))
        assertTrue(HeroThumbnailCache.shouldRecycleAfterPersist(cacheInMemory = false, ownsScaledBitmap = true))
    }
}

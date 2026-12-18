package dev.veyra.tv.browser.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SpeculativeLoadManagerTest {

    @Test
    fun testConstantsMatchLowRamTvBudget() {
        assertEquals(400L, SpeculativeLoadManager.PREFETCH_DEBOUNCE_MS)
        assertEquals(2, SpeculativeLoadManager.MAX_PREFETCHES)
        assertEquals(30, SpeculativeLoadManager.PREFETCH_TTL_SECONDS)
    }

    @Test
    fun testIsEligibleForPrefetchRequiresHttpsAndHost() {
        assertTrue(SpeculativeLoadManager.isEligibleForPrefetch("https://www.youtube.com/tv"))
        assertTrue(SpeculativeLoadManager.isEligibleForPrefetch("https://www.hotstar.com/in"))
        assertTrue(SpeculativeLoadManager.isEligibleForPrefetch("https://www.primevideo.com"))
        assertFalse(SpeculativeLoadManager.isEligibleForPrefetch("http://example.com"))
        assertFalse(SpeculativeLoadManager.isEligibleForPrefetch("about:blank"))
        assertFalse(SpeculativeLoadManager.isEligibleForPrefetch("javascript:void(0)"))
        assertFalse(SpeculativeLoadManager.isEligibleForPrefetch("data:text/html,hi"))
        assertFalse(SpeculativeLoadManager.isEligibleForPrefetch(""))
        assertFalse(SpeculativeLoadManager.isEligibleForPrefetch(null))
    }

    @Test
    fun testExtractOrigin() {
        assertEquals("https://www.youtube.com", SpeculativeLoadManager.extractOrigin("https://www.youtube.com/tv#/browse"))
        assertEquals("https://www.hotstar.com", SpeculativeLoadManager.extractOrigin("https://www.hotstar.com:443/in/home"))
        assertEquals("http://example.local:8080", SpeculativeLoadManager.extractOrigin("http://example.local:8080/watch"))
        assertNull(SpeculativeLoadManager.extractOrigin("about:blank"))
        assertNull(SpeculativeLoadManager.extractOrigin("file:///etc/hosts"))
        assertNull(SpeculativeLoadManager.extractOrigin(null))
    }
}

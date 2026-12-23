package dev.veyra.tv.browser.storage

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SiteInputModeTest {

    @Test
    fun fromName_mapsSpatialSafelyToDpadForBackwardCompatibility() {
        assertEquals(BrowserPreferences.SiteInputMode.DPAD, BrowserPreferences.SiteInputMode.fromName("SPATIAL"))
        assertEquals(BrowserPreferences.SiteInputMode.DPAD, BrowserPreferences.SiteInputMode.fromName("spatial"))
        assertEquals(BrowserPreferences.SiteInputMode.DPAD, BrowserPreferences.SiteInputMode.fromName("DPAD"))
        assertEquals(BrowserPreferences.SiteInputMode.POINTER, BrowserPreferences.SiteInputMode.fromName("POINTER"))
        assertNull(BrowserPreferences.SiteInputMode.fromName("UNKNOWN"))
        assertNull(BrowserPreferences.SiteInputMode.fromName(null))
    }
}

package dev.veyra.tv.browser.ui

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MainActivityHelpersTest {

    @Test
    fun testShouldAutoHideToolbar() {
        assertTrue(
            MainActivity.shouldAutoHideToolbar(
                drawerOpen = false,
                searchOpen = false,
                remoteOpen = false,
                toolbarHasFocus = false
            )
        )
        assertFalse(
            MainActivity.shouldAutoHideToolbar(
                drawerOpen = true,
                searchOpen = false,
                remoteOpen = false,
                toolbarHasFocus = false
            )
        )
        assertFalse(
            MainActivity.shouldAutoHideToolbar(
                drawerOpen = false,
                searchOpen = true,
                remoteOpen = false,
                toolbarHasFocus = false
            )
        )
        assertFalse(
            MainActivity.shouldAutoHideToolbar(
                drawerOpen = false,
                searchOpen = false,
                remoteOpen = true,
                toolbarHasFocus = false
            )
        )
        assertFalse(
            MainActivity.shouldAutoHideToolbar(
                drawerOpen = false,
                searchOpen = false,
                remoteOpen = false,
                toolbarHasFocus = true
            )
        )
    }
}

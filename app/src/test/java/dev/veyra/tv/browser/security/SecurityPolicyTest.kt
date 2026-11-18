package dev.veyra.tv.browser.security

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SecurityPolicyTest {

    @Test
    fun testDesktopUserAgentProfile() {
        val ua = SecurityPolicy.DESKTOP_USER_AGENT
        assertTrue(ua.contains("Windows NT 10.0"))
        assertTrue(ua.contains("Win64; x64"))
        assertTrue(ua.contains("Chrome/"))
        assertTrue(ua.contains("Safari/537.36"))
        assertFalse(ua.contains("Android"))
        assertFalse(ua.contains("Mobile"))
    }

    @Test
    fun testLeanbackUserAgentProfile() {
        val ua = SecurityPolicy.TV_LEANBACK_USER_AGENT
        assertTrue(ua.contains("GoogleTV"))
        assertTrue(ua.contains("SmartTV"))
    }

    @Test
    fun testDesktopInjectionScriptContainsOttRequirements() {
        val script = SecurityPolicy.DESKTOP_INJECTION_SCRIPT
        // Touch point override for TV navigation
        assertTrue(script.contains("maxTouchPoints"))
        // Desktop platform override matching Windows Chrome
        assertTrue(script.contains("Win32"))
        // Client hints spoofing required by Hotstar/Netflix BFF services
        assertTrue(script.contains("userAgentData"))
        assertTrue(script.contains("getHighEntropyValues"))
        assertTrue(script.contains("Google Chrome"))
        assertTrue(script.contains("Chromium"))
        // Standard desktop fallback viewport
        assertTrue(script.contains("1280"))
        assertTrue(script.contains("viewport"))
        // Widevine EME robustness fallback and HDCP policy shim for Hotstar ERR PB_1442 prevention
        assertTrue(script.contains("requestMediaKeySystemAccess"))
        assertTrue(script.contains("com.widevine.alpha"))
        assertTrue(script.contains("getStatusForPolicy"))
        assertTrue(script.contains("usable"))
        // Anti-popup and clickjack shield: confirms safe suppression without navigating active tab
        assertTrue(script.contains("window.open"))
        assertTrue(script.contains("popads"))
        assertFalse(script.contains("window.location.href = url"))
        assertFalse(script.contains("window.location.href ="))
        // Confirmed removal of overbroad cosmetic selectors
        assertFalse(script.contains("div[class*=\"pop-\"]"))
        assertFalse(script.contains("div[id*=\"pop-\"]"))

        // Idempotency guard preventing duplicate timers and event listeners
        assertTrue(script.contains("__veyra_desktop_injected"))

        // Confirmed removal of invasive prototype hooks and anti-analysis evasion
        assertFalse(script.contains("Function.prototype.toString"))
        assertFalse(script.contains("JSON.parse ="))
        assertFalse(script.contains("Response.prototype.json"))
        assertFalse(script.contains("XMLHttpRequest.prototype"))
        assertFalse(script.contains("Storage.prototype.getItem"))
        assertFalse(script.contains("purgeFullscreenAdContainers"))
    }

    @Test
    fun testDesktopInjectionScriptContainsTvAudioGuardAndVolumeProtection() {
        val script = SecurityPolicy.DESKTOP_INJECTION_SCRIPT
        // ArrowDown / ArrowUp interception is still present, but now player-aware
        assertTrue(script.contains("ArrowDown"))
        assertTrue(script.contains("ArrowUp"))
        assertTrue(script.contains("stopImmediatePropagation"))
        // Player controls are now exempted from arrow-key interception
        assertTrue(script.contains("isInsidePlayer"))
        // The injected DOM volume stepper buttons have been removed to avoid UI pollution
        // and to let the player's own volume controls work without interference.
        assertFalse(script.contains("attachPlayerVolumeControls"))
        assertFalse(script.contains("__veyra_vol_controls"))
        // The HTMLMediaElement.prototype.volume lock has been removed so player
        // volume sliders (Hotstar, Netflix, Prime) can operate normally.
        assertFalse(script.contains("HTMLMediaElement.prototype"))
        // VeyraBridge volume methods are still exposed from the toolbar nav buttons
        // (VeyraWebViewController.kt), so VeyraBridge itself still exists.
        // The JS injection no longer calls volumeDown from injected DOM buttons.
        assertFalse(script.contains("VeyraBridge.volumeDown"))
    }
}

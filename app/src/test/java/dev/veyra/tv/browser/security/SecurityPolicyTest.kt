package dev.veyra.tv.browser.security

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SecurityPolicyTest {

    @Test
    fun testDesktopUserAgentProfile() {
        val ua = SecurityPolicy.DESKTOP_USER_AGENT
        assertTrue(ua.contains("X11; Linux x86_64"))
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
        // Desktop platform override matching Linux Chrome
        assertTrue(script.contains("Linux x86_64"))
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
        assertTrue(script.contains("__veyra_hs_json_prune_installed"))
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

    @Test
    fun testShieldDocumentStartScriptBudgetAndGuards() {
        val trimmed = SecurityPolicy.SHIELD_DOCUMENT_START_SCRIPT.trimIndent().trim()
        val byteLen = trimmed.toByteArray(Charsets.UTF_8).size
        assertTrue("SHIELD_DOCUMENT_START_SCRIPT must be < 3072 bytes (was $byteLen)", byteLen < 3072)
        assertFalse("Shield script must not use MutationObserver polling", trimmed.contains("MutationObserver"))
        assertTrue(trimmed.contains("w.open"))
        assertTrue(trimmed.contains("HTMLAnchorElement.prototype.click"))
        assertTrue(trimmed.contains("EventTarget.prototype.dispatchEvent"))
        assertTrue(trimmed.contains("canRunAds"))
        assertTrue(trimmed.contains("isAdBlockActive"))
        assertTrue(trimmed.contains("fuckAdBlock"))
        assertTrue(trimmed.contains("blockAdBlock"))
        // Zero-overhead bait dimension check: returns native value > 0 immediately
        assertTrue(trimmed.contains("offsetHeight"))
        assertTrue(trimmed.contains("if(v>0)return v"))
    }
}

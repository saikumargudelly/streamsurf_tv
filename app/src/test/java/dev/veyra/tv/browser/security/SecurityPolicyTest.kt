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
        val trimmed = SecurityPolicy.buildShieldDocumentStartScript(
            dev.veyra.tv.browser.storage.BrowserPreferences.ShieldLevel.STANDARD
        )
        val aggressive = SecurityPolicy.buildShieldDocumentStartScript(
            dev.veyra.tv.browser.storage.BrowserPreferences.ShieldLevel.AGGRESSIVE
        )
        val stdBytes = trimmed.toByteArray(Charsets.UTF_8).size
        val aggBytes = aggressive.toByteArray(Charsets.UTF_8).size
        assertTrue("SHIELD_DOCUMENT_START_SCRIPT (STANDARD) must be < 4096 bytes (was $stdBytes)", stdBytes < 4096)
        assertTrue("SHIELD_DOCUMENT_START_SCRIPT (AGGRESSIVE) must be < 4096 bytes (was $aggBytes)", aggBytes < 4096)
        assertFalse("Shield script must not use MutationObserver polling", trimmed.contains("MutationObserver"))
        assertFalse("Aggressive shield script must not use MutationObserver polling", aggressive.contains("MutationObserver"))
        assertTrue(trimmed.contains("w.open"))
        assertTrue(trimmed.contains("HTMLAnchorElement.prototype.click"))
        assertTrue(trimmed.contains("EventTarget.prototype.dispatchEvent"))
        assertTrue(trimmed.contains("canRunAds"))
        assertTrue(trimmed.contains("isAdBlockActive"))
        assertTrue(trimmed.contains("fuckAdBlock"))
        assertTrue(trimmed.contains("blockAdBlock"))
        // Zero-overhead bait dimension check: returns native value > 0 immediately
        assertTrue(trimmed.contains("offsetHeight"))
        assertTrue(trimmed.contains("v>0?v"))
        // Shield v3 micro-scriptlets
        assertTrue(trimmed.contains("ReferenceError"))
        assertTrue(trimmed.contains("setInterval"))
        assertTrue(trimmed.contains("setTimeout"))
        assertTrue(trimmed.contains("w.fetch"))
        assertTrue(trimmed.contains("XMLHttpRequest"))
        assertTrue(trimmed.contains("ag=0"))
        assertTrue(aggressive.contains("ag=1"))
        // Blind-spot guards: sendBeacon + WebSocket with preserved static constants
        assertTrue(trimmed.contains("sendBeacon"))
        assertTrue(trimmed.contains("WebSocket"))
        assertTrue(trimmed.contains("readyState:3"))
        assertTrue(trimmed.contains("WS.CONNECTING=0"))
        assertTrue(trimmed.contains("WS.OPEN=1"))
        assertTrue(trimmed.contains("WS.CLOSING=2"))
        assertTrue(trimmed.contains("WS.CLOSED=3"))
        // Scroll-unlock safeguard + OTT exemption
        assertTrue(trimmed.contains("overflow"))
        assertTrue(trimmed.contains("hotstar"))
        assertTrue(trimmed.contains("youtube"))
    }

    @Test
    fun testYouTubeAdShieldStripsSurveysAndPreservesPlaybackMetadata() {
        val script = SecurityPolicy.YOUTUBE_AD_SHIELD_SCRIPT
        val requiredKeys = listOf(
            "adPlacements",
            "playerAds",
            "adSlots",
            "adBreakParams",
            "surveyTriggerRenderer",
            "inVideoAdSurveyRenderer",
            "surveyRenderer",
            "multiChoiceQuestionRenderer"
        )
        for (key in requiredKeys) {
            assertTrue("YOUTUBE_AD_SHIELD_SCRIPT must strip $key", script.contains(key))
        }
        // Must widen survey regex matching case-insensitively and strip *survey*renderer keys
        assertTrue(script.contains("/survey.*renderer/i"))
        assertTrue(script.contains("/adPlacements|playerAds|adSlots|adBreakParams|adBreakHeartbeatParams|adThrottles|playerLegacyDesktopWatchAdsRenderer|adConfig|survey/i"))
        // Must skip walking core video playback metadata
        assertTrue(script.contains("streamingData"))
        assertTrue(script.contains("videoDetails"))
        assertTrue(script.contains("cleanPlayerDataWithFlag(data)"))
        assertTrue(script.contains("stripNestedSurveys"))
        // Must hook all InnerTube ad/player endpoints and initial globals
        assertTrue(script.contains("/youtubei/v1/player"))
        assertTrue(script.contains("/youtubei/v1/next"))
        assertTrue(script.contains("/youtubei/v1/ad_break"))
        assertTrue(script.contains("xhr.responseType === 'json'"))
        assertTrue(script.contains("ytInitialPlayerResponse"))
        assertTrue(script.contains("ytInitialData"))
        // YouTube TV survey skip fallback must stay scoped to /tv and preserve focus
        assertTrue(script.contains("location.pathname.indexOf('/tv') === 0"))
        assertTrue(script.contains("ytlr-survey-renderer"))
        assertTrue(script.contains("ytlr-ad-survey-renderer"))
        assertTrue(script.contains("ytlr-in-video-ad-survey-renderer"))
        assertTrue(script.contains("ytlr-skip-ad-button"))
        assertTrue(script.contains("[aria-label*=\"Skip\" i]"))
        assertTrue(script.contains("/^skip/i"))
        assertTrue(script.contains("prevFocus.focus"))
        // Zero-blip mute + 16x fallback (4x catch) + saved audio restore + SponsorBlock guard
        assertTrue(script.contains("__veyraSavedAudio"))
        assertTrue(script.contains("video.playbackRate = 16"))
        assertTrue(script.contains("video.playbackRate = 4"))
        assertTrue(script.contains("__veyra_sb_skip_until"))
        assertTrue(script.contains("savedAudio.playbackRate"))
        assertTrue(script.contains("savedAudio.volume"))
        assertTrue(script.contains("savedAudio.muted"))
        val sbScript = dev.veyra.tv.browser.filter.SponsorBlockClient.buildYouTubeTvBridgeScript()
        assertTrue(sbScript.contains("__veyra_sb_skip_until"))
    }

    @Test
    fun testPrimeVideoAdShieldOriginsAndGuards() {
        val origins = SecurityPolicy.PRIME_VIDEO_ALLOWED_ORIGINS
        assertTrue(origins.contains("https://*.primevideo.com"))
        assertTrue(origins.contains("https://primevideo.com"))
        assertTrue(origins.contains("https://*.amazon.in"))
        assertTrue(origins.contains("https://*.amazon.com"))
        assertFalse("Prime Video shield must not be registered globally", origins.contains("*"))

        val script = SecurityPolicy.PRIME_VIDEO_AD_SHIELD_SCRIPT
        assertTrue(script.contains("window.__ssPvShield"))
        assertTrue(script.contains("""/\/(?:cdp\/)?getVideoAds(?:[?#]|$)/i"""))
        assertTrue(script.contains("pruneGetVideoAdsJson"))
        assertTrue(script.contains("Array.isArray(data.playlist)"))
        assertTrue(script.contains("data.playlist = []"))
        assertTrue(script.contains("headers.delete('content-length')"))
        assertTrue(script.contains("headers.delete('content-encoding')"))
        assertTrue(script.contains("Object.assign({}, val, { playlist: [] })"))
        assertTrue(script.contains("this.__ssPvAdReq = false"))
        assertFalse("Must not use playbackRate loop", script.contains("playbackRate"))
        assertFalse("Must not use MutationObserver", script.contains("MutationObserver"))
    }

    @Test
    fun testResolveServiceWorkerDocumentUrlPriority() {
        assertEquals(
            "https://referer.example/page",
            SecurityPolicy.resolveServiceWorkerDocumentUrl(
                headers = mapOf("Referer" to "https://referer.example/page", "Origin" to "https://origin.example"),
                fallbackDocUrl = "https://fallback.example"
            )
        )
        assertEquals(
            "https://origin.example",
            SecurityPolicy.resolveServiceWorkerDocumentUrl(
                headers = mapOf("Origin" to "https://origin.example"),
                fallbackDocUrl = "https://fallback.example"
            )
        )
        assertEquals(
            "https://fallback.example/watch",
            SecurityPolicy.resolveServiceWorkerDocumentUrl(
                headers = emptyMap(),
                fallbackDocUrl = "https://fallback.example/watch"
            )
        )
    }

    @Test
    fun testOttScriptletEngineTemplateAndOriginFiltering() {
        val rules = listOf(
            dev.veyra.tv.browser.filter.ScriptletRuleParser.ScriptletRule(
                host = "primevideo.com",
                mode = dev.veyra.tv.browser.filter.ScriptletRuleParser.Mode.JSON_PRUNE,
                paths = listOf("cuepointPlaylist"),
                obligatoryProps = listOf("cuepointPlaylist")
            ),
            dev.veyra.tv.browser.filter.ScriptletRuleParser.ScriptletRule(
                host = "hotstar.com",
                mode = dev.veyra.tv.browser.filter.ScriptletRuleParser.Mode.FETCH_RESPONSE,
                paths = listOf("intervention_data"),
                urlMatch = "/playback/",
                urlIsRegex = false
            )
        )
        val filtered = dev.veyra.tv.browser.filter.OttScriptletEngine.filterDisabledRules(rules, setOf("hotstar.com"))
        org.junit.Assert.assertEquals(1, filtered.size)
        org.junit.Assert.assertEquals("primevideo.com", filtered[0].host)

        val origins = dev.veyra.tv.browser.filter.OttScriptletEngine.buildAllowedOrigins(filtered)
        assertTrue(origins.contains("https://primevideo.com"))
        assertTrue(origins.contains("https://*.primevideo.com"))
        assertFalse(origins.contains("https://hotstar.com"))

        val script = dev.veyra.tv.browser.filter.OttScriptletEngine.buildRunnerScript(filtered)
        assertTrue(script.contains("window.__ssDynScriptlets"))
        assertTrue(script.contains("origParse.call(this,text,reviver)"))
        assertTrue(script.contains("text.indexOf(rk[j])!==-1"))
        assertTrue(script.contains("if(R.p&&R.p.length)"))
        assertTrue(script.contains("new RegExp(rule.u,'i')"))
        assertFalse("Must not use MutationObserver", script.contains("MutationObserver"))
        assertFalse("Must not use setInterval", script.contains("setInterval"))
        assertFalse("Must not use playbackRate", script.contains("playbackRate"))
    }

    private fun assertEquals(expected: String?, actual: String?) {
        org.junit.Assert.assertEquals(expected, actual)
    }
}

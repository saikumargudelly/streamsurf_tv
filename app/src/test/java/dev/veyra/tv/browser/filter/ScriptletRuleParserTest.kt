package dev.veyra.tv.browser.filter

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ScriptletRuleParserTest {

    @Test
    fun parsesAdGuardPrimeVideoAndHotstarRules() {
        val primeLine = "primevideo.com#%#//scriptlet('json-prune', 'cuepointPlaylist vodPlaybackUrls.result.playbackUrls.cuepoints')"
        val hotstarLine = "hotstar.com#%#//scriptlet('json-prune', 'success.page.spaces.player.widget_wrappers.*.widget.data.intervention_data.interventions.*.meta.preroll success.page.spaces.player.widget_wrappers.*.widget.data.intervention_data.sources.*.meta.midroll')"

        val primeRules = ScriptletRuleParser.parseLine(primeLine)
        assertEquals(1, primeRules.size)
        assertEquals("primevideo.com", primeRules[0].host)
        assertEquals(ScriptletRuleParser.Mode.JSON_PRUNE, primeRules[0].mode)
        assertEquals(listOf("cuepointPlaylist", "vodPlaybackUrls.result.playbackUrls.cuepoints"), primeRules[0].paths)

        val hotstarRules = ScriptletRuleParser.parseLine(hotstarLine)
        assertEquals(1, hotstarRules.size)
        assertEquals("hotstar.com", hotstarRules[0].host)
        assertEquals(2, hotstarRules[0].paths.size)
    }

    @Test
    fun treatsAdGuardJsonPruneArg3AsObligatoryPropsNotUrlRegex() {
        val line = "play.rtl.hr,rtlmost.hu#%#//scriptlet('json-prune', 'applaunch.data.player.features.ad.enabled', 'appName')"
        val rules = ScriptletRuleParser.parseLine(line)
        assertEquals(2, rules.size)
        assertEquals(listOf("appName"), rules[0].obligatoryProps)
        assertEquals(null, rules[0].urlMatch)
        assertFalse(rules[0].urlIsRegex)
    }

    @Test
    fun parsesUboFetchAndXhrWithPropsToMatchAndRegex() {
        val fetchLine = "example.tv##+js(json-prune-fetch-response, ads.[-].id data.{-}.adBreak, playerConfig, propsToMatch, /\\/player(\\?|\$)/)"
        val xhrLine = "stream.example.com##+js(json-prune-xhr-response, [].adSlots, , propsToMatch, url:/getAds)"

        val fetchRules = ScriptletRuleParser.parseLine(fetchLine)
        assertEquals(1, fetchRules.size)
        assertEquals(ScriptletRuleParser.Mode.FETCH_RESPONSE, fetchRules[0].mode)
        assertEquals(listOf("ads.[-].id", "data.{-}.adBreak"), fetchRules[0].paths)
        assertEquals(listOf("playerConfig"), fetchRules[0].obligatoryProps)
        assertTrue(fetchRules[0].urlIsRegex)
        assertEquals("\\/player(\\?|\$)", fetchRules[0].urlMatch)

        val xhrRules = ScriptletRuleParser.parseLine(xhrLine)
        assertEquals(1, xhrRules.size)
        assertEquals(ScriptletRuleParser.Mode.XHR_RESPONSE, xhrRules[0].mode)
        assertEquals(listOf("[].adSlots"), xhrRules[0].paths)
        assertFalse(xhrRules[0].urlIsRegex)
        assertEquals("/getAds", xhrRules[0].urlMatch)
    }

    @Test
    fun skipsProtectedYoutubeAndUnsupportedScriptlets() {
        val ytRule = "www.youtube.com##+js(json-prune-fetch-response, adPlacements, , propsToMatch, /player/)"
        val trustedRule = "example.com#%#//scriptlet('trusted-replace-fetch-response', 'a', 'b')"
        val setConstRule = "example.com#%#//scriptlet('set-constant', 'adBlock', 'false')"
        val jsonEditRule = "example.com##+js(json-edit, adSlots)"

        assertTrue(ScriptletRuleParser.parseLine(ytRule).isEmpty())
        assertTrue(ScriptletRuleParser.parseLine(trustedRule).isEmpty())
        assertTrue(ScriptletRuleParser.parseLine(setConstRule).isEmpty())
        assertTrue(ScriptletRuleParser.parseLine(jsonEditRule).isEmpty())
    }

    @Test
    fun rejectsWildcardTldBadPathsAndJavaOnlyRegex() {
        val wildcardTld = "amazon.*,primevideo.com#%#//scriptlet('json-prune', 'cuepointPlaylist')"
        val badPath = "example.com#%#//scriptlet('json-prune', 'a.[?(@.ad==1)].id')"
        val javaRegex = "example.com##+js(json-prune-fetch-response, ads, , propsToMatch, /(?i)getads/)"
        val overlongRegex = "example.com##+js(json-prune-fetch-response, ads, , propsToMatch, /${"a".repeat(125)}/)"

        val wildcardRules = ScriptletRuleParser.parseLine(wildcardTld)
        assertEquals(1, wildcardRules.size)
        assertEquals("primevideo.com", wildcardRules[0].host)

        assertTrue(ScriptletRuleParser.parseLine(badPath).isEmpty())
        assertTrue(ScriptletRuleParser.parseLine(javaRegex).isEmpty())
        assertTrue(ScriptletRuleParser.parseLine(overlongRegex).isEmpty())
    }

    @Test
    fun enforcesPerHostTotalAndByteCapsAndRoundTrips() {
        val rules = ArrayList<ScriptletRuleParser.ScriptletRule>()
        for (i in 0 until 20) {
            rules.add(
                ScriptletRuleParser.ScriptletRule(
                    host = "ott.example.com",
                    mode = ScriptletRuleParser.Mode.JSON_PRUNE,
                    paths = listOf("ad_$i")
                )
            )
        }
        val json = ScriptletRuleParser.capAndSerialize(rules)
        assertTrue(json.toByteArray(Charsets.UTF_8).size <= ScriptletRuleParser.MAX_SERIALIZED_BYTES)
        val decoded = ScriptletRuleParser.decodeRulesJson(json)
        assertNotNull(decoded)
        assertEquals(ScriptletRuleParser.MAX_RULES_PER_HOST, decoded!!.size)
    }
}

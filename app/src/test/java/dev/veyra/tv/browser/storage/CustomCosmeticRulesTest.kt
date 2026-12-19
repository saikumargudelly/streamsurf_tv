package dev.veyra.tv.browser.storage

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CustomCosmeticRulesTest {

    @Test
    fun testSanitizeCssSelectorRejectsUnsafeAndRootSelectors() {
        assertEquals(".banner-ad", BrowserPreferences.sanitizeCssSelector("  .banner-ad  "))
        assertEquals("#sticky_footer > div:nth-of-type(2)", BrowserPreferences.sanitizeCssSelector("#sticky_footer > div:nth-of-type(2)"))

        // Reject root/video targets and CSS injection attempts
        assertNull(BrowserPreferences.sanitizeCssSelector(""))
        assertNull(BrowserPreferences.sanitizeCssSelector("   "))
        assertNull(BrowserPreferences.sanitizeCssSelector("html"))
        assertNull(BrowserPreferences.sanitizeCssSelector("BODY"))
        assertNull(BrowserPreferences.sanitizeCssSelector("*"))
        assertNull(BrowserPreferences.sanitizeCssSelector("video"))
        assertNull(BrowserPreferences.sanitizeCssSelector(":root"))
        assertNull(BrowserPreferences.sanitizeCssSelector(".a { display: block }"))
        assertNull(BrowserPreferences.sanitizeCssSelector(".a; color: red"))
        assertNull(BrowserPreferences.sanitizeCssSelector(".a</style><script>alert(1)</script>"))
        assertNull(BrowserPreferences.sanitizeCssSelector(".a\n.b"))
        assertNull(BrowserPreferences.sanitizeCssSelector("a".repeat(BrowserPreferences.MAX_SELECTOR_LENGTH + 1)))
    }

    @Test
    fun testCustomRulePersistenceRoundTripAndSiteScoping() {
        var map: Map<String, List<String>> = emptyMap()
        val r1 = BrowserPreferences.addCustomRuleToMap(map, "https://sub.example.co.uk/watch", ".promo-bar")
        assertTrue(r1.second)
        map = r1.first

        // Duplicate ignored
        val rDup = BrowserPreferences.addCustomRuleToMap(map, "https://www.example.co.uk/other", ".promo-bar")
        assertFalse(rDup.second)

        val r2 = BrowserPreferences.addCustomRuleToMap(map, "https://news.other.com/home", "#newsletter-popup")
        assertTrue(r2.second)
        map = r2.first

        val encoded = BrowserPreferences.encodeCustomCosmeticRulesJson(map)
        val decoded = BrowserPreferences.decodeCustomCosmeticRulesJson(encoded)
        assertEquals(listOf(".promo-bar"), decoded["example.co.uk"])
        assertEquals(listOf("#newsletter-popup"), decoded["other.com"])
        assertNull(decoded["unrelated.org"])
    }

    @Test
    fun testPerSiteCapEvictsOldestRule() {
        var map: Map<String, List<String>> = emptyMap()
        for (i in 1..(BrowserPreferences.MAX_CUSTOM_RULES_PER_SITE + 5)) {
            val res = BrowserPreferences.addCustomRuleToMap(map, "https://site.test", ".item-$i")
            assertTrue(res.second)
            map = res.first
        }
        val rules = map["site.test"]
        assertNotNull(rules)
        assertEquals(BrowserPreferences.MAX_CUSTOM_RULES_PER_SITE, rules!!.size)
        assertFalse(rules.contains(".item-1"))
        assertTrue(rules.contains(".item-${BrowserPreferences.MAX_CUSTOM_RULES_PER_SITE + 5}"))
    }

    @Test
    fun testShieldBackupJsonRoundTripAndSanitization() {
        val original = BrowserPreferences.ShieldBackup(
            schemaVersion = BrowserPreferences.SHIELD_BACKUP_SCHEMA_VERSION,
            allowlistedHosts = setOf("cdn.example.com", "player.stream.test"),
            disabledShieldSites = setOf("example.co.uk"),
            customCosmeticRules = mapOf("example.com" to listOf(".ad-overlay", "#popup-wrap"))
        )
        val json = BrowserPreferences.encodeShieldBackupJson(original)
        val decoded = BrowserPreferences.decodeShieldBackupJson(json)
        assertNotNull(decoded)
        assertEquals(original.allowlistedHosts, decoded!!.allowlistedHosts)
        assertEquals(original.disabledShieldSites, decoded.disabledShieldSites)
        assertEquals(original.customCosmeticRules, decoded.customCosmeticRules)

        // Malformed / wrong schema version rejected
        assertNull(BrowserPreferences.decodeShieldBackupJson("not-json"))
        assertNull(BrowserPreferences.decodeShieldBackupJson("""{"version":99}"""))

        // Invalid hosts and unsafe CSS selectors stripped on import
        val dirty = """
            {
              "version": 1,
              "allowlistedHosts": ["valid.example.com", "bad host/path", "localhost"],
              "disabledShieldSites": ["sub.news.org", "invalid"],
              "customCosmeticRules": {
                "example.com": [".safe-banner", "video", ".evil{display:block}"]
              }
            }
        """.trimIndent()
        val sanitized = BrowserPreferences.decodeShieldBackupJson(dirty)
        assertNotNull(sanitized)
        assertEquals(setOf("valid.example.com"), sanitized!!.allowlistedHosts)
        assertEquals(setOf("news.org"), sanitized.disabledShieldSites)
        assertEquals(listOf(".safe-banner"), sanitized.customCosmeticRules["example.com"])
    }
}

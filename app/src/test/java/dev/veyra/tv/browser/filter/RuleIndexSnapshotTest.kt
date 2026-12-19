package dev.veyra.tv.browser.filter

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.DataOutputStream
import java.io.FileOutputStream

class RuleIndexSnapshotTest {

    @get:Rule
    val tempDir = TemporaryFolder()

    private fun sampleIndex(): FilterListAdBlockingEngine.RuleIndex {
        return FilterListAdBlockingEngine.RuleIndex(
            blockedDomains = hashSetOf("ads.example.com", "tracker.net"),
            conditionalDomains = hashMapOf("cond.example.com" to 0b101),
            exceptionDomains = hashMapOf("allow.example.com" to 0b011),
            urlSubstrings = arrayOf("/pagead/", "/api/stats/ads"),
            cosmeticSelectors = arrayOf(".ad-banner", "#promo-box"),
            domainCosmeticSelectors = mapOf("youtube.com" to arrayOf(".ytp-ad-survey-player-overlay")),
            domainCosmeticExceptions = mapOf("news.example.com" to setOf(".ad-banner"))
        )
    }

    @Test
    fun testBinarySnapshotRoundTripParity() {
        val dir = tempDir.newFolder("filters")
        val cachedFile = tempDir.newFile("filters/easylist.txt").apply {
            writeText("||ads.example.com^\n")
        }
        val fp = RuleIndexSnapshot.buildFingerprint(
            essentialRules = FilterListAdBlockingEngine.ESSENTIAL_RULES,
            assetLength = 1234L,
            cachedRuleFiles = listOf(cachedFile),
            schemaVersion = RuleIndexSnapshot.SCHEMA_VERSION,
            appVersionCode = 11
        )
        val snapFile = RuleIndexSnapshot.snapshotFile(dir)
        val original = sampleIndex()

        assertTrue(RuleIndexSnapshot.save(snapFile, fp, original))
        val loaded = RuleIndexSnapshot.loadIfValid(snapFile, fp)
        assertNotNull(loaded)
        loaded!!
        assertEquals(original.blockedDomains, loaded.blockedDomains)
        assertEquals(original.conditionalDomains, loaded.conditionalDomains)
        assertEquals(original.exceptionDomains, loaded.exceptionDomains)
        assertArrayEquals(original.urlSubstrings, loaded.urlSubstrings)
        assertArrayEquals(original.cosmeticSelectors, loaded.cosmeticSelectors)
        assertArrayEquals(original.domainCosmeticSelectors["youtube.com"], loaded.domainCosmeticSelectors["youtube.com"])
        assertEquals(original.domainCosmeticExceptions, loaded.domainCosmeticExceptions)
    }

    @Test
    fun testInvalidatesOnVersionAndFingerprintMismatch() {
        val dir = tempDir.newFolder("filters2")
        val cachedFile = tempDir.newFile("filters2/easylist.txt").apply {
            writeText("||a.test^\n")
        }
        val fp = RuleIndexSnapshot.buildFingerprint(
            essentialRules = listOf("||a.test^"),
            assetLength = 100L,
            cachedRuleFiles = listOf(cachedFile),
            schemaVersion = 1,
            appVersionCode = 11
        )
        val snapFile = RuleIndexSnapshot.snapshotFile(dir)
        assertTrue(RuleIndexSnapshot.save(snapFile, fp, sampleIndex()))

        // Schema version mismatch
        assertNull(RuleIndexSnapshot.loadIfValid(snapFile, fp.copy(schemaVersion = 2)))
        // App BuildConfig.VERSION_CODE mismatch
        assertNull(RuleIndexSnapshot.loadIfValid(snapFile, fp.copy(appVersionCode = 12)))
        // Asset length mismatch
        assertNull(RuleIndexSnapshot.loadIfValid(snapFile, fp.copy(assetLength = 999L)))
        // Essential rules hash mismatch
        assertNull(RuleIndexSnapshot.loadIfValid(snapFile, fp.copy(essentialRuleHash = fp.essentialRuleHash + 1L)))
        // Cached file changed
        cachedFile.writeText("||a.test^\n||b.test^\n")
        val updatedFp = RuleIndexSnapshot.buildFingerprint(
            essentialRules = listOf("||a.test^"),
            assetLength = 100L,
            cachedRuleFiles = listOf(cachedFile),
            schemaVersion = 1,
            appVersionCode = 11
        )
        assertNull(RuleIndexSnapshot.loadIfValid(snapFile, updatedFp))
    }

    @Test
    fun testCorruptAndOversizedCountsFailClosedWithoutOom() {
        val dir = tempDir.newFolder("filters3")
        val snapFile = RuleIndexSnapshot.snapshotFile(dir)
        val fp = RuleIndexSnapshot.buildFingerprint(
            essentialRules = emptyList(),
            assetLength = 0L,
            cachedRuleFiles = emptyList(),
            schemaVersion = 1,
            appVersionCode = 11
        )

        // Corrupt bytes / truncated file
        snapFile.writeBytes(byteArrayOf(0x01, 0x02, 0x03))
        assertNull(RuleIndexSnapshot.loadIfValid(snapFile, fp))

        // Valid header but absurdly huge collection length (would OOM without bounds check)
        DataOutputStream(FileOutputStream(snapFile)).use { out ->
            out.writeBytes("VRIDX")
            out.writeInt(fp.schemaVersion)
            out.writeInt(fp.appVersionCode)
            out.writeLong(fp.essentialRuleHash)
            out.writeLong(fp.assetLength)
            out.writeInt(0) // cachedFiles count
            out.writeInt(Int.MAX_VALUE) // blockedDomains count (malicious/corrupt!)
        }
        assertNull(RuleIndexSnapshot.loadIfValid(snapFile, fp))
    }
}

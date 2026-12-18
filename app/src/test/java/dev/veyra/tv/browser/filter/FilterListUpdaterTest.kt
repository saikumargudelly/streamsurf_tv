package dev.veyra.tv.browser.filter

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.File
import java.net.HttpURLConnection

class FilterListUpdaterTest {

    @get:Rule
    val tempDir = TemporaryFolder()

    private class InMemoryMetaStore : FilterListUpdater.MetaStore {
        private val map = HashMap<String, FilterListUpdater.FilterMeta>()
        override fun load(id: String): FilterListUpdater.FilterMeta = map[id] ?: FilterListUpdater.FilterMeta()
        override fun save(id: String, meta: FilterListUpdater.FilterMeta) {
            map[id] = meta
        }
    }

    @Test
    fun testStreamStripFiltersCommentsUnsupportedAndEnforcesCaps() {
        val raw = """
            [Adblock Plus 2.0]
            ! Comment line
            ||ad.example.com^
            ||tracker.example.com^${'$'}third-party
            ||popup.example.com^${'$'}popup
            example.com##+js(abort-on-property-read, foo)
            ##.global-ad-1
            ##.global-ad-2
            ##.global-ad-3
            site.com##.site-ad-1
            site.com##.site-ad-2
            @@||safe.example.com^${'$'}document
            @@||allowed.example.com^
            ||bad1.example^
            ||bad2.example^
            ||bad3.example^
        """.trimIndent()

        val outFile = File(tempDir.root, "easylist.txt")
        val source = FilterListUpdater.FilterListSource(
            id = "easylist",
            url = "https://example.com/list.txt",
            maxNetworkRules = 4,
            maxGlobalCosmetic = 2,
            maxDomainCosmeticPerHost = 1
        )

        val kept = FilterListUpdater.streamStripToFile(
            ByteArrayInputStream(raw.toByteArray(Charsets.UTF_8)),
            outFile,
            source
        )
        assertTrue(kept > 0)
        val lines = outFile.readLines()
        assertTrue(lines.contains("||ad.example.com^"))
        assertTrue(lines.contains("||tracker.example.com^\$third-party"))
        assertFalse(lines.any { it.contains("\$popup") })
        assertFalse(lines.any { it.contains("##+js") })
        assertFalse(lines.any { it.contains("\$document") })
        assertTrue(lines.contains("##.global-ad-1"))
        assertTrue(lines.contains("##.global-ad-2"))
        assertFalse(lines.contains("##.global-ad-3"))
        assertTrue(lines.contains("site.com##.site-ad-1"))
        assertFalse(lines.contains("site.com##.site-ad-2"))
        // Capped at 4 network rules + 2 global cosmetic + 1 domain cosmetic = 7
        assertEquals(7, lines.size)
    }

    @Test
    fun testStreamStripRejectsHtmlErrorPage() {
        val html = "<!DOCTYPE html><html><body>502 Bad Gateway</body></html>"
        val outFile = File(tempDir.root, "bad.txt")
        val source = FilterListUpdater.FilterListSource("bad", "https://example.com/bad.txt")
        val kept = FilterListUpdater.streamStripToFile(
            ByteArrayInputStream(html.toByteArray(Charsets.UTF_8)),
            outFile,
            source
        )
        assertEquals(0, kept)
    }

    @Test
    fun testEtagCachingAnd304SkipAnd7DayThrottle() {
        val cacheDir = tempDir.newFolder("filters")
        val metaStore = InMemoryMetaStore()
        val source = FilterListUpdater.FilterListSource("test", "https://example.com/test.txt")
        val seenEtags = mutableListOf<String?>()
        val seenLastMods = mutableListOf<String?>()
        var callCount = 0

        val day0 = 1_700_000_000_000L
        // 1. Initial download -> 200 OK with ETag and Last-Modified
        val updated1 = FilterListUpdater.refreshIfDueInternal(
            cacheDir = cacheDir,
            sources = listOf(source),
            metaStore = metaStore,
            fetcher = { _, etag, lastMod ->
                callCount++
                seenEtags.add(etag)
                seenLastMods.add(lastMod)
                FilterListUpdater.FetchResponse(
                    statusCode = HttpURLConnection.HTTP_OK,
                    etag = "\"v1\"",
                    lastModified = "Mon, 01 Jan 2026 00:00:00 GMT",
                    bodyStream = ByteArrayInputStream("||ads.example.net^\n".toByteArray(Charsets.UTF_8))
                )
            },
            nowMs = day0
        )
        assertEquals(1, updated1)
        assertEquals(1, callCount)
        assertEquals("\"v1\"", metaStore.load("test").etag)
        assertTrue(File(cacheDir, "test.txt").exists())

        // 2. Next day (< 7 days) -> skipped completely without hitting network
        val updated2 = FilterListUpdater.refreshIfDueInternal(
            cacheDir = cacheDir,
            sources = listOf(source),
            metaStore = metaStore,
            fetcher = { _, _, _ ->
                callCount++
                error("Should not fetch before 7 days")
            },
            nowMs = day0 + (2L * 24L * 60L * 60L * 1000L)
        )
        assertEquals(0, updated2)
        assertEquals(1, callCount)

        // 3. After 7 days -> sends ETag & Last-Modified, receives 304 Not Modified
        val day8 = day0 + FilterListUpdater.REFRESH_INTERVAL_MS + 1000L
        val updated3 = FilterListUpdater.refreshIfDueInternal(
            cacheDir = cacheDir,
            sources = listOf(source),
            metaStore = metaStore,
            fetcher = { _, etag, lastMod ->
                callCount++
                seenEtags.add(etag)
                seenLastMods.add(lastMod)
                FilterListUpdater.FetchResponse(statusCode = HttpURLConnection.HTTP_NOT_MODIFIED)
            },
            nowMs = day8
        )
        assertEquals(0, updated3)
        assertEquals(2, callCount)
        assertEquals("\"v1\"", seenEtags.last())
        assertEquals("Mon, 01 Jan 2026 00:00:00 GMT", seenLastMods.last())
        assertEquals(day8, metaStore.load("test").lastCheckedMs)
        assertTrue(File(cacheDir, "test.txt").readText().contains("||ads.example.net^"))
    }

    @Test
    fun testOfflineFailurePreservesExistingCache() {
        val cacheDir = tempDir.newFolder("filters_offline")
        val existing = File(cacheDir, "test.txt")
        existing.writeText("||cached.example.com^\n")
        val metaStore = InMemoryMetaStore()
        val source = FilterListUpdater.FilterListSource("test", "https://example.com/test.txt")

        val updated = FilterListUpdater.refreshIfDueInternal(
            cacheDir = cacheDir,
            sources = listOf(source),
            metaStore = metaStore,
            fetcher = { _, _, _ -> throw java.io.IOException("No internet") },
            nowMs = 1_700_000_000_000L
        )
        assertEquals(0, updated)
        assertTrue(existing.exists())
        assertTrue(existing.readText().contains("||cached.example.com^"))
    }
}

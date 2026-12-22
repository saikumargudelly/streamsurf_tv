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
        assertTrue(FilterListUpdater.hasPendingRetry)
        assertEquals(0L, metaStore.load("test").lastCheckedMs)
    }

    @Test
    fun testMirrorFallbackAndPerUrlEtagScoping() {
        val cacheDir = tempDir.newFolder("filters_mirror")
        val metaStore = InMemoryMetaStore()
        val source = FilterListUpdater.FilterListSource(
            id = "easylist",
            url = "https://primary.example/list.txt",
            fallbackUrls = listOf(
                "https://mirror1.example/list.txt",
                "https://mirror2.example/list.txt",
                "https://mirror3.example/list.txt"
            )
        )
        // Seed stored ETag issued specifically by primary.example
        metaStore.save(
            "easylist",
            FilterListUpdater.FilterMeta(
                etag = "\"primary-v1\"",
                etagUrl = "https://primary.example/list.txt",
                lastModified = "Mon, 01 Jan 2026 00:00:00 GMT",
                lastCheckedMs = 0L
            )
        )

        val requests = mutableListOf<Triple<String, String?, String?>>()
        val now = 1_700_000_000_000L
        val updated = FilterListUpdater.refreshIfDueInternal(
            cacheDir = cacheDir,
            sources = listOf(source),
            metaStore = metaStore,
            fetcher = { url, etag, lastMod ->
                requests.add(Triple(url, etag, lastMod))
                when (url) {
                    "https://primary.example/list.txt" -> throw java.net.UnknownHostException("Unable to resolve host")
                    "https://mirror1.example/list.txt" -> FilterListUpdater.FetchResponse(statusCode = 502)
                    "https://mirror2.example/list.txt" -> FilterListUpdater.FetchResponse(
                        statusCode = HttpURLConnection.HTTP_OK,
                        bodyStream = ByteArrayInputStream("<!DOCTYPE html><html>error</html>".toByteArray(Charsets.UTF_8))
                    )
                    "https://mirror3.example/list.txt" -> FilterListUpdater.FetchResponse(
                        statusCode = HttpURLConnection.HTTP_OK,
                        etag = "\"mirror3-v2\"",
                        bodyStream = ByteArrayInputStream("||mirror-ad.example^\n".toByteArray(Charsets.UTF_8))
                    )
                    else -> error("Unexpected URL: $url")
                }
            },
            nowMs = now
        )

        assertEquals(1, updated)
        assertFalse(FilterListUpdater.hasPendingRetry)
        assertEquals(4, requests.size)
        // Primary received its own ETag + Last-Modified
        assertEquals("\"primary-v1\"", requests[0].second)
        assertEquals("Mon, 01 Jan 2026 00:00:00 GMT", requests[0].third)
        // Fallback mirrors MUST NOT receive primary's ETag / Last-Modified
        for (i in 1..3) {
            assertEquals(null, requests[i].second)
            assertEquals(null, requests[i].third)
        }
        val saved = metaStore.load("easylist")
        assertEquals("\"mirror3-v2\"", saved.etag)
        assertEquals("https://mirror3.example/list.txt", saved.etagUrl)
        assertEquals(now, saved.lastCheckedMs)
        assertTrue(File(cacheDir, "easylist.txt").readText().contains("||mirror-ad.example^"))
    }

    @Test
    fun test304ShortCircuitsWithoutHittingMirrors() {
        val cacheDir = tempDir.newFolder("filters_304")
        File(cacheDir, "test.txt").writeText("||ok.example^\n")
        val metaStore = InMemoryMetaStore()
        val source = FilterListUpdater.FilterListSource(
            id = "test",
            url = "https://primary.example/list.txt",
            fallbackUrls = listOf("https://mirror.example/list.txt")
        )
        metaStore.save(
            "test",
            FilterListUpdater.FilterMeta(
                etag = "\"v1\"",
                etagUrl = "https://primary.example/list.txt",
                lastCheckedMs = 0L
            )
        )
        val visited = mutableListOf<String>()
        val updated = FilterListUpdater.refreshIfDueInternal(
            cacheDir = cacheDir,
            sources = listOf(source),
            metaStore = metaStore,
            fetcher = { url, _, _ ->
                visited.add(url)
                FilterListUpdater.FetchResponse(statusCode = HttpURLConnection.HTTP_NOT_MODIFIED)
            },
            nowMs = 1_700_000_000_000L
        )
        assertEquals(0, updated)
        assertFalse(FilterListUpdater.hasPendingRetry)
        assertEquals(listOf("https://primary.example/list.txt"), visited)
    }

    @Test
    fun testAnnoyancesCosmeticOnlySourceDropsNetworkRulesAndProceduralSelectors() {
        val raw = """
            ! AdGuard Cookie Notices sample
            ||should-not-keep-network.example^
            ##.cookie-consent-modal
            ##div:has-text(Accept)
            ##div:xpath(//div)
            ##div:style(overflow: auto)
            ##div:matches-css(position: fixed)
            example.com##.app-download-bar
            ##.gdpr-banner
        """.trimIndent()
        val outFile = File(tempDir.root, "annoyances.txt")
        val source = FilterListUpdater.DEFAULT_SOURCES.first { it.id == "annoyances_cookies" }
        assertTrue(source.cosmeticOnly)
        assertEquals(0, source.maxNetworkRules)
        assertEquals(2 * 1024 * 1024, source.maxRawBytes)
        assertEquals(150, source.maxGlobalCosmetic)
        assertTrue(source.url.contains("18_optimized.txt"))
        assertTrue(source.fallbackUrls.any { it.contains("cookiemonster") })

        val kept = FilterListUpdater.streamStripToFile(
            ByteArrayInputStream(raw.toByteArray(Charsets.UTF_8)),
            outFile,
            source
        )
        assertEquals(3, kept)
        val lines = outFile.readLines()
        assertFalse(lines.any { it.startsWith("||") })
        assertFalse(lines.any { it.contains(":has-text(") || it.contains(":xpath(") || it.contains(":style(") || it.contains(":matches-css(") })
        assertTrue(lines.contains("##.cookie-consent-modal"))
        assertTrue(lines.contains("##.gdpr-banner"))
        assertTrue(lines.contains("example.com##.app-download-bar"))
    }

    @Test
    fun testLastSuccessfulUrlTriedFirstOnNextRefresh() {
        val cacheDir = tempDir.newFolder("filters_preferred")
        val metaStore = InMemoryMetaStore()
        val source = FilterListUpdater.FilterListSource(
            id = "annoyances",
            url = "https://dead-primary.example/list.txt",
            fallbackUrls = listOf(
                "https://fast-mirror.example/list.txt",
                "https://backup-mirror.example/list.txt"
            )
        )
        val day0 = 1_700_000_000_000L

        // 1. Primary fails DNS; fast-mirror succeeds and is persisted as lastSuccessfulUrl
        val firstRunUrls = mutableListOf<String>()
        val updated1 = FilterListUpdater.refreshIfDueInternal(
            cacheDir = cacheDir,
            sources = listOf(source),
            metaStore = metaStore,
            fetcher = { url, _, _ ->
                firstRunUrls.add(url)
                if (url == "https://dead-primary.example/list.txt") {
                    throw java.net.UnknownHostException("DNS fail")
                }
                FilterListUpdater.FetchResponse(
                    statusCode = HttpURLConnection.HTTP_OK,
                    etag = "\"fm-v1\"",
                    bodyStream = ByteArrayInputStream("##.cookie-bar\n".toByteArray(Charsets.UTF_8))
                )
            },
            nowMs = day0
        )
        assertEquals(1, updated1)
        assertEquals(
            listOf("https://dead-primary.example/list.txt", "https://fast-mirror.example/list.txt"),
            firstRunUrls
        )
        assertEquals("https://fast-mirror.example/list.txt", metaStore.load("annoyances").lastSuccessfulUrl)

        // 2. Next 7-day refresh tries fast-mirror FIRST (with its ETag) and never waits on dead primary
        val secondRunRequests = mutableListOf<Pair<String, String?>>()
        val updated2 = FilterListUpdater.refreshIfDueInternal(
            cacheDir = cacheDir,
            sources = listOf(source),
            metaStore = metaStore,
            fetcher = { url, etag, _ ->
                secondRunRequests.add(url to etag)
                FilterListUpdater.FetchResponse(statusCode = HttpURLConnection.HTTP_NOT_MODIFIED)
            },
            nowMs = day0 + FilterListUpdater.REFRESH_INTERVAL_MS + 1000L
        )
        assertEquals(0, updated2)
        assertEquals(
            listOf("https://fast-mirror.example/list.txt" to "\"fm-v1\""),
            secondRunRequests
        )

        // 3. Stale/removed preferredUrl is safely ignored and falls back to default order
        assertEquals(
            listOf(
                "https://dead-primary.example/list.txt",
                "https://fast-mirror.example/list.txt",
                "https://backup-mirror.example/list.txt"
            ),
            source.candidateUrls("https://removed-mirror.example/old.txt")
        )
    }

    @Test
    fun testScriptletOnlySourcesMergeWithoutCrossSourceClobberAndPreserveCacheOnEmpty() {
        val cacheDir = tempDir.newFolder("filters_scriptlets")
        val metaStore = InMemoryMetaStore()
        val agSource = FilterListUpdater.FilterListSource(
            id = "adguard_general_extensions",
            url = "https://ag.example/general_extensions.txt",
            maxRawBytes = 2_000_000,
            scriptletOnly = true
        )
        val uboSource = FilterListUpdater.FilterListSource(
            id = "ubo_quick_fixes",
            url = "https://ubo.example/quick-fixes.txt",
            maxRawBytes = 2_000_000,
            scriptletOnly = true
        )
        val sources = listOf(agSource, uboSource)
        val day0 = 1_700_000_000_000L

        val agBody = "primevideo.com#%#//scriptlet('json-prune', 'cuepointPlaylist')\nhotstar.com#%#//scriptlet('json-prune', 'intervention_data')\n"
        val uboBody = "example.tv##+js(json-prune-fetch-response, adSlots, , propsToMatch, /ads/)\n"

        val stats1 = FilterListUpdater.refreshIfDueInternalWithStats(
            cacheDir = cacheDir,
            sources = sources,
            metaStore = metaStore,
            fetcher = { url, _, _ ->
                val body = if (url.contains("ag.example")) agBody else uboBody
                FilterListUpdater.FetchResponse(
                    statusCode = HttpURLConnection.HTTP_OK,
                    etag = "\"v1\"",
                    bodyStream = ByteArrayInputStream(body.toByteArray(Charsets.UTF_8))
                )
            },
            nowMs = day0
        )
        assertEquals(0, stats1.networkUpdatedCount)
        assertEquals(2, stats1.scriptletUpdatedCount)
        assertTrue(stats1.scriptletsRebuilt)

        val mergedFile = File(cacheDir, FilterListUpdater.MERGED_SCRIPTLETS_FILE)
        assertTrue(mergedFile.exists())
        val merged1 = ScriptletRuleParser.decodeRulesJson(mergedFile.readText())!!
        assertEquals(3, merged1.size)

        // Day 8: AG returns 304 Not Modified, uBO returns 200 OK with updated rule -> AG rules must NOT be clobbered
        val uboBodyV2 = "example.tv##+js(json-prune-fetch-response, adSlotsV2, , propsToMatch, /ads/)\n"
        val stats2 = FilterListUpdater.refreshIfDueInternalWithStats(
            cacheDir = cacheDir,
            sources = sources,
            metaStore = metaStore,
            fetcher = { url, _, _ ->
                if (url.contains("ag.example")) {
                    FilterListUpdater.FetchResponse(statusCode = HttpURLConnection.HTTP_NOT_MODIFIED)
                } else {
                    FilterListUpdater.FetchResponse(
                        statusCode = HttpURLConnection.HTTP_OK,
                        etag = "\"v2\"",
                        bodyStream = ByteArrayInputStream(uboBodyV2.toByteArray(Charsets.UTF_8))
                    )
                }
            },
            nowMs = day0 + FilterListUpdater.REFRESH_INTERVAL_MS + 1000L
        )
        assertEquals(1, stats2.scriptletUpdatedCount)
        assertTrue(stats2.scriptletsRebuilt)
        val merged2 = ScriptletRuleParser.decodeRulesJson(mergedFile.readText())!!
        assertEquals(3, merged2.size)
        assertTrue(merged2.any { it.host == "primevideo.com" })
        assertTrue(merged2.any { it.host == "example.tv" && it.paths.contains("adSlotsV2") })

        // Day 16: uBO returns malformed HTML -> previous valid cache preserved
        val stats3 = FilterListUpdater.refreshIfDueInternalWithStats(
            cacheDir = cacheDir,
            sources = sources,
            metaStore = metaStore,
            fetcher = { url, _, _ ->
                if (url.contains("ag.example")) {
                    FilterListUpdater.FetchResponse(statusCode = HttpURLConnection.HTTP_NOT_MODIFIED)
                } else {
                    FilterListUpdater.FetchResponse(
                        statusCode = HttpURLConnection.HTTP_OK,
                        bodyStream = ByteArrayInputStream("<!DOCTYPE html><html>error</html>".toByteArray(Charsets.UTF_8))
                    )
                }
            },
            nowMs = day0 + 2 * FilterListUpdater.REFRESH_INTERVAL_MS + 2000L
        )
        assertEquals(0, stats3.scriptletUpdatedCount)
        val merged3 = ScriptletRuleParser.decodeRulesJson(mergedFile.readText())!!
        assertEquals(3, merged3.size)
    }
}

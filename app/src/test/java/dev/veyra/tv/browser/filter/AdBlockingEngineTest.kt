package dev.veyra.tv.browser.filter

import dev.veyra.tv.browser.filter.ResourceType
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class AdBlockingEngineTest {

    private lateinit var engine: AdBlockingEngine

    @Before
    fun setUp() {
        engine = FilterListAdBlockingEngine()
        engine.isEnabled = true
        engine.clearAllowlist()
        ContentBlocker.isEnabled = true
        ContentBlocker.clearAllowlist()
    }

    @After
    fun tearDown() {
        engine.isEnabled = true
        engine.clearAllowlist()
        ContentBlocker.isEnabled = true
        ContentBlocker.clearAllowlist()
    }

    @Test
    fun testEngineInterfaceAndDelegation() {
        assertTrue(engine is AdBlockingEngine)
        assertTrue(ContentBlocker is AdBlockingEngine)
        assertEquals(engine.isEnabled, ContentBlocker.isEnabled)

        ContentBlocker.isEnabled = false
        assertFalse(ContentBlocker.isEnabled)
        ContentBlocker.isEnabled = true
        assertTrue(ContentBlocker.isEnabled)
    }

    @Test
    fun testAllowlistPrecedenceOverRules() {
        val blockedHost = "doubleclick.net"
        assertTrue(engine.isBlocked(blockedHost))

        // Add to allowlist
        engine.allowlistHost(blockedHost)
        assertTrue(engine.isAllowlisted(blockedHost))
        assertFalse(engine.isBlocked(blockedHost))

        // Subresources on allowlisted host should not be intercepted
        val response = engine.shouldInterceptUrl("https://ad.doubleclick.net/ad.js", "https://example.com")
        assertNull(response)

        // Remove from allowlist restores blocking
        engine.removeAllowlistedHost(blockedHost)
        assertFalse(engine.isAllowlisted(blockedHost))
        assertTrue(engine.isBlocked(blockedHost))
    }

    @Test
    fun testSubresourceVersusMainFrameDecisions() {
        // Main-frame requests should never be intercepted by subresource filter
        val mainFrameResponse = ContentBlocker.shouldIntercept(
            view = null,
            request = null, // null request or isForMainFrame handled
            documentUrl = "https://example.com"
        )
        assertNull(mainFrameResponse)

        // Subresource ad request should be intercepted and return non-null WebResourceResponse
        val subresourceResponse = ContentBlocker.shouldInterceptUrl(
            url = "https://pagead2.googlesyndication.com/pagead/js/adsbygoogle.js",
            documentUrl = "https://example.com"
        )
        assertNotNull(subresourceResponse)
    }

    @Test
    fun testResourceTypeOptions() {
        assertEquals(0, ResourceType.UNKNOWN.filterOption)
        assertEquals(1, ResourceType.SCRIPT.filterOption)
        assertEquals(2, ResourceType.IMAGE.filterOption)
        assertEquals(4, ResourceType.CSS.filterOption)
        assertEquals(0x10, ResourceType.XMLHTTPREQUEST.filterOption)
        assertEquals(0x40, ResourceType.SUBDOCUMENT.filterOption)
        assertEquals(0x80000, ResourceType.FONT.filterOption)
        assertEquals(0x100000, ResourceType.MEDIA.filterOption)
    }

    @Test
    fun testPopupAndNavigationDecisions() {
        // Known aggressive popunder and scam networks must be blocked from navigation
        assertTrue(engine.shouldBlockNavigation("https://popads.net/serve/popunder.php?id=99"))
        assertTrue(engine.shouldBlockNavigation("https://sub.propellerclick.com/jump/next.php"))
        assertTrue(engine.shouldBlockNavigation("https://landing.bet365.com/affiliate/track"))
        assertTrue(engine.shouldBlockNavigation("https://adcash.com/redirect?zone=123"))
        assertTrue(engine.shouldBlockNavigation("https://example.com/track?onclickalgo=true"))
        assertTrue(engine.shouldBlockNavigation("https://shortzon.com/go/123"))

        // Legitimate top-level web navigation must NEVER be blocked
        assertFalse(engine.shouldBlockNavigation("https://www.youtube.com/watch?v=dQw4w9WgXcQ"))
        assertFalse(engine.shouldBlockNavigation("https://www.netflix.com/browse"))
        assertFalse(engine.shouldBlockNavigation("https://www.hotstar.com/in/shows"))
        assertFalse(engine.shouldBlockNavigation("https://www.primevideo.com/detail/0G5M"))
        assertFalse(engine.shouldBlockNavigation("https://en.wikipedia.org/wiki/Main_Page"))
        assertFalse(engine.shouldBlockNavigation("https://github.com/Edsuns/AdblockAndroid"))
    }

    @Test
    fun testOttImmunityAndImaSurrogate() {
        // 1. Google IMA SDK should return compliant surrogate script
        val imaResponse = engine.shouldInterceptUrl("https://imasdk.googleapis.com/js/sdkloader/ima3.js", "https://www.hotstar.com")
        assertNotNull(imaResponse)

        // 2. Video ad servers on OTT platform must be blocked
        val hotstarAdResponse = engine.shouldInterceptUrl("https://videoads.hotstar.com/ads/vast.xml", "https://www.hotstar.com")
        assertNotNull(hotstarAdResponse)

        val akamaiAdResponse = engine.shouldInterceptUrl("https://hesads.akamaized.net/ad/segment.ts", "https://www.hotstar.com")
        assertNotNull(akamaiAdResponse)

        // 3. Essential streaming resources must be immune and NOT intercepted
        assertNull(engine.shouldInterceptUrl("https://api.hotstar.com/v2/stream/manifest.mpd", "https://www.hotstar.com"))
        assertNull(engine.shouldInterceptUrl("https://starott.com/video/chunk_1080p.m4s", "https://www.hotstar.com"))
        assertNull(engine.shouldInterceptUrl("https://vpe.cdn.hotstar.com/manifest.m3u8", "https://www.hotstar.com"))
        assertNull(engine.shouldInterceptUrl("https://nflxvideo.net/range/0-1000", "https://www.netflix.com"))
        assertNull(engine.shouldInterceptUrl("https://googlevideo.com/videoplayback?id=123", "https://www.youtube.com"))
    }

    @Test
    fun testGenericStreamingMediaImmunity() {
        // Generic web video platforms, CDNs, and anime/movie streaming media chunks must NOT be blocked
        assertNull(engine.shouldInterceptUrl("https://cdn.streamhub.to/hls/1080p/index.m3u8", "https://cinehd.vc"))
        assertNull(engine.shouldInterceptUrl("https://delivery.vidbox.pro/segments/chunk_0042.ts", "https://cinehd.vc"))
        assertNull(engine.shouldInterceptUrl("https://video-edge.fastcdn.net/hls/segment.m4s", "https://cinehd.vc"))
        assertNull(engine.shouldInterceptUrl("https://storage.stream.org/movie/1311031.mp4", "https://cinehd.vc"))
        assertNull(engine.shouldInterceptUrl("https://license.drmtoday.com/widevine/license", "https://cinehd.vc"))

        // Video ads on generic platforms must still be intercepted
        assertNotNull(engine.shouldInterceptUrl("https://pagead2.googlesyndication.com/pagead/ads?client=ca-pub-123", "https://cinehd.vc"))
        assertNotNull(engine.shouldInterceptUrl("https://securepubads.g.doubleclick.net/gampad/ads?env=vp", "https://cinehd.vc"))
    }

    @Test
    fun testCosmeticHidingCssGeneration() {
        val css = engine.getCosmeticCss("https://example.com")
        assertNotNull(css)
        assertTrue(css.contains("display: none !important"))
        assertTrue(css.contains("visibility: hidden !important"))
        assertTrue(css.contains("adsbygoogle"))
        assertTrue(css.contains("ad-banner"))
        // Confirmed removal of overbroad generic prefix selectors
        assertFalse(css.contains("div[class*=\"pop-\"]"))
        assertFalse(css.contains("div[id*=\"pop-\"]"))
    }

    @Test
    fun testMediaStreamingImmunityWithSubtitlesAndManifests() {
        // Subtitles (.vtt, .srt)
        assertNull(engine.shouldInterceptUrl("https://subtitles.cdn.com/sub/english.vtt", "https://cinehd.vc"))
        assertNull(engine.shouldInterceptUrl("https://media.org/captions/spanish.srt", "https://cinehd.vc"))

        // Streaming playlists and manifests
        assertNull(engine.shouldInterceptUrl("https://gossamerandgold.space/pl/123/master.m3u8", "https://cinehd.vc"))
        assertNull(engine.shouldInterceptUrl("https://stream.server.com/playlist/720p.m3u8", "https://cinehd.vc"))
        assertNull(engine.shouldInterceptUrl("https://video.edge.net/manifest/video.mpd", "https://cinehd.vc"))
    }

    @Test
    fun testThirdPartyFilterOption() {
        val filterEngine = engine as FilterListAdBlockingEngine
        filterEngine.parseRule("||tracker.example.com^\$third-party")

        // First-party context: request from tracker.example.com on example.com should NOT be blocked
        assertNull(filterEngine.shouldInterceptUrl("https://tracker.example.com/log.js", "https://example.com/movie"))

        // Third-party context: request from tracker.example.com on unrelated.org SHOULD be blocked
        assertNotNull(filterEngine.shouldInterceptUrl("https://tracker.example.com/log.js", "https://unrelated.org/watch"))
    }

    @Test
    fun testExceptionRules() {
        val filterEngine = engine as FilterListAdBlockingEngine
        filterEngine.parseRule("||partner-ads.com^")
        assertTrue(filterEngine.isBlocked("partner-ads.com"))

        // Add exception rule
        filterEngine.parseRule("@@||partner-ads.com^")
        assertNull(filterEngine.shouldInterceptUrl("https://partner-ads.com/ad.js", "https://example.com"))
    }

    @Test
    fun testDocumentExceptionDoesNotExemptSubresources() {
        val filterEngine = engine as FilterListAdBlockingEngine
        // Parse @@...$document rules as found in easylist_core.txt
        filterEngine.parseRule("@@||hotstar.com^\$document")
        filterEngine.parseRule("@@||amazon.com^\$document")
        filterEngine.parseRule("@@||disneyplus.com^\$document")

        // Subresources and ad hosts under hotstar.com must NOT be exempted by @@||hotstar.com^$document
        val hotstarAd = filterEngine.shouldInterceptUrl("https://videoads.hotstar.com/ads/vast.xml", "https://hotstar.com")
        assertNotNull("videoads.hotstar.com must be blocked despite document exception", hotstarAd)

        val hotstarDirectAd = filterEngine.shouldInterceptUrl("https://ads.hotstar.com/v2/ad", "https://hotstar.com")
        assertNotNull("ads.hotstar.com must be blocked despite document exception", hotstarDirectAd)

        // Advertising endpoints under amazon must NOT be exempted by @@||amazon.com^$document
        val amazonAd = filterEngine.shouldInterceptUrl("https://advertising.amazon.com/ad.js", "https://music.amazon.com")
        assertNotNull("advertising.amazon.com must be blocked despite document exception", amazonAd)

        val amazonAdSystem = filterEngine.shouldInterceptUrl("https://amazon-adsystem.com/aax2/apstag.js", "https://amazon.com")
        assertNotNull("amazon-adsystem.com must be blocked despite document exception", amazonAdSystem)
    }

    @Test
    fun testHardBlockPrecedenceOverExceptions() {
        val filterEngine = engine as FilterListAdBlockingEngine
        // Even if an explicit exception rule is injected for a hard-blocked ad server
        filterEngine.parseRule("@@||videoads.hotstar.com^")
        filterEngine.parseRule("@@||advertising.amazon.com^")

        // Hard-block precedence guarantees that these ad servers remain blocked
        val hotstarResponse = filterEngine.shouldInterceptUrl("https://videoads.hotstar.com/v2/ads/vast", "https://hotstar.com")
        assertNotNull("Hard-block list must override exception rule for videoads.hotstar.com", hotstarResponse)

        val amazonResponse = filterEngine.shouldInterceptUrl("https://advertising.amazon.com/pixel", "https://amazon.com")
        assertNotNull("Hard-block list must override exception rule for advertising.amazon.com", amazonResponse)
    }

    @Test
    fun testSynthesizedResponsesMimeTypesAndStatusCodes() {
        val filterEngine = engine as FilterListAdBlockingEngine

        // 1. Script blocked -> intercepted and returns synthesized 200 application/javascript
        val scriptUrl = "https://videoads.hotstar.com/ad-loader.js"
        val scriptResponse = filterEngine.shouldInterceptUrl(scriptUrl, "https://hotstar.com")
        assertNotNull(scriptResponse)
        assertEquals(200, ContentBlocker.getSynthesizedResponseStatusCode(scriptUrl))
        assertEquals("application/javascript", ContentBlocker.getSynthesizedResponseMimeType(scriptUrl))

        // 2. Image blocked -> intercepted and returns synthesized 200 image/gif
        val imageUrl = "https://advertising.amazon.com/banner.png"
        val imageResponse = filterEngine.shouldInterceptUrl(imageUrl, "https://amazon.com")
        assertNotNull(imageResponse)
        assertEquals(200, ContentBlocker.getSynthesizedResponseStatusCode(imageUrl))
        assertEquals("image/gif", ContentBlocker.getSynthesizedResponseMimeType(imageUrl))

        // 3. Telemetry/Beacon blocked -> intercepted and returns synthesized 204 No Content
        val beaconUrl = "https://events-analytics.hotstar.com/telemetry/beacon"
        val beaconResponse = filterEngine.shouldInterceptUrl(beaconUrl, "https://hotstar.com")
        assertNotNull(beaconResponse)
        assertEquals(204, ContentBlocker.getSynthesizedResponseStatusCode(beaconUrl))
        assertEquals("text/plain", ContentBlocker.getSynthesizedResponseMimeType(beaconUrl))

        // 4. JSON blocked -> intercepted and returns synthesized 200 application/json
        val jsonUrl = "https://ads.hotstar.com/config.json"
        val jsonResponse = filterEngine.shouldInterceptUrl(jsonUrl, "https://hotstar.com")
        assertNotNull(jsonResponse)
        assertEquals(200, ContentBlocker.getSynthesizedResponseStatusCode(jsonUrl))
        assertEquals("application/json", ContentBlocker.getSynthesizedResponseMimeType(jsonUrl))

        // 5. Video Ad M3U8 blocked -> intercepted and returns synthesized 200 application/vnd.apple.mpegurl with empty terminated playlist
        val m3u8Url = "https://videoads.hotstar.com/ns/12345/master.m3u8"
        val m3u8Response = filterEngine.shouldInterceptUrl(m3u8Url, "https://www.hotstar.com")
        assertNotNull(m3u8Response)
        assertEquals(200, ContentBlocker.getSynthesizedResponseStatusCode(m3u8Url))
        assertEquals("application/vnd.apple.mpegurl", ContentBlocker.getSynthesizedResponseMimeType(m3u8Url))
        assertTrue(ContentBlocker.EMPTY_M3U8.contains("#EXTM3U"))
        assertTrue(ContentBlocker.EMPTY_M3U8.contains("#EXT-X-ENDLIST"))

        val corsHeaders = ContentBlocker.buildResponseHeaders("application/vnd.apple.mpegurl", "https://www.hotstar.com")
        assertEquals("https://www.hotstar.com", corsHeaders["Access-Control-Allow-Origin"])
        assertEquals("true", corsHeaders["Access-Control-Allow-Credentials"])
        assertEquals("application/vnd.apple.mpegurl; charset=UTF-8", corsHeaders["Content-Type"])

        // 6. Hotstar SSAI on hesads.akamaized.net returns 200 minimal HLS playlist and minimal MPEG-TS chunk so Shaka Player advances in <50ms without 404 retry loops
        val hesadsUrl = "https://hesads.akamaized.net/ns/12345/master.m3u8"
        val hesadsResponse = filterEngine.shouldInterceptUrl(hesadsUrl, "https://www.hotstar.com")
        assertNotNull(hesadsResponse)
        assertEquals(200, ContentBlocker.getSynthesizedResponseStatusCode(hesadsUrl))
        assertEquals("application/vnd.apple.mpegurl", ContentBlocker.getSynthesizedResponseMimeType(hesadsUrl))

        val hesadsTsUrl = "https://hesads.akamaized.net/ns/12345/empty.ts"
        assertEquals(200, ContentBlocker.getSynthesizedResponseStatusCode(hesadsTsUrl))
        assertEquals("video/mp2t", ContentBlocker.getSynthesizedResponseMimeType(hesadsTsUrl))

        val vastAdUrl = "https://videoads.hotstar.com/ads/vast.xml"
        assertEquals(200, ContentBlocker.getSynthesizedResponseStatusCode(vastAdUrl))
        assertEquals("application/xml", ContentBlocker.getSynthesizedResponseMimeType(vastAdUrl))
    }

    @Test
    fun testSurrogateResponses() {
        val filterEngine = engine as FilterListAdBlockingEngine

        // 1. Google IMA SDK surrogate
        val imaResponse = filterEngine.shouldInterceptUrl("https://imasdk.googleapis.com/js/sdkloader/ima3.js", "https://hotstar.com")
        assertNotNull("Google IMA surrogate must intercept ima3.js", imaResponse)
        val imaScript = ContentBlocker.getDummyImaScript()
        assertTrue(imaScript.contains("window.google.ima"))
        assertTrue(imaScript.contains("AdsLoader"))
        assertTrue(imaScript.contains("AdsManager"))
        assertTrue(imaScript.contains("getSettings"))
        assertTrue(imaScript.contains("discardAdBreak"))

        // 2. Noop JS surrogate (GPT & AdSense)
        val gptResponse = filterEngine.shouldInterceptUrl("https://securepubads.g.doubleclick.net/tag/js/gpt.js", "https://example.com")
        assertNotNull("Noop surrogate must intercept gpt.js", gptResponse)
        val noopScript = ContentBlocker.getNoopJsScript()
        assertTrue(noopScript.contains("window.googletag"))
        assertTrue(noopScript.contains("window.adsbygoogle"))
    }

    @Test
    fun testMediaCdnProtectionNeverBlocked() {
        val filterEngine = engine as FilterListAdBlockingEngine

        // googlevideo.com MUST NEVER be blocked
        val ytVideo = filterEngine.shouldInterceptUrl("https://rr1---sn-4g5edn6e.googlevideo.com/videoplayback?id=abc123xyz", "https://youtube.com")
        assertNull("googlevideo.com video stream chunks must never be intercepted", ytVideo)

        // Legitimate OTT content streams must never be blocked
        val hotstarStream = filterEngine.shouldInterceptUrl("https://api.hotstar.com/v2/stream/manifest.mpd", "https://hotstar.com")
        assertNull("api.hotstar.com media manifests must never be intercepted", hotstarStream)
    }

    @Test
    fun testSubresourcesNotBlockedByPopupHeuristics() {
        // Legitimate streaming and media subresources containing 'pop' or 'jump' in path or query
        // must NOT be blocked by popup/redirect heuristics in subresource filtering
        assertNull(engine.shouldInterceptUrl("https://streaming.cdn.net/media/pop_song.mp4", "https://example.com"))
        assertNull(engine.shouldInterceptUrl("https://streaming.cdn.net/stream/jump_cut.ts", "https://example.com"))
        assertNull(engine.shouldInterceptUrl("https://media.server.org/api/get_token?action=pop", "https://example.com"))
    }

    @Test
    fun testMalformedAndEdgeCaseUrls() {
        assertFalse(engine.shouldBlockNavigation(null))
        assertFalse(engine.shouldBlockNavigation(""))
        assertFalse(engine.shouldBlockNavigation("   "))
        assertFalse(engine.isBlocked(null))
        assertFalse(engine.isBlocked(""))
        assertFalse(engine.isBlocked("   "))
        assertNull(engine.shouldInterceptUrl(null, null))
        assertNull(engine.shouldInterceptUrl("", ""))

        // Prefix spoofing resistance
        assertFalse(engine.isBlocked("notdoubleclick.net"))
        assertFalse(engine.isBlocked("doubleclick.net.evil.com"))
    }

    @Test
    fun testExceptionRuleParsingAndPrecedence() {
        val filterEngine = engine as FilterListAdBlockingEngine
        filterEngine.parseRule("@@||safe-tracker.com^")
        assertTrue(filterEngine.isExceptionDomain("safe-tracker.com"))
        assertTrue(filterEngine.isExceptionDomain("sub.safe-tracker.com"))

        // An exception domain must bypass subresource blocking
        assertNull(filterEngine.shouldInterceptUrl("https://safe-tracker.com/script.js", "https://example.com"))
    }

    @Test
    fun testStreamingMediaBypassRules() {
        val filterEngine = engine as FilterListAdBlockingEngine
        // .m3u8, .mpd, .m4s, .webm manifests and video chunks must not be intercepted
        assertNull(filterEngine.shouldInterceptUrl("https://cdn.example.com/live/playlist.m3u8", "https://example.com"))
        assertNull(filterEngine.shouldInterceptUrl("https://cdn.example.com/dash/manifest.mpd", "https://example.com"))
        assertNull(filterEngine.shouldInterceptUrl("https://cdn.example.com/video/chunk_1.m4s", "https://example.com"))
        assertNull(filterEngine.shouldInterceptUrl("https://cdn.example.com/video/track.webm", "https://example.com"))
    }

    @Test
    fun testAdFilterEvaluationLatencyBenchmark() {
        val testUrls = listOf(
            "https://pagead2.googlesyndication.com/pagead/js/adsbygoogle.js",
            "https://rr1---sn-4g5edn6e.googlevideo.com/videoplayback?id=123",
            "https://securepubads.g.doubleclick.net/tag/js/gpt.js",
            "https://api.hotstar.com/v2/stream/manifest.mpd",
            "https://imasdk.googleapis.com/js/sdkloader/ima3.js",
            "https://example.com/assets/app.js",
            "https://popads.net/serve/pop.php",
            "https://cdn.netflxvideo.net/chunk.m4s"
        )
        // Warm up JVM
        for (i in 0 until 1000) {
            engine.shouldInterceptUrl(testUrls[i % testUrls.size], "https://example.com")
        }
        val iterations = 10000
        val startNano = System.nanoTime()
        for (i in 0 until iterations) {
            engine.shouldInterceptUrl(testUrls[i % testUrls.size], "https://example.com")
        }
        val totalNano = System.nanoTime() - startNano
        val avgMicros = totalNano.toDouble() / iterations / 1000.0
        println("BENCHMARK: Average Ad-filter evaluation latency = $avgMicros µs per request")
        assertTrue("Filter evaluation must average under 100 µs", avgMicros < 100.0)
    }

    @Test
    fun testYouTubeAdBlockingCoverage() {
        // 1. Google & YouTube ad delivery domains are hard blocked
        assertTrue(ContentBlocker.isBlocked("ad.doubleclick.net"))
        assertTrue(ContentBlocker.isBlocked("googleads.g.doubleclick.net"))
        assertTrue(ContentBlocker.isBlocked("pubads.g.doubleclick.net"))
        assertTrue(ContentBlocker.isBlocked("pagead2.googlesyndication.com"))
        assertTrue(ContentBlocker.isBlocked("static.doubleclick.net"))

        // 2. YouTube ad telemetry and adbreak endpoints are hard blocked
        assertTrue(ContentBlocker.isHardBlocked("www.youtube.com", "https://www.youtube.com/api/stats/ads?ns=yt"))
        assertTrue(ContentBlocker.isHardBlocked("www.youtube.com", "https://www.youtube.com/api/stats/atr?ns=yt"))
        assertTrue(ContentBlocker.isHardBlocked("www.youtube.com", "https://www.youtube.com/pagead/id=123"))
        assertTrue(ContentBlocker.isHardBlocked("www.youtube.com", "https://www.youtube.com/ptracking?ns=yt"))
        assertTrue(ContentBlocker.isHardBlocked("www.youtube.com", "https://www.youtube.com/get_midroll_info?video_id=abc"))
        assertTrue(ContentBlocker.isHardBlocked("www.youtube.com", "https://www.youtube.com/youtubei/v1/player/ad_break"))

        // 3. YouTube ad video segments are distinguished from real video streams
        val realYtVideoUrl = "https://rr1---sn-4g5edn6e.googlevideo.com/videoplayback?id=real123&itag=18"
        val adYtVideoUrl = "https://rr1---sn-4g5edn6e.googlevideo.com/videoplayback?id=ad123&ctier=A&ati=456"
        assertTrue(FilterListAdBlockingEngine.isMediaOrStreamingResource(realYtVideoUrl, "rr1---sn-4g5edn6e.googlevideo.com"))
        assertFalse(FilterListAdBlockingEngine.isMediaOrStreamingResource(adYtVideoUrl, "rr1---sn-4g5edn6e.googlevideo.com"))

        // 4. YouTube cosmetic ad-hiding CSS (including advertiser survey overlays) is pre-seeded and active immediately
        val ytCosmeticCss = engine.getCosmeticCss("https://www.youtube.com/watch?v=test")
        assertTrue(ytCosmeticCss.contains(".ytp-ad-module"))
        assertTrue(ytCosmeticCss.contains(".ytp-ad-player-overlay"))
        assertTrue(ytCosmeticCss.contains(".ytp-ad-survey-player-overlay"))
        assertTrue(ytCosmeticCss.contains(".ytp-ad-survey-questions"))
        assertTrue(ytCosmeticCss.contains(".ytp-ad-survey-interstitial"))
        assertTrue(ytCosmeticCss.contains("ytlr-survey-renderer"))
        assertTrue(ytCosmeticCss.contains("ytlr-ad-survey-renderer"))
        assertTrue(ytCosmeticCss.contains("ytlr-in-video-ad-survey-renderer"))
        assertTrue(ytCosmeticCss.contains("#movie_player [class*=\"survey\"]"))
        assertTrue(ytCosmeticCss.contains(".html5-video-player [class*=\"survey\"]"))
        assertTrue(ytCosmeticCss.contains("ytlr-player-overlay-renderer [class*=\"survey\"]"))
        assertTrue(ytCosmeticCss.contains("ytlr-ad-overlay-renderer [class*=\"survey\"]"))
        assertTrue(ytCosmeticCss.contains("ytd-survey-renderer"))
        assertTrue(ytCosmeticCss.contains("display: none !important"))

        // 5. Survey selectors respect per-site Shield OFF allowlist for youtube.com
        engine.allowlistHost("youtube.com", null)
        assertEquals("", engine.getCosmeticCss("https://www.youtube.com/tv"))
        assertEquals("", engine.getCosmeticCss("https://www.youtube.com/watch?v=test"))
        engine.removeAllowlistedHost("youtube.com", null)
    }

    @Test
    fun testContextAwareScriptSubdocumentAndHeaders() {
        val filterEngine = engine as FilterListAdBlockingEngine
        filterEngine.parseRule("||script-only.test^\$script")
        filterEngine.parseRule("||frame-only.test^\$subdocument")

        // script-only.test blocked for Sec-Fetch-Dest: script, allowed for image
        assertEquals(
            FilterListAdBlockingEngine.InterceptDecision.BLOCK,
            filterEngine.shouldBlockSubresource(
                url = "https://script-only.test/bundle",
                requestHost = "script-only.test",
                documentUrl = null,
                headers = mapOf("Sec-Fetch-Dest" to "script", "Sec-Fetch-Site" to "cross-site", "Referer" to "https://site.com/watch")
            )
        )
        assertEquals(
            FilterListAdBlockingEngine.InterceptDecision.ALLOW,
            filterEngine.shouldBlockSubresource(
                url = "https://script-only.test/pixel.png",
                requestHost = "script-only.test",
                documentUrl = null,
                headers = mapOf("Sec-Fetch-Dest" to "image", "Sec-Fetch-Site" to "cross-site", "Referer" to "https://site.com/watch")
            )
        )

        // frame-only.test blocked for iframe, allowed for script
        assertEquals(
            FilterListAdBlockingEngine.InterceptDecision.BLOCK,
            filterEngine.shouldBlockSubresource(
                url = "https://frame-only.test/embed",
                requestHost = "frame-only.test",
                documentUrl = "https://site.com/watch",
                headers = mapOf("Sec-Fetch-Dest" to "iframe")
            )
        )
        assertEquals(
            FilterListAdBlockingEngine.InterceptDecision.ALLOW,
            filterEngine.shouldBlockSubresource(
                url = "https://frame-only.test/api.js",
                requestHost = "frame-only.test",
                documentUrl = "https://site.com/watch",
                headers = mapOf("Sec-Fetch-Dest" to "script")
            )
        )
    }

    @Test
    fun testHlsKeyMediaProtection() {
        assertTrue(FilterListAdBlockingEngine.isMediaOrStreamingResource("https://cdn.example.com/hls/enc.key?token=abc", "cdn.example.com"))
        assertNull(engine.shouldInterceptUrl("https://cdn.example.com/hls/enc.key?token=abc", "https://cinehd.vc"))
    }

    @Test
    fun testPerSiteDocumentBypassAndCosmeticException() {
        val filterEngine = engine as FilterListAdBlockingEngine
        filterEngine.parseRule("||thirdparty-ad.test^")
        filterEngine.parseRule("example.org##.promo-box")
        filterEngine.parseRule("example.org#@#.ad-banner")

        // Before bypass: third-party ad on example.org is blocked and cosmetic CSS is returned
        assertNotNull(filterEngine.shouldInterceptUrl("https://thirdparty-ad.test/a.js", "https://sub.example.org/page"))
        val css = filterEngine.getCosmeticCss("https://sub.example.org/page")
        assertTrue(css.contains(".promo-box"))
        assertFalse("Cosmetic exception must exclude .ad-banner", css.contains(".ad-banner"))

        // Bypass Shield for example.org (eTLD+1): stops blocking 3p ads and stops cosmetic CSS
        filterEngine.allowlistHost("example.org")
        assertFalse(filterEngine.isShieldActiveForUrl("https://sub.example.org/page"))
        assertNull(filterEngine.shouldInterceptUrl("https://thirdparty-ad.test/a.js", "https://sub.example.org/page"))
        assertEquals("", filterEngine.getCosmeticCss("https://sub.example.org/page"))

        // Other sites remain protected
        assertTrue(filterEngine.isShieldActiveForUrl("https://other-site.com/page"))
        assertNotNull(filterEngine.shouldInterceptUrl("https://thirdparty-ad.test/a.js", "https://other-site.com/page"))
    }

    @Test
    fun testUnconditionalRuleOverridesThirdPartyRule() {
        val filterEngine = engine as FilterListAdBlockingEngine
        filterEngine.parseRule("||dual.test^\$third-party")
        filterEngine.parseRule("||dual.test^")
        // Unconditional rule must block even in first-party context
        assertNotNull(filterEngine.shouldInterceptUrl("https://dual.test/x.js", "https://dual.test/home"))
    }

    @Test
    fun testPageBlockedCounterIncrementsAndResets() {
        val filterEngine = engine as FilterListAdBlockingEngine
        filterEngine.resetPageBlockedCount()
        assertEquals(0, filterEngine.getPageBlockedCount())

        // Allowed URL does not increment counter
        assertNull(filterEngine.shouldInterceptUrl("https://cdn.example.com/live/playlist.m3u8", "https://example.com"))
        assertEquals(0, filterEngine.getPageBlockedCount())

        // Blocked ad requests increment counter
        assertNotNull(filterEngine.shouldInterceptUrl("https://pagead2.googlesyndication.com/pagead/ads", "https://example.com"))
        assertNotNull(filterEngine.shouldInterceptUrl("https://videoads.hotstar.com/ads/vast.xml", "https://hotstar.com"))
        assertEquals(2, filterEngine.getPageBlockedCount())

        // Reset clears counter cleanly on main-frame navigation
        filterEngine.resetPageBlockedCount()
        assertEquals(0, filterEngine.getPageBlockedCount())
    }

    @Test
    fun testShieldLevelThirdPartyCookiePolicy() {
        assertTrue(dev.veyra.tv.browser.security.SecurityPolicy.shouldAcceptThirdPartyCookies(dev.veyra.tv.browser.storage.BrowserPreferences.ShieldLevel.STANDARD))
        assertFalse(dev.veyra.tv.browser.security.SecurityPolicy.shouldAcceptThirdPartyCookies(dev.veyra.tv.browser.storage.BrowserPreferences.ShieldLevel.AGGRESSIVE))
        // Safe no-op when WebView is null (Home WebViews: 0)
        dev.veyra.tv.browser.security.SecurityPolicy.syncThirdPartyCookiePolicy(
            null,
            dev.veyra.tv.browser.storage.BrowserPreferences.ShieldLevel.AGGRESSIVE
        )
    }

    @Test
    fun testProceduralCosmeticSelectorsRejectedAndAnnoyanceCssAllowlisted() {
        assertFalse(FilterListAdBlockingEngine.isSupportedRuleLine("example.com##div:has-text(Cookies)"))
        assertFalse(FilterListAdBlockingEngine.isSupportedRuleLine("example.com##div:xpath(//button)"))
        assertFalse(FilterListAdBlockingEngine.isSupportedRuleLine("example.com##div:style(opacity: 0)"))
        assertFalse(FilterListAdBlockingEngine.isSupportedRuleLine("example.com##div:matches-css(position: fixed)"))

        val css = engine.getCosmeticCss("https://news.example.org")
        assertTrue(css.contains("#onetrust-consent-sdk"))
        assertTrue(css.contains(".fc-consent-root"))
        assertTrue(css.contains(".smartbanner"))

        engine.allowlistHost("example.org")
        assertEquals("", engine.getCosmeticCss("https://news.example.org"))
    }

    @Test
    fun testRecentBlockedHostsRingBufferUniquenessEvictionAndReset() {
        val filterEngine = engine as FilterListAdBlockingEngine
        filterEngine.resetPageBlockedCount()
        assertTrue(filterEngine.getRecentBlockedHosts().isEmpty())

        // Seed 17 unique blocked hosts to exceed the 15-entry cap
        for (i in 1..17) {
            val host = "ad$i.blocked.test"
            filterEngine.parseRule("||$host^")
            assertNotNull(filterEngine.shouldInterceptUrl("https://$host/script.js", "https://example.com"))
        }

        val snapshot = filterEngine.getRecentBlockedHosts()
        assertEquals(FilterListAdBlockingEngine.MAX_RECENT_BLOCKED_HOSTS, snapshot.size)
        // Newest first; ad1.blocked.test and ad2.blocked.test evicted
        assertEquals("ad17.blocked.test", snapshot.first())
        assertEquals("ad3.blocked.test", snapshot.last())
        assertFalse(snapshot.contains("ad1.blocked.test"))
        assertFalse(snapshot.contains("ad2.blocked.test"))

        // Re-blocking an existing host moves it to the front without duplicating
        assertNotNull(filterEngine.shouldInterceptUrl("https://ad5.blocked.test/pixel.gif", "https://example.com"))
        val updated = filterEngine.getRecentBlockedHosts()
        assertEquals(FilterListAdBlockingEngine.MAX_RECENT_BLOCKED_HOSTS, updated.size)
        assertEquals("ad5.blocked.test", updated.first())
        assertEquals(1, updated.count { it == "ad5.blocked.test" })

        // Reset clears ring buffer on navigation
        filterEngine.resetPageBlockedCount()
        assertTrue(filterEngine.getRecentBlockedHosts().isEmpty())
    }

    @Test
    fun testGranularAllowlistDoesNotAffectParentOrSibling() {
        val filterEngine = engine as FilterListAdBlockingEngine
        filterEngine.parseRule("||cdn.example-video.test^")
        filterEngine.parseRule("||ads.example-video.test^")

        // Allowlisting a single subdomain overrides even hard-blocked hosts without allowlisting parent/sibling
        filterEngine.allowlistHost("cdn.example-video.test")
        assertTrue(filterEngine.isAllowlisted("cdn.example-video.test"))
        assertFalse(filterEngine.isAllowlisted("example-video.test"))
        assertFalse(filterEngine.isAllowlisted("ads.example-video.test"))

        assertNull(filterEngine.shouldInterceptUrl("https://cdn.example-video.test/chunk.js", "https://site.test"))
        assertNotNull(filterEngine.shouldInterceptUrl("https://ads.example-video.test/ad.js", "https://site.test"))

        // Removing a granular subdomain must NOT remove a separately allowlisted parent domain
        filterEngine.allowlistHost("example-video.test")
        filterEngine.removeAllowlistedHost("cdn.example-video.test")
        assertTrue(filterEngine.isAllowlisted("example-video.test"))
        filterEngine.removeAllowlistedHost("example-video.test")
        assertFalse(filterEngine.isAllowlisted("example-video.test"))
    }

    @Test
    fun testRuleIndexProtectsPrimeVideoGetVideoAdsAndPreservesExceptions() {
        val filterEngine = engine as FilterListAdBlockingEngine
        filterEngine.parseRule("||primevideo.com/cdp/getVideoAds^")
        filterEngine.parseRule("||atv-ps.amazon.in/cdp/GetVodPlaybackResources^")
        filterEngine.parseRule("/getvideoads")
        filterEngine.parseRule("@@||primevideo.com^")

        assertNull(filterEngine.shouldInterceptUrl("https://www.primevideo.com/cdp/getVideoAds", "https://www.primevideo.com"))
        assertNull(filterEngine.shouldInterceptUrl("https://atv-ps.amazon.in/cdp/GetVodPlaybackResources", "https://www.primevideo.com"))
        assertNull(filterEngine.shouldInterceptUrl("https://example.com/getvideoads", "https://example.com"))
    }
}

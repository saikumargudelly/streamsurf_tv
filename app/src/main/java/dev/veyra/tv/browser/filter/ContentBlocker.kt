package dev.veyra.tv.browser.filter

import android.content.Context
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import dev.veyra.tv.browser.navigation.UrlHandler
import dev.veyra.tv.browser.storage.BrowserPreferences
import java.io.ByteArrayInputStream
import java.util.concurrent.ConcurrentHashMap

/**
 * Advanced in-app network request filter, cosmetic ad blocker, and popup/redirect shield
 * for Android System WebView.
 *
 * Implements [AdBlockingEngine] and integrates offline EasyList filter rules via
 * [FilterListAdBlockingEngine], deterministic domain matching, surrogate script injections,
 * and streaming platform protection.
 */
object ContentBlocker : AdBlockingEngine {

    val engine: AdBlockingEngine by lazy { FilterListAdBlockingEngine() }

    // Streaming platform video ad servers and telemetry endpoints that strictly
    // OVERRIDE exceptions to prevent commercial interruptions on Android TV.
    val HARD_BLOCKED_DOMAINS: Set<String> = hashSetOf(
        // Hotstar & JioHotstar Video Ad Delivery & Telemetry
        "videoads.hotstar.com",
        "hesads.akamaized.net",
        "ads.hotstar.com",
        "campaigns.hotstar.com",
        "events-analytics.hotstar.com",
        "fp-analytics.hotstar.com",
        "hb-analytics.hotstar.com",
        "settings-analytics.hotstar.com",
        "secure-dcr.hotstar.com",
        "cws-hotstar.conviva.com",
        "ads.jiohotstar.com",
        "videoads.jiohotstar.com",
        "analytics.jiohotstar.com",
        "telemetry.jiohotstar.com",

        // Amazon & Prime Video/Music Ad Delivery & Tracking
        "advertising.amazon.com",
        "amazon-adsystem.com",
        "a-msedge.net",
        "fls-na.amazon.com",
        "unagi-na.amazon.com",

        // Google / YouTube Ad Infrastructure
        // These are ad-only endpoints that do NOT serve real video content.
        "ad.doubleclick.net",
        "static.doubleclick.net",
        "pubads.g.doubleclick.net",
        "googleads.g.doubleclick.net",
        "pagead2.googlesyndication.com",
        "tpc.googlesyndication.com",
        "cm.g.doubleclick.net",
        "stats.g.doubleclick.net",
        "s0.2mdn.net",
        "imasdk.googleapis.com",
        "www.googletagservices.com",
        "securepubads.g.doubleclick.net"
    )

    override var isEnabled: Boolean
        get() = engine.isEnabled
        set(value) {
            engine.isEnabled = value
        }

    // Thread-safe allowlist of hostnames exempted from filtering
    private val allowlist = ConcurrentHashMap.newKeySet<String>()

    // Shared static blocked-response payloads (zero-GC churn)
    private val EMPTY_BYTES = ByteArray(0)
    private val BLOCKED_JS_BYTES = "/* blocked */".toByteArray(Charsets.UTF_8)
    private val ANTI_ADBLOCK_DEFUSER_JS_BYTES = (
        "(function(){try{window.canRunAds=true;window.isAdBlockActive=false;window.adblock=false;" +
        "window.popns=window.popns||{};var n={onDetected:function(){return this;}," +
        "onNotDetected:function(c){if(typeof c==='function')try{c();}catch(e){}return this;}," +
        "check:function(){return false;},emitEvent:function(){return this;},setOption:function(){return this;}};" +
        "if(!window.fuckAdBlock)window.fuckAdBlock=n;if(!window.blockAdBlock)window.blockAdBlock=n;" +
        "if(!window.FuckAdBlock)window.FuckAdBlock=function(){return n;};" +
        "if(!window.BlockAdBlock)window.BlockAdBlock=function(){return n;};}catch(e){}})();"
    ).toByteArray(Charsets.UTF_8)
    private val BLOCKED_JSON_BYTES = "{}".toByteArray(Charsets.UTF_8)
    private val BLOCKED_CSS_BYTES = "/* blocked */".toByteArray(Charsets.UTF_8)

    // 1x1 transparent GIF bytes for image ad replacement
    private val EMPTY_GIF_BYTES = byteArrayOf(
        0x47, 0x49, 0x46, 0x38, 0x39, 0x61, 0x01, 0x00, 0x01, 0x00,
        0x80.toByte(), 0x00, 0x00, 0x00, 0x00, 0x00, 0xff.toByte(), 0xff.toByte(), 0xff.toByte(),
        0x21, 0xf9.toByte(), 0x04, 0x01, 0x00, 0x00, 0x00, 0x00,
        0x2c, 0x00, 0x00, 0x00, 0x00, 0x01, 0x00, 0x01, 0x00, 0x00,
        0x02, 0x02, 0x44, 0x01, 0x00, 0x3b
    )

    /**
     * Declarative CSS element-hiding rules for ads, floating overlay banners,
     * video overlay click traps, and popunder containers dynamically loaded from EasyList.
     */
    val COSMETIC_BLOCKING_CSS: String
        get() = engine.getCosmeticCss("")

    /**
     * Evaluates whether a given host should be filtered.
     * Normalized hostname matching with strict subdomain boundary enforcement:
     * - "ad.doubleclick.net" matches "doubleclick.net" -> BLOCKED
     * - "doubleclick.net" matches "doubleclick.net" -> BLOCKED
     * - "notdoubleclick.net" does NOT match "doubleclick.net" -> NOT BLOCKED
     * - "example.com" does NOT match -> NOT BLOCKED
     */
    override fun isBlocked(host: String?): Boolean {
        if (!isEnabled || host.isNullOrBlank()) return false
        val normalized = normalizeHost(host) ?: return false

        // User allowlist takes precedence
        if (isHostInSet(normalized, allowlist)) {
            return false
        }

        // High-priority video ad servers strictly override
        if (isHostInSet(normalized, HARD_BLOCKED_DOMAINS)) {
            return true
        }

        // Dynamic declarative filter rules from EasyList
        return engine.isBlocked(normalized)
    }

    /**
     * Lock-free host extraction cache using ConcurrentHashMap for zero-contention on the
     * hot subresource path. Called hundreds of times per page from multiple threads concurrently.
     * Bounded at 256 entries — eviction is approximate (size check before put) which is safe
     * and avoids any locking. A sentinel String is used to cache null results without boxing.
     * Max 256 entries covers all unique hosts across a full browsing session with minimal GC.
     */
    private val HOST_CACHE_NULL = "\u0000" // sentinel: extractHostFromUrl() returned null
    private val hostExtractionCache = java.util.concurrent.ConcurrentHashMap<String, String>(256)

    /**
     * Extracts and normalizes the hostname directly from a URL string without relying on android.net.Uri.
     * Results are cached in a lock-free ConcurrentHashMap to avoid contention on the hot subresource path.
     */
    fun extractHostFromUrl(url: String?): String? {
        if (url.isNullOrBlank()) return null
        val cleanUrl = url.trim()
        // Fast lock-free cache lookup
        val cached = hostExtractionCache[cleanUrl]
        if (cached != null) return if (cached === HOST_CACHE_NULL) null else cached

        val result = UrlHandler.extractHostFromUrl(cleanUrl)
        // Bounded write: only cache if under limit (approximate, no lock needed)
        if (hostExtractionCache.size < 256) {
            hostExtractionCache.putIfAbsent(cleanUrl, result ?: HOST_CACHE_NULL)
        }
        return result
    }

    /**
     * Identifies whether a given URL is an ad redirect, popunder launch script,
     * or known tracking link that should be blocked from top-level navigation.
     */
    fun isRedirectOrPopupUrl(url: String?): Boolean {
        if (!isEnabled || url.isNullOrBlank()) return false
        val host = extractHostFromUrl(url) ?: ""
        if (FilterListAdBlockingEngine.isMediaOrStreamingResource(url, host)) {
            return false
        }
        val lower = url.lowercase()
        val qIdx = lower.indexOf('?')
        val pathOnly = if (qIdx >= 0) lower.substring(0, qIdx) else lower
        // Media segments (.ts) are handled by subresource interception, not the navigation redirect guard.
        if (pathOnly.endsWith(".ts")) {
            return false
        }

        // 1. Check known ad redirect / popunder paths & query params
        if (lower.contains("popunder") ||
            lower.contains("/pop.php") ||
            lower.contains("onclickperformance") ||
            lower.contains("onclickalgo") ||
            lower.contains("ad_type=pop") ||
            lower.contains("target=_blank&ad") ||
            lower.contains("propellerclick") ||
            lower.contains("/jump/next.php") ||
            lower.contains("/pagead/") ||
            lower.contains("/ads/vmap") ||
            lower.contains("/ads/vast") ||
            lower.contains("clicktag=") ||
            lower.contains("zoneid=") ||
            (lower.contains("track1=") && (lower.contains("pid=") || lower.contains("_pop"))) ||
            (lower.contains("pid=") && lower.contains("lp=")) ||
            (lower.contains("/cx/") && lower.contains("md=")) ||
            ((host.endsWith(".cfd") || host.endsWith(".cyou") || host.endsWith(".sbs")) &&
                (lower.contains("md=") || lower.contains("pmf=") || lower.contains("pmr=")))
        ) {
            return true
        }

        // 2. Check destination hostname against blocked ad/tracker domains
        if (host.isNotEmpty() && isBlocked(host)) {
            return true
        }

        return false
    }

    /**
     * Initializes filter settings and loads persisted allowlist from SharedPreferences.
     */
    override fun initialize(context: Context) {
        isEnabled = BrowserPreferences.isContentBlockerEnabled(context)
        allowlist.clear()
        allowlist.addAll(BrowserPreferences.getAllowlistedHosts(context))
        allowlist.addAll(BrowserPreferences.getDisabledShieldSites(context))
        engine.initialize(context)
    }

    override fun shouldIntercept(
        view: WebView?,
        request: WebResourceRequest?,
        documentUrl: String?
    ): WebResourceResponse? {
        return engine.shouldIntercept(view, request, documentUrl)
    }

    override fun shouldInterceptUrl(
        url: String?,
        documentUrl: String?
    ): WebResourceResponse? {
        return engine.shouldInterceptUrl(url, documentUrl)
    }

    override fun shouldBlockNavigation(url: String?): Boolean {
        return isRedirectOrPopupUrl(url) || engine.shouldBlockNavigation(url)
    }

    override fun getCosmeticCss(documentUrl: String): String {
        return engine.getCosmeticCss(documentUrl)
    }

    override fun applyCosmeticRules(view: WebView?, url: String?) {
        engine.applyCosmeticRules(view, url)
    }

    override fun getPageBlockedCount(): Int = engine.getPageBlockedCount()

    override fun getRecentBlockedHosts(): List<String> = engine.getRecentBlockedHosts()

    override fun resetPageBlockedCount() {
        engine.resetPageBlockedCount()
    }

    override fun allowlistHost(host: String, context: Context?) {
        normalizeHost(host)?.let {
            allowlist.add(it)
            engine.allowlistHost(it, context)
            context?.let { ctx -> BrowserPreferences.addAllowlistedHost(ctx, it) }
        }
    }

    override fun removeAllowlistedHost(host: String, context: Context?) {
        normalizeHost(host)?.let {
            allowlist.remove(it)
            engine.removeAllowlistedHost(it, context)
            context?.let { ctx -> BrowserPreferences.removeAllowlistedHost(ctx, it) }
        }
    }

    override fun clearAllowlist(context: Context?) {
        allowlist.clear()
        engine.clearAllowlist(context)
        context?.let { ctx -> BrowserPreferences.clearAllowlist(ctx) }
    }

    override fun isAllowlisted(host: String): Boolean {
        val normalized = normalizeHost(host) ?: return false
        if (isHostInSet(normalized, allowlist) || engine.isAllowlisted(normalized)) {
            return true
        }
        val registrable = UrlHandler.extractRegistrableDomain(normalized)
        return registrable.isNotBlank() &&
            registrable != normalized &&
            (allowlist.contains(registrable) || engine.isAllowlisted(registrable))
    }

    fun normalizeHost(rawHost: String?): String? = UrlHandler.normalizeHost(rawHost)

    /**
     * Checks if a host or any of its parent domain suffixes matches an entry in the given set.
     * Uses dot boundary parsing to guarantee no substring false positives.
     */
    fun isHostInSet(host: String, set: Set<String>): Boolean {
        if (set.contains(host)) return true

        var dotIndex = host.indexOf('.')
        while (dotIndex != -1 && dotIndex < host.length - 1) {
            val parentDomain = host.substring(dotIndex + 1)
            if (parentDomain.contains('.') && set.contains(parentDomain)) {
                return true
            }
            dotIndex = host.indexOf('.', dotIndex + 1)
        }
        return false
    }

    /**
     * Checks if a host or URL is explicitly hard-blocked.
     * Evaluates against high-priority video ad servers and VAST/VMAP video ad signatures
     * that strictly override exceptions.
     */
    fun isHardBlocked(host: String, url: String? = null): Boolean {
        if (host.isNotBlank()) {
            val normalized = normalizeHost(host)
            if (normalized != null && isHostInSet(normalized, HARD_BLOCKED_DOMAINS)) {
                return true
            }
        }
        if (url != null) {
            val urlHost = extractHostFromUrl(url)
            if (urlHost != null && isHostInSet(urlHost, HARD_BLOCKED_DOMAINS)) {
                return true
            }
            val lowerUrl = url.lowercase()
            if (lowerUrl.contains("/ads/vast") ||
                lowerUrl.contains("/ads/vmap") ||
                lowerUrl.contains("/api/stats/ads") ||
                lowerUrl.contains("/api/stats/atr") ||
                lowerUrl.contains("/pagead/") ||
                lowerUrl.contains("/ptracking") ||
                lowerUrl.contains("/get_midroll_info") ||
                lowerUrl.contains("/youtubei/v1/player/ad_break")
            ) {
                return true
            }
        }
        return false
    }

    /**
     * Identifies requests that should receive a noop JavaScript surrogate.
     */
    fun isNoopSurrogateCandidate(url: String, host: String): Boolean {
        val lowerUrl = url.lowercase()
        val lowerHost = host.lowercase()
        return lowerUrl.endsWith("/noop.js") ||
                lowerUrl.contains("gpt.js") ||
                lowerUrl.contains("adsbygoogle.js") ||
                (lowerHost.contains("google-analytics.com") && (lowerUrl.endsWith("/analytics.js") || lowerUrl.endsWith("/ga.js")))
    }

    const val EMPTY_M3U8 = "#EXTM3U\n#EXT-X-VERSION:3\n#EXT-X-TARGETDURATION:1\n#EXT-X-MEDIA-SEQUENCE:0\n#EXT-X-ENDLIST\n"
    const val EMPTY_HLS_AD_PLAYLIST = "#EXTM3U\n#EXT-X-VERSION:3\n#EXT-X-TARGETDURATION:1\n#EXT-X-MEDIA-SEQUENCE:0\n#EXT-X-ENDLIST\n"
    const val EMPTY_MPD = """<?xml version="1.0" encoding="UTF-8"?><MPD xmlns="urn:mpeg:dash:schema:mpd:2011" minBufferTime="PT0S" type="static" mediaPresentationDuration="PT0S"><Period duration="PT0S"/></MPD>"""
    const val EMPTY_VAST_XML = """<?xml version="1.0" encoding="UTF-8"?><VAST version="3.0"/>"""
    const val EMPTY_VMAP_XML = """<?xml version="1.0" encoding="UTF-8"?><vmap:VMAP xmlns:vmap="http://www.iab.net/videosuite/vmap" version="1.0"/>"""

    // Valid minimal 376-byte MPEG-TS stream (PAT + PMT) to cleanly satisfy Shaka Player & MSE transmuxers in <50ms without errors
    val MINIMAL_TS_BYTES: ByteArray = byteArrayOf(
        0x47, 0x40, 0x00, 0x10, 0x00, 0x00, 0xb0.toByte(), 0x0d,
        0x00, 0x01, 0xc1.toByte(), 0x00, 0x00, 0x00, 0x01, 0xe1.toByte(),
        0x00, 0xe8.toByte(), 0xf9.toByte(), 0x5e, 0x7d
    ) + ByteArray(167) { 0xff.toByte() } + byteArrayOf(
        0x47, 0x41, 0x00, 0x10, 0x00, 0x02, 0xb0.toByte(), 0x0d,
        0x00, 0x01, 0xc1.toByte(), 0x00, 0x00, 0xe1.toByte(), 0x00, 0xf0.toByte(),
        0x00, 0x65, 0xf5.toByte(), 0x1f, 0x37
    ) + ByteArray(167) { 0xff.toByte() }

    /**
     * Builds standard CORS and caching headers for synthesized responses.
     * When credentials mode is 'include' on modern Chromium WebView, Access-Control-Allow-Origin
     * must reflect the requesting origin rather than wildcard '*', and allow credentials.
     */
    fun buildResponseHeaders(
        mimeType: String? = null,
        requestOrigin: String? = null,
        maxAgeSeconds: Int = 86400
    ): Map<String, String> {
        val origin = if (!requestOrigin.isNullOrBlank() && requestOrigin != "null") requestOrigin else "*"
        val headers = mutableMapOf(
            "Access-Control-Allow-Origin" to origin,
            "Access-Control-Allow-Methods" to "GET, POST, OPTIONS, HEAD",
            "Access-Control-Allow-Headers" to "*",
            "Timing-Allow-Origin" to origin,
            "X-Content-Filtered-By" to "Veyra"
        )
        if (origin != "*") {
            headers["Access-Control-Allow-Credentials"] = "true"
        }
        if (mimeType != null) {
            headers["Content-Type"] = "$mimeType; charset=UTF-8"
        }
        if (maxAgeSeconds > 0) {
            headers["Cache-Control"] = "public, max-age=$maxAgeSeconds"
        }
        return headers
    }

    /**
     * Produces a clean HTTP 204 No Content response for blocked subresources.
     * Cancels network transfer cleanly without client-side network error popups.
     */
    fun createBlockedResponse(requestOrigin: String? = null): WebResourceResponse {
        val headers = buildResponseHeaders(requestOrigin = requestOrigin, maxAgeSeconds = 0)
        return WebResourceResponse(
            "text/plain",
            "UTF-8",
            204,
            "No Content",
            headers,
            ByteArrayInputStream(ByteArray(0))
        )
    }

    /**
     * Returns an empty 200 HTTP response with the specified MIME type.
     */
    fun createEmptyResponse(
        mimeType: String,
        statusCode: Int = 200,
        body: String = "",
        requestOrigin: String? = null
    ): WebResourceResponse {
        val headers = buildResponseHeaders(mimeType, requestOrigin)
        val bytes = body.toByteArray(Charsets.UTF_8)
        return WebResourceResponse(
            mimeType,
            "UTF-8",
            statusCode,
            if (statusCode == 200) "OK" else "No Content",
            headers,
            ByteArrayInputStream(bytes)
        )
    }

    /**
     * Returns an HTTP 200 response with raw bytes and the specified MIME type.
     */
    fun createEmptyBytesResponse(
        mimeType: String,
        bytes: ByteArray,
        requestOrigin: String? = null,
        statusCode: Int = 200,
        reasonPhrase: String = "OK"
    ): WebResourceResponse {
        val headers = buildResponseHeaders(mimeType, requestOrigin)
        return WebResourceResponse(
            mimeType,
            null,
            statusCode,
            reasonPhrase,
            headers,
            ByteArrayInputStream(bytes)
        )
    }

    /**
     * Returns a 1x1 transparent GIF response for image ad placements.
     */
    fun createEmptyImageResponse(requestOrigin: String? = null): WebResourceResponse {
        val headers = buildResponseHeaders("image/gif", requestOrigin)
        return WebResourceResponse(
            "image/gif",
            "UTF-8",
            200,
            "OK",
            headers,
            ByteArrayInputStream(EMPTY_GIF_BYTES)
        )
    }

    /**
     * Returns true if a blocked URL is a VAST/VMAP XML video ad-tag endpoint.
     * Excludes JS/CSS/JSON/image assets (e.g., `ima3.js`) so SDK surrogates stay intact.
     */
    fun isVastOrVmapXmlAdUrl(url: String): Boolean {
        val lower = url.lowercase()
        val pathOnly = ManifestFetchGuard.stripQueryAndFragment(lower)
        if (pathOnly.endsWith(".js") ||
            pathOnly.endsWith(".css") ||
            pathOnly.endsWith(".json") ||
            pathOnly.endsWith(".png") ||
            pathOnly.endsWith(".gif") ||
            pathOnly.endsWith(".jpg") ||
            pathOnly.endsWith(".jpeg") ||
            pathOnly.endsWith(".webp") ||
            pathOnly.endsWith(".m3u8") ||
            pathOnly.endsWith(".mpd") ||
            pathOnly.endsWith(".ts") ||
            pathOnly.endsWith(".m4s") ||
            pathOnly.endsWith(".mp4")
        ) {
            return false
        }
        return pathOnly.endsWith(".xml") ||
            lower.contains("/vast") ||
            lower.contains("/vmap") ||
            lower.contains("vast") ||
            lower.contains("vmap") ||
            lower.contains("adtag") ||
            lower.contains("gampad/ads") ||
            (lower.contains("pubads") && !pathOnly.endsWith(".html"))
    }

    fun isVmapUrl(url: String): Boolean = url.lowercase().contains("vmap")

    /**
     * Determines the synthesized HTTP status code for an ad request.
     */
    fun getSynthesizedResponseStatusCode(url: String, method: String? = "GET"): Int {
        val lowerUrl = url.lowercase()
        val lowerMethod = method?.uppercase() ?: "GET"

        // Video ad manifests, segments, and ad config/tag endpoints must return 200 with valid minimal data
        // to prevent player retry backoff and stalls.
        if (lowerUrl.contains(".m3u8") || lowerUrl.contains("/master.m3u8") || lowerUrl.contains(".mpd") ||
            lowerUrl.contains(".ts") || lowerUrl.contains(".m4s") || lowerUrl.contains(".mp4") ||
            lowerUrl.contains("hesads.akamaized.net") ||
            lowerUrl.contains("/sodar/") ||
            lowerUrl.contains("/pagead/") ||
            lowerUrl.contains("/youtubei/v1/player/ad_break") ||
            isVastOrVmapXmlAdUrl(lowerUrl) ||
            lowerUrl.contains("/settings") || lowerUrl.contains("/config")
        ) {
            return 200
        }

        if (lowerMethod == "POST" ||
            lowerUrl.contains("/beacon") ||
            lowerUrl.contains("/ping") ||
            lowerUrl.contains("/telemetry") ||
            lowerUrl.contains("/stats/") ||
            lowerUrl.contains("/log") ||
            lowerUrl.contains("/events") ||
            lowerUrl.contains("/action-impressions")
        ) {
            return 204
        }
        return 200
    }

    /**
     * Determines the synthesized MIME type for an ad request.
     */
    fun getSynthesizedResponseMimeType(url: String, method: String? = "GET"): String {
        val lowerUrl = url.lowercase()
        val lowerMethod = method?.uppercase() ?: "GET"

        if (lowerUrl.contains(".m3u8") || lowerUrl.contains("/master.m3u8") || lowerUrl.contains("/playlist.m3u8")) {
            return "application/vnd.apple.mpegurl"
        }

        if (lowerUrl.contains(".mpd") || lowerUrl.contains("/manifest.mpd")) {
            return "application/dash+xml"
        }

        if (lowerUrl.contains(".ts") || lowerUrl.contains("empty.ts")) {
            return "video/mp2t"
        }

        if (lowerUrl.contains(".m4s") || lowerUrl.contains(".mp4")) {
            return "video/mp4"
        }

        if (isVastOrVmapXmlAdUrl(lowerUrl)) {
            return "application/xml"
        }

        if (lowerMethod == "POST" ||
            lowerUrl.contains("/beacon") ||
            lowerUrl.contains("/ping") ||
            lowerUrl.contains("/telemetry") ||
            lowerUrl.contains("/stats/") ||
            lowerUrl.contains("/log") ||
            lowerUrl.contains("/events") ||
            lowerUrl.contains("/action-impressions")
        ) {
            return "text/plain"
        }

        val qIdx = lowerUrl.indexOf('?')
        val pathOnly = if (qIdx > 0) lowerUrl.substring(0, qIdx) else lowerUrl

        if (pathOnly.endsWith(".js") || lowerUrl.contains("/js/") || lowerUrl.contains("javascript") || lowerUrl.contains("adsbygoogle") || lowerUrl.contains("gpt.js")) {
            return "application/javascript"
        }

        if (pathOnly.endsWith(".png") || pathOnly.endsWith(".gif") || pathOnly.endsWith(".jpg") ||
            pathOnly.endsWith(".jpeg") || pathOnly.endsWith(".webp") || pathOnly.endsWith(".ico") ||
            lowerUrl.contains("/image") || lowerUrl.contains("/pixel")
        ) {
            return "image/gif"
        }

        if (pathOnly.endsWith(".css")) {
            return "text/css"
        }

        if (lowerUrl.endsWith(".json") || lowerUrl.contains("/json") || lowerUrl.contains("/settings") || lowerUrl.contains("/config")) {
            return "application/json"
        }

        return "text/plain"
    }

    /**
     * Synthesizes the correct response type (200 for scripts/images/css/json/video manifests, 204 for beacons)
     * with valid CORS headers to avoid breaking host page execution or throwing fetch CORS exceptions.
     */
    fun createSynthesizedBlockedResponse(
        url: String,
        method: String? = "GET",
        requestOrigin: String? = null
    ): WebResourceResponse {
        val lowerUrl = url.lowercase()

        // 1. Hotstar SSAI & video ad media segments (.ts / .m4s): return valid minimal chunk so Shaka completes in <50ms
        if (lowerUrl.contains(".ts") || lowerUrl.contains("empty.ts")) {
            return createEmptyBytesResponse("video/mp2t", MINIMAL_TS_BYTES, requestOrigin)
        }

        if (lowerUrl.contains(".m4s") || lowerUrl.contains(".mp4")) {
            return createEmptyResponse("video/mp4", 404, "", requestOrigin)
        }

        // 2. Video ad manifests (HLS / DASH): return valid 0.1s ended playlist to prevent parser failure and 404 retries
        if (lowerUrl.contains(".m3u8") || lowerUrl.contains("/master.m3u8") || lowerUrl.contains("/playlist.m3u8")) {
            return createEmptyResponse("application/vnd.apple.mpegurl", 200, EMPTY_HLS_AD_PLAYLIST, requestOrigin)
        }

        if (lowerUrl.contains(".mpd") || lowerUrl.contains("/manifest.mpd")) {
            return createEmptyResponse("application/dash+xml", 200, EMPTY_MPD, requestOrigin)
        }

        // 3. VAST / VMAP XML video ad tags: return clean empty XML with 0 ads
        if (isVastOrVmapXmlAdUrl(lowerUrl)) {
            val xml = if (isVmapUrl(lowerUrl)) EMPTY_VMAP_XML else EMPTY_VAST_XML
            return createEmptyResponse("application/xml", 200, xml, requestOrigin)
        }

        // 3b. YouTube TV ad_break & sodar / pagead beacons: return immediate 200 OK to avoid 10s videoplayfailed402 stalls
        if (lowerUrl.contains("/youtubei/v1/player/ad_break")) {
            return createEmptyBytesResponse("application/json", BLOCKED_JSON_BYTES, requestOrigin)
        }
        if (lowerUrl.contains("tpc.googlesyndication.com/sodar")) {
            return createEmptyBytesResponse("application/javascript", BLOCKED_JS_BYTES, requestOrigin)
        }
        if (lowerUrl.contains("/pagead/")) {
            val qIdx = lowerUrl.indexOf('?')
            val pathOnly = if (qIdx > 0) lowerUrl.substring(0, qIdx) else lowerUrl
            return if (pathOnly.endsWith(".js")) {
                createEmptyBytesResponse("application/javascript", BLOCKED_JS_BYTES, requestOrigin)
            } else {
                createEmptyBytesResponse("text/plain", EMPTY_BYTES, requestOrigin)
            }
        }

        // 4. Hotstar / JioHotstar / Conviva blocked endpoints: return 200 {} JSON so fetch().json() resolves immediately
        val parsedUri = try { android.net.Uri.parse(lowerUrl) } catch (_: Exception) { null }
        val host = parsedUri?.host.orEmpty()
        val path = parsedUri?.path.orEmpty()
        val isHotstarGroupHost = host == "hotstar.com" || host.endsWith(".hotstar.com") ||
            host == "jiohotstar.com" || host.endsWith(".jiohotstar.com") ||
            host == "conviva.com" || host.endsWith(".conviva.com")
        val isAssetExtension = path.endsWith(".js") || path.endsWith(".css") || path.endsWith(".gif")
        if (isHotstarGroupHost && !isAssetExtension) {
            return createEmptyBytesResponse("application/json", BLOCKED_JSON_BYTES, requestOrigin)
        }

        val statusCode = getSynthesizedResponseStatusCode(url, method)
        if (statusCode == 204) {
            return createEmptyBytesResponse("text/plain", EMPTY_BYTES, requestOrigin, statusCode = 204, reasonPhrase = "No Content")
        }

        val mimeType = getSynthesizedResponseMimeType(url, method)
        return when (mimeType) {
            "application/javascript" -> {
                val isAntiAdblockOrPopScript = lowerUrl.contains("jdadbl") ||
                    lowerUrl.contains("dnsads") ||
                    lowerUrl.contains("pop.js") ||
                    lowerUrl.contains("popunder") ||
                    lowerUrl.contains("new100") ||
                    lowerUrl.contains("tag.min.js") ||
                    lowerUrl.contains("fuckadblock") ||
                    lowerUrl.contains("blockadblock") ||
                    lowerUrl.contains("adblock")
                val bytes = if (isAntiAdblockOrPopScript) ANTI_ADBLOCK_DEFUSER_JS_BYTES else BLOCKED_JS_BYTES
                createEmptyBytesResponse("application/javascript", bytes, requestOrigin)
            }
            "text/css" -> createEmptyBytesResponse("text/css", BLOCKED_CSS_BYTES, requestOrigin)
            "application/json" -> createEmptyBytesResponse("application/json", BLOCKED_JSON_BYTES, requestOrigin)
            "image/gif" -> createEmptyImageResponse(requestOrigin)
            else -> createBlockedResponse(requestOrigin)
        }
    }

    const val DUMMY_IMA_JS = """
(function() {
    window.google = window.google || {};
    var ima = window.google.ima = window.google.ima || {};
    ima.AdDisplayContainer = function(container, video, customClickTracking) {
        this.initialize = function() {};
        this.destroy = function() {};
    };
    ima.ImaSdkSettings = function() {
        this.setVpaidMode = function() {};
        this.setLanguage = function() {};
        this.setAutoPlayAdBreaks = function() {};
        this.setPlayerType = function() {};
        this.setPlayerVersion = function() {};
    };
    ima.settings = new ima.ImaSdkSettings();
    ima.CompanionAdSelectionSettings = function() {};
    ima.AdsRenderingSettings = function() {};
    ima.AdsLoader = function(container) {
        var listeners = {};
        this.getSettings = function() { return ima.settings; };
        this.addEventListener = function(type, fn) {
            listeners[type] = listeners[type] || [];
            listeners[type].push(fn);
        };
        this.removeEventListener = function(type, fn) {
            if (!listeners[type]) return;
            var idx = listeners[type].indexOf(fn);
            if (idx !== -1) listeners[type].splice(idx, 1);
        };
        this.requestAds = function(req) {
            setTimeout(function() {
                var manager = new ima.AdsManager();
                var ev = {
                    getAdsManager: function() { return manager; },
                    getUserRequestContext: function() { return (req && req.userRequestContext) || {}; }
                };
                (listeners['adsManagerLoaded'] || []).forEach(function(fn) { try { fn(ev); } catch(e){} });
                (listeners['contentResumeRequested'] || []).forEach(function(fn) { try { fn(); } catch(e){} });
                (listeners['allAdsCompleted'] || []).forEach(function(fn) { try { fn(); } catch(e){} });
            }, 0);
        };
        this.destroy = function() {};
        this.contentComplete = function() {};
    };
    ima.AdsManager = function() {
        var listeners = {};
        this.addEventListener = function(type, fn) {
            listeners[type] = listeners[type] || [];
            listeners[type].push(fn);
        };
        this.removeEventListener = function(type, fn) {
            if (!listeners[type]) return;
            var idx = listeners[type].indexOf(fn);
            if (idx !== -1) listeners[type].splice(idx, 1);
        };
        this.init = function(w, h, mode) {};
        this.start = function() {
            setTimeout(function() {
                (listeners['contentResumeRequested'] || []).forEach(function(fn) { try { fn(); } catch(e){} });
                (listeners['allAdsCompleted'] || []).forEach(function(fn) { try { fn(); } catch(e){} });
                (listeners['complete'] || []).forEach(function(fn) { try { fn(); } catch(e){} });
            }, 0);
        };
        this.stop = function() {};
        this.destroy = function() {};
        this.resize = function(w, h, mode) {};
        this.pause = function() {};
        this.resume = function() {};
        this.discardAdBreak = function() {};
        this.getCuePoints = function() { return []; };
        this.getAdSkippableState = function() { return true; };
        this.skip = function() {};
        this.setVolume = function(v) {};
        this.getVolume = function() { return 1; };
        this.getCurrentAd = function() { return null; };
    };
    ima.AdsRequest = function() {
        this.adTagUrl = '';
        this.userRequestContext = {};
    };
    ima.ViewMode = { NORMAL: 'normal', FULLSCREEN: 'fullscreen' };
    ima.AdErrorEvent = { Type: { AD_ERROR: 'adError' } };
    ima.AdError = { Type: { AD_LOAD: 'adLoadError', AD_PLAY: 'adPlayError' }, ErrorCode: {} };
    ima.AdEvent = { Type: {
        ALL_ADS_COMPLETED: 'allAdsCompleted',
        CLICK: 'click',
        COMPLETE: 'complete',
        CONTENT_PAUSE_REQUESTED: 'contentPauseRequested',
        CONTENT_RESUME_REQUESTED: 'contentResumeRequested',
        FIRST_QUARTILE: 'firstQuartile',
        LOADED: 'loaded',
        MIDPOINT: 'midpoint',
        PAUSED: 'paused',
        RESUMED: 'resumed',
        SKIPPED: 'skipped',
        STARTED: 'started',
        THIRD_QUARTILE: 'thirdQuartile',
        AD_BUFFERING: 'adBuffering',
        AD_PROGRESS: 'adProgress',
        AD_CAN_PLAY: 'adCanPlay',
        AD_METADATA: 'adMetadata',
        AD_BREAK_READY: 'adBreakReady',
        DURATION_CHANGE: 'durationChange',
        VOLUME_CHANGED: 'volumeChanged',
        VOLUME_MUTED: 'volumeMuted'
    }};
})();
"""

    const val NOOP_JS = """
(function() {
    window.adsbygoogle = window.adsbygoogle || [];
    window.adsbygoogle.push = function() {};
    window.adsbygoogle.loaded = true;
    window.ga = window.ga || function() {};
    window.gtag = window.gtag || function() {};
    window.googletag = window.googletag || {
        cmd: [],
        apiReady: true,
        display: function() {},
        defineSlot: function() { return { addService: function() { return this; }, setTargeting: function() { return this; } }; },
        enableServices: function() {},
        pubads: function() {
            return {
                enableSingleRequest: function() {},
                setTargeting: function() {},
                refresh: function() {},
                addEventListener: function() {},
                clear: function() {}
            };
        }
    };
    if (Array.isArray(window.googletag.cmd)) {
        var fns = window.googletag.cmd.slice();
        window.googletag.cmd = { push: function(fn) { try { fn(); } catch(e){} } };
        fns.forEach(function(fn) { try { fn(); } catch(e){} });
    }
})();
"""

    fun getDummyImaScript(): String = DUMMY_IMA_JS
    fun getNoopJsScript(): String = NOOP_JS

    /**
     * Produces a lightweight, compliant dummy Google IMA (Interactive Media Ads) SDK surrogate.
     * Replaces imasdk.googleapis.com (ima3.js) so streaming video players (Hotstar, etc.)
     * receive an immediate "all ads completed" notification with 0 mid-roll cue points.
     * Prevents pre-roll and mid-roll commercial interruptions without stalling playback.
     */
    fun createDummyImaResponse(requestOrigin: String? = null): WebResourceResponse {
        val headers = buildResponseHeaders("application/javascript", requestOrigin)
        return WebResourceResponse(
            "application/javascript",
            "UTF-8",
            200,
            "OK",
            headers,
            ByteArrayInputStream(DUMMY_IMA_JS.toByteArray(Charsets.UTF_8))
        )
    }

    /**
     * Produces a noop JavaScript surrogate for ad frameworks (GPT, AdSense, Analytics)
     * so host page calls to window.adsbygoogle, window.googletag, etc. do not crash.
     */
    fun createNoopJsResponse(requestOrigin: String? = null): WebResourceResponse {
        val headers = buildResponseHeaders("application/javascript", requestOrigin)
        return WebResourceResponse(
            "application/javascript",
            "UTF-8",
            200,
            "OK",
            headers,
            ByteArrayInputStream(NOOP_JS.toByteArray(Charsets.UTF_8))
        )
    }
}

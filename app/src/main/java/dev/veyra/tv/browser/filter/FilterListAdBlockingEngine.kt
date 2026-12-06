package dev.veyra.tv.browser.filter

import android.content.Context
import android.net.Uri
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import dev.veyra.tv.browser.storage.BrowserPreferences
import java.io.BufferedReader
import java.io.InputStreamReader
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * High-performance, pure Kotlin filter-list ad blocking engine for Android TV.
 *
 * Capabilities:
 * - Parses standard EasyList & EasyPrivacy rules (domain filters, subresource options, exceptions, and cosmetic element hiding)
 * - Zero native dependencies (100% safe across all Android TV architectures: ARMv7 32-bit, ARM64, x86, 16KB page size)
 * - Safe asynchronous background rule loading with instant fallback to built-in domain filter
 * - Streaming OTT playback preservation (Hotstar, Netflix, Prime Video, YouTube) with Google IMA SDK surrogate
 * - Anti-popup, anti-redirect, and video ad auto-skip protections
 * - Cosmetic element-hiding CSS injection
 */
class FilterListAdBlockingEngine : AdBlockingEngine {

    companion object {
        private const val TAG = "FilterListAdBlock"
        private const val ASSET_FILTER_PATH = "filters/easylist_core.txt"

        private fun logInfo(msg: String) {
            try { android.util.Log.i(TAG, msg) } catch (_: Throwable) { }
        }

        private fun logWarn(msg: String) {
            try { android.util.Log.w(TAG, msg) } catch (_: Throwable) { }
        }

        private fun logError(msg: String, tr: Throwable? = null) {
            try { android.util.Log.e(TAG, msg, tr) } catch (_: Throwable) { }
        }

        /**
         * Critical domain, cosmetic, and URL substring filter rules pre-seeded synchronously
         * on cold start so that video ad requests early in page loading are never missed.
         */
        val ESSENTIAL_RULES = listOf(
            "||doubleclick.net^",
            "||googleads.g.doubleclick.net^",
            "||pubads.g.doubleclick.net^",
            "||pagead2.googlesyndication.com^",
            "||googlesyndication.com^",
            "||googleadservices.com^",
            "||adservice.google.com^",
            "youtube.com##.ytp-ad-module",
            "youtube.com##.ytp-ad-player-overlay",
            "youtube.com##.ytp-ad-overlay-container",
            "youtube.com##.video-ads",
            "youtube.com###player-ads",
            "youtube.com###masthead-ad",
            "youtube.com##ytd-ad-slot-renderer",
            "youtube.com##ytd-banner-promo-renderer",
            "youtube.com##ytd-in-feed-ad-layout-renderer",
            "youtube.com##.ytd-companion-slot-renderer",
            "youtube.com##.ytp-ad-skip-button-container",
            "/api/stats/ads",
            "/api/stats/atr",
            "/pagead/",
            "/ptracking",
            "/get_midroll_info"
        )

        /**
         * Identifies media streaming manifests, segment chunks, DRM licenses, and audio/video resources.
         * Ensures legitimate streaming data (.m3u8, .mpd, .m4s, .ts, .mp4, .webm, .m4a, .vtt, .srt, Range requests)
         * passes through cleanly without being intercepted or throttled, unless originated from an ad server.
         *
         * NOTE: `url` and `host` are assumed to already be lowercase on the hot subresource path
         * (the caller lowercases them once from request.url.toString()/host).
         */
        fun isMediaOrStreamingResource(url: String, host: String, request: WebResourceRequest? = null): Boolean {
            // Callers on the hot path already lowercase url/host; for cold callers (shouldInterceptUrl)
            // we still need to lowercase. Use startsWith/contains which are fast on existing strings.
            val lowerUrl = if (url.any { it.isUpperCase() }) url.lowercase() else url
            val lowerHost = if (host.any { it.isUpperCase() }) host.lowercase() else host

            // 1. googlevideo.com hosts real YouTube video streams BUT also delivers ad video segments.
            // Ad segments are identified by the presence of ad-tier markers in the URL query string.
            // Real video segments do NOT carry these parameters.
            if (lowerHost.endsWith("googlevideo.com") || lowerHost == "googlevideo.com" || lowerUrl.contains("googlevideo.com")) {
                // Block ad video segments from googlevideo.com using YouTube's own ad-tier URL markers:
                // - "ctier=A"/"ctier=L" = ad quality tier selector (absent from real video streams)
                // - "ati="             = ad tracking info
                // - "acr=ytad"         = YouTube ad request confirmation
                // - "source=ytads"/"source=youtube_ads" = explicit ad source parameter
                // - "ad_type="         = ad type selector used in VAST/IMA ad requests
                // - "&snap=1"          = YouTube Shorts ad snap parameter
                // - "ytAdServingContextAdInfo" = ad serving context (embedded in ad segment URLs)
                val isYouTubeAdSegment = lowerUrl.contains("ctier%3da") ||  // URL-encoded ctier=A
                        lowerUrl.contains("ctier%3dl") ||                    // URL-encoded ctier=L
                        lowerUrl.contains("ctier=a&") ||
                        lowerUrl.contains("ctier=l&") ||
                        lowerUrl.contains("&ati=") ||
                        lowerUrl.contains("?ati=") ||
                        lowerUrl.contains("acr=ytad") ||
                        lowerUrl.contains("source=ytads") ||
                        lowerUrl.contains("source=youtube_ads") ||
                        lowerUrl.contains("ad_type=") ||
                        lowerUrl.contains("&snap=1&") ||
                        lowerUrl.contains("ytadservingcontextadinfo")
                if (isYouTubeAdSegment) {
                    return false // Let this fall through to the ad blocker
                }
                return true // Real YouTube video stream — protect it
            }

            // 2. Explicit ad delivery subdomains, hard-blocked hosts, and ad endpoints are NEVER protected as media
            if (ContentBlocker.isHardBlocked(lowerHost, lowerUrl)) {
                return false
            }

            // 3. HTTP Range request header indicates media segment chunk streaming
            val isRangeRequest = request?.requestHeaders?.let { headers ->
                headers.keys.any { it.equals("Range", ignoreCase = true) }
            } ?: false

            return isRangeRequest ||
                    lowerUrl.contains(".m3u8") ||
                    lowerUrl.contains(".mpd") ||
                    lowerUrl.contains(".m4s") ||
                    lowerUrl.contains(".ts") ||
                    lowerUrl.contains(".mp4") ||
                    lowerUrl.contains(".webm") ||
                    lowerUrl.contains(".m4a") ||
                    lowerUrl.contains(".vtt") ||
                    lowerUrl.contains(".srt") ||
                    lowerUrl.contains("/pl/") ||
                    lowerUrl.contains("/playlist") ||
                    lowerUrl.contains("/manifest") ||
                    lowerUrl.contains("/hls/") ||
                    lowerUrl.contains("widevine") ||
                    lowerUrl.contains("license") ||
                    lowerUrl.contains("/drm/") ||
                    lowerUrl.contains("nflxvideo.net") ||
                    lowerHost.endsWith(".cdn.hotstar.com") ||
                    lowerHost.endsWith(".jiohotstar.com") ||
                    lowerHost.contains("cloudfront.net") ||
                    lowerHost.contains("fastly.net") ||
                    (lowerHost.contains("akamaized.net") && !lowerHost.contains("hesads")) ||
                    lowerHost.contains("boltdns.net")
        }
    }

    override var isEnabled: Boolean = true

    private val allowlist = ConcurrentHashMap.newKeySet<String>()
    private val blockedDomains = ConcurrentHashMap.newKeySet<String>()
    private val thirdPartyOnlyDomains = ConcurrentHashMap.newKeySet<String>()
    private val exceptionDomains = ConcurrentHashMap.newKeySet<String>()
    private val cosmeticSelectors = ConcurrentHashMap.newKeySet<String>()
    private val domainCosmeticSelectors = ConcurrentHashMap<String, MutableSet<String>>()
    /**
     * URL substring block patterns. Stored in a plain ArrayList under a read-write lock rather
     * than CopyOnWriteArrayList: COWAL creates an O(n) array copy on EVERY iteration (even reads)
     * which is expensive on the hot subresource path. Rules are only written once at startup;
     * reads (shouldIntercept) are vastly more frequent and benefit from zero-copy traversal.
     */
    @Volatile private var urlSubstrings: List<String> = emptyList()
    private val urlSubstringsLock = java.util.concurrent.locks.ReentrantReadWriteLock()

    private val isInitialized = AtomicBoolean(false)

    /** Per-host cosmetic CSS cache: cleared when rules are reloaded. Avoids rebuilding full CSS on every navigation. */
    private val cosmeticCssCache = ConcurrentHashMap<String, String>()
    private val requestsBlockedCounter = java.util.concurrent.atomic.AtomicInteger(0)

    fun getRequestsBlockedCount(): Int = requestsBlockedCounter.get()

    fun getBlockedDomains(): Set<String> = java.util.Collections.unmodifiableSet(blockedDomains)

    private fun recordBlockedRequest(
        url: String,
        method: String? = "GET",
        requestOrigin: String? = null
    ): WebResourceResponse {
        val total = requestsBlockedCounter.incrementAndGet()
        try {
            android.util.Log.i("VeyraCounters", "requests_blocked: $total ($url)")
        } catch (_: Throwable) {}
        return ContentBlocker.createSynthesizedBlockedResponse(url, method, requestOrigin)
    }

    // JVM test bootstrap: when running unit tests on a development machine (not on Android device),
    // load filter rules directly from the filesystem so tests that instantiate FilterListAdBlockingEngine()
    // get a populated rule set without needing an Android Context. On device, file.exists() is always false
    // (assets aren't on the filesystem), so this is a no-op in production — zero cost beyond two File
    // object allocations which are immediately GC'd. The production path is initialize(context).
    init {
        // Pre-seed critical rules synchronously (< 0.05ms) so filtering is active immediately on cold start
        val initialSubstrings = mutableListOf<String>()
        for (rule in ESSENTIAL_RULES) {
            parseRule(rule, initialSubstrings)
        }
        urlSubstringsLock.writeLock().lock()
        try {
            urlSubstrings = initialSubstrings
        } finally {
            urlSubstringsLock.writeLock().unlock()
        }

        try {
            val testAssetFile = java.io.File("app/src/main/assets/filters/easylist_core.txt").takeIf { it.exists() }
                ?: java.io.File("src/main/assets/filters/easylist_core.txt").takeIf { it.exists() }
            testAssetFile?.inputStream()?.use { stream ->
                loadRules(stream)
            }
        } catch (_: Throwable) {}
    }

    override fun initialize(context: Context) {
        val appContext = context.applicationContext
        isEnabled = BrowserPreferences.isContentBlockerEnabled(appContext)
        allowlist.clear()
        allowlist.addAll(BrowserPreferences.getAllowlistedHosts(appContext))

        if (isInitialized.compareAndSet(false, true)) {
            // Asynchronously load filter rules in background so cold app startup on Android TV is instantaneous
            Thread({
                try {
                    loadRulesFromAssets(appContext)
                } catch (t: Throwable) {
                    logError("Failed to load filter rules from assets: ${t.message}", t)
                }
            }, "AdBlockRuleLoader").apply {
                isDaemon = true
                priority = Thread.NORM_PRIORITY - 1
                start()
            }
        }
    }

    fun loadRules(inputStream: java.io.InputStream) {
        // Invalidate the per-host CSS cache whenever rules are reloaded
        cosmeticCssCache.clear()
        // Collect substring rules into a temporary list then publish atomically to avoid
        // readers seeing a partially-populated list during rule load.
        // Pre-seed with essential rules so they are never lost on reload
        val newSubstrings = mutableListOf<String>()
        for (rule in ESSENTIAL_RULES) {
            parseRule(rule, newSubstrings)
        }
        BufferedReader(InputStreamReader(inputStream, Charsets.UTF_8)).use { reader ->
            var line: String?
            var ruleCount = 0
            while (reader.readLine().also { line = it } != null) {
                val trimmed = line?.trim() ?: continue
                if (trimmed.isEmpty() || trimmed.startsWith("!") || trimmed.startsWith("[")) {
                    continue
                }
                parseRule(trimmed, newSubstrings)
                ruleCount++
            }
            logInfo("Loaded and parsed $ruleCount filter rules from stream")
        }
        // Publish the complete substring list atomically under the write lock
        urlSubstringsLock.writeLock().lock()
        try { urlSubstrings = newSubstrings } finally { urlSubstringsLock.writeLock().unlock() }
    }

    private fun loadRulesFromAssets(context: Context) {
        val assetManager = context.assets
        try {
            assetManager.open(ASSET_FILTER_PATH).use { inputStream ->
                loadRules(inputStream)
            }
        } catch (t: Throwable) {
            logWarn("Could not open $ASSET_FILTER_PATH, keeping default rule set: ${t.message}")
        }
    }

    /**
     * Parses an ABP / EasyList standard rule string.
     * Supports:
     * - Cosmetic element hiding: ##selector and domain##selector
     * - Exception rules: @@||domain^
     * - Domain blocking: ||domain^ with $third-party option awareness
     * - Substring patterns
     *
     * @param substringAccumulator When non-null, substring rules are appended to this list
     *   instead of `urlSubstrings` (used during bulk rule loading for atomic publish).
     */
    fun parseRule(rawRule: String, substringAccumulator: MutableList<String>? = null) {
        val rule = rawRule.trim()
        if (rule.isEmpty() || rule.startsWith("!") || rule.startsWith("[")) return

        // 1. Cosmetic Element Hiding Rule (##selector or domain##selector)
        val cosmeticIndex = rule.indexOf("##")
        if (cosmeticIndex != -1) {
            val domainPart = rule.substring(0, cosmeticIndex).trim()
            val selector = rule.substring(cosmeticIndex + 2).trim()
            if (selector.isNotEmpty()) {
                if (domainPart.isEmpty()) {
                    cosmeticSelectors.add(selector)
                } else {
                    for (domain in domainPart.split(",")) {
                        val d = domain.trim().lowercase()
                        if (d.isNotEmpty()) {
                            domainCosmeticSelectors.computeIfAbsent(d) { ConcurrentHashMap.newKeySet() }.add(selector)
                        }
                    }
                }
            }
            return
        }

        // 2. Exception Rule (@@||domain^ or @@rule)
        if (rule.startsWith("@@")) {
            val unblockRule = rule.substring(2)
            val dollarIdx = unblockRule.indexOf('$')
            val optionsStr = if (dollarIdx != -1) unblockRule.substring(dollarIdx + 1).lowercase() else ""
            val options = optionsStr.split(',').map { it.trim() }.toSet()

            // If the rule is for top-level document or badfilter, it MUST NOT exempt subresources!
            if (options.contains("document") || options.contains("doc") || options.contains("badfilter")) {
                return
            }

            if (unblockRule.startsWith("||")) {
                val endIdx = unblockRule.indexOf('^').let {
                    if (it == -1) (if (dollarIdx != -1) dollarIdx else -1) else it
                }
                val domain = (if (endIdx != -1) unblockRule.substring(2, endIdx) else (if (dollarIdx != -1) unblockRule.substring(2, dollarIdx) else unblockRule.substring(2))).trim().lowercase()
                if (domain.isNotEmpty()) {
                    exceptionDomains.add(domain)
                }
            }
            return
        }

        // 3. Domain blocking rule (||domain.com^ options)
        if (rule.startsWith("||")) {
            val isThirdParty = rule.contains("${'$'}third-party")
            val endIdx = rule.indexOf('^').let { if (it == -1) rule.indexOf('$') else it }
            val domain = (if (endIdx != -1) rule.substring(2, endIdx) else rule.substring(2)).trim().lowercase()
            if (domain.isNotEmpty()) {
                if (isThirdParty) {
                    thirdPartyOnlyDomains.add(domain)
                }
                blockedDomains.add(domain)
            }
            return
        }

        // 4. Substring rule (e.g. /ads/vast)
        if (rule.length > 3 && !rule.contains(" ")) {
            if (substringAccumulator != null) {
                substringAccumulator.add(rule)
            } else {
                // Single-rule addition outside bulk load: publish atomically
                urlSubstringsLock.writeLock().lock()
                try {
                    urlSubstrings = urlSubstrings + rule
                } finally {
                    urlSubstringsLock.writeLock().unlock()
                }
            }
        }
    }

    override fun shouldIntercept(
        view: WebView?,
        request: WebResourceRequest?,
        documentUrl: String?
    ): WebResourceResponse? {
        if (!isEnabled || request == null || request.isForMainFrame) {
            return null
        }

        val requestUrl = request.url?.toString() ?: return null
        val requestHost = request.url?.host?.lowercase() ?: ""  // lowercased once here; passed as-is to isMediaOrStreamingResource
        val requestMethod = request.method ?: "GET"
        val mainUrl = documentUrl ?: ""

        val requestOrigin = request.requestHeaders?.get("Origin")
            ?: request.requestHeaders?.get("origin")
            ?: documentUrl?.let { docUrl ->
                ContentBlocker.extractHostFromUrl(docUrl)?.let { "https://$it" }
            }

        // 1. Google IMA SDK (ima3.js): return compliant dummy SDK surrogate for uninterrupted OTT playback
        if (requestUrl.contains("imasdk.googleapis.com") || requestUrl.contains("/ima3.js")) {
            return ContentBlocker.createDummyImaResponse(requestOrigin)
        }

        // 2. Noop script surrogates (gpt.js, adsbygoogle.js, analytics.js)
        if (ContentBlocker.isNoopSurrogateCandidate(requestUrl, requestHost)) {
            return ContentBlocker.createNoopJsResponse(requestOrigin)
        }

        // 3. User allowlisted hosts bypass filtering
        if (requestHost.isNotBlank() && isAllowlisted(requestHost)) {
            return null
        }

        // 4. Hard-block list strictly overrides all exceptions and regular rules
        if (ContentBlocker.isHardBlocked(requestHost, requestUrl)) {
            return recordBlockedRequest(requestUrl, requestMethod, requestOrigin)
        }

        // 5. Exception rules (excluding $document) bypass filtering
        if (isExceptionDomain(requestHost)) {
            return null
        }

        // 6. Protect essential streaming and media resources (including googlevideo.com and byte-range chunk requests)
        if (isOttStreamingResource(requestUrl, requestHost, mainUrl, request)) {
            return null
        }

        // 7. Match against blocked domains
        if (isDomainBlocked(requestHost, mainUrl)) {
            return recordBlockedRequest(requestUrl, requestMethod, requestOrigin)
        }

        // 8. Match against URL filter substrings
        if (matchesUrlRules(requestUrl)) {
            return recordBlockedRequest(requestUrl, requestMethod, requestOrigin)
        }

        return null
    }

    override fun shouldInterceptUrl(
        url: String?,
        documentUrl: String?
    ): WebResourceResponse? {
        if (!isEnabled || url.isNullOrBlank()) return null

        val requestOrigin = documentUrl?.let { docUrl ->
            ContentBlocker.extractHostFromUrl(docUrl)?.let { "https://$it" }
        }

        if (url.contains("imasdk.googleapis.com") || url.contains("/ima3.js")) {
            return ContentBlocker.createDummyImaResponse(requestOrigin)
        }

        val host = ContentBlocker.extractHostFromUrl(url) ?: ""

        if (ContentBlocker.isNoopSurrogateCandidate(url, host)) {
            return ContentBlocker.createNoopJsResponse(requestOrigin)
        }

        if (host.isNotBlank() && isAllowlisted(host)) {
            return null
        }

        if (ContentBlocker.isHardBlocked(host, url)) {
            return recordBlockedRequest(url, "GET", requestOrigin)
        }

        if (isExceptionDomain(host)) {
            return null
        }

        val mainUrl = documentUrl ?: url
        if (isDomainBlocked(host, mainUrl) || matchesUrlRules(url)) {
            return recordBlockedRequest(url, "GET", requestOrigin)
        }

        if (isOttStreamingResource(url, host, mainUrl)) {
            return null
        }

        return null
    }

    internal fun isExceptionDomain(host: String): Boolean {
        if (host.isBlank() || exceptionDomains.isEmpty()) return false
        val normalized = ContentBlocker.normalizeHost(host) ?: return false
        return ContentBlocker.isHostInSet(normalized, exceptionDomains)
    }

    private fun isDomainBlocked(host: String, documentUrl: String? = null): Boolean {
        if (host.isBlank()) return false
        val normalized = ContentBlocker.normalizeHost(host) ?: return false
        if (thirdPartyOnlyDomains.isNotEmpty() && ContentBlocker.isHostInSet(normalized, thirdPartyOnlyDomains)) {
            if (!isThirdParty(normalized, documentUrl)) {
                return false
            }
        }
        return ContentBlocker.isHostInSet(normalized, blockedDomains)
    }

    fun isThirdParty(requestHost: String, documentUrl: String?): Boolean {
        if (documentUrl.isNullOrBlank()) return true
        val docHost = ContentBlocker.extractHostFromUrl(documentUrl) ?: return true
        if (requestHost.equals(docHost, ignoreCase = true)) return false
        val reqStart = rootDomainStartIndex(requestHost)
        val docStart = rootDomainStartIndex(docHost)
        val reqLen = requestHost.length - reqStart
        val docLen = docHost.length - docStart
        if (reqLen == docLen && reqLen > 0 &&
            requestHost.regionMatches(reqStart, docHost, docStart, reqLen, ignoreCase = true)
        ) {
            return false
        }
        return true
    }

    private fun rootDomainStartIndex(host: String): Int {
        val lastDot = host.lastIndexOf('.')
        if (lastDot <= 0) return 0
        val secondLastDot = host.lastIndexOf('.', lastDot - 1)
        return if (secondLastDot >= 0) secondLastDot + 1 else 0
    }

    private fun matchesUrlRules(url: String): Boolean {
        // Read the volatile snapshot under the read lock — zero-copy, safe for concurrent reads.
        val patterns = urlSubstringsLock.readLock().let { lock ->
            lock.lock()
            try { urlSubstrings } finally { lock.unlock() }
        }
        if (patterns.isEmpty()) return false
        for (pattern in patterns) {
            if (url.contains(pattern, ignoreCase = true)) {
                return true
            }
        }
        return false
    }

    private fun isOttStreamingResource(url: String, host: String, documentUrl: String, request: WebResourceRequest? = null): Boolean {
        // Protect DRM licenses, subtitles, media segments, and byte-range streams across CDNs
        return isMediaOrStreamingResource(url, host, request)
    }

    override fun shouldBlockNavigation(url: String?): Boolean {
        if (!isEnabled || url.isNullOrBlank()) return false
        return ContentBlocker.isRedirectOrPopupUrl(url)
    }

    override fun isBlocked(host: String?): Boolean {
        if (!isEnabled || host.isNullOrBlank()) return false
        val normalized = ContentBlocker.normalizeHost(host) ?: return false

        if (isAllowlisted(normalized)) {
            return false
        }

        return isDomainBlocked(normalized)
    }

    override fun isAllowlisted(host: String): Boolean {
        val normalized = ContentBlocker.normalizeHost(host) ?: return false
        return ContentBlocker.isHostInSet(normalized, allowlist)
    }

    override fun allowlistHost(host: String, context: Context?) {
        ContentBlocker.normalizeHost(host)?.let {
            allowlist.add(it)
            context?.let { ctx -> BrowserPreferences.addAllowlistedHost(ctx, it) }
        }
    }

    override fun removeAllowlistedHost(host: String, context: Context?) {
        ContentBlocker.normalizeHost(host)?.let {
            allowlist.remove(it)
            context?.let { ctx -> BrowserPreferences.removeAllowlistedHost(ctx, it) }
        }
    }

    override fun clearAllowlist(context: Context?) {
        allowlist.clear()
        context?.let { ctx -> BrowserPreferences.clearAllowlist(ctx) }
    }

    override fun getCosmeticCss(documentUrl: String): String {
        val host = ContentBlocker.extractHostFromUrl(documentUrl)?.lowercase() ?: ""
        // Return cached result for this host to avoid rebuilding the full CSS selector string on every page event
        cosmeticCssCache[host]?.let { return it }

        val selectors = mutableListOf<String>()

        if (cosmeticSelectors.isNotEmpty()) {
            selectors.addAll(cosmeticSelectors)
        }

        if (host.isNotEmpty()) {
            domainCosmeticSelectors[host]?.let { selectors.addAll(it) }
            var dotIdx = host.indexOf('.')
            while (dotIdx != -1 && dotIdx < host.length - 1) {
                val parentDomain = host.substring(dotIdx + 1)
                domainCosmeticSelectors[parentDomain]?.let { selectors.addAll(it) }
                dotIdx = host.indexOf('.', dotIdx + 1)
            }
        }

        if (selectors.isEmpty()) {
            cosmeticCssCache[host] = ""
            return ""
        }

        val css = selectors.joinToString(", ") + """ {
            display: none !important;
            visibility: hidden !important;
            pointer-events: none !important;
            width: 0 !important;
            height: 0 !important;
            max-height: 0 !important;
            max-width: 0 !important;
            opacity: 0 !important;
        }"""
        cosmeticCssCache[host] = css
        return css
    }

    override fun applyCosmeticRules(view: WebView?, url: String?) {
        if (!isEnabled || view == null || url.isNullOrBlank()) return
        val css = getCosmeticCss(url)
        // Skip JS evaluation entirely when there are no cosmetic rules for this host
        if (css.isBlank()) return
        val escapedCss = css.replace("`", "\\`").replace("\\", "\\\\")
        val js = """
            (function() {
                try {
                    var styleId = 'veyra-adblock-cosmetic';
                    var existing = document.getElementById(styleId);
                    if (!existing) {
                        var style = document.createElement('style');
                        style.id = styleId;
                        style.type = 'text/css';
                        style.appendChild(document.createTextNode(`$escapedCss`));
                        (document.head || document.documentElement).appendChild(style);
                    }
                } catch(e) {}
            })();
        """.trimIndent()
        view.evaluateJavascript(js, null)
    }
}

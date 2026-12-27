package dev.veyra.tv.browser.filter

import android.content.Context
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import dev.veyra.tv.browser.navigation.UrlHandler
import dev.veyra.tv.browser.storage.BrowserPreferences
import java.io.BufferedReader
import java.io.File
import java.io.InputStream
import java.io.InputStreamReader
import java.util.LinkedHashMap
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * High-performance, pure Kotlin filter-list ad blocking engine for Android TV.
 *
 * Capabilities:
 * - Parses EasyList / EasyPrivacy / AdGuard / uBO rules into a compact, immutable [RuleIndex]
 * - Context-aware evaluation using Referer, Sec-Fetch-Dest, Sec-Fetch-Site, Accept, and eTLD+1
 * - Supports $third-party, $first-party, $script, $subdocument, $xmlhttprequest, $image, $stylesheet,
 *   $font, $media, @@ exceptions, and #@# cosmetic exceptions
 * - Bounded 512-entry LRU cache to minimize GC churn on 1–2 GB RAM TV devices
 * - Streaming OTT playback preservation (including .key AES-128 keys) with Google IMA SDK surrogate
 * - Per-site (eTLD+1) Shield bypass & domain-scoped cosmetic filtering
 */
class FilterListAdBlockingEngine : AdBlockingEngine {

    companion object {
        private const val TAG = "FilterListAdBlock"
        private const val ASSET_FILTER_PATH = "filters/easylist_core.txt"

        const val MAX_NETWORK_RULES = 30_000
        const val MAX_GLOBAL_COSMETIC = 550
        const val MAX_DOMAIN_COSMETIC = 100
        const val MAX_URL_SUBSTRINGS = 2_000
        const val MAX_RECENT_BLOCKED_HOSTS = 15
        private const val LRU_CACHE_SIZE = 512

        // Packed rule bitmask flags (bits 0..20 hold ResourceType.filterOption)
        private const val FLAG_THIRD_PARTY = 1 shl 22
        private const val FLAG_FIRST_PARTY = 1 shl 23
        private const val FLAG_UNCONDITIONAL = 1 shl 24
        private const val FLAG_HAS_TYPE_FILTER = 1 shl 25

        private val TYPE_MASK =
            ResourceType.SCRIPT.filterOption or
                ResourceType.IMAGE.filterOption or
                ResourceType.CSS.filterOption or
                ResourceType.XMLHTTPREQUEST.filterOption or
                ResourceType.SUBDOCUMENT.filterOption or
                ResourceType.FONT.filterOption or
                ResourceType.MEDIA.filterOption

        private val UNSUPPORTED_MODIFIERS = setOf(
            "popup", "popunder", "generichide", "genericblock", "elemhide", "ehide", "ghide",
            "shide", "specifichide", "csp", "redirect", "redirect-rule", "rewrite", "replace",
            "removeparam", "header", "permissions", "inline-script", "inline-font", "ping",
            "websocket", "webrtc", "object", "object-subrequest", "other", "all"
        )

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
            "youtube.com##.ytp-ad-survey-player-overlay",
            "youtube.com##.ytp-ad-survey-questions",
            "youtube.com##.ytp-ad-survey-interstitial",
            "youtube.com##ytlr-survey-renderer",
            "youtube.com##ytlr-ad-survey-renderer",
            "youtube.com##ytlr-in-video-ad-survey-renderer",
            "youtube.com###movie_player [class*=\"survey\"]",
            "youtube.com##.html5-video-player [class*=\"survey\"]",
            "youtube.com##.ytp-ad-player-overlay [class*=\"survey\"]",
            "youtube.com##ytlr-player-overlay-renderer [class*=\"survey\"]",
            "youtube.com##ytlr-ad-overlay-renderer [class*=\"survey\"]",
            "youtube.com##ytd-survey-renderer",
            "/api/stats/ads",
            "/api/stats/atr",
            "/pagead/",
            "/ptracking",
            "/get_midroll_info",
            // Essential TV cookie-banner & app-download annoyance selectors
            "##.fc-consent-root",
            "##.qc-cmp2-container",
            "###onetrust-consent-sdk",
            "###onetrust-banner-sdk",
            "###CybotCookiebotDialog",
            "###cookie-law-info-bar",
            "##.cc-window",
            "##.smartbanner",
            "##[class*=\"app-download-banner\"]",
            "##[class*=\"download-app-banner\"]"
        )

        private fun hasProceduralCosmeticSyntax(rule: String): Boolean {
            val lower = rule.lowercase()
            return rule.contains("#%#") ||
                rule.contains("#?#") ||
                rule.contains("##+js") ||
                rule.contains("#\$#") ||
                rule.contains("#\$?#") ||
                lower.contains(":has-text(") ||
                lower.contains(":xpath(") ||
                lower.contains(":style(") ||
                lower.contains(":matches-css(")
        }

        /**
         * Returns true if a trimmed filter line is supported and worth keeping in compact cache files.
         * Used both by [FilterListUpdater] during stream-stripping and by [RuleIndexBuilder].
         */
        fun isSupportedRuleLine(rawLine: String): Boolean {
            val rule = rawLine.trim()
            if (rule.isEmpty() || rule.startsWith("!") || rule.startsWith("[")) return false
            // Skip procedural/scriptlet cosmetic rules (not executed in pure CSS engine)
            if (hasProceduralCosmeticSyntax(rule)) {
                return false
            }
            if (rule.contains("##") || rule.contains("#@#")) {
                return true
            }
            if (rule.startsWith("@@")) {
                val body = rule.substring(2)
                if (!body.startsWith("||")) return false
                val dollarIdx = body.indexOf('$')
                if (dollarIdx != -1) {
                    val opts = body.substring(dollarIdx + 1).lowercase()
                    if (opts.contains("document") || opts.contains("doc") || opts.contains("badfilter")) {
                        return false
                    }
                }
                return true
            }
            if (rule.startsWith("||")) {
                val dollarIdx = rule.indexOf('$')
                if (dollarIdx != -1) {
                    val optStr = rule.substring(dollarIdx + 1).lowercase()
                    val parsed = parseOptionsMask(optStr)
                    if (parsed == -1) return false
                }
                return true
            }
            return rule.length > 3 && !rule.contains(" ") && !rule.startsWith("/") && !rule.contains("=")
                || (rule.length > 4 && rule.startsWith("/") && !rule.contains(" ") && !rule.endsWith("/"))
        }

        /**
         * Parses ABP/EasyList option tokens into a packed bitmask.
         * Returns -1 if the rule carries unsupported/document/badfilter modifiers that must be skipped.
         */
        internal fun parseOptionsMask(optionsStr: String): Int {
            if (optionsStr.isBlank()) return FLAG_UNCONDITIONAL
            var mask = 0
            val parts = optionsStr.split(',')
            for (rawPart in parts) {
                val part = rawPart.trim().lowercase()
                if (part.isEmpty()) continue
                // Skip rules with modifiers we do not execute so we never over-block
                val key = part.substringBefore('=').removePrefix("~")
                if (key == "document" || key == "doc" || key == "badfilter") return -1
                if (key == "domain") continue // domain-scoped network rules skipped unless handled separately
                if (UNSUPPORTED_MODIFIERS.contains(key)) return -1

                when (part) {
                    "third-party", "3p" -> mask = mask or FLAG_THIRD_PARTY
                    "~third-party", "first-party", "1p" -> mask = mask or FLAG_FIRST_PARTY
                    "script" -> mask = mask or FLAG_HAS_TYPE_FILTER or ResourceType.SCRIPT.filterOption
                    "subdocument", "iframe", "frame" -> mask = mask or FLAG_HAS_TYPE_FILTER or ResourceType.SUBDOCUMENT.filterOption
                    "xmlhttprequest", "xhr", "fetch" -> mask = mask or FLAG_HAS_TYPE_FILTER or ResourceType.XMLHTTPREQUEST.filterOption
                    "image", "img" -> mask = mask or FLAG_HAS_TYPE_FILTER or ResourceType.IMAGE.filterOption
                    "stylesheet", "css" -> mask = mask or FLAG_HAS_TYPE_FILTER or ResourceType.CSS.filterOption
                    "font" -> mask = mask or FLAG_HAS_TYPE_FILTER or ResourceType.FONT.filterOption
                    "media" -> mask = mask or FLAG_HAS_TYPE_FILTER or ResourceType.MEDIA.filterOption
                    "important" -> { /* accepted; treated normally */ }
                    else -> {
                        if (part.startsWith("~")) {
                            // Negated unsupported/type option — conservatively ignore rule if no positive match
                            continue
                        }
                        // Unknown modifier: skip rather than risk breaking sites
                        return -1
                    }
                }
            }
            if (mask == 0) return FLAG_UNCONDITIONAL
            return mask
        }

        private fun matchesMask(mask: Int, isThirdParty: Boolean, resourceType: ResourceType): Boolean {
            if ((mask and FLAG_UNCONDITIONAL) != 0) return true
            val wants3p = (mask and FLAG_THIRD_PARTY) != 0
            val wants1p = (mask and FLAG_FIRST_PARTY) != 0
            if (wants3p && !wants1p && !isThirdParty) return false
            if (wants1p && !wants3p && isThirdParty) return false
            if ((mask and FLAG_HAS_TYPE_FILTER) != 0) {
                val allowedTypes = mask and TYPE_MASK
                // When resourceType is UNKNOWN (e.g. legacy string overload), do not falsely match
                // strictly type-scoped rules like $script or $subdocument.
                if (resourceType == ResourceType.UNKNOWN) return false
                if ((allowedTypes and resourceType.filterOption) == 0) return false
            }
            return true
        }

        /**
         * Identifies media streaming manifests, segment chunks, AES-128 keys, DRM licenses, and audio/video resources.
         * Ensures legitimate streaming data (.m3u8, .mpd, .m4s, .ts, .mp4, .webm, .m4a, .vtt, .srt, .key, Range requests)
         * passes through cleanly without being intercepted or throttled, unless originated from an ad server.
         */
        fun isMediaOrStreamingResource(url: String, host: String, request: WebResourceRequest? = null): Boolean {
            val lowerUrl = if (url.any { it.isUpperCase() }) url.lowercase() else url
            val lowerHost = if (host.any { it.isUpperCase() }) host.lowercase() else host

            // 1. googlevideo.com hosts real YouTube video streams BUT also delivers ad video segments.
            if (lowerHost.endsWith("googlevideo.com") || lowerHost == "googlevideo.com" || lowerUrl.contains("googlevideo.com")) {
                val isYouTubeAdSegment = lowerUrl.contains("ctier%3da") ||
                    lowerUrl.contains("ctier%3dl") ||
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
                return !isYouTubeAdSegment
            }

            // 2. Explicit ad delivery subdomains, hard-blocked hosts, and ad endpoints are NEVER protected as media
            if (lowerHost.contains("hesads") || ContentBlocker.isHardBlocked(lowerHost, lowerUrl)) {
                return false
            }

            // 3. HTTP Range request header indicates media segment chunk streaming
            val isRangeRequest = request?.requestHeaders?.let { headers ->
                headers.keys.any { it.equals("Range", ignoreCase = true) }
            } ?: false
            if (isRangeRequest) return true

            val qIdx = lowerUrl.indexOf('?')
            val pathEnd = if (qIdx >= 0) qIdx else lowerUrl.length
            val hashIdx = lowerUrl.indexOf('#')
            val effectiveEnd = if (hashIdx in 0 until pathEnd) hashIdx else pathEnd
            val pathOnly = lowerUrl.substring(0, effectiveEnd)

            return pathOnly.endsWith(".key") ||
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

    /**
     * Compact immutable snapshot of compiled filter rules. Swapped atomically via @Volatile.
     */
    internal class RuleIndex(
        val blockedDomains: HashSet<String>,
        val conditionalDomains: HashMap<String, Int>,
        val exceptionDomains: HashMap<String, Int>,
        val urlSubstrings: Array<String>,
        val cosmeticSelectors: Array<String>,
        val domainCosmeticSelectors: Map<String, Array<String>>,
        val domainCosmeticExceptions: Map<String, Set<String>>
    ) {
        val totalNetworkRules: Int
            get() = blockedDomains.size + conditionalDomains.size + exceptionDomains.size + urlSubstrings.size

        fun lookupDomainMask(host: String, map: HashMap<String, Int>): Int {
            map[host]?.let { return it }
            var dotIdx = host.indexOf('.')
            while (dotIdx != -1 && dotIdx < host.length - 1) {
                val parent = host.substring(dotIdx + 1)
                if (parent.contains('.')) {
                    map[parent]?.let { return it }
                }
                dotIdx = host.indexOf('.', dotIdx + 1)
            }
            return 0
        }

        fun matchesBlockedHost(host: String, isThirdParty: Boolean, resourceType: ResourceType): Boolean {
            if (isHostInHashSet(host, blockedDomains)) return true
            if (conditionalDomains.isEmpty()) return false
            val mask = lookupDomainMask(host, conditionalDomains)
            if (mask != 0 && matchesMask(mask, isThirdParty, resourceType)) return true
            return false
        }

        fun matchesExceptionHost(host: String, isThirdParty: Boolean, resourceType: ResourceType): Boolean {
            if (exceptionDomains.isEmpty()) return false
            val mask = lookupDomainMask(host, exceptionDomains)
            if (mask != 0 && matchesMask(mask, isThirdParty, resourceType)) return true
            return false
        }

        private fun isHostInHashSet(host: String, set: HashSet<String>): Boolean {
            if (set.isEmpty()) return false
            if (set.contains(host)) return true
            var dotIdx = host.indexOf('.')
            while (dotIdx != -1 && dotIdx < host.length - 1) {
                val parent = host.substring(dotIdx + 1)
                if (parent.contains('.') && set.contains(parent)) return true
                dotIdx = host.indexOf('.', dotIdx + 1)
            }
            return false
        }
    }

    private class RuleIndexBuilder {
        val blockedDomains = HashSet<String>(512)
        val conditionalDomains = HashMap<String, Int>(512)
        val exceptionDomains = HashMap<String, Int>(64)
        val urlSubstrings = LinkedHashSet<String>(128)
        val cosmeticSelectors = LinkedHashSet<String>(256)
        val domainCosmeticSelectors = HashMap<String, LinkedHashSet<String>>(64)
        val domainCosmeticExceptions = HashMap<String, HashSet<String>>(16)

        private var networkRuleCount = 0

        fun addRule(rawRule: String): Boolean {
            val rule = rawRule.trim()
            if (rule.isEmpty() || rule.startsWith("!") || rule.startsWith("[")) return false
            if (hasProceduralCosmeticSyntax(rule)) {
                return false
            }

            // 1. Cosmetic exception (domain#@#selector)
            val cosmeticExIdx = rule.indexOf("#@#")
            if (cosmeticExIdx != -1) {
                val domainPart = rule.substring(0, cosmeticExIdx).trim()
                val selector = rule.substring(cosmeticExIdx + 3).trim()
                if (selector.isNotEmpty() && domainPart.isNotEmpty()) {
                    for (rawDomain in domainPart.split(',')) {
                        val d = rawDomain.trim().lowercase()
                        if (d.isNotEmpty()) {
                            domainCosmeticExceptions.getOrPut(d) { HashSet() }.add(selector)
                        }
                    }
                }
                return true
            }

            // 2. Cosmetic element hiding (##selector or domain##selector)
            val cosmeticIdx = rule.indexOf("##")
            if (cosmeticIdx != -1) {
                val domainPart = rule.substring(0, cosmeticIdx).trim()
                val selector = rule.substring(cosmeticIdx + 2).trim()
                if (selector.isNotEmpty()) {
                    if (domainPart.isEmpty()) {
                        if (cosmeticSelectors.size < MAX_GLOBAL_COSMETIC) {
                            cosmeticSelectors.add(selector)
                            return true
                        }
                    } else {
                        for (rawDomain in domainPart.split(',')) {
                            val d = rawDomain.trim().lowercase()
                            if (d.isEmpty() || d.startsWith("~")) continue
                            val set = domainCosmeticSelectors.getOrPut(d) { LinkedHashSet() }
                            if (set.size < MAX_DOMAIN_COSMETIC) {
                                set.add(selector)
                            }
                        }
                        return true
                    }
                }
                return false
            }

            if (networkRuleCount >= MAX_NETWORK_RULES) return false

            val isException = rule.startsWith("@@")

            // Protect verified Prime Video /cdp/getVideoAds rewrite from upstream hard-blocks
            if (!isException && isProtectedPrimeVideoEndpointRule(rule)) {
                return false
            }

            // 3. Exception rule (@@||domain^$options)
            if (isException) {
                val unblockRule = rule.substring(2)
                if (!unblockRule.startsWith("||")) return false
                val dollarIdx = unblockRule.indexOf('$')
                val optStr = if (dollarIdx != -1) unblockRule.substring(dollarIdx + 1) else ""
                val mask = parseOptionsMask(optStr)
                if (mask == -1) return false

                val caretIdx = unblockRule.indexOf('^')
                val endIdx = when {
                    caretIdx != -1 && dollarIdx != -1 -> minOf(caretIdx, dollarIdx)
                    caretIdx != -1 -> caretIdx
                    dollarIdx != -1 -> dollarIdx
                    else -> unblockRule.length
                }
                val domain = unblockRule.substring(2, endIdx).trim().lowercase()
                if (domain.isNotEmpty() && !domain.contains('/')) {
                    val prev = exceptionDomains[domain] ?: 0
                    exceptionDomains[domain] = prev or mask
                    networkRuleCount++
                    return true
                }
                return false
            }

            // 4. Domain blocking rule (||domain.com^$options)
            if (rule.startsWith("||")) {
                val dollarIdx = rule.indexOf('$')
                val optStr = if (dollarIdx != -1) rule.substring(dollarIdx + 1) else ""
                val mask = parseOptionsMask(optStr)
                if (mask == -1) return false

                val caretIdx = rule.indexOf('^')
                val endIdx = when {
                    caretIdx != -1 && dollarIdx != -1 -> minOf(caretIdx, dollarIdx)
                    caretIdx != -1 -> caretIdx
                    dollarIdx != -1 -> dollarIdx
                    else -> rule.length
                }
                val domainPart = rule.substring(2, endIdx).trim().lowercase()
                if (domainPart.isEmpty()) return false

                // If path suffix is attached (e.g. ||example.com/ads/), treat as substring rule
                if (domainPart.contains('/')) {
                    if (urlSubstrings.size < MAX_URL_SUBSTRINGS) {
                        urlSubstrings.add(domainPart)
                        networkRuleCount++
                        return true
                    }
                    return false
                }

                if ((mask and FLAG_UNCONDITIONAL) != 0) {
                    blockedDomains.add(domainPart)
                    conditionalDomains.remove(domainPart)
                } else if (!blockedDomains.contains(domainPart)) {
                    val prev = conditionalDomains[domainPart] ?: 0
                    conditionalDomains[domainPart] = prev or mask
                }
                networkRuleCount++
                return true
            }

            // 5. Targeted URL substring rule (e.g. /ads/vast)
            if (rule.length > 3 && !rule.contains(' ') && urlSubstrings.size < MAX_URL_SUBSTRINGS) {
                urlSubstrings.add(rule.lowercase())
                networkRuleCount++
                return true
            }
            return false
        }

        private fun isProtectedPrimeVideoEndpointRule(rule: String): Boolean {
            if (rule.contains("getVideoAds", ignoreCase = true)) return true
            return rule.contains("cdp/", ignoreCase = true) &&
                (rule.contains("primevideo", ignoreCase = true) || rule.contains("amazon", ignoreCase = true))
        }

        fun build(): RuleIndex {
            val domainCss = HashMap<String, Array<String>>(domainCosmeticSelectors.size)
            for ((k, v) in domainCosmeticSelectors) {
                domainCss[k] = v.toTypedArray()
            }
            return RuleIndex(
                blockedDomains = blockedDomains,
                conditionalDomains = conditionalDomains,
                exceptionDomains = exceptionDomains,
                urlSubstrings = urlSubstrings.toTypedArray(),
                cosmeticSelectors = cosmeticSelectors.toTypedArray(),
                domainCosmeticSelectors = domainCss,
                domainCosmeticExceptions = domainCosmeticExceptions
            )
        }
    }

    @Volatile
    private var _isEnabled: Boolean = true

    override var isEnabled: Boolean
        get() = _isEnabled
        set(value) {
            if (_isEnabled != value) {
                _isEnabled = value
                clearCaches()
            }
        }

    private val allowlist = ConcurrentHashMap.newKeySet<String>()

    @Volatile
    private var ruleIndex: RuleIndex

    private val isInitialized = AtomicBoolean(false)
    private val cosmeticCssCache = ConcurrentHashMap<String, String>()
    private val decisionCacheLock = Any()
    private val decisionCache = object : LinkedHashMap<String, Boolean>(LRU_CACHE_SIZE, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Boolean>?): Boolean {
            return size > LRU_CACHE_SIZE
        }
    }
    private val requestsBlockedCounter = AtomicInteger(0)
    private val pageBlockedCounter = AtomicInteger(0)
    private val recentBlockedHostsLock = Any()
    private val recentBlockedHosts = LinkedHashSet<String>(MAX_RECENT_BLOCKED_HOSTS + 1)

    override fun getPageBlockedCount(): Int = pageBlockedCounter.get()

    override fun getRecentBlockedHosts(): List<String> {
        return synchronized(recentBlockedHostsLock) {
            if (recentBlockedHosts.isEmpty()) emptyList() else recentBlockedHosts.toList().asReversed()
        }
    }

    override fun resetPageBlockedCount() {
        pageBlockedCounter.set(0)
        synchronized(recentBlockedHostsLock) {
            recentBlockedHosts.clear()
        }
    }

    private fun recordBlockedHost(rawHost: String?, url: String) {
        val host = ContentBlocker.normalizeHost(rawHost?.takeIf { it.isNotBlank() } ?: ContentBlocker.extractHostFromUrl(url))
            ?: return
        synchronized(recentBlockedHostsLock) {
            recentBlockedHosts.remove(host)
            recentBlockedHosts.add(host)
            while (recentBlockedHosts.size > MAX_RECENT_BLOCKED_HOSTS) {
                val it = recentBlockedHosts.iterator()
                if (it.hasNext()) {
                    it.next()
                    it.remove()
                } else {
                    break
                }
            }
        }
    }

    private fun clearCaches() {
        cosmeticCssCache.clear()
        synchronized(decisionCacheLock) {
            decisionCache.clear()
        }
    }

    fun getBlockedDomains(): Set<String> {
        val idx = ruleIndex
        return HashSet<String>(idx.blockedDomains.size + idx.conditionalDomains.size).apply {
            addAll(idx.blockedDomains)
            addAll(idx.conditionalDomains.keys)
        }
    }

    fun getCompiledRuleCount(): Int = ruleIndex.totalNetworkRules

    private fun recordBlockedRequest(
        url: String,
        method: String? = "GET",
        requestOrigin: String? = null,
        requestHost: String? = null
    ): WebResourceResponse {
        val total = requestsBlockedCounter.incrementAndGet()
        pageBlockedCounter.incrementAndGet()
        recordBlockedHost(requestHost, url)
        try {
            val host = requestHost?.takeIf { it.isNotBlank() }?.let { UrlHandler.normalizeHost(it) }
                ?: UrlHandler.extractHostForLog(url)
            android.util.Log.i("VeyraCounters", "requests_blocked: $total ($host)")
        } catch (_: Throwable) {}
        return ContentBlocker.createSynthesizedBlockedResponse(url, method, requestOrigin)
    }

    init {
        val builder = RuleIndexBuilder()
        for (rule in ESSENTIAL_RULES) {
            builder.addRule(rule)
        }
        ruleIndex = builder.build()

        // JVM unit-test bootstrap (no-op on Android devices where assets aren't on filesystem)
        try {
            val testAssetFile = File("app/src/main/assets/filters/easylist_core.txt").takeIf { it.exists() }
                ?: File("src/main/assets/filters/easylist_core.txt").takeIf { it.exists() }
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
        allowlist.addAll(BrowserPreferences.getDisabledShieldSites(appContext))
        clearCaches()

        if (isInitialized.compareAndSet(false, true)) {
            Thread({
                try {
                    reloadAllSources(appContext)
                } catch (t: Throwable) {
                    logError("Failed to load filter rules: ${t.message}", t)
                }
                try {
                    FilterListUpdater.refreshIfDue(
                        appContext,
                        onScriptletsUpdated = { OttScriptletEngine.invalidate(appContext) },
                        onAnyUpdated = { reloadAllSources(appContext) }
                    )
                } catch (t: Throwable) {
                    logWarn("Filter list background update skipped: ${t.message}")
                }
            }, "AdBlockRuleLoader").apply {
                isDaemon = true
                priority = Thread.NORM_PRIORITY - 1
                start()
            }
        }
    }

    fun reloadRulesAsync(context: Context) {
        val appContext = context.applicationContext
        Thread({
            try {
                reloadAllSources(appContext)
            } catch (t: Throwable) {
                logWarn("Background filter reload failed: ${t.message}")
            }
        }, "AdBlockRuleReload").apply {
            isDaemon = true
            priority = Thread.NORM_PRIORITY - 1
            start()
        }
    }

    private fun reloadAllSources(context: Context) {
        val cachedFiles = FilterListUpdater.getCachedRuleFiles(context)
        val filtersDir = File(context.filesDir, "filters")
        val assetLength = try {
            context.assets.openFd(ASSET_FILTER_PATH).use { it.length }
        } catch (_: Throwable) {
            try {
                context.assets.open(ASSET_FILTER_PATH).use { it.available().toLong() }
            } catch (_: Throwable) {
                -1L
            }
        }
        val fingerprint = RuleIndexSnapshot.buildFingerprint(
            essentialRules = ESSENTIAL_RULES,
            assetLength = assetLength,
            cachedRuleFiles = cachedFiles
        )
        val snapFile = RuleIndexSnapshot.snapshotFile(filtersDir)
        RuleIndexSnapshot.loadIfValid(snapFile, fingerprint)?.let { loaded ->
            ruleIndex = loaded
            clearCaches()
            logInfo("Loaded ${loaded.totalNetworkRules} network rules from binary snapshot")
            return
        }

        val builder = RuleIndexBuilder()
        for (rule in ESSENTIAL_RULES) {
            builder.addRule(rule)
        }
        var totalLines = 0
        try {
            context.assets.open(ASSET_FILTER_PATH).use { stream ->
                totalLines += appendStreamToBuilder(stream, builder)
            }
        } catch (t: Throwable) {
            logWarn("Could not open $ASSET_FILTER_PATH: ${t.message}")
        }
        for (cachedFile in cachedFiles) {
            try {
                cachedFile.inputStream().use { stream ->
                    totalLines += appendStreamToBuilder(stream, builder)
                }
            } catch (t: Throwable) {
                logWarn("Could not read cached filter ${cachedFile.name}: ${t.message}")
            }
        }
        val compiled = builder.build()
        ruleIndex = compiled
        clearCaches()
        val saved = RuleIndexSnapshot.save(snapFile, fingerprint, compiled)
        logInfo("Compiled ${compiled.totalNetworkRules} network rules from $totalLines lines (snapshotSaved=$saved)")
    }

    private fun appendStreamToBuilder(inputStream: InputStream, builder: RuleIndexBuilder): Int {
        var ruleCount = 0
        BufferedReader(InputStreamReader(inputStream, Charsets.UTF_8)).use { reader ->
            var line: String?
            while (reader.readLine().also { line = it } != null) {
                val trimmed = line?.trim() ?: continue
                if (trimmed.isEmpty() || trimmed.startsWith("!") || trimmed.startsWith("[")) {
                    continue
                }
                if (builder.addRule(trimmed)) {
                    ruleCount++
                }
            }
        }
        return ruleCount
    }

    fun loadRules(inputStream: InputStream) {
        val builder = RuleIndexBuilder()
        for (rule in ESSENTIAL_RULES) {
            builder.addRule(rule)
        }
        val count = appendStreamToBuilder(inputStream, builder)
        ruleIndex = builder.build()
        clearCaches()
        logInfo("Loaded and compiled $count filter rules from stream")
    }

    /**
     * Parses and merges a single ABP/EasyList rule into the active [RuleIndex].
     * Primarily used by JVM unit tests and dynamic runtime additions.
     */
    @Synchronized
    fun parseRule(rawRule: String, @Suppress("UNUSED_PARAMETER") substringAccumulator: MutableList<String>? = null) {
        val cur = ruleIndex
        val builder = RuleIndexBuilder()
        builder.blockedDomains.addAll(cur.blockedDomains)
        builder.conditionalDomains.putAll(cur.conditionalDomains)
        builder.exceptionDomains.putAll(cur.exceptionDomains)
        builder.urlSubstrings.addAll(cur.urlSubstrings)
        builder.cosmeticSelectors.addAll(cur.cosmeticSelectors)
        for ((k, v) in cur.domainCosmeticSelectors) {
            builder.domainCosmeticSelectors[k] = LinkedHashSet(v.toList())
        }
        for ((k, v) in cur.domainCosmeticExceptions) {
            builder.domainCosmeticExceptions[k] = HashSet(v)
        }
        if (builder.addRule(rawRule)) {
            ruleIndex = builder.build()
            clearCaches()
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
        val requestHost = request.url?.host?.lowercase() ?: ""
        val requestMethod = request.method ?: "GET"
        val headers = request.requestHeaders
        val requestOrigin = ResourceType.findHeaderIgnoreCase(headers, "Origin")
            ?: documentUrl?.let { docUrl ->
                ContentBlocker.extractHostFromUrl(docUrl)?.let { "https://$it" }
            }

        val decision = shouldBlockSubresource(
            url = requestUrl,
            requestHost = requestHost,
            documentUrl = documentUrl,
            headers = headers,
            request = request
        )
        return when (decision) {
            InterceptDecision.DUMMY_IMA -> ContentBlocker.createDummyImaResponse(requestOrigin)
            InterceptDecision.NOOP_JS -> ContentBlocker.createNoopJsResponse(requestOrigin)
            InterceptDecision.BLOCK -> recordBlockedRequest(requestUrl, requestMethod, requestOrigin, requestHost)
            InterceptDecision.ALLOW -> null
        }
    }

    override fun shouldInterceptUrl(
        url: String?,
        documentUrl: String?
    ): WebResourceResponse? {
        if (!isEnabled || url.isNullOrBlank()) return null

        val requestHost = ContentBlocker.extractHostFromUrl(url) ?: ""
        val requestOrigin = documentUrl?.let { docUrl ->
            ContentBlocker.extractHostFromUrl(docUrl)?.let { "https://$it" }
        }

        val decision = shouldBlockSubresource(
            url = url,
            requestHost = requestHost,
            documentUrl = documentUrl,
            headers = null,
            request = null
        )
        return when (decision) {
            InterceptDecision.DUMMY_IMA -> ContentBlocker.createDummyImaResponse(requestOrigin)
            InterceptDecision.NOOP_JS -> ContentBlocker.createNoopJsResponse(requestOrigin)
            InterceptDecision.BLOCK -> recordBlockedRequest(url, "GET", requestOrigin, requestHost)
            InterceptDecision.ALLOW -> null
        }
    }

    internal enum class InterceptDecision { ALLOW, BLOCK, DUMMY_IMA, NOOP_JS }

    /**
     * Pure-Kotlin context-aware subresource decision engine.
     * Evaluates Referer, Sec-Fetch-Dest, Sec-Fetch-Site, Accept, eTLD+1, per-site Shield bypass,
     * streaming media immunity, hard-block overrides, @@ exceptions, and LRU cache.
     */
    internal fun shouldBlockSubresource(
        url: String,
        requestHost: String,
        documentUrl: String?,
        headers: Map<String, String>?,
        request: WebResourceRequest? = null
    ): InterceptDecision {
        if (!isEnabled || url.isBlank()) return InterceptDecision.ALLOW

        // Resolve effective page URL (documentUrl -> Referer -> Origin)
        val effectiveDocUrl = documentUrl?.takeIf { it.isNotBlank() }
            ?: ResourceType.findHeaderIgnoreCase(headers, "Referer")?.takeIf { it.isNotBlank() }
            ?: ResourceType.findHeaderIgnoreCase(headers, "Origin")?.takeIf { it.isNotBlank() }
        val docHost = ContentBlocker.extractHostFromUrl(effectiveDocUrl)

        // Per-site Shield bypass: if the page's eTLD+1 is allowlisted, allow everything on this page
        if (!docHost.isNullOrBlank() && isAllowlisted(docHost)) {
            return InterceptDecision.ALLOW
        }

        // 1. Google IMA SDK surrogate
        if (url.contains("imasdk.googleapis.com") || url.contains("/ima3.js")) {
            return InterceptDecision.DUMMY_IMA
        }

        // 2. Noop script surrogates (gpt.js, adsbygoogle.js, analytics.js)
        if (ContentBlocker.isNoopSurrogateCandidate(url, requestHost)) {
            return InterceptDecision.NOOP_JS
        }

        // 3. Direct request host allowlist bypass
        if (requestHost.isNotBlank() && isAllowlisted(requestHost)) {
            return InterceptDecision.ALLOW
        }

        // 4. Hard-block list strictly overrides filter-list @@ exceptions
        if (ContentBlocker.isHardBlocked(requestHost, url)) {
            return InterceptDecision.BLOCK
        }

        // 5. Determine third-party status & ResourceType from headers/path
        val secFetchSite = ResourceType.findHeaderIgnoreCase(headers, "Sec-Fetch-Site")?.lowercase()?.trim()
        val isThirdParty = when (secFetchSite) {
            "cross-site" -> true
            "same-origin", "same-site" -> false
            else -> isThirdParty(requestHost, effectiveDocUrl)
        }
        val resourceType = ResourceType.fromHeaders(url, headers)
        val idx = ruleIndex

        // 6. Exception rules (@@||domain^$options, excluding $document/$badfilter)
        if (requestHost.isNotBlank() && idx.matchesExceptionHost(requestHost, isThirdParty, resourceType)) {
            return InterceptDecision.ALLOW
        }

        // 7. Protect streaming media & DRM (.m3u8, .mpd, .ts, .m4s, .mp4, .webm, .vtt, .key, widevine, Range)
        if (isMediaOrStreamingResource(url, requestHost, request)) {
            return InterceptDecision.ALLOW
        }

        // 8. Bounded LRU cache lookup for domain + context decision
        if (requestHost.isNotBlank()) {
            val docDomain = UrlHandler.extractRegistrableDomain(docHost)
            val cacheKey = "$requestHost|$docDomain|${resourceType.ordinal}|${if (isThirdParty) 1 else 0}"
            val cached = synchronized(decisionCacheLock) { decisionCache[cacheKey] }
            if (cached == true) {
                return InterceptDecision.BLOCK
            }
            if (cached == null) {
                val blockedByDomain = idx.matchesBlockedHost(requestHost, isThirdParty, resourceType)
                synchronized(decisionCacheLock) {
                    decisionCache[cacheKey] = blockedByDomain
                }
                if (blockedByDomain) return InterceptDecision.BLOCK
            }
        }

        // 9. URL substring filter rules (checked only when domain did not block)
        if (matchesUrlRules(url, idx)) {
            return InterceptDecision.BLOCK
        }

        return InterceptDecision.ALLOW
    }

    internal fun isExceptionDomain(host: String): Boolean {
        if (host.isBlank()) return false
        val normalized = ContentBlocker.normalizeHost(host) ?: return false
        return ruleIndex.lookupDomainMask(normalized, ruleIndex.exceptionDomains) != 0
    }

    private fun isDomainBlocked(
        host: String,
        documentUrl: String? = null,
        resourceType: ResourceType = ResourceType.UNKNOWN
    ): Boolean {
        if (host.isBlank()) return false
        val normalized = ContentBlocker.normalizeHost(host) ?: return false
        val thirdParty = isThirdParty(normalized, documentUrl)
        return ruleIndex.matchesBlockedHost(normalized, thirdParty, resourceType)
    }

    fun isThirdParty(requestHost: String, documentUrl: String?): Boolean {
        if (documentUrl.isNullOrBlank()) return true
        val docHost = ContentBlocker.extractHostFromUrl(documentUrl) ?: return true
        if (requestHost.equals(docHost, ignoreCase = true)) return false
        val reqDomain = UrlHandler.extractRegistrableDomain(requestHost)
        val docDomain = UrlHandler.extractRegistrableDomain(docHost)
        if (reqDomain.isNotEmpty() && reqDomain.equals(docDomain, ignoreCase = true)) {
            return false
        }
        return true
    }

    private fun matchesUrlRules(url: String, idx: RuleIndex = ruleIndex): Boolean {
        val patterns = idx.urlSubstrings
        if (patterns.isEmpty()) return false
        val lower = if (url.any { it.isUpperCase() }) url.lowercase() else url
        for (pattern in patterns) {
            if (lower.contains(pattern)) {
                return true
            }
        }
        return false
    }

    override fun shouldBlockNavigation(url: String?): Boolean {
        if (!isEnabled || url.isNullOrBlank()) return false
        if (ContentBlocker.isRedirectOrPopupUrl(url)) return true
        val host = ContentBlocker.extractHostFromUrl(url) ?: return false
        if (isAllowlisted(host) || isMediaOrStreamingResource(url, host)) return false
        if (isDomainBlocked(host, documentUrl = null, resourceType = ResourceType.UNKNOWN)) return true
        return matchesUrlRules(url)
    }

    override fun isBlocked(host: String?): Boolean {
        if (!isEnabled || host.isNullOrBlank()) return false
        val normalized = ContentBlocker.normalizeHost(host) ?: return false
        if (isAllowlisted(normalized)) return false
        return ruleIndex.blockedDomains.contains(normalized) ||
            ruleIndex.matchesBlockedHost(normalized, isThirdParty = true, resourceType = ResourceType.UNKNOWN)
    }

    override fun isAllowlisted(host: String): Boolean {
        val normalized = ContentBlocker.normalizeHost(host) ?: return false
        if (ContentBlocker.isHostInSet(normalized, allowlist)) return true
        val registrable = UrlHandler.extractRegistrableDomain(normalized)
        return registrable.isNotBlank() && registrable != normalized && allowlist.contains(registrable)
    }

    override fun allowlistHost(host: String, context: Context?) {
        ContentBlocker.normalizeHost(host)?.let {
            allowlist.add(it)
            clearCaches()
            context?.let { ctx -> BrowserPreferences.addAllowlistedHost(ctx, it) }
        }
    }

    override fun removeAllowlistedHost(host: String, context: Context?) {
        ContentBlocker.normalizeHost(host)?.let {
            allowlist.remove(it)
            clearCaches()
            context?.let { ctx -> BrowserPreferences.removeAllowlistedHost(ctx, it) }
        }
    }

    override fun clearAllowlist(context: Context?) {
        allowlist.clear()
        clearCaches()
        context?.let { ctx -> BrowserPreferences.clearAllowlist(ctx) }
    }

    override fun getCosmeticCss(documentUrl: String): String {
        val host = ContentBlocker.extractHostFromUrl(documentUrl)?.lowercase() ?: ""
        if (host.isNotEmpty() && isAllowlisted(host)) {
            return ""
        }
        cosmeticCssCache[host]?.let { return it }

        val idx = ruleIndex
        val excluded = if (host.isNotEmpty()) collectCosmeticExceptions(host, idx) else emptySet()
        val selectors = LinkedHashSet<String>(idx.cosmeticSelectors.size + 16)

        for (sel in idx.cosmeticSelectors) {
            if (!excluded.contains(sel)) selectors.add(sel)
        }

        if (host.isNotEmpty()) {
            idx.domainCosmeticSelectors[host]?.forEach { sel ->
                if (!excluded.contains(sel)) selectors.add(sel)
            }
            var dotIdx = host.indexOf('.')
            while (dotIdx != -1 && dotIdx < host.length - 1) {
                val parentDomain = host.substring(dotIdx + 1)
                idx.domainCosmeticSelectors[parentDomain]?.forEach { sel ->
                    if (!excluded.contains(sel)) selectors.add(sel)
                }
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

    private fun collectCosmeticExceptions(host: String, idx: RuleIndex): Set<String> {
        if (idx.domainCosmeticExceptions.isEmpty()) return emptySet()
        val out = HashSet<String>()
        idx.domainCosmeticExceptions[host]?.let { out.addAll(it) }
        var dotIdx = host.indexOf('.')
        while (dotIdx != -1 && dotIdx < host.length - 1) {
            val parent = host.substring(dotIdx + 1)
            idx.domainCosmeticExceptions[parent]?.let { out.addAll(it) }
            dotIdx = host.indexOf('.', dotIdx + 1)
        }
        return out
    }

    override fun applyCosmeticRules(view: WebView?, url: String?) {
        if (!isEnabled || view == null || url.isNullOrBlank()) return
        if (!isShieldActiveForUrl(url)) return
        val css = getCosmeticCss(url)
        if (css.isNotBlank()) {
            val escapedCss = css.replace("\\", "\\\\").replace("`", "\\`")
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
        val customSelectors = try {
            BrowserPreferences.getCustomCosmeticRules(view.context, url)
        } catch (_: Throwable) {
            emptyList()
        }
        if (customSelectors.isNotEmpty()) {
            applyCustomCosmeticSelectors(view, customSelectors)
        }
    }

    fun applyCustomCosmeticSelectors(view: WebView?, selectors: List<String>) {
        if (view == null || selectors.isEmpty()) return
        val safeSelectors = selectors.mapNotNull { BrowserPreferences.sanitizeCssSelector(it) }
        if (safeSelectors.isEmpty()) return
        val css = safeSelectors.joinToString(", ") +
            " { display: none !important; visibility: hidden !important; pointer-events: none !important; }"
        val escapedCss = css.replace("\\", "\\\\").replace("`", "\\`").replace("\${", "\\\${")
        val js = """
            (function() {
                try {
                    var id = 'veyra-zapper-cosmetic';
                    var s = document.getElementById(id);
                    if (!s) {
                        s = document.createElement('style');
                        s.id = id;
                        s.type = 'text/css';
                        (document.head || document.documentElement).appendChild(s);
                    }
                    s.textContent = `$escapedCss`;
                } catch(e) {}
            })();
        """.trimIndent()
        view.evaluateJavascript(js, null)
    }

    fun clearCustomCosmeticStyle(view: WebView?) {
        if (view == null) return
        view.evaluateJavascript(
            "(function(){try{var s=document.getElementById('veyra-zapper-cosmetic');if(s&&s.parentNode)s.parentNode.removeChild(s);}catch(e){}})();",
            null
        )
    }
}

package dev.veyra.tv.browser.navigation

import android.net.Uri
import java.net.URLEncoder
import java.util.regex.Pattern

/**
 * Handles URL validation, scheme normalization, and fallback to privacy-friendly search engine.
 */
object UrlHandler {

    private const val DEFAULT_SEARCH_URL = "https://duckduckgo.com/?q="
    private val DOMAIN_PATTERN = Pattern.compile("^[a-zA-Z0-9.-]+\\.[a-zA-Z]{2,}(:\\d+)?(/.*)?$")

    /**
     * Resolves user input from the address bar into a valid HTTPS URL or search query.
     */
    fun resolveInput(rawInput: String): String {
        val trimmed = rawInput.trim()
        if (trimmed.isEmpty()) {
            return "https://duckduckgo.com"
        }

        // Check if already has a scheme
        val lower = trimmed.lowercase()
        if (lower.startsWith("https://") || lower.startsWith("http://")) {
            return if (isAllowedScheme(trimmed)) trimmed else fallbackSearch(trimmed)
        }

        // Check if it's a domain name (no whitespace, contains valid domain dot structure)
        if (!trimmed.contains(" ") && DOMAIN_PATTERN.matcher(trimmed).matches()) {
            return "https://$trimmed"
        }

        // Fallback to search query
        return fallbackSearch(trimmed)
    }

    /**
     * Verifies if a given URI uses a safe web scheme (HTTP or HTTPS).
     * Rejects file://, javascript:, data:, content:, etc.
     */
    fun isAllowedScheme(url: String): Boolean {
        return try {
            val uri = java.net.URI(url)
            val scheme = uri.scheme?.lowercase()
            scheme == "https" || scheme == "http"
        } catch (_: Exception) {
            val lower = url.trim().lowercase()
            lower.startsWith("https://") || lower.startsWith("http://")
        }
    }

    /**
     * Constructs a privacy-friendly search URL for user keywords.
     */
    fun fallbackSearch(query: String, searchBase: String = DEFAULT_SEARCH_URL): String {
        val encoded = try {
            URLEncoder.encode(query.trim(), "UTF-8")
        } catch (_: java.io.UnsupportedEncodingException) {
            query.trim()
        }
        return "$searchBase$encoded"
    }

    /**
     * Extracts the host domain from a URL string, returning fallback url if invalid or unparseable.
     */
    fun extractHost(url: String): String {
        if (url.isBlank()) return url
        return try {
            val uri = java.net.URI(url)
            uri.host?.takeIf { it.isNotBlank() } ?: url
        } catch (_: Exception) {
            try {
                val parsed = Uri.parse(url)
                parsed.host?.takeIf { it.isNotBlank() } ?: url
            } catch (_: Exception) {
                url
            }
        }
    }

    /**
     * Extracts a display host or fallback string from a URL (removing leading "www.").
     */
    fun extractDisplayHost(url: String): String {
        val host = extractHost(url)
        return host.removePrefix("www.")
    }

    /**
     * Normalizes a raw host string (trimmed, lowercase, port and trailing dots stripped).
     * Returns null if empty or invalid (contains spaces or slashes).
     */
    fun normalizeHost(rawHost: String?): String? {
        if (rawHost.isNullOrBlank()) return null
        var h = rawHost.trim().lowercase()
        val atIdx = h.lastIndexOf('@')
        if (atIdx != -1) {
            h = h.substring(atIdx + 1)
        }
        val colonIdx = h.indexOf(':')
        if (colonIdx != -1) {
            h = h.substring(0, colonIdx)
        }
        h = h.trimEnd('.')
        return if (h.isEmpty() || h.contains(' ') || h.contains('/')) null else h
    }

    /**
     * Extracts and normalizes the hostname directly from a URL or host string without android.net.Uri.
     */
    fun extractHostFromUrl(url: String?): String? {
        if (url.isNullOrBlank()) return null
        val cleanUrl = url.trim()
        val schemeIdx = cleanUrl.indexOf("://")
        val startIdx = if (schemeIdx != -1) schemeIdx + 3 else 0
        var endIdx = cleanUrl.indexOf('/', startIdx)
        if (endIdx == -1) endIdx = cleanUrl.indexOf('?', startIdx)
        if (endIdx == -1) endIdx = cleanUrl.indexOf('#', startIdx)
        val rawHost = if (endIdx != -1) cleanUrl.substring(startIdx, endIdx) else cleanUrl.substring(startIdx)
        return normalizeHost(rawHost)
    }

    /**
     * Returns only the normalized host for logging (or "about:blank" / "unknown"),
     * never including scheme, userinfo, port, path, query, or fragment.
     */
    fun extractHostForLog(url: String?): String {
        if (url.isNullOrBlank()) return "unknown"
        val trimmed = url.trim()
        if (trimmed.equals("about:blank", ignoreCase = true)) return "about:blank"
        if (!trimmed.contains("://")) return "unknown"
        return extractHostFromUrl(trimmed)?.takeIf { it.isNotBlank() } ?: "unknown"
    }

    private val MULTI_PART_PUBLIC_SUFFIXES: Set<String> = hashSetOf(
        "co.uk", "org.uk", "ac.uk", "gov.uk",
        "com.in", "co.in", "net.in", "org.in", "gen.in", "ind.in",
        "com.au", "net.au", "org.au",
        "co.jp", "ne.jp", "or.jp",
        "com.br", "co.za", "com.sg", "co.nz",
        "com.mx", "co.kr", "com.cn", "com.tw", "com.hk", "com.tr", "co.id"
    )

    private val TRACKING_PARAM_NAMES: Set<String> = hashSetOf(
        "fbclid", "gclid", "yclid", "mc_cid", "mc_eid", "igshid", "ref_src"
    )

    private val SI_SHARE_DOMAINS: Set<String> = hashSetOf(
        "youtube.com", "youtu.be", "open.spotify.com"
    )

    private val AUTH_PATH_MARKERS = arrayOf("/oauth", "/signin", "/login", "/auth")

    /**
     * Removes common marketing/tracking query parameters (`utm_*`, `fbclid`, `gclid`, `yclid`,
     * `mc_cid`, `mc_eid`, `igshid`, `ref_src`, and `si` on known share hosts) while preserving
     * fragments, encoded values, auth/OAuth URLs, and all functional query parameters.
     * Fast-paths with zero allocations when no query string or tracking parameter is present.
     */
    fun stripTrackingParams(url: String): String {
        val qIdx = url.indexOf('?')
        if (qIdx == -1) return url
        val lower = url.lowercase()
        if (!lower.startsWith("https://") && !lower.startsWith("http://")) return url

        val hashIdx = url.indexOf('#', qIdx + 1)
        val queryEnd = if (hashIdx != -1) hashIdx else url.length
        if (qIdx + 1 >= queryEnd) return url

        val basePart = url.substring(0, qIdx)
        val lowerBase = basePart.lowercase()
        val host = extractHostFromUrl(basePart) ?: ""
        if (host == "accounts.google.com" || host.endsWith(".accounts.google.com")) {
            return url
        }
        val schemeIdx = lowerBase.indexOf("://")
        val pathStart = if (schemeIdx != -1) lowerBase.indexOf('/', schemeIdx + 3) else -1
        if (pathStart != -1) {
            val lowerPath = lowerBase.substring(pathStart)
            for (marker in AUTH_PATH_MARKERS) {
                if (lowerPath.contains(marker)) return url
            }
        }

        val stripSi = host == "open.spotify.com" ||
            SI_SHARE_DOMAINS.contains(extractRegistrableDomain(host))

        val query = url.substring(qIdx + 1, queryEnd)
        val fragment = if (hashIdx != -1) url.substring(hashIdx) else ""
        var sb: StringBuilder? = null
        var partStart = 0
        var keptAny = false

        while (partStart <= query.length) {
            val ampIdx = query.indexOf('&', partStart)
            val partEnd = if (ampIdx != -1) ampIdx else query.length
            val part = query.substring(partStart, partEnd)
            val eqIdx = part.indexOf('=')
            val keyLower = (if (eqIdx != -1) part.substring(0, eqIdx) else part).lowercase()

            val isTracking = part.isNotEmpty() && (
                keyLower.startsWith("utm_") ||
                    TRACKING_PARAM_NAMES.contains(keyLower) ||
                    (stripSi && keyLower == "si")
                )

            if (isTracking) {
                if (sb == null) {
                    sb = StringBuilder(url.length)
                    sb.append(basePart)
                    val prefix = query.substring(0, partStart).trimEnd('&')
                    if (prefix.isNotEmpty()) {
                        sb.append('?').append(prefix)
                        keptAny = true
                    }
                }
            } else if (sb != null && part.isNotEmpty()) {
                sb.append(if (keptAny) '&' else '?').append(part)
                keptAny = true
            }

            if (ampIdx == -1) break
            partStart = ampIdx + 1
        }

        return if (sb != null) {
            sb.append(fragment).toString()
        } else {
            url
        }
    }

    /**
     * Returns true if [url] is an HTTP main-frame URL eligible for HTTPS-First upgrade.
     * Excludes localhost, .local, loopback/private/link-local IPs, IPv6 loopback,
     * explicit non-80 ports, and hosts already recorded in [httpFallbackHosts].
     */
    fun shouldUpgradeToHttps(url: String?, httpFallbackHosts: Set<String> = emptySet()): Boolean {
        if (url.isNullOrBlank()) return false
        val trimmed = url.trim()
        if (!trimmed.startsWith("http://", ignoreCase = true)) return false

        val afterScheme = trimmed.substring(7)
        val authorityEnd = afterScheme.indexOfAny(charArrayOf('/', '?', '#')).let {
            if (it == -1) afterScheme.length else it
        }
        val authority = afterScheme.substring(0, authorityEnd)
        if (authority.isEmpty()) return false
        val hostPort = authority.substringAfterLast('@')

        // Check IPv6 bracketed literal (e.g. [::1] or [::1]:8080)
        if (hostPort.startsWith("[")) {
            val closeBracket = hostPort.indexOf(']')
            if (closeBracket == -1) return false
            val ipv6Host = hostPort.substring(0, closeBracket + 1).lowercase()
            val afterBracket = hostPort.substring(closeBracket + 1)
            if (afterBracket.isNotEmpty() && afterBracket != ":80") return false
            if (ipv6Host == "[::1]" || ipv6Host == "[::]" || ipv6Host.startsWith("[fe80:") ||
                ipv6Host.startsWith("[fc") || ipv6Host.startsWith("[fd")
            ) {
                return false
            }
            return !httpFallbackHosts.contains(ipv6Host)
        }

        val colonIdx = hostPort.lastIndexOf(':')
        val rawHost = if (colonIdx != -1) {
            val portStr = hostPort.substring(colonIdx + 1)
            if (portStr.isNotEmpty() && portStr != "80") return false
            hostPort.substring(0, colonIdx)
        } else {
            hostPort
        }

        val host = rawHost.trim().lowercase().trimEnd('.')
        if (host.isEmpty() || host.contains(' ')) return false
        if (host == "localhost" || host.endsWith(".localhost") || host.endsWith(".local")) return false
        if (isPrivateOrLoopbackIpv4(host)) return false
        if (httpFallbackHosts.any { it.equals(host, ignoreCase = true) }) return false
        return true
    }

    /**
     * Upgrades an eligible `http://` URL to `https://`, preserving path, query, and fragment.
     * Strips redundant explicit `:80` port when upgrading.
     */
    fun upgradeToHttpsIfNeeded(url: String, httpFallbackHosts: Set<String> = emptySet()): String {
        if (!shouldUpgradeToHttps(url, httpFallbackHosts)) return url
        val trimmed = url.trim()
        val afterScheme = trimmed.substring(7)
        val authorityEnd = afterScheme.indexOfAny(charArrayOf('/', '?', '#')).let {
            if (it == -1) afterScheme.length else it
        }
        val authority = afterScheme.substring(0, authorityEnd)
        val rest = afterScheme.substring(authorityEnd)
        val cleanedAuthority = if (authority.endsWith(":80")) {
            authority.substring(0, authority.length - 3)
        } else {
            authority
        }
        return "https://$cleanedAuthority$rest"
    }

    /**
     * Downgrades an `https://` URL back to `http://` for one-time HTTPS-First fallback.
     */
    fun downgradeToHttp(url: String): String {
        val trimmed = url.trim()
        return if (trimmed.startsWith("https://", ignoreCase = true)) {
            "http://" + trimmed.substring(8)
        } else {
            trimmed
        }
    }

    private fun isPrivateOrLoopbackIpv4(host: String): Boolean {
        val parts = host.split('.')
        if (parts.size != 4) return false
        val octets = IntArray(4)
        for (i in 0..3) {
            val v = parts[i].toIntOrNull() ?: return false
            if (v !in 0..255) return false
            octets[i] = v
        }
        val o0 = octets[0]
        val o1 = octets[1]
        return o0 == 127 ||
            o0 == 10 ||
            o0 == 0 ||
            (o0 == 192 && o1 == 168) ||
            (o0 == 172 && o1 in 16..31) ||
            (o0 == 169 && o1 == 254)
    }

    /**
     * Extracts and normalizes the domain from a URL or host string, stripping any leading "www.".
     * Returns empty string if blank or invalid.
     */
    fun extractDomain(url: String?): String {
        return extractHostFromUrl(url)?.removePrefix("www.").orEmpty()
    }

    /**
     * Extracts the registrable domain (eTLD+1) from a URL or hostname using a compact
     * built-in public suffix set (zero external dependencies).
     * Examples:
     * - "https://m.sub.example.co.uk/watch" -> "example.co.uk"
     * - "www.hotstar.com" -> "hotstar.com"
     * - "127.0.0.1:8080" -> "127.0.0.1"
     */
    fun extractRegistrableDomain(urlOrHost: String?): String {
        val host = extractHostFromUrl(urlOrHost) ?: return ""
        if (host.isEmpty()) return ""
        // Fast-path for IPv4 literals or single-label hosts
        if (host.all { it.isDigit() || it == '.' }) return host
        val lastDot = host.lastIndexOf('.')
        if (lastDot <= 0) return host
        val secondLastDot = host.lastIndexOf('.', lastDot - 1)
        if (secondLastDot < 0) return host
        val lastTwo = host.substring(secondLastDot + 1)
        if (MULTI_PART_PUBLIC_SUFFIXES.contains(lastTwo)) {
            val thirdLastDot = host.lastIndexOf('.', secondLastDot - 1)
            return if (thirdLastDot >= 0) host.substring(thirdLastDot + 1) else host
        }
        return lastTwo
    }

    private val BRACKETED_TITLE_TAGS = Regex(
        """\s*[\[\(](?:1080p|720p|480p|360p|2160p|4K|UHD|HD|CAM|HDTC|HDTS|PreDVD|DVDRip|BRRip|HDRip|WEB-DL|WEBRip|BluRay|Telugu|Hindi|Tamil|Malayalam|Kannada|English|Dual Audio|Multi Audio)[^\]\)]*[\]\)]""",
        RegexOption.IGNORE_CASE
    )
    private val BARE_QUALITY_TAGS = Regex(
        """(?i)(?:^|\s)(?:HDRip|DVDRip|BRRip|WEBRip|WEB-DL|BluRay|HDTC|HDTS|PreDVD|1080p|720p|480p|2160p)(?=\s|$|[|,;:\-–—])"""
    )
    private val TITLE_SEO_SUFFIXES = listOf(
        " - Watch Online", " | Watch Online",
        " - Watch TV Shows", " | Watch TV Shows",
        " - Full Movie", " | Full Movie",
        " - Free Streaming", " | Free Streaming",
        " - Watch Free", " | Watch Free",
        " - YouTube", " | YouTube",
        " - JioHotstar", " | JioHotstar",
        " - Hotstar", " | Hotstar",
        " - Netflix", " | Netflix",
        " - Prime Video", " | Prime Video",
        " - SonyLIV", " | SonyLIV",
        " - ZEE5", " | ZEE5",
        " - MX Player", " | MX Player"
    )
    private val TITLE_SEPARATORS = listOf(" - ", " — ", " – ", " | ", " · ")
    private val ON_PLATFORM_SUFFIX = Regex(
        """(?i)\s+on\s+(?:Amazon\s+Prime\s+Video|Amazon\s+Prime|Prime\s+Video|Disney\+\s+Hotstar|Disney\+|JioHotstar|Hotstar|Netflix|YouTube|Sony\s*LIV|ZEE5|JioCinema|Apple\s+TV\+?|MX\s+Player|Crunchyroll|Hulu|Peacock|Paramount\+)$"""
    )
    private val MULTI_SPACE = Regex("""\s{2,}""")

    /**
     * Normalizes webpage/player titles for Hero and Continue Watching display by decoding common
     * HTML entities, stripping "Watch "/"Watching "/"Prime Video: " prefixes, rip/language tags
     * (e.g. "HDRip", "[Telugu]"), SEO/site suffixes, and trailing "on <Platform>".
     */
    fun sanitizeTitle(rawTitle: String?, fallback: String = "", maxLength: Int = 70): String {
        val raw = rawTitle?.trim().orEmpty()
        if (raw.isEmpty()) return fallback

        var title = raw
            .replace("&amp;", "&")
            .replace("&#39;", "'")
            .replace("&quot;", "\"")

        if (title.startsWith("Prime Video: ", ignoreCase = true)) {
            title = title.substring("Prime Video: ".length).trim()
        }
        if (title.startsWith("Watching ", ignoreCase = true)) {
            title = title.substring("Watching ".length).trim()
        } else if (title.startsWith("Watch ", ignoreCase = true)) {
            title = title.substring("Watch ".length).trim()
        }

        for (suffix in TITLE_SEO_SUFFIXES) {
            val idx = title.indexOf(suffix, ignoreCase = true)
            if (idx > 0) {
                title = title.substring(0, idx).trim()
            }
        }

        for (sep in TITLE_SEPARATORS) {
            val lastIdx = title.lastIndexOf(sep)
            if (lastIdx > 0) {
                val prefix = title.substring(0, lastIdx).trim()
                if (prefix.isNotEmpty()) {
                    title = prefix
                    break
                }
            }
        }

        title = title.replace(ON_PLATFORM_SUFFIX, "")
        title = title.replace(BRACKETED_TITLE_TAGS, "")
        title = title.replace(BARE_QUALITY_TAGS, " ")
        title = title.replace(MULTI_SPACE, " ").trim(' ', '-', '|', '•', ':', '—', '–')

        if (title.length > maxLength && maxLength > 3) {
            title = title.take(maxLength - 3).trimEnd() + "..."
        }

        return title.ifBlank { fallback.ifBlank { raw } }
    }
}

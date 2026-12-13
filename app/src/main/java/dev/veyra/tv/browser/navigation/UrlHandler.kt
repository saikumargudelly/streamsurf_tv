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
        } catch (e: Exception) {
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
     * Extracts and normalizes the domain from a URL or host string, stripping any leading "www.".
     * Returns empty string if blank or invalid.
     */
    fun extractDomain(url: String?): String {
        return extractHostFromUrl(url)?.removePrefix("www.").orEmpty()
    }
}

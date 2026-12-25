package dev.veyra.tv.browser.filter

import android.webkit.CookieManager
import dev.veyra.tv.browser.engine.VeyraWebViewClient
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL

/**
 * Shared fail-open manifest fetcher and eligibility guard used by [HlsAdStripper]
 * and [DashAdStripper]. Enforces tight timeouts, a 512 KB cap, no redirects, and
 * bypasses Authorization-bearing, OTT, DRM, and known ad-stitch hosts.
 */
object ManifestFetchGuard {

    const val MAX_MANIFEST_BYTES = 512 * 1024 // 512 KB cap for 1-2 GB RAM TVs
    const val CONNECT_TIMEOUT_MS = 1_500
    const val READ_TIMEOUT_MS = 2_000

    fun hasAuthorizationHeader(headers: Map<String, String>?): Boolean {
        if (headers.isNullOrEmpty()) return false
        return headers.keys.any { it.equals("Authorization", ignoreCase = true) }
    }

    fun stripQueryAndFragment(url: String): String {
        val qIdx = url.indexOf('?')
        val hIdx = url.indexOf('#')
        val endIdx = when {
            qIdx >= 0 && hIdx >= 0 -> minOf(qIdx, hIdx)
            qIdx >= 0 -> qIdx
            hIdx >= 0 -> hIdx
            else -> url.length
        }
        return url.substring(0, endIdx)
    }

    fun isAdStitchHost(hostLower: String): Boolean {
        return hostLower.contains("doubleclick.net") ||
            hostLower.contains("googlesyndication.com") ||
            hostLower.contains("googleadservices.com") ||
            hostLower.contains("pubads") ||
            hostLower.contains("hesads")
    }

    fun isExcludedStreamingHost(value: String): Boolean {
        if (value.isBlank()) return false
        return value.contains("youtube.com") ||
            value.contains("youtu.be") ||
            value.contains("googlevideo.com") ||
            value.contains("sonyliv") ||
            value.contains("zee5") ||
            value.contains("jiocinema") ||
            value.contains("tv.apple.com") ||
            value.contains("nflxvideo.net")
    }

    fun isEligibleManifestRequest(
        url: String,
        extension: String,
        requestHost: String,
        mainUrl: String?,
        method: String?,
        requestHeaders: Map<String, String>? = null
    ): Boolean {
        if (!method.equals("GET", ignoreCase = true)) return false
        if (hasAuthorizationHeader(requestHeaders)) return false
        if (!stripQueryAndFragment(url).endsWith(extension, ignoreCase = true)) return false

        val hostLower = requestHost.lowercase()
        val mainLower = mainUrl?.lowercase().orEmpty()
        if (isExcludedStreamingHost(hostLower) || isExcludedStreamingHost(mainLower)) {
            return false
        }
        if (VeyraWebViewClient.isOttPlatform(hostLower) || VeyraWebViewClient.isOttPlatform(mainLower)) {
            return false
        }
        if (isAdStitchHost(hostLower)) {
            return false
        }
        return true
    }

    /**
     * Fetches a manifest body as UTF-8 text with strict fail-open semantics.
     * Returns `null` on non-200 responses, oversized bodies, unexpected content types, or errors.
     */
    fun fetchManifestText(
        url: String,
        requestHeaders: Map<String, String>?,
        allowedContentTypes: List<String>
    ): String? {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(url).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                instanceFollowRedirects = false // Avoid relative segment base URL mismatch
                useCaches = true
            }

            forwardHeader(requestHeaders, conn, "User-Agent")
            forwardHeader(requestHeaders, conn, "Referer")
            forwardHeader(requestHeaders, conn, "Origin")
            forwardHeader(requestHeaders, conn, "Accept")

            val cookie = try {
                CookieManager.getInstance().getCookie(url)
            } catch (_: Throwable) {
                null
            }
            if (!cookie.isNullOrBlank()) {
                conn.setRequestProperty("Cookie", cookie)
            }

            if (conn.responseCode != HttpURLConnection.HTTP_OK) return null

            val contentType = conn.contentType?.lowercase().orEmpty()
            if (contentType.isNotEmpty() && allowedContentTypes.none { contentType.contains(it) }) {
                return null
            }

            if (conn.contentLengthLong > MAX_MANIFEST_BYTES) return null
            val rawBytes = readBounded(conn.inputStream, MAX_MANIFEST_BYTES) ?: return null
            rawBytes.toString(Charsets.UTF_8)
        } catch (_: Throwable) {
            null
        } finally {
            try {
                conn?.disconnect()
            } catch (_: Throwable) {}
        }
    }

    private fun forwardHeader(headers: Map<String, String>?, conn: HttpURLConnection, name: String) {
        val value = ResourceType.findHeaderIgnoreCase(headers, name)
        if (!value.isNullOrBlank()) {
            conn.setRequestProperty(name, value)
        }
    }

    internal fun readBounded(stream: InputStream, maxBytes: Int): ByteArray? {
        stream.use { input ->
            val out = ByteArrayOutputStream(minOf(maxBytes, 16_384))
            val buf = ByteArray(8_192)
            var total = 0
            while (true) {
                val read = input.read(buf)
                if (read == -1) break
                total += read
                if (total > maxBytes) return null
                out.write(buf, 0, read)
            }
            return out.toByteArray()
        }
    }
}

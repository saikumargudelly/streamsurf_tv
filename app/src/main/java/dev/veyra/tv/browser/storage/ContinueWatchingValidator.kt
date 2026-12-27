package dev.veyra.tv.browser.storage

import java.net.InetAddress
import java.net.URI
import java.net.URL
import java.util.ArrayDeque
import java.util.LinkedHashMap

/**
 * Pure-Kotlin validator, rate limiter, and SSRF guard for Continue Watching reports
 * originating from untrusted webpage / iframe JavaScript.
 */
object ContinueWatchingValidator {

    const val MAX_TITLE_LENGTH = 200
    const val MAX_URL_LENGTH = 2048
    const val MIN_PROGRESS_SECONDS = 5.0
    const val MAX_DURATION_SECONDS = 86_400.0 // 24 hours
    const val OVERRUN_GRACE_SECONDS = 60.0
    const val MAX_REDIRECTS = 5
    const val MAX_IMAGE_BYTES = 1_000_000
    const val RATE_LIMIT_GLOBAL_MAX = 6
    const val RATE_LIMIT_GLOBAL_WINDOW_MS = 10_000L
    const val RATE_LIMIT_PER_URL_MS = 2_000L
    private const val MAX_URL_TRACK_ENTRIES = 64

    data class ValidatedPlaybackArgs(
        val sanitizedTitle: String?,
        val progressSeconds: Long,
        val durationSeconds: Long,
        val posterUrl: String?,
        val relX: Double,
        val relY: Double,
        val relW: Double,
        val relH: Double
    )

    fun validatePlaybackArgs(
        rawTitle: String?,
        currentTimeSec: Double,
        durationSec: Double,
        posterUrl: String?,
        relX: Double,
        relY: Double,
        relW: Double,
        relH: Double
    ): ValidatedPlaybackArgs? {
        if (!currentTimeSec.isFinite() || !durationSec.isFinite()) return null
        if (!relX.isFinite() || !relY.isFinite() || !relW.isFinite() || !relH.isFinite()) return null
        if (currentTimeSec < MIN_PROGRESS_SECONDS || currentTimeSec > MAX_DURATION_SECONDS) return null
        if (durationSec < 0.0 || durationSec > MAX_DURATION_SECONDS) return null
        if (durationSec > 0.0 && currentTimeSec > durationSec + OVERRUN_GRACE_SECONDS) return null

        val cur = currentTimeSec.toLong().coerceAtLeast(0L)
        val dur = durationSec.toLong().coerceAtLeast(0L)
        val clampedCur = if (dur > 0L && cur > dur) dur else cur
        if (clampedCur < MIN_PROGRESS_SECONDS.toLong()) return null

        return ValidatedPlaybackArgs(
            sanitizedTitle = sanitizeTitleInput(rawTitle),
            progressSeconds = clampedCur,
            durationSeconds = dur,
            posterUrl = sanitizeHttpUrl(posterUrl),
            relX = relX.coerceIn(0.0, 1.0),
            relY = relY.coerceIn(0.0, 1.0),
            relW = relW.coerceIn(0.0, 1.0),
            relH = relH.coerceIn(0.0, 1.0)
        )
    }

    fun sanitizeTitleInput(rawTitle: String?): String? {
        if (rawTitle.isNullOrBlank()) return null
        val cleaned = buildString(minOf(rawTitle.length, MAX_TITLE_LENGTH)) {
            var prevSpace = false
            for (ch in rawTitle) {
                if (ch.code < 0x20 || ch.code == 0x7F) {
                    if (!prevSpace && isNotEmpty()) {
                        append(' ')
                        prevSpace = true
                    }
                    continue
                }
                if (ch.isWhitespace()) {
                    if (!prevSpace && isNotEmpty()) {
                        append(' ')
                        prevSpace = true
                    }
                } else {
                    append(ch)
                    prevSpace = false
                }
                if (length >= MAX_TITLE_LENGTH) break
            }
        }.trim()
        return cleaned.takeIf { it.isNotEmpty() }
    }

    fun sanitizeHttpUrl(rawUrl: String?): String? {
        if (rawUrl.isNullOrBlank()) return null
        val trimmed = rawUrl.trim()
        if (trimmed.length > MAX_URL_LENGTH) return null
        if (trimmed.any { it.code < 0x20 || it.code == 0x7F }) return null
        return try {
            val uri = URI(trimmed)
            val scheme = uri.scheme?.lowercase() ?: return null
            if (scheme != "http" && scheme != "https") return null
            if (uri.rawUserInfo != null) return null
            val host = uri.host?.trim()?.lowercase()?.trimEnd('.') ?: return null
            if (host.isEmpty()) return null
            if (uri.port != -1 && uri.port !in 1..65535) return null
            trimmed
        } catch (_: Throwable) {
            null
        }
    }

    fun isBlockedHostName(rawHost: String?): Boolean {
        if (rawHost.isNullOrBlank()) return true
        val host = rawHost.trim().lowercase().trimEnd('.').removePrefix("[").removeSuffix("]")
        if (host.isEmpty()) return true
        if (host == "localhost" ||
            host.endsWith(".localhost") ||
            host.endsWith(".local") ||
            host.endsWith(".internal") ||
            host.endsWith(".home.arpa")
        ) {
            return true
        }
        return false
    }

    fun isPublicAddress(addr: InetAddress): Boolean {
        if (addr.isAnyLocalAddress ||
            addr.isLoopbackAddress ||
            addr.isLinkLocalAddress ||
            addr.isSiteLocalAddress ||
            addr.isMulticastAddress
        ) {
            return false
        }
        val bytes = addr.address
        if (bytes.size == 4) {
            val b0 = bytes[0].toInt() and 0xFF
            val b1 = bytes[1].toInt() and 0xFF
            val b2 = bytes[2].toInt() and 0xFF
            if (b0 == 0) return false                                // 0.0.0.0/8
            if (b0 == 10) return false                               // 10.0.0.0/8
            if (b0 == 100 && b1 in 64..127) return false             // 100.64.0.0/10 CGNAT
            if (b0 == 127) return false                              // 127.0.0.0/8
            if (b0 == 169 && b1 == 254) return false                 // 169.254.0.0/16 link-local / metadata
            if (b0 == 172 && b1 in 16..31) return false              // 172.16.0.0/12
            if (b0 == 192 && b1 == 0 && b2 == 0) return false        // 192.0.0.0/24
            if (b0 == 192 && b1 == 0 && b2 == 2) return false        // 192.0.2.0/24 TEST-NET-1
            if (b0 == 192 && b1 == 168) return false                 // 192.168.0.0/16
            if (b0 == 198 && (b1 == 18 || b1 == 19)) return false    // 198.18.0.0/15 benchmarking
            if (b0 == 198 && b1 == 51 && b2 == 100) return false     // 198.51.100.0/24 TEST-NET-2
            if (b0 == 203 && b1 == 0 && b2 == 113) return false      // 203.0.113.0/24 TEST-NET-3
            if (b0 >= 240) return false                              // 240.0.0.0/4 reserved & broadcast
        } else if (bytes.size == 16) {
            val b0 = bytes[0].toInt() and 0xFF
            val b1 = bytes[1].toInt() and 0xFF
            val b2 = bytes[2].toInt() and 0xFF
            val b3 = bytes[3].toInt() and 0xFF
            // IPv6 Unique Local fc00::/7
            if ((b0 and 0xFE) == 0xFC) return false
            // IPv6 Documentation 2001:db8::/32
            if (b0 == 0x20 && b1 == 0x01 && b2 == 0x0D && b3 == 0xB8) return false
            // IPv4-mapped IPv6 ::ffff:a.b.c.d
            val isV4Mapped = (0..9).all { bytes[it].toInt() == 0 } &&
                (bytes[10].toInt() and 0xFF) == 0xFF &&
                (bytes[11].toInt() and 0xFF) == 0xFF
            if (isV4Mapped) {
                return try {
                    isPublicAddress(InetAddress.getByAddress(bytes.copyOfRange(12, 16)))
                } catch (_: Throwable) {
                    false
                }
            }
            // IPv4-compatible IPv6 ::a.b.c.d
            val isV4Compat = (0..11).all { bytes[it].toInt() == 0 }
            if (isV4Compat) {
                return try {
                    isPublicAddress(InetAddress.getByAddress(bytes.copyOfRange(12, 16)))
                } catch (_: Throwable) {
                    false
                }
            }
        }
        return true
    }

    /**
     * Validates that [rawUrl] is an `http`/`https` URL within [MAX_URL_LENGTH] whose host
     * is not blocked and every resolved IP address is globally routable (public).
     */
    fun validateAndResolvePublicUrl(
        rawUrl: String?,
        dnsResolver: (String) -> Array<InetAddress> = { InetAddress.getAllByName(it) }
    ): String? {
        val clean = sanitizeHttpUrl(rawUrl) ?: return null
        return try {
            val uri = URI(clean)
            val rawHost = uri.host ?: return null
            if (isBlockedHostName(rawHost)) return null
            val host = rawHost.removePrefix("[").removeSuffix("]")
            val addresses = dnsResolver(host)
            if (addresses.isEmpty()) return null
            if (addresses.any { !isPublicAddress(it) }) return null
            clean
        } catch (_: Throwable) {
            null
        }
    }

    data class HttpImageResponse(
        val statusCode: Int,
        val location: String? = null,
        val contentType: String? = null,
        val readBodyBounded: ((Int) -> ByteArray?)? = null,
        val disconnect: () -> Unit = {}
    )

    /**
     * Follows up to [maxRedirects] HTTP 30x redirects manually, validating every hop
     * (including initial URL and resolved redirect targets) against [validateAndResolvePublicUrl].
     */
    fun fetchPublicImageBytes(
        initialUrl: String?,
        maxBytes: Int = MAX_IMAGE_BYTES,
        maxRedirects: Int = MAX_REDIRECTS,
        dnsResolver: (String) -> Array<InetAddress> = { InetAddress.getAllByName(it) },
        openRequest: (String) -> HttpImageResponse
    ): ByteArray? {
        var currentUrl = initialUrl ?: return null
        var hops = 0
        while (hops <= maxRedirects) {
            val safeUrl = validateAndResolvePublicUrl(currentUrl, dnsResolver) ?: return null
            val resp = try {
                openRequest(safeUrl)
            } catch (_: Throwable) {
                return null
            }
            try {
                when (resp.statusCode) {
                    301, 302, 303, 307, 308 -> {
                        val loc = resp.location?.trim().orEmpty()
                        if (loc.isEmpty()) return null
                        currentUrl = try {
                            URL(URL(safeUrl), loc).toString()
                        } catch (_: Throwable) {
                            return null
                        }
                        hops++
                        continue
                    }
                    in 200..299 -> {
                        val ct = resp.contentType?.trim()?.lowercase()
                        if (!ct.isNullOrEmpty() && !ct.startsWith("image/") && !ct.startsWith("application/octet-stream")) {
                            return null
                        }
                        return resp.readBodyBounded?.invoke(maxBytes)
                    }
                    else -> return null
                }
            } finally {
                try {
                    resp.disconnect()
                } catch (_: Throwable) {}
            }
        }
        return null
    }

    class RateLimiter(
        private val maxGlobalPerWindow: Int = RATE_LIMIT_GLOBAL_MAX,
        private val globalWindowMs: Long = RATE_LIMIT_GLOBAL_WINDOW_MS,
        private val minPerUrlIntervalMs: Long = RATE_LIMIT_PER_URL_MS
    ) {
        private val lock = Any()
        private val globalTimestamps = ArrayDeque<Long>(maxGlobalPerWindow + 1)
        private val lastByUrl = object : LinkedHashMap<String, Long>(16, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Long>?): Boolean {
                return size > MAX_URL_TRACK_ENTRIES
            }
        }

        fun allowGlobal(nowMs: Long = System.currentTimeMillis()): Boolean {
            synchronized(lock) {
                while (globalTimestamps.isNotEmpty() && nowMs - globalTimestamps.first() >= globalWindowMs) {
                    globalTimestamps.removeFirst()
                }
                if (globalTimestamps.size >= maxGlobalPerWindow) {
                    return false
                }
                globalTimestamps.addLast(nowMs)
                return true
            }
        }

        fun allowUrl(url: String, nowMs: Long = System.currentTimeMillis()): Boolean {
            val key = url.trim().lowercase()
            synchronized(lock) {
                val last = lastByUrl[key]
                if (last != null && (nowMs - last) in 0L until minPerUrlIntervalMs) {
                    return false
                }
                lastByUrl[key] = nowMs
                return true
            }
        }

        fun reset() {
            synchronized(lock) {
                globalTimestamps.clear()
                lastByUrl.clear()
            }
        }
    }
}

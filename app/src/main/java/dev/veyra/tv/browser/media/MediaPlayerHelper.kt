package dev.veyra.tv.browser.media

import java.net.URI
import java.util.Locale

/**
 * Pure, unit-testable helpers for the built-in Media3 player:
 * - Strict http/https URL validation (no file://, content://, javascript:, data:, intent://)
 * - Log-safe URL redaction (strips query tokens, fragments, credentials)
 * - Lightweight TV status-pill & track label formatters
 */
object MediaPlayerHelper {

    fun validateStreamUrl(rawUrl: String?): String? {
        val candidate = rawUrl?.trim().orEmpty()
        if (candidate.isEmpty()) return null
        val uri = try {
            URI(candidate)
        } catch (_: Throwable) {
            return null
        }
        val scheme = uri.scheme?.lowercase(Locale.ROOT) ?: return null
        if (scheme != "http" && scheme != "https") return null
        val host = uri.host
        if (host.isNullOrBlank()) return null
        return candidate
    }

    fun resolveMimeTypeHint(url: String): String? =
        ExternalMediaLauncher.resolveMediaMimeType(url)

    /**
     * Removes query parameters, fragments, and userInfo so signed CDN keys,
     * bearer tokens, and auth params are never emitted to Logcat.
     */
    fun redactUrlForLog(url: String?): String {
        if (url.isNullOrBlank()) return "<empty>"
        return try {
            val uri = URI(url.trim())
            val scheme = uri.scheme?.lowercase(Locale.ROOT) ?: "?"
            val host = uri.host ?: "?"
            val portPart = if (uri.port > 0) ":${uri.port}" else ""
            val path = uri.rawPath.orEmpty()
            val redactedQuery = if (uri.rawQuery != null) "?<redacted>" else ""
            "$scheme://$host$portPart$path$redactedQuery"
        } catch (_: Throwable) {
            url.substringBefore('#').substringBefore('?') +
                if ('?' in url) "?<redacted>" else ""
        }
    }

    fun formatResolutionLabel(width: Int, height: Int): String {
        if (width <= 0 && height <= 0) return ""
        return when {
            width >= 3800 || height >= 2100 -> "4K"
            width >= 2500 || height >= 1400 -> "1440p"
            width >= 1900 || height >= 1050 -> "1080p"
            width >= 1200 || height >= 700 -> "720p"
            height >= 470 -> "480p"
            width > 0 && height > 0 -> "${width}x${height}"
            else -> "${height}p"
        }
    }

    fun formatVideoCodecLabel(mimeType: String?, codecs: String? = null): String {
        val m = mimeType?.lowercase(Locale.ROOT).orEmpty()
        val c = codecs?.lowercase(Locale.ROOT).orEmpty()
        return when {
            "dolby-vision" in m || c.startsWith("dvhe") || c.startsWith("dvh1") || c.startsWith("dvav") -> "Dolby Vision"
            "hevc" in m || "h265" in m || c.startsWith("hvc1") || c.startsWith("hev1") -> "HEVC"
            "av01" in m || "av1" in m || c.startsWith("av01") -> "AV1"
            "vp09" in m || "vp9" in m || c.startsWith("vp09") -> "VP9"
            "avc" in m || "h264" in m || c.startsWith("avc1") || c.startsWith("avc3") -> "H.264"
            m.startsWith("video/") -> m.removePrefix("video/").uppercase(Locale.ROOT)
            else -> ""
        }
    }

    fun formatAudioCodecLabel(mimeType: String?, channelCount: Int = 0): String {
        val m = mimeType?.lowercase(Locale.ROOT).orEmpty()
        val base = when {
            "eac3-joc" in m -> "E-AC-3 Atmos"
            "eac3" in m || "ec-3" in m -> "E-AC-3"
            "ac3" in m || "ac-3" in m -> "AC-3"
            "ac4" in m || "ac-4" in m -> "AC-4"
            "opus" in m -> "Opus"
            "mp4a" in m || "aac" in m -> "AAC"
            "flac" in m -> "FLAC"
            "vorbis" in m -> "Vorbis"
            m.startsWith("audio/") -> m.removePrefix("audio/").uppercase(Locale.ROOT)
            else -> ""
        }
        if (base.isEmpty()) return ""
        val ch = when {
            channelCount >= 8 -> "7.1"
            channelCount >= 6 -> "5.1"
            channelCount == 2 -> "2.0"
            channelCount == 1 -> "1.0"
            else -> ""
        }
        return if (ch.isNotEmpty() && !base.endsWith("Atmos")) "$base $ch" else base
    }

    fun formatDynamicRangeLabel(isHdr: Boolean, isDolbyVision: Boolean = false): String = when {
        isDolbyVision -> "DV"
        isHdr -> "HDR"
        else -> "SDR"
    }

    fun formatStatusPill(
        width: Int,
        height: Int,
        videoMime: String?,
        videoCodecs: String?,
        audioMime: String?,
        audioChannels: Int,
        isHdr: Boolean,
        isDolbyVision: Boolean
    ): String {
        val parts = ArrayList<String>(4)
        val res = formatResolutionLabel(width, height)
        if (res.isNotEmpty()) parts.add(res)
        val vCodec = formatVideoCodecLabel(videoMime, videoCodecs)
        if (vCodec.isNotEmpty()) parts.add(vCodec)
        val aCodec = formatAudioCodecLabel(audioMime, audioChannels)
        if (aCodec.isNotEmpty()) parts.add(aCodec)
        parts.add(formatDynamicRangeLabel(isHdr, isDolbyVision))
        return parts.joinToString(" · ")
    }

    fun directoryPrefix(url: String?): String? {
        if (url.isNullOrBlank()) return null
        val clean = url.substringBefore('#').substringBefore('?')
        val lastSlash = clean.lastIndexOf('/')
        if (lastSlash <= 8) return null
        return clean.substring(0, lastSlash + 1)
    }

    /**
     * Guards resume start position so we only seek when > 2s and < duration - 5s.
     * When duration is unknown (<= 0), allows seeking if startMs > 2s.
     */
    fun clampStartPositionMs(startMs: Long, durationMs: Long): Long {
        if (startMs <= 2_000L) return 0L
        if (durationMs > 0L && startMs >= durationMs - 5_000L) return 0L
        return startMs
    }

    fun formatHttpStatusError(statusCode: Int): String = when (statusCode) {
        401, 403 -> "HTTP $statusCode (access denied / headers or cookies required)"
        404, 410 -> "HTTP $statusCode (stream link expired or removed)"
        else -> "HTTP $statusCode"
    }

    fun formatTimeMs(ms: Long): String {
        if (ms <= 0L) return "00:00"
        val totalSeconds = ms / 1000L
        val seconds = totalSeconds % 60L
        val minutes = (totalSeconds / 60L) % 60L
        val hours = totalSeconds / 3600L
        return if (hours > 0L) {
            String.format(Locale.US, "%d:%02d:%02d", hours, minutes, seconds)
        } else {
            String.format(Locale.US, "%02d:%02d", minutes, seconds)
        }
    }
}

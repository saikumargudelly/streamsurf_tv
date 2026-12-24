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
        429 -> "HTTP 429 (rate limited / too many concurrent requests — wait a moment and retry)"
        else -> "HTTP $statusCode"
    }

    val PLAYBACK_SPEEDS: FloatArray = floatArrayOf(0.75f, 1.0f, 1.25f, 1.5f, 2.0f)

    fun formatSpeedLabel(speed: Float): String = when {
        kotlin.math.abs(speed - 0.75f) < 0.01f -> "0.75×"
        kotlin.math.abs(speed - 1.0f) < 0.01f -> "1.0×"
        kotlin.math.abs(speed - 1.25f) < 0.01f -> "1.25×"
        kotlin.math.abs(speed - 1.5f) < 0.01f -> "1.5×"
        kotlin.math.abs(speed - 2.0f) < 0.01f -> "2.0×"
        else -> String.format(Locale.US, "%.2f×", speed)
    }

    fun formatVideoTrackLabel(
        width: Int,
        height: Int,
        mimeType: String?,
        codecs: String?,
        fps: Float = 0f,
        isHdr: Boolean = false,
        isDolbyVision: Boolean = false
    ): String {
        val parts = ArrayList<String>(4)
        val res = formatResolutionLabel(width, height)
        if (res.isNotEmpty()) parts.add(res)
        val codec = formatVideoCodecLabel(mimeType, codecs)
        if (codec.isNotEmpty()) parts.add(codec)
        if (fps > 0f) {
            val rounded = kotlin.math.round(fps).toInt()
            if (rounded > 0) parts.add("${rounded}fps")
        }
        if (isDolbyVision) parts.add("DV") else if (isHdr) parts.add("HDR")
        return if (parts.isEmpty()) "Video" else parts.joinToString(" · ")
    }

    fun formatAudioTrackLabel(
        language: String?,
        mimeType: String?,
        channelCount: Int
    ): String {
        val lang = language?.takeIf { it.isNotBlank() && it != "und" }?.uppercase(Locale.ROOT) ?: "UND"
        val codec = formatAudioCodecLabel(mimeType, channelCount).ifEmpty { "Audio" }
        return "$lang · $codec"
    }

    fun formatSubtitleTrackLabel(
        language: String?,
        label: String?,
        isExternal: Boolean = false
    ): String {
        val base = when {
            !label.isNullOrBlank() -> label.trim()
            !language.isNullOrBlank() && language != "und" -> language.uppercase(Locale.ROOT)
            else -> "Subtitle"
        }
        return if (isExternal) "$base (Ext)" else base
    }

    enum class AspectMode(val label: String) {
        FIT("Fit"),
        FILL("Fill"),
        STRETCH("Stretch"),
        ORIGINAL("Original"),
        RATIO_16_9("16:9"),
        RATIO_16_10("16:10"),
        RATIO_4_3("4:3"),
        RATIO_18_9("18:9 (2:1)"),
        RATIO_1_85("1.85:1"),
        RATIO_21_9("21:9 (Cinema)");

        fun next(): AspectMode {
            val all = values()
            return all[(ordinal + 1) % all.size]
        }
    }

    data class SurfaceSize(val width: Int, val height: Int)

    /**
     * Computes target SurfaceView dimensions for [mode] preserving exact display aspect ratio
     * `(videoW * pixelWidthHeightRatio) / videoH` where applicable. Guards against 0/negative/NaN.
     */
    fun computeSurfaceSize(
        parentW: Int,
        parentH: Int,
        videoW: Int,
        videoH: Int,
        pixelWidthHeightRatio: Float = 1f,
        mode: AspectMode = AspectMode.FIT
    ): SurfaceSize {
        if (parentW <= 0 || parentH <= 0) return SurfaceSize(parentW.coerceAtLeast(0), parentH.coerceAtLeast(0))
        if (mode == AspectMode.STRETCH || videoW <= 0 || videoH <= 0) {
            return SurfaceSize(parentW, parentH)
        }
        if (mode == AspectMode.ORIGINAL) {
            val w = videoW.coerceIn(1, parentW)
            val h = videoH.coerceIn(1, parentH)
            return SurfaceSize(w, h)
        }
        val safeRatio = if (pixelWidthHeightRatio.isFinite() && pixelWidthHeightRatio > 0f) {
            pixelWidthHeightRatio
        } else {
            1f
        }
        val targetAspect = when (mode) {
            AspectMode.RATIO_16_9 -> 16f / 9f
            AspectMode.RATIO_16_10 -> 16f / 10f
            AspectMode.RATIO_4_3 -> 4f / 3f
            AspectMode.RATIO_18_9 -> 2f
            AspectMode.RATIO_1_85 -> 1.85f
            AspectMode.RATIO_21_9 -> 21f / 9f
            else -> (videoW.toFloat() * safeRatio) / videoH.toFloat()
        }
        if (!targetAspect.isFinite() || targetAspect <= 0f) return SurfaceSize(parentW, parentH)
        val parentAspect = parentW.toFloat() / parentH.toFloat()
        return if (mode == AspectMode.FILL) {
            if (targetAspect > parentAspect) {
                val w = kotlin.math.round(parentH * targetAspect).toInt().coerceAtLeast(parentW)
                SurfaceSize(w, parentH)
            } else {
                val h = kotlin.math.round(parentW / targetAspect).toInt().coerceAtLeast(parentH)
                SurfaceSize(parentW, h)
            }
        } else {
            if (targetAspect > parentAspect) {
                val h = kotlin.math.round(parentW / targetAspect).toInt().coerceIn(1, parentH)
                SurfaceSize(parentW, h)
            } else {
                val w = kotlin.math.round(parentH * targetAspect).toInt().coerceIn(1, parentW)
                SurfaceSize(w, parentH)
            }
        }
    }

    fun formatAspectLabel(videoW: Int, videoH: Int, pixelWidthHeightRatio: Float = 1f): String {
        if (videoW <= 0 || videoH <= 0) return ""
        val safeRatio = if (pixelWidthHeightRatio.isFinite() && pixelWidthHeightRatio > 0f) pixelWidthHeightRatio else 1f
        val aspect = (videoW.toFloat() * safeRatio) / videoH.toFloat()
        if (!aspect.isFinite() || aspect <= 0f) return ""
        return String.format(Locale.US, "%.2f:1", aspect)
    }

    const val MAX_RATE_LIMIT_RETRIES: Int = 2
    const val MAX_RATE_LIMIT_RETRIES_NO_HEADER: Int = 1
    const val MAX_RETRY_AFTER_MS: Long = 30_000L

    /**
     * Parses HTTP `Retry-After` header (case-insensitive) from response headers.
     * Supports integer seconds (e.g. `"5"`) and HTTP-date format. Returns `-1L` if absent/invalid.
     */
    fun parseRetryAfterMs(headers: Map<String, List<String>>?, nowEpochMs: Long = System.currentTimeMillis()): Long {
        if (headers.isNullOrEmpty()) return -1L
        val raw = headers.entries.firstOrNull { it.key.equals("Retry-After", ignoreCase = true) }
            ?.value?.firstOrNull()?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: return -1L
        val seconds = raw.toLongOrNull()
        if (seconds != null) {
            return if (seconds >= 0L) seconds * 1000L else -1L
        }
        return try {
            val fmt = java.text.SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss zzz", Locale.US)
            val parsed = fmt.parse(raw)?.time ?: return -1L
            (parsed - nowEpochMs).coerceAtLeast(0L)
        } catch (_: Throwable) {
            -1L
        }
    }

    /**
     * Computes backoff delay in ms for HTTP 429 / 503-with-Retry-After.
     * - When `Retry-After` is present (`<= 30s`): honor `max(retryAfterMs, 2000ms) + jitter`, max 2 retries.
     * - When `Retry-After` is absent: at most 1 retry (`2500ms + 0..400ms` jitter).
     * - Returns `-1L` to fail fast when retries are exhausted or `Retry-After > 30s`.
     */
    fun computeRateLimitBackoffMs(
        errorCount: Int,
        retryAfterMs: Long,
        jitterMs: Long = 0L
    ): Long {
        if (errorCount < 1) return -1L
        if (retryAfterMs > MAX_RETRY_AFTER_MS) return -1L
        val safeJitter = jitterMs.coerceIn(0L, 400L)
        return if (retryAfterMs < 0L) {
            if (errorCount > MAX_RATE_LIMIT_RETRIES_NO_HEADER) return -1L
            2_500L + safeJitter
        } else {
            if (errorCount > MAX_RATE_LIMIT_RETRIES) return -1L
            val base = if (retryAfterMs > 2_000L) retryAfterMs else 2_000L
            base + safeJitter
        }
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

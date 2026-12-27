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

    const val COLOR_TRANSFER_ST2084: Int = 6
    const val COLOR_TRANSFER_HLG: Int = 7
    const val ROLE_FLAG_TRICK_PLAY: Int = 16_384

    enum class VideoHdrFamily { SDR, HDR_HLG, HDR_PQ, DOLBY_VISION }

    data class VideoFamilyKey(
        val codecFamily: String,
        val hdrFamily: VideoHdrFamily
    )

    data class VideoTrackCandidate(
        val groupIndex: Int,
        val trackIndex: Int,
        val supported: Boolean,
        val width: Int,
        val height: Int,
        val bitrate: Int,
        val mimeType: String?,
        val codecs: String?,
        val colorTransfer: Int = -1,
        val frameRate: Float = -1f,
        val roleFlags: Int = 0
    )

    data class VideoFamilyCaps(
        val hwAvc: Boolean = true,
        val hwHevc: Boolean = false,
        val hwVp9: Boolean = false,
        val hwAv1: Boolean = false,
        val supportsHdr10: Boolean = false,
        val supportsHlg: Boolean = false,
        val supportsDv: Boolean = false
    )

    data class AutoVideoSelection(
        val groupIndex: Int,
        val trackIndices: List<Int>,
        val family: VideoFamilyKey
    )

    fun classifyVideoCodecFamily(mimeType: String?, codecs: String? = null): String {
        val m = mimeType?.lowercase(Locale.ROOT).orEmpty()
        val c = codecs?.lowercase(Locale.ROOT).orEmpty()
        return when {
            "dolby-vision" in m || c.startsWith("dvhe") || c.startsWith("dvh1") ||
                c.startsWith("dvav") || c.startsWith("dav1") -> "dv"
            "hevc" in m || "h265" in m || c.startsWith("hvc1") || c.startsWith("hev1") -> "hevc"
            "av01" in m || "av1" in m || c.startsWith("av01") -> "av1"
            "vp09" in m || "vp9" in m || c.startsWith("vp09") -> "vp9"
            "avc" in m || "h264" in m || c.startsWith("avc1") || c.startsWith("avc3") -> "avc"
            m.startsWith("video/") -> m.removePrefix("video/")
            else -> "unknown"
        }
    }

    fun classifyVideoFamily(
        mimeType: String?,
        codecs: String?,
        colorTransfer: Int
    ): VideoFamilyKey {
        val codecFamily = classifyVideoCodecFamily(mimeType, codecs)
        val hdrFamily = when {
            codecFamily == "dv" -> VideoHdrFamily.DOLBY_VISION
            colorTransfer == COLOR_TRANSFER_ST2084 -> VideoHdrFamily.HDR_PQ
            colorTransfer == COLOR_TRANSFER_HLG -> VideoHdrFamily.HDR_HLG
            else -> VideoHdrFamily.SDR
        }
        return VideoFamilyKey(codecFamily, hdrFamily)
    }

    private fun sameFrameRateBucket(a: Float, b: Float): Boolean {
        if (a <= 0f && b <= 0f) return true
        if (a <= 0f || b <= 0f) return false
        return kotlin.math.abs(a - b) <= 1.0f
    }

    private fun isFamilyHardwareCompatible(family: VideoFamilyKey, caps: VideoFamilyCaps): Boolean {
        val hdrOk = when (family.hdrFamily) {
            VideoHdrFamily.SDR -> true
            VideoHdrFamily.HDR_HLG -> caps.supportsHlg
            VideoHdrFamily.HDR_PQ -> caps.supportsHdr10
            VideoHdrFamily.DOLBY_VISION -> caps.supportsDv
        }
        if (!hdrOk) return false
        return when (family.codecFamily) {
            "avc" -> caps.hwAvc
            "hevc" -> caps.hwHevc
            "vp9" -> caps.hwVp9
            "av1" -> caps.hwAv1
            "dv" -> caps.supportsDv
            else -> true
        }
    }

    private fun familyRank(
        family: VideoFamilyKey,
        preferSafer: Boolean,
        hevcColorAmbiguous: Boolean = false
    ): Int {
        if (preferSafer) {
            return when (family.hdrFamily) {
                VideoHdrFamily.SDR -> when (family.codecFamily) {
                    "avc" -> 0
                    "hevc" -> 1
                    "vp9" -> 2
                    "av1" -> 3
                    else -> 4
                }
                VideoHdrFamily.HDR_HLG -> 5
                VideoHdrFamily.HDR_PQ -> 6
                VideoHdrFamily.DOLBY_VISION -> 7
            }
        }
        return when (family.hdrFamily) {
            VideoHdrFamily.SDR -> when (family.codecFamily) {
                "hevc" -> if (hevcColorAmbiguous) 2 else 0
                "avc" -> 1
                "vp9" -> 3
                "av1" -> 4
                else -> 5
            }
            VideoHdrFamily.HDR_HLG -> 6
            VideoHdrFamily.HDR_PQ -> 7
            VideoHdrFamily.DOLBY_VISION -> 8
        }
    }

    /**
     * Selects a single compatible `(groupIndex, codecFamily, hdrFamily)` for Auto ABR so
     * hardware decoders never switch codec/HDR profiles mid-stream.
     *
     * Note: Media3 HLS does not populate `Format.colorInfo` from `VIDEO-RANGE=PQ`, so when a
     * multivariant playlist mixes Dolby Vision/HDR with HEVC tracks whose `colorTransfer` is
     * unspecified (`-1`), HEVC SDR and HDR10+ PQ can collide in the same group. In that case
     * `avc/SDR` is preferred ahead of ambiguous `hevc` to guarantee a single SDR decoder family.
     *
     * When [preferSafer] is true (after a decoder error), ranks `avc SDR` ahead of `hevc SDR`
     * and avoids [excludedFamilies]. If all families are excluded, falls back to the
     * lowest-resolution/lowest-bitrate single supported track.
     */
    fun selectAutoVideoFamily(
        candidates: List<VideoTrackCandidate>,
        caps: VideoFamilyCaps,
        excludedFamilies: Set<VideoFamilyKey> = emptySet(),
        preferSafer: Boolean = false
    ): AutoVideoSelection? {
        val allSupported = candidates.filter { it.supported }
        if (allSupported.isEmpty()) return null
        val nonTrickPlay = allSupported.filter { (it.roleFlags and ROLE_FLAG_TRICK_PLAY) == 0 }
        val supported = if (nonTrickPlay.isNotEmpty()) nonTrickPlay else allSupported

        val hasHdrOrDv = supported.any { c ->
            val fam = classifyVideoFamily(c.mimeType, c.codecs, c.colorTransfer)
            fam.hdrFamily != VideoHdrFamily.SDR
        }
        val hasUnspecifiedHevc = supported.any { c ->
            classifyVideoCodecFamily(c.mimeType, c.codecs) == "hevc" && c.colorTransfer < 0
        }
        val hevcColorAmbiguous = hasHdrOrDv && hasUnspecifiedHevc

        val grouped = LinkedHashMap<Pair<Int, VideoFamilyKey>, MutableList<VideoTrackCandidate>>()
        for (c in supported) {
            val key = c.groupIndex to classifyVideoFamily(c.mimeType, c.codecs, c.colorTransfer)
            grouped.getOrPut(key) { ArrayList() }.add(c)
        }
        // Media3 HLS can expose #EXT-X-I-FRAME-STREAM-INF TrickPlay tracks with roleFlags=0 and
        // frameRate=-1 alongside real video tracks that carry positive frame rates.
        for ((_, list) in grouped) {
            if (list.any { it.frameRate > 0f }) {
                list.removeAll { it.frameRate <= 0f }
            }
            // Drop lower-resolution rungs that cost >= bitrate than a sharper rung at the same fps
            // (e.g. 720p24 @ 6.77 Mbps vs 1080p24 @ 6.30 Mbps), which would otherwise beat 1080p in ABR.
            if (list.size > 1) {
                val filtered = list.filter { a ->
                    if (a.width <= 0 || a.height <= 0 || a.bitrate <= 0) return@filter true
                    val aArea = a.width.toLong() * a.height.toLong()
                    list.none { b ->
                        b !== a &&
                            b.width > 0 && b.height > 0 && b.bitrate > 0 &&
                            b.width.toLong() * b.height.toLong() > aArea &&
                            b.bitrate <= a.bitrate &&
                            sameFrameRateBucket(a.frameRate, b.frameRate)
                    }
                }
                if (filtered.isNotEmpty()) {
                    list.clear()
                    list.addAll(filtered)
                }
            }
        }

        val nonExcluded = grouped.entries.filter { (key, _) -> key.second !in excludedFamilies }
        if (nonExcluded.isEmpty()) {
            // Single-family fallback during recovery: pin lowest resolution/bitrate rung.
            val safest = supported.minWithOrNull(
                compareBy<VideoTrackCandidate>(
                    { if (it.width > 0 && it.height > 0) it.width.toLong() * it.height.toLong() else Long.MAX_VALUE },
                    { if (it.bitrate > 0) it.bitrate else Int.MAX_VALUE },
                    { it.groupIndex },
                    { it.trackIndex }
                )
            ) ?: return null
            val fam = classifyVideoFamily(safest.mimeType, safest.codecs, safest.colorTransfer)
            return AutoVideoSelection(safest.groupIndex, listOf(safest.trackIndex), fam)
        }

        val hwCompatible = nonExcluded.filter { (key, _) -> isFamilyHardwareCompatible(key.second, caps) }
        val pool = if (hwCompatible.isNotEmpty()) hwCompatible else nonExcluded

        val best = pool.minWithOrNull(
            compareBy<Map.Entry<Pair<Int, VideoFamilyKey>, MutableList<VideoTrackCandidate>>>(
                { if (it.value.size > 1) 0 else 1 },
                { familyRank(it.key.second, preferSafer, hevcColorAmbiguous && it.key.second.codecFamily == "hevc" && it.key.second.hdrFamily == VideoHdrFamily.SDR) },
                { -it.value.size },
                { it.key.first }
            )
        ) ?: return null

        val indices = best.value.map { it.trackIndex }.sorted()
        return AutoVideoSelection(best.key.first, indices, best.key.second)
    }
}

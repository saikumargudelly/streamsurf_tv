package dev.veyra.tv.browser.media

import android.content.Context
import android.content.Intent
import dev.veyra.tv.browser.ui.ott.OttPlatform

/**
 * Helpers for Track A native playback:
 * - Bounded ring-buffer capture for direct media streams (.mp4, .mkv, .m3u8, .mpd) and subtitles (.vtt, .srt)
 * - Launching installed native OTT TV apps (e.g. Netflix, Prime Video) for Widevine L1 / HDR
 */
object ExternalMediaLauncher {

    data class CapturedRequestHeaders(
        val referer: String? = null,
        val origin: String? = null,
        val userAgent: String? = null,
        val acceptLanguage: String? = null
    )

    private const val MAX_DETECTED_STREAMS_PER_TAB = 12
    private const val MAX_DETECTED_SUBTITLES_PER_TAB = 8
    private const val MAX_TRACKED_TABS = 16
    private const val MAX_CAPTURED_HEADERS = 32
    private val detectedStreams = java.util.concurrent.ConcurrentHashMap<String, java.util.ArrayDeque<String>>()
    private val detectedSubtitles = java.util.concurrent.ConcurrentHashMap<String, java.util.ArrayDeque<String>>()
    private val capturedHeaders = java.util.concurrent.ConcurrentHashMap<String, CapturedRequestHeaders>()
    private val capturedHeaderOrder = java.util.ArrayDeque<String>()

    fun clearDetectedStreams(tabKey: String = "default") {
        detectedStreams.remove(tabKey)
        detectedSubtitles.remove(tabKey)
        synchronized(capturedHeaderOrder) {
            capturedHeaders.clear()
            capturedHeaderOrder.clear()
        }
    }

    /**
     * Records request headers (`Referer`, `Origin`, `User-Agent`, `Accept-Language`) for a detected
     * stream URL into a bounded in-memory map (never persisted to disk).
     */
    fun recordCapturedHeaders(url: String?, headers: Map<String, String>?) {
        if (url.isNullOrBlank() || headers.isNullOrEmpty()) return
        var referer: String? = null
        var origin: String? = null
        var userAgent: String? = null
        var acceptLanguage: String? = null
        for ((k, v) in headers) {
            if (v.isBlank()) continue
            when {
                k.equals("Referer", ignoreCase = true) -> referer = v.trim()
                k.equals("Origin", ignoreCase = true) -> origin = v.trim()
                k.equals("User-Agent", ignoreCase = true) -> userAgent = v.trim()
                k.equals("Accept-Language", ignoreCase = true) -> acceptLanguage = v.trim()
            }
        }
        if (referer == null && origin == null && userAgent == null && acceptLanguage == null) return
        val entry = CapturedRequestHeaders(
            referer = referer,
            origin = origin,
            userAgent = userAgent,
            acceptLanguage = acceptLanguage
        )
        synchronized(capturedHeaderOrder) {
            capturedHeaderOrder.remove(url)
            while (capturedHeaderOrder.size >= MAX_CAPTURED_HEADERS) {
                val oldest = capturedHeaderOrder.pollFirst() ?: break
                capturedHeaders.remove(oldest)
            }
            capturedHeaderOrder.addLast(url)
            capturedHeaders[url] = entry
        }
    }

    fun getCapturedHeaders(url: String?): CapturedRequestHeaders? {
        if (url.isNullOrBlank()) return null
        return capturedHeaders[url]
    }

    fun extractRefererHost(referer: String?): String {
        if (referer.isNullOrBlank()) return "none"
        return try {
            java.net.URI(referer.trim()).host?.takeIf { it.isNotBlank() } ?: "none"
        } catch (_: Throwable) {
            "none"
        }
    }

    /**
     * Single-pass check for the hot `shouldInterceptRequest` path: strips query/fragment and
     * lowercases [url] once, then records it in either the media stream or subtitle ring buffer.
     */
    fun recordMediaOrSubtitle(
        url: String?,
        tabKey: String = "default",
        requestHeaders: Map<String, String>? = null
    ): Boolean {
        if (url.isNullOrBlank()) return false
        val pathOnly = url.substringBefore('#').substringBefore('?').lowercase()
        if (resolveMediaMimeTypeFromPath(pathOnly) != null) {
            enqueueDetectedStream(url, tabKey)
            if (!requestHeaders.isNullOrEmpty()) {
                recordCapturedHeaders(url, requestHeaders)
            }
            return true
        }
        if (pathOnly.endsWith(".vtt") || pathOnly.endsWith(".srt")) {
            enqueueDetectedSubtitle(url, tabKey)
            return true
        }
        return false
    }

    /**
     * Checks [url] once against [resolveSubtitleMimeType] and records it if it is a direct
     * subtitle file (`.vtt` or `.srt`). Zero re-fetch, bounded ring buffer.
     */
    fun recordIfSubtitle(url: String?, tabKey: String = "default"): Boolean {
        if (url.isNullOrBlank() || resolveSubtitleMimeType(url) == null) return false
        enqueueDetectedSubtitle(url, tabKey)
        return true
    }

    private fun enqueueDetectedSubtitle(url: String, tabKey: String) {
        if (!detectedSubtitles.containsKey(tabKey) && detectedSubtitles.size >= MAX_TRACKED_TABS) {
            detectedSubtitles.keys.firstOrNull()?.let { detectedSubtitles.remove(it) }
        }
        val deque = detectedSubtitles.computeIfAbsent(tabKey) { java.util.ArrayDeque() }
        synchronized(deque) {
            if (deque.contains(url)) return
            if (deque.size >= MAX_DETECTED_SUBTITLES_PER_TAB) deque.removeFirst()
            deque.addLast(url)
        }
    }

    fun getSubtitleCandidates(tabKey: String = "default"): List<String> {
        val deque = detectedSubtitles[tabKey] ?: return emptyList()
        return synchronized(deque) {
            deque.toList()
        }
    }

    fun resolveSubtitleMimeType(url: String?): String? {
        if (url.isNullOrBlank()) return null
        val pathOnly = url.substringBefore('#').substringBefore('?').lowercase()
        return when {
            pathOnly.endsWith(".vtt") -> "text/vtt"
            pathOnly.endsWith(".srt") -> "application/x-subrip"
            else -> null
        }
    }

    /**
     * Checks [url] once against [resolveMediaMimeType] and records it if it is a direct media
     * stream or manifest. Preferred in the hot `shouldInterceptRequest` path to avoid parsing twice.
     */
    fun recordIfMediaStream(url: String?, tabKey: String = "default"): Boolean {
        if (url.isNullOrBlank() || resolveMediaMimeType(url) == null) return false
        enqueueDetectedStream(url, tabKey)
        return true
    }

    fun recordDetectedStream(url: String?, tabKey: String = "default") {
        recordIfMediaStream(url, tabKey)
    }

    private fun enqueueDetectedStream(url: String, tabKey: String) {
        if (!detectedStreams.containsKey(tabKey) && detectedStreams.size >= MAX_TRACKED_TABS) {
            detectedStreams.keys.firstOrNull()?.let { detectedStreams.remove(it) }
        }
        val deque = detectedStreams.computeIfAbsent(tabKey) { java.util.ArrayDeque() }
        synchronized(deque) {
            deque.remove(url)
            if (deque.size >= MAX_DETECTED_STREAMS_PER_TAB) deque.removeFirst()
            deque.addLast(url)
        }
    }

    fun getStreamCandidates(tabKey: String = "default"): List<String> {
        val deque = detectedStreams[tabKey] ?: return emptyList()
        return synchronized(deque) {
            deque.descendingIterator().asSequence().toList()
        }.sortedByDescending { streamPriorityScore(it) }
    }

    /**
     * Ranks detected stream URLs so master/multivariant playlists are strongly preferred
     * over video-only, audio-only, subtitle, or chunklist sub-playlists.
     */
    private fun streamPriorityScore(url: String): Int {
        val path = url.substringBefore('#').substringBefore('?').lowercase()
        val name = path.substringAfterLast('/')
        val isSubOrAudio = path.contains("/audio/") || path.contains("/subtitle") ||
            path.contains("/caption") || path.contains("/sub/") || path.contains("/subs/") ||
            name.contains("audio") || name.contains("subtitle") ||
            name.contains("caption") || name.startsWith("sub_") || name.startsWith("subs_")
        if (isSubOrAudio) return 0
        if (name.contains("master") || name.contains("manifest")) return 5
        val isVariant = name.startsWith("video_") || name.contains("chunklist") ||
            path.contains("/720p/") || path.contains("/1080p/") || path.contains("/1440p/") ||
            path.contains("/2160p/") || path.contains("/4k/") || path.contains("/video/") ||
            name.contains("_720p") || name.contains("_1080p") || name.contains("_1440p") ||
            name.contains("_1600p") || name.contains("_2160p") || name.contains("_4k") ||
            name.contains("-720p") || name.contains("-1080p") || name.contains("-1440p") ||
            name.contains("-1600p") || name.contains("-2160p") || name.contains("-4k")
        if (isVariant) return 2
        val isMaster = name.contains("index") || name.contains("playlist")
        if (isMaster) return 5
        return 3
    }

    /**
     * Finds a matching `audio_*` `.m3u8` from the same directory prefix as [videoUrl], if present.
     */
    fun findAudioFallbackUrl(videoUrl: String, tabKey: String = "default"): String? {
        val vName = videoUrl.substringBefore('#').substringBefore('?').substringAfterLast('/').lowercase()
        if (vName.contains("master") || vName.contains("manifest")) return null
        val prefix = MediaPlayerHelper.directoryPrefix(videoUrl) ?: return null
        val deque = detectedStreams[tabKey] ?: return null
        return synchronized(deque) {
            deque.descendingIterator().asSequence().firstOrNull { candidate ->
                if (candidate == videoUrl) return@firstOrNull false
                val cPrefix = MediaPlayerHelper.directoryPrefix(candidate) ?: return@firstOrNull false
                if (cPrefix != prefix) return@firstOrNull false
                val name = candidate.substringBefore('#').substringBefore('?').substringAfterLast('/').lowercase()
                name.contains("audio") && name.endsWith(".m3u8")
            }
        }
    }

    fun getLatestDetectedStream(tabKey: String = "default"): String? =
        getStreamCandidates(tabKey).firstOrNull()

    /**
     * Maps a direct media URL path extension to its canonical MIME type, or null if not a direct
     * media URL. Skips streaming segments (`.ts`, `.m4s`, `.cmfv`, `.cmfa`).
     *
     * Note: Extensionless manifests cannot be verified by `Content-Type` inside
     * `shouldInterceptRequest` without double-fetching (which can break single-use signed tokens
     * or CORS), so we rely strictly on safe extension/path hints.
     */
    fun resolveMediaMimeType(url: String?): String? {
        if (url.isNullOrBlank()) return null
        return resolveMediaMimeTypeFromPath(url.substringBefore('#').substringBefore('?').lowercase())
    }

    private fun resolveMediaMimeTypeFromPath(pathOnly: String): String? {
        if (pathOnly.endsWith(".ts") ||
            pathOnly.endsWith(".m4s") ||
            pathOnly.endsWith(".cmfv") ||
            pathOnly.endsWith(".cmfa")
        ) {
            return null
        }
        return when {
            pathOnly.endsWith(".mp4") || pathOnly.endsWith(".m4v") -> "video/mp4"
            pathOnly.endsWith(".mkv") -> "video/x-matroska"
            pathOnly.endsWith(".webm") -> "video/webm"
            pathOnly.endsWith(".mov") -> "video/quicktime"
            pathOnly.endsWith(".avi") -> "video/x-msvideo"
            pathOnly.endsWith(".flv") -> "video/x-flv"
            pathOnly.endsWith(".m3u8") -> "application/vnd.apple.mpegurl"
            pathOnly.endsWith(".mpd") -> "application/dash+xml"
            else -> null
        }
    }

    /**
     * Returns a launch intent for the first installed native TV package matching [platform], or null.
     */
    fun resolveNativeOttLaunchIntent(context: Context, platform: OttPlatform): Intent? {
        val pm = context.packageManager
        for (pkg in platform.nativePackages) {
            val launchIntent = try {
                pm.getLaunchIntentForPackage(pkg)
            } catch (_: Throwable) {
                null
            }
            if (launchIntent != null) {
                launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                return launchIntent
            }
        }
        return null
    }
}

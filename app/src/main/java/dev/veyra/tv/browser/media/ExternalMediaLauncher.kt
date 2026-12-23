package dev.veyra.tv.browser.media

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import dev.veyra.tv.browser.ui.ott.OttPlatform

/**
 * Helpers for Track A native playback handoff:
 * - Launching direct media streams (.mp4, .mkv, .m3u8, .mpd) in an external video player
 * - Launching installed native OTT TV apps (e.g. Netflix, Prime Video) for Widevine L1 / HDR
 */
object ExternalMediaLauncher {

    const val NO_PLAYER_TOAST = "No external player installed (install Just Player or VLC)"
    private const val MAX_DETECTED_STREAMS_PER_TAB = 12
    private const val MAX_TRACKED_TABS = 16
    private val detectedStreams = java.util.concurrent.ConcurrentHashMap<String, java.util.ArrayDeque<String>>()

    fun clearDetectedStreams(tabKey: String = "default") {
        detectedStreams.remove(tabKey)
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
            if (deque.lastOrNull() == url) return
            if (deque.size >= MAX_DETECTED_STREAMS_PER_TAB) deque.removeFirst()
            deque.addLast(url)
        }
    }

    fun getLatestDetectedStream(tabKey: String = "default"): String? {
        val deque = detectedStreams[tabKey] ?: return null
        return synchronized(deque) { deque.lastOrNull() }
    }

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
        val pathOnly = url.substringBefore('#').substringBefore('?').lowercase()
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
     * Launches [url] in an external video player using ACTION_VIEW.
     * Uses a chooser only when multiple non-browser handlers match.
     * Returns true if a handler was launched, false if no compatible external player is installed.
     */
    @Suppress("DEPRECATION")
    fun openInExternalPlayer(
        context: Context,
        url: String,
        explicitMimeType: String? = null
    ): Boolean {
        val mime = explicitMimeType?.takeIf { it.isNotBlank() } ?: resolveMediaMimeType(url) ?: "video/*"
        val uri = try {
            Uri.parse(url)
        } catch (_: Throwable) {
            return false
        }
        val scheme = uri.scheme?.lowercase()
        if (scheme != "http" && scheme != "https") return false

        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, mime)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }

        val pm = context.packageManager
        val selfPkg = context.packageName
        val matches = try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.queryIntentActivities(
                    intent,
                    PackageManager.ResolveInfoFlags.of(PackageManager.MATCH_DEFAULT_ONLY.toLong())
                )
            } else {
                pm.queryIntentActivities(intent, PackageManager.MATCH_DEFAULT_ONLY)
            }
        } catch (_: Throwable) {
            emptyList()
        }.filter { info ->
            val pkg = info.activityInfo?.packageName
            pkg != null && pkg != selfPkg
        }

        if (matches.isEmpty()) {
            // Double-check resolveActivity as a fallback
            val resolved = try {
                intent.resolveActivity(pm)
            } catch (_: Throwable) {
                null
            }
            if (resolved == null || resolved.packageName == selfPkg) {
                return false
            }
            return try {
                context.startActivity(intent)
                true
            } catch (_: Throwable) {
                false
            }
        }

        return try {
            if (matches.size == 1) {
                val target = matches[0].activityInfo
                intent.setClassName(target.packageName, target.name)
                context.startActivity(intent)
            } else {
                val chooser = Intent.createChooser(intent, "Open video with").apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                context.startActivity(chooser)
            }
            true
        } catch (_: Throwable) {
            false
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

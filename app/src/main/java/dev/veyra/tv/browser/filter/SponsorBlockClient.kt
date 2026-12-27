package dev.veyra.tv.browser.filter

import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.LinkedHashMap
import java.util.concurrent.Executors

/**
 * Privacy-preserving k-anonymity SponsorBlock client for YouTube TV (`/tv`).
 *
 * Only the first 4 lowercase hex characters of `SHA-256(videoId)` leave the device;
 * exact `videoID` matching happens locally. Results (including empty responses) are
 * cached in a bounded 32-entry LRU cache.
 */
object SponsorBlockClient {

    const val MAX_CACHE_ENTRIES = 32
    const val MAX_RESPONSE_BYTES = 256 * 1024 // 256 KB cap
    private const val CONNECT_TIMEOUT_MS = 2_500
    private const val READ_TIMEOUT_MS = 3_000
    private const val API_BASE = "https://sponsor.ajay.app/api/skipSegments/"
    private const val CATEGORIES_QUERY =
        "?categories=%5B%22sponsor%22,%22intro%22,%22outro%22,%22selfpromo%22%5D"

    val SUPPORTED_CATEGORIES = setOf("sponsor", "intro", "outro", "selfpromo")

    private val VIDEO_ID_REGEX = Regex("^[A-Za-z0-9_-]{11}$")
    private val V_PARAM_REGEX = Regex("[?&#]v=([A-Za-z0-9_-]{11})(?:[&#]|$)")
    private val SHORTS_REGEX = Regex("/shorts/([A-Za-z0-9_-]{11})(?:[/?#]|$)")
    private val YOUTU_BE_REGEX = Regex("youtu\\.be/([A-Za-z0-9_-]{11})(?:[/?#]|$)", RegexOption.IGNORE_CASE)

    data class SkipSegment(
        val startSeconds: Double,
        val endSeconds: Double,
        val category: String
    )

    private val cacheLock = Any()
    private val segmentCache = object : LinkedHashMap<String, List<SkipSegment>>(MAX_CACHE_ENTRIES, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, List<SkipSegment>>?): Boolean {
            return size > MAX_CACHE_ENTRIES
        }
    }

    private val executor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "VeyraSponsorBlock").apply {
            isDaemon = true
            priority = Thread.NORM_PRIORITY - 1
        }
    }

    fun formatSkipToast(category: String): String {
        return when (category.lowercase()) {
            "sponsor" -> "Skipped sponsor"
            "intro" -> "Skipped intro"
            "outro" -> "Skipped outro"
            "selfpromo" -> "Skipped self-promo"
            else -> "Skipped segment"
        }
    }

    fun extractYouTubeVideoId(url: String?): String? {
        if (url.isNullOrBlank()) return null
        val trimmed = url.trim()
        if (VIDEO_ID_REGEX.matches(trimmed)) return trimmed
        V_PARAM_REGEX.find(trimmed)?.groupValues?.get(1)?.let { return it }
        SHORTS_REGEX.find(trimmed)?.groupValues?.get(1)?.let { return it }
        YOUTU_BE_REGEX.find(trimmed)?.groupValues?.get(1)?.let { return it }
        return null
    }

    fun sha256HexPrefix(videoId: String, prefixLength: Int = 4): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(videoId.toByteArray(Charsets.UTF_8))
        val sb = StringBuilder(prefixLength.coerceAtLeast(1))
        val hex = "0123456789abcdef"
        for (b in digest) {
            if (sb.length >= prefixLength) break
            val v = b.toInt() and 0xFF
            sb.append(hex[v ushr 4])
            if (sb.length >= prefixLength) break
            sb.append(hex[v and 0x0F])
        }
        return sb.toString()
    }

    fun parseSkipSegments(jsonBody: String, targetVideoId: String): List<SkipSegment> {
        if (jsonBody.isBlank() || targetVideoId.isBlank()) return emptyList()
        return try {
            val root = JSONArray(jsonBody)
            val segments = ArrayList<SkipSegment>()
            for (i in 0 until root.length()) {
                val entry = root.optJSONObject(i) ?: continue
                if (entry.optString("videoID", "") != targetVideoId) continue
                val segArr = entry.optJSONArray("segments") ?: continue
                for (j in 0 until segArr.length()) {
                    val segObj = segArr.optJSONObject(j) ?: continue
                    val category = segObj.optString("category", "").lowercase()
                    if (!SUPPORTED_CATEGORIES.contains(category)) continue
                    val times = segObj.optJSONArray("segment") ?: continue
                    if (times.length() < 2) continue
                    val start = times.optDouble(0, Double.NaN)
                    val end = times.optDouble(1, Double.NaN)
                    if (!start.isFinite() || !end.isFinite() || start < 0.0 || end - start < 1.0) continue
                    segments.add(SkipSegment(startSeconds = start, endSeconds = end, category = category))
                }
            }
            segments.sortedBy { it.startSeconds }
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun toJson(segments: List<SkipSegment>): String {
        val arr = JSONArray()
        for (seg in segments) {
            arr.put(
                JSONObject().apply {
                    put("start", seg.startSeconds)
                    put("end", seg.endSeconds)
                    put("category", seg.category)
                }
            )
        }
        return arr.toString()
    }

    internal fun getCachedForTest(videoId: String): List<SkipSegment>? =
        synchronized(cacheLock) { segmentCache[videoId] }

    internal fun putCachedForTest(videoId: String, segments: List<SkipSegment>) {
        synchronized(cacheLock) { segmentCache[videoId] = segments }
    }

    internal fun clearCacheForTest() {
        synchronized(cacheLock) { segmentCache.clear() }
    }

    internal fun cacheSizeForTest(): Int = synchronized(cacheLock) { segmentCache.size }

    fun fetchSegmentsAsync(videoId: String, onResult: (List<SkipSegment>) -> Unit) {
        val validId = extractYouTubeVideoId(videoId) ?: return
        synchronized(cacheLock) {
            segmentCache[validId]?.let { cached ->
                onResult(cached)
                return
            }
        }
        executor.execute {
            val result = fetchSegmentsBlocking(validId)
            if (result != null) {
                synchronized(cacheLock) {
                    segmentCache[validId] = result
                }
                onResult(result)
            }
        }
    }

    private fun fetchSegmentsBlocking(videoId: String): List<SkipSegment>? {
        val prefix = sha256HexPrefix(videoId, 4)
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL("$API_BASE$prefix$CATEGORIES_QUERY").openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                setRequestProperty("Accept", "application/json")
            }
            when (conn.responseCode) {
                HttpURLConnection.HTTP_OK -> {
                    val bytes = readBounded(conn.inputStream, MAX_RESPONSE_BYTES) ?: return null
                    parseSkipSegments(bytes.toString(Charsets.UTF_8), videoId)
                }
                HttpURLConnection.HTTP_NOT_FOUND -> emptyList()
                else -> null
            }
        } catch (_: Throwable) {
            null
        } finally {
            try {
                conn?.disconnect()
            } catch (_: Throwable) {}
        }
    }

    private fun readBounded(stream: java.io.InputStream, maxBytes: Int): ByteArray? {
        stream.use { input ->
            val out = ByteArrayOutputStream(minOf(maxBytes, 8_192))
            val buf = ByteArray(4_096)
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

    /**
     * Lightweight, event-driven SponsorBlock bridge script injected ONLY on `youtube.com/tv`
     * when the user explicitly enables SponsorBlock in Home Settings.
     *
     * Guards against `NaN`/invalid `video.duration` and clamps target seek time to
     * `Math.min(seg.end, video.duration - 0.5)` to prevent outro seek loops.
     */
    fun buildYouTubeTvBridgeScript(): String = """
        (function(){
          try {
            if (window.__veyra_sb_active) {
              if (window.__veyraCheckSponsorVideo) window.__veyraCheckSponsorVideo();
              return;
            }
            window.__veyra_sb_active = true;
            var curId = '';
            var segs = [];
            var skipped = {};
            var attachedVideo = null;

            function readVideoId() {
              var s = (location.hash || '') + '&' + (location.search || '');
              var m = s.match(/[?&#]v=([A-Za-z0-9_-]{11})(?:[&#]|$)/);
              return m ? m[1] : '';
            }

            window.__veyraSetSponsorSegments = function(vid, list) {
              if (vid !== curId) return;
              segs = Array.isArray(list) ? list : [];
              skipped = {};
            };

            function onTimeUpdate(e) {
              try {
                var v = e.target;
                if (!v || !segs.length || v.seeking) return;
                if (!Number.isFinite(v.duration) || v.duration <= 0.5) return;
                var t = v.currentTime;
                if (!Number.isFinite(t)) return;
                for (var i = 0; i < segs.length; i++) {
                  var seg = segs[i];
                  var key = i + ':' + seg.start + ':' + seg.end;
                  if (skipped[key]) continue;
                  var targetEnd = Math.min(seg.end, v.duration - 0.5);
                  if (targetEnd <= seg.start + 0.25) continue;
                  if (t >= seg.start && t < targetEnd - 0.1) {
                    skipped[key] = true;
                    window.__veyra_sb_skip_until = Date.now() + 1500;
                    v.currentTime = targetEnd;
                    if (window.__veyraYtBridge && typeof window.__veyraYtBridge.postMessage === 'function') {
                      window.__veyraYtBridge.postMessage(JSON.stringify({ type: 'onSponsorBlockSkipped', category: seg.category || 'sponsor' }));
                    }
                    break;
                  }
                }
              } catch(err) {}
            }

            function bindVideo() {
              var v = document.querySelector('video');
              if (v && v !== attachedVideo) {
                if (attachedVideo) {
                  try { attachedVideo.removeEventListener('timeupdate', onTimeUpdate); } catch(err) {}
                }
                attachedVideo = v;
                v.addEventListener('timeupdate', onTimeUpdate);
                v.addEventListener('loadedmetadata', checkVideo);
              }
            }

            function checkVideo() {
              bindVideo();
              var vid = readVideoId();
              if (vid && vid !== curId) {
                curId = vid;
                segs = [];
                skipped = {};
                if (window.__veyraYtBridge && typeof window.__veyraYtBridge.postMessage === 'function') {
                  window.__veyraYtBridge.postMessage(JSON.stringify({ type: 'onSponsorBlockVideoChanged', videoId: vid }));
                }
              }
            }

            window.__veyraCheckSponsorVideo = checkVideo;
            window.addEventListener('hashchange', checkVideo, true);
            window.addEventListener('popstate', checkVideo, true);
            document.addEventListener('play', checkVideo, true);
            checkVideo();
          } catch(e) {}
        })();
    """.trimIndent()
}

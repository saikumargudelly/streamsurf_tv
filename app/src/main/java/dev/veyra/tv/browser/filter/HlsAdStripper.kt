package dev.veyra.tv.browser.filter

import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import java.io.ByteArrayInputStream

/**
 * Pure-Kotlin HLS (`.m3u8`) media playlist SSAI ad-stripper with strict fail-open semantics.
 *
 * Strips server-side ad insertion ranges delimited by:
 * - `#EXT-X-CUE-OUT` / `#EXT-X-CUE-OUT-CONT` through `#EXT-X-CUE-IN`
 * - `#EXT-X-DATERANGE` with `SCTE35-OUT` through `SCTE35-IN` / `#EXT-X-CUE-IN` / `#EXT-X-DISCONTINUITY`
 * - `#EXT-X-SCTE35` / `#EXT-OATCLS-SCTE35` ad blocks
 *
 * Skips master playlists, DRM-protected streams, OTT platforms, ad-stitch hosts, and any request
 * carrying an `Authorization` header. Preserves relative segment URLs, non-DRM `#EXT-X-KEY` /
 * `#EXT-X-MAP` declarations, `#EXT-X-DISCONTINUITY` integrity, and increments
 * `#EXT-X-MEDIA-SEQUENCE` when leading ad segments are removed.
 */
object HlsAdStripper {

    const val MAX_MANIFEST_BYTES = ManifestFetchGuard.MAX_MANIFEST_BYTES

    private val ALLOWED_CONTENT_TYPES = listOf(
        "mpegurl",
        "m3u",
        "text/plain",
        "octet-stream"
    )

    private val DATERANGE_ID_REGEX = Regex("""ID="([^"]+)"""")

    data class StripResult(
        val content: String,
        val changed: Boolean,
        val strippedSegments: Int,
        val leadingSegmentsRemoved: Int
    )

    fun hasAuthorizationHeader(headers: Map<String, String>?): Boolean =
        ManifestFetchGuard.hasAuthorizationHeader(headers)

    fun isEligibleManifestRequest(
        url: String,
        requestHost: String,
        mainUrl: String?,
        method: String?,
        requestHeaders: Map<String, String>? = null
    ): Boolean = ManifestFetchGuard.isEligibleManifestRequest(
        url = url,
        extension = ".m3u8",
        requestHost = requestHost,
        mainUrl = mainUrl,
        method = method,
        requestHeaders = requestHeaders
    )

    /**
     * Fetches and strips SSAI ad ranges from an eligible `.m3u8` media playlist.
     * Returns `null` (fail open) on any skip condition, non-200 response, timeout, or parse edge case.
     */
    fun maybeStripManifest(
        url: String,
        request: WebResourceRequest,
        mainUrl: String?
    ): WebResourceResponse? {
        val requestHost = request.url?.host ?: return null
        val headers = request.requestHeaders
        if (!isEligibleManifestRequest(url, requestHost, mainUrl, request.method, headers)) {
            return null
        }

        val manifestText = ManifestFetchGuard.fetchManifestText(
            url = url,
            requestHeaders = headers,
            allowedContentTypes = ALLOWED_CONTENT_TYPES
        ) ?: return null

        val result = stripAds(manifestText)
        if (!result.changed) return null

        val reqOrigin = ResourceType.findHeaderIgnoreCase(headers, "Origin")
            ?: mainUrl?.let { doc ->
                ContentBlocker.extractHostFromUrl(doc)?.let { "https://$it" }
            }
        val respHeaders = ContentBlocker.buildResponseHeaders(
            mimeType = "application/vnd.apple.mpegurl",
            requestOrigin = reqOrigin,
            maxAgeSeconds = 0
        )
        return WebResourceResponse(
            "application/vnd.apple.mpegurl",
            "UTF-8",
            200,
            "OK",
            respHeaders,
            ByteArrayInputStream(result.content.toByteArray(Charsets.UTF_8))
        )
    }

    /**
     * Pure-Kotlin HLS media playlist SSAI ad-block stripper.
     */
    fun stripAds(manifestText: String): StripResult {
        val cleaned = manifestText.removePrefix("\uFEFF")
        val trimmedStart = cleaned.trimStart()
        if (!trimmedStart.startsWith("#EXTM3U")) {
            return unchanged(manifestText)
        }

        val upperCheck = cleaned.uppercase()
        // Never rewrite master playlists
        if (upperCheck.contains("#EXT-X-STREAM-INF:") || upperCheck.contains("#EXT-X-I-FRAME-STREAM-INF:")) {
            return unchanged(manifestText)
        }
        // Fail open on DRM-encrypted playlists
        if (upperCheck.contains("METHOD=SAMPLE-AES") ||
            upperCheck.contains("WIDEVINE") ||
            upperCheck.contains("FAIRPLAY") ||
            upperCheck.contains("PLAYREADY")
        ) {
            return unchanged(manifestText)
        }
        // Zero-cost fast path when no ad-break tags are present
        if (!upperCheck.contains("#EXT-X-CUE-OUT") &&
            !upperCheck.contains("#EXT-X-SCTE35") &&
            !upperCheck.contains("#EXT-OATCLS-SCTE35") &&
            !upperCheck.contains("SCTE35-OUT")
        ) {
            return unchanged(manifestText)
        }

        val lineEnding = if (cleaned.contains("\r\n")) "\r\n" else "\n"
        val lines = cleaned.replace("\r\n", "\n").split('\n')
        val out = ArrayList<String>(lines.size)

        var inAdBlock = false
        var activeDateRangeId: String? = null
        var inScte35Block = false
        var seenContentSegment = false
        var keptSegments = 0
        var strippedSegments = 0
        var leadingSegmentsRemoved = 0
        var needsDiscontinuity = false
        var lastEmittedDiscontinuity = false
        var carriedKeyLine: String? = null
        var carriedMapLine: String? = null
        var mediaSeqIdx = -1
        var mediaSeqVal = 0L

        for (rawLine in lines) {
            val line = rawLine.trim()
            if (line.isEmpty()) continue
            val upper = line.uppercase()

            // Track #EXT-X-MEDIA-SEQUENCE so leading ad removals stay synced
            if (upper.startsWith("#EXT-X-MEDIA-SEQUENCE:")) {
                val parsed = line.substringAfter(':').trim().toLongOrNull()
                if (parsed != null) {
                    mediaSeqIdx = out.size
                    mediaSeqVal = parsed
                }
                out.add(rawLine.trimEnd('\r'))
                lastEmittedDiscontinuity = false
                continue
            }

            // Explicit cue-out start/continuation
            if (upper.startsWith("#EXT-X-CUE-OUT-CONT") || upper.startsWith("#EXT-X-CUE-OUT")) {
                inAdBlock = true
                continue
            }

            // Explicit cue-in ends ad range
            if (upper.startsWith("#EXT-X-CUE-IN")) {
                if (inAdBlock || inScte35Block || activeDateRangeId != null) {
                    inAdBlock = false
                    inScte35Block = false
                    activeDateRangeId = null
                    if (seenContentSegment) {
                        needsDiscontinuity = true
                    }
                }
                continue
            }

            // SCTE35 tags
            if (upper.startsWith("#EXT-X-SCTE35") || upper.startsWith("#EXT-OATCLS-SCTE35")) {
                inScte35Block = true
                inAdBlock = true
                continue
            }

            // DateRange SCTE35-OUT / SCTE35-IN
            if (upper.startsWith("#EXT-X-DATERANGE:")) {
                val drId = DATERANGE_ID_REGEX.find(line)?.groupValues?.get(1)
                if (upper.contains("SCTE35-OUT")) {
                    inAdBlock = true
                    activeDateRangeId = drId ?: ""
                    continue
                }
                if (upper.contains("SCTE35-IN") &&
                    (activeDateRangeId == null || drId == null || activeDateRangeId.isEmpty() || activeDateRangeId == drId)
                ) {
                    inAdBlock = false
                    inScte35Block = false
                    activeDateRangeId = null
                    if (seenContentSegment) {
                        needsDiscontinuity = true
                    }
                    continue
                }
                if (inAdBlock) continue
            }

            // Discontinuity handling
            if (upper == "#EXT-X-DISCONTINUITY") {
                if (inScte35Block || activeDateRangeId != null) {
                    inAdBlock = false
                    inScte35Block = false
                    activeDateRangeId = null
                    if (seenContentSegment) {
                        needsDiscontinuity = true
                    }
                    continue
                }
                if (inAdBlock) {
                    continue
                }
                if (!lastEmittedDiscontinuity && seenContentSegment) {
                    out.add("#EXT-X-DISCONTINUITY")
                    lastEmittedDiscontinuity = true
                    needsDiscontinuity = false
                }
                continue
            }

            // Preserve sticky non-DRM #EXT-X-KEY / #EXT-X-MAP encountered inside skipped ad blocks
            if (inAdBlock) {
                if (upper.startsWith("#EXT-X-KEY:")) {
                    carriedKeyLine = line
                } else if (upper.startsWith("#EXT-X-MAP:")) {
                    carriedMapLine = line
                } else if (upper.startsWith("#EXT-X-ENDLIST")) {
                    // Never drop stream terminator
                    inAdBlock = false
                    inScte35Block = false
                    activeDateRangeId = null
                    out.add(line)
                    lastEmittedDiscontinuity = false
                } else if (!line.startsWith("#")) {
                    strippedSegments++
                    if (!seenContentSegment) {
                        leadingSegmentsRemoved++
                    }
                }
                continue
            }

            // Flush deferred discontinuity and sticky key/map right before next content segment/EXTINF
            if (upper.startsWith("#EXTINF:") || !line.startsWith("#")) {
                if (needsDiscontinuity) {
                    if (!lastEmittedDiscontinuity) {
                        out.add("#EXT-X-DISCONTINUITY")
                        lastEmittedDiscontinuity = true
                    }
                    needsDiscontinuity = false
                }
                carriedKeyLine?.let {
                    out.add(it)
                    carriedKeyLine = null
                    lastEmittedDiscontinuity = false
                }
                carriedMapLine?.let {
                    out.add(it)
                    carriedMapLine = null
                    lastEmittedDiscontinuity = false
                }
            }

            if (!line.startsWith("#")) {
                seenContentSegment = true
                keptSegments++
                lastEmittedDiscontinuity = false
            } else if (upper.startsWith("#EXT-X-DISCONTINUITY-SEQUENCE:")) {
                lastEmittedDiscontinuity = false
            } else if (!upper.startsWith("#EXTINF:") && !upper.startsWith("#EXT-X-BYTERANGE:") && !upper.startsWith("#EXT-X-PROGRAM-DATE-TIME:")) {
                lastEmittedDiscontinuity = false
            }

            out.add(line)
        }

        // Fail open if nothing was stripped or if stripping would empty the playlist
        if (strippedSegments == 0 || keptSegments == 0) {
            return unchanged(manifestText)
        }

        // Guardrail: increment #EXT-X-MEDIA-SEQUENCE when leading ad segments are removed
        if (leadingSegmentsRemoved > 0) {
            if (mediaSeqIdx >= 0) {
                out[mediaSeqIdx] = "#EXT-X-MEDIA-SEQUENCE:${mediaSeqVal + leadingSegmentsRemoved}"
            } else if (out.isNotEmpty() && out[0].startsWith("#EXTM3U", ignoreCase = true)) {
                out.add(1, "#EXT-X-MEDIA-SEQUENCE:$leadingSegmentsRemoved")
            }
        }

        val rebuilt = out.joinToString(lineEnding) + lineEnding
        return StripResult(
            content = rebuilt,
            changed = true,
            strippedSegments = strippedSegments,
            leadingSegmentsRemoved = leadingSegmentsRemoved
        )
    }

    private fun unchanged(original: String): StripResult =
        StripResult(content = original, changed = false, strippedSegments = 0, leadingSegmentsRemoved = 0)
}

package dev.veyra.tv.browser.filter

import android.net.Uri
import android.webkit.WebResourceRequest

/**
 * Categorization of web subresource types for filter rule matching and ad evaluation.
 */
enum class ResourceType(val filterOption: Int) {
    UNKNOWN(0),
    SCRIPT(1),
    IMAGE(2),
    CSS(4),
    XMLHTTPREQUEST(0x10),
    SUBDOCUMENT(0x40),
    FONT(0x80000),
    MEDIA(0x100000);

    companion object {
        fun from(request: WebResourceRequest?): ResourceType {
            if (request == null) return UNKNOWN
            return fromHeaders(request.url?.toString(), request.requestHeaders)
        }

        /**
         * Pure-Kotlin resource type classifier using Sec-Fetch-Dest, Accept, and URL path extensions.
         * Fully unit-testable without Android Uri.
         */
        fun fromHeaders(url: String?, headers: Map<String, String>?): ResourceType {
            if (headers != null && headers.isNotEmpty()) {
                val dest = findHeaderIgnoreCase(headers, "Sec-Fetch-Dest")?.lowercase()?.trim()
                if (!dest.isNullOrEmpty()) {
                    when (dest) {
                        "script", "worker", "sharedworker", "serviceworker" -> return SCRIPT
                        "iframe", "frame", "embed", "object" -> return SUBDOCUMENT
                        "image" -> return IMAGE
                        "style" -> return CSS
                        "font" -> return FONT
                        "video", "audio" -> return MEDIA
                        "empty" -> {
                            // Fall through to URL extension first for media chunks fetched via XHR/fetch
                            val extType = fromUrlPath(url)
                            return if (extType != UNKNOWN) extType else XMLHTTPREQUEST
                        }
                    }
                }
                val extType = fromUrlPath(url)
                if (extType != UNKNOWN) return extType

                val accept = findHeaderIgnoreCase(headers, "Accept")?.lowercase()
                if (!accept.isNullOrEmpty()) {
                    when {
                        accept.contains("text/css") -> return CSS
                        accept.contains("image/") -> return IMAGE
                        accept.contains("javascript") -> return SCRIPT
                        accept.contains("font/") -> return FONT
                        accept.contains("video/") || accept.contains("audio/") ||
                            accept.contains("mpegurl") || accept.contains("dash+xml") -> return MEDIA
                        accept.contains("text/html") || accept.contains("application/xhtml") -> return SUBDOCUMENT
                    }
                }
                return UNKNOWN
            }
            return fromUrlPath(url)
        }

        fun findHeaderIgnoreCase(headers: Map<String, String>?, name: String): String? {
            if (headers == null) return null
            headers[name]?.let { return it }
            for ((k, v) in headers) {
                if (k.equals(name, ignoreCase = true)) return v
            }
            return null
        }

        fun fromUrlPath(url: String?): ResourceType {
            if (url.isNullOrBlank()) return UNKNOWN
            val qIdx = url.indexOf('?')
            val pathEnd = if (qIdx >= 0) qIdx else url.length
            val hashIdx = url.indexOf('#')
            val effectiveEnd = if (hashIdx in 0 until pathEnd) hashIdx else pathEnd
            val path = url.substring(0, effectiveEnd).lowercase()
            return when {
                path.endsWith(".js") || path.endsWith(".mjs") || path.contains("/js/") -> SCRIPT
                path.endsWith(".css") -> CSS
                path.endsWith(".png") || path.endsWith(".jpg") || path.endsWith(".jpeg") ||
                    path.endsWith(".gif") || path.endsWith(".webp") || path.endsWith(".svg") ||
                    path.endsWith(".ico") || path.endsWith(".avif") -> IMAGE
                path.endsWith(".woff") || path.endsWith(".woff2") || path.endsWith(".ttf") || path.endsWith(".otf") -> FONT
                path.endsWith(".mp4") || path.endsWith(".mpd") || path.endsWith(".m3u8") ||
                    path.endsWith(".m4s") || path.endsWith(".ts") || path.endsWith(".webm") ||
                    path.endsWith(".ogg") || path.endsWith(".m4a") || path.endsWith(".vtt") ||
                    path.endsWith(".srt") || path.endsWith(".key") -> MEDIA
                else -> UNKNOWN
            }
        }

        fun from(uri: Uri?): ResourceType? {
            if (uri == null) return null
            return fromUrlPath(uri.path)
        }
    }
}

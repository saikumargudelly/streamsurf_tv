package dev.veyra.tv.browser.filter

import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import org.w3c.dom.Document
import org.w3c.dom.Element
import org.w3c.dom.Node
import org.xml.sax.EntityResolver
import org.xml.sax.InputSource
import java.io.ByteArrayInputStream
import java.io.StringReader
import java.io.StringWriter
import javax.xml.XMLConstants
import javax.xml.parsers.DocumentBuilderFactory
import javax.xml.transform.OutputKeys
import javax.xml.transform.TransformerFactory
import javax.xml.transform.dom.DOMSource
import javax.xml.transform.stream.StreamResult

/**
 * MPEG-DASH (`.mpd`) SSAI ad-`<Period>` stripper with strict fail-open semantics.
 *
 * Uses Android + JVM built-in XXE-hardened `DocumentBuilderFactory` (zero new dependencies).
 * Skips DRM-protected manifests, OTT platforms, ad-stitch hosts, and `Authorization`-bearing
 * requests. Fails open if zero content `<Period>` elements remain or on any parse/IO error.
 */
object DashAdStripper {

    private val ALLOWED_CONTENT_TYPES = listOf(
        "dash+xml",
        "application/xml",
        "text/xml",
        "text/plain",
        "octet-stream"
    )

    private val AD_MARKER_REGEX = Regex(
        """(^|[-_:/\s])(ad|ads|advert|adbreak|ad[_-]?break|preroll|pre[_-]?roll|midroll|mid[_-]?roll|postroll|post[_-]?roll|bumper|ssai|vast|vmap|sponsor)($|[-_:/\s0-9])""",
        RegexOption.IGNORE_CASE
    )

    private const val WIDEVINE_UUID = "edef8ba9-79d6-4ace-a3c8-27dcd51d21ed"
    private const val PLAYREADY_UUID = "9a04f079-9840-4286-ab92-e65be0885f95"

    data class StripResult(
        val content: String,
        val changed: Boolean,
        val strippedPeriods: Int,
        val keptPeriods: Int
    )

    fun isEligibleManifestRequest(
        url: String,
        requestHost: String,
        mainUrl: String?,
        method: String?,
        requestHeaders: Map<String, String>? = null
    ): Boolean = ManifestFetchGuard.isEligibleManifestRequest(
        url = url,
        extension = ".mpd",
        requestHost = requestHost,
        mainUrl = mainUrl,
        method = method,
        requestHeaders = requestHeaders
    )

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
            mimeType = "application/dash+xml",
            requestOrigin = reqOrigin,
            maxAgeSeconds = 0
        )
        return WebResourceResponse(
            "application/dash+xml",
            "UTF-8",
            200,
            "OK",
            respHeaders,
            ByteArrayInputStream(result.content.toByteArray(Charsets.UTF_8))
        )
    }

    fun stripAds(manifestText: String): StripResult {
        val cleaned = manifestText.removePrefix("\uFEFF")
        val trimmed = cleaned.trimStart()
        if (!trimmed.startsWith("<") || !trimmed.contains("<MPD", ignoreCase = true)) {
            return unchanged(manifestText)
        }

        val lower = cleaned.lowercase()
        // Fail open on DRM-encrypted manifests
        if (lower.contains("contentprotection") ||
            lower.contains(WIDEVINE_UUID) ||
            lower.contains(PLAYREADY_UUID) ||
            lower.contains("widevine") ||
            lower.contains("playready") ||
            lower.contains("fairplay") ||
            lower.contains(":cenc") ||
            lower.contains("mp4protection")
        ) {
            return unchanged(manifestText)
        }

        // Fast zero-cost skip if neither ad keywords nor SCTE-35 markers appear
        if (!lower.contains("scte35") && !AD_MARKER_REGEX.containsMatchIn(cleaned)) {
            return unchanged(manifestText)
        }

        return try {
            val doc = parseSafeXml(cleaned) ?: return unchanged(manifestText)
            val root = doc.documentElement ?: return unchanged(manifestText)
            if (!localTagName(root).equals("MPD", ignoreCase = true)) {
                return unchanged(manifestText)
            }

            val periods = ArrayList<Element>()
            var child = root.firstChild
            while (child != null) {
                if (child.nodeType == Node.ELEMENT_NODE &&
                    localTagName(child).equals("Period", ignoreCase = true)
                ) {
                    periods.add(child as Element)
                }
                child = child.nextSibling
            }
            if (periods.isEmpty()) return unchanged(manifestText)

            val toRemove = ArrayList<Element>()
            for (period in periods) {
                if (isAdPeriod(period)) {
                    toRemove.add(period)
                }
            }

            val keptPeriods = periods.size - toRemove.size
            // Fail open if nothing was stripped or if stripping would leave zero content Periods
            if (toRemove.isEmpty() || keptPeriods <= 0) {
                return StripResult(
                    content = manifestText,
                    changed = false,
                    strippedPeriods = 0,
                    keptPeriods = periods.size
                )
            }

            for (period in toRemove) {
                root.removeChild(period)
            }

            val serialized = serializeDocument(doc) ?: return unchanged(manifestText)
            StripResult(
                content = serialized,
                changed = true,
                strippedPeriods = toRemove.size,
                keptPeriods = keptPeriods
            )
        } catch (_: Throwable) {
            unchanged(manifestText)
        }
    }

    private fun isAdPeriod(period: Element): Boolean {
        val periodId = period.getAttribute("id")
        if (periodId.isNotBlank() && AD_MARKER_REGEX.containsMatchIn(periodId)) {
            return true
        }

        var child = period.firstChild
        while (child != null) {
            if (child.nodeType == Node.ELEMENT_NODE) {
                val el = child as Element
                val name = localTagName(el)
                if (name.equals("AssetIdentifier", ignoreCase = true)) {
                    val value = el.getAttribute("value")
                    val scheme = el.getAttribute("schemeIdUri")
                    if (AD_MARKER_REGEX.containsMatchIn(value) || AD_MARKER_REGEX.containsMatchIn(scheme)) {
                        return true
                    }
                } else if (name.equals("EventStream", ignoreCase = true)) {
                    val scheme = el.getAttribute("schemeIdUri").lowercase()
                    if (scheme.contains("scte35") || scheme.contains("urn:scte:scte35")) {
                        return true
                    }
                }
            }
            child = child.nextSibling
        }
        return false
    }

    private fun parseSafeXml(xml: String): Document? {
        val dbf = DocumentBuilderFactory.newInstance().apply {
            isNamespaceAware = true
            isValidating = false
            isExpandEntityReferences = false
            // Guardrail: Android's Expat/XMLPull-backed DocumentBuilderFactory may throw
            // ParserConfigurationException on Xerces-specific feature URIs.
            runCatching { setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true) }
            runCatching { setFeature("http://apache.org/xml/features/disallow-doctype-decl", true) }
            runCatching { setFeature("http://xml.org/sax/features/external-general-entities", false) }
            runCatching { setFeature("http://xml.org/sax/features/external-parameter-entities", false) }
            runCatching { setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false) }
        }
        val builder = dbf.newDocumentBuilder()
        // Fail-closed EntityResolver guarantees XXE protection even if Xerces features are unsupported
        builder.setEntityResolver(EntityResolver { _, _ -> InputSource(StringReader("")) })
        return builder.parse(InputSource(StringReader(xml)))
    }

    private fun serializeDocument(doc: Document): String? {
        val tf = TransformerFactory.newInstance()
        runCatching { tf.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true) }
        val transformer = tf.newTransformer().apply {
            setOutputProperty(OutputKeys.ENCODING, "UTF-8")
            setOutputProperty(OutputKeys.OMIT_XML_DECLARATION, "no")
            setOutputProperty(OutputKeys.INDENT, "no")
        }
        val writer = StringWriter(4_096)
        transformer.transform(DOMSource(doc), StreamResult(writer))
        return writer.toString()
    }

    private fun localTagName(node: Node): String {
        val local = node.localName
        if (!local.isNullOrBlank()) return local
        val full = node.nodeName ?: return ""
        val colon = full.indexOf(':')
        return if (colon >= 0) full.substring(colon + 1) else full
    }

    private fun unchanged(original: String): StripResult =
        StripResult(content = original, changed = false, strippedPeriods = 0, keptPeriods = 0)
}

package dev.veyra.tv.browser.filter

import org.json.JSONArray
import org.json.JSONObject
import java.util.regex.Pattern
import java.util.regex.PatternSyntaxException

/**
 * Pure-Kotlin parser for declarative `json-prune*` scriptlet rules from AdGuard and uBlock Origin
 * filter lists. Never evaluates or emits executable JS; outputs validated [ScriptletRule] data
 * serialized into `ott_scriptlets.json` under strict host, path, regex, and byte-size caps.
 */
object ScriptletRuleParser {

    const val SCHEMA_VERSION = 1
    const val MAX_SERIALIZED_BYTES = 128 * 1024 // 128 KB
    const val MAX_RULES_PER_HOST = 12
    const val MAX_TOTAL_RULES = 400
    const val MAX_URL_PATTERN_LEN = 120

    enum class Mode(val wireName: String) {
        JSON_PRUNE("json-prune"),
        FETCH_RESPONSE("json-prune-fetch-response"),
        XHR_RESPONSE("json-prune-xhr-response");

        companion object {
            fun fromWireName(name: String): Mode? = when (name.trim().lowercase()) {
                "json-prune" -> JSON_PRUNE
                "json-prune-fetch-response" -> FETCH_RESPONSE
                "json-prune-xhr-response" -> XHR_RESPONSE
                else -> null
            }
        }
    }

    data class ScriptletRule(
        val host: String,
        val mode: Mode,
        val paths: List<String>,
        val obligatoryProps: List<String> = emptyList(),
        val urlMatch: String? = null,
        val urlIsRegex: Boolean = false
    )

    data class ParseStats(
        var totalLinesSeen: Int = 0,
        var candidateScriptletLines: Int = 0,
        var skippedUnsupportedScriptlet: Int = 0,
        var skippedInvalidHost: Int = 0,
        var skippedProtectedHost: Int = 0,
        var skippedInvalidPath: Int = 0,
        var skippedInvalidRegex: Int = 0,
        var keptRules: Int = 0
    )

    private val PROTECTED_YOUTUBE_HOSTS = setOf(
        "youtube.com",
        "youtu.be",
        "youtube-nocookie.com"
    )

    private val PRIORITY_OTT_KEYWORDS = listOf(
        "primevideo", "amazon", "hotstar", "jiocinema", "sonyliv", "zee5",
        "netflix", "tv.apple", "crunchyroll", "twitch", "hulu", "disneyplus",
        "max.com", "peacocktv", "paramountplus", "mxplayer", "aha.video", "sunnxt"
    )

    private val HOST_LABEL_REGEX = Regex("^[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?$")
    private val IPV4_REGEX = Regex("^\\d{1,3}(?:\\.\\d{1,3}){3}$")
    private val ALLOWED_PATH_CHARS = Regex("^[A-Za-z0-9_.\\-*{}\\[\\]]+$")
    private val JAVA_ONLY_REGEX_CONSTRUCTS = listOf("(?i)", "(?m)", "(?s)", "(?u)", "(?x)", "\\Q", "\\E")

    fun isProtectedHost(host: String): Boolean {
        val h = host.lowercase()
        return PROTECTED_YOUTUBE_HOSTS.any { p -> h == p || h.endsWith(".$p") }
    }

    fun isValidConcreteHostname(raw: String): Boolean {
        val host = raw.trim().lowercase()
        if (host.length < 3 || host.length > 253) return false
        if (!host.contains('.')) return false
        if (host.startsWith('.') || host.endsWith('.') || host.startsWith('-') || host.endsWith('-')) return false
        if (host.contains("..") || host.contains('*') || host.contains(':') || host.contains('/')) return false
        if (IPV4_REGEX.matches(host)) return false
        val labels = host.split('.')
        if (labels.size < 2) return false
        for (label in labels) {
            if (!HOST_LABEL_REGEX.matches(label)) return false
        }
        val tld = labels.last()
        if (tld.all { it.isDigit() }) return false
        return true
    }

    /**
     * Validates a space-separated list of dot-paths.
     * Supports dot-separated segments plus `[].`, `[-]`, `{-}`, and `*` segments.
     * Rejects `[?.`, `[=]`, quotes, control chars, or bare `*`.
     */
    fun parseValidPaths(rawPaths: String): List<String>? {
        val trimmed = rawPaths.trim()
        if (trimmed.isEmpty()) return null
        val tokens = trimmed.split(Regex("\\s+")).filter { it.isNotEmpty() }
        if (tokens.isEmpty()) return null
        val out = ArrayList<String>(tokens.size)
        for (path in tokens) {
            if (!isValidPath(path)) return null
            out.add(path)
        }
        return out
    }

    internal fun isValidPath(path: String): Boolean {
        if (path.isEmpty() || path == "*") return false
        if (path.startsWith('.') || path.endsWith('.') || path.contains("..")) return false
        if (path.contains("[?.") || path.contains("[=") || path.contains("?")) return false
        if (!ALLOWED_PATH_CHARS.matches(path)) return false
        val segments = path.split('.')
        for (seg in segments) {
            if (seg.isEmpty()) return false
            if (seg == "*" || seg == "[]" || seg == "[-]" || seg == "{-}") continue
            if (seg.contains('[') || seg.contains(']') || seg.contains('{') || seg.contains('}')) {
                return false
            }
        }
        return true
    }

    internal fun validateUrlPattern(rawPattern: String): Pair<String, Boolean>? {
        val trimmed = rawPattern.trim()
        if (trimmed.isEmpty()) return null
        if (trimmed.startsWith("/") && trimmed.endsWith("/") && trimmed.length >= 2) {
            val regexBody = trimmed.substring(1, trimmed.length - 1)
            if (regexBody.isEmpty() || regexBody.length > MAX_URL_PATTERN_LEN) return null
            if (JAVA_ONLY_REGEX_CONSTRUCTS.any { regexBody.contains(it) }) return null
            return try {
                Pattern.compile(regexBody)
                regexBody to true
            } catch (_: PatternSyntaxException) {
                null
            }
        }
        val cleanSub = if (trimmed.startsWith("url:", ignoreCase = true)) {
            trimmed.substring(4).trim()
        } else {
            trimmed
        }
        if (cleanSub.isEmpty() || cleanSub.length > MAX_URL_PATTERN_LEN) return null
        if (cleanSub.startsWith("/") && cleanSub.endsWith("/") && cleanSub.length >= 2) {
            val regexBody = cleanSub.substring(1, cleanSub.length - 1)
            if (regexBody.isEmpty() || regexBody.length > MAX_URL_PATTERN_LEN) return null
            if (JAVA_ONLY_REGEX_CONSTRUCTS.any { regexBody.contains(it) }) return null
            return try {
                Pattern.compile(regexBody)
                regexBody to true
            } catch (_: PatternSyntaxException) {
                null
            }
        }
        if (cleanSub.any { it.code < 32 }) return null
        return cleanSub to false
    }

    fun parseLine(rawLine: String, stats: ParseStats? = null): List<ScriptletRule> {
        stats?.let { it.totalLinesSeen++ }
        val line = rawLine.trim()
        if (line.isEmpty() || line.startsWith("!") || line.startsWith("[")) return emptyList()

        val agIdx = line.indexOf("#%#//scriptlet(")
        if (agIdx != -1) {
            stats?.let { it.candidateScriptletLines++ }
            return parseAdGuardScriptlet(line, agIdx, stats)
        }

        val uboIdx = line.indexOf("##+js(")
        if (uboIdx != -1) {
            stats?.let { it.candidateScriptletLines++ }
            return parseUboScriptlet(line, uboIdx, stats)
        }

        return emptyList()
    }

    private fun parseAdGuardScriptlet(
        line: String,
        markerIdx: Int,
        stats: ParseStats?
    ): List<ScriptletRule> {
        if (!line.endsWith(")")) return emptyList()
        val domainPart = line.substring(0, markerIdx).trim()
        val inner = line.substring(markerIdx + "#%#//scriptlet(".length, line.length - 1)
        val args = splitQuotedArgs(inner) ?: return emptyList()
        if (args.size < 2) {
            stats?.let { it.skippedUnsupportedScriptlet++ }
            return emptyList()
        }
        val mode = Mode.fromWireName(args[0])
        if (mode == null) {
            stats?.let { it.skippedUnsupportedScriptlet++ }
            return emptyList()
        }
        val paths = parseValidPaths(args[1])
        if (paths == null) {
            stats?.let { it.skippedInvalidPath++ }
            return emptyList()
        }

        val obligatoryProps = if (args.size >= 3 && args[2].isNotBlank()) {
            parseValidPaths(args[2]) ?: run {
                stats?.let { it.skippedInvalidPath++ }
                return emptyList()
            }
        } else {
            emptyList()
        }

        // AdGuard json-prune arg 3 is obligatoryProps (already parsed above), NOT a URL regex.
        // Only fetch/xhr modes accept a 4th urlMatch / propsToMatch argument.
        var urlMatch: String? = null
        var urlIsRegex = false
        if (mode != Mode.JSON_PRUNE && args.size >= 4 && args[3].isNotBlank()) {
            val validated = validateUrlPattern(args[3])
            if (validated == null) {
                stats?.let { it.skippedInvalidRegex++ }
                return emptyList()
            }
            urlMatch = validated.first
            urlIsRegex = validated.second
        }

        return expandForDomains(domainPart, mode, paths, obligatoryProps, urlMatch, urlIsRegex, stats)
    }

    private fun parseUboScriptlet(
        line: String,
        markerIdx: Int,
        stats: ParseStats?
    ): List<ScriptletRule> {
        if (!line.endsWith(")")) return emptyList()
        val domainPart = line.substring(0, markerIdx).trim()
        val inner = line.substring(markerIdx + "##+js(".length, line.length - 1)
        val args = splitCsvArgs(inner)
        if (args.size < 2) {
            stats?.let { it.skippedUnsupportedScriptlet++ }
            return emptyList()
        }
        val mode = Mode.fromWireName(args[0])
        if (mode == null) {
            stats?.let { it.skippedUnsupportedScriptlet++ }
            return emptyList()
        }
        val paths = parseValidPaths(args[1])
        if (paths == null) {
            stats?.let { it.skippedInvalidPath++ }
            return emptyList()
        }

        val obligatoryProps = if (args.size >= 3 && args[2].isNotBlank()) {
            parseValidPaths(args[2]) ?: run {
                stats?.let { it.skippedInvalidPath++ }
                return emptyList()
            }
        } else {
            emptyList()
        }

        var urlMatch: String? = null
        var urlIsRegex = false
        if (mode != Mode.JSON_PRUNE && args.size >= 4) {
            var idx = 3
            if (args[idx].equals("propsToMatch", ignoreCase = true) && idx + 1 < args.size) {
                idx++
            }
            val candidate = args[idx].trim()
            if (candidate.isNotEmpty()) {
                val validated = validateUrlPattern(candidate)
                if (validated == null) {
                    stats?.let { it.skippedInvalidRegex++ }
                    return emptyList()
                }
                urlMatch = validated.first
                urlIsRegex = validated.second
            }
        }

        return expandForDomains(domainPart, mode, paths, obligatoryProps, urlMatch, urlIsRegex, stats)
    }

    private fun expandForDomains(
        domainPart: String,
        mode: Mode,
        paths: List<String>,
        obligatoryProps: List<String>,
        urlMatch: String?,
        urlIsRegex: Boolean,
        stats: ParseStats?
    ): List<ScriptletRule> {
        if (domainPart.isBlank()) {
            stats?.let { it.skippedInvalidHost++ }
            return emptyList()
        }
        val out = ArrayList<ScriptletRule>()
        for (rawDomain in domainPart.split(',')) {
            val d = rawDomain.trim().lowercase()
            if (d.isEmpty() || d.startsWith("~")) {
                stats?.let { it.skippedInvalidHost++ }
                continue
            }
            if (!isValidConcreteHostname(d)) {
                stats?.let { it.skippedInvalidHost++ }
                continue
            }
            if (isProtectedHost(d)) {
                stats?.let { it.skippedProtectedHost++ }
                continue
            }
            out.add(
                ScriptletRule(
                    host = d,
                    mode = mode,
                    paths = paths,
                    obligatoryProps = obligatoryProps,
                    urlMatch = urlMatch,
                    urlIsRegex = urlIsRegex
                )
            )
            stats?.let { it.keptRules++ }
        }
        return out
    }

    private fun splitQuotedArgs(inner: String): List<String>? {
        val out = ArrayList<String>()
        var i = 0
        val n = inner.length
        while (i < n) {
            while (i < n && (inner[i] == ' ' || inner[i] == '\t' || inner[i] == ',')) i++
            if (i >= n) break
            val quote = inner[i]
            if (quote != '\'' && quote != '"') return null
            i++
            val sb = StringBuilder()
            var closed = false
            while (i < n) {
                val c = inner[i]
                if (c == '\\' && i + 1 < n) {
                    sb.append(inner[i + 1])
                    i += 2
                    continue
                }
                if (c == quote) {
                    closed = true
                    i++
                    break
                }
                sb.append(c)
                i++
            }
            if (!closed) return null
            out.add(sb.toString())
        }
        return out
    }

    private fun splitCsvArgs(inner: String): List<String> {
        val out = ArrayList<String>()
        val sb = StringBuilder()
        var inRegex = false
        var i = 0
        while (i < inner.length) {
            val c = inner[i]
            if (c == '\\' && i + 1 < inner.length) {
                sb.append(c).append(inner[i + 1])
                i += 2
                continue
            }
            if (c == '/') {
                inRegex = !inRegex
                sb.append(c)
            } else if (c == ',' && !inRegex) {
                out.add(sb.toString().trim())
                sb.setLength(0)
            } else {
                sb.append(c)
            }
            i++
        }
        if (sb.isNotEmpty() || inner.endsWith(",")) {
            out.add(sb.toString().trim())
        }
        return out
    }

    private data class DedupKey(
        val host: String,
        val mode: Mode,
        val paths: List<String>,
        val obligatoryProps: List<String>,
        val urlMatch: String?,
        val urlIsRegex: Boolean
    )

    private fun isPriorityHost(host: String): Boolean {
        val lower = host.lowercase()
        return PRIORITY_OTT_KEYWORDS.any { lower.contains(it) }
    }

    /**
     * Deduplicates, prioritizes OTT/streaming hosts, enforces [MAX_RULES_PER_HOST] and
     * [MAX_TOTAL_RULES], and serializes to compact JSON under [MAX_SERIALIZED_BYTES].
     */
    fun capAndSerialize(rules: List<ScriptletRule>): String {
        val unique = LinkedHashMap<DedupKey, ScriptletRule>()
        for (rule in rules) {
            val key = DedupKey(
                host = rule.host,
                mode = rule.mode,
                paths = rule.paths,
                obligatoryProps = rule.obligatoryProps,
                urlMatch = rule.urlMatch,
                urlIsRegex = rule.urlIsRegex
            )
            unique.putIfAbsent(key, rule)
        }

        val sorted = unique.values.sortedWith(
            compareByDescending<ScriptletRule> { isPriorityHost(it.host) }
                .thenBy { it.host }
                .thenBy { it.mode.ordinal }
        )

        val perHostCount = HashMap<String, Int>()
        val selected = ArrayList<ScriptletRule>(minOf(sorted.size, MAX_TOTAL_RULES))
        for (rule in sorted) {
            if (selected.size >= MAX_TOTAL_RULES) break
            val cnt = perHostCount[rule.host] ?: 0
            if (cnt >= MAX_RULES_PER_HOST) continue
            perHostCount[rule.host] = cnt + 1
            selected.add(rule)
        }

        // Build JSON, trimming tail if > 128 KB
        var limit = selected.size
        while (limit > 0) {
            val json = encodeRulesJson(selected.subList(0, limit))
            if (json.toByteArray(Charsets.UTF_8).size <= MAX_SERIALIZED_BYTES) {
                return json
            }
            limit = (limit * 3) / 4
        }
        return encodeRulesJson(emptyList())
    }

    fun encodeRulesJson(rules: List<ScriptletRule>): String {
        val root = JSONObject()
        root.put("version", SCHEMA_VERSION)
        val arr = JSONArray()
        for (r in rules) {
            val obj = JSONObject()
            obj.put("h", r.host)
            obj.put("m", r.mode.wireName)
            obj.put("p", JSONArray(r.paths))
            if (r.obligatoryProps.isNotEmpty()) {
                obj.put("o", JSONArray(r.obligatoryProps))
            }
            if (!r.urlMatch.isNullOrEmpty()) {
                obj.put("u", r.urlMatch)
                if (r.urlIsRegex) obj.put("ur", true)
            }
            arr.put(obj)
        }
        root.put("rules", arr)
        return root.toString()
    }

    fun decodeRulesJson(rawJson: String?): List<ScriptletRule>? {
        if (rawJson.isNullOrBlank()) return null
        return try {
            val root = JSONObject(rawJson)
            if (root.optInt("version", -1) != SCHEMA_VERSION) return null
            val arr = root.optJSONArray("rules") ?: return null
            val out = ArrayList<ScriptletRule>(arr.length())
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val host = obj.optString("h", "")
                if (!isValidConcreteHostname(host) || isProtectedHost(host)) continue
                val mode = Mode.fromWireName(obj.optString("m", "")) ?: continue
                val pArr = obj.optJSONArray("p") ?: continue
                val paths = ArrayList<String>(pArr.length())
                var badPath = false
                for (j in 0 until pArr.length()) {
                    val p = pArr.optString(j, "")
                    if (!isValidPath(p)) {
                        badPath = true
                        break
                    }
                    paths.add(p)
                }
                if (badPath || paths.isEmpty()) continue
                val oArr = obj.optJSONArray("o")
                val obligatory = ArrayList<String>()
                if (oArr != null) {
                    for (j in 0 until oArr.length()) {
                        val o = oArr.optString(j, "")
                        if (isValidPath(o)) obligatory.add(o)
                    }
                }
                val urlMatch = obj.optString("u", "").takeIf { it.isNotEmpty() }
                val urlIsRegex = obj.optBoolean("ur", false)
                out.add(ScriptletRule(host, mode, paths, obligatory, urlMatch, urlIsRegex))
            }
            out
        } catch (_: Throwable) {
            null
        }
    }
}

package dev.veyra.tv.browser.filter

import android.content.Context
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Lightweight, zero-dependency filter list updater for Android TV.
 *
 * Streams upstream EasyList / AdGuard Mobile / uBO Badware / AdGuard Cookie Notices rules
 * line-by-line during background download, stripping comments, unsupported modifiers, procedural
 * selectors, and excess rules before atomically writing compact cache files to app-private storage
 * (`filesDir/filters/`). Uses mirror fallback URLs on DNS/HTTP failures and scopes ETag /
 * If-Modified-Since validators to the exact URL that issued them.
 */
object FilterListUpdater {

    private const val TAG = "FilterListUpdater"
    private const val PREFS_NAME = "streamsurf_filter_meta"
    private const val FILTERS_DIR_NAME = "filters"
    const val MERGED_SCRIPTLETS_FILE = "ott_scriptlets.json"
    const val REFRESH_INTERVAL_MS = 7L * 24L * 60L * 60L * 1000L
    const val DEFAULT_MAX_RAW_BYTES = 6 * 1024 * 1024 // 6 MB raw stream safety cap

    @Volatile
    var hasPendingRetry: Boolean = false
        internal set

    private val retryInFlight = AtomicBoolean(false)

    data class FilterListSource(
        val id: String,
        val url: String,
        val fallbackUrls: List<String> = emptyList(),
        val maxRawBytes: Int = DEFAULT_MAX_RAW_BYTES,
        val maxNetworkRules: Int = FilterListAdBlockingEngine.MAX_NETWORK_RULES,
        val maxGlobalCosmetic: Int = FilterListAdBlockingEngine.MAX_GLOBAL_COSMETIC,
        val maxDomainCosmeticPerHost: Int = FilterListAdBlockingEngine.MAX_DOMAIN_COSMETIC,
        val cosmeticOnly: Boolean = false,
        val scriptletOnly: Boolean = false
    ) {
        fun candidateUrls(preferredUrl: String? = null): List<String> {
            val defaults = if (fallbackUrls.isEmpty()) listOf(url) else listOf(url) + fallbackUrls
            if (preferredUrl.isNullOrBlank() || preferredUrl == url || !defaults.contains(preferredUrl)) {
                return defaults
            }
            return buildList(defaults.size) {
                add(preferredUrl)
                for (candidate in defaults) {
                    if (candidate != preferredUrl) add(candidate)
                }
            }
        }
    }

    val DEFAULT_SOURCES: List<FilterListSource> = listOf(
        FilterListSource(
            id = "easylist",
            url = "https://easylist.to/easylist/easylist.txt",
            fallbackUrls = listOf(
                "https://cdn.jsdelivr.net/gh/easylist/easylist@gh-pages/easylist.txt",
                "https://raw.githubusercontent.com/easylist/easylist/gh-pages/easylist.txt"
            ),
            maxRawBytes = 6 * 1024 * 1024,
            maxNetworkRules = 18_000,
            maxGlobalCosmetic = 250,
            maxDomainCosmeticPerHost = 60
        ),
        FilterListSource(
            id = "adguard_mobile",
            url = "https://filters.adtidy.org/extension/ublock/filters/11.txt",
            fallbackUrls = listOf(
                "https://cdn.jsdelivr.net/gh/AdguardTeam/FiltersRegistry@master/filters/filter_11_Mobile/filter.txt",
                "https://raw.githubusercontent.com/AdguardTeam/FiltersRegistry/master/filters/filter_11_Mobile/filter.txt"
            ),
            maxRawBytes = 4 * 1024 * 1024,
            maxNetworkRules = 8_000,
            maxGlobalCosmetic = 100,
            maxDomainCosmeticPerHost = 40
        ),
        FilterListSource(
            id = "ubo_badware",
            url = "https://ublockorigin.github.io/uAssets/filters/badware.txt",
            fallbackUrls = listOf(
                "https://cdn.jsdelivr.net/gh/uBlockOrigin/uAssets@master/filters/badware.txt",
                "https://raw.githubusercontent.com/uBlockOrigin/uAssets/master/filters/badware.txt"
            ),
            maxRawBytes = 2 * 1024 * 1024,
            maxNetworkRules = 4_000,
            maxGlobalCosmetic = 50,
            maxDomainCosmeticPerHost = 20
        ),
        FilterListSource(
            id = "annoyances_cookies",
            url = "https://filters.adtidy.org/extension/ublock/filters/18_optimized.txt",
            fallbackUrls = listOf(
                "https://secure.fanboy.co.nz/fanboy-cookiemonster.txt",
                "https://cdn.jsdelivr.net/gh/AdguardTeam/FiltersRegistry@master/filters/filter_18_Annoyances_Cookies/filter.txt",
                "https://raw.githubusercontent.com/AdguardTeam/FiltersRegistry/master/filters/filter_18_Annoyances_Cookies/filter.txt"
            ),
            maxRawBytes = 2 * 1024 * 1024,
            maxNetworkRules = 0,
            maxGlobalCosmetic = 150,
            maxDomainCosmeticPerHost = 30,
            cosmeticOnly = true
        ),
        FilterListSource(
            id = "adguard_general_extensions",
            url = "https://raw.githubusercontent.com/AdguardTeam/AdguardFilters/master/BaseFilter/sections/general_extensions.txt",
            fallbackUrls = listOf(
                "https://cdn.jsdelivr.net/gh/AdguardTeam/AdguardFilters@master/BaseFilter/sections/general_extensions.txt"
            ),
            maxRawBytes = 2_000_000,
            maxNetworkRules = 0,
            maxGlobalCosmetic = 0,
            maxDomainCosmeticPerHost = 0,
            scriptletOnly = true
        ),
        FilterListSource(
            id = "ubo_quick_fixes",
            url = "https://raw.githubusercontent.com/uBlockOrigin/uAssets/master/filters/quick-fixes.txt",
            fallbackUrls = listOf(
                "https://cdn.jsdelivr.net/gh/uBlockOrigin/uAssets@master/filters/quick-fixes.txt"
            ),
            maxRawBytes = 2_000_000,
            maxNetworkRules = 0,
            maxGlobalCosmetic = 0,
            maxDomainCosmeticPerHost = 0,
            scriptletOnly = true
        )
    )

    data class FilterMeta(
        val etag: String? = null,
        val etagUrl: String? = null,
        val lastModified: String? = null,
        val lastCheckedMs: Long = 0L,
        val lastUpdatedMs: Long = 0L,
        val ruleCount: Int = 0,
        val lastSuccessfulUrl: String? = null
    )

    interface MetaStore {
        fun load(id: String): FilterMeta
        fun save(id: String, meta: FilterMeta)
    }

    data class FetchResponse(
        val statusCode: Int,
        val etag: String? = null,
        val lastModified: String? = null,
        val bodyStream: InputStream? = null,
        val closeAction: () -> Unit = {}
    )

    fun interface Fetcher {
        fun fetch(url: String, etag: String?, lastModified: String?): FetchResponse
    }

    private fun logInfo(msg: String) {
        try { android.util.Log.i(TAG, msg) } catch (_: Throwable) {}
    }

    private fun logWarn(msg: String) {
        try { android.util.Log.w(TAG, msg) } catch (_: Throwable) {}
    }

    private fun filtersDir(context: Context): File = File(context.filesDir, FILTERS_DIR_NAME)

    fun getCachedRuleFiles(context: Context, sources: List<FilterListSource> = DEFAULT_SOURCES): List<File> {
        val dir = filtersDir(context)
        if (!dir.exists()) return emptyList()
        return sources.filter { !it.scriptletOnly }.mapNotNull { src ->
            File(dir, "${src.id}.txt").takeIf { it.isFile && it.length() > 0L }
        }
    }

    fun getMergedScriptletsFile(context: Context): File = File(filtersDir(context), MERGED_SCRIPTLETS_FILE)

    private class SharedPrefsMetaStore(context: Context) : MetaStore {
        private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

        override fun load(id: String): FilterMeta = FilterMeta(
            etag = prefs.getString("${id}_etag", null),
            etagUrl = prefs.getString("${id}_etag_url", null),
            lastModified = prefs.getString("${id}_last_mod", null),
            lastCheckedMs = prefs.getLong("${id}_last_checked", 0L),
            lastUpdatedMs = prefs.getLong("${id}_last_updated", 0L),
            ruleCount = prefs.getInt("${id}_rule_count", 0),
            lastSuccessfulUrl = prefs.getString("${id}_last_url", null)
        )

        override fun save(id: String, meta: FilterMeta) {
            prefs.edit()
                .putString("${id}_etag", meta.etag)
                .putString("${id}_etag_url", meta.etagUrl)
                .putString("${id}_last_mod", meta.lastModified)
                .putLong("${id}_last_checked", meta.lastCheckedMs)
                .putLong("${id}_last_updated", meta.lastUpdatedMs)
                .putInt("${id}_rule_count", meta.ruleCount)
                .putString("${id}_last_url", meta.lastSuccessfulUrl)
                .apply()
        }
    }

    private val defaultFetcher = Fetcher { url, etag, lastModified ->
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            instanceFollowRedirects = true
            connectTimeout = 8_000
            readTimeout = 20_000
            setRequestProperty("User-Agent", "StreamSurfTV-Shield/3.0")
            if (!etag.isNullOrBlank()) setRequestProperty("If-None-Match", etag)
            if (!lastModified.isNullOrBlank()) setRequestProperty("If-Modified-Since", lastModified)
        }
        val code = conn.responseCode
        val stream = if (code == HttpURLConnection.HTTP_OK) conn.inputStream else null
        FetchResponse(
            statusCode = code,
            etag = conn.getHeaderField("ETag"),
            lastModified = conn.getHeaderField("Last-Modified"),
            bodyStream = stream,
            closeAction = {
                try { stream?.close() } catch (_: Throwable) {}
                try { conn.disconnect() } catch (_: Throwable) {}
            }
        )
    }

    /**
     * Checks each configured filter source and downloads updates if 7 days have elapsed.
     * Runs synchronously on the caller's background IO thread. Invokes [onAnyUpdated] when
     * at least one cache file changed.
     */
    fun refreshIfDue(
        context: Context,
        sources: List<FilterListSource> = DEFAULT_SOURCES,
        nowMs: Long = System.currentTimeMillis(),
        onScriptletsUpdated: (() -> Unit)? = null,
        onAnyUpdated: (() -> Unit)? = null
    ): Int {
        val dir = filtersDir(context)
        val metaStore = SharedPrefsMetaStore(context)
        val stats = refreshIfDueInternalWithStats(
            cacheDir = dir,
            sources = sources,
            metaStore = metaStore,
            fetcher = defaultFetcher,
            nowMs = nowMs
        )
        if (stats.networkUpdatedCount > 0) {
            RuleIndexSnapshot.deleteSnapshot(dir)
            onAnyUpdated?.invoke()
        }
        if (stats.scriptletsRebuilt) {
            onScriptletsUpdated?.invoke()
        }
        return stats.networkUpdatedCount + stats.scriptletUpdatedCount
    }

    /**
     * Performs a single background retry when a previous cold-boot check failed all mirrors.
     * Guarded by [hasPendingRetry] and [retryInFlight] so normal reconnects incur zero overhead.
     */
    fun retryIfPending(
        context: Context,
        sources: List<FilterListSource> = DEFAULT_SOURCES,
        onScriptletsUpdated: (() -> Unit)? = null,
        onAnyUpdated: (() -> Unit)? = null
    ) {
        if (!hasPendingRetry) return
        if (!retryInFlight.compareAndSet(false, true)) return
        val appContext = context.applicationContext
        Thread({
            try {
                refreshIfDue(
                    appContext,
                    sources = sources,
                    onScriptletsUpdated = onScriptletsUpdated,
                    onAnyUpdated = onAnyUpdated
                )
            } catch (t: Throwable) {
                logWarn("One-shot filter list retry failed: ${t.message}")
            } finally {
                retryInFlight.set(false)
            }
        }, "FilterListRetry").apply {
            isDaemon = true
            priority = Thread.NORM_PRIORITY - 1
            start()
        }
    }

    private enum class SourceResult { SKIPPED, UPDATED, NOT_MODIFIED, FAILED }

    internal data class RefreshStats(
        val networkUpdatedCount: Int,
        val scriptletUpdatedCount: Int,
        val scriptletsRebuilt: Boolean
    )

    internal fun refreshIfDueInternal(
        cacheDir: File,
        sources: List<FilterListSource>,
        metaStore: MetaStore,
        fetcher: Fetcher,
        nowMs: Long
    ): Int {
        val stats = refreshIfDueInternalWithStats(cacheDir, sources, metaStore, fetcher, nowMs)
        return stats.networkUpdatedCount + stats.scriptletUpdatedCount
    }

    internal fun refreshIfDueInternalWithStats(
        cacheDir: File,
        sources: List<FilterListSource>,
        metaStore: MetaStore,
        fetcher: Fetcher,
        nowMs: Long
    ): RefreshStats {
        if (!cacheDir.exists()) {
            cacheDir.mkdirs()
        }
        var networkUpdatedCount = 0
        var scriptletUpdatedCount = 0
        var anyScriptletTouched = false
        var anyFailed = false
        for (source in sources) {
            val targetFile = if (source.scriptletOnly) {
                File(cacheDir, "${source.id}.scriptlets.json")
            } else {
                File(cacheDir, "${source.id}.txt")
            }
            val meta = metaStore.load(source.id)
            val isStale = (nowMs - meta.lastCheckedMs) >= REFRESH_INTERVAL_MS || !targetFile.exists()
            if (!isStale) continue

            val scriptletFile = File(cacheDir, "${source.id}.scriptlets.json")
            val prevScriptletLen = if (scriptletFile.exists()) scriptletFile.length() else -1L
            val result = try {
                fetchAndStripSource(source, targetFile, scriptletFile, meta, metaStore, fetcher, nowMs)
            } catch (t: Throwable) {
                logWarn("Failed updating filter list '${source.id}': ${t.message}")
                SourceResult.FAILED
            }
            when (result) {
                SourceResult.UPDATED -> {
                    if (source.scriptletOnly) {
                        scriptletUpdatedCount++
                        anyScriptletTouched = true
                    } else {
                        networkUpdatedCount++
                        if (scriptletFile.exists() && scriptletFile.length() != prevScriptletLen) {
                            anyScriptletTouched = true
                        }
                    }
                }
                SourceResult.FAILED -> anyFailed = true
                else -> {}
            }
        }
        hasPendingRetry = anyFailed

        val mergedFile = File(cacheDir, MERGED_SCRIPTLETS_FILE)
        val hasPerSourceScriptlets = sources.any {
            File(cacheDir, "${it.id}.scriptlets.json").let { f -> f.isFile && f.length() > 0L }
        }
        var scriptletsRebuilt = false
        if (anyScriptletTouched || (!mergedFile.exists() && hasPerSourceScriptlets)) {
            scriptletsRebuilt = rebuildMergedScriptletsFile(cacheDir, sources)
        }
        return RefreshStats(networkUpdatedCount, scriptletUpdatedCount, scriptletsRebuilt)
    }

    internal fun rebuildMergedScriptletsFile(cacheDir: File, sources: List<FilterListSource>): Boolean {
        val allRules = ArrayList<ScriptletRuleParser.ScriptletRule>()
        for (source in sources) {
            val f = File(cacheDir, "${source.id}.scriptlets.json")
            if (!f.isFile || f.length() <= 0L) continue
            val raw = try { f.readText(Charsets.UTF_8) } catch (_: Throwable) { continue }
            val decoded = ScriptletRuleParser.decodeRulesJson(raw) ?: continue
            allRules.addAll(decoded)
        }
        if (allRules.isEmpty()) return false
        val serialized = ScriptletRuleParser.capAndSerialize(allRules)
        val targetFile = File(cacheDir, MERGED_SCRIPTLETS_FILE)
        val tmpFile = File(cacheDir, "$MERGED_SCRIPTLETS_FILE.tmp")
        tmpFile.writeText(serialized, Charsets.UTF_8)
        if (!tmpFile.renameTo(targetFile)) {
            tmpFile.copyTo(targetFile, overwrite = true)
            tmpFile.delete()
        }
        return true
    }

    private fun fetchAndStripSource(
        source: FilterListSource,
        targetFile: File,
        scriptletFile: File,
        prevMeta: FilterMeta,
        metaStore: MetaStore,
        fetcher: Fetcher,
        nowMs: Long
    ): SourceResult {
        val preferredUrl = prevMeta.lastSuccessfulUrl ?: prevMeta.etagUrl
        for (candidateUrl in source.candidateUrls(preferredUrl)) {
            // Only send conditional validators to the exact URL that originally issued them
            val matchingOrigin = prevMeta.etagUrl != null && prevMeta.etagUrl == candidateUrl
            val sendEtag = if (matchingOrigin) prevMeta.etag else null
            val sendLastMod = if (matchingOrigin) prevMeta.lastModified else null

            val resp = try {
                fetcher.fetch(candidateUrl, sendEtag, sendLastMod)
            } catch (t: Throwable) {
                logWarn("Fetch failed for '${source.id}' at $candidateUrl: ${t.message}")
                continue
            }

            try {
                when (resp.statusCode) {
                    HttpURLConnection.HTTP_NOT_MODIFIED -> {
                        metaStore.save(
                            source.id,
                            prevMeta.copy(lastCheckedMs = nowMs, lastSuccessfulUrl = candidateUrl)
                        )
                        logInfo("Filter list '${source.id}' not modified (304) from $candidateUrl")
                        return SourceResult.NOT_MODIFIED
                    }
                    HttpURLConnection.HTTP_OK -> {
                        val body = resp.bodyStream ?: continue
                        val tmpFile = File(targetFile.parentFile, "${targetFile.name}.tmp")
                        val keptCount = streamStripToFile(body, tmpFile, source, scriptletFile)
                        if (keptCount <= 0) {
                            tmpFile.delete()
                            logWarn("Rejected empty or invalid filter list '${source.id}' from $candidateUrl")
                            continue
                        }
                        if (!tmpFile.renameTo(targetFile)) {
                            tmpFile.copyTo(targetFile, overwrite = true)
                            tmpFile.delete()
                        }
                        metaStore.save(
                            source.id,
                            FilterMeta(
                                etag = resp.etag,
                                etagUrl = if (!resp.etag.isNullOrBlank() || !resp.lastModified.isNullOrBlank()) candidateUrl else null,
                                lastModified = resp.lastModified,
                                lastCheckedMs = nowMs,
                                lastUpdatedMs = nowMs,
                                ruleCount = keptCount,
                                lastSuccessfulUrl = candidateUrl
                            )
                        )
                        logInfo("Updated '${source.id}' from $candidateUrl: $keptCount compact rules (${targetFile.length()} bytes)")
                        return SourceResult.UPDATED
                    }
                    else -> {
                        logWarn("HTTP ${resp.statusCode} for filter list '${source.id}' at $candidateUrl")
                    }
                }
            } finally {
                resp.closeAction()
            }
        }
        return SourceResult.FAILED
    }

    /**
     * Streams a raw filter list line-by-line, strips comments/unsupported modifiers/procedural
     * selectors, enforces raw byte and rule count caps, rejects HTML error pages, and writes only
     * compact supported rules directly to [outFile].
     *
     * Returns the number of kept rules, or 0 if input was empty/invalid HTML.
     */
    internal fun streamStripToFile(
        inputStream: InputStream,
        outFile: File,
        source: FilterListSource,
        scriptletOutFile: File? = null
    ): Int {
        var bytesRead = 0L
        var keptRules = 0
        var networkCount = 0
        var globalCosmeticCount = 0
        val domainCosmeticCounts = HashMap<String, Int>()
        val extractedScriptlets = ArrayList<ScriptletRuleParser.ScriptletRule>()
        var checkedFirstNonEmpty = false

        if (source.scriptletOnly) {
            BufferedReader(InputStreamReader(inputStream, Charsets.UTF_8), 8192).use { reader ->
                var line: String?
                while (reader.readLine().also { line = it } != null) {
                    val raw = line ?: continue
                    bytesRead += raw.length + 1L
                    if (bytesRead > source.maxRawBytes) {
                        logWarn("Reached raw byte cap (${source.maxRawBytes}) while streaming '${source.id}'")
                        break
                    }
                    val trimmed = raw.trim()
                    if (trimmed.isEmpty()) continue
                    if (!checkedFirstNonEmpty) {
                        checkedFirstNonEmpty = true
                        val lowerHead = trimmed.lowercase()
                        if (lowerHead.startsWith("<!doctype") || lowerHead.startsWith("<html")) {
                            return 0
                        }
                    }
                    extractedScriptlets.addAll(ScriptletRuleParser.parseLine(trimmed))
                }
            }
            if (extractedScriptlets.isEmpty()) return 0
            outFile.parentFile?.mkdirs()
            val serialized = ScriptletRuleParser.capAndSerialize(extractedScriptlets)
            outFile.writeText(serialized, Charsets.UTF_8)
            return extractedScriptlets.size
        }

        outFile.parentFile?.mkdirs()
        BufferedReader(InputStreamReader(inputStream, Charsets.UTF_8), 8192).use { reader ->
            BufferedWriter(OutputStreamWriter(FileOutputStream(outFile), Charsets.UTF_8), 8192).use { writer ->
                var line: String?
                while (reader.readLine().also { line = it } != null) {
                    val raw = line ?: continue
                    bytesRead += raw.length + 1L
                    if (bytesRead > source.maxRawBytes) {
                        logWarn("Reached raw byte cap (${source.maxRawBytes}) while streaming '${source.id}'")
                        break
                    }
                    val trimmed = raw.trim()
                    if (trimmed.isEmpty()) continue

                    if (!checkedFirstNonEmpty) {
                        checkedFirstNonEmpty = true
                        val lowerHead = trimmed.lowercase()
                        if (lowerHead.startsWith("<!doctype") || lowerHead.startsWith("<html")) {
                            return 0
                        }
                    }

                    // Tap json-prune* scriptlet directives before isSupportedRuleLine drops them
                    if (trimmed.contains("#%#//scriptlet(") || trimmed.contains("##+js(")) {
                        extractedScriptlets.addAll(ScriptletRuleParser.parseLine(trimmed))
                    }

                    if (!FilterListAdBlockingEngine.isSupportedRuleLine(trimmed)) continue

                    val cosmeticIdx = trimmed.indexOf("##")
                    val cosmeticExIdx = trimmed.indexOf("#@#")
                    if (cosmeticIdx != -1 || cosmeticExIdx != -1) {
                        val isException = cosmeticExIdx != -1
                        val splitIdx = if (isException) cosmeticExIdx else cosmeticIdx
                        val domainPart = trimmed.substring(0, splitIdx).trim()
                        if (domainPart.isEmpty()) {
                            if (globalCosmeticCount >= source.maxGlobalCosmetic) continue
                            globalCosmeticCount++
                        } else {
                            var allowed = false
                            for (rawDomain in domainPart.split(',')) {
                                val d = rawDomain.trim().lowercase()
                                if (d.isEmpty() || d.startsWith("~")) continue
                                val cnt = domainCosmeticCounts[d] ?: 0
                                if (cnt < source.maxDomainCosmeticPerHost) {
                                    domainCosmeticCounts[d] = cnt + 1
                                    allowed = true
                                }
                            }
                            if (!allowed) continue
                        }
                    } else {
                        if (source.cosmeticOnly || networkCount >= source.maxNetworkRules) continue
                        networkCount++
                    }

                    writer.write(trimmed)
                    writer.newLine()
                    keptRules++
                }
                writer.flush()
            }
        }
        if (scriptletOutFile != null && extractedScriptlets.isNotEmpty()) {
            val tmpScriptlet = File(scriptletOutFile.parentFile, "${scriptletOutFile.name}.tmp")
            tmpScriptlet.parentFile?.mkdirs()
            tmpScriptlet.writeText(ScriptletRuleParser.capAndSerialize(extractedScriptlets), Charsets.UTF_8)
            if (!tmpScriptlet.renameTo(scriptletOutFile)) {
                tmpScriptlet.copyTo(scriptletOutFile, overwrite = true)
                tmpScriptlet.delete()
            }
        }
        return keptRules
    }
}

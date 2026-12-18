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

/**
 * Lightweight, zero-dependency filter list updater for Android TV.
 *
 * Streams upstream EasyList / AdGuard Mobile / uBO Badware rules line-by-line during
 * background download, stripping comments, unsupported modifiers, and excess rules
 * before atomically writing a compact cache file to app-private storage (`filesDir/filters/`).
 * Uses ETag / If-Modified-Since with a 7-day refresh interval.
 */
object FilterListUpdater {

    private const val TAG = "FilterListUpdater"
    private const val PREFS_NAME = "streamsurf_filter_meta"
    private const val FILTERS_DIR_NAME = "filters"
    const val REFRESH_INTERVAL_MS = 7L * 24L * 60L * 60L * 1000L
    const val DEFAULT_MAX_RAW_BYTES = 6 * 1024 * 1024 // 6 MB raw stream safety cap

    data class FilterListSource(
        val id: String,
        val url: String,
        val maxRawBytes: Int = DEFAULT_MAX_RAW_BYTES,
        val maxNetworkRules: Int = FilterListAdBlockingEngine.MAX_NETWORK_RULES,
        val maxGlobalCosmetic: Int = FilterListAdBlockingEngine.MAX_GLOBAL_COSMETIC,
        val maxDomainCosmeticPerHost: Int = FilterListAdBlockingEngine.MAX_DOMAIN_COSMETIC
    )

    val DEFAULT_SOURCES: List<FilterListSource> = listOf(
        FilterListSource(
            id = "easylist",
            url = "https://easylist.to/easylist/easylist.txt",
            maxRawBytes = 6 * 1024 * 1024,
            maxNetworkRules = 18_000,
            maxGlobalCosmetic = 250,
            maxDomainCosmeticPerHost = 60
        ),
        FilterListSource(
            id = "adguard_mobile",
            url = "https://filters.adtidy.org/extension/ublock/filters/11.txt",
            maxRawBytes = 4 * 1024 * 1024,
            maxNetworkRules = 8_000,
            maxGlobalCosmetic = 100,
            maxDomainCosmeticPerHost = 40
        ),
        FilterListSource(
            id = "ubo_badware",
            url = "https://ublockorigin.github.io/uAssets/filters/badware.txt",
            maxRawBytes = 2 * 1024 * 1024,
            maxNetworkRules = 4_000,
            maxGlobalCosmetic = 50,
            maxDomainCosmeticPerHost = 20
        )
    )

    data class FilterMeta(
        val etag: String? = null,
        val lastModified: String? = null,
        val lastCheckedMs: Long = 0L,
        val lastUpdatedMs: Long = 0L,
        val ruleCount: Int = 0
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
        return sources.mapNotNull { src ->
            File(dir, "${src.id}.txt").takeIf { it.isFile && it.length() > 0L }
        }
    }

    private class SharedPrefsMetaStore(context: Context) : MetaStore {
        private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

        override fun load(id: String): FilterMeta = FilterMeta(
            etag = prefs.getString("${id}_etag", null),
            lastModified = prefs.getString("${id}_last_mod", null),
            lastCheckedMs = prefs.getLong("${id}_last_checked", 0L),
            lastUpdatedMs = prefs.getLong("${id}_last_updated", 0L),
            ruleCount = prefs.getInt("${id}_rule_count", 0)
        )

        override fun save(id: String, meta: FilterMeta) {
            prefs.edit()
                .putString("${id}_etag", meta.etag)
                .putString("${id}_last_mod", meta.lastModified)
                .putLong("${id}_last_checked", meta.lastCheckedMs)
                .putLong("${id}_last_updated", meta.lastUpdatedMs)
                .putInt("${id}_rule_count", meta.ruleCount)
                .apply()
        }
    }

    private val defaultFetcher = Fetcher { url, etag, lastModified ->
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            instanceFollowRedirects = true
            connectTimeout = 8_000
            readTimeout = 20_000
            setRequestProperty("User-Agent", "StreamSurfTV-Shield/2.0")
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
        onAnyUpdated: (() -> Unit)? = null
    ): Int {
        val dir = filtersDir(context)
        val metaStore = SharedPrefsMetaStore(context)
        val updatedCount = refreshIfDueInternal(
            cacheDir = dir,
            sources = sources,
            metaStore = metaStore,
            fetcher = defaultFetcher,
            nowMs = nowMs
        )
        if (updatedCount > 0) {
            onAnyUpdated?.invoke()
        }
        return updatedCount
    }

    internal fun refreshIfDueInternal(
        cacheDir: File,
        sources: List<FilterListSource>,
        metaStore: MetaStore,
        fetcher: Fetcher,
        nowMs: Long
    ): Int {
        if (!cacheDir.exists()) {
            cacheDir.mkdirs()
        }
        var updatedCount = 0
        for (source in sources) {
            val targetFile = File(cacheDir, "${source.id}.txt")
            val meta = metaStore.load(source.id)
            val isStale = (nowMs - meta.lastCheckedMs) >= REFRESH_INTERVAL_MS || !targetFile.exists()
            if (!isStale) continue

            val updated = try {
                fetchAndStripSource(source, targetFile, meta, metaStore, fetcher, nowMs)
            } catch (t: Throwable) {
                logWarn("Failed updating filter list '${source.id}': ${t.message}")
                false
            }
            if (updated) updatedCount++
        }
        return updatedCount
    }

    private fun fetchAndStripSource(
        source: FilterListSource,
        targetFile: File,
        prevMeta: FilterMeta,
        metaStore: MetaStore,
        fetcher: Fetcher,
        nowMs: Long
    ): Boolean {
        val resp = fetcher.fetch(source.url, prevMeta.etag, prevMeta.lastModified)
        try {
            when (resp.statusCode) {
                HttpURLConnection.HTTP_NOT_MODIFIED -> {
                    metaStore.save(source.id, prevMeta.copy(lastCheckedMs = nowMs))
                    logInfo("Filter list '${source.id}' not modified (304)")
                    return false
                }
                HttpURLConnection.HTTP_OK -> {
                    val body = resp.bodyStream ?: return false
                    val tmpFile = File(targetFile.parentFile, "${source.id}.txt.tmp")
                    val keptCount = streamStripToFile(body, tmpFile, source)
                    if (keptCount <= 0) {
                        tmpFile.delete()
                        logWarn("Rejected empty or invalid filter list '${source.id}'")
                        return false
                    }
                    if (!tmpFile.renameTo(targetFile)) {
                        // Fallback copy on filesystems where rename over existing fails
                        tmpFile.copyTo(targetFile, overwrite = true)
                        tmpFile.delete()
                    }
                    metaStore.save(
                        source.id,
                        FilterMeta(
                            etag = resp.etag ?: prevMeta.etag,
                            lastModified = resp.lastModified ?: prevMeta.lastModified,
                            lastCheckedMs = nowMs,
                            lastUpdatedMs = nowMs,
                            ruleCount = keptCount
                        )
                    )
                    logInfo("Updated '${source.id}': $keptCount compact rules (${targetFile.length()} bytes)")
                    return true
                }
                else -> {
                    logWarn("HTTP ${resp.statusCode} for filter list '${source.id}'")
                    return false
                }
            }
        } finally {
            resp.closeAction()
        }
    }

    /**
     * Streams a raw filter list line-by-line, strips comments/unsupported modifiers,
     * enforces raw byte and rule count caps, rejects HTML error pages, and writes only
     * compact supported rules directly to [outFile].
     *
     * Returns the number of kept rules, or 0 if input was empty/invalid HTML.
     */
    internal fun streamStripToFile(
        inputStream: InputStream,
        outFile: File,
        source: FilterListSource
    ): Int {
        var bytesRead = 0L
        var keptRules = 0
        var networkCount = 0
        var globalCosmeticCount = 0
        val domainCosmeticCounts = HashMap<String, Int>()
        var checkedFirstNonEmpty = false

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
                        if (networkCount >= source.maxNetworkRules) continue
                        networkCount++
                    }

                    writer.write(trimmed)
                    writer.newLine()
                    keptRules++
                }
                writer.flush()
            }
        }
        return keptRules
    }
}

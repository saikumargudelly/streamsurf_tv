package dev.veyra.tv.browser.storage

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Lightweight, zero-dependency persistence layer for StreamSurf TV settings and user bookmarks.
 * Stores user preferences (Desktop mode, ContentBlocker state, allowlisted hostnames, bookmarks)
 * in Android SharedPreferences, ensuring state survives process restarts.
 */
object BrowserPreferences {

    private const val PREFS_NAME = "streamsurf_tv_preferences"
    private const val LEGACY_PREFS_NAME = "veyra_tv_preferences"
    private const val KEY_DESKTOP_MODE = "pref_desktop_mode"
    enum class ShieldLevel {
        STANDARD,
        AGGRESSIVE
    }

    enum class VideoQualityMode(val label: String) {
        AUTO("Auto"),
        CAP_1080P("1080p Cap"),
        FORCE_4K_EXPERIMENTAL("4K Experimental");

        fun next(): VideoQualityMode = when (this) {
            AUTO -> CAP_1080P
            CAP_1080P -> FORCE_4K_EXPERIMENTAL
            FORCE_4K_EXPERIMENTAL -> AUTO
        }
    }

    private const val KEY_CONTENT_BLOCKER_ENABLED = "pref_content_blocker_enabled"
    private const val KEY_SHIELD_LEVEL = "pref_shield_level"
    private const val KEY_VIDEO_QUALITY_MODE = "pref_video_quality_mode"
    private const val KEY_HTTPS_FIRST_ENABLED = "pref_https_first_enabled"
    private const val KEY_SPONSORBLOCK_ENABLED = "pref_sponsorblock_enabled"
    private const val KEY_CUSTOM_COSMETIC_RULES = "pref_custom_cosmetic_rules_json"
    private const val KEY_ALLOWLISTED_HOSTS = "pref_allowlisted_hosts"
    const val MAX_CUSTOM_RULES_PER_SITE = 32
    const val MAX_CUSTOM_RULE_SITES = 50
    const val MAX_SELECTOR_LENGTH = 240
    private const val KEY_SHIELD_DISABLED_SITES = "pref_shield_disabled_sites"
    private const val KEY_AUTO_OTT_SCRIPTLETS_ENABLED = "pref_auto_ott_scriptlets_enabled"
    private const val KEY_ZOOM_LEVEL = "pref_zoom_level"
    private const val KEY_SITE_MEMORY = "pref_site_memory_json"
    private const val MAX_SITE_MEMORY_HOSTS = 100
    private const val KEY_REMOTE_ENABLED = "pref_remote_enabled"
    private const val KEY_REMOTE_TOKEN = "pref_remote_token"
    private const val KEY_REMOTE_PORT = "pref_remote_port"
    private const val KEY_BOOKMARKS = "pref_bookmarks_json"
    private const val KEY_LAST_VISITED_URL = "pref_last_visited_url"
    private const val KEY_LAST_VISITED_TITLE = "pref_last_visited_title"
    const val DEFAULT_LAST_URL = "https://www.youtube.com/tv"
    const val DEFAULT_LAST_TITLE = "YouTube TV"
    const val DEFAULT_ZOOM_LEVEL = 115

    /**
     * Process-singleton SharedPreferences reference.
     * Eliminates repeated file opens and legacy-migration checks on every preference read.
     * Initialized once on first access via getPrefs(); safe because ApplicationContext is stable.
     */
    @Volatile
    private var cachedPrefs: SharedPreferences? = null
    private val ioExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "VeyraPrefsIO").apply { isDaemon = true }
    }

    fun warmUp(context: Context) {
        getPrefs(context)
    }

    private fun getPrefs(context: Context): SharedPreferences {
        cachedPrefs?.let { return it }
        synchronized(this) {
            cachedPrefs?.let { return it }
            val appCtx = context.applicationContext
            val prefs = appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            // Migrate legacy preferences once (only if new prefs are empty and legacy has data)
            val legacy = appCtx.getSharedPreferences(LEGACY_PREFS_NAME, Context.MODE_PRIVATE)
            if (legacy.all.isNotEmpty() && prefs.all.isEmpty()) {
                val editor = prefs.edit()
                legacy.all.forEach { (key, value) ->
                    when (value) {
                        is Boolean -> editor.putBoolean(key, value)
                        is Int -> editor.putInt(key, value)
                        is Long -> editor.putLong(key, value)
                        is Float -> editor.putFloat(key, value)
                        is String -> editor.putString(key, value)
                        is Set<*> -> @Suppress("UNCHECKED_CAST") editor.putStringSet(key, value as Set<String>)
                    }
                }
                editor.apply()
            }
            cachedPrefs = prefs
            return prefs
        }
    }

    /**
     * In-memory bookmark caches for synchronous reads and O(1) isBookmarked() lookups.
     * Updated synchronously in saveBookmarks() before background SharedPreferences persistence.
     */
    @Volatile
    private var bookmarksCache: List<Bookmark>? = null

    @Volatile
    private var bookmarkUrlCache: Set<String>? = null

    fun getZoomLevel(context: Context): Int {
        return getPrefs(context).getInt(KEY_ZOOM_LEVEL, DEFAULT_ZOOM_LEVEL)
    }

    fun isRemoteEnabled(context: Context): Boolean {
        return getPrefs(context).getBoolean(KEY_REMOTE_ENABLED, false)
    }

    fun getRemoteSessionToken(context: Context): String? {
        return getPrefs(context).getString(KEY_REMOTE_TOKEN, null)?.takeIf { it.isNotBlank() }
    }

    fun getRemoteLastPort(context: Context): Int {
        return getPrefs(context).getInt(KEY_REMOTE_PORT, 8765)
    }

    fun saveRemoteSession(context: Context, enabled: Boolean, token: String?, port: Int) {
        getPrefs(context).edit()
            .putBoolean(KEY_REMOTE_ENABLED, enabled)
            .apply {
                if (token.isNullOrBlank()) remove(KEY_REMOTE_TOKEN) else putString(KEY_REMOTE_TOKEN, token)
            }
            .putInt(KEY_REMOTE_PORT, port)
            .apply()
    }

    fun clearRemoteSession(context: Context) {
        getPrefs(context).edit()
            .putBoolean(KEY_REMOTE_ENABLED, false)
            .remove(KEY_REMOTE_TOKEN)
            .apply()
    }

    fun setZoomLevel(context: Context, level: Int) {
        getPrefs(context).edit().putInt(KEY_ZOOM_LEVEL, level).apply()
    }

    fun isDesktopMode(context: Context): Boolean {
        return getPrefs(context).getBoolean(KEY_DESKTOP_MODE, true)
    }

    fun setDesktopMode(context: Context, enabled: Boolean) {
        getPrefs(context).edit().putBoolean(KEY_DESKTOP_MODE, enabled).apply()
    }

    fun getDomainDesktopMode(context: Context, host: String?, default: Boolean): Boolean {
        val h = dev.veyra.tv.browser.navigation.UrlHandler.extractDomain(host)
        if (h.isBlank()) return default
        val key = "pref_domain_desktop_$h"
        val prefs = getPrefs(context)
        return if (prefs.contains(key)) prefs.getBoolean(key, default) else default
    }

    fun setDomainDesktopMode(context: Context, host: String?, enabled: Boolean) {
        val h = dev.veyra.tv.browser.navigation.UrlHandler.extractDomain(host)
        if (h.isBlank()) return
        getPrefs(context).edit().putBoolean("pref_domain_desktop_$h", enabled).apply()
    }

    fun getDisabledShieldSites(context: Context): Set<String> {
        val prefs = getPrefs(context)
        val stored = prefs.getStringSet(KEY_SHIELD_DISABLED_SITES, null)
        if (stored != null) return stored
        // One-time compatibility read of legacy pref_domain_shield_<host> = false entries
        val migrated = HashSet<String>()
        for ((key, value) in prefs.all) {
            if (key.startsWith("pref_domain_shield_") && value == false) {
                val rawHost = key.removePrefix("pref_domain_shield_")
                val site = dev.veyra.tv.browser.navigation.UrlHandler.extractRegistrableDomain(rawHost)
                if (site.isNotBlank()) migrated.add(site)
            }
        }
        prefs.edit().putStringSet(KEY_SHIELD_DISABLED_SITES, migrated).apply()
        return migrated
    }

    fun isSiteShieldEnabled(context: Context, urlOrHost: String?): Boolean {
        if (!isContentBlockerEnabled(context)) return false
        val site = dev.veyra.tv.browser.navigation.UrlHandler.extractRegistrableDomain(urlOrHost)
        if (site.isBlank()) return true
        return !getDisabledShieldSites(context).contains(site)
    }

    fun setSiteShieldEnabled(context: Context, urlOrHost: String?, enabled: Boolean) {
        val site = dev.veyra.tv.browser.navigation.UrlHandler.extractRegistrableDomain(urlOrHost)
        if (site.isBlank()) return
        val current = getDisabledShieldSites(context).toMutableSet()
        if (enabled) {
            current.remove(site)
        } else {
            current.add(site)
        }
        getPrefs(context).edit()
            .putStringSet(KEY_SHIELD_DISABLED_SITES, current)
            .apply()
        dev.veyra.tv.browser.filter.OttScriptletEngine.invalidate(context.applicationContext)
    }

    fun getDomainShieldEnabled(context: Context, host: String?, default: Boolean): Boolean {
        val site = dev.veyra.tv.browser.navigation.UrlHandler.extractRegistrableDomain(host)
        if (site.isBlank()) return default
        return if (getDisabledShieldSites(context).contains(site)) false else default
    }

    fun setDomainShieldEnabled(context: Context, host: String?, enabled: Boolean) {
        setSiteShieldEnabled(context, host, enabled)
    }

    fun isContentBlockerEnabled(context: Context): Boolean {
        return getPrefs(context).getBoolean(KEY_CONTENT_BLOCKER_ENABLED, true)
    }

    fun setContentBlockerEnabled(context: Context, enabled: Boolean) {
        getPrefs(context).edit().putBoolean(KEY_CONTENT_BLOCKER_ENABLED, enabled).apply()
        dev.veyra.tv.browser.filter.OttScriptletEngine.invalidate(context.applicationContext)
    }

    fun isAutoOttScriptletsEnabled(context: Context): Boolean {
        return getPrefs(context).getBoolean(KEY_AUTO_OTT_SCRIPTLETS_ENABLED, true)
    }

    fun setAutoOttScriptletsEnabled(context: Context, enabled: Boolean) {
        getPrefs(context).edit().putBoolean(KEY_AUTO_OTT_SCRIPTLETS_ENABLED, enabled).apply()
        dev.veyra.tv.browser.filter.OttScriptletEngine.invalidate(context.applicationContext)
    }

    fun getShieldLevel(context: Context): ShieldLevel {
        val raw = getPrefs(context).getString(KEY_SHIELD_LEVEL, ShieldLevel.STANDARD.name)
        return if (raw == ShieldLevel.AGGRESSIVE.name) ShieldLevel.AGGRESSIVE else ShieldLevel.STANDARD
    }

    fun setShieldLevel(context: Context, level: ShieldLevel) {
        getPrefs(context).edit().putString(KEY_SHIELD_LEVEL, level.name).apply()
    }

    fun getVideoQualityMode(context: Context): VideoQualityMode {
        val raw = getPrefs(context).getString(KEY_VIDEO_QUALITY_MODE, VideoQualityMode.AUTO.name)
        return VideoQualityMode.entries.firstOrNull { it.name == raw } ?: VideoQualityMode.AUTO
    }

    fun setVideoQualityMode(context: Context, mode: VideoQualityMode) {
        getPrefs(context).edit().putString(KEY_VIDEO_QUALITY_MODE, mode.name).apply()
    }

    fun isHttpsFirstEnabled(context: Context): Boolean {
        return getPrefs(context).getBoolean(KEY_HTTPS_FIRST_ENABLED, true)
    }

    fun setHttpsFirstEnabled(context: Context, enabled: Boolean) {
        getPrefs(context).edit().putBoolean(KEY_HTTPS_FIRST_ENABLED, enabled).apply()
    }

    fun isSponsorBlockEnabled(context: Context): Boolean {
        return getPrefs(context).getBoolean(KEY_SPONSORBLOCK_ENABLED, false)
    }

    fun setSponsorBlockEnabled(context: Context, enabled: Boolean) {
        getPrefs(context).edit().putBoolean(KEY_SPONSORBLOCK_ENABLED, enabled).apply()
    }

    // --- Per-Site Custom Cosmetic Rules (TV Element Zapper) ---

    @Volatile
    private var customCosmeticRulesCache: Map<String, List<String>>? = null

    private val FORBIDDEN_ROOT_SELECTORS = setOf("html", "body", "*", "video", ":root", "head")

    fun sanitizeCssSelector(raw: String?): String? {
        if (raw.isNullOrBlank()) return null
        val trimmed = raw.trim()
        if (trimmed.isEmpty() || trimmed.length > MAX_SELECTOR_LENGTH) return null
        val lower = trimmed.lowercase()
        if (FORBIDDEN_ROOT_SELECTORS.contains(lower)) return null
        if (trimmed.contains('{') ||
            trimmed.contains('}') ||
            trimmed.contains(';') ||
            trimmed.contains('\n') ||
            trimmed.contains('\r') ||
            trimmed.contains('\u0000') ||
            lower.contains("</style") ||
            lower.contains("<script")
        ) {
            return null
        }
        return trimmed
    }

    internal fun decodeCustomCosmeticRulesJson(raw: String?): Map<String, List<String>> {
        if (raw.isNullOrBlank()) return emptyMap()
        val result = LinkedHashMap<String, List<String>>()
        return try {
            val obj = JSONObject(raw)
            val keys = obj.keys()
            while (keys.hasNext() && result.size < MAX_CUSTOM_RULE_SITES) {
                val site = dev.veyra.tv.browser.navigation.UrlHandler.extractRegistrableDomain(keys.next())
                if (site.isBlank()) continue
                val arr = obj.optJSONArray(site) ?: continue
                val selectors = LinkedHashSet<String>()
                for (i in 0 until arr.length()) {
                    val clean = sanitizeCssSelector(arr.optString(i, "")) ?: continue
                    selectors.add(clean)
                    if (selectors.size >= MAX_CUSTOM_RULES_PER_SITE) break
                }
                if (selectors.isNotEmpty()) {
                    result[site] = selectors.toList()
                }
            }
            result
        } catch (_: Exception) {
            emptyMap()
        }
    }

    internal fun encodeCustomCosmeticRulesJson(map: Map<String, List<String>>): String {
        val obj = JSONObject()
        for ((site, selectors) in map) {
            if (selectors.isEmpty()) continue
            val arr = JSONArray()
            for (sel in selectors) {
                arr.put(sel)
            }
            obj.put(site, arr)
        }
        return obj.toString()
    }

    internal fun addCustomRuleToMap(
        existing: Map<String, List<String>>,
        urlOrHost: String?,
        rawSelector: String?
    ): Pair<Map<String, List<String>>, Boolean> {
        val site = dev.veyra.tv.browser.navigation.UrlHandler.extractRegistrableDomain(urlOrHost)
        val selector = sanitizeCssSelector(rawSelector)
        if (site.isBlank() || selector == null) return existing to false

        val mutable = LinkedHashMap<String, List<String>>(existing.size + 1)
        mutable.putAll(existing)
        val siteList = (mutable[site] ?: emptyList()).toMutableList()
        if (siteList.contains(selector)) return existing to false

        if (siteList.size >= MAX_CUSTOM_RULES_PER_SITE) {
            siteList.removeAt(0)
        }
        siteList.add(selector)

        if (!mutable.containsKey(site) && mutable.size >= MAX_CUSTOM_RULE_SITES) {
            val oldestKey = mutable.keys.firstOrNull()
            if (oldestKey != null) mutable.remove(oldestKey)
        }
        mutable[site] = siteList.toList()
        return mutable to true
    }

    private fun loadAllCustomCosmeticRules(context: Context): Map<String, List<String>> {
        customCosmeticRulesCache?.let { return it }
        val decoded = decodeCustomCosmeticRulesJson(
            getPrefs(context).getString(KEY_CUSTOM_COSMETIC_RULES, null)
        )
        customCosmeticRulesCache = decoded
        return decoded
    }

    fun getCustomCosmeticRules(context: Context, urlOrHost: String?): List<String> {
        val site = dev.veyra.tv.browser.navigation.UrlHandler.extractRegistrableDomain(urlOrHost)
        if (site.isBlank()) return emptyList()
        return loadAllCustomCosmeticRules(context)[site] ?: emptyList()
    }

    fun addCustomCosmeticRule(context: Context, urlOrHost: String?, rawSelector: String?): Boolean {
        val current = loadAllCustomCosmeticRules(context)
        val (updated, added) = addCustomRuleToMap(current, urlOrHost, rawSelector)
        if (!added) return false
        customCosmeticRulesCache = updated
        val appCtx = context.applicationContext
        ioExecutor.execute {
            getPrefs(appCtx).edit()
                .putString(KEY_CUSTOM_COSMETIC_RULES, encodeCustomCosmeticRulesJson(updated))
                .apply()
        }
        return true
    }

    fun clearCustomCosmeticRules(context: Context, urlOrHost: String?) {
        val site = dev.veyra.tv.browser.navigation.UrlHandler.extractRegistrableDomain(urlOrHost)
        if (site.isBlank()) return
        val current = loadAllCustomCosmeticRules(context)
        if (!current.containsKey(site)) return
        val updated = LinkedHashMap(current)
        updated.remove(site)
        customCosmeticRulesCache = updated
        val appCtx = context.applicationContext
        ioExecutor.execute {
            getPrefs(appCtx).edit()
                .putString(KEY_CUSTOM_COSMETIC_RULES, encodeCustomCosmeticRulesJson(updated))
                .apply()
        }
    }

    fun getAllowlistedHosts(context: Context): Set<String> {
        return getPrefs(context).getStringSet(KEY_ALLOWLISTED_HOSTS, emptySet()) ?: emptySet()
    }

    fun addAllowlistedHost(context: Context, host: String) {
        val current = getAllowlistedHosts(context).toMutableSet()
        current.add(host)
        getPrefs(context).edit().putStringSet(KEY_ALLOWLISTED_HOSTS, current).apply()
    }

    fun removeAllowlistedHost(context: Context, host: String) {
        val current = getAllowlistedHosts(context).toMutableSet()
        current.remove(host)
        getPrefs(context).edit().putStringSet(KEY_ALLOWLISTED_HOSTS, current).apply()
    }

    fun clearAllowlist(context: Context) {
        getPrefs(context).edit().remove(KEY_ALLOWLISTED_HOSTS).apply()
    }

    // --- Compact Shield Rules & Allowlist Backup/Restore (JSON) ---

    internal const val SHIELD_BACKUP_SCHEMA_VERSION = 1
    internal const val MAX_BACKUP_HOSTS = 200

    data class ShieldBackup(
        val schemaVersion: Int,
        val allowlistedHosts: Set<String>,
        val disabledShieldSites: Set<String>,
        val customCosmeticRules: Map<String, List<String>>
    )

    data class BackupImportResult(
        val success: Boolean,
        val importedHosts: Int = 0,
        val importedDisabledSites: Int = 0,
        val importedRuleSites: Int = 0
    )

    internal fun encodeShieldBackupJson(backup: ShieldBackup): String {
        val root = JSONObject()
        root.put("version", backup.schemaVersion)
        root.put("allowlistedHosts", JSONArray(backup.allowlistedHosts.sorted().take(MAX_BACKUP_HOSTS)))
        root.put("disabledShieldSites", JSONArray(backup.disabledShieldSites.sorted().take(MAX_BACKUP_HOSTS)))
        root.put("customCosmeticRules", JSONObject(encodeCustomCosmeticRulesJson(backup.customCosmeticRules)))
        return root.toString()
    }

    internal fun decodeShieldBackupJson(rawJson: String?): ShieldBackup? {
        if (rawJson.isNullOrBlank()) return null
        return try {
            val root = JSONObject(rawJson)
            val version = root.optInt("version", -1)
            if (version != SHIELD_BACKUP_SCHEMA_VERSION) return null

            val hosts = LinkedHashSet<String>()
            val hostsArr = root.optJSONArray("allowlistedHosts")
            if (hostsArr != null) {
                for (i in 0 until hostsArr.length()) {
                    val norm = dev.veyra.tv.browser.navigation.UrlHandler.normalizeHost(hostsArr.optString(i, ""))
                    if (!norm.isNullOrBlank() && norm.contains('.')) {
                        hosts.add(norm)
                        if (hosts.size >= MAX_BACKUP_HOSTS) break
                    }
                }
            }

            val disabled = LinkedHashSet<String>()
            val disabledArr = root.optJSONArray("disabledShieldSites")
            if (disabledArr != null) {
                for (i in 0 until disabledArr.length()) {
                    val site = dev.veyra.tv.browser.navigation.UrlHandler.extractRegistrableDomain(
                        disabledArr.optString(i, "")
                    )
                    if (site.isNotBlank() && site.contains('.')) {
                        disabled.add(site)
                        if (disabled.size >= MAX_BACKUP_HOSTS) break
                    }
                }
            }

            val rulesObj = root.optJSONObject("customCosmeticRules")
            val rules = if (rulesObj != null) {
                decodeCustomCosmeticRulesJson(rulesObj.toString())
            } else {
                emptyMap()
            }

            ShieldBackup(
                schemaVersion = version,
                allowlistedHosts = hosts,
                disabledShieldSites = disabled,
                customCosmeticRules = rules
            )
        } catch (_: Exception) {
            null
        }
    }

    fun exportShieldBackupJson(context: Context): String {
        val backup = ShieldBackup(
            schemaVersion = SHIELD_BACKUP_SCHEMA_VERSION,
            allowlistedHosts = getAllowlistedHosts(context),
            disabledShieldSites = getDisabledShieldSites(context),
            customCosmeticRules = loadAllCustomCosmeticRules(context)
        )
        return encodeShieldBackupJson(backup)
    }

    fun importShieldBackupJson(context: Context, rawJson: String?): BackupImportResult {
        val backup = decodeShieldBackupJson(rawJson) ?: return BackupImportResult(success = false)
        val appCtx = context.applicationContext
        val mergedHosts = (getAllowlistedHosts(appCtx) + backup.allowlistedHosts).take(MAX_BACKUP_HOSTS).toSet()
        val mergedDisabled = (getDisabledShieldSites(appCtx) + backup.disabledShieldSites).take(MAX_BACKUP_HOSTS).toSet()
        val mergedRules = LinkedHashMap<String, List<String>>()
        mergedRules.putAll(loadAllCustomCosmeticRules(appCtx))
        for ((site, selectors) in backup.customCosmeticRules) {
            if (mergedRules.size >= MAX_CUSTOM_RULE_SITES && !mergedRules.containsKey(site)) break
            val combined = LinkedHashSet<String>()
            mergedRules[site]?.let { combined.addAll(it) }
            for (sel in selectors) {
                if (combined.size >= MAX_CUSTOM_RULES_PER_SITE) break
                sanitizeCssSelector(sel)?.let { combined.add(it) }
            }
            if (combined.isNotEmpty()) {
                mergedRules[site] = combined.toList()
            }
        }
        synchronized(this) {
            customCosmeticRulesCache = mergedRules
            getPrefs(appCtx).edit()
                .putStringSet(KEY_ALLOWLISTED_HOSTS, mergedHosts)
                .putStringSet(KEY_SHIELD_DISABLED_SITES, mergedDisabled)
                .putString(KEY_CUSTOM_COSMETIC_RULES, encodeCustomCosmeticRulesJson(mergedRules))
                .apply()
        }
        dev.veyra.tv.browser.filter.OttScriptletEngine.invalidate(appCtx)
        return BackupImportResult(
            success = true,
            importedHosts = backup.allowlistedHosts.size,
            importedDisabledSites = backup.disabledShieldSites.size,
            importedRuleSites = backup.customCosmeticRules.size
        )
    }

    // --- Last Visited Page Management ---

    /** In-memory last-visited cache to avoid repeated SharedPreferences disk reads on Home screen loads. */
    @Volatile private var cachedLastUrl: String? = null
    @Volatile private var cachedLastTitle: String? = null

    fun getLastVisitedUrl(context: Context): String {
        cachedLastUrl?.let { return it }
        return (getPrefs(context).getString(KEY_LAST_VISITED_URL, DEFAULT_LAST_URL) ?: DEFAULT_LAST_URL)
            .also { cachedLastUrl = it }
    }

    fun getLastVisitedTitle(context: Context): String {
        cachedLastTitle?.let { return it }
        return (getPrefs(context).getString(KEY_LAST_VISITED_TITLE, DEFAULT_LAST_TITLE) ?: DEFAULT_LAST_TITLE)
            .also { cachedLastTitle = it }
    }

    fun setLastVisited(context: Context, url: String, title: String) {
        if (url.isBlank() || url == "about:blank") return
        synchronized(tabsCacheLock) {
            cachedLastUrl = url
            cachedLastTitle = title
            val current = tabsCacheEntry
            if (current != null && !current.fromPrefs) {
                tabsCacheEntry = null
            }
        }
        getPrefs(context).edit()
            .putString(KEY_LAST_VISITED_URL, url)
            .putString(KEY_LAST_VISITED_TITLE, title)
            .apply()
    }

    // --- Bookmarks Management ---

    fun getBookmarks(context: Context): List<Bookmark> {
        bookmarksCache?.let { return it }
        val raw = getPrefs(context).getString(KEY_BOOKMARKS, null)
        if (raw.isNullOrBlank()) {
            val empty = emptyList<Bookmark>()
            bookmarksCache = empty
            bookmarkUrlCache = emptySet()
            return empty
        }
        val list = mutableListOf<Bookmark>()
        try {
            val jsonArray = JSONArray(raw)
            for (i in 0 until jsonArray.length()) {
                val obj = jsonArray.getJSONObject(i)
                val bm = Bookmark.fromJson(obj)
                if (bm.url.isNotBlank()) {
                    // Repair corrupted bookmark if title is Hotstar but URL was mistakenly captured as YouTube
                    val fixedBm = if (bm.title.contains("Hotstar", ignoreCase = true) && bm.url.contains("youtube.com", ignoreCase = true)) {
                        bm.copy(url = "https://www.hotstar.com")
                    } else {
                        bm
                    }
                    list.add(fixedBm)
                }
            }
        } catch (_: Exception) {}
        val snapshot = list.toList()
        bookmarksCache = snapshot
        bookmarkUrlCache = snapshot.map { it.url.trim().lowercase() }.toHashSet()
        return snapshot
    }

    fun saveBookmarks(context: Context, bookmarks: List<Bookmark>) {
        val snapshot = bookmarks.toList()
        bookmarksCache = snapshot
        bookmarkUrlCache = snapshot.map { it.url.trim().lowercase() }.toHashSet()
        val appCtx = context.applicationContext
        ioExecutor.execute {
            val array = JSONArray()
            for (bm in snapshot) {
                array.put(bm.toJson())
            }
            getPrefs(appCtx).edit().putString(KEY_BOOKMARKS, array.toString()).apply()
        }
    }

    fun addBookmark(context: Context, url: String, title: String): Boolean {
        if (url.isBlank() || url == "about:blank") return false
        val current = getBookmarks(context).toMutableList()
        val cleanUrl = dev.veyra.tv.browser.navigation.UrlHandler.stripTrackingParams(url.trim())
        val cleanTitle = if (title.isBlank() || title == url) {
            extractHostOrTitle(cleanUrl)
        } else {
            title.trim()
        }

        val existingIdx = current.indexOfFirst { it.url.equals(cleanUrl, ignoreCase = true) }
        if (existingIdx >= 0) {
            // Update existing bookmark title
            current[existingIdx] = current[existingIdx].copy(title = cleanTitle)
        } else {
            // Add new bookmark to top of list
            current.add(0, Bookmark(url = cleanUrl, title = cleanTitle))
        }
        saveBookmarks(context, current)
        return true
    }

    fun removeBookmark(context: Context, url: String): Boolean {
        val cleanUrl = dev.veyra.tv.browser.navigation.UrlHandler.stripTrackingParams(url.trim())
        val current = getBookmarks(context).toMutableList()
        val removed = current.removeAll { it.url.equals(cleanUrl, ignoreCase = true) }
        if (removed) {
            saveBookmarks(context, current)
        }
        return removed
    }

    /**
     * O(1) bookmark existence check using an in-memory URL set cache.
     * The cache is invalidated whenever bookmarks are written (saveBookmarks).
     * This avoids JSON parsing the full bookmark array on every page navigation event.
     */
    fun isBookmarked(context: Context, url: String?): Boolean {
        if (url.isNullOrBlank() || url == "about:blank") return false
        val cleanUrl = dev.veyra.tv.browser.navigation.UrlHandler.stripTrackingParams(url.trim()).lowercase()
        val cache = bookmarkUrlCache ?: getBookmarks(context)
            .map { it.url.trim().lowercase() }
            .toHashSet()
            .also { bookmarkUrlCache = it }
        return cache.contains(cleanUrl)
    }

    // --- Browsing History Management ---

    private const val KEY_HISTORY = "pref_history_json"
    private const val MAX_HISTORY_ITEMS = 60

    fun getHistory(context: Context): List<HistoryItem> {
        val raw = getPrefs(context).getString(KEY_HISTORY, null) ?: return emptyList()
        val list = mutableListOf<HistoryItem>()
        try {
            val jsonArray = JSONArray(raw)
            for (i in 0 until jsonArray.length()) {
                val item = HistoryItem.fromJson(jsonArray.getJSONObject(i))
                if (item.url.isNotBlank()) list.add(item)
            }
        } catch (_: Exception) {}
        return list
    }

    fun addHistory(context: Context, url: String, title: String) {
        if (url.isBlank() || url == "about:blank" || url.startsWith("data:") || url.startsWith("javascript:")) return
        val current = getHistory(context).toMutableList()
        val cleanUrl = url.trim()
        val cleanTitle = if (title.isBlank() || title == url) extractHostOrTitle(cleanUrl) else title.trim()
        current.removeAll { it.url.equals(cleanUrl, ignoreCase = true) }
        current.add(0, HistoryItem(url = cleanUrl, title = cleanTitle))
        if (current.size > MAX_HISTORY_ITEMS) {
            current.subList(MAX_HISTORY_ITEMS, current.size).clear()
        }
        val snapshot = current.toList()
        val appCtx = context.applicationContext
        ioExecutor.execute {
            val array = JSONArray()
            snapshot.forEach { array.put(it.toJson()) }
            getPrefs(appCtx).edit().putString(KEY_HISTORY, array.toString()).apply()
        }
    }

    fun removeHistoryItem(context: Context, id: String) {
        val current = getHistory(context).filterNot { it.id == id }
        val appCtx = context.applicationContext
        ioExecutor.execute {
            val array = JSONArray()
            current.forEach { array.put(it.toJson()) }
            getPrefs(appCtx).edit().putString(KEY_HISTORY, array.toString()).apply()
        }
    }

    fun clearHistory(context: Context) {
        getPrefs(context).edit().remove(KEY_HISTORY).apply()
    }

    // --- Continue Watching Management ---

    private const val KEY_CONTINUE_WATCHING = "pref_continue_watching_json"
    private const val MAX_CONTINUE_WATCHING_ITEMS = 8

    @Volatile
    private var continueWatchingCache: List<ContinueWatchingItem>? = null

    data class ContinueWatchingItem(
        val url: String,
        val cleanedTitle: String,
        val domain: String,
        val timestampMs: Long = System.currentTimeMillis(),
        val progressSeconds: Long = 0L,
        val durationSeconds: Long = 0L,
        val thumbnailUrl: String? = null,
        val localThumbPath: String? = null
    ) {
        fun toJson(): JSONObject = JSONObject().apply {
            put("url", url)
            put("cleanedTitle", cleanedTitle)
            put("domain", domain)
            put("timestampMs", timestampMs)
            put("progressSeconds", progressSeconds)
            put("durationSeconds", durationSeconds)
            if (!thumbnailUrl.isNullOrBlank()) put("thumbnailUrl", thumbnailUrl)
            if (!localThumbPath.isNullOrBlank()) put("localThumbPath", localThumbPath)
        }

        companion object {
            fun fromJson(obj: JSONObject): ContinueWatchingItem? {
                val url = obj.optString("url", "").trim()
                if (url.isBlank()) return null
                return ContinueWatchingItem(
                    url = url,
                    cleanedTitle = obj.optString("cleanedTitle", "").trim(),
                    domain = obj.optString("domain", "").trim(),
                    timestampMs = obj.optLong("timestampMs", 0L),
                    progressSeconds = obj.optLong("progressSeconds", 0L),
                    durationSeconds = obj.optLong("durationSeconds", 0L),
                    thumbnailUrl = obj.optString("thumbnailUrl", "").trim().ifBlank { null },
                    localThumbPath = obj.optString("localThumbPath", "").trim().ifBlank { null }
                )
            }
        }
    }

    private fun normalizeContinueWatchingUrl(url: String): String {
        val trimmed = dev.veyra.tv.browser.navigation.UrlHandler.stripTrackingParams(url.trim())
        return if (trimmed.length > 1 && trimmed.endsWith("/")) trimmed.dropLast(1) else trimmed
    }

    fun getContinueWatchingItems(context: Context): List<ContinueWatchingItem> {
        continueWatchingCache?.let { return it }
        val raw = getPrefs(context).getString(KEY_CONTINUE_WATCHING, null)
        if (raw.isNullOrBlank()) {
            continueWatchingCache = emptyList()
            return emptyList()
        }
        val list = mutableListOf<ContinueWatchingItem>()
        try {
            val jsonArray = JSONArray(raw)
            for (i in 0 until jsonArray.length()) {
                ContinueWatchingItem.fromJson(jsonArray.getJSONObject(i))?.let { list.add(it) }
            }
        } catch (_: Exception) {}
        val result = list.take(MAX_CONTINUE_WATCHING_ITEMS)
        continueWatchingCache = result
        return result
    }

    fun saveContinueWatchingItem(
        context: Context,
        url: String,
        cleanedTitle: String,
        domain: String,
        progressSeconds: Long,
        durationSeconds: Long,
        thumbnailUrl: String? = null,
        localThumbPath: String? = null
    ) {
        if (url.isBlank() || url == "about:blank" || url.startsWith("data:") || url.startsWith("javascript:")) return
        val cleanUrl = dev.veyra.tv.browser.navigation.UrlHandler.stripTrackingParams(url.trim())
        val normalizedUrl = normalizeContinueWatchingUrl(cleanUrl)
        val safeDomain = dev.veyra.tv.browser.navigation.UrlHandler.extractDomain(domain)
        val safeTitle = cleanedTitle.trim().ifBlank { safeDomain.ifBlank { extractHostOrTitle(cleanUrl) } }

        val current = getContinueWatchingItems(context).toMutableList()
        val existingMatch = current.firstOrNull { existing ->
            normalizeContinueWatchingUrl(existing.url).equals(normalizedUrl, ignoreCase = true) ||
                (safeDomain.isNotBlank() &&
                    existing.domain.equals(safeDomain, ignoreCase = true) &&
                    existing.cleanedTitle.equals(safeTitle, ignoreCase = true))
        }
        val resolvedThumbUrl = thumbnailUrl?.trim()?.ifBlank { null } ?: existingMatch?.thumbnailUrl
        val resolvedLocalPath = localThumbPath?.trim()?.ifBlank { null } ?: existingMatch?.localThumbPath
        current.removeAll { existing ->
            normalizeContinueWatchingUrl(existing.url).equals(normalizedUrl, ignoreCase = true) ||
                (safeDomain.isNotBlank() &&
                    existing.domain.equals(safeDomain, ignoreCase = true) &&
                    existing.cleanedTitle.equals(safeTitle, ignoreCase = true))
        }
        current.add(
            0,
            ContinueWatchingItem(
                url = cleanUrl,
                cleanedTitle = safeTitle,
                domain = safeDomain,
                timestampMs = System.currentTimeMillis(),
                progressSeconds = progressSeconds.coerceAtLeast(0L),
                durationSeconds = durationSeconds.coerceAtLeast(0L),
                thumbnailUrl = resolvedThumbUrl,
                localThumbPath = resolvedLocalPath
            )
        )
        if (current.size > MAX_CONTINUE_WATCHING_ITEMS) {
            current.subList(MAX_CONTINUE_WATCHING_ITEMS, current.size).clear()
        }
        val snapshot = current.toList()
        continueWatchingCache = snapshot
        val appCtx = context.applicationContext
        ioExecutor.execute {
            val array = JSONArray()
            snapshot.forEach { array.put(it.toJson()) }
            getPrefs(appCtx).edit().putString(KEY_CONTINUE_WATCHING, array.toString()).commit()
        }
    }

    fun updateContinueWatchingLocalThumb(context: Context, url: String, localThumbPath: String) {
        val normalizedUrl = normalizeContinueWatchingUrl(url)
        val current = getContinueWatchingItems(context).toMutableList()
        var changed = false
        val updated = current.map { item ->
            if (normalizeContinueWatchingUrl(item.url).equals(normalizedUrl, ignoreCase = true)) {
                changed = true
                item.copy(localThumbPath = localThumbPath)
            } else {
                item
            }
        }
        if (!changed) return
        continueWatchingCache = updated
        val appCtx = context.applicationContext
        ioExecutor.execute {
            val array = JSONArray()
            updated.forEach { array.put(it.toJson()) }
            getPrefs(appCtx).edit().putString(KEY_CONTINUE_WATCHING, array.toString()).commit()
        }
    }

    fun removeContinueWatchingItem(context: Context, url: String) {
        val normalizedUrl = normalizeContinueWatchingUrl(url)
        val snapshot = getContinueWatchingItems(context).filterNot {
            normalizeContinueWatchingUrl(it.url).equals(normalizedUrl, ignoreCase = true)
        }
        continueWatchingCache = snapshot
        val appCtx = context.applicationContext
        ioExecutor.execute {
            val array = JSONArray()
            snapshot.forEach { array.put(it.toJson()) }
            getPrefs(appCtx).edit().putString(KEY_CONTINUE_WATCHING, array.toString()).commit()
        }
    }

    fun flushPendingWrites(timeoutMs: Long = 300L) {
        try {
            ioExecutor.submit {}.get(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (_: Exception) {}
    }

    // --- Browser Tabs Management ---

    private const val KEY_TABS = "pref_tabs_json"

    private data class TabsCacheEntry(
        val tabs: List<TabSession>,
        val fromPrefs: Boolean
    )

    private val tabsCacheLock = Any()

    @Volatile
    private var tabsCacheEntry: TabsCacheEntry? = null

    fun getTabs(context: Context): List<TabSession> {
        tabsCacheEntry?.let { return it.tabs }
        synchronized(tabsCacheLock) {
            tabsCacheEntry?.let { return it.tabs }
            val raw = getPrefs(context).getString(KEY_TABS, null)
            if (raw.isNullOrBlank()) {
                val fallback = listOf(
                    TabSession(url = getLastVisitedUrl(context), title = getLastVisitedTitle(context), isActive = true)
                )
                tabsCacheEntry = TabsCacheEntry(fallback, fromPrefs = false)
                return fallback
            }
            val list = mutableListOf<TabSession>()
            try {
                val jsonArray = JSONArray(raw)
                for (i in 0 until jsonArray.length()) {
                    list.add(TabSession.fromJson(jsonArray.getJSONObject(i)))
                }
            } catch (_: Exception) {}
            return if (list.isEmpty()) {
                val fallback = listOf(
                    TabSession(url = getLastVisitedUrl(context), title = getLastVisitedTitle(context), isActive = true)
                )
                tabsCacheEntry = TabsCacheEntry(fallback, fromPrefs = false)
                fallback
            } else {
                val snapshot = list.toList()
                tabsCacheEntry = TabsCacheEntry(snapshot, fromPrefs = true)
                snapshot
            }
        }
    }

    fun saveTabs(context: Context, tabs: List<TabSession>) {
        val snapshot = tabs.toList()
        val array = JSONArray()
        snapshot.forEach { array.put(it.toJson()) }
        val json = array.toString()
        val appContext = context.applicationContext
        synchronized(tabsCacheLock) {
            getPrefs(appContext).edit().putString(KEY_TABS, json).apply()
            tabsCacheEntry = TabsCacheEntry(snapshot, fromPrefs = true)
        }
    }

    fun addTab(context: Context, url: String, title: String): TabSession {
        val current = getTabs(context).map { it.copy(isActive = false) }.toMutableList()
        val newTab = TabSession(url = url, title = title.ifBlank { "New Tab" }, isActive = true)
        current.add(newTab)
        saveTabs(context, current)
        return newTab
    }

    fun closeTab(context: Context, tabId: String): List<TabSession> {
        val current = getTabs(context).toMutableList()
        val index = current.indexOfFirst { it.id == tabId }
        if (index != -1) {
            val removedWasActive = current[index].isActive
            current.removeAt(index)
            if (removedWasActive && current.isNotEmpty()) {
                val nextActive = current.getOrNull(index.coerceAtMost(current.size - 1)) ?: current.first()
                val nextIdx = current.indexOf(nextActive)
                if (nextIdx != -1) {
                    current[nextIdx] = nextActive.copy(isActive = true)
                }
            }
        }
        if (current.isEmpty()) {
            current.add(TabSession(url = DEFAULT_LAST_URL, title = DEFAULT_LAST_TITLE, isActive = true))
        }
        saveTabs(context, current)
        return current
    }

    fun setActiveTab(context: Context, tabId: String): TabSession? {
        val current = getTabs(context).map { it.copy(isActive = it.id == tabId) }
        saveTabs(context, current)
        return current.firstOrNull { it.id == tabId }
    }

    enum class SiteInputMode {
        DPAD,
        POINTER;

        companion object {
            fun fromName(raw: String?): SiteInputMode? = when (raw?.uppercase()) {
                "DPAD" -> DPAD
                "POINTER" -> POINTER
                // Backward compatibility: previously saved SPATIAL entries fall back to DPAD
                "SPATIAL" -> DPAD
                else -> null
            }
        }
    }

    data class SiteMemory(
        val zoomPercent: Int = 100,
        val inputMode: SiteInputMode? = null,
        val autoFullscreen: Boolean = false,
        val updatedAt: Long = 0L
    )

    @Volatile
    private var siteMemoryCache: MutableMap<String, SiteMemory>? = null

    fun normalizeSiteMemoryHost(urlOrHost: String?): String {
        val host = dev.veyra.tv.browser.navigation.UrlHandler.extractHost(urlOrHost.orEmpty()).trim().lowercase()
        return if (host.startsWith("www.")) host.removePrefix("www.") else host
    }

    @Synchronized
    private fun loadSiteMemoryMap(context: Context): MutableMap<String, SiteMemory> {
        siteMemoryCache?.let { return it }
        val map = LinkedHashMap<String, SiteMemory>()
        val raw = getPrefs(context).getString(KEY_SITE_MEMORY, null)
        if (!raw.isNullOrBlank()) {
            try {
                val root = JSONObject(raw)
                val keys = root.keys()
                while (keys.hasNext()) {
                    val host = keys.next().trim().lowercase()
                    val obj = root.optJSONObject(host) ?: continue
                    val zoom = obj.optInt("z", 100).coerceIn(75, 150)
                    val mode = SiteInputMode.fromName(obj.optString("m", ""))
                    val autoFs = obj.optBoolean("f", false)
                    val ts = obj.optLong("t", 0L)
                    if (host.isNotBlank()) {
                        map[host] = SiteMemory(zoom, mode, autoFs, ts)
                    }
                }
            } catch (_: Throwable) {}
        }
        siteMemoryCache = map
        return map
    }

    @Synchronized
    private fun persistSiteMemoryMap(context: Context, map: Map<String, SiteMemory>) {
        val snapshot = map.entries
            .sortedByDescending { it.value.updatedAt }
            .take(MAX_SITE_MEMORY_HOSTS)
        val appCtx = context.applicationContext
        ioExecutor.execute {
            val root = JSONObject()
            for ((host, entry) in snapshot) {
                val obj = JSONObject()
                obj.put("z", entry.zoomPercent.coerceIn(75, 150))
                entry.inputMode?.let { obj.put("m", it.name) }
                if (entry.autoFullscreen) obj.put("f", true)
                obj.put("t", entry.updatedAt)
                root.put(host, obj)
            }
            getPrefs(appCtx).edit().putString(KEY_SITE_MEMORY, root.toString()).apply()
        }
    }

    fun getSiteMemory(context: Context, urlOrHost: String?): SiteMemory? {
        val host = normalizeSiteMemoryHost(urlOrHost)
        if (host.isBlank()) return null
        return synchronized(this) {
            loadSiteMemoryMap(context)[host]
        }
    }

    fun updateSiteMemory(
        context: Context,
        urlOrHost: String?,
        zoomPercent: Int? = null,
        inputMode: SiteInputMode? = null,
        clearInputMode: Boolean = false,
        autoFullscreen: Boolean? = null
    ): SiteMemory? {
        val host = normalizeSiteMemoryHost(urlOrHost)
        if (host.isBlank()) return null
        return synchronized(this) {
            val map = loadSiteMemoryMap(context)
            val prev = map[host] ?: SiteMemory()
            val nextZoom = (zoomPercent ?: prev.zoomPercent).coerceIn(75, 150)
            val nextMode = if (clearInputMode) null else (inputMode ?: prev.inputMode)
            val nextFs = autoFullscreen ?: prev.autoFullscreen
            if (nextZoom == 100 && nextMode == null && !nextFs) {
                map.remove(host)
                persistSiteMemoryMap(context, map)
                return@synchronized null
            }
            val updated = SiteMemory(
                zoomPercent = nextZoom,
                inputMode = nextMode,
                autoFullscreen = nextFs,
                updatedAt = System.currentTimeMillis()
            )
            map[host] = updated
            if (map.size > MAX_SITE_MEMORY_HOSTS) {
                val oldest = map.entries.minByOrNull { it.value.updatedAt }?.key
                if (oldest != null) map.remove(oldest)
            }
            persistSiteMemoryMap(context, map)
            updated
        }
    }

    fun resetSiteMemory(context: Context, urlOrHost: String?) {
        val host = normalizeSiteMemoryHost(urlOrHost)
        if (host.isBlank()) return
        synchronized(this) {
            val map = loadSiteMemoryMap(context)
            if (map.remove(host) != null) {
                persistSiteMemoryMap(context, map)
            }
        }
    }

    private fun extractHostOrTitle(url: String): String {
        return dev.veyra.tv.browser.navigation.UrlHandler.extractDisplayHost(url)
    }
}

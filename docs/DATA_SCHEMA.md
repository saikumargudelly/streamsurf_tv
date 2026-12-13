# Data, Preferences & Disk Cache Schema — StreamSurf TV (`v0.2.5`)

StreamSurf TV uses **zero SQLite/Room databases** for application data. All user state, preferences, per-domain overrides, and media caches are stored in `SharedPreferences` XML files and bounded disk directories under `filesDir/` and `cacheDir/`.

---

## 1. `SharedPreferences` Files & Keys

### A. Primary Preferences: `streamsurf_tv_preferences` (`BrowserPreferences.kt`)
*(Legacy `veyra_tv_preferences` is migrated once on first access if `streamsurf_tv_preferences` is empty and `veyra_tv_preferences` is non-empty.)*

| Key | Type | Default | Flush Mode | Purpose / Cap |
|---|---|---|---|---|
| `pref_desktop_mode` | `Boolean` | `true` | `.apply()` | Global Desktop User-Agent toggle (`SecurityPolicy.DESKTOP_USER_AGENT`). |
| `pref_content_blocker_enabled` | `Boolean` | `true` | `.apply()` | Global Ad & Tracker Shield (`ContentBlocker.isEnabled`) toggle. |
| `pref_allowlisted_hosts` | `StringSet` | `emptySet()` | `.apply()` | Hostnames exempted from `ContentBlocker` filtering. |
| `pref_zoom_level` | `Int` | `115` (`DEFAULT_ZOOM_LEVEL`) | `.apply()` | Global page zoom percentage (`70`–`200`, step `15`). |
| `pref_last_visited_url` | `String` | `"https://www.youtube.com/tv"` | `.apply()` | Hero banner resume URL (cached in `cachedLastUrl`). |
| `pref_last_visited_title` | `String` | `"YouTube TV"` | `.apply()` | Hero banner resume title (cached in `cachedLastTitle`). |
| `pref_domain_desktop_<domain>` | `Boolean` | *(unset -> global)* | `.apply()` | Per-domain Desktop Mode override (normalized domain via `UrlHandler.extractDomain()`). |
| `pref_domain_shield_<domain>` | `Boolean` | *(unset -> global)* | `.apply()` | Per-domain Ad & Tracker Shield override. |
| `pref_bookmarks_json` | `String` (JSON Array) | `null` | `.apply()` on `ioExecutor` | Saved `Bookmark` list; O(1) URL lookup cached in `bookmarkUrlCache`. |
| `pref_history_json` | `String` (JSON Array) | `null` | `.apply()` on `ioExecutor` | Visited `HistoryItem` list, **capped at 60 items** (`MAX_HISTORY_ITEMS = 60`). |
| `pref_tabs_json` | `String` (JSON Array) | `null` | `.apply()` on `ioExecutor` | Open `TabSession` list (falls back to 1 active tab with `lastVisitedUrl`). |
| `pref_continue_watching_json` | `String` (JSON Array) | `null` | **`.commit()`** on `ioExecutor` | `ContinueWatchingItem` list, **capped at 8 items** (`MAX_CONTINUE_WATCHING_ITEMS = 8`). |

#### `.commit()` vs. `.apply()` Flush Rules
- **Continue Watching (`KEY_CONTINUE_WATCHING`):** Uses synchronous **`.commit()`** inside `ioExecutor` (`saveContinueWatchingItem`, `updateContinueWatchingLocalThumb`, `removeContinueWatchingItem`) so playback progress survives immediate TV power-off or `am force-stop`, backed by `BrowserPreferences.flushPendingWrites(300L)` in `MainActivity.onStop()`.
- **All Other Keys:** Use asynchronous **`.apply()`** (on `ioExecutor` for JSON arrays, or directly for scalar primitives).

---

### B. JSON Schemas (`BrowserPreferences`, `Bookmark`, `HistoryItem`, `TabSession`)

#### `ContinueWatchingItem` (`pref_continue_watching_json`)
```json
[
  {
    "url": "https://www.youtube.com/watch?v=dQw4w9WgXcQ",
    "cleanedTitle": "Video Title",
    "domain": "youtube.com",
    "timestampMs": 1765000000000,
    "progressSeconds": 142,
    "durationSeconds": 600,
    "thumbnailUrl": "https://i.ytimg.com/vi/dQw4w9WgXcQ/mqdefault.jpg",
    "localThumbPath": "/data/user/0/dev.veyra.tv.browser/files/cw_thumbs/<md5>.jpg"
  }
]
```

#### `Bookmark` (`pref_bookmarks_json`)
```json
[{ "url": "https://www.hotstar.com", "title": "Hotstar", "addedAt": 1765000000000 }]
```
*(Includes legacy repair in `getBookmarks()` for Hotstar-titled bookmarks accidentally saved with a `youtube.com` URL.)*

#### `HistoryItem` (`pref_history_json`)
```json
[{ "id": "uuid", "url": "https://...", "title": "Page Title", "visitedAt": 1765000000000 }]
```

#### `TabSession` (`pref_tabs_json`)
```json
[{ "id": "uuid", "url": "https://...", "title": "Tab Title", "isActive": true, "lastAccessed": 1765000000000 }]
```

---

### C. Auxiliary `SharedPreferences` Files
| File Name | Owner | Keys | Purpose |
|---|---|---|---|
| `veyra_cache_prefs` | `CacheManager.kt` | `last_auto_trim_ms` (`Long`) | Enforces 24-hour (`AUTO_TRIM_INTERVAL_MS`) cooldown on startup `autoTrimIfNeeded()`. |
| `veyra_update_prefs` | `GitHubUpdateChecker.kt` | `last_update_check_ms` (`Long`) | Enforces 12-hour (`CHECK_INTERVAL_MS`) cooldown on GitHub Releases API polling. |

---

## 2. Disk Directory Layout (`filesDir/` & `cacheDir/`)

| Path | Owner | Format & Resolution | Memory `LruCache` | Persistence / Eviction Rules |
|---|---|---|---|---|
| `filesDir/cw_thumbs/<md5(url)>.jpg` | `ContinueWatchingThumbCache` | **JPEG (quality 80)**, **`320x180`**, decoded as **`RGB_565`** | `1,536 KB` (~1.5 MB) | Survives `clearSafeCache()` and `force-stop`. Max remote download `1,000,000` bytes. |
| `filesDir/favicons/<normalized_host>.png` | `FaviconCache` | **PNG (quality 100)**, **`64x64`** | `2,048 KB` (or `heap/16` `[512..2048] KB` on `isLowRamDevice`) | Survives `clearSafeCache()`. |
| `filesDir/last_crash.txt` | `VeyraApplication` | UTF-8 plain text | N/A | Overwritten on uncaught exception with timestamp, thread, exception, stacktrace. |
| `cacheDir/hero_thumbnails/<md5(url)>.png` | `HeroThumbnailCache` | **PNG (quality 90)**, max **`960x540`** (decoded as `RGB_565` from disk; `ARGB_8888` on `captureFromWebView`) | `8,192 KB` (or `heap/16` `[2048..8192] KB` on `isLowRamDevice`) | Pruned after **14 days** (`STALE_FILE_MAX_AGE_MS`) by `CacheManager.pruneAppCaches()`. |
| `cacheDir/favicons/` | `CacheManager` | *(Legacy/pruned path)* | N/A | Pruned after **14 days** by `CacheManager.pruneAppCaches()`. |
| `cacheDir/updates/veyra-tv-<version>.apk` | `GitHubUpdateChecker` | Signed `.apk` | N/A | Old `.apk`s deleted before new download; wiped by `clearSafeCache()` / `autoTrimIfNeeded()`. |
| `dataDir/app_webview/` (`Cache`, `Code Cache`, `GPUCache`, `Service Worker`) | System WebView + `CacheManager` | Chromium internal | N/A | Measured in `measureTotalCacheBytes()`; `Cache` cleared on Tier 1 (`> 200 MB` auto-trim or manual); `Service Worker` + `CookieManager` + `WebStorage` wiped only on Tier 2 (`resetAllSiteData()`). |

---

## 3. Cache-Clear Behavior (`CacheManager.kt`)

1. **Tier 1 — `clearSafeCache()` ("Clear Cache (Keep Logins)"):**
   - Calls `webView?.clearCache(true)` (skipped if `isFullscreenPlaying()`).
   - Deletes `cacheDir/updates/` and files older than 14 days in `cacheDir/favicons/` and `cacheDir/hero_thumbnails/`.
   - **Preserves** `CookieManager`, `WebStorage`, `Service Worker`, `filesDir/cw_thumbs/`, `filesDir/favicons/`, and `BrowserPreferences`.
2. **Tier 2 — `resetAllSiteData()` ("Reset All Site Data"):**
   - Runs Tier 1 cleanup plus `webView?.clearHistory()`, `webView?.clearFormData()`, `CookieManager.removeAllCookies()`, `WebStorage.deleteAllData()`, and deletes `app_webview/Default/Service Worker` & `app_webview/Service Worker`.
3. **Smart Auto-Trim (`autoTrimIfNeeded()`):**
   - Runs once per process on startup (throttled to once every 24h via `veyra_cache_prefs`). If `measureTotalCacheBytes() > 200 MB` and `!isFullscreenPlaying()`, runs `pruneAppCaches()` and `webView?.clearCache(true)`.

# Functional Design Document (FDD) — StreamSurf TV (`v0.2.5`)

This document specifies all user-facing features, UI states, edge-case rules, and remote-control behaviors as implemented in `MainActivity.kt`, `activity_main.xml`, `VirtualPointerController.kt`, and `SecurityPolicy.kt`.

---

## 1. Home Screen & Navigation (`homeContainer`)

### Top Navigation Bar & Action Controls
- **Category Pills (`layoutNavPills`):**
  1. `btnNavPillHome` (**Home**) — Displays `layoutHomeMainContent` (Hero card, Continue Watching shelf, Streaming shelf, Bookmarks shelf).
  2. `btnNavPillStreaming` (**Streaming**) — Scrolls/focuses the Streaming OTT shelf.
  3. `btnNavPillBookmarks` (**Bookmarks**) — Scrolls/focuses the Bookmarks shelf.
  4. `btnNavPillHistory` (**History**) — Switches to `layoutHistoryPage` (`renderHistoryPage()`).
  5. `btnNavPillTabs` (**Tabs**) — Switches to `layoutTabsPage` (`renderTabsPage()`).
- **Top-Right Action Controls:**
  - `btnTopSearch` — Toggles `searchBarLayout` (`inputUrlOrSearch`, `btnClearSearch`, `btnGo`) and updates `updateDpadFocusGraph()` so D-pad Down from the top bar enters `inputUrlOrSearch`.
  - `btnTileSettings` — Opens `showHomeSettingsDialog()` `PopupWindow` with:
    - `Ad & Tracker Shield: ON/OFF`
    - `Virtual Pointer Mode: ON/OFF`
    - `Storage & Cache (<size>)` -> opens `showCacheManagerDialog()` (`Clear Cache (Keep Logins)` vs. `Reset All Site Data`).
  - `btnHomeUpdate` — Hidden (`View.GONE`) by default; becomes `View.VISIBLE` with `"Update Available (<tagName>)"` when `GitHubUpdateChecker.checkForUpdateOnStartup()` detects a newer non-draft, non-prerelease GitHub release.
  - `clockHome` — Live tabular system clock (`TextClock`).

### Hero Banner (`cardHeroContinue`)
- Displays the last visited page (`BrowserPreferences.getLastVisitedUrl()` / `getLastVisitedTitle()`) with background artwork from `HeroThumbnailCache` (`imgHeroBackground` + `scrimHeroBackground`), status chips (`chipHeroShield`, `chipHeroTime`), platform icon (`imgHeroThumbnail`), progress bar (`barHeroProgress`), and two primary CTAs:
  - `btnHeroResume` — Loads the last visited URL in the active tab.
  - `btnHeroNewTab` — Creates a new tab / opens search or DuckDuckGo.

### Continue Watching & Streaming OTT Shelves
- **`layoutContinueWatchingSection`:** Positioned **directly above** `scrollShelfStreaming` inside `layoutHomeMainContent`. Hidden (`View.GONE`) when empty; shows up to **8** `16:9` cards (`cardHeightPx = 76dp`, `cardWidthPx = 76dp * 16/9 ≈ 135dp`) when populated.
- **`scrollShelfStreaming`:** Horizontal shelf of 8 built-in OTT tiles (`tileYoutube`, `tilePrime`, `tileHotstar`, `tileNetflix`, `tileSonyLiv`, `tileZee5`, `tileJioCinema`, `tileAppleTv`) backed by `OttPlatformRegistry`, plus `tileAddShortcut` to add custom URL bookmarks.
- **`scrollShelfBookmarks`:** Horizontal shelf of user-saved bookmarks (`Bookmark`), with item count (`tvHomeBookmarksCount`) and long-press/dialog deletion (`showDeleteBookmarkDialog`).

---

## 2. Continue Watching Qualification & Thumbnails

### Qualification Threshold & Reporting
- **Active Playback Threshold:** In `SecurityPolicy.buildMediaPlaybackScript()` and `MainActivity.ContinueWatchingBridge.reportPlayback()`, a `<video>` element qualifies once **`currentTime >= 5` seconds OR `accumulatedSec >= 5` seconds** (`if (cur < 5L) return` in Kotlin).
- **1080p Overscan Safe-Zone:** `homeContainer`'s inner `LinearLayout` in `activity_main.xml` enforces 5% TV overscan padding (`paddingStart="48dp"`, `paddingEnd="48dp"`, `paddingTop="27dp"`, `paddingBottom="27dp"`).
- **Reporting Cadence:** Fires immediately upon qualification, then throttled to every **15,000 ms** during `timeupdate`, and flushed immediately on `pause`, `ended`, `fullscreenchange` (exit), `pagehide`, `MainActivity.onPause()`, and `showHomeScreen()` (via `window.__veyraFlushContinueWatching()`, which also posts `__veyra_flush_cw` to child `iframe`s).
- **Deduplication & Cap:** `BrowserPreferences.saveContinueWatchingItem()` deduplicates by normalized URL (trailing `/` stripped) or `(domain, cleanedTitle)` match, moves the latest entry to index `0`, and caps the list at **8 items** (`MAX_CONTINUE_WATCHING_ITEMS = 8`).

### Title-Cleaning Rules (`cleanContinueWatchingTitle`)
1. Generic player titles (`"streamvin"`, `"vidsrc"`, `"filemoon"`, `"embed"`, `"player"`, `"video"`) are ignored in favor of `webView.title`.
2. Strips bracketed quality tags matching `\s*[\[\(](?:1080p|720p|480p|4K|UHD|HD|CAM|HDRip|WEB-DL|BluRay)[^\]\)]*[\]\)]`.
3. Strips SEO suffixes (`" - Watch Online"`, `" | Watch Online"`, `" - Full Movie"`, `" - Free Streaming"`, `" - Watch Free"`, `" - YouTube"`, `" - JioHotstar"`, `" - Hotstar"`, `" - Netflix"`, `" - Prime Video"`, `" - SonyLIV"`, `" - ZEE5"`, `" - MX Player"` and `|` variants).
4. Trims trailing/leading `' '`, `'-'`, `'|'`, `'•'`, `':'`, `'—'`, `'–'`, falling back to `UrlHandler.extractDomain(url)`.

### 3-Tier Thumbnail Waterfall (`ContinueWatchingThumbCache` & `MainActivity`)
1. **Tier 1 — YouTube `mqdefault.jpg`:** `ContinueWatchingThumbCache.extractYouTubeThumbnailUrl(url)` matches `youtube.com/(watch?v=|embed/|shorts/|tv#...v=)` or `youtu.be/` 11-char IDs and prefetches `https://i.ytimg.com/vi/<id>/mqdefault.jpg`.
2. **Tier 2 — Page Metadata (`poster` / `og:image` / `twitter:image`):** `bestPoster()` in `buildMediaPlaybackScript()` checks `video.poster`, then `meta[property="og:image"]`, then `meta[name="twitter:image"]`.
3. **Tier 3 — `PixelCopy` Fallback + Branded Domain Gradient:** If no remote URL is available and the `<video>` occupies `> 25%` width & height (or is fullscreen), `capturePixelCopyFallback()` (API 26+) captures a `320x180` `RGB_565` frame from `activity.window`, rejects near-black frames (`isLikelyBlackFrame()` checks 16 grid points for luminance > 18), and saves JPEG quality 80 to `filesDir/cw_thumbs/`. Beneath any thumbnail, `buildDomainGradientDrawable()` renders a branded domain gradient (Crimson/Slate for YouTube, Indigo/Navy for Hotstar, hash-selected palette for others) plus `FaviconCache` icon or monogram.

### Item Removal
- **Long-press `DPAD_CENTER`** or pressing **`KEYCODE_MENU`** on a Continue Watching card opens `showRemoveContinueWatchingDialog()`, which removes the item via `BrowserPreferences.removeContinueWatchingItem()` and refreshes the shelf.

---

## 3. In-Browser Toolbar (`navToolbar`) & `More` Dropdown

### Toolbar Controls & Visibility Rules
- **Controls:** `btnNavBack`, `btnNavForward`, `btnNavReload`, `btnNavHome`, `tvCurrentUrl` (clickable omnibar opening `showEditUrlDialog()`), `btnNavBookmark` (tap toggles bookmark; long-press opens `showBookmarksDialog()`), `btnNavPointer`, `btnNavFullscreen`, `btnNavMore`. *(Legacy inline buttons `btnNavZoomOut`, `tvNavZoomLevel`, `btnNavZoomIn`, `btnNavVolumeDown`, `btnNavVolumeUp`, `btnNavShield`, `btnNavQrLogin`, `btnNavDesktop` are hidden `View.GONE` and surfaced via `btnNavMore`.)*
- **Dynamic `Forward` Visibility:** `updateToolbarNavigationState()` sets `btnNavForward.visibility = if (controller.canGoForward()) View.VISIBLE else View.GONE`, and dims `btnNavBack.alpha` to `0.5f` when `!canGoBack()`.
- **`Stop / Reload` Behavior:** `setPageLoadingState(true)` sets `isPageLoading = true` and swaps `btnNavReload` to `ic_clear` (`"Stop loading"`) in `loadWebPage()` and `onPageStartedCallback`; `setPageLoadingState(false)` restores `ic_nav_reload` (`@string/nav_reload`) in `onPageFinishedCallback`, `onPageErrorCallback` (`onReceivedError`), `onSslErrorCallback`, `onRendererCrashCallback`, and when `stopLoading()` is tapped.
- **5-Second Auto-Hide Timer:** `showNavToolbar()` animates `navToolbar` to `translationY(0f)`, `alpha(1f)` (`180ms` with `.withLayer()`) and posts `toolbarAutoHideRunnable` for **5,000 ms**. Auto-hide is paused/re-scheduled if `isMoreDropdownOpen == true` or `binding.tvCurrentUrl.hasFocus()`.
- **10-Foot TV App Mode (`isTvAppUrl`):** For `youtube.com/tv`, `/tv#`, `netflix.com/tv`, `primevideo.com/mytv`, `hotstar.com/in/subscribe/sign-in`, `disneyplus.com/begin`, `navToolbar` starts hidden and `VirtualPointerController` is forced off so native D-pad navigation works unimpeded.

### `More` Dropdown (`showBrowserMoreDropdown` & `showDropdownPopup`)
- Renders a `PopupWindow` (`290dp` wide, `#181A22` surface, `20px` corner radius) anchored to `btnNavMore` (`btnTileSettings` on Home).
- **Circular Edge-Trapped D-Pad Focus:**
  - `rowViews.first().nextFocusUpId = rowViews.last().id` and `rowViews.last().nextFocusDownId = rowViews.first().id` (wrapping Up/Down within the menu).
  - `DPAD_LEFT` and `DPAD_RIGHT` are consumed (`return true` in `setOnKeyListener`) so focus cannot escape sideways.
- **Menu Items:**
  1. `Open Tabs (N)` -> returns to Home and opens `layoutTabsPage`.
  2. `Desktop Mode: ON/OFF` -> toggles global/WebView Desktop UA and saves per-domain override via `BrowserPreferences.setDomainDesktopMode(this, host, ...)`.
  3. `Ad & Tracker Shield: ON/OFF` -> toggles `ContentBlocker.isEnabled` and saves per-domain override via `BrowserPreferences.setDomainShieldEnabled(this, host, ...)`.
  4. `Zoom In (<percent>%)` / `Zoom Out (<percent>%)` -> adjusts `70%`–`200%` in `15%` steps (skipped on `youtube.com/tv` canvas).
  5. `TV QR / Code Sign-In` -> launches platform-specific QR/code login or chooser dialog.
  6. `Storage & Cache (<size>)` -> opens `showCacheManagerDialog()`.

---

## 4. Fullscreen Playback & Virtual Pointer

### Fullscreen Lifecycle & Controls
- **Zero-Freeze Layering:** `VeyraWebChromeClient.onShowCustomView()` keeps `browserContainer` visible and places `fullscreenContainer` (`#000000`) on top via `bringToFront()`, sets `FLAG_KEEP_SCREEN_ON`, requests `AudioManager.AUDIOFOCUS_GAIN`, and hides `navToolbar`.
- **Auto-Resume Across `fullscreenchange`:** `SecurityPolicy.buildMediaPlaybackScript()` listens to `fullscreenchange` / `webkitfullscreenchange` and schedules `resumeCheck` at `150ms` and `400ms` to call `v.play()` on any paused, non-ended `<video>` that has `currentTime > 0` or was active within the last 5 seconds.
- **`DPAD_CENTER` / `ENTER` Play/Pause + HUD:** When `webChromeClient.isFullscreen` is true and Virtual Pointer Mode is off, a single press (`repeatCount == 0`) calls `toggleFullscreenVideoPlayPause()`, which traverses `document` and same-origin `iframe`s to toggle `.play()`/`.pause()` and displays `zoomToastOverlay` (`"▶ Playing"` or `"⏸ Paused"`) for `1,200ms`.

### Virtual Pointer (`VirtualPointerController`)
- **Z-Order:** `tvCursorView` (`44dp x 44dp`, `elevation="50dp"`) sits above `fullscreenContainer` in `rootContainer` and calls `bringToFront()` on activation and fullscreen wake.
- **Activation:** Toolbar `btnNavPointer`, Home `btnTilePointer` / Settings, dedicated remote keys (`PROG_RED/GREEN/YELLOW/BLUE`, `GUIDE`, `INFO`, `CAPTIONS`, `HELP`), or **long-press `DPAD_CENTER`/`ENTER`** (`repeatCount == 12`, ~600ms) inside `browserContainer`.
- **Synthesized Touch & DOM Dispatch:** On `DPAD_CENTER`, if over `fullscreenContainer` or `webView`, dispatches native `MotionEvent.ACTION_DOWN` + `ACTION_UP` (`40ms` delay, `SOURCE_TOUCHSCREEN`) for Chromium `UserActivation`, plus `evaluateJavascript` to handle fullscreen triggers and `Enter` key events on `youtube.com/tv`.
- **3-Second Fullscreen Auto-Hide:** In fullscreen mode, `fullscreenAutoHideRunnable` fades `tvCursorView` out (`200ms`) after **3,000 ms** of inactivity; any D-pad press wakes it immediately (`wakeCursorIfFullscreen()`).

### Connectivity HUD Pill & Smart Reconnection (`tvNetworkStatusBanner`)
- **Non-Blocking HUD Pill:** Sits at top-end inside the `48dp`/`27dp` overscan safe zone (`elevation="62dp"`, `focusable="false"`, `clickable="false"`), animating with RenderThread `alpha` + `translationY` (`150ms`).
- **Offline State (800ms Debounced):** Displays `"Offline • Waiting for connection…"` in dark crimson (`#2A161B` with `#EF5350` dot/border).
- **Reconnected State (`Offline -> Online`):** Updates to `"Back online • Reconnecting…"` in dark emerald (`#13261E` with `#4CAF50` dot/border) and auto-hides after `2200ms`.
- **Automatic Recovery:**
  - Broken page in `browserContainer` (`VeyraWebViewClient.hasNetworkError`): auto-reloads (`webView.reload()` or `loadWebPage(lastFailedUrl)`).
  - Active/fullscreen `<video>` without page error: dispatches `window.dispatchEvent(new Event('online'))` and resumes paused/stalled `<video>` elements (`readyState < 3 && !ended`) without a full page reload.
  - Home screen: retries pending `GitHubUpdateChecker.checkForUpdateOnStartup()` if the startup check failed offline.

---

## 5. Complete Remote Key & Back-Stack Matrix

| Key / Input | Home Screen (`homeContainer`) | Scrolled Home / Search Bar | `PopupWindow` Dropdown | Browser View (Standard Site) | Browser View (10-Foot TV App) | Virtual Pointer Active | Fullscreen Video |
|---|---|---|---|---|---|---|---|
| **`DPAD_UP`** | Focus moves up; top bar stays anchored | Focus moves up | Moves up (wraps bottom) | Reveals `navToolbar`; if at top (`!canScrollVertically(-1)`), focuses `btnNavHome` | Passed directly to WebView (use `MENU` for toolbar) | Moves cursor up (`5.5dp`–`50dp`); edge-scrolls at `<= 28dp` | Passed to fullscreen view / pointer |
| **`DPAD_DOWN`** | Focus moves down (`UpdateDpadFocusGraph`) | Enters `inputUrlOrSearch` if search open | Moves down (wraps top) | If `navToolbar` visible, hides toolbar & focuses `WebView` | Hides toolbar only if `navToolbar.hasFocus()` | Moves cursor down; edge-scrolls at `>= maxY - 28dp` | Passed to fullscreen view / pointer |
| **`DPAD_LEFT / RIGHT`** | Navigates pills/shelves; auto-centers horizontal shelves | Navigates search/tiles | Consumed (trapped inside menu) | Navigates `navToolbar` or WebView elements | Passed to TV app (e.g. YouTube rail) | Moves cursor left/right with `-7°`/`+7°` tilt; edge-scrolls | Moves cursor if pointer active |
| **`DPAD_CENTER` / `ENTER` / `BUTTON_A/C`** | Activates focused tile/pill (`0.96x` press spring) | Submits search / activates button | Selects row & dismisses | Activates focused control; **hold (`repeatCount == 12`) toggles Pointer** | Activates TV UI; repeat 1–11 suppressed; **hold toggles Pointer** | Clicks at cursor apex (`tipOffsetX/Y`) | Toggles Play/Pause + HUD toast (`▶ Playing` / `⏸ Paused`) |
| **`BACK` / `BUTTON_B` / `ESCAPE`** | Standard Android exit (or returns from History/Tabs to Home) | `ACTION_UP`: closes `searchBarLayout` or smooth-scrolls to top (`scrollY = 0`) | Dismisses `PopupWindow` | Unfocuses/hides `navToolbar`, else `goBackSkippingAuth()`, else `showHomeScreen()` | Short: `handleBackOrExitInWebView()` (`Escape` in watch/search/dialog, else `exitToBrowserHome()`); **Long-press**: shows `navToolbar` | Moves/exits via standard `BACK` (pointer does not consume `BACK`) | Exits fullscreen (`onHideCustomView()`) on standard sites; `handleBackOrExitInWebView` in TV apps |
| **`MENU` / `BOOKMARK`** | On Continue Watching card (`ACTION_UP`): opens Remove dialog | — | — | Toggles `navToolbar` visibility & focuses `btnNavHome` | Toggles `navToolbar` visibility & focuses `btnNavHome` | Toggles `navToolbar` | Toggles `navToolbar` |
| **`MEDIA_PLAY_PAUSE` / `NEXT` / `PREV` / `RW` / `FF`** | — | — | — | `RW`/`FF` zoom out/in (when not fullscreen) | Dispatches `k`, `Shift+N`, `Shift+P`, `j`, `l` to YouTube Leanback | — | In TV apps: dispatches media keys |
| **`PAGE_UP/DOWN` / `CHANNEL_UP/DOWN`** | `homeContainer.pageScroll(UP/DOWN)` | `homeContainer.pageScroll(UP/DOWN)` | — | `controller.pageWebUp()` / `pageWebDown()` | `controller.pageWebUp()` / `pageWebDown()` | — | — |

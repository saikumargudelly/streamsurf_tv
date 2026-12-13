# Technical Design Document (TDD) — StreamSurf TV (`v0.2.5`)

This document describes the internal software architecture, WebView lifecycle, consolidated document-start media engine, network ad-blocking pipeline, and concurrency model of **StreamSurf TV** (`dev.veyra.tv.browser`).

---

## 1. System Architecture & Module Responsibilities

```mermaid
flowchart TD
    App["VeyraApplication<br/>(Crash Handler, ContentBlocker Init, Prefs Warmup)"] --> Act["MainActivity<br/>(Home UI, D-Pad Routing, ContinueWatchingBridge)"]
    Act --> Ctrl["VeyraWebViewController<br/>(Single WebView, VeyraJsBridge, Priority, 75s Park)"]
    Act --> Ptr["VirtualPointerController<br/>(D-Pad Cursor, Hover JS, Touch Synthesis)"]
    Act --> Mot["TvMotionHelper & TvKeyTranslator<br/>(RenderThread Scale, Key Normalization)"]
    Act --> Prefs["BrowserPreferences & Caches<br/>(ContinueWatchingThumbCache, HeroThumbnailCache, FaviconCache, CacheManager)"]
    Act --> Upd["GitHubUpdateChecker<br/>(12h Releases Poll, FileProvider APK Install)"]

    Ctrl --> WVC["VeyraWebViewClient<br/>(URL Routing, CDN Fast-Path, SSL Cancel, Crash Recovery)"]
    Ctrl --> WCC["VeyraWebChromeClient<br/>(Fullscreen Overlay, Widevine DRM, Popup Block)"]
    Ctrl --> Sec["SecurityPolicy<br/>(WebSettings, Document-Start JS, SW Blocker, Cookies)"]

    WVC --> CB["ContentBlocker<br/>(Hard-Blocked Domains, Allowlist, Static Payloads)"]
    Sec --> CB
    CB --> Eng["FilterListAdBlockingEngine<br/>(EasyList Parser, SSAI/Media Immunity)"]
```

### Module Summary
- **`VeyraApplication` (`VeyraApplication.kt`):** Installs uncaught exception logger (`filesDir/last_crash.txt`), initializes `ContentBlocker` synchronously (`ESSENTIAL_RULES`), warms `BrowserPreferences` on a daemon thread (`VeyraPrefsWarmup`), clears proxy overrides via `ProxyController`, and gates `WebView.setWebContentsDebuggingEnabled` on `FLAG_DEBUGGABLE`.
- **`MainActivity` (`ui/MainActivity.kt`):** Hosts `homeContainer`, `browserContainer`, `fullscreenContainer`, `tvCursorView`, and `zoomToastOverlay`. Defers WebView warm-up, Safe Browsing, `CacheManager.autoTrimIfNeeded()`, DNS pre-warm (`www.youtube.com`, `i.ytimg.com`, `googlevideo.com`), and `GitHubUpdateChecker` until after the first Home frame (`window.decorView.post`).
- **`VeyraWebViewController` (`engine/VeyraWebViewController.kt`):** Owns the single `WebView` (`R.id.activeWebView`), `VeyraJsBridge` (`@JavascriptInterface`: `log`, `volumeUp`, `volumeDown`, `exitToBrowserHome`), zoom (`70%`–`200%`), tri-layer scroll (`scrollBy` + `MotionEvent.ACTION_SCROLL` + DOM `scrollBy`), `goBackSkippingAuth()`, and rate-limited `recoverRenderer()`.
- **`VeyraWebViewClient` (`engine/VeyraWebViewClient.kt`):** Enforces `m.youtube.com` -> `www.youtube.com` rewrite, `isTvSession` YouTube TV / auth-trap guards, `shouldInterceptRequest()` media fast-path + `ContentBlocker`, strict `handler?.cancel()` on `onReceivedSslError()`, and `onRenderProcessGone()` cleanup.
- **`VeyraWebChromeClient` (`engine/VeyraWebChromeClient.kt`):** Grants `PermissionRequest.RESOURCE_PROTECTED_MEDIA_ID` for Widevine DRM, blocks unsolicited `onCreateWindow()`, suppresses `onJsAlert`/`onJsConfirm`/`onJsPrompt`, provides a `1x1` transparent `getDefaultVideoPoster()`, and manages fullscreen `customView` over `browserContainer`.
- **`SecurityPolicy` (`security/SecurityPolicy.kt`):** Applies hardened `WebSettings`, registers document-start scripts (`CAP_1080P_DPR_SCRIPT`, `buildMediaPlaybackScript`, `DESKTOP_INJECTION_SCRIPT`, `YOUTUBE_AD_SHIELD_SCRIPT`), and configures `ServiceWorkerControllerCompat`.
- **`ContentBlocker` & `FilterListAdBlockingEngine` (`filter/`):** Pure-Kotlin EasyList engine (`assets/filters/easylist_core.txt`) with `HARD_BLOCKED_DOMAINS`, lock-free 256-entry `hostExtractionCache`, static empty payloads, and `isMediaOrStreamingResource()`.
- **`VirtualPointerController` (`ui/VirtualPointerController.kt`):** D-pad-driven virtual cursor with 5-tier acceleration (`5.5dp`–`50dp`), `+/-7°` tilt, 200ms debounced hover check (`HOVER_JS_TEMPLATE`), native touch + DOM click dispatch, and 3s fullscreen auto-hide.
- **`TvMotionHelper` & `TvKeyTranslator` (`ui/`):** RenderThread focus scaling (`120ms`, `1.05x`/`1.06x`), scroll centering, and gamepad/air-mouse key translation.
- **`UrlHandler` & `NetworkMonitor` (`navigation/`):** `UrlHandler` resolves omnibar input (`https://`, domain regex, DuckDuckGo search), enforces `http`/`https` scheme allowlist, and extracts normalized domains without `android.net.Uri`. `NetworkMonitor` wraps `ConnectivityManager.registerDefaultNetworkCallback()` to track `NET_CAPABILITY_INTERNET` + `NET_CAPABILITY_VALIDATED` with an `800ms` offline debounce, registered in `onStart()` / unregistered in `onStop()`, driving `tvNetworkStatusBanner` and smart `Offline -> Online` recovery (`reload()`, JS `online` + `<video>` `.play()`, or `GitHubUpdateChecker` retry).
- **`BrowserPreferences`, `ContinueWatchingThumbCache`, `HeroThumbnailCache`, `FaviconCache`, `CacheManager` (`storage/`):** Persistence and bounded memory/disk caches.
- **`GitHubUpdateChecker` (`update/GitHubUpdateChecker.kt`):** 12h throttled GitHub Releases API check, SemVer comparison, APK download to `cacheDir/updates/`, and `FileProvider` install.

---

## 2. WebView Lifecycle & Memory Management

```mermaid
stateDiagram-v2
    [*] --> DeferredInit: onCreate() -> window.decorView.post
    DeferredInit --> PausedOnHome: initializeWebView() + onPause() + RENDERER_PRIORITY_WAIVED
    PausedOnHome --> ActiveBrowser: loadWebPage(url) -> setRendererActive(true) + onResume()
    ActiveBrowser --> FullscreenVideo: onShowCustomView() -> FLAG_KEEP_SCREEN_ON + AUDIOFOCUS_GAIN
    FullscreenVideo --> ActiveBrowser: onHideCustomView() -> clearFlags + abandonAudioFocus
    ActiveBrowser --> PausedOnHome: showHomeScreen() -> onPause() + RENDERER_PRIORITY_WAIVED
    PausedOnHome --> ParkedIdle: 75s idle timer -> parkIdleWebView() -> destroyWebView()
    ParkedIdle --> ActiveBrowser: loadWebPage(url) -> lazy initializeWebView()
    ActiveBrowser --> Recovering: onRenderProcessGone() -> clearDeadWebViewReference()
    Recovering --> ActiveBrowser: recoverRenderer() (<= 2 crashes / 60s)
    Recovering --> PausedOnHome: > 2 crashes in 60s -> showHomeScreen()
```

### Key Invariants
- **Dynamic Renderer Priority (`VeyraWebViewController.setRendererActive`):** On API 26+, sets `WebView.RENDERER_PRIORITY_IMPORTANT` (`waivedWhenNotVisible = false`) while browsing, and `WebView.RENDERER_PRIORITY_WAIVED` (`waivedWhenNotVisible = true`) when on Home, `onPause()`, or `onStop()`.
- **75-Second Idle Teardown (`MainActivity.idleParkRunnable`):** When returning to Home (`showHomeScreen()`), schedules `idleParkRunnable` for `75_000L` ms. If still off-browser, `parkIdleWebView()` calls `destroyWebView(isDeadProcess = false)` (`flushCookies()`, `stopLoading()`, `loadUrl("about:blank")`, `clearHistory()`, `removeAllViews()`, `destroy()`), releasing the Chromium sandboxed renderer process while keeping `CookieManager`, `WebStorage`, `TabSession`s, and `ContinueWatching` items intact.
- **Lifecycle Flushes (`onPause` / `onStop` / `onTrimMemory`):**
  - `onPause()`: Clears `FLAG_KEEP_SCREEN_ON`, evaluates `window.__veyraFlushContinueWatching()`, pauses WebView & timers, and waives renderer priority.
  - `onStop()`: Abandons audio focus, pauses WebView, calls `SecurityPolicy.flushCookies()`, and blocks up to `300L` ms on `BrowserPreferences.flushPendingWrites(300L)`.
  - `onTrimMemory()`: Calls `webView?.clearCache(false)` on `TRIM_MEMORY_RUNNING_LOW` / `CRITICAL` **only when `!webChromeClient.isFullscreen`**.

---

## 3. Consolidated Document-Start Media Engine (`SecurityPolicy.kt`)

When `WebViewFeature.DOCUMENT_START_SCRIPT` is supported, `SecurityPolicy.applySecurityDefaults()` registers `buildMediaPlaybackScript(blockAv1)` for `setOf("*")` (plus `CAP_1080P_DPR_SCRIPT` on YouTube when `shouldCapDisplayTo1080p()`, `DESKTOP_INJECTION_SCRIPT` on `*`, and `YOUTUBE_AD_SHIELD_SCRIPT` on `youtube.com`).

```mermaid
sequenceDiagram
    participant SP as SecurityPolicy (Kotlin)
    participant JS as buildMediaPlaybackScript (JS)
    participant DOM as HTML5 <video>
    participant CW as ContinueWatchingBridge

    SP->>SP: hasHardwareAv1Decoder() via MediaCodecList + isLowRamDevice()
    SP->>JS: addDocumentStartJavaScript(blockAv1, "*")
    alt blockAv1 == true
        JS->>JS: Override MediaSource.isTypeSupported & mediaCapabilities.decodingInfo (reject av01/av1)
    end
    DOM->>JS: 'play' event (capture)
    JS->>DOM: Pause & clear src on all other <video> elements (Single Decoder Slot)
    DOM->>JS: 'timeupdate' event
    JS->>JS: Accumulate active playback seconds
    alt currentTime >= 5s OR accumulatedSec >= 5s
        JS->>CW: reportPlayback(title, cur, dur, bestPoster(), rect)
        Note over JS,CW: Immediate on qualify, then 15s throttle, plus flush on pause/ended/fs-exit/pagehide
    end
    DOM->>JS: 'fullscreenchange' / 'webkitfullscreenchange'
    JS->>DOM: At 150ms & 400ms: resume paused recently-active <video> via v.play()
```

---

## 4. Network & Ad-Blocking Pipeline (`VeyraWebViewClient` & `ContentBlocker`)

```mermaid
flowchart TD
    Req["shouldInterceptRequest(view, request)<br/>(!isForMainFrame)"] --> FastHost{"isFastPathMediaHost()<br/>(googlevideo, ytimg, ggpht,<br/>img/media.*.hotstar, non-ad akamaized)<br/>OR /_next/static/ OR /assets-x/"}
    FastHost -- Yes --> Allow["Return null (Direct Pass-Through)"]
    FastHost -- No --> AdStitch{"Ad-stitch host?<br/>(doubleclick, googlesyndication,<br/>googleadservices, pubads, hesads)"}
    AdStitch -- No --> SegExt{"Path ends with<br/>.m4s, .ts, .mpd, .m3u8, .aac?"}
    SegExt -- Yes --> Allow
    SegExt -- No --> CB["ContentBlocker.shouldIntercept()"]
    AdStitch -- Yes --> CB
    CB --> AllowCheck{"In allowlist?"}
    AllowCheck -- Yes --> Super["super.shouldInterceptRequest()"]
    AllowCheck -- No --> HardBlock{"HARD_BLOCKED_DOMAINS<br/>or EasyList match?"}
    HardBlock -- Yes --> Static["Return Static Empty Payload<br/>(EMPTY_BYTES / {} / /* blocked */ / 1x1 GIF)<br/>HTTP 200 OK"]
    HardBlock -- No --> MediaCheck{"isMediaOrStreamingResource()?<br/>(Range header, DRM, non-ad googlevideo)"}
    MediaCheck -- Yes --> Super
    MediaCheck -- No --> Super
```

- **Zero-Allocation Host Matching:** `ContentBlocker.extractHostFromUrl()` uses a lock-free 256-entry `ConcurrentHashMap` with a `\u0000` null sentinel. Domain matching checks exact equality and strict `.domain` suffix boundaries without regexes on the hot path.
- **Service Worker Interception:** `SecurityPolicy.configureServiceWorkerBlocker()` wires `ServiceWorkerControllerCompat` to `ContentBlocker.shouldIntercept()`, bypassing `googlevideo.com`, `ytimg.com`, and `ggpht.com`.
- **Static Payloads:** `EMPTY_BYTES`, `BLOCKED_JS_BYTES`, `BLOCKED_JSON_BYTES` (`"{}"`), `BLOCKED_CSS_BYTES`, and `EMPTY_GIF_BYTES` are pre-allocated byte arrays returning `200 OK` to eliminate ad-SDK retry loops.

---

## 5. Threading & Concurrency Model

| Thread / Executor | Owner | Responsibilities |
|---|---|---|
| **Main UI Thread (`Looper.getMainLooper()`)** | `MainActivity`, `VeyraWebViewController`, `VirtualPointerController` | View hierarchy, D-pad `dispatchKeyEvent()`, `WebView` API calls, `PopupWindow`s, `PixelCopy` callback registration. |
| **Android `RenderThread`** | System Compositor / `TvMotionHelper` | Hardware-accelerated `scaleX`/`scaleY`/`translationZ`/`alpha`/`translationY` animations (`120ms`/`180ms`). |
| **`VeyraPrefsWarmup` (Daemon Thread)** | `VeyraApplication` | Off-thread `SharedPreferences` XML pre-load at startup. |
| **`VeyraPrefsIO` (SingleThreadExecutor)** | `BrowserPreferences` | Async JSON serialization and `.apply()` / `.commit()` writes for bookmarks, history, tabs, and Continue Watching. |
| **`VeyraDnsPrewarm` (SingleThreadExecutor)** | `MainActivity` | Post-first-frame `InetAddress.getByName()` pre-warm for YouTube/CDN hosts. |
| **`CwThumb-IO` (SingleThreadExecutor)** | `ContinueWatchingThumbCache` | Remote thumbnail download, `RGB_565` downsample, `isLikelyBlackFrame` check, JPEG compression to `filesDir/cw_thumbs/`. |
| **`HeroThumb-Worker` (SingleThreadExecutor)** | `HeroThumbnailCache` | Hero artwork download/scaling (`960x540`) and PNG persistence to `cacheDir/hero_thumbnails/`. |
| **`FaviconCache-Disk` (SingleThreadExecutor)** | `FaviconCache` | `64x64` PNG favicon decoding and persistence to `filesDir/favicons/`. |
| **`VeyraCacheIO` (SingleThreadExecutor)** | `CacheManager` | Cache directory sizing, `pruneAppCaches()`, `autoTrimIfNeeded()`, and `Service Worker` wipe. |
| **`VeyraUpdateIO` (SingleThreadExecutor)** | `GitHubUpdateChecker` | GitHub Releases HTTPS poll and streaming APK download to `cacheDir/updates/`. |
| **Chromium Network / IO Threads** | Android System WebView | Calls `VeyraWebViewClient.shouldInterceptRequest()` and `ServiceWorkerClientCompat.shouldInterceptRequest()`. |

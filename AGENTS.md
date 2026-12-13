# AGENTS.md — StreamSurf TV (Veyra TV) Coding Agent Guardrails

This document defines the architectural invariants, hardware constraints, graphics rules, module map, and build commands for AI coding agents working in this repository (`dev.veyra.tv.browser`, current baseline `v0.2.5`, `versionCode = 8`).

---

## 1. Hard Constraints

- **Target Hardware:** Budget Android TV, Google TV, Amazon Fire TV (Fire OS 6+ / `minSdk = 25`), and Ethernet-only AOSP TV boxes (`android.hardware.wifi` `required="false"`) with **1 GB–2 GB RAM** and limited GPU/media decoder memory.
- **Single Active WebView:** Never allocate multiple concurrent `WebView` instances for tabs. `VeyraWebViewController` owns a single `WebView` (`R.id.activeWebView`) that is paused (`RENDERER_PRIORITY_WAIVED`) on Home and torn down after **75 seconds** (`75_000L` ms) idle on Home (`parkIdleWebView`) to release the Chromium sandboxed renderer process.
- **Zero Google Play Services (GMS):** Do **not** add `com.google.android.gms.*`, Firebase, Crashlytics, or Play Core dependencies. Only AndroidX (`core-ktx`, `appcompat`, `webkit`, `profileinstaller`) and Material (`com.google.android.material:material`) are permitted in `app/build.gradle.kts`.
- **R8 Full Mode (`android.enableR8.fullMode=true`):**
  - `isMinifyEnabled = true` and `isShrinkResources = true` are enabled on `release` builds in `app/build.gradle.kts`.
  - Any class/method exposed to WebView JS (`@JavascriptInterface` in `VeyraWebViewController.VeyraJsBridge` and `MainActivity.ContinueWatchingBridge`), `WebViewClient`/`WebChromeClient` overrides, or `androidx.profileinstaller.ProfileInstallReceiver` **must** be annotated with `@Keep` and/or covered in `app/proguard-rules.pro`.
- **APK Size Budget:** Keep the universal R8-minified signed release APK around **~1.8 MB**. Do not bundle native `.so` libraries (filter engine is pure Kotlin in `FilterListAdBlockingEngine`) or heavy image assets.
- **No Unsolicited Cleartext/Insecure Bypass:** `VeyraWebViewClient.onReceivedSslError()` must always call `handler?.cancel()`—never `handler?.proceed()`.

---

## 2. Graphics, Motion & 10-Foot TV UI Rules

- **RenderThread-Only Animations:** Animate only GPU-composited properties (`alpha`, `translationX`, `translationY`, `scaleX`, `scaleY`, `translationZ`, `rotation`). Never animate `width`, `height`, `margin`, or `padding` on D-pad focus changes.
- **`.withLayer()` Restriction:**
  - Allowed **only** on full-container transitions (`homeContainer`, `browserContainer`, `navToolbar`, `PopupWindow` card fade/scale in `MainActivity.kt`) and toolbar icon buttons (`TvMotionHelper.attachToolbarFocusAnimation`).
  - **Excluded** from per-card D-pad focus animations (`TvMotionHelper.attachTvFocusAnimation`), which instead set `forceHasOverlappingRendering(false)` and animate `scaleX`/`scaleY`/`translationZ` directly to avoid transient offscreen FBO allocation storms during rapid D-pad scrolling.
- **Never Hide Host WebView During Fullscreen:** In `VeyraWebChromeClient.onShowCustomView()`, **never** set `browserContainer` or `WebView` to `View.GONE` (this suspends Chromium's compositor and freezes `<video>`). Bring `fullscreenContainer` to front over `browserContainer` (`bringToFront()`).
- **1920x1080 Overscan Safe-Zone:** Standard 1080p TV overscan safe-zone is **5% (`48dp` horizontal / `27dp` vertical)**, enforced on the `homeContainer` child `LinearLayout` in `activity_main.xml` (`paddingStart="48dp"`, `paddingEnd="48dp"`, `paddingTop="27dp"`, `paddingBottom="27dp"`). Respect safe-zone margins when adding edge-anchored TV UI.

---

## 3. Core Kotlin Module Map

| Class / File | Package | Responsibility |
|---|---|---|
| `VeyraApplication` | `dev.veyra.tv.browser` | Process init, crash logger (`filesDir/last_crash.txt`), synchronous `ContentBlocker.initialize`, background `BrowserPreferences.warmUp`, proxy clear. |
| `MainActivity` | `ui` | Single-activity 10-foot Home + Browser host, D-pad routing (`dispatchKeyEvent`), `PopupWindow` dropdowns, `ContinueWatchingBridge`, tabs/history/bookmarks UI. |
| `VeyraWebViewController` | `engine` | Single `WebView` lifecycle, `VeyraJsBridge`, dynamic `RENDERER_PRIORITY_IMPORTANT`/`WAIVED`, 75s `parkIdleWebView`, crash recovery, tri-layer scroll, zoom. |
| `VeyraWebViewClient` | `engine` | `shouldOverrideUrlLoading` (YouTube TV / auth trap guards), `shouldInterceptRequest` (CDN & HLS/DASH fast-path), strict SSL cancel, `onRenderProcessGone`. |
| `VeyraWebChromeClient` | `engine` | HTML5 fullscreen (`onShowCustomView`/`onHideCustomView`), Widevine DRM `RESOURCE_PROTECTED_MEDIA_ID` grant, popup suppression, 1x1 transparent video poster. |
| `SecurityPolicy` | `security` | Hardened `WebSettings`, `DESKTOP_USER_AGENT`/`TV_LEANBACK_USER_AGENT`, `YOUTUBE_AD_SHIELD_SCRIPT`, `DESKTOP_INJECTION_SCRIPT`, `buildMediaPlaybackScript`, SW blocker. |
| `ContentBlocker` | `filter` | `AdBlockingEngine` facade, `HARD_BLOCKED_DOMAINS`, lock-free 256-entry host cache, static zero-GC blocked payloads (`EMPTY_BYTES`, `EMPTY_GIF_BYTES`, `{}`). |
| `FilterListAdBlockingEngine` | `filter` | Pure-Kotlin EasyList parser (`assets/filters/easylist_core.txt`), `ESSENTIAL_RULES` cold-start seed, `isMediaOrStreamingResource` SSAI/segment immunity. |
| `VirtualPointerController` | `ui` | D-pad-driven virtual mouse cursor, 5.5dp–50dp acceleration curve, +/-7 deg tilt, tip-anchored hover check, synthesized touch + DOM click, 3s FS auto-hide. |
| `TvMotionHelper` | `ui` | 120ms `DecelerateInterpolator(1.6f)` focus scale (`1.05x`/`1.06x`), press shrink (`0.96x`), horizontal/vertical scroll auto-centering. |
| `TvKeyTranslator` | `ui` | Normalizes gamepad/air-mouse keys (`BUTTON_B`/`ESCAPE` -> `BACK`, `BUTTON_A`/`BUTTON_C` -> `DPAD_CENTER`, `CHANNEL_UP/DOWN` -> `PAGE_UP/DOWN`). |
| `OttPlatformRegistry` | `ui.ott` | Enum + `ConcurrentHashMap` cache mapping 8 OTT services (YouTube, Prime Video, Hotstar, Netflix, Sony LIV, ZEE5, JioCinema, Apple TV) to icons/URLs. |
| `UrlHandler` | `navigation` | Input resolution (`https://` / domain regex / DuckDuckGo search fallback), `http`/`https` scheme allowlist, zero-alloc host/domain extraction. |
| `BrowserPreferences` | `storage` | `SharedPreferences` (`streamsurf_tv_preferences`) for settings, bookmarks, history (cap 60), tabs, Continue Watching (cap 8), per-domain overrides. |
| `ContinueWatchingThumbCache` | `storage` | `320x180` `RGB_565` JPEG cache in `filesDir/cw_thumbs/` + 1.5 MB `LruCache`, YouTube `mqdefault.jpg` & `PixelCopy` fallback with black-frame check. |
| `HeroThumbnailCache` | `storage` | Up to `960x540` PNG disk cache in `cacheDir/hero_thumbnails/` + 8 MB (or 1/16 heap on low-RAM) `LruCache`. |
| `FaviconCache` | `storage` | `64x64` PNG disk cache in `filesDir/favicons/` + 2 MB (or 1/16 heap on low-RAM) `LruCache`. |
| `CacheManager` | `storage` | Two-tier cache purge (`clearSafeCache` preserving logins vs. `resetAllSiteData`) and 24h/200 MB startup `autoTrimIfNeeded`. |
| `GitHubUpdateChecker` | `update` | Throttled 12h GitHub Releases API check (`saikumargudelly/streamsurf_tv`), `veyra-tv-latest.apk` download to `cacheDir/updates/`, `FileProvider` install. |

---

## 4. Build, Deploy & Profiling Commands

```bash
# 1. Run JVM unit tests
JAVA_HOME="/Applications/Android Studio.app/Contents/jbr/Contents/Home" ./gradlew test

# 2. Build R8 Full Mode release APK (outputs to app/build/outputs/apk/release/app-release.apk & dist/)
JAVA_HOME="/Applications/Android Studio.app/Contents/jbr/Contents/Home" ./gradlew assembleRelease

# 3. Verify APK signature (must NOT be CN=Android Debug for production)
apksigner verify --print-certs app/build/outputs/apk/release/app-release.apk

# 4. Install & launch on connected Android TV / emulator
adb install -r app/build/outputs/apk/release/app-release.apk
adb shell am start -W -n dev.veyra.tv.browser/.ui.MainActivity

# 5. Force ART speed-profile compilation & inspect memory / frame pacing
adb shell cmd package compile -m speed-profile -f dev.veyra.tv.browser
adb shell dumpsys meminfo dev.veyra.tv.browser
adb shell dumpsys gfxinfo dev.veyra.tv.browser
```

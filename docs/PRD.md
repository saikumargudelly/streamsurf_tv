# Product Requirements Document (PRD) — StreamSurf TV (`v0.2.5`)

**Document Status:** Baseline (`v0.2.5` / `versionCode = 8`)  
**Package ID:** `dev.veyra.tv.browser`  
**Minimum SDK:** Android 7.1 (API 25) | **Target / Compile SDK:** Android 15 (API 35)

---

## 1. Product Vision

**StreamSurf TV** (codebase namespace `dev.veyra.tv.browser`) is a lightweight, privacy-first, remote-first web browser engineered specifically for 10-foot television screens. It delivers a native Android TV / Google TV launcher-style Home experience paired with a single-WebView browsing engine, built-in ad and intervention shielding, and OTT login persistence—without requiring Google Play Services or heavy multi-process browser overhead.

---

## 2. Target Personas & Supported Platforms

### Target User Personas
1. **Living-Room Cord-Cutter:** Watches YouTube TV, JioHotstar, Prime Video, Netflix, Sony LIV, ZEE5, JioCinema, and Apple TV through a unified remote-friendly interface with persistent logins and one-click resume.
2. **Budget Streaming Stick Owner:** Uses 1 GB–2 GB RAM devices (Chromecast with Google TV HD, Fire TV Stick, Mi Box, entry-level Android TV panels) where mainstream mobile browsers trigger OOM kills or thermal throttling.
3. **Desktop-Site Web Streamer:** Needs to navigate standard desktop web pages on a TV using either native D-pad focus or an on-screen virtual mouse pointer without plugging in external peripherals.

### Supported TV Platforms (`AndroidManifest.xml`)
- **Google TV & Android TV** (`LEANBACK_LAUNCHER` intent filter, `android.software.leanback` `required="false"`).
- **Amazon Fire TV** (Fire OS 6+ via `minSdk = 25`, zero GMS dependency).
- **AOSP / Ethernet-Only TV Boxes** (`android.hardware.wifi`, `android.hardware.touchscreen`, `android.hardware.faketouch` all `required="false"`).
- **Standard Mobile/Tablet Fallback** (`LAUNCHER` intent filter included).

---

## 3. Core Value Propositions (Current `v0.2.5` Baseline)

1. **10-Foot Remote-First UX:**
   - Dedicated Home screen with category navigation pills (`Home`, `Streaming`, `Bookmarks`, `History`, `Tabs`), `Search`, `Settings`, Hero resume card, `16:9` Continue Watching shelf, Streaming OTT shelf, and Bookmarks shelf.
   - `TvKeyTranslator` normalizes third-party remotes, gamepads (`BUTTON_A`/`B`/`C`), and air mice (`ESCAPE`).
   - `VirtualPointerController` provides smooth D-pad cursor control with progressive acceleration (`5.5dp` to `50dp`) when desktop sites lack keyboard/D-pad support.
2. **Built-in Ad & Intervention Shield (`ContentBlocker` + `SecurityPolicy`):**
   - Pure-Kotlin EasyList engine (`assets/filters/easylist_core.txt` + `ESSENTIAL_RULES`) with zero native `.so` footprint.
   - Pre-parse JSON pruning on YouTube (`adPlacements`, `playerAds`, `adSlots`) and JioHotstar (`intervention_data` / `interventionData`).
   - HLS/DASH media segment immunity (`.m4s`, `.ts`, `.mpd`, `.m3u8`, `.aac`, Range requests) so streams never stall.
3. **OTT Login Persistence & Quick TV Sign-In:**
   - Persistent `CookieManager` + `domStorageEnabled` + `databaseEnabled` + Widevine `RESOURCE_PROTECTED_MEDIA_ID` grant.
   - One-click TV QR / Code Sign-In launchpads (`youtube.com/tv`, `primevideo.com/signin`, `hotstar.com/in/subscribe/sign-in`, `disneyplus.com/begin`, `netflix.com/tv8`).
4. **Low-RAM Discipline:**
   - Single active `WebView` with dynamic renderer priority (`RENDERER_PRIORITY_WAIVED` on Home) and **75-second idle teardown** (`parkIdleWebView`) while preserving cookies and session history.
   - Hardware AV1 `MediaCodecList` guard and single hardware `<video>` decoder slot cleanup.
5. **Self-Contained Distribution:**
   - ~1.8 MB R8-minified universal APK with `GitHubUpdateChecker` (12-hour throttled check + `FileProvider` in-app installer).

---

## 4. Explicit Non-Goals

- **No Google Play Services (GMS) / Firebase / Telemetry:** Zero analytics SDKs, crash-reporting clouds, or GMS dependencies; all crash logs (`filesDir/last_crash.txt`), history, bookmarks, and preferences stay strictly local.
- **No Multi-WebView Background Tabs:** Tabs are persisted lightweight `TabSession` metadata (`BrowserPreferences.KEY_TABS`); switching tabs navigates the single active `WebView` rather than keeping multiple Chromium renderer processes alive in RAM.
- **No Live Full-Resolution Webpage Screenshots on Home:** Continue Watching cards use `320x180` `RGB_565` thumbnails (`ContinueWatchingThumbCache`) with YouTube `mqdefault.jpg` / `poster` / `og:image` priority and `PixelCopy` fallback—never full-screen `ARGB_8888` bitmap arrays per card.
- **No Native C++ Adblock Binaries:** Zero NDK/JNI `.so` libraries to preserve ~1.8 MB universal APK size and 16 KB page-size compatibility across ARMv7, ARM64, and x86.

---

## 5. Measurable KPIs & Hardware Budgets

| Metric | Target / Budget | Verified Baseline (`v0.2.4` / `v0.2.5`) | Source / Enforcement |
|---|---|---|---|
| **Universal Release APK Size** | `<= 2.0 MB` | **~1.8 MB** (1,879,482 bytes in `v0.2.4`) | R8 Full Mode + `isShrinkResources = true` |
| **Host App Total PSS (Idle / Home)** | `< 130 MB` | **94.8 MB** (after 75s idle teardown) | `dumpsys meminfo`, `parkIdleWebView()` |
| **Graphics / GL+EGL Memory** | `< 25 MB` | **15.6 MB** (down ~73% after WebView park) | `dumpsys meminfo`, `RGB_565` thumbs, no per-card `.withLayer()` |
| **UI Frame Pacing (Jank %)** | `< 10%` janky frames | **7.69%** janky frames | `dumpsys gfxinfo`, `TvMotionHelper` RenderThread transforms |
| **Cold Start Target** | Fast first Home frame | Deferred WebView init via `window.decorView.post` | `MainActivity.scheduleDeferredStartupWork()` |
| **Network Telemetry** | `0` third-party calls | `0` analytics calls (only user-initiated nav + 12h GitHub Release check) | `GitHubUpdateChecker`, `VeyraApplication` |

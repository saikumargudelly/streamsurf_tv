# Changelog

All notable changes to **StreamSurf TV** will be documented in this file.

The format is based on [Keep a Changelog](https://keepachangelog.com/en/1.0.0/),
and this project adheres to [Semantic Versioning](https://semver.org/spec/v2.0.0.html).

---

## [0.3.0] - 2026-12-17

### Non-Cursor D-Pad & Hybrid Pointer Navigation
- Fixed `hideNavToolbar()` focus trap (`FOCUS_BLOCK_DESCENDANTS`, `clearFocus()`, `View.GONE`), stopped swallowing `DPAD_DOWN` on focused WebView and `DPAD_CENTER`/`ENTER` in HTML5 fullscreen, added contextual pointer-off focus restoration, and enabled auto Virtual Pointer on desktop pages with per-host manual override.

### 4-Phase Graphite Iris 10-Foot UI/UX Redesign
- Standardized Graphite Iris tokens (`#858CA3` muted text, `48dp`/`27dp` overscan safe-zone) and removed 13 zombie views and placeholder assets.
- Added lazy `ViewStub` `TvSideDrawerController` (inline `LEFT`/`RIGHT` Zoom & Volume steppers, focus-trapped SSL warning) and unified non-blocking HUD pill.
- Rebalanced `288dp` Hero + `200×112dp` Continue Watching + `144×88dp` tiles, added top-anchored `TvSearchModalController` (`resolveActivity`-gated Voice), and migrated History & Tabs to lazy `ViewStub` + `RecyclerView` (`TvHistoryAdapter`, `TvTabsAdapter`).

### New Brand Identity
- Two-tone Kinetic Wave-Play mark (`#8F94FF` / `#D6D8FF`) across adaptive icon, compressed legacy PNGs, `320×180` TV banner, in-app header, and `favicon.svg`.

### Docs
- Rewritten `README.md` with Why/What/How highlights.

---

## [0.2.5] - 2026-12-13

A stability, smart reconnection, and codebase consolidation release following `v0.2.4.2`—engineered for Android TV, Google TV, and Fire OS devices (1 GB–2 GB RAM) with no Google Play Services dependencies.

### Network Connectivity & Smart Reconnection
- **Validated Network Monitoring (`NetworkMonitor`):** Monitors `ConnectivityManager` with `NET_CAPABILITY_VALIDATED` and an `800ms` offline debounce so brief router blips do not flicker the UI.
- **Non-Blocking TV HUD Pill:** Displays a subtle, non-focusable status pill (`Offline • Waiting for connection…` → `Back online • Reconnecting…`) inside the 5% TV overscan safe zone without interrupting D-pad focus.
- **Context-Aware Recovery:** Automatically reloads pages that failed due to network errors once validated internet returns, while active or fullscreen `<video>` streams receive an `online` event and `.play()` nudge so playback resumes without exiting fullscreen.

### Continue Watching & TV Home Polish
- **Compact `16:9` Continue Watching Shelf:** Positioned directly above **Streaming OTT Sites** while preserving the full-height cinematic Hero banner, featuring cleaned video titles and persisted `320×180` `RGB_565` thumbnails (`filesDir/cw_thumbs/`).
- **5% TV Overscan Safe Zone:** Aligned Home screen padding to `48dp` horizontal and `27dp` vertical so edge pills and cards remain visible on TVs with hardware overscan enabled.

### Playback & Toolbar Refinements
- **Unified Document-Start Media Engine (`SecurityPolicy`):** Consolidated the hardware AV1 codec guard, single hardware decoder slot cleanup, embedded HTML5 fullscreen auto-resume, and Continue Watching playback tracker into a single idempotent document-start script across main frames and video `<iframe>`s.
- **Fullscreen Virtual Pointer & Direct Play/Pause:** Enabled the Virtual Pointer above fullscreen video with `3s` idle auto-hide, alongside direct `DPAD_CENTER` (`OK`) Play/Pause toggling when the cursor is hidden.
- **Dynamic Stop/Reload Toggle:** Wired `isPageLoading` so `navToolbar` switches cleanly between **Stop** during page loads and **Reload** once loading completes, paired with `5s` idle auto-hide and circular D-pad `PopupWindow` dropdowns.

### Codebase Consolidation & Architecture Docs
- **Deduplicated Helpers & Leaner Resources:** Centralized host normalization (`UrlHandler`), sampled `RGB_565` thumbnail decoding (`ContinueWatchingThumbCache`), and dropdown row construction (`MainActivity`), while pruning unused methods, 8 orphaned XML drawables, and 10 unused color tokens.
- **Reference Documentation Suite:** Added `AGENTS.md` and `/docs` (`PRD`, `FDD`, `TDD`, `DATA_SCHEMA`, `PERF_BENCHMARKS`, `RELEASE_RUNBOOK`, and `ADRs`).

---

## [0.2.3] - 2026-12-05

### Added & Enhanced
- **Universal TV Compatibility**: Lowered `minSdk` to **25** (Android 7.1+ / Fire OS 6+) with explicit `android.hardware.wifi` (`required="false"`) for Ethernet-only TV boxes, alongside Google TV, Android TV, Fire TV, and AOSP boxes.
- **In-App GitHub Releases Updater**: Added `GitHubUpdateChecker` (throttled 12-hour background check against GitHub Releases) with a D-pad-focusable **Update Available** pill on the Home screen, release notes dialog, and `FileProvider`-backed APK download & install.
- **Persistent Release Signing & CI/CD**: Added `signingConfigs.release` in `app/build.gradle.kts` and `.github/workflows/release.yml` to build, verify (`apksigner`), and publish signed `veyra-tv-v*-release.apk` and `veyra-tv-latest.apk` assets automatically on `v*` tags.

### Changed & Fixed
- **R8 Minification & Resource Shrinking (~1.8 MB APK)**: Enabled `isMinifyEnabled = true` and `isShrinkResources = true` for `release` builds, with `VeyraJsBridge` and `@JavascriptInterface` keep rules in `proguard-rules.pro`.
- **WebView Vendor Resilience**: Guarded `WebView(context)` creation, `setWebContentsDebuggingEnabled`, and `CookieManager.getInstance()` against missing or mid-update System WebView providers.

---

## [0.2.2] - 2026-12-05

### Added & Enhanced
- **Unified Android TV Back/Escape & Profile Guard**: Single `KEYCODE_BACK` on YouTube Home or profile screens exits directly to StreamSurf Home via `VeyraBridge.exitToBrowserHome()`, while `Escape` is dispatched only inside active watch, search, channel, playlist, settings, or modal dialog views.
- **YouTube Startup Profile Auto-Bypass & History Scrubbing**: Automatically selects the primary profile tile on startup (`#/who-is-watching` / `ytlr-who-is-watching`) unless the user explicitly chooses "Switch account", intercepts Back-triggered `#/who-is-watching` redirects, and scrubs profile entries via `history.replaceState`.
- **Hardware Media & HDMI-CEC Remote Keys**: Mapped `KEYCODE_MEDIA_PLAY_PAUSE`, `NEXT`, `PREVIOUS`, `REWIND`, and `FAST_FORWARD` to YouTube Leanback player controls (`k`, `Shift+N`, `Shift+P`, `j`, `l`).
- **JioHotstar JSON Intervention Pruner & Auto-Fullscreen**: Added Brave/uBlock-style `fetch` and `XMLHttpRequest` JSON pruning for `hotstar.com` / `jiohotstar.com` to strip `intervention_data` / `interventionData`, plus automatic fullscreen entry on playback start (`playing`) with a 4-second manual-exit cooldown.
- **History, Tabs & Hero Thumbnails**: Added dedicated History (`HistoryItem`) and Tabs (`TabSession`) views along with `HeroThumbnailCache` capture for the Continue Watching hero card.
- **Native Video Poster & Overlay Cleanup**: Overrode `WebChromeClient.getDefaultVideoPoster()` with a `1x1` transparent bitmap and hid Chromium's shadow-DOM play/loader overlay on OTT players.

### Changed
- **WebView Performance & Media CDN Fast-Path**: Enabled `WebView.RENDERER_PRIORITY_IMPORTANT`, added O(1) `shouldInterceptRequest()` fast-paths for `googlevideo.com`, `ytimg.com`, `ggpht.com`, `/_next/static/`, and `/assets-x/`, tuned Shaka Player fast-start goals (`rebufferingGoal: 1.0`, `bufferingGoal: 8`, `defaultBandwidthEstimate: 850000`), and flushed cookies on `onPageFinished()`.
- **Desktop User-Agent & Client Hints**: Updated `DESKTOP_USER_AGENT` and `navigator.userAgentData` to Linux `x86_64` `Chrome/158.0.0.0` to match the WebView Chromium major version.
- **Playback-Tied Screen Wake & Memory Relief**: Scoped `FLAG_KEEP_SCREEN_ON` to fullscreen playback (`onShowCustomView` / `onHideCustomView` / `onPause`), added `webView?.clearCache(false)` on `TRIM_MEMORY_RUNNING_LOW`, and wired `onCloseWindow()` to return to browser Home on YouTube's exit confirmation.
- **Codebase & Docs Cleanup**: Removed legacy NextDNS proxy/config/UI code (`NextDns*`), disabled verbose release ad-skip logging, and migrated primary distribution to GitLab.

### Fixed
- **Zero-Flicker YouTube Ad-to-Content Handoff**: Locked inline `opacity: 0 !important` on `<video>` across `av01` → `vp9` `MediaCodec`/`Surface` transitions until a fresh `playing`/`loadeddata`/`canplay` + `requestVideoFrameCallback` frame advance, and set `WebView.setBackgroundColor(Color.BLACK)`.
- **YouTube Pre-Roll Payload & `fetch(Request)` Interception**: Fixed `fetch(Request)` URL extraction and `ytInitialPlayerResponse` / `ytInitialData` hooks to strip `adPlacements`, `playerAds`, and `adSlots` before player initialization, with zero-idle-cost `#movie_player` `MutationObserver`.
- **Non-TV OAuth & `target="_blank"` Traps**: Blocked unnavigable `myaccount.google.com` / `support.google.com` / `policies.google.com` and `window.open()` traps in TV mode, restored `youtube.com/tv` + Leanback UA after OAuth redirects, and added `goBackSkippingAuth()`.
- **Hotstar SSAI 404 & Blocked Endpoint Delays**: Fixed 404 retry loops on `hesads.akamaized.net` manifests/segments and returned immediate `200 {}` JSON for blocked Hotstar/Conviva API endpoints.
- **Toolbar & Cursor Accessibility**: Kept `navToolbar` (URL bar, Home, Cursor/Pointer toggle) 1-click accessible via `KEYCODE_MENU` / `KEYCODE_BOOKMARK` or long-press `KEYCODE_BACK` without interfering with D-pad browsing.

---

## [0.2.1] - 2026-11-19

### Added
- **Graphite Iris UI Redesign**: Modernized TV interface with deep obsidian surfaces, crisp 10-foot typography, and authentic OTT brand icons in the shelf registry.
- **Precision Virtual Mouse Pointer**: Integrated remote-controlled virtual mouse pointer with sub-pixel interpolation, smooth acceleration curves, and hit-testing for desktop web pages.
- **TV Audio & Volume Controls**: Added remote-accessible audio mute/unmute and volume controls directly within the browser interface.

### Fixed
- **HTML5 Fullscreen Transitions**: Resolved video player fullscreen entry and exit lifecycle issues without reloading or interrupting media playback.
- **Content Blocker SSAI Immunity**: Added segment immunity for streaming media manifests and chunks (`.m3u8`, `.mpd`, `.ts`, `.m4s`, `.mp4`) to avoid false-positive ad-blocking stalls.

---

## [0.2.0] - 2026-10-22

### Added
- **Remote-First TV Navigation Overhaul**: Redesigned overlay address bar with quick D-pad jump, multi-app OTT routing, and high-visibility focus rings.
- **Low-RAM Architecture**: Enforced single-active WebView architecture (< 130 MB host PSS) with compliant dead-process cleanup and rate-limited crash recovery.
- **TV Overscan Margins**: Configured safe overscan padding across television aspect ratios and panel types.

---

## [0.1.0-alpha] - 2026-10-14

### Added
- **Initial Alpha Release**: Fast, private, remote-first web browser engineered from the ground up for Android TV and Google TV (API 26+).
- **StreamSurf Shield Ad-Blocker**: EasyList rule interception, cosmetic CSS element hiding, anti-popup/clickjack neutralization, and automated video ad skipping.
- **Private DNS (NextDNS & DoH)**: Native DNS-over-HTTPS engine with custom NextDNS configuration ID and instant presets (Cloudflare, AdGuard, Quad9).
- **Zero-Stall Streaming Engine**: Smart media manifest and segment immunity preventing false-positive ad-blocking stalls on HLS and DASH streams.
- **Quick TV Sign-In Launchpads**: Instant TV code sign-in launchpads for YouTube TV, Prime Video, Disney+ Begin, Hotstar QR, and Netflix TV.
- **Zero Telemetry**: Completely tracker-free, analytics-free local architecture with strict TLS enforcement.

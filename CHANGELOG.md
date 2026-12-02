# Changelog

All notable changes to **StreamSurf TV** will be documented in this file.

The format is based on [Keep a Changelog](https://keepachangelog.com/en/1.0.0/),
and this project adheres to [Semantic Versioning](https://semver.org/spec/v2.0.0.html).

---

## [0.2.3] - 2026-12-02

### Added
- **JioHotstar JSON Intervention Pruner**: Added Brave/uBlock-style `fetch` and `XMLHttpRequest` JSON pruning for `hotstar.com` / `jiohotstar.com` responses to strip `intervention_data` / `interventionData` before player initialization.
- **JioHotstar Auto-Fullscreen**: Automatically enters fullscreen on playback start (`playing`) with a `WeakSet` guard and 4-second manual-exit cooldown.
- **Native Video Poster & Overlay Cleanup**: Overrode `WebChromeClient.getDefaultVideoPoster()` with a 1x1 transparent bitmap and hid Chromium's shadow-DOM play/loader overlay on OTT players.

### Changed
- **Playback & Hydration Speed**: Enabled `WebView.RENDERER_PRIORITY_IMPORTANT`, added an O(1) `shouldInterceptRequest()` fast-path for `/_next/static/`, `/assets-x/`, and `.ytimg.com`, tuned Shaka Player fast-start goals, flushed cookies on `onPageFinished()`, and returned empty 200 `{}` JSON for blocked Hotstar/Conviva endpoints.
- **Desktop User-Agent & Client Hints**: Updated `DESKTOP_USER_AGENT` and `navigator.userAgentData` to Linux x86_64 Chrome 158 to match the WebView Chromium version.
- **Ad-Blocking & Cleanup**: Removed legacy NextDNS proxy/config code and disabled verbose ad-skip logging in release builds.

---

## [0.2.2] - 2026-11-30

### Fixed
- **YouTube TV Pre-Roll Payloads**: Stripped pre-roll ad arrays (`adPlacements`, `playerAds`, `adSlots`) inside intercepted `window.fetch` and XHR responses.
- **Leanback `fetch(Request)` Handling**: Fixed modern YouTube Leanback `fetch` wrapper to extract URLs from `Request` objects (`arguments[0].url`), ensuring player configs are properly intercepted.
- **Early `ytInitialPlayerResponse` Hook**: Hooked `Object.defineProperty(window, 'ytInitialPlayerResponse', ...)` at `document-start` to sanitize inline player responses before player initialization.
- **Zero-Flicker Codec Switch**: Preserved video poster and spinner overlays (`.ytp-cued-thumbnail-overlay`, `.ytp-spinner`) during hardware `MediaCodec` initialization, eliminating black-screen stalls.
- **Hotstar Shaka Player 404 Retry Loop**: Fixed 404 retry backoff loop on SSAI media manifests and segments (`hesads.akamaized.net`), cutting ad-break transition time down to ~3s.
- **TV Remote Navigation**: Restored toolbar D-pad UP reveal and automatic auto-hide on D-pad DOWN in TV OTT apps (YouTube and Hotstar).
- **YouTube Account Focus Trap**: Fixed remote focus trap on YouTube sign-in and account switcher dialogs.

### Changed
- **Release Distribution**: Migrated primary Git remote and release distribution to [GitLab](https://gitlab.com/saikumargudelly/streamsurf_tv).
- **Documentation & Badges**: Updated all README badges, clone URLs, and release download links to GitLab permalinks.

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

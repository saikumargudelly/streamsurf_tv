# StreamSurf TV

**A lightweight, zero-GMS Android TV, Google TV, and Fire OS web browser engineered for 1–2 GB RAM devices.**

[![Android CI](https://github.com/saikumargudelly/streamsurf_tv/actions/workflows/ci.yml/badge.svg)](https://github.com/saikumargudelly/streamsurf_tv/actions/workflows/ci.yml)
[![CodeQL](https://github.com/saikumargudelly/streamsurf_tv/actions/workflows/github-code-scanning/codeql/badge.svg)](https://github.com/saikumargudelly/streamsurf_tv/security/code-scanning)
[![Latest Release](https://img.shields.io/github/v/release/saikumargudelly/streamsurf_tv)](https://github.com/saikumargudelly/streamsurf_tv/releases)
[![Kotlin](https://img.shields.io/badge/Kotlin-1.9%2B-7F52FF?logo=kotlin&logoColor=white)](https://kotlinlang.org)
[![Min SDK](https://img.shields.io/badge/Min%20SDK-25%20(Android%207.1%2B)-3DDC84?logo=android&logoColor=white)](https://github.com/saikumargudelly/streamsurf_tv)
[![Zero GMS](https://img.shields.io/badge/Google%20Play%20Services-None-00C853)](docs/adr/001-zero-gms-and-r8-full-mode.md)
[![APK Size](https://img.shields.io/badge/R8%20Release%20APK-1.97%20MB%20(1.88%20MiB)-1E88E5)](https://github.com/saikumargudelly/streamsurf_tv/releases/tag/v1.0.1)
[![License](https://img.shields.io/badge/License-Apache%202.0-green.svg)](LICENSE)

<p align="center">
  <a href="https://streamsurftv.io/"><strong>streamsurftv.io</strong></a> •
  <a href="https://github.com/saikumargudelly/streamsurf_tv/releases/download/v1.0.1/veyra-tv-v1.0.1-release.apk"><strong>Download Latest APK (v1.0.1)</strong></a> •
  <a href="CHANGELOG.md"><strong>Changelog</strong></a>
</p>

<p align="center">
  <img src="docs/assets/streamsurf-tv-v1-demo.gif" width="100%" alt="StreamSurf TV v1.0.0 Demo" />
</p>

---

## Why StreamSurf TV?

Budget Android TVs, Google TV dongles, and Fire TV sticks (1–2 GB RAM) punish bloated browsers. Multi-tab mobile browsers spawn competing Chromium renderers until the OS kills the stream mid-playback, desktop streaming sites flood the screen with pop-ups and overlays, and desktop SPAs break D-pad focus navigation.

**StreamSurf TV** (`dev.veyra.tv.browser`) solves this with strict hardware-first engineering:

- **Zero Google Play Services (GMS):** No Firebase, Crashlytics, or Play Core dependencies—runs cleanly on Fire OS 6+ and AOSP TV boxes.
- **1.84 MiB / 1.92 MB R8 APK:** Pure Kotlin and native Android Views (`1,924,353` bytes; zero GMS/Firebase dependencies).
- **75.0 MiB Cold-Start Host Total PSS:** Uses a single active browser engine (`0` Home WebViews, `sandboxed_process0` absent on cold start, `14.2 MiB` Graphics) and reclaims `68.0 MB` (`-24.3%`) after 80 s idle on Home.
- **870 ms Cold Start (3-Run Median):** `speed-profile` + binary `RuleIndex` snapshot (`rule_index.bin`) with `907 ms` WaitTime and `0` Missed Vsync / `0` Slow UI thread on 15 Home D-pad scroll events (`30 ms` `p50`).

---

## What's Inside

### Cinema-Grade 10-Foot UI (Graphite Iris)
- **Hero & Continue Watching Shelf:** A `288dp` last-watched Hero card sits alongside a `16:9` Continue Watching shelf backed by lightweight persisted thumbnails (`320×180`).
- **Strict 5% Overscan Safe-Zone:** `48dp` horizontal and `27dp` vertical margins keep all focusable UI clear of TV bezel clipping.
- **Unified Right-Side TV Drawer:** Replaces legacy modal dialogs with a focus-trapped side-drawer featuring inline `DPAD_LEFT`/`DPAD_RIGHT` Zoom & Volume steppers, in-drawer destructive confirmations, and a blocking SSL warning sheet.
- **Top-Anchored Search & URL Modal:** `680dp` card pinned to the `27dp` top safe-zone with one-click TLD/quick chips (`.com`, `.tv`, `.in`, `youtube.com`), recent sites, and voice search when supported by your TV.
- **Unified HUD Pill & Lazy Sub-Screens:** Non-blocking status pills for playback, zoom, and cache actions, plus fast, on-demand History and Tabs screens.

### Smart Hybrid Navigation
- **Context-Aware Virtual Pointer:** Automatically enables the D-pad-driven virtual cursor on desktop web pages (with progressive `5.5dp–50dp` acceleration, `±7°` tilt, 5s inactivity / 3s fullscreen auto-vanish, and per-host manual override).
- **Native D-Pad First:** Automatically yields to native D-pad navigation on Home and 10-foot TV apps (such as `youtube.com/tv`) while keeping native HTML5 fullscreen player controls accessible.

### Streaming Stability & Privacy
- **Shield v5 & YouTube TV Ad-Free Stability:** VAST/VMAP XML surrogates, shared HLS `.m3u8` + MPEG-DASH `.mpd` SSAI stripping, `SHIELD_DOCUMENT_START_SCRIPT` at `4,069` UTF-8 bytes (zero `MutationObserver`), YouTube `/player` + `/next` + `/ad_break` survey/ad pruning + `200 OK` `/sodar/`/`/pagead/` neutralization (zero 10 s `videoplayfailed402` stalls), and binary `RuleIndex` snapshot.
- **Native TV Error Recovery:** Native TV error overlay with 2-step backoff auto-retry, origin-URL Retry, and Shield escape hatch.
- **Hardware-Aware Playback Guard:** Automatically steers older TV SoCs away from unsupported AV1 streams to hardware VP9/H.264, enforces single hardware decoder cleanup, auto-resumes HTML5 fullscreen, and tracks Continue Watching progress.
- **Resilient Network Recovery:** Monitors validated internet connectivity with an `800ms` offline debounce to ignore brief Wi-Fi micro-drops, surfacing a non-blocking reconnection pill and automatically recovering streams when connectivity returns.

---

## How It Works

1. **Single-Engine Low-RAM Design:** Keeps one active browser engine instead of per-tab processes, dropping renderer priority on Home and tearing down idle sessions after 75–80 s (`75.0 MiB` cold-start Home Host PSS, reclaiming `68.0 MB` / `-24.3%` combined PSS vs. active YouTube TV).
2. **Hybrid D-Pad + Virtual Pointer Switching:** Uses native D-pad navigation on Home and 10-foot TV apps, and switches to a smooth virtual cursor on desktop sites—with per-host manual overrides remembered.
3. **Built-In Stream-Safe Ad Shield v5:** Blocks ad networks, VAST/VMAP XML, trackers, and SSAI ad segments across HLS `.m3u8` + MPEG-DASH `.mpd` while leaving media chunks untouched.
4. **Lazy-Loaded 10-Foot UI:** Defers inflation of drawers, modals, History, and Tabs until opened, keeping the R8-minified APK at **1.84 MiB / 1.92 MB** (`870 ms` cold-start median) with `0` Missed Vsync on Home D-pad scroll.

<details>
<summary>For Developers: Architecture &amp; Codebase Map</summary>

| Component | File | Responsibility |
|---|---|---|
| **App Host & D-Pad Router** | [`MainActivity.kt`](app/src/main/java/dev/veyra/tv/browser/ui/MainActivity.kt) | Single-activity 10-foot Home + Browser host, `dispatchKeyEvent` routing, Continue Watching shelf, HUD pills, and `ViewStub` coordination. |
| **Single-WebView Engine** | [`VeyraWebViewController.kt`](app/src/main/java/dev/veyra/tv/browser/engine/VeyraWebViewController.kt) | Owns the single `WebView`, dynamic `RENDERER_PRIORITY_IMPORTANT`/`WAIVED`, 75s idle teardown, crash recovery, and zoom/scroll. |
| **Virtual Mouse Cursor** | [`VirtualPointerController.kt`](app/src/main/java/dev/veyra/tv/browser/ui/VirtualPointerController.kt) | D-pad virtual cursor with acceleration curve, tip-anchored hit-testing, synthesized touch + DOM click, and auto-hide timers. |
| **TV Side-Drawer** | [`TvSideDrawerController.kt`](app/src/main/java/dev/veyra/tv/browser/ui/TvSideDrawerController.kt) | Lazy `ViewStub` right-side drawer with focus trapping, inline `DPAD_LEFT`/`RIGHT` steppers, confirmations, and SSL warning sheet. |
| **Search & URL Modal** | [`TvSearchModalController.kt`](app/src/main/java/dev/veyra/tv/browser/ui/TvSearchModalController.kt) | Lazy `ViewStub` top-anchored search/URL modal with TLD chips, recent sites, and `resolveActivity`-gated voice input. |
| **History & Tabs Lists** | [`TvHistoryAdapter.kt`](app/src/main/java/dev/veyra/tv/browser/ui/TvHistoryAdapter.kt) / [`TvTabsAdapter.kt`](app/src/main/java/dev/veyra/tv/browser/ui/TvTabsAdapter.kt) | Virtualized `ListAdapter`s (`DiffUtil`) for History rows and `260×176dp` Tab preview cards. |
| **Security & Media Policy** | [`SecurityPolicy.kt`](app/src/main/java/dev/veyra/tv/browser/security/SecurityPolicy.kt) | Hardened `WebSettings`, Service Worker blocking, AV1 hardware check, single-decoder guard, and document-start media scripts. |
| **Ad & Tracker Shield** | [`ContentBlocker.kt`](app/src/main/java/dev/veyra/tv/browser/filter/ContentBlocker.kt) / [`FilterListAdBlockingEngine.kt`](app/src/main/java/dev/veyra/tv/browser/filter/FilterListAdBlockingEngine.kt) | Hard-blocked ad domains, EasyList rule parsing, zero-GC empty responses, and streaming segment fast-path. |
| **Connectivity Guard** | [`NetworkMonitor.kt`](app/src/main/java/dev/veyra/tv/browser/navigation/NetworkMonitor.kt) | GMS-free `ConnectivityManager` monitor with `NET_CAPABILITY_VALIDATED` checks and `800ms` offline debounce. |

</details>

---

## How to Use & Build

### TV Remote Controls

| Remote Input | Action |
|---|---|
| **D-Pad (`UP` / `DOWN` / `LEFT` / `RIGHT`)** | Moves focus across Home shelves and TV apps, or glides the cursor in Pointer Mode (`DPAD_UP` in browser reveals the top nav bar). |
| **OK / Center (`DPAD_CENTER` / `ENTER`)** | Opens focused tile/link, clicks under the virtual cursor, or interacts with page controls. |
| **Hold OK (~600ms) or Pointer Key** | Toggles **Virtual Pointer Mode** ON/OFF in the browser (`GUIDE`, `INFO`, `CAPTIONS`, or Color keys also toggle). |
| **Hold OK or `MENU` (on Card)** | Opens options drawer to remove a **Continue Watching** item or manage/close a **Tab** card. |
| **Back (`BACK` / `ESCAPE` / `BUTTON_B`)** | Closes drawer/modal, exits HTML5 fullscreen, steps back in history (skipping auth traps), or returns to Home. |
| **Menu / Bookmark (`MENU` / `BOOKMARK`)** | Toggles the browser top navigation bar (also triggered by **Long-Press Back** inside 10-foot TV apps). |
| **Media Keys (`PLAY_PAUSE`, `NEXT`, `PREV`, `FF`, `RW`)** | Controls playback in 10-foot TV apps; `FF` / `RW` step page zoom outside fullscreen TV apps. |
| **Channel / Page (`CHANNEL_UP`/`DOWN`, `PAGE_UP`/`DOWN`)** | Scrolls web pages and Home shelves vertically. |
| **Fullscreen (`WINDOW` / `MEDIA_TOP_MENU`)** | Toggles browser fullscreen mode. |
| **Zoom (`+` / `-` / Drawer `LEFT` & `RIGHT`)** | Adjusts page zoom or volume directly inside the TV Side-Drawer steppers. |

### Install via ADB

```bash
# Connect to your Android TV / Google TV / Fire TV over Wi-Fi or Ethernet
adb connect <TV-IP-ADDRESS>:5555

# Install the v1.0.1 release APK
adb install -r veyra-tv-v1.0.1-release.apk

# Launch StreamSurf TV
adb shell am start -W -n dev.veyra.tv.browser/.ui.MainActivity
```

*(You can also download `https://github.com/saikumargudelly/streamsurf_tv/releases/download/v1.0.1/veyra-tv-v1.0.1-release.apk` directly on your TV using an app like Downloader by AFTVnews.)*

### Build from Source

Requires JDK 17 and Android SDK (`compileSdk = 35`, `minSdk = 25`, `targetSdk = 35`).

```bash
git clone https://github.com/saikumargudelly/streamsurf_tv.git
cd streamsurf_tv

# Run unit tests & build debug APK
./gradlew assembleDebug test

# Build R8 Full Mode release APK (outputs to app/build/outputs/apk/release/app-release.apk & dist/)
./gradlew assembleRelease
```

*(If `keystore.properties` or `KEYSTORE_PATH` / `KEYSTORE_PASSWORD` / `KEY_ALIAS` / `KEY_PASSWORD` are not configured locally, Gradle automatically falls back to debug signing for local builds.)*

---

## License

Released under the [Apache License 2.0](LICENSE).

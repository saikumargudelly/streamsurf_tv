# StreamSurf TV

**A fast, lightweight, remote-first web browser built specifically for television screens.**

[![Platform](https://img.shields.io/badge/Platform-Android%20TV%20%7C%20Google%20TV%20%7C%20Fire%20OS-blue?logo=android)](https://github.com/saikumargudelly/streamsurf_tv)
[![Latest Release](https://img.shields.io/badge/Release-v0.2.4-success)](https://github.com/saikumargudelly/streamsurf_tv/releases/latest)
[![Android](https://img.shields.io/badge/Android-7.1%2B%20%28API%2025%2B%29-3DDC84?logo=android)](https://github.com/saikumargudelly/streamsurf_tv)
[![License](https://img.shields.io/badge/License-Apache%202.0-green.svg)](LICENSE)

<p align="center">
  <a href="https://github.com/saikumargudelly/streamsurf_tv/releases/latest/download/veyra-tv-latest.apk">
    <img src="https://img.shields.io/badge/⬇️%20Download-Latest%20Release%20APK-2ea44f?style=for-the-badge&logo=android&logoColor=white" alt="Download Latest APK" height="40">
  </a>
  <br>
  <sub>Universal signed APK (~1.8 MB) • Works on Google TV, Android TV, Fire TV (Fire OS 6+), & AOSP boxes</sub>
</p>

---

## Why StreamSurf TV?

Most mobile browsers feel awkward on a TV—tiny touch targets, surprise pop-ups, and endless D-pad clicking just to hit play. **StreamSurf TV** is designed from scratch for a 10-foot living room screen and a standard TV remote.

It keeps a single active WebView to stay light on low-RAM streaming sticks, strips out intrusive ads and playback interruptions before they reach the player, and stays completely free of Google Play Services, Firebase, and background telemetry.

<p align="center">
  <img src="docs/assets/demo_tv_navigation.gif" width="49%" alt="10-Foot Remote Navigation" />
  <img src="docs/assets/demo_video_streaming.gif" width="49%" alt="Zero-Stall Streaming Playback" />
</p>

---

## What It Does

- **Built-in Ad & Intervention Shield**  
  Blocks ad networks, pop-ups, and `target="_blank"` / `window.open()` traps at the network and DOM level. On YouTube TV and JioHotstar, it prunes pre-roll and intervention JSON payloads before player initialization while keeping HLS/DASH media segments untouched so streams don't stall.
- **Smoother YouTube TV Experience**  
  Automatically skips past the startup profile picker (unless you explicitly choose *Switch account*), keeps `<video>` transitions clean across codec switches, and lets a single **Back** press on YouTube Home return straight to StreamSurf Home.
- **OTT Shelf, Continue Watching, Tabs & History**  
  Quick-launch tiles for YouTube TV, Prime Video, Hotstar / JioHotstar, Netflix, Sony LIV, ZEE5, JioCinema, and Apple TV, paired with a *Continue Watching* hero card (with live thumbnail capture), Bookmarks, History, and Tab switching.
- **Remote & Virtual Mouse Pointer**  
  Navigate natively with your D-pad on 10-foot TV apps, or toggle **Pointer Mode** anytime to move a smooth virtual cursor across desktop websites. Hardware media and HDMI-CEC keys (Play/Pause, Next, Previous, Rewind, Fast Forward) map directly to player controls.
- **Universal TV Compatibility**  
  Ships as a single ~1.8 MB R8-minified APK with zero Google Play Services dependencies—installing cleanly on Google TV, Android TV, Amazon Fire TV (Fire OS 6+ / API 25+), and Ethernet-only AOSP boxes.
- **In-App GitHub Updater**  
  Checks GitHub Releases quietly in the background (at most once every 12 hours). When a new version drops, an **Update Available** pill appears on the Home screen so you can read the release notes and install the update right from your TV.
- **ART Baseline Profile (`speed-profile`) & R8 Full Mode**  
  Bundles an ahead-of-time ART profile and full R8 minification in a ~1.8 MB universal APK for faster cold starts and smoother 60fps D-pad scrolling.
- **Idle Memory Reclamation & Dynamic Renderer Priority**  
  Immediately lowers background WebView renderer priority (`RENDERER_PRIORITY_WAIVED`) on Home and unloads idle WebView instances after 75 seconds (cutting host RAM by ~35% and GL graphics memory by ~73%) while preserving logins.
- **Zero-Allocation Ad Shield & Service Worker Filtering**  
  Uses zero-copy domain suffix matching, shared static empty blocked payloads (eliminating ad-SDK retry churn), and Service Worker interception.
- **Hardware-Aware AV1 Guard & Single Decoder Slot**  
  Detects hardware AV1 support via `MediaCodecList` to steer older TV SoCs to hardware VP9/H.264, clamps streams to 1080p on low-RAM TVs, fast-paths HLS/DASH chunks (`.m4s`, `.ts`, `.mpd`, `.m3u8`), and manages exclusive hardware decoder access with fullscreen wake lock and audio focus.
- **Async Preferences & Two-Tier Cache Cleaner**  
  Moves history/tab JSON serialization off the main thread and adds a Home-screen Cache cleaner (Clear Cache keeping logins, Reset All Site Data, and 200 MB automatic background pruning).

---

## Remote Control Guide

| Remote Button | What It Does |
|---|---|
| **D-Pad (Up / Down / Left / Right)** | Moves focus across tiles, shelves, and page links—or glides the cursor in Pointer Mode |
| **OK / Center** | Selects the focused item, toggles fullscreen, or clicks under the virtual cursor |
| **Back** | Closes dialogs, exits fullscreen, steps back in page history, or returns to StreamSurf Home |
| **Menu / Bookmark / Long-Press Back** | Brings up the top navigation bar (URL bar, Home, Bookmarks, Pointer toggle) |
| **Media Keys (Play/Pause, Next, Prev, RW, FF)** | Controls video playback directly via HDMI-CEC or media remotes |

---

## Installing on Your TV

### Option 1: Direct Download on TV
Open any downloader app (such as *Downloader by AFTVnews*) on your TV and enter:

```text
https://github.com/saikumargudelly/streamsurf_tv/releases/latest/download/veyra-tv-latest.apk
```

### Option 2: Sideload via ADB
```bash
adb connect <TV-IP-ADDRESS>:5555
adb install -r veyra-tv-latest.apk
adb shell am start -n dev.veyra.tv.browser/.ui.MainActivity
```

---

## Building from Source

```bash
git clone https://github.com/saikumargudelly/streamsurf_tv.git
cd streamsurf_tv

./gradlew assembleRelease
```

The compiled universal APK is written to `app/build/outputs/apk/release/app-release.apk` and copied to `dist/`.  
*(If `keystore.properties` or `KEYSTORE_PATH` / `KEYSTORE_PASSWORD` / `KEY_ALIAS` / `KEY_PASSWORD` aren't set locally, Gradle automatically falls back to debug signing for local builds.)*

---

## Changelog & Contributing

- See [CHANGELOG.md](CHANGELOG.md) for the full version history.
- Bug reports and pull requests are always welcome—check [CONTRIBUTING.md](CONTRIBUTING.md) for setup and TV testing notes.

---

## License

Released under the [Apache License 2.0](LICENSE).

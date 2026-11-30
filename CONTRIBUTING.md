# Contributing to StreamSurf TV

Thank you for your interest in contributing to **StreamSurf TV**! StreamSurf TV is a lightweight, privacy-focused, remote-first web browser engineered specifically for Android TV and Google TV devices.

We welcome contributions of all kinds: bug reports, performance enhancements, feature requests, documentation improvements, and merge requests.

---

## Core Architecture & Design Philosophy

When contributing code, please keep our fundamental technical tenets in mind:

1. **Remote-First 10-Foot UX**: Every screen, menu, dialog, and action must be navigable using a standard 5-way D-Pad remote control (Up, Down, Left, Right, OK/Center, Back). All interactive elements must maintain clear, visible TV focus indicators.
2. **Single-WebView Low-RAM Footprint**: Most Android TV devices run on resource-constrained hardware (1.5 GB – 2 GB shared RAM). The browser operates with a single active WebView (< 130 MB host PSS). Avoid holding static references to Activities, Views, or large Bitmaps.
3. **Smart Video Streaming Immunity**: Ad-blocking and content filtering must never stall media streams. Never block `.m3u8`, `.mpd`, `.ts`, or `.m4s` media chunks without ensuring graceful fallback or direct manifest immunity.
4. **Zero Telemetry & Absolute Privacy**: We do not include third-party tracking SDKs, telemetry libraries, or cloud analytics. All user preferences and browsing sessions persist locally.

---

## Local Development Setup

### Prerequisites
- **Java Development Kit (JDK)**: OpenJDK 17 or later
- **Android SDK**: API Level 34 (compileSdk / targetSdk), minimum supported API Level 26 (Android 8.0 Oreo)
- **Android TV / Emulator**: A physical Android TV / Google TV box connected over ADB, or an Android TV emulator image

### Clone the Repository
```bash
git clone https://gitlab.com/saikumargudelly/streamsurf_tv.git
cd streamsurf_tv
```

### Running Tests
Execute the unit test suite across storage, filtering, and security engines:
```bash
./gradlew test
```

### Building the Application
Build debug or signed production APKs using Gradle:
```bash
# Debug build
./gradlew assembleDebug

# Production release build (outputs to dist/streamsurf-tv-release.apk)
./gradlew assembleRelease copyReleaseApkToDist
```

### Sideloading onto Android TV
Connect your TV via ADB and deploy the APK:
```bash
# Connect to Android TV via IP
adb connect <TV-IP-ADDRESS>:5555

# Install APK
adb install -r dist/streamsurf-tv-release.apk

# Launch MainActivity
adb shell am start -n dev.veyra.tv.browser/dev.veyra.tv.browser.ui.MainActivity
```

---

## Coding Standards & Style

- **Language**: Kotlin 1.9+, following standard [Android Kotlin style guidelines](https://developer.android.com/kotlin/style-guide).
- **Coroutines**: Use structured concurrency (`lifecycleScope` / `viewModelScope`) and ensure background I/O operations run on `Dispatchers.IO`.
- **UI Components**: Ensure TV overscan padding is respected on all screen boundaries (minimum 24dp–32dp margins).
- **Commit Messages**: Write concise, conventional commit titles (e.g., `fix(playback): ...`, `feat(ui): ...`, `docs: ...`).

---

## Submitting a Merge Request

1. Fork or branch from `main`:
   ```bash
   git checkout -b fix/your-descriptive-branch-name
   ```
2. Commit your changes with clear, descriptive commit messages.
3. Verify that `./gradlew test` passes cleanly.
4. Push your branch to GitLab and submit a Merge Request at:
   [https://gitlab.com/saikumargudelly/streamsurf_tv/-/merge_requests](https://gitlab.com/saikumargudelly/streamsurf_tv/-/merge_requests)
5. Provide a summary of what changed and, if possible, steps to test on a TV device or emulator.

# Performance & Memory Benchmarks — StreamSurf TV (`v0.2.5`)

This document captures the profiling commands and verified hardware baselines for **StreamSurf TV** (`dev.veyra.tv.browser`).

---

## 1. Profiling & Compilation Commands (`adb`)

### ART Baseline Profile Compilation (`speed-profile`)
`app/src/main/baseline-prof.txt` and `androidx.profileinstaller:profileinstaller:1.4.1` ship an ahead-of-time ART profile. To force-compile on a connected TV or emulator before benchmarking:

```bash
adb shell cmd package compile -m speed-profile -f dev.veyra.tv.browser
```

### Memory Footprint (`dumpsys meminfo`)
Inspect Host App Total PSS, Native/Dalvik Heap, and Graphics (GL + EGL) memory:

```bash
# Host process memory summary
adb shell dumpsys meminfo dev.veyra.tv.browser

# Sandboxed WebView renderer process PSS
adb shell dumpsys meminfo $(adb shell ps -ef | grep "webview:sandboxed_process" | awk '{print $2}' | head -n1)
```

### Frame Pacing & Jank (`dumpsys gfxinfo`)
Reset frame stats, perform D-pad shelf navigation, then inspect janky frame percentage and 90th/95th/99th percentile frame times:

```bash
adb shell dumpsys gfxinfo dev.veyra.tv.browser reset
# (Navigate Home shelves & cards with D-pad)
adb shell dumpsys gfxinfo dev.veyra.tv.browser
```

### Automated Multi-Workload Benchmark Script
Run the repository's repeatable benchmark script ([measure_performance.sh](file:///Users/saikumargudelly/Projects/veyra%20TV/scripts/measure_performance.sh)) for APK size, 3-run cold start mean (`am start -W`), and PSS across Home Idle, Wikipedia Mobile, and Wikipedia Desktop:

```bash
./scripts/measure_performance.sh
```

---

## 2. Verified `v0.2.4` / `v0.2.5` Hardware Baseline

*(Measured on target TV hardware / profile-guided release build; idle WebView teardown verified after 75s on Home.)*

| Metric | Verified Baseline | Notes |
|---|---|---|
| **Universal Release APK Size** | **~1.8 MB** | `isMinifyEnabled = true`, `isShrinkResources = true`, R8 Full Mode (`android.enableR8.fullMode=true`). |
| **Host App Total PSS (Idle Home)** | **94.8 MB** | ~35% reduction after 75s `parkIdleWebView()` destroys the background WebView. |
| **Graphics / GL + EGL Memory** | **15.6 MB** | ~73% reduction after WebView park; `RGB_565` `320x180` Continue Watching thumbs; no per-card `.withLayer()`. |
| **UI Frame Pacing (Jank %)** | **7.69%** | RenderThread-only `scaleX`/`scaleY`/`translationZ` transforms (`120ms`, `DecelerateInterpolator(1.6f)`). |

---

## 3. Baseline Profile Note (`app/src/main/baseline-prof.txt`)
`app/src/main/baseline-prof.txt` includes ART profile rules for `Ldev/veyra/tv/browser/VeyraApplication;`, `ui/**`, `engine/**`, `filter/**`, `storage/**`, `security/**`, `update/**`, and `Landroidx/webkit/**`.

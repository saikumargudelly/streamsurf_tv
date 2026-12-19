# Performance & Memory Benchmarks — StreamSurf TV (`v0.3.2`)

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

## 2. Verified `v0.3.2` R4G TV Benchmarks

*(Measured on R4G Android TV hardware with `speed-profile` ART compilation and binary `rule_index.bin` snapshot.)*

| Metric | Verified `v0.3.2` Result | Notes |
|---|---|---|
| **Signed R8 Universal APK** | **1.84 MiB / 1.92 MB** | `1,924,353` bytes, R8 Full Mode (`isMinifyEnabled = true`, `isShrinkResources = true`), zero GMS/Firebase dependencies. |
| **Cold Start (3-Run Median)** | **870 ms Total** | `907 ms` WaitTime (`speed-profile` + `rule_index.bin`). |
| **Cold-Start Home Memory** | **75.0 MiB Host PSS** | `76,801 KB` Host `TOTAL PSS`, `14.2 MiB` Graphics, `Home WebViews: 0`, `sandboxed_process0` absent. |
| **80 s Idle WebView Park** | **−68.0 MB (−24.3%)** | Drops `WebViews` to `0` and reclaims `68.0 MB` combined PSS vs. active YouTube TV (`-14.9%` Host PSS, `-28.9%` Graphics, `-39.6%` Renderer; Android System WebView keeps a warm singleton renderer after first launch). |
| **Home D-Pad Scroll (15 events)** | **0 Missed Vsync / 30 ms `p50`** | `0` Slow UI thread, `0` Slow bitmap uploads, `30 ms` `p50` (`-37.5%`). |
| **Shield v5 & YouTube TV** | **Zero 10 s `videoplayfailed402` stalls** | VAST/VMAP XML surrogates, shared HLS `.m3u8` + MPEG-DASH `.mpd` SSAI stripping, `SHIELD_DOCUMENT_START_SCRIPT` at `4,069` UTF-8 bytes (zero `MutationObserver`), YouTube `/player` + `/next` + `/ad_break` survey/ad pruning, `200 OK` `/sodar/`/`/pagead/` neutralization, native TV error overlay (2-step backoff auto-retry + origin-URL Retry + Shield escape hatch), and binary `RuleIndex` snapshot. |

---

## 3. Baseline Profile Note (`app/src/main/baseline-prof.txt`)
`app/src/main/baseline-prof.txt` includes ART profile rules for `Ldev/veyra/tv/browser/VeyraApplication;`, `ui/**`, `engine/**`, `filter/**`, `storage/**`, `security/**`, `update/**`, and `Landroidx/webkit/**`.

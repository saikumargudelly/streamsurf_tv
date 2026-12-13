# ADR-001: Zero Google Play Services & R8 Full Mode

**Status:** Accepted  
**Context:** StreamSurf TV targets 1 GB–2 GB RAM Android TV, Google TV, Amazon Fire TV (Fire OS 6+ / API 25+), and AOSP boxes. Fire OS and AOSP boxes lack Google Play Services (GMS), and streaming sticks have tight storage and RAM budgets.

## Decision
1. **Zero GMS / Firebase Dependencies:** Restrict `app/build.gradle.kts` dependencies strictly to AndroidX (`core-ktx`, `appcompat`, `webkit`, `profileinstaller`) and Material (`material`). Implement updates (`GitHubUpdateChecker`), crash logging (`VeyraApplication`), and ad blocking (`FilterListAdBlockingEngine`) in pure Kotlin.
2. **R8 Full Mode + Resource Shrinking:** Enable `android.enableR8.fullMode=true`, `isMinifyEnabled = true`, and `isShrinkResources = true` on `release` builds, paired with explicit `@Keep` annotations and `app/proguard-rules.pro` rules for `VeyraJsBridge`, `ContinueWatchingBridge`, `WebViewClient`/`WebChromeClient` callbacks, and `ProfileInstallReceiver`.

## Consequences
- **Positive:** Universal ~1.8 MB signed APK runs identically on Google TV, Fire TV, and GMS-free AOSP boxes with zero background telemetry services.
- **Negative:** Every new `@JavascriptInterface` or reflection target must be explicitly guarded with `@Keep` / `proguard-rules.pro` to prevent R8 Full Mode stripping.

# Performance & Memory

TV hardware—especially 1–2 GB RAM streaming sticks—punishes heavy browser architectures. StreamSurf TV is tuned to stay responsive without triggering low-memory kills.

## Key Choices

- **Single Active WebView**: Only one `WebView` is allocated. Switching tabs or returning to Home pauses or navigates the active instance rather than keeping hidden WebViews in memory.
- **Media CDN Fast-Path**: `VeyraWebViewClient.shouldInterceptRequest()` short-circuits known media and static asset hosts (`googlevideo.com`, `ytimg.com`, `ggpht.com`, `/_next/static/`, `/assets-x/`) before running filter rules.
- **Renderer Priority & Memory Trim**: Sets `WebView.RENDERER_PRIORITY_IMPORTANT` on API 26+, disables offscreen pre-rasterization (`setOffscreenPreRaster(false)`), and calls `webView?.clearCache(false)` on `TRIM_MEMORY_RUNNING_LOW` / `TRIM_MEMORY_RUNNING_CRITICAL`.
- **Playback-Scoped Wake Lock**: `FLAG_KEEP_SCREEN_ON` is only active during fullscreen video playback and cleared on exit or `onPause()`.
- **Compact R8 Release APK**: `isMinifyEnabled = true` and `isShrinkResources = true` keep the universal APK around **1.8 MB**.

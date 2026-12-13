# ADR-002: Dynamic Renderer Priority & 75-Second Idle WebView Teardown

**Status:** Accepted  
**Context:** Keeping a Chromium `WebView` sandboxed renderer process alive in the background consumes ~160+ MB of PartitionAlloc heap and significant GL/EGL memory, triggering Android `lowmemorykiller` on 1 GB–2 GB RAM TV sticks when the user idles on the Home screen.

## Decision
1. **Single Active WebView:** `VeyraWebViewController` allocates at most one `WebView` (`R.id.activeWebView`); tabs are stored as lightweight `TabSession` JSON metadata.
2. **Dynamic Renderer Priority:** On API 26+, `setRendererActive(false)` sets `WebView.RENDERER_PRIORITY_WAIVED` (`waivedWhenNotVisible = true`) whenever the user is on Home, `onPause()`, or `onStop()`.
3. **75-Second Idle Teardown (`parkIdleWebView`):** Returning to Home (`showHomeScreen()`) schedules `idleParkRunnable` for `75_000L` ms. If the user remains on Home, `destroyWebView(isDeadProcess = false)` flushes cookies and destroys the `WebView`, releasing the sandboxed renderer process. `loadWebPage()` lazily re-initializes the `WebView` on demand.

## Consequences
- **Positive:** Cuts idle Host Total PSS to **94.8 MB** (~35% reduction) and Graphics memory to **15.6 MB** (~73% reduction) while preserving all OTT logins (`CookieManager`, `WebStorage`) and `ContinueWatching` state.
- **Negative:** Resuming a page after >75s on Home incurs a cold WebView creation and page reload rather than an instant frame resume.

# Architecture

StreamSurf TV is built around a **single active WebView** managed by `VeyraWebViewController`. On memory-constrained streaming sticks and budget TV boxes, keeping one WebView alive (and pausing it when you're on the Home screen) keeps RAM usage predictable and avoids background renderer kills.

## Core Components

- **`MainActivity`** (`ui/MainActivity.kt`): Hosts the native 10-foot Home screen (OTT shelf, Continue Watching hero card, Bookmarks, History, Tabs) and the browser/fullscreen containers. Handles D-pad routing, media/HDMI-CEC keys, and the in-app GitHub update banner.
- **`VeyraWebViewController`** (`engine/VeyraWebViewController.kt`): Owns the single `WebView` lifecycle, `VeyraJsBridge` (`@JavascriptInterface` for `exitToBrowserHome()`, `volumeUp()`, `volumeDown()`, `log()`), zoom, desktop/Leanback User-Agent switching, and rate-limited renderer crash recovery (`recoverRenderer()`).
- **`VeyraWebViewClient` & `VeyraWebChromeClient`** (`engine/`): Intercepts network requests through `ContentBlocker`, injects document-start/fallback scripts, enforces strict SSL cancellation, and handles HTML5 fullscreen video (`onShowCustomView` / `onHideCustomView`) without hiding the host WebView.
- **`SecurityPolicy`** (`security/SecurityPolicy.kt`): Hardens WebView settings (disables local file/content access, sets `MIXED_CONTENT_COMPATIBILITY_MODE`, configures `CookieManager`) and holds the YouTube/OTT ad-shield and profile-bypass scripts.
- **`VirtualPointerController`** (`ui/VirtualPointerController.kt`): Renders and drives the remote-controlled virtual mouse cursor for desktop websites.
- **`GitHubUpdateChecker`** (`update/GitHubUpdateChecker.kt`): Checks GitHub Releases at most once every 12 hours and installs signed `.apk` updates via `FileProvider`.

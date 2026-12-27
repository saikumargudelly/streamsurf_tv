# Threat Model & Security

StreamSurf TV (`dev.veyra.tv.browser`) is a TV web browser—its primary attack surface is untrusted web content loaded in `WebView`, alongside its on-demand LAN Phone Web Remote and in-app APK updater.

For vulnerability reporting instructions and supported versions, see [SECURITY.md](../SECURITY.md).

## Protections in Place

- **Strict File, Content & Geolocation Isolation:** `allowFileAccess`, `allowContentAccess`, `allowFileAccessFromFileURLs`, `allowUniversalAccessFromFileURLs`, and `geolocationEnabled` are all disabled in `SecurityPolicy.applySecurityDefaults()`.
- **TLS Enforcement:** `VeyraWebViewClient.onReceivedSslError()` always calls `handler?.cancel()` without offering a certificate bypass. HTTPS-First auto-upgrades that fail TLS can fall back to HTTP only for hosts tracked in `pendingHttpsUpgrades`; otherwise the SSL error sheet is shown for main-frame failures and subresource TLS errors are canceled silently.
- **Pop-Up & Window Neutralization:** `javaScriptCanOpenWindowsAutomatically` is disabled, while `setSupportMultipleWindows(true)` is enabled solely so `VeyraWebChromeClient.onCreateWindow()` can intercept and drop cross-origin popunders; `onJsConfirm` and `onJsPrompt` cancel by default.
- **Minimal Permissions & Backup Hardening:** Only `INTERNET`, `ACCESS_NETWORK_STATE`, `WAKE_LOCK`, and `REQUEST_INSTALL_PACKAGES` (for user-confirmed GitHub release updates) are declared in `AndroidManifest.xml`, with `android:allowBackup="false"` and non-exported `FileProvider` and `PlayerActivity`.
- **On-Demand LAN Remote:** `LanRemoteServer` starts only when explicitly invoked by the user and serves an HTTP/1.1 control page on the local network gated by a per-session `SecureRandom` token (`?t=<token>`).
- **Cleartext & Mixed Content Trade-offs:** `android:usesCleartextTraffic="true"` and `WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE` are enabled to support HTTP-only sites, HTTPS-First fallback, and the local-LAN Phone Web Remote.
- **Release-Only Hardening:** `WebView.setWebContentsDebuggingEnabled` is enabled only when `FLAG_DEBUGGABLE` is set, and the release workflow rejects APKs signed with `CN=Android Debug`.

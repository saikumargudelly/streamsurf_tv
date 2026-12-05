# Threat Model & Security

StreamSurf TV is a TV web browser—its primary attack surface is untrusted web content loaded in `WebView`.

## Protections in Place

- **Strict File & Content Isolation**: `allowFileAccess`, `allowContentAccess`, `allowFileAccessFromFileURLs`, and `allowUniversalAccessFromFileURLs` are all disabled in `SecurityPolicy`.
- **TLS Enforcement**: `onReceivedSslError()` cancels invalid certificates immediately without offering a bypass.
- **Pop-Up & Window Neutralization**: `javaScriptCanOpenWindowsAutomatically` and `setSupportMultipleWindows` are disabled, `onJsConfirm` / `onJsPrompt` cancel by default, and `window.open()` / `target="_blank"` traps are blocked in 10-foot TV mode.
- **Minimal Permissions**: Only `INTERNET`, `ACCESS_NETWORK_STATE`, and `REQUEST_INSTALL_PACKAGES` (for user-confirmed GitHub release updates) are declared.
- **Release-Only Hardening**: `WebView.setWebContentsDebuggingEnabled` is enabled only when `FLAG_DEBUGGABLE` is set, and release APKs are signed with a persistent release keystore.

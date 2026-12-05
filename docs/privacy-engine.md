# Privacy & Ad-Blocking Engine

StreamSurf TV blocks ads, trackers, and pop-up traps locally on-device without routing your traffic through any third-party cloud or proxy.

## How It Works

- **Network Interception (`ContentBlocker` / `FilterListAdBlockingEngine`)**: Evaluates subresource requests in `shouldInterceptRequest()` and returns empty responses (or `200 {}` JSON for blocked Hotstar/Conviva telemetry endpoints) so pages don't stall waiting on timeouts.
- **Streaming Media Immunity**: HLS/DASH manifests and media segments (`.m3u8`, `.mpd`, `.ts`, `.m4s`, `.mp4`) are bypassed so ad-blocking never breaks live or VOD playback.
- **Pre-Parse JSON Pruning (`SecurityPolicy`)**: Strips `adPlacements`, `playerAds`, and `adSlots` from YouTube player payloads and `intervention_data` / `interventionData` from JioHotstar responses before player initialization.
- **Zero Telemetry**: No Google Play Services, no Firebase, and no analytics SDKs. History, bookmarks, and tabs are stored locally in `SharedPreferences` / app cache.

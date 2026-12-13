# ADR-003: Hardware AV1 Guard & Single Decoder Slot

**Status:** Accepted  
**Context:** Many older or budget Android TV / Fire TV SoCs lack hardware AV1 (`video/av01`) decoders. When YouTube serves AV1 streams, Chromium falls back to CPU software decoding (`omx.google.*` / `c2.android.*`), causing severe frame drops, audio desync, and thermal throttling. Additionally, opening multiple `<video>` elements concurrently can exhaust single-instance hardware decoder slots on budget TVs.

## Decision
1. **Hardware AV1 `MediaCodecList` Guard (`SecurityPolicy.hasHardwareAv1Decoder`):** Enumerate `MediaCodecList(MediaCodecList.REGULAR_CODECS)` excluding software codecs (`omx.google.*`, `c2.android.*`, `info.isSoftwareOnly` on API 29+). If no hardware `video/av01` decoder exists—or on `isLowRamDevice()`—`buildMediaPlaybackScript(blockAv1 = true)` overrides `MediaSource.isTypeSupported` and `navigator.mediaCapabilities.decodingInfo` to reject `av01`/`av1`, steering adaptive players to hardware-accelerated VP9/H.264.
2. **1080p DPR Cap:** On `<= 1920px` or low-RAM devices, `CAP_1080P_DPR_SCRIPT` pins `window.devicePixelRatio` to `1` on YouTube.
3. **Single Decoder Slot:** On `<video>` `play` capture inside `buildMediaPlaybackScript()`, all other `<video>` elements in the document are paused and have their `src` stripped (`removeAttribute('src'); load()`).

## Consequences
- **Positive:** Prevents software-AV1 CPU saturation and hardware decoder exhaustion on 1 GB–2 GB TV sticks.
- **Negative:** Low-RAM devices with a hardware AV1 decoder still force VP9/H.264 due to the `|| isLowRamDevice(context)` guard.

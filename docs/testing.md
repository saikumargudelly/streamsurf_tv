# Testing

## Unit Tests

Run the local JVM unit tests with:

```bash
./gradlew test
```

## Release Build & APK Verification

Build the R8-minified universal release APK and verify its manifest/signature:

```bash
./gradlew assembleRelease
apksigner verify --print-certs app/build/outputs/apk/release/app-release.apk
```

## Manual TV Device Checklist

When testing on a physical TV (via `adb connect <TV-IP>:5555`):

1. **Cold Start & Home**: Verify the Home screen loads cleanly with D-pad focus on the top navigation / hero card.
2. **YouTube TV**: Open YouTube TV, confirm startup profile auto-bypass works (and *Switch account* still works when selected), and press **Back** on YouTube Home to confirm `VeyraBridge.exitToBrowserHome()` returns to StreamSurf Home.
3. **Fullscreen & Media Keys**: Play a video, verify fullscreen enters cleanly without black-screen flicker, and test Play/Pause, Rewind, and Fast Forward remote keys.
4. **Pointer Mode**: Toggle Virtual Pointer Mode, move across a desktop site, and click a link.

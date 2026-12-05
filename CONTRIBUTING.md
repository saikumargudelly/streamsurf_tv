# Contributing to StreamSurf TV

Thanks for checking out StreamSurf TV. Whether you're fixing a D-pad focus quirk, adding a filter rule, or testing on a different TV box, contributions are welcome.

## Getting Started

- **Android Studio** (Koala or newer) with **JDK 17**
- **Android SDK** with `compileSdk 35` (`minSdk 25`)
- A physical **Android TV / Google TV / Fire TV** device (or an Android TV emulator) for testing remote navigation

Clone the repo from GitHub:

```bash
git clone https://github.com/saikumargudelly/streamsurf_tv.git
cd streamsurf_tv
```

Build and install the debug APK:

```bash
./gradlew assembleDebug
adb connect <TV-IP-ADDRESS>:5555
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

## Coding Guidelines

- **TV-first navigation:** Every interactive control needs `focusable="true"` and predictable D-pad focus behavior (`nextFocusUp/Down/Left/Right`). Avoid hover-only or touch-only interactions.
- **No Play Services or trackers:** Keep the app 100% free of `com.google.android.gms`, Firebase, and analytics SDKs so it runs cleanly on Fire OS and de-Googled AOSP boxes.
- **Low-RAM discipline:** Stick to the single active WebView model—don't spin up background WebViews for tabs or preloading.
- **Keep it readable:** Small, focused Kotlin functions and clear comments explaining *why* a workaround exists (especially for WebView or vendor TV quirks).

## Submitting Changes

1. Fork the repository on GitHub and create a feature branch (`git checkout -b fix/my-change`).
2. Run unit tests (`./gradlew test`) and verify `./gradlew assembleRelease` compiles cleanly with R8.
3. Test on a real TV remote if your change touches UI, focus, or video playback.
4. Open a Pull Request on [GitHub](https://github.com/saikumargudelly/streamsurf_tv/pulls) describing what changed and how you tested it.

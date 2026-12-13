# Release Runbook — StreamSurf TV (`v0.2.5`)

This runbook documents the end-to-end release build, signing, GitHub Actions CI/CD, and verification procedure for **StreamSurf TV**.

---

## 1. Pre-Release Checklist

1. **Bump Version in `app/build.gradle.kts`:**
   - Increment `versionCode` (currently `8`) and update `versionName` (currently `"0.2.5"`).
   - `copyReleaseApkToDist` dynamically uses `android.defaultConfig.versionName` to copy `dist/veyra-tv-v${ver}-release.apk` and `dist/streamsurf-tv-v${ver}-release.apk`.
2. **Verify R8 & ProGuard Rules:**
   - Confirm `gradle.properties` has `android.enableR8.fullMode=true`.
   - Confirm `app/proguard-rules.pro` keeps `@JavascriptInterface` (`VeyraWebViewController$VeyraJsBridge`, `MainActivity$ContinueWatchingBridge`), `WebViewClient`/`WebChromeClient` methods, and `androidx.profileinstaller.ProfileInstallReceiver`.
3. **Run Unit Tests:**
   ```bash
   JAVA_HOME="/Applications/Android Studio.app/Contents/jbr/Contents/Home" ./gradlew test
   ```
4. **Update `CHANGELOG.md`** with release notes for the target version.

---

## 2. Release Signing Configuration

### Local Release Build (`keystore.properties`)
`app/build.gradle.kts` reads signing credentials from environment variables (`KEYSTORE_PATH`, `KEYSTORE_PASSWORD`, `KEY_ALIAS`, `KEY_PASSWORD`) first, falling back to `keystore.properties` (`storeFile`, `storePassword`, `keyAlias`, `keyPassword`).
> **Warning:** If neither is configured, `buildTypes.release` falls back to `signingConfigs.getByName("debug")`. Never ship a debug-signed APK.

```bash
JAVA_HOME="/Applications/Android Studio.app/Contents/jbr/Contents/Home" ./gradlew assembleRelease
```

### Verify Signature Locally
```bash
APKSIGNER=$(find "$ANDROID_HOME/build-tools" -name "apksigner" | sort -V | tail -n 1)
"$APKSIGNER" verify --print-certs app/build/outputs/apk/release/app-release.apk
```
Confirm the output does **not** contain `CN=Android Debug` and inspect APK size (~1.8 MB).

---

## 3. GitHub Actions CI/CD (`.github/workflows/release.yml`)

Pushing any tag matching `v*` (e.g., `git tag v0.2.5 && git push origin v0.2.5`) triggers `.github/workflows/release.yml`:

1. Checks out repo and sets up **Temurin JDK 17** + Gradle.
2. Decodes `secrets.KEYSTORE_BASE64` to `$RUNNER_TEMP/veyra-release.jks`.
3. Runs `./gradlew assembleRelease` with `KEYSTORE_PATH`, `KEYSTORE_PASSWORD`, `KEY_ALIAS`, and `KEY_PASSWORD`.
4. Runs `apksigner verify --print-certs` and **fails the build** if `CN=Android Debug` is detected.
5. Publishes a GitHub Release (`softprops/action-gh-release@v2`, `generate_release_notes: true`) with two assets:
   - `veyra-tv-<tag>-release.apk`
   - `veyra-tv-latest.apk` *(required by `GitHubUpdateChecker.kt`, which prioritizes `veyra-tv-latest.apk` when polling `releases/latest`)*.

---

## 4. Post-Release Verification

1. Verify `https://api.github.com/repos/saikumargudelly/streamsurf_tv/releases/latest` returns the new `tag_name` and `veyra-tv-latest.apk` asset.
2. Sideload `veyra-tv-latest.apk` onto a physical Android TV / Google TV / Fire TV device (`adb install -r`) and verify cold start, YouTube TV playback, Continue Watching persistence, and `GitHubUpdateChecker` behavior.

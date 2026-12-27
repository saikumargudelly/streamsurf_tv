# Security Policy

## Supported Versions

Security fixes are provided for the latest `1.0.x` release line only. Older versions should be updated to the latest release from [GitHub Releases](https://github.com/saikumargudelly/streamsurf_tv/releases).

| Version | Supported |
| ------- | --------- |
| 1.0.x   | Yes       |
| < 1.0   | No        |

## Reporting a Vulnerability

**Please do not report security vulnerabilities through public GitHub issues, pull requests, or discussions.**

Instead, submit a report privately using **GitHub Private Vulnerability Reporting**:

- [Open a private security advisory](https://github.com/saikumargudelly/streamsurf_tv/security/advisories/new)

### What to Include

To help reproduce and triage the issue quickly, please include:

- Affected version (e.g. `v1.0.1`) or commit hash
- Device, Android/Fire OS version, and WebView version (if relevant)
- Clear reproduction steps or a minimal proof of concept
- Potential security impact and any suggested mitigation

### Response Process

This is an open-source project maintained on a best-effort basis. Target timelines:

- **Acknowledgement:** within 7 days
- **Initial triage:** within 14 days
- **Disclosure:** coordinated after a fix is released in a new version (or once a mitigation is available)

Please keep vulnerability details confidential until a fix is publicly available.

## Scope

### In Scope

- The StreamSurf TV Android application (`dev.veyra.tv.browser`)
- WebView isolation, TLS handling, URL/intent handling, and JavaScript bridges
- Local storage, cache, and in-app update download/installation logic
- GitHub Actions release and Pages workflows

### Out of Scope

- Vulnerabilities inside third-party websites or streaming services loaded in the browser
- Upstream bugs in Android System WebView / Chromium or Media3/ExoPlayer (please report those directly to Google / upstream maintainers)
- Reports requiring physical access to an already unlocked TV device or ADB access
- Social engineering, spam, or automated scanner output without demonstrated impact

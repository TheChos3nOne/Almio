# Almio for Android

Native Android streaming and offline-download media client built with Kotlin, Jetpack Compose, ExoPlayer (Media3), MPV, and a Rust-powered local streaming server.

> [!NOTE]
> **Disclaimer:** Almio (`com.almio.mobile`) is an independent, unofficial community fork based on [`stremio-native/stremio-android`](https://github.com/stremio-native/stremio-android). It is not affiliated with or endorsed by Stremio, and it does not host, index, or distribute any media content or third-party addons.

## Features

- **Native Jetpack Compose UI** with Classic, Modern (Liquid Glass), and Play Store UI themes.
- **Offline Downloads:**
  - Download movies, individual TV episodes, or full seasons over Direct HTTP or BitTorrent.
  - Persistent download queue with pause, resume, cancel, progress/MB/speed indicators, and per-series season memory.
  - Offline Library & Storage Meter tab supporting background downloads and offline playback.
- **Search History:** Persistent recent searches with instant tap-to-search, inline autocomplete chips, individual removal, and clear-all controls.
- **Dual Playback Backends:** ExoPlayer (Media3) default plus vendored MPV (`third_party/mpv-android-lib`) for advanced audio/subtitle and ASS styling support.
- **Rust Local Streaming Server:** Integrated [`stream-server`](https://github.com/perpetus/stream-server) via JNI for local torrent/HTTP streaming, seeking, and file downloads.
- **Account Sync & Addons:** Compatible with Stremio-core addon architecture and account library sync.

## Architecture

```text
Almio
├── app/                              Android app module (com.almio.mobile)
│   ├── core/                         Stremio core JNI wrapper & theme system
│   ├── data/                         Room DB, offline models, and repositories
│   ├── download/                     Download queue manager, torrent/HTTP engines, Work/Service
│   ├── player/                       Backend-neutral player API, ExoPlayer & MPV backends
│   ├── presentation/                 Jetpack Compose screens & ViewModels
│   ├── server/                       JNI streaming server controller & foreground service
│   └── update/                       Optional GitHub Releases in-app updater
├── third_party/mpv-android-lib/      Vendored MPV Android library module
├── streamio-core-kotlin/             Kotlin Multiplatform Stremio core bridge submodule
├── stream-server/                    Rust streaming server submodule
└── .github/workflows/                CI, PR checks, and Release APK workflows
```

## Requirements

- JDK 21
- Android Studio or Android SDK command-line tools (SDK 37)
- Android NDK `29.0.13846066`
- Git with submodule support
- Optional for rebuilding native libraries from source:
  - Rust toolchain + `cargo-ndk` + `vcpkg` (for `stream-server`)

## Clone

```powershell
git clone --recurse-submodules https://github.com/TheChos3nOne/Almio.git
cd Almio
```

If already cloned without submodules:

```powershell
git submodule update --init --recursive
```

## Build

Debug build:

```powershell
.\gradlew :app:assembleDebug
```

Run unit tests:

```powershell
.\gradlew :app:testDebugUnitTest
```

Install debug build on a connected Android device:

```powershell
.\gradlew :app:installDebug
```

Release build:

```powershell
.\gradlew :mpv-android-lib:assembleRelease :app:assembleRelease
```

Release builds produce ABI-specific APKs (`armeabi-v7a`, `arm64-v8a`, `x86`, `x86_64`) plus one `universal` APK under `app/build/outputs/apk/release/`.

## Optional Configuration

All external telemetry and release-updater hooks are **disabled by default** when building from source:

- **In-app GitHub Releases Updater:**
  Set `UPDATE_GITHUB_REPO` (env var or Gradle property) or `update.githubRepo=owner/repo` in `local.properties` to point update checks at your repository. GitHub Actions `release-apk.yml` passes `-PUPDATE_GITHUB_REPO=${{ github.repository }}` automatically.
- **Optional PostHog Analytics:**
  Set `POSTHOG_API_KEY` and `POSTHOG_HOST` in `local.properties` or environment variables if you want PostHog telemetry enabled in your own builds. Otherwise PostHog is not initialized.

## Release Signing

Release APKs are unsigned unless release signing credentials are provided via Gradle properties or environment variables:

```powershell
$env:ANDROID_KEYSTORE_FILE="C:\path\to\release.keystore"
$env:ANDROID_KEYSTORE_PASSWORD="..."
$env:ANDROID_KEY_ALIAS="..."
$env:ANDROID_KEY_PASSWORD="..."
```

For automated GitHub Releases (`.github/workflows/release-apk.yml`), configure these repository secrets in GitHub Settings:

- `ANDROID_RELEASE_KEYSTORE_BASE64`
- `ANDROID_KEYSTORE_PASSWORD`
- `ANDROID_KEY_ALIAS`
- `ANDROID_KEY_PASSWORD`

## Upstream & Third-Party Credits

- [`stremio-native/stremio-android`](https://github.com/stremio-native/stremio-android) — Upstream Android client base
- [`perpetus/stream-server`](https://github.com/perpetus/stream-server) — Rust streaming server (MIT)
- [`perpetus/stremio-core-kotlin`](https://github.com/perpetus/stremio-core-kotlin) — Stremio core Kotlin bridge (MIT)
- [`mpv-android-lib`](third_party/mpv-android-lib/LICENSE) — Vendored MPV Android player wrapper (MIT; native FFmpeg/mpv libraries remain subject to their respective LGPL/GPL licenses)

## License & Trademark

- **License:** Almio's original contributions and modifications (`Copyright (C) 2026 Almoukhtar Amiouni`) are licensed under the **GNU General Public License v3.0** — see [`LICENSE`](LICENSE). Inherited upstream and third-party components remain subject to their respective copyrights and licenses.
- **Trademark & Branding:** Under **GPL v3.0 Section 7(e)**, the code license does not grant rights to the **"Almio"** name, logo, icons, or `com.almio.mobile` package ID for redistributed forks or modified builds — see [`TRADEMARK.md`](TRADEMARK.md).

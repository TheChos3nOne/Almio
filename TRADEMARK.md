# Almio Trademark & Branding Policy

**Copyright (C) 2026 Almoukhtar Amiouni**

Almio's original source code additions, modifications, and UI enhancements are licensed under the **GNU General Public License v3.0** ([`LICENSE`](LICENSE)).

## Non-Grant of Trademark Rights (GPL v3.0 Section 7(e))

Pursuant to **Section 7(e)** of the GNU General Public License v3.0, the license grants permission to copy, modify, and redistribute the software code, but **does not grant any trademark, trade name, service mark, or branding rights** in **Almio**.

Specifically, you may **not** distribute modified versions, forks, or custom-built APKs using:

- The name **"Almio"** (or confusingly similar variations such as *Almio Player*, *Almio TV*, *Almio Pro*, etc.),
- The Almio logo, adaptive launcher icons (`ic_launcher*`), or splash screen artwork (`ic_stremio_splash_logo.webp`),
- The official Android package identifier (`com.almio.mobile`).

### Requirements for Forks & Modified Builds

If you fork this project or distribute modified builds/APKs, you must:

1. Rename the application in [`strings.xml`](app/src/main/res/values/strings.xml) and documentation.
2. Replace the Almio launcher icons and splash logo assets.
3. Change `applicationId` in [`app/build.gradle.kts`](app/build.gradle.kts) to your own unique package identifier.
4. Keep the GNU GPL v3.0 license and source-availability obligations intact.

### Permitted Reference (Nominative Use)

You are free (and encouraged) to truthfully state that your project is *"Forked from Almio"* or *"Based on Almio"*, provided it is clear that your version is an independent build and not an official release of Almio.

## Upstream & Third-Party Notices

Inherited upstream code and bundled submodules remain subject to their respective copyrights and licenses:

- `stremio-native/stremio-android` (upstream Android client base)
- `perpetus/stream-server` (MIT)
- `perpetus/stremio-core-kotlin` (MIT)
- `mpv-android-lib` (MIT) and bundled native FFmpeg / libmpv libraries (LGPL / GPL)

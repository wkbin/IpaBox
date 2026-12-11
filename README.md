# IpaBox

[English](README.md) | [简体中文](README.zh-CN.md)

**IpaBox** is an iOS app container for Android (`arm64-v8a`) that lets you import, manage, and launch decrypted `.ipa` apps directly from a native Android Material 3 launcher or Home Screen shortcuts (with an `iOS` badge), without living inside a virtual iOS home screen.

---

## Features & Highlights

### App-Centric Container Experience
- **Direct App Launch & Auto-Start**: Tapping an installed iOS app (or its Android Home Screen shortcut) automatically boots the container if in standby, launches the app directly, and returns to IpaBox when the app exits while keeping the container warm in the background for instant subsequent launches.
- **Native App Management**: Browse installed iOS apps in an adaptive grid, inspect app versions and sandbox data sizes, clear per-app sandbox data, uninstall apps (removing both bundle and data containers and disabling pinned shortcuts), and pin Android Home Screen shortcuts with CgBI PNG decoding and `iOS` container badges.
- **Built-in iOS Tools**: Optionally surface curated system utilities — **Settings, Safari, Files, Photos, Camera, Notes, Clock, Calculator, and Calendar** — on the home screen (can be toggled in Settings).
- **In-App Controls**: Draggable floating right-edge handle inside running apps showing live FPS with one-tap **Home** (keeps container warm) and **Stop** (releases memory and flushes GPU pipeline cache) controls.

### Flexible App & Runtime Installation
- **Local `.ipa` Import & Android Share Sheet**: Import decrypted `.ipa` archives from the launcher or open/share `.ipa` files directly into IpaBox from any Android file manager.
- **URL / OTA (`itms-services://`) Installer**: Install apps via `itms-services://` manifest URLs or direct `.ipa` links, with optional trust for self-signed / LAN HTTPS certificates (no Android system CA installation required).
- **Online Firmware Setup or Local IPSW**: Download the base runtime components during the first-run wizard or import a local iPhone IPSW directly, followed by a background first-boot initialization step that pre-builds the app registry.

### GPU Acceleration & Hardware Integration
- **Vulkan GPU Rendering**: Translates Metal to Vulkan (`reims-vgpu` + `metal2vulkan`) with dedicated fixes for **ARM Mali-G925 / MediaTek Dimensity 9400** (optional `VK_EXT_robustness2`, null descriptors, `R32Float` blend fallback, subpass shadow-copy fix) and automatic **Adreno 740 / Snapdragon Mesa Turnip** fallback (`TU_DEBUG=noubwc`).
- **Smooth High-Refresh Display**: Supports 120 Hz rendering (`ASurfaceTransaction` frame-rate locking + `1s` idle VRR drop + Android 17 buffer release fences).
- **Device Bridges**:
  - **Camera2 Bridge**: Exposes Android front/back cameras to iOS via `ISP.mediacapture` + `CameraLink`.
  - **Audio & Volume**: Bidirectional Android ↔ iOS volume sync and silent-idle audio suspension.
  - **Navigation & System**: Android predictive-back swipe mapped to iOS back navigation, top status-bar swipe guard (so pulling down Android's status bar doesn't open iOS Control Center), side-edge gesture exclusion, automatic Android → iOS time zone sync, and persistent keep-alive foreground service.

### Developer Debug Bridge (Mac / PC)
Enable **Developer Debug Bridge** in **Settings** inside any installed APK — no local source checkout required on the user's computer:
1. **Browser Web Console**: Forward port `8765` over USB (`adb forward tcp:8765 tcp:8765`) and open `http://127.0.0.1:8765` (or enable LAN mode with the 16-character pairing token) to drag-and-drop `.ipa` files, launch/manage apps, and watch live logs.
2. **Mac / Linux CLI (`ipabox-dev`)**: Served directly from the installed phone APK at `/tools/ipabox-dev`.

---

## Requirements

- **CPU**: `arm64-v8a` with LSE `atomics` (`paca`/`pacg`/`lrcpc`/`jscvt` supported in hardware or emulated in software where needed).
- **Linux Kernel**: Linux `5.13+`, or Android `5.10` GKI with the PAC key-control `prctl` backport (`5.10+` on non-PAuth CPUs).
- **Memory**: `8 GB` RAM or higher recommended (`7 GB+` usable).
- **Storage**: ~`50 GB` free storage for online setup (~`39 GB` when using a local IPSW).
- **Android 12+ Background Process Limit**: Disable the phantom process limit in Developer Options or via ADB so container daemons stay alive.
- **IPA Compatibility**: Only **decrypted** (unencrypted App Store dumps or self-built / ad-hoc) `.ipa` packages are supported.
- **Coexistence with `tiann/iDroid`**: IpaBox uses package ID `dev.ipabox.app` and can be installed side by side with `tiann/iDroid` (`dev.idroid.panel`), but do not run both containers at the same time (they share loopback guest ports `127.0.0.1:27042` / `27043`).

---

## Quick Start

1. Install the latest `IpaBox` release APK on your Android device.
2. Complete the guided **Setup Wizard** (Device Check → GPU Check → Background Process Limit → Runtime Firmware Setup → First-Boot Initialization).
3. Tap **Import IPA** (or **Install from URL / OTA**) on the home screen to install a decrypted `.ipa`.
4. Tap an app card to launch it directly, or tap **Pin to Home** to add it to your Android Home Screen.
5. When finished, tap **Stop Container** on the home screen (or inside the floating control bar) to free memory and flush the Vulkan shader cache.

---

## Developer Debugging from Mac / PC

With **Developer Debug Bridge** enabled in Settings:

```bash
# 1. USB debugging via ADB forward (recommended)
adb forward tcp:8765 tcp:8765

# 2. Download the CLI directly from your phone (or open http://127.0.0.1:8765 in a browser)
curl -fsSL http://127.0.0.1:8765/tools/ipabox-dev -o ~/.local/bin/ipabox-dev && chmod +x ~/.local/bin/ipabox-dev

# 3. Build & run an Xcode project on IpaBox and tail live logs
ipabox-dev build-run --project MyApp.xcodeproj --scheme MyApp
ipabox-dev logs -f
```

Direct `curl` upload also works from any machine:

```bash
curl -X POST --data-binary @MyApp.ipa "http://127.0.0.1:8765/v1/install?launch=1"
```

> **Xcode Run Script tip**: Add a post-build script phase:
> ```bash
> if [ -x ~/.local/bin/ipabox-dev ] && [ -n "$TARGET_BUILD_DIR/$FULL_PRODUCT_NAME" ]; then
>   ~/.local/bin/ipabox-dev install "$TARGET_BUILD_DIR/$FULL_PRODUCT_NAME" --launch
> fi
> ```

---

## Known Limitations

- **Encrypted App Store IPAs**: FairPlay-encrypted `.ipa` binaries cannot run; apps must be decrypted first.
- **Networking in Certain Apps**: `NSURLSession` / Safari networking is bridged via `idroid-dns`, whereas some third-party C/C++ SDKs that resolve hostnames outside system resolvers may hit upstream DNS/socket limitations (`tiann/iDroid#210`).
- **Firmware**: IpaBox contains no Apple firmware; required system files are prepared on-device from Apple's official servers or a user-supplied IPSW.

---

## Architecture & Building from Source

```text
├── app/                     # Android app (Jetpack Compose Material 3 + Java container runtime)
│   └── jni/                 # Zero-copy SurfaceControl panel & display relay (libipaboxpanel.so / libipaboxrelay.so)
├── guest/ipabox-daemon/     # iOS guest daemon for IPA install, direct app launch, exit/crash state & uninstall
├── tools/ipabox-dev         # Zero-dependency Python CLI served by DevBridgeServer
├── scripts/                 # Build scripts (build-apk.ps1, build-native.sh, build-daemon.sh, etc.)
└── tests/                   # Mach-O codesign & Developer Debug Bridge integration tests
```

1. **Native Android JNI libraries** (WSL / Linux + Android NDK r29):
   ```bash
   ANDROID_NDK=/path/to/android-ndk-r29 bash scripts/build-native.sh
   ```
2. **Android Release APK** (Windows PowerShell + Gradle + Android SDK build-tools + JDK/JBR):
   ```powershell
   powershell -ExecutionPolicy Bypass -File scripts/build-apk.ps1 -BuildType release
   ```
   Output: `build/apk/IpaBox-v0.5.3-release.apk` (pass `-BuildType debug` for `IpaBox-v0.5.3-debug.apk`).
3. **iOS Guest Daemon** (`arm64e`, macOS Xcode iOS SDK or WSL Clang + `ld64.lld`):
   ```bash
   bash scripts/build-daemon.sh
   ```
   GitHub Actions workflow [`.github/workflows/build.yml`](.github/workflows/build.yml) builds `ipabox-daemon` (`macos-latest`) and runs unit tests (`ubuntu-latest`).

---

## License & Credits

IpaBox is free software licensed under the **GNU General Public License v3.0 or later** ([`LICENSE`](LICENSE)).

Built upon and honoring upstream open-source projects:
- **[tiann/iDroid](https://github.com/tiann/iDroid)** (`GPL-3.0-or-later`) — `ikernel`, `gpu-host`, `fwprep`, `iDroidAudio`, `CameraLink`, `display_link`, Android setup & firmware pipeline.
- **[steelbrain/reims-vgpu](https://github.com/steelbrain/reims-vgpu)** & **[steelbrain/metal2vulkan](https://github.com/steelbrain/metal2vulkan)** (`GPL-2.0-or-later OR LGPL-3.0-or-later`) — Vulkan GPU virtualization & Metal-to-Vulkan translation.
- **Mesa Turnip** & **`libadrenotools`** — Adreno Vulkan driver fallback support.
- **`go-apfs`** (`Apache-2.0`), **`lzfse-cgo`** (`MIT` / `BSD-3-Clause`), **`go-plist`** (`BSD`), **`golang-lru`** (`MPL-2.0`).

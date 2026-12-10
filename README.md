# IpaBox

[中文](#简介) | [English](#overview)

---

## 简介

**IpaBox** 是一个面向 Android 的 **路线 3（无缝应用融合）iOS 应用容器**：保留原厂 Darwin/Mach 用户态系统框架与 Zero-Copy Vulkan GPU 渲染后端，在 Android 端提供原生容器主页、已装 IPA 应用网格、直接导入安装入口以及针对 **ARM Mali-G925 / 天玑 9400** 深度优化的 120 Hz 渲染管线，让未加密（decrypted）`.ipa` 应用像普通容器应用一样在 Android 上管理与运行。

> 注意：IpaBox 的包名为 `dev.ipabox.app`，可与上游 `iDroid`（`dev.idroid.panel`）并存安装；但两者的内部 guest socket 端口（`127.0.0.1:27042` / `27043`）互斥，请勿同时在前台/后台运行两个容器。

---

## Overview

**IpaBox** is a layered **Route-3 iOS App Container** for Android (`arm64-v8a`), combining an Android-native app launcher & IPA manager with a pruned Darwin/Mach guest runtime and Vulkan GPU acceleration (`reims-vgpu` / `metal2vulkan`).

### Architecture

- **`app/`** (`dev.ipabox.app`):
  - `LauncherActivity.kt`, `SetupActivity.kt`, `SettingsActivity.kt`: Jetpack Compose (Material 3) pure container UI — IPA import/install, container start/stop/cache-clear, per-app sandbox data wipe & uninstall, and pinned Android Home Screen shortcuts (`HomeShortcuts` + `ApplePng` CgBI decoder) with an `iOS` corner badge.
  - `DevBridgeServer.java` & `DevBridgeService.java`: Developer debugging foreground HTTP bridge (`127.0.0.1:8765` over USB `adb forward`, or optional token-authenticated LAN mode) for IPA uploads, instant launches, data/uninstall control, and live log streaming.
  - `ContainerActivity.java`: Full-screen zero-copy iOS display surface (`ASurfaceControl` over `SurfaceView`) with Android predictive-back-to-iOS gesture bridging, 120 Hz frame-rate lock, and direct `bundleID` launch signaling via `ContainerBridge`.
  - `BinaryPlist.java` & `AppRegistry.java`: Pure-Java `bplist00` / XML `Info.plist` scanner reading bundle metadata, `MCMMetadataIdentifier` data containers, and CgBI/standard PNG icons.
  - `IpaInstaller.java` & `InstallActivity.java`: Extracts `Payload/*.app` from `.ipa` archives into `/private/var/mobile/Media/iDroidInbox`.
- **`app/jni/`**:
  - `display_link.h`, `display.c` (`libipaboxpanel.so`), `display_relay.c` (`libipaboxrelay.so`) using isolated abstract socket names (`ipabox-display`, `@dev.ipabox.app.gpu`) and `ASurfaceTransaction_setFrameRateWithChangeStrategy(..., ALWAYS)`.
- **`guest/ipabox-daemon/`**:
  - Objective-C guest daemon (`ipabox-daemon.m`) built for `arm64e` iOS: watches `iDroidInbox` for no-codesign IPA installation via `MobileContainerManager` + `LSApplicationWorkspace`, signals `home-ready`, and watches `IpaBoxControl` (`launch <bundleID>` / `uninstall <bundleID>`) for direct app launching.
- **Included Runtime Optimizations**:
  - ARM Mali-G925 / MediaTek Dimensity 9400 support (`VK_EXT_robustness2` optionalization + null-descriptor stand-ins + `R32Float` unblended fallback + subpass shadow-copy fix).
  - 120 Hz flicker fix (`DisplayOut::kImages = 8` + `ASurfaceTransaction_setFrameRateWithChangeStrategy`).
  - Stutter mitigation (`CA_DISABLE_BACKDROP_COMPUTE=1`, Vulkan format query cache, inter-pass barrier elision, and `SIGTERM` pipeline-cache persistence).

---

## Building

### Native Android JNI libraries (WSL / Linux + NDK r29)
```bash
ANDROID_NDK=/path/to/android-ndk-r29 bash scripts/build-native.sh
```

### Android APK (Windows PowerShell + Gradle + Android SDK build-tools + JDK/JBR)
```powershell
pwsh -File scripts/build-apk.ps1
```
Output: `build/apk/IpaBox-v0.4.2-release.apk` (pass `-BuildType debug` for `IpaBox-v0.4.2-debug.apk`).

### Developer Debugging from Mac / PC (Zero Repo Needed for End Users)

Enable **Developer Debug Bridge** in **Settings** inside any installed IpaBox APK:

1. **Browser Web Console (Zero Tools Needed)**:
   - USB: `adb forward tcp:8765 tcp:8765`, then open `http://127.0.0.1:8765` in Safari/Chrome to drag-and-drop `.ipa` files, manage apps, and view live logs.
   - Wi-Fi LAN: enable *Allow Wi-Fi / LAN connections* in Settings, open `http://<phone-ip>:8765`, and paste the 16-char pairing token.
2. **Mac CLI (`ipabox-dev` served directly from the phone APK)**:
   ```bash
   adb forward tcp:8765 tcp:8765
   curl -fsSL http://127.0.0.1:8765/tools/ipabox-dev -o ~/.local/bin/ipabox-dev && chmod +x ~/.local/bin/ipabox-dev
   ipabox-dev build-run --project MyApp.xcodeproj --scheme MyApp
   ipabox-dev logs -f
   ```
3. **Plain `curl` push (works from anywhere)**:
   ```bash
   curl -X POST --data-binary @MyApp.ipa "http://127.0.0.1:8765/v1/install?launch=1"
   ```
4. **Xcode Run Script Phase tip**: Add a post-build script phase checking `if [ -x ~/.local/bin/ipabox-dev ] && [ -n "$TARGET_BUILD_DIR/$FULL_PRODUCT_NAME" ]; then ~/.local/bin/ipabox-dev install "$TARGET_BUILD_DIR/$FULL_PRODUCT_NAME" --launch; fi` to deploy straight from Xcode builds.

### iOS Guest Daemon (macOS + Xcode iOS SDK)
```bash
bash scripts/build-daemon.sh
```
GitHub Actions workflow `.github/workflows/build.yml` also builds both `ipabox-daemon` (`macos-latest`) and the Android/Java checks (`ubuntu-latest`).

---

## License & Credits

IpaBox is licensed under the **GNU General Public License v3.0 or later** ([`LICENSE`](LICENSE)).

Built upon and honoring upstream open-source projects:
- **[tiann/iDroid](https://github.com/tiann/iDroid)** (`GPL-3.0-or-later`) — `ikernel`, `gpu-host`, `fwprep`, `iDroidAudio`, `display_link`, Android setup & firmware pipeline.
- **[steelbrain/reims-vgpu](https://github.com/steelbrain/reims-vgpu)** & **[steelbrain/metal2vulkan](https://github.com/steelbrain/metal2vulkan)** (`GPL-2.0-or-later OR LGPL-3.0-or-later`) — Vulkan GPU virtualization & Metal-to-Vulkan translation.
- **`go-apfs`** (`Apache-2.0`), **`lzfse-cgo`** (`MIT` / `BSD-3-Clause`), **`go-plist`** (`BSD`), **`golang-lru`** (`MPL-2.0`).

# IpaBox

[简体中文](README.zh-CN.md) | [English](README.md)

**IpaBox** 是一个面向 Android（`arm64-v8a`）的 **iOS 应用容器**：让你无需面对一整套独立 iOS 桌面系统，直接在原生的 Android 应用管理界面（或带 `iOS` 角标的 Android 桌面快捷方式）中导入、管理和直启未加密（decrypted）的 `.ipa` 应用。

---

## 功能与亮点

### 以应用为中心的容器体验
- **点击应用自动拉起容器并直启**：在待机状态下直接点击任意 iOS 应用或桌面快捷方式，会自动唤醒底层容器并直启目标应用；退出应用后回到 IpaBox 主页，同时保持容器在后台温热驻留以实现后续秒开。
- **原生 IPA 应用管理**：基于 Jetpack Compose Material 3 的自适应应用网格，支持查看版本与沙盒数据占用、一键清除单个应用数据、彻底卸载（同步清理 Bundle/数据容器并停用桌面快捷方式），以及创建带 `iOS` 角标的 Android 桌面快捷方式（内置苹果 CgBI PNG 图标解码）。
- **常用内置 iOS 工具**：可在主页展示精选系统工具——**设置、Safari 浏览器、文件、照片、相机、备忘录、时钟、计算器、日历**（可在「设置」中随时隐藏或显示）。
- **容器内悬浮控制条**：应用运行界面右侧提供可拖动的悬浮拉手，支持实时帧率（FPS）显示、一键 **主页**（保持容器后台保活）与一键 **停止**（释放内存并保存 GPU 着色器缓存）。

### 灵活的应用与运行时安装
- **本地 `.ipa` 导入与系统分享安装**：支持在主页点击导入，也可直接在 Android 文件管理器中通过「分享 / 打开方式」选择 IpaBox 安装。
- **链接 / OTA（`itms-services://`）安装**：支持 `itms-services://` 清单链接与 `.ipa` 直链安装，内置可选信任局域网自签名 HTTPS 证书（无需给手机安装系统 CA 证书）。
- **在线下载或本地 IPSW 初始化**：首次引导支持从苹果服务器拉取必要运行时组件，也支持直接选择本地 `iPhone 14` 原版 IPSW 导入，并在初始化阶段后台预构建应用注册库。

### GPU 加速与硬件桥接
- **Vulkan GPU 硬件渲染**：通过 `reims-vgpu` / `metal2vulkan` 将 Metal 翻译为 Vulkan，针对 **ARM Mali-G925 / 天玑 9400** 做了专项适配（可选化 `VK_EXT_robustness2`、空描述符兼容、`R32Float` 不可混色回退、subpass 阴影拷贝修复），同时内置 **Adreno 740 / 骁龙 Mesa Turnip** 驱动自动切换回退（`TU_DEBUG=noubwc`）。
- **高刷与流畅度优化**：支持 120 Hz 锁定输出（`ASurfaceTransaction` 帧率控制 + 1 秒静止 VRR 降频省电 + Android 17 buffer 释放 fence 支持）。
- **系统与外设桥接**：
  - **Camera2 摄像头桥接**：通过 `ISP.mediacapture` + `CameraLink` 为容器提供前置/后置相机流与拍照支持。
  - **音频与双向音量**：Android ↔ iOS 音量双向同步，静音空闲 1.5 秒自动暂停释放音频焦点。
  - **交互与系统同步**：全面屏预测返回手势衔接 iOS 内页侧滑返回、左右边缘手势排除优化、顶部状态栏防误触护栏（下拉通知栏不再误开苹果控制中心）、Android → iOS 时区自动同步，以及可选后台常驻保活服务。

### 开发者调试桥（Mac / PC 无需拉源码）
在任意已安装的 IpaBox 设置页开启 **开发者调试桥** 即可直接联调：
1. **浏览器网页控制台**：通过 USB 端口转发（`adb forward tcp:8765 tcp:8765`）打开 `http://127.0.0.1:8765`（或开启局域网 Wi-Fi 模式配合 16 位配对令牌访问），直接在浏览器中拖入 `.ipa` 安装、启动/管理应用和查看实时日志。
2. **命令行工具 `ipabox-dev`**：直接由手机端 APK 内置提供（`/tools/ipabox-dev`），支持一键从 Xcode 工程编译推送并实时查看日志。

---

## 运行要求

- **处理器**：`arm64-v8a`，必须支持 LSE 原子指令（`atomics`）；缺少 `paca`/`pacg`/`lrcpc`/`jscvt` 的设备会以软件模拟运行。
- **Linux 内核**：Linux `5.13+`，或已合入 PAC 密钥控制 `prctl` 向后移植的 Android `5.10` GKI 内核（无 PAuth 指令的 CPU 需 `5.10+`）。
- **内存**：建议 `8 GB` 及以上内存（约 `7 GB+` 可用内存）。
- **存储空间**：在线准备运行时需约 `50 GB` 可用空间；使用本地 IPSW 导入需约 `39 GB` 可用空间。
- **Android 12+ 后台限制**：需解除系统子进程数量（幽灵进程）限制（可在开发者选项或通过 ADB 关闭），否则后台守护进程容易被系统强杀。
- **应用格式**：仅支持未加密（已砸壳 / 自签名 / 开发者打包）的 `.ipa` 文件。
- **与 `tiann/iDroid` 共存说明**：IpaBox 包名为 `dev.ipabox.app`，可与 `tiann/iDroid`（`dev.idroid.panel`）同机共存安装，但请勿同时启动运行两个容器（两者共用本地环回端口 `127.0.0.1:27042` / `27043`）。

---

## 快速上手

1. 下载并安装最新的 `IpaBox` Release APK。
2. 首次打开按引导完成 **设备检测 → GPU 检测 → 后台子进程设置 → 运行时准备 → 首次后台初始化**。
3. 回到主页后点击 **导入安装 IPA**（或 **链接 / 扫码安装**）安装未加密的 `.ipa`。
4. 直接点击应用卡片即可启动运行，也可以点击 **添加到桌面** 生成带 `iOS` 角标的 Android 桌面快捷方式。
5. 暂时不用时，可在主页或右侧悬浮控制条点击 **停止容器**，释放后台内存并将 Vulkan 管线缓存写回磁盘。

---

## Mac / PC 开发者调试

在设置页开启 **开发者调试桥** 后，在电脑终端执行：

```bash
# 1. USB ADB 端口转发（推荐，无需令牌）
adb forward tcp:8765 tcp:8765

# 2. 直接从手机拉取 ipabox-dev CLI（也可直接浏览器打开 http://127.0.0.1:8765）
curl -fsSL http://127.0.0.1:8765/tools/ipabox-dev -o ~/.local/bin/ipabox-dev && chmod +x ~/.local/bin/ipabox-dev

# 3. 从 Xcode 工程编译安装并跟踪实时日志
ipabox-dev build-run --project MyApp.xcodeproj --scheme MyApp
ipabox-dev logs -f
```

也可以直接用 `curl` 推送 `.ipa` 并启动：

```bash
curl -X POST --data-binary @MyApp.ipa "http://127.0.0.1:8765/v1/install?launch=1"
```

> **Xcode Run Script 技巧**：在 Xcode 的 Build Phases 中添加如下脚本，可每次编译完自动装入 IpaBox 并拉起：
> ```bash
> if [ -x ~/.local/bin/ipabox-dev ] && [ -n "$TARGET_BUILD_DIR/$FULL_PRODUCT_NAME" ]; then
>   ~/.local/bin/ipabox-dev install "$TARGET_BUILD_DIR/$FULL_PRODUCT_NAME" --launch
> fi
> ```

---

## 已知限制

- **加密 App Store IPA**：带有 FairPlay 加密的应用无法直接运行，需先使用未加密（已砸壳）安装包。
- **部分应用网络兼容**：Safari / `NSURLSession` 类系统网络请求可通过 `idroid-dns` 工作，但部分依赖底层 POSIX 解析或特殊 C/C++ 网络 SDK 的第三方应用可能受限于上游 DNS / 网卡桥接状态（`tiann/iDroid#210`）。
- **系统固件声明**：本仓库与 APK 不包含任何 Apple 系统固件；所需运行文件均由用户在本地设备从 Apple 官方服务器或自带 IPSW 合法提取准备。

---

## 架构概览与源码构建

```text
├── app/                     # Android 主应用（Jetpack Compose Material 3 + 容器生命周期管理）
│   └── jni/                 # 零拷贝 SurfaceControl 显示与中继（libipaboxpanel.so / libipaboxrelay.so）
├── guest/ipabox-daemon/     # 运行在 iOS 侧的守护进程，负责无签名 IPA 安装、应用直启、退出/崩溃监听与卸载
├── tools/ipabox-dev         # 零第三方依赖的 Python 调试 CLI（由调试桥直接提供下载）
├── scripts/                 # 构建脚本（build-apk.ps1、build-native.sh、build-daemon.sh 等）
└── tests/                   # Mach-O 重签名与开发者调试桥自动化测试
```

1. **构建 Android JNI 原生库**（WSL / Linux + Android NDK r29）：
   ```bash
   ANDROID_NDK=/path/to/android-ndk-r29 bash scripts/build-native.sh
   ```
2. **构建 Android Release APK**（Windows PowerShell + Gradle + Android SDK build-tools + JDK/JBR）：
   ```powershell
   powershell -ExecutionPolicy Bypass -File scripts/build-apk.ps1 -BuildType release
   ```
   构建产物位于 `build/apk/IpaBox-v0.5.3-release.apk`（传入 `-BuildType debug` 可生成调试包）。
3. **构建 iOS 端守护进程**（`arm64e`，macOS Xcode iOS SDK 或 WSL Clang + `ld64.lld`）：
   ```bash
   bash scripts/build-daemon.sh
   ```
   GitHub Actions 工作流 [`.github/workflows/build.yml`](.github/workflows/build.yml) 也会在 `macos-latest` 与 `ubuntu-latest` 上自动构建与执行测试。

---

## 开源协议与致谢

IpaBox 基于 **GNU General Public License v3.0 or later** 开源发布（详见 [`LICENSE`](LICENSE)）。

本项目基于并致敬以下上游开源项目：
- **[tiann/iDroid](https://github.com/tiann/iDroid)**（`GPL-3.0-or-later`）— `ikernel`、`gpu-host`、`fwprep`、`iDroidAudio`、`CameraLink`、`display_link` 及核心引导框架。
- **[steelbrain/reims-vgpu](https://github.com/steelbrain/reims-vgpu)** 与 **[steelbrain/metal2vulkan](https://github.com/steelbrain/metal2vulkan)**（`GPL-2.0-or-later OR LGPL-3.0-or-later`）— Vulkan GPU 虚拟化与 Metal-to-Vulkan 渲染翻译。
- **Mesa Turnip** 与 **`libadrenotools`** — Adreno Vulkan 驱动回退支持。
- **`go-apfs`**（`Apache-2.0`）、**`lzfse-cgo`**（`MIT` / `BSD-3-Clause`）、**`go-plist`**（`BSD`）、**`golang-lru`**（`MPL-2.0`）。

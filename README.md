# TailConnector

基于 Tailscale 内网（Tailnet）的跨平台工具，用于在 **Windows 与 Android 设备之间同步剪贴板**（文本与图片），并在 Android 端提供 **Taildrop 文件发送** 能力。

所有通信直接走各节点的 Tailscale WireGuard IP（`100.x.y.z`），不经过任何第三方中转服务器。协议规范见 [docs/protocol.md](docs/protocol.md)。


## 核心特性

- **点对点剪贴板同步**：Windows 与 Android 均以对等 HTTP/1.1 节点运行（默认端口 `19876`），支持纯文本及主流格式图片（PNG / JPEG / WebP / GIF）。
- **安全与防回环**：默认仅放行同一 Tailscale 账号下的节点 IP，支持配置预共享 Bearer Token；内置去重与抑制窗口防止循环同步，并默认跳过敏感剪贴板内容。
- **Android 双模式架构**：
  - **原生 Daemon 模式（推荐）**：守护进程 `tailconnectord` 以 KernelSU / Magisk 模块形式在后台运行，配合 LSPosed 系统框架 Hook 实现零 App 后台常驻的剪贴板同步。
  - **App 回退模式**：未启用原生模块时，自动使用 App 内置前台服务同步。
- **Android Taildrop 文件传输**：通过 Root 权限访问 `tailscaled.sock`，支持从 App 内选文件或通过系统分享菜单直接向同一 Tailnet 内的设备发送文件。


## 目录结构

```text
TailConnector/
├── windows/        # Windows 系统托盘客户端 (Rust)
├── daemon/         # Android 原生守护进程 tailconnectord (Rust)
├── ksu-module/     # KernelSU / Magisk 模块脚本与打包脚本
├── android/        # Android 客户端、LSPosed 模块与 Taildrop 发送端 (Kotlin)
└── docs/           # HTTP/1.1 同步协议文档
```


## 使用说明

### Windows

1. 保持 Tailscale 在线，运行 `tailconnector-win.exe`。
2. 通过系统托盘右键菜单可开关同步、刷新节点、设置开机自启或打开配置目录（`%APPDATA%\TailConnector\config.toml`）。

### Android

1. 安装 APK 并授予 **Root 权限**。
2. 在 **LSPosed 管理器** 中启用 TailConnector，作用域勾选 **系统框架（`android`）** 后重启。
3. 在 App 内一键安装内嵌的 KernelSU / Magisk 模块（或手动刷入 `tailconnectord-ksu.zip`）并重启即可启用原生后台同步。
4. 配置文件位于 `%APPDATA%\TailConnector\config.toml`（Windows）与 `/data/adb/tailconnectord/config.toml`（Android Daemon），如需加强校验可统一配置相同的 `token` 与 `port`。

---

## 快速构建

### 1. Windows 端

需安装 Rust 工具链，并在本机登录 Tailscale 客户端：

```powershell
cd windows
cargo build --release
```

产物位于 `windows\target\release\tailconnector-win.exe`。

### 2. Android 原生模块（可选，推荐）

需安装 Rust `aarch64-linux-android` target 与 Android NDK（按需调整 [daemon/.cargo/config.toml](daemon/.cargo/config.toml) 中的 NDK 链接器路径）：

```powershell
.\ksu-module\build_module.ps1
```

该脚本会编译 `tailconnectord` 并生成 `ksu-module\dist\tailconnectord-ksu.zip`，同时同步内嵌至 Android App 的 `assets` 目录。

### 3. Android App

需 JDK 17 与 Android SDK（`minSdk = 29`、`compileSdk = 36`）：

```powershell
cd android
.\gradlew.bat assembleDebug
```

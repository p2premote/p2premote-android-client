# p2pRemote 手机客户端

[English](README.md) | 简体中文

p2pRemote 手机客户端在独立仓库中开发。Android 和 iOS 共用 `mobile/` 下的 Flutter 界面，功能以原 Android 客户端为基线。

Android 通过 `VpnService` 创建虚拟网卡。iOS 使用 `NEPacketTunnelProvider` 扩展。两端运行用户态 WireGuard，并通过 gonc 传输数据。构建方法、验证结果和 iOS 开发限制见 [手机端说明](mobile/README.md)。

Android 客户端仅能发起连接：可以连接桌面设备，不能接收其他设备发起的连接。

## 官方链接

- 官网：<https://www.p2premote.top>
- 下载页：<https://www.p2premote.top/#download>
- GitHub 组织：<https://github.com/p2premote>
  - 桌面客户端：[p2premote-desktop-client](https://github.com/p2premote/p2premote-desktop-client)

## 架构

### 打洞层

`punch-native/` 提供 Rust JNI 库 `libp2premote_punch_jni.so`，封装 Rust 版 gonc。源码依赖 [p2premote-punch-rs](https://github.com/p2premote/p2premote-punch-rs)，需将该仓库检出到与本仓库同级的目录。Gradle 的 `preBuild` 任务会自动构建 JNI 库。

`PunchNative` 提供 Exchange、StartUdpTunnel、StopUdpTunnel 和 protect 回调。

### WireGuard 数据面

`libwgmobile.aar` 通过 gomobile 绑定 wireguard-go 用户态实现。AAR 不存入仓库，需要自行构建。

`libwgmobile` 提供 WgStartWithBorrowedTunFd、WgAddPeer、WgRemovePeer 和 WgStop。源码位于 `p2premote-wg-ffi/mobile/libwgmobile`。

### 应用层

- `WgvpnService`：结合 VpnService 和 ForegroundService，执行主动连接的 9 步流程，负责断开连接时的清理、protect 回调和状态广播。
- `mobile/lib/`：账号、设备、连接和个人设置界面。
- `MobileActivity`：Flutter 与 Android 账号、VPN 授权及原生服务之间的桥接。
- `ios-native/`：iOS P2P 信令、打洞和测速接口。
- `ios-wg/`：WireGuard 与 iOS `NEPacketTunnelFlow` 的包收发接口。

## 系统要求

- 最低版本：minSdk 29（Android 10）。系统原生支持 TLS 1.3，无需 Conscrypt 兼容层。
- 支持的 ABI：arm64-v8a 和 x86_64。
- iOS 开发目标：iOS 15 及以上，iPhone 和 iPad。
- Flutter 3.19.6、JDK 17、Go 1.26 和 Rust stable。

## 构建

### 1. 构建 libwgmobile AAR

首次构建 APK 前，必须先生成 `libwgmobile.aar`。该文件体积较大，且需随 wireguard-go 的变更重新生成，因此不存入仓库。

将源码仓库 [p2premote-wg-ffi](https://github.com/p2premote/p2premote-wg-ffi) 检出到与本仓库同级的目录。构建需要 Go 1.26+、gomobile 和 Android NDK，并需配置 `ANDROID_HOME`。具体要求见构建脚本头部说明。

从本仓库根目录执行以下命令，用 gomobile 构建 AAR，并复制到应用依赖目录：

```bash
cd ../p2premote-wg-ffi
./build-android-aar.sh
# 产物：p2premote-wg-ffi/libwgmobile.aar
cp libwgmobile.aar ../p2premote-android-client/app/libs/libwgmobile.aar
```

### 2. 构建 APK

确认 AAR 已按上一步放到应用依赖目录。打洞层 Rust JNI 库由 `preBuild` 任务自动交叉编译，脚本为 `scripts/build-punch-native.ps1`，需要 Rust 和 Android NDK。

从这些仓库的父目录执行：

```bash
cd p2premote-android-client
cd mobile
flutter pub get
flutter build apk --debug --target-platform android-arm64,android-x64
```

## 运行

从本仓库根目录安装并启动应用：

```bash
adb install -r mobile/build/app/outputs/flutter-apk/app-debug.apk
adb shell am start -n top.p2premote.android/.MobileActivity
```

## CI 与发布

### 固定正式签名

Release 构建必须使用固定密钥，不再使用 debug 签名。将 `signing.properties.example` 复制为 `signing.properties`，填写密钥路径、密码和别名。本地文件和 `.signing/` 目录已被 Git 忽略。密钥与密码需要另行备份，后续版本始终使用同一份私钥。

GitHub Actions 需要配置四个仓库 Secrets：`ANDROID_KEYSTORE_BASE64`（密钥文件的 Base64）、`ANDROID_KEYSTORE_PASSWORD`、`ANDROID_KEY_ALIAS` 和 `ANDROID_KEY_PASSWORD`。构建在临时目录恢复密钥，结束后删除。缺少配置或密钥无效时停止构建。

本机配置完成后，使用已登录的 GitHub CLI 上传 Secrets：

```powershell
./scripts/configure-github-signing.ps1
```

本地与 CI 共用同一份密钥。旧版使用临时 debug 私钥且私钥未保留时，用户需要卸载旧版再安装新包；卸载可能清除应用数据。旧 APK 无法恢复原私钥。规则见 [Android 应用签名说明](https://developer.android.com/studio/publish/app-signing)。

`versionCode` 按 `major × 1000000 + minor × 1000 + patch` 生成。minor 和 patch 均限制为 0 至 999，总值须在 Android 支持范围内。后续发布递增三段式版本号；同版本重新构建保持相同的 versionCode，提交号仅用于 versionName。

签名配置与版本号的独立检查不需要 Android SDK 或正式密钥：

```bash
./gradlew -p scripts/tests verifyReleaseConfig
```

### 自动构建

推送到 main 分支会触发 GitHub Actions 构建 APK。版本号由 `gradle.properties` 中的 `p2premoteBaseVersion` 和短提交号组成。

推送 `v*` 标签（例如 `v1.0.1`）时，会按标签版本构建并自动发布 Release。APK 可在 [Releases 页面](https://github.com/p2premote/p2premote-android-client/releases)下载。

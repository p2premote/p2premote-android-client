# p2pRemote 手机客户端

## 功能范围

Android 和 iOS 共用 Flutter 手机界面。手机端只发起连接，连接后由其他应用访问对端虚拟 IP 和共享网段。

界面包含登录、邮箱注册、找回密码、设备列表、本机别名、远程唤醒、连接和断开、测速、版本检查和诊断日志。连接设置只有 IPv6 优先和 TCP 优先。

## 源码结构

| 路径 | 用途 |
| --- | --- |
| `lib/core/` | 数据模型、原生桥接封装、全局状态控制器、浅色/深色主题与中英文国际化 |
| `lib/widgets/` | 平台图标徽章、状态胶囊、卡片与指标瓦片等通用组件 |
| `lib/screens/` | 账号、连接、设备、我的、连接设置、强制更新等页面 |
| `android/` | Flutter Android 工程和 `MobileActivity` 桥接 |
| `../app/src/main/java/` | Android 账号、在线状态和 VPN 原生服务 |
| `ios/Runner/` | iOS Flutter 桥接和 VPN 配置 |
| `ios/Shared/` | iOS HTTP、Keychain 和健康通道协议 |
| `ios/PacketTunnel/` | iOS Network Extension |
| `../ios-native/` | Rust P2P 信令、地址交换、打洞和测速 |
| `../ios-wg/` | Go WireGuard 与系统包接口 |

Android Flutter 工程直接复用手机仓库的原生服务源码，旧版原生 Android UI（`MainActivity` 等）已移除。

## Android 构建

Android 本地构建使用 Flutter 3.19.6、JDK 17、Android SDK 35、NDK 27.0.12077973 和 Rust stable。系统最低版本为 Android 10，支持 arm64-v8a 和 x86_64。

先按仓库根目录说明构建 `libwgmobile.aar`。然后在本目录执行：

```sh
flutter pub get
flutter analyze
flutter test
flutter build apk --debug --target-platform android-arm64,android-x64
```

APK 位于 `build/app/outputs/flutter-apk/app-debug.apk`。Gradle 构建的原始 APK 位于 `build/app/outputs/apk/debug/app-debug.apk`。

正式构建从仓库根目录运行 `build.ps1 -v 1.14.1`。构建沿用固定签名和 `top.p2premote.android` 应用标识，产物放入 `artifacts/`。使用相同正式密钥签名后，可覆盖原 Android 应用并保留登录状态和连接偏好。

## iOS 构建

开发目标为 iOS 15 及以上。打开 `ios/Runner.xcodeproj`，为 Runner 和 PacketTunnel 两个 target 设置同一个开发团队。两个 App ID 都需要 Network Extension 权限，并共享 `top.p2premote.mobile.shared` Keychain 组和 `group.top.p2premote.mobile` App Group。

模拟器构建：

```sh
flutter pub get
flutter build ios --simulator --debug
```

设备构建：

```sh
flutter build ios --release --no-codesign
```

设备构建会调用 `../scripts/build-ios-native.sh`，编译 Rust 和 Go 静态库。Go 最低版本为 1.26，Rust 目标为 `aarch64-apple-ios`。无签名构建用于检查代码；安装到设备还需要有效签名和配置描述文件。

iOS 本地构建号默认为 `1`。CI 根据运行序号生成三段式构建号，例如第 137 次构建使用 `1.1.37`。

## GitHub Actions 验证

在 `build` 工作流的手动触发页面填写三段式版本号，`platform` 选择 `ios`。模拟器和真机两个 job 在 `macos-15` runner 上分别运行：模拟器侧执行 Flutter 检查、构建、应用启动和 Swift 单元测试；真机侧执行 Rust、Go 测试及 VPN 扩展的无签名编译。

只检查真机 VPN 扩展编译时，`platform` 选择 `ios-device`。

`ios-simulator-validation` 产物包含模拟器应用 `p2pRemote-ios-simulator.tar.gz`、启动截图 `ios-simulator.png`、Xcode 测试结果 `ios-tests.xcresult` 和构建日志。`ios-device-validation` 保存真机目标的编译日志与构建产物；`p2pRemote-ios-<版本>-unsigned` 单独提供按标准 `Payload/Runner.app` 结构打包的未签名测试包 `p2pRemote-ios-<版本>-<sha>-unsigned.ipa`（内含 `PacketTunnel.appex`）。未签名 IPA 需使用外部签名工具（如付费开发者证书重签或 TrollStore）后方可安装，免费个人 Apple ID 不支持 Network Extension 权限。失败时也保留已生成的日志和报告。

模拟器验收包括启动、登录、注册和找回密码、设备刷新、本机别名、连接设置、版本提示，以及退出后重新登录。真实账号测试应使用测试账号。

VPN 数据面需要在 iPhone 或 iPad 上验收，包括建链、审批、虚拟 IP 和共享网段访问、测速、主动断开、对端断开及后台运行。模拟器不加载 Packet Tunnel Provider，因此界面禁用建立 VPN 的按钮。[Network Extension 测试说明](https://forums.swift.org/t/debugging-a-packet-tunnel-provider-what-to-do-when-breakpoints-dont-help/90683)

## 验证状态

2026-12-12 的检查结果：Android Flutter debug 和 release APK 构建成功。Release 包通过签名校验，裁剪后的包保留了 JNI 接口类。169 个 Android 原生单元测试通过。6 个 Flutter 测试在 Windows 和 macOS 上均通过，两端静态分析均无问题。

Windows 主机上的 Go 包接口测试通过 2 个，Rust 信令、连接顺序和端口协商测试通过 4 个。iOS Swift 源码通过语法检查，Xcode 工程和配置文件通过格式检查。

iOS 使用 GitHub Actions 验证，runner 为 macOS 15，Xcode 版本为 16.4：

- [模拟器验证](https://github.com/p2premote/p2premote-android-client/actions/runs/48952204852)：`iOS simulator` job 通过。Flutter 静态分析、6 个 Flutter 测试、模拟器构建、应用安装和启动、1 个 Swift 单元测试均通过。启动截图显示登录页面。
- [真机目标编译](https://github.com/p2premote/p2premote-android-client/actions/runs/48954362195)：`iOS device` job 通过。4 个 Rust 测试、Go 接口测试及 release 无签名构建成功，包含 Rust、Go 静态库和 Swift Packet Tunnel 扩展。

## 已知限制

- Android 尚未完成手机真机验收。iOS 尚未完成设备签名、VPN 连通性和资源占用验收。
- iOS 自动恢复、审批、后台运行和测速协议互通仍需真机验收。
- 服务端需要支持 `ios` 版本策略及仅发起端限制。对应 Go、Rust 和管理页面的源码修改尚未部署。
- Rust 服务端的完整编译检查尚未完成。

# 手机客户端编译说明

手机客户端采用 Flutter 统一界面（`mobile/`），Android 原生 VPN/在线服务位于 `app/src/main/java/`，iOS 原生桥接与 Packet Tunnel 位于 `mobile/ios/`、`ios-native/` 与 `ios-wg/`。

Android 构建统一通过根目录 `build.ps1 -v <版本号>` 执行，版本号格式为三段式 SemVer（例如 `1.14.1`）。脚本会自动追加当前 Git 短提交号，最终 APK 版本名类似 `1.14.1-abcdef`。CI 的 push 构建版本号取 `gradle.properties` 的 `p2premoteBaseVersion`。

## 环境要求

- Flutter 3.19.6
- Android SDK（compileSdk 35）、Build Tools、Platform Tools、NDK `27.0.12077973`
- JDK 17+
- Rust stable（带 `aarch64-linux-android` 与 `x86_64-linux-android` target）
- 兄弟目录已检出 `../p2premote-punch-rs` 与 `../p2premote-wg-ffi`，且已构建 `app/libs/libwgmobile.aar`

编译前需设置 `ANDROID_HOME`：

```powershell
$env:ANDROID_HOME = 'C:\Android\Sdk'
```

## 编译 Release APK（默认）

在仓库根目录执行（需预先配置 `signing.properties` 或对应环境变量）：

```powershell
.\build.ps1 -v 1.14.1
```

## 编译 Debug APK

```powershell
.\build.ps1 -v 1.14.1 -Configuration Debug
```

产物输出到：

```text
artifacts\p2pRemote-1.14.1-<git-sha>.apk
```

## ABI 支持

当前 Android APK 的 native ABI 为 `arm64-v8a` 与 `x86_64`，由 `mobile/android/app/build.gradle` 的 `abiFilters` 控制。

## 验证命令

```powershell
# 1. 发布签名与版本号规则校验
.\gradlew.bat -p scripts\tests verifyReleaseConfig --no-daemon

# 2. Flutter 静态分析与测试
cd mobile
flutter analyze
flutter test

# 3. Android 原生单元测试
cd mobile\android
.\gradlew.bat :app:testDebugUnitTest --no-daemon
```

iOS 模拟器与真机构建说明见 [mobile/README.md](mobile/README.md)。

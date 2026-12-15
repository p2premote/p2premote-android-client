# p2pRemote Mobile Client

English | [简体中文](README_zh.md)

The mobile client has its own repository. Android and iOS share the Flutter UI in `mobile/`, using the original Android client's feature set. Android retains its existing `VpnService`, Rust JNI and WireGuard backend. iOS uses a packet tunnel extension, a Rust P2P adapter and a Go WireGuard packet interface. See [mobile build and validation notes](mobile/README.md) for platform status and test requirements.

The Android client can only initiate connections. It can connect to desktop devices but cannot accept connections from other devices.

## Official Links

- Website: <https://www.p2premote.top>
- Downloads: <https://www.p2premote.top/#download>
- GitHub organization: <https://github.com/p2premote>
  - Desktop client: [p2premote-desktop-client](https://github.com/p2premote/p2premote-desktop-client)

## Architecture

### NAT Traversal Layer

`punch-native/` provides the Rust JNI library `libp2premote_punch_jni.so`, which wraps the Rust version of gonc. It depends on [p2premote-punch-rs](https://github.com/p2premote/p2premote-punch-rs). Check out that repository alongside this one. Gradle's `preBuild` task builds the JNI library automatically.

`PunchNative` provides Exchange, StartUdpTunnel, StopUdpTunnel, and the protect callback.

UPnP is automatic on Wi-Fi, with no setting or UI switch. Discovery briefly holds
a Wi-Fi multicast lock; every discovery and gateway HTTP socket is protected from
the VPN. Successful public mappings become ordinary UDP tunnel candidates and
renew while the connection owns them. Disconnect and service shutdown release
the mappings and multicast lock. Unsupported routers and non-public router WAN
addresses fall back to the existing traversal candidates. The manifest declares
Wi-Fi state and multicast permissions; no additional user configuration is needed.

### WireGuard Data Plane

`libwgmobile.aar` uses gomobile bindings for the wireguard-go userspace implementation. The AAR is not checked into the repository and must be built locally.

`libwgmobile` provides WgStartWithBorrowedTunFd, WgAddPeer, WgRemovePeer, and WgStop. Its source is in `p2premote-wg-ffi/mobile/libwgmobile`.

### Application Layer

- `WgvpnService`: combines VpnService and ForegroundService to run the 9-step outgoing connection flow. It also handles cleanup on disconnect, protect callbacks, and state broadcasts.
- `mobile/lib/`: account, device, connection and profile screens.
- `MobileActivity`: Flutter bridge for Android account operations, VPN authorization and service events.

## System Requirements

- Minimum version: minSdk 29 (Android 10). The system supports TLS 1.3 natively, so no Conscrypt compatibility layer is required.
- Supported ABIs: arm64-v8a and x86_64.

## Building

### 1. Build the libwgmobile AAR

Before building the APK for the first time, you must generate `libwgmobile.aar`. The file is large and needs to be regenerated when wireguard-go changes, so it is not checked into the repository.

Check out [p2premote-wg-ffi](https://github.com/p2premote/p2premote-wg-ffi) alongside this repository. Building requires Go 1.26+, gomobile, and the Android NDK, with `ANDROID_HOME` configured. See the build script's header comments for details.

From this repository's root directory, run these commands to build the AAR with gomobile and copy it into the application's dependency directory:

```bash
cd ../p2premote-wg-ffi
./build-android-aar.sh
# Output: p2premote-wg-ffi/libwgmobile.aar
cp libwgmobile.aar ../p2premote-android-client/app/libs/libwgmobile.aar
```

### 2. Build the APK

Make sure the AAR is in the application's dependency directory as described above. The `preBuild` task cross-compiles the NAT traversal JNI library automatically using `scripts/build-punch-native.ps1`. This requires Rust and the Android NDK.

From the parent directory containing these repositories, run:

```bash
cd p2premote-android-client
cd mobile
flutter pub get
flutter build apk --debug --target-platform android-arm64,android-x64
```

## Running

From this repository's root directory, install and launch the application:

```bash
adb install -r mobile/build/app/outputs/flutter-apk/app-debug.apk
adb shell am start -n top.p2premote.android/.MobileActivity
```

## CI and Releases

Release builds require a fixed keystore instead of the generated debug key. Copy
`signing.properties.example` to `signing.properties` and configure the keystore
path, passwords, and alias. These local files and `.signing/` are ignored by Git;
back up the key and passwords separately and reuse them for every release.

Configure repository secrets `ANDROID_KEYSTORE_BASE64`,
`ANDROID_KEYSTORE_PASSWORD`, `ANDROID_KEY_ALIAS`, and `ANDROID_KEY_PASSWORD`.
With GitHub CLI authenticated, `./scripts/configure-github-signing.ps1` uploads
them from the local configuration. CI restores the key temporarily and removes
it after the build. Missing signing settings fail the release build.

Users of previous APKs signed with lost temporary keys must uninstall those
versions before installing the fixed-key release; uninstalling may remove app
data. Debug builds continue to use the normal debug key.

Android `versionCode` is derived from `major * 1000000 + minor * 1000 + patch`.
Minor and patch must be at most 999, and the result must fit Android's supported
range. Increase the semantic version for subsequent releases. Rebuilding the
same version retains its versionCode. Configuration checks can run without the
Android SDK or release key:

```bash
./gradlew -p scripts/tests verifyReleaseConfig
```

Pushing to the main branch triggers an APK build in GitHub Actions. The version combines `p2premoteBaseVersion` from `gradle.properties` with the short commit hash.

Pushing a `v*` tag, such as `v1.0.1`, builds that version and publishes a release automatically. Download the APK from the [Releases page](https://github.com/p2premote/p2premote-android-client/releases).

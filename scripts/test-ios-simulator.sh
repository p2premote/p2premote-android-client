#!/usr/bin/env bash
set -euo pipefail
export PATH="/usr/local/bin:/opt/homebrew/bin:$HOME/.cargo/bin:$PATH"
export NO_PROXY="localhost,127.0.0.1,::1${NO_PROXY:+,$NO_PROXY}"
export no_proxy="$NO_PROXY"
root="$(cd "$(dirname "$0")/.." && pwd)"
cd "$root/mobile"
mkdir -p "$root/artifacts"
xcodebuild -version
flutter pub get
flutter analyze
flutter test
version="${MOBILE_BUILD_NAME:-$(sed -n 's/^p2premoteBaseVersion=//p' "$root/gradle.properties" | tr -d '\r')}"
flutter build ios --simulator --debug --build-name "$version" --build-number "${MOBILE_BUILD_NUMBER:-1}" 2>&1 | tee "$root/artifacts/ios-simulator-build.log"
device="${IOS_SIMULATOR_ID:?Set IOS_SIMULATOR_ID to an available simulator UDID from xcrun simctl list devices available}"
xcrun simctl boot "$device" 2>/dev/null || xcrun simctl bootstatus "$device" -b
xcrun simctl bootstatus "$device" -b
xcodebuild -project ios/Runner.xcodeproj -scheme Runner -configuration Debug \
  -destination "id=$device" -resultBundlePath "$root/artifacts/ios-tests.xcresult" \
  CODE_SIGNING_ALLOWED=NO test 2>&1 | tee "$root/artifacts/ios-tests.log"
xcrun simctl terminate "$device" top.p2premote.mobile 2>/dev/null || true
xcrun simctl install "$device" build/ios/iphonesimulator/Runner.app
launched="$(xcrun simctl launch "$device" top.p2premote.mobile)"
pid="${launched##*: }"
sleep 3
kill -0 "$pid"
xcrun simctl io "$device" screenshot "$root/artifacts/ios-simulator.png"
tar -czf "$root/artifacts/p2pRemote-ios-simulator.tar.gz" -C build/ios/iphonesimulator Runner.app

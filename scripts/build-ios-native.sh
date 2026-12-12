#!/usr/bin/env bash
set -euo pipefail
export PATH="/usr/local/bin:/opt/homebrew/bin:$HOME/.cargo/bin:$PATH"
root="$(cd "$(dirname "$0")/.." && pwd)"
if [[ "${PLATFORM_NAME:-iphoneos}" == iphonesimulator ]]; then exit 0; fi
sdk="$(xcrun --sdk iphoneos --show-sdk-path)"
out="$root/mobile/ios/Native/iphoneos/arm64"
mkdir -p "$out"
export CARGO_TARGET_DIR="$root/ios-native/target"
rustup target add aarch64-apple-ios
cargo build --locked --manifest-path "$root/ios-native/Cargo.toml" --release --target aarch64-apple-ios
cp "$CARGO_TARGET_DIR/aarch64-apple-ios/release/libp2premote_mobile_ios.a" "$out/"
cp "$root/ios-native/include/mobile.h" "$out/"
export GOOS=ios GOARCH=arm64 CGO_ENABLED=1 GOTOOLCHAIN=auto
export CC="$(xcrun --sdk iphoneos --find clang)"
export CGO_CFLAGS="-isysroot $sdk -arch arm64 -miphoneos-version-min=15.0"
export CGO_LDFLAGS="$CGO_CFLAGS"
cd "$root/ios-wg"
go build -trimpath -buildmode=c-archive -o "$out/libwgios.a" .

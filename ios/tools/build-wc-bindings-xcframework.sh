#!/usr/bin/env bash
# Build WhereverCodeBindings.xcframework + generated Swift bindings into
# ios/Frameworks/ (gitignored, CI-built like Shoes.xcframework) so the
# main WhereverCodeAgent app target can link the Rust wc-bindings core.
# Fail-closed: any missing artifact aborts; no placeholder framework.
#
# Usage (macOS, from anywhere): bash ios/tools/build-wc-bindings-xcframework.sh
# Requires: cargo/rustup with aarch64-apple-ios, aarch64-apple-ios-sim and
# x86_64-apple-ios targets installed, plus Xcode command line tools.
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
OUT="$ROOT/ios/Frameworks"
export CARGO_TARGET_DIR="$ROOT/rust/target"
export IPHONEOS_DEPLOYMENT_TARGET="${IPHONEOS_DEPLOYMENT_TARGET:-17.0}"

cd "$ROOT/rust"
bash crates/wc-bindings/scripts/generate-bindings.sh target/bindings
test -f target/bindings/swift/WhereverCodeBindings.swift
test -f target/bindings/swift/WhereverCodeBindingsFFI.modulemap

for target in aarch64-apple-ios aarch64-apple-ios-sim x86_64-apple-ios; do
  cargo build -p wc-bindings --release --target "$target" </dev/null
  test -f "target/$target/release/libwc_bindings.a"
done

mkdir -p target/xcframework-headers "$OUT"
cp target/bindings/swift/*.h target/bindings/swift/*.modulemap \
  target/xcframework-headers/
lipo -create \
  target/aarch64-apple-ios-sim/release/libwc_bindings.a \
  target/x86_64-apple-ios/release/libwc_bindings.a \
  -output target/libwc_bindings-sim.a </dev/null
rm -rf "$OUT/WhereverCodeBindings.xcframework"
xcodebuild -create-xcframework \
  -library target/aarch64-apple-ios/release/libwc_bindings.a \
  -headers target/xcframework-headers \
  -library target/libwc_bindings-sim.a \
  -headers target/xcframework-headers \
  -output "$OUT/WhereverCodeBindings.xcframework" </dev/null
test -f "$OUT/WhereverCodeBindings.xcframework/Info.plist"

# Generated Swift surface + FFI module map/header the app target compiles
# against (registered in project.pbxproj, build settings point here).
cp target/bindings/swift/WhereverCodeBindings.swift "$OUT/"
cp target/bindings/swift/WhereverCodeBindingsFFI.modulemap "$OUT/"
cp target/bindings/swift/*.h "$OUT/"
test -f "$OUT/WhereverCodeBindings.swift"
test -f "$OUT/WhereverCodeBindingsFFI.modulemap"
find "$OUT/WhereverCodeBindings.xcframework" -type f | sort
echo "WhereverCodeBindings XCFramework + Swift bindings ready in ios/Frameworks"

#!/usr/bin/env bash
# Build the wc-bindings XCFramework + generated Swift bindings for
# the iOS app target (fail-closed: any failure exits non-zero, no
# placeholder framework is produced).
#
# Outputs (both gitignored, built by CI like Shoes.xcframework):
#   ios/Frameworks/WhereverCodeBindings.xcframework
#   ios/Generated/WhereverCodeBindings.swift
#
# The generated Swift source is compiled into the app target (types
# live in the app module, same pattern as WcBindingsSmoke); the
# XCFramework static library provides the FFI symbols.
#
# SPDX-License-Identifier: Apache-2.0
set -euo pipefail
# CI retrigger after macOS queue cancellation (no behavior change).

ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
# SwiftPM boundary guard (fail-closed): RustCoreWiring(.swift/Tests) must
# stay excluded from ios/Package.swift SwiftPM targets and Xcode-only;
# the spm-tests CI job separately runs `swift test --package-path ios`.
python3 "$ROOT/ios/tools/check-swiftpm-boundary.py" --root "$ROOT"
cd "$ROOT/rust"
# The iOS CI shoes job exports CARGO_TARGET_DIR=/tmp/shoes-target;
# pin our own target dir so target/... paths below stay truthful.
export CARGO_TARGET_DIR="$ROOT/rust/target"

export PATH="$HOME/.cargo/bin:$PATH"
rustup target add aarch64-apple-ios aarch64-apple-ios-sim x86_64-apple-ios
rustc --version
cargo --version

# Generated Swift bindings (also generates Kotlin; Swift is what
# the iOS target consumes).
bash crates/wc-bindings/scripts/generate-bindings.sh target/bindings
test -f target/bindings/swift/WhereverCodeBindings.swift

for target in aarch64-apple-ios aarch64-apple-ios-sim x86_64-apple-ios; do
  cargo build -p wc-bindings --release --locked --target "$target"
  test -f "target/$target/release/libwc_bindings.a"
done

mkdir -p target/wc-bindings-headers "$ROOT/ios/Frameworks" "$ROOT/ios/Generated"
cp target/bindings/swift/*.h target/bindings/swift/*.modulemap \
  target/wc-bindings-headers/
lipo -create \
  target/aarch64-apple-ios-sim/release/libwc_bindings.a \
  target/x86_64-apple-ios/release/libwc_bindings.a \
  -output target/libwc_bindings-sim.a </dev/null
rm -rf "$ROOT/ios/Frameworks/WhereverCodeBindings.xcframework"
xcodebuild -create-xcframework \
  -library target/aarch64-apple-ios/release/libwc_bindings.a \
  -headers target/wc-bindings-headers \
  -library target/libwc_bindings-sim.a \
  -headers target/wc-bindings-headers \
  -output "$ROOT/ios/Frameworks/WhereverCodeBindings.xcframework" </dev/null
test -f "$ROOT/ios/Frameworks/WhereverCodeBindings.xcframework/Info.plist"

cp target/bindings/swift/WhereverCodeBindings.swift \
  "$ROOT/ios/Generated/WhereverCodeBindings.swift"
grep -q "channelMentionVerdict" "$ROOT/ios/Generated/WhereverCodeBindings.swift"
grep -q "channelDedupOffer" "$ROOT/ios/Generated/WhereverCodeBindings.swift"
grep -q "channelSequenceObserve" "$ROOT/ios/Generated/WhereverCodeBindings.swift"
echo "wc-bindings iOS: XCFramework + generated Swift ready"

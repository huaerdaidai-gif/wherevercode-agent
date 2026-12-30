#!/usr/bin/env bash
# Build-time Rust core integration for the Android shell (fa1c7598).
#
# Generates the UniFFI Kotlin bindings from the host-built wc-bindings
# library and cross-compiles libwc_bindings.so for arm64-v8a (the app's
# only ABI filter) into a generated jniLibs tree. Nothing generated here
# is committed: both outputs live under the Gradle build directory, and
# android/.gitignore already excludes app/src/main/jniLibs/.
#
# Fail-closed: a missing cargo/rustup/NDK, a failed bindgen run, an empty
# generated source set, or a .so without the UniFFI contract symbol all
# abort the Android build with an explicit message instead of silently
# shipping a shell whose Rust core cannot load.
#
# Usage: build-wc-bindings.sh <kotlin-out-dir> <jniLibs-out-dir>
#
# SPDX-License-Identifier: Apache-2.0
set -euo pipefail

KOTLIN_OUT="${1:?usage: build-wc-bindings.sh <kotlin-out-dir> <jniLibs-out-dir>}"
JNILIBS_OUT="${2:?usage: build-wc-bindings.sh <kotlin-out-dir> <jniLibs-out-dir>}"

SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
REPO_ROOT="$(cd "$SCRIPT_DIR/../.." && pwd)"
RUST_DIR="$REPO_ROOT/rust"
test -f "$RUST_DIR/crates/wc-bindings/uniffi.toml" || {
  echo "wc-bindings: rust workspace not found at $RUST_DIR" >&2; exit 1; }

command -v cargo >/dev/null 2>&1 || {
  echo "wc-bindings: cargo not found; install the Rust toolchain to build the Android shell" >&2
  exit 1
}

mkdir -p "$KOTLIN_OUT" "$JNILIBS_OUT/arm64-v8a"
# Resolve to absolute paths before cd-ing into the Rust workspace.
KOTLIN_OUT="$(cd "$KOTLIN_OUT" && pwd)"
JNILIBS_OUT="$(cd "$JNILIBS_OUT" && pwd)"

cd "$RUST_DIR"

# 1. Host library + UniFFI Kotlin binding generation (library mode, same
#    config the crate README documents).
cargo build -p wc-bindings
case "$(uname -s)" in
  Darwin) LIB="target/debug/libwc_bindings.dylib" ;;
  MINGW*|MSYS*|CYGWIN*) LIB="target/debug/wc_bindings.dll" ;;
  *) LIB="target/debug/libwc_bindings.so" ;;
esac
test -f "$LIB" || { echo "wc-bindings: built host library not found: $LIB" >&2; exit 1; }

cargo run -q -p wc-bindings --features bindgen --bin uniffi-bindgen -- \
  "$LIB" kotlin "$KOTLIN_OUT" crates/wc-bindings/uniffi.toml

generated_count="$(find "$KOTLIN_OUT" -name '*.kt' -type f | wc -l)"
test "$generated_count" -gt 0 || {
  echo "wc-bindings: no Kotlin bindings generated into $KOTLIN_OUT" >&2; exit 1; }
grep -R -q '^package com\.wherevercode\.bindings' "$KOTLIN_OUT" || {
  echo "wc-bindings: generated Kotlin is not in package com.wherevercode.bindings" >&2; exit 1; }
grep -R -q 'CoreHandle' "$KOTLIN_OUT" || {
  echo "wc-bindings: generated Kotlin does not declare CoreHandle" >&2; exit 1; }

# Known upstream naming collision, found by really compiling the shell:
# the Rust-exported CoreHandle.close() (logical invalidation, throws
# BindingException) collides with the UniFFI-generated Disposable
# close() (destroy) in the same class, so the generated file does not
# compile as-is ("Conflicting overloads: close()"). The file domain of
# this integration is android/** only, so instead of touching rust/**
# the generated source is patched deterministically here: the exported
# interface+impl close() become closeHandle(), the Disposable close()
# keeps its name. Exact occurrence counts are asserted; if a future
# UniFFI/Rust change alters the shape (e.g. the upstream method is
# renamed), this fails closed and the patch must be revisited rather
# than silently misapplied.
python3 - "$KOTLIN_OUT" <<'PYEOF'
import pathlib
import re
import sys

root = pathlib.Path(sys.argv[1])
files = sorted(root.rglob("*.kt"))
patched = 0
for path in files:
    text = path.read_text(encoding="utf-8")
    if "CoreHandle" not in text:
        continue
    # Exported impl: @Throws(BindingException::class) override fun close()
    text, impl_count = re.subn(
        r"(@Throws\(BindingException::class\)\s*\n\s*override fun )close(\(\))",
        r"\1closeHandle\2",
        text,
    )
    # Exported interface declaration: @Throws(BindingException::class) fun close()
    text, iface_count = re.subn(
        r"(@Throws\(BindingException::class\)\s*\n\s*fun )close(\(\))",
        r"\1closeHandle\2",
        text,
    )
    if impl_count == 0 and iface_count == 0:
        # Diagnostic: show the actual close() declarations so the patch
        # shape can be corrected from CI evidence, not guessed.
        for line in text.splitlines():
            if "fun close" in line or "BindingException" in line and "Throws" in line:
                print(f"wc-bindings: generated declaration: {line.strip()}")
        continue
    if impl_count != 1 or iface_count != 1:
        sys.exit(
            f"wc-bindings: unexpected close() shape in {path}: "
            f"impl={impl_count} interface={iface_count}, expected 1/1; "
            "refusing to patch generated bindings"
        )
    if text.count("closeHandle()") != 2:
        sys.exit(f"wc-bindings: closeHandle patch incomplete in {path}")
    path.write_text(text, encoding="utf-8")
    patched += 1
if patched != 1:
    sys.exit(f"wc-bindings: expected to patch exactly 1 generated file, patched {patched}")
print("wc-bindings: renamed exported CoreHandle.close() -> closeHandle() in generated Kotlin")
PYEOF
echo "wc-bindings: generated $generated_count Kotlin file(s) in $KOTLIN_OUT"

# 2. Android cdylib for arm64-v8a via the NDK clang linker. cargo-ndk is
#    deliberately not required: the target + linker env below is the
#    whole contract, so the existing Android CI (ubuntu + NDK + cargo)
#    exercises this without a workflow change.
NDK_HOME="${ANDROID_NDK_HOME:-${ANDROID_NDK_LATEST_HOME:-}}"
if [ -z "$NDK_HOME" ] || [ ! -d "$NDK_HOME" ]; then
  for sdk in "${ANDROID_HOME:-}" "${ANDROID_SDK_ROOT:-}"; do
    [ -n "$sdk" ] || continue
    # Highest versioned NDK under the SDK, if any.
    candidate="$(ls -d "$sdk"/ndk/* 2>/dev/null | sort -V | tail -n 1 || true)"
    if [ -n "$candidate" ] && [ -d "$candidate" ]; then
      NDK_HOME="$candidate"
      break
    fi
  done
fi
[ -n "$NDK_HOME" ] && [ -d "$NDK_HOME" ] || {
  echo "wc-bindings: Android NDK not found (set ANDROID_NDK_HOME); cannot build libwc_bindings.so" >&2
  exit 1
}

if command -v rustup >/dev/null 2>&1; then
  if ! rustup target list --installed | grep -qx 'aarch64-linux-android'; then
    rustup target add aarch64-linux-android
  fi
fi

TOOLCHAIN_BIN="$(ls -d "$NDK_HOME"/toolchains/llvm/prebuilt/*/bin 2>/dev/null | head -n 1 || true)"
[ -n "$TOOLCHAIN_BIN" ] && [ -d "$TOOLCHAIN_BIN" ] || {
  echo "wc-bindings: NDK llvm toolchain not found under $NDK_HOME" >&2; exit 1; }
# API 26 matches the app minSdk.
CLANG="$TOOLCHAIN_BIN/aarch64-linux-android26-clang"
[ -x "$CLANG" ] || { echo "wc-bindings: NDK clang not executable: $CLANG" >&2; exit 1; }

export CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER="$CLANG"
export CC_aarch64_linux_android="$CLANG"
export AR_aarch64_linux_android="$TOOLCHAIN_BIN/llvm-ar"
export RANLIB_aarch64_linux_android="$TOOLCHAIN_BIN/llvm-ranlib"

cargo build -p wc-bindings --target aarch64-linux-android --release

SO_SRC="target/aarch64-linux-android/release/libwc_bindings.so"
test -s "$SO_SRC" || { echo "wc-bindings: Android library not built: $SO_SRC" >&2; exit 1; }
# The generated Kotlin/JNA bindings link against these UniFFI symbols; a
# .so without them would only fail at load time on a device, so refuse it
# here (same contract as rust/crates/wc-bindings/scripts/check-artifact-symbols.sh).
grep -a -q 'ffi_wc_bindings_uniffi_contract_version' "$SO_SRC" || {
  echo "wc-bindings: $SO_SRC lacks ffi_wc_bindings_uniffi_contract_version" >&2; exit 1; }

cp "$SO_SRC" "$JNILIBS_OUT/arm64-v8a/libwc_bindings.so"
echo "wc-bindings: libwc_bindings.so (arm64-v8a) -> $JNILIBS_OUT/arm64-v8a/"
if command -v sha256sum >/dev/null 2>&1; then
  sha256sum "$JNILIBS_OUT/arm64-v8a/libwc_bindings.so"
fi

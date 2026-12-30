#!/usr/bin/env bash
# Generate Kotlin and Swift bindings for wc-bindings from a built library.
#
# Usage (from the workspace root):
#   bash crates/wc-bindings/scripts/generate-bindings.sh [out-dir]
#
# Builds the host cdylib, then runs the in-crate uniffi-bindgen binary in
# library mode with crates/wc-bindings/uniffi.toml as the config override.
# Generated files land in <out-dir>/kotlin and <out-dir>/swift
# (default: target/bindings). The script fails if either language produces
# no output, so a silent empty generation cannot pass as success.
#
# SPDX-License-Identifier: Apache-2.0
set -euo pipefail

cd "$(dirname "$0")/../../.."
OUT_DIR="${1:-target/bindings}"
CONFIG="crates/wc-bindings/uniffi.toml"

cargo build -p wc-bindings

case "$(uname -s)" in
  Darwin) LIB="target/debug/libwc_bindings.dylib" ;;
  MINGW*|MSYS*|CYGWIN*) LIB="target/debug/wc_bindings.dll" ;;
  *) LIB="target/debug/libwc_bindings.so" ;;
esac
test -f "$LIB" || { echo "built library not found: $LIB" >&2; exit 1; }

for lang in kotlin swift; do
  mkdir -p "$OUT_DIR/$lang"
  cargo run -q -p wc-bindings --features bindgen --bin uniffi-bindgen -- \
    "$LIB" "$lang" "$OUT_DIR/$lang" "$CONFIG"
  count="$(find "$OUT_DIR/$lang" -type f | wc -l)"
  test "$count" -gt 0 || { echo "no $lang bindings generated" >&2; exit 1; }
  echo "$lang: $count file(s) in $OUT_DIR/$lang"
done

#!/usr/bin/env bash
# Verify wc-bindings shell artifacts carry the UniFFI scaffolding symbols
# the generated Kotlin/Swift bindings link against, under the exact
# artifact names the shells load. Fail-closed: a missing file, an
# unexpected name, no usable symbol tool, or a missing symbol all fail.
#
# Usage:
#   bash crates/wc-bindings/scripts/check-artifact-symbols.sh <artifact>...
#   bash crates/wc-bindings/scripts/check-artifact-symbols.sh --self-test
#
# Accepted names: libwc_bindings.so / .a / .dylib (Android, iOS, macOS,
# Linux) and wc_bindings.dll (Windows). This proves symbol presence in
# the built artifact only; it does not load the library in a shell or
# on a device (NOT_RUN).
#
# SPDX-License-Identifier: Apache-2.0
set -euo pipefail

# Symbols every UniFFI proc-macro scaffolding library must export for
# this crate: the contract-version probe the generated bindings call
# first, the RustBuffer allocator pair, and at least one per-method
# checksum the bindings verify before calling through.
required_substrings=(
  "ffi_wc_bindings_uniffi_contract_version"
  "ffi_wc_bindings_rustbuffer_alloc"
  "ffi_wc_bindings_rustbuffer_free"
  "uniffi_wc_bindings_checksum_"
)

fail() {
  echo "check-artifact-symbols: FAIL: $*" >&2
  exit 1
}

check_name() {
  case "$(basename "$1")" in
    libwc_bindings.so|libwc_bindings.a|libwc_bindings.dylib|wc_bindings.dll) ;;
    *) fail "unexpected artifact name: $1" ;;
  esac
}

# Run one symbol-listing command with a hard watchdog so a stuck
# tool fails fast and names itself in the log instead of hanging
# the CI job. WC_BINDINGS_NM_TIMEOUT overrides the seconds.
run_listing() {
  local out_file="$1"; shift
  echo "check-artifact-symbols: run: $*" >&2
  local secs="${WC_BINDINGS_NM_TIMEOUT:-60}"
  local err_file rc=0
  err_file="$(mktemp)"
  if command -v timeout >/dev/null 2>&1; then
    timeout "$secs" "$@" </dev/null >"$out_file" 2>"$err_file" || rc=$?
  elif command -v perl >/dev/null 2>&1; then
    # macOS ships no timeout(1); perl alarm + exec is the watchdog.
    perl -e 'alarm shift; exec @ARGV' "$secs" "$@" </dev/null >"$out_file" 2>"$err_file" || rc=$?
  else
    "$@" </dev/null >"$out_file" 2>"$err_file" || rc=$?
  fi
  if [[ "$rc" -ne 0 ]]; then
    # Never swallow the tool's own error: the Darwin xcrun nm
    # failure in run 52715998375 was undiagnosable without it.
    echo "check-artifact-symbols: tool exit $rc: $*" >&2
    tail -n 20 "$err_file" >&2 || true
  fi
  rm -f "$err_file"
  return "$rc"
}

# Write the defined global symbols of $1 to file $2, one per line.
# Exactly one listing mode per artifact kind, streamed to a file:
# never merge listings into a shell variable (pattern substitution
# and glob matching over a release staticlib table is unbounded),
# and never run a dynamic-table listing on a static archive. On
# Darwin, llvm-nm/nm --dynamic/-D over a Mach-O .a hung the apple
# CI step to its timeout twice (run 52694510806) and again inside
# this check (run 52708780775). Darwin uses one bounded system
# nm listing instead (see below; -gU alone was empty for .a).
# WC_BINDINGS_NM overrides the tool (used by --self-test) and
# receives only the artifact path. No usable listing is a
# failure, never a skip.
list_symbols() {
  local artifact="$1" out_file="$2"
  if [[ -n "${WC_BINDINGS_NM:-}" ]]; then
    run_listing "$out_file" "$WC_BINDINGS_NM" "$artifact" \
      && [[ -s "$out_file" ]] && return
    fail "symbol tool failed for $artifact"
  fi
  local os
  os="$(uname -s 2>/dev/null || echo unknown)"
  case "$artifact" in
    *.a|*.dylib)
      if [[ "$os" == "Darwin" ]]; then
        # nm -gU listed nothing for the iOS staticlib in CI
        # (run 52712093662: 1s FAIL, no hang). List external
        # symbols with the system nm via xcrun when available,
        # then drop undefined (" U ") lines so only defined
        # symbols remain; a required name that is merely an
        # undefined reference must not pass.
        # Prefer llvm-nm --defined-only (never --dynamic: that
        # first listing was the original apple hang). System nm
        # via xcrun failed outright in run 52715998375.
        if command -v llvm-nm >/dev/null 2>&1; then
          run_listing "$out_file" llvm-nm --defined-only -g "$artifact" \
            && [[ -s "$out_file" ]] && return
          fail "llvm-nm listed no defined symbols for $artifact"
        fi
        local -a darwin_nm=(nm)
        if command -v xcrun >/dev/null 2>&1; then
          darwin_nm=(xcrun nm)
        fi
        local raw_file
        raw_file="$(mktemp)"
        # shellcheck disable=SC2064
        trap "rm -f \"$raw_file\"" RETURN
        if [[ "$artifact" == *.dylib ]]; then
          if run_listing "$raw_file" "${darwin_nm[@]}" -gU "$artifact" \
              && [[ -s "$raw_file" ]]; then
            cp "$raw_file" "$out_file"
            return
          fi
          echo "check-artifact-symbols: -gU empty, retrying -g" >&2
        fi
        # Darwin nm exits non-zero when some archive members have
        # no symbols ("...rcgu.o: no symbols", run 52716505090
        # apple job 163161208235), even though stdout carries the
        # defined external symbols. Accept a non-empty listing and
        # let the required-symbol grep below fail closed; an empty
        # listing still fails here.
        run_listing "$raw_file" "${darwin_nm[@]}" -g "$artifact" || true
        [[ -s "$raw_file" ]] \
          || fail "darwin nm -g listed nothing for $artifact"
        grep -Ev '^[[:space:]]*U[[:space:]]| U ' "$raw_file" >"$out_file" || true
        [[ -s "$out_file" ]] && return
        fail "darwin nm listed no defined symbols for $artifact"
      fi
      ;;
  esac
  if command -v llvm-nm >/dev/null 2>&1; then
    case "$artifact" in
      *.so)
        # Stripped cdylibs keep only the dynamic table.
        if run_listing "$out_file" llvm-nm --dynamic --defined-only -g "$artifact" \
            && [[ -s "$out_file" ]]; then
          return
        fi
        ;;
    esac
    run_listing "$out_file" llvm-nm --defined-only -g "$artifact" \
      && [[ -s "$out_file" ]] && return
    fail "llvm-nm listed no symbols for $artifact"
  elif command -v nm >/dev/null 2>&1; then
    case "$artifact" in
      *.so)
        if run_listing "$out_file" nm -D -g --defined-only "$artifact" \
            && [[ -s "$out_file" ]]; then
          return
        fi
        ;;
    esac
    run_listing "$out_file" nm -g --defined-only "$artifact" \
      && [[ -s "$out_file" ]] && return
    fail "nm listed no symbols for $artifact"
  fi
  fail "no symbol tool could list symbols for $artifact (need llvm-nm or nm)"
}

check_artifact() {
  local artifact="$1"
  [[ -f "$artifact" ]] || fail "artifact not found: $artifact"
  check_name "$artifact"
  echo "check-artifact-symbols: listing $artifact" >&2
  local symbols_file
  symbols_file="$(mktemp)"
  # shellcheck disable=SC2064
  trap "rm -f \"$symbols_file\"" RETURN
  list_symbols "$artifact" "$symbols_file"
  [[ -s "$symbols_file" ]] || fail "no symbols listed for $artifact"
  local needle
  for needle in "${required_substrings[@]}"; do
    # grep on a file: fast on huge tables, no pipe/SIGPIPE and no
    # shell-variable glob over the whole listing.
    grep -Fq -- "$needle" "$symbols_file" \
      || fail "$artifact is missing exported symbol containing: $needle"
  done
  echo "check-artifact-symbols: OK $artifact"
}

self_test() {
  local dir
  dir="$(mktemp -d)"
  trap 'rm -rf "$dir"' RETURN
  # Fake nm: echoes the artifact file itself as its symbol table.
  printf '#!/usr/bin/env bash\ncat "$1"\n' > "$dir/fake-nm"
  chmod +x "$dir/fake-nm"
  local good="$dir/libwc_bindings.so"
  printf '%s\n' \
    "0000 T ffi_wc_bindings_uniffi_contract_version" \
    "0000 T ffi_wc_bindings_rustbuffer_alloc" \
    "0000 T ffi_wc_bindings_rustbuffer_free" \
    "0000 T uniffi_wc_bindings_checksum_method_corehandle_close" > "$good"
  WC_BINDINGS_NM="$dir/fake-nm" bash "$0" "$good" >/dev/null \
    || fail "self-test: complete symbol table was rejected"
  local bad="$dir/libwc_bindings.a"
  printf '%s\n' "0000 T ffi_wc_bindings_rustbuffer_alloc" > "$bad"
  if WC_BINDINGS_NM="$dir/fake-nm" bash "$0" "$bad" >/dev/null 2>&1; then
    fail "self-test: incomplete symbol table was accepted"
  fi
  if WC_BINDINGS_NM="$dir/fake-nm" bash "$0" "$dir/libother.so" >/dev/null 2>&1; then
    fail "self-test: missing/misnamed artifact was accepted"
  fi
  echo "check-artifact-symbols: self-test OK"
}

if [[ "${1:-}" == "--self-test" ]]; then
  self_test
  exit 0
fi
[[ $# -ge 1 ]] || fail "usage: $0 <artifact>... | --self-test"
for artifact in "$@"; do
  check_artifact "$artifact"
done

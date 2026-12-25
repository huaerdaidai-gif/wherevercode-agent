#!/bin/bash
# Verify the downloaded Shoes.xcframework against
# shoes-kernel-manifest.txt before Xcode links it into the App.
#
# Invoked from the App target's "Verify Shoes Kernel Manifest"
# Run Script build phase (first phase, before Sources/Frameworks),
# so both the gate-run and package-ipa CI jobs verify the exact
# artifact they downloaded, after download and before link.
# Any mismatch, missing file, unlisted file or missing slice
# fails the build (fail-closed); there is no fallback kernel.
#
# Usage:
#   verify-shoes-kernel-manifest.sh [frameworks_dir]
#   verify-shoes-kernel-manifest.sh --self-test
#
# frameworks_dir must contain Shoes.xcframework/ and
# shoes-kernel-manifest.txt. Defaults to ios/Frameworks relative
# to this script (ios/tools/).
#
# Manifest format (shoes-kernel CI job):
#   shoes_version=0.3.8
#   shoes_tag=v0.3.8
#   shoes_archive_sha256=<sha256 of pinned source tarball>
#   deployment_target=17.0
#   <sha256>  <path>          (shasum -a 256 output lines)
# Legacy manifests wrote shoes_commit=src-tarball-sha256:<hex>
# instead of shoes_archive_sha256 and used absolute paths for
# xcframework entries; both are accepted here, with the archive
# hash still required to equal the pin below. Non-xcframework
# hash entries (Cargo.lock, headers, build-tree libs) are not
# part of the downloaded artifact and are ignored; every file
# inside Shoes.xcframework must be listed and match, except
# _CodeSignature/CodeResources, which Xcode's ProcessXCFramework
# signing generates in place after download (locally derived
# signature metadata, not downloaded payload; it is reported
# when present and every other unlisted file still fails).
set -uo pipefail

PINNED_VERSION="0.3.8"
PINNED_TAG="v0.3.8"
PINNED_ARCHIVE_SHA256="253a428457731bbabfce80261a97d6f53b7d5ed7f959d62d831288e475461e19"

fail() {
  echo "::error::shoes kernel manifest verification failed: $*" >&2
  exit 1
}

sha256_of() {
  if command -v shasum >/dev/null 2>&1; then
    shasum -a 256 "$1" | awk '{print $1}'
  elif command -v sha256sum >/dev/null 2>&1; then
    sha256sum "$1" | awk '{print $1}'
  else
    fail "no shasum/sha256sum available to verify kernel hashes"
  fi
}

verify() {
  echo "shoes kernel manifest verification starting (dir=$1)"
  local dir="$1"
  local manifest="$dir/shoes-kernel-manifest.txt"
  local xcf="$dir/Shoes.xcframework"
  [ -f "$manifest" ] || fail "manifest missing: $manifest"
  [ -f "$xcf/Info.plist" ] || fail "Shoes.xcframework/Info.plist missing under $dir"

  local version="" tag="" archive=""
  local listed actual_list
  listed="$(mktemp)" || fail "mktemp failed"
  actual_list="$(mktemp)" || fail "mktemp failed"

  local line hash path rel
  while IFS= read -r line || [ -n "$line" ]; do
    case "$line" in
      shoes_version=*) version="${line#shoes_version=}" ;;
      shoes_tag=*) tag="${line#shoes_tag=}" ;;
      shoes_archive_sha256=*) archive="${line#shoes_archive_sha256=}" ;;
      shoes_commit=src-tarball-sha256:*)
        archive="${line#shoes_commit=src-tarball-sha256:}" ;;
      shoes_commit=*) : ;; # legacy non-archive commit: not trusted
      deployment_target=*) : ;;
      "")
        ;;
      *)
        hash="$(printf '%s' "$line" | awk '{print $1}')"
        path="$(printf '%s' "$line" | awk '{$1=""; sub(/^ +/,""); print}')"
        path="${path#\*}"
        case "$hash" in
          *[!0-9a-fA-F]*|"")
            fail "manifest line is not key=value or sha256 entry: $line" ;;
        esac
        [ "${#hash}" -eq 64 ] || fail "manifest hash is not 64 hex: $line"
        case "$path" in
          *Shoes.xcframework/*)
            rel="Shoes.xcframework/${path##*Shoes.xcframework/}"
            printf '%s %s\n' "$rel" "$(printf '%s' "$hash" | tr 'A-F' 'a-f')" >>"$listed"
            ;;
          *)
            : ;; # build-tree/source entry, not in downloaded artifact
        esac
        ;;
    esac
  done <"$manifest"

  [ "$version" = "$PINNED_VERSION" ] \
    || fail "shoes_version '$version' != pinned $PINNED_VERSION"
  [ "$tag" = "$PINNED_TAG" ] \
    || fail "shoes_tag '$tag' != pinned $PINNED_TAG"
  [ "$archive" = "$PINNED_ARCHIVE_SHA256" ] \
    || fail "source archive sha256 '$archive' != pinned $PINNED_ARCHIVE_SHA256"

  [ -s "$listed" ] || fail "manifest lists no Shoes.xcframework files"
  local dup
  dup="$(awk '{print $1}' "$listed" | LC_ALL=C sort | uniq -d)"
  [ -z "$dup" ] || fail "manifest lists duplicate xcframework paths: $dup"

  # Real artifact slice libs: device ios-arm64/libshoes.a and
  # simulator ios-arm64_x86_64-simulator/libshoes-sim.a (the -sim
  # suffix comes from the lipo-merged simulator library name).
  # Require one static lib under a device slice dir and one under
  # a simulator slice dir; counting only */libshoes.a misses the
  # simulator slice and false-fails the genuine artifact.
  local slices device_slices sim_slices
  # String regexes, not /.../ literals: in a literal, the / inside
  # [^/] terminates the pattern in macOS BSD awk (nonterminated
  # character class), leaving the counts empty and false-failing.
  slices="$(awk '$1 ~ "^Shoes\\.xcframework/[^/]+/[^/]+\\.a$" {n++} END {print n+0}' "$listed")"
  device_slices="$(awk '$1 ~ "^Shoes\\.xcframework/ios-arm64/[^/]+\\.a$" {n++} END {print n+0}' "$listed")"
  sim_slices="$(awk '$1 ~ "^Shoes\\.xcframework/[^/]*-simulator/[^/]+\\.a$" {n++} END {print n+0}' "$listed")"
  { [ "$device_slices" -ge 1 ] && [ "$sim_slices" -ge 1 ]; } \
    || fail "manifest must list device+simulator slice static libs (device=$device_slices simulator=$sim_slices)"
  grep -q '^Shoes\.xcframework/Info\.plist ' "$listed" \
    || fail "manifest does not list Shoes.xcframework/Info.plist"

  # Every listed file must exist with a matching hash.
  while read -r rel hash; do
    [ -f "$dir/$rel" ] || fail "listed kernel file missing after download: $rel"
    local actual
    actual="$(sha256_of "$dir/$rel")"
    [ "$actual" = "$hash" ] \
      || fail "kernel hash mismatch for $rel (manifest $hash, downloaded $actual); refusing to link"
    echo "shoes kernel hash ok: $rel"
  done <"$listed"

  # Every downloaded file must be listed (no unlisted payload),
  # except Xcode-generated signature metadata (see header).
  (cd "$dir" && find Shoes.xcframework -type f | LC_ALL=C sort) >"$actual_list"
  if grep -qx 'Shoes.xcframework/_CodeSignature/CodeResources' "$actual_list"; then
    echo "shoes kernel note: Xcode-generated _CodeSignature/CodeResources present (not downloaded payload)"
    grep -vx 'Shoes.xcframework/_CodeSignature/CodeResources' "$actual_list" >"$actual_list.tmp" \
      && mv "$actual_list.tmp" "$actual_list"
  fi
  local unlisted
  unlisted="$(LC_ALL=C comm -23 "$actual_list" <(awk '{print $1}' "$listed" | LC_ALL=C sort))"
  [ -z "$unlisted" ] \
    || fail "downloaded xcframework contains files not in manifest: $unlisted"
  local file_count
  file_count="$(wc -l <"$listed" | tr -d ' ')"
  rm -f "$listed" "$actual_list"

  echo "shoes kernel manifest verified: version=$version tag=$tag archive_sha256=$archive slices=$slices files=$file_count"
}

self_test() {
  local root
  root="$(mktemp -d)" || fail "mktemp -d failed"
  # shellcheck disable=SC2064
  trap "rm -rf '$root'" EXIT
  local dir="$root/Frameworks"
  mkdir -p "$dir/Shoes.xcframework/ios-arm64/Headers" \
    "$dir/Shoes.xcframework/ios-arm64_x86_64-simulator/Headers"
  printf 'plist' >"$dir/Shoes.xcframework/Info.plist"
  printf 'device-lib' >"$dir/Shoes.xcframework/ios-arm64/libshoes.a"
  printf 'sim-lib' >"$dir/Shoes.xcframework/ios-arm64_x86_64-simulator/libshoes-sim.a"
  printf 'header' >"$dir/Shoes.xcframework/ios-arm64/Headers/shoes.h"
  printf 'header' >"$dir/Shoes.xcframework/ios-arm64_x86_64-simulator/Headers/shoes.h"
  printf 'modulemap' >"$dir/Shoes.xcframework/ios-arm64/Headers/module.modulemap"
  printf 'modulemap' >"$dir/Shoes.xcframework/ios-arm64_x86_64-simulator/Headers/module.modulemap"

  write_manifest() {
    {
      echo "shoes_version=$PINNED_VERSION"
      echo "shoes_tag=$PINNED_TAG"
      echo "shoes_archive_sha256=$PINNED_ARCHIVE_SHA256"
      echo "deployment_target=17.0"
      (cd "$dir" && find Shoes.xcframework -type f | sort | while read -r f; do
        printf '%s  %s\n' "$(sha256_of "$f")" "$f"
      done)
    } >"$dir/shoes-kernel-manifest.txt"
  }

  expect_fail() {
    local label="$1"
    if (verify "$dir") >/dev/null 2>&1; then
      echo "::error::self-test: $label unexpectedly passed verification" >&2
      exit 1
    fi
    echo "self-test ok (rejected): $label"
  }

  write_manifest
  verify "$dir" >/dev/null || fail "self-test: intact artifact must verify"
  echo "self-test ok (accepted): intact artifact"

  printf 'tampered' >>"$dir/Shoes.xcframework/ios-arm64/libshoes.a"
  expect_fail "tampered libshoes.a hash mismatch"
  printf 'device-lib' >"$dir/Shoes.xcframework/ios-arm64/libshoes.a"

  mv "$dir/Shoes.xcframework/ios-arm64_x86_64-simulator/libshoes-sim.a" "$root/sim.bak"
  expect_fail "missing simulator slice file"
  mv "$root/sim.bak" "$dir/Shoes.xcframework/ios-arm64_x86_64-simulator/libshoes-sim.a"

  mkdir -p "$dir/Shoes.xcframework/_CodeSignature"
  printf 'sig' >"$dir/Shoes.xcframework/_CodeSignature/CodeResources"
  verify "$dir" >/dev/null \
    || fail "self-test: Xcode-generated CodeResources must not false-fail"
  echo "self-test ok (accepted): Xcode-generated _CodeSignature/CodeResources"
  rm -rf "$dir/Shoes.xcframework/_CodeSignature"

  printf 'extra' >"$dir/Shoes.xcframework/ios-arm64/extra.bin"
  expect_fail "unlisted extra file in xcframework"
  rm "$dir/Shoes.xcframework/ios-arm64/extra.bin"

  sed -i.bak "s/shoes_archive_sha256=.*/shoes_archive_sha256=$(printf '0%.0s' $(seq 64))/" \
    "$dir/shoes-kernel-manifest.txt"
  expect_fail "wrong pinned archive sha256"

  # Legacy manifest shape (absolute paths + shoes_commit form).
  {
    echo "shoes_version=$PINNED_VERSION"
    echo "shoes_tag=$PINNED_TAG"
    echo "shoes_commit=src-tarball-sha256:$PINNED_ARCHIVE_SHA256"
    echo "deployment_target=17.0"
    printf '%s  Cargo.lock\n' "$(printf 'a%.0s' $(seq 64))"
    (cd "$dir" && find Shoes.xcframework -type f | sort | while read -r f; do
      printf '%s  %s/%s\n' "$(sha256_of "$f")" "$dir" "$f"
    done)
  } >"$dir/shoes-kernel-manifest.txt"
  verify "$dir" >/dev/null || fail "self-test: legacy manifest must verify"
  echo "self-test ok (accepted): legacy manifest shape"
  echo "shoes kernel manifest self-test passed"
}

case "${1:-}" in
  --self-test)
    self_test
    ;;
  *)
    if [ $# -ge 1 ]; then
      verify "$1"
    else
      script_dir="$(cd "$(dirname "$0")" && pwd)"
      verify "$script_dir/../Frameworks"
    fi
    ;;
esac

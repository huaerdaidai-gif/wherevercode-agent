#!/usr/bin/env bash
# Provision the shoes VLESS+REALITY+Vision core for the Android gateway (B2).
#
# Downloads the pinned upstream release tarball (cfal/shoes, MIT), verifies
# its SHA-256 against the pin below (which matches upstream SHA256SUMS for
# v0.3.8), and installs the statically linked aarch64 musl binary as
# app/src/main/jniLibs/arm64-v8a/libshoes.so so the APK ships it and
# AgentService can exec it from nativeLibraryDir (same jniLibs exec pattern
# as libnode.so). Static musl = no DT_NEEDED / no bionic dependency, so the
# binary runs on Android arm64 as-is; verified ELF64 AArch64, no interp.
#
# Nothing here is committed to the repo: the binary is ~28 MB and is
# provisioned by CI / maintainers on every APK build. .gitignore excludes
# jniLibs. License/notices: THIRD_PARTY_NOTICES/shoes-0.3.8/ in this repo;
# the tarball also carries LICENSE + THIRD_PARTY_NOTICES.md + licenses/,
# whose presence this script checks before installing.
#
# To update: bump VERSION + TARBALL_SHA256 together from the upstream
# release SHA256SUMS, and refresh THIRD_PARTY_NOTICES/shoes-<version>/.
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ANDROID_DIR="$(dirname "$SCRIPT_DIR")"
JNILIBS="$ANDROID_DIR/app/src/main/jniLibs/arm64-v8a"
STAGE="$(mktemp -d)"
trap 'rm -rf "$STAGE"' EXIT

VERSION="0.3.8"
ASSET="shoes-aarch64-unknown-linux-musl.tar.gz"
URL="https://github.com/cfal/shoes/releases/download/v${VERSION}/${ASSET}"
# Upstream SHA256SUMS (v0.3.8) entry for $ASSET.
TARBALL_SHA256="e394e1f447102935a286ab8616970f762a9cd53ee816033e0e151cb7788aca55"

echo "== download shoes v$VERSION ($ASSET)"
curl -fSL --retry 3 -o "$STAGE/$ASSET" "$URL"

echo "== verify tarball sha256"
echo "$TARBALL_SHA256  $STAGE/$ASSET" | sha256sum -c -

echo "== extract + check notices bundle present"
mkdir -p "$STAGE/pkg"
tar xzf "$STAGE/$ASSET" -C "$STAGE/pkg"
for f in shoes LICENSE THIRD_PARTY_NOTICES.md licenses/musl-1.2.5.txt licenses/MPL-2.0.txt; do
  [ -f "$STAGE/pkg/$f" ] || { echo "MISSING in tarball: $f"; exit 1; }
done

echo "== verify ELF: ELF64 AArch64, statically linked (no PT_INTERP)"
python3 - "$STAGE/pkg/shoes" <<'PYEOF'
import struct, sys
data = open(sys.argv[1], "rb").read(4096)
assert data[:4] == b"\x7fELF", "not ELF"
assert data[4] == 2, "not ELF64"
assert data[5] == 1, "not little-endian"
machine = struct.unpack_from("<H", data, 18)[0]
assert machine == 0xB7, f"not AArch64 (e_machine={machine:#x})"
phoff = struct.unpack_from("<Q", data, 32)[0]
phentsize, phnum = struct.unpack_from("<HH", data, 54)
full = open(sys.argv[1], "rb").read()
for i in range(phnum):
    p_type = struct.unpack_from("<I", full, phoff + i * phentsize)[0]
    assert p_type != 3, "PT_INTERP present: not statically linked"
print("ELF64 AArch64 static, no PT_INTERP: OK")
PYEOF

echo "== install jniLibs/arm64-v8a/libshoes.so"
mkdir -p "$JNILIBS"
cp "$STAGE/pkg/shoes" "$JNILIBS/libshoes.so"
chmod +x "$JNILIBS/libshoes.so"
ls -la "$JNILIBS/libshoes.so"
sha256sum "$JNILIBS/libshoes.so"
echo "shoes v$VERSION provisioned: libshoes.so (arm64-v8a, static musl)"

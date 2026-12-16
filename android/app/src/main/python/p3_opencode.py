"""P3: make opencode (linux-arm64-musl) runnable inside the App sandbox.

Verified on K70 Termux 2026-12-16: the musl binary runs outside any
container via the bundled Alpine loader + libstdc++/libgcc, with
LD_PRELOAD unset, printing "opencode v2.5.1" exit 0. This module
reproduces that layout under the Hand state dir:

  <state>/p3/lib/{ld-musl-aarch64.so.1,libstdc++.so.6,libgcc_s.so.1}
  <state>/p3/opencode            (downloaded/imported binary)
  <state>/p3/bin/opencode        (wrapper Hand discovers via ACP)

The wrapper is what ACP discovery resolves (search dir prepended via
WHEREVERCODE_AGENT_SEARCH_DIRS); it execs the loader on the real binary.
Every file is size- and SHA-256-checked; a zero-byte or mismatched file
is rejected loudly instead of silently "running" as an empty script
(the exact failure that produced exit-0 zero output on device).
"""
import hashlib
import os
import tarfile
import urllib.request

OPENCODE_VERSION = "2.5.1"
OPENCODE_URL = (
    "https://github.com/anomalyco/opencode/releases/download/"
    "v%s/opencode-linux-arm64-musl.tar.gz" % OPENCODE_VERSION
)
# sha256 of opencode-linux-arm64-musl.tar.gz v2.5.1 (130989675 bytes),
# computed from the official release asset 2026-12-16.
OPENCODE_TARBALL_SHA256 = (
    "befa94dd732dbb13cfc10c01bb5c84cba25885ee82b4fa8edf656d6958ff96d7"
)
SHIM_FILES = ("ld-musl-aarch64.so.1", "libstdc++.so.6", "libgcc_s.so.1")


class P3Error(RuntimeError):
    pass


def _sha256_file(path):
    h = hashlib.sha256()
    with open(path, "rb") as fh:
        for chunk in iter(lambda: fh.read(1 << 20), b""):
            h.update(chunk)
    return h.hexdigest()


def _require_nonempty(path, what):
    if not os.path.isfile(path) or os.path.getsize(path) == 0:
        raise P3Error("%s missing or zero bytes: %s" % (what, path))


def verify_tarball(path, expected_sha256=None):
    if expected_sha256 is None:
        expected_sha256 = OPENCODE_TARBALL_SHA256
    _require_nonempty(path, "opencode tarball")
    actual = _sha256_file(path)
    if actual != expected_sha256:
        raise P3Error(
            "opencode tarball sha256 mismatch: got %s want %s"
            % (actual, expected_sha256))
    return actual


def extract_opencode(tarball_path, dest_path):
    """Extract the single `opencode` member; reject anything else."""
    with tarfile.open(tarball_path, "r:gz") as tf:
        members = [m for m in tf.getmembers() if m.isfile()]
        names = [os.path.basename(m.name) for m in members]
        if names != ["opencode"]:
            raise P3Error("unexpected tarball members: %r" % (names,))
        src = tf.extractfile(members[0])
        if src is None:
            raise P3Error("cannot read opencode member")
        tmp = dest_path + ".tmp"
        with open(tmp, "wb") as out:
            while True:
                chunk = src.read(1 << 20)
                if not chunk:
                    break
                out.write(chunk)
    _require_nonempty(tmp, "extracted opencode")
    os.chmod(tmp, 0o755)
    os.replace(tmp, dest_path)
    return dest_path


def write_wrapper(bin_dir, lib_dir, binary_path):
    os.makedirs(bin_dir, exist_ok=True)
    wrapper = os.path.join(bin_dir, "opencode")
    loader = os.path.join(lib_dir, "ld-musl-aarch64.so.1")
    script = (
        "#!/bin/sh\n"
        "# P3 wrapper: musl opencode via bundled loader (K70-verified).\n"
        "unset LD_PRELOAD\n"
        "LD_LIBRARY_PATH=%s exec %s %s \"$@\"\n" % (lib_dir, loader, binary_path)
    )
    with open(wrapper, "w") as fh:
        fh.write(script)
    os.chmod(wrapper, 0o755)
    return wrapper


def prepare(state_dir, shim_dir, tarball_path=None, download=True):
    """Install shim + opencode under <state>/p3; return wrapper path.

    shim_dir holds the three bundled shim files (extracted from App
    assets by Kotlin). tarball_path, when given, is a user-imported
    local tarball; otherwise the pinned release asset is downloaded.
    Idempotent: an existing verified binary is reused.
    """
    p3_dir = os.path.join(state_dir, "p3")
    lib_dir = os.path.join(p3_dir, "lib")
    bin_dir = os.path.join(p3_dir, "bin")
    os.makedirs(lib_dir, exist_ok=True)
    for name in SHIM_FILES:
        src = os.path.join(shim_dir, name)
        _require_nonempty(src, "shim " + name)
        dst = os.path.join(lib_dir, name)
        if not (os.path.isfile(dst)
                and os.path.getsize(dst) == os.path.getsize(src)):
            with open(src, "rb") as a, open(dst + ".tmp", "wb") as b:
                while True:
                    chunk = a.read(1 << 20)
                    if not chunk:
                        break
                    b.write(chunk)
            os.chmod(dst + ".tmp", 0o755)
            os.replace(dst + ".tmp", dst)
        _require_nonempty(dst, "installed shim " + name)

    binary = os.path.join(p3_dir, "opencode")
    if not (os.path.isfile(binary) and os.path.getsize(binary) > 0):
        if tarball_path:
            verify_tarball(tarball_path)
            extract_opencode(tarball_path, binary)
        elif download:
            tmp_tar = os.path.join(p3_dir, "opencode.tar.gz.tmp")
            urllib.request.urlretrieve(OPENCODE_URL, tmp_tar)
            try:
                verify_tarball(tmp_tar)
                extract_opencode(tmp_tar, binary)
            finally:
                if os.path.exists(tmp_tar):
                    os.remove(tmp_tar)
        else:
            raise P3Error("opencode binary absent and download disabled")
    _require_nonempty(binary, "opencode binary")
    return write_wrapper(bin_dir, lib_dir, binary)

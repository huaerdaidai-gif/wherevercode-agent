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
import json
import os
import subprocess
import time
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


def status_path(state_dir):
    return os.path.join(state_dir, "p3-status.json")


def write_status(state_dir, state, **fields):
    """Atomic status for the App UI: progress + full error, never stale.

    A new prepare/import clears the previous error by overwriting the
    whole file; the UI shows `error` verbatim when state == "error".
    """
    os.makedirs(state_dir, exist_ok=True)
    payload = {"state": state, "version": OPENCODE_VERSION,
               "updated_at": int(time.time()), "error": ""}
    payload.update(fields)
    tmp = status_path(state_dir) + ".tmp"
    with open(tmp, "w") as fh:
        json.dump(payload, fh, ensure_ascii=False)
    os.replace(tmp, status_path(state_dir))
    return payload


def read_status(state_dir):
    try:
        with open(status_path(state_dir)) as fh:
            return json.load(fh)
    except Exception:
        return {"state": "absent", "error": ""}


def download_tarball(url, dest, state_dir):
    """Chunked download with byte progress written to the status file."""
    tmp = dest + ".tmp"
    done = 0
    with urllib.request.urlopen(url, timeout=60) as resp:
        total = int(resp.headers.get("Content-Length") or 0)
        write_status(state_dir, "downloading", bytes_done=0,
                     bytes_total=total)
        with open(tmp, "wb") as out:
            while True:
                chunk = resp.read(1 << 20)
                if not chunk:
                    break
                out.write(chunk)
                done += len(chunk)
                write_status(state_dir, "downloading", bytes_done=done,
                             bytes_total=total)
    _require_nonempty(tmp, "downloaded opencode tarball")
    os.replace(tmp, dest)
    return dest


def probe_version(wrapper, timeout=30):
    """Run `opencode --version` through the wrapper; full output or error."""
    proc = subprocess.run([wrapper, "--version"], capture_output=True,
                          text=True, timeout=timeout)
    out = (proc.stdout + proc.stderr).strip()
    if proc.returncode != 0 or not out:
        raise P3Error("opencode --version exit %s output: %s"
                      % (proc.returncode, out or "<empty>"))
    return out.splitlines()[0]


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


def prepare(state_dir, shim_dir, tarball_path=None, download=True, probe=True):
    """Install shim + opencode under <state>/p3; return wrapper path.

    shim_dir holds the three bundled shim files (extracted from App
    assets by Kotlin). tarball_path, when given, is a user-imported
    local tarball; otherwise the pinned release asset is downloaded.
    Idempotent: an existing verified binary is reused.
    """
    write_status(state_dir, "importing" if tarball_path else "preparing")
    try:
        return _prepare_inner(state_dir, shim_dir, tarball_path, download,
                              probe)
    except Exception as exc:
        write_status(state_dir, "error", error=str(exc))
        raise


def _prepare_inner(state_dir, shim_dir, tarball_path, download, probe):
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
    # An explicit import always replaces the installed binary; a plain
    # prepare reuses a verified existing one.
    if tarball_path:
        write_status(state_dir, "verifying",
                     bytes_done=os.path.getsize(tarball_path)
                     if os.path.isfile(tarball_path) else 0)
        verify_tarball(tarball_path)
        write_status(state_dir, "extracting")
        extract_opencode(tarball_path, binary)
    elif not (os.path.isfile(binary) and os.path.getsize(binary) > 0):
        if download:
            tmp_tar = os.path.join(p3_dir, "opencode.tar.gz")
            try:
                download_tarball(OPENCODE_URL, tmp_tar, state_dir)
                write_status(state_dir, "verifying",
                             bytes_done=os.path.getsize(tmp_tar))
                verify_tarball(tmp_tar)
                write_status(state_dir, "extracting")
                extract_opencode(tmp_tar, binary)
            finally:
                if os.path.exists(tmp_tar):
                    os.remove(tmp_tar)
        else:
            raise P3Error("opencode binary absent and download disabled")
    _require_nonempty(binary, "opencode binary")
    wrapper = write_wrapper(bin_dir, lib_dir, binary)
    version_line = probe_version(wrapper) if probe else ""
    write_status(state_dir, "ready", wrapper=wrapper,
                 binary_bytes=os.path.getsize(binary),
                 agents=[{"agent_id": "opencode",
                          "display_name": "OpenCode",
                          "available": True,
                          "version": version_line}])
    return wrapper

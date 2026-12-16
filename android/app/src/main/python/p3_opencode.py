"""P3: make opencode (linux-arm64-musl) runnable inside the App sandbox.

Verified on K70 Termux 2026-12-16: the musl binary runs outside any
container via the bundled Alpine loader + libstdc++/libgcc, with
LD_PRELOAD unset, printing "opencode v2.5.1" exit 0. This module
reproduces that layout under the Hand state dir:

  <state>/p3/lib/{ld-musl-aarch64.so.1,libstdc++.so.6,libgcc_s.so.1,
                  execshim.so}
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
SHIM_FILES = ("ld-musl-aarch64.so.1", "libstdc++.so.6", "libgcc_s.so.1",
              "execshim.so")
# Pinned sha256 of the three bundled shim assets (computed 2026-12-16).
# Verified on every start; a corrupt installed copy is restored from
# the asset-extracted shim dir, never trusted by size alone.
SHIM_SHA256 = {
    "ld-musl-aarch64.so.1":
        "44647d7cfa8cceb2ed06ff43b8bcde6c2e6a960ae4d1ca25f010d5b4f4bfe870",
    "libstdc++.so.6":
        "b626ff6f60950cddabc0c71ee4c92fb09a15f6874802fd37f4515696752dbfb9",
    "libgcc_s.so.1":
        "69c45f16064b7b61b9a3d64c37395d13368a8fe719745d49e9508ec650fea971",
    # execshim.so: LD_PRELOAD spawn-rewrite shim (source:
    # android/p3-execshim/execshim.c). Without it opencode's ACP
    # private server spawn is [loader, "serve", ...] because
    # process.execPath is the musl loader, and the server exits
    # before reporting readiness (310/311 on K70).
    "execshim.so":
        "c5fe2bab2a689ec789d87e8f16960e86bb7beca33a34da68a12a27544052d8bc",
}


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


def probe_version(wrapper, timeout=30, env=None, cwd=None):
    """Run `opencode --version` through the wrapper; full output or error."""
    proc = subprocess.run([wrapper, "--version"], capture_output=True,
                          text=True, timeout=timeout, env=env, cwd=cwd)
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


def _verify_shim(path, name):
    _require_nonempty(path, "shim " + name)
    actual = _sha256_file(path)
    if actual != SHIM_SHA256[name]:
        raise P3Error("shim %s sha256 mismatch: got %s want %s"
                      % (name, actual, SHIM_SHA256[name]))


def install_shims(shim_dir, lib_dir):
    """Verify pinned shim hashes; restore corrupt/missing from assets.

    Source (asset-extracted) and installed copies are both hash-checked
    on every start. Restore goes temp-write -> verify -> atomic replace.
    """
    os.makedirs(lib_dir, exist_ok=True)
    for name in SHIM_FILES:
        src = os.path.join(shim_dir, name)
        _verify_shim(src, name)
        dst = os.path.join(lib_dir, name)
        try:
            _verify_shim(dst, name)
            continue
        except Exception:
            pass  # missing/corrupt installed copy: restore below
        tmp = dst + ".tmp"
        with open(src, "rb") as a, open(tmp, "wb") as b:
            while True:
                chunk = a.read(1 << 20)
                if not chunk:
                    break
                b.write(chunk)
        os.chmod(tmp, 0o755)
        _verify_shim(tmp, name)
        os.replace(tmp, dst)


def ensure_sandbox_env(env, state_dir):
    """Writable sandbox env for opencode (Bun) inside the App.

    Termux provided TMPDIR/XDG_*/HOME config; the App sandbox provides
    none: HOME was the state dir but TMPDIR/XDG were unset, so opencode
    fell back to /tmp and ~/.config paths it cannot create on Android
    and `acp` exited rc=1 with stdout closed (--version still worked,
    it touches no dirs). Pin every writable dir under <state>/p3,
    create them, and seed a minimal config if absent (never overwrite
    a user config). Returns a new dict; caller env is not mutated."""
    env = dict(env or {})
    p3_dir = os.path.join(state_dir, "p3")
    env["HOME"] = state_dir
    env["TMPDIR"] = os.path.join(p3_dir, "tmp")
    env["XDG_CONFIG_HOME"] = os.path.join(p3_dir, "xdg", "config")
    env["XDG_DATA_HOME"] = os.path.join(p3_dir, "xdg", "data")
    env["XDG_CACHE_HOME"] = os.path.join(p3_dir, "xdg", "cache")
    env["XDG_STATE_HOME"] = os.path.join(p3_dir, "xdg", "state")
    env.setdefault("LANG", "C.UTF-8")
    # Shell for the Agent's own tool calls: App process PATH may lack
    # /system/bin, so `sh`/coreutils lookup fails inside opencode.
    bin_dir = os.path.join(p3_dir, "bin")
    parts = [bin_dir, "/system/bin", "/system/xbin"] + \
        [x for x in env.get("PATH", "").split(os.pathsep) if x]
    env["PATH"] = os.pathsep.join(dict.fromkeys(parts))
    env["SHELL"] = "/system/bin/sh"
    env.setdefault("OPENCODE_PRINT_LOGS", "1")
    for key in ("TMPDIR", "XDG_CONFIG_HOME", "XDG_DATA_HOME",
                "XDG_CACHE_HOME", "XDG_STATE_HOME"):
        os.makedirs(env[key], exist_ok=True)
    cfg_dir = os.path.join(env["XDG_CONFIG_HOME"], "opencode")
    os.makedirs(cfg_dir, exist_ok=True)
    cfg = os.path.join(cfg_dir, "opencode.json")
    if not os.path.exists(cfg):
        with open(cfg, "w") as fh:
            fh.write("{}\n")
    return env


def probe_acp(wrapper, timeout=30, env=None, cwd=None):
    """Real ACP initialize handshake; raises with reason on failure.

    `available` may only be reported when this succeeds -- a binary
    that prints --version but cannot speak ACP is not dispatchable.
    """
    try:
        from acp_client import probe_acp_initialize
    except ImportError:
        from server.acp_client import probe_acp_initialize  # noqa
    result = probe_acp_initialize([wrapper, "acp"], timeout=timeout,
                                  env=env, cwd=cwd)
    if not isinstance(result, dict) or result.get("protocolVersion") is None:
        raise P3Error("ACP initialize returned no protocolVersion: %r"
                      % (result,))
    return result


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
    p3_dir = os.path.dirname(lib_dir)
    script = (
        "#!/bin/sh\n"
        "# P3 wrapper: musl opencode via bundled loader (K70-verified).\n"
        "# Pin writable dirs under p3/: App sandbox has no usable /tmp\n"
        "# or XDG dirs; without these `acp` exits rc=1 (309 on K70).\n"
        "# LD_PRELOAD=execshim.so rewrites opencode's private-server\n"
        "# re-exec ([loader, serve] -> [loader, opencode, serve]);\n"
        "# execPath is the loader, so without it ACP standalone\n"
        "# exits before readiness (310/311). It replaces any\n"
        "# inherited preload and unsets itself for tool children.\n"
        "TMPDIR='%s/tmp' XDG_CONFIG_HOME='%s/xdg/config' "
        "XDG_DATA_HOME='%s/xdg/data' XDG_CACHE_HOME='%s/xdg/cache' "
        "XDG_STATE_HOME='%s/xdg/state' "
        "PATH='%s/bin:/system/bin:/system/xbin:'\"$PATH\" "
        "SHELL=/system/bin/sh "
        "OPENCODE_PRINT_LOGS=1 LD_LIBRARY_PATH=%s "
        "OPENCODE_BIN=%s P3_LOADER=%s P3_EXECSHIM=%s/execshim.so "
        "LD_PRELOAD=%s/execshim.so "
        "exec %s --argv0 %s %s \"$@\"\n"
        % (p3_dir, p3_dir, p3_dir, p3_dir, p3_dir, p3_dir,
           lib_dir, binary_path, loader, lib_dir, lib_dir,
           loader, binary_path, binary_path)
    )
    with open(wrapper, "w") as fh:
        fh.write(script)
    os.chmod(wrapper, 0o755)
    return wrapper


def prepare(state_dir, shim_dir, tarball_path=None, download=True, probe=True, acp_probe=None, env=None, cwd=None):
    """Install shim + opencode under <state>/p3; return wrapper path.

    shim_dir holds the three bundled shim files (extracted from App
    assets by Kotlin). tarball_path, when given, is a user-imported
    local tarball; otherwise the pinned release asset is downloaded.
    Idempotent: an existing verified binary is reused.
    """
    write_status(state_dir, "importing" if tarball_path else "preparing")
    try:
        return _prepare_inner(state_dir, shim_dir, tarball_path, download,
                              probe, acp_probe, env=env, cwd=cwd)
    except Exception as exc:
        write_status(state_dir, "error", error=str(exc))
        raise


def _prepare_inner(state_dir, shim_dir, tarball_path, download, probe, acp_probe=None, env=None, cwd=None):
    p3_dir = os.path.join(state_dir, "p3")
    lib_dir = os.path.join(p3_dir, "lib")
    bin_dir = os.path.join(p3_dir, "bin")
    install_shims(shim_dir, lib_dir)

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
    # Probe with the final dispatch env/cwd (hand_host sets PATH,
    # search-dirs and HOME before prepare); defaults mirror dispatch
    # inheritance from os.environ with the state dir as cwd/HOME.
    env = ensure_sandbox_env(env if env is not None else os.environ,
                             state_dir)
    if cwd is None:
        cwd = state_dir
    version_line = probe_version(wrapper, env=env, cwd=cwd) if probe else ""
    # Installer truth: installed/executable/version_verified only.
    # `available` (dispatchable) requires a real ACP initialize probe.
    agent = {"agent_id": "opencode", "display_name": "OpenCode",
             "installed": True, "executable": os.access(wrapper, os.X_OK),
             "version_verified": bool(version_line),
             "version": version_line, "available": False,
             "acp_error": ""}
    if probe:
        # Independent ACP handshake evidence: every probe (success or
        # failure) leaves a full log the doctor/UI can show verbatim.
        log_path = os.path.join(p3_dir, "acp-probe.log")
        agent["acp_probe_log"] = log_path
        try:
            result = (acp_probe or probe_acp)(wrapper, env=env, cwd=cwd)
            agent["available"] = True
            agent["acp_protocol_version"] = (
                result.get("protocolVersion")
                if isinstance(result, dict) else None)
            with open(log_path, "w") as fh:
                fh.write("time=%s\ncommand=%s acp\nresult=ok\n"
                         "protocolVersion=%r\nresponse=%r\n"
                         % (time.strftime("%Y-%m-%dT%H:%M:%S%z"), wrapper,
                            agent["acp_protocol_version"], result))
        except Exception as exc:  # noqa: BLE001 - reason shown in UI
            stderr = getattr(exc, "stderr", "") or ""
            agent["acp_error"] = "ACP initialize failed: %s" % exc
            if stderr.strip() and stderr.strip() not in agent["acp_error"]:
                agent["acp_error"] += "\nstderr: " + stderr.strip()
            try:
                with open(log_path, "w") as fh:
                    fh.write("time=%s\ncommand=%s acp\nresult=failed\n"
                             "error=%s\nstderr:\n%s\n"
                             % (time.strftime("%Y-%m-%dT%H:%M:%S%z"),
                                wrapper, exc, stderr))
            except OSError:
                pass
    write_status(state_dir, "ready", wrapper=wrapper,
                 binary_bytes=os.path.getsize(binary), agents=[agent],
                 error=agent["acp_error"])
    return wrapper

#!/usr/bin/env python3
"""P3 opencode sandbox install: hash/size gates + wrapper layout."""
import hashlib
import io
import os
import sys
import tarfile
import tempfile
import unittest

sys.path.insert(
    0, os.path.join(os.path.dirname(os.path.dirname(os.path.abspath(__file__))),
                    "android", "app", "src", "main", "python"))
try:
    import p3_opencode as p3  # noqa: E402
except ImportError:
    # The embedded-Python p3_opencode module was replaced by the
    # Kotlin P3Native port; legacy classes below skip, and the
    # contract tests at the end pin the Kotlin hosting surface.
    p3 = None

_REPO = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
_LEGACY_SKIP = unittest.skipIf(
    p3 is None, "p3_opencode.py replaced by Kotlin P3Native")


def _make_tarball(path, members):
    with tarfile.open(path, "w:gz") as tf:
        for name, data in members.items():
            info = tarfile.TarInfo(name)
            info.size = len(data)
            tf.addfile(info, io.BytesIO(data))
    return hashlib.sha256(open(path, "rb").read()).hexdigest()


@_LEGACY_SKIP
class P3OpencodeTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.shim = os.path.join(self.tmp.name, "shim")
        os.makedirs(self.shim)
        self._orig_shim_sha = dict(p3.SHIM_SHA256)
        for name in p3.SHIM_FILES:
            data = b"\x7fELF" + name.encode()
            with open(os.path.join(self.shim, name), "wb") as fh:
                fh.write(data)
            p3.SHIM_SHA256[name] = hashlib.sha256(data).hexdigest()

    def tearDown(self):
        p3.SHIM_SHA256.clear(); p3.SHIM_SHA256.update(self._orig_shim_sha)
        self.tmp.cleanup()

    def test_prepare_imports_tarball_and_writes_wrapper(self):
        tar = os.path.join(self.tmp.name, "oc.tar.gz")
        digest = _make_tarball(tar, {"opencode": b"\x7fELFfake-binary"})
        orig = p3.OPENCODE_TARBALL_SHA256
        p3.OPENCODE_TARBALL_SHA256 = digest
        try:
            wrapper = p3.prepare(self.tmp.name, self.shim, tarball_path=tar, probe=False)
        finally:
            p3.OPENCODE_TARBALL_SHA256 = orig
        self.assertTrue(os.access(wrapper, os.X_OK))
        body = open(wrapper).read()
        # ACP private-server re-exec shim must be preloaded, with
        # the env contract execshim.c reads.
        self.assertIn("LD_PRELOAD=", body)
        self.assertIn("execshim.so", body)
        self.assertIn("OPENCODE_BIN=", body)
        self.assertIn("P3_LOADER=", body)
        self.assertIn("P3_EXECSHIM=", body)
        self.assertNotIn("unset LD_PRELOAD", body)
        self.assertIn("ld-musl-aarch64.so.1", body)
        self.assertIn("LD_LIBRARY_PATH=", body)
        binary = os.path.join(self.tmp.name, "p3", "opencode")
        self.assertGreater(os.path.getsize(binary), 0)
        for name in p3.SHIM_FILES:
            self.assertGreater(
                os.path.getsize(os.path.join(self.tmp.name, "p3", "lib", name)), 0)

    def test_sha_mismatch_rejected(self):
        tar = os.path.join(self.tmp.name, "oc.tar.gz")
        _make_tarball(tar, {"opencode": b"x"})
        with self.assertRaises(p3.P3Error):
            p3.prepare(self.tmp.name, self.shim, tarball_path=tar)

    def test_zero_byte_shim_rejected(self):
        open(os.path.join(self.shim, "libgcc_s.so.1"), "wb").close()
        with self.assertRaises(p3.P3Error):
            p3.prepare(self.tmp.name, self.shim, download=False)

    def test_status_ready_and_error_full(self):
        tar = os.path.join(self.tmp.name, "oc.tar.gz")
        digest = _make_tarball(tar, {"opencode": b"\x7fELFfake"})
        orig = p3.OPENCODE_TARBALL_SHA256
        p3.OPENCODE_TARBALL_SHA256 = digest
        try:
            p3.prepare(self.tmp.name, self.shim, tarball_path=tar, probe=False)
        finally:
            p3.OPENCODE_TARBALL_SHA256 = orig
        st = p3.read_status(self.tmp.name)
        self.assertEqual(st["state"], "ready")
        self.assertEqual(st["agents"][0]["agent_id"], "opencode")
        # probe=False: installer truth only, never available.
        self.assertTrue(st["agents"][0]["installed"])
        self.assertFalse(st["agents"][0]["available"])
        self.assertGreater(st["binary_bytes"], 0)
        # A later failure overwrites with the full error, no stale ready.
        bad = os.path.join(self.tmp.name, "bad.tar.gz")
        _make_tarball(bad, {"opencode": b"y"})
        with self.assertRaises(p3.P3Error):
            p3.prepare(self.tmp.name, self.shim, tarball_path=bad, probe=False)
        st = p3.read_status(self.tmp.name)
        self.assertEqual(st["state"], "error")
        self.assertIn("sha256 mismatch", st["error"])

    def test_import_replaces_existing_binary(self):
        for payload in (b"\x7fELFv1", b"\x7fELFv2-longer"):
            tar = os.path.join(self.tmp.name, "oc.tar.gz")
            digest = _make_tarball(tar, {"opencode": payload})
            orig = p3.OPENCODE_TARBALL_SHA256
            p3.OPENCODE_TARBALL_SHA256 = digest
            try:
                p3.prepare(self.tmp.name, self.shim, tarball_path=tar,
                           probe=False)
            finally:
                p3.OPENCODE_TARBALL_SHA256 = orig
        binary = os.path.join(self.tmp.name, "p3", "opencode")
        self.assertEqual(open(binary, "rb").read(), b"\x7fELFv2-longer")

    def test_download_progress_status(self):
        import io as _io
        payload = b"x" * (2 << 20 + 5)

        class Resp(_io.BytesIO):
            headers = {"Content-Length": str(len(payload))}

            def __enter__(self):
                return self

            def __exit__(self, *a):
                return False

        orig = p3.urllib.request.urlopen
        p3.urllib.request.urlopen = lambda url, timeout=0: Resp(payload)
        try:
            dest = os.path.join(self.tmp.name, "dl.tar.gz")
            p3.download_tarball("https://example.invalid/x", dest,
                                self.tmp.name)
        finally:
            p3.urllib.request.urlopen = orig
        self.assertEqual(os.path.getsize(dest), len(payload))
        st = p3.read_status(self.tmp.name)
        self.assertEqual(st["state"], "downloading")
        self.assertEqual(st["bytes_done"], len(payload))
        self.assertEqual(st["bytes_total"], len(payload))

    def test_unexpected_members_rejected(self):
        tar = os.path.join(self.tmp.name, "oc.tar.gz")
        _make_tarball(tar, {"evil": b"x"})
        with self.assertRaises(p3.P3Error):
            p3.extract_opencode(tar, os.path.join(self.tmp.name, "out"))


if __name__ == "__main__":
    unittest.main()


@_LEGACY_SKIP
class P3AcpGateTest(P3OpencodeTest):
    def _prepare(self, acp_probe):
        tar = os.path.join(self.tmp.name, "oc.tar.gz")
        digest = _make_tarball(tar, {"opencode": b"\x7fELFfake"})
        orig = p3.OPENCODE_TARBALL_SHA256
        orig_probe = p3.probe_version
        p3.OPENCODE_TARBALL_SHA256 = digest
        p3.probe_version = lambda w, timeout=30, env=None, cwd=None: "opencode v2.5.1"
        try:
            p3.prepare(self.tmp.name, self.shim, tarball_path=tar,
                       acp_probe=acp_probe)
        finally:
            p3.OPENCODE_TARBALL_SHA256 = orig
            p3.probe_version = orig_probe
        return p3.read_status(self.tmp.name)

    def test_available_only_after_acp_initialize(self):
        st = self._prepare(lambda w, env=None, cwd=None: {"protocolVersion": 1})
        self.assertTrue(st["agents"][0]["available"])
        self.assertTrue(st["agents"][0]["version_verified"])

    def test_acp_probe_success_writes_evidence_log(self):
        st = self._prepare(lambda w, env=None, cwd=None:
                           {"protocolVersion": 1, "agentInfo": {"name": "oc"}})
        agent = st["agents"][0]
        self.assertEqual(agent["acp_protocol_version"], 1)
        log = open(agent["acp_probe_log"]).read()
        self.assertIn("result=ok", log)
        self.assertIn("protocolVersion=1", log)

    def test_acp_probe_failure_writes_evidence_log(self):
        class Boom(RuntimeError):
            stderr = "standalone server exited"
        def boom(w, env=None, cwd=None):
            raise Boom("handshake rc=1")
        st = self._prepare(boom)
        agent = st["agents"][0]
        log = open(agent["acp_probe_log"]).read()
        self.assertIn("result=failed", log)
        self.assertIn("standalone server exited", log)

    def test_acp_failure_not_available_reason_shown(self):
        def boom(w, env=None, cwd=None):
            raise RuntimeError("handshake timeout")
        st = self._prepare(boom)
        agent = st["agents"][0]
        self.assertFalse(agent["available"])
        self.assertTrue(agent["installed"])
        self.assertIn("handshake timeout", agent["acp_error"])
        self.assertIn("handshake timeout", st["error"])

    def test_corrupt_installed_shim_restored(self):
        lib = os.path.join(self.tmp.name, "p3", "lib")
        os.makedirs(lib)
        for name in p3.SHIM_FILES:
            with open(os.path.join(lib, name), "wb") as fh:
                fh.write(b"corrupt-same-ish")
        p3.install_shims(self.shim, lib)
        for name in p3.SHIM_FILES:
            self.assertEqual(
                hashlib.sha256(open(os.path.join(lib, name), "rb").read()).hexdigest(),
                p3.SHIM_SHA256[name])

    def test_corrupt_source_shim_rejected(self):
        with open(os.path.join(self.shim, "libgcc_s.so.1"), "wb") as fh:
            fh.write(b"tampered")
        with self.assertRaises(p3.P3Error):
            p3.install_shims(self.shim, os.path.join(self.tmp.name, "lib2"))


@_LEGACY_SKIP
class P3ProbeEnvTest(P3AcpGateTest):
    def test_probe_uses_final_dispatch_env_and_cwd(self):
        seen = {}
        def capture(w, env=None, cwd=None):
            seen["env"] = env; seen["cwd"] = cwd
            return {"protocolVersion": 1}
        tar = os.path.join(self.tmp.name, "oc.tar.gz")
        digest = _make_tarball(tar, {"opencode": b"\x7fELFfake"})
        orig = p3.OPENCODE_TARBALL_SHA256
        orig_probe = p3.probe_version
        p3.OPENCODE_TARBALL_SHA256 = digest
        p3.probe_version = lambda w, timeout=30, env=None, cwd=None: (
            seen.update(version_env=env, version_cwd=cwd) or "opencode v2.5.1")
        env = {"PATH": "/state/p3/bin:/usr/bin", "HOME": self.tmp.name,
               "WHEREVERCODE_AGENT_SEARCH_DIRS": "/state/p3/bin"}
        try:
            p3.prepare(self.tmp.name, self.shim, tarball_path=tar,
                       acp_probe=capture, env=env, cwd=self.tmp.name)
        finally:
            p3.OPENCODE_TARBALL_SHA256 = orig
            p3.probe_version = orig_probe
        for k, v in env.items():
            if k == "PATH":  # sandbox prepends p3/bin + /system/bin
                for part in v.split(os.pathsep):
                    self.assertIn(part, seen["env"][k].split(os.pathsep))
                self.assertIn("/system/bin",
                              seen["env"][k].split(os.pathsep))
            else:
                self.assertEqual(seen["env"][k], v)
        self.assertTrue(os.path.isdir(seen["env"]["TMPDIR"]))
        self.assertTrue(os.path.isdir(seen["env"]["XDG_CONFIG_HOME"]))
        self.assertEqual(seen["cwd"], self.tmp.name)
        self.assertEqual(seen["version_env"], seen["env"])
        self.assertEqual(seen["version_cwd"], self.tmp.name)


@_LEGACY_SKIP
class HandHostPrepareP3Test(unittest.TestCase):
    """308 regression: import while Hand thread alive must extract."""

    def test_prepare_p3_callable_while_server_thread_alive(self):
        import types
        import time
        calls = []
        hs = types.ModuleType("hand_server")
        hs.serve = lambda **k: time.sleep(3)
        p3mod = types.ModuleType("p3_opencode")
        p3mod.prepare = lambda *a, **k: calls.append(a) or "/wrapper"
        saved = {n: sys.modules.get(n) for n in ("hand_server", "p3_opencode", "hand_host")}
        sys.modules["hand_server"] = hs
        sys.modules["p3_opencode"] = p3mod
        sys.modules.pop("hand_host", None)
        try:
            import hand_host
            with tempfile.TemporaryDirectory() as d:
                imp = os.path.join(d, "p3-import.tar.gz")
                with open(imp, "wb") as fh:
                    fh.write(b"x")
                hand_host.start(d, "", "", "shim", imp)
                time.sleep(0.5)
                self.assertEqual(len(calls), 1)
                self.assertFalse(os.path.exists(imp))
                # Second import while thread alive: old code early-
                # returned in start() and never extracted.
                with open(imp, "wb") as fh:
                    fh.write(b"y")
                self.assertEqual(hand_host.prepare_p3(d, "shim", imp), "ready")
                self.assertEqual(len(calls), 2)
                self.assertFalse(os.path.exists(imp))
        finally:
            for n, v in saved.items():
                if v is None:
                    sys.modules.pop(n, None)
                else:
                    sys.modules[n] = v



@_LEGACY_SKIP
class P3SandboxEnvTest(P3AcpGateTest):
    """309: acp rc=1 in App sandbox (no TMPDIR/XDG), stderr hidden."""

    def test_ensure_sandbox_env_creates_dirs_and_config(self):
        env = p3.ensure_sandbox_env({"PATH": "/usr/bin"}, self.tmp.name)
        for key in ("TMPDIR", "XDG_CONFIG_HOME", "XDG_DATA_HOME",
                    "XDG_CACHE_HOME", "XDG_STATE_HOME"):
            self.assertTrue(os.path.isdir(env[key]), key)
            self.assertTrue(env[key].startswith(self.tmp.name), key)
        cfg = os.path.join(env["XDG_CONFIG_HOME"], "opencode",
                           "opencode.json")
        self.assertEqual(open(cfg).read().strip(), "{}")
        with open(cfg, "w") as fh:
            fh.write('{"model":"x"}')
        p3.ensure_sandbox_env({}, self.tmp.name)
        self.assertIn('"model"', open(cfg).read())

    def test_wrapper_pins_sandbox_dirs(self):
        st = self._prepare(lambda w, env=None, cwd=None:
                           {"protocolVersion": 1})
        body = open(st["wrapper"]).read()
        self.assertIn("TMPDIR=", body)
        self.assertIn("XDG_CONFIG_HOME=", body)
        self.assertIn("/system/bin", body)
        self.assertIn("SHELL=/system/bin/sh", body)

    def test_sandbox_env_has_shell_path(self):
        env = p3.ensure_sandbox_env({}, self.tmp.name)
        self.assertEqual(env["SHELL"], "/system/bin/sh")
        parts = env["PATH"].split(os.pathsep)
        self.assertIn("/system/bin", parts)
        self.assertTrue(parts[0].endswith(os.path.join("p3", "bin")))

    def test_acp_stderr_shown_in_status_error(self):
        class Boom(Exception):
            stderr = "mkdir /tmp/opencode: permission denied"
        def boom(w, env=None, cwd=None):
            raise Boom("ACP agent closed stdout unexpectedly (rc=1)")
        st = self._prepare(boom)
        self.assertIn("permission denied", st["error"])
        self.assertIn("permission denied", st["agents"][0]["acp_error"])

    def test_probe_initialize_captures_child_stderr(self):
        import acp_client
        script = os.path.join(self.tmp.name, "fake-acp.sh")
        with open(script, "w") as fh:
            fh.write("#!/bin/sh\necho 'fatal: no config dir' >&2\nexit 1\n")
        os.chmod(script, 0o755)
        with self.assertRaises(acp_client.AcpError) as ctx:
            acp_client.probe_acp_initialize([script], timeout=5)
        self.assertIn("rc=1", str(ctx.exception))
        self.assertIn("fatal: no config dir", str(ctx.exception))


class P3SandboxProbeContractTest(unittest.TestCase):
    """20261223 first step: diag/port/proxy-probe Kotlin contracts.

    Static source contracts only: they pin that the hosting layer
    carries the diagnostics, port allocation and default-off proxy
    probe. They do not prove sandbox opencode reaches the network;
    that is a real-device probe item (NOT_RUN here).
    """

    def _read(self, rel):
        with open(os.path.join(_REPO, rel), encoding="utf-8") as fh:
            return fh.read()

    def setUp(self):
        self.native = self._read(
            "android/app/src/main/java/wherevercode/agent/"
            "core/hand/P3Native.kt")
        self.shell = self._read(
            "android/app/src/main/java/wherevercode/agent/P3Shell.kt")

    def test_reserved_container_port_never_allocated(self):
        self.assertIn("RESERVED_CONTAINER_PORT = 49374", self.native)
        self.assertIn("SANDBOX_PORT_RANGE_START = 49375", self.native)
        self.assertIn("opencode-port.json", self.native)
        self.assertIn("identityProbe", self.native)
        self.assertIn("P3_OPENCODE_PORT", self.native)
        self.assertIn("P3_OPENCODE_PORT", self.shell)

    def test_proxy_probe_default_off_loopback_only(self):
        self.assertIn('PROXY_PROBE_ENV = "P3_PROXY_PROBE"', self.native)
        self.assertIn("probe_off_default", self.native)
        self.assertIn("proxy_url_not_loopback", self.native)
        self.assertIn("proxy_url_has_credentials", self.native)
        self.assertIn('"NO_PROXY" to', self.native.replace(
            'env["NO_PROXY"] =', '"NO_PROXY" to'))
        self.assertIn("applyProxyProbe", self.shell)

    def test_diag_log_and_process_tree_kill(self):
        self.assertIn("p3/diag.log", self.native)
        self.assertIn("status_transition", self.native)
        self.assertIn("app_pid_before", self.native)
        self.assertIn("killProcessTree", self.native)
        self.assertIn("killProcessTree", self.shell)
        self.assertIn("CappedText", self.native)
        self.assertIn("output truncated", self.native)
        self.assertIn("busyMessage", self.shell)
        self.assertIn("shell_timeout", self.shell)

    def test_execshim_dns_redirect_contract(self):
        # a0968d93 r2: musl/c-ares default to 127.0.0.1:53 and do
        # not consume P3_SANDBOX_DNS; the LD_PRELOAD shim must
        # rewrite UDP :53 to the forwarder and reply sources back.
        shim = self._read("android/p3-execshim/execshim.c")
        for sym in ("int connect(", "ssize_t sendto(", "ssize_t sendmsg(",
                    "ssize_t recvfrom(", "ssize_t recvmsg(",
                    "P3_SANDBOX_DNS", "dns_redirect_port"):
            self.assertIn(sym, shim)
        self.assertIn("sandbox-dns.endpoint", self.native)
        # Pinned hash in both Kotlin sites must match the shipped
        # asset, so a rebuilt shim cannot drift from its pin.
        asset = os.path.join(
            _REPO, "android/app/src/main/assets/p3/execshim.so")
        digest = hashlib.sha256(open(asset, "rb").read()).hexdigest()
        self.assertIn(digest, self.native)
        host = self._read(
            "android/app/src/main/java/wherevercode/agent/"
            "HandHostService.kt")
        self.assertIn(digest, host)

    def test_no_zero_host_binding_in_sandbox_hosting(self):
        # Sandbox serve must stay loopback; 0.0.0.0 exposure has no
        # requirement and must not creep into the hosting layer.
        self.assertNotIn("0.0.0.0", self.native)
        self.assertNotIn("0.0.0.0", self.shell)


if __name__ == "__main__":
    unittest.main()

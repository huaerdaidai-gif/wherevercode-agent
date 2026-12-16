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
import p3_opencode as p3  # noqa: E402


def _make_tarball(path, members):
    with tarfile.open(path, "w:gz") as tf:
        for name, data in members.items():
            info = tarfile.TarInfo(name)
            info.size = len(data)
            tf.addfile(info, io.BytesIO(data))
    return hashlib.sha256(open(path, "rb").read()).hexdigest()


class P3OpencodeTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.shim = os.path.join(self.tmp.name, "shim")
        os.makedirs(self.shim)
        for name in p3.SHIM_FILES:
            with open(os.path.join(self.shim, name), "wb") as fh:
                fh.write(b"\x7fELF" + name.encode())

    def tearDown(self):
        self.tmp.cleanup()

    def test_prepare_imports_tarball_and_writes_wrapper(self):
        tar = os.path.join(self.tmp.name, "oc.tar.gz")
        digest = _make_tarball(tar, {"opencode": b"\x7fELFfake-binary"})
        orig = p3.OPENCODE_TARBALL_SHA256
        p3.OPENCODE_TARBALL_SHA256 = digest
        try:
            wrapper = p3.prepare(self.tmp.name, self.shim, tarball_path=tar)
        finally:
            p3.OPENCODE_TARBALL_SHA256 = orig
        self.assertTrue(os.access(wrapper, os.X_OK))
        body = open(wrapper).read()
        self.assertIn("unset LD_PRELOAD", body)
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

    def test_unexpected_members_rejected(self):
        tar = os.path.join(self.tmp.name, "oc.tar.gz")
        _make_tarball(tar, {"evil": b"x"})
        with self.assertRaises(p3.P3Error):
            p3.extract_opencode(tar, os.path.join(self.tmp.name, "out"))


if __name__ == "__main__":
    unittest.main()

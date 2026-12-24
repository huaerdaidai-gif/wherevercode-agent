"""Tests for maintenance.py (log rotation, backup retention, dbus reap).

Run: python3 -m unittest test_maintenance -v   (from this directory)
"""
import importlib.util
import os
import tempfile
import time
import unittest
from pathlib import Path

_spec = importlib.util.spec_from_file_location(
    "maintenance", Path(__file__).resolve().parent / "maintenance.py")
maintenance = importlib.util.module_from_spec(_spec)
_spec.loader.exec_module(maintenance)

QUIET = lambda _message: None  # noqa: E731


def touch(path, content=b"x", age_seconds=0):
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_bytes(content)
    stamp = time.time() - age_seconds
    os.utime(path, (stamp, stamp))
    return path


class LogRotationTest(unittest.TestCase):
    def test_copytruncate_preserves_inode_and_shifts(self):
        with tempfile.TemporaryDirectory() as tmp:
            logs = Path(tmp) / "logs"
            log_file = touch(logs / "server.log", b"a" * 100)
            touch(logs / "server.log.1", b"old1")
            touch(logs / "server.log.2", b"old2")
            touch(logs / "server.log.3", b"old3")
            inode = log_file.stat().st_ino
            self.assertTrue(maintenance.rotate_logs(logs, 50, 3, True, QUIET))
            self.assertEqual(log_file.stat().st_ino, inode)
            self.assertEqual(log_file.read_bytes(), b"")
            self.assertEqual((logs / "server.log.1").read_bytes(), b"a" * 100)
            self.assertEqual((logs / "server.log.2").read_bytes(), b"old1")
            self.assertEqual((logs / "server.log.3").read_bytes(), b"old2")

    def test_small_log_and_dry_run_untouched(self):
        with tempfile.TemporaryDirectory() as tmp:
            logs = Path(tmp) / "logs"
            small = touch(logs / "watchdog.log", b"ok\n")
            big = touch(logs / "cloudflared.log", b"b" * 100)
            self.assertTrue(maintenance.rotate_logs(logs, 50, 3, False, QUIET))
            self.assertEqual(big.read_bytes(), b"b" * 100)
            self.assertFalse((logs / "cloudflared.log.1").exists())
            self.assertTrue(maintenance.rotate_logs(logs, 50, 3, True, QUIET))
            self.assertEqual(small.read_bytes(), b"ok\n")


class BackupRetentionTest(unittest.TestCase):
    def make_root(self, tmp):
        root = Path(tmp)
        (root / "data").mkdir()
        touch(root / "data" / "v5.db", b"live")
        for index, age in enumerate((400, 300, 200, 100)):
            touch(root / "data" / f"v5.db.bak-2026122{index}",
                  b"bak", age_seconds=age)
        touch(root / "data" / "v5.db.bak-20261223-wal", b"wal", age_seconds=100)
        touch(root / "data" / "v5.db.bak-20261223-shm", b"shm", age_seconds=100)
        for index, age in enumerate((300, 200, 100)):
            touch(root / f"backup-deploy-{index}" / "platform.py",
                  b"old", age_seconds=age)
            os.utime(root / f"backup-deploy-{index}",
                     (time.time() - age, time.time() - age))
        return root

    def test_keeps_newest_two_sets_and_dirs(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = self.make_root(tmp)
            self.assertTrue(maintenance.prune_db_backups(
                root / "data", root, 2, True, QUIET))
            remaining = sorted(p.name for p in (root / "data").glob("v5.db.bak-*"))
            self.assertEqual(remaining, [
                "v5.db.bak-20261222",
                "v5.db.bak-20261223",
                "v5.db.bak-20261223-shm",
                "v5.db.bak-20261223-wal",
            ])
            self.assertEqual((root / "data" / "v5.db").read_bytes(), b"live")
            self.assertTrue(maintenance.prune_backup_dirs(
                root, "backup-*", root, 2, True, QUIET, "backups"))
            dirs = sorted(p.name for p in root.glob("backup-*"))
            self.assertEqual(dirs, ["backup-deploy-1", "backup-deploy-2"])

    def test_dry_run_deletes_nothing(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = self.make_root(tmp)
            self.assertTrue(maintenance.prune_db_backups(
                root / "data", root, 2, False, QUIET))
            self.assertEqual(
                len(list((root / "data").glob("v5.db.bak-*"))), 6)


class DbusSelectionTest(unittest.TestCase):
    def proc(self, pid, start, uid=1000, argv=None):
        return {"pid": pid, "uid": uid, "start": start,
                "argv": argv or ["/usr/bin/dbus-daemon", "--session", "--fork"]}

    def test_keeps_newest_one_same_user_only(self):
        processes = [
            self.proc(10, 100), self.proc(11, 200), self.proc(12, 300),
            self.proc(13, 400, uid=0),
            self.proc(14, 500, argv=["/usr/bin/dbus-daemon", "--system"]),
            self.proc(15, 600, argv=["/usr/bin/other", "--session"]),
        ]
        self.assertEqual(
            maintenance.select_dbus_victims(processes, 1, 1000), [11, 10])

    def test_protected_and_keep_zero(self):
        processes = [self.proc(10, 100), self.proc(11, 200)]
        self.assertEqual(maintenance.select_dbus_victims(
            processes, 1, 1000, protected={11}), [])
        self.assertEqual(
            maintenance.select_dbus_victims(processes, 0, 1000), [11, 10])


class MainThrottleTest(unittest.TestCase):
    def test_stamp_throttle_skips_second_run(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            (root / "logs").mkdir()
            (root / "data").mkdir()
            stamp = root / "logs" / ".maintenance.stamp"
            argv = ["--root", str(root), "--apply", "--no-dbus",
                    "--min-interval-seconds", "3600",
                    "--stamp-file", str(stamp)]
            self.assertEqual(maintenance.main(argv), 0)
            self.assertTrue(stamp.exists())
            touch(root / "data" / "v5.db.bak-old", b"x", age_seconds=9999)
            touch(root / "data" / "v5.db.bak-mid", b"x", age_seconds=5000)
            touch(root / "data" / "v5.db.bak-new", b"x", age_seconds=100)
            self.assertEqual(maintenance.main(argv), 0)  # throttled
            self.assertTrue((root / "data" / "v5.db.bak-old").exists())
            self.assertEqual(maintenance.main(argv + ["--force"]), 0)
            self.assertFalse((root / "data" / "v5.db.bak-old").exists())


if __name__ == "__main__":
    unittest.main()

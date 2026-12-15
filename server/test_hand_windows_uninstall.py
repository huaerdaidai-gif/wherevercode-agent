#!/usr/bin/env python3
"""Guard: Windows Hand uninstall stops direct-start processes and
validates state-dir ownership before any recursive delete.

Static checks only (no PowerShell on CI): the uninstall script must
cover both start paths (scheduled task and direct Start-Process
launcher), verify a recorded PID against the process command line
before stopping it, refuse deletion while a Hand process remains,
and refuse custom state dirs without the ownership marker.
"""

import os
import unittest

REPO_ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
INSTALL_DIR = os.path.join(
    REPO_ROOT, "android", "app", "src", "main", "assets", "install",
)


def _read(name):
    with open(os.path.join(INSTALL_DIR, name), encoding="utf-8-sig") as fh:
        return fh.read()


class HandWindowsUninstallTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.uninstall = _read("uninstall-hand.ps1")
        cls.install = _read("install-hand.ps1")

    def test_stops_scheduled_task_and_direct_processes(self):
        self.assertIn("Stop-ScheduledTask", self.uninstall)
        self.assertIn("Unregister-ScheduledTask", self.uninstall)
        # Direct-start coverage: enumerate processes and match the
        # hand_server.py command line against this state dir.
        self.assertIn("Get-CimInstance Win32_Process", self.uninstall)
        self.assertIn("hand_server.py", self.uninstall)
        self.assertIn("$ResolvedStateDir", self.uninstall)
        self.assertIn("Stop-Process", self.uninstall)

    def test_pid_file_is_only_a_hint_verified_by_command_line(self):
        self.assertIn("hand.pid", self.uninstall)
        self.assertIn("hand.pid", self.install)
        # Install records the PID by the same command-line match.
        self.assertIn("Get-CimInstance Win32_Process", self.install)

    def test_refuses_delete_while_process_remains(self):
        self.assertIn("Hand 服务进程仍在运行", self.uninstall)
        # The refusal must come before the recursive delete.
        self.assertLess(
            self.uninstall.index("Hand 服务进程仍在运行"),
            self.uninstall.index("Remove-Item -LiteralPath $ResolvedStateDir"),
        )

    def test_state_dir_ownership_validation(self):
        # Marker required for custom dirs; default dir needs known
        # artifacts; reparse points and unsafe roots are refused.
        self.assertIn(".wherevercode-hand-state", self.uninstall)
        self.assertIn("WhereverCode Hand state v1", self.uninstall)
        self.assertIn("$IsDefaultStateDir", self.uninstall)
        self.assertIn("ReparsePoint", self.uninstall)
        self.assertIn("无法确认这是专用 WhereverCode Hand 目录", self.uninstall)
        # Ownership validation precedes stopping/deleting anything.
        self.assertLess(
            self.uninstall.index("无法确认这是专用 WhereverCode Hand 目录"),
            self.uninstall.index("Remove-Item -LiteralPath $ResolvedStateDir"),
        )


if __name__ == "__main__":
    unittest.main()

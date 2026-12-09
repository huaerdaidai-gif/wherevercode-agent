#!/usr/bin/env python3
"""Unit tests for Android real-device ADB & iOS Simulator UI acceptance automation."""

from __future__ import annotations

import json
import struct
import tempfile
import unittest
from pathlib import Path
from typing import Dict, List, Sequence, Tuple

from scripts.device_auto.android_adb_acceptance import AdbClient, AdbError, AndroidAcceptanceRunner
from scripts.device_auto.common import (
    CRITICAL_PATHS,
    find_node,
    parse_bounds,
    parse_uiautomator_xml,
    png_dimensions,
    sha256_bytes,
    verify_manifest,
)
from scripts.device_auto.ios_sim_acceptance import (
    CommandRunner,
    SimError,
    build_xcodebuild_command,
    discover_exported_screenshots,
    run_ios_acceptance,
    select_iphone_simulator,
)
from scripts.device_auto.run_acceptance import main as run_cli


def make_fake_png(width: int, height: int, payload: bytes) -> bytes:
    """Build a minimal valid PNG header + IHDR + custom payload bytes."""
    sig = b"\x89PNG\r\n\x1a\n"
    ihdr_data = struct.pack(">IIBBBBB", width, height, 8, 6, 0, 0, 0)
    ihdr = struct.pack(">I", len(ihdr_data)) + b"IHDR" + ihdr_data + b"\x00\x00\x00\x00"
    return sig + ihdr + payload


class FakeAdbClient(AdbClient):
    """Deterministic fake ADB state machine simulating all 4 critical paths."""

    def __init__(self, *, include_onboarding: bool = True, duplicate_png: bool = False) -> None:
        super().__init__(serial="FAKE-DEVICE-01")
        self.state = "stopped"
        self.include_onboarding = include_onboarding
        self.duplicate_png = duplicate_png
        self.actions: List[str] = []

    def force_stop(self, package: str) -> None:
        self.actions.append(f"force_stop:{package}")
        self.state = "stopped"

    def start_activity(self, package: str, activity: str = "") -> None:
        self.actions.append(f"start:{package}/{activity}")
        self.state = "onboarding" if self.include_onboarding else "home"

    def device_info(self) -> Dict[str, str]:
        return {
            "serial": "FAKE-DEVICE-01",
            "model": "Xiaomi 12",
            "apiLevel": "35",
            "wmSize": "Physical size: 1080x2400",
        }

    def tap(self, x: int, y: int) -> None:
        self.actions.append(f"tap:{x},{y}")
        if self.state == "onboarding" and (x, y) == (500, 1800):
            self.state = "home"
        elif self.state == "home" and (x, y) == (80, 140):
            self.state = "drawer"
        elif self.state == "drawer" and (x, y) == (200, 500):
            self.state = "channel"
        elif self.state == "channel" and (x, y) == (80, 140):
            self.state = "drawer"
        elif self.state == "drawer" and (x, y) == (200, 700):
            self.state = "control"
        elif self.state == "control" and (x, y) == (500, 900):
            self.state = "supervision"
        elif self.state == "control" and (x, y) == (500, 600):
            self.state = "devices"
        elif self.state == "devices" and (x, y) == (500, 400):
            self.state = "pairing_dialog"

    def keyevent(self, keycode: str) -> None:
        self.actions.append(f"keyevent:{keycode}")
        if keycode == "KEYCODE_BACK" and self.state == "supervision":
            self.state = "control"

    def swipe(self, x1: int, y1: int, x2: int, y2: int, duration_ms: int = 300) -> None:
        self.actions.append(f"swipe:{x1},{y1}->{x2},{y2}")

    def dump_ui_xml(self) -> str:
        screens = {
            "onboarding": """UI hierchary dumped to: /sdcard/wherevercode_ui_dump.xml
<?xml version='1.0' encoding='UTF-8' standalone='yes' ?>
<hierarchy rotation="0">
  <node text="开始使用 →" resource-id="" content-desc="" class="android.widget.TextView" package="wherevercode.agent.ci" clickable="true" enabled="true" bounds="[200,1500][800,1650]" />
  <node text="稍后再看" resource-id="" content-desc="" class="android.widget.Button" package="wherevercode.agent.ci" clickable="true" enabled="true" bounds="[300,1750][700,1850]" />
</hierarchy>""",
            "home": """<?xml version='1.0' encoding='UTF-8' standalone='yes' ?>
<hierarchy rotation="0">
  <node text="" resource-id="wherevercode.agent.ci:id/buttonMenu" content-desc="打开菜单" class="android.widget.ImageButton" package="wherevercode.agent.ci" clickable="true" enabled="true" bounds="[30,90][130,190]" />
  <node text="今天想做什么？" resource-id="" content-desc="" class="android.widget.TextView" package="wherevercode.agent.ci" clickable="false" enabled="true" bounds="[100,800][980,920]" />
</hierarchy>""",
            "drawer": """<?xml version='1.0' encoding='UTF-8' standalone='yes' ?>
<hierarchy rotation="0">
  <node text="对话" resource-id="" content-desc="" class="android.widget.TextView" package="wherevercode.agent.ci" clickable="true" enabled="true" bounds="[50,250][350,350]" />
  <node text="频道" resource-id="" content-desc="" class="android.widget.TextView" package="wherevercode.agent.ci" clickable="true" enabled="true" bounds="[50,450][350,550]" />
  <node text="控制" resource-id="" content-desc="" class="android.widget.TextView" package="wherevercode.agent.ci" clickable="true" enabled="true" bounds="[50,650][350,750]" />
</hierarchy>""",
            "channel": """<?xml version='1.0' encoding='UTF-8' standalone='yes' ?>
<hierarchy rotation="0">
  <node text="☰" resource-id="" content-desc="" class="android.widget.TextView" package="wherevercode.agent.ci" clickable="true" enabled="true" bounds="[30,90][130,190]" />
  <node text="频道" resource-id="" content-desc="" class="android.widget.TextView" package="wherevercode.agent.ci" clickable="false" enabled="true" bounds="[160,90][400,190]" />
  <node text="还没有频道" resource-id="" content-desc="" class="android.widget.TextView" package="wherevercode.agent.ci" clickable="false" enabled="true" bounds="[200,800][800,900]" />
  <node text="新建频道" resource-id="" content-desc="" class="android.widget.Button" package="wherevercode.agent.ci" clickable="true" enabled="true" bounds="[250,950][750,1080]" />
</hierarchy>""",
            "control": """<?xml version='1.0' encoding='UTF-8' standalone='yes' ?>
<hierarchy rotation="0">
  <node text="控制" resource-id="" content-desc="" class="android.widget.TextView" package="wherevercode.agent.ci" clickable="false" enabled="true" bounds="[160,90][400,190]" />
  <node text="设备" resource-id="" content-desc="" class="android.widget.TextView" package="wherevercode.agent.ci" clickable="true" enabled="true" bounds="[100,550][900,650]" />
  <node text="监督" resource-id="" content-desc="" class="android.widget.TextView" package="wherevercode.agent.ci" clickable="true" enabled="true" bounds="[100,850][900,950]" />
</hierarchy>""",
            "supervision": """<?xml version='1.0' encoding='UTF-8' standalone='yes' ?>
<hierarchy rotation="0">
  <node text="席位监督" resource-id="" content-desc="" class="android.widget.TextView" package="wherevercode.agent.ci" clickable="false" enabled="true" bounds="[40,100][400,180]" />
  <node text="刷新" resource-id="" content-desc="" class="android.widget.Button" package="wherevercode.agent.ci" clickable="true" enabled="true" bounds="[820,100][1020,180]" />
</hierarchy>""",
            "devices": """<?xml version='1.0' encoding='UTF-8' standalone='yes' ?>
<hierarchy rotation="0">
  <node text="＋ 添加设备" resource-id="" content-desc="" class="android.widget.Button" package="wherevercode.agent.ci" clickable="true" enabled="true" bounds="[100,350][900,450]" />
  <node text="已添加设备" resource-id="" content-desc="" class="android.widget.TextView" package="wherevercode.agent.ci" clickable="false" enabled="true" bounds="[100,520][500,600]" />
</hierarchy>""",
            "pairing_dialog": """<?xml version='1.0' encoding='UTF-8' standalone='yes' ?>
<hierarchy rotation="0">
  <node text="添加设备" resource-id="" content-desc="" class="android.widget.TextView" package="wherevercode.agent.ci" clickable="false" enabled="true" bounds="[100,400][900,500]" />
  <node text="扫码配对设备（推荐）" resource-id="" content-desc="" class="android.widget.TextView" package="wherevercode.agent.ci" clickable="true" enabled="true" bounds="[100,550][900,660]" />
  <node text="粘贴设备配对链接…" resource-id="" content-desc="" class="android.widget.TextView" package="wherevercode.agent.ci" clickable="true" enabled="true" bounds="[100,680][900,790]" />
</hierarchy>""",
        }
        return screens[self.state]

    def screencap_png(self) -> bytes:
        tag = b"SAME-FRAME" if self.duplicate_png else self.state.encode("utf-8")
        return make_fake_png(1080, 2400, tag)


class FakeIosCommandRunner(CommandRunner):
    """Simulates simctl + xcodebuild + xcresulttool for iOS unit testing."""

    def __init__(self, *, duplicate_png: bool = False) -> None:
        self.commands: List[List[str]] = []
        self.duplicate_png = duplicate_png

    def run(
        self,
        cmd: Sequence[str],
        *,
        timeout: float = 600.0,
        check: bool = True,
    ) -> Tuple[int, str, str]:
        argv = list(cmd)
        self.commands.append(argv)

        if argv[:4] == ["xcrun", "simctl", "list", "devices"]:
            payload = {
                "devices": {
                    "com.apple.CoreSimulator.SimRuntime.iOS-18-2": [
                        {
                            "udid": "UDID-IPHONE-16",
                            "name": "iPhone 16",
                            "isAvailable": True,
                            "state": "Shutdown",
                        },
                        {
                            "udid": "UDID-IPHONE-17",
                            "name": "iPhone 17",
                            "isAvailable": True,
                            "state": "Booted",
                        },
                    ]
                }
            }
            return 0, json.dumps(payload), ""

        if argv[:3] == ["xcrun", "xcresulttool", "export"]:
            out_idx = argv.index("--output-path") + 1
            out_dir = Path(argv[out_idx])
            out_dir.mkdir(parents=True, exist_ok=True)
            manifest = []
            for idx, spec in enumerate(CRITICAL_PATHS):
                exported_name = f"att_{idx}.png"
                body = b"DUP" if self.duplicate_png else f"ios-{spec.step_id}".encode("utf-8")
                (out_dir / exported_name).write_bytes(make_fake_png(1179, 2556, body))
                manifest.append(
                    {
                        "attachments": [
                            {
                                "suggestedHumanReadableName": f"{spec.step_id}_0_ABC.png",
                                "exportedFileName": exported_name,
                            }
                        ]
                    }
                )
            (out_dir / "manifest.json").write_text(json.dumps(manifest), encoding="utf-8")
            return 0, "", ""

        return 0, "OK", ""


class DeviceAutoTests(unittest.TestCase):
    def test_parse_bounds_and_xml_with_prefix(self) -> None:
        self.assertEqual(parse_bounds("[10,20][110,220]"), (10, 20, 110, 220))
        self.assertIsNone(parse_bounds("[10,20][10,220]"))
        self.assertIsNone(parse_bounds("invalid"))

        xml = (
            "UI hierchary dumped to: /dev/tty\n"
            '<?xml version="1.0" encoding="UTF-8"?>'
            '<hierarchy rotation="0">'
            '<node text="频道" resource-id="wherevercode.agent.ci:id/navChannel" '
            'content-desc="团队频道" class="android.widget.TextView" '
            'package="wherevercode.agent.ci" clickable="true" enabled="true" '
            'bounds="[10,20][110,120]" />'
            "</hierarchy>"
        )
        nodes = parse_uiautomator_xml(xml)
        self.assertEqual(len(nodes), 1)
        node = find_node(nodes, resource_id="navChannel")
        self.assertIsNotNone(node)
        assert node is not None
        self.assertEqual(node.center, (60, 70))

    def test_android_adb_runner_full_4_paths_and_verify(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            out_dir = Path(tmp) / "android-evidence"
            fake_adb = FakeAdbClient(include_onboarding=True)
            runner = AndroidAcceptanceRunner(
                adb=fake_adb,
                package="wherevercode.agent.ci",
                output_dir=out_dir,
                step_timeout=5.0,
                poll_interval=0.0,
                git_sha="deadbeef1234",
                sleep_fn=lambda _: None,
            )
            manifest = runner.run_all()
            self.assertEqual(manifest["platform"], "android")
            self.assertTrue(manifest["overlayDismissed"])
            self.assertEqual([s["id"] for s in manifest["steps"]], [s.step_id for s in CRITICAL_PATHS])

            res = verify_manifest(out_dir)
            self.assertTrue(res.ok, msg=f"unexpected failures: {res.failures}")
            self.assertEqual(run_cli(["verify", str(out_dir)]), 0)

    def test_android_adb_runner_rejects_duplicate_screenshots(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            out_dir = Path(tmp) / "android-dup"
            fake_adb = FakeAdbClient(include_onboarding=False, duplicate_png=True)
            runner = AndroidAcceptanceRunner(
                adb=fake_adb,
                package="wherevercode.agent.ci",
                output_dir=out_dir,
                step_timeout=5.0,
                poll_interval=0.0,
                git_sha="deadbeef1234",
                sleep_fn=lambda _: None,
            )
            runner.run_all()
            res = verify_manifest(out_dir)
            self.assertFalse(res.ok)
            self.assertTrue(any("duplicate" in f.lower() for f in res.failures))
            self.assertEqual(run_cli(["verify", str(out_dir)]), 1)

    def test_verify_manifest_rejects_tampered_sha_and_corrupt_png(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            out_dir = Path(tmp) / "tamper"
            fake_adb = FakeAdbClient(include_onboarding=False)
            AndroidAcceptanceRunner(
                adb=fake_adb,
                package="wherevercode.agent.ci",
                output_dir=out_dir,
                step_timeout=5.0,
                poll_interval=0.0,
                git_sha="deadbeef1234",
                sleep_fn=lambda _: None,
            ).run_all()

            # Corrupt one PNG
            (out_dir / "03-supervision.png").write_bytes(b"not-a-png")
            res = verify_manifest(out_dir)
            self.assertFalse(res.ok)
            self.assertTrue(any("invalid PNG" in f for f in res.failures))

    def test_ios_simulator_selection_and_command_builder(self) -> None:
        sim_json = json.dumps(
            {
                "devices": {
                    "com.apple.CoreSimulator.SimRuntime.iOS-18-2": [
                        {"udid": "U1", "name": "iPhone 15", "isAvailable": True, "state": "Shutdown"},
                        {"udid": "U2", "name": "iPhone 16 Pro", "isAvailable": True, "state": "Booted"},
                        {"udid": "U3", "name": "iPad Pro", "isAvailable": True, "state": "Booted"},
                    ]
                }
            }
        )
        picked = select_iphone_simulator(sim_json)
        self.assertEqual(picked["udid"], "U2")

        picked_15 = select_iphone_simulator(sim_json, preferred_name="iPhone 15")
        self.assertEqual(picked_15["udid"], "U1")

        with self.assertRaises(SimError):
            select_iphone_simulator(json.dumps({"devices": {}}))

        cmd = build_xcodebuild_command(
            project_path=Path("ios/WhereverCodeAgent.xcodeproj"),
            udid="U2",
            derived_data=Path(".build/dd"),
            result_bundle=Path(".build/out.xcresult"),
            skip_build=True,
        )
        self.assertEqual(cmd[0:2], ["xcodebuild", "test-without-building"])
        self.assertIn("-only-testing:WhereverCodeAgentUITests/WhereverCodeAgentUITests/testCriticalPathsAcceptance", cmd)

    def test_ios_acceptance_runner_full_4_paths_and_verify(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            repo_root = Path(tmp)
            out_dir = repo_root / "ios-evidence"
            fake_runner = FakeIosCommandRunner(duplicate_png=False)
            manifest = run_ios_acceptance(
                repo_root=repo_root,
                output_dir=out_dir,
                runner=fake_runner,
            )
            self.assertEqual(manifest["platform"], "ios")
            self.assertEqual(manifest["device"]["udid"], "UDID-IPHONE-17")
            res = verify_manifest(out_dir)
            self.assertTrue(res.ok, msg=f"unexpected failures: {res.failures}")

    def test_ios_acceptance_rejects_duplicate_screenshots(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            repo_root = Path(tmp)
            out_dir = repo_root / "ios-dup"
            fake_runner = FakeIosCommandRunner(duplicate_png=True)
            run_ios_acceptance(
                repo_root=repo_root,
                output_dir=out_dir,
                runner=fake_runner,
            )
            res = verify_manifest(out_dir)
            self.assertFalse(res.ok)
            self.assertTrue(any("duplicate" in f.lower() for f in res.failures))

    def test_discover_exported_screenshots_fallback_by_filename(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            export_dir = Path(tmp)
            for spec in CRITICAL_PATHS:
                (export_dir / f"screenshot-{spec.step_id}-1.png").write_bytes(
                    make_fake_png(100, 200, spec.step_id.encode())
                )
            found = discover_exported_screenshots(export_dir)
            self.assertEqual(set(found.keys()), {s.step_id for s in CRITICAL_PATHS})


if __name__ == "__main__":
    unittest.main()

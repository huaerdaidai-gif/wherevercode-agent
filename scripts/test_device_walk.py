#!/usr/bin/env python3
"""Contract and evidence verification tests for the dual-end screen walk."""

import json
import struct
import sys
import tempfile
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))

from device_walk.contract import REQUIRED_SCREEN_IDS, SCREENS, validate_contract
from device_walk.evidence import markers_present, screenshot_entry, verify_manifest, write_manifest
from device_walk.ios_sim_walk import build_entries


def png_bytes(seed: int) -> bytes:
    header = b"\x89PNG\r\n\x1a\n"
    length = (13).to_bytes(4, "big")
    ihdr = b"IHDR"
    width = height = 1
    return header + length + ihdr + struct.pack(">II", width, height) + seed.to_bytes(4, "big") + b"\x00"


class DeviceWalkContractTest(unittest.TestCase):
    def test_contract_has_eight_stable_screens(self) -> None:
        self.assertEqual(REQUIRED_SCREEN_IDS, ("home", "channel", "control", "devices", "agent", "model", "supervision", "settings"))
        self.assertEqual(validate_contract(), [])
        self.assertEqual({screen.screen_id for screen in SCREENS}, set(REQUIRED_SCREEN_IDS))

    def test_nested_screens_declare_control_parent(self) -> None:
        by_id = {screen.screen_id: screen for screen in SCREENS}
        for screen_id in ("devices", "agent", "model", "supervision"):
            self.assertEqual(by_id[screen_id].parent, "control")
        for screen_id in ("home", "channel", "control", "settings"):
            self.assertIsNone(by_id[screen_id].parent)

    def test_xml_marker_matching_uses_text_desc_and_resource_id(self) -> None:
        xml = '''<hierarchy><node text="设备" resource-id="devices.addButton" content-desc="Device list"/></hierarchy>'''
        self.assertEqual(markers_present(xml, ("devices.addButton", "设备", "missing")), ["devices.addButton", "设备"])


class DeviceWalkEvidenceTest(unittest.TestCase):
    def make_screenshots(self, evidence: Path, duplicate: bool = False) -> None:
        for index, screen_id in enumerate(REQUIRED_SCREEN_IDS):
            seed = 1 if duplicate and index == 1 else index + 1
            (evidence / f"{screen_id}.png").write_bytes(png_bytes(seed))

    def test_valid_manifest_passes(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            evidence = Path(tmp)
            self.make_screenshots(evidence)
            entries = build_entries(evidence)
            write_manifest(evidence, "ios", entries, {})
            self.assertEqual(verify_manifest(evidence), [])

    def test_missing_screenshot_fails_verification(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            evidence = Path(tmp)
            self.make_screenshots(evidence)
            (evidence / "devices.png").unlink()
            entries = build_entries(evidence)
            write_manifest(evidence, "ios", entries, {})
            failures = verify_manifest(evidence)
            self.assertTrue(any("devices" in failure for failure in failures))

    def test_duplicate_png_bytes_fail_uniqueness_check(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            evidence = Path(tmp)
            self.make_screenshots(evidence, duplicate=True)
            entries = build_entries(evidence)
            write_manifest(evidence, "ios", entries, {})
            failures = verify_manifest(evidence)
            self.assertTrue(any("duplicate" in failure for failure in failures))

    def test_hash_mismatch_fails_verification(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            evidence = Path(tmp)
            self.make_screenshots(evidence)
            entries = build_entries(evidence)
            entries[0]["sha256"] = "0" * 64
            write_manifest(evidence, "ios", entries, {})
            failures = verify_manifest(evidence)
            self.assertTrue(any("sha256" in failure for failure in failures))

    def test_screenshot_entry_records_size_and_hashes(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            png = Path(tmp) / "home.png"
            png.write_bytes(png_bytes(7))
            entry = screenshot_entry(png, "home")
            self.assertEqual(entry["bytes"], len(png_bytes(7)))
            self.assertEqual(entry["width"], 1)
            self.assertEqual(entry["height"], 1)
            self.assertEqual(len(entry["sha256"]), 64)
            self.assertEqual(len(entry["sha1"]), 40)


if __name__ == "__main__":
    unittest.main()

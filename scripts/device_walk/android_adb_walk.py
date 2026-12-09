#!/usr/bin/env python3
"""Run the eight-screen walk against an Android device through adb.

The script records one UI dump and one screenshot per required screen, checks
stable markers in the dump, hashes every PNG and writes a verifiable manifest.
It does not require credentials, service names, account details or network
configuration; those belong to the running application's own user data.
"""

from __future__ import annotations

import argparse
import json
import re
import subprocess
import sys
import time
from pathlib import Path
from typing import Any, Sequence

if __package__ in (None, ""):
    import sys
    from pathlib import Path
    sys.path.insert(0, str(Path(__file__).resolve().parent.parent))
    from device_walk.contract import SCREENS, WalkScreen
    from device_walk.evidence import markers_present, screenshot_entry, verify_manifest, write_manifest
else:
    from .contract import SCREENS, WalkScreen
    from .evidence import markers_present, screenshot_entry, verify_manifest, write_manifest

PACKAGE_CANDIDATES = ("wherevercode.agent.ci", "wherevercode.agent")


def adb_command(device: str | None, args: Sequence[str], timeout: int = 30) -> str:
    command = ["adb"]
    if device:
        command.extend(["-s", device])
    command.extend(args)
    result = subprocess.run(command, text=True, capture_output=True, timeout=timeout)
    if result.returncode != 0:
        raise RuntimeError(f"adb failed: {' '.join(command)}\n{result.stderr}")
    return result.stdout


def list_devices() -> list[str]:
    output = adb_command(None, ["devices"], timeout=10)
    devices: list[str] = []
    for line in output.splitlines()[1:]:
        parts = line.split()
        if parts and parts[1] == "device":
            devices.append(parts[0])
    return devices


def detect_package(device: str | None) -> str:
    output = adb_command(device, ["shell", "pm", "list", "packages"], timeout=10)
    installed = {line.strip().removeprefix("package:") for line in output.splitlines()}
    for candidate in PACKAGE_CANDIDATES:
        if candidate in installed:
            return candidate
    raise RuntimeError("no installed WhereverCode agent package found")


def launch_app(device: str | None, package: str) -> None:
    subprocess.run(["adb", *(["-s", device] if device else []), "shell", "am", "force-stop", package], text=True, capture_output=True, timeout=15)
    subprocess.run(
        ["adb", *(["-s", device] if device else []), "shell", "monkey", "-p", package, "-c",
         "android.intent.category.LAUNCHER", "1"],
        text=True, capture_output=True, timeout=30, check=True,
    )
    time.sleep(2)


def dump_ui(device: str | None, dump_path: Path) -> str:
    adb_command(device, ["shell", "uiautomator", "dump", "/sdcard/device-walk-ui.xml"], timeout=30)
    output = adb_command(device, ["shell", "cat", "/sdcard/device-walk-ui.xml"], timeout=30)
    dump_path.write_text(output, encoding="utf-8")
    return output


def click_node(device: str | None, xml: str, label: str) -> bool:
    pattern = re.compile(r'<node\b[^>]*bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"[^>]*>')
    for match in pattern.finditer(xml):
        node = match.group(0)
        attrs = " ".join(re.findall(r'(?:text|content-desc|resource-id)="([^"]*)"', node)).lower()
        if label.lower() in attrs:
            x1, y1, x2, y2 = (int(group) for group in match.groups())
            x, y = (x1 + x2) // 2, (y1 + y2) // 2
            subprocess.run(
                ["adb", *(["-s", device] if device else []), "shell", "input", "tap", str(x), str(y)],
                text=True, capture_output=True, timeout=15, check=True,
            )
            time.sleep(1)
            return True
    return False


def open_drawer(device: str | None, xml: str) -> None:
    subprocess.run(["adb", *(["-s", device] if device else []), "shell", "input", "tap", "82", "190"], text=True, capture_output=True, timeout=15)
    time.sleep(1)
    return
    if not click_node(device, xml, "buttonMenu") or click_node(device, xml, "navigation.menu") and not click_node(device, xml, "打开抽屉") or click_node(device, xml, "菜单") or click_node(device, xml, "☰"):
        # The home screen may already expose its primary entries; continue and let
        # marker assertions record whether the expected screen is visible.
        return


def navigate(device: str | None, screen: WalkScreen, current_xml: str) -> str:
    xml = dump_ui(device, Path("/tmp/device-walk-current.xml"))
    if screen.parent:
        parent_xml = dump_ui(device, Path("/tmp/device-walk-parent.xml"))
        if not click_node(device, parent_xml, SCREENS[[s.screen_id for s in SCREENS].index(screen.parent)].entry):
            raise RuntimeError(f"control card not found for {screen.screen_id}")
        xml = dump_ui(device, Path("/tmp/device-walk-nested.xml"))
    else:
        drawer_xml = xml
        if "全部功能" not in drawer_xml:
            for _ in range(3):
                open_drawer(device, xml)
                time.sleep(2)
                drawer_xml = dump_ui(device, Path("/tmp/device-walk-drawer.xml"))
                if "全部功能" in drawer_xml:
                    break
                xml = drawer_xml
        if not click_node(device, drawer_xml, screen.entry):
            raise RuntimeError(f"drawer entry not found for {screen.screen_id}")
        xml = dump_ui(device, Path("/tmp/device-walk-top.xml"))
    return xml


def run_walk(device: str | None, evidence_dir: Path, package: str | None) -> list[dict[str, Any]]:
    package = package or detect_package(device)
    launch_app(device, package)
    entries: list[dict[str, Any]] = []
    current_xml = dump_ui(device, evidence_dir / "launch-ui.xml")

    for screen in SCREENS:
        try:
            current_xml = navigate(device, screen, current_xml)
            dump_path = evidence_dir / f"{screen.screen_id}-ui.xml"
            current_xml = dump_ui(device, dump_path)
            markers_found = markers_present(current_xml, screen.markers)
            remote_png = f"/sdcard/device-walk-{screen.screen_id}.png"
            adb_command(device, ["shell", "screencap", "-p", remote_png], timeout=30)
            png_path = evidence_dir / f"{screen.screen_id}.png"
            adb_command(device, ["pull", remote_png, str(png_path)], timeout=30)
            entry = screenshot_entry(png_path, screen.screen_id)
            entry.update({
                "title": screen.title,
                "entry": screen.entry,
                "markers": list(screen.markers),
                "markersFound": markers_found,
                "uiDump": dump_path.name,
            })
            entries.append(entry)
        except Exception as exc:  # continue remaining screens; manifest verification fails on missing entry
            entries.append({"screen": screen.screen_id, "file": f"{screen.screen_id}.png", "error": str(exc)})
    return entries


def main(argv: Sequence[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="Android eight-screen acceptance walk")
    parser.add_argument("--device", help="adb serial; auto-detected when omitted")
    parser.add_argument("--evidence", type=Path, default=Path("device-walk-evidence/android"))
    parser.add_argument("--package", help="Android package name; auto-detected when omitted")
    args = parser.parse_args(argv)

    device = args.device or (list_devices()[0] if list_devices() else None)
    args.evidence.mkdir(parents=True, exist_ok=True)
    entries = run_walk(device, args.evidence, args.package)
    write_manifest(args.evidence, "android", entries, {"package": args.package or "auto-detected"})
    failures = verify_manifest(args.evidence)
    if failures:
        print("FAIL: Android walk evidence verification failed", file=sys.stderr)
        for failure in failures:
            print(f"  - {failure}", file=sys.stderr)
        return 1
    print(json.dumps({"status": "ok", "screens": len(entries), "evidence": str(args.evidence)}, ensure_ascii=False))
    return 0


if __name__ == "__main__":
    sys.exit(main())

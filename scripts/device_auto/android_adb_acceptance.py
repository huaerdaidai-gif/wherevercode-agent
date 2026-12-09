#!/usr/bin/env python3
"""Android real-device UI acceptance automation driven purely via ADB.

Drives the 4 critical paths on a connected Android device (or emulator) without
requiring root or an instrumentation test APK:
  1. 01-launch         — Force-stop & launch MainActivity, dismiss permission/onboarding overlays, assert Home
  2. 02-channel        — Open drawer -> tap 频道 -> assert Channel screen identity
  3. 03-supervision    — Open drawer -> tap 控制 -> tap 监督 -> assert 席位监督 dashboard
  4. 04-pairing-entry  — Back to 控制 -> tap 设备 -> tap ＋ 添加设备 -> assert pairing entry options

Every step captures a PNG via `adb exec-out screencap -p`, asserts UI hierarchy
markers via `uiautomator dump`, records SHA-256 & dimensions in `manifest.json`,
and fails fast on any missing marker, blocking overlay, invalid PNG, or duplicate
screenshot hash.
"""

from __future__ import annotations

import argparse
import json
import os
import subprocess
import sys
import time
from pathlib import Path
from typing import Callable, Dict, List, Optional, Sequence, Tuple

if __package__ in (None, ""):
    sys.path.insert(0, str(Path(__file__).resolve().parents[2]))

from scripts.device_auto.common import (
    ONBOARDING_MARKERS,
    STEP_BY_ID,
    StepSpec,
    UiNode,
    collect_visible_markers,
    find_node,
    match_markers,
    parse_uiautomator_xml,
    png_dimensions,
    sha256_bytes,
    verify_manifest,
)

DEFAULT_PACKAGES: Tuple[str, ...] = (
    "wherevercode.agent.ci",
    "wherevercode.agent",
)
DEFAULT_ACTIVITY = "wherevercode.agent.MainActivity"

PERMISSION_DISMISS_IDS: Tuple[str, ...] = (
    "com.android.permissioncontroller:id/permission_deny_button",
    "com.android.permissioncontroller:id/permission_allow_no_button",
    "com.android.packageinstaller:id/permission_deny_button",
)
ANR_WAIT_TEXTS: Tuple[str, ...] = ("Wait", "等待")
ONBOARDING_SKIP_TEXTS: Tuple[str, ...] = (
    "稍后再看",
    "跳过，先体验基础功能",
    "跳过",
)


class AdbError(RuntimeError):
    """Raised when an ADB command or UI assertion fails."""


class AdbClient:
    """Thin wrapper around the `adb` CLI, injectable for unit testing."""

    def __init__(self, serial: Optional[str] = None, adb_bin: str = "adb") -> None:
        self.serial = serial
        self.adb_bin = adb_bin

    def _base_cmd(self) -> List[str]:
        cmd = [self.adb_bin]
        if self.serial:
            cmd += ["-s", self.serial]
        return cmd

    def run_bytes(self, args: Sequence[str], timeout: float = 30.0) -> bytes:
        cmd = self._base_cmd() + list(args)
        proc = subprocess.run(
            cmd,
            stdout=subprocess.PIPE,
            stderr=subprocess.PIPE,
            timeout=timeout,
            check=False,
        )
        if proc.returncode != 0:
            err = proc.stderr.decode("utf-8", errors="replace").strip()
            raise AdbError(f"adb command failed (rc={proc.returncode}): {' '.join(cmd)} :: {err}")
        return proc.stdout

    def run_text(self, args: Sequence[str], timeout: float = 30.0) -> str:
        return self.run_bytes(args, timeout=timeout).decode("utf-8", errors="replace")

    def shell(self, *args: str, timeout: float = 30.0) -> str:
        return self.run_text(["shell", *args], timeout=timeout)

    def list_devices(self) -> List[str]:
        out = subprocess.run(
            [self.adb_bin, "devices"],
            stdout=subprocess.PIPE,
            stderr=subprocess.PIPE,
            timeout=15.0,
            check=False,
        )
        if out.returncode != 0:
            raise AdbError(out.stderr.decode("utf-8", errors="replace").strip() or "adb devices failed")
        serials: List[str] = []
        for line in out.stdout.decode("utf-8", errors="replace").splitlines()[1:]:
            parts = line.strip().split()
            if len(parts) >= 2 and parts[1] == "device":
                serials.append(parts[0])
        return serials

    def detect_package(self, candidates: Sequence[str] = DEFAULT_PACKAGES) -> Optional[str]:
        installed = self.shell("pm", "list", "packages")
        pkgs = {
            line.split("package:", 1)[1].strip()
            for line in installed.splitlines()
            if "package:" in line
        }
        for pkg in candidates:
            if pkg in pkgs:
                return pkg
        return None

    def install_apk(self, apk_path: Path) -> None:
        self.run_text(["install", "-r", str(apk_path)], timeout=120.0)

    def force_stop(self, package: str) -> None:
        self.shell("am", "force-stop", package)

    def start_activity(self, package: str, activity: str = DEFAULT_ACTIVITY) -> None:
        component = f"{package}/{activity}"
        self.shell("am", "start", "-W", "-n", component, timeout=30.0)

    def tap(self, x: int, y: int) -> None:
        self.shell("input", "tap", str(x), str(y))

    def swipe(self, x1: int, y1: int, x2: int, y2: int, duration_ms: int = 300) -> None:
        self.shell("input", "swipe", str(x1), str(y1), str(x2), str(y2), str(duration_ms))

    def keyevent(self, keycode: str) -> None:
        self.shell("input", "keyevent", keycode)

    def dump_ui_xml(self) -> str:
        # Prefer writing to /sdcard/window_dump.xml then cat (most reliable across OEMs).
        remote = "/sdcard/wherevercode_ui_dump.xml"
        dump_out = self.shell("uiautomator", "dump", remote, timeout=25.0)
        if "ERROR" in dump_out.upper() and "UI hierchary dumped" not in dump_out and "UI hierarchy dumped" not in dump_out:
            # Fallback to /dev/tty
            return self.run_text(["exec-out", "uiautomator", "dump", "/dev/tty"], timeout=25.0)
        return self.shell("cat", remote, timeout=20.0)

    def screencap_png(self) -> bytes:
        data = self.run_bytes(["exec-out", "screencap", "-p"], timeout=25.0)
        if png_dimensions(data) is not None:
            return data
        # Fallback for devices that mangle stdout binary framing
        remote = "/sdcard/wherevercode_screen.png"
        self.shell("screencap", "-p", remote, timeout=25.0)
        data = self.run_bytes(["exec-out", "cat", remote], timeout=25.0)
        if png_dimensions(data) is None:
            raise AdbError("adb screencap did not return valid PNG bytes")
        return data

    def device_info(self) -> Dict[str, str]:
        def _prop(key: str) -> str:
            try:
                return self.shell("getprop", key, timeout=10.0).strip()
            except AdbError:
                return ""

        wm_size = ""
        try:
            wm_size = self.shell("wm", "size", timeout=10.0).strip().replace("\n", " ")
        except AdbError:
            pass
        return {
            "serial": self.serial or "",
            "model": _prop("ro.product.model") or "unknown",
            "apiLevel": _prop("ro.build.version.sdk") or "unknown",
            "wmSize": wm_size,
        }


def _current_git_sha(repo_root: Path) -> str:
    try:
        out = subprocess.check_output(
            ["git", "-C", str(repo_root), "rev-parse", "HEAD"],
            stderr=subprocess.DEVNULL,
            timeout=5.0,
        )
        return out.decode("utf-8").strip()
    except Exception:
        return "unknown"


class AndroidAcceptanceRunner:
    """Executes the 4 critical UI acceptance paths on a real Android device."""

    def __init__(
        self,
        adb: AdbClient,
        package: str,
        output_dir: Path,
        *,
        activity: str = DEFAULT_ACTIVITY,
        step_timeout: float = 45.0,
        poll_interval: float = 0.8,
        git_sha: str = "unknown",
        sleep_fn: Callable[[float], None] = time.sleep,
    ) -> None:
        self.adb = adb
        self.package = package
        self.activity = activity
        self.output_dir = output_dir
        self.step_timeout = step_timeout
        self.poll_interval = poll_interval
        self.git_sha = git_sha
        self.sleep = sleep_fn
        self.seen_hashes: Dict[str, str] = {}
        self.step_records: List[dict] = []
        self.overlay_dismissed = False

    def _dump_nodes(self) -> Tuple[str, List[UiNode]]:
        raw = self.adb.dump_ui_xml()
        return raw, parse_uiautomator_xml(raw)

    def _save_failure_artifacts(self, step_id: str, raw_xml: str, nodes: Sequence[UiNode]) -> None:
        self.output_dir.mkdir(parents=True, exist_ok=True)
        if raw_xml:
            (self.output_dir / f"{step_id}-ui.xml").write_text(raw_xml, encoding="utf-8")
        tokens = collect_visible_markers(nodes)
        (self.output_dir / f"{step_id}-ui.txt").write_text(
            "\n".join(tokens) if tokens else "(no visible nodes)",
            encoding="utf-8",
        )
        try:
            png = self.adb.screencap_png()
            (self.output_dir / f"{step_id}-failure.png").write_bytes(png)
        except Exception:
            pass

    def _dismiss_system_or_onboarding(self, nodes: Sequence[UiNode]) -> bool:
        for res_id in PERMISSION_DISMISS_IDS:
            btn = find_node(nodes, resource_id=res_id)
            if btn and btn.center:
                self.adb.tap(*btn.center)
                self.sleep(self.poll_interval)
                return True
        for text in ANR_WAIT_TEXTS:
            btn = find_node(nodes, text=text)
            if btn and btn.center:
                self.adb.tap(*btn.center)
                self.sleep(self.poll_interval)
                return True
        visible = collect_visible_markers(nodes)
        if match_markers(visible, ONBOARDING_MARKERS):
            for skip_text in ONBOARDING_SKIP_TEXTS:
                skip = find_node(nodes, text=skip_text)
                if skip and skip.center:
                    self.adb.tap(*skip.center)
                    self.sleep(self.poll_interval)
                    return True
        return False

    def _wait_and_assert(
        self,
        spec: StepSpec,
        *,
        require_double_confirm: bool = False,
        dismiss_overlays: bool = False,
        extra_forbidden: Sequence[str] = (),
    ) -> Tuple[List[UiNode], List[str]]:
        deadline = time.monotonic() + self.step_timeout
        stable_hits = 0
        last_xml = ""
        last_nodes: List[UiNode] = []
        last_matched: List[str] = []
        last_forbidden: List[str] = []
        all_forbidden = tuple(spec.forbidden_markers) + tuple(extra_forbidden)

        while time.monotonic() < deadline:
            last_xml, last_nodes = self._dump_nodes()
            if dismiss_overlays and self._dismiss_system_or_onboarding(last_nodes):
                stable_hits = 0
                continue

            tokens = collect_visible_markers(last_nodes)
            last_forbidden = match_markers(tokens, all_forbidden)
            last_matched = match_markers(tokens, spec.required_any_markers)

            if last_matched and not last_forbidden:
                stable_hits += 1
                if not require_double_confirm or stable_hits >= 2:
                    return last_nodes, last_matched
                self.sleep(self.poll_interval)
                continue

            stable_hits = 0
            self.sleep(self.poll_interval)

        self._save_failure_artifacts(spec.step_id, last_xml, last_nodes)
        raise AdbError(
            f"Step {spec.step_id} ({spec.title}) assertion failed within {self.step_timeout:.0f}s: "
            f"matched={last_matched}, forbidden={last_forbidden}"
        )

    def _capture_step(self, spec: StepSpec, matched_markers: List[str], elapsed_ms: int) -> dict:
        png_bytes = self.adb.screencap_png()
        dims = png_dimensions(png_bytes)
        if dims is None:
            raise AdbError(f"Invalid PNG captured for step {spec.step_id}")
        digest = sha256_bytes(png_bytes)
        duplicate_of = self.seen_hashes.get(digest)
        if duplicate_of is None:
            self.seen_hashes[digest] = spec.step_id

        png_path = self.output_dir / spec.filename
        png_path.write_bytes(png_bytes)

        record = {
            "id": spec.step_id,
            "name": spec.title,
            "file": spec.filename,
            "bytes": len(png_bytes),
            "width": dims[0],
            "height": dims[1],
            "sha256": digest,
            "matchedMarkers": matched_markers,
            "forbiddenFound": [],
            "duplicateOf": duplicate_of,
            "elapsedMs": elapsed_ms,
            "status": "passed" if duplicate_of is None else "failed",
        }
        self.step_records.append(record)
        return record

    def _tap_element(
        self,
        *,
        description: str,
        finders: Sequence[Callable[[Sequence[UiNode]], Optional[UiNode]]],
        allow_scroll: bool = False,
        timeout: Optional[float] = None,
    ) -> UiNode:
        deadline = time.monotonic() + (timeout or self.step_timeout)
        swipes = 0
        last_xml = ""
        last_nodes: List[UiNode] = []

        while time.monotonic() < deadline:
            last_xml, last_nodes = self._dump_nodes()
            for finder in finders:
                node = finder(last_nodes)
                if node and node.center:
                    self.adb.tap(*node.center)
                    self.sleep(self.poll_interval)
                    return node
            if allow_scroll and swipes < 4:
                self.adb.swipe(540, 1700, 540, 700, 300)
                swipes += 1
                self.sleep(self.poll_interval)
                continue
            self.sleep(self.poll_interval)

        self._save_failure_artifacts(f"tap-failed-{description}", last_xml, last_nodes)
        raise AdbError(f"Could not find tappable UI element for '{description}'")

    def _open_drawer(self) -> None:
        self._tap_element(
            description="open-drawer",
            finders=(
                lambda ns: find_node(ns, resource_id="buttonMenu"),
                lambda ns: find_node(ns, text="☰"),
                lambda ns: find_node(ns, content_desc_contains="菜单"),
            ),
        )

    def run_all(self) -> dict:
        self.output_dir.mkdir(parents=True, exist_ok=True)
        device = self.adb.device_info()

        # Step 1: 启动 (Launch -> Home)
        t0 = time.monotonic()
        spec_launch = STEP_BY_ID["01-launch"]
        self.adb.force_stop(self.package)
        self.adb.start_activity(self.package, self.activity)
        _, launch_markers = self._wait_and_assert(
            spec_launch,
            require_double_confirm=True,
            dismiss_overlays=True,
        )
        self.overlay_dismissed = True
        self._capture_step(spec_launch, launch_markers, int((time.monotonic() - t0) * 1000))

        # Step 2: 频道 (Drawer -> 频道)
        t0 = time.monotonic()
        spec_channel = STEP_BY_ID["02-channel"]
        self._open_drawer()
        self._tap_element(
            description="drawer-channel",
            finders=(lambda ns: find_node(ns, text="频道"),),
        )
        _, channel_markers = self._wait_and_assert(
            spec_channel,
            extra_forbidden=("今天想做什么？",),
        )
        self._capture_step(spec_channel, channel_markers, int((time.monotonic() - t0) * 1000))

        # Step 3: 监督 (Drawer -> 控制 -> 监督)
        t0 = time.monotonic()
        spec_sup = STEP_BY_ID["03-supervision"]
        self._open_drawer()
        self._tap_element(
            description="drawer-control",
            finders=(lambda ns: find_node(ns, text="控制"),),
        )
        self._tap_element(
            description="control-supervision",
            finders=(lambda ns: find_node(ns, text="监督"),),
            allow_scroll=True,
        )
        _, sup_markers = self._wait_and_assert(spec_sup)
        self._capture_step(spec_sup, sup_markers, int((time.monotonic() - t0) * 1000))

        # Step 4: 配对入口 (Back -> 控制 -> 设备 -> ＋ 添加设备)
        t0 = time.monotonic()
        spec_pair = STEP_BY_ID["04-pairing-entry"]
        self.adb.keyevent("KEYCODE_BACK")
        self.sleep(self.poll_interval)
        self._tap_element(
            description="control-devices",
            finders=(lambda ns: find_node(ns, text="设备"),),
            allow_scroll=True,
        )
        self._tap_element(
            description="devices-add",
            finders=(
                lambda ns: find_node(ns, text="＋ 添加设备"),
                lambda ns: find_node(ns, text_contains="添加设备"),
            ),
            allow_scroll=True,
        )
        _, pair_markers = self._wait_and_assert(spec_pair)
        self._capture_step(spec_pair, pair_markers, int((time.monotonic() - t0) * 1000))

        manifest = {
            "platform": "android",
            "gitSha": self.git_sha,
            "packageName": self.package,
            "activity": self.activity,
            "device": device,
            "overlayDismissed": self.overlay_dismissed,
            "generatedAtEpoch": int(time.time()),
            "steps": self.step_records,
        }
        (self.output_dir / "manifest.json").write_text(
            json.dumps(manifest, ensure_ascii=False, indent=2) + "\n",
            encoding="utf-8",
        )
        return manifest


def parse_args(argv: Optional[Sequence[str]] = None) -> argparse.Namespace:
    p = argparse.ArgumentParser(description="Android real-device ADB UI acceptance automation.")
    p.add_argument("--serial", default=os.environ.get("ANDROID_SERIAL"), help="ADB device serial (auto-detect if omitted)")
    p.add_argument("--package", default=None, help="Android applicationId (auto-detects wherevercode.agent.ci / wherevercode.agent)")
    p.add_argument("--activity", default=DEFAULT_ACTIVITY, help=f"Launcher activity (default: {DEFAULT_ACTIVITY})")
    p.add_argument("--apk", type=Path, default=None, help="Optional APK path to install before running")
    p.add_argument("--output", type=Path, default=Path("device-auto-evidence/android"), help="Output directory for screenshots and manifest.json")
    p.add_argument("--timeout", type=float, default=45.0, help="Per-step assertion timeout in seconds")
    return p.parse_args(argv)


def main(argv: Optional[Sequence[str]] = None) -> int:
    args = parse_args(argv)
    adb = AdbClient(serial=args.serial)

    if not adb.serial:
        devices = adb.list_devices()
        if not devices:
            print("FAIL: no online ADB device found (connect a device or pass --serial)", file=sys.stderr)
            return 1
        adb.serial = devices[0]

    if args.apk is not None:
        adb.install_apk(args.apk)

    pkg = args.package or adb.detect_package()
    if not pkg:
        print(
            f"FAIL: app package not installed on {adb.serial} (checked {', '.join(DEFAULT_PACKAGES)})",
            file=sys.stderr,
        )
        return 1

    repo_root = Path(__file__).resolve().parents[2]
    runner = AndroidAcceptanceRunner(
        adb=adb,
        package=pkg,
        activity=args.activity,
        output_dir=args.output,
        step_timeout=args.timeout,
        git_sha=_current_git_sha(repo_root),
    )
    try:
        runner.run_all()
    except AdbError as exc:
        print(f"FAIL: {exc}", file=sys.stderr)
        return 1

    res = verify_manifest(args.output)
    if not res.ok:
        print("FAIL: Android acceptance evidence verification failed:", file=sys.stderr)
        for line in res.failures:
            print(f"  - {line}", file=sys.stderr)
        return 1

    print("OK: Android real-device UI acceptance passed:")
    for line in res.summary_lines:
        print(line)
    return 0


if __name__ == "__main__":
    sys.exit(main())

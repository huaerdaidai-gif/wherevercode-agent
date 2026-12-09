#!/usr/bin/env python3
"""iOS Simulator UI acceptance automation (same 4 critical paths as Android ADB).

Drives `WhereverCodeAgentUITests/WhereverCodeAgentUITests/testCriticalPathsAcceptance`
on an iOS Simulator via `xcrun simctl` + `xcodebuild`, exports screenshot
attachments via `xcrun xcresulttool`, normalizes them to:
  - 01-launch.png
  - 02-channel.png
  - 03-supervision.png
  - 04-pairing-entry.png
writes a unified `manifest.json`, and verifies every PNG + SHA-256 uniqueness
via `verify_manifest`.
"""

from __future__ import annotations

import argparse
import json
import shutil
import subprocess
import sys
import time
from pathlib import Path
from typing import Dict, List, Optional, Sequence, Tuple

if __package__ in (None, ""):
    sys.path.insert(0, str(Path(__file__).resolve().parents[2]))

from scripts.device_auto.common import (
    CRITICAL_PATHS,
    png_dimensions,
    sha256_bytes,
    verify_manifest,
)

DEFAULT_TEST_TARGET = "WhereverCodeAgentUITests/WhereverCodeAgentUITests/testCriticalPathsAcceptance"


class SimError(RuntimeError):
    """Raised when simctl / xcodebuild / xcresulttool fails."""


class CommandRunner:
    """Injectable subprocess runner for macOS Xcode/simctl tooling."""

    def run(
        self,
        cmd: Sequence[str],
        *,
        timeout: float = 600.0,
        check: bool = True,
    ) -> Tuple[int, str, str]:
        proc = subprocess.run(
            list(cmd),
            stdout=subprocess.PIPE,
            stderr=subprocess.PIPE,
            timeout=timeout,
            check=False,
        )
        stdout = proc.stdout.decode("utf-8", errors="replace")
        stderr = proc.stderr.decode("utf-8", errors="replace")
        if check and proc.returncode != 0:
            raise SimError(
                f"command failed (rc={proc.returncode}): {' '.join(cmd)}\n"
                f"stderr: {stderr[-1000:]}"
            )
        return proc.returncode, stdout, stderr


def select_iphone_simulator(
    simctl_json: str,
    *,
    preferred_name: Optional[str] = None,
) -> Dict[str, str]:
    """Select an available iPhone simulator from `xcrun simctl list devices available -j`."""
    data = json.loads(simctl_json)
    candidates: List[Dict[str, str]] = []
    for runtime, devices in (data.get("devices") or {}).items():
        if "iOS" not in runtime:
            continue
        for dev in devices:
            if not dev.get("isAvailable"):
                continue
            name = dev.get("name", "")
            if "iPhone" not in name:
                continue
            candidates.append(
                {
                    "udid": dev["udid"],
                    "name": name,
                    "state": dev.get("state", ""),
                    "runtime": runtime,
                }
            )
    if not candidates:
        raise SimError("No available iPhone simulator found in simctl device list")

    if preferred_name:
        for dev in candidates:
            if preferred_name.lower() in dev["name"].lower():
                return dev
        raise SimError(f"No available iPhone simulator matching '{preferred_name}'")

    # Prefer already-booted iPhone, then newest iPhone 17/16/15 by name.
    candidates.sort(
        key=lambda d: (
            d["state"] != "Booted",
            "iPhone 17" not in d["name"],
            "iPhone 16" not in d["name"],
            d["name"],
        )
    )
    return candidates[0]


def discover_exported_screenshots(export_dir: Path) -> Dict[str, Path]:
    """Map critical step IDs ('01-launch', etc.) to exported PNG paths.

    Supports both Xcode 16's `manifest.json` attachment export metadata and
    direct filename matching (`*01-launch*.png`).
    """
    found: Dict[str, Path] = {}
    step_ids = [s.step_id for s in CRITICAL_PATHS]

    manifest_file = export_dir / "manifest.json"
    if manifest_file.is_file():
        try:
            entries = json.loads(manifest_file.read_text(encoding="utf-8"))
            if isinstance(entries, list):
                for item in entries:
                    attachments = item.get("attachments") or []
                    for att in attachments:
                        suggested = (att.get("suggestedHumanReadableName") or "").strip()
                        exported = (att.get("exportedFileName") or "").strip()
                        if not exported:
                            continue
                        src = export_dir / exported
                        if not src.is_file():
                            continue
                        for sid in step_ids:
                            if sid in suggested or sid in exported:
                                found[sid] = src
        except json.JSONDecodeError:
            pass

    for path in sorted(export_dir.rglob("*.png")):
        for sid in step_ids:
            if sid not in found and sid in path.name:
                found[sid] = path

    return found


def build_xcodebuild_command(
    *,
    project_path: Path,
    udid: str,
    derived_data: Path,
    result_bundle: Path,
    skip_build: bool = False,
    test_target: str = DEFAULT_TEST_TARGET,
) -> List[str]:
    action = "test-without-building" if skip_build else "test"
    return [
        "xcodebuild",
        action,
        "-project",
        str(project_path),
        "-scheme",
        "WhereverCodeAgent",
        "-configuration",
        "Debug",
        "-destination",
        f"platform=iOS Simulator,id={udid}",
        "-derivedDataPath",
        str(derived_data),
        "-parallel-testing-enabled",
        "NO",
        "-resultBundlePath",
        str(result_bundle),
        f"-only-testing:{test_target}",
        "CODE_SIGNING_REQUIRED=NO",
        "CODE_SIGNING_ALLOWED=YES",
        "CODE_SIGN_IDENTITY=-",
    ]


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


def run_ios_acceptance(
    *,
    repo_root: Path,
    output_dir: Path,
    udid: Optional[str] = None,
    device_name: Optional[str] = None,
    derived_data: Optional[Path] = None,
    skip_build: bool = False,
    runner: Optional[CommandRunner] = None,
) -> dict:
    cmd = runner or CommandRunner()
    output_dir.mkdir(parents=True, exist_ok=True)
    derived = derived_data or (repo_root / ".build" / "derived-device-auto")
    result_bundle = output_dir / "DeviceAutoResults.xcresult"
    export_dir = output_dir / "_xcresult_attachments"

    if udid:
        sim = {"udid": udid, "name": device_name or "iOS Simulator", "state": "Unknown", "runtime": "iOS"}
    else:
        _, sim_json, _ = cmd.run(["xcrun", "simctl", "list", "devices", "available", "-j"], timeout=30.0)
        sim = select_iphone_simulator(sim_json, preferred_name=device_name)

    if sim.get("state") != "Booted":
        cmd.run(["xcrun", "simctl", "boot", sim["udid"]], check=False, timeout=60.0)
    cmd.run(["xcrun", "simctl", "bootstatus", sim["udid"], "-b"], timeout=120.0)

    if result_bundle.exists():
        shutil.rmtree(result_bundle)
    if export_dir.exists():
        shutil.rmtree(export_dir)
    export_dir.mkdir(parents=True, exist_ok=True)

    t0 = time.monotonic()
    xc_cmd = build_xcodebuild_command(
        project_path=repo_root / "ios" / "WhereverCodeAgent.xcodeproj",
        udid=sim["udid"],
        derived_data=derived,
        result_bundle=result_bundle,
        skip_build=skip_build,
    )
    cmd.run(xc_cmd, timeout=900.0)
    total_ms = int((time.monotonic() - t0) * 1000)

    cmd.run(
        [
            "xcrun",
            "xcresulttool",
            "export",
            "attachments",
            "--path",
            str(result_bundle),
            "--output-path",
            str(export_dir),
        ],
        timeout=120.0,
    )

    exported = discover_exported_screenshots(export_dir)
    seen_hashes: Dict[str, str] = {}
    steps: List[dict] = []

    for spec in CRITICAL_PATHS:
        src = exported.get(spec.step_id)
        if src is None or not src.is_file():
            steps.append(
                {
                    "id": spec.step_id,
                    "name": spec.title,
                    "file": spec.filename,
                    "status": "failed",
                    "error": f"screenshot attachment '{spec.step_id}' not exported from xcresult",
                    "matchedMarkers": [],
                    "forbiddenFound": [],
                }
            )
            continue

        data = src.read_bytes()
        dims = png_dimensions(data)
        digest = sha256_bytes(data)
        dup = seen_hashes.get(digest)
        if dup is None:
            seen_hashes[digest] = spec.step_id

        dst = output_dir / spec.filename
        dst.write_bytes(data)
        steps.append(
            {
                "id": spec.step_id,
                "name": spec.title,
                "file": spec.filename,
                "bytes": len(data),
                "width": dims[0] if dims else 0,
                "height": dims[1] if dims else 0,
                "sha256": digest,
                "matchedMarkers": [f"xcuitest:{spec.step_id}"],
                "forbiddenFound": [],
                "duplicateOf": dup,
                "elapsedMs": total_ms,
                "status": "passed" if (dims is not None and dup is None) else "failed",
            }
        )

    manifest = {
        "platform": "ios",
        "gitSha": _current_git_sha(repo_root),
        "testTarget": DEFAULT_TEST_TARGET,
        "device": sim,
        "overlayDismissed": True,
        "generatedAtEpoch": int(time.time()),
        "steps": steps,
    }
    (output_dir / "manifest.json").write_text(
        json.dumps(manifest, ensure_ascii=False, indent=2) + "\n",
        encoding="utf-8",
    )
    return manifest


def parse_args(argv: Optional[Sequence[str]] = None) -> argparse.Namespace:
    p = argparse.ArgumentParser(description="iOS Simulator UI acceptance automation.")
    p.add_argument("--udid", default=None, help="Explicit iOS Simulator UDID")
    p.add_argument("--device-name", default=None, help="Preferred simulator name substring (e.g. 'iPhone 16')")
    p.add_argument("--output", type=Path, default=Path("device-auto-evidence/ios"), help="Output directory for screenshots and manifest.json")
    p.add_argument("--derived-data", type=Path, default=None, help="DerivedData directory for xcodebuild")
    p.add_argument("--skip-build", action="store_true", help="Use xcodebuild test-without-building")
    return p.parse_args(argv)


def main(argv: Optional[Sequence[str]] = None) -> int:
    args = parse_args(argv)
    repo_root = Path(__file__).resolve().parents[2]
    try:
        run_ios_acceptance(
            repo_root=repo_root,
            output_dir=args.output,
            udid=args.udid,
            device_name=args.device_name,
            derived_data=args.derived_data,
            skip_build=args.skip_build,
        )
    except SimError as exc:
        print(f"FAIL: {exc}", file=sys.stderr)
        return 1

    res = verify_manifest(args.output)
    if not res.ok:
        print("FAIL: iOS Simulator acceptance evidence verification failed:", file=sys.stderr)
        for line in res.failures:
            print(f"  - {line}", file=sys.stderr)
        return 1

    print("OK: iOS Simulator UI acceptance passed:")
    for line in res.summary_lines:
        print(line)
    return 0


if __name__ == "__main__":
    sys.exit(main())

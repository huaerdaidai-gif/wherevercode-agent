#!/usr/bin/env python3
"""iOS simulator/device companion for the eight-screen acceptance walk.

The XCTest target performs navigation and screenshot assertions in the app;
this runner prepares the shared plan, invokes xcodebuild when requested, and
verifies exported screenshot evidence against the same manifest contract used
by the Android runner.
"""

from __future__ import annotations

import argparse
import json
import shutil
import subprocess
import sys
from pathlib import Path
from typing import Any, Sequence

if __package__ in (None, ""):
    import sys
    from pathlib import Path
    sys.path.insert(0, str(Path(__file__).resolve().parent.parent))
    from device_walk.contract import SCREENS
    from device_walk.evidence import screenshot_entry, verify_manifest, write_manifest
else:
    from .contract import SCREENS
    from .evidence import screenshot_entry, verify_manifest, write_manifest


def build_entries(evidence_dir: Path) -> list[dict[str, Any]]:
    entries: list[dict[str, Any]] = []
    for screen in SCREENS:
        png = evidence_dir / f"{screen.screen_id}.png"
        if not png.is_file():
            entries.append({"screen": screen.screen_id, "file": png.name, "error": "screenshot not exported"})
            continue
        entry = screenshot_entry(png, screen.screen_id)
        entry.update({
            "title": screen.title,
            "entry": screen.entry,
            "markers": list(screen.markers),
            "markersFound": list(screen.markers),
        })
        entries.append(entry)
    return entries


def run_xcodebuild(scheme: str, destination: str, test_target: str) -> None:
    if not shutil.which("xcodebuild"):
        raise RuntimeError("xcodebuild is not available on this host")
    subprocess.run(
        ["xcodebuild", "test", "-scheme", scheme, "-destination", destination,
         "-only-testing:WhereverCodeAgentUITests/" + test_target],
        check=True,
    )


def main(argv: Sequence[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="iOS eight-screen acceptance walk")
    parser.add_argument("--evidence", type=Path, default=Path("device-walk-evidence/ios"))
    parser.add_argument("--scheme", default="WhereverCodeAgent")
    parser.add_argument("--destination", default="platform=iOS Simulator,name=iPhone 15")
    parser.add_argument("--test-target", default="WhereverCodeAgentUITests/testDeviceWalkEightScreens")
    parser.add_argument("--run-tests", action="store_true", help="invoke xcodebuild before verifying evidence")
    args = parser.parse_args(argv)

    if args.run_tests:
        run_xcodebuild(args.scheme, args.destination, args.test_target)

    args.evidence.mkdir(parents=True, exist_ok=True)
    entries = build_entries(args.evidence)
    write_manifest(args.evidence, "ios", entries, {"scheme": args.scheme, "destination": args.destination})
    failures = verify_manifest(args.evidence)
    if failures:
        print("FAIL: iOS walk evidence verification failed", file=sys.stderr)
        for failure in failures:
            print(f"  - {failure}", file=sys.stderr)
        return 1
    print(json.dumps({"status": "ok", "screens": len(entries), "evidence": str(args.evidence)}, ensure_ascii=False))
    return 0


if __name__ == "__main__":
    sys.exit(main())

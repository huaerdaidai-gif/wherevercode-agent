#!/usr/bin/env python3
"""Unified CLI for Android real-device (ADB) & iOS Simulator UI acceptance."""

from __future__ import annotations

import argparse
import sys
from pathlib import Path
from typing import Optional, Sequence

if __package__ in (None, ""):
    sys.path.insert(0, str(Path(__file__).resolve().parents[2]))

from scripts.device_auto import android_adb_acceptance, ios_sim_acceptance
from scripts.device_auto.common import verify_manifest


def main(argv: Optional[Sequence[str]] = None) -> int:
    parser = argparse.ArgumentParser(
        description="WhereverCode Agent UI acceptance runner (Android ADB / iOS Simulator / Verify)."
    )
    sub = parser.add_subparsers(dest="command", required=True)
    sub.add_parser("android", help="Run Android real-device ADB acceptance", add_help=False)
    sub.add_parser("ios", help="Run iOS Simulator acceptance", add_help=False)
    p_verify = sub.add_parser("verify", help="Verify an existing evidence directory")
    p_verify.add_argument("evidence_dir", type=Path, help="Directory containing manifest.json and step PNGs")

    args, rest = parser.parse_known_args(argv)
    if args.command == "android":
        return android_adb_acceptance.main(rest)
    if args.command == "ios":
        return ios_sim_acceptance.main(rest)
    if args.command == "verify":
        res = verify_manifest(args.evidence_dir)
        if not res.ok:
            print("FAIL: acceptance evidence verification failed:", file=sys.stderr)
            for failure in res.failures:
                print(f"  - {failure}", file=sys.stderr)
            return 1
        print("OK: acceptance evidence verified:")
        for line in res.summary_lines:
            print(line)
        return 0
    return 2


if __name__ == "__main__":
    sys.exit(main())

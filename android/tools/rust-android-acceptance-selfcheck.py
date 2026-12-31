#!/usr/bin/env python3
"""Android Rust wiring acceptance self-check (task de22a515, 2026-12-31).

Verifies, from the repo tree alone, that the acceptance prerequisites in
docs/rust-android-acceptance-20261231.md are present. It never claims a
device result: without --apk/--device those rows print NOT_RUN.

Exit code: 0 when no FAIL row, 1 otherwise. NOT_RUN does not pass a row;
it only means this script could not check it here.
"""
import argparse
import pathlib
import subprocess
import sys
import zipfile

FAILURES = []


def row(status, name, detail=""):
    print(f"{status} {name}" + (f" -- {detail}" if detail else ""))
    if status == "FAIL":
        FAILURES.append(name)


def read(root, rel):
    p = root / rel
    return p.read_text(encoding="utf-8", errors="replace") if p.is_file() else None


def check_source(root, require_channel):
    smoke = read(root, "android/app/src/main/java/wherevercode/agent/rustcore/CoreHandleSmoke.kt")
    if smoke is None:
        row("FAIL", "core-handle-smoke-present", "CoreHandleSmoke.kt missing")
    else:
        for needle in ("fun coreHandleSmoke(", "fun runCoreHandleSmoke()",
                       "RUST_CORE_LOAD_FAILED", "RUST_CORE_BINDING_ERROR",
                       "RUST_CORE_SMOKE_FAILED", "libwc_bindings.so"):
            row("PASS" if needle in smoke else "FAIL",
                f"smoke-contains:{needle}")

    test = read(root, "android/app/src/test/java/wherevercode/agent/rustcore/CoreHandleSmokeTest.kt")
    if test is None:
        row("FAIL", "core-handle-smoke-test-present", "CoreHandleSmokeTest.kt missing")
    else:
        for needle in ("successReturnsHealth",
                       "nativeLoadFailureIsExplicitAndFailClosed",
                       "linkageFailureIsExplicitAndFailClosed",
                       "smokeCheckFailureIsExplicitAndFailClosed"):
            row("PASS" if needle in test else "FAIL",
                f"unit-test:{needle}")

    device_test = read(
        root,
        "android/app/src/androidTest/java/wherevercode/agent/rustcore/RustCoreDeviceSmokeTest.kt")
    row("PASS" if device_test and "coreHandleSmoke()" in device_test else "FAIL",
        "device-smoke-test-present")

    gradle = read(root, "android/app/build.gradle.kts") or ""
    for needle in ("buildWcBindings", "libwc_bindings.so", "jniLibs"):
        row("PASS" if needle in gradle else "FAIL", f"gradle-wiring:{needle}")

    checklist = read(root, "docs/rust-android-acceptance-20261231.md")
    row("PASS" if checklist and "NOT_RUN" in checklist else "FAIL",
        "acceptance-checklist-present")

    # muse2 channel wiring is not in the 031881e9 baseline; only require
    # it when the build under test claims to include it.
    channel_hits = []
    for rel in ("android/app/src/main/java/wherevercode/agent/rustcore/CoreHandleSmoke.kt",):
        text = read(root, rel) or ""
        if "offerMention" in text and "mentionCodecRoundtrip" in text:
            channel_hits.append(rel)
    if channel_hits:
        row("PASS", "channel-wiring-present", ",".join(channel_hits))
    elif require_channel:
        row("FAIL", "channel-wiring-present",
            "offerMention/mentionCodecRoundtrip not found; section 4 cannot pass")
    else:
        row("NOT_RUN", "channel-wiring-present",
            "not in this tree; checklist section 4 stays NOT_RUN")


def check_apk(apk):
    if not apk:
        row("NOT_RUN", "apk-native-lib", "no --apk given")
        return
    try:
        names = zipfile.ZipFile(apk).namelist()
    except Exception as e:  # unreadable apk is a hard failure, not NOT_RUN
        row("FAIL", "apk-native-lib", f"cannot open apk: {e}")
        return
    hits = [n for n in names if n.endswith("libwc_bindings.so")]
    arm64 = [n for n in hits if "arm64-v8a" in n]
    row("PASS" if arm64 else "FAIL", "apk-native-lib",
        f"libwc_bindings.so entries: {hits or 'none'}")


def check_device(serial):
    if not serial:
        row("NOT_RUN", "device-reachable", "no --device given")
        return
    try:
        out = subprocess.run(
            ["adb", "-s", serial, "shell", "getprop", "ro.product.model"],
            capture_output=True, text=True, timeout=30)
        model = out.stdout.strip()
        row("PASS" if out.returncode == 0 and model else "FAIL",
            "device-reachable", model or out.stderr.strip())
    except Exception as e:
        row("FAIL", "device-reachable", str(e))


def main():
    ap = argparse.ArgumentParser(description=__doc__)
    ap.add_argument("--repo-root", default=".")
    ap.add_argument("--apk", default=None)
    ap.add_argument("--device", default=None, help="adb serial")
    ap.add_argument("--require-channel", action="store_true",
                    help="fail if muse2 channel wiring is absent")
    args = ap.parse_args()

    root = pathlib.Path(args.repo_root)
    if not (root / "android").is_dir():
        row("FAIL", "repo-root", f"{root} has no android/ directory")
        return 1
    check_source(root, args.require_channel)
    check_apk(args.apk)
    check_device(args.device)
    print(f"RESULT {'FAIL' if FAILURES else 'OK'} failures={len(FAILURES)}")
    return 1 if FAILURES else 0


if __name__ == "__main__":
    sys.exit(main())

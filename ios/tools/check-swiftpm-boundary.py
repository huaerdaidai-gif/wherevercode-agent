#!/usr/bin/env python3
"""Enforce the SwiftPM / Xcode boundary for the Rust FFI wiring.

RustCoreWiring.swift and RustCoreWiringTests.swift reference UniFFI
generated types (CoreHandle, ChannelMentionVerdict, ...) that exist only
in the CI-generated ios/Generated/WhereverCodeBindings.swift, linked
with WhereverCodeBindings.xcframework by the Xcode app/test targets.
They must therefore be EXCLUDED from the SwiftPM targets in
ios/Package.swift (exclude:, never sources:), and Package.swift must not
reference the generated bindings or the XCFramework. The Xcode project
must keep registering both files so the real FFI tests still run in the
Simulator gate. CI runs this guard (build-wc-bindings-ios.sh) and the
spm-tests job runs `swift test --package-path ios` on the result.

SPDX-License-Identifier: Apache-2.0
"""
import argparse
import re
import sys
from pathlib import Path

EXCLUDED = ("Services/RustCoreWiring.swift", "RustCoreWiringTests.swift",
            "Services/RustRuntimeWiring.swift", "RustRuntimeWiringTests.swift")
FORBIDDEN_IN_PACKAGE = ("Generated/WhereverCodeBindings", "WhereverCodeBindings.xcframework")


def exclude_spans(text):
    """Return (start, end) spans of every `exclude: [ ... ]` list."""
    spans = []
    for m in re.finditer(r"exclude\s*:\s*\[", text):
        depth = 1
        i = m.end()
        while i < len(text) and depth:
            if text[i] == "[":
                depth += 1
            elif text[i] == "]":
                depth -= 1
            i += 1
        spans.append((m.start(), i))
    return spans


def check(package_text, pbxproj_text):
    # Comments may legitimately name the Xcode-only artifacts; only
    # actual manifest code counts for the boundary.
    package_text = "\n".join(
        line for line in package_text.splitlines()
        if not line.lstrip().startswith("//")
    )
    errors = []
    spans = exclude_spans(package_text)
    if not spans:
        errors.append("Package.swift has no exclude: list")
    for entry in EXCLUDED:
        hits = [m.start() for m in re.finditer(re.escape('"%s"' % entry), package_text)]
        if not hits:
            errors.append("%s missing from Package.swift exclude list" % entry)
        for pos in hits:
            if not any(start <= pos < end for start, end in spans):
                errors.append("%s appears outside an exclude: list in Package.swift" % entry)
    if re.search(r"sources\s*:", package_text):
        for entry in EXCLUDED:
            # Any explicit sources: list naming the FFI files breaks SwiftPM.
            for m in re.finditer(r"sources\s*:\s*\[([^\]]*)\]", package_text, re.S):
                if entry in m.group(1):
                    errors.append("%s must not be in a SwiftPM sources: list" % entry)
    for bad in FORBIDDEN_IN_PACKAGE:
        if bad in package_text:
            errors.append("Package.swift must not reference %s (Xcode-only)" % bad)
    for name in ("RustCoreWiring.swift", "RustCoreWiringTests.swift",
                 "RustRuntimeWiring.swift", "RustRuntimeWiringTests.swift"):
        if name not in pbxproj_text:
            errors.append("%s missing from project.pbxproj (Xcode FFI path)" % name)
    return errors


def self_test():
    good_pkg = (
        '.target(path: "WhereverCodeAgent", exclude: ["Services/RustCoreWiring.swift", "Services/RustRuntimeWiring.swift"])\n'
        '.testTarget(path: "WhereverCodeAgentTests", exclude: ["RustCoreWiringTests.swift", "RustRuntimeWiringTests.swift"])\n'
    )
    good_pbx = "RustCoreWiring.swift RustCoreWiringTests.swift RustRuntimeWiring.swift RustRuntimeWiringTests.swift"
    assert check(good_pkg, good_pbx) == [], check(good_pkg, good_pbx)
    bad_sources = good_pkg.replace("exclude:", "sources:")
    assert check(bad_sources, good_pbx), "sources: variant must fail"
    bad_missing = good_pkg.replace('"RustCoreWiringTests.swift"', '"OtherTests.swift"')
    assert check(bad_missing, good_pbx), "missing exclude must fail"
    bad_gen = good_pkg + 'let x = "Generated/WhereverCodeBindings.swift"\n'
    assert check(bad_gen, good_pbx), "generated bindings in Package.swift must fail"
    assert check(good_pkg, ""), "missing pbxproj registration must fail"
    print("check-swiftpm-boundary self-test: ok")


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--root", default=".")
    ap.add_argument("--self-test", action="store_true")
    args = ap.parse_args()
    if args.self_test:
        self_test()
        return 0
    root = Path(args.root)
    pkg = (root / "ios/Package.swift").read_text()
    pbx = (root / "ios/WhereverCodeAgent.xcodeproj/project.pbxproj").read_text()
    errors = check(pkg, pbx)
    if errors:
        for e in errors:
            print("::error::swiftpm-boundary: %s" % e, file=sys.stderr)
        return 1
    print("swiftpm-boundary: RustCoreWiring excluded from SwiftPM, Xcode-only FFI path intact")
    return 0


if __name__ == "__main__":
    sys.exit(main())

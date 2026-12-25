#!/usr/bin/env python3
# b598 round2: shared path triggers Android+iOS substantive CI at final SHA (iOS queue-cancel retrigger).
"""Unified CI code coverage reporter and threshold gate.

Supports:
  - coverage-py : Python `coverage json` report (Server)
  - jacoco      : Android JaCoCo XML report
  - llvm-cov    : SwiftPM `swift test --enable-code-coverage` llvm-cov JSON
  - xccov       : Xcode `xcrun xccov view --report --json` report (iOS)

Exits 0 when line coverage >= --min, exits 1 (red gate) otherwise.
"""

from __future__ import annotations

import argparse
import json
import os
import sys
import xml.etree.ElementTree as ET
from dataclasses import dataclass
from typing import Any


@dataclass(frozen=True)
class FileCoverage:
    name: str
    covered: int
    total: int

    @property
    def percent(self) -> float:
        if self.total <= 0:
            return 0.0
        return (self.covered * 100.0) / self.total


@dataclass(frozen=True)
class CoverageSummary:
    suite: str
    fmt: str
    covered_lines: int
    total_lines: int
    files: list[FileCoverage]

    @property
    def percent(self) -> float:
        if self.total_lines <= 0:
            return 0.0
        return (self.covered_lines * 100.0) / self.total_lines

    def to_dict(self, min_threshold: float) -> dict[str, Any]:
        return {
            "suite": self.suite,
            "format": self.fmt,
            "covered_lines": self.covered_lines,
            "total_lines": self.total_lines,
            "line_coverage_percent": round(self.percent, 2),
            "threshold_percent": round(min_threshold, 2),
            "passed": self.percent >= min_threshold and self.total_lines > 0,
            "file_count": len(self.files),
        }


def parse_coverage_py(path: str, suite: str) -> CoverageSummary:
    with open(path, "r", encoding="utf-8") as fh:
        data = json.load(fh)
    totals = data.get("totals", {})
    covered = int(totals.get("covered_lines", 0))
    total = int(totals.get("num_statements", 0))
    files: list[FileCoverage] = []
    for fname, info in sorted((data.get("files") or {}).items()):
        s = info.get("summary") or {}
        files.append(
            FileCoverage(
                name=fname,
                covered=int(s.get("covered_lines", 0)),
                total=int(s.get("num_statements", 0)),
            )
        )
    if total == 0 and files:
        covered = sum(f.covered for f in files)
        total = sum(f.total for f in files)
    return CoverageSummary(suite=suite, fmt="coverage-py", covered_lines=covered, total_lines=total, files=files)


def parse_jacoco(path: str, suite: str) -> CoverageSummary:
    tree = ET.parse(path)
    root = tree.getroot()
    covered = 0
    missed = 0
    for counter in root.findall("counter"):
        if counter.attrib.get("type") == "LINE":
            covered = int(counter.attrib.get("covered", 0))
            missed = int(counter.attrib.get("missed", 0))
            break
    files: list[FileCoverage] = []
    for pkg in root.findall("package"):
        pkg_name = pkg.attrib.get("name", "")
        for sf in pkg.findall("sourcefile"):
            sf_name = sf.attrib.get("name", "")
            f_cov = 0
            f_miss = 0
            for counter in sf.findall("counter"):
                if counter.attrib.get("type") == "LINE":
                    f_cov = int(counter.attrib.get("covered", 0))
                    f_miss = int(counter.attrib.get("missed", 0))
                    break
            if f_cov + f_miss > 0:
                rel = f"{pkg_name}/{sf_name}" if pkg_name else sf_name
                files.append(FileCoverage(name=rel, covered=f_cov, total=f_cov + f_miss))
    total = covered + missed
    if total == 0 and files:
        covered = sum(f.covered for f in files)
        total = sum(f.total for f in files)
    return CoverageSummary(suite=suite, fmt="jacoco", covered_lines=covered, total_lines=total, files=files)


def parse_llvm_cov(path: str, suite: str, include_substr: str = "", exclude_substrs: list[str] | None = None) -> CoverageSummary:
    with open(path, "r", encoding="utf-8") as fh:
        raw = json.load(fh)
    excludes = [s for s in (exclude_substrs or []) if s]
    files: list[FileCoverage] = []
    data_list = raw.get("data") or []
    for entry in data_list:
        for fobj in entry.get("files") or []:
            fname = fobj.get("filename", "")
            if include_substr and include_substr not in fname:
                continue
            if any(ex in fname for ex in excludes):
                continue
            lines = (fobj.get("summary") or {}).get("lines") or {}
            cnt = int(lines.get("count", 0))
            cov = int(lines.get("covered", 0))
            if cnt > 0:
                files.append(FileCoverage(name=fname, covered=cov, total=cnt))
    if files:
        covered = sum(f.covered for f in files)
        total = sum(f.total for f in files)
    else:
        covered = 0
        total = 0
        for entry in data_list:
            lines = (entry.get("totals") or {}).get("lines") or {}
            covered += int(lines.get("covered", 0))
            total += int(lines.get("count", 0))
    return CoverageSummary(suite=suite, fmt="llvm-cov", covered_lines=covered, total_lines=total, files=files)


def parse_xccov(path: str, suite: str, target_name: str = "") -> CoverageSummary:
    with open(path, "r", encoding="utf-8") as fh:
        raw = json.load(fh)
    targets = raw.get("targets") or []
    selected = []
    for t in targets:
        name = t.get("name", "")
        if target_name:
            if name == target_name or target_name in name:
                selected.append(t)
        else:
            if not name.endswith(".xctest"):
                selected.append(t)
    if not selected and targets:
        selected = targets

    covered = 0
    total = 0
    files: list[FileCoverage] = []
    for t in selected:
        t_cov = int(t.get("coveredLines", 0))
        t_tot = int(t.get("executableLines", 0))
        covered += t_cov
        total += t_tot
        for fobj in t.get("files") or []:
            f_tot = int(fobj.get("executableLines", 0))
            f_cov = int(fobj.get("coveredLines", 0))
            if f_tot > 0:
                files.append(
                    FileCoverage(
                        name=fobj.get("path") or fobj.get("name") or "unknown",
                        covered=f_cov,
                        total=f_tot,
                    )
                )
    return CoverageSummary(suite=suite, fmt="xccov", covered_lines=covered, total_lines=total, files=files)


def render_markdown(summary: CoverageSummary, min_threshold: float, passed: bool) -> str:
    status = "PASS" if passed else "FAIL"
    lines = [
        f"### Coverage Gate: {summary.suite} ({status})",
        "",
        "| Metric | Value |",
        "| --- | --- |",
        f"| Line Coverage | **{summary.percent:.2f}%** ({summary.covered_lines}/{summary.total_lines}) |",
        f"| Minimum Threshold | **{min_threshold:.2f}%** |",
        f"| Files Measured | {len(summary.files)} |",
        f"| Gate Result | **{status}** |",
        "",
    ]
    if summary.files:
        ranked = sorted(summary.files, key=lambda f: (f.percent, -f.total))[:10]
        lines.append("<details><summary>Lowest-covered files (up to 10)</summary>\n")
        lines.append("| File | Covered / Total | Line % |")
        lines.append("| --- | ---: | ---: |")
        for f in ranked:
            short = f.name
            if len(short) > 80:
                short = "..." + short[-77:]
            lines.append(f"| `{short}` | {f.covered}/{f.total} | {f.percent:.1f}% |")
        lines.append("\n</details>\n")
    return "\n".join(lines)


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="Check code coverage against minimum threshold.")
    parser.add_argument("--format", required=True, choices=["coverage-py", "jacoco", "llvm-cov", "xccov"])
    parser.add_argument("--input", required=True, help="Path to coverage report file")
    parser.add_argument("--suite", required=True, help="Human-readable suite label (e.g. Server, Android, iOS)")
    parser.add_argument("--min", type=float, required=True, help="Minimum required line coverage percentage (0-100)")
    parser.add_argument("--target", default="", help="Target name filter for xccov (e.g. WhereverCodeAgent.app)")
    parser.add_argument("--include-substr", default="", help="Substring filter for llvm-cov file paths")
    parser.add_argument("--exclude-substr", action="append", default=[], help="Substring to exclude for llvm-cov file paths")
    parser.add_argument("--summary-file", default=os.environ.get("GITHUB_STEP_SUMMARY", ""), help="Markdown summary output file")
    parser.add_argument("--json-out", default="", help="Optional path to write structured summary JSON")
    args = parser.parse_args(argv)

    if not os.path.isfile(args.input):
        print(f"::error::Coverage report not found: {args.input}", file=sys.stderr)
        return 1

    if args.format == "coverage-py":
        summary = parse_coverage_py(args.input, args.suite)
    elif args.format == "jacoco":
        summary = parse_jacoco(args.input, args.suite)
    elif args.format == "llvm-cov":
        summary = parse_llvm_cov(args.input, args.suite, include_substr=args.include_substr, exclude_substrs=args.exclude_substr)
    else:
        summary = parse_xccov(args.input, args.suite, target_name=args.target)

    passed = summary.total_lines > 0 and summary.percent >= args.min

    print(
        f"[{summary.suite}] Line coverage: {summary.percent:.2f}% "
        f"({summary.covered_lines}/{summary.total_lines} lines across {len(summary.files)} files), "
        f"threshold: {args.min:.2f}%"
    )
    if summary.files:
        for f in sorted(summary.files, key=lambda x: (x.percent, -x.total))[:10]:
            print(f"  - {f.percent:5.1f}% ({f.covered:4d}/{f.total:<4d}) {f.name}")

    if args.summary_file:
        md = render_markdown(summary, args.min, passed)
        with open(args.summary_file, "a", encoding="utf-8") as sf:
            sf.write(md + "\n")

    if args.json_out:
        os.makedirs(os.path.dirname(os.path.abspath(args.json_out)), exist_ok=True)
        with open(args.json_out, "w", encoding="utf-8") as jf:
            json.dump(summary.to_dict(args.min), jf, indent=2, ensure_ascii=False)

    if summary.total_lines <= 0:
        print(f"::error::Coverage gate failed: {summary.suite} reported 0 executable lines.")
        return 1

    if not passed:
        print(
            f"::error::Coverage gate failed: {summary.suite} line coverage "
            f"{summary.percent:.2f}% is below threshold {args.min:.2f}%."
        )
        return 1

    print(
        f"::notice::Coverage gate passed: {summary.suite} line coverage "
        f"{summary.percent:.2f}% >= threshold {args.min:.2f}%."
    )
    return 0


if __name__ == "__main__":
    raise SystemExit(main())

#!/usr/bin/env python3
"""Shared contracts, UI hierarchy parsing, and screenshot evidence verification
for Android real-device (ADB) and iOS Simulator UI acceptance automation.

Critical paths (mirrored across Android real device and iOS Simulator):
  1. 01-launch         — App launch & home screen ready (no onboarding/permission overlay)
  2. 02-channel        — Team channel view (local or platform channel, never dead-end)
  3. 03-supervision    — Seat supervision dashboard (Control -> 监督 -> 席位监督)
  4. 04-pairing-entry  — Device pairing entry (Control -> 设备 -> ＋ 添加设备 -> 扫码/粘贴配对)

Anti-fake-green guarantees:
  - Every required step must exist in manifest.json with status == "passed".
  - Every screenshot must exist, be a decodable PNG with positive IHDR dimensions,
    and match its recorded SHA-256.
  - No two critical-path screenshots may share the same SHA-256 (blocks the
    "4 screenshots, 1 stuck welcome screen" failure mode).
  - Onboarding overlay must be explicitly confirmed dismissed.
  - No forbidden blocking markers may appear in any step's recorded findings.
"""

from __future__ import annotations

import hashlib
import json
import re
import struct
import xml.etree.ElementTree as ET
from dataclasses import dataclass, field
from pathlib import Path
from typing import Dict, List, Optional, Sequence, Tuple


@dataclass(frozen=True)
class StepSpec:
    step_id: str
    title: str
    filename: str
    required_any_markers: Tuple[str, ...]
    forbidden_markers: Tuple[str, ...] = ()


ONBOARDING_MARKERS: Tuple[str, ...] = (
    "开始使用 →",
    "稍后再看",
    "选择你的使用方向",
    "解锁手机执行能力",
    "准备完成",
)

CRITICAL_PATHS: Tuple[StepSpec, ...] = (
    StepSpec(
        step_id="01-launch",
        title="启动首页",
        filename="01-launch.png",
        required_any_markers=("今天想做什么？", "buttonMenu", "chat.input", "新对话", "发送"),
        forbidden_markers=ONBOARDING_MARKERS,
    ),
    StepSpec(
        step_id="02-channel",
        title="频道",
        filename="02-channel.png",
        required_any_markers=(
            "还没有频道",
            "新建频道",
            "本地频道",
            "私聊",
            "搜索频道",
            "channel.composer.input",
            "channels.empty.create",
        ),
        forbidden_markers=ONBOARDING_MARKERS + ("频道还没法连",),
    ),
    StepSpec(
        step_id="03-supervision",
        title="监督",
        filename="03-supervision.png",
        required_any_markers=("席位监督",),
        forbidden_markers=ONBOARDING_MARKERS,
    ),
    StepSpec(
        step_id="04-pairing-entry",
        title="配对入口",
        filename="04-pairing-entry.png",
        required_any_markers=(
            "扫码配对设备（推荐）",
            "粘贴设备配对链接…",
            "粘贴设备配对链接",
            "扫码连接",
            "输入配对码",
        ),
        forbidden_markers=ONBOARDING_MARKERS,
    ),
)

STEP_BY_ID: Dict[str, StepSpec] = {spec.step_id: spec for spec in CRITICAL_PATHS}

_BOUNDS_RE = re.compile(r"^\[(-?\d+),(-?\d+)\]\[(-?\d+),(-?\d+)\]$")


@dataclass(frozen=True)
class UiNode:
    text: str
    resource_id: str
    content_desc: str
    class_name: str
    package: str
    clickable: bool
    enabled: bool
    bounds: Optional[Tuple[int, int, int, int]]

    @property
    def center(self) -> Optional[Tuple[int, int]]:
        if self.bounds is None:
            return None
        x1, y1, x2, y2 = self.bounds
        return ((x1 + x2) // 2, (y1 + y2) // 2)

    @property
    def short_resource_id(self) -> str:
        if ":id/" in self.resource_id:
            return self.resource_id.split(":id/", 1)[1]
        return self.resource_id


def parse_bounds(raw: str) -> Optional[Tuple[int, int, int, int]]:
    """Parse Android uiautomator bounds string '[x1,y1][x2,y2]'."""
    if not raw:
        return None
    m = _BOUNDS_RE.match(raw.strip())
    if not m:
        return None
    x1, y1, x2, y2 = (int(m.group(i)) for i in range(1, 5))
    if x2 <= x1 or y2 <= y1:
        return None
    return (x1, y1, x2, y2)


def parse_uiautomator_xml(xml_text: str) -> List[UiNode]:
    """Parse Android `uiautomator dump` XML into a flat list of UiNode."""
    text = xml_text.strip()
    if not text:
        return []
    # `uiautomator dump /dev/tty` may prepend a status line before `<?xml` or `<hierarchy`.
    xml_start = text.find("<?xml")
    if xml_start == -1:
        xml_start = text.find("<hierarchy")
    if xml_start > 0:
        text = text[xml_start:]
    xml_end = text.rfind("</hierarchy>")
    if xml_end != -1:
        text = text[: xml_end + len("</hierarchy>")]
    root = ET.fromstring(text)
    nodes: List[UiNode] = []
    for elem in root.iter("node"):
        nodes.append(
            UiNode(
                text=(elem.attrib.get("text") or "").strip(),
                resource_id=(elem.attrib.get("resource-id") or "").strip(),
                content_desc=(elem.attrib.get("content-desc") or "").strip(),
                class_name=(elem.attrib.get("class") or "").strip(),
                package=(elem.attrib.get("package") or "").strip(),
                clickable=elem.attrib.get("clickable") == "true",
                enabled=elem.attrib.get("enabled", "true") == "true",
                bounds=parse_bounds(elem.attrib.get("bounds") or ""),
            )
        )
    return nodes


def find_node(
    nodes: Sequence[UiNode],
    *,
    text: Optional[str] = None,
    text_contains: Optional[str] = None,
    resource_id: Optional[str] = None,
    content_desc: Optional[str] = None,
    content_desc_contains: Optional[str] = None,
    require_bounds: bool = True,
) -> Optional[UiNode]:
    """Find the first matching UiNode in hierarchy order."""
    for node in nodes:
        if require_bounds and node.bounds is None:
            continue
        if text is not None and node.text != text:
            continue
        if text_contains is not None and text_contains not in node.text:
            continue
        if resource_id is not None:
            if node.resource_id != resource_id and node.short_resource_id != resource_id:
                continue
        if content_desc is not None and node.content_desc != content_desc:
            continue
        if content_desc_contains is not None and content_desc_contains not in node.content_desc:
            continue
        return node
    return None


def collect_visible_markers(nodes: Sequence[UiNode]) -> List[str]:
    """Collect distinct visible texts, content-descs, and short resource IDs."""
    seen: set[str] = set()
    result: List[str] = []
    for node in nodes:
        for val in (node.text, node.content_desc, node.short_resource_id):
            if val and val not in seen:
                seen.add(val)
                result.append(val)
    return result


def match_markers(
    visible_tokens: Sequence[str],
    candidates: Sequence[str],
) -> List[str]:
    """Return candidate markers that match any visible token (exact or substring)."""
    matched: List[str] = []
    for marker in candidates:
        for tok in visible_tokens:
            if marker == tok or marker in tok:
                matched.append(marker)
                break
    return matched


def png_dimensions(data: bytes) -> Optional[Tuple[int, int]]:
    """Return (width, height) if data is a valid PNG with an IHDR chunk."""
    if len(data) < 24 or data[:8] != b"\x89PNG\r\n\x1a\n":
        return None
    if data[12:16] != b"IHDR":
        return None
    width, height = struct.unpack(">II", data[16:24])
    if width <= 0 or height <= 0:
        return None
    return (width, height)


def sha256_bytes(data: bytes) -> str:
    return hashlib.sha256(data).hexdigest()


@dataclass
class VerifyResult:
    ok: bool
    failures: List[str] = field(default_factory=list)
    summary_lines: List[str] = field(default_factory=list)


def verify_manifest(
    output_dir: Path,
    required_step_ids: Optional[Sequence[str]] = None,
) -> VerifyResult:
    """Verify manifest.json and all required critical-path screenshot PNGs."""
    manifest_path = output_dir / "manifest.json"
    required = list(required_step_ids or [s.step_id for s in CRITICAL_PATHS])
    failures: List[str] = []

    if not manifest_path.is_file():
        return VerifyResult(ok=False, failures=[f"manifest.json not found at {manifest_path}"])

    try:
        manifest = json.loads(manifest_path.read_text(encoding="utf-8"))
    except json.JSONDecodeError as exc:
        return VerifyResult(ok=False, failures=[f"manifest.json is not valid JSON: {exc}"])

    if manifest.get("platform") not in ("android", "ios"):
        failures.append(f"invalid or missing platform: {manifest.get('platform')!r}")

    if manifest.get("overlayDismissed") is not True:
        failures.append("overlayDismissed must be true")

    steps_raw = manifest.get("steps")
    if not isinstance(steps_raw, list):
        return VerifyResult(ok=False, failures=["manifest.steps must be a list"])

    steps_by_id: Dict[str, dict] = {
        s.get("id"): s for s in steps_raw if isinstance(s, dict) and s.get("id")
    }

    seen_hashes: Dict[str, str] = {}
    summary_lines: List[str] = [
        f"platform={manifest.get('platform')} device={manifest.get('device')} gitSha={manifest.get('gitSha', 'unknown')}"
    ]

    for step_id in required:
        entry = steps_by_id.get(step_id)
        if entry is None:
            failures.append(f"missing required step in manifest: {step_id}")
            continue
        if entry.get("duplicateOf"):
            failures.append(f"step {step_id} marked as duplicateOf {entry.get('duplicateOf')}")
        if entry.get("status") != "passed":
            failures.append(f"step {step_id} did not pass (status={entry.get('status')!r}, error={entry.get('error')!r})")
            continue
        matched = entry.get("matchedMarkers") or []
        if not matched:
            failures.append(f"step {step_id} has no matched identity markers")
        forbidden = entry.get("forbiddenFound") or []
        if forbidden:
            failures.append(f"step {step_id} had forbidden markers visible: {forbidden}")

        filename = entry.get("file")
        if not filename:
            failures.append(f"step {step_id} missing screenshot filename")
            continue
        png_path = output_dir / filename
        if not png_path.is_file() or png_path.stat().st_size == 0:
            failures.append(f"missing or empty PNG for {step_id}: {png_path}")
            continue

        data = png_path.read_bytes()
        dims = png_dimensions(data)
        if dims is None:
            failures.append(f"invalid PNG header/IHDR for {step_id}: {png_path}")
            continue

        actual_sha = sha256_bytes(data)
        if entry.get("sha256") != actual_sha:
            failures.append(
                f"sha256 mismatch for {step_id}: manifest={entry.get('sha256')} actual={actual_sha}"
            )
        if actual_sha in seen_hashes:
            failures.append(
                f"duplicate screenshot bytes: {step_id} matches {seen_hashes[actual_sha]} (sha256={actual_sha[:12]})"
            )
        else:
            seen_hashes[actual_sha] = step_id

        summary_lines.append(
            f"  {step_id} ({filename}): {len(data)} bytes {dims[0]}x{dims[1]} "
            f"sha256={actual_sha[:12]} markers={matched}"
        )

    return VerifyResult(ok=not failures, failures=failures, summary_lines=summary_lines)

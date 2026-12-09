"""Evidence hashing, PNG checks and manifest verification for screen walks."""

from __future__ import annotations

import hashlib
import json
import re
import struct
from pathlib import Path
from typing import Any, Iterable

from .contract import REQUIRED_SCREEN_IDS, SCREEN_BY_ID


def sha256_bytes(data: bytes) -> str:
    return hashlib.sha256(data).hexdigest()


def sha1_bytes(data: bytes) -> str:
    return hashlib.sha1(data).hexdigest()


def png_dimensions(data: bytes) -> tuple[int, int] | None:
    if len(data) < 24 or data[:8] != b"\x89PNG\r\n\x1a\n":
        return None
    if data[8:12] != (13).to_bytes(4, "big") or data[12:16] != b"IHDR":
        return None
    width, height = struct.unpack(">II", data[16:24])
    return width, height


def screenshot_entry(file_path: Path, screen_id: str) -> dict[str, Any]:
    data = file_path.read_bytes()
    dimensions = png_dimensions(data)
    if dimensions is None:
        raise ValueError(f"{file_path} is not a valid PNG")
    width, height = dimensions
    if width <= 0 or height <= 0:
        raise ValueError(f"{file_path} has degenerate dimensions {dimensions}")
    return {
        "screen": screen_id,
        "file": file_path.name,
        "bytes": len(data),
        "width": width,
        "height": height,
        "sha256": sha256_bytes(data),
        "sha1": sha1_bytes(data),
    }


def xml_text_fragments(xml: str) -> list[str]:
    """Extract visible text and resource-id fragments from an Android UI dump."""
    fragments: list[str] = []
    for match in re.finditer(r'<node\b[^>]*>', xml):
        node = match.group(0)
        for attr in ("text", "content-desc", "resource-id"):
            value = re.search(rf'{attr}="([^"]*)"', node)
            if value and value.group(1):
                fragments.append(value.group(1))
    return fragments


def markers_present(xml: str, markers: Iterable[str]) -> list[str]:
    fragments = [fragment.lower() for fragment in xml_text_fragments(xml)]
    present: list[str] = []
    for marker in markers:
        needle = marker.lower()
        if any(needle in fragment for fragment in fragments):
            present.append(marker)
    return present


def verify_manifest(evidence_dir: Path) -> list[str]:
    """Verify screenshots, hashes, uniqueness and required screen markers."""
    failures: list[str] = []
    manifest_path = evidence_dir / "manifest.json"
    if not manifest_path.is_file():
        return [f"manifest.json not found under {evidence_dir}"]

    try:
        manifest = json.loads(manifest_path.read_text(encoding="utf-8"))
    except json.JSONDecodeError as exc:
        return [f"manifest.json is not valid JSON: {exc}"]

    entries = {entry.get("screen"): entry for entry in manifest.get("screens", [])}
    for screen_id in REQUIRED_SCREEN_IDS:
        entry = entries.get(screen_id)
        if entry is None:
            failures.append(f"missing screen entry: {screen_id}")
            continue
        png = evidence_dir / str(entry.get("file", ""))
        if not png.is_file() or png.stat().st_size == 0:
            failures.append(f"missing or empty screenshot: {screen_id} ({entry.get('file')})")
            continue
        data = png.read_bytes()
        dimensions = png_dimensions(data)
        if dimensions is None:
            failures.append(f"invalid PNG: {screen_id}")
        elif dimensions[0] <= 0 or dimensions[1] <= 0:
            failures.append(f"degenerate PNG dimensions: {screen_id}")
        actual_sha = sha256_bytes(data)
        if entry.get("sha256") != actual_sha:
            failures.append(f"sha256 mismatch: {screen_id}")
        if entry.get("bytes") != len(data):
            failures.append(f"byte-size mismatch: {screen_id}")
        if not entry.get("markersFound"):
            failures.append(f"no visible marker assertion recorded: {screen_id}")

    hashes = [entry.get("sha256") for entry in entries.values() if entry.get("sha256")]
    if len(hashes) != len(set(hashes)):
        failures.append("screenshot duplicate: two captured screens share the same PNG bytes")

    for screen_id, entry in entries.items():
        if screen_id not in SCREEN_BY_ID:
            failures.append(f"unknown screen in manifest: {screen_id}")
    return failures


def write_manifest(evidence_dir: Path, platform: str, entries: list[dict[str, Any]], extra: dict[str, Any]) -> Path:
    evidence_dir.mkdir(parents=True, exist_ok=True)
    manifest: dict[str, Any] = {"platform": platform, "screens": entries, **extra}
    path = evidence_dir / "manifest.json"
    path.write_text(json.dumps(manifest, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    return path

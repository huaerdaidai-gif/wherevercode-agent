"""Real-device (Android ADB) and Simulator (iOS) UI acceptance automation."""

from .common import (
    CRITICAL_PATHS,
    StepSpec,
    UiNode,
    VerifyResult,
    parse_bounds,
    parse_uiautomator_xml,
    png_dimensions,
    sha256_bytes,
    verify_manifest,
)

__all__ = [
    "CRITICAL_PATHS",
    "StepSpec",
    "UiNode",
    "VerifyResult",
    "parse_bounds",
    "parse_uiautomator_xml",
    "png_dimensions",
    "sha256_bytes",
    "verify_manifest",
]

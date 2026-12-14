#!/usr/bin/env python3
"""Guard: no new V5 product naming in cleaned surfaces.

Legacy identifiers that must keep working for migration (old service
names stopped/removed on upgrade & uninstall, legacy env fallback) are
allowlisted by exact substring; any other v5/V5 occurrence fails.
"""
import os, unittest
ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
FILES = [
 ".github/workflows/ios-70screen-build.yml",
 "android/app/build.gradle.kts",
 "android/app/src/main/java/wherevercode/agent/core/agent/PlatformAgent.kt",
 "OPEN_SOURCE_CONFIGURATION.md",
 "android/app/src/main/assets/install/install-hand.sh",
 "android/app/src/main/assets/install/install-hand.ps1",
 "android/app/src/main/assets/install/uninstall-hand.sh",
 "server/hand_server.py",
 "android/app/src/main/assets/install/hand_server.py",
]
ALLOW = ("com.wherevercode.v5-hand", "wherevercode-v5-hand",
         "v5-hand.service", "WHEREVERCODE_PLATFORM_V5_CHANNEL")
class NoV5Residue(unittest.TestCase):
    def test_cleaned_surfaces(self):
        bad = []
        for rel in FILES:
            with open(os.path.join(ROOT, rel), encoding="utf-8", errors="replace") as f:
                for i, line in enumerate(f, 1):
                    if "v5" in line.lower() and not any(a in line for a in ALLOW):
                        bad.append(f"{rel}:{i}: {line.strip()}")
        self.assertEqual(bad, [])
if __name__ == "__main__":
    unittest.main()

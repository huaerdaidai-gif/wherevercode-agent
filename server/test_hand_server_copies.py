#!/usr/bin/env python3
"""Guard: one Hand implementation, two install locations, byte-identical.

server/hand_server.py and the Android-bundled
android/app/src/main/assets/install/hand_server.py are the same file.
ACP discovery, pairing, mDNS/WebSocket/MCP, registry, self-update and
webhook delivery all live in this single implementation; acp_client.py
is imported opportunistically when it sits beside the file (server
install), and core Hand still runs standalone (bundled install).
Any change must land in both copies in the same commit.
"""

import hashlib
import os
import unittest

REPO_ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
SERVER_COPY = os.path.join(REPO_ROOT, "server", "hand_server.py")
BUNDLED_COPY = os.path.join(
    REPO_ROOT, "android", "app", "src", "main", "assets", "install",
    "hand_server.py",
)


def _digest(path):
    with open(path, "rb") as fh:
        return hashlib.sha256(fh.read()).hexdigest()


class HandServerCopiesTest(unittest.TestCase):
    def test_copies_are_byte_identical(self):
        self.assertEqual(
            _digest(SERVER_COPY), _digest(BUNDLED_COPY),
            "hand_server.py copies drifted; sync both in the same change",
        )


if __name__ == "__main__":
    unittest.main()

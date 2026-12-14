#!/usr/bin/env python3
"""Guard: one Hand implementation, two install locations, byte-identical.

server/hand_server.py and the Android-bundled
android/app/src/main/assets/install/hand_server.py are the same file.
ACP discovery, pairing, mDNS/WebSocket/MCP, registry, self-update and
webhook delivery all live in this single implementation; acp_client.py
ships beside both copies (bundled install included) so ACP discovery
works in standalone installs too; the two acp_client.py copies must
also stay byte-identical.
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

    def test_acp_client_bundled_and_identical(self):
        # Without acp_client.py beside the bundled hand_server.py, ACP
        # discovery is silently unavailable and ACP-only CLIs (e.g.
        # opencode) never appear in hello.
        bundled_acp = os.path.join(os.path.dirname(BUNDLED_COPY), "acp_client.py")
        server_acp = os.path.join(REPO_ROOT, "server", "acp_client.py")
        self.assertTrue(os.path.isfile(bundled_acp),
                        "acp_client.py missing from bundled install dir")
        self.assertEqual(_digest(server_acp), _digest(bundled_acp),
                         "acp_client.py copies drifted")


if __name__ == "__main__":
    unittest.main()

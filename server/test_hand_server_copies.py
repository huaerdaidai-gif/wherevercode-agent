#!/usr/bin/env python3
"""Guard: one Hand implementation, two install locations, byte-identical.

server/hand_server.py and the Android-bundled
android/app/src/main/assets/install/hand_server.py are the same file.
ACP discovery, pairing, mDNS/WebSocket/MCP, registry, self-update and
webhook delivery all live in this single implementation; acp_client.py
ships beside both copies (bundled install included) so ACP discovery
works in standalone installs too; the two acp_client.py copies must
also stay byte-identical. relay_tcp_client.py likewise ships beside
both copies so the outbound TCP relay (--tcp-relay) is not silently
unavailable in bundled installs; its copies must stay byte-identical.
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


    def test_relay_tcp_client_bundled_and_identical(self):
        # Without relay_tcp_client.py beside the bundled hand_server.py,
        # start_tcp_relay_bridge catches ImportError and the TCP relay is
        # silently unavailable in standalone/bundled installs.
        bundled = os.path.join(os.path.dirname(BUNDLED_COPY),
                               "relay_tcp_client.py")
        server = os.path.join(REPO_ROOT, "server", "relay_tcp_client.py")
        self.assertTrue(os.path.isfile(bundled),
                        "relay_tcp_client.py missing from bundled install dir")
        self.assertEqual(_digest(server), _digest(bundled),
                         "relay_tcp_client.py copies drifted")


if __name__ == "__main__":
    unittest.main()


class HandHostPythonCopiesTest(unittest.TestCase):
    """P0 embedded Hand: Chaquopy python copies must match server copies."""

    def test_python_copies_identical(self):
        for name in ("hand_server.py", "acp_client.py",
                     "relay_tcp_client.py", "relay_server.py"):
            server = os.path.join(REPO_ROOT, "server", name)
            embedded = os.path.join(
                REPO_ROOT, "android", "app", "src", "main", "python", name)
            self.assertTrue(os.path.isfile(embedded), name + " missing")
            self.assertEqual(_digest(server), _digest(embedded),
                             name + " embedded copy drifted")

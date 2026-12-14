#!/usr/bin/env python3
"""Guard against silent protocol drift between the two hand_server.py copies.

There are two Hand implementations in this repository and they are *not*
identical. Divergence audit (2026-12-14, main cb5afe7d): neither copy is a
superset or a trimmed variant of the other; they share a protocol core
(57 definitions byte-identical, 34 shared definitions differing) and each
carries features the other lacks:

- ``server/hand_server.py`` (4327 lines) -- the copy shipped with the
  platform server; uniquely carries agent discovery/probing
  (``AgentDiscoveryManager``, ``probe_*``, ACP adapter probing).
- ``android/app/src/main/assets/install/hand_server.py`` (4902 lines) -- the
  copy bundled in the Android app and installed onto target devices;
  uniquely carries in-app pairing-code approval, mDNS advertising,
  WebSocket/MCP serving, the extension registry, Hand self-update and
  webhook delivery.

Install scripts fall back between the two copies, so they are treated as
interchangeable installs despite the divergence. Whether to reunify them
(and which unique features move where) is a maintainer decision; this test
does not force the copies together, it only guards the shared protocol
surface below against further silent drift.

What must not drift silently is the shared wire protocol: error codes, frame
limits, discovery constants and the core seal/open + credential surface. This
test parses both files with ``ast`` (it does not import or execute them) and
fails when a shared protocol constant changes value on only one side, or when
a required shared name disappears from either copy. Intentional protocol
changes must update both copies (and this list) in the same change.
"""

import ast
import os
import unittest

REPO_ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
SERVER_COPY = os.path.join(REPO_ROOT, "server", "hand_server.py")
BUNDLED_COPY = os.path.join(
    REPO_ROOT, "android", "app", "src", "main", "assets", "install",
    "hand_server.py",
)

# Shared protocol constants whose literal values must match on both sides.
SHARED_CONSTANTS = [
    "CREDENTIAL_SIGNING_INFO",
    "CREDENTIAL_TTL_SECONDS",
    "DEFAULT_PORT",
    "ERR_AGENT_NOT_FOUND",
    "ERR_AGENT_TIMEOUT",
    "ERR_COMMAND_NOT_ALLOWED",
    "ERR_EXPIRED_CREDENTIAL",
    "ERR_INVALID_CREDENTIAL",
    "ERR_NOT_AUTHORIZED",
    "ERR_PAIR_CODE_CONSUMED",
    "ERR_PAIR_CODE_EXPIRED",
    "ERR_PAIR_CODE_LOCKED",
    "ERR_PAIR_CODE_WRONG",
    "ERR_PATH_NOT_ALLOWED",
    "ERR_REMOTE_CONTROLLED_STOP",
    "ERR_REVOKED_CREDENTIAL",
    "ERR_STALE_EPOCH",
    "ERR_STALE_GOAL_VERSION",
    "ERR_WRONG_FOLDER",
    "ERR_WRONG_TARGET",
    "ERR_WRONG_TASK",
    "HAND_DISCOVERY_PORT",
    "HAND_DISCOVERY_PROBE",
    "HKDF_INFO",
    "MAX_FRAME_BYTES",
    "PAIR_CODE_LENGTH",
    "PAIR_CODE_TTL_SECONDS",
]

# Shared protocol surface that must exist in both copies.
SHARED_NAMES = [
    "HandConnectionHandler",
    "HandDiscoveryResponder",
    "HandServer",
    "StateStore",
    "ThreadedHandServer",
    "build_hand_pairing_link",
    "canonical_folder",
    "canonical_payload",
    "derive_session_key",
    "derive_signing_key",
    "hkdf_sha256",
    "open_sealed",
    "parse_wire_credential",
    "read_frame",
    "seal",
    "verify_credential",
    "write_frame",
]


_MISSING = object()


def _literal(node):
    """Evaluate a literal or simple integer arithmetic (e.g. 4 * 1024 * 1024)."""
    try:
        return ast.literal_eval(node)
    except (ValueError, SyntaxError):
        pass
    if isinstance(node, ast.BinOp) and isinstance(
        node.op, (ast.Mult, ast.Add, ast.Sub)
    ):
        left, right = _literal(node.left), _literal(node.right)
        if type(left) is int and type(right) is int:
            if isinstance(node.op, ast.Mult):
                return left * right
            if isinstance(node.op, ast.Add):
                return left + right
            return left - right
    return _MISSING


def top_level(path):
    with open(path, encoding="utf-8") as fh:
        tree = ast.parse(fh.read(), filename=path)
    names = set()
    constants = {}
    for node in tree.body:
        if isinstance(node, (ast.FunctionDef, ast.AsyncFunctionDef, ast.ClassDef)):
            names.add(node.name)
        elif isinstance(node, ast.Assign):
            for target in node.targets:
                if isinstance(target, ast.Name):
                    names.add(target.id)
                    value = _literal(node.value)
                    if value is not _MISSING:
                        constants[target.id] = value
    return names, constants


class HandServerCopiesTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.server_names, cls.server_consts = top_level(SERVER_COPY)
        cls.bundled_names, cls.bundled_consts = top_level(BUNDLED_COPY)

    def test_shared_names_exist_in_both_copies(self):
        for name in SHARED_NAMES:
            self.assertIn(name, self.server_names, f"{name} missing in server copy")
            self.assertIn(name, self.bundled_names, f"{name} missing in bundled copy")

    def test_shared_constants_match(self):
        for name in SHARED_CONSTANTS:
            self.assertIn(name, self.server_consts, f"{name} not a literal in server copy")
            self.assertIn(name, self.bundled_consts, f"{name} not a literal in bundled copy")
            self.assertIs(
                type(self.server_consts[name]),
                type(self.bundled_consts[name]),
                f"{name} type drifted between hand_server.py copies",
            )
            self.assertEqual(
                self.server_consts[name],
                self.bundled_consts[name],
                f"{name} drifted between hand_server.py copies",
            )


if __name__ == "__main__":
    unittest.main()

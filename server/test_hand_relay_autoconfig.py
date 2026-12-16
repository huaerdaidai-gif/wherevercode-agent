#!/usr/bin/env python3
"""Relay auto-config source: serve args > env addr/token-file."""
import os
import sys
import tempfile
import unittest

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import hand_server as hs


class RelayAutoconfigTest(unittest.TestCase):
    def test_bare_start_no_config(self):
        self.assertEqual(("", ""), hs.resolve_tcp_relay_config("", "", env={}))

    def test_env_addr_and_token_file(self):
        with tempfile.NamedTemporaryFile("w", delete=False) as fh:
            fh.write("  file-secret\n")
            path = fh.name
        try:
            addr, secret = hs.resolve_tcp_relay_config("", "", env={
                "WHEREVERCODE_TCP_RELAY_ADDR": "192.0.2.5:18744",
                "WHEREVERCODE_TCP_RELAY_TOKEN_FILE": path,
            })
        finally:
            os.unlink(path)
        self.assertEqual("192.0.2.5:18744", addr)
        self.assertEqual("file-secret", secret)

    def test_explicit_args_win_over_env(self):
        addr, secret = hs.resolve_tcp_relay_config(
            "10.0.0.1:1", "arg-secret", env={
                "WHEREVERCODE_TCP_RELAY_ADDR": "192.0.2.5:18744",
                "WHEREVERCODE_TCP_RELAY_TOKEN": "env-secret",
            })
        self.assertEqual(("10.0.0.1:1", "arg-secret"), (addr, secret))

    def test_missing_token_file_is_empty_not_crash(self):
        addr, secret = hs.resolve_tcp_relay_config("", "", env={
            "WHEREVERCODE_TCP_RELAY_ADDR": "192.0.2.5:18744",
            "WHEREVERCODE_TCP_RELAY_TOKEN_FILE": "/nonexistent/token.txt",
        })
        self.assertEqual("192.0.2.5:18744", addr)
        self.assertEqual("", secret)


if __name__ == "__main__":
    unittest.main()

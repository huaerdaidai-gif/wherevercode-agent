#!/usr/bin/env python3
"""Tests for LAN discovery (task 74c00bc7 r2).

The App finds platforms on the same Wi-Fi by broadcasting the probe
`WHEREVERCODE-DISCOVER/1` on UDP 48765; the platform answers with its
name and base URL. The probe and the answer carry no secret: connecting
still needs a one-time pairing code redeemed at /pairing/redeem.

Runs against a real DiscoveryResponder bound to 127.0.0.1 on an
ephemeral port. No codes or tokens are printed.
"""

import json
import os
import socket
import sys
import unittest

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))

import platform  # noqa: E402
from platform import (  # noqa: E402
    DISCOVERY_PORT,
    DISCOVERY_PROBE,
    DiscoveryResponder,
    build_discovery_announcement,
    is_discovery_probe,
)


def _send_recv(payload, port, timeout=2.0):
    sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    sock.settimeout(timeout)
    try:
        sock.sendto(payload, ("127.0.0.1", port))
        data, _peer = sock.recvfrom(4096)
        return data
    finally:
        sock.close()


class DiscoveryContractTests(unittest.TestCase):
    def test_probe_predicate(self):
        self.assertTrue(is_discovery_probe(DISCOVERY_PROBE))
        self.assertTrue(is_discovery_probe(bytearray(DISCOVERY_PROBE)))
        self.assertFalse(is_discovery_probe(b"WHEREVERCODE-DISCOVER/2"))
        self.assertFalse(is_discovery_probe(b""))
        self.assertFalse(is_discovery_probe(b'{"type":"wherevercode-platform"}'))
        self.assertFalse(is_discovery_probe(None))
        self.assertEqual(DISCOVERY_PORT, 48765)

    def test_announcement_shape(self):
        ann = build_discovery_announcement("http://192.168.1.7:8765")
        self.assertEqual(ann["type"], "wherevercode-platform")
        self.assertEqual(ann["version"], 1)
        self.assertEqual(ann["name"], "WhereverCode-Platform")
        self.assertEqual(ann["base_url"], "http://192.168.1.7:8765")
        self.assertTrue(ann["requires_pairing"])


class DiscoveryResponderTests(unittest.TestCase):
    def setUp(self):
        self.responder = DiscoveryResponder(host="127.0.0.1", port=0,
                                            http_port=8765)
        self.responder.start()
        self.port = self.responder.port

    def tearDown(self):
        self.responder.stop()

    def test_answers_probe_with_announcement(self):
        raw = _send_recv(DISCOVERY_PROBE, self.port)
        ann = json.loads(raw.decode("utf-8"))
        self.assertEqual(ann["type"], "wherevercode-platform")
        self.assertEqual(ann["version"], 1)
        self.assertEqual(ann["name"], "WhereverCode-Platform")
        self.assertEqual(ann["base_url"], "http://127.0.0.1:8765")
        self.assertTrue(ann["requires_pairing"])

    def test_ignores_non_probe(self):
        sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        sock.settimeout(0.7)
        try:
            sock.sendto(b"hello", ("127.0.0.1", self.port))
            with self.assertRaises(socket.timeout):
                sock.recvfrom(4096)
        finally:
            sock.close()

    def test_answers_repeated_probes(self):
        for _ in range(2):
            raw = _send_recv(DISCOVERY_PROBE, self.port)
            ann = json.loads(raw.decode("utf-8"))
            self.assertEqual(ann["base_url"], "http://127.0.0.1:8765")

    def test_announcement_for_loopback(self):
        ann = self.responder.announcement_for(("127.0.0.1", 12345))
        self.assertEqual(ann["base_url"], "http://127.0.0.1:8765")

    def test_stop_is_idempotent(self):
        self.responder.stop()
        self.responder.stop()
        self.assertFalse(self.responder._thread is not None
                         and self.responder._thread.is_alive())


if __name__ == "__main__":
    unittest.main()

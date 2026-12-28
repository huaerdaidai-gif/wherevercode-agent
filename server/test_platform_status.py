"""Tests for platform_status: auth口径, field completeness, no leaks."""

import os
import sys
import tempfile
import time
import unittest

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))

import platform_status


class _FakeStore:
    db_path = None

    def __init__(self, agent=None, error=None):
        self._agent = agent
        self._error = error

    def authenticate(self, token):
        if self._error is not None:
            raise self._error
        return self._agent


class _AuthError(Exception):
    code = "invalid_token"
    message = "令牌无效或已失效"


class _FakeHandler:
    def __init__(self, headers=None):
        self.headers = headers or {}
        self.sent = None

    def _send_json(self, status, obj):
        self.sent = (status, obj)


class PlatformStatusTest(unittest.TestCase):
    def setUp(self):
        platform_status.configure_persistence(None)
        platform_status._reset_http_error_events()

    def tearDown(self):
        platform_status._reset_http_error_events()
        platform_status.configure_persistence(None)

    def test_missing_token_401(self):
        handler = _FakeHandler()
        platform_status.handle_get(handler, _FakeStore(), "WhereverCode", "1.3.0")
        self.assertEqual(handler.sent[0], 401)
        self.assertEqual(handler.sent[1]["error"], "need_token")

    def test_invalid_token_401(self):
        handler = _FakeHandler({"Authorization": "Bearer v5_bad"})
        store = _FakeStore(error=_AuthError())
        platform_status.handle_get(handler, store, "WhereverCode", "1.3.0")
        self.assertEqual(handler.sent[0], 401)
        self.assertEqual(handler.sent[1]["error"], "invalid_token")

    def test_agent_scope_forbidden(self):
        handler = _FakeHandler({"Authorization": "Bearer v5_ok"})
        store = _FakeStore(agent={"id": "muse3", "scopes": ["agent"]})
        platform_status.handle_get(handler, store, "WhereverCode", "1.3.0")
        self.assertEqual(handler.sent[0], 403)

    def test_coordinator_fields_complete_no_leaks(self):
        handler = _FakeHandler({"Authorization": "Bearer v5_ok"})
        store = _FakeStore(agent={"id": "muse", "scopes": ["coordinator"]})
        with tempfile.TemporaryDirectory() as tmp:
            store.db_path = os.path.join(tmp, "v5.db")
            platform_status.handle_get(
                handler, store, "WhereverCode", "1.3.0")
        status, body = handler.sent
        self.assertEqual(status, 200)
        self.assertTrue(body["ok"])
        self.assertEqual(body["version"], "1.3.0")
        self.assertGreaterEqual(body["uptime_seconds"], 0)
        self.assertTrue(body["started_at"])
        for section, keys in (
                ("cpu", ("cpu_count", "load_1m", "load_ratio_1m")),
                ("memory", ("total_bytes", "available_bytes", "used_percent")),
                ("disk", ("total_bytes", "used_bytes", "free_bytes",
                          "used_percent")),
                ("backup", ("last_backup_at",)),
                ("http_errors_24h", ("window_hours", "origin_count_530",
                                     "edge_count_530", "count_5xx",
                                     "source", "persistent", "complete",
                                     "origin_complete",
                                     "reset_on_restart", "dropped",
                                     "edge_530_covered"))):
            self.assertIn(section, body)
            for key in keys:
                self.assertIn(key, body[section])
        text = repr(body)
        self.assertNotIn("v5_ok", text)
        self.assertNotIn(tmp, text)

    def test_owner_scope_allowed(self):
        handler = _FakeHandler({"Authorization": "Bearer v5_ok"})
        store = _FakeStore(agent={"id": "app", "scopes": ["owner"]})
        platform_status.handle_get(handler, store, "WhereverCode", "1.3.0")
        self.assertEqual(handler.sent[0], 200)

    def test_http_error_counts_24h(self):
        now = time.time()
        platform_status.record_http_status(530, now - 60)
        platform_status.record_http_status(502, now - 120)
        platform_status.record_http_status(200, now - 30)
        platform_status.record_http_status(500, now - 25 * 3600)
        counts = platform_status.http_error_counts_24h(now)
        self.assertEqual(counts["origin_count_530"], 1)
        self.assertEqual(counts["count_5xx"], 2)
        # No persistence configured: in-process only, said plainly.
        self.assertEqual(counts["source"], "origin_in_process")
        self.assertFalse(counts["persistent"])
        self.assertTrue(counts["reset_on_restart"])
        self.assertFalse(counts["origin_complete"])
        self.assertFalse(counts["complete"])
        self.assertIsNone(counts["edge_count_530"])
        self.assertFalse(counts["edge_530_covered"])

    def test_persistent_counts_survive_restart(self):
        now = time.time()
        with tempfile.TemporaryDirectory() as tmp:
            db_path = os.path.join(tmp, "v5.db")
            self.assertTrue(
                platform_status.configure_persistence(db_path))
            platform_status.record_http_status(530, now - 60)
            platform_status.record_http_status(502, now - 120)
            platform_status.record_http_status(200, now - 30)
            platform_status.record_http_status(500, now - 25 * 3600)
            platform_status._simulate_restart_for_test()
            counts = platform_status.http_error_counts_24h(now)
        self.assertEqual(counts["origin_count_530"], 1)
        self.assertEqual(counts["count_5xx"], 2)
        self.assertEqual(counts["source"], "origin_persistent")
        self.assertTrue(counts["persistent"])
        self.assertFalse(counts["reset_on_restart"])
        self.assertTrue(counts["origin_complete"])
        # Edge 530 still uncovered: never presented as complete.
        self.assertFalse(counts["complete"])
        self.assertIsNone(counts["edge_count_530"])
        self.assertFalse(counts["edge_530_covered"])

    def test_persistent_dropped_survives_restart(self):
        now = time.time()
        old_cap = platform_status._MAX_EVENTS
        platform_status._MAX_EVENTS = 2
        try:
            with tempfile.TemporaryDirectory() as tmp:
                db_path = os.path.join(tmp, "v5.db")
                self.assertTrue(
                    platform_status.configure_persistence(db_path))
                for offset in (30, 20, 10):
                    platform_status.record_http_status(
                        502, now - offset)
                platform_status._simulate_restart_for_test()
                counts = platform_status.http_error_counts_24h(now)
        finally:
            platform_status._MAX_EVENTS = old_cap
        self.assertEqual(counts["count_5xx"], 2)
        self.assertEqual(counts["dropped"], 1)
        self.assertFalse(counts["origin_complete"])
        self.assertFalse(counts["complete"])

    def test_persistence_failure_falls_back_in_process(self):
        now = time.time()
        with tempfile.TemporaryDirectory() as tmp:
            # A directory is not an openable SQLite file.
            self.assertFalse(platform_status.configure_persistence(tmp))
            platform_status.record_http_status(530, now - 60)
            counts = platform_status.http_error_counts_24h(now)
        self.assertEqual(counts["origin_count_530"], 1)
        self.assertEqual(counts["count_5xx"], 1)
        self.assertEqual(counts["source"], "origin_in_process")
        self.assertFalse(counts["persistent"])
        self.assertTrue(counts["reset_on_restart"])
        self.assertFalse(counts["origin_complete"])
        self.assertFalse(counts["complete"])

    def test_degraded_marker_survives_restart_and_db_recovery(self):
        now = time.time()
        with tempfile.TemporaryDirectory() as tmp:
            db_path = os.path.join(tmp, "v5.db")
            self.assertTrue(
                platform_status.configure_persistence(db_path))
            platform_status.record_http_status(502, now - 120)
            # DB becomes unopenable (path replaced by a directory):
            # the 530 lands only in the in-process fallback ring.
            os.rename(db_path, db_path + ".saved")
            os.mkdir(db_path)
            platform_status.record_http_status(530, now - 60)
            counts = platform_status.http_error_counts_24h(now)
            self.assertFalse(counts["origin_complete"])
            self.assertTrue(counts["degraded"])
            # Restart while DB still down: fallback ring and the
            # in-memory failure timestamp are lost.
            platform_status._simulate_restart_for_test()
            # DB recovers with only the pre-failure rows.
            os.rmdir(db_path)
            os.rename(db_path + ".saved", db_path)
            self.assertTrue(
                platform_status.configure_persistence(db_path))
            counts = platform_status.http_error_counts_24h(now)
            # The lost fallback event must keep origin incomplete:
            # recovery must not flip origin_complete back to True.
            self.assertTrue(counts["persistent"])
            self.assertFalse(counts["origin_complete"])
            self.assertTrue(counts["degraded"])
            self.assertIsNotNone(counts["last_persistence_failure_at"])
            self.assertFalse(counts["complete"])
            self.assertIsNone(counts["edge_count_530"])
            self.assertFalse(counts["edge_530_covered"])
            # A further restart still must not misreport complete
            # (marker migrated into the DB meta table).
            platform_status._simulate_restart_for_test()
            counts = platform_status.http_error_counts_24h(now)
            self.assertTrue(counts["persistent"])
            self.assertFalse(counts["origin_complete"])
            self.assertTrue(counts["degraded"])

    def test_marker_not_deleted_before_commit(self):
        # GPT round-3: staging the marker into meta must not delete
        # the sidecar; only a successful commit may. A commit
        # failure / crash in between keeps the marker for retry.
        now = time.time()
        with tempfile.TemporaryDirectory() as tmp:
            db_path = os.path.join(tmp, "v5.db")
            self.assertTrue(
                platform_status.configure_persistence(db_path))
            marker_path = db_path + ".platform-status-degraded"
            with open(marker_path, "w", encoding="utf-8") as handle:
                handle.write(repr(now - 60))
            with platform_status._lock:
                conn = platform_status._connect_locked()
                try:
                    pending = platform_status._absorb_degraded_marker_locked(conn)
                    # Staged in the transaction, sidecar still present.
                    self.assertEqual(pending, marker_path)
                    self.assertTrue(os.path.exists(marker_path))
                    conn.rollback()  # simulated commit failure / crash
                finally:
                    conn.close()
            self.assertTrue(os.path.exists(marker_path))
            # Next successful configure commits, then deletes.
            self.assertTrue(
                platform_status.configure_persistence(db_path))
            self.assertFalse(os.path.exists(marker_path))
            counts = platform_status.http_error_counts_24h(now)
            self.assertFalse(counts["origin_complete"])
            self.assertTrue(counts["degraded"])

    def test_backup_env_and_unconfigured(self):
        self.assertIsNone(platform_status._last_backup_at({}))
        stamp = platform_status._last_backup_at(
            {"V5_LAST_BACKUP_AT": "1798200000"})
        self.assertEqual(stamp, 1798200000.0)
        with tempfile.TemporaryDirectory() as tmp:
            path = os.path.join(tmp, "backup.db")
            with open(path, "w", encoding="utf-8") as handle:
                handle.write("x")
            found = platform_status._last_backup_at({"V5_BACKUP_DIR": tmp})
            self.assertAlmostEqual(found, os.path.getmtime(path), places=3)

    def test_cpu_fields_without_getloadavg(self):
        # Termux/Android has no os.getloadavg: module must import and
        # _cpu_fields must degrade to null load fields, not raise.
        saved = getattr(os, "getloadavg", None)
        if saved is not None:
            del os.getloadavg
        try:
            fields = platform_status._cpu_fields()
        finally:
            if saved is not None:
                os.getloadavg = saved
        self.assertIsNone(fields["load_1m"])
        self.assertIsNone(fields["load_5m"])
        self.assertIsNone(fields["load_15m"])
        self.assertIsNone(fields["load_ratio_1m"])
        self.assertIn("cpu_count", fields)

    def test_cpu_fields_with_getloadavg_unchanged(self):
        fields = platform_status._cpu_fields(
            getloadavg=lambda: (2.0, 1.0, 0.5), cpu_count=lambda: 4)
        self.assertEqual(fields["cpu_count"], 4)
        self.assertEqual(fields["load_1m"], 2.0)
        self.assertEqual(fields["load_ratio_1m"], 0.5)


if __name__ == "__main__":
    unittest.main()

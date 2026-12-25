"""Host integration tests for autopilot wiring (a3c7decf round2).

Covers what the pure plan() tests cannot: scan_once order, judge
wiring at the production entry (wait / bad output / factual
cleanup not vetoed), per-channel candidate filtering with
eligibility fallback, CAS conflict stop, zombie idempotence.
"""
import os
import sqlite3
import tempfile
import threading
import unittest

from task_watchdog_host import (WatchdogHost, _command_judge,
                                start_task_watchdog)

T0 = 1_000_000.0
OLD = T0 - 3600


class _FakeStore:
    def __init__(self):
        self._lock = threading.Lock()
        self._conn = sqlite3.connect(":memory:", check_same_thread=False)
        self._conn.row_factory = sqlite3.Row
        self._conn.executescript(
            "CREATE TABLE tasks (task_id TEXT, title TEXT, state TEXT,"
            " kind TEXT, assignee_id TEXT, claimed_by_id TEXT,"
            " parent_id TEXT, version INTEGER, round INTEGER,"
            " updated_at REAL, created_at REAL, lease_until REAL,"
            " channel_id TEXT, project_id TEXT, verdict TEXT,"
            " reviewed_at REAL);"
            "CREATE TABLE task_events (task_id TEXT, at REAL, kind TEXT);")
        self.posts = []
        self.reassigns = []
        self.cancels = []
        self.cancel_attempts = []  # (task_id, expected_version)
        self.order = []
        # channel -> member seat ids; None = everyone member
        self.members = None
        # seats coordinator rejects as non-member despite filter
        self.reject = set()

    def add(self, task_id, state="queued", kind="work", assignee="muse1",
            claimed_by=None, parent_id=None, version=1, updated=OLD,
            channel="chan1", lease_until=None):
        self._conn.execute(
            "INSERT INTO tasks VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,NULL,NULL)",
            (task_id, task_id, state, kind, assignee, claimed_by,
             parent_id, version, 1, updated, updated, lease_until,
             channel, channel))
        self._conn.commit()

    def list_agents(self):
        return [{"id": s, "enabled": 1, "scopes": "agent",
                 "roles": "dev,review"}
                for s in ("muse", "muse1", "muse2", "muse3", "chatgpt")]

    def get_member_role(self, channel_id, agent_id):
        if self.members is not None:
            if agent_id not in self.members.get(channel_id, set()):
                return None
        return "member"

    def post_message(self, agent_id, name, channel_id, text,
                     mentions=None, idempotency_key=None):
        self.posts.append({"channel": channel_id, "text": text,
                           "mentions": mentions, "key": idempotency_key})
        return {"id": "m1"}

    def expire_leases(self):
        with self._lock:
            return self._expire_leases()

    def _expire_leases(self):
        self.order.append("expire_leases")
        self._conn.execute(
            "UPDATE tasks SET state='queued', claimed_by_id=NULL,"
            " version=version+1 WHERE state='claimed'"
            " AND lease_until IS NOT NULL AND lease_until<=?", (T0,))
        self._conn.commit()

    def coordinator_reassign_task(self, agent_id, task_id, new_seat,
                                  reason, expected_version=None,
                                  unrestricted=False):
        self.order.append(f"reassign:{task_id}:{new_seat}")
        row = self._conn.execute(
            "SELECT version, channel_id FROM tasks WHERE task_id=?",
            (task_id,)).fetchone()
        if new_seat in self.reject or \
                self.get_member_role(row["channel_id"], new_seat) is None:
            err = RuntimeError("assignee_not_member")
            err.code = "assignee_not_member"
            raise err
        if row["version"] != expected_version:
            raise RuntimeError("stale_version")
        self._conn.execute(
            "UPDATE tasks SET assignee_id=?, version=version+1"
            " WHERE task_id=?", (new_seat, task_id))
        self._conn.commit()
        self.reassigns.append((task_id, new_seat))
        return {"ok": True}

    def coordinator_cancel_task(self, agent_id, task_id, reason,
                                expected_version=None, unrestricted=False):
        self.cancel_attempts.append((task_id, expected_version))
        row = self._conn.execute(
            "SELECT version FROM tasks WHERE task_id=?",
            (task_id,)).fetchone()
        if expected_version is not None and \
                row["version"] != expected_version:
            err = RuntimeError("stale_version")
            err.code = "stale_version"
            raise err
        self.cancels.append(task_id)
        self._conn.execute(
            "UPDATE tasks SET state='cancelled', version=version+1"
            " WHERE task_id=?", (task_id,))
        self._conn.commit()
        return {"ok": True}


def _host(store, **kw):
    kw.setdefault("judge", lambda a, s: "go")
    d = tempfile.mkdtemp()
    return WatchdogHost(store, os.path.join(d, "watchdog.db"),
                        clock=lambda: T0, **kw)


class AutopilotHost(unittest.TestCase):
    def test_scan_once_order_expire_before_watchdog_scan(self):
        store = _FakeStore()
        host = _host(store)
        orig = host.watchdog.scan
        host.watchdog.scan = lambda snaps, now: (
            store.order.append("watchdog_scan") or [])
        host.scan_once(T0)
        self.assertEqual(store.order[0], "expire_leases")
        self.assertIn("watchdog_scan", store.order)

    def test_judge_wait_and_bad_output_block_ambiguous(self):
        for judge in (lambda a, s: "wait",
                      lambda a, s: (_ for _ in ()).throw(ValueError())):
            store = _FakeStore()
            store.add("p", state="reviewing", assignee="muse1")
            store.add("w", kind="review", parent_id="p",
                      assignee="chatgpt")
            done = _host(store, judge=judge)._autopilot_once(T0)
            self.assertEqual(store.reassigns, [])
            self.assertEqual([a.kind for a in done], [])
        store = _FakeStore()
        store.add("p", state="reviewing", assignee="muse1")
        store.add("w", kind="review", parent_id="p", assignee="chatgpt")
        _host(store, judge=lambda a, s: "go")._autopilot_once(T0)
        self.assertEqual(len(store.reassigns), 1)

    def test_judge_cannot_veto_zombie_cleanup(self):
        store = _FakeStore()
        store.add("p", state="approved", assignee="muse1")
        store.add("r", state="queued", kind="review", parent_id="p",
                  assignee="chatgpt")
        _host(store, judge=lambda a, s: "wait")._autopilot_once(T0)
        self.assertEqual(store.cancels, ["r"])

    def test_command_judge_go_wait_and_bad(self):
        import sys
        go = _command_judge(f"{sys.executable} -c \"print('go')\"")
        wait = _command_judge(f"{sys.executable} -c \"print('wait')\"")
        bad = _command_judge(f"{sys.executable} -c \"print('maybe')\"")
        from task_autopilot import Action, Snap
        a, s = Action("reassign", "w", "queued_stale"), Snap("w")
        self.assertEqual(go(a, s), "go")
        self.assertEqual(wait(a, s), "wait")
        with self.assertRaises(ValueError):
            bad(a, s)

    def test_review_candidates_filtered_by_task_channel(self):
        store = _FakeStore()
        store.members = {"chan1": {"muse", "muse1", "muse3", "chatgpt"}}
        store.add("p", state="reviewing", assignee="muse1")
        store.add("r", state="queued", kind="review", parent_id="p",
                  assignee="chatgpt")
        _host(store)._autopilot_once(T0)
        # muse2 is idle but not a chan1 member: never offered.
        self.assertEqual(store.reassigns, [("r", "muse3")])

    def test_eligibility_rejection_falls_back_to_next_candidate(self):
        store = _FakeStore()
        store.reject = {"muse2"}
        store.add("p", state="reviewing", assignee="muse1")
        store.add("r", state="queued", kind="review", parent_id="p",
                  assignee="chatgpt")
        _host(store)._autopilot_once(T0)
        self.assertEqual(store.reassigns, [("r", "muse3")])

    def test_cas_conflict_stops_without_fallback(self):
        store = _FakeStore()
        store.add("p", state="reviewing", assignee="muse1")
        store.add("w", kind="review", parent_id="p",
                  assignee="chatgpt", version=5)
        host = _host(store)
        orig = store.coordinator_reassign_task
        def racing(*args, **kw):
            store._conn.execute(
                "UPDATE tasks SET version=version+1 WHERE task_id='w'")
            store._conn.commit()
            return orig(*args, **kw)
        store.coordinator_reassign_task = racing
        done = host._autopilot_once(T0)
        self.assertEqual(store.reassigns, [])
        self.assertEqual([a for a in done if a.kind == "reassign"], [])
        attempts = [o for o in store.order if o.startswith("reassign:")]
        self.assertEqual(len(attempts), 1)

    def test_production_entry_judge_cmd_wiring(self):
        # 生产入口：start_task_watchdog 读 V5_AUTOPILOT_JUDGE_CMD
        # 并把命令 judge 接入扫描路径（go 执行 / wait 等待）。
        import sys
        for verdict, expect in (("go", 1), ("wait", 0)):
            store = _FakeStore()
            # needs_decision escalate 是模糊动作（post），watchdog
            # 本身不处理，落账只能来自 autopilot+judge 路径。
            store.add("w", state="needs_decision", assignee="muse1")
            d = tempfile.mkdtemp()
            runner = start_task_watchdog(
                store, os.path.join(d, "platform.db"),
                environ={
                    "V5_WATCHDOG_INTERVAL": "3600",
                    "V5_AUTOPILOT_JUDGE_CMD":
                        f"{sys.executable} -c \"print('{verdict}')\"",
                })
            try:
                self.assertIsNotNone(runner.host.judge)
                # runner 首轮 scan 即生产路径；等其落账后断言。
                import time
                for _ in range(100):
                    if len(store.posts) >= expect and expect:
                        break
                    time.sleep(0.05)
                time.sleep(0.3)
                self.assertEqual(len(store.posts), expect, verdict)
            finally:
                runner.stop()

    def test_production_entry_no_judge_fail_closed(self):
        # 未配置 judge：judge=off，模糊动作 fail-closed 等待，
        # 事实僵尸清理照跑。
        store = _FakeStore()
        store.add("w", state="needs_decision", assignee="muse1")
        store.add("done-p", state="approved", assignee="muse1")
        store.add("z", kind="review", parent_id="done-p",
                  assignee="chatgpt")
        d = tempfile.mkdtemp()
        runner = start_task_watchdog(
            store, os.path.join(d, "platform.db"),
            environ={"V5_WATCHDOG_INTERVAL": "3600"})
        try:
            self.assertIsNone(runner.host.judge)
            import time
            for _ in range(100):
                if store.cancels:
                    break
                time.sleep(0.05)
            time.sleep(0.3)
            self.assertEqual(store.posts, [])
            self.assertEqual(store.cancels, ["z"])
        finally:
            runner.stop()

    def test_cancel_zombie_cas_race_skips_live_task(self):
        # Deterministic race: planner snapshots the zombie review
        # child at v7, then before the cancel lands the task is
        # claimed (state + version move). The CAS fence must reject
        # the cancel, leave the live task untouched, and not retry.
        store = _FakeStore()
        store.add("p", state="approved", assignee="muse1")
        store.add("r", state="queued", kind="review", parent_id="p",
                  assignee="chatgpt", version=7)
        host = _host(store)
        orig = store.coordinator_cancel_task
        def racing(*args, **kw):
            store._conn.execute(
                "UPDATE tasks SET state='claimed',"
                " claimed_by_id='chatgpt', version=version+1"
                " WHERE task_id='r'")
            store._conn.commit()
            return orig(*args, **kw)
        store.coordinator_cancel_task = racing
        with self.assertLogs("task_watchdog_host", level="INFO") as logs:
            done = host._autopilot_once(T0)
        self.assertEqual(store.cancels, [])
        # Exactly one attempt, fenced on the snapshot version: no
        # re-read-and-retry after the conflict.
        self.assertEqual(store.cancel_attempts, [("r", 7)])
        self.assertEqual(
            [a for a in done if a.kind == "cancel_zombie"], [])
        row = store._conn.execute(
            "SELECT state, claimed_by_id, version FROM tasks"
            " WHERE task_id='r'").fetchone()
        self.assertEqual(
            (row["state"], row["claimed_by_id"], row["version"]),
            ("claimed", "chatgpt", 8))
        self.assertTrue(any("CAS conflict" in m for m in logs.output))

    def test_zombie_cleanup_idempotent(self):
        store = _FakeStore()
        store.add("p", state="approved", assignee="muse1")
        store.add("r", state="queued", kind="review", parent_id="p",
                  assignee="chatgpt")
        host = _host(store)
        host._autopilot_once(T0)
        host._autopilot_once(T0 + 60)
        self.assertEqual(store.cancels, ["r"])


if __name__ == "__main__":
    unittest.main()

import os, sys, tempfile, threading, unittest
sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from task_watchdog import (MemoryStore, SqliteStore, TaskSnapshot,
                           TaskWatchdog)

T0 = 1_000_000.0

def make(idle=(), reassigner=None, store=None):
    sent = []
    wd = TaskWatchdog(notifier=sent.append, idle_seats=lambda: list(idle),
                      reassigner=reassigner, store=store or MemoryStore(),
                      clock=lambda: T0)
    return wd, sent

def queued(age_min, assignee="muse1", version=1):
    return TaskSnapshot("t1", "demo", "queued", assignee=assignee,
                        version=version, queued_at=T0 - age_min * 60)

class QueuedNudge(unittest.TestCase):
    def test_under_5m_silent(self):
        wd, sent = make(); self.assertEqual(wd.scan([queued(4)], T0), []); self.assertEqual(sent, [])
    def test_5m_nudges_assignee(self):
        wd, sent = make(); acts = wd.scan([queued(5)], T0)
        self.assertEqual([a.kind for a in acts], ["queued_nudge"])
        self.assertEqual(sent[0].mentions, ["muse1"]); self.assertTrue(sent[0].delivered)
    def test_dedup_within_interval_then_renudge(self):
        wd, sent = make()
        wd.scan([queued(6)], T0); wd.scan([queued(7)], T0 + 60)
        self.assertEqual(len(sent), 1)  # no repeat nudge inside interval
        wd.scan([queued(12)], T0 + 301)
        self.assertEqual(len(sent), 2)  # interval passed -> nudge again

class Reassign(unittest.TestCase):
    def test_15m_reassigns_idle_with_cas(self):
        calls = []
        wd, sent = make(idle=["muse2"], reassigner=lambda t, v, s: calls.append((t, v, s)) or True)
        acts = wd.scan([queued(15)], T0)
        self.assertEqual(calls, [("t1", 1, "muse2")])
        self.assertEqual(acts[0].kind, "queued_reassign")
        self.assertEqual((acts[0].old_seat, acts[0].new_seat), ("muse1", "muse2"))
        self.assertIn("muse2", sent[0].mentions)
    def test_15m_no_idle_escalates_chair(self):
        wd, sent = make(idle=[])
        acts = wd.scan([queued(20)], T0)
        self.assertEqual(acts[0].kind, "queued_escalate")
        self.assertEqual(sent[0].mentions[0], "muse")
    def test_cas_conflict_no_false_announce(self):
        wd, sent = make(idle=["muse2"], reassigner=lambda t, v, s: False)
        acts = wd.scan([queued(15)], T0)
        self.assertTrue(acts[0].conflict); self.assertEqual(sent, [])
        self.assertEqual(wd.store.events[-1]["result"], "cas_conflict")
    def test_race_only_one_reassign_wins(self):
        # Host CAS: version check-and-bump under lock; two scanners race.
        state = {"version": 1, "seat": "muse1"}; lock = threading.Lock()
        def cas(task_id, expected, seat):
            with lock:
                if state["version"] != expected: return False
                state.update(version=expected + 1, seat=seat); return True
        results = []
        def run():
            wd, _ = make(idle=["muse2"], reassigner=cas)
            results.append(wd.scan([queued(15)], T0)[0])
        threads = [threading.Thread(target=run) for _ in range(8)]
        [t.start() for t in threads]; [t.join() for t in threads]
        self.assertEqual(sum(1 for a in results if not a.conflict), 1)
        self.assertEqual(state["seat"], "muse2")

class ClaimedNudge(unittest.TestCase):
    def test_claimed_15m_no_progress(self):
        wd, sent = make()
        task = TaskSnapshot("t2", "demo", "claimed", claimed_by="muse3",
                            version=3, last_progress_at=T0 - 16 * 60)
        acts = wd.scan([task], T0)
        self.assertEqual(acts[0].kind, "claimed_nudge")
        self.assertEqual(sent[0].mentions, ["muse3"])
    def test_claimed_fresh_progress_silent(self):
        wd, sent = make()
        task = TaskSnapshot("t2", "demo", "claimed", claimed_by="muse3",
                            last_progress_at=T0 - 60)
        self.assertEqual(wd.scan([task], T0), [])

class ChangesRequested(unittest.TestCase):
    def test_immediate_notice_and_dedup(self):
        wd, sent = make()
        task = queued(0, assignee="muse4", version=5)
        a = wd.on_changes_requested(task, verdict_id="vd1", now=T0)
        self.assertEqual(a.mentions, ["muse4"])
        self.assertIsNone(wd.on_changes_requested(task, verdict_id="vd1", now=T0 + 10))
        self.assertEqual(len(sent), 1)

class Stores(unittest.TestCase):
    def test_sqlite_dedup_and_audit_persist(self):
        with tempfile.TemporaryDirectory() as d:
            path = os.path.join(d, "wd.db")
            s1 = SqliteStore(path)
            self.assertTrue(s1.claim_notice("k", T0, 300))
            self.assertFalse(SqliteStore(path).claim_notice("k", T0 + 60, 300))
            self.assertTrue(s1.claim_notice("k", T0 + 301, 300))
            s1.audit({"kind": "x", "at": T0})
    def test_notify_failure_audited_not_raised(self):
        def boom(action): raise RuntimeError("channel down")
        wd = TaskWatchdog(notifier=boom, clock=lambda: T0)
        acts = wd.scan([queued(6)], T0)
        self.assertFalse(acts[0].delivered)
        self.assertEqual(wd.store.events[-1]["result"], "notify_failed")
    def test_all_actions_audited(self):
        wd, sent = make(idle=["muse2"], reassigner=lambda t, v, s: True)
        wd.scan([queued(6)], T0); wd.scan([queued(16)], T0 + 400)
        kinds = [e["kind"] for e in wd.store.events]
        self.assertIn("queued_nudge", kinds); self.assertIn("queued_reassign", kinds)



class ReassignOnce(unittest.TestCase):
    """Review blocker: 15m reassign must not churn across scans."""
    def test_second_scan_after_reassign_does_not_reassign_again(self):
        calls = []
        # version bumps after reassign (host CAS), assignee changes,
        # queued_at stays old: next scan must nudge, not reassign.
        wd, sent = make(idle=["muse2", "muse3"],
                        reassigner=lambda t, v, s: calls.append((t, v, s)) or True)
        a1 = wd.scan([queued(16, assignee="muse1", version=1)], T0)
        a2 = wd.scan([queued(20, assignee="muse2", version=2)], T0 + 240)
        a3 = wd.scan([queued(30, assignee="muse2", version=2)], T0 + 900)
        self.assertEqual(calls, [("t1", 1, "muse2")])  # exactly one reassign
        self.assertEqual(a1[0].kind, "queued_reassign")
        self.assertEqual([a.kind for a in a2], ["queued_nudge"])
        self.assertEqual(a2[0].mentions, ["muse2"])
        self.assertEqual([a.kind for a in a3], ["queued_nudge"])
    def test_escalate_once_then_nudge(self):
        wd, sent = make(idle=[])
        a1 = wd.scan([queued(16, version=1)], T0)
        a2 = wd.scan([queued(20, version=1)], T0 + 240)
        self.assertEqual(a1[0].kind, "queued_escalate")
        self.assertEqual([a.kind for a in a2], ["queued_nudge"])
    def test_new_round_may_reassign_again(self):
        calls = []
        wd, sent = make(idle=["muse2", "muse3"],
                        reassigner=lambda t, v, s: calls.append(s) or True)
        wd.scan([queued(16, version=1)], T0)
        t = queued(16, assignee="muse2", version=5); t = TaskSnapshot(
            t.task_id, t.title, t.state, assignee="muse2", version=5,
            round=2, queued_at=t.queued_at)
        wd.scan([t], T0 + 600)
        self.assertEqual(calls, ["muse2", "muse3"])
    def test_cas_conflict_releases_once_for_retry(self):
        outcomes = iter([False, True]); calls = []
        wd, sent = make(idle=["muse2"],
                        reassigner=lambda t, v, s: calls.append(s) or next(outcomes))
        a1 = wd.scan([queued(16, version=1)], T0)
        a2 = wd.scan([queued(17, version=1)], T0 + 60)
        self.assertTrue(a1[0].conflict)
        self.assertEqual(a2[0].kind, "queued_reassign")
        self.assertEqual(len(calls), 2)
    def test_sqlite_once_persists_across_restart(self):
        with tempfile.TemporaryDirectory() as d:
            path = os.path.join(d, "wd.db")
            calls = []
            wd1, _ = make(idle=["muse2"], store=SqliteStore(path),
                          reassigner=lambda t, v, s: calls.append(s) or True)
            wd1.scan([queued(16, version=1)], T0)
            wd2, sent2 = make(idle=["muse3"], store=SqliteStore(path),
                              reassigner=lambda t, v, s: calls.append(s) or True)
            acts = wd2.scan([queued(30, assignee="muse2", version=2)], T0 + 900)
            self.assertEqual(calls, ["muse2"])  # restart did not re-reassign
            self.assertEqual([a.kind for a in acts], ["queued_nudge"])


class _FakeStore:
    """Minimal Store surface the host wiring touches."""
    def __init__(self):
        import sqlite3
        self._lock = threading.Lock()
        self._conn = sqlite3.connect(":memory:", check_same_thread=False)
        self._conn.row_factory = sqlite3.Row
        self._conn.executescript(
            "CREATE TABLE tasks (task_id TEXT, title TEXT, state TEXT,"
            " assignee_id TEXT, claimed_by_id TEXT, version INTEGER,"
            " round INTEGER, updated_at REAL, channel_id TEXT,"
            " project_id TEXT, verdict TEXT, reviewed_at REAL);"
            "CREATE TABLE task_events (task_id TEXT, at REAL, kind TEXT);")
        self.posts = []; self.reassigns = []
    def list_agents(self):
        return [{"id": s, "enabled": 1}
                for s in ("muse", "muse1", "muse2", "muse3")]
    def get_member_role(self, channel_id, agent_id):
        return "member"
    def post_message(self, agent_id, name, channel_id, text,
                     mentions=None, idempotency_key=None):
        self.posts.append({"channel": channel_id, "text": text,
                           "mentions": mentions, "key": idempotency_key})
        return {"id": "m1"}
    def coordinator_reassign_task(self, agent_id, task_id, new_seat,
                                  reason, expected_version=None,
                                  unrestricted=False):
        row = self._conn.execute(
            "SELECT version FROM tasks WHERE task_id=?", (task_id,)).fetchone()
        if row["version"] != expected_version:
            raise RuntimeError("stale_version")
        self._conn.execute(
            "UPDATE tasks SET assignee_id=?, version=version+1,"
            " updated_at=? WHERE task_id=?", (new_seat, T0, task_id))
        self._conn.commit()
        self.reassigns.append((task_id, new_seat))
        return {"ok": True}


class HostWiring(unittest.TestCase):
    def _host(self, store):
        from task_watchdog_host import WatchdogHost
        d = tempfile.mkdtemp()
        return WatchdogHost(store, os.path.join(d, "watchdog.db"),
                            clock=lambda: T0)
    def test_scan_reassigns_and_posts_then_never_churns(self):
        store = _FakeStore()
        store._conn.execute(
            "INSERT INTO tasks VALUES ('t1','demo','queued','muse1',NULL,"
            "1,1,?, 'chan1','chan1',NULL,NULL)", (T0 - 20 * 60,))
        store._conn.commit()
        host = self._host(store)
        acts = host.scan_once(T0)
        self.assertEqual([a.kind for a in acts], ["queued_reassign"])
        self.assertEqual(store.reassigns, [("t1", "muse2")])
        self.assertEqual(store.posts[0]["channel"], "chan1")
        self.assertIn("muse2", store.posts[0]["mentions"])
        # Age it again past 15m: still no second reassign, only nudge.
        store._conn.execute("UPDATE tasks SET updated_at=? WHERE task_id='t1'",
                            (T0 - 20 * 60,)); store._conn.commit()
        acts = host.scan_once(T0 + 600)
        self.assertEqual(store.reassigns, [("t1", "muse2")])
        self.assertEqual([a.kind for a in acts], ["queued_nudge"])
    def test_claimed_silent_nudges_holder(self):
        store = _FakeStore()
        store._conn.execute(
            "INSERT INTO tasks VALUES ('t2','demo','claimed','muse3','muse3',"
            "3,1,?, 'chan1','chan1',NULL,NULL)", (T0 - 3600,))
        store._conn.execute(
            "INSERT INTO task_events VALUES ('t2',?,'claimed')",
            (T0 - 20 * 60,))
        store._conn.commit()
        acts = self._host(store).scan_once(T0)
        self.assertEqual([a.kind for a in acts], ["claimed_nudge"])
        self.assertEqual(store.posts[0]["mentions"], ["muse3"])
    def test_changes_requested_notice_from_scan(self):
        store = _FakeStore()
        store._conn.execute(
            "INSERT INTO tasks VALUES ('t3','demo','queued','muse1',NULL,"
            "6,2,?, 'chan1','chan1','changes_requested',?)",
            (T0 - 60, T0 - 60))
        store._conn.commit()
        host = self._host(store)
        acts = host.scan_once(T0)
        self.assertEqual([a.kind for a in acts], ["changes_requested_notice"])
        self.assertEqual(host.scan_once(T0 + 30), [])  # deduped

if __name__ == "__main__":
    unittest.main()

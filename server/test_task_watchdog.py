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

if __name__ == "__main__":
    unittest.main()

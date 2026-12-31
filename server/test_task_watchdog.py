import os, sys, tempfile, threading, unittest
sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from task_watchdog import (MemoryStore, ReassignRejected, SqliteStore,
                           TaskSnapshot, TaskWatchdog)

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
    def test_claimed_over_5m_no_progress_once_per_cycle(self):
        wd, sent = make()
        task = TaskSnapshot("t2", "demo", "claimed", claimed_by="muse3",
                            version=3, last_progress_at=T0 - 301)
        acts = wd.scan([task], T0)
        self.assertEqual(acts[0].kind, "claimed_nudge")
        self.assertEqual(sent[0].mentions, ["muse3"])
        self.assertIn("停摆 5 分钟", sent[0].text)
        # Same stall cycle: no repeat, even past the old nudge interval.
        self.assertEqual(wd.scan([task], T0 + 3600), [])
        self.assertEqual(len(sent), 1)
        # Fresh progress clears the cycle; a later stall nudges again.
        task2 = TaskSnapshot("t2", "demo", "claimed", claimed_by="muse3",
                             version=4, last_progress_at=T0 + 3600)
        self.assertEqual(wd.scan([task2], T0 + 3600), [])
        acts = wd.scan([task2], T0 + 3600 + 301)
        self.assertEqual([a.kind for a in acts], ["claimed_nudge"])
        self.assertEqual(len(sent), 2)
    def test_claimed_exactly_5m_silent(self):
        wd, sent = make()
        task = TaskSnapshot("t2", "demo", "claimed", claimed_by="muse3",
                            last_progress_at=T0 - 300)
        self.assertEqual(wd.scan([task], T0), [])
        self.assertEqual(sent, [])
    def test_claimed_no_progress_uses_claimed_at_anchor(self):
        wd, sent = make()
        # Exactly 300s after claim with no progress: silent (strict >).
        task = TaskSnapshot("t2", "demo", "claimed", claimed_by="muse3",
                            version=3, claimed_at=T0 - 300)
        self.assertEqual(wd.scan([task], T0), [])
        self.assertEqual(sent, [])
        # 301s: one nudge to the holder.
        acts = wd.scan([task], T0 + 1)
        self.assertEqual([a.kind for a in acts], ["claimed_nudge"])
        self.assertEqual(sent[0].mentions, ["muse3"])
        self.assertIn("停摆 5 分钟", sent[0].text)
        # Repeat scans in the same claimed cycle never re-nudge.
        self.assertEqual(wd.scan([task], T0 + 3600), [])
        self.assertEqual(len(sent), 1)
        # First progress clears the claimed cycle; a later stall on the
        # progress anchor nudges again as a new cycle.
        task2 = TaskSnapshot("t2", "demo", "claimed", claimed_by="muse3",
                             version=4, claimed_at=T0 - 300,
                             last_progress_at=T0 + 3600)
        self.assertEqual(wd.scan([task2], T0 + 3600), [])
        acts = wd.scan([task2], T0 + 3600 + 301)
        self.assertEqual([a.kind for a in acts], ["claimed_nudge"])
        self.assertEqual(len(sent), 2)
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
            " round INTEGER, updated_at REAL, created_at REAL, channel_id TEXT,"
            " project_id TEXT, verdict TEXT, reviewed_at REAL);"
            "CREATE TABLE task_events (task_id TEXT, at REAL, kind TEXT);")
        self.posts = []; self.reassigns = []
        self.members = None  # None = everyone member
    agents = None
    def list_agents(self):
        if self.agents is not None:
            return self.agents
        return [{"id": s, "enabled": 1, "scopes": "agent", "roles": "dev,review"}
                for s in ("muse", "muse1", "muse2", "muse3")]
    def get_member_role(self, channel_id, agent_id):
        if self.members is not None and agent_id not in self.members:
            return None
        return "member"
    def post_message(self, agent_id, name, channel_id, text,
                     mentions=None, idempotency_key=None):
        self.posts.append({"channel": channel_id, "text": text,
                           "mentions": mentions, "key": idempotency_key})
        return {"id": "m1"}
    def coordinator_reassign_task(self, agent_id, task_id, new_seat,
                                  reason, expected_version=None,
                                  unrestricted=False):
        if self.get_member_role("chan1", new_seat) is None:
            err = RuntimeError("新执行者不是该频道的成员")
            err.code = "assignee_not_member"
            raise err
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
            "1,1,?,?, 'chan1','chan1',NULL,NULL)", (T0 - 20 * 60, T0 - 20 * 60))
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
            "3,1,?,?, 'chan1','chan1',NULL,NULL)", (T0 - 3600, T0 - 3600))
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
            "6,2,?,?, 'chan1','chan1','changes_requested',?)",
            (T0 - 60, T0 - 60, T0 - 60))
        store._conn.commit()
        host = self._host(store)
        acts = host.scan_once(T0)
        self.assertEqual([a.kind for a in acts], ["changes_requested_notice"])
        self.assertEqual(host.scan_once(T0 + 30), [])  # deduped


class ReworkRound2(unittest.TestCase):
    """GPT round-2: member filter, queued anchor, reliable notice."""
    def _host(self, store):
        from task_watchdog_host import WatchdogHost
        d = tempfile.mkdtemp()
        return WatchdogHost(store, os.path.join(d, "watchdog.db"),
                            clock=lambda: T0)
    def _queued_row(self, store, updated, created=None):
        store._conn.execute(
            "INSERT INTO tasks VALUES ('t1','demo','queued','muse1',NULL,"
            "1,1,?,?, 'chan1','chan1',NULL,NULL)",
            (updated, created if created is not None else updated))
        store._conn.commit()
    def test_first_candidate_nonmember_second_member_reassigned(self):
        store = _FakeStore()
        store.members = {"muse", "muse1", "muse3"}  # muse2 not member
        self._queued_row(store, T0 - 20 * 60)
        store._conn.execute(
            "INSERT INTO task_events VALUES ('t1',?,'created')",
            (T0 - 20 * 60,)); store._conn.commit()
        acts = self._host(store).scan_once(T0)
        self.assertEqual(store.reassigns, [("t1", "muse3")])
        self.assertEqual(acts[0].new_seat, "muse3")
    def test_rejected_candidate_tries_next_then_escalates(self):
        calls = []
        def reassigner(t, v, seat):
            calls.append(seat)
            raise ReassignRejected("assignee_not_member")
        wd, sent = make(idle=["muse2", "muse3"], reassigner=reassigner)
        acts = wd.scan([queued(16)], T0)
        self.assertEqual(calls, ["muse2", "muse3"])  # each tried once
        self.assertEqual(acts[0].kind, "queued_escalate")
        acts = wd.scan([queued(30)], T0 + 900)
        self.assertEqual(calls, ["muse2", "muse3"])  # no unbounded retry
        self.assertEqual([a.kind for a in acts], ["queued_nudge"])
    def test_queued_anchor_ignores_updated_at_writes(self):
        store = _FakeStore()
        # updated_at fresh (queued-state write), created/anchor old.
        self._queued_row(store, T0 - 60, created=T0 - 20 * 60)
        store._conn.execute(
            "INSERT INTO task_events VALUES ('t1',?,'created')",
            (T0 - 20 * 60,))
        store._conn.execute(
            "INSERT INTO task_events VALUES ('t1',?,'progress')",
            (T0 - 60,)); store._conn.commit()
        acts = self._host(store).scan_once(T0)
        self.assertEqual([a.kind for a in acts], ["queued_reassign"])
    def test_reassign_anchor_restarts_new_assignee_timer(self):
        store = _FakeStore()
        self._queued_row(store, T0 - 60, created=T0 - 3600)
        store._conn.execute(
            "INSERT INTO task_events VALUES ('t1',?,'created')",
            (T0 - 3600,))
        store._conn.execute(
            "INSERT INTO task_events VALUES ('t1',?,'reassigned')",
            (T0 - 60,)); store._conn.commit()
        self.assertEqual(self._host(store).scan_once(T0), [])
    def test_notice_failure_retried_next_scan_no_reassign(self):
        store = _FakeStore()
        self._queued_row(store, T0 - 20 * 60)
        store._conn.execute(
            "INSERT INTO task_events VALUES ('t1',?,'created')",
            (T0 - 20 * 60,)); store._conn.commit()
        host = self._host(store)
        real_post = store.post_message
        store.post_message = lambda *a, **k: (_ for _ in ()).throw(
            RuntimeError("channel down"))
        acts = host.scan_once(T0)
        self.assertEqual(store.reassigns, [("t1", "muse2")])
        self.assertFalse(acts[0].delivered)
        store.post_message = real_post
        acts = host.scan_once(T0 + 60)
        self.assertEqual(store.reassigns, [("t1", "muse2")])  # no churn
        self.assertEqual([a.kind for a in acts],
                         ["queued_reassign", "queued_nudge"])
        self.assertTrue(acts[0].delivered)
        self.assertIn("muse2", store.posts[-1]["mentions"])
    def test_crash_after_cas_intent_recovered_from_snapshot(self):
        # Simulate: intent persisted, CAS landed, process died before
        # ready/notify. New watchdog over same sqlite store recovers.
        with tempfile.TemporaryDirectory() as d:
            path = os.path.join(d, "wd.db")
            store = SqliteStore(path)
            from dataclasses import asdict
            from task_watchdog import WatchdogAction
            action = WatchdogAction(
                kind="queued_reassign", task_id="t1",
                mentions=["muse2", "muse"], text="@muse2 改派",
                idempotency_key="watchdog:reassign:t1:v1",
                old_seat="muse1", new_seat="muse2",
                reason="queued_over_15m", at=T0)
            store.put_pending(action.idempotency_key, asdict(action),
                              "intent")
            store.claim_once("watchdog:reassign_once:t1:r1", T0)
            sent = []
            wd = TaskWatchdog(notifier=sent.append, store=SqliteStore(path),
                              clock=lambda: T0)
            snap = queued(20, assignee="muse2", version=2)
            acts = wd.scan([snap], T0 + 60)
            self.assertEqual([a.kind for a in acts],
                             ["queued_reassign", "queued_nudge"])
            self.assertIn("muse2", sent[0].mentions)
    def test_crash_before_cas_intent_never_announced(self):
        store = MemoryStore()
        from dataclasses import asdict
        from task_watchdog import WatchdogAction
        action = WatchdogAction(
            kind="queued_reassign", task_id="t1", mentions=["muse2"],
            text="@muse2 改派", idempotency_key="watchdog:reassign:t1:v1",
            old_seat="muse1", new_seat="muse2",
            reason="queued_over_15m", at=T0)
        store.put_pending(action.idempotency_key, asdict(action), "intent")
        sent = []
        wd = TaskWatchdog(notifier=sent.append, store=store,
                          clock=lambda: T0)
        acts = wd.scan([queued(4, assignee="muse1", version=1)], T0)
        self.assertEqual(acts, []); self.assertEqual(sent, [])
        self.assertEqual(store.list_pending(), [])

class ReworkRound3(unittest.TestCase):
    def test_atomic_once_intent_survives_restart_no_duplicate(self):
        with tempfile.TemporaryDirectory() as d:
            path=os.path.join(d,"wd.db"); st=SqliteStore(path)
            self.assertTrue(st.claim_once_with_pending("once1",T0,"k1",{"task_id":"t1","_once_key":"once1"},"intent"))
            st2=SqliteStore(path)
            self.assertTrue(st2.once_claimed("once1"))
            self.assertEqual(len(st2.list_pending()),1)
            self.assertFalse(st2.claim_once_with_pending("once1",T0,"k2",{"task_id":"t1"},"intent"))
            self.assertEqual([r["key"] for r in st2.list_pending()],["k1"])
    def test_crash_before_cas_releases_once_and_retries_after_restart(self):
        with tempfile.TemporaryDirectory() as d:
            path=os.path.join(d,"wd.db"); st=SqliteStore(path)
            from dataclasses import asdict
            from task_watchdog import WatchdogAction
            a=WatchdogAction(kind="queued_reassign",task_id="t1",mentions=["muse2"],text="@muse2",idempotency_key="watchdog:reassign:t1:v1",old_seat="muse1",new_seat="muse2",reason="queued_over_15m",at=T0)
            st.claim_once_with_pending("watchdog:reassign_once:t1:r1",T0,a.idempotency_key,{**asdict(a),"_once_key":"watchdog:reassign_once:t1:r1"},"intent")
            calls=[]; sent=[]
            wd=TaskWatchdog(notifier=sent.append,idle_seats=lambda:["muse2"],reassigner=lambda t,v,s:calls.append(s) or True,store=SqliteStore(path),clock=lambda:T0)
            acts=wd.scan([queued(20,assignee="muse1",version=1)],T0+60)
            self.assertEqual(calls,["muse2"])
            self.assertEqual([x.kind for x in acts],["queued_reassign"])
    def test_orphan_pending_dropped(self):
        store=MemoryStore(); store.put_pending("k",{"task_id":"gone","kind":"queued_escalate"},"ready")
        wd=TaskWatchdog(notifier=lambda a:None,store=store,clock=lambda:T0)
        self.assertEqual(wd.scan([],T0),[]); self.assertEqual(store.list_pending(),[])

class ReworkRound4(unittest.TestCase):
    """Crash between candidate rejection and next intent must recover."""
    def _crash_store(self, path):
        class CrashStore(SqliteStore):
            def replace_pending(self, *a):
                raise RuntimeError("simulated crash before intent swap")
        return CrashStore(path)
    def test_crash_after_reject_before_next_intent_retries_restart(self):
        with tempfile.TemporaryDirectory() as d:
            path=os.path.join(d,"wd.db")
            def reject_first(t,v,seat):
                if seat=="muse2": raise ReassignRejected("not_member")
                return True
            wd,_=make(idle=["muse2","muse3"],reassigner=reject_first,
                      store=self._crash_store(path))
            with self.assertRaises(RuntimeError):
                wd.scan([queued(16)],T0)
            # Restart over same DB: rejected intent still durable.
            st=SqliteStore(path)
            self.assertEqual(len(st.list_pending()),1)
            self.assertEqual(st.list_pending()[0]["payload"]["new_seat"],"muse2")
            calls=[]; sent=[]
            wd2=TaskWatchdog(notifier=sent.append,
                idle_seats=lambda:["muse3"],
                reassigner=lambda t,v,s:calls.append(s) or True,
                store=SqliteStore(path),clock=lambda:T0)
            acts=wd2.scan([queued(20)],T0+60)
            self.assertEqual(calls,["muse3"])  # retried, not stranded
            self.assertEqual([a.kind for a in acts],["queued_reassign"])
            self.assertEqual(SqliteStore(path).list_pending(),[])
            # No duplicate reassign on later scans.
            wd2.scan([queued(30,assignee="muse3",version=2)],T0+900)
            self.assertEqual(calls,["muse3"])
    def test_crash_all_rejected_before_escalate_intent_recovers(self):
        with tempfile.TemporaryDirectory() as d:
            path=os.path.join(d,"wd.db")
            def reject_all(t,v,seat): raise ReassignRejected("not_member")
            wd,_=make(idle=["muse2"],reassigner=reject_all,
                      store=self._crash_store(path))
            with self.assertRaises(RuntimeError):
                wd.scan([queued(16)],T0)
            sent=[]
            wd2=TaskWatchdog(notifier=sent.append,
                idle_seats=lambda:["muse2"],reassigner=reject_all,
                store=SqliteStore(path),clock=lambda:T0)
            acts=wd2.scan([queued(20)],T0+60)
            self.assertEqual([a.kind for a in acts],["queued_escalate"])
            self.assertEqual(SqliteStore(path).list_pending(),[])
            acts=wd2.scan([queued(30)],T0+900)
            self.assertEqual([a.kind for a in acts],["queued_nudge"])

class CandidateExclusion(unittest.TestCase):
    """5fb9a596: watchdog must not reassign to ineligible seats."""
    def _host(self, store):
        from task_watchdog_host import WatchdogHost
        d = tempfile.mkdtemp()
        return WatchdogHost(store, os.path.join(d, "watchdog.db"),
                            clock=lambda: T0)
    def _agents(self):
        base = {"enabled": 1, "scopes": "agent", "roles": "dev,review"}
        return [dict(base, id=s) for s in ("muse", "muse1")] + [
            dict(base, id="app", scopes="agent,owner"),
            dict(base, id="local-app"),
            dict(base, id="owner-seat", scopes="owner"),
            dict(base, id="test-seat"),
            dict(base, id="disabled-seat", enabled=0),
            dict(base, id="reviewer-only", roles="review"),
            dict(base, id="dev-only", roles="dev"),
        ]
    def test_work_excludes_owner_test_disabled_review_only(self):
        store = _FakeStore(); store.agents = self._agents()
        seats = self._host(store)._idle_seats(TaskSnapshot(
            task_id="t", title="x", state="queued", assignee="muse1",
            kind="work"))
        self.assertEqual(seats, ["muse1", "dev-only"])  # assignee excluded by watchdog layer
    def test_review_requires_review_role(self):
        store = _FakeStore(); store.agents = self._agents()
        seats = self._host(store)._idle_seats(TaskSnapshot(
            task_id="t", title="x", state="queued", assignee="muse1",
            kind="review"))
        self.assertEqual(seats, ["muse1", "reviewer-only"])
    def test_no_eligible_candidate_stays_queued_escalates(self):
        store = _FakeStore()
        store.agents = [a for a in self._agents()
                        if a["id"] not in ("dev-only", "reviewer-only")]
        store._conn.execute(
            "INSERT INTO tasks VALUES ('t1','demo','queued','muse1',NULL,"
            "1,1,?,?, 'chan1','chan1',NULL,NULL)", (T0 - 20 * 60, T0 - 20 * 60))
        store._conn.commit()
        acts = self._host(store).scan_once(T0)
        self.assertEqual(store.reassigns, [])
        self.assertEqual([a.kind for a in acts], ["queued_escalate"])
        row = store._conn.execute(
            "SELECT assignee_id FROM tasks WHERE task_id='t1'").fetchone()
        self.assertEqual(row[0], "muse1")


if __name__ == "__main__":
    unittest.main()

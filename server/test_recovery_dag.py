"""Regression tests for task 37e4903b: persistent recovery ledger +
DAG state-machine wiring.

Covered:
  1. Restart recovery: state written by one Store instance is
     reconciled by a fresh Store instance on the same database file
     (blocked/queued re-evaluation, expired-lease recovery), and the
     recovery pass itself is idempotent.
  2. Duplicate events: the same flow event applied twice (external
     apply_event replay, and a double-fired terminal hook) produces
     exactly the state/ledger/event effects of applying it once.
  3. DAG transitions: a dependency chain unlocks level by level as
     each link completes; a cancelled link cascades cancellation to
     every downstream task that has not started; a blocked task
     cannot be claimed.
  4. End to end over MCP: start_task(depends_on) -> blocked ->
     claim refused -> dependency completed through the real
     claim/submit/decide flow -> dependent unblocks and claims.
"""

import json
import os
import tempfile
import threading
import time
import unittest
import urllib.error
import urllib.request
from http.server import ThreadingHTTPServer
from unittest import mock

from platform import (ChannelHub, MCPService, Store, PlatformError,
                         make_handler)
from taskflow import TaskFlowError
from test_coordinator_rework import Base


class StoreBase(unittest.TestCase):
    def setUp(self):
        self._dir = tempfile.mkdtemp()
        self.db_path = os.path.join(self._dir, "v5.db")
        self.store = Store(self.db_path)

    def tearDown(self):
        try:
            self.store._conn.close()
        except Exception:
            pass

    def mk(self, goal="g", deps=None, agent="dev"):
        task = self.store.create_task("proj", goal, agent, "Dev",
                                      depends_on=deps)
        return task["task_id"]

    def state(self, task_id):
        return self.store.get_task(task_id)["state"]

    def force_state(self, task_id, state):
        """Move a task via the platform's own transition primitive
        (the same _update every handler uses, so the DAG hook fires
        exactly as it does for a real handler)."""
        with self.store._lock:
            self.store._update(task_id, state=state)
            self.store._conn.commit()

    def raw_state(self, task_id, state):
        """Write a state bypassing _update entirely: simulates a
        crash window where the DB and the flow propagation disagree."""
        with self.store._lock:
            self.store._conn.execute(
                "UPDATE tasks SET state=? WHERE task_id=?", (state, task_id))
            self.store._conn.commit()


class TestDagTransitions(StoreBase):
    def test_chain_unlocks_level_by_level(self):
        a = self.mk("a")
        b = self.mk("b", deps=[a])
        c = self.mk("c", deps=[b])
        self.assertEqual(self.state(a), "queued")
        self.assertEqual(self.state(b), "blocked")
        self.assertEqual(self.state(c), "blocked")
        self.force_state(a, "done")
        self.assertEqual(self.state(b), "queued")
        self.assertEqual(self.state(c), "blocked")
        self.force_state(b, "approved")
        self.assertEqual(self.state(c), "queued")
        kinds_b = [e["kind"] for e in self.store._flow.ledger_events(b)]
        self.assertIn("deps_set", kinds_b)
        self.assertIn("blocked", kinds_b)
        self.assertIn("unblocked", kinds_b)

    def test_cancel_cascades_to_all_downstream(self):
        a = self.mk("a")
        b = self.mk("b", deps=[a])
        c = self.mk("c", deps=[b])
        d = self.mk("d", deps=[c])
        self.force_state(a, "cancelled")
        for tid in (b, c, d):
            self.assertEqual(self.state(tid), "cancelled", tid)
            kinds = [e["kind"] for e in self.store._flow.ledger_events(tid)]
            self.assertIn("dep_cancelled", kinds)

    def test_two_dependencies_both_required(self):
        a = self.mk("a")
        b = self.mk("b")
        c = self.mk("c", deps=[a, b])
        self.force_state(a, "done")
        self.assertEqual(self.state(c), "blocked")
        self.force_state(b, "done")
        self.assertEqual(self.state(c), "queued")

    def test_blocked_task_cannot_be_claimed(self):
        a = self.mk("a")
        b = self.mk("b", deps=[a])
        with self.assertRaises(PlatformError) as ctx:
            self.store.claim_task(b, "dev", "Dev")
        self.assertEqual(ctx.exception.code, "task_state_blocked")
        self.force_state(a, "done")
        result = self.store.claim_task(b, "dev", "Dev")
        self.assertEqual(result["task"]["state"], "claimed")

    def test_missing_and_cancelled_dependencies_rejected(self):
        with self.assertRaises(PlatformError) as ctx:
            self.mk("x", deps=["no-such-task"])
        self.assertEqual(ctx.exception.code, "dependency_not_found")
        a = self.mk("a")
        self.force_state(a, "cancelled")
        with self.assertRaises(PlatformError) as ctx:
            self.mk("y", deps=[a])
        self.assertEqual(ctx.exception.code, "dependency_cancelled")

    def test_cycle_rejected(self):
        a = self.mk("a")
        b = self.mk("b", deps=[a])
        with self.assertRaises(TaskFlowError) as ctx:
            self.store._flow.set_dependencies(a, [b])
        self.assertEqual(ctx.exception.code, "dependency_cycle")

    def test_tasks_without_dependencies_behave_as_before(self):
        t = self.mk("plain")
        self.assertEqual(self.state(t), "queued")
        self.assertEqual(self.store._flow.dependencies(t), [])
        result = self.store.claim_task(t, "dev", "Dev")
        self.assertEqual(result["task"]["state"], "claimed")
        self.force_state(t, "done")
        self.assertEqual(self.state(t), "done")


class TestDuplicateEvents(StoreBase):
    def test_apply_event_replay_is_noop(self):
        a = self.mk("a")
        b = self.mk("b", deps=[a])
        event = {"event_id": "evt-dup-1", "task_id": a, "kind": "completed"}
        first = self.store._flow.apply_event(event)
        self.assertFalse(first["duplicate"])
        self.assertTrue(first["applied"])
        self.assertEqual(self.state(b), "queued")
        version_after_first = self.store.get_task(b)["version"]
        ledger_after_first = len(self.store._flow.ledger_events(b))
        events_after_first = len(self.store.task_events(b, limit=500))
        second = self.store._flow.apply_event(event)
        self.assertTrue(second["duplicate"])
        self.assertFalse(second["applied"])
        self.assertEqual(self.store.get_task(b)["version"],
                         version_after_first)
        self.assertEqual(len(self.store._flow.ledger_events(b)),
                         ledger_after_first)
        self.assertEqual(len(self.store.task_events(b, limit=500)),
                         events_after_first)

    def test_double_terminal_hook_fire_is_noop(self):
        a = self.mk("a")
        b = self.mk("b", deps=[a])
        self.force_state(a, "done")
        self.assertEqual(self.state(b), "queued")
        version = self.store.get_task(b)["version"]
        ledger = len(self.store._flow.ledger_events(b))
        # A second identical terminal write (e.g. a retried handler)
        # must not re-drive the dependent.
        self.force_state(a, "done")
        self.assertEqual(self.store.get_task(b)["version"], version)
        self.assertEqual(len(self.store._flow.ledger_events(b)), ledger)


class TestRestartRecovery(StoreBase):
    def test_recovery_reconciles_crash_window_and_leases(self):
        a = self.mk("a")
        b = self.mk("b", deps=[a])
        c = self.mk("c", deps=[b])
        d = self.mk("d")
        # d is claimed, then its lease lapses "while the process is down".
        self.store.claim_task(d, "dev", "Dev")
        with self.store._lock:
            self.store._update(d, lease_until=time.time() - 5)
            self.store._conn.commit()
        # Crash window: a finished and c's blocker vanished, but the
        # propagation never ran - the rows say b blocked, c blocked.
        self.raw_state(a, "done")
        # Restart: a brand-new Store on the same file, state from disk only.
        self.store._conn.close()
        self.store = Store(self.db_path)
        report = self.store.recover_task_flow()
        self.assertEqual(self.state(b), "queued")       # unblocked by recovery
        self.assertEqual(self.state(c), "blocked")      # b not done yet
        self.assertEqual(self.state(d), "queued")       # lease recovered
        self.assertGreaterEqual(report["unblocked"], 1)
        self.assertGreaterEqual(report["lease_recovered"], 1)
        kinds_d = [e["kind"] for e in self.store._flow.ledger_events(d)]
        self.assertIn("lease_recovered", kinds_d)
        # Recovery is idempotent: a second pass changes nothing.
        report2 = self.store.recover_task_flow()
        self.assertEqual(report2, {"blocked": 0, "unblocked": 0,
                                   "dep_cancelled": 0, "lease_recovered": 0})
        self.assertEqual(self.state(b), "queued")
        self.assertEqual(self.state(d), "queued")

    def test_recovery_cancels_dependent_of_cancelled_dep(self):
        a = self.mk("a")
        b = self.mk("b", deps=[a])
        # Crash window: a was cancelled without propagation.
        self.raw_state(a, "cancelled")
        self.store._conn.close()
        self.store = Store(self.db_path)
        self.store.recover_task_flow()
        self.assertEqual(self.state(b), "cancelled")

    def test_ledger_survives_restart(self):
        a = self.mk("a")
        b = self.mk("b", deps=[a])
        self.force_state(a, "done")
        before = self.store._flow.ledger_events(b)
        self.assertTrue(before)
        self.store._conn.close()
        self.store = Store(self.db_path)
        after = self.store._flow.ledger_events(b)
        self.assertEqual([e["event_id"] for e in before],
                         [e["event_id"] for e in after])
        self.assertEqual(self.state(b), "queued")


class TestDagEndToEnd(Base):
    def test_blocked_until_dependency_decided_done(self):
        a = self.owner_task(goal="first")
        is_err, res = self.call(
            self.owner, "start_task",
            {"project_id": "proj-x", "goal": "second", "agent": self.dev_id,
             "depends_on": [a]})
        self.assertFalse(is_err, self.msg(res))
        b = res["task"]["task_id"]
        self.assertEqual(res["task"]["state"], "blocked")
        # The assignee sees the blocked task and what it waits on.
        _, mine = self.call(self.dev, "list_my_tasks", {})
        entry = [t for t in mine["tasks"] if t["task_id"] == b]
        self.assertEqual(len(entry), 1)
        self.assertEqual(entry[0]["state"], "blocked")
        self.assertEqual(entry[0]["blocked_by"], [a])
        # Claiming is refused while blocked.
        is_err, res = self.call(self.dev, "claim_task", {"task_id": b})
        self.assertTrue(is_err)
        # Drive the dependency through the real flow: claim, submit.
        # Public-pool semantics (task c616dda3): a submission with no
        # designated reviewer opens an unbound review in the public
        # review pool (and must bind a full 40-char commit SHA); a
        # coordinator claims that review and approves, which settles
        # the dependency and releases the dependent.
        is_err, res = self.call(self.dev, "claim_task", {"task_id": a})
        self.assertFalse(is_err, self.msg(res))
        is_err, res = self.call(
            self.dev, "submit_result",
            {"task_id": a, "summary": "done", "branch": "feat/a",
             "commit": "a" * 40})
        self.assertFalse(is_err, self.msg(res))
        review_id = self.store._conn.execute(
            "SELECT task_id FROM tasks WHERE parent_id=? AND kind='review'",
            (a,)).fetchone()["task_id"]
        self.grant()
        is_err, res = self.call(self.coord, "claim_task",
                                {"task_id": review_id})
        self.assertFalse(is_err, self.msg(res))
        is_err, res = self.call(
            self.coord, "submit_result",
            {"task_id": review_id, "verdict": "approve",
             "summary": "ok"})
        self.assertFalse(is_err, self.msg(res))
        # The dependent is released and claimable now.
        _, mine = self.call(self.dev, "list_my_tasks", {})
        entry = [t for t in mine["tasks"] if t["task_id"] == b]
        self.assertEqual(entry[0]["state"], "queued")
        is_err, res = self.call(self.dev, "claim_task", {"task_id": b})
        self.assertFalse(is_err, self.msg(res))
        self.assertEqual(res["task"]["state"], "claimed")


class TestPersistentRecoveryDagComposition(StoreBase):
    """Exercise the complete durable event/restart/recovery contract.

    The two apply_event calls must commit source settlement and downstream
    propagation before the connection is closed.  A fresh Store then reads
    only persisted rows, reconciles them, and a second recovery pass must be
    a no-op.  Replaying the original event after restart is also idempotent.
    """

    def test_apply_persist_close_recover_twice_and_replay(self):
        a = self.mk("a")
        b = self.mk("b", deps=[a])
        c = self.mk("c", deps=[b])

        first = self.store._flow.apply_event({
            "event_id": "evt-composition-a",
            "task_id": a,
            "kind": "completed",
        })
        self.assertTrue(first["applied"])
        self.assertEqual(self.state(a), "done")
        self.assertEqual(self.state(b), "queued")
        self.assertEqual(self.state(c), "blocked")

        second = self.store._flow.apply_event({
            "event_id": "evt-composition-b",
            "task_id": b,
            "kind": "completed",
        })
        self.assertTrue(second["applied"])
        self.assertEqual(self.state(b), "done")
        self.assertEqual(self.state(c), "queued")

        ledger_before = {
            tid: [e["event_id"] for e in self.store._flow.ledger_events(tid)]
            for tid in (a, b, c)
        }
        events_before = {
            tid: [e["seq"] for e in self.store.task_events(tid, limit=500)]
            for tid in (a, b, c)
        }
        self.store._conn.close()
        self.store = Store(self.db_path)

        self.assertEqual(self.state(a), "done")
        self.assertEqual(self.state(b), "done")
        self.assertEqual(self.state(c), "queued")
        self.assertEqual(
            {tid: [e["event_id"] for e in self.store._flow.ledger_events(tid)]
             for tid in (a, b, c)},
            ledger_before,
        )
        self.assertEqual(
            {tid: [e["seq"] for e in self.store.task_events(tid, limit=500)]
             for tid in (a, b, c)},
            events_before,
        )

        self.assertEqual(
            self.store.recover_task_flow(),
            {"blocked": 0, "unblocked": 0, "dep_cancelled": 0,
             "lease_recovered": 0},
        )
        ledger_after_first_recovery = {
            tid: [e["event_id"] for e in self.store._flow.ledger_events(tid)]
            for tid in (a, b, c)
        }
        self.assertEqual(
            self.store.recover_task_flow(),
            {"blocked": 0, "unblocked": 0, "dep_cancelled": 0,
             "lease_recovered": 0},
        )
        self.assertEqual(
            {tid: [e["event_id"] for e in self.store._flow.ledger_events(tid)]
             for tid in (a, b, c)},
            ledger_after_first_recovery,
        )
        replay = self.store._flow.apply_event({
            "event_id": "evt-composition-a",
            "task_id": a,
            "kind": "completed",
        })
        self.assertTrue(replay["duplicate"])
        self.assertFalse(replay["applied"])


if __name__ == "__main__":
    unittest.main()


class TestApplyEventSettlesSource(StoreBase):
    """Round 2 (GPT review 91eead6e): apply_event must settle the
    source task's own row in the same transaction - dependents may
    only unlock on real rows, never on an asserted override."""

    def test_completed_event_settles_source_row(self):
        a = self.mk("a")
        b = self.mk("b", deps=[a])
        result = self.store._flow.apply_event(
            {"event_id": "evt-settle-1", "task_id": a, "kind": "completed"})
        self.assertTrue(result["applied"])
        self.assertEqual(result["source_state"], "done")
        self.assertEqual(self.state(a), "done")          # source row settled
        self.assertEqual(self.state(b), "queued")         # dependent released
        self.assertIn({"task_id": b, "kind": "unblocked"}, result["changed"])

    def test_cancelled_event_settles_source_and_cascades(self):
        a = self.mk("a")
        b = self.mk("b", deps=[a])
        c = self.mk("c", deps=[b])
        result = self.store._flow.apply_event(
            {"event_id": "evt-settle-2", "task_id": a, "kind": "cancelled"})
        self.assertTrue(result["applied"])
        self.assertEqual(self.state(a), "cancelled")
        self.assertEqual(self.state(b), "cancelled")
        self.assertEqual(self.state(c), "cancelled")
        kinds = [c2["kind"] for c2 in result["changed"]]
        self.assertIn("dep_cancelled", kinds)

    def test_event_conflicting_with_settled_source_is_rejected(self):
        a = self.mk("a")
        b = self.mk("b", deps=[a])
        self.force_state(a, "done")
        self.assertEqual(self.state(b), "queued")
        with self.assertRaises(TaskFlowError) as ctx:
            self.store._flow.apply_event(
                {"event_id": "evt-conflict-1", "task_id": a,
                 "kind": "cancelled"})
        self.assertEqual(ctx.exception.http_status, 409)
        self.assertEqual(ctx.exception.code, "event_source_conflict")
        self.assertEqual(self.state(a), "done")           # untouched
        self.assertEqual(self.state(b), "queued")         # untouched
        kinds = [e["kind"] for e in self.store._flow.ledger_events(a)]
        self.assertNotIn("external_cancelled", kinds)

    def test_completed_event_settles_claimed_source_and_clears_lease(self):
        a = self.mk("a")
        b = self.mk("b", deps=[a])
        self.store.claim_task(a, "dev", "Dev")
        self.assertEqual(self.state(a), "claimed")
        result = self.store._flow.apply_event(
            {"event_id": "evt-settle-3", "task_id": a, "kind": "completed"})
        self.assertTrue(result["applied"])
        row = self.store.get_task(a)
        self.assertEqual(row["state"], "done")
        self.assertIsNone(row["lease_until"])
        self.assertIsNone(row["claimed_by_id"])
        self.assertEqual(self.state(b), "queued")

    def test_event_on_already_settled_source_replays_dependents(self):
        a = self.mk("a")
        b = self.mk("b", deps=[a])
        # Crash window: a is done on disk but b never got released.
        self.raw_state(a, "done")
        self.assertEqual(self.state(b), "blocked")
        result = self.store._flow.apply_event(
            {"event_id": "evt-settle-4", "task_id": a, "kind": "completed"})
        self.assertTrue(result["applied"])
        self.assertEqual(self.state(a), "done")
        self.assertEqual(self.state(b), "queued")

    def test_exception_in_settle_rolls_back_event_and_states(self):
        # Round 3 (GPT review 91eead6e): a failure mid-apply must
        # roll the whole apply back - the event record written just
        # before the failing settle must not survive, and the
        # connection must stay usable for the next call.
        a = self.mk("a")
        b = self.mk("b", deps=[a])
        ledger_before = self.store._flow.ledger_events(a)
        events_before = self.store.task_events(a)
        # Inject the failure in the source settle, after the event
        # record has been written inside the transaction.
        with mock.patch.object(
                self.store, "_update",
                side_effect=RuntimeError("settle boom")):
            with self.assertRaises(RuntimeError):
                self.store._flow.apply_event(
                    {"event_id": "evt-boom-1", "task_id": a,
                     "kind": "completed"})
        # Nothing moved: source row, ledger, task_events, downstream.
        self.assertEqual(self.state(a), "queued")
        self.assertEqual(self.state(b), "blocked")
        self.assertEqual(self.store._flow.ledger_events(a), ledger_before)
        self.assertEqual(self.store.task_events(a), events_before)
        # The connection is still usable and the event was not
        # recorded: the same event_id applies cleanly on retry.
        result = self.store._flow.apply_event(
            {"event_id": "evt-boom-1", "task_id": a, "kind": "completed"})
        self.assertTrue(result["applied"])
        self.assertEqual(self.state(a), "done")
        self.assertEqual(self.state(b), "queued")


class TestStartupRecoveryGate(unittest.TestCase):
    """Round 2 (GPT review 91eead6e): a recovery failure at
    startup must be logged, mark the service not-ready, skip the
    dispatch sweep, and block every tool dispatch - never silently
    enter normal service."""

    def setUp(self):
        self._dir = tempfile.mkdtemp()
        self.db_path = os.path.join(self._dir, "v5.db")
        self.store = Store(self.db_path)
        self.agent = {"id": "dev", "name": "Dev", "scopes": ["agent"]}

    def tearDown(self):
        try:
            self.store._conn.close()
        except Exception:
            pass

    def test_recovery_failure_blocks_dispatch_and_sweep(self):
        seats = mock.Mock()
        with mock.patch.object(
                Store, "recover_task_flow",
                side_effect=RuntimeError("ledger boom")):
            with self.assertLogs("wherevercode-platform", level="ERROR") as logs:
                service = MCPService(self.store, seats=seats)
        self.assertFalse(service.ready)
        self.assertIn("ledger boom", service.recovery_error)
        self.assertIn("task-flow recovery failed",
                      "\n".join(logs.output))
        seats.sweep_pending_dispatches.assert_not_called()
        with self.assertRaises(PlatformError) as ctx:
            service._dispatch(self.agent, "list_my_tasks", {})
        self.assertEqual(ctx.exception.http_status, 503)
        self.assertEqual(ctx.exception.code, "service_not_ready")

    def test_a2a_message_send_blocked_when_recovery_failed(self):
        # Round 3 (GPT review 91eead6e): message/send is a write
        # entry that creates tasks. It must be refused (503) while
        # startup recovery failed, and no task may be created.
        # Read-only A2A methods (tasks/get) stay available.
        seats = mock.Mock()
        with mock.patch.object(
                Store, "recover_task_flow",
                side_effect=RuntimeError("ledger boom")):
            with self.assertLogs("wherevercode-platform", level="ERROR"):
                service = MCPService(self.store, seats=seats)
        self.assertFalse(service.ready)
        self.store.create_agent("worker", "Worker", "tok-worker-1",
                                ["agent"], [])
        sender = {"id": "sender", "name": "Sender", "scopes": ["agent"]}
        before = self.store._conn.execute(
            "SELECT COUNT(*) FROM tasks").fetchone()[0]
        payload = {"jsonrpc": "2.0", "id": "a2a-r3-1",
                   "method": "message/send",
                   "params": {"message": {"role": "user", "parts": [
                       {"kind": "text", "text": "修一个 bug"}]},
                              "metadata": {"assignee": "worker"}}}
        resp = service.handle(payload, sender)
        self.assertIn("error", resp)
        self.assertEqual(resp.get("_http_status"), 503)
        self.assertIn("未就绪", resp["error"]["message"])
        after = self.store._conn.execute(
            "SELECT COUNT(*) FROM tasks").fetchone()[0]
        self.assertEqual(after, before)
        # Read-only tasks/get still answers (no task exists, so the
        # error is about the unknown id, not about readiness).
        get_payload = {"jsonrpc": "2.0", "id": "a2a-r3-2",
                       "method": "tasks/get",
                       "params": {"id": "no-such-task"}}
        get_resp = service.handle(get_payload, sender)
        self.assertNotEqual(get_resp.get("_http_status"), 503)

    def test_recovery_success_is_ready_and_sweeps(self):
        seats = mock.Mock()
        service = MCPService(self.store, seats=seats)
        self.assertTrue(service.ready)
        self.assertIsNone(service.recovery_error)
        seats.sweep_pending_dispatches.assert_called_once()
        result = service._dispatch(self.agent, "list_my_tasks", {})
        self.assertIn("tasks", result)

    def test_health_reports_readiness(self):
        # Failing recovery -> HTTP 503, ready false.
        with mock.patch.object(
                Store, "recover_task_flow",
                side_effect=RuntimeError("ledger boom")):
            bad = MCPService(self.store)
            code, body = self._get_health(bad)
        self.assertEqual(code, 503)
        self.assertFalse(body["ready"])
        # Round 3 (GPT review 91eead6e): the anonymous health endpoint
        # must not expose the raw recovery exception text - only a
        # stable, sanitized code. The full text stays in the server
        # log and in service.recovery_error (authenticated diagnostics).
        self.assertEqual(body["recovery_error"], "recovery_failed")
        self.assertNotIn("ledger boom", json.dumps(body))
        # Healthy recovery -> HTTP 200, ready true.
        good = MCPService(self.store)
        code, body = self._get_health(good)
        self.assertEqual(code, 200)
        self.assertTrue(body["ready"])

    def _get_health(self, service):
        httpd = ThreadingHTTPServer(
            ("127.0.0.1", 0),
            make_handler(service, self.store, ChannelHub()))
        httpd.daemon_threads = True
        thread = threading.Thread(target=httpd.serve_forever, daemon=True)
        thread.start()
        try:
            port = httpd.server_address[1]
            url = f"http://127.0.0.1:{port}/api/open/v1/mcp/health"
            try:
                with urllib.request.urlopen(url, timeout=10) as resp:
                    return resp.status, json.loads(resp.read())
            except urllib.error.HTTPError as exc:
                return exc.code, json.loads(exc.read())
        finally:
            httpd.shutdown()
            httpd.server_close()

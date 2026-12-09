# Coordinator scope / grants tests (P0 management plane, 2026-11-30).
# Reuses the live-server harness from test_v5_platform.
import json
import unittest

from test_v5_platform import ServerMixin


class TestCoordinator(ServerMixin, unittest.TestCase):
    def setUp(self):
        self.start_server()
        self.owner_id, self.owner = self.make_owner()
        self.coord_id, self.coord = self.make_agent(scope="coordinator",
                                                    name="coord")
        self.dev_id, self.dev = self.make_agent(name="dev")
        self.rev_id, self.rev = self.make_agent(name="rev")
        _, _, created = self.client.tool_text(
            self.owner, "agent_channel_create", {"name": "coord-chan"})
        self.chan = created["id"]
        for member in (self.dev_id, self.rev_id):
            self.client.tool_text(self.owner, "agent_channel_add_member",
                                  {"channel_id": self.chan, "agent_id": member})

    def tearDown(self):
        self.stop_server()

    def call(self, token, name, args=None):
        _, is_err, res = self.client.tool_text(token, name, args or {})
        return is_err, res

    @staticmethod
    def msg(res):
        return res if isinstance(res, str) else json.dumps(res, ensure_ascii=False)

    def tool_names(self, token):
        _, body = self.client.rpc("tools/list", token=token)
        return {t["name"] for t in body["result"]["tools"]}

    def start_args(self, **kw):
        args = {"project_id": "proj-x", "cloud_channel_id": self.chan,
                "goal": "do the thing", "agent": self.dev_id,
                "reviewer": self.rev_id}
        args.update(kw)
        return args

    def grant(self):
        is_err, res = self.call(self.owner, "coordinator_grant",
                                {"agent_id": self.coord_id,
                                 "project_id": "proj-x",
                                 "cloud_channel_id": self.chan})
        self.assertFalse(is_err, self.msg(res))

    def test_tool_visibility_by_scope(self):
        coord = self.tool_names(self.coord)
        self.assertIn("start_task", coord)
        self.assertIn("get_task", coord)
        self.assertIn("list_tasks", coord)
        # Owner authorization 2026-11-30: project-level adjudication is
        # delegated to coordinators under their grants.
        self.assertIn("decide_task", coord)
        self.assertIn("cancel_task", coord)
        self.assertIn("reassign_task", coord)
        self.assertIn("requeue_task", coord)
        self.assertNotIn("issue_agent_token", coord)
        self.assertNotIn("coordinator_grant", coord)
        agent = self.tool_names(self.dev)
        self.assertNotIn("decide_task", agent)
        self.assertNotIn("cancel_task", agent)
        self.assertNotIn("reassign_task", agent)
        self.assertNotIn("requeue_task", agent)
        self.assertNotIn("start_task", agent)
        self.assertNotIn("coordinator_grant", agent)
        owner = self.tool_names(self.owner)
        self.assertIn("coordinator_grant", owner)
        self.assertIn("coordinator_revoke", owner)
        self.assertIn("decide_task", owner)
        self.assertIn("issue_agent_token", owner)

    def test_grant_lifecycle_and_dispatch(self):
        is_err, res = self.call(self.coord, "start_task", self.start_args())
        self.assertTrue(is_err)
        self.assertIn("授权", self.msg(res))
        self.grant()
        is_err, res = self.call(self.coord, "start_task",
                                self.start_args(idempotency_key="k-1"))
        self.assertFalse(is_err, self.msg(res))
        task_id = res["task"]["task_id"]
        is_err, res = self.call(self.coord, "start_task",
                                self.start_args(idempotency_key="k-1"))
        self.assertFalse(is_err, self.msg(res))
        self.assertEqual(res["task"]["task_id"], task_id)
        is_err, _ = self.call(self.coord, "start_task",
                              self.start_args(project_id="proj-y"))
        self.assertTrue(is_err)
        outsider, _ = self.make_agent(name="outsider")
        is_err, res = self.call(self.coord, "start_task",
                                self.start_args(agent=outsider))
        self.assertTrue(is_err)
        self.assertIn("成员", self.msg(res))
        is_err, res = self.call(self.owner, "coordinator_revoke",
                                {"agent_id": self.coord_id})
        self.assertFalse(is_err, self.msg(res))
        is_err, _ = self.call(self.coord, "start_task", self.start_args())
        self.assertTrue(is_err)

    def test_read_filtering_and_existence_hiding(self):
        is_err, res = self.call(
            self.owner, "start_task",
            {"project_id": "proj-secret", "goal": "hidden",
             "agent": self.dev_id})
        self.assertFalse(is_err, self.msg(res))
        secret_task = res["task"]["task_id"]
        self.grant()
        is_err, res = self.call(self.coord, "start_task", self.start_args())
        self.assertFalse(is_err, self.msg(res))
        own_task = res["task"]["task_id"]
        is_err, _ = self.call(self.coord, "get_task", {"task_id": own_task})
        self.assertFalse(is_err)
        is_err, res = self.call(self.coord, "get_task",
                                {"task_id": secret_task})
        self.assertTrue(is_err)
        self.assertIn("任务不存在", self.msg(res))
        _, res = self.call(self.coord, "list_tasks",
                           {"project_id": "proj-secret"})
        self.assertEqual(res["tasks"], [])
        _, res = self.call(self.coord, "list_tasks", {})
        ids = [t["task_id"] for t in res["tasks"]]
        self.assertIn(own_task, ids)
        self.assertNotIn(secret_task, ids)

    def test_grant_requires_coordinator_scope(self):
        is_err, res = self.call(self.owner, "coordinator_grant",
                                {"agent_id": self.dev_id,
                                 "project_id": "proj-x"})
        self.assertTrue(is_err)
        self.assertIn("coordinator", self.msg(res))


if __name__ == "__main__":
    unittest.main()


class TestSupervisionSnapshot(ServerMixin, unittest.TestCase):
    def setUp(self):
        self.start_server()
        self.owner_id, self.owner = self.make_owner()
        self.coord_id, self.coord = self.make_agent(scope="coordinator",
                                                    name="coord")
        self.dev_id, self.dev = self.make_agent(name="dev")
        _, _, created = self.client.tool_text(
            self.owner, "agent_channel_create", {"name": "snap-chan"})
        self.chan = created["id"]
        self.client.tool_text(self.owner, "agent_channel_add_member",
                              {"channel_id": self.chan, "agent_id": self.dev_id})

    def tearDown(self):
        self.stop_server()

    def call(self, token, name, args=None):
        _, is_err, res = self.client.tool_text(token, name, args or {})
        return is_err, res

    def test_snapshot_scoping_and_cursor(self):
        self.call(self.owner, "start_task",
                  {"project_id": "proj-secret", "goal": "hidden",
                   "agent": self.dev_id})
        self.call(self.owner, "coordinator_grant",
                  {"agent_id": self.coord_id, "project_id": "proj-x",
                   "cloud_channel_id": self.chan})
        is_err, res = self.call(self.coord, "start_task",
                                {"project_id": "proj-x",
                                 "cloud_channel_id": self.chan,
                                 "goal": "visible", "agent": self.dev_id})
        self.assertFalse(is_err)
        own_task = res["task"]["task_id"]
        # coordinator snapshot: only granted project visible
        is_err, snap = self.call(self.coord, "supervision_snapshot", {})
        self.assertFalse(is_err)
        ids = [t["task_id"] for t in snap["tasks"]]
        self.assertIn(own_task, ids)
        self.assertEqual(len(ids), 1)
        self.assertTrue(all(e["task_id"] == own_task for e in snap["events"]))
        quotas = {q["agent_id"]: q["quota"] for q in snap["quotas"]}
        self.assertEqual(quotas.get(self.dev_id), "unknown")
        # cursor: second page has no older events
        cursor = snap["next_after_seq"]
        _, snap2 = self.call(self.coord, "supervision_snapshot",
                             {"after_seq": cursor})
        self.assertEqual(snap2["events"], [])
        # owner snapshot: sees everything
        _, osnap = self.call(self.owner, "supervision_snapshot", {})
        self.assertEqual(len(osnap["tasks"]), 2)
        # plain agent cannot call it at all
        is_err, _ = self.call(self.dev, "supervision_snapshot", {})
        self.assertTrue(is_err)
        # explicit authorized marker (S3 review fix): a granted project
        # reports True even when empty; an ungranted one reports False
        # with the empty payload, so clients never guess from emptiness.
        _, gsnap = self.call(self.coord, "supervision_snapshot",
                             {"project_id": "proj-x"})
        self.assertTrue(gsnap["authorized"])
        _, usnap = self.call(self.coord, "supervision_snapshot",
                             {"project_id": "proj-secret"})
        self.assertFalse(usnap["authorized"])
        self.assertEqual(usnap["tasks"], [])
        self.assertTrue(osnap["authorized"])


class TestBacklinkAndSweep(ServerMixin, unittest.TestCase):
    def setUp(self):
        self.start_server()
        self.owner_id, self.owner = self.make_owner()
        self.coord_id, self.coord = self.make_agent(scope="coordinator",
                                                    name="coord")
        self.dev_id, self.dev = self.make_agent(name="dev")
        _, _, created = self.client.tool_text(
            self.owner, "agent_channel_create", {"name": "sweep-chan"})
        self.chan = created["id"]
        self.client.tool_text(self.owner, "agent_channel_add_member",
                              {"channel_id": self.chan, "agent_id": self.dev_id})
        # This suite exercises the App dispatch lane (sweep -> outbox):
        # declare dev's App seat via a native-platform registration.
        self.store.seat_register(self.dev_id, self.dev_id + "-appinst",
                                 platform="ios")

    def tearDown(self):
        self.stop_server()

    def call(self, token, name, args=None):
        _, is_err, res = self.client.tool_text(token, name, args or {})
        return is_err, res

    def test_backlink_persisted(self):
        self.call(self.owner, "coordinator_grant",
                  {"agent_id": self.coord_id, "project_id": "proj-x",
                   "cloud_channel_id": self.chan})
        # F6: the source message must really exist in the named channel
        _, _, posted = self.client.tool_text(
            self.owner, "agent_channel_post",
            {"channel_id": self.chan, "text": "source"})
        is_err, res = self.call(
            self.coord, "start_task",
            {"project_id": "proj-x", "cloud_channel_id": self.chan,
             "goal": "linked", "agent": self.dev_id,
             "source_message_id": posted["id"]})
        self.assertFalse(is_err)
        task = res["task"]
        self.assertEqual(task["channel_id"], self.chan)
        self.assertEqual(task["source_message_id"], posted["id"])

    def test_sweep_recovers_crash_window(self):
        # Simulate a task created in the crashed window: row exists with a
        # channel backlink, still queued, but no dispatch row was written.
        task = self.store.create_task("proj-x", "orphan", self.dev_id, "dev",
                                      channel_id=self.chan)
        rows = self.store._conn.execute(
            "SELECT COUNT(*) AS n FROM app_seat_dispatches WHERE task_id=?",
            (task["task_id"],)).fetchone()
        self.assertEqual(rows["n"], 0)
        from v5_seats import SeatRegistry
        swept = SeatRegistry(self.store, self.hub).sweep_pending_dispatches()
        self.assertGreaterEqual(swept, 1)
        rows = self.store._conn.execute(
            "SELECT COUNT(*) AS n FROM app_seat_dispatches WHERE task_id=?",
            (task["task_id"],)).fetchone()
        self.assertEqual(rows["n"], 1)
        # idempotent: a second sweep adds nothing
        SeatRegistry(self.store, self.hub).sweep_pending_dispatches()
        rows = self.store._conn.execute(
            "SELECT COUNT(*) AS n FROM app_seat_dispatches WHERE task_id=?",
            (task["task_id"],)).fetchone()
        self.assertEqual(rows["n"], 1)


class TestRequestRework(ServerMixin, unittest.TestCase):
    def setUp(self):
        self.start_server()
        self.owner_id, self.owner = self.make_owner()
        self.coord_id, self.coord = self.make_agent(scope="coordinator",
                                                    name="coord")
        self.dev_id, self.dev = self.make_agent(name="dev")
        _, _, created = self.client.tool_text(
            self.owner, "agent_channel_create", {"name": "rw-chan"})
        self.chan = created["id"]
        self.client.tool_text(self.owner, "agent_channel_add_member",
                              {"channel_id": self.chan, "agent_id": self.dev_id})
        self.client.tool_text(
            self.owner, "coordinator_grant",
            {"agent_id": self.coord_id, "project_id": "proj-x",
             "cloud_channel_id": self.chan})

    def tearDown(self):
        self.stop_server()

    def call(self, token, name, args=None):
        _, is_err, res = self.client.tool_text(token, name, args or {})
        return is_err, res

    def make_task(self):
        # F1: the grant in this class is channel-scoped, so the task must
        # be attributed to that channel to be in the coordinator's scope
        is_err, res = self.call(
            self.owner, "start_task",
            {"project_id": "proj-x", "goal": "build it", "agent": self.dev_id,
             "channel_id": self.chan})
        self.assertFalse(is_err)
        return res["task"]["task_id"]

    def test_rework_request_flow(self):
        task_id = self.make_task()
        # queued: nothing to rework yet
        is_err, res = self.call(self.coord, "request_rework",
                                {"task_id": task_id, "reason": "too early"})
        self.assertTrue(is_err)
        # dev claims -> claimed; coordinator may now request rework
        is_err, res = self.call(self.dev, "claim_task", {"task_id": task_id})
        self.assertFalse(is_err, res if isinstance(res, str) else "")
        is_err, res = self.call(self.coord, "get_task", {"task_id": task_id})
        version = res["task"]["version"]
        # stale fence rejected
        is_err, _ = self.call(self.coord, "request_rework",
                              {"task_id": task_id, "reason": "needs changes",
                               "expected_version": version + 9})
        self.assertTrue(is_err)
        # correct fence: request lands, state untouched, flag set
        is_err, res = self.call(self.coord, "request_rework",
                                {"task_id": task_id, "reason": "needs changes",
                                 "expected_version": version})
        self.assertFalse(is_err)
        self.assertTrue(res["task"]["rework_pending"])
        self.assertEqual(res["task"]["state"], "claimed")
        # event is auditable
        events = self.store.task_events(task_id, limit=50)
        self.assertIn("rework_requested", [e["kind"] for e in events])
        # owner decision clears the flag
        self.store._update(task_id, state="needs_decision")
        is_err, res = self.call(self.owner, "decide_task",
                                {"task_id": task_id, "action": "done",
                                 "reason": "ok"})
        self.assertFalse(is_err)
        self.assertFalse(res["task"]["rework_pending"])
        # terminal: no more rework
        is_err, _ = self.call(self.coord, "request_rework",
                              {"task_id": task_id, "reason": "again"})
        self.assertTrue(is_err)

    def test_rework_hidden_outside_grants(self):
        is_err, res = self.call(
            self.owner, "start_task",
            {"project_id": "proj-secret", "goal": "hidden",
             "agent": self.dev_id})
        secret = res["task"]["task_id"]
        self.store._update(secret, state="claimed")
        is_err, res = self.call(self.coord, "request_rework",
                                {"task_id": secret, "reason": "peek"})
        self.assertTrue(is_err)
        # P0-1: structured error payload; message kept.
        self.assertIn("任务不存在", res["message"] if isinstance(res, dict) else res)

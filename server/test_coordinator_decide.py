# Coordinator adjudication tests (owner authorization 2026-11-30).
# decide_task / cancel_task / reassign_task / requeue_task delegated to
# coordinators, bound by active grants, audited, version-fenced.
import json
import time
import unittest

from test_platform import ServerMixin


class TestCoordinatorDecide(ServerMixin, unittest.TestCase):
    def setUp(self):
        self.start_server()
        self.owner_id, self.owner = self.make_owner()
        self.coord_id, self.coord = self.make_agent(scope="coordinator",
                                                    name="coord")
        self.dev_id, self.dev = self.make_agent(name="dev")
        self.rev_id, self.rev = self.make_agent(name="rev")
        self.out_id, self.out = self.make_agent(name="outsider")
        _, _, created = self.client.tool_text(
            self.owner, "agent_channel_create", {"name": "decide-chan"})
        self.chan = created["id"]
        for member in (self.dev_id, self.rev_id):
            self.client.tool_text(self.owner, "agent_channel_add_member",
                                  {"channel_id": self.chan,
                                   "agent_id": member})

    def tearDown(self):
        self.stop_server()

    def call(self, token, name, args=None):
        _, is_err, res = self.client.tool_text(token, name, args or {})
        return is_err, res

    @staticmethod
    def msg(res):
        return res if isinstance(res, str) else json.dumps(
            res, ensure_ascii=False)

    def grant(self, channel=True):
        args = {"agent_id": self.coord_id, "project_id": "proj-x"}
        if channel:
            args["cloud_channel_id"] = self.chan
        is_err, res = self.call(self.owner, "coordinator_grant", args)
        self.assertFalse(is_err, self.msg(res))

    def start(self, **kw):
        args = {"project_id": "proj-x", "cloud_channel_id": self.chan,
                "goal": "do the thing", "agent": self.dev_id}
        args.update(kw)
        is_err, res = self.call(self.coord, "start_task", args)
        self.assertFalse(is_err, self.msg(res))
        return res["task"]["task_id"]

    def state(self, task_id):
        return self.store.get_task(task_id)["state"]

    # -- decide ------------------------------------------------------------
    def test_decide_done_and_cancel(self):
        self.grant()
        tid = self.start()
        self.store._update(tid, state="needs_decision")
        is_err, res = self.call(self.coord, "decide_task",
                                {"task_id": tid, "action": "done",
                                 "reason": "验收通过"})
        self.assertFalse(is_err, self.msg(res))
        self.assertEqual(res["state"], "done")
        events = self.store.task_events(tid, limit=50)
        decided = [e for e in events if e["kind"] == "decided"]
        self.assertTrue(decided)
        self.assertEqual(decided[-1]["who"], self.coord_id)
        tid2 = self.start()
        self.store._update(tid2, state="needs_decision")
        is_err, res = self.call(self.coord, "decide_task",
                                {"task_id": tid2, "action": "cancel",
                                 "reason": "方向取消"})
        self.assertFalse(is_err, self.msg(res))
        self.assertEqual(self.state(tid2), "cancelled")

    def test_decide_requires_needs_decision(self):
        self.grant()
        tid = self.start()
        is_err, _ = self.call(self.coord, "decide_task",
                              {"task_id": tid, "action": "done",
                               "reason": "too early"})
        self.assertTrue(is_err)
        self.assertEqual(self.state(tid), "queued")

    def test_decide_version_fence(self):
        self.grant()
        tid = self.start()
        self.store._update(tid, state="needs_decision")
        version = self.store.get_task(tid)["version"]
        is_err, _ = self.call(self.coord, "decide_task",
                              {"task_id": tid, "action": "done",
                               "reason": "stale",
                               "expected_version": version + 9})
        self.assertTrue(is_err)
        is_err, res = self.call(self.coord, "decide_task",
                                {"task_id": tid, "action": "done",
                                 "reason": "fenced ok",
                                 "expected_version": version})
        self.assertFalse(is_err, self.msg(res))

    def test_decide_hidden_without_grant_and_after_revoke(self):
        # No grant yet: coordinator cannot adjudicate; owner creates.
        is_err, res = self.call(self.owner, "start_task",
                                {"project_id": "proj-x",
                                 "cloud_channel_id": self.chan,
                                 "goal": "g", "agent": self.dev_id})
        self.assertFalse(is_err, self.msg(res))
        tid = res["task"]["task_id"]
        self.store._update(tid, state="needs_decision")
        is_err, res = self.call(self.coord, "decide_task",
                                {"task_id": tid, "action": "done",
                                 "reason": "no grant"})
        self.assertTrue(is_err)
        self.assertIn("任务不存在", self.msg(res))
        self.grant()
        is_err, _ = self.call(self.owner, "coordinator_revoke",
                              {"agent_id": self.coord_id,
                               "project_id": "proj-x"})
        self.assertFalse(is_err)
        is_err, res = self.call(self.coord, "decide_task",
                                {"task_id": tid, "action": "done",
                                 "reason": "revoked"})
        self.assertTrue(is_err)
        self.assertIn("任务不存在", self.msg(res))
        self.assertEqual(self.state(tid), "needs_decision")

    def test_project_wide_grant_sees_unattributed_task(self):
        is_err, res = self.call(self.owner, "start_task",
                                {"project_id": "proj-x", "goal": "no chan",
                                 "agent": self.dev_id})
        self.assertFalse(is_err, self.msg(res))
        tid = res["task"]["task_id"]
        self.store._update(tid, state="needs_decision")
        self.grant(channel=True)  # channel-scoped: unattributed denied
        is_err, res = self.call(self.coord, "decide_task",
                                {"task_id": tid, "action": "done",
                                 "reason": "channel grant"})
        self.assertTrue(is_err)
        self.assertIn("任务不存在", self.msg(res))
        self.grant(channel=False)  # project-wide grant covers it
        is_err, res = self.call(self.coord, "decide_task",
                                {"task_id": tid, "action": "done",
                                 "reason": "project grant"})
        self.assertFalse(is_err, self.msg(res))
        self.assertEqual(self.state(tid), "done")

    # -- cancel --------------------------------------------------------------
    def test_cancel_queued_duplicate_and_claimed(self):
        self.grant()
        tid = self.start()
        is_err, res = self.call(self.coord, "cancel_task",
                                {"task_id": tid, "reason": "重复单"})
        self.assertFalse(is_err, self.msg(res))
        self.assertEqual(res["state"], "cancelled")
        # terminal now: second cancel rejected
        is_err, _ = self.call(self.coord, "cancel_task",
                              {"task_id": tid, "reason": "again"})
        self.assertTrue(is_err)
        # claimed: cancel clears claim + lease
        tid2 = self.start()
        self.store._update(tid2, state="claimed",
                           claimed_by_id=self.dev_id,
                           claimed_by_name="dev",
                           lease_until=time.time() + 7200)
        is_err, res = self.call(self.coord, "cancel_task",
                                {"task_id": tid2, "reason": "误派"})
        self.assertFalse(is_err, self.msg(res))
        row = self.store.get_task(tid2)
        self.assertEqual(row["state"], "cancelled")
        self.assertIsNone(row["claimed_by_id"])
        self.assertIsNone(row["lease_until"])
        kinds = [e["kind"] for e in self.store.task_events(tid2, limit=50)]
        self.assertIn("cancelled", kinds)

    # -- reassign --------------------------------------------------------------
    def test_reassign_member_only(self):
        self.grant()
        tid = self.start()
        is_err, res = self.call(self.coord, "reassign_task",
                                {"task_id": tid, "agent": self.rev_id,
                                 "reason": "转交审查席执行"})
        self.assertFalse(is_err, self.msg(res))
        self.assertEqual(res["task"]["assignee_id"], self.rev_id)
        # outsider is not a channel member
        is_err, _ = self.call(self.coord, "reassign_task",
                              {"task_id": tid, "agent": self.out_id,
                               "reason": "nope"})
        self.assertTrue(is_err)
        self.assertEqual(self.store.get_task(tid)["assignee_id"],
                         self.rev_id)
        kinds = [e["kind"] for e in self.store.task_events(tid, limit=50)]
        self.assertIn("reassigned", kinds)

    # -- requeue ---------------------------------------------------------------
    def test_requeue_expired_lease_only(self):
        self.grant()
        tid = self.start()
        self.store._update(tid, state="claimed",
                           claimed_by_id=self.dev_id,
                           claimed_by_name="dev",
                           lease_until=time.time() + 7200)
        is_err, _ = self.call(self.coord, "requeue_task",
                              {"task_id": tid, "reason": "卡住"})
        self.assertTrue(is_err)  # lease still live
        self.store._update(tid, lease_until=time.time() - 5)
        is_err, res = self.call(self.coord, "requeue_task",
                                {"task_id": tid, "reason": "租约过期回收"})
        self.assertFalse(is_err, self.msg(res))
        self.assertEqual(res["state"], "queued")
        row = self.store.get_task(tid)
        self.assertIsNone(row["claimed_by_id"])
        kinds = [e["kind"] for e in self.store.task_events(tid, limit=50)]
        self.assertIn("requeued", kinds)

    def test_requeue_dispatched_needs_age(self):
        self.grant()
        tid = self.start()
        self.store._update(tid, state="dispatched")
        is_err, _ = self.call(self.coord, "requeue_task",
                              {"task_id": tid, "reason": "fresh"})
        self.assertTrue(is_err)
        self.store._conn.execute(
            "UPDATE tasks SET updated_at=? WHERE task_id=?",
            (time.time() - 7200, tid))
        self.store._conn.commit()
        is_err, res = self.call(self.coord, "requeue_task",
                                {"task_id": tid, "reason": "下发超时"})
        self.assertFalse(is_err, self.msg(res))
        self.assertEqual(res["state"], "queued")

    def test_requeue_needs_decision_released_and_reclaim_by_assignee(self):
        self.grant()
        tid = self.start()
        is_err, claimed = self.call(self.dev, "claim_task", {"task_id": tid})
        self.assertFalse(is_err, self.msg(claimed))
        gen1 = claimed["execution_generation"]
        nonce1 = claimed["execution_nonce"]

        is_err, rel = self.call(self.dev, "release_task",
                                {"task_id": tid, "reason": "环境暂不可用",
                                 "execution_generation": gen1,
                                 "execution_nonce": nonce1})
        self.assertFalse(is_err, self.msg(rel))
        row = self.store.get_task(tid)
        self.assertEqual(row["state"], "needs_decision")
        self.assertEqual(row["decision_reason"], "released")
        ver = row["version"]

        # Missing expected_version is rejected (409)
        is_err, err = self.call(self.coord, "requeue_task",
                                {"task_id": tid, "reason": "无围栏尝试"})
        self.assertTrue(is_err, self.msg(err))
        self.assertIn("expected_version", self.msg(err))
        self.assertEqual(self.store.get_task(tid)["state"], "needs_decision")

        # Stale expected_version is rejected (409)
        is_err, err = self.call(self.coord, "requeue_task",
                                {"task_id": tid, "reason": "过期版本",
                                 "expected_version": ver + 1})
        self.assertTrue(is_err, self.msg(err))
        self.assertIn("版本已变", self.msg(err))
        self.assertEqual(self.store.get_task(tid)["state"], "needs_decision")

        # Matching expected_version succeeds: queued, fields cleared, audited
        is_err, res = self.call(self.coord, "requeue_task",
                                {"task_id": tid, "reason": "环境恢复，放回队列",
                                 "expected_version": ver})
        self.assertFalse(is_err, self.msg(res))
        self.assertEqual(res["state"], "queued")
        row = self.store.get_task(tid)
        self.assertEqual(row["state"], "queued")
        self.assertIsNone(row["decision_reason"])
        self.assertIsNone(row["claimed_by_id"])
        self.assertIsNone(row["claimed_by_name"])
        self.assertIsNone(row["lease_until"])
        requeued = [e for e in self.store.task_events(tid, limit=50)
                    if e["kind"] == "requeued"]
        self.assertEqual(len(requeued), 1)
        self.assertEqual(requeued[0]["who"], self.coord_id)
        self.assertIn("环境恢复，放回队列", requeued[0]["text"])

        # Original assignee can claim the requeued task cleanly
        is_err, claimed2 = self.call(self.dev, "claim_task", {"task_id": tid})
        self.assertFalse(is_err, self.msg(claimed2))
        self.assertGreater(claimed2["execution_generation"], gen1)
        self.assertTrue(claimed2["execution_nonce"])
        self.assertNotEqual(claimed2["execution_nonce"], nonce1)
        row2 = self.store.get_task(tid)
        self.assertEqual(row2["state"], "claimed")
        self.assertEqual(row2["claimed_by_id"], self.dev_id)

    def test_requeue_needs_decision_other_reasons_rejected_409(self):
        from platform import PlatformError
        self.grant()
        for reason in (None, "rounds_exceeded", "no_reviewer",
                       "review_released", "no_pack_agent"):
            tid = self.start()
            self.store._update(tid, state="needs_decision",
                               decision_reason=reason)
            ver = self.store.get_task(tid)["version"]
            with self.assertRaises(PlatformError) as ctx:
                self.store.coordinator_requeue_task(
                    self.coord_id, tid, "try requeue",
                    expected_version=ver)
            self.assertEqual(ctx.exception.http_status, 409, reason)
            row = self.store.get_task(tid)
            self.assertEqual(row["state"], "needs_decision")
            self.assertEqual(row["decision_reason"], reason)
            requeued = [e for e in self.store.task_events(tid, limit=50)
                        if e["kind"] == "requeued"]
            self.assertEqual(requeued, [], reason)

    def test_requeue_needs_decision_version_fence_409_status(self):
        from platform import PlatformError
        self.grant()
        tid = self.start()
        self.store._update(tid, state="needs_decision",
                           decision_reason="released")
        ver = self.store.get_task(tid)["version"]
        with self.assertRaises(PlatformError) as ctx_missing:
            self.store.coordinator_requeue_task(
                self.coord_id, tid, "missing fence")
        self.assertEqual(ctx_missing.exception.http_status, 409)
        with self.assertRaises(PlatformError) as ctx_stale:
            self.store.coordinator_requeue_task(
                self.coord_id, tid, "stale fence",
                expected_version=ver + 7)
        self.assertEqual(ctx_stale.exception.http_status, 409)
        self.assertEqual(ctx_stale.exception.code, "stale_version")
        # Other non-requeueable states remain 409
        tid_q = self.start()
        with self.assertRaises(PlatformError) as ctx_q:
            self.store.coordinator_requeue_task(
                self.coord_id, tid_q, "already queued",
                expected_version=self.store.get_task(tid_q)["version"])
        self.assertEqual(ctx_q.exception.http_status, 409)


if __name__ == "__main__":
    unittest.main()

# Execution-generation fence (task 0dd6d95c).
# attempt_id is the per-request idempotency key. execution_generation
# (tasks.attempt) is the epoch minted by a fresh claim or start_rework.
# Omitting the epoch fails closed. These tests do not use the test
# client's automatic fill, except where a call is intentionally on the
# new-client path.
import json
import threading
import time
import unittest

from test_platform import ServerMixin
from platform import PlatformError

SHA = "abc123abc123abc123abc123abc123abc123abcd"


class TestExecutionGeneration(ServerMixin, unittest.TestCase):
    def setUp(self):
        self.start_server()
        self.owner_id, self.owner = self.make_owner()
        self.coord_id, self.coord = self.make_agent(scope="coordinator", name="coord")
        self.dev_id, self.dev = self.make_agent(name="dev")
        self.rev_id, self.rev = self.make_agent(name="rev")
        _, _, created = self.client.tool_text(
            self.owner, "agent_channel_create", {"name": "gen-chan"})
        self.chan = created["id"]
        for member in (self.dev_id, self.rev_id, self.coord_id):
            self.client.tool_text(self.owner, "agent_channel_add_member",
                                  {"channel_id": self.chan, "agent_id": member})
        err, _ = self.call(self.owner, "coordinator_grant", {
            "agent_id": self.coord_id, "project_id": "proj-x",
            "cloud_channel_id": self.chan})
        self.assertFalse(err)

    def tearDown(self):
        self.stop_server()

    def call(self, token, name, args=None, legacy=False):
        _, is_err, res = self.client.tool_text(
            token, name, args or {}, legacy=legacy)
        return is_err, res

    @staticmethod
    def msg(res):
        return res if isinstance(res, str) else json.dumps(res, ensure_ascii=False)

    def start_task(self):
        err, res = self.call(self.owner, "start_task", {
            "project_id": "proj-x", "cloud_channel_id": self.chan,
            "goal": "generation fence", "agent": self.dev_id,
            "reviewer": self.rev_id})
        self.assertFalse(err, self.msg(res))
        return res["task"]["task_id"]

    def claim(self, tid, attempt_id="claim-1"):
        err, res = self.call(self.dev, "claim_task", {
            "task_id": tid, "attempt_id": attempt_id})
        self.assertFalse(err, self.msg(res))
        return res

    def test_reclaim_same_seat_same_round_does_not_mint(self):
        tid = self.start_task()
        first = self.claim(tid, "open-1")
        self.assertEqual(first["execution_generation"], 1)
        before = self.store._row(tid)
        second_err, second = self.call(self.dev, "claim_task", {
            "task_id": tid, "attempt_id": "open-2"})
        # Inside the silent period a same-seat reclaim does not mint,
        # does not return a nonce, and does not renew the lease.
        self.assertTrue(second_err)
        self.assertIn("rotation_silent_period", self.msg(second))
        self.assertNotIn(first["execution_nonce"], self.msg(second))
        row = self.store._row(tid)
        self.assertEqual(row["attempt"], 1)
        self.assertEqual(row["state"], "claimed")
        self.assertEqual(row["lease_until"], before["lease_until"])
        self.assertEqual(row["version"], before["version"])
        self.assertEqual(row["generation_nonce"], before["generation_nonce"])
        # The idempotency key that opened the epoch stays. The second
        # request's attempt_id is not the generation.
        self.assertEqual(row["attempt_id"], "open-1")
        self.assertNotEqual(row["attempt_id"], "open-2")

    def test_expired_lease_then_new_claim_mints_and_old_generation_fails(self):
        tid = self.start_task()
        self.claim(tid, "exp-1")
        self.store._conn.execute(
            "UPDATE tasks SET lease_until=? WHERE task_id=?",
            (time.time() - 5, tid))
        self.store._conn.commit()
        err, res = self.call(self.dev, "heartbeat", {
            "task_id": tid, "execution_generation": 1})
        self.assertTrue(err)
        self.assertIn("租约已过期", self.msg(res))
        self.assertEqual(self.store._row(tid)["attempt"], 1)
        self.store.expire_leases()
        self.assertEqual(self.store._row(tid)["state"], "queued")
        again = self.claim(tid, "exp-2")
        self.assertEqual(again["execution_generation"], 2)
        err, res = self.call(self.dev, "heartbeat", {
            "task_id": tid, "execution_generation": 1,
            "attempt_id": "hb-old"})
        self.assertTrue(err)
        self.assertIn("执行代次已变", self.msg(res))
        self.assertEqual(self.store._row(tid)["attempt"], 2)
        self.assertEqual(self.store._row(tid)["state"], "claimed")

    def test_revoke_blocks_fenced_calls_without_moving_generation(self):
        tid = self.start_task()
        self.claim(tid, "rv-1")
        grant = self.store._conn.execute(
            "SELECT grant_id FROM coordinator_grants WHERE agent_id=?",
            (self.coord_id,)).fetchone()
        self.store._update(tid, created_by=self.coord_id,
                           grant_id=grant["grant_id"])
        self.store._conn.commit()
        before = self.store._row(tid)
        self.store.revoke_coordinator(self.coord_id, "proj-x")
        err, res = self.call(self.dev, "heartbeat", {
            "task_id": tid, "execution_generation": before["attempt"]})
        self.assertTrue(err)
        self.assertIn("撤销", self.msg(res))
        err, res = self.call(self.dev, "submit_result", {
            "task_id": tid, "summary": "nope", "commit": SHA,
            "execution_generation": before["attempt"],
            "attempt_id": "sub-revoked"})
        self.assertTrue(err)
        self.assertIn("撤销", self.msg(res))
        row = self.store._row(tid)
        self.assertEqual(row["attempt"], before["attempt"])
        self.assertEqual(row["state"], "claimed")
        self.assertIsNone(row["commit_sha"])

    def test_cancel_keeps_generation_and_rejects_later_call(self):
        tid = self.start_task()
        claimed = self.claim(tid, "cx-1")
        gen = claimed["execution_generation"]
        cancelled = self.store.coordinator_cancel_task(
            self.owner_id, tid, "重复单", unrestricted=True)
        self.assertEqual(cancelled["state"], "cancelled")
        self.assertEqual(self.store._row(tid)["attempt"], gen)
        err, res = self.call(self.dev, "report_progress", {
            "task_id": tid, "text": "still here",
            "execution_generation": gen})
        self.assertTrue(err)
        self.assertIn("已取消", self.msg(res))
        self.assertEqual(self.store._row(tid)["attempt"], gen)

    def test_replay_does_not_mint_and_new_attempt_with_old_generation_fails(self):
        tid = self.start_task()
        first = self.claim(tid, "same")
        second_err, second = self.call(self.dev, "claim_task", {
            "task_id": tid, "attempt_id": "same"})
        self.assertFalse(second_err, self.msg(second))
        self.assertEqual(first["execution_generation"], 1)
        self.assertEqual(second["execution_generation"], 1)
        self.assertEqual(self.store._row(tid)["attempt"], 1)
        err, res = self.call(self.dev, "report_progress", {
            "task_id": tid, "text": "once",
            "execution_generation": 1, "attempt_id": "prog-1"})
        self.assertFalse(err, self.msg(res))
        err, replay = self.call(self.dev, "report_progress", {
            "task_id": tid, "text": "once-again",
            "execution_generation": 0, "attempt_id": "prog-1"})
        self.assertFalse(err, self.msg(replay))
        err, res = self.call(self.dev, "report_progress", {
            "task_id": tid, "text": "stale",
            "execution_generation": 0, "attempt_id": "prog-2"})
        self.assertTrue(err)
        self.assertIn("执行代次已变", self.msg(res))
        texts = [e["text"] for e in self.store.task_events(tid, limit=20)
                 if e["kind"] == "progress"]
        self.assertEqual(texts, ["once"])
        self.assertEqual(self.store._row(tid)["attempt"], 1)

    def test_concurrent_claims_mint_one_generation(self):
        tid = self.start_task()
        results = {}

        def run(key):
            try:
                results[key] = self.store.claim_task(
                    tid, self.dev_id, "dev", attempt_id=key)
            except PlatformError as exc:
                results[key] = exc

        threads = [threading.Thread(target=run, args=("c-a",)),
                   threading.Thread(target=run, args=("c-b",))]
        for thread in threads:
            thread.start()
        for thread in threads:
            thread.join()
        self.assertEqual(self.store._row(tid)["attempt"], 1)
        self.assertEqual(self.store._row(tid)["state"], "claimed")
        gens = []
        for value in results.values():
            if isinstance(value, PlatformError):
                continue
            gens.append(value["execution_generation"])
        self.assertTrue(gens)
        self.assertTrue(all(gen == 1 for gen in gens))

    def test_old_client_omission_is_rejected(self):
        tid = self.start_task()
        self.claim(tid, "old-1")
        lease = self.store._row(tid)["lease_until"]
        err, res = self.call(self.dev, "heartbeat", {"task_id": tid}, legacy=True)
        self.assertTrue(err)
        self.assertIn("必须带上 execution_generation", self.msg(res))
        self.assertIn("不会降级", self.msg(res))
        self.assertNotIn("list_my_tasks", self.msg(res))
        self.assertNotIn(str(self.store._row(tid)["attempt"]), self.msg(res))
        row = self.store._row(tid)
        self.assertEqual(row["attempt"], 1)
        self.assertEqual(row["lease_until"], lease)
        self.assertEqual(row["state"], "claimed")
        err, res = self.call(self.dev, "submit_result", {
            "task_id": tid, "summary": "old client", "commit": SHA}, legacy=True)
        self.assertTrue(err)
        self.assertIn("必须带上 execution_generation", self.msg(res))
        self.assertEqual(self.store._row(tid)["state"], "claimed")
        self.assertIsNone(self.store._row(tid)["commit_sha"])

    def test_review_delivery_rejects_old_and_unbound_generation(self):
        tid = self.start_task()
        claimed = self.claim(tid, "rvw-1")
        err, res = self.call(self.dev, "submit_result", {
            "task_id": tid, "summary": "ready", "commit": SHA,
            "branch": "task/0dd6d95c843d41979236da408b6595ca",
            "execution_generation": claimed["execution_generation"]})
        self.assertFalse(err, self.msg(res))
        err, mine = self.call(self.rev, "list_my_tasks")
        self.assertFalse(err)
        review_id = mine["tasks"][0]["task_id"]
        err, claimed_review = self.call(self.rev, "claim_task", {
            "task_id": review_id, "attempt_id": "rev-claim"})
        self.assertFalse(err, self.msg(claimed_review))
        self.assertEqual(claimed_review["execution_generation"], 1)
        self.assertEqual(self.store._row(review_id)["bound_generation"],
                         claimed["execution_generation"])
        err, res = self.call(self.rev, "submit_result", {
            "task_id": review_id, "verdict": "approve", "summary": "old",
            "execution_generation": 0, "attempt_id": "verd-old"})
        self.assertTrue(err)
        self.assertIn("执行代次已变", self.msg(res))
        self.assertEqual(self.store._row(review_id)["state"], "claimed")
        self.assertEqual(self.store._row(tid)["state"], "reviewing")
        self.store._conn.execute(
            "UPDATE tasks SET bound_generation=NULL WHERE task_id=?",
            (review_id,))
        self.store._conn.commit()
        err, res = self.call(self.rev, "submit_result", {
            "task_id": review_id, "verdict": "approve", "summary": "unbound",
            "execution_generation": 1, "attempt_id": "verd-unbound"})
        self.assertTrue(err)
        self.assertIn("没有执行代次绑定", self.msg(res))
        self.assertNotIn("请实现方", self.msg(res))
        self.assertIn("禁止把空绑定回填", self.msg(res))
        self.assertEqual(self.store._row(review_id)["state"], "claimed")
        self.store._conn.execute(
            "UPDATE tasks SET bound_generation=? WHERE task_id=?",
            (claimed["execution_generation"], review_id))
        self.store._conn.execute(
            "UPDATE tasks SET attempt=? WHERE task_id=?",
            (claimed["execution_generation"] + 1, tid))
        self.store._conn.commit()
        err, res = self.call(self.rev, "submit_result", {
            "task_id": review_id, "verdict": "approve", "summary": "moved",
            "execution_generation": 1, "attempt_id": "verd-moved"})
        self.assertTrue(err)
        self.assertIn("审查交付绑定的执行代次", self.msg(res))
        self.assertEqual(self.store._row(tid)["state"], "reviewing")
        self.assertIsNone(self.store._row(tid)["verdict"])

    def test_cache_loss_same_seat_reclaim_cannot_replay(self):
        tid = self.start_task()
        opened = self.claim(tid, "cache-1")
        nonce = opened["execution_nonce"]
        gen = opened["execution_generation"]
        err, res = self.call(self.dev, "heartbeat", {
            "task_id": tid, "execution_generation": gen,
            "execution_nonce": nonce, "attempt_id": "hb-ok"}, legacy=True)
        self.assertFalse(err, self.msg(res))
        err, mine = self.call(self.dev, "list_my_tasks")
        self.assertFalse(err)
        listed = next(t for t in mine["tasks"] if t["task_id"] == tid)
        self.assertNotIn("execution_generation", listed)
        self.assertNotIn("execution_nonce", listed)
        err, res = self.call(self.dev, "heartbeat", {
            "task_id": tid, "execution_generation": listed["attempt"],
            "attempt_id": "hb-refresh"}, legacy=True)
        self.assertTrue(err)
        self.assertIn("必须带上 execution_nonce", self.msg(res))
        self.assertNotIn("list_my_tasks", self.msg(res))
        self.assertNotIn(nonce, self.msg(res))
        err, again = self.call(self.dev, "claim_task", {
            "task_id": tid, "attempt_id": "cache-2"})
        self.assertTrue(err)
        self.assertIn("rotation_silent_period", self.msg(again))
        self.assertNotIn(nonce, self.msg(again))
        err, res = self.call(self.dev, "heartbeat", {
            "task_id": tid,
            "execution_generation": gen,
            "attempt_id": "hb-reclaim"}, legacy=True)
        self.assertTrue(err)
        self.assertIn("必须带上 execution_nonce", self.msg(res))
        err, res = self.call(self.dev, "submit_result", {
            "task_id": tid, "summary": "replay", "commit": SHA,
            "execution_generation": gen, "execution_nonce": "0" * 32,
            "attempt_id": "sub-bad"}, legacy=True)
        self.assertTrue(err)
        self.assertIn("凭证冲突", self.msg(res))
        self.assertNotIn(nonce, self.msg(res))
        self.assertEqual(self.store._row(tid)["state"], "claimed")
        self.assertIsNone(self.store._row(tid)["commit_sha"])

    def test_old_executor_cannot_adopt_refreshed_generation(self):
        tid = self.start_task()
        opened = self.claim(tid, "old-exec-1")
        old_nonce = opened["execution_nonce"]
        self.store._conn.execute(
            "UPDATE tasks SET lease_until=? WHERE task_id=?",
            (time.time() - 5, tid))
        self.store._conn.commit()
        self.store.expire_leases()
        self.assertEqual(self.store._row(tid)["state"], "queued")
        again = self.claim(tid, "old-exec-2")
        new_gen = again["execution_generation"]
        new_nonce = again["execution_nonce"]
        self.assertEqual(new_gen, 2)
        self.assertNotEqual(new_nonce, old_nonce)
        err, res = self.call(self.dev, "submit_result", {
            "task_id": tid, "summary": "stale artifact", "commit": SHA,
            "execution_generation": 1, "execution_nonce": old_nonce,
            "attempt_id": "sub-old"}, legacy=True)
        self.assertTrue(err)
        self.assertIn("执行代次已变", self.msg(res))
        self.assertNotIn(str(new_gen), self.msg(res))
        self.assertNotIn(new_nonce, self.msg(res))
        err, mine = self.call(self.dev, "list_my_tasks")
        listed = next(t for t in mine["tasks"] if t["task_id"] == tid)
        err, res = self.call(self.dev, "submit_result", {
            "task_id": tid, "summary": "refreshed artifact", "commit": SHA,
            "execution_generation": listed["attempt"],
            "attempt_id": "sub-refresh"}, legacy=True)
        self.assertTrue(err)
        self.assertIn("必须带上 execution_nonce", self.msg(res))
        self.assertNotIn(new_nonce, self.msg(res))
        self.assertEqual(self.store._row(tid)["state"], "claimed")
        self.assertIsNone(self.store._row(tid)["commit_sha"])

    def test_five_dev_seats_and_review_client_fail_closed(self):
        seats = ("Grok Build", "Muse", "Codex", "Mac Codex", "AGY")
        review_names = ("ChatGPT", "GPT Chat")
        for name in seats:
            dev_id, dev = self.make_agent(name=name)
            self.client.tool_text(
                self.owner, "agent_channel_add_member",
                {"channel_id": self.chan, "agent_id": dev_id})
            err, res = self.call(self.owner, "start_task", {
                "project_id": "proj-x", "cloud_channel_id": self.chan,
                "goal": "seat " + name, "agent": dev_id,
                "reviewer": self.rev_id})
            self.assertFalse(err, self.msg(res))
            tid = res["task"]["task_id"]
            err, claimed = self.call(dev, "claim_task", {
                "task_id": tid, "attempt_id": "seat-open"})
            self.assertFalse(err, self.msg(claimed))
            self.assertIn("execution_nonce", claimed)
            err, mine = self.call(dev, "list_my_tasks")
            listed = next(t for t in mine["tasks"] if t["task_id"] == tid)
            self.assertNotIn("execution_generation", listed)
            self.assertNotIn("execution_nonce", listed)
            err, res = self.call(dev, "heartbeat", {"task_id": tid}, legacy=True)
            self.assertTrue(err)
            self.assertIn("必须带上 execution_generation", self.msg(res))
            self.assertNotIn("list_my_tasks", self.msg(res))
            err, res = self.call(dev, "heartbeat", {
                "task_id": tid, "execution_generation": listed["attempt"]},
                legacy=True)
            self.assertTrue(err)
            self.assertIn("必须带上 execution_nonce", self.msg(res))
        for name in review_names:
            rev_id, rev = self.make_agent(name=name)
            self.client.tool_text(
                self.owner, "agent_channel_add_member",
                {"channel_id": self.chan, "agent_id": rev_id})
            err, res = self.call(self.owner, "start_task", {
                "project_id": "proj-x", "cloud_channel_id": self.chan,
                "goal": "review client " + name, "agent": self.dev_id,
                "reviewer": rev_id})
            self.assertFalse(err, self.msg(res))
            tid = res["task"]["task_id"]
            opened = self.claim(tid, "rev-seat-" + name)
            err, res = self.call(self.dev, "submit_result", {
                "task_id": tid, "summary": "ready", "commit": SHA,
                "branch": "task/0dd6d95c843d41979236da408b6595ca",
                "execution_generation": opened["execution_generation"],
                "execution_nonce": opened["execution_nonce"]}, legacy=True)
            self.assertFalse(err, self.msg(res))
            err, mine = self.call(rev, "list_my_tasks")
            review_id = next(t["task_id"] for t in mine["tasks"]
                             if t["task_id"] != tid)
            err, claimed_review = self.call(rev, "claim_task", {
                "task_id": review_id, "attempt_id": "rev-open-" + name})
            self.assertFalse(err, self.msg(claimed_review))
            self.assertIn("execution_nonce", claimed_review)
            err, res = self.call(rev, "submit_result", {
                "task_id": review_id, "verdict": "approve",
                "summary": "omit"}, legacy=True)
            self.assertTrue(err)
            self.assertIn("必须带上 execution_generation", self.msg(res))
            self.assertEqual(self.store._row(tid)["state"], "reviewing")


if __name__ == "__main__":
    unittest.main()

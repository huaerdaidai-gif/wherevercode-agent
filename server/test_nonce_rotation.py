# Same-seat nonce rotation (task 1f10be4c, revised design).
# Silence gate is 15 minutes. Rotation is at most once per 30 minutes.
# A reclaim that does not rotate does not renew the lease.
import json
import sqlite3
import threading
import time
import unittest

import platform
from test_platform import ServerMixin

SHA = "abc123abc123abc123abc123abc123abc123abcd"


class TestNonceRotation(ServerMixin, unittest.TestCase):
    def setUp(self):
        self.start_server()
        self.owner_id, self.owner = self.make_owner()
        self.coord_id, self.coord = self.make_agent(scope="coordinator", name="coord")
        self.dev_id, self.dev = self.make_agent(name="dev")
        self.rev_id, self.rev = self.make_agent(name="rev")
        self.other_id, self.other = self.make_agent(name="other")
        _, _, created = self.client.tool_text(
            self.owner, "agent_channel_create", {"name": "rot-chan"})
        self.chan = created["id"]
        for member in (self.dev_id, self.rev_id, self.coord_id, self.other_id):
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

    def start_task(self, reviewer=True):
        args = {
            "project_id": "proj-x", "cloud_channel_id": self.chan,
            "goal": "rotate nonce", "agent": self.dev_id}
        if reviewer:
            args["reviewer"] = self.rev_id
        err, res = self.call(self.owner, "start_task", args)
        self.assertFalse(err, self.msg(res))
        return res["task"]["task_id"]

    def claim(self, tid, attempt_id="claim-1", token=None):
        err, res = self.call(token or self.dev, "claim_task", {
            "task_id": tid, "attempt_id": attempt_id})
        self.assertFalse(err, self.msg(res))
        return res

    def age_activity(self, tid, seconds):
        self.store._conn.execute(
            "UPDATE tasks SET last_nonce_activity_at=? WHERE task_id=?",
            (time.time() - seconds, tid))
        self.store._conn.commit()

    def test_platform_refuses_second_live_claim_for_one_seat(self):
        # Superseded contract (Funk ruling 2026-12-06, task c616dda3;
        # ported by wake fix 75153627 Gate A): this test used to pin
        # "the platform allows two live claims for one seat - one-claim
        # discipline is the caller's own". The one-active-task rule is
        # now a platform hard rule: the second live claim is refused
        # and audited, the first claim stays untouched.
        first = self.start_task(reviewer=False)
        second = self.start_task(reviewer=False)
        self.claim(first, "cap-1")
        err, res = self.call(self.dev, "claim_task", {
            "task_id": second, "attempt_id": "cap-2"})
        self.assertTrue(err)
        self.assertIn("在办单", self.msg(res))
        self.assertEqual(self.store._row(first)["state"], "claimed")
        self.assertEqual(self.store._row(second)["state"], "queued")
        kinds = [e["kind"] for e in self.store.task_events(second)]
        self.assertIn("claim_refused_busy", kinds)

    def test_reclaim_recovers_lost_receipt_without_rotation(self):
        tid = self.start_task()
        opened = self.claim(tid, "open-1")
        nonce = opened["execution_nonce"]
        before = self.store._row(tid)
        err, res = self.call(self.dev, "claim_task", {
            "task_id": tid, "attempt_id": "again-1"})
        self.assertFalse(err, self.msg(res))
        self.assertTrue(res.get("receipt_recovered"))
        self.assertEqual(res["execution_nonce"], nonce)
        self.assertEqual(res["execution_generation"], opened["execution_generation"])
        row = self.store._row(tid)
        self.assertEqual(row["attempt"], before["attempt"])
        self.assertEqual(row["attempt_id"], "open-1")
        self.assertEqual(row["generation_nonce"], nonce)
        self.assertEqual(row["lease_until"], before["lease_until"])
        self.assertEqual(row["version"], before["version"])
        self.assertEqual(int(row["nonce_epoch"] or 0), 0)
        kinds = [e["kind"] for e in self.store.task_events(tid)]
        self.assertNotIn("claim_nonce_rotated", kinds)

    def test_recovery_closed_after_credential_use(self):
        tid = self.start_task()
        opened = self.claim(tid, "open-used")
        err, res = self.call(self.dev, "report_progress", {
            "task_id": tid, "text": "working", "attempt_id": "prog-1",
            "execution_generation": opened["execution_generation"],
            "execution_nonce": opened["execution_nonce"]})
        self.assertFalse(err, self.msg(res))
        err, res = self.call(self.dev, "claim_task", {
            "task_id": tid, "attempt_id": "again-used"})
        self.assertTrue(err)
        self.assertIn("rotation_silent_period", self.msg(res))

    def test_heartbeat_does_not_reset_silence_and_rotation_keeps_generation(self):
        tid = self.start_task()
        opened = self.claim(tid, "open-hb")
        nonce = opened["execution_nonce"]
        gen = opened["execution_generation"]
        self.age_activity(tid, platform.NONCE_SILENT_SECONDS + 5)
        anchor = self.store._row(tid)["last_nonce_activity_at"]
        err, res = self.call(self.dev, "heartbeat", {
            "task_id": tid, "execution_generation": gen,
            "execution_nonce": nonce, "attempt_id": "hb-1"})
        self.assertFalse(err, self.msg(res))
        self.assertEqual(self.store._row(tid)["last_nonce_activity_at"], anchor)
        err, rotated = self.call(self.dev, "claim_task", {
            "task_id": tid, "attempt_id": "rot-1"})
        self.assertFalse(err, self.msg(rotated))
        self.assertEqual(rotated["execution_generation"], gen)
        self.assertNotEqual(rotated["execution_nonce"], nonce)
        self.assertTrue(rotated.get("nonce_rotated"))
        row = self.store._row(tid)
        self.assertEqual(row["attempt"], gen)
        self.assertEqual(row["attempt_id"], "open-hb")
        self.assertEqual(int(row["nonce_epoch"]), 1)
        self.assertGreater(row["lease_until"], anchor)
        event = next(e for e in self.store.task_events(tid)
                     if e["kind"] == "claim_nonce_rotated")
        self.assertNotIn(nonce, event["text"])
        self.assertNotIn(rotated["execution_nonce"], event["text"])
        self.assertEqual(event["generation"], gen)

    def test_progress_resets_silence(self):
        tid = self.start_task()
        opened = self.claim(tid, "open-p")
        self.age_activity(tid, platform.NONCE_SILENT_SECONDS + 5)
        err, res = self.call(self.dev, "report_progress", {
            "task_id": tid, "text": "仍在写",
            "execution_generation": opened["execution_generation"],
            "execution_nonce": opened["execution_nonce"],
            "attempt_id": "prog-1"})
        self.assertFalse(err, self.msg(res))
        before = self.store._row(tid)
        err, res = self.call(self.dev, "claim_task", {
            "task_id": tid, "attempt_id": "rot-blocked"})
        self.assertTrue(err)
        self.assertIn("rotation_silent_period", self.msg(res))
        row = self.store._row(tid)
        self.assertEqual(row["generation_nonce"], before["generation_nonce"])
        self.assertEqual(row["lease_until"], before["lease_until"])

    def test_rotation_is_rate_limited(self):
        tid = self.start_task()
        opened = self.claim(tid, "open-lim")
        self.age_activity(tid, platform.NONCE_SILENT_SECONDS + 5)
        err, rotated = self.call(self.dev, "claim_task", {
            "task_id": tid, "attempt_id": "rot-a"})
        self.assertFalse(err, self.msg(rotated))
        self.age_activity(tid, platform.NONCE_SILENT_SECONDS + 5)
        before = self.store._row(tid)
        err, res = self.call(self.dev, "claim_task", {
            "task_id": tid, "attempt_id": "rot-b"})
        self.assertTrue(err)
        self.assertIn("rotation_rate_limited", self.msg(res))
        self.assertNotIn(rotated["execution_nonce"], self.msg(res))
        row = self.store._row(tid)
        self.assertEqual(row["generation_nonce"], before["generation_nonce"])
        self.assertEqual(row["lease_until"], before["lease_until"])
        self.assertEqual(int(row["nonce_epoch"]), 1)

    def test_other_seat_still_rejected(self):
        tid = self.start_task()
        self.claim(tid, "open-own")
        self.age_activity(tid, platform.NONCE_SILENT_SECONDS + 5)
        err, res = self.call(self.other, "claim_task", {
            "task_id": tid, "attempt_id": "steal"})
        self.assertTrue(err)
        self.assertIn("别人领走", self.msg(res))
        self.assertEqual(int(self.store._row(tid)["nonce_epoch"] or 0), 0)

    def test_old_nonce_is_nonce_rotated_and_new_submit_stays_bound(self):
        tid = self.start_task()
        opened = self.claim(tid, "open-sub")
        old = opened["execution_nonce"]
        gen = opened["execution_generation"]
        self.age_activity(tid, platform.NONCE_SILENT_SECONDS + 5)
        err, rotated = self.call(self.dev, "claim_task", {
            "task_id": tid, "attempt_id": "rot-sub"})
        self.assertFalse(err, self.msg(rotated))
        new = rotated["execution_nonce"]
        err, res = self.call(self.dev, "submit_result", {
            "task_id": tid, "summary": "stale", "commit": SHA,
            "branch": "task/1f10be4c30b1497db393577c02b37f03",
            "execution_generation": gen, "execution_nonce": old,
            "attempt_id": "sub-old"})
        self.assertTrue(err)
        self.assertIn("nonce_rotated", self.msg(res))
        self.assertNotIn(new, self.msg(res))
        self.assertNotIn(old, self.msg(res))
        row = self.store._row(tid)
        self.assertEqual(row["state"], "claimed")
        self.assertEqual(row["attempt"], gen)
        self.assertIsNone(row["commit_sha"])
        audit = [e for e in self.store.task_events(tid)
                 if e["kind"] == "nonce_rotated_rejected"]
        self.assertEqual(len(audit), 1)
        self.assertNotIn(new, audit[0]["text"])
        self.assertNotIn(old, audit[0]["text"])
        self.assertEqual(audit[0]["generation"], gen)
        err, res = self.call(self.dev, "submit_result", {
            "task_id": tid, "summary": "recovered delivery", "commit": SHA,
            "branch": "task/1f10be4c30b1497db393577c02b37f03",
            "execution_generation": gen, "execution_nonce": new,
            "attempt_id": "sub-new"})
        self.assertFalse(err, self.msg(res))
        self.assertIn("recovered", self.msg(res))
        submitted = next(e for e in self.store.task_events(tid)
                         if e["kind"] == "submitted")
        self.assertIn("recovered", submitted["text"])
        err, mine = self.call(self.rev, "list_my_tasks")
        self.assertFalse(err)
        review = next(t for t in mine["tasks"] if t["task_id"] != tid)
        self.assertEqual(review["nonce_epoch"], gen and 1)
        self.assertTrue(review["recovered"])
        self.assertTrue(review["delivery"]["recovered"])
        self.assertEqual(self.store._row(review["task_id"])["bound_generation"], gen)
        self.assertEqual(self.store._row(tid)["attempt"], gen)
        # Same attempt_id replays the landed submit even with the old nonce.
        err, replay = self.call(self.dev, "submit_result", {
            "task_id": tid, "summary": "ignored", "commit": SHA,
            "branch": "task/1f10be4c30b1497db393577c02b37f03",
            "execution_generation": gen, "execution_nonce": old,
            "attempt_id": "sub-new"})
        self.assertFalse(err, self.msg(replay))
        self.assertEqual(replay.get("state"), res.get("state"))
        audit_after = [e for e in self.store.task_events(tid)
                       if e["kind"] == "nonce_rotated_rejected"]
        self.assertEqual(len(audit_after), 1)
        # The review claim can rotate without moving the parent's generation
        # or the binding stamped on the review.
        err, claimed_review = self.call(self.rev, "claim_task", {
            "task_id": review["task_id"], "attempt_id": "rev-open"})
        self.assertFalse(err, self.msg(claimed_review))
        review_nonce = claimed_review["execution_nonce"]
        review_gen = claimed_review["execution_generation"]
        self.age_activity(review["task_id"], platform.NONCE_SILENT_SECONDS + 5)
        err, review_rot = self.call(self.rev, "claim_task", {
            "task_id": review["task_id"], "attempt_id": "rev-rot"})
        self.assertFalse(err, self.msg(review_rot))
        self.assertEqual(review_rot["execution_generation"], review_gen)
        self.assertNotEqual(review_rot["execution_nonce"], review_nonce)
        self.assertEqual(self.store._row(tid)["attempt"], gen)
        self.assertEqual(
            self.store._row(review["task_id"])["bound_generation"], gen)
        err, verdict = self.call(self.rev, "submit_result", {
            "task_id": review["task_id"], "verdict": "approve",
            "summary": "binding still resolves",
            "execution_generation": review_gen,
            "execution_nonce": review_rot["execution_nonce"],
            "attempt_id": "verd-ok"})
        self.assertFalse(err, self.msg(verdict))
        self.assertEqual(self.store._row(tid)["state"], "approved")
        self.assertEqual(self.store._row(tid)["summary"], "recovered delivery")
        verdict_event = next(e for e in self.store.task_events(review["task_id"])
                             if e["kind"] == "verdict")
        self.assertTrue(verdict_event["text"].startswith("recovered\n"))

    def test_null_activity_uses_claim_event_not_silent_forever(self):
        tid = self.start_task(reviewer=False)
        opened = self.claim(tid, "open-null")
        nonce = opened["execution_nonce"]
        self.store._conn.execute(
            "UPDATE tasks SET last_nonce_activity_at=NULL WHERE task_id=?",
            (tid,))
        self.store._conn.commit()
        before = self.store._row(tid)
        err, res = self.call(self.dev, "claim_task", {
            "task_id": tid, "attempt_id": "null-soon"})
        self.assertTrue(err)
        self.assertIn("rotation_silent_period", self.msg(res))
        row = self.store._row(tid)
        self.assertEqual(row["generation_nonce"], nonce)
        self.assertEqual(row["lease_until"], before["lease_until"])
        old = time.time() - (platform.NONCE_SILENT_SECONDS + 5)
        self.store._conn.execute(
            "UPDATE task_events SET at=? WHERE task_id=? AND kind='claimed'",
            (old, tid))
        self.store._conn.execute(
            "UPDATE tasks SET created_at=? WHERE task_id=?", (old, tid))
        self.store._conn.commit()
        err, rotated = self.call(self.dev, "claim_task", {
            "task_id": tid, "attempt_id": "null-old"})
        self.assertFalse(err, self.msg(rotated))
        self.assertEqual(rotated["execution_generation"],
                         opened["execution_generation"])
        self.assertNotEqual(rotated["execution_nonce"], nonce)
        self.assertEqual(int(self.store._row(tid)["nonce_epoch"]), 1)

    def test_rotation_re_reads_under_the_write_lock(self):
        tid = self.start_task(reviewer=False)
        opened = self.claim(tid, "open-lock")
        self.age_activity(tid, platform.NONCE_SILENT_SECONDS + 5)
        planted = "ab" * 16
        external = sqlite3.connect(self.db, timeout=5, isolation_level=None)
        external.execute("BEGIN IMMEDIATE")
        box = {}

        def run():
            box["err"], box["res"] = self.call(self.dev, "claim_task", {
                "task_id": tid, "attempt_id": "rot-wait"})

        thread = threading.Thread(target=run)
        thread.start()
        time.sleep(0.4)
        self.assertTrue(thread.is_alive())
        external.execute(
            "UPDATE tasks SET generation_nonce=?, nonce_epoch=1,"
            " last_nonce_rotation_at=?, version=version+1 WHERE task_id=?",
            (planted, time.time(), tid))
        external.commit()
        thread.join(5)
        external.close()
        self.assertFalse(thread.is_alive())
        self.assertTrue(box["err"])
        self.assertIn("rotation_rate_limited", self.msg(box["res"]))
        self.assertNotIn(planted, self.msg(box["res"]))
        self.assertNotIn(opened["execution_nonce"], self.msg(box["res"]))
        row = self.store._row(tid)
        self.assertEqual(row["generation_nonce"], planted)
        self.assertEqual(int(row["nonce_epoch"]), 1)


if __name__ == "__main__":
    unittest.main()

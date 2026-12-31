"""Activity clock for supervision cards and snapshot counts.

Holding a claimed task is executing even with no progress text. Activity
is the latest of claim time, progress, a Hand turn report, and seat
presence last-seen. Stall is a warning after 300s without progress,
and it does not clear executing. A lease that has returned the task to
the queue counts as neither.
"""
import time
import unittest

import platform as vp
from test_device_turn_report import _single
from test_platform import ServerMixin

NOW = 1_700_000_000.0


class TestActivityClock(unittest.TestCase):
    def test_latest_stamp_ignores_missing_and_future(self):
        self.assertIsNone(vp.supervision_latest_at(NOW))
        self.assertEqual(
            vp.supervision_latest_at(NOW, None, NOW - 50, NOW + 5, NOW - 10),
            NOW - 10)
        self.assertEqual(
            vp.supervision_presence_last_seen(
                NOW, NOW + 9, NOW - 40, [NOW - 80, None, NOW - 3]),
            NOW - 3)

    def test_stall_uses_progress_clock_and_keeps_activity_field(self):
        quiet = vp.supervision_stall_flags(
            NOW, NOW - 1000, None, NOW + 5000)
        self.assertTrue(quiet["stalled"])
        self.assertEqual(quiet["stalled_minutes"], 16)
        self.assertEqual(quiet["seconds_since_progress"], 1000)
        self.assertEqual(quiet["last_activity_at"], NOW - 1000)
        fresh = vp.supervision_stall_flags(
            NOW, NOW - 1000, NOW - 800, NOW + 5000,
            hand_activity_at=NOW - 40, presence_last_seen=NOW - 5)
        self.assertTrue(fresh["stalled"])
        self.assertEqual(fresh["stalled_minutes"], 13)
        self.assertEqual(fresh["last_activity_at"], NOW - 5)
        self.assertEqual(fresh["seconds_since_activity"], 5)
        self.assertEqual(fresh["seconds_since_progress"], 800)
        edge = vp.supervision_stall_flags(
            NOW, NOW - 2000, NOW - 300, NOW + 600,
            hand_activity_at=NOW - 5000, presence_last_seen=NOW - 4000)
        self.assertFalse(edge["stalled"])
        self.assertEqual(edge["stalled_minutes"], 0)
        over = vp.supervision_stall_flags(
            NOW, NOW - 301, NOW - 301, NOW + 5000,
            hand_activity_at=NOW - 1, presence_last_seen=NOW - 1)
        self.assertTrue(over["stalled"])
        self.assertEqual(over["stalled_minutes"], 5)
        cleared = vp.supervision_stall_flags(
            NOW, NOW - 2000, NOW - 1, NOW + 5000)
        self.assertFalse(cleared["stalled"])


class TestSupervisionActivity(ServerMixin, unittest.TestCase):
    def setUp(self):
        self.start_server()
        self.owner_id, self.owner = self.make_owner()
        self.dev_id, self.dev = self.make_agent(name="dev")

    def tearDown(self):
        self.stop_server()

    def _claim(self, agent_id, name, title, progress=False):
        task = self.store.create_task(
            "proj-x", "goal " + title, agent_id, name, title=title)
        claimed = self.store.claim_task(task["task_id"], agent_id, name)
        if progress:
            self.store.report_progress(
                task["task_id"], agent_id, name, "working",
                execution_generation=claimed["execution_generation"],
                execution_nonce=claimed["execution_nonce"])
        return task["task_id"]

    def _stamp(self, task_id, claim_at=None, progress_at=None,
               drop_progress=False, lease_until=None):
        if drop_progress:
            self.store._conn.execute(
                "DELETE FROM task_events WHERE task_id=? AND kind='progress'",
                (task_id,))
        if progress_at is not None:
            self.store._conn.execute(
                "UPDATE task_events SET at=? WHERE task_id=? AND kind='progress'",
                (progress_at, task_id))
        if claim_at is not None:
            self.store._conn.execute(
                "UPDATE task_events SET at=? WHERE task_id=? AND kind='claimed'",
                (claim_at, task_id))
        if lease_until is not None:
            self.store._conn.execute(
                "UPDATE tasks SET lease_until=? WHERE task_id=?",
                (lease_until, task_id))
        self.store._conn.commit()

    def _cards(self, now=NOW):
        payload = self.store.supervision_cards(self.store.list_agents(), now=now)
        return payload, {c["agent_id"]: c for c in payload["cards"]}

    def _presence(self, agent_id, at):
        self.store._conn.execute(
            "INSERT INTO seat_session_presence (agent_id, last_action_at,"
            " tool_name) VALUES (?,?,?)"
            " ON CONFLICT(agent_id) DO UPDATE SET last_action_at=excluded.last_action_at",
            (agent_id, at, "heartbeat"))
        self.store._conn.commit()

    def _hand(self, agent_id, task_id, activity_at):
        self._hand_n = getattr(self, "_hand_n", 0) + 1
        report = _single(
            self.dev_id, agent_id, report_id="act-%s" % self._hand_n,
            sequence=self._hand_n, task_id=task_id)
        report["turn"]["last_activity_at"] = activity_at
        report["reported_at"] = activity_at
        self.store.submit_device_turn_report(self.dev_id, report, now=NOW)

    def test_claim_without_progress_is_executing(self):
        task_id = self._claim(self.dev_id, "dev", "只领未报")
        self._stamp(task_id, claim_at=NOW - 17 * 60,
                    lease_until=time.time() + 7200, drop_progress=True)
        payload, cards = self._cards()
        card = cards[self.dev_id]
        self.assertIsNone(card["current_task"]["last_progress_at"])
        self.assertTrue(card["executing"])
        self.assertEqual(card["current_task"]["state"], "claimed")
        self.assertEqual(card["last_activity_at"], NOW - 17 * 60)
        self.assertTrue(card["stalled"])
        self.assertEqual(payload["executing_count"], 1)
        self.assertEqual(payload["stalled_count"], 1)
        recent = self._claim(self.owner_id, "owner", "刚领")
        self._stamp(recent, claim_at=NOW - 30,
                    lease_until=time.time() + 7200, drop_progress=True)
        payload, cards = self._cards()
        fresh = cards[self.owner_id]
        self.assertTrue(fresh["executing"])
        self.assertFalse(fresh["stalled"])
        self.assertEqual(fresh["seconds_since_activity"], 30)
        self.assertEqual(payload["executing_count"], 2)
        self.assertEqual(payload["stalled_count"], 1)

    def test_latest_source_wins_and_clears_false_stall(self):
        task_id = self._claim(self.dev_id, "dev", "多源", progress=True)
        self._stamp(task_id, claim_at=NOW - 4000, progress_at=NOW - 3000,
                    lease_until=NOW + 5000)
        self._presence(self.dev_id, NOW - 2000)
        self._hand(self.dev_id, task_id, NOW - 20)
        _, cards = self._cards()
        card = cards[self.dev_id]
        self.assertEqual(card["last_activity_at"], NOW - 20)
        self.assertEqual(card["seconds_since_activity"], 20)
        self.assertEqual(card["seconds_since_progress"], 3000)
        self.assertTrue(card["stalled"])
        self.assertEqual(card["stalled_minutes"], 50)
        self.assertTrue(card["executing"])
        self._presence(self.dev_id, NOW - 5)
        _, cards = self._cards()
        card = cards[self.dev_id]
        self.assertEqual(card["last_activity_at"], NOW - 5)
        self.assertTrue(card["stalled"])
        self._stamp(task_id, progress_at=NOW - 1)
        self._presence(self.dev_id, NOW - 800)
        self._hand(self.dev_id, task_id, NOW - 700)
        _, cards = self._cards()
        card = cards[self.dev_id]
        self.assertEqual(card["last_activity_at"], NOW - 1)
        self.assertFalse(card["stalled"])

    def test_stall_only_after_progress_is_past_300(self):
        task_id = self._claim(self.dev_id, "dev", "全旧", progress=True)
        self._stamp(task_id, claim_at=NOW - 2000, progress_at=NOW - 1500,
                    lease_until=NOW + 5000)
        self._presence(self.dev_id, NOW - 1200)
        self._hand(self.dev_id, task_id, NOW - 1)
        self._stamp(task_id, progress_at=NOW - 300)
        _, cards = self._cards()
        card = cards[self.dev_id]
        self.assertFalse(card["stalled"])
        self.assertTrue(card["executing"])
        self.assertEqual(card["seconds_since_progress"], 300)
        self._stamp(task_id, claim_at=NOW - 301, progress_at=NOW - 301)
        _, cards = self._cards()
        card = cards[self.dev_id]
        self.assertTrue(card["stalled"])
        self.assertEqual(card["stalled_minutes"], 5)
        self.assertTrue(card["executing"])

    def test_requeue_after_expired_lease_is_not_counted(self):
        task_id = self._claim(self.dev_id, "dev", "过期")
        self.store._conn.execute(
            "UPDATE tasks SET lease_until=? WHERE task_id=?",
            (time.time() - 5, task_id))
        self.store._conn.commit()
        self.store.expire_leases()
        row = self.store.get_task(task_id)
        self.assertEqual(row["state"], "queued")
        payload, cards = self._cards(now=time.time())
        card = cards[self.dev_id]
        self.assertFalse(card["executing"])
        self.assertFalse(card["stalled"])
        self.assertIsNone(card["current_task"])
        self.assertEqual(payload["executing_count"], 0)
        self.assertEqual(payload["stalled_count"], 0)
        _, _, snap = self.client.tool_text(self.owner, "supervision_snapshot", {})
        self.assertEqual(snap["activity"]["executing_count"], 0)
        self.assertEqual(snap["activity"]["stalled_count"], 0)
        self.assertEqual(row["state"], "queued")

    def test_snapshot_counts_match_cards(self):
        now = time.time()
        quiet_id, _ = self.make_agent(name="quiet")
        live_id, _ = self.make_agent(name="live")
        quiet = self._claim(quiet_id, "quiet", "无活动")
        live = self._claim(live_id, "live", "在场")
        self._stamp(quiet, claim_at=now - 1000, lease_until=now + 5000,
                    drop_progress=True)
        self._stamp(live, claim_at=now - 1000, lease_until=now + 5000,
                    drop_progress=True)
        self._stamp(live, progress_at=now - 15)
        payload, _ = self._cards(now=now)
        self.assertEqual(payload["executing_count"], 2)
        self.assertEqual(payload["stalled_count"], 1)
        _, is_error, snap = self.client.tool_text(
            self.owner, "supervision_snapshot", {})
        self.assertFalse(is_error, snap)
        self.assertEqual(snap["activity"]["executing_count"],
                         payload["executing_count"])
        self.assertEqual(snap["activity"]["stalled_count"],
                         payload["stalled_count"])
        self.assertEqual(snap["activity"]["stall_after_seconds"], 300)


if __name__ == "__main__":
    unittest.main()

"""Read-only supervision_card facts (task a66ea95b).

Stall and lease marks are strict: 300 seconds is not stalled, 600 seconds
of lease left is not expiring. The card does not recompute online state
and does not write. Agent scope cannot call it.
"""
import json
import time
import unittest

import platform as vp
from test_platform import ServerMixin

NOW = 1_700_000_000.0
CARD_KEYS = {
    "agent_id", "name", "presence", "current_task", "queued_count",
    "stalled", "seconds_since_progress", "lease_expiring",
}
TASK_KEYS = {
    "task_id", "title", "state", "claimed_at", "lease_expires_at",
    "last_progress_at",
}
INSTANCE_KEYS = {
    "instance_id", "state", "healthy", "accepting", "last_seen",
}


class TestSupervisionCard(ServerMixin, unittest.TestCase):
    def setUp(self):
        self.start_server()
        self.owner_id, self.owner = self.make_owner()
        self.coord_id, self.coord = self.make_agent(
            scope="coordinator", name="coord")
        self.dev_id, self.dev = self.make_agent(name="dev")
        self.idle_id, self.idle = self.make_agent(name="idle")
        self.out_id, self.out = self.make_agent(name="outsider")

    def tearDown(self):
        self.stop_server()

    def _open(self, agent_id, name, title, project="proj-x", channel=None,
              progress=True):
        task = self.store.create_task(
            project, "goal " + title, agent_id, name, title=title,
            channel_id=channel)
        claimed = self.store.claim_task(task["task_id"], agent_id, name)
        if progress:
            self.store.report_progress(
                task["task_id"], agent_id, name, "working",
                execution_generation=claimed["execution_generation"],
                execution_nonce=claimed["execution_nonce"])
        return task["task_id"]

    def _force_open(self, agent_id, name, title, project="proj-x",
                    channel=None, progress=True):
        """A second live holding for a seat, built directly in the
        store. Since the one-active-task rule (Funk 2026-12-06, task
        c616dda3; ported by wake fix 75153627 Gate A) claim_task
        refuses a second live claim, so a seat holding two claimed
        tasks can only be pre-rule legacy data - which supervision
        rendering must still handle. These fixtures construct that row
        state instead of claiming."""
        task = self.store.create_task(
            project, "goal " + title, agent_id, name, title=title,
            channel_id=channel)
        nonce = "fixture-" + task["task_id"][:16]
        self.store._update(
            task["task_id"], state="claimed", attempt=1,
            attempt_id="fixture-hold", claimed_by_id=agent_id,
            claimed_by_name=name, generation_nonce=nonce,
            lease_until=vp._now() + 7200)
        self.store._event(task["task_id"], name, "claimed",
                          f"{name} 接手了", actor_id=agent_id, generation=1)
        self.store._conn.commit()
        if progress:
            self.store.report_progress(
                task["task_id"], agent_id, name, "working",
                execution_generation=1, execution_nonce=nonce)
        return task["task_id"]

    def _times(self, task_id, progress_at=None, claim_at=None,
               lease_until=None, drop_progress=False):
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

    def _by_id(self, payload):
        return {c["agent_id"]: c for c in payload["cards"]}

    def test_agent_call_is_rejected(self):
        _, body = self.client.rpc("tools/list", token=self.dev)
        names = {t["name"] for t in body["result"]["tools"]}
        self.assertNotIn("supervision_card", names)
        self.assertIn("supervision_card",
                      {d["name"] for d in vp.COORDINATOR_TOOL_DEFS})
        self.assertIn("supervision_card",
                      {d["name"] for d in vp.OWNER_TOOL_DEFS})
        self.assertNotIn("supervision_card",
                         {d["name"] for d in vp.AGENT_TOOL_DEFS})
        status, is_error, res = self.client.tool_text(
            self.dev, "supervision_card", {})
        self.assertEqual(status, 200)
        self.assertTrue(is_error)
        self.assertIn("未知工具", res if isinstance(res, str) else str(res))

    def test_boundary_sides_and_empty_seat(self):
        exact = self._open(self.dev_id, "dev", "刚好")
        over_id, over_tok = self.make_agent(name="over")
        over = self._open(over_id, "over", "超过")
        lease_id, _ = self.make_agent(name="lease")
        lease = self._open(lease_id, "lease", "租约")
        both_id, _ = self.make_agent(name="both")
        both = self._open(both_id, "both", "两边都过")
        silent_id, _ = self.make_agent(name="silent")
        silent = self._open(silent_id, "silent", "没进度", progress=True)
        queued_id, _ = self.make_agent(name="queued")
        self.store.create_task("proj-x", "q1", queued_id, "queued", title="排队一")
        self.store.create_task("proj-x", "q2", queued_id, "queued", title="排队二")
        older = self._open(self.out_id, "outsider", "较早")
        newer = self._force_open(self.out_id, "outsider", "较新")
        self._times(exact, progress_at=NOW - 300, lease_until=NOW + 600)
        self._times(over, progress_at=NOW - 301, lease_until=NOW + 600)
        self._times(lease, progress_at=NOW - 10, lease_until=NOW + 599)
        self._times(both, progress_at=NOW - 1000, lease_until=NOW + 100)
        self._times(silent, claim_at=NOW - 1000, lease_until=NOW + 5000,
                    drop_progress=True)
        self._times(older, claim_at=NOW - 50, lease_until=NOW + 5000)
        self._times(newer, claim_at=NOW - 10, lease_until=NOW + 5000)
        self.store._conn.execute(
            "INSERT INTO seat_instances (agent_id, instance_id, alias,"
            " platform, state, healthy, accepting, last_seen, created_at,"
            " updated_at) VALUES (?,?,?,?,?,?,?,?,?,?)",
            (self.dev_id, "iphone-1", "iPhone", "ios", "background",
             1, 0, 123.0, NOW, NOW))
        self.store._conn.execute(
            "INSERT INTO seat_session_presence (agent_id, last_action_at,"
            " tool_name) VALUES (?,?,?)",
            (self.dev_id, 456.0, "report_progress"))
        self.store._conn.commit()

        payload = self.store.supervision_cards(
            self.store.list_agents(), now=NOW)
        self.assertEqual(payload["bound"], "visible_seats")
        self.assertEqual(payload["seat_count"], len(payload["cards"]))
        self.assertEqual(payload["stall_after_seconds"], 300)
        self.assertEqual(payload["lease_expiring_within_seconds"], 600)
        cards = self._by_id(payload)

        eq = cards[self.dev_id]
        self.assertTrue(CARD_KEYS <= set(eq))
        self.assertEqual(eq["presence"]["last_action_at"], 456.0)
        self.assertEqual(len(eq["presence"]["instances"]), 1)
        inst = eq["presence"]["instances"][0]
        self.assertTrue(INSTANCE_KEYS <= set(inst))
        self.assertEqual(inst["state"], "background")
        self.assertTrue(inst["healthy"])
        self.assertFalse(inst["accepting"])
        self.assertEqual(inst["last_seen"], 123.0)
        self.assertFalse(eq["stalled"])
        self.assertEqual(eq["seconds_since_progress"], 300)
        self.assertFalse(eq["lease_expiring"])
        self.assertTrue(TASK_KEYS <= set(eq["current_task"]))
        self.assertEqual(eq["current_task"]["title"], "刚好")
        self.assertEqual(eq["current_task"]["state"], "claimed")
        self.assertEqual(eq["current_task"]["last_progress_at"], NOW - 300)
        self.assertEqual(eq["current_task"]["lease_expires_at"], NOW + 600)

        self.assertTrue(cards[over_id]["stalled"])
        self.assertEqual(cards[over_id]["stalled_minutes"], 5)
        self.assertEqual(cards[over_id]["seconds_since_progress"], 301)
        self.assertFalse(cards[over_id]["lease_expiring"])
        self.assertFalse(cards[lease_id]["stalled"])
        self.assertTrue(cards[lease_id]["lease_expiring"])
        self.assertEqual(cards[lease_id]["current_task"]["lease_expires_at"],
                         NOW + 599)
        self.assertTrue(cards[both_id]["stalled"])
        self.assertTrue(cards[both_id]["lease_expiring"])
        self.assertEqual(cards[both_id]["seconds_since_progress"], 1000)

        silent_card = cards[silent_id]
        self.assertIsNone(silent_card["current_task"]["last_progress_at"])
        self.assertEqual(silent_card["current_task"]["claimed_at"], NOW - 1000)
        self.assertTrue(silent_card["stalled"])
        self.assertEqual(silent_card["seconds_since_progress"], 1000)
        self.assertFalse(silent_card["lease_expiring"])

        idle = cards[self.idle_id]
        self.assertIsNone(idle["current_task"])
        self.assertEqual(idle["queued_count"], 0)
        self.assertFalse(idle["stalled"])
        self.assertIsNone(idle["seconds_since_progress"])
        self.assertFalse(idle["lease_expiring"])
        self.assertIsNone(idle["presence"]["last_action_at"])
        self.assertEqual(idle["presence"]["instances"], [])

        queued = cards[queued_id]
        self.assertIsNone(queued["current_task"])
        self.assertEqual(queued["queued_count"], 2)
        self.assertFalse(queued["stalled"])

        current = cards[self.out_id]["current_task"]
        self.assertEqual(current["title"], "较新")
        self.assertEqual(current["task_id"], newer)

        # Predicate itself, same numbers, no database.
        same = vp.supervision_stall_flags(NOW, NOW - 300, NOW - 300, NOW + 600)
        self.assertFalse(same["stalled"])
        self.assertFalse(same["lease_expiring"])
        past = vp.supervision_stall_flags(NOW, NOW - 301, NOW - 301, NOW + 599)
        self.assertTrue(past["stalled"])
        self.assertTrue(past["lease_expiring"])

    def test_tool_matches_flags_and_does_not_write(self):
        task_id = self._open(self.dev_id, "dev", "活着")
        fresh = time.time()
        self._times(task_id, progress_at=fresh - 10, lease_until=fresh + 5000)
        before_tasks = self._rows(
            "SELECT task_id, state, version, lease_until, updated_at FROM tasks")
        before_events = self._rows(
            "SELECT seq, task_id, kind, at FROM task_events")
        before_inst = self._rows("SELECT * FROM seat_instances")
        status, is_error, res = self.client.tool_text(
            self.owner, "supervision_card", {})
        self.assertEqual(status, 200, res)
        self.assertFalse(is_error, res)
        self.assertEqual(self._rows(
            "SELECT task_id, state, version, lease_until, updated_at FROM tasks"),
            before_tasks)
        self.assertEqual(self._rows(
            "SELECT seq, task_id, kind, at FROM task_events"), before_events)
        self.assertEqual(self._rows("SELECT * FROM seat_instances"), before_inst)
        card = self._by_id(res)[self.dev_id]
        task = card["current_task"]
        flags = vp.supervision_stall_flags(
            res["as_of"], task["claimed_at"], task["last_progress_at"],
            task["lease_expires_at"])
        self.assertEqual(card["stalled"], flags["stalled"])
        self.assertEqual(card["lease_expiring"], flags["lease_expiring"])
        self.assertEqual(card["seconds_since_progress"],
                         flags["seconds_since_progress"])
        self.assertFalse(card["stalled"])
        self.assertFalse(card["lease_expiring"])
        self.assertLess(card["seconds_since_progress"], 300)
        self.assertIsNone(self._by_id(res)[self.idle_id]["current_task"])

        stalled_id = self._open(self.out_id, "outsider", "停摆")
        quiet_at = time.time() - 1000
        self._times(stalled_id, progress_at=quiet_at, claim_at=quiet_at,
                    lease_until=time.time() + 100)
        _, is_error, res = self.client.tool_text(self.owner, "supervision_card", {})
        self.assertFalse(is_error, res)
        stalled = self._by_id(res)[self.out_id]
        self.assertTrue(stalled["stalled"])
        self.assertGreater(stalled["seconds_since_progress"], 300)
        self.assertTrue(stalled["lease_expiring"])
        self.assertEqual(stalled["current_task"]["state"], "claimed")

    def test_coordinator_hides_tasks_outside_the_grant(self):
        channel = self.store.create_channel(self.owner_id, "owner", "card-chan")
        chan = channel["id"]
        self.store.add_channel_member(chan, self.dev_id)
        self.store.grant_coordinator(
            self.owner_id, self.coord_id, "proj-x", chan)
        visible = self._open(
            self.dev_id, "dev", "可见任务", project="proj-x", channel=chan)
        secret = self._force_open(
            self.dev_id, "dev", "秘密任务", project="proj-secret")
        hidden = self._open(
            self.out_id, "outsider", "外人任务", project="proj-y")
        self._times(visible, claim_at=NOW - 100, lease_until=NOW + 5000)
        self._times(secret, claim_at=NOW - 1, lease_until=NOW + 5000)
        _, is_error, res = self.client.tool_text(self.coord, "supervision_card", {})
        self.assertFalse(is_error, res)
        cards = self._by_id(res)
        self.assertNotIn(self.out_id, cards)
        blob = json.dumps(res, ensure_ascii=False)
        self.assertNotIn("外人任务", blob)
        self.assertNotIn("秘密任务", blob)
        self.assertNotIn(hidden, blob)
        self.assertEqual(cards[self.dev_id]["current_task"]["task_id"], visible)
        self.assertEqual(cards[self.dev_id]["current_task"]["title"], "可见任务")
        self.assertIn(self.coord_id, cards)
        self.assertIsNone(cards[self.coord_id]["current_task"])

        _, is_error, owner_res = self.client.tool_text(
            self.owner, "supervision_card", {})
        self.assertFalse(is_error, owner_res)
        owner_cards = self._by_id(owner_res)
        self.assertEqual(owner_cards[self.dev_id]["current_task"]["title"],
                         "秘密任务")
        self.assertIn(self.out_id, owner_cards)

    def test_task_categories_and_actual_reviewer(self):
        """排队 work / 待审子单 / 僵尸子单 / 在办 / 待决分开计数，
        代审按最新审查子单而不是父单旧 reviewer_id。"""
        new_id, _ = self.make_agent(name="newreviewer")
        # dev: one claimed (in progress), one queued work, one
        # dispatched work, one needs_decision.
        self._open(self.dev_id, "dev", "在办")
        self.store.create_task("proj-x", "g", self.dev_id, "dev",
                               title="排队work")
        disp = self.store.create_task("proj-x", "g", self.dev_id, "dev",
                                      title="已下发work")
        self.store._update(disp["task_id"], state="dispatched")
        nd = self.store.create_task("proj-x", "g", self.dev_id, "dev",
                                    title="待决")
        self.store._update(nd["task_id"], state="needs_decision")
        # Reviewing parent: stale reviewer_id=idle, older review subtask
        # queued to idle, latest dispatched to the new reviewer.
        parent = self.store.create_task("proj-x", "g", self.dev_id, "dev",
                                        title="待审父单")
        self.store._update(parent["task_id"], state="reviewing",
                           reviewer_id=self.idle_id)
        old_sub = self.store.create_task("proj-x", "g", self.idle_id,
                                         "idle", title="旧审查子单")
        self.store._update(old_sub["task_id"], kind="review",
                           parent_id=parent["task_id"], state="queued")
        new_sub = self.store.create_task("proj-x", "g", new_id,
                                         "newreviewer", title="新审查子单")
        self.store._update(new_sub["task_id"], kind="review",
                           parent_id=parent["task_id"], state="dispatched")
        # Zombie: review subtask whose parent is already cancelled.
        dead = self.store.create_task("proj-x", "g", self.dev_id, "dev",
                                      title="已取消父单")
        self.store._update(dead["task_id"], state="cancelled")
        zombie = self.store.create_task("proj-x", "g", new_id,
                                        "newreviewer", title="僵尸子单")
        self.store._update(zombie["task_id"], kind="review",
                           parent_id=dead["task_id"], state="queued")
        self.store._conn.commit()

        payload = self.store.supervision_cards(
            self.store.list_agents(), now=NOW)
        cards = self._by_id(payload)
        dev = cards[self.dev_id]
        self.assertEqual(dev["task_counts"], {
            "queued_work": 2, "pending_review": 0, "zombie_subtask": 0,
            "in_progress": 1, "needs_decision": 1, "blocked": 0})
        self.assertEqual(dev["queued_count"], 2)
        new = cards[new_id]
        self.assertEqual(new["pending_review_count"], 1)
        self.assertEqual(new["zombie_subtask_count"], 1)
        self.assertEqual(new["queued_count"], 0)
        idle = cards[self.idle_id]
        self.assertEqual(idle["pending_review_count"], 1)
        # 代审 follows the latest subtask (dispatched, new reviewer);
        # the stale parent reviewer_id must not put idle on the card
        # as reviewer of this parent.
        new_reviewing = {t["task_id"]: t for t in new["reviewing_tasks"]}
        self.assertIn(parent["task_id"], new_reviewing)
        entry = new_reviewing[parent["task_id"]]
        self.assertEqual(entry["role"], "reviewer")
        self.assertEqual(entry["reviewer_id"], new_id)
        self.assertEqual(entry["review_task_id"], new_sub["task_id"])
        self.assertEqual(entry["review_state"], "dispatched")
        idle_reviewing = {t["task_id"]: t for t in idle["reviewing_tasks"]}
        self.assertNotIn(parent["task_id"], idle_reviewing)
        self.assertEqual(payload["task_counts"]["zombie_subtask"], 1)
        self.assertEqual(payload["task_counts"]["needs_decision"], 1)
        self.assertEqual(payload["task_counts"]["pending_review"], 2)

    def test_latest_blocked_or_needs_decision_review_is_actual_reviewer(self):
        """最新审查子单 blocked/needs_decision 时不得回退旧 queued 席位；
        活父单下只计一次 pending_review，不混 queued/needs_decision。"""
        blocked_id, _ = self.make_agent(name="blockedreviewer")
        decision_id, _ = self.make_agent(name="decisionreviewer")
        cases = []
        for title, state, holder_id, holder_name in (
                ("blocked父单", "blocked", blocked_id, "blockedreviewer"),
                ("needs父单", "needs_decision", decision_id,
                 "decisionreviewer")):
            parent = self.store.create_task(
                "proj-x", "g", self.dev_id, "dev", title=title)
            self.store._update(parent["task_id"], state="reviewing",
                               reviewer_id=self.idle_id)
            old_sub = self.store.create_task(
                "proj-x", "g", self.idle_id, "idle", title="旧queued审查")
            self.store._update(old_sub["task_id"], kind="review",
                               parent_id=parent["task_id"], state="queued")
            new_sub = self.store.create_task(
                "proj-x", "g", holder_id, holder_name, title="最新审查")
            self.store._update(new_sub["task_id"], kind="review",
                               parent_id=parent["task_id"], state=state,
                               claimed_by_id=holder_id)
            self.store._conn.execute(
                "UPDATE tasks SET updated_at=? WHERE task_id=?",
                (NOW + 100, old_sub["task_id"]))
            self.store._conn.execute(
                "UPDATE tasks SET updated_at=? WHERE task_id=?",
                (NOW + 200, new_sub["task_id"]))
            cases.append((parent, new_sub, state, holder_id))
        self.store._conn.commit()

        payload = self.store.supervision_cards(
            self.store.list_agents(), now=NOW)
        cards = self._by_id(payload)
        for parent, new_sub, state, holder_id in cases:
            entry = {t["task_id"]: t
                     for t in cards[holder_id]["reviewing_tasks"]}[
                         parent["task_id"]]
            self.assertEqual(entry["role"], "reviewer")
            self.assertEqual(entry["reviewer_id"], holder_id)
            self.assertEqual(entry["review_task_id"], new_sub["task_id"])
            self.assertEqual(entry["review_state"], state)
            self.assertNotIn(
                parent["task_id"],
                {t["task_id"]
                 for t in cards[self.idle_id]["reviewing_tasks"]})
            self.assertEqual(cards[holder_id]["pending_review_count"], 1)
            self.assertEqual(cards[holder_id]["queued_count"], 0)
            self.assertEqual(cards[holder_id]["needs_decision_count"], 0)
        self.assertEqual(payload["task_counts"]["pending_review"], 4)
        self.assertEqual(payload["task_counts"]["needs_decision"], 0)

    def test_merged_web_seat_alias_rows_are_hidden(self):
        alias_id, _ = self.make_agent(name="claude-chat")
        self.store._conn.execute(
            "UPDATE agents SET enabled=0 WHERE id=?", (alias_id,))
        self.store._conn.execute(
            "INSERT INTO web_seat_aliases"
            " (old_id, target_id, created_by, created_at, reason)"
            " VALUES (?,?,?,?,?)",
            (alias_id, self.dev_id, self.owner_id, NOW, "merged"))
        # A self-alias is not a merge and must not hide the seat.
        self.store._conn.execute(
            "INSERT INTO web_seat_aliases"
            " (old_id, target_id, created_by, created_at, reason)"
            " VALUES (?,?,?,?,?)",
            (self.idle_id, self.idle_id, self.owner_id, NOW, "self"))
        self.store._conn.commit()

        payload = self.store.supervision_cards(
            self.store.list_agents(), now=NOW)
        cards = self._by_id(payload)
        self.assertNotIn(alias_id, cards)
        self.assertIn(self.dev_id, cards)
        self.assertIn(self.idle_id, cards)
        self.assertEqual(payload["seat_count"], len(payload["cards"]))
        # Hiding the card must not delete the alias mapping.
        row = self.store._conn.execute(
            "SELECT target_id FROM web_seat_aliases WHERE old_id=?",
            (alias_id,)).fetchone()
        self.assertEqual(row[0], self.dev_id)

    def test_blocked_lease_quota_wake_delivery_anomaly_fields(self):
        current = self._open(self.dev_id, "dev", "在办租约")
        self._times(current, progress_at=NOW - 10, lease_until=NOW + 300)
        blocked = self.store.create_task(
            "proj-x", "g", self.dev_id, "dev", title="阻塞单")
        self.store._update(blocked["task_id"], state="blocked",
                           feedback="等真机")
        delivered = self.store.create_task(
            "proj-x", "g", self.dev_id, "dev", title="最近交付")
        self.store._update(delivered["task_id"], state="approved",
                           verdict="approve", branch="feat/x",
                           commit_sha="a" * 40)
        self.store._conn.execute(
            "UPDATE tasks SET updated_at=? WHERE task_id=?",
            (NOW - 60, delivered["task_id"]))
        self.store._conn.execute(
            "INSERT INTO agent_status_reports"
            " (agent_id, quota_text, quota_reset_at, reported_at)"
            " VALUES (?,?,?,?)",
            (self.dev_id, "已用42%", NOW + 1000, NOW - 30))
        self.store._conn.execute(
            "INSERT INTO seat_instances (agent_id, instance_id, alias,"
            " platform, state, healthy, accepting, last_seen, created_at,"
            " updated_at) VALUES (?,?,?,?,?,?,?,?,?,?)",
            (self.dev_id, "inst-1", "x", "ios", "online", 1, 1,
             NOW, NOW, NOW))
        self.store._conn.commit()
        payload = self.store.supervision_cards(
            self.store.list_agents(), now=NOW)
        card = self._by_id(payload)[self.dev_id]
        self.assertEqual(card["blocked_count"], 1)
        self.assertEqual(card["task_counts"]["blocked"], 1)
        self.assertEqual(card["blocked_tasks"][0]["reason"], "等真机")
        self.assertEqual(card["lease"]["remaining_seconds"], 300)
        self.assertTrue(card["lease"]["expiring"])
        self.assertEqual(
            card["current_task"]["lease_remaining_seconds"], 300)
        self.assertEqual(card["quota"]["quota_text"], "已用42%")
        self.assertEqual(card["quota"]["source"], "self_reported")
        self.assertEqual(card["wake_method"], "instance")
        self.assertEqual(card["latest_delivery"]["title"], "最近交付")
        self.assertEqual(card["latest_delivery"]["verdict"], "approve")
        kinds = {a["type"] for a in card["anomalies"]}
        self.assertTrue({"blocked", "lease_expiring"} <= kinds)
        for anomaly in card["anomalies"]:
            for action in anomaly["actions"]:
                self.assertTrue(action["requires_permission"])
        self.assertEqual(payload["blocked_count"], 1)
        self.assertGreaterEqual(payload["anomaly_count"], 2)
        idle = self._by_id(payload)[self.idle_id]
        self.assertIsNone(idle["quota"])
        self.assertIsNone(idle["wake_method"])
        self.assertIsNone(idle["latest_delivery"])
        self.assertEqual(idle["blocked_count"], 0)

    def test_task_timeline_shows_full_dispatch_process_after_submit(self):
        # Funk 2026-12-28: after submit the seat vanished from the
        # supervision surface. The timeline must keep the whole
        # dispatch process, including pack/review child events.
        parent = self.store.create_task(
            "proj-x", "goal", self.dev_id, "dev", title="全流程单")
        claimed = self.store.claim_task(
            parent["task_id"], self.dev_id, "dev")
        self.store.report_progress(
            parent["task_id"], self.dev_id, "dev", "阻塞：缺分支名",
            execution_generation=claimed["execution_generation"],
            execution_nonce=claimed["execution_nonce"])
        self.store._update(parent["task_id"], state="reviewing",
                           branch="feat/timeline", commit_sha="b" * 40)
        child = self.store.create_task(
            "proj-x", "review", self.idle_id, "idle", title="审查：全流程单",
            kind="review", parent_id=parent["task_id"])
        self.store._event(child["task_id"], "idle", "claimed",
                          "idle 接手了", actor_id=self.idle_id)
        self.store._conn.commit()
        payload = self.store.supervision_cards(
            self.store.list_agents(), now=NOW)
        card = self._by_id(payload)[self.dev_id]
        timeline = {t["task_id"]: t for t in card["task_timeline"]}
        self.assertIn(parent["task_id"], timeline)
        entry = timeline[parent["task_id"]]
        self.assertEqual(entry["state"], "reviewing")
        self.assertEqual(entry["role"], "executor")
        kinds = [e["kind"] for e in entry["events"]]
        self.assertIn("created", kinds)
        self.assertIn("claimed", kinds)
        self.assertIn("progress", kinds)
        texts = " ".join(e["text"] for e in entry["events"])
        self.assertIn("阻塞：缺分支名", texts)
        # Child review events merge into the parent timeline.
        self.assertTrue(any(
            e["task_id"] == child["task_id"] for e in entry["events"]))


    def test_by_task_list_claimed_reviewing_queued_deduped(self):
        # Funk 2026-12-31: supervision is by task, not only by seat
        # current_task. Claimed (even with no live instance),
        # reviewing and queued formal tasks each appear once with
        # assignee/state/round/minutes/stall marks.
        claimed_id = self._open(self.dev_id, "dev", "在办单")
        reviewing = self.store.create_task(
            "proj-x", "g", self.dev_id, "dev", title="待审单")
        self.store._update(reviewing["task_id"], state="reviewing",
                           round=2, updated_at=NOW - 420)
        queued = self.store.create_task(
            "proj-x", "g", self.dev_id, "dev", title="排队单")
        self.store._update(queued["task_id"], updated_at=NOW - 120)
        self._times(claimed_id, progress_at=NOW - 660,
                    claim_at=NOW - 900)
        self.store._update(claimed_id, round=3, updated_at=NOW - 660)
        self.store._conn.commit()
        payload = self.store.supervision_cards(
            self.store.list_agents(), now=NOW)
        by_id = {t["task_id"]: t for t in payload["tasks"]}
        self.assertEqual(len(payload["tasks"]), len(by_id))
        for tid, state in ((claimed_id, "claimed"),
                           (reviewing["task_id"], "reviewing"),
                           (queued["task_id"], "queued")):
            self.assertIn(tid, by_id)
            self.assertEqual(by_id[tid]["state"], state)
            self.assertEqual(by_id[tid]["assignee_id"], self.dev_id)
        self.assertEqual(by_id[claimed_id]["round"], 3)
        self.assertEqual(by_id[claimed_id]["updated_minutes_ago"], 11)
        self.assertTrue(by_id[claimed_id]["stalled"])
        self.assertEqual(by_id[claimed_id]["stalled_minutes"], 11)
        self.assertEqual(by_id[reviewing["task_id"]]["round"], 2)
        self.assertEqual(
            by_id[reviewing["task_id"]]["updated_minutes_ago"], 7)
        # 7 minutes without update: reviewing stalls too (round6).
        self.assertTrue(by_id[reviewing["task_id"]]["stalled"])
        self.assertEqual(
            by_id[reviewing["task_id"]]["stalled_minutes"], 7)
        self.assertFalse(by_id[queued["task_id"]]["stalled"])
        card = self._by_id(payload)[self.dev_id]
        card_ids = [t["task_id"] for t in card["tasks"]]
        self.assertEqual(len(card_ids), len(set(card_ids)))
        self.assertTrue({claimed_id, reviewing["task_id"],
                         queued["task_id"]} <= set(card_ids))

    def test_by_task_assignee_display_reviewer_mount_and_stall_edge(self):
        # claimed_by != assignee: claimed row shows executor; reviewing
        # mounts on reviewer-only seat too; 300s exact not stalled,
        # 301s stalled; top-level deduped by task_id.
        claimed_id = self._open(self.dev_id, "dev", "代执行单")
        self.store._update(claimed_id, assignee_id=self.out_id,
                           assignee_name="outsider",
                           claimed_by_id=self.dev_id,
                           claimed_by_name="dev", updated_at=NOW - 300)
        self._times(claimed_id, progress_at=NOW - 300, claim_at=NOW - 900)
        reviewing = self.store.create_task(
            "proj-x", "g", self.dev_id, "dev", title="仅审查席可见单")
        self.store._update(reviewing["task_id"], state="reviewing",
                           reviewer_id=self.idle_id, reviewer_name="idle",
                           assigned_reviewer_id=self.idle_id,
                           assigned_reviewer_name="idle",
                           updated_at=NOW - 60)
        edge = self._force_open(self.idle_id, "idle", "边界单")
        self._times(edge, progress_at=NOW - 301, claim_at=NOW - 900)
        self.store._update(edge, updated_at=NOW - 301)
        self.store._conn.commit()
        payload = self.store.supervision_cards(
            self.store.list_agents(), now=NOW)
        by_id = {t["task_id"]: t for t in payload["tasks"]}
        self.assertEqual(len(payload["tasks"]), len(by_id))
        c = by_id[claimed_id]
        self.assertEqual(c["assignee"], "dev")
        self.assertEqual(c["display_assignee_id"], self.dev_id)
        self.assertFalse(c["stalled"])  # exactly 300s
        self.assertTrue(by_id[edge]["stalled"])  # 301s
        self.assertEqual(by_id[reviewing["task_id"]]["assignee"], "dev")
        cards = self._by_id(payload)
        idle_ids = [t["task_id"] for t in cards[self.idle_id]["tasks"]]
        self.assertIn(reviewing["task_id"], idle_ids)
        self.assertEqual(len(idle_ids), len(set(idle_ids)))
        dev_ids = [t["task_id"] for t in cards[self.dev_id]["tasks"]]
        self.assertIn(reviewing["task_id"], dev_ids)
        self.assertIn(claimed_id, dev_ids)

    def test_by_task_assigned_reviewer_only_reviewer_id_null(self):
        # Round3: reviewer_id=NULL, only assigned_reviewer_id set.
        # The reviewer-only seat must still see the reviewing task
        # (open_rows must filter assigned_reviewer_id), deduped
        # globally and per seat. Roster is narrowed to the
        # reviewer seat so the assignee match cannot mask the gap.
        reviewing = self.store.create_task(
            "proj-x", "g", self.dev_id, "dev", title="仅指派审查席可见单")
        self.store._update(reviewing["task_id"], state="reviewing",
                           reviewer_id=None, reviewer_name=None,
                           assigned_reviewer_id=self.idle_id,
                           assigned_reviewer_name="idle",
                           updated_at=NOW - 60)
        # Reassigned: latest live review subtask is held by a
        # different seat than assigned_reviewer_id; that actual
        # reviewer-only seat must see/mount the parent instead.
        parent = self.store.create_task(
            "proj-x", "g", self.dev_id, "dev", title="重指派审查单")
        self.store._update(parent["task_id"], state="reviewing",
                           reviewer_id=None, reviewer_name=None,
                           assigned_reviewer_id=self.idle_id,
                           assigned_reviewer_name="idle",
                           updated_at=NOW - 120)
        sub = self.store.create_task(
            "proj-x", "g", self.out_id, "outsider", title="最新审查子单")
        self.store._update(sub["task_id"], kind="review",
                           parent_id=parent["task_id"], state="dispatched",
                           updated_at=NOW - 30)
        self.store._conn.commit()
        rows = [r for r in self.store.list_agents()
                if r["id"] in (self.idle_id, self.out_id)]
        payload = self.store.supervision_cards(rows, now=NOW)
        by_id = {t["task_id"]: t for t in payload["tasks"]}
        self.assertEqual(len(payload["tasks"]), len(by_id))
        self.assertIn(reviewing["task_id"], by_id)
        self.assertEqual(by_id[reviewing["task_id"]]["reviewer_id"],
                         self.idle_id)
        self.assertIn(parent["task_id"], by_id)
        self.assertEqual(by_id[parent["task_id"]]["reviewer_id"],
                         self.out_id)
        cards = self._by_id(payload)
        idle_ids = [t["task_id"] for t in cards[self.idle_id]["tasks"]]
        self.assertIn(reviewing["task_id"], idle_ids)
        self.assertEqual(len(idle_ids), len(set(idle_ids)))
        out_ids = [t["task_id"] for t in cards[self.out_id]["tasks"]]
        self.assertIn(parent["task_id"], out_ids)
        self.assertEqual(len(out_ids), len(set(out_ids)))
        idle_reviewing = {t["task_id"] for t in
                          cards[self.idle_id]["reviewing_tasks"]}
        self.assertIn(reviewing["task_id"], idle_reviewing)
        out_reviewing = {t["task_id"] for t in
                         cards[self.out_id]["reviewing_tasks"]}
        self.assertIn(parent["task_id"], out_reviewing)


    def test_by_task_stall_all_states_boundary(self):
        # Round6: stall mark is per task for every open state.
        # reviewing at exactly 300s not stalled; queued/dispatched
        # at 301s stalled (anchor updated_at, strict >300).
        reviewing = self.store.create_task(
            "proj-x", "g", self.dev_id, "dev", title="审查边界单")
        self.store._update(reviewing["task_id"], state="reviewing",
                           reviewer_id=self.idle_id, reviewer_name="idle",
                           updated_at=NOW - 300)
        queued = self.store.create_task(
            "proj-x", "g", self.dev_id, "dev", title="排队边界单")
        self.store._update(queued["task_id"], updated_at=NOW - 301)
        dispatched = self.store.create_task(
            "proj-x", "g", self.dev_id, "dev", title="已派边界单")
        self.store._update(dispatched["task_id"], state="dispatched",
                           updated_at=NOW - 301)
        self.store._conn.commit()
        payload = self.store.supervision_cards(
            self.store.list_agents(), now=NOW)
        by_id = {t["task_id"]: t for t in payload["tasks"]}
        self.assertFalse(by_id[reviewing["task_id"]]["stalled"])
        self.assertEqual(
            by_id[reviewing["task_id"]]["stalled_minutes"], 0)
        self.assertTrue(by_id[queued["task_id"]]["stalled"])
        self.assertEqual(by_id[queued["task_id"]]["stalled_minutes"], 5)
        self.assertTrue(by_id[dispatched["task_id"]]["stalled"])
        self.assertEqual(
            by_id[dispatched["task_id"]]["stalled_minutes"], 5)
        # reviewing_tasks entries carry the same mark.
        cards = self._by_id(payload)
        rev = {t["task_id"]: t
               for t in cards[self.idle_id]["reviewing_tasks"]}
        self.assertIn(reviewing["task_id"], rev)
        self.assertFalse(rev[reviewing["task_id"]]["stalled"])

    def _rows(self, sql):
        return [tuple(r) for r in self.store._conn.execute(sql).fetchall()]


if __name__ == "__main__":
    unittest.main()

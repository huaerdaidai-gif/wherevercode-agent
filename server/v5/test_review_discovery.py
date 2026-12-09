# Review-child discovery (task b87764d6): list_tasks used to hard-filter
# kind='work' (Store.for_owner), so a coordinator could not locate other
# seats' review children at all - list_my_tasks only shows the caller's
# own queue. list_tasks now accepts kind/parent_task_id/state/reviewer
# filters inside the caller's existing authorization scope, and review /
# pack children inherit their parent's channel attribution so
# channel-scoped grants can see their own channel's children.
import threading
import unittest

from test_v5_platform import ServerMixin

SHA_A = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
SHA_B = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb"


class DiscoveryBase(ServerMixin, unittest.TestCase):
    def setUp(self):
        # The supervision envelope is hard-capped at 6000 chars
        # (2cdb4ea2 r3), so the 5001-event regression below pages in
        # hundreds of calls and would trip the production 60/min
        # per-agent bucket in a tight loop. Raise the bucket for
        # these suites only; every assertion is unchanged.
        import v5_platform as _vp
        self._old_rate = _vp.RATE_PER_MINUTE
        _vp.RATE_PER_MINUTE = 100000
        self.start_server()
        self.owner_id, self.owner = self.make_owner()
        self.coord_id, self.coord = self.make_agent(scope="coordinator",
                                                    name="coord")
        self.dev_id, self.dev = self.make_agent(name="dev")
        self.rev_id, self.rev = self.make_agent(name="rev")
        _, _, created = self.client.tool_text(
            self.owner, "agent_channel_create", {"name": "disc-chan"})
        self.chan = created["id"]
        for member in (self.dev_id, self.rev_id):
            self.client.tool_text(self.owner, "agent_channel_add_member",
                                  {"channel_id": self.chan,
                                   "agent_id": member})

    def tearDown(self):
        self.stop_server()
        import v5_platform as _vp
        _vp.RATE_PER_MINUTE = self._old_rate

    def call(self, tok, name, args=None):
        _, is_err, res = self.client.tool_text(tok, name, args or {})
        return is_err, res

    @staticmethod
    def msg(res):
        import json
        return res if isinstance(res, str) else json.dumps(
            res, ensure_ascii=False)

    def grant(self, coord_id, channel=None):
        args = {"agent_id": coord_id, "project_id": "proj-x"}
        if channel:
            args["cloud_channel_id"] = channel
        is_err, res = self.call(self.owner, "coordinator_grant", args)
        self.assertFalse(is_err, self.msg(res))

    def work_with_review(self, via_coordinator=True, commit=SHA_A):
        """A submitted work task with an open review child.
        Returns (work_id, review_id)."""
        if via_coordinator:
            is_err, res = self.call(self.coord, "start_task", {
                "project_id": "proj-x", "cloud_channel_id": self.chan,
                "goal": "do the thing", "agent": self.dev_id,
                "reviewer": self.rev_id})
        else:
            is_err, res = self.call(self.owner, "start_task", {
                "project_id": "proj-x", "goal": "do the thing",
                "agent": self.dev_id, "reviewer": self.rev_id})
        self.assertFalse(is_err, self.msg(res))
        work_id = res["task"]["task_id"]
        is_err, res = self.call(self.dev, "claim_task",
                                {"task_id": work_id})
        self.assertFalse(is_err, self.msg(res))
        is_err, res = self.call(self.dev, "submit_result", {
            "task_id": work_id, "summary": "done", "branch": "work/x",
            "commit": commit})
        self.assertFalse(is_err, self.msg(res))
        # resolve the child through the owner discovery path itself:
        # list_my_tasks may hold several queued reviews for this
        # reviewer, so index 0 is not necessarily this task's child
        is_err, res = self.call(self.owner, "list_tasks", {
            "kind": "review", "parent_task_id": work_id})
        self.assertFalse(is_err, self.msg(res))
        self.assertEqual(len(res["tasks"]), 1)
        review_id = res["tasks"][0]["task_id"]
        return work_id, review_id

    def list_as(self, tok, **kw):
        is_err, res = self.call(tok, "list_tasks", kw)
        self.assertFalse(is_err, self.msg(res))
        return res["tasks"]


class TestReviewDiscovery(DiscoveryBase):
    def test_coordinator_finds_review_child_by_parent(self):
        self.grant(self.coord_id)
        work_id, review_id = self.work_with_review()
        rows = self.list_as(self.coord, kind="review",
                            parent_task_id=work_id)
        self.assertEqual([r["task_id"] for r in rows], [review_id])
        row = rows[0]
        self.assertEqual(row["kind"], "review")
        self.assertEqual(row["parent_id"], work_id)
        self.assertEqual(row["commit"], SHA_A)      # the fixed SHA
        self.assertEqual(row["round"], 1)
        self.assertGreaterEqual(row["version"], 1)
        self.assertEqual(row["assignee_id"], self.rev_id)

    def test_filter_by_reviewer_and_state(self):
        self.grant(self.coord_id)
        work_id, review_id = self.work_with_review()
        rows = self.list_as(self.coord, kind="review",
                            reviewer=self.rev_id)
        self.assertEqual([r["task_id"] for r in rows], [review_id])
        rows = self.list_as(self.coord, kind="review",
                            reviewer=self.dev_id)
        self.assertEqual(rows, [])
        rows = self.list_as(self.coord, kind="review", state="queued",
                            parent_task_id=work_id)
        self.assertEqual([r["task_id"] for r in rows], [review_id])
        rows = self.list_as(self.coord, kind="review", state="done",
                            parent_task_id=work_id)
        self.assertEqual(rows, [])

    def test_default_listing_still_work_only(self):
        self.grant(self.coord_id)
        work_id, review_id = self.work_with_review()
        rows = self.list_as(self.coord)
        ids = [r["task_id"] for r in rows]
        self.assertIn(work_id, ids)
        self.assertNotIn(review_id, ids)

    def test_pagination_over_rounds(self):
        self.grant(self.coord_id)
        work_id, review1 = self.work_with_review()
        # reviewer sends it back; dev resubmits -> a second review child
        is_err, res = self.call(self.rev, "claim_task",
                                {"task_id": review1})
        self.assertFalse(is_err, self.msg(res))
        is_err, res = self.call(self.rev, "submit_result", {
            "task_id": review1, "summary": "needs work",
            "verdict": "changes_requested"})
        self.assertFalse(is_err, self.msg(res))
        is_err, res = self.call(self.dev, "claim_task",
                                {"task_id": work_id})
        self.assertFalse(is_err, self.msg(res))
        is_err, res = self.call(self.dev, "submit_result", {
            "task_id": work_id, "summary": "v2", "branch": "work/x",
            "commit": SHA_B})
        self.assertFalse(is_err, self.msg(res))
        all_rows = self.list_as(self.coord, kind="review",
                                parent_task_id=work_id)
        self.assertEqual(len(all_rows), 2)
        page1 = self.list_as(self.coord, kind="review",
                             parent_task_id=work_id, limit=1)
        page2 = self.list_as(self.coord, kind="review",
                             parent_task_id=work_id, limit=1, offset=1)
        self.assertEqual(len(page1), 1)
        self.assertEqual(len(page2), 1)
        self.assertNotEqual(page1[0]["task_id"], page2[0]["task_id"])
        self.assertEqual(
            {page1[0]["task_id"], page2[0]["task_id"]},
            {r["task_id"] for r in all_rows})

    def test_invalid_kind_and_state_rejected(self):
        self.grant(self.coord_id)
        is_err, res = self.call(self.coord, "list_tasks",
                                {"kind": "banana"})
        self.assertTrue(is_err)
        self.assertIn("kind", self.msg(res))
        is_err, res = self.call(self.coord, "list_tasks",
                                {"kind": "review", "state": "banana"})
        self.assertTrue(is_err)

    def test_owner_path_also_discovers(self):
        work_id, review_id = self.work_with_review(via_coordinator=False)
        rows = self.list_as(self.owner, kind="review",
                            parent_task_id=work_id)
        self.assertEqual([r["task_id"] for r in rows], [review_id])


class TestReviewDiscoveryScope(DiscoveryBase):
    def test_channel_scoped_grant_sees_only_its_channel(self):
        scoped_id, scoped = self.make_agent(scope="coordinator",
                                            name="scoped")
        self.grant(self.coord_id)                    # project-wide
        self.grant(scoped_id, channel=self.chan)     # channel-scoped
        work_id, review_id = self.work_with_review()  # attributed to chan
        rows = self.list_as(scoped, kind="review",
                            parent_task_id=work_id)
        self.assertEqual([r["task_id"] for r in rows], [review_id])
        # an unattributed task's child stays hidden from the scoped grant
        work2, review2 = self.work_with_review(via_coordinator=False)
        rows = self.list_as(scoped, kind="review",
                            parent_task_id=work2)
        self.assertEqual(rows, [])
        # ...while the project-wide coordinator sees both
        rows = self.list_as(self.coord, kind="review",
                            parent_task_id=work2)
        self.assertEqual([r["task_id"] for r in rows], [review2])

    def test_revoked_grant_sees_nothing(self):
        self.grant(self.coord_id)
        work_id, review_id = self.work_with_review()
        is_err, res = self.call(self.owner, "coordinator_revoke", {
            "agent_id": self.coord_id, "project_id": "proj-x"})
        self.assertFalse(is_err, self.msg(res))
        rows = self.list_as(self.coord, kind="review",
                            parent_task_id=work_id)
        self.assertEqual(rows, [])

    def test_cross_project_is_empty_not_leaky(self):
        self.grant(self.coord_id)
        work_id, review_id = self.work_with_review()
        rows = self.list_as(self.coord, kind="review",
                            project_id="proj-other",
                            parent_task_id=work_id)
        self.assertEqual(rows, [])

    def test_invalidated_review_still_discoverable(self):
        self.grant(self.coord_id)
        work_id, review_id = self.work_with_review()
        is_err, res = self.call(self.coord, "request_rework", {
            "task_id": work_id, "reason": "redo it"})
        self.assertFalse(is_err, self.msg(res))
        rows = self.list_as(self.coord, kind="review",
                            parent_task_id=work_id, state="cancelled")
        self.assertEqual([r["task_id"] for r in rows], [review_id])

    def test_concurrent_discovery_during_verdict(self):
        self.grant(self.coord_id)
        work_id, review_id = self.work_with_review()
        errors = []

        def hammer():
            for _ in range(15):
                try:
                    rows = self.list_as(self.coord, kind="review",
                                        parent_task_id=work_id)
                    assert len(rows) == 1, rows
                except Exception as e:  # noqa: BLE001
                    errors.append(e)

        threads = [threading.Thread(target=hammer) for _ in range(3)]
        for t in threads:
            t.start()
        is_err, res = self.call(self.rev, "claim_task",
                                {"task_id": review_id})
        self.assertFalse(is_err, self.msg(res))
        is_err, res = self.call(self.rev, "submit_result", {
            "task_id": review_id, "summary": "ok", "verdict": "approve"})
        self.assertFalse(is_err, self.msg(res))
        for t in threads:
            t.join(timeout=30)
        self.assertEqual(errors, [])


if __name__ == "__main__":
    unittest.main()


class TestReviewDiscoveryRound2(DiscoveryBase):
    """b87764d6 round 2: the r1 fix only covered children created after
    it. Legacy children carry channel_id NULL, and the coordinator
    listing took the first 200 rows before applying the ACL, so a
    channel's tasks could be hidden forever by other channels' rows
    filling the window. These tests pin the r2 repair: parent-
    authoritative channel inheritance, ACL inside SQL before LIMIT,
    and a stable (updated_at, task_id) order."""

    def _legacy_child(self):
        """A review child as it exists in the live DB today: built the
        new way, then stripped of its attribution at the DB layer."""
        work_id, review_id = self.work_with_review()
        self.store._conn.execute(
            "UPDATE tasks SET channel_id=NULL WHERE task_id=?",
            (review_id,))
        self.store._conn.commit()
        return work_id, review_id

    def _bare_work(self, channel=None, n=1):
        ids = []
        for i in range(n):
            task = self.store.create_task(
                "proj-x", f"bulk {i}", self.dev_id, "dev",
                channel_id=channel)
            ids.append(task["task_id"])
        return ids

    def test_legacy_child_visible_to_parent_channel_grant(self):
        scoped_id, scoped = self.make_agent(scope="coordinator",
                                            name="scoped")
        self.grant(self.coord_id)  # work_with_review starts via coord
        self.grant(scoped_id, channel=self.chan)
        work_id, review_id = self._legacy_child()
        rows = self.list_as(scoped, kind="review",
                            parent_task_id=work_id)
        self.assertEqual([r["task_id"] for r in rows], [review_id])
        # ...and the inherited channel is what the caller sees
        self.assertEqual(rows[0]["channel_id"], self.chan)

    def test_legacy_child_hidden_from_other_channel(self):
        other_id, other = self.make_agent(scope="coordinator",
                                          name="other")
        self.grant(self.coord_id)  # work_with_review starts via coord
        _, _, created = self.client.tool_text(
            self.owner, "agent_channel_create", {"name": "other-chan"})
        other_chan = created["id"]
        self.grant(other_id, channel=other_chan)
        work_id, review_id = self._legacy_child()
        rows = self.list_as(other, kind="review",
                            parent_task_id=work_id)
        self.assertEqual(rows, [])

    def test_legacy_child_hidden_after_revoke(self):
        scoped_id, scoped = self.make_agent(scope="coordinator",
                                            name="scoped")
        self.grant(self.coord_id)  # work_with_review starts via coord
        self.grant(scoped_id, channel=self.chan)
        work_id, review_id = self._legacy_child()
        is_err, res = self.call(self.owner, "coordinator_revoke", {
            "agent_id": scoped_id, "project_id": "proj-x"})
        self.assertFalse(is_err, self.msg(res))
        rows = self.list_as(scoped, kind="review",
                            parent_task_id=work_id)
        self.assertEqual(rows, [])

    def test_other_channel_filling_first_200_does_not_hide(self):
        # 5 tasks in this channel, created FIRST (oldest), then 210 in
        # another channel: a top-200-before-ACL listing would return
        # none of the first five.
        scoped_id, scoped = self.make_agent(scope="coordinator",
                                            name="scoped")
        self.grant(scoped_id, channel=self.chan)
        mine = self._bare_work(channel=self.chan, n=5)
        _, _, created = self.client.tool_text(
            self.owner, "agent_channel_create", {"name": "flood-chan"})
        flood = created["id"]
        self._bare_work(channel=flood, n=210)
        rows = self.list_as(scoped, kind="work")
        self.assertEqual({r["task_id"] for r in rows}, set(mine))
        # pagination counts only visible rows: offset 2 of 5
        page = self.list_as(scoped, kind="work", limit=2, offset=2)
        self.assertEqual(len(page), 2)
        self.assertTrue({r["task_id"] for r in page} <= set(mine))

    def test_stable_order_on_updated_at_tie(self):
        self.grant(self.coord_id)
        a, b = self._bare_work(n=2)
        self.store._conn.execute(
            "UPDATE tasks SET updated_at=1234567890.0"
            " WHERE task_id IN (?,?)", (a, b))
        self.store._conn.commit()
        first = [r["task_id"] for r in self.list_as(self.coord)]
        second = [r["task_id"] for r in self.list_as(self.coord)]
        self.assertEqual(first, second)
        tied = [t for t in first if t in (a, b)]
        self.assertEqual(tied, sorted((a, b), reverse=True))


class DiscoveryRound3Test(DiscoveryBase):
    """b87764d6 r3: SQL-pushed pagination, empty-string attribution,
    same-project parent validation, revoke/read linearization."""

    def _mk_task(self, project="proj-x", channel=None, goal="g"):
        row = self.store.create_task(project, goal, self.dev_id, "dev",
                                     channel_id=channel)
        return row["task_id"]

    def _sql(self, statement, args=()):
        with self.store._lock:
            self.store._conn.execute(statement, args)
            self.store._conn.commit()

    def test_205_tasks_in_channel_paginate_without_loss(self):
        self.grant(self.coord_id, channel=self.chan)
        mine = {self._mk_task(channel=self.chan, goal=f"bulk {i}")
                for i in range(205)}
        other_chan_tasks = {self._mk_task(channel="chan-other",
                                          goal=f"other {i}")
                            for i in range(5)}
        seen, offset, after = [], 0, None
        for _ in range(100):
            args = {"project_id": "proj-x", "limit": 50}
            if after is not None:
                args["after_task_id"] = after
            else:
                args["offset"] = offset
            is_err, res = self.call(self.coord, "list_tasks", args)
            self.assertFalse(is_err, self.msg(res))
            page = [t["task_id"] for t in res["tasks"]]
            if not page:
                break
            seen.extend(page)
            # Integrated contract (2cdb4ea2): a page trimmed by the
            # F13 result cap declares resume_cursors - continuation
            # follows the cursor (after_task_id), because offset
            # counts requested records, not delivered ones. The
            # guarantee pinned below is unchanged: paging the whole
            # visible set loses nothing and leaks nothing.
            cursor = (res.get("resume_cursors") or {}).get("tasks")
            if cursor is not None:
                after = cursor
            elif after is not None:
                break  # cursor-paged page delivered whole: it was last
            else:
                offset += 50
        else:
            self.fail("pagination did not terminate")
        self.assertEqual(len(seen), 205)          # no duplicates
        self.assertEqual(set(seen), mine)         # no loss, no leakage
        self.assertTrue(other_chan_tasks.isdisjoint(seen))

    def test_cross_project_parent_attributes_nothing(self):
        self.grant(self.coord_id, channel=self.chan)
        parent = self._mk_task(project="proj-other", channel=self.chan)
        child = self._mk_task(project="proj-x", channel=None)
        self._sql("UPDATE tasks SET parent_id=? WHERE task_id=?",
                  (parent, child))
        # The parent sits in another project: its channel must NOT
        # flow into this project's child (fail-closed).
        is_err, res = self.call(self.coord, "list_tasks",
                                {"project_id": "proj-x", "kind": "all"})
        self.assertFalse(is_err, self.msg(res))
        self.assertNotIn(child, [t["task_id"] for t in res["tasks"]])
        row = self.store.get_task(child)
        self.assertFalse(
            self.store.coordinator_task_visible(self.coord_id, row))
        # Control: a same-project parent DOES attribute its channel.
        parent2 = self._mk_task(project="proj-x", channel=self.chan)
        child2 = self._mk_task(project="proj-x", channel=None)
        self._sql("UPDATE tasks SET parent_id=? WHERE task_id=?",
                  (parent2, child2))
        is_err, res = self.call(self.coord, "list_tasks",
                                {"project_id": "proj-x", "kind": "all"})
        self.assertIn(child2, [t["task_id"] for t in res["tasks"]])

    def test_empty_string_channel_counts_as_unset(self):
        self.grant(self.coord_id, channel=self.chan)
        parent = self._mk_task(project="proj-x", channel=self.chan)
        child = self._mk_task(project="proj-x", channel=None)
        self._sql("UPDATE tasks SET parent_id=?, channel_id='' "
                  "WHERE task_id=?", (parent, child))
        # SQL and Python agree: '' is unset, the parent's channel is
        # inherited, the child is visible.
        is_err, res = self.call(self.coord, "list_tasks",
                                {"project_id": "proj-x", "kind": "all"})
        self.assertFalse(is_err, self.msg(res))
        self.assertIn(child, [t["task_id"] for t in res["tasks"]])
        row = self.store.get_task(child)
        self.assertTrue(
            self.store.coordinator_task_visible(self.coord_id, row))
        # '' with no parent attributes nothing.
        orphan = self._mk_task(project="proj-x", channel=None)
        self._sql("UPDATE tasks SET channel_id='' WHERE task_id=?",
                  (orphan,))
        is_err, res = self.call(self.coord, "list_tasks",
                                {"project_id": "proj-x", "kind": "all"})
        self.assertNotIn(orphan, [t["task_id"] for t in res["tasks"]])

    def test_visible_read_is_one_locked_section(self):
        # Linearization: the grants read and the task query run under
        # one hold of the store lock, so a revoke cannot land between
        # them. Holding the lock externally must block the read.
        self.grant(self.coord_id, channel=self.chan)
        self._mk_task(channel=self.chan)
        done = threading.Event()
        result = {}

        def reader():
            result["rows"] = self.store.coordinator_visible_tasks(
                self.coord_id, "proj-x")
            done.set()

        self.store._lock.acquire()
        try:
            t = threading.Thread(target=reader, daemon=True)
            t.start()
            self.assertFalse(done.wait(0.3),
                             "read completed without the store lock")
        finally:
            self.store._lock.release()
        self.assertTrue(done.wait(5))
        self.assertEqual(len(result["rows"]), 1)
        # And once a revoke has landed, the very next read is empty.
        is_err, res = self.call(self.owner, "coordinator_revoke", {
            "agent_id": self.coord_id, "project_id": "proj-x"})
        self.assertFalse(is_err, self.msg(res))
        self.assertEqual(
            self.store.coordinator_visible_tasks(self.coord_id,
                                                 "proj-x"), [])


class DiscoveryRound4Test(DiscoveryRound3Test):
    def test_invalid_pagination(self):
        self.grant(self.coord_id, channel=self.chan)
        for token in (self.owner, self.coord):
            for args in ({'limit': -1}, {'limit': 0}, {'limit': 201}, {'offset': -1}, {'offset': 2**63}):
                err, result = self.call(token, 'list_tasks', args)
                self.assertTrue(err, self.msg(result))

    def test_events_beyond_old_id_cap(self):
        self.grant(self.coord_id, channel=self.chan)
        ids = [self._mk_task(channel=self.chan) for _ in range(5001)]
        hidden = self._mk_task(channel='other-channel')
        cursor = 0
        seen = set()
        while True:
            err, result = self.call(self.coord, 'supervision_snapshot', {'project_id': 'proj-x', 'after_seq': cursor, 'limit': 200})
            self.assertFalse(err, self.msg(result))
            events = result['events']
            if not events:
                break
            self.assertGreater(result['next_after_seq'], cursor)
            cursor = result['next_after_seq']
            seen.update(e['task_id'] for e in events)
        self.assertEqual(seen, set(ids))
        self.assertNotIn(hidden, seen)

    def test_scope_members_beyond_task_page(self):
        self.grant(self.coord_id)
        old = self._mk_task(channel='old-channel')
        self._sql("UPDATE tasks SET assignee_id=?, reviewer_id=?, updated_at=0 WHERE task_id=?", ('old-assignee','old-reviewer',old))
        for _ in range(201):
            self._mk_task(channel=self.chan)
        hidden = self._mk_task(project='proj-other',channel='hidden-channel')
        self._sql("UPDATE tasks SET assignee_id=? WHERE task_id=?", ('hidden-agent',hidden))
        channels, members = self.store.coordinator_scope_members(self.coord_id,'proj-x')
        self.assertIn('old-channel',channels)
        self.assertIn('old-assignee',members)
        self.assertIn('old-reviewer',members)
        self.assertNotIn('hidden-channel',channels)
        self.assertNotIn('hidden-agent',members)
        err,result=self.call(self.coord,'supervision_snapshot',{'project_id':'proj-x'})
        self.assertFalse(err,self.msg(result))
        self.assertNotIn(old,[t['task_id'] for t in result['tasks']])
        self.assertIn('old-assignee',[q['agent_id'] for q in result['quotas']])
        self.assertNotIn('hidden-agent',[q['agent_id'] for q in result['quotas']])

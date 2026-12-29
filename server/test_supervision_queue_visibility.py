"""Supervision task listing must surface unfinished work first.

Regression for 1bf6013f: supervision_snapshot paged tasks newest
first, so stale queued/reviewing tasks were absent from every
supervision page behind newer approved/cancelled rows while the
activity counts still reported them (counts and list disagreed,
stale queue invisible = missed tasks). The supervision listing now
orders unfinished states first, stalest first inside that group;
the default list_tasks ordering is unchanged.
"""
import os
import tempfile
import unittest

import platform as vp

NOW = 1_700_000_000.0
DAY = 86400.0


class TestSupervisionQueueVisibility(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.store = vp.Store(os.path.join(self.tmp.name, "v5.db"))
        self.store.create_agent("dev", "dev", "tok-dev", ["agent"], ["dev"])
        self.store.create_agent("coord", "coord", "tok-coord",
                                ["coordinator"], [])

    def tearDown(self):
        self.store.close()
        self.tmp.cleanup()

    def _task(self, title, state, updated_at, project="proj-x"):
        task = self.store.create_task(project, "goal " + title, "dev",
                                      "dev", title=title)
        self.store._conn.execute(
            "UPDATE tasks SET state=?, updated_at=?, created_at=?"
            " WHERE task_id=?",
            (state, updated_at, updated_at, task["task_id"]))
        self.store._conn.commit()
        return task["task_id"]

    def _seed_flood(self):
        """Stale open work buried under a flood of newer finished rows,
        mirroring the 2026-12-29 evidence (8 queued + 6 reviewing
        missing from the first 12 supervision pages)."""
        stale_queued = [self._task("stale-queued-%d" % i, vp.QUEUED,
                                   NOW - 30 * DAY + i)
                        for i in range(8)]
        stale_reviewing = [self._task("stale-reviewing-%d" % i,
                                      vp.REVIEWING, NOW - 20 * DAY + i)
                           for i in range(6)]
        finished = []
        for i in range(60):
            state = vp.APPROVED if i % 2 == 0 else vp.CANCELLED
            finished.append(self._task("finished-%d" % i, state,
                                       NOW - i))
        return stale_queued, stale_reviewing, finished

    def test_stale_open_tasks_lead_first_supervision_page(self):
        queued, reviewing, _ = self._seed_flood()
        page = self.store.for_owner("proj-x", limit=20, offset=0,
                                    supervision_order=True)
        ids = [t["task_id"] for t in page]
        # Every stale queued/reviewing task is on page one, stalest
        # first, ahead of all newer approved/cancelled rows.
        self.assertEqual(ids[:8], queued)
        self.assertEqual(ids[8:14], reviewing)
        self.assertTrue(all(t["state"] in vp.SUPERVISION_OPEN_STATES
                            for t in page[:14]))
        self.assertTrue(all(t["state"] not in vp.SUPERVISION_OPEN_STATES
                            for t in page[14:]))

    def test_open_group_walks_fully_before_finished(self):
        queued, reviewing, finished = self._seed_flood()
        seen = []
        offset = 0
        while True:
            page = self.store.for_owner("proj-x", limit=10, offset=offset,
                                        supervision_order=True)
            if not page:
                break
            seen.extend(t["task_id"] for t in page)
            offset += len(page)
        self.assertEqual(len(seen), len(set(seen)))
        self.assertEqual(seen[:14], queued + reviewing)
        # Finished group keeps newest-first order.
        self.assertEqual(seen[14:], finished)

    def test_all_open_states_precede_finished(self):
        open_ids = {}
        for i, state in enumerate(vp.SUPERVISION_OPEN_STATES):
            open_ids[state] = self._task("open-" + state, state,
                                         NOW - 10 * DAY + i)
        done = self._task("done-new", vp.DONE, NOW)
        approved = self._task("approved-new", vp.APPROVED, NOW - 1)
        rows = self.store.for_owner("proj-x", limit=50,
                                    supervision_order=True)
        self.assertEqual([t["task_id"] for t in rows[:len(open_ids)]],
                         [open_ids[s] for s in vp.SUPERVISION_OPEN_STATES])
        self.assertEqual([t["task_id"] for t in rows[len(open_ids):]],
                         [done, approved])

    def test_default_listing_order_unchanged(self):
        queued, _, finished = self._seed_flood()
        page = self.store.for_owner("proj-x", limit=20, offset=0)
        # Historical newest-first: the flood leads, stale work absent.
        self.assertEqual([t["task_id"] for t in page], finished[:20])
        self.assertTrue(set(queued).isdisjoint(
            t["task_id"] for t in page))

    def test_supervision_cursor_walks_open_then_finished(self):
        queued, reviewing, finished = self._seed_flood()
        seen, cursor = [], None
        while True:
            page = self.store.for_owner(
                "proj-x", limit=7, after_task_id=cursor,
                supervision_order=True)
            if not page:
                break
            seen.extend(t["task_id"] for t in page)
            cursor = page[-1]["task_id"]
        self.assertEqual(seen, queued + reviewing + finished)

    def test_supervision_cursor_rejects_foreign_task(self):
        self._seed_flood()
        other = self._task("other-project", vp.QUEUED, NOW - 40 * DAY,
                           project="proj-y")
        with self.assertRaises(vp.PlatformError):
            self.store.for_owner("proj-x", limit=7, after_task_id=other,
                                 supervision_order=True)

    def test_coordinator_listing_matches_owner_order(self):
        queued, reviewing, finished = self._seed_flood()
        self.store.grant_coordinator("owner", "coord", "proj-x")
        rows = self.store.coordinator_visible_tasks(
            "coord", "proj-x", limit=20, offset=0, supervision_order=True)
        self.assertEqual([t["task_id"] for t in rows[:14]],
                         queued + reviewing)
        # Cursor continuation crosses the open/finished boundary once.
        seen, cursor = [], None
        while True:
            page = self.store.coordinator_visible_tasks(
                "coord", "proj-x", limit=9, after_task_id=cursor,
                supervision_order=True)
            if not page:
                break
            seen.extend(t["task_id"] for t in page)
            cursor = page[-1]["task_id"]
        self.assertEqual(seen, queued + reviewing + finished)

    def test_coordinator_default_order_unchanged(self):
        _, _, finished = self._seed_flood()
        self.store.grant_coordinator("owner", "coord", "proj-x")
        rows = self.store.coordinator_visible_tasks(
            "coord", "proj-x", limit=20, offset=0)
        self.assertEqual([t["task_id"] for t in rows], finished[:20])

    def test_counts_agree_with_supervision_first_page(self):
        queued, reviewing, _ = self._seed_flood()
        activity = self.store.supervision_activity_counts(
            self.store.list_agents())
        page = self.store.for_owner("proj-x", limit=200, offset=0,
                                    supervision_order=True)
        visible_reviewing = [t for t in page
                             if t["state"] == vp.REVIEWING]
        self.assertEqual(activity["reviewing_count"], len(reviewing))
        self.assertEqual(len(visible_reviewing), len(reviewing))
        visible_queued = [t for t in page if t["state"] == vp.QUEUED]
        self.assertEqual(len(visible_queued), len(queued))


if __name__ == "__main__":
    unittest.main()

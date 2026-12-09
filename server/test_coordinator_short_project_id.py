# Regression tests for short project_id prefix normalization in coordinator
# supervision and scope checks (task 84dd4ddd).
import json
import unittest

import supervision_stream
from test_v5_platform import ServerMixin


FULL_PROJECT = "ab6379bfa1574c70bc8989cdd70dfcce"
SHORT_PROJECT = "ab6379bf"
OTHER_PROJECT = "deadbeef000011112222333344445555"
COLLIDING_PROJECT = "ab6379bf999988887777666655554444"


class TestCoordinatorShortProjectId(ServerMixin, unittest.TestCase):
    def setUp(self):
        self.start_server()
        self.owner_id, self.owner = self.make_owner()
        self.coord_id, self.coord = self.make_agent(scope="coordinator",
                                                    name="chatgpt")
        self.dev_id, self.dev = self.make_agent(name="dev")
        self.rev_id, self.rev = self.make_agent(name="rev")
        _, _, created = self.client.tool_text(
            self.owner, "agent_channel_create", {"name": "main-chan"})
        self.chan = created["id"]
        for member in (self.dev_id, self.rev_id):
            self.client.tool_text(self.owner, "agent_channel_add_member",
                                  {"channel_id": self.chan, "agent_id": member})

        # Grant chatgpt coordinator access to the full project ID.
        is_err, res = self.call(self.owner, "coordinator_grant", {
            "agent_id": self.coord_id,
            "project_id": FULL_PROJECT,
            "cloud_channel_id": self.chan,
        })
        self.assertFalse(is_err, self.msg(res))

        # Create a task in the granted project and one in an ungranted project.
        is_err, res = self.call(self.owner, "start_task", {
            "project_id": FULL_PROJECT,
            "cloud_channel_id": self.chan,
            "goal": "granted project task",
            "agent": self.dev_id,
            "reviewer": self.rev_id,
        })
        self.assertFalse(is_err, self.msg(res))
        self.granted_task_id = res["task"]["task_id"]

        is_err, res = self.call(self.owner, "start_task", {
            "project_id": OTHER_PROJECT,
            "cloud_channel_id": self.chan,
            "goal": "ungranted project task",
            "agent": self.dev_id,
            "reviewer": self.rev_id,
        })
        self.assertFalse(is_err, self.msg(res))
        self.other_task_id = res["task"]["task_id"]

    def tearDown(self):
        self.stop_server()

    def call(self, token, name, args=None):
        _, is_err, res = self.client.tool_text(token, name, args or {})
        return is_err, res

    @staticmethod
    def msg(res):
        return res if isinstance(res, str) else json.dumps(res, ensure_ascii=False)

    def test_supervision_snapshot_short_full_ungranted_and_empty(self):
        # Short prefix -> authorized=True and matches full project snapshot.
        is_err, full_snap = self.call(self.coord, "supervision_snapshot", {
            "project_id": FULL_PROJECT,
        })
        self.assertFalse(is_err, self.msg(full_snap))
        self.assertTrue(full_snap["authorized"])
        full_task_ids = [t["task_id"] for t in full_snap["tasks"]]
        self.assertEqual(full_task_ids, [self.granted_task_id])
        self.assertTrue(full_snap["events"])

        is_err, short_snap = self.call(self.coord, "supervision_snapshot", {
            "project_id": SHORT_PROJECT,
        })
        self.assertFalse(is_err, self.msg(short_snap))
        self.assertTrue(short_snap["authorized"])
        self.assertEqual([t["task_id"] for t in short_snap["tasks"]],
                         [self.granted_task_id])
        self.assertEqual(short_snap["events"], full_snap["events"])
        self.assertEqual(short_snap["quotas"], full_snap["quotas"])
        self.assertEqual(short_snap["activity"], full_snap["activity"])

        # Ungranted short prefix -> authorized=False, empty collections.
        is_err, unauth = self.call(self.coord, "supervision_snapshot", {
            "project_id": OTHER_PROJECT[:8],
        })
        self.assertFalse(is_err, self.msg(unauth))
        self.assertFalse(unauth["authorized"])
        self.assertEqual(unauth["tasks"], [])
        self.assertEqual(unauth["events"], [])
        self.assertEqual(unauth["quotas"], [])

        # Empty string must never match a grant as a prefix.
        is_err, empty = self.call(self.coord, "supervision_snapshot", {
            "project_id": "",
        })
        self.assertFalse(is_err, self.msg(empty))
        self.assertFalse(empty["authorized"])
        self.assertEqual(empty["tasks"], [])
        self.assertEqual(empty["events"], [])

    def test_ambiguous_short_prefix_denied_until_unique(self):
        # Grant a second project sharing the same 8-char prefix.
        is_err, res = self.call(self.owner, "coordinator_grant", {
            "agent_id": self.coord_id,
            "project_id": COLLIDING_PROJECT,
            "cloud_channel_id": self.chan,
        })
        self.assertFalse(is_err, self.msg(res))

        is_err, res = self.call(self.owner, "start_task", {
            "project_id": COLLIDING_PROJECT,
            "cloud_channel_id": self.chan,
            "goal": "colliding project task",
            "agent": self.dev_id,
            "reviewer": self.rev_id,
        })
        self.assertFalse(is_err, self.msg(res))
        colliding_task_id = res["task"]["task_id"]

        # Ambiguous prefix ab6379bf matches 2 projects -> denied.
        is_err, ambig = self.call(self.coord, "supervision_snapshot", {
            "project_id": SHORT_PROJECT,
        })
        self.assertFalse(is_err, self.msg(ambig))
        self.assertFalse(ambig["authorized"])
        self.assertEqual(ambig["tasks"], [])
        self.assertEqual(ambig["events"], [])

        # Longer unique prefix resolves unambiguously to each project.
        is_err, snap_a = self.call(self.coord, "supervision_snapshot", {
            "project_id": "ab6379bfa",
        })
        self.assertFalse(is_err, self.msg(snap_a))
        self.assertTrue(snap_a["authorized"])
        self.assertEqual([t["task_id"] for t in snap_a["tasks"]],
                         [self.granted_task_id])

        is_err, snap_b = self.call(self.coord, "supervision_snapshot", {
            "project_id": "ab6379bf9",
        })
        self.assertFalse(is_err, self.msg(snap_b))
        self.assertTrue(snap_b["authorized"])
        self.assertEqual([t["task_id"] for t in snap_b["tasks"]],
                         [colliding_task_id])

    def test_scope_union_and_list_endpoints_accept_short_prefix(self):
        # get_quota_field uses _coordinator_scope_union.
        is_err, res = self.call(self.coord, "get_quota_field", {
            "agent_id": self.dev_id,
            "field": "agent_id",
            "project_id": SHORT_PROJECT,
        })
        self.assertFalse(is_err, self.msg(res))
        self.assertEqual(res["text"], self.dev_id)

        # Ungranted short prefix -> 404 non-leak.
        is_err, res = self.call(self.coord, "get_quota_field", {
            "agent_id": self.dev_id,
            "field": "agent_id",
            "project_id": OTHER_PROJECT[:8],
        })
        self.assertTrue(is_err)

        # list_tasks uses _visible_where.
        is_err, listed = self.call(self.coord, "list_tasks", {
            "project_id": SHORT_PROJECT,
        })
        self.assertFalse(is_err, self.msg(listed))
        self.assertEqual([t["task_id"] for t in listed["tasks"]],
                         [self.granted_task_id])

        is_err, unauth_list = self.call(self.coord, "list_tasks", {
            "project_id": OTHER_PROJECT[:8],
        })
        self.assertFalse(is_err, self.msg(unauth_list))
        self.assertEqual(unauth_list["tasks"], [])

        # list_agents uses coordinator_visible_tasks + coordinator_scope_channels.
        is_err, agents = self.call(self.coord, "list_agents", {
            "project_id": SHORT_PROJECT,
        })
        self.assertFalse(is_err, self.msg(agents))
        agent_ids = {a["agent_id"] for a in agents["agents"]}
        self.assertIn(self.dev_id, agent_ids)
        self.assertIn(self.rev_id, agent_ids)

    def test_supervision_stream_watch_scope_accepts_short_prefix(self):
        coord_agent = {"id": self.coord_id, "scopes": ["coordinator"]}

        events_after, rows, _, allowed = supervision_stream.watch_scope(
            self.store, coord_agent, SHORT_PROJECT)
        self.assertTrue(allowed)
        self.assertTrue(events_after(0, 50))
        self.assertIn(self.dev_id, {r["id"] for r in rows})

        events_after_bad, rows_bad, _, allowed_bad = supervision_stream.watch_scope(
            self.store, coord_agent, OTHER_PROJECT[:8])
        self.assertFalse(allowed_bad)
        self.assertEqual(events_after_bad(0, 50), [])
        self.assertEqual(rows_bad, [])


if __name__ == "__main__":
    unittest.main()

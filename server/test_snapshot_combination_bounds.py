# Combination-overflow regression for supervision_snapshot bounding
# (release 02548fcc, ChatGPT 2026-12-01 22:07): five collections with
# ONE medium record each - no single record near the cap, no
# collection trimmable below one record - must still yield an
# envelope within MAX_RESULT_CHARS, with every record delivered
# whole or as a declared, recoverable stub. The old loop broke out
# with the envelope oversized and left a generic second truncation
# to desync the cursors.
import json
import unittest

import v5_platform as vp


def _fat_text(n_units):
    # Escape-heavy filler: quotes, backslashes and newlines each
    # cost two code points once serialized.
    return 'ab\\"cd\nef' * n_units


def _record(kind, size_units):
    text = _fat_text(size_units)
    if kind == "tasks":
        return {"task_id": "t-combo", "project_id": "proj-x",
                "state": "queued", "summary": text}
    if kind == "events":
        return {"seq": 41, "task_id": "t-combo", "kind": "progress",
                "text": text}
    if kind == "instances":
        return {"agent_id": "agent-combo", "instance_id": "inst-1",
                "note": text}
    if kind == "claims":
        return {"channel_id": "chan-combo", "state": "claimed",
                "note": text}
    return {"agent_id": "agent-combo", "note": text}


class TestCombinationOverflow(unittest.TestCase):
    def _result(self, units=105):
        result = {k: [_record(k, units)] for k in
                  ("tasks", "events", "instances", "claims", "quotas")}
        return result

    def test_five_single_medium_records_fit_cap_without_loss(self):
        result = self._result()
        # Preconditions: every record is medium (well under the cap
        # alone), yet the raw envelope overflows the bounded target.
        for k, items in result.items():
            self.assertLess(len(vp._dumps(items[0])),
                            vp.MAX_RESULT_CHARS)
        self.assertGreater(len(vp._dumps(result)),
                           vp.MAX_RESULT_CHARS - 300)
        vp._bound_snapshot(result, after_seq=0, task_offset=0,
                           tasks_more=False, inst_more=False,
                           claim_more=False, quotas_more=False)
        text = vp.bounded_json(result)
        self.assertLessEqual(len(text), vp.MAX_RESULT_CHARS)
        final = json.loads(text)
        for k in ("tasks", "events", "instances", "claims", "quotas"):
            self.assertEqual(len(final[k]), 1,
                             f"{k}: record silently dropped")
            item = final[k][0]
            if item.get("_oversized_record"):
                self.assertIn(k, final.get("stubbed_fields", []),
                              f"{k}: stub not declared")
        # The events cursor must not advance past a stubbed event:
        # seq 41 stubbed means the cursor stays at 40 so a re-read
        # surfaces the stub and its recovery hint.
        ev = final["events"][0]
        if ev.get("_oversized_record"):
            self.assertEqual(final["next_after_seq"], 40)

    def test_combination_stub_keeps_identity_for_recovery(self):
        result = self._result()
        vp._bound_snapshot(result, after_seq=0, task_offset=0,
                           tasks_more=False, inst_more=False,
                           claim_more=False, quotas_more=False)
        stubbed = [k for k in ("tasks", "events", "instances",
                               "claims", "quotas")
                   if result[k][0].get("_oversized_record")]
        self.assertTrue(stubbed, "overflow left unstubbed and oversized")
        identities = {"tasks": "task_id", "events": "seq",
                      "instances": "instance_id",
                      "claims": "channel_id", "quotas": "agent_id"}
        for k in stubbed:
            self.assertIn(identities[k], result[k][0],
                          f"{k}: stub lost its identity key")


if __name__ == "__main__":
    unittest.main()


from test_v5_platform import ServerMixin


class TestCombinationRecoveryAcl(ServerMixin, unittest.TestCase):
    """End-to-end: fat task + fat events overflow the envelope in
    combination; whatever is stubbed must recover through the
    get_*_field readers, and recovery must respect ACL scope."""

    def setUp(self):
        import v5_platform as _vp
        self._old_rate = _vp.RATE_PER_MINUTE
        _vp.RATE_PER_MINUTE = 100000
        self.start_server()
        self.owner_id, self.owner = self.make_owner()
        self.coord_id, self.coord = self.make_agent(
            scope="coordinator", name="coord")
        self.other_coord_id, self.other_coord = self.make_agent(
            scope="coordinator", name="coord2")
        self.dev_id, self.dev = self.make_agent(name="dev")
        _, _, created = self.client.tool_text(
            self.owner, "agent_channel_create", {"name": "combo-chan"})
        self.chan = created["id"]
        self.client.tool_text(self.owner, "agent_channel_add_member",
                              {"channel_id": self.chan,
                               "agent_id": self.dev_id})

    def tearDown(self):
        self.stop_server()
        import v5_platform as _vp
        _vp.RATE_PER_MINUTE = self._old_rate

    def call(self, token, name, args=None):
        _, is_err, res = self.client.tool_text(token, name, args or {})
        return is_err, res

    def _sql(self, sql, values=()):
        self.store._conn.execute(sql, values)
        self.store._conn.commit()

    def test_stubbed_in_combination_recovers_with_acl(self):
        task = self.store.create_task("proj-x", "t", self.dev_id, "dev",
                                      channel_id=self.chan)
        tid = task["task_id"]
        fat_goal = "g" * 2600
        fat_text = "e" * 2600
        self._sql("UPDATE tasks SET goal=? WHERE task_id=?",
                  (fat_goal, tid))
        self._sql("UPDATE task_events SET text=? WHERE task_id=?",
                  (fat_text, tid))
        # Grant only coord (for proj-x); other_coord stays ungranted.
        is_err, res = self.call(self.owner, "coordinator_grant",
                                {"agent_id": self.coord_id,
                                 "project_id": "proj-x",
                                 "cloud_channel_id": self.chan})
        self.assertFalse(is_err)
        is_err, snap = self.call(self.owner, "supervision_snapshot", {})
        self.assertFalse(is_err)
        mine = [t for t in snap["tasks"] if t.get("task_id") == tid]
        self.assertEqual(len(mine), 1, "task silently dropped")
        my_events = [e for e in snap["events"]
                     if e.get("task_id") == tid]
        self.assertTrue(my_events, "events silently dropped")
        # Recover whatever was stubbed; whole records need none.
        if mine[0].get("_oversized_record"):
            is_err, chunk = self.call(
                self.owner, "get_task_field",
                {"task_id": tid, "field": "goal", "offset": 0,
                 "limit": 4000})
            self.assertFalse(is_err)
            self.assertEqual(chunk["total_chars"], len(fat_goal))
            # ACL: an ungranted coordinator is refused.
            is_err, _ = self.call(
                self.other_coord, "get_task_field",
                {"task_id": tid, "field": "goal", "offset": 0,
                 "limit": 10})
            self.assertTrue(is_err,
                            "ungranted coordinator recovered a field")
        stubbed_events = [e for e in my_events
                          if e.get("_oversized_record")]
        for ev in stubbed_events:
            # The cursor must not advance past a stubbed event.
            self.assertLess(snap["next_after_seq"], ev["seq"])
            is_err, chunk = self.call(
                self.owner, "get_event_field",
                {"seq": ev["seq"], "field": "text", "offset": 0,
                 "limit": 4000})
            self.assertFalse(is_err)
            self.assertEqual(chunk["total_chars"], len(fat_text))

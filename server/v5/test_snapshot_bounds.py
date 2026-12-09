# supervision_snapshot bounding regressions (2cdb4ea2 r2, F13 P1/P2):
# per-collection resumable cursors, per-record stubs, hard caps,
# strict int64 parameters, cross-ACL cursor safety.
import json
import unittest

from test_v5_platform import ServerMixin

INT64_MAX = 2 ** 63 - 1


class TestSnapshotBounds(ServerMixin, unittest.TestCase):
    def setUp(self):
        # The envelope walk pages one collection at a time while the
        # others refill, so a full walk legitimately exceeds the
        # production per-minute tool-call rate; same fixture as
        # test_review_discovery (2cdb4ea2 r3).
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
            self.owner, "agent_channel_create", {"name": "snap-chan"})
        self.chan = created["id"]
        for member in (self.dev_id, self.rev_id):
            self.client.tool_text(self.owner, "agent_channel_add_member",
                                  {"channel_id": self.chan,
                                   "agent_id": member})

    def tearDown(self):
        self.stop_server()
        import v5_platform as _vp
        _vp.RATE_PER_MINUTE = self._old_rate

    def call(self, token, name, args=None):
        _, is_err, res = self.client.tool_text(token, name, args or {})
        return is_err, res

    @staticmethod
    def msg(res):
        return res if isinstance(res, str) else json.dumps(
            res, ensure_ascii=False)

    def _sql(self, sql, values=()):
        self.store._conn.execute(sql, values)
        self.store._conn.commit()

    def grant(self):
        is_err, res = self.call(self.owner, "coordinator_grant",
                                {"agent_id": self.coord_id,
                                 "project_id": "proj-x",
                                 "cloud_channel_id": self.chan})
        self.assertFalse(is_err, self.msg(res))

    def snap(self, token, **args):
        is_err, res = self.call(token, "supervision_snapshot", args)
        self.assertFalse(is_err, self.msg(res))
        return res

    # -- strict int64 parameters -------------------------------------
    def test_int64_boundaries(self):
        res = self.snap(self.owner, after_seq=INT64_MAX)
        self.assertEqual(res["events"], [])
        self.assertEqual(res["next_after_seq"], INT64_MAX)
        for bad in (INT64_MAX + 1, -1, True, "5", 1.5):
            is_err, res = self.call(self.owner, "supervision_snapshot",
                                    {"after_seq": bad})
            self.assertTrue(is_err, f"after_seq={bad!r} accepted")
            self.assertIn("invalid pagination", self.msg(res))
        for bad in (INT64_MAX + 1, -1, True):
            is_err, res = self.call(self.owner, "supervision_snapshot",
                                    {"task_offset": bad})
            self.assertTrue(is_err, f"task_offset={bad!r} accepted")
        for bad in ("noseparator", "", " x", 5):
            is_err, res = self.call(self.owner, "supervision_snapshot",
                                    {"instances_after": bad})
            self.assertTrue(is_err, f"instances_after={bad!r} accepted")

    # -- oversized single records ------------------------------------
    def test_oversized_event_stubbed_cursor_holds_and_recovers(self):
        task = self.store.create_task("proj-x", "t", self.dev_id, "dev",
                                      channel_id=self.chan)
        tid = task["task_id"]
        self._sql("INSERT INTO task_events (task_id, at, who, kind, text)"
                  " VALUES (?, 1.0, 'dev', 'note', 'small-1')", (tid,))
        self._sql("INSERT INTO task_events (task_id, at, who, kind, text)"
                  " VALUES (?, 2.0, 'dev', 'note', ?)",
                  (tid, "x" * 50000))
        self._sql("INSERT INTO task_events (task_id, at, who, kind, text)"
                  " VALUES (?, 3.0, 'dev', 'note', 'small-3')", (tid,))
        rows = self.store._conn.execute(
            "SELECT seq, length(text) FROM task_events"
            " WHERE task_id=? ORDER BY seq", (tid,)).fetchall()
        huge_seq = [r[0] for r in rows if r[1] == 50000][0]
        prev_seq = max(r[0] for r in rows if r[0] < huge_seq)
        last_seq = rows[-1][0]
        res = self.snap(self.owner, after_seq=0, limit=200)
        mine = [e for e in res["events"] if e.get("task_id") == tid]
        stub = [e for e in mine if e.get("_oversized_record")]
        self.assertEqual(len(stub), 1)
        self.assertEqual(stub[0]["seq"], huge_seq)
        # The cursor must not advance past the stubbed record.
        self.assertEqual(res["next_after_seq"], prev_seq)
        self.assertIn("events", res.get("stubbed_fields", []))
        # Recovery: the full text pages back through get_event_field.
        is_err, chunk = self.call(self.owner, "get_event_field",
                                  {"seq": huge_seq, "field": "text",
                                   "offset": 0, "limit": 4000})
        self.assertFalse(is_err, self.msg(chunk))
        self.assertEqual(chunk["total_chars"], 50000)
        # After manual recovery the consumer advances past the stub.
        res2 = self.snap(self.owner, after_seq=huge_seq, limit=200)
        self.assertEqual(res2["next_after_seq"], last_seq)

    def test_oversized_task_record_stubbed_and_recovers(self):
        task = self.store.create_task("proj-x", "t", self.dev_id, "dev",
                                      channel_id=self.chan)
        tid = task["task_id"]
        self._sql("UPDATE tasks SET goal=? WHERE task_id=?",
                  ("g" * 30000, tid))
        res = self.snap(self.owner)
        mine = [t for t in res["tasks"] if t.get("task_id") == tid]
        self.assertEqual(len(mine), 1)
        self.assertTrue(mine[0].get("_oversized_record"))
        is_err, chunk = self.call(self.owner, "get_task_field",
                                  {"task_id": tid, "field": "goal",
                                   "offset": 0, "limit": 4000})
        self.assertFalse(is_err, self.msg(chunk))
        self.assertEqual(chunk["total_chars"], 30000)

    # -- many instances: paging completeness --------------------------
    def test_instances_paging_completeness(self):
        for i in range(250):
            self._sql(
                "INSERT INTO seat_instances (agent_id, instance_id,"
                " last_seen, created_at, updated_at)"
                " VALUES ('bulk-agent', ?, 1.0, 1.0, 1.0)",
                (f"inst-{i:04d}",))
        seen = []
        cursor = None
        while True:
            args = {}
            if cursor is not None:
                args["instances_after"] = cursor
            res = self.snap(self.owner, **args)
            page = [i for i in res["instances"]
                    if i["agent_id"] == "bulk-agent"]
            self.assertLessEqual(len(res["instances"]), 200)
            seen += [(i["agent_id"], i["instance_id"]) for i in page]
            cursor = res["next_instances_after"]
            if cursor is None:
                break
        self.assertEqual(len(seen), 250)
        self.assertEqual(len(set(seen)), 250)
        self.assertEqual({k[1] for k in seen},
                         {f"inst-{i:04d}" for i in range(250)})

    def test_claims_paging_completeness(self):
        for i in range(250):
            self._sql(
                "INSERT INTO message_claims (channel_id, message_id,"
                " seat_id, state, updated_at)"
                " VALUES (?, ?, 'seat', 'claimed', 1.0)",
                (f"ch-{i:04d}", f"m-{i}"))
        seen = []
        cursor = None
        while True:
            args = {}
            if cursor is not None:
                args["claims_after"] = cursor
            res = self.snap(self.owner, **args)
            page = [c for c in res["claims"]
                    if c["channel_id"].startswith("ch-")]
            self.assertLessEqual(len(res["claims"]), 200)
            seen += [(c["channel_id"], c["state"]) for c in page]
            cursor = res["next_claims_after"]
            if cursor is None:
                break
        self.assertEqual(len(seen), 250)
        self.assertEqual(len(set(seen)), 250)

    # -- cross-ACL cursor safety --------------------------------------
    def test_coordinator_cursor_cannot_leak_out_of_scope(self):
        self.grant()
        # In-scope instance (dev is a channel member) and an
        # out-of-scope one whose key sorts after every member's.
        self._sql("INSERT INTO seat_instances (agent_id, instance_id,"
                  " last_seen, created_at, updated_at)"
                  " VALUES (?, 'in-1', 1.0, 1.0, 1.0)", (self.dev_id,))
        self._sql("INSERT INTO seat_instances (agent_id, instance_id,"
                  " last_seen, created_at, updated_at)"
                  " VALUES ('zzz-outsider', 'out-1', 1.0, 1.0, 1.0)")
        self._sql("INSERT INTO message_claims (channel_id, message_id,"
                  " seat_id, state, updated_at) VALUES ('zzz-chan',"
                  " 'm-1', 'seat', 'claimed', 1.0)")
        res = self.snap(self.coord, project_id="proj-x")
        agents = {i["agent_id"] for i in res["instances"]}
        self.assertNotIn("zzz-outsider", agents)
        self.assertIn(self.dev_id, agents)
        chans = {c["channel_id"] for c in res["claims"]}
        self.assertNotIn("zzz-chan", chans)
        # A cursor forged into the out-of-scope range still leaks
        # nothing: the scope filter runs inside the store query.
        res2 = self.snap(self.coord, project_id="proj-x",
                         instances_after="zzz-outsider out-0",
                         claims_after="zzz-chan claimed")
        self.assertEqual(
            [i for i in res2["instances"]
             if i["agent_id"] == "zzz-outsider"], [])
        self.assertEqual(
            [c for c in res2["claims"]
             if c["channel_id"] == "zzz-chan"], [])

    # -- quotas cursor is accepted and filters -------------------------
    def test_quotas_after_filters(self):
        res = self.snap(self.owner)
        ids = [q["agent_id"] for q in res["quotas"]]
        self.assertEqual(ids, sorted(ids))
        if len(ids) > 1:
            res2 = self.snap(self.owner, quotas_after=ids[0])
            ids2 = [q["agent_id"] for q in res2["quotas"]]
            self.assertTrue(all(x > ids[0] for x in ids2))

    # -- r3: whole-envelope cap under simultaneous overflow -----------
    def _raw_snap(self, token, **args):
        _, body = self.client.rpc(
            "tools/call", token=token,
            params={"name": "supervision_snapshot", "arguments": args})
        text = body["result"]["content"][0]["text"]
        return text, json.loads(text)

    def test_envelope_cap_and_no_starvation(self):
        for i in range(250):
            self._sql(
                "INSERT INTO seat_instances (agent_id, instance_id,"
                " last_seen, created_at, updated_at)"
                " VALUES ('bulk-agent', ?, 1.0, 1.0, 1.0)",
                (f"inst-{i:04d}",))
            self._sql(
                "INSERT INTO message_claims (channel_id, message_id,"
                " seat_id, state, updated_at)"
                " VALUES (?, ?, 'seat', 'claimed', 1.0)",
                (f"ch-{i:04d}", f"m-{i}"))
        for i in range(30):
            self.store.create_task("proj-x", "fat " + "y" * 900,
                                   self.dev_id, "dev",
                                   channel_id=self.chan)
        text, res = self._raw_snap(self.owner)
        # The whole envelope, cursors and declarations included,
        # fits the generic result cap.
        self.assertLessEqual(len(text), 6000)
        # Every collection still delivers something: no starvation.
        for col in ("tasks", "events", "instances", "claims",
                    "quotas"):
            self.assertGreaterEqual(len(res[col]), 1, col)
        # And each paged collection can still be walked to
        # completion through its own cursor while the others
        # overflow.
        seen_i, cursor = set(), None
        while True:
            args = {} if cursor is None else {
                "instances_after": cursor}
            _, page = self._raw_snap(self.owner, **args)
            seen_i |= {(i["agent_id"], i["instance_id"])
                       for i in page["instances"]
                       if i["agent_id"] == "bulk-agent"}
            cursor = page["next_instances_after"]
            if cursor is None:
                break
        self.assertEqual(len(seen_i), 250)
        seen_c, cursor = set(), None
        while True:
            args = {} if cursor is None else {"claims_after": cursor}
            _, page = self._raw_snap(self.owner, **args)
            seen_c |= {(c["channel_id"], c["state"])
                       for c in page["claims"]
                       if c["channel_id"].startswith("ch-")}
            cursor = page["next_claims_after"]
            if cursor is None:
                break
        self.assertEqual(len(seen_c), 250)

    # -- r3: ACL-bound field recovery for the three collections -------
    def test_instance_field_recovery_and_acl(self):
        self._sql("INSERT INTO seat_instances (agent_id, instance_id,"
                  " alias, last_seen, created_at, updated_at)"
                  " VALUES (?, 'big-1', ?, 1.0, 1.0, 1.0)",
                  (self.dev_id, "a" * 20000))
        res = self.snap(self.owner)
        mine = [i for i in res["instances"]
                if i.get("instance_id") == "big-1"]
        self.assertEqual(len(mine), 1)
        self.assertTrue(mine[0].get("_oversized_record"))
        self.assertEqual(mine[0]["agent_id"], self.dev_id)
        is_err, chunk = self.call(self.owner, "get_instance_field", {
            "agent_id": self.dev_id, "instance_id": "big-1",
            "field": "alias", "offset": 0, "limit": 4000})
        self.assertFalse(is_err, self.msg(chunk))
        self.assertEqual(chunk["total_chars"], 20000)
        self.assertTrue(chunk["truncated"])
        # Coordinator without any grant: 404, no leak.
        is_err, _ = self.call(self.coord, "get_instance_field", {
            "agent_id": self.dev_id, "instance_id": "big-1",
            "field": "alias"})
        self.assertTrue(is_err)
        # Granted coordinator, agent in scope: readable.
        self.grant()
        is_err, chunk = self.call(self.coord, "get_instance_field", {
            "agent_id": self.dev_id, "instance_id": "big-1",
            "field": "alias", "offset": 19990, "limit": 4000})
        self.assertFalse(is_err, self.msg(chunk))
        self.assertEqual(chunk["text"], "a" * 10)
        # Granted coordinator, agent outside scope: still 404.
        self._sql("INSERT INTO seat_instances (agent_id, instance_id,"
                  " last_seen, created_at, updated_at)"
                  " VALUES ('outsider', 'o-1', 1.0, 1.0, 1.0)")
        is_err, _ = self.call(self.coord, "get_instance_field", {
            "agent_id": "outsider", "instance_id": "o-1",
            "field": "alias"})
        self.assertTrue(is_err)

    def test_quota_field_recovery(self):
        self._sql("INSERT INTO agent_status_reports (agent_id,"
                  " quota_text, quota_reset_at, reported_at)"
                  " VALUES (?, ?, 0, 1.0)", (self.dev_id, "q" * 20000))
        res = self.snap(self.owner)
        mine = [q for q in res["quotas"]
                if q.get("agent_id") == self.dev_id]
        self.assertEqual(len(mine), 1)
        self.assertTrue(mine[0].get("_oversized_record"))
        is_err, chunk = self.call(self.owner, "get_quota_field", {
            "agent_id": self.dev_id, "field": "last_report",
            "offset": 0, "limit": 4000})
        self.assertFalse(is_err, self.msg(chunk))
        self.assertGreater(chunk["total_chars"], 20000)
        self.assertTrue(chunk["truncated"])
        is_err, _ = self.call(self.owner, "get_quota_field", {
            "agent_id": self.dev_id, "field": "quota_text"})
        self.assertTrue(is_err)  # not a field of the quota record

    def test_claim_field_acl(self):
        self._sql("INSERT INTO message_claims (channel_id, message_id,"
                  " seat_id, state, updated_at)"
                  " VALUES (?, 'm-1', 'seat', 'claimed', 1.0)",
                  (self.chan,))
        is_err, chunk = self.call(self.owner, "get_claim_field", {
            "channel_id": self.chan, "state": "claimed", "field": "n"})
        self.assertFalse(is_err, self.msg(chunk))
        self.assertEqual(chunk["text"], "1")
        # Ungranted coordinator: 404 even though the aggregate exists.
        is_err, _ = self.call(self.coord, "get_claim_field", {
            "channel_id": self.chan, "state": "claimed", "field": "n"})
        self.assertTrue(is_err)
        self.grant()
        is_err, chunk = self.call(self.coord, "get_claim_field", {
            "channel_id": self.chan, "state": "claimed", "field": "n"})
        self.assertFalse(is_err, self.msg(chunk))


if __name__ == "__main__":
    unittest.main()

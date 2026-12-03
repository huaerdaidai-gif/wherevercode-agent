# WO-03 core contract tests: C1 mentions, C6 DM uniqueness, claim lease
# hardening, seat instance reads. Reuses the harness from test_v5_platform.
import json
import time
import unittest

import v5_platform
from test_v5_platform import ServerMixin


class Base(ServerMixin, unittest.TestCase):
    def setUp(self):
        self.start_server()
        self.owner_id, self.owner = self.make_owner()
        self.dev_id, self.dev = self.make_agent(name="dev")
        self.rev_id, self.rev = self.make_agent(name="rev")
        _, _, created = self.client.tool_text(
            self.owner, "agent_channel_create", {"name": "wo03-chan"})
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


class TestMentions(Base):
    def test_three_states(self):
        is_err, m1 = self.call(self.owner, "agent_channel_post",
                               {"channel_id": self.chan, "text": "plain"})
        self.assertFalse(is_err)
        self.assertNotIn("mentions", m1)
        is_err, m2 = self.call(self.owner, "agent_channel_post",
                               {"channel_id": self.chan, "text": "nobody",
                                "mentions": []})
        self.assertFalse(is_err)
        self.assertEqual(m2["mentions"], [])
        is_err, m3 = self.call(self.owner, "agent_channel_post",
                               {"channel_id": self.chan, "text": "hi dev",
                                "mentions": [self.dev_id]})
        self.assertFalse(is_err)
        self.assertEqual(m3["mentions"], [self.dev_id])
        # list read preserves the three states
        _, msgs = self.call(self.dev, "agent_channel_messages",
                            {"channel_id": self.chan, "limit": 10})
        by_id = {m["id"]: m for m in msgs["messages"]}
        self.assertNotIn("mentions", by_id[m1["id"]])
        self.assertEqual(by_id[m2["id"]]["mentions"], [])
        self.assertEqual(by_id[m3["id"]]["mentions"], [self.dev_id])

    def test_validation(self):
        outsider, _ = self.make_agent(name="outsider")
        is_err, res = self.call(self.owner, "agent_channel_post",
                                {"channel_id": self.chan, "text": "x",
                                 "mentions": [outsider]})
        self.assertTrue(is_err)
        self.assertIn("非本频道成员", self.msg(res))
        is_err, _ = self.call(self.owner, "agent_channel_post",
                              {"channel_id": self.chan, "text": "x",
                               "mentions": "dev"})
        self.assertTrue(is_err)


class TestDmUniqueness(Base):
    def test_open_dm_idempotent_both_directions(self):
        _, dm1 = self.call(self.owner, "agent_channel_open_dm",
                           {"agent_id": self.dev_id})
        _, dm2 = self.call(self.dev, "agent_channel_open_dm",
                           {"agent_id": self.owner_id})
        _, dm3 = self.call(self.owner, "agent_channel_open_dm",
                           {"agent_id": self.dev_id})
        self.assertEqual(dm1["id"], dm2["id"])
        self.assertEqual(dm1["id"], dm3["id"])

    def test_consolidation_redirect_and_history(self):
        _, dm = self.call(self.owner, "agent_channel_open_dm",
                          {"agent_id": self.dev_id})
        primary = dm["id"]
        # seed a duplicate DM by hand (as the old race produced)
        import v5_platform
        dup_id = v5_platform._new_id()
        now = time.time()
        with self.store._lock:
            self.store._conn.execute(
                "INSERT INTO channels (id, name, archived, created_at, kind)"
                " VALUES (?,?,0,?,'dm')", (dup_id, "dev", now + 10))
            for aid, aname in ((self.owner_id, "owner"),
                               (self.dev_id, "dev")):
                self.store._conn.execute(
                    "INSERT INTO channel_members (channel_id, agent_id,"
                    " agent_name, joined_at, role) VALUES (?,?,?,?,'member')",
                    (dup_id, aid, aname, now))
            self.store._conn.commit()
        self.call(self.owner, "agent_channel_post",
                  {"channel_id": dup_id, "text": "old history"})
        result = self.store.consolidate_duplicate_dms()
        self.assertEqual(result["archived_duplicates"], 1)
        # open_dm still returns the primary
        _, dm2 = self.call(self.owner, "agent_channel_open_dm",
                           {"agent_id": self.dev_id})
        self.assertEqual(dm2["id"], primary)
        # duplicate is archived with redirect; history still readable
        dup = self.store._channel_dict(dup_id)
        self.assertTrue(dup["archived"])
        self.assertEqual(dup["dm_redirect"], primary)
        _, msgs = self.call(self.owner, "agent_channel_messages",
                            {"channel_id": dup_id, "limit": 5})
        texts = [m["text"] for m in msgs["messages"]]
        self.assertIn("old history", texts)


class TestClaimHardening(Base):
    def _post_and_claim(self):
        _, m = self.call(self.owner, "agent_channel_post",
                         {"channel_id": self.chan, "text": "question"})
        is_err, claim = self.call(
            self.dev, "agent_channel_claim",
            {"channel_id": self.chan, "message_id": m["id"],
             "instance": "inst-1", "origin": True})
        self.assertFalse(is_err, self.msg(claim))
        self.assertEqual(claim["state"], "claimed")
        return m["id"], claim["claim_version"]

    def _expire(self, message_id):
        with self.store._lock:
            self.store._conn.execute(
                "UPDATE message_claims SET expires_at=? WHERE channel_id=?"
                " AND message_id=? AND seat_id=?",
                (time.time() - 5, self.chan, message_id, self.dev_id))
            self.store._conn.commit()

    def test_expired_claim_rejects_renew_and_late_post(self):
        mid, ver = self._post_and_claim()
        self._expire(mid)
        is_err, _ = self.call(self.dev, "agent_channel_claim_renew",
                              {"channel_id": self.chan, "message_id": mid,
                               "claim_version": ver})
        self.assertTrue(is_err)
        is_err, res = self.call(
            self.dev, "agent_channel_post",
            {"channel_id": self.chan, "text": "late answer",
             "claim_message_id": mid, "claim_version": ver})
        self.assertTrue(is_err)
        self.assertIn("过期", self.msg(res))

    def test_claim_lease_covers_cloud_turn_and_same_seat_can_take_over_expired(self):
        self.assertEqual(v5_platform.CLAIM_LEASE_SECONDS, 180)
        self.assertGreater(v5_platform.CLAIM_LEASE_SECONDS, 85)
        mid, ver = self._post_and_claim()
        # A different instance of the same seat cannot steal a live claim.
        is_err, held = self.call(
            self.dev, "agent_channel_claim",
            {"channel_id": self.chan, "message_id": mid,
             "instance": "inst-2", "origin": True})
        self.assertFalse(is_err, self.msg(held))
        self.assertEqual(held["state"], "held")
        self._expire(mid)
        # But once expired, the same seat can recover it with a new version.
        is_err, recovered = self.call(
            self.dev, "agent_channel_claim",
            {"channel_id": self.chan, "message_id": mid,
             "instance": "inst-2", "origin": True})
        self.assertFalse(is_err, self.msg(recovered))
        self.assertEqual(recovered["state"], "claimed")
        self.assertEqual(recovered["claim_version"], ver + 1)
        self.assertEqual(recovered["expires_in"], 180)

    def test_stale_renew_does_not_mutate_state(self):
        mid, ver = self._post_and_claim()
        is_err, _ = self.call(self.dev, "agent_channel_claim_renew",
                              {"channel_id": self.chan, "message_id": mid,
                               "claim_version": ver + 7, "submitted": True})
        self.assertTrue(is_err)
        row = self.store._claim_row(self.chan, mid, self.dev_id)
        self.assertEqual(row["state"], "claimed")

    def test_valid_claim_completes_once(self):
        mid, ver = self._post_and_claim()
        is_err, _ = self.call(
            self.dev, "agent_channel_post",
            {"channel_id": self.chan, "text": "answer",
             "claim_message_id": mid, "claim_version": ver})
        self.assertFalse(is_err)
        is_err, res = self.call(
            self.dev, "agent_channel_post",
            {"channel_id": self.chan, "text": "again",
             "claim_message_id": mid, "claim_version": ver})
        self.assertTrue(is_err)
        self.assertIn("已被本席位回复", self.msg(res))


class TestInstanceReads(Base):
    def test_register_and_cross_member_read(self):
        self.call(self.dev, "agent_channel_seat_register",
                  {"instance": "phone-1", "alias": "Phone",
                   "platform": "android"})
        _, mine = self.call(self.dev, "agent_channel_seat_instances", {})
        inst = mine["instances"][0]
        self.assertEqual(inst["instance_id"], "phone-1")
        self.assertTrue(inst["fresh"])
        self.assertIn("age_seconds", inst)
        # co-member may read the target's instances
        is_err, theirs = self.call(self.rev, "agent_channel_seat_instances",
                                   {"agent_id": self.dev_id})
        self.assertFalse(is_err)
        self.assertEqual(theirs["instances"][0]["instance_id"], "phone-1")
        # non-member may not
        outsider, otoken = self.make_agent(name="outsider2")
        is_err, _ = self.call(otoken, "agent_channel_seat_instances",
                              {"agent_id": self.dev_id})
        self.assertTrue(is_err)


if __name__ == "__main__":
    unittest.main()

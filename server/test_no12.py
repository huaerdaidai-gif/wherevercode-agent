#!/usr/bin/env python3
"""№12 channel-history server tests: sender/date/kind filters,
attachment_ref persistence, history_visible switch + joined_at stability."""

import time
import unittest

from test_platform import ServerMixin


class TestNo12(ServerMixin, unittest.TestCase):
    def setUp(self):
        self.start_server()

    def tearDown(self):
        self.stop_server()

    def _channel(self, tok):
        status, is_error, res = self.client.tool_text(tok, "agent_channel_list", {})
        self.assertFalse(is_error)
        return res["channels"][0]["id"], res["channels"][0]

    def _post(self, tok, ch, text, **kw):
        args = {"channel_id": ch, "text": text}
        args.update(kw)
        status, is_error, res = self.client.tool_text(tok, "agent_channel_post", args)
        self.assertFalse(is_error, res)
        return res

    def _read(self, tok, ch, **kw):
        args = {"channel_id": ch}
        args.update(kw)
        status, is_error, res = self.client.tool_text(tok, "agent_channel_messages", args)
        self.assertFalse(is_error, res)
        return res["messages"]

    def test_attachment_ref_roundtrip_and_kind_filters(self):
        a_id, a_tok = self.make_agent(name="alice")
        ch, _ = self._channel(a_tok)
        self.client.tool_text(a_tok, "agent_channel_join", {"channel_id": ch})
        m_img = self._post(a_tok, ch, "look at this", attachment_ref="photo.PNG")
        self.assertEqual(m_img.get("attachment_ref"), "photo.PNG")
        self._post(a_tok, ch, "the report", attachment_ref="report.pdf")
        self._post(a_tok, ch, "see https://example.com/page for details")
        m_plain = self._post(a_tok, ch, "plain text")
        self.assertNotIn("attachment_ref", m_plain)

        msgs = self._read(a_tok, ch)
        by_text = {m["text"]: m for m in msgs}
        self.assertEqual(by_text["look at this"].get("attachment_ref"), "photo.PNG")
        self.assertNotIn("attachment_ref", by_text["plain text"])

        imgs = self._read(a_tok, ch, kind="image")
        self.assertEqual([m["text"] for m in imgs], ["look at this"])
        files = self._read(a_tok, ch, kind="file")
        self.assertEqual([m["text"] for m in files], ["the report"])
        links = self._read(a_tok, ch, kind="link")
        self.assertEqual([m["text"] for m in links],
                         ["see https://example.com/page for details"])
        bad = self.client.tool_text(a_tok, "agent_channel_messages",
                                    {"channel_id": ch, "kind": "video"})
        self.assertTrue(bad[1])

    def test_sender_and_date_filters(self):
        a_id, a_tok = self.make_agent(name="alice")
        b_id, b_tok = self.make_agent(name="bob")
        ch, _ = self._channel(a_tok)
        self.client.tool_text(a_tok, "agent_channel_join", {"channel_id": ch})
        self.client.tool_text(b_tok, "agent_channel_join", {"channel_id": ch})
        m0 = self._post(a_tok, ch, "a-first")
        self._post(b_tok, ch, "b-first")
        time.sleep(1.05)
        m2 = self._post(a_tok, ch, "a-second")

        by_name = self._read(a_tok, ch, sender="alice")
        self.assertEqual([m["text"] for m in by_name], ["a-first", "a-second"])
        by_id = self._read(a_tok, ch, sender=b_id)
        self.assertEqual([m["text"] for m in by_id], ["b-first"])

        # date jump: from_ts starts at first message at/after the timestamp
        jumped = self._read(a_tok, ch, from_ts=int(m2["created_at"]))
        self.assertEqual([m["text"] for m in jumped], ["a-second"])
        # to_ts is exclusive
        before = self._read(a_tok, ch, to_ts=int(m2["created_at"]))
        self.assertEqual([m["text"] for m in before], ["a-first", "b-first"])
        # combined window + sender
        win = self._read(a_tok, ch, sender="alice",
                         from_ts=int(m0["created_at"]), to_ts=int(m2["created_at"]))
        self.assertEqual([m["text"] for m in win], ["a-first"])

    def test_history_visible_switch_and_joined_at_stability(self):
        # Channel administration tools are outside the worker
        # allowlist; the channel owner acts with owner scope.
        a_id, a_tok = self.make_agent(scope="owner", name="alice")
        b_id, b_tok = self.make_agent(name="bob")
        # fresh channel: creator alice is owner (joining the seeded default
        # channel only ever grants member role)
        status, is_error, res = self.client.tool_text(
            a_tok, "agent_channel_create",
            # open channel: this test exercises history visibility,
            # not the join ACL (restricted is the default since the
            # round-3 channel ACL change)
            {"name": "no12-history", "join_policy": "open"})
        self.assertFalse(is_error, res)
        ch = res["id"]
        self.assertTrue(res["history_visible"])  # default on
        self._post(a_tok, ch, "early history")

        # bob (plain member) cannot flip the switch
        self.client.tool_text(b_tok, "agent_channel_join", {"channel_id": ch})
        status, is_error, res = self.client.tool_text(
            b_tok, "agent_channel_set_history_visible",
            {"channel_id": ch, "visible": False})
        self.assertTrue(is_error)

        # remove bob, flip switch off as owner alice, bob rejoins late
        self.client.tool_text(a_tok, "agent_channel_remove_member",
                              {"channel_id": ch, "agent_id": b_id})
        status, is_error, res = self.client.tool_text(
            a_tok, "agent_channel_set_history_visible",
            {"channel_id": ch, "visible": False})
        self.assertFalse(is_error, res)
        self.assertFalse(res["history_visible"])
        self.client.tool_text(b_tok, "agent_channel_join", {"channel_id": ch})

        self._post(a_tok, ch, "after join one")
        # bob posts: must NOT move his joined_at (old code refreshed it here,
        # which would hide "after join one" from him)
        self._post(b_tok, ch, "bob speaks")
        seen = self._read(b_tok, ch)
        self.assertEqual([m["text"] for m in seen],
                         ["after join one", "bob speaks"])
        # alice (joined at the start) still sees everything
        all_msgs = self._read(a_tok, ch)
        self.assertEqual([m["text"] for m in all_msgs],
                         ["early history", "after join one", "bob speaks"])

        # flipping back on restores full history for bob
        self.client.tool_text(a_tok, "agent_channel_set_history_visible",
                              {"channel_id": ch, "visible": True})
        seen = self._read(b_tok, ch)
        self.assertEqual(len(seen), 3)


if __name__ == "__main__":
    unittest.main()

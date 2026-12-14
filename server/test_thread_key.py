import os
import tempfile
import unittest

import platform as vp


class ThreadKeyTests(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.store = vp.Store(os.path.join(self.tmp.name, "v5.db"))
        self.store.create_agent("app", "App", "owner-cred",
                                ["agent", "owner"], [])
        self.store.create_agent("gpt-web", "GPT", "seat-cred",
                                ["agent"], ["review"])
        self.channel = self.store.create_channel("app", "App", "WhereverCode", "open")

    def tearDown(self):
        self.store.close()
        self.tmp.cleanup()

    def test_thread_key_round_trip_and_omitted_when_absent(self):
        cid = self.channel["id"]
        posted = self.store.post_message(
            "app", "App", cid, "在吗",
            thread_key="app-conversation:conv-1")
        self.assertEqual(posted["thread_key"], "app-conversation:conv-1")
        reply = self.store.post_message(
            "gpt-web", "GPT", cid, "在", reply_to=posted["id"],
            thread_key="app-conversation:conv-1")
        self.assertEqual(reply["thread_key"], "app-conversation:conv-1")
        plain = self.store.post_message("app", "App", cid, "普通消息")
        self.assertNotIn("thread_key", plain)
        listed = self.store.list_messages("app", cid, limit=10)
        by_id = {m["id"]: m for m in listed}
        self.assertEqual(by_id[posted["id"]]["thread_key"],
                         "app-conversation:conv-1")
        self.assertEqual(by_id[reply["id"]]["thread_key"],
                         "app-conversation:conv-1")
        self.assertNotIn("thread_key", by_id[plain["id"]])

    def test_thread_key_validation_and_idempotency_scope(self):
        cid = self.channel["id"]
        with self.assertRaises(vp.PlatformError):
            self.store.post_message("app", "App", cid, "x",
                                    thread_key="k" * 201)
        with self.assertRaises(vp.PlatformError):
            self.store.post_message("app", "App", cid, "x", thread_key=123)
        first = self.store.post_message(
            "app", "App", cid, "同一条", idempotency_key="idem-1",
            thread_key="app-conversation:conv-1")
        again = self.store.post_message(
            "app", "App", cid, "同一条", idempotency_key="idem-1",
            thread_key="app-conversation:conv-1")
        self.assertEqual(first["id"], again["id"])
        with self.assertRaises(vp.PlatformError):
            self.store.post_message(
                "app", "App", cid, "同一条", idempotency_key="idem-1",
                thread_key="app-conversation:conv-2")


if __name__ == "__main__":
    unittest.main()

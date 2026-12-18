"""326: claim reply post must complete only for the holding
instance, never fake-complete without a claim row, and a
duplicate callback (same idempotency key) must not re-post."""
import os
import tempfile
import unittest

import platform as vp


class ClaimPostInstanceTests(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.store = vp.Store(os.path.join(self.tmp.name, "v5.db"))
        self.store.create_agent("app", "App", "owner-cred",
                                ["agent", "owner"], [])
        self.channel = self.store.create_channel(
            "app", "App", "WhereverCode", "open")
        self.store.upsert_web_seat_site("app", {
            "entry_url": "https://chatgpt.com/",
            "duty_role": "review"}, channel_ids=[self.channel["id"]])
        self.store.seat_register(
            "gpt-web", "gpt-web-cb42", alias="Android", platform="android",
            healthy=True, accepting=True)
        self.store.seat_register(
            "gpt-web", "gpt-web-other", alias="Other", platform="ios",
            healthy=True, accepting=True)
        self.store.set_active_instance("gpt-web", "gpt-web-cb42", "app")
        self.msg = self.store.post_message(
            "app", "App", self.channel["id"], "@ChatGPT 在吗")

    def tearDown(self):
        self.store.close()
        self.tmp.cleanup()

    def claim(self):
        claim = self.store.claim_message(
            "gpt-web", self.channel["id"], self.msg["id"],
            instance="gpt-web-cb42", origin=True)
        self.assertEqual(claim["state"], "claimed")
        return claim

    def test_post_without_claim_row_is_rejected_not_completed(self):
        with self.assertRaises(vp.PlatformError):
            self.store.post_message(
                "gpt-web", "ChatGPT", self.channel["id"], "在，我在。",
                reply_to=self.msg["id"],
                claim_message_id=self.msg["id"], claim_version=1,
                instance="gpt-web-cb42")

    def test_post_from_wrong_instance_rejected_claim_stays_open(self):
        claim = self.claim()
        with self.assertRaises(vp.PlatformError):
            self.store.post_message(
                "gpt-web", "ChatGPT", self.channel["id"], "在，我在。",
                reply_to=self.msg["id"],
                claim_message_id=self.msg["id"],
                claim_version=claim["claim_version"],
                instance="gpt-web-other")
        row = self.store._claim_row(
            self.channel["id"], self.msg["id"], "gpt-web")
        self.assertEqual(row["state"], "claimed")

    def test_holder_post_completes_and_duplicate_callback_dedupes(self):
        claim = self.claim()
        self.store.renew_claim(
            "gpt-web", self.channel["id"], self.msg["id"],
            claim["claim_version"], submitted=True)
        first = self.store.post_message(
            "gpt-web", "ChatGPT", self.channel["id"], "在，我在。",
            reply_to=self.msg["id"],
            claim_message_id=self.msg["id"],
            claim_version=claim["claim_version"],
            instance="gpt-web-cb42",
            idempotency_key="webseat-gpt-web-cb42-%s-0" % self.msg["id"])
        row = self.store._claim_row(
            self.channel["id"], self.msg["id"], "gpt-web")
        self.assertEqual(row["state"], "completed")
        # Duplicate callback, same key/content: original returned,
        # no second message, claim stays completed.
        again = self.store.post_message(
            "gpt-web", "ChatGPT", self.channel["id"], "在，我在。",
            reply_to=self.msg["id"],
            claim_message_id=self.msg["id"],
            claim_version=claim["claim_version"],
            instance="gpt-web-cb42",
            idempotency_key="webseat-gpt-web-cb42-%s-0" % self.msg["id"])
        self.assertEqual(again["id"], first["id"])
        count = self.store._conn.execute(
            "SELECT COUNT(*) AS n FROM messages WHERE channel_id=?",
            (self.channel["id"],)).fetchone()["n"]
        self.assertEqual(count, 2)


if __name__ == "__main__":
    unittest.main()

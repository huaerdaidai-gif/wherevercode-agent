import json
import tempfile
import unittest
from pathlib import Path

from agy_bridge import BridgeError, load_cursor, process_batch, run, save_cursor


class FakeMCP:
    def __init__(self, inbox, tasks, fail_claim=False):
        self.inbox = inbox
        self.tasks = tasks
        self.fail_claim = fail_claim
        self.calls = []

    def call_tool(self, name, arguments):
        self.calls.append((name, arguments))
        if name == "inbox_poll":
            return self.inbox
        if name == "list_my_tasks":
            return {"tasks": self.tasks}
        if name == "claim_task":
            if self.fail_claim:
                raise BridgeError("claim failed")
            return {"task": {"state": "claimed"}, "execution_nonce": "must-not-be-logged"}
        raise AssertionError(f"unexpected tool: {name}")


class AgyBridgeTests(unittest.TestCase):
    def test_dispatch_event_lists_then_claims_assigned_work(self):
        task_id = "work-123"
        event = {"seq": 41, "task_id": task_id, "kind": "created"}
        client = FakeMCP(
            {"events": [event], "next_cursor": 41},
            [{"task_id": task_id, "kind": "work", "state": "queued", "version": 3,
              "public_pool": False}],
        )

        cursor, claimed = process_batch(client, 40, wait_seconds=10)

        self.assertEqual(cursor, 41)
        self.assertEqual(claimed, [task_id])
        self.assertEqual([call[0] for call in client.calls], ["inbox_poll", "list_my_tasks", "claim_task"])
        claim_args = client.calls[-1][1]
        self.assertEqual(claim_args["task_id"], task_id)
        self.assertEqual(claim_args["expected_version"], 3)
        import hashlib
        self.assertEqual(claim_args["attempt_id"], "hand-41-" + hashlib.sha256(task_id.encode()).hexdigest()[:12])

    def test_channel_mentions_and_public_pool_are_not_claimed(self):
        client = FakeMCP(
            {"events": [
                {"seq": 7, "task_id": "mention-only", "kind": "mention"},
                {"seq": 8, "task_id": "pool-task", "kind": "created"},
            ], "next_cursor": 8},
            [{"task_id": "pool-task", "kind": "work", "state": "queued", "public_pool": True}],
        )

        cursor, claimed = process_batch(client, 6)

        self.assertEqual(cursor, 8)
        self.assertEqual(claimed, [])
        self.assertNotIn("claim_task", [call[0] for call in client.calls])

    def test_active_task_holds_cursor_until_seat_is_free(self):
        task_id = "new-work"
        client = FakeMCP(
            {"events": [{"seq": 12, "task_id": task_id, "kind": "assigned"}], "next_cursor": 12},
            [
                {"task_id": "already-running", "kind": "work", "state": "claimed"},
                {"task_id": task_id, "kind": "work", "state": "queued", "public_pool": False},
            ],
        )

        cursor, claimed = process_batch(client, 11)

        self.assertEqual(cursor, 11)
        self.assertEqual(claimed, [])
        self.assertNotIn("claim_task", [call[0] for call in client.calls])

    def test_only_one_task_is_claimed_per_inbox_page(self):
        tasks = [
            {"task_id": task_id, "kind": "work", "state": "queued", "public_pool": False}
            for task_id in ("first", "second")
        ]
        client = FakeMCP(
            {"events": [
                {"seq": 20, "task_id": "first", "kind": "created"},
                {"seq": 21, "task_id": "second", "kind": "assigned"},
            ], "next_cursor": 21},
            tasks,
        )

        cursor, claimed = process_batch(client, 19)

        self.assertEqual(cursor, 19)
        self.assertEqual(claimed, ["first"])
        self.assertEqual(sum(name == "claim_task" for name, _ in client.calls), 1)

    def test_failed_claim_does_not_advance_cursor(self):
        client = FakeMCP(
            {"events": [{"seq": 5, "task_id": "task", "kind": "dispatch"}], "next_cursor": 5},
            [{"task_id": "task", "kind": "work", "state": "queued", "public_pool": False}],
            fail_claim=True,
        )
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp) / "cursor.json"
            save_cursor(path, 4)
            with self.assertRaises(BridgeError):
                run(client, path, wait_seconds=0, once=True)
            self.assertEqual(load_cursor(path), 4)

    def test_cursor_file_contains_only_cursor_and_is_readable(self):
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp) / "state" / "cursor.json"
            save_cursor(path, 23)
            self.assertEqual(load_cursor(path), 23)
            self.assertEqual(json.loads(path.read_text(encoding="utf-8")), {"cursor": 23})

    def test_invalid_cursor_is_rejected(self):
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp) / "cursor.json"
            path.write_text('{"cursor": -1}', encoding="utf-8")
            with self.assertRaises(BridgeError):
                load_cursor(path)


if __name__ == "__main__":
    unittest.main()

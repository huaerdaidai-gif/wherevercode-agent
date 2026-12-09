import json
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

from worktree_manager import WorktreeError, WorktreeManager


class WorktreeManagerTests(unittest.TestCase):
    def test_create_is_idempotent_and_persists_status(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp) / "worktrees"
            repo = Path(tmp) / "repo"
            repo.mkdir()
            manager = WorktreeManager(root)
            with patch.object(manager, "_run", return_value="repo") as run:
                first = manager.create("task-1", repo, branch="feat/task-1")
                second = manager.create("task-1", repo, branch="feat/task-1")
            self.assertEqual(first, second)
            self.assertEqual(run.call_count, 2)  # rev-parse + worktree add
            self.assertEqual(manager.status("task-1")[0]["state"], "active")
            restored = WorktreeManager(root)
            self.assertEqual(restored.get("task-1"), first)

    def test_cleanup_delete_and_retain(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp) / "worktrees"
            repo = Path(tmp) / "repo"
            repo.mkdir()
            manager = WorktreeManager(root)
            with patch.object(manager, "_run", return_value="repo"):
                manager.create("delete-me", repo, branch="feat/delete-me")
                manager.create("keep-me", repo, branch="feat/keep-me", cleanup_policy="retain")
            with patch.object(manager, "_run", return_value="") as run:
                self.assertEqual(manager.cleanup("delete-me").state, "cleaned")
                self.assertEqual(manager.cleanup("keep-me").state, "retained")
            self.assertEqual(run.call_count, 1)

    def test_rejects_unsafe_identifiers_and_protected_branches(self):
        with tempfile.TemporaryDirectory() as tmp:
            manager = WorktreeManager(Path(tmp) / "worktrees")
            with self.assertRaises(WorktreeError):
                manager.create("../escape", tmp, branch="feat/x")
            with self.assertRaises(WorktreeError):
                manager.create("safe", tmp, branch="main")

    def test_failed_create_is_visible(self):
        with tempfile.TemporaryDirectory() as tmp:
            manager = WorktreeManager(Path(tmp) / "worktrees")
            with patch.object(manager, "_run", side_effect=["repo", WorktreeError("collision")]):
                with self.assertRaises(WorktreeError):
                    manager.create("collision", tmp, branch="feat/collision")
            raw = json.loads((Path(tmp) / "worktrees" / "worktrees.json").read_text())
            self.assertEqual(raw["records"][0]["state"], "failed")


if __name__ == "__main__":
    unittest.main()

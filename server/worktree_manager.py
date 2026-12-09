"""Task-scoped git worktree lifecycle management.

The manager is deliberately independent of a repository layout or UI.  A task
gets one worktree, identified by its task id, and all mutations are serialized
and persisted so a server restart cannot silently reuse another task's folder.
"""
from __future__ import annotations

from dataclasses import asdict, dataclass
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import threading
import time
from typing import Any


_TASK_ID = re.compile(r"^[A-Za-z0-9][A-Za-z0-9._-]{0,119}$")
_BRANCH = re.compile(r"^[A-Za-z0-9][A-Za-z0-9._/-]{0,199}$")


class WorktreeError(RuntimeError):
    """A safe, user-facing worktree lifecycle error."""


@dataclass(frozen=True)
class WorktreeRecord:
    task_id: str
    repository: str
    path: str
    branch: str
    base_ref: str
    state: str  # active, cleaned, retained, failed
    cleanup_policy: str  # delete, retain
    created_at: float
    updated_at: float
    last_error: str | None = None


class WorktreeManager:
    """Create and clean task worktrees without sharing mutable checkout state.

    ``root`` is a directory owned by the Hand installation.  Worktrees are
    created as ``root/<task_id>`` and never inside the source checkout.  The
    JSON state file is written atomically after every transition.
    """

    def __init__(self, root: str | os.PathLike[str], state_file: str | os.PathLike[str] | None = None):
        self.root = Path(root).expanduser().resolve()
        self.root.mkdir(parents=True, exist_ok=True)
        self.state_file = Path(state_file or self.root / "worktrees.json").expanduser().resolve()
        self._lock = threading.RLock()
        self._records: dict[str, WorktreeRecord] = {}
        self._load()

    @staticmethod
    def _check_task_id(task_id: str) -> None:
        if not isinstance(task_id, str) or not _TASK_ID.fullmatch(task_id):
            raise WorktreeError("invalid task id")

    @staticmethod
    def _check_ref(value: str, label: str) -> None:
        if not isinstance(value, str) or not value or value.startswith("-") or "\x00" in value:
            raise WorktreeError(f"invalid {label}")

    @staticmethod
    def _check_branch(branch: str) -> None:
        if not isinstance(branch, str) or not _BRANCH.fullmatch(branch) or branch in {"main", "master"}:
            raise WorktreeError("invalid or protected branch")
        if ".." in branch or branch.endswith("/") or branch.startswith("/"):
            raise WorktreeError("invalid branch")

    def _load(self) -> None:
        try:
            data = json.loads(self.state_file.read_text(encoding="utf-8"))
        except FileNotFoundError:
            return
        except (OSError, ValueError) as exc:
            raise WorktreeError(f"cannot read worktree state: {exc}") from exc
        for raw in data.get("records", []):
            record = WorktreeRecord(**raw)
            if Path(record.path).parent == self.root:
                self._records[record.task_id] = record

    def _save(self) -> None:
        payload = {"version": 1, "records": [asdict(r) for r in self._records.values()]}
        tmp = self.state_file.with_suffix(self.state_file.suffix + ".tmp")
        tmp.write_text(json.dumps(payload, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
        os.replace(tmp, self.state_file)

    @staticmethod
    def _run(repo: Path, *args: str) -> str:
        try:
            proc = subprocess.run(
                ["git", "-C", str(repo), *args], text=True, stdout=subprocess.PIPE,
                stderr=subprocess.PIPE, check=False, timeout=120,
            )
        except (OSError, subprocess.TimeoutExpired) as exc:
            raise WorktreeError(f"git command failed: {exc}") from exc
        if proc.returncode:
            raise WorktreeError(proc.stderr.strip() or "git command failed")
        return proc.stdout.strip()

    def create(self, task_id: str, repository: str | os.PathLike[str], *, base_ref: str = "HEAD",
               branch: str | None = None, cleanup_policy: str = "delete") -> WorktreeRecord:
        self._check_task_id(task_id)
        repo = Path(repository).expanduser().resolve()
        self._check_ref(str(repo), "repository")
        self._check_ref(base_ref, "base ref")
        branch = branch or f"task/{task_id}"
        self._check_branch(branch)
        if cleanup_policy not in {"delete", "retain"}:
            raise WorktreeError("cleanup policy must be delete or retain")
        path = (self.root / task_id).resolve()
        if path.parent != self.root:
            raise WorktreeError("worktree path escapes root")
        with self._lock:
            existing = self._records.get(task_id)
            if existing and existing.state == "active":
                if existing.repository == str(repo) and existing.branch == branch:
                    return existing
                raise WorktreeError("task already has an active worktree")
            self._run(repo, "rev-parse", "--show-toplevel")
            try:
                self._run(repo, "worktree", "add", "-b", branch, str(path), base_ref)
            except WorktreeError as exc:
                now = time.time()
                self._records[task_id] = WorktreeRecord(task_id, str(repo), str(path), branch, base_ref,
                                                        "failed", cleanup_policy, now, now, str(exc))
                self._save()
                raise
            now = time.time()
            record = WorktreeRecord(task_id, str(repo), str(path), branch, base_ref, "active",
                                    cleanup_policy, now, now)
            self._records[task_id] = record
            self._save()
            return record

    def status(self, task_id: str | None = None) -> list[dict[str, Any]]:
        with self._lock:
            records = list(self._records.values()) if task_id is None else [self._records[task_id]] if task_id in self._records else []
            return [asdict(record) for record in records]

    def cleanup(self, task_id: str, *, retain: bool | None = None) -> WorktreeRecord:
        self._check_task_id(task_id)
        with self._lock:
            record = self._records.get(task_id)
            if record is None:
                raise WorktreeError("unknown task")
            should_retain = record.cleanup_policy == "retain" if retain is None else retain
            if record.state not in {"active", "failed"}:
                return record
            if should_retain:
                updated = WorktreeRecord(**{**asdict(record), "state": "retained", "updated_at": time.time()})
            else:
                try:
                    self._run(Path(record.repository), "worktree", "remove", "--force", record.path)
                except WorktreeError:
                    # A partially-created directory must not poison future tasks.
                    shutil.rmtree(record.path, ignore_errors=True)
                updated = WorktreeRecord(**{**asdict(record), "state": "cleaned", "updated_at": time.time()})
            self._records[task_id] = updated
            self._save()
            return updated

    def get(self, task_id: str) -> WorktreeRecord | None:
        with self._lock:
            return self._records.get(task_id)

# Task worktree isolation

Hand creates one git worktree per task instead of allowing concurrent tasks to
share a checkout. `server/worktree_manager.py` owns the lifecycle and persists
metadata in an atomic JSON state file. The task id is the only identity used to
address a worktree; paths are rooted under the Hand-managed worktree directory.

Creation is idempotent for the same active task and rejects a conflicting
repository or branch. Branches are required to be non-protected and are checked
before invoking git. On completion the default `delete` policy removes the
worktree with `git worktree remove --force`; `retain` changes the state to
`retained` for inspection. `status()` returns stable JSON-ready records for a
client task detail screen, including state, branch, base ref, path, and cleanup
policy. Failed creation is persisted as `failed` so the App can show the actual
failure rather than presenting a phantom running task.

The manager is intentionally repository-agnostic. A protocol/API adapter can
expose `create`, `status`, and `cleanup` to Android and iOS without embedding
project-specific paths or assumptions in either client.

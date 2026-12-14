# Hand / AGY dispatch bridge

This small Python bridge consumes formal WhereverCode task-inbox events and claims a directly assigned queued work item as soon as its dispatch event appears. It does not read or poll channel mentions. It uses `inbox_poll` as a long poll, cross-checks the event against `list_my_tasks`, and invokes `claim_task` with a stable idempotency key. Public-pool tasks and review tasks are ignored. If the seat already has active work, the inbox cursor is deliberately held so the dispatch can be retried after the existing task is completed or released.

The bridge only claims work; it does not execute tasks, report progress, submit results, deploy, or persist execution credentials. The cursor file contains only an integer and is written atomically with owner-only permissions. TLS certificate verification is enabled by Python's default SSL context.

## Run on Android / Termux

Use Python 3 (standard library only). Set `MCP_URL` to the authorized WhereverCode MCP endpoint and provide `EXECUTOR_TOKEN` through a private environment/secret manager; do not put credentials in this repository, command arguments, logs, or the cursor file.

```sh
python hand/agy_bridge.py
```

The bridge defaults to a 25-second inbox long poll and stores its cursor at `~/.local/state/hand/agy-bridge.json`. For a one-shot poll, use `--once`; use `--cursor-file PATH` to select a different state file. `--wait-seconds` accepts 0–60 seconds.

The MCP identity is derived from the credential. `list_my_tasks` is the eligibility authority, and the bridge only claims a queued, directly assigned `work` task (not a public-pool task). A successful claim is printed by task ID only; its execution nonce is not displayed or saved.

## Tests

From the repository root:

```sh
python -m unittest discover -s hand -p 'test_*.py' -v
```

Tests use a fake MCP client and make no network calls or real task changes.

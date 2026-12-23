"""Safe, offline-first maintenance helpers for stale tasks and seat aliases.

This module deliberately does not register an MCP tool or touch production data.
Callers must inspect the dry-run plan and explicitly pass ``apply=True`` for
identity convergence.  Every applied run has an inverse journal so rollback is
possible without guessing which rows were changed.
"""
from __future__ import annotations

import json
import argparse
import os
import time
import uuid
from dataclasses import dataclass, asdict
from typing import Any, Mapping

# A queued review is a short-lived human handoff; a queued work item can wait
# for a normal planning cycle.  These are policy thresholds, not auto-close
# timers.
REVIEW_PROMPT_AFTER = 4 * 3600
REVIEW_REASSIGN_AFTER = 24 * 3600
REVIEW_CLOSE_CANDIDATE_AFTER = 72 * 3600
WORK_PROMPT_AFTER = 48 * 3600
WORK_REASSIGN_AFTER = 72 * 3600
WORK_CLOSE_CANDIDATE_AFTER = 7 * 24 * 3600

ACTIVE_STATES = frozenset({
    "dispatched", "claimed", "submitted", "reviewing", "needs_decision",
})
TERMINAL_STATES = frozenset({"done", "cancelled"})

# Identities that must never be converged away (or used as a convergence
# target) by an arbitrary mapping: the owner/app seat, the coordinator
# (chair) seat, the local-app test seat and the deleted grok-chat seat.
# ``local-app`` is an alias of the owner/app chair seat; refusing to map it
# here protects that seat instead of disabling it as a side effect.
PROTECTED_IDENTITIES = frozenset({
    "owner", "app", "funk", "muse", "local-app", "grok-chat",
})

# Watchdog reassignment must never land on these seats either.  This module
# only provides the candidate filter; the production watchdog path is wired
# separately (see filter_watchdog_candidates) and is NOT claimed as done here.
WATCHDOG_EXCLUDED_IDENTITIES = PROTECTED_IDENTITIES

DEFAULT_ALIAS_MAP = {
    "gpt-web": "chatgpt",
    "gemini-web": "gemini",
    "gemini-chat": "gemini",
    "claude-web": "claude",
    "claude-chat": "claude",
    "Claude": "claude",
    "doubao-web": "doubao",
}


@dataclass(frozen=True)
class StaleTaskDecision:
    task_id: str
    kind: str
    state: str
    age_seconds: float
    action: str
    reason: str


def classify_queued_task(row: Mapping[str, Any], *, now: float | None = None) -> StaleTaskDecision:
    """Classify one queued task without writing anything.

    ``prompt`` and ``reassign`` are recommendations. ``close_candidate`` is
    never an automatic close: an owner/coordinator must make the final call
    through the normal version-fenced task API.
    """
    now = time.time() if now is None else float(now)
    state = str(row.get("state") or "")
    created = row.get("created_at")
    updated = row.get("updated_at")
    stamp = updated if isinstance(updated, (int, float)) else created
    age = max(0.0, now - float(stamp or now))
    task_id = str(row.get("task_id") or "")
    kind = str(row.get("kind") or "work")
    if state != "queued" or stamp is None:
        return StaleTaskDecision(task_id, kind, state, age, "ignore", "not_queued")
    if kind == "review":
        if age >= REVIEW_CLOSE_CANDIDATE_AFTER:
            action, reason = "close_candidate", "review_queued_over_72h"
        elif age >= REVIEW_REASSIGN_AFTER:
            action, reason = "reassign", "review_queued_over_24h"
        elif age >= REVIEW_PROMPT_AFTER:
            action, reason = "prompt", "review_queued_over_4h"
        else:
            action, reason = "ignore", "review_within_grace"
    else:
        if age >= WORK_CLOSE_CANDIDATE_AFTER:
            action, reason = "close_candidate", "work_queued_over_7d"
        elif age >= WORK_REASSIGN_AFTER:
            action, reason = "reassign", "work_queued_over_72h"
        elif age >= WORK_PROMPT_AFTER:
            action, reason = "prompt", "work_queued_over_48h"
        else:
            action, reason = "ignore", "work_within_grace"
    return StaleTaskDecision(task_id, kind, state, age, action, reason)


def stale_task_plan(store: Any, *, now: float | None = None) -> dict[str, Any]:
    """Return a bounded, read-only plan for queued tasks."""
    now = time.time() if now is None else float(now)
    rows = store._conn.execute(
        "SELECT * FROM tasks WHERE state='queued' ORDER BY created_at, task_id"
    ).fetchall()
    decisions = [classify_queued_task(dict(row), now=now) for row in rows]
    return {
        "dry_run": True,
        "policy": {
            "review_prompt_after_seconds": REVIEW_PROMPT_AFTER,
            "review_reassign_after_seconds": REVIEW_REASSIGN_AFTER,
            "review_close_candidate_after_seconds": REVIEW_CLOSE_CANDIDATE_AFTER,
            "work_prompt_after_seconds": WORK_PROMPT_AFTER,
            "work_reassign_after_seconds": WORK_REASSIGN_AFTER,
            "work_close_candidate_after_seconds": WORK_CLOSE_CANDIDATE_AFTER,
        },
        "decisions": [asdict(item) for item in decisions if item.action != "ignore"],
        "ignored_count": sum(item.action == "ignore" for item in decisions),
    }


_SCHEMA = """
CREATE TABLE IF NOT EXISTS alias_convergence_runs (
  run_id TEXT PRIMARY KEY, created_at REAL NOT NULL, actor TEXT NOT NULL,
  mapping_json TEXT NOT NULL, applied INTEGER NOT NULL DEFAULT 0,
  rolled_back_at REAL);
CREATE TABLE IF NOT EXISTS alias_convergence_backup (
  run_id TEXT NOT NULL, table_name TEXT NOT NULL, row_key TEXT NOT NULL,
  column_name TEXT NOT NULL, old_value TEXT,
  PRIMARY KEY (run_id, table_name, row_key, column_name));
"""


def _active_task(store: Any, old_id: str):
    return store._conn.execute(
        "SELECT task_id,state FROM tasks WHERE state NOT IN ('queued','blocked','done','cancelled')"
        " AND (assignee_id=? OR reviewer_id=? OR assigned_reviewer_id=?"
        " OR claimed_by_id=? OR reserved_for_id=?)"
        " ORDER BY created_at LIMIT 1", (old_id,) * 5).fetchone()


def _agent_row(store: Any, agent_id: str):
    return store._conn.execute(
        "SELECT id,enabled,scopes,roles,deleted_at FROM agents WHERE id=?",
        (agent_id,)).fetchone()


def _is_protected(agent_id: str, row: Any) -> bool:
    if agent_id in PROTECTED_IDENTITIES:
        return True
    if row is not None:
        scopes = {part.strip() for part in str(row["scopes"] or "").split(",")}
        if scopes & {"owner", "coordinator"}:
            return True
    return False


def _is_test_seat(agent_id: str) -> bool:
    return (agent_id == "local-app" or agent_id.startswith("test-")
            or agent_id.endswith("-test") or "-test-" in agent_id)


def filter_watchdog_candidates(store: Any, candidate_ids, *, kind: str = "work") -> dict[str, Any]:
    """Hard-filter watchdog reassignment candidates (candidate layer only).

    Excludes owner/app and coordinator seats, test seats, deleted/disabled
    seats, and review-only seats for ``kind="work"``.  This is the parsing
    layer the watchdog must call before reassigning; wiring it into the
    production watchdog path is a separate follow-up task (watchdog
    candidate exclusion), so this helper alone does not claim the live
    watchdog already enforces it.  No candidate is silently substituted:
    when every candidate is excluded the caller must keep the task queued
    and escalate instead of reassigning to an excluded seat.
    """
    eligible, excluded = [], []
    for candidate_id in candidate_ids:
        row = _agent_row(store, candidate_id)
        if candidate_id in WATCHDOG_EXCLUDED_IDENTITIES or _is_protected(candidate_id, row):
            reason = "protected_identity"
        elif _is_test_seat(candidate_id):
            reason = "test_seat"
        elif row is None:
            reason = "identity_missing"
        elif row["deleted_at"] is not None:
            reason = "identity_deleted"
        elif not row["enabled"]:
            reason = "identity_disabled"
        elif kind == "work" and {r.strip() for r in str(row["roles"] or "").split(",") if r.strip()} == {"review"}:
            reason = "review_only_for_work"
        else:
            eligible.append(candidate_id)
            continue
        excluded.append({"id": candidate_id, "reason": reason})
    return {"eligible": eligible, "excluded": excluded}


def plan_alias_convergence(store: Any, mapping: Mapping[str, str] | None = None) -> dict[str, Any]:
    """Build a dry-run plan; no rows are changed."""
    mapping = dict(DEFAULT_ALIAS_MAP if mapping is None else mapping)
    items = []
    for old_id, target_id in mapping.items():
        old = _agent_row(store, old_id)
        target = _agent_row(store, target_id)
        resolved = store.resolve_seat_id(old_id)
        active = _active_task(store, old_id) if old else None
        if old_id == target_id:
            status, reason = "blocked", "self_mapping"
        elif _is_protected(old_id, old) or _is_protected(target_id, target):
            status, reason = "blocked", "protected_identity"
        elif old is not None and old["deleted_at"] is not None:
            status, reason = "blocked", "old_identity_deleted"
        elif target is not None and target["deleted_at"] is not None:
            status, reason = "blocked", "target_identity_deleted"
        elif target is not None and not target["enabled"]:
            status, reason = "blocked", "disabled_canonical_target"
        elif resolved == target_id:
            status, reason = "noop", "already_resolved"
        elif old is None:
            status, reason = "noop", "old_identity_missing"
        elif target is None:
            status, reason = "blocked", "target_identity_missing"
        elif active:
            status, reason = "blocked", f"active_task:{active['task_id']}:{active['state']}"
        elif not old["enabled"]:
            status, reason = "noop", "old_identity_disabled"
        else:
            status, reason = "ready", "safe_to_apply"
        items.append({"old_id": old_id, "target_id": target_id, "status": status, "reason": reason})
    return {"dry_run": True, "mapping": mapping, "items": items}


_ALIAS_TABLES = {
    "web_seat_aliases": ("old_id", "target_id", "created_by", "created_at", "reason"),
    "seat_id_aliases": ("old_id", "new_id", "created_at", "expires_at"),
}


def _journal_alias_row(store: Any, run_id: str, table: str, old_id: str):
    """Save the pre-existing alias row (or its absence) for exact rollback."""
    columns = _ALIAS_TABLES[table]
    row = store._conn.execute(
        f'SELECT {",".join(columns)} FROM "{table}" WHERE old_id=?',
        (old_id,)).fetchone()
    old_value = None if row is None else {column: row[column] for column in columns}
    store._conn.execute(
        "INSERT OR IGNORE INTO alias_convergence_backup"
        " (run_id,table_name,row_key,column_name,old_value) VALUES (?,?,?,?,?)",
        (run_id, table, old_id, "__row__",
         json.dumps(old_value, ensure_ascii=False)))


def _backup_and_update(store: Any, run_id: str, table: str, key: str, column: str, old: Any, new: Any):
    store._conn.execute(
        "INSERT OR IGNORE INTO alias_convergence_backup"
        " (run_id,table_name,row_key,column_name,old_value) VALUES (?,?,?,?,?)",
        (run_id, table, key, column, json.dumps(old, ensure_ascii=False)))
    store._conn.execute(f'UPDATE "{table}" SET "{column}"=? WHERE rowid=?', (new, key))


def apply_alias_convergence(store: Any, mapping: Mapping[str, str] | None = None, *, apply: bool = False,
                            actor: str = "maintenance", now: float | None = None) -> dict[str, Any]:
    """Apply only with explicit ``apply=True``; otherwise return the plan."""
    plan = plan_alias_convergence(store, mapping)
    if not apply:
        return plan
    blocked = [item for item in plan["items"] if item["status"] == "blocked"]
    if blocked:
        raise ValueError("alias convergence blocked: " + json.dumps(blocked, ensure_ascii=False))
    stamp = time.time() if now is None else float(now)
    run_id = "alias-" + uuid.uuid4().hex
    store._conn.executescript(_SCHEMA)
    store._conn.execute("BEGIN IMMEDIATE")
    try:
        store._conn.execute(
            "INSERT INTO alias_convergence_runs(run_id,created_at,actor,mapping_json,applied) VALUES(?,?,?,?,0)",
            (run_id, stamp, actor, json.dumps(plan["mapping"], ensure_ascii=False, sort_keys=True)))
        changed = []
        # Only structured identity columns are changed. History text is not rewritten.
        columns = ("assignee_id", "reviewer_id", "assigned_reviewer_id", "reserved_for_id", "claimed_by_id")
        for item in plan["items"]:
            if item["status"] != "ready":
                continue
            old_id, target_id = item["old_id"], item["target_id"]
            for column in columns:
                rows = store._conn.execute(
                    f'SELECT rowid,"{column}" FROM tasks WHERE "{column}"=?', (old_id,)).fetchall()
                for row in rows:
                    _backup_and_update(store, run_id, "tasks", str(row["rowid"]), column, old_id, target_id)
            old = store._conn.execute("SELECT rowid,enabled FROM agents WHERE id=?", (old_id,)).fetchone()
            _backup_and_update(store, run_id, "agents", str(old["rowid"]), "enabled", old["enabled"], 0)
            # resolve_seat_id intentionally gives permanent web-seat aliases
            # precedence over the retained historical agents row.  Keep the
            # old row for token/audit history, but make structured lookups
            # resolve to the canonical seat.
            _journal_alias_row(store, run_id, "web_seat_aliases", old_id)
            _journal_alias_row(store, run_id, "seat_id_aliases", old_id)
            store._conn.execute(
                "INSERT INTO web_seat_aliases(old_id,target_id,created_by,created_at,reason)"
                " VALUES(?,?,?,?,?) ON CONFLICT(old_id) DO UPDATE SET"
                " target_id=excluded.target_id,created_by=excluded.created_by,"
                " created_at=excluded.created_at,reason=excluded.reason",
                (old_id, target_id, actor, stamp, "batch alias convergence"))
            store._conn.execute(
                "INSERT INTO seat_id_aliases(old_id,new_id,created_at,expires_at) VALUES(?,?,?,?)"
                " ON CONFLICT(old_id) DO UPDATE SET new_id=excluded.new_id,created_at=excluded.created_at,expires_at=excluded.expires_at",
                (old_id, target_id, stamp, stamp + 30 * 24 * 3600))
            changed.append({"old_id": old_id, "target_id": target_id})
        store._conn.execute("UPDATE alias_convergence_runs SET applied=1 WHERE run_id=?", (run_id,))
        store._conn.commit()
    except Exception:
        store._conn.rollback()
        raise
    return {"dry_run": False, "run_id": run_id, "changed": changed, "idempotent": True}


def rollback_alias_convergence(store: Any, run_id: str) -> dict[str, Any]:
    """Restore scalar references and agent enabled flags from one applied run."""
    store._conn.executescript(_SCHEMA)
    store._conn.execute("BEGIN IMMEDIATE")
    try:
        run = store._conn.execute("SELECT applied,rolled_back_at FROM alias_convergence_runs WHERE run_id=?", (run_id,)).fetchone()
        if run is None:
            raise ValueError("unknown alias convergence run")
        if not run["applied"] or run["rolled_back_at"] is not None:
            # End the BEGIN IMMEDIATE write transaction before the
            # idempotent early return; otherwise the connection keeps
            # the write lock and blocks every other writer.
            store._conn.rollback()
            return {"run_id": run_id, "rolled_back": False, "idempotent": True}
        rows = store._conn.execute(
            "SELECT table_name,row_key,column_name,old_value FROM alias_convergence_backup WHERE run_id=?",
            (run_id,)).fetchall()
        journaled_alias = False
        for row in rows:
            value = json.loads(row["old_value"])
            if row["table_name"] in _ALIAS_TABLES and row["column_name"] == "__row__":
                # Restore the exact pre-apply alias row; only delete when
                # there was no row before this run overwrote/created it.
                journaled_alias = True
                table = row["table_name"]
                store._conn.execute(
                    f'DELETE FROM "{table}" WHERE old_id=?', (row["row_key"],))
                if value is not None:
                    columns = _ALIAS_TABLES[table]
                    store._conn.execute(
                        f'INSERT INTO "{table}" ({",".join(columns)})'
                        f' VALUES ({",".join("?" * len(columns))})',
                        tuple(value[column] for column in columns))
                continue
            store._conn.execute(
                f'UPDATE "{row["table_name"]}" SET "{row["column_name"]}"=? WHERE rowid=?',
                (value, row["row_key"]))
        if not journaled_alias:
            # Runs applied before alias journaling existed have no saved
            # rows; keep the legacy delete so those runs can still roll back.
            mapping = json.loads(store._conn.execute(
                "SELECT mapping_json FROM alias_convergence_runs WHERE run_id=?", (run_id,)).fetchone()[0])
            for old_id in mapping:
                store._conn.execute("DELETE FROM seat_id_aliases WHERE old_id=?", (old_id,))
                store._conn.execute("DELETE FROM web_seat_aliases WHERE old_id=?", (old_id,))
        store._conn.execute("UPDATE alias_convergence_runs SET rolled_back_at=? WHERE run_id=?", (time.time(), run_id))
        store._conn.commit()
    except Exception:
        store._conn.rollback()
        raise
    return {"run_id": run_id, "rolled_back": True, "idempotent": True}


def main(argv: list[str] | None = None) -> int:
    """CLI: plan is the default; mutation requires the literal --apply."""
    parser = argparse.ArgumentParser(description="WhereverCode stale-task/alias maintenance")
    parser.add_argument("--db", required=True, help="platform SQLite database path")
    parser.add_argument("--aliases", help="JSON object mapping old identity to canonical identity")
    parser.add_argument("--apply", action="store_true", help="apply alias convergence (off by default)")
    parser.add_argument("--rollback", metavar="RUN_ID", help="rollback one applied convergence run")
    args = parser.parse_args(argv)
    if not os.path.exists(args.db):
        parser.error("database does not exist")
    # Import lazily so the policy module remains usable in unit tests and
    # static tooling without importing platform's stdlib-shadowing shim.
    from platform import Store
    store = Store(args.db)
    try:
        mapping = json.loads(args.aliases) if args.aliases else None
        if mapping is not None and not isinstance(mapping, dict):
            parser.error("--aliases must be a JSON object")
        if args.rollback:
            result = rollback_alias_convergence(store, args.rollback)
        elif args.apply:
            result = apply_alias_convergence(store, mapping, apply=True)
        else:
            result = {
                "stale_tasks": stale_task_plan(store),
                "aliases": plan_alias_convergence(store, mapping),
            }
        print(json.dumps(result, ensure_ascii=False, indent=2, sort_keys=True))
        return 0
    finally:
        store.close()


if __name__ == "__main__":
    raise SystemExit(main())

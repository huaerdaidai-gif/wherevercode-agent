#!/usr/bin/env python3
"""Event-driven claim bridge for a Hand/AGY executor using the formal WhereverCode MCP API.

The bridge listens to the task inbox (not the channel), confirms each dispatch is
still an assigned, queued work item, and claims it with a stable idempotency key.
It intentionally does not execute the task or persist execution credentials.
"""
from __future__ import annotations

import argparse
import hashlib
import json
import os
import sys
import tempfile
import time
import urllib.error
import urllib.request
from pathlib import Path
from typing import Any

PROTOCOL_VERSION = "2025-06-18"
DISPATCH_KINDS = {"created", "assigned", "task_assigned", "dispatch", "requeued"}
ACTIVE_STATES = {"claimed", "in_progress", "working", "reviewing"}


class BridgeError(RuntimeError):
    """A safe-to-display error that never includes request headers or tool results."""


class MCPClient:
    def __init__(self, url: str, token: str, timeout: float = 45.0) -> None:
        self.url = url
        self._token = token
        self.timeout = timeout
        self._session_id: str | None = None
        self._request_id = 0

    def _post(self, payload: dict[str, Any], *, authenticated: bool = True) -> tuple[str, str]:
        headers = {
            "Content-Type": "application/json",
            "Accept": "application/json, text/event-stream",
            "MCP-Protocol-Version": PROTOCOL_VERSION,
        }
        if authenticated:
            headers["Authorization"] = f"Bearer {self._token}"
        if self._session_id:
            headers["Mcp-Session-Id"] = self._session_id
        req = urllib.request.Request(
            self.url,
            data=json.dumps(payload, separators=(",", ":")).encode("utf-8"),
            headers=headers,
            method="POST",
        )
        try:
            with urllib.request.urlopen(req, timeout=self.timeout) as response:
                self._session_id = response.headers.get("Mcp-Session-Id", self._session_id)
                return response.headers.get("Content-Type", ""), response.read().decode("utf-8", "replace")
        except urllib.error.HTTPError as exc:
            # Never include response bodies: a server error can echo sensitive data.
            raise BridgeError(f"MCP HTTP request failed (status {exc.code})") from None
        except (urllib.error.URLError, TimeoutError, OSError) as exc:
            raise BridgeError(f"MCP transport failed ({type(exc).__name__})") from None

    @staticmethod
    def _decode(content_type: str, body: str) -> dict[str, Any] | None:
        if not body.strip():
            return None
        if "text/event-stream" in content_type:
            frames = [line[5:].strip() for line in body.splitlines() if line.startswith("data:")]
            body = frames[-1] if frames else "{}"
        try:
            data = json.loads(body)
        except json.JSONDecodeError:
            raise BridgeError("MCP returned an invalid JSON-RPC response") from None
        if not isinstance(data, dict):
            raise BridgeError("MCP returned an invalid JSON-RPC response")
        return data

    def _rpc(self, method: str, params: dict[str, Any]) -> dict[str, Any] | None:
        self._request_id += 1
        content_type, body = self._post({
            "jsonrpc": "2.0", "id": self._request_id, "method": method, "params": params,
        })
        reply = self._decode(content_type, body)
        if reply is None:
            return None
        if "error" in reply:
            error = reply.get("error")
            code = error.get("code") if isinstance(error, dict) else "unknown"
            raise BridgeError(f"MCP JSON-RPC {method} failed (code {code})")
        return reply

    def connect(self) -> set[str]:
        reply = self._rpc("initialize", {
            "protocolVersion": PROTOCOL_VERSION,
            "capabilities": {},
            "clientInfo": {"name": "hand-agy-bridge", "version": "1.0"},
        })
        if not reply or "result" not in reply:
            raise BridgeError("MCP initialize did not return a result")
        # Notifications have no response body and must not carry a JSON-RPC id.
        self._post({"jsonrpc": "2.0", "method": "notifications/initialized"})
        reply = self._rpc("tools/list", {})
        tools = (reply or {}).get("result", {}).get("tools", [])
        names = {tool.get("name") for tool in tools if isinstance(tool, dict)}
        required = {"inbox_poll", "list_my_tasks", "claim_task"}
        missing = required - names
        if missing:
            raise BridgeError(f"MCP executor is missing required tools: {', '.join(sorted(missing))}")
        return names

    def call_tool(self, name: str, arguments: dict[str, Any]) -> dict[str, Any]:
        reply = self._rpc("tools/call", {"name": name, "arguments": arguments})
        result = (reply or {}).get("result", {})
        if result.get("isError"):
            raise BridgeError(f"MCP tool {name} returned an error")
        structured = result.get("structuredContent")
        if isinstance(structured, dict):
            if structured.get("ok") is False:
                raise BridgeError(f"MCP tool {name} rejected the request")
            return structured
        text = "".join(
            item.get("text", "") for item in result.get("content", [])
            if isinstance(item, dict) and item.get("type") == "text"
        )
        try:
            data = json.loads(text)
        except (json.JSONDecodeError, TypeError):
            raise BridgeError(f"MCP tool {name} returned no structured JSON result") from None
        if not isinstance(data, dict):
            raise BridgeError(f"MCP tool {name} returned an invalid result")
        return data


def _events(result: dict[str, Any]) -> list[dict[str, Any]]:
    value = result.get("events", [])
    if not isinstance(value, list) or any(not isinstance(item, dict) for item in value):
        raise BridgeError("inbox_poll returned a malformed events list")
    return value


def _tasks(result: dict[str, Any]) -> list[dict[str, Any]]:
    value = result.get("tasks", [])
    if not isinstance(value, list) or any(not isinstance(item, dict) for item in value):
        raise BridgeError("list_my_tasks returned a malformed tasks list")
    return value


def _attempt_id(event: dict[str, Any], task_id: str) -> str:
    seq = event.get("seq", "event")
    digest = hashlib.sha256(task_id.encode("utf-8")).hexdigest()[:12]
    return f"hand-{seq}-{digest}"[:120]


def _should_attempt_claim(event: dict[str, Any]) -> bool:
    return str(event.get("kind", "")).lower() in DISPATCH_KINDS and bool(event.get("task_id"))


def _eligible(task: dict[str, Any]) -> bool:
    state = str(task.get("state", "")).lower()
    kind = str(task.get("kind", "work")).lower()
    # list_my_tasks is the eligibility authority. Never auto-claim public-pool
    # items or review tasks: only a targeted, queued work dispatch is actionable.
    return (
        kind == "work"
        and state in {"queued", "pending_claim"}
        and task.get("public_pool") is not True
    )


def process_batch(client: Any, cursor: int, wait_seconds: int = 25) -> tuple[int, list[str]]:
    """Process one inbox page. Cursor is returned only after all actions succeed."""
    result = client.call_tool("inbox_poll", {"since_cursor": cursor, "wait_seconds": wait_seconds})
    events = _events(result)
    next_cursor = result.get("next_cursor", cursor)
    if isinstance(next_cursor, bool) or not isinstance(next_cursor, int) or next_cursor < cursor:
        raise BridgeError("inbox_poll returned a non-monotonic cursor")

    candidates: dict[str, dict[str, Any]] = {}
    for event in events:
        if _should_attempt_claim(event):
            candidates.setdefault(str(event["task_id"]), event)

    claimed: list[str] = []
    if candidates:
        listed = _tasks(client.call_tool("list_my_tasks", {}))
        by_id = {str(task.get("task_id")): task for task in listed if task.get("task_id")}
        # The WhereverCode seat invariant allows one outstanding claim at a time. Leave
        # this inbox page unread while existing work is active so the dispatch
        # is retried after that work is submitted/released, rather than losing it.
        if any(str(task.get("state", "")).lower() in ACTIVE_STATES for task in listed):
            return cursor, []
        candidate_items = list(candidates.items())
        for index, (task_id, event) in enumerate(candidate_items):
            task = by_id.get(task_id)
            if task is None or not _eligible(task):
                continue
            args: dict[str, Any] = {
                "task_id": task_id,
                "attempt_id": _attempt_id(event, task_id),
            }
            version = task.get("version")
            if isinstance(version, int) and not isinstance(version, bool):
                args["expected_version"] = version
            try:
                client.call_tool("claim_task", args)
            except BridgeError:
                # A concurrent claimant may have changed eligibility after the
                # list read. Reconcile once; retry transient failures with the
                # same inbox cursor and deterministic attempt_id.
                refreshed = _tasks(client.call_tool("list_my_tasks", {}))
                refreshed_by_id = {str(item.get("task_id")): item for item in refreshed if item.get("task_id")}
                current = refreshed_by_id.get(task_id)
                if any(str(item.get("state", "")).lower() in ACTIVE_STATES for item in refreshed):
                    return cursor, claimed
                if current is not None and _eligible(current):
                    raise
                continue
            claimed.append(task_id)
            # One WhereverCode seat can own only one active claim. Keep the page pending
            # when it contains another candidate; after this claim is closed,
            # the remaining dispatches are rechecked against list_my_tasks.
            if index < len(candidate_items) - 1:
                return cursor, claimed

    return next_cursor, claimed


def load_cursor(path: Path) -> int:
    try:
        value = json.loads(path.read_text(encoding="utf-8"))
    except FileNotFoundError:
        return 0
    except (OSError, json.JSONDecodeError):
        raise BridgeError(f"cannot read cursor file: {path}") from None
    cursor = value.get("cursor") if isinstance(value, dict) else None
    if isinstance(cursor, bool) or not isinstance(cursor, int) or cursor < 0:
        raise BridgeError(f"cursor file has an invalid cursor: {path}")
    return cursor


def save_cursor(path: Path, cursor: int) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    fd, tmp_name = tempfile.mkstemp(prefix=f".{path.name}.", dir=str(path.parent))
    try:
        os.fchmod(fd, 0o600)
        with os.fdopen(fd, "w", encoding="utf-8") as stream:
            json.dump({"cursor": cursor}, stream)
            stream.write("\n")
            stream.flush()
            os.fsync(stream.fileno())
        os.replace(tmp_name, path)
    except Exception:
        try:
            os.unlink(tmp_name)
        except OSError:
            pass
        raise


def run(client: Any, cursor_file: Path, *, wait_seconds: int, once: bool) -> int:
    cursor = load_cursor(cursor_file)
    while True:
        previous_cursor = cursor
        next_cursor, claimed = process_batch(client, cursor, wait_seconds)
        save_cursor(cursor_file, next_cursor)
        for task_id in claimed:
            print(f"claimed task {task_id}", flush=True)
        cursor = next_cursor
        if once:
            return 0
        # A timed-out poll may be returned early by some MCP servers; avoid a hot loop.
        if cursor == previous_cursor:
            time.sleep(2.0)


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--cursor-file", type=Path, default=Path.home() / ".local/state/hand/agy-bridge.json")
    parser.add_argument("--wait-seconds", type=int, default=25, help="long-poll wait (0-60 seconds)")
    parser.add_argument("--once", action="store_true", help="poll once and exit")
    args = parser.parse_args(argv)
    if not 0 <= args.wait_seconds <= 60:
        parser.error("--wait-seconds must be between 0 and 60")
    url = os.environ.get("MCP_URL", "").strip()
    token = os.environ.get("EXECUTOR_TOKEN", "")
    if not url or not token:
        parser.error("MCP_URL and EXECUTOR_TOKEN environment variables are required")
    try:
        client = MCPClient(url, token)
        client.connect()
        return run(client, args.cursor_file, wait_seconds=args.wait_seconds, once=args.once)
    except BridgeError as exc:
        print(f"hand bridge: {exc}", file=sys.stderr)
        return 1
    except KeyboardInterrupt:
        return 130


if __name__ == "__main__":
    raise SystemExit(main())

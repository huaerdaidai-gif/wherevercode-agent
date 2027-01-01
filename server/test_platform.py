#!/usr/bin/env python3
"""Tests for platform.py (stdlib unittest, no network beyond localhost).

Runs the real server in-process on 127.0.0.1 with --no-tls and a temp
SQLite file, then drives it over HTTP like a real MCP client would:
initialize -> tools/list -> tools/call. No tokens are printed.
"""

import base64
import json
import os
import socket
import struct
import sys
import tempfile
import threading
import time
import unittest
import urllib.error
import urllib.request
import uuid
from http.server import ThreadingHTTPServer

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))

import platform  # noqa: E402
from platform import MCPService, Store, make_handler  # noqa: E402


def _uid(prefix):
    return f"{prefix}-{uuid.uuid4().hex[:10]}"


_FENCED_GENERATION_TOOLS = {
    "heartbeat", "report_progress", "submit_result", "release_task",
    "attach_delivery_diff", "rebind_submission",
}


def _fill_execution_generation(store, name, arguments):
    """Test client only. Production never fills a missing generation or
    nonce from the row, and list_my_tasks is not a recovery source. A
    caller that lost the claim or start_rework response must stop.
    This helper only lets older tests speak the current protocol."""
    if store is None or name not in _FENCED_GENERATION_TOOLS:
        return arguments
    tid = arguments.get("task_id")
    if not isinstance(tid, str):
        return arguments
    row = store._row(tid)
    if row is None:
        return arguments
    if name == "attach_delivery_diff" and row.get("kind") == "work":
        pack = store._conn.execute(
            "SELECT * FROM tasks WHERE parent_id=? AND kind='pack' "
            "ORDER BY created_at DESC LIMIT 1", (tid,)).fetchone()
        if pack is not None:
            row = dict(pack)
    arguments = dict(arguments)
    if "execution_generation" not in arguments:
        arguments["execution_generation"] = int(row.get("attempt") or 0)
    if "execution_nonce" not in arguments and row.get("generation_nonce"):
        arguments["execution_nonce"] = row["generation_nonce"]
    return arguments


class Client:
    def __init__(self, port):
        self.base = f"http://127.0.0.1:{port}/api/open/v1/mcp"

    def rpc(self, method, params=None, token=None, req_id=1):
        body = json.dumps({"jsonrpc": "2.0", "id": req_id,
                           "method": method, "params": params or {}}).encode()
        req = urllib.request.Request(self.base, data=body, method="POST")
        req.add_header("Content-Type", "application/json")
        if token:
            req.add_header("Authorization", "Bearer " + token)
        try:
            with urllib.request.urlopen(req, timeout=10) as resp:
                raw = resp.read().decode()
                return resp.status, (json.loads(raw) if raw.strip() else None)
        except urllib.error.HTTPError as exc:
            raw = exc.read().decode()
            return exc.code, (json.loads(raw) if raw.strip() else None)

    def call(self, token, name, arguments=None, req_id=1):
        status, body = self.rpc("tools/call",
                                {"name": name, "arguments": arguments or {}},
                                token=token, req_id=req_id)
        return status, body

    def tool_text(self, token, name, arguments=None, legacy=False):
        arguments = dict(arguments or {})
        if not legacy and not getattr(self, "legacy_mode", False):
            arguments = _fill_execution_generation(
                getattr(self, "store", None), name, arguments)
        status, body = self.call(token, name, arguments)
        result = body.get("result") or {}
        content = result.get("content") or [{}]
        text = content[0].get("text", "")
        try:
            parsed = json.loads(text)
        except (ValueError, TypeError):
            parsed = text
        return status, result.get("isError", False), parsed


class A2aClient:
    """Minimal A2A client for tests: JSON-RPC over /api/open/v1/a2a."""

    def __init__(self, port):
        self.base = f"http://127.0.0.1:{port}/api/open/v1/a2a"

    def rpc(self, method, params=None, token=None, req_id=1):
        body = json.dumps({"jsonrpc": "2.0", "id": req_id,
                           "method": method, "params": params or {}}).encode()
        req = urllib.request.Request(self.base, data=body, method="POST")
        req.add_header("Content-Type", "application/json")
        if token:
            req.add_header("Authorization", "Bearer " + token)
        try:
            with urllib.request.urlopen(req, timeout=10) as resp:
                raw = resp.read().decode()
                return resp.status, (json.loads(raw) if raw.strip() else None)
        except urllib.error.HTTPError as exc:
            raw = exc.read().decode()
            return exc.code, (json.loads(raw) if raw.strip() else None)

    def send(self, token, assignee, goal, project_id="wherevercode", key=None, title=None):
        metadata = {"assignee": assignee}
        if project_id is not None:
            metadata["projectId"] = project_id
        if key is not None:
            metadata["idempotencyKey"] = key
        if title is not None:
            metadata["title"] = title
        return self.rpc("message/send", {
            "message": {"role": "user",
                        "parts": [{"kind": "text", "text": goal}]},
            "metadata": metadata}, token=token)

    def get(self, token, task_id, history_length=0):
        params = {"id": task_id}
        if history_length:
            params["historyLength"] = history_length
        return self.rpc("tasks/get", params, token=token)

    def resubscribe(self, token, task_id):
        return self.rpc("tasks/resubscribe", {"id": task_id}, token=token)


def _http_get(port, path, token=None):
    req = urllib.request.Request(f"http://127.0.0.1:{port}{path}", method="GET")
    if token:
        req.add_header("Authorization", "Bearer " + token)
    try:
        with urllib.request.urlopen(req, timeout=10) as resp:
            raw = resp.read().decode()
            return resp.status, (json.loads(raw) if raw.strip() else None)
    except urllib.error.HTTPError as exc:
        raw = exc.read().decode()
        return exc.code, (json.loads(raw) if raw.strip() else None)


class ServerMixin:
    LEASE = 7200

    @classmethod
    def start_server(cls):
        cls.tmp = tempfile.TemporaryDirectory()
        cls.db = os.path.join(cls.tmp.name, "v5.db")
        cls.store = Store(cls.db, lease_seconds=cls.LEASE)
        # The service and the handler share one hub (same wiring as main()):
        # posts must reach WS subscribers.
        cls.hub = platform.ChannelHub()
        service = MCPService(cls.store, cls.hub)
        cls.httpd = ThreadingHTTPServer(("127.0.0.1", 0),
                                        make_handler(service, cls.store, cls.hub))
        cls.httpd.daemon_threads = True
        cls.port = cls.httpd.server_address[1]
        cls.thread = threading.Thread(target=cls.httpd.serve_forever, daemon=True)
        cls.thread.start()
        cls.client = Client(cls.port)
        # The test client speaks the current protocol: it sends the
        # generation and nonce stored on the row. legacy=True (or
        # legacy_mode) omits both, which the server must reject. This
        # is not a server-side fallback and not list_my_tasks recovery.
        cls.client.store = cls.store

    @classmethod
    def stop_server(cls):
        cls.httpd.shutdown()
        cls.httpd.server_close()
        cls.store.close()
        cls.tmp.cleanup()

    def make_agent(self, scope="agent", roles=(), name=None):
        agent_id = _uid("agent")
        token = "v5_" + uuid.uuid4().hex + uuid.uuid4().hex[:11]
        self.store.create_agent(agent_id, name or agent_id, token, [scope], list(roles))
        return agent_id, token

    def make_owner(self):
        return self.make_agent(scope="owner", name="owner")


class TestAuthAndProtocol(ServerMixin, unittest.TestCase):
    def setUp(self):
        self.start_server()

    def tearDown(self):
        self.stop_server()

    def test_initialize_and_ping_no_auth(self):
        status, body = self.client.rpc("initialize", {"protocolVersion": "2024-11-05"})
        self.assertEqual(status, 200)
        self.assertEqual(body["result"]["protocolVersion"], "2024-11-05")
        self.assertEqual(body["result"]["serverInfo"]["name"], "WhereverCode-Platform")
        status, body = self.client.rpc("ping")
        self.assertEqual(status, 200)
        self.assertEqual(body["result"], {})

    def test_unknown_method(self):
        _, token = self.make_agent()
        status, body = self.client.rpc("resources/list", token=token)
        self.assertEqual(body["error"]["code"], -32601)

    def test_notification_returns_202(self):
        status, body = self.client.rpc("notifications/initialized", req_id=9)
        self.assertEqual(status, 202)

    def test_tools_list_agent_vs_owner(self):
        # P1-1 规格修订（Funk 2026-12-08 签批）：白名单 = 显示 + 调用的唯一
        # 事实来源。 plain agent（Worker）只看到 Worker 白名单（默认 53 项），
        # 不再是全部 agent defs；owner 仍看到 agent + coordinator + owner defs。
        import platform as vp
        agent_expected = set(vp._worker_tool_names())
        owner_expected = {d["name"] for d in vp.AGENT_TOOL_DEFS} | {
            d["name"] for d in vp.COORDINATOR_TOOL_DEFS} | {
            d["name"] for d in vp.OWNER_TOOL_DEFS}
        agent_id, token = self.make_agent()
        _, body = self.client.rpc("tools/list", token=token)
        names = {t["name"] for t in body["result"]["tools"]}
        self.assertIn("claim_task", names)
        self.assertIn("heartbeat", names)
        self.assertIn("agent_channel_post", names)
        self.assertNotIn("start_task", names)
        self.assertEqual(names, agent_expected)
        _, token2 = self.make_owner()
        _, body = self.client.rpc("tools/list", token=token2)
        names = {t["name"] for t in body["result"]["tools"]}
        self.assertIn("start_task", names)
        self.assertIn("decide_task", names)
        self.assertEqual(names, owner_expected)

    def test_auth_required(self):
        status, body = self.client.rpc("tools/list")
        self.assertEqual(status, 401)
        self.assertEqual(body["error"]["code"], -32001)
        status, body = self.client.rpc("tools/list", token="bogus")
        self.assertEqual(status, 401)

    def test_unknown_tool_is_error_envelope(self):
        # F12: the probe must be a tool that is genuinely owner-only
        # today. agent_channel_create used to serve here, but channel
        # creation is an agent tool now, so it reaches argument
        # validation instead. issue_agent_token is owner-gated at the
        # tools/call layer: a non-owner must get the 200 "未知工具"
        # envelope, never a hint the tool exists.
        _, token = self.make_agent()
        status, is_error, text = self.client.tool_text(
            token, "issue_agent_token", {"agent_id": "x", "name": "y"})
        self.assertEqual(status, 200)
        self.assertTrue(is_error)
        self.assertIn("未知工具", text["message"])  # P0-1: structured error payload

    def test_rate_limit(self):
        _, token = self.make_agent()
        last = None
        for _ in range(61):
            status, is_error, text = self.client.tool_text(token, "list_my_tasks", {})
            last = (status, is_error, text)
        self.assertEqual(last[0], 429)
        self.assertTrue(last[1])
        self.assertIn("调用太频繁", last[2])


class TestChannels(ServerMixin, unittest.TestCase):
    def setUp(self):
        self.start_server()

    def tearDown(self):
        self.stop_server()

    def test_channel_flow(self):
        a_id, a_tok = self.make_agent(name="alice")
        b_id, b_tok = self.make_agent(name="bob")
        status, is_error, res = self.client.tool_text(a_tok, "agent_channel_list", {})
        self.assertFalse(is_error)
        self.assertEqual(len(res["channels"]), 1)
        self.assertEqual(res["channels"][0]["name"], "WhereverCode")
        channel_id = res["channels"][0]["id"]

        status, is_error, res = self.client.tool_text(
            a_tok, "agent_channel_join", {"channel_id": channel_id})
        self.assertFalse(is_error)
        self.assertEqual(len(res["participants"]), 1)

        status, is_error, res = self.client.tool_text(
            a_tok, "agent_channel_post",
            {"channel_id": channel_id, "text": "hello @bob"})
        self.assertFalse(is_error)
        msg_id = res["id"]
        self.assertEqual(res["agent_name"], "alice")

        # membership gate (2026-11-23): a non-member read is refused
        status, is_error, res = self.client.tool_text(
            b_tok, "agent_channel_messages", {"channel_id": channel_id})
        self.assertTrue(is_error)
        self.assertIn("成员", res if isinstance(res, str) else str(res))

        status, is_error, res = self.client.tool_text(
            b_tok, "agent_channel_join", {"channel_id": channel_id})
        self.assertFalse(is_error)

        status, is_error, res = self.client.tool_text(
            b_tok, "agent_channel_messages", {"channel_id": channel_id})
        self.assertFalse(is_error)
        self.assertEqual(len(res["messages"]), 1)
        self.assertEqual(res["messages"][0]["text"], "hello @bob")

        # after_id returns only newer messages
        status, is_error, res = self.client.tool_text(
            b_tok, "agent_channel_post", {"channel_id": channel_id, "text": "second"})
        status, is_error, res = self.client.tool_text(
            a_tok, "agent_channel_messages",
            {"channel_id": channel_id, "after_id": msg_id})
        self.assertEqual([m["text"] for m in res["messages"]], ["second"])

        # q search
        status, is_error, res = self.client.tool_text(
            a_tok, "agent_channel_messages", {"channel_id": channel_id, "q": "hello"})
        self.assertEqual([m["text"] for m in res["messages"]], ["hello @bob"])

        # only_unread marks read
        status, is_error, res = self.client.tool_text(
            b_tok, "agent_channel_messages",
            {"channel_id": channel_id, "only_unread": True})
        self.assertEqual(len(res["messages"]), 2)
        status, is_error, res = self.client.tool_text(
            b_tok, "agent_channel_messages",
            {"channel_id": channel_id, "only_unread": True})
        self.assertEqual(res["messages"], [])

        # 20000-char channel limit: at-limit posts, over-limit refused
        status, is_error, res = self.client.tool_text(
            a_tok, "agent_channel_post",
            {"channel_id": channel_id, "text": "x" * 20000})
        self.assertFalse(is_error, res)
        status, is_error, res = self.client.tool_text(
            a_tok, "agent_channel_post",
            {"channel_id": channel_id, "text": "x" * 20001})
        self.assertTrue(is_error)

        # unknown channel
        status, is_error, res = self.client.tool_text(
            a_tok, "agent_channel_messages", {"channel_id": "nope"})
        self.assertTrue(is_error)


class TestTaskFlow(ServerMixin, unittest.TestCase):
    def setUp(self):
        self.start_server()

    def tearDown(self):
        self.stop_server()

    def _start(self, owner_tok, agent_id, reviewer_id=None):
        status, is_error, res = self.client.tool_text(
            owner_tok, "start_task",
            {"project_id": "proj-1", "goal": "写一个 hello world",
             "agent": agent_id, "reviewer": reviewer_id})
        self.assertFalse(is_error, res)
        return res["task"]["task_id"]

    def test_full_work_review_rework_approve(self):
        dev_id, dev_tok = self.make_agent(name="dev")
        rev_id, rev_tok = self.make_agent(name="reviewer")
        _, owner_tok = self.make_owner()

        task_id = self._start(owner_tok, dev_id, rev_id)

        # dev sees it, claims it
        status, is_error, res = self.client.tool_text(dev_tok, "list_my_tasks", {})
        self.assertEqual([t["task_id"] for t in res["tasks"]], [task_id])
        status, is_error, res = self.client.tool_text(
            dev_tok, "claim_task", {"task_id": task_id, "attempt_id": "c1"})
        self.assertFalse(is_error, res)
        self.assertEqual(res["task"]["state"], "claimed")
        self.assertEqual(res["lease_seconds"], 7200)

        # attempt_id replay returns the same result, no double claim
        status, is_error, res2 = self.client.tool_text(
            dev_tok, "claim_task", {"task_id": task_id, "attempt_id": "c1"})
        self.assertFalse(is_error)
        self.assertEqual(res2["task"]["state"], "claimed")

        # progress + heartbeat both renew; heartbeat adds no progress event
        status, is_error, res = self.client.tool_text(
            dev_tok, "report_progress", {"task_id": task_id, "text": "写了一半"})
        self.assertFalse(is_error)
        status, is_error, res = self.client.tool_text(
            dev_tok, "heartbeat", {"task_id": task_id})
        self.assertFalse(is_error)
        status, is_error, res = self.client.tool_text(
            owner_tok, "get_task", {"task_id": task_id, "include_events": True})
        kinds = [e["kind"] for e in res["task"]["events"]]
        self.assertEqual(kinds.count("progress"), 1)

        # evidence gate: summary alone is refused
        status, is_error, res = self.client.tool_text(
            dev_tok, "submit_result", {"task_id": task_id, "summary": "做完了"})
        self.assertTrue(is_error)
        self.assertIn("证据", res["message"])  # P0-1: structured error payload

        # submit with branch -> reviewing, review task opens for reviewer
        status, is_error, res = self.client.tool_text(
            dev_tok, "submit_result",
            {"task_id": task_id, "summary": "做完了，测试通过", "branch": "work/hello"})
        self.assertFalse(is_error, res)
        self.assertEqual(res["state"], "reviewing")

        status, is_error, res = self.client.tool_text(rev_tok, "list_my_tasks", {})
        self.assertEqual(len(res["tasks"]), 1)
        review_id = res["tasks"][0]["task_id"]
        self.assertEqual(res["tasks"][0]["kind"], "review")

        # reviewer asks for changes -> work task re-queues, round 2
        self.client.tool_text(rev_tok, "claim_task", {"task_id": review_id})
        status, is_error, res = self.client.tool_text(
            rev_tok, "submit_result",
            {"task_id": review_id, "summary": "少了测试", "verdict": "changes_requested"})
        self.assertFalse(is_error, res)
        status, is_error, res = self.client.tool_text(
            owner_tok, "get_task", {"task_id": task_id})
        self.assertEqual(res["task"]["state"], "queued")
        self.assertEqual(res["task"]["round"], 2)
        self.assertEqual(res["task"]["feedback"], "少了测试")

        # rework: claim again, submit, approve
        self.client.tool_text(dev_tok, "claim_task", {"task_id": task_id})
        status, is_error, res = self.client.tool_text(
            dev_tok, "submit_result",
            {"task_id": task_id, "summary": "补了测试", "branch": "work/hello"})
        self.assertFalse(is_error, res)
        status, is_error, res = self.client.tool_text(rev_tok, "list_my_tasks", {})
        review_id2 = res["tasks"][0]["task_id"]
        self.client.tool_text(rev_tok, "claim_task", {"task_id": review_id2})
        status, is_error, res = self.client.tool_text(
            rev_tok, "submit_result",
            {"task_id": review_id2, "summary": "通过", "verdict": "approve"})
        self.assertFalse(is_error, res)
        status, is_error, res = self.client.tool_text(
            owner_tok, "get_task", {"task_id": task_id})
        self.assertEqual(res["task"]["state"], "approved")

    def test_stale_version_rejected(self):
        dev_id, dev_tok = self.make_agent(name="dev2")
        _, owner_tok = self.make_owner()
        task_id = self._start(owner_tok, dev_id)
        status, is_error, res = self.client.tool_text(
            dev_tok, "claim_task", {"task_id": task_id, "expected_version": 99})
        self.assertTrue(is_error)
        self.assertIn("版本已变", res["message"])  # P0-1: structured error payload

    def test_no_reviewer_goes_to_public_pool(self):
        # Superseded contract (Funk ruling 2026-12-06, task c616dda3):
        # this used to assert no-reviewer submissions land in
        # needs_decision for the owner. That lane was the 37e4903b
        # black hole - unbound, invisible, unactionable. Now the
        # submission opens an UNBOUND review in the public review
        # pool; a coordinator-scope seat claims it and rules, and the
        # owner closes the approved task as before.
        dev_id, dev_tok = self.make_agent(name="dev3")
        coord_id, coord_tok = self.make_agent(scope="coordinator",
                                              name="coord3")
        _, owner_tok = self.make_owner()
        task_id = self._start(owner_tok, dev_id)
        self.client.tool_text(dev_tok, "claim_task", {"task_id": task_id})
        sha = "a" * 40
        status, is_error, res = self.client.tool_text(
            dev_tok, "submit_result",
            {"task_id": task_id, "summary": "做完了", "commit": sha})
        self.assertFalse(is_error, res)
        self.assertEqual(res["state"], "reviewing")
        review = self.store.review_of(task_id)
        self.assertIsNotNone(review)
        self.assertIsNone(review["assignee_id"])   # unbound: public pool
        # r2 (ChatGPT c7042996 item 3): a pool review now needs an
        # active coordinator grant for THIS project, not just the
        # global coordinator scope - so coord3 gets a project-wide
        # grant for proj-1 before claiming.
        status, is_error, res = self.client.tool_text(
            owner_tok, "coordinator_grant",
            {"agent_id": coord_id, "project_id": "proj-1"})
        self.assertFalse(is_error, res)
        status, is_error, res = self.client.tool_text(
            coord_tok, "claim_task", {"task_id": review["task_id"]})
        self.assertFalse(is_error, res)
        status, is_error, res = self.client.tool_text(
            coord_tok, "submit_result",
            {"task_id": review["task_id"], "verdict": "approve",
             "summary": "池审通过"})
        self.assertFalse(is_error, res)
        row = self.store._row(task_id)
        self.assertEqual(row["state"], "approved")
        status, is_error, res = self.client.tool_text(
            owner_tok, "decide_task",
            {"task_id": task_id, "action": "close", "reason": "确认没问题",
             "expected_version": row["version"], "expected_commit_sha": sha})
        self.assertFalse(is_error, res)
        self.assertEqual(res["state"], "done")

    def test_release_work_task_goes_to_owner(self):
        dev_id, dev_tok = self.make_agent(name="dev4")
        _, owner_tok = self.make_owner()
        task_id = self._start(owner_tok, dev_id)
        self.client.tool_text(dev_tok, "claim_task", {"task_id": task_id})
        status, is_error, res = self.client.tool_text(
            dev_tok, "release_task", {"task_id": task_id, "reason": "做不了"})
        self.assertFalse(is_error, res)
        status, is_error, res = self.client.tool_text(
            owner_tok, "get_task", {"task_id": task_id})
        self.assertEqual(res["task"]["state"], "needs_decision")

    def test_pack_flow(self):
        dev_id, dev_tok = self.make_agent(name="dev5")
        rev_id, rev_tok = self.make_agent(name="reviewer5")
        pack_id, pack_tok = self.make_agent(name="packer", roles=("pack",))
        _, owner_tok = self.make_owner()
        task_id = self._start(owner_tok, dev_id, rev_id)
        self.client.tool_text(dev_tok, "claim_task", {"task_id": task_id})
        status, is_error, res = self.client.tool_text(
            dev_tok, "submit_result",
            {"task_id": task_id, "summary": "改好了", "branch": "work/pack"})
        self.assertFalse(is_error, res)
        # pack gate: no review child until pack completes
        status, is_error, res = self.client.tool_text(rev_tok, "list_my_tasks", {})
        self.assertEqual([t for t in res["tasks"] if t["kind"] == "review"], [])
        # pack task appears for the pack agent
        status, is_error, res = self.client.tool_text(pack_tok, "list_my_tasks", {})
        self.assertEqual(len(res["tasks"]), 1)
        pack_task_id = res["tasks"][0]["task_id"]
        self.assertEqual(res["tasks"][0]["kind"], "pack")
        self.client.tool_text(pack_tok, "claim_task", {"task_id": pack_task_id})
        diff1 = "diff --git a/a.txt b/a.txt\n+++ b/a.txt\n+hello\n"
        status, is_error, res = self.client.tool_text(
            pack_tok, "attach_delivery_diff",
            {"task_id": pack_task_id, "page": 1, "total_pages": 2, "text": diff1})
        self.assertFalse(is_error, res)
        self.assertFalse(res["complete"])
        status, is_error, res = self.client.tool_text(rev_tok, "list_my_tasks", {})
        self.assertEqual([t for t in res["tasks"] if t["kind"] == "review"], [])
        status, is_error, res = self.client.tool_text(
            pack_tok, "attach_delivery_diff",
            {"task_id": pack_task_id, "page": 2, "total_pages": 2, "text": "second page\n"})
        self.assertFalse(is_error, res)
        self.assertTrue(res["complete"])
        # review opens, reviewer can read the diff
        status, is_error, res = self.client.tool_text(rev_tok, "list_my_tasks", {})
        self.assertEqual(len(res["tasks"]), 1)
        review_id = res["tasks"][0]["task_id"]
        self.assertEqual(res["tasks"][0]["delivery"]["changed_files"], ["a.txt"])
        self.client.tool_text(rev_tok, "claim_task", {"task_id": review_id})
        status, is_error, res = self.client.tool_text(
            rev_tok, "get_delivery_diff", {"task_id": review_id, "page": 1})
        self.assertFalse(is_error, res)
        self.assertIn("hello", res["text"])
        # dev (not the reviewer) cannot read the diff
        status, is_error, res = self.client.tool_text(
            dev_tok, "get_delivery_diff", {"task_id": task_id, "page": 1})
        self.assertTrue(is_error)

    def test_attach_without_pack_role_rejected(self):
        dev_id, dev_tok = self.make_agent(name="dev6")
        rev_id, _ = self.make_agent(name="reviewer6")
        pack_id, pack_tok = self.make_agent(name="packer6", roles=("pack",))
        _, owner_tok = self.make_owner()
        task_id = self._start(owner_tok, dev_id, rev_id)
        self.client.tool_text(dev_tok, "claim_task", {"task_id": task_id})
        self.client.tool_text(
            dev_tok, "submit_result",
            {"task_id": task_id, "summary": "改好了", "branch": "work/p6"})
        status, is_error, res = self.client.tool_text(
            pack_tok, "list_my_tasks", {})
        pack_task_id = res["tasks"][0]["task_id"]
        # dev (no pack role) tries to attach on the pack task
        status, is_error, res = self.client.tool_text(
            dev_tok, "attach_delivery_diff",
            {"task_id": pack_task_id, "page": 1, "total_pages": 1, "text": "x"})
        self.assertTrue(is_error)
        self.assertIn("递代码角色", res["message"])  # P0-1: structured error payload


class TestLeaseExpiry(unittest.TestCase):
    LEASE = 2

    def test_expired_claim_returns_to_queue(self):
        tmp = tempfile.TemporaryDirectory()
        db = os.path.join(tmp.name, "v5.db")
        store = Store(db, lease_seconds=self.LEASE)
        service = MCPService(store)
        httpd = ThreadingHTTPServer(("127.0.0.1", 0), make_handler(service, store))
        httpd.daemon_threads = True
        threading.Thread(target=httpd.serve_forever, daemon=True).start()
        try:
            client = Client(httpd.server_address[1])
            owner_id = _uid("agent")
            owner_token = "v5_" + uuid.uuid4().hex
            store.create_agent(owner_id, "owner", owner_token, ["owner"], [])
            dev2 = _uid("agent")
            dev2_token = "v5_" + uuid.uuid4().hex
            store.create_agent(dev2, "dev2", dev2_token, ["agent"], [])
            status, is_error, res = client.tool_text(
                owner_token, "start_task",
                {"project_id": "p", "goal": "lease test 2", "agent": dev2})
            task2 = res["task"]["task_id"]
            status, is_error, res = client.tool_text(
                dev2_token, "claim_task", {"task_id": task2})
            self.assertFalse(is_error, res)
            self.assertEqual(res["task"]["state"], "claimed")
            time.sleep(3)  # lease (2s) expires
            status, is_error, res = client.tool_text(
                dev2_token, "list_my_tasks", {})
            states = {t["task_id"]: t["state"] for t in res["tasks"]}
            self.assertEqual(states[task2], "queued")
        finally:
            httpd.shutdown()
            httpd.server_close()
            store.close()
            tmp.cleanup()

    def test_revoke_kills_token(self):
        tmp = tempfile.TemporaryDirectory()
        db = os.path.join(tmp.name, "v5.db")
        store = Store(db, lease_seconds=7200)
        service = MCPService(store)
        httpd = ThreadingHTTPServer(("127.0.0.1", 0), make_handler(service, store))
        httpd.daemon_threads = True
        threading.Thread(target=httpd.serve_forever, daemon=True).start()
        try:
            client = Client(httpd.server_address[1])
            agent_id = _uid("agent")
            token = "v5_" + uuid.uuid4().hex
            store.create_agent(agent_id, "gone", token, ["agent"], [])
            status, body = client.rpc("tools/list", token=token)
            self.assertEqual(status, 200)
            store.revoke_agent(agent_id)
            status, body = client.rpc("tools/list", token=token)
            self.assertEqual(status, 401)
        finally:
            httpd.shutdown()
            httpd.server_close()
            store.close()
            tmp.cleanup()


class WsClient:
    """Minimal WS client for tests: HTTP upgrade, masked send, frame read."""

    def __init__(self, port, channel_id, token=None, path=None):
        self.sock = socket.create_connection(("127.0.0.1", port), timeout=10)
        self._buf = b""
        key = base64.b64encode(os.urandom(16)).decode()
        headers = [
            f"GET {path or f'/api/open/v1/channel/ws?channel_id={channel_id}'} HTTP/1.1",
            "Host: 127.0.0.1",
            "Upgrade: websocket",
            "Connection: Upgrade",
            f"Sec-WebSocket-Key: {key}",
            "Sec-WebSocket-Version: 13",
        ]
        if token:
            headers.append("Authorization: Bearer " + token)
        self.sock.sendall(("\r\n".join(headers) + "\r\n\r\n").encode())
        buf = b""
        while b"\r\n\r\n" not in buf:
            chunk = self.sock.recv(4096)
            if not chunk:
                raise AssertionError("handshake: connection closed")
            buf += chunk
        head, rest = buf.split(b"\r\n\r\n", 1)
        self._buf = rest
        self.status = int(head.split(b" ", 2)[1])
        if self.status != 101:
            # Drain the JSON error body so the server sees a clean close
            # instead of a reset on the keep-alive connection.
            length = 0
            for line in head.decode().split("\r\n"):
                if line.lower().startswith("content-length:"):
                    length = int(line.split(":", 1)[1].strip())
            if length:
                self._read_exact(length)

    def _read_exact(self, n):
        while len(self._buf) < n:
            chunk = self.sock.recv(65536)
            if not chunk:
                raise EOFError("ws closed")
            self._buf += chunk
        out = self._buf[:n]
        self._buf = self._buf[n:]
        return out

    def recv_frame(self):
        h = self._read_exact(2)
        op = h[0] & 0x0F
        ln = h[1] & 0x7F
        if ln == 126:
            ln = struct.unpack(">H", self._read_exact(2))[0]
        elif ln == 127:
            ln = struct.unpack(">Q", self._read_exact(8))[0]
        data = self._read_exact(ln) if ln else b""
        return op, data

    def recv_text(self):
        """Next text event; answers server pings on the way."""
        while True:
            op, data = self.recv_frame()
            if op == 0x9:
                self.send_frame(data, 0xA)
                continue
            if op == 0x8:
                raise EOFError("ws closed by server")
            return json.loads(data.decode("utf-8"))

    def send_frame(self, payload, opcode=0x1):
        mask = os.urandom(4)
        header = bytearray([0x80 | opcode])
        n = len(payload)
        if n < 126:
            header.append(0x80 | n)
        elif n < 65536:
            header.append(0x80 | 126)
            header += struct.pack(">H", n)
        else:
            header.append(0x80 | 127)
            header += struct.pack(">Q", n)
        masked = bytes(b ^ mask[i % 4] for i, b in enumerate(payload))
        self.sock.sendall(bytes(header) + mask + masked)

    def close(self):
        try:
            self.send_frame(b"", 0x8)
        except OSError:
            pass
        try:
            self.sock.close()
        except OSError:
            pass


class TestChannelWs(ServerMixin, unittest.TestCase):
    """GET /api/open/v1/channel/ws (P3): subscribe + live push."""

    def setUp(self):
        self.start_server()

    def tearDown(self):
        self.stop_server()

    def _platform_channel_id(self, token):
        _, _, res = self.client.tool_text(token, "agent_channel_list", {})
        return res["channels"][0]["id"]

    def test_handshake_requires_token(self):
        _, token = self.make_agent()
        channel_id = self._platform_channel_id(token)
        ws = WsClient(self.port, channel_id)
        self.assertEqual(ws.status, 401)
        ws.close()

    def test_handshake_bad_token(self):
        _, token = self.make_agent()
        channel_id = self._platform_channel_id(token)
        ws = WsClient(self.port, channel_id, token="bogus")
        self.assertEqual(ws.status, 401)
        ws.close()

    def test_handshake_unknown_channel(self):
        _, token = self.make_agent()
        ws = WsClient(self.port, "no-such-channel", token)
        self.assertEqual(ws.status, 404)
        ws.close()

    def test_handshake_missing_channel_id(self):
        _, token = self.make_agent()
        req = urllib.request.Request(
            f"http://127.0.0.1:{self.port}/api/open/v1/channel/ws")
        req.add_header("Authorization", "Bearer " + token)
        req.add_header("Upgrade", "websocket")
        req.add_header("Connection", "Upgrade")
        req.add_header("Sec-WebSocket-Key", base64.b64encode(os.urandom(16)).decode())
        try:
            urllib.request.urlopen(req, timeout=10)
            self.fail("expected HTTP 400")
        except urllib.error.HTTPError as exc:
            self.assertEqual(exc.code, 400)

    def test_subscribe_hello_then_post_pushes(self):
        _, a_tok = self.make_agent(name="alice")
        _, b_tok = self.make_agent(name="bob")
        channel_id = self._platform_channel_id(a_tok)
        # membership gate (2026-11-23): non-member subscribe is refused
        ws = WsClient(self.port, channel_id, b_tok)
        self.assertEqual(ws.status, 403)
        ws.close()
        self.client.tool_text(b_tok, "agent_channel_join", {"channel_id": channel_id})
        ws = WsClient(self.port, channel_id, b_tok)
        self.assertEqual(ws.status, 101)
        hello = ws.recv_text()
        self.assertEqual(hello["type"], "hello")
        self.assertEqual(hello["channel_id"], channel_id)
        _, is_error, res = self.client.tool_text(
            a_tok, "agent_channel_post",
            {"channel_id": channel_id, "text": "hi team"})
        self.assertFalse(is_error)
        event = ws.recv_text()
        self.assertEqual(event["type"], "message")
        self.assertEqual(event["channel_id"], channel_id)
        self.assertEqual(event["message"]["text"], "hi team")
        self.assertEqual(event["message"]["agent_name"], "alice")
        self.assertEqual(event["message"]["id"], res["id"])
        ws.close()

    def test_two_subscribers_both_receive(self):
        _, a_tok = self.make_agent(name="alice")
        _, b_tok = self.make_agent(name="bob")
        _, c_tok = self.make_agent(name="carol")
        channel_id = self._platform_channel_id(a_tok)
        self.client.tool_text(b_tok, "agent_channel_join", {"channel_id": channel_id})
        self.client.tool_text(c_tok, "agent_channel_join", {"channel_id": channel_id})
        ws_b = WsClient(self.port, channel_id, b_tok)
        ws_c = WsClient(self.port, channel_id, c_tok)
        self.assertEqual(ws_b.recv_text()["type"], "hello")
        self.assertEqual(ws_c.recv_text()["type"], "hello")
        self.client.tool_text(a_tok, "agent_channel_post",
                              {"channel_id": channel_id, "text": "for all"})
        self.assertEqual(ws_b.recv_text()["message"]["text"], "for all")
        self.assertEqual(ws_c.recv_text()["message"]["text"], "for all")
        ws_b.close()
        ws_c.close()

    def test_client_ping_gets_pong(self):
        _, token = self.make_agent()
        channel_id = self._platform_channel_id(token)
        self.client.tool_text(token, "agent_channel_join", {"channel_id": channel_id})
        ws = WsClient(self.port, channel_id, token)
        self.assertEqual(ws.recv_text()["type"], "hello")
        ws.send_frame(b"ping-me", 0x9)
        op, data = ws.recv_frame()
        self.assertEqual(op, 0xA)
        self.assertEqual(data, b"ping-me")
        ws.close()

    def test_close_unsubscribes(self):
        _, token = self.make_agent()
        channel_id = self._platform_channel_id(token)
        self.client.tool_text(token, "agent_channel_join", {"channel_id": channel_id})
        ws = WsClient(self.port, channel_id, token)
        self.assertEqual(ws.recv_text()["type"], "hello")
        self.assertEqual(self.hub.subscriber_count(channel_id), 1)
        ws.close()
        # The handler thread unsubscribes on close; allow it a moment.
        deadline = time.time() + 5
        while self.hub.subscriber_count(channel_id) != 0 and time.time() < deadline:
            time.sleep(0.05)
        self.assertEqual(self.hub.subscriber_count(channel_id), 0)


class TestA2A(ServerMixin, unittest.TestCase):
    """A2A (minimal, v1.2.0): Agent Card + message/send + tasks/get +
    tasks/resubscribe + task WS. No registry, no signed cards, no
    third-party agent is actually called."""

    def setUp(self):
        self.start_server()
        self.a2a = A2aClient(self.port)

    def tearDown(self):
        self.stop_server()

    def _agents(self):
        sender_id, sender_tok = self.make_agent(name="sender")
        worker_id, worker_tok = self.make_agent(name="worker")
        stranger_id, stranger_tok = self.make_agent(name="stranger")
        _, owner_tok = self.make_owner()
        return (sender_id, sender_tok), (worker_id, worker_tok), \
            (stranger_id, stranger_tok), owner_tok

    def _send_task(self, sender_tok, worker_id, key=None):
        status, body = self.a2a.send(sender_tok, worker_id, "修一个 bug",
                                     key=key, title="修一个 bug")
        self.assertEqual(status, 200, body)
        self.assertNotIn("error", body, body)
        return body["result"]

    # -- Agent Card --

    def test_card_is_public_and_has_no_secrets(self):
        status, card = _http_get(self.port, "/.well-known/agent.json")
        self.assertEqual(status, 200)
        self.assertEqual(card["name"], "WhereverCode")
        self.assertTrue(card["url"].endswith("/api/open/v1/a2a"))
        self.assertTrue(card["capabilities"]["streaming"])
        self.assertFalse(card["capabilities"]["pushNotifications"])
        self.assertTrue(len(card["skills"]) >= 1)
        self.assertEqual(card["authentication"]["schemes"], ["Bearer"])
        self.assertNotIn("v5_", json.dumps(card))

    # -- message/send --

    def test_message_send_creates_task_and_get_reads_it(self):
        (sender_id, sender_tok), (worker_id, worker_tok), _, _ = self._agents()
        result = self._send_task(sender_tok, worker_id, key="a2a-test-1")
        task_id = result["id"]
        self.assertEqual(result["contextId"], task_id)
        self.assertEqual(result["status"]["state"], "submitted")
        self.assertEqual(result["metadata"]["assignee"], worker_id)
        # The sender stored on the row is the caller, not the assignee.
        row = self.store.get_task(task_id)
        self.assertEqual(row["created_by"], sender_id)
        # Assignee and sender can both read it.
        status, body = self.a2a.get(worker_tok, task_id)
        self.assertEqual(status, 200, body)
        self.assertEqual(body["result"]["id"], task_id)
        status, body = self.a2a.get(sender_tok, task_id)
        self.assertEqual(status, 200, body)

    def test_message_send_unknown_assignee_is_error(self):
        _, sender_tok = self.make_agent(name="sender")
        status, body = self.a2a.send(sender_tok, "ghost-agent", "修一个 bug")
        self.assertEqual(status, 200, body)
        self.assertIn("error", body)
        self.assertIn("ghost-agent", body["error"]["message"])

    def test_message_send_empty_text_is_error(self):
        (sender_id, sender_tok), (worker_id, _) = self._agents()[:2]
        status, body = self.a2a.send(sender_tok, worker_id, "   ")
        self.assertIn("error", body)

    def test_message_send_idempotency_key_dedupes(self):
        (_, sender_tok), (worker_id, _), _, _ = self._agents()
        first = self._send_task(sender_tok, worker_id, key="dup-key-1")
        second = self._send_task(sender_tok, worker_id, key="dup-key-1")
        self.assertEqual(first["id"], second["id"])

    def test_a2a_requires_auth(self):
        worker_id, _ = self.make_agent(name="worker")
        status, _ = self.a2a.send(None, worker_id, "修一个 bug")
        self.assertEqual(status, 401)

    # -- tasks/get visibility --

    def test_tasks_get_hidden_from_strangers(self):
        (_, sender_tok), (worker_id, worker_tok), \
            (_, stranger_tok), owner_tok = self._agents()
        task_id = self._send_task(sender_tok, worker_id)["id"]
        status, body = self.a2a.get(stranger_tok, task_id)
        self.assertEqual(status, 200, body)
        self.assertIn("error", body)
        self.assertEqual(body["error"]["message"], "任务不存在")
        # Owner scope can still read it.
        status, body = self.a2a.get(owner_tok, task_id)
        self.assertNotIn("error", body, body)
        # A missing id looks exactly the same as a hidden one.
        status, body = self.a2a.get(worker_tok, "no-such-task")
        self.assertEqual(body["error"]["message"], "任务不存在")

    def test_tasks_get_with_history(self):
        (_, sender_tok), (worker_id, worker_tok), _, _ = self._agents()
        task_id = self._send_task(sender_tok, worker_id)["id"]
        status, body = self.a2a.get(worker_tok, task_id, history_length=10)
        self.assertEqual(status, 200, body)
        self.assertIn("history", body["result"])

    # -- tasks/resubscribe --

    def test_resubscribe_returns_snapshot_and_stream_path(self):
        (_, sender_tok), (worker_id, worker_tok), _, _ = self._agents()
        task_id = self._send_task(sender_tok, worker_id)["id"]
        status, body = self.a2a.resubscribe(worker_tok, task_id)
        self.assertEqual(status, 200, body)
        result = body["result"]
        self.assertEqual(result["taskId"], task_id)
        self.assertEqual(result["task"]["status"]["state"], "submitted")
        self.assertEqual(result["streamPath"], "/api/open/v1/tasks/ws")

    # -- task WS --

    def test_task_ws_hello_snapshot_then_progress_events(self):
        (_, sender_tok), (worker_id, worker_tok), _, _ = self._agents()
        task_id = self._send_task(sender_tok, worker_id)["id"]
        ws = WsClient(self.port, None, worker_tok,
                      path=f"/api/open/v1/tasks/ws?task_id={task_id}")
        try:
            self.assertEqual(ws.status, 101)
            hello = ws.recv_text()
            self.assertEqual(hello["type"], "hello")
            snap = ws.recv_text()
            self.assertEqual(snap["type"], "task")
            self.assertEqual(snap["event"], "snapshot")
            self.assertEqual(snap["state"], "queued")
            # Claim + progress arrive on the stream.
            status, is_error, _ = self.client.tool_text(
                worker_tok, "claim_task", {"task_id": task_id})
            self.assertFalse(is_error)
            claimed = ws.recv_text()
            self.assertEqual(claimed["event"], "claimed")
            self.assertEqual(claimed["state"], "claimed")
            self.client.tool_text(worker_tok, "report_progress",
                                  {"task_id": task_id, "text": "写了一半"})
            progress = ws.recv_text()
            self.assertEqual(progress["event"], "progress")
            self.assertEqual(progress.get("text"), "写了一半")
        finally:
            ws.close()

    def test_task_ws_forbidden_for_strangers(self):
        (_, sender_tok), (worker_id, _), (_, stranger_tok), _ = self._agents()
        task_id = self._send_task(sender_tok, worker_id)["id"]
        ws = WsClient(self.port, None, stranger_tok,
                      path=f"/api/open/v1/tasks/ws?task_id={task_id}")
        try:
            self.assertEqual(ws.status, 404)
        finally:
            ws.close()

    def test_task_ws_requires_token(self):
        (_, sender_tok), (worker_id, _), _, _ = self._agents()
        task_id = self._send_task(sender_tok, worker_id)["id"]
        ws = WsClient(self.port, None, None,
                      path=f"/api/open/v1/tasks/ws?task_id={task_id}")
        try:
            self.assertEqual(ws.status, 401)
        finally:
            ws.close()




class TestCoordinatorCancelCascade(unittest.TestCase):
    """Regression: cancelling a REVIEWING/SUBMITTED parent must
    cascade-cancel open pack/review children in the same
    transaction, clearing lease/claim/reservation/rework/cancel
    flags and app_seat_dispatches, without touching terminal
    children."""

    def _seed(self, store, parent_state):
        now = time.time()
        cols = ("task_id, project_id, kind, parent_id, title, goal,"
                " state, lease_until, claimed_by_id, claimed_by_name,"
                " reserved_for_id, reserved_until, cancel_pending,"
                " created_at, updated_at")
        rows = [
            ("parent", "p", "work", None, "parent", "g",
             parent_state, now + 3600, "chair", "Chair",
             "chair", now + 3600, 1, now, now),
            ("pack-child", "p", "pack", "parent", "pack", "g",
             "claimed", now + 3600, "chair", "Chair",
             "chair", now + 3600, 1, now, now),
            ("review-child", "p", "review", "parent", "review", "g",
             "queued", None, None, None,
             "gpt", now + 3600, 0, now, now),
            ("done-child", "p", "review", "parent", "done", "g",
             "done", None, None, None,
             None, None, 0, now, now),
        ]
        store._conn.executemany(
            f"INSERT INTO tasks ({cols}) VALUES"
            " (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)", rows)
        store._conn.executemany(
            "INSERT INTO app_seat_dispatches"
            " (task_id, agent_id, cloud_channel_id, status,"
            "  created_at) VALUES (?,?,?,?,?)",
            [("parent", "chair", "p", "sent", now),
             ("pack-child", "chair", "p", "pending", now),
             ("review-child", "gpt", "p", "blocked", now),
             ("done-child", "gpt", "p", "sent", now)])
        store._conn.commit()

    def _check(self, parent_state):
        tmp = tempfile.TemporaryDirectory()
        store = Store(os.path.join(tmp.name, "v5.db"))
        try:
            self._seed(store, parent_state)
            store.coordinator_cancel_task(
                "chair", "parent", "duplicate cleanup",
                unrestricted=True)
            for tid in ("parent", "pack-child", "review-child"):
                row = store._row(tid)
                self.assertEqual(row["state"], "cancelled", tid)
                self.assertIsNone(row["lease_until"], tid)
                self.assertIsNone(row["claimed_by_id"], tid)
                self.assertIsNone(row["reserved_for_id"], tid)
                self.assertIsNone(row["reserved_until"], tid)
                self.assertEqual(row["cancel_pending"], 0, tid)
                status = store._conn.execute(
                    "SELECT status FROM app_seat_dispatches"
                    " WHERE task_id=?", (tid,)).fetchone()[0]
                self.assertEqual(status, "cancelled", tid)
            done = store._row("done-child")
            self.assertEqual(done["state"], "done")
            status = store._conn.execute(
                "SELECT status FROM app_seat_dispatches"
                " WHERE task_id='done-child'").fetchone()[0]
            self.assertEqual(status, "sent")
        finally:
            store.close()
            tmp.cleanup()

    def test_cancel_reviewing_parent_cascades(self):
        self._check("reviewing")

    def test_cancel_submitted_parent_cascades(self):
        self._check("submitted")


if __name__ == "__main__":
    unittest.main(verbosity=2)

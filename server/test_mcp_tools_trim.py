import json
import os
import unittest
from unittest import mock

import platform as vp


class ToolsListTrimTests(unittest.TestCase):
    def setUp(self):
        self.service = vp.MCPService.__new__(vp.MCPService)
        self.service.agent_tools = {d["name"]: d for d in vp.AGENT_TOOL_DEFS}
        self.service.owner_tools = {d["name"]: d for d in vp.OWNER_TOOL_DEFS}
        self.service.coordinator_tools = {d["name"]: d for d in vp.COORDINATOR_TOOL_DEFS}
        # _call checks rate limit via the store before dispatch; a mock
        # store keeps allowlisted calls reachable without a real DB.
        self.service.store = mock.Mock()
        self.service.store.check_rate_limit.return_value = 0

    def listed(self, scopes):
        response = self.service.handle(
            {"jsonrpc": "2.0", "id": 1, "method": "tools/list", "params": {}},
            {"id": "seat", "scopes": scopes},
        )
        return {tool["name"] for tool in response["result"]["tools"]}

    def test_worker_gets_curated_catalog(self):
        names = self.listed(["agent"])
        self.assertEqual(len(names), 69)
        self.assertIn("claim_task", names)
        self.assertIn("submit_result", names)
        self.assertNotIn("agent_channel_create", names)
        self.assertNotIn("seat_set_active_instance", names)

    def test_coordinator_and_owner_keep_full_catalog(self):
        worker = self.listed(["agent"])
        coordinator = self.listed(["coordinator"])
        owner = self.listed(["owner"])
        self.assertEqual(len(coordinator), len(set(d["name"] for d in vp.AGENT_TOOL_DEFS)
                                                | set(d["name"] for d in vp.COORDINATOR_TOOL_DEFS)))
        self.assertEqual(len(owner), len(set(d["name"] for d in vp.AGENT_TOOL_DEFS)
                                         | set(d["name"] for d in vp.COORDINATOR_TOOL_DEFS)
                                         | set(d["name"] for d in vp.OWNER_TOOL_DEFS)))
        self.assertTrue(worker < coordinator < owner)

    def test_environment_allowlist_is_central_configuration(self):
        with mock.patch.dict(os.environ, {"V5_WORKER_TOOLS": "claim_task,submit_result"}):
            self.assertEqual(self.listed(["agent"]), {"claim_task", "submit_result"})

    def test_unlisted_agent_tool_is_still_rejected(self):
        # ChatGPT P1-1 r1: prove a real agent-scope tool that exists but
        # is NOT in the Worker allowlist is rejected at tools/call, not
        # merely hidden from tools/list. agent_channel_create is a real
        # agent-scope tool outside the allowlist.
        self.assertIn("agent_channel_create", self.service.agent_tools)
        self.assertNotIn("agent_channel_create", vp._worker_tool_names())
        response = self.service.handle(
            {"jsonrpc": "2.0", "id": 2, "method": "tools/call",
             "params": {"name": "agent_channel_create", "arguments": {}}},
            {"id": "seat", "scopes": ["agent"]},
        )
        self.assertTrue(response["result"]["isError"])
        error = json.loads(response["result"]["content"][0]["text"])
        self.assertEqual(error["code"], "unknown_tool")

    def test_allowlisted_tool_still_reaches_dispatch(self):
        # The allowlist must not block the tools Workers are meant to
        # call: an allowlisted call reaches _dispatch instead of being
        # rejected as unknown_tool.
        with mock.patch.object(self.service, "_dispatch",
                               return_value={"ok": True}) as dispatched:
            response = self.service.handle(
                {"jsonrpc": "2.0", "id": 3, "method": "tools/call",
                 "params": {"name": "claim_task",
                            "arguments": {"task_id": "x"}}},
                {"id": "seat", "scopes": ["agent"]},
            )
        dispatched.assert_called_once()
        self.assertFalse(response["result"]["isError"])

    def test_allowlisted_github_tools_still_reach_dispatch(self):
        # The Worker allowlist includes the GitHub read/push/CI tools
        # Workers need for dev work; they must not be blocked.
        for name in ("github_read_file", "github_commit_files",
                     "github_get_workflow_logs", "github_get_pr"):
            self.assertIn(name, vp._worker_tool_names())
            with mock.patch.object(self.service, "_dispatch",
                                   return_value={"ok": True}) as dispatched:
                response = self.service.handle(
                    {"jsonrpc": "2.0", "id": 4, "method": "tools/call",
                     "params": {"name": name, "arguments": {}}},
                    {"id": "seat", "scopes": ["agent"]},
                )
            dispatched.assert_called_once()
            self.assertFalse(response["result"]["isError"])

    def test_coordinator_can_still_call_unlisted_agent_tool(self):
        # The allowlist binds Workers only; coordinator/owner callers
        # keep the full catalog.
        with mock.patch.object(self.service, "_dispatch",
                               return_value={"ok": True}) as dispatched:
            response = self.service.handle(
                {"jsonrpc": "2.0", "id": 5, "method": "tools/call",
                 "params": {"name": "agent_channel_create", "arguments": {}}},
                {"id": "seat", "scopes": ["agent", "coordinator"]},
            )
        dispatched.assert_called_once()
        self.assertFalse(response["result"]["isError"])


    def test_configured_owner_tool_cannot_escalate_worker(self):
        # P1-1 规格修订 §3 交集语义：把 coordinator/owner 工具（如 start_task、
        # decide_task）写进 V5_WORKER_TOOLS，Worker 仍既看不到也调不通；
        # 底层 scope 门先行拒绝，白名单绝不提权。
        self.assertIn("start_task", self.service.coordinator_tools)
        self.assertIn("start_task", self.service.owner_tools)
        with mock.patch.dict(
                os.environ,
                {"V5_WORKER_TOOLS": "claim_task,start_task,decide_task"}):
            self.assertEqual(self.listed(["agent"]), {"claim_task"})
            for name in ("start_task", "decide_task"):
                response = self.service.handle(
                    {"jsonrpc": "2.0", "id": 6, "method": "tools/call",
                     "params": {"name": name, "arguments": {}}},
                    {"id": "seat", "scopes": ["agent"]},
                )
                self.assertTrue(response["result"]["isError"])
                error = json.loads(response["result"]["content"][0]["text"])
                self.assertEqual(error["code"], "unknown_tool")

    def test_empty_allowlist_config_falls_back_to_default(self):
        # P1-1 规格修订 §4 空值约定：未设置、空串、仅空白/逗号，一律回退
        # 内置 58 项默认基线（含 get_work_context 和号池管理工具），绝不出现空白名单把 Worker 全部锁死。
        default = frozenset(vp._DEFAULT_WORKER_TOOL_NAMES)
        self.assertEqual(len(default), 58)
        self.assertEqual(vp._worker_tool_names(), default)
        for value in ("", " ", " , , ", ",,,"):
            with mock.patch.dict(os.environ, {"V5_WORKER_TOOLS": value}):
                self.assertEqual(vp._worker_tool_names(), default)
                self.assertEqual(len(self.listed(["agent"])), 58)

    def test_unknown_tool_names_in_config_are_ignored(self):
        # P1-1 规格修订 §4：配置了不存在的工具名，不得导致服务崩溃，
        # 忽略即可；白名单内工具照常可用。
        with mock.patch.dict(
                os.environ,
                {"V5_WORKER_TOOLS": "claim_task,no_such_tool_xyz"}):
            self.assertEqual(self.listed(["agent"]), {"claim_task"})
            with mock.patch.object(self.service, "_dispatch",
                                   return_value={"ok": True}) as dispatched:
                response = self.service.handle(
                    {"jsonrpc": "2.0", "id": 7, "method": "tools/call",
                     "params": {"name": "claim_task", "arguments": {}}},
                    {"id": "seat", "scopes": ["agent"]},
                )
            dispatched.assert_called_once()
            self.assertFalse(response["result"]["isError"])


if __name__ == "__main__":
    unittest.main()

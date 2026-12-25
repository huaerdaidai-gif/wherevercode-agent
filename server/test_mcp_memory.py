#!/usr/bin/env python3
"""Tests for WhereverCode MCP memory & handoff tools (task 163881ca).

Covers:
1. Tool discovery and strict argument validation.
2. Task handoff & seat note CRUD, listing, filtering, pagination.
3. Superseding (correction) and invalidation chains.
4. Secret/token rejection without false positives on git commit SHAs.
5. Scope & authorization isolation: task-to-task, project-to-project,
   seat-to-seat, channel-scoped coordinator grants, and grant revocation.
6. Two-round continuity E2E (develop -> changes_requested -> rework)
   driven purely through WhereverCode MCP tools, with fencing intact.
"""
import unittest

from test_platform import ServerMixin


class TestMCPMemory(ServerMixin, unittest.TestCase):
    def setUp(self):
        self.start_server()
        self.owner_id, self.owner_tok = self.make_owner()
        self.dev_a_id, self.dev_a_tok = self.make_agent(name="manus")
        self.dev_b_id, self.dev_b_tok = self.make_agent(name="trae")
        self.rev_id, self.rev_tok = self.make_agent(name="xiaodou")
        self.coord_id, self.coord_tok = self.make_agent(
            scope="coordinator", name="coord")

    def tearDown(self):
        self.stop_server()

    def _call(self, token, name, args):
        return self.client.tool_text(token, name, args)

    def _call_ok(self, token, name, args):
        status, is_error, res = self._call(token, name, args)
        self.assertEqual(status, 200, (name, res))
        self.assertFalse(is_error, (name, res))
        return res

    def _create_channel(self, name, members=()):
        res = self._call_ok(self.owner_tok, "agent_channel_create", {"name": name})
        cid = res["id"] if "id" in res else res["channel"]["id"]
        for aid in members:
            self._call_ok(self.owner_tok, "agent_channel_add_member",
                          {"channel_id": cid, "agent_id": aid})
        return cid

    def _start_task(self, project_id, agent_id, goal="实现功能",
                    reviewer_id=None, channel_id=None, token=None):
        args = {"project_id": project_id, "goal": goal, "agent": agent_id}
        if reviewer_id is not None:
            args["reviewer"] = reviewer_id
        if channel_id is not None:
            args["cloud_channel_id"] = channel_id
            args["channel_id"] = channel_id
        res = self._call_ok(token or self.owner_tok, "start_task", args)
        return res["task"]["task_id"]

    # -- 1. Discovery & validation ---------------------------------------------

    def test_memory_tools_listed_and_reject_unknown_args(self):
        _, body = self.client.rpc("tools/list", token=self.dev_a_tok)
        names = {t["name"] for t in body["result"]["tools"]}
        for expected in (
            "memory_write_handoff", "memory_write_note",
            "memory_list", "memory_get", "memory_invalidate",
        ):
            self.assertIn(expected, names)

        status, is_error, res = self._call(
            self.dev_a_tok, "memory_list", {"bogus": 1})
        self.assertEqual(status, 200)  # P0-1: business rejection is HTTP 200 + isError
        self.assertTrue(is_error)
        self.assertIn("未知参数", str(res))

    # -- 2. CRUD, listing, filtering, pagination -------------------------------

    def test_handoff_and_seat_note_crud_list_and_pagination(self):
        tid = self._start_task("proj-alpha", self.dev_a_id, goal="Alpha 任务")
        h1 = self._call_ok(self.dev_a_tok, "memory_write_handoff", {
            "task_id": tid,
            "done": "完成了数据库表设计",
            "tried": "尝试过复用 task_events，但需要结构化字段",
            "failed": "直接塞 JSON 到 summary 会破坏结果上限",
            "remaining": "补齐权限测试和文档",
            "branch": "feat/mcp-memory-20261207",
            "commit_sha": "c54c912398ca587ccf3edd82d7eb2ad8c64fe590",
            "tags": ["db", "round1"],
        })
        e1 = h1["entry"]
        self.assertEqual(e1["scope_type"], "task_handoff")
        self.assertEqual(e1["project_id"], "proj-alpha")
        self.assertEqual(e1["task_id"], tid)
        self.assertEqual(e1["task_round"], 1)
        self.assertEqual(e1["author_id"], self.dev_a_id)
        self.assertEqual(e1["author_name"], "manus")
        self.assertEqual(e1["status"], "active")
        self.assertEqual(e1["done"], "完成了数据库表设计")
        self.assertEqual(e1["tags"], ["db", "round1"])
        self.assertIn("事实源", h1["note"])

        n1 = self._call_ok(self.dev_a_tok, "memory_write_note", {
            "project_id": "proj-alpha",
            "title": "仓库测试命令约定",
            "content": "运行 python3 -m unittest test_mcp_memory.py 验证",
            "tags": ["convention"],
        })
        ne1 = n1["entry"]
        self.assertEqual(ne1["scope_type"], "seat_note")
        self.assertEqual(ne1["project_id"], "proj-alpha")
        self.assertEqual(ne1["title"], "仓库测试命令约定")

        # memory_get
        got = self._call_ok(self.dev_a_tok, "memory_get",
                            {"memory_id": e1["memory_id"]})
        self.assertEqual(got["entry"]["memory_id"], e1["memory_id"])
        self.assertEqual(got["entry"]["remaining"], "补齐权限测试和文档")

        # memory_list by scope / tag / pagination
        all_list = self._call_ok(self.dev_a_tok, "memory_list",
                                 {"project_id": "proj-alpha"})
        self.assertEqual(all_list["total"], 2)
        self.assertEqual(len(all_list["entries"]), 2)

        only_handoff = self._call_ok(self.dev_a_tok, "memory_list", {
            "scope": "task_handoff", "task_id": tid})
        self.assertEqual(only_handoff["total"], 1)
        self.assertEqual(only_handoff["entries"][0]["memory_id"], e1["memory_id"])

        by_tag = self._call_ok(self.dev_a_tok, "memory_list", {
            "project_id": "proj-alpha", "tag": "convention"})
        self.assertEqual(by_tag["total"], 1)
        self.assertEqual(by_tag["entries"][0]["memory_id"], ne1["memory_id"])

        page1 = self._call_ok(self.dev_a_tok, "memory_list", {
            "project_id": "proj-alpha", "limit": 1, "offset": 0})
        self.assertEqual(len(page1["entries"]), 1)
        self.assertTrue(page1["has_more"])
        page2 = self._call_ok(self.dev_a_tok, "memory_list", {
            "project_id": "proj-alpha", "limit": 1, "offset": 1})
        self.assertEqual(len(page2["entries"]), 1)
        self.assertFalse(page2["has_more"])
        self.assertNotEqual(page1["entries"][0]["memory_id"],
                            page2["entries"][0]["memory_id"])

    # -- 3. Supersede & invalidate --------------------------------------------

    def test_supersede_and_invalidate_lifecycle(self):
        t1 = self._start_task("proj-alpha", self.dev_a_id, goal="Task 1")
        t2 = self._start_task("proj-alpha", self.dev_a_id, goal="Task 2")

        m1 = self._call_ok(self.dev_a_tok, "memory_write_handoff", {
            "task_id": t1, "done": "初版方案", "remaining": "待验证",
        })["entry"]["memory_id"]

        # Cross-task supersede must be rejected
        status, is_error, _ = self._call(
            self.dev_a_tok, "memory_write_handoff", {
                "task_id": t2, "done": "跨任务取代", "remaining": "x",
                "supersedes_id": m1,
            })
        self.assertEqual(status, 200)  # P0-1: business rejection is HTTP 200 + isError
        self.assertTrue(is_error)

        # Same-task supersede succeeds
        m2 = self._call_ok(self.dev_a_tok, "memory_write_handoff", {
            "task_id": t1, "done": "修正后方案", "remaining": "已验证",
            "supersedes_id": m1,
        })["entry"]
        self.assertEqual(m2["supersedes_id"], m1)

        old = self._call_ok(self.dev_a_tok, "memory_get",
                            {"memory_id": m1})["entry"]
        self.assertEqual(old["status"], "superseded")
        self.assertEqual(old["superseded_by"], m2["memory_id"])

        # Default list hides superseded; include_invalidated shows both
        active_only = self._call_ok(self.dev_a_tok, "memory_list", {
            "scope": "task_handoff", "task_id": t1})
        self.assertEqual([e["memory_id"] for e in active_only["entries"]],
                         [m2["memory_id"]])
        with_hist = self._call_ok(self.dev_a_tok, "memory_list", {
            "scope": "task_handoff", "task_id": t1,
            "include_invalidated": True})
        self.assertEqual(with_hist["total"], 2)

        # Invalidate active entry
        inv = self._call_ok(self.dev_a_tok, "memory_invalidate", {
            "memory_id": m2["memory_id"], "reason": "需求变更，旧交接作废",
        })
        self.assertTrue(inv["invalidated"])
        self.assertEqual(inv["entry"]["status"], "invalidated")
        self.assertEqual(inv["entry"]["invalidated_by"], self.dev_a_id)
        self.assertEqual(inv["entry"]["invalidation_reason"], "需求变更，旧交接作废")

        # Re-invalidating fails with 409
        status, is_error, _ = self._call(
            self.dev_a_tok, "memory_invalidate", {
                "memory_id": m2["memory_id"], "reason": "重复作废",
            })
        self.assertEqual(status, 200)  # P0-1: business rejection is HTTP 200 + isError
        self.assertTrue(is_error)

    # -- 4. Secret rejection --------------------------------------------------

    def test_secret_rejection_and_commit_sha_allowed(self):
        tid = self._start_task("proj-sec", self.dev_a_id, goal="Secret guard")
        secrets_samples = [
            "token is v5_abcdefghijklmnopqrstuvwxyz1234567890ABCDEFG",
            "oauth oauth_abcdefghijklmnopqrstuvwxyz1234567890",
            "webhook " + "whsec_" + "abcdefghijklmnopqrstuvwxyz1234567890",
            "github ghp_1234567890abcdefghij1234567890abcdef",
            "pat github_pat_1234567890abcdefghij1234567890",
            "openai sk-proj-1234567890abcdefghij1234567890",
            "Authorization: Bearer eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiIxMjM0NTYifQ.sig1234567890abc",
            "-----BEGIN RSA PRIVATE KEY-----\nMIIE...",
            "execution_nonce=1c74d19b38f5decb687cd34972a153da",
            "api_key=super_secret_value_1234567890",
        ]
        for sample in secrets_samples:
            status, is_error, res = self._call(
                self.dev_a_tok, "memory_write_handoff", {
                    "task_id": tid, "done": sample, "remaining": "next",
                })
            self.assertEqual(status, 200, (sample, res))  # P0-1
            self.assertTrue(is_error, sample)

        # Tokens/credentials stuffed into commit_sha must also be rejected
        commit_sha_secret_samples = [
            "v5_abcdefghijklmnopqrstuvwxyz1234567890ABCDEFG",
            "oauth_abcdefghijklmnopqrstuvwxyz1234567890",
            "whsec_" + "abcdefghijklmnopqrstuvwxyz1234567890",
            "ghp_1234567890abcdefghij1234567890abcdef",
            "github_pat_1234567890abcdefghij1234567890",
            "sk-proj-1234567890abcdefghij1234567890",
            "execution_nonce=1c74d19b38f5decb687cd34972a153da",
            "api_key=super_secret_value_1234567890",
            "not-a-valid-hex-commit-sha",
        ]
        for bad_sha in commit_sha_secret_samples:
            status, is_error, res = self._call(
                self.dev_a_tok, "memory_write_handoff", {
                    "task_id": tid,
                    "done": "normal progress",
                    "remaining": "next",
                    "commit_sha": bad_sha,
                })
            self.assertEqual(status, 200, (bad_sha, res))  # P0-1
            self.assertTrue(is_error, bad_sha)

        # Redacted placeholder and real 40-char git SHA must be allowed
        ok = self._call_ok(self.dev_a_tok, "memory_write_handoff", {
            "task_id": tid,
            "done": "基于 c54c912398ca587ccf3edd82d7eb2ad8c64fe590 完成改动，api_key=REDACTED",
            "remaining": "继续补测试",
            "commit_sha": "c54c912398ca587ccf3edd82d7eb2ad8c64fe590",
        })
        self.assertEqual(ok["entry"]["commit_sha"],
                         "c54c912398ca587ccf3edd82d7eb2ad8c64fe590")

    # -- 5. Scope & authorization isolation -----------------------------------

    def test_task_project_and_seat_isolation(self):
        t_a1 = self._start_task("proj-A", self.dev_a_id, goal="A1")
        t_a2 = self._start_task("proj-A", self.dev_a_id, goal="A2")
        t_b1 = self._start_task("proj-B", self.dev_b_id, goal="B1")

        h_a1 = self._call_ok(self.dev_a_tok, "memory_write_handoff", {
            "task_id": t_a1, "done": "A1 done", "remaining": "A1 rem",
        })["entry"]["memory_id"]
        h_a2 = self._call_ok(self.dev_a_tok, "memory_write_handoff", {
            "task_id": t_a2, "done": "A2 done", "remaining": "A2 rem",
        })["entry"]["memory_id"]
        h_b1 = self._call_ok(self.dev_b_tok, "memory_write_handoff", {
            "task_id": t_b1, "done": "B1 done", "remaining": "B1 rem",
        })["entry"]["memory_id"]

        # Task-to-task isolation within the same project
        list_a1 = self._call_ok(self.dev_a_tok, "memory_list", {
            "scope": "task_handoff", "task_id": t_a1})
        self.assertEqual([e["memory_id"] for e in list_a1["entries"]], [h_a1])
        list_a2 = self._call_ok(self.dev_a_tok, "memory_list", {
            "scope": "task_handoff", "task_id": t_a2})
        self.assertEqual([e["memory_id"] for e in list_a2["entries"]], [h_a2])

        # Cross-project read/write/get/list denied for dev_a on proj-B
        status, is_error, _ = self._call(self.dev_a_tok, "memory_write_handoff", {
            "task_id": t_b1, "done": "hijack", "remaining": "x"})
        self.assertEqual(status, 200)  # P0-1: business rejection is HTTP 200 + isError
        self.assertTrue(is_error)

        status, is_error, _ = self._call(self.dev_a_tok, "memory_write_note", {
            "project_id": "proj-B", "title": "偷写", "content": "越权"})
        self.assertEqual(status, 200)  # P0-1: business rejection is HTTP 200 + isError
        self.assertTrue(is_error)

        status, is_error, _ = self._call(self.dev_a_tok, "memory_list", {
            "project_id": "proj-B"})
        self.assertEqual(status, 200)  # P0-1: business rejection is HTTP 200 + isError
        self.assertTrue(is_error)

        status, is_error, _ = self._call(self.dev_a_tok, "memory_get", {
            "memory_id": h_b1})
        self.assertEqual(status, 200)  # P0-1: business rejection is HTTP 200 + isError
        self.assertTrue(is_error)

        # Unfiltered memory_list never leaks proj-B to dev_a
        dev_a_all = self._call_ok(self.dev_a_tok, "memory_list", {})
        seen_ids = {e["memory_id"] for e in dev_a_all["entries"]}
        self.assertIn(h_a1, seen_ids)
        self.assertIn(h_a2, seen_ids)
        self.assertNotIn(h_b1, seen_ids)

        # Seat notes are private between ordinary agents even in same project
        t_a_shared = self._start_task("proj-A", self.dev_b_id, goal="B in A")
        self.assertTrue(t_a_shared)
        note_a = self._call_ok(self.dev_a_tok, "memory_write_note", {
            "project_id": "proj-A", "title": "manus 私有笔记",
            "content": "只属于 manus",
        })["entry"]["memory_id"]
        status, is_error, _ = self._call(self.dev_b_tok, "memory_get", {
            "memory_id": note_a})
        self.assertEqual(status, 200)  # P0-1: business rejection is HTTP 200 + isError
        self.assertTrue(is_error)
        dev_b_notes = self._call_ok(self.dev_b_tok, "memory_list", {
            "scope": "seat_note", "project_id": "proj-A"})
        self.assertEqual(dev_b_notes["entries"], [])

        # Owner can audit both projects and seat notes
        owner_got = self._call_ok(self.owner_tok, "memory_get", {
            "memory_id": note_a})
        self.assertEqual(owner_got["entry"]["memory_id"], note_a)

    def test_channel_scoped_coordinator_grant_and_revocation(self):
        ch1 = self._create_channel("proj-ch1", members=(self.dev_a_id, self.coord_id))
        ch2 = self._create_channel("proj-ch2", members=(self.dev_b_id,))

        self._call_ok(self.owner_tok, "coordinator_grant", {
            "agent_id": self.coord_id,
            "project_id": "proj-G",
            "cloud_channel_id": ch1,
        })

        t1 = self._start_task("proj-G", self.dev_a_id, goal="ch1 task",
                              channel_id=ch1, token=self.coord_tok)
        t2 = self._start_task("proj-G", self.dev_b_id, goal="ch2 task",
                              channel_id=ch2, token=self.owner_tok)

        h1 = self._call_ok(self.dev_a_tok, "memory_write_handoff", {
            "task_id": t1, "done": "ch1 work", "remaining": "ch1 rem",
        })["entry"]["memory_id"]
        h2 = self._call_ok(self.dev_b_tok, "memory_write_handoff", {
            "task_id": t2, "done": "ch2 work", "remaining": "ch2 rem",
        })["entry"]["memory_id"]

        # Channel-scoped coordinator sees ch1, not ch2
        coord_list = self._call_ok(self.coord_tok, "memory_list", {
            "project_id": "proj-G"})
        self.assertEqual([e["memory_id"] for e in coord_list["entries"]], [h1])

        status, is_error, _ = self._call(self.coord_tok, "memory_get", {
            "memory_id": h2})
        self.assertEqual(status, 200)  # P0-1: business rejection is HTTP 200 + isError
        self.assertTrue(is_error)

        # Non-member dev_a cannot write a seat_note tagged to ch2
        status, is_error, _ = self._call(self.dev_a_tok, "memory_write_note", {
            "project_id": "proj-G", "channel_id": ch2,
            "title": "越权频道", "content": "不应成功",
        })
        self.assertEqual(status, 200)  # P0-1: business rejection is HTTP 200 + isError
        self.assertTrue(is_error)

        # Revoke coordinator grant -> coordinator loses read & creator-task write fails closed
        self._call_ok(self.owner_tok, "coordinator_revoke", {
            "agent_id": self.coord_id,
            "project_id": "proj-G",
            "cloud_channel_id": ch1,
        })

        status, is_error, _ = self._call(self.coord_tok, "memory_list", {
            "project_id": "proj-G"})
        self.assertEqual(status, 200)  # P0-1: business rejection is HTTP 200 + isError
        self.assertTrue(is_error)

        status, is_error, res = self._call(self.dev_a_tok, "memory_write_handoff", {
            "task_id": t1, "done": "撤权后写", "remaining": "应被拒",
        })
        self.assertEqual(status, 200)  # P0-1: business rejection is HTTP 200 + isError
        self.assertTrue(is_error)
        self.assertIn("授权已撤销", str(res))

    # -- 6. Two-round continuity E2E (develop -> reject -> rework) ------------

    def test_two_round_handoff_e2e_v5_tools_only(self):
        tid = self._start_task(
            "proj-e2e", self.dev_a_id,
            goal="实现两轮接续功能并补齐边界校验",
            reviewer_id=self.rev_id,
        )

        # === Round 1: Cloud agent (manus) claims, checks empty memory, works, writes handoff, submits ===
        claim1 = self._call_ok(self.dev_a_tok, "claim_task", {"task_id": tid})
        gen1 = claim1["execution_generation"]
        nonce1 = claim1["execution_nonce"]
        self.assertEqual(gen1, 1)
        self.assertIn("memory_list", claim1["task"]["instructions"])

        before_r1 = self._call_ok(self.dev_a_tok, "memory_list", {
            "scope": "task_handoff", "task_id": tid})
        self.assertEqual(before_r1["entries"], [])

        handoff_r1 = self._call_ok(self.dev_a_tok, "memory_write_handoff", {
            "task_id": tid,
            "done": "R1 实现了核心主流程与基础单测",
            "tried": "尝试过缓存到进程内存，但云端重启会丢",
            "failed": "空输入边界还没来得及补单测",
            "remaining": "如被审查打回，重点补齐空输入与异常路径校验",
            "branch": "feat/e2e-memory-r1",
            "commit_sha": "1111111111111111111111111111111111111111",
            "tags": ["round1"],
        })["entry"]

        # Verify memory write did NOT touch task fencing (version / attempt unchanged)
        task_after_mem = self.store.get_task(tid)
        self.assertEqual(task_after_mem["version"], claim1["task"]["version"])
        self.assertEqual(task_after_mem["attempt"], 1)

        sub1 = self._call_ok(self.dev_a_tok, "submit_result", {
            "task_id": tid,
            "summary": "R1 完成主流程",
            "branch": "feat/e2e-memory-r1",
            "commit": "1111111111111111111111111111111111111111",
            "execution_generation": gen1,
            "execution_nonce": nonce1,
        })
        self.assertTrue(sub1.get("ok") or "task" in sub1, sub1)

        # === Review Round 1: xiaodou claims review, reads developer's handoff, requests changes ===
        rev_tasks = self._call_ok(self.rev_tok, "list_my_tasks", {})["tasks"]
        rev_id_1 = next(t["task_id"] for t in rev_tasks if t["kind"] == "review")
        rev_claim1 = self._call_ok(self.rev_tok, "claim_task", {"task_id": rev_id_1})

        # Reviewer can read parent work task's handoff for context
        rev_seen_handoff = self._call_ok(self.rev_tok, "memory_list", {
            "scope": "task_handoff", "task_id": tid})
        self.assertEqual(len(rev_seen_handoff["entries"]), 1)
        self.assertEqual(rev_seen_handoff["entries"][0]["memory_id"],
                         handoff_r1["memory_id"])

        self._call_ok(self.rev_tok, "submit_result", {
            "task_id": rev_id_1,
            "verdict": "changes_requested",
            "summary": "请补齐空输入校验及对应单测",
            "execution_generation": rev_claim1["execution_generation"],
            "execution_nonce": rev_claim1["execution_nonce"],
        })

        # === Round 2 (fresh cloud session): manus lists tasks, claims Round 2, reads R1 handoff first ===
        r2_tasks = self._call_ok(self.dev_a_tok, "list_my_tasks", {})["tasks"]
        r2_task = next(t for t in r2_tasks if t["task_id"] == tid)
        self.assertEqual(r2_task["round"], 2)
        self.assertEqual(r2_task["state"], "queued")
        rework = self._call_ok(self.dev_a_tok, "claim_task", {"task_id": tid})
        gen2 = rework["execution_generation"]
        nonce2 = rework["execution_nonce"]
        self.assertEqual(gen2, 2)
        self.assertEqual(rework["task"]["round"], 2)
        self.assertIn("空输入校验", rework["task"]["review_feedback"])
        self.assertIn("memory_list", rework["task"]["instructions"])

        # Step 1 of Round 2: read R1 handoff via WhereverCode MCP only
        r2_read = self._call_ok(self.dev_a_tok, "memory_list", {
            "scope": "task_handoff", "task_id": tid})
        self.assertEqual(len(r2_read["entries"]), 1)
        prev = r2_read["entries"][0]
        self.assertEqual(prev["memory_id"], handoff_r1["memory_id"])
        self.assertEqual(prev["task_round"], 1)
        self.assertIn("核心主流程", prev["done"])
        self.assertIn("空输入边界", prev["failed"])
        self.assertEqual(prev["branch"], "feat/e2e-memory-r1")

        # Write Round 2 handoff superseding Round 1
        handoff_r2 = self._call_ok(self.dev_a_tok, "memory_write_handoff", {
            "task_id": tid,
            "done": "R2 按 R1 交接与 review_feedback 补齐了空输入校验与单测",
            "tried": "沿用 R1 分支增量修复，避免重复踩内存缓存坑",
            "failed": "无",
            "remaining": "等待复审通过",
            "branch": "feat/e2e-memory-r1",
            "commit_sha": "2222222222222222222222222222222222222222",
            "tags": ["round2"],
            "supersedes_id": prev["memory_id"],
        })["entry"]
        self.assertEqual(handoff_r2["task_round"], 2)
        self.assertEqual(handoff_r2["supersedes_id"], prev["memory_id"])

        # Fencing intact: stale gen1/nonce1 is still rejected on submit_result
        status, is_error, _ = self._call(self.dev_a_tok, "submit_result", {
            "task_id": tid,
            "summary": "stale replay",
            "branch": "feat/e2e-memory-r1",
            "commit": "2222222222222222222222222222222222222222",
            "execution_generation": gen1,
            "execution_nonce": nonce1,
        })
        self.assertEqual(status, 200)  # P0-1: business rejection is HTTP 200 + isError
        self.assertTrue(is_error)

        # Valid gen2/nonce2 succeeds
        self._call_ok(self.dev_a_tok, "submit_result", {
            "task_id": tid,
            "summary": "R2 补齐空输入校验及单测",
            "branch": "feat/e2e-memory-r1",
            "commit": "2222222222222222222222222222222222222222",
            "execution_generation": gen2,
            "execution_nonce": nonce2,
        })

        # Review Round 2 approves
        rev_tasks_2 = self._call_ok(self.rev_tok, "list_my_tasks", {})["tasks"]
        rev_id_2 = next(
            t["task_id"] for t in rev_tasks_2
            if t["kind"] == "review" and t["state"] == "queued"
        )
        rev_claim2 = self._call_ok(self.rev_tok, "claim_task", {"task_id": rev_id_2})
        self._call_ok(self.rev_tok, "submit_result", {
            "task_id": rev_id_2,
            "verdict": "approve",
            "summary": "R2 边界校验已补齐，批准通过",
            "execution_generation": rev_claim2["execution_generation"],
            "execution_nonce": rev_claim2["execution_nonce"],
        })

        final_task = self._call_ok(self.owner_tok, "get_task",
                                   {"task_id": tid})["task"]
        self.assertEqual(final_task["state"], "approved")
        self.assertEqual(final_task["round"], 2)

        # Full history preserves R1 (superseded) -> R2 (active)
        full_hist = self._call_ok(self.dev_a_tok, "memory_list", {
            "scope": "task_handoff", "task_id": tid,
            "include_invalidated": True})
        self.assertEqual(full_hist["total"], 2)
        by_id = {e["memory_id"]: e for e in full_hist["entries"]}
        self.assertEqual(by_id[handoff_r1["memory_id"]]["status"], "superseded")
        self.assertEqual(by_id[handoff_r1["memory_id"]]["superseded_by"],
                         handoff_r2["memory_id"])
        self.assertEqual(by_id[handoff_r2["memory_id"]]["status"], "active")


if __name__ == "__main__":
    unittest.main()

package wherevercode.agent.ui.supervisor

import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import wherevercode.agent.core.agent.PlatformChannelMcpTransport
import wherevercode.agent.core.agent.PlatformHttpClient

class SupervisorDecisionTest {

    @Test
    fun `buildArguments enforces strict schema whitelist and rejects blank reason`() {
        val args = SupervisorDecisionInput.buildArguments(
            taskId = "task-123",
            action = SupervisorDecisionAction.DONE,
            rawReason = "  核验通过，确认完成  ",
            expectedVersion = 7,
        )
        assertEquals("task-123", args.getString("task_id"))
        assertEquals("done", args.getString("action"))
        assertEquals("核验通过，确认完成", args.getString("reason"))
        assertEquals(7, args.getInt("expected_version"))
        assertEquals(4, args.length())

        val cancelArgs = SupervisorDecisionInput.buildArguments(
            taskId = "task-456",
            action = SupervisorDecisionAction.CANCEL,
            rawReason = "需求变更取消",
            expectedVersion = null,
        )
        assertEquals("cancel", cancelArgs.getString("action"))
        assertFalse(cancelArgs.has("expected_version"))
        assertEquals(3, cancelArgs.length())

        try {
            SupervisorDecisionInput.buildArguments("task-123", SupervisorDecisionAction.DONE, "   ")
            fail("blank reason must be rejected")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains("裁定理由"))
        }

        try {
            SupervisorDecisionInput.buildArguments("", SupervisorDecisionAction.CANCEL, "valid")
            fail("blank taskId must be rejected")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains("任务编号"))
        }
    }

    @Test
    fun `parseList and mergePendingDecisions deduplicate and exclude non-pending tasks`() {
        val listRoot = JSONObject(
            """
            {
              "tasks": [
                {
                  "task_id": "t-pending-1",
                  "title": "云端待决单",
                  "state": "needs_decision",
                  "assignee_id": "agy",
                  "assignee_name": "AGY",
                  "round": 2,
                  "max_rounds": 3,
                  "decision_reason": "released",
                  "version": 5,
                  "updated_at": 1796220000
                },
                {
                  "task_id": "t-done",
                  "title": "已完成单",
                  "state": "done",
                  "version": 6
                }
              ]
            }
            """.trimIndent(),
        )
        val listed = SupervisorDecisionJson.parseList(listRoot)
        assertEquals(2, listed.size)
        assertTrue(listed[0].isNeedsDecision)
        assertFalse(listed[1].isNeedsDecision)
        assertEquals("执行者已释放任务，等待机主决定", listed[0].displayDecisionReason)

        val seats = listOf(
            SupervisorSeat(
                id = "agy",
                name = "AGY",
                presenceState = "online",
                lastActionAt = null,
                currentTask = SupervisorCurrentTask(
                    id = "t-pending-1",
                    title = "重复的待决单",
                    status = "needs_decision",
                    claimedAt = null,
                    leaseExpiresAt = null,
                    lastProgressAt = null,
                ),
                queuedCount = 0,
            ),
            SupervisorSeat(
                id = "codex",
                name = "Codex",
                presenceState = "online",
                lastActionAt = null,
                currentTask = SupervisorCurrentTask(
                    id = "t-pending-2",
                    title = "席位里的待决单",
                    status = "needs_decision",
                    claimedAt = null,
                    leaseExpiresAt = null,
                    lastProgressAt = null,
                    version = 3,
                    decisionReason = "no_reviewer",
                ),
                queuedCount = 0,
            ),
        )

        val merged = SupervisorDecisionJson.mergePendingDecisions(listed, seats)
        assertEquals(2, merged.size)
        assertEquals("t-pending-1", merged[0].id)
        assertEquals("云端待决单", merged[0].title)
        assertEquals(5, merged[0].version)
        assertEquals("t-pending-2", merged[1].id)
        assertEquals("未指定审查者，等待机主决定", merged[1].displayDecisionReason)
    }

    @Test
    fun `parseDecisionResult rejects ok false and missing state without faking success`() {
        val okJson = JSONObject(
            """{"ok":true,"state":"done","task":{"task_id":"t1","title":"单1","state":"done","version":8}}""",
        )
        val res = SupervisorDecisionJson.parseDecisionResult("t1", okJson)
        assertEquals("t1", res.taskId)
        assertEquals("done", res.state)
        assertEquals("已完成", res.task?.displayStateLabel)
        assertFalse(res.task!!.isNeedsDecision)

        try {
            SupervisorDecisionJson.parseDecisionResult("t1", JSONObject("""{"ok":false,"error":"权限不足"}"""))
            fail("ok=false must throw")
        } catch (e: IllegalStateException) {
            assertEquals("权限不足", e.message)
        }

        try {
            SupervisorDecisionJson.parseDecisionResult("t1", JSONObject("""{"ok":true}"""))
            fail("missing state must throw")
        } catch (e: IllegalStateException) {
            assertTrue(e.message!!.contains("状态"))
        }
    }

    @Test
    fun `provider loads pending decisions and calls decide_task with owner semantics`() = runBlocking {
        val recordedCalls = mutableListOf<Pair<String, JSONObject>>()
        var decideShouldFail = false
        val fakeClient = object : PlatformHttpClient {
            override fun postJson(url: String, bearerToken: String, bodyJson: String): String {
                val req = JSONObject(bodyJson)
                val params = req.getJSONObject("params")
                val toolName = params.getString("name")
                val args = params.getJSONObject("arguments")
                recordedCalls += toolName to args

                val payload: JSONObject = when (toolName) {
                    "agent_channel_list" -> JSONObject("""{"channels":[{"id":"ch-v5","name":"V5","kind":"channel"}]}""")
                    "supervision_card" -> JSONObject(
                        """{"cards":[{"agent_id":"agy","name":"AGY","queued_count":1}]}""",
                    )
                    "list_tasks" -> JSONObject(
                        """{"tasks":[{"task_id":"e298","title":"待裁定云端任务","state":"needs_decision","assignee_name":"AGY","round":1,"max_rounds":3,"decision_reason":"released","version":6}]}""",
                    )
                    "decide_task" -> {
                        if (decideShouldFail) {
                            return wrapMcpError("任务当前状态是已完成，不需要决定")
                        }
                        val nextState = if (args.getString("action") == "done") "done" else "cancelled"
                        JSONObject(
                            """{"ok":true,"state":"$nextState","task":{"task_id":"${args.getString("task_id")}","title":"待裁定云端任务","state":"$nextState","version":7}}""",
                        )
                    }
                    else -> JSONObject("{}")
                }
                return wrapMcpOk(payload)
            }
        }

        val transport = PlatformChannelMcpTransport(
            tokenProvider = { "owner-test-token" },
            httpClient = fakeClient,
            endpoint = "https://example.invalid/api/open/v1/mcp",
        )
        val provider = PlatformSupervisorProvider(transport)

        val snapshot = provider.loadSnapshot()
        assertEquals(1, snapshot.pendingDecisions.size)
        assertEquals(1, snapshot.summary.needsDecisionTasks)
        assertEquals("e298", snapshot.pendingDecisions[0].id)
        assertNull(snapshot.seats[0].currentTask)

        val doneResult = provider.decideTask(
            taskId = "e298",
            action = SupervisorDecisionAction.DONE,
            reason = "双端验证通过",
            expectedVersion = 6,
        )
        assertEquals("done", doneResult.state)
        assertEquals("done", doneResult.task?.state)
        val decideCall = recordedCalls.last { it.first == "decide_task" }
        assertEquals("e298", decideCall.second.getString("task_id"))
        assertEquals("done", decideCall.second.getString("action"))
        assertEquals("双端验证通过", decideCall.second.getString("reason"))
        assertEquals(6, decideCall.second.getInt("expected_version"))

        val cancelResult = provider.decideTask(
            taskId = "e298",
            action = SupervisorDecisionAction.CANCEL,
            reason = "取消测试",
            expectedVersion = 7,
        )
        assertEquals("cancelled", cancelResult.state)

        // 失败时必须暴露平台真实错误，不得假成功。
        decideShouldFail = true
        try {
            provider.decideTask("e298", SupervisorDecisionAction.DONE, "重复裁定", 7)
            fail("platform error must propagate")
        } catch (e: Exception) {
            assertTrue("actual: ${e.message}", e.message!!.contains("任务当前状态是已完成，不需要决定"))
        }
    }

    @Test
    fun `provider loadTaskDetail parses get_task envelope`() = runBlocking {
        val fakeClient = object : PlatformHttpClient {
            override fun postJson(url: String, bearerToken: String, bodyJson: String): String {
                val req = JSONObject(bodyJson)
                val toolName = req.getJSONObject("params").getString("name")
                val payload = when (toolName) {
                    "get_task" -> JSONObject(
                        """{"task":{"task_id":"e298","title":"待裁定云端任务","state":"needs_decision","assignee_name":"AGY","version":9,"decision_reason":"rounds_exceeded"}}""",
                    )
                    else -> JSONObject("{}")
                }
                return wrapMcpOk(payload)
            }
        }
        val transport = PlatformChannelMcpTransport(
            tokenProvider = { "owner-test-token" },
            httpClient = fakeClient,
            endpoint = "https://example.invalid/api/open/v1/mcp",
        )
        val provider = PlatformSupervisorProvider(transport)
        val detail = provider.loadTaskDetail("e298")
        assertEquals("e298", detail?.id)
        assertEquals(true, detail?.isNeedsDecision)
        assertEquals(9, detail?.version)
        assertEquals("已达最大返工轮次，等待机主决定", detail?.displayDecisionReason)
    }

    @Test
    fun `task diff json parses truncation fallback and diff line kinds`() {
        val raw = JSONObject(
            """
            {
              "ok": true,
              "task_id": "t-diff",
              "review_task_id": "r-diff",
              "review_state": "queued",
              "task_state": "reviewing",
              "task_version": 4,
              "repo": "huaerdaidai-gif/wherevercode-agent",
              "base": "main",
              "head": "abcdef123456",
              "source": "platform_patch",
              "source_label": "平台本地 Patch 兜底",
              "fallback_reason": "未配置 V5_GITHUB_TOKEN",
              "can_submit_verdict": true,
              "can_decide": false,
              "total_files": 2,
              "returned_files": 1,
              "files_truncated": true,
              "total_additions": 3,
              "total_deletions": 1,
              "truncated": true,
              "truncation_reason": "patch 超过截断阈值",
              "files": [
                {
                  "filename": "android/App.kt",
                  "status": "modified",
                  "additions": 3,
                  "deletions": 1,
                  "patch": "@@ -1,2 +1,3 @@\n-val old = 1\n+val new = 2\n context",
                  "patch_truncated": true,
                  "patch_total_chars": 2000,
                  "patch_returned_chars": 1000,
                  "binary_or_omitted": false
                }
              ]
            }
            """.trimIndent(),
        )
        val parsed = SupervisorTaskDiffJson.parse("t-diff", raw)
        assertEquals(SupervisorDiffSource.PLATFORM_PATCH, parsed.source)
        assertEquals("平台本地 Patch 兜底", parsed.sourceLabel)
        assertTrue(parsed.truncated)
        assertTrue(parsed.canSubmitVerdict)
        assertEquals(1, parsed.files.size)
        val kinds = parsed.files[0].parsedLines.map { it.kind }
        assertEquals(
            listOf(
                SupervisorDiffLineKind.HUNK,
                SupervisorDiffLineKind.REMOVED,
                SupervisorDiffLineKind.ADDED,
                SupervisorDiffLineKind.CONTEXT,
            ),
            kinds,
        )
    }

    @Test
    fun `provider loads task diff and submits changes_requested verdict with summary`() = runBlocking {
        val recordedCalls = mutableListOf<Pair<String, JSONObject>>()
        val fakeClient = object : PlatformHttpClient {
            override fun postJson(url: String, bearerToken: String, bodyJson: String): String {
                val req = JSONObject(bodyJson)
                val params = req.getJSONObject("params")
                val toolName = params.getString("name")
                val args = params.optJSONObject("arguments") ?: JSONObject()
                recordedCalls.add(toolName to args)
                val payload = when (toolName) {
                    "get_task_diff" -> JSONObject(
                        """{"ok":true,"task_id":"t-1","review_task_id":"r-1","review_state":"queued","task_state":"reviewing","source":"github_compare","can_submit_verdict":true,"files":[{"filename":"a.kt","status":"added","additions":1,"deletions":0,"patch":"@@ -0,0 +1,1 @@\n+hello"}]}""",
                    )
                    "claim_task" -> JSONObject("""{"execution_generation":2,"execution_nonce":"nonce-xyz"}""")
                    "submit_result" -> JSONObject("""{"ok":true,"state":"done","note":"结论已转给实现方，任务已打回返工。"}""")
                    else -> JSONObject("{}")
                }
                return wrapMcpOk(payload)
            }
        }
        val transport = PlatformChannelMcpTransport(
            tokenProvider = { "rev-test-token" },
            httpClient = fakeClient,
            endpoint = "https://example.invalid/api/open/v1/mcp",
        )
        val provider = PlatformSupervisorProvider(transport)
        val diff = provider.loadTaskDiff("t-1")
        assertEquals(SupervisorDiffSource.GITHUB_COMPARE, diff.source)
        assertEquals("a.kt", diff.files.firstOrNull()?.filename)

        val result = provider.submitReviewVerdict(
            reviewTaskId = "r-1",
            reviewState = "queued",
            verdict = SupervisorReviewVerdict.CHANGES_REQUESTED,
            summary = "请补充边界单测",
        )
        assertEquals(SupervisorReviewVerdict.CHANGES_REQUESTED, result.verdict)
        val submitCall = recordedCalls.last { it.first == "submit_result" }
        assertEquals("r-1", submitCall.second.getString("task_id"))
        assertEquals("changes_requested", submitCall.second.getString("verdict"))
        assertEquals("请补充边界单测", submitCall.second.getString("summary"))
        assertEquals(2, submitCall.second.getInt("execution_generation"))
        assertEquals("nonce-xyz", submitCall.second.getString("execution_nonce"))
    }

    @Test
    fun reviewVerdictInputValidationAndUnavailableDiff() {
        var threw = false
        try {
            SupervisorReviewVerdictInput.validateSummary("   \n  ")
        } catch (_: IllegalArgumentException) {
            threw = true
        }
        assertTrue(threw)

        val approveArgs = SupervisorReviewVerdictInput.buildSubmitVerdictArgs(
            reviewTaskId = "r-ok",
            verdict = SupervisorReviewVerdict.APPROVE,
            rawSummary = "  LGTM，双端对齐  ",
        )
        assertEquals("r-ok", approveArgs.getString("task_id"))
        assertEquals("approve", approveArgs.getString("verdict"))
        assertEquals("LGTM，双端对齐", approveArgs.getString("summary"))

        val reworkArgs = SupervisorReviewVerdictInput.buildRequestReworkArgs(
            taskId = "t-rework",
            rawReason = "请补全空态提示",
            expectedVersion = 5,
        )
        assertEquals("t-rework", reworkArgs.getString("task_id"))
        assertEquals("请补全空态提示", reworkArgs.getString("reason"))
        assertEquals(5, reworkArgs.getInt("expected_version"))

        val emptyDiff = SupervisorTaskDiffJson.parse(
            fallbackTaskId = "t-empty",
            root = JSONObject(
                """
                {
                  "ok": true,
                  "task_id": "t-empty",
                  "source": "unavailable",
                  "fallback_reason": "平台未存本地 Patch",
                  "files": []
                }
                """.trimIndent(),
            ),
        )
        assertEquals(SupervisorDiffSource.UNAVAILABLE, emptyDiff.source)
        assertEquals(0, emptyDiff.files.size)
        assertFalse(emptyDiff.truncated)
    }

    private fun wrapMcpOk(payload: JSONObject): String {
        val text = payload.toString()
        return JSONObject()
            .put("jsonrpc", "2.0")
            .put("id", "1")
            .put(
                "result",
                JSONObject()
                    .put("isError", false)
                    .put(
                        "content",
                        org.json.JSONArray().put(JSONObject().put("type", "text").put("text", text)),
                    ),
            )
            .toString()
    }

    private fun wrapMcpError(message: String): String =
        JSONObject()
            .put("jsonrpc", "2.0")
            .put("id", "1")
            .put(
                "result",
                JSONObject()
                    .put("isError", true)
                    .put(
                        "content",
                        org.json.JSONArray().put(JSONObject().put("type", "text").put("text", message)),
                    ),
            )
            .toString()
}

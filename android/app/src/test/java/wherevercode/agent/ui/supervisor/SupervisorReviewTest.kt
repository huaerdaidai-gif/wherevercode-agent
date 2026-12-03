package wherevercode.agent.ui.supervisor

import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import wherevercode.agent.core.agent.PlatformChannelMcpTransport
import wherevercode.agent.core.agent.PlatformHttpClient

class SupervisorReviewTest {

    @Test
    fun `buildSubmitVerdictArguments enforces strict schema whitelist and rejects blank feedback or credentials`() {
        val args = SupervisorReviewInput.buildSubmitVerdictArguments(
            reviewTaskId = "rev-101",
            verdict = SupervisorReviewVerdict.APPROVE,
            rawFeedback = "  代码与测试核验通过  ",
            executionGeneration = 2,
            executionNonce = "nonce-abc123",
            expectedVersion = 4,
        )
        assertEquals("rev-101", args.getString("task_id"))
        assertEquals("approve", args.getString("verdict"))
        assertEquals("代码与测试核验通过", args.getString("summary"))
        assertEquals(2, args.getInt("execution_generation"))
        assertEquals("nonce-abc123", args.getString("execution_nonce"))
        assertEquals(4, args.getInt("expected_version"))
        assertEquals(6, args.length())

        val changesArgs = SupervisorReviewInput.buildSubmitVerdictArguments(
            reviewTaskId = "rev-102",
            verdict = SupervisorReviewVerdict.CHANGES_REQUESTED,
            rawFeedback = "缺少边界测试",
            executionGeneration = 1,
            executionNonce = "nonce-xyz",
            expectedVersion = null,
        )
        assertEquals("changes_requested", changesArgs.getString("verdict"))
        assertFalse(changesArgs.has("expected_version"))
        assertEquals(5, changesArgs.length())

        try {
            SupervisorReviewInput.buildSubmitVerdictArguments("rev-101", SupervisorReviewVerdict.APPROVE, "   ", 1, "nonce")
            fail("blank feedback must be rejected")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains("审查意见"))
        }

        try {
            SupervisorReviewInput.buildSubmitVerdictArguments("rev-101", SupervisorReviewVerdict.APPROVE, "ok", 0, "nonce")
            fail("non-positive generation must be rejected")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains("execution_generation"))
        }

        try {
            SupervisorReviewInput.buildSubmitVerdictArguments("rev-101", SupervisorReviewVerdict.APPROVE, "ok", 1, "  ")
            fail("blank nonce must be rejected")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains("execution_nonce"))
        }
    }

    @Test
    fun `pickActiveReviewSubtask prefers latest queued then claimed and ignores terminal subtasks`() {
        val subtasks = listOf(
            SupervisorReviewSubtask(id = "rev-old-done", kind = "review", state = "done", round = 1),
            SupervisorReviewSubtask(id = "rev-cancelled", kind = "review", state = "cancelled", round = 2),
            SupervisorReviewSubtask(id = "rev-claimed-r2", kind = "review", state = "claimed", round = 2),
            SupervisorReviewSubtask(id = "rev-queued-r3", kind = "review", state = "queued", round = 3),
        )
        val picked = SupervisorReviewJson.pickActiveReviewSubtask(subtasks)
        assertEquals("rev-queued-r3", picked.id)

        val onlyClaimed = listOf(
            SupervisorReviewSubtask(id = "rev-old-done", kind = "review", state = "done", round = 1),
            SupervisorReviewSubtask(id = "rev-claimed-r2", kind = "review", state = "claimed", round = 2),
        )
        assertEquals("rev-claimed-r2", SupervisorReviewJson.pickActiveReviewSubtask(onlyClaimed).id)

        try {
            SupervisorReviewJson.pickActiveReviewSubtask(
                listOf(
                    SupervisorReviewSubtask(id = "rev-done", kind = "review", state = "done", round = 1),
                    SupervisorReviewSubtask(id = "rev-cancelled", kind = "review", state = "cancelled", round = 2),
                ),
            )
            fail("terminal-only subtasks must fail")
        } catch (e: IllegalStateException) {
            assertTrue(e.message!!.contains("未找到"))
        }
    }

    @Test
    fun `mergePendingReviews deduplicates and keeps only reviewing tasks`() {
        val listed = SupervisorDecisionJson.parseList(
            JSONObject(
                """
                {
                  "tasks": [
                    {"task_id": "w-rev-1", "title": "云端待审单", "state": "reviewing", "assignee_name": "AGY", "reviewer_name": "Muse", "version": 4},
                    {"task_id": "w-done", "title": "已完成单", "state": "done", "version": 5}
                  ]
                }
                """.trimIndent(),
            ),
        )
        val seats = listOf(
            SupervisorSeat(
                id = "agy",
                name = "AGY",
                presenceState = "online",
                lastActionAt = 1796220000.0,
                currentTask = SupervisorCurrentTask(
                    id = "w-rev-1",
                    title = "云端待审单",
                    status = "reviewing",
                    claimedAt = null,
                    leaseExpiresAt = null,
                    lastProgressAt = null,
                    version = 4,
                ),
                queuedCount = 0,
            ),
            SupervisorSeat(
                id = "codex",
                name = "Codex",
                presenceState = "online",
                lastActionAt = 1796220000.0,
                currentTask = SupervisorCurrentTask(
                    id = "w-rev-2",
                    title = "席位待审单",
                    status = "reviewing",
                    claimedAt = null,
                    leaseExpiresAt = null,
                    lastProgressAt = null,
                    version = 3,
                ),
                queuedCount = 0,
            ),
        )
        val merged = SupervisorDecisionJson.mergePendingReviews(listed, seats)
        assertEquals(2, merged.size)
        assertEquals(listOf("w-rev-1", "w-rev-2"), merged.map { it.id })
        assertTrue(merged.all { it.isReviewing && it.isActionable })
    }

    @Test
    fun `provider submitReviewVerdict executes list claim submit flow and propagates real errors`() = runBlocking {
        val calls = mutableListOf<Pair<String, JSONObject>>()
        var claimOmitNonce = false
        var submitStaleError = false

        val fakeClient = object : PlatformHttpClient {
            override fun postJson(url: String, bearerToken: String, bodyJson: String): String {
                val req = JSONObject(bodyJson)
                val params = req.getJSONObject("params")
                val toolName = params.getString("name")
                val args = params.getJSONObject("arguments")
                calls.add(toolName to args)

                return when (toolName) {
                    "list_channels" -> wrapMcpOk(JSONObject("""{"channels":[{"id":"ch-v5","kind":"group","participants":["agy","muse"]}]}"""))
                    "supervision_card" -> wrapMcpOk(JSONObject("""{"cards":[{"agent_id":"agy","name":"AGY","queued_count":0}]}"""))
                    "list_tasks" -> {
                        if (args.optString("kind") == "review") {
                            wrapMcpOk(
                                JSONObject(
                                    """
                                    {
                                      "tasks": [
                                        {"task_id": "rev-old", "parent_id": "work-05a1", "kind": "review", "state": "done", "round": 1, "version": 3},
                                        {"task_id": "rev-active", "parent_id": "work-05a1", "kind": "review", "state": "queued", "round": 2, "version": 2}
                                      ]
                                    }
                                    """.trimIndent(),
                                ),
                            )
                        } else if (args.optString("state") == "reviewing") {
                            wrapMcpOk(
                                JSONObject(
                                    """{"tasks":[{"task_id":"work-05a1","title":"待审任务","state":"reviewing","assignee_name":"AGY","reviewer_name":"Muse","version":5}]}""",
                                ),
                            )
                        } else {
                            wrapMcpOk(JSONObject("""{"tasks":[]}"""))
                        }
                    }
                    "claim_task" -> {
                        if (claimOmitNonce) {
                            wrapMcpOk(
                                JSONObject(
                                    """{"task":{"task_id":"rev-active","version":3},"lease_seconds":7200,"execution_generation":1}""",
                                ),
                            )
                        } else {
                            wrapMcpOk(
                                JSONObject(
                                    """{"task":{"task_id":"rev-active","version":3},"lease_seconds":7200,"execution_generation":2,"execution_nonce":"nonce-998877"}""",
                                ),
                            )
                        }
                    }
                    "submit_result" -> {
                        if (submitStaleError) {
                            wrapMcpError("本审查单绑定的提交已变更：旧审查结论已失效，拒绝迟到结论")
                        } else {
                            val verdict = args.getString("verdict")
                            val note = if (verdict == "approve") "结论已记录，团队流程会据此继续。" else "结论已转给实现方，任务已打回返工。"
                            wrapMcpOk(JSONObject("""{"ok":true,"state":"done","note":"$note"}"""))
                        }
                    }
                    else -> wrapMcpOk(JSONObject("{}"))
                }
            }
        }

        val transport = PlatformChannelMcpTransport(
            tokenProvider = { "owner-test-token" },
            httpClient = fakeClient,
            endpoint = "https://example.invalid/api/open/v1/mcp",
        )
        val provider = PlatformSupervisorProvider(transport)

        // 1) loadSnapshot 应拉取并统计 pendingReviews
        val snapshot = provider.loadSnapshot()
        assertEquals(1, snapshot.pendingReviews.size)
        assertEquals("work-05a1", snapshot.pendingReviews.first().id)
        assertEquals(1, snapshot.summary.reviewingTasks)

        // 2) approve 完整 3 步流程：list_tasks(kind=review) -> claim_task -> submit_result(verdict=approve)
        calls.clear()
        val approveResult = provider.submitReviewVerdict(
            workTaskId = "work-05a1",
            verdict = SupervisorReviewVerdict.APPROVE,
            feedback = "核验通过，可以收口",
        )
        assertEquals("work-05a1", approveResult.workTaskId)
        assertEquals("rev-active", approveResult.reviewTaskId)
        assertEquals(SupervisorReviewVerdict.APPROVE, approveResult.verdict)
        assertEquals("done", approveResult.state)
        assertEquals(2, approveResult.executionGeneration)
        assertEquals(listOf("list_tasks", "claim_task", "submit_result"), calls.map { it.first })
        assertEquals("review", calls[0].second.getString("kind"))
        assertEquals("work-05a1", calls[0].second.getString("parent_task_id"))
        assertEquals("rev-active", calls[1].second.getString("task_id"))
        assertEquals(2, calls[1].second.getInt("expected_version"))
        assertEquals("rev-active", calls[2].second.getString("task_id"))
        assertEquals("approve", calls[2].second.getString("verdict"))
        assertEquals("核验通过，可以收口", calls[2].second.getString("summary"))
        assertEquals(2, calls[2].second.getInt("execution_generation"))
        assertEquals("nonce-998877", calls[2].second.getString("execution_nonce"))
        assertEquals(3, calls[2].second.getInt("expected_version"))

        // 3) changes_requested 完整 3 步流程
        calls.clear()
        val changesResult = provider.submitReviewVerdict(
            workTaskId = "work-05a1",
            verdict = SupervisorReviewVerdict.CHANGES_REQUESTED,
            feedback = "请补齐错误透传测试",
        )
        assertEquals(SupervisorReviewVerdict.CHANGES_REQUESTED, changesResult.verdict)
        assertEquals("changes_requested", calls[2].second.getString("verdict"))
        assertEquals("请补齐错误透传测试", calls[2].second.getString("summary"))

        // 4) claim_task 缺失 execution_nonce（同席他会话已领）：必须中断报错，绝不调用 submit_result
        calls.clear()
        claimOmitNonce = true
        try {
            provider.submitReviewVerdict("work-05a1", SupervisorReviewVerdict.APPROVE, "重试")
            fail("missing execution_nonce must abort before submit_result")
        } catch (e: IllegalStateException) {
            assertTrue(e.message!!.contains("execution_nonce"))
        }
        assertEquals(listOf("list_tasks", "claim_task"), calls.map { it.first })

        // 5) submit_result 返回平台 stale_review 错误：必须原样透传
        calls.clear()
        claimOmitNonce = false
        submitStaleError = true
        try {
            provider.submitReviewVerdict("work-05a1", SupervisorReviewVerdict.APPROVE, "迟到结论")
            fail("stale_review error must propagate")
        } catch (e: Exception) {
            assertTrue(e.message!!.contains("旧审查结论已失效"))
        }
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
                    .put("content", org.json.JSONArray().put(JSONObject().put("type", "text").put("text", text))),
            )
            .toString()
    }

    private fun wrapMcpError(message: String): String = JSONObject()
        .put("jsonrpc", "2.0")
        .put("id", "1")
        .put(
            "result",
            JSONObject()
                .put("isError", true)
                .put("content", org.json.JSONArray().put(JSONObject().put("type", "text").put("text", message))),
        )
        .toString()
}

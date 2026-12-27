package wherevercode.agent.ui.supervisor

import java.io.IOException
import kotlinx.coroutines.test.runTest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import wherevercode.agent.core.agent.PlatformChannelMcpTransport
import wherevercode.agent.core.agent.PlatformHttpClient

/**
 * 监督 provider 契约单测（审计跟进 F-1）：
 * 1. mock MCP client 覆盖：工具名 `supervision_card`、空参数调用、返回快照到模型的映射；
 * 2. scope 分支：owner/coordinator 可见、Agent 拒绝的响应在 App 侧的处理；
 * 3. 催办前置条件：无当前任务的席位不允许发送催办；
 * 4. 阈值边界：900 秒边界不判停摆/超过判停摆，600 秒边界不告急/低于告急；
 * 5. `device_groups` 缺失或滞后时的兜底解析。
 */
class PlatformSupervisorProviderTest {

    private data class RecordedCall(
        val url: String,
        val bearerToken: String,
        val toolName: String,
        val arguments: JSONObject,
    )

    private class FakeMcpHttpClient(
        private val handler: (RecordedCall) -> String,
    ) : PlatformHttpClient {
        val calls = mutableListOf<RecordedCall>()

        override fun postJson(url: String, bearerToken: String, bodyJson: String): String {
            val req = JSONObject(bodyJson)
            val params = req.optJSONObject("params") ?: JSONObject()
            val call = RecordedCall(
                url = url,
                bearerToken = bearerToken,
                toolName = params.optString("name", ""),
                arguments = params.optJSONObject("arguments") ?: JSONObject(),
            )
            calls += call
            return handler(call)
        }
    }

    private fun toolSuccessEnvelope(payload: JSONObject): String =
        JSONObject().apply {
            put("jsonrpc", "2.0")
            put("id", "1")
            put(
                "result",
                JSONObject().apply {
                    put(
                        "content",
                        JSONArray().put(
                            JSONObject().apply {
                                put("type", "text")
                                put("text", payload.toString())
                            },
                        ),
                    )
                    put("isError", false)
                },
            )
        }.toString()

    private fun toolErrorEnvelope(message: String): String =
        JSONObject().apply {
            put("jsonrpc", "2.0")
            put("id", "1")
            put(
                "result",
                JSONObject().apply {
                    put(
                        "content",
                        JSONArray().put(
                            JSONObject().apply {
                                put("type", "text")
                                put("text", message)
                            },
                        ),
                    )
                    put("isError", true)
                },
            )
        }.toString()

    private fun defaultChannelListPayload(): JSONObject = JSONObject(
        """{"channels":[{"id":"ch-dm","name":"DM","kind":"dm"},{"id":"ch-team","name":"Team","kind":"group"}]}""",
    )

    private fun makeProvider(
        token: String = "owner-secret-token",
        preferredChannelId: String = "",
        handler: (RecordedCall) -> String,
    ): Pair<PlatformSupervisorProvider, FakeMcpHttpClient> {
        val http = FakeMcpHttpClient(handler)
        val transport = PlatformChannelMcpTransport(
            tokenProvider = { token },
            httpClient = http,
            endpoint = "https://platform.example.test/api/open/v1/mcp",
        )
        return PlatformSupervisorProvider(transport, preferredChannelId) to http
    }

    @Test
    fun `rename seat id calls owner tool with expected arguments and returns migration result`() = runTest {
        val (provider, http) = makeProvider { call ->
            assertEquals("rename_seat_id", call.toolName)
            toolSuccessEnvelope(
                JSONObject(
                    """{"old_id":"seat-old","new_id":"seat-new","alias_expires_at":"2027-01-10T00:00:00Z"}""",
                ),
            )
        }

        val result = provider.renameSeatId("seat-old", "seat-new")

        assertEquals("seat-old", http.calls.single().arguments.getString("old_id"))
        assertEquals("seat-new", http.calls.single().arguments.getString("new_id"))
        assertEquals("seat-old", result.oldId)
        assertEquals("seat-new", result.newId)
        assertEquals("2027-01-10T00:00:00Z", result.aliasExpiresAt)
    }

    @Test
    fun `rename seat id propagates provider rejection without reporting success`() = runTest {
        val (provider, http) = makeProvider { call ->
            assertEquals("rename_seat_id", call.toolName)
            toolSuccessEnvelope(JSONObject("""{"ok":false,"error":"席位有进行中任务，暂不能迁移"}"""))
        }

        try {
            provider.renameSeatId("seat-old", "seat-new")
            fail("Expected server rejection to be surfaced")
        } catch (e: IllegalStateException) {
            assertEquals("席位有进行中任务，暂不能迁移", e.message)
        }
        assertEquals(1, http.calls.size)
    }

    @Test
    fun `rename seat id propagates MCP tool errors`() = runTest {
        val (provider, _) = makeProvider { call ->
            assertEquals("rename_seat_id", call.toolName)
            toolErrorEnvelope("仅 owner 可以迁移席位 ID")
        }

        try {
            provider.renameSeatId("seat-old", "seat-new")
            fail("Expected MCP tool error to be surfaced")
        } catch (e: IOException) {
            assertTrue(e.message.orEmpty().contains("仅 owner 可以迁移席位 ID"))
        }
    }

    // 1. mock MCP client：工具名 supervision_card、空参数调用、返回快照到模型的映射
    @Test
    fun `loadSnapshot calls supervision_card with empty arguments and maps snapshot`() = runTest {
        val now = 1_800_000_000.0
        val cardPayload = JSONObject(
            """
            {
              "cards": [
                {
                  "agent_id": "agy",
                  "name": "AGY",
                  "presence": {"state": "online", "last_action_at": 1799999950},
                  "current_task": {
                    "task_id": "task-1",
                    "title": "F-1 单测",
                    "state": "claimed",
                    "claimed_at": 1799999000,
                    "lease_expires_at": 1800003600,
                    "last_progress_at": 1799999900
                  },
                  "queued_count": 2,
                  "stalled": false,
                  "lease_expiring": false,
                  "turn": {
                    "state": "running",
                    "stage": "tests",
                    "device_id": "xiaomi12",
                    "device_name": "Xiaomi 12",
                    "steps_total": 4,
                    "steps_done": 3,
                    "current_step": "run unit tests",
                    "message": "3/4 done",
                    "last_activity_at": 1799999980,
                    "last_report_at": 1799999990,
                    "stale": false,
                    "paused": false,
                    "online": true,
                    "healthy": true,
                    "agent_kind": "cli",
                    "task_id": "task-1"
                  }
                },
                {
                  "agent_id": "muse",
                  "name": "Muse",
                  "presence": {"state": "online", "last_action_at": 1799999990},
                  "current_task": {
                    "task_id": "task-2",
                    "title": "审查",
                    "state": "reviewing",
                    "claimed_at": 1799998000,
                    "lease_expires_at": 1800005000,
                    "last_progress_at": 1799999900
                  },
                  "queued_count": 1,
                  "stalled": true,
                  "lease_expiring": false
                },
                {
                  "agent_id": "codex",
                  "name": "Mac Codex",
                  "current_task": {
                    "task_id": "task-3",
                    "title": "待拍板",
                    "state": "needs_decision",
                    "claimed_at": 1799998500,
                    "lease_expires_at": 1800005000,
                    "last_progress_at": 1799999950
                  },
                  "queued_count": 0,
                  "stalled": false,
                  "lease_expiring": false
                }
              ],
              "device_groups": [
                {
                  "device_id": "xiaomi12",
                  "device_name": "Xiaomi 12",
                  "online": true,
                  "healthy": true,
                  "agent_count": 1,
                  "active_agent_count": 1,
                  "last_report_at": 1799999990,
                  "stale": false,
                  "agents": [
                    {
                      "agent_id": "agy",
                      "agent_name": "AGY",
                      "state": "running",
                      "stage": "tests",
                      "device_id": "xiaomi12",
                      "device_name": "Xiaomi 12",
                      "steps_total": 4,
                      "steps_done": 3,
                      "current_step": "run unit tests",
                      "message": "3/4 done",
                      "last_report_at": 1799999990,
                      "last_activity_at": 1799999980,
                      "stale": false,
                      "paused": false,
                      "online": true,
                      "healthy": true,
                      "agent_kind": "cli",
                      "task_id": "task-1"
                    }
                  ]
                }
              ]
            }
            """.trimIndent(),
        )

        val (provider, http) = makeProvider(preferredChannelId = "ch-team") { call ->
            when (call.toolName) {
                "agent_channel_list" -> toolSuccessEnvelope(defaultChannelListPayload())
                "supervision_card" -> toolSuccessEnvelope(cardPayload)
                "list_tasks" -> toolSuccessEnvelope(JSONObject("""{"tasks":[]}"""))
                else -> fail("Unexpected tool call: ${call.toolName}") as Nothing
            }
        }

        val snapshot = provider.loadSnapshot()

        val cardCall = http.calls.firstOrNull { it.toolName == "supervision_card" }
        assertNotNull("Expected supervision_card tool call", cardCall)
        assertEquals(0, cardCall!!.arguments.length())

        assertEquals(3, snapshot.seats.size)
        val agy = snapshot.seats.first { it.id == "agy" }
        assertEquals("AGY", agy.name)
        assertEquals("online", agy.presenceState)
        assertEquals("task-1", agy.currentTask?.id)
        assertEquals("F-1 单测", agy.currentTask?.title)
        assertEquals("claimed", agy.currentTask?.status)
        assertEquals(2, agy.queuedCount)
        assertEquals("running", agy.displayTurnState)
        assertEquals("tests", agy.displayStage)
        assertEquals("xiaomi12", agy.deviceId)
        assertEquals("Xiaomi 12", agy.deviceName)
        assertEquals(75, agy.verifiedProgressPercent)
        assertEquals("run unit tests", agy.currentStep)
        assertEquals("3/4 done", agy.progressMessage)
        assertEquals("task-1", agy.turnTaskId)
        assertFalse(agy.isStalled(now))

        assertEquals(1, snapshot.deviceGroups.size)
        val group = snapshot.deviceGroups.single()
        assertEquals("xiaomi12", group.id)
        assertEquals("Xiaomi 12", group.name)
        assertEquals(true, group.online)
        assertEquals(true, group.healthy)
        assertEquals(1, group.agentCount)
        assertEquals(1, group.activeAgentCount)
        assertFalse(group.stale)
        assertEquals("agy", group.agents.single().id)
        assertEquals(75, group.agents.single().percent)

        assertEquals(3, snapshot.summary.totalSeats)
        assertEquals(1, snapshot.summary.workingTasks)
        assertEquals(1, snapshot.summary.reviewingTasks)
        assertEquals(1, snapshot.summary.needsDecisionTasks)
        assertEquals(3, snapshot.summary.queuedTasks)
        assertEquals(1, snapshot.summary.stalledSeats)
    }

    @Test
    fun `needs decision summary matches merged pending detail list`() = runTest {
        val cardPayload = JSONObject(
            """{"summary":{"total_seats":1,"working_tasks":0,"reviewing_tasks":0,"needs_decision_tasks":99,"queued_tasks":0,"stalled_seats":0},"cards":[{"agent_id":"agy","name":"AGY","current_task":{"task_id":"card-decision","title":"席位卡待决","state":"needs_decision"}}]}""",
        )
        val listedPayload = JSONObject(
            """{"tasks":[{"task_id":"listed-decision","title":"列表待决","state":"needs_decision"},{"task_id":"queued-task","title":"排队任务","state":"queued"}]}""",
        )
        val (provider, _) = makeProvider { call ->
            when (call.toolName) {
                "agent_channel_list" -> toolSuccessEnvelope(defaultChannelListPayload())
                "supervision_card" -> toolSuccessEnvelope(cardPayload)
                "list_tasks" -> toolSuccessEnvelope(listedPayload)
                else -> fail("Unexpected tool call: ${call.toolName}") as Nothing
            }
        }

        val snapshot = provider.loadSnapshot()

        assertEquals(2, snapshot.pendingDecisions.size)
        assertEquals(2, snapshot.summary.needsDecisionTasks)
        assertEquals(
            setOf("card-decision", "listed-decision"),
            snapshot.pendingDecisions.map { it.id }.toSet(),
        )
    }

    @Test
    fun `list task failure keeps server pending decision total`() = runTest {
        val cardPayload = JSONObject(
            """{"summary":{"total_seats":1,"working_tasks":0,"reviewing_tasks":0,"needs_decision_tasks":99,"queued_tasks":0,"stalled_seats":0},"cards":[{"agent_id":"agy","name":"AGY","current_task":{"task_id":"card-decision","title":"席位卡待决","state":"needs_decision"}}]}""",
        )
        val (provider, _) = makeProvider { call ->
            when (call.toolName) {
                "agent_channel_list" -> toolSuccessEnvelope(defaultChannelListPayload())
                "supervision_card" -> toolSuccessEnvelope(cardPayload)
                "list_tasks" -> toolErrorEnvelope("list_tasks unavailable")
                else -> fail("Unexpected tool call: ${call.toolName}") as Nothing
            }
        }

        val snapshot = provider.loadSnapshot()

        assertEquals(99, snapshot.summary.needsDecisionTasks)
        assertEquals(1, snapshot.pendingDecisions.size)
    }

    @Test
    fun `capped decision list keeps server pending decision total`() = runTest {
        val cardPayload = JSONObject(
            """{"summary":{"total_seats":1,"working_tasks":0,"reviewing_tasks":0,"needs_decision_tasks":99,"queued_tasks":0,"stalled_seats":0},"cards":[{"agent_id":"agy","name":"AGY","current_task":{"task_id":"card-decision","title":"席位卡待决","state":"needs_decision"}}]}""",
        )
        val listedArray = JSONArray()
        repeat(50) { index ->
            listedArray.put(JSONObject().apply {
                put("task_id", "listed-decision-$index")
                put("title", "列表待决 $index")
                put("state", "needs_decision")
            })
        }
        val listedPayload = JSONObject().put("tasks", listedArray)
        val (provider, _) = makeProvider { call ->
            when (call.toolName) {
                "agent_channel_list" -> toolSuccessEnvelope(defaultChannelListPayload())
                "supervision_card" -> toolSuccessEnvelope(cardPayload)
                "list_tasks" -> toolSuccessEnvelope(listedPayload)
                else -> fail("Unexpected tool call: ${call.toolName}") as Nothing
            }
        }

        val snapshot = provider.loadSnapshot()

        assertEquals(99, snapshot.summary.needsDecisionTasks)
        assertEquals(51, snapshot.pendingDecisions.size)
    }

    // 2. scope 分支：owner/coordinator 可见、Agent 拒绝的响应在 App 侧的处理
    @Test
    fun `owner and coordinator scopes receive supervision snapshot while agent scope error surfaces honestly`() = runTest {
        val visiblePayload = JSONObject(
            """{"cards":[{"agent_id":"agy","name":"AGY","queued_count":0}],"device_groups":[]}""",
        )

        for (scopeToken in listOf("owner_tok", "coordinator_tok")) {
            val (provider, _) = makeProvider(token = scopeToken) { call ->
                when (call.toolName) {
                    "agent_channel_list" -> toolSuccessEnvelope(defaultChannelListPayload())
                    "supervision_card" -> toolSuccessEnvelope(visiblePayload)
                    "list_tasks" -> toolSuccessEnvelope(JSONObject("""{"tasks":[]}"""))
                    else -> fail("Unexpected tool: ${call.toolName}") as Nothing
                }
            }
            val snap = provider.loadSnapshot()
            assertEquals("Scope $scopeToken should see seats", 1, snap.seats.size)
            assertEquals("agy", snap.seats.single().id)
        }

        val agentToken = "agent_secret_tok"
        val (agentProvider, http) = makeProvider(token = agentToken) { call ->
            when (call.toolName) {
                "agent_channel_list" -> toolSuccessEnvelope(defaultChannelListPayload())
                "supervision_card" -> toolErrorEnvelope("请求失败：未知工具")
                else -> fail("Unexpected tool: ${call.toolName}") as Nothing
            }
        }

        try {
            agentProvider.loadSnapshot()
            fail("Agent scope rejection must throw IOException instead of returning an empty snapshot")
        } catch (e: IOException) {
            val msg = e.message.orEmpty()
            assertTrue("Expected server rejection text, got: $msg", msg.contains("未知工具"))
            assertFalse("Bearer token must never leak into error message", msg.contains(agentToken))
        }
        assertTrue(http.calls.any { it.toolName == "supervision_card" && it.bearerToken == agentToken })
    }

    // 3. 催办前置条件：无当前任务的席位不允许发送催办；有任务时才允许发帖
    @Test
    fun `nudge rejects seats without current task and never posts to channel`() = runTest {
        val (provider, http) = makeProvider { call ->
            when (call.toolName) {
                "agent_channel_list" -> toolSuccessEnvelope(defaultChannelListPayload())
                "supervision_card" -> toolSuccessEnvelope(JSONObject("""{"cards":[],"device_groups":[]}"""))
                "list_tasks" -> toolSuccessEnvelope(JSONObject("""{"tasks":[]}"""))
                "agent_channel_post" -> toolSuccessEnvelope(JSONObject("""{"id":"msg-1"}"""))
                else -> fail("Unexpected tool: ${call.toolName}") as Nothing
            }
        }
        provider.loadSnapshot()

        val idleSeat = SupervisorSeat(
            id = "idle-1",
            name = "IdleBot",
            presenceState = "online",
            lastActionAt = null,
            currentTask = null,
            queuedCount = 2,
        )

        try {
            provider.nudge(idleSeat)
            fail("Seat without currentTask must not be allowed to nudge")
        } catch (e: IllegalStateException) {
            assertTrue(e.message.orEmpty().contains("无任务"))
        }
        assertFalse(
            "No agent_channel_post may be sent for a seat with no current task",
            http.calls.any { it.toolName == "agent_channel_post" },
        )

        val busySeat = SupervisorSeat(
            id = "busy-1",
            name = "BusyBot",
            presenceState = "online",
            lastActionAt = null,
            currentTask = SupervisorCurrentTask(
                id = "task-99",
                title = "修复构建",
                status = "claimed",
                claimedAt = 1_799_999_000.0,
                leaseExpiresAt = System.currentTimeMillis() / 1000.0 + 1800.0,
                lastProgressAt = System.currentTimeMillis() / 1000.0 - 120.0,
            ),
            queuedCount = 0,
        )
        provider.nudge(busySeat)
        val postCall = http.calls.singleOrNull { it.toolName == "agent_channel_post" }
        assertNotNull("Expected agent_channel_post for seat with currentTask", postCall)
        assertEquals("ch-team", postCall!!.arguments.optString("channel_id"))
        assertTrue(postCall.arguments.optString("text").contains("@BusyBot"))
        assertTrue(postCall.arguments.optString("text").contains("修复构建"))
    }

    @Test
    fun `nudge rejects when no channel is configured`() = runTest {
        val (provider, http) = makeProvider { call ->
            fail("No MCP call should be made when channel is not configured: ${call.toolName}") as Nothing
        }
        val busySeat = SupervisorSeat(
            id = "busy-1",
            name = "BusyBot",
            presenceState = "online",
            lastActionAt = null,
            currentTask = SupervisorCurrentTask(
                id = "task-1",
                title = "测试",
                status = "claimed",
                claimedAt = 1_799_999_000.0,
                leaseExpiresAt = 1_800_005_000.0,
                lastProgressAt = 1_799_999_900.0,
            ),
            queuedCount = 0,
        )
        try {
            provider.nudge(busySeat)
            fail("Expected IllegalStateException when chosenChannelId is blank")
        } catch (e: IllegalStateException) {
            assertTrue(e.message.orEmpty().contains("未配置频道"))
        }
        assertTrue(http.calls.isEmpty())
    }

    // 4. 阈值边界：900 秒边界不判停摆/超过判停摆，600 秒边界不告急/低于告急
    @Test
    fun `threshold boundaries are strict at 900s stalled and 600s lease expiring`() {
        val now = 1_800_000_000.0
        assertEquals(900.0, SupervisorSpec.STALLED_AFTER_SECONDS, 0.0)
        assertEquals(600.0, SupervisorSpec.LEASE_EXPIRING_BEFORE_SECONDS, 0.0)

        fun seatWithTimes(
            lastProgressAt: Double?,
            leaseExpiresAt: Double?,
            cardStalled: Boolean? = null,
            cardLeaseExpiring: Boolean? = null,
        ) = SupervisorSeat(
            id = "s1",
            name = "Seat",
            presenceState = "online",
            lastActionAt = now,
            currentTask = SupervisorCurrentTask(
                id = "t1",
                title = "Boundary",
                status = "claimed",
                claimedAt = now - 2000.0,
                leaseExpiresAt = leaseExpiresAt,
                lastProgressAt = lastProgressAt,
            ),
            queuedCount = 0,
            cardStalled = cardStalled,
            cardLeaseExpiring = cardLeaseExpiring,
        )

        // 900 秒整：不判停摆；超过 900 秒：判停摆
        val exact900 = seatWithTimes(lastProgressAt = now - 900.0, leaseExpiresAt = now + 3600.0)
        val over900 = seatWithTimes(lastProgressAt = now - 901.0, leaseExpiresAt = now + 3600.0)
        val justOver900 = seatWithTimes(lastProgressAt = now - 900.1, leaseExpiresAt = now + 3600.0)
        assertFalse("Exactly 900s since progress must NOT be stalled", exact900.isStalled(now))
        assertTrue("901s since progress MUST be stalled", over900.isStalled(now))
        assertTrue("900.1s since progress MUST be stalled", justOver900.isStalled(now))

        // 600 秒整：不告急；低于 600 秒（且 > 0）：告急；已过期（<= 0）：不判将尽
        val exact600 = seatWithTimes(lastProgressAt = now - 10.0, leaseExpiresAt = now + 600.0)
        val under600 = seatWithTimes(lastProgressAt = now - 10.0, leaseExpiresAt = now + 599.0)
        val expiredLease = seatWithTimes(lastProgressAt = now - 10.0, leaseExpiresAt = now)
        assertFalse("Exactly 600s lease remaining must NOT be expiring", exact600.isLeaseExpiring(now))
        assertTrue("599s lease remaining MUST be expiring", under600.isLeaseExpiring(now))
        assertFalse("Expired lease (<= 0s) must NOT be leaseExpiring", expiredLease.isLeaseExpiring(now))

        // 服务端显式下发 stalled / lease_expiring 标记时优先生效
        val serverFlagged = seatWithTimes(
            lastProgressAt = now - 10.0,
            leaseExpiresAt = now + 3600.0,
            cardStalled = true,
            cardLeaseExpiring = true,
        )
        assertTrue(serverFlagged.isStalled(now))
        assertTrue(serverFlagged.isLeaseExpiring(now))
    }

    // 5. device_groups 缺失或滞后时的兜底解析
    @Test
    fun `missing or stale device_groups fall back gracefully without fabricating online state`() = runTest {
        // 5a: 旧服务端响应完全缺失 device_groups 字段
        val legacyPayload = JSONObject(
            """
            {
              "cards": [
                {
                  "agent_id": "agy",
                  "name": "AGY",
                  "queued_count": 1
                }
              ]
            }
            """.trimIndent(),
        )
        val (legacyProvider, _) = makeProvider { call ->
            when (call.toolName) {
                "agent_channel_list" -> toolSuccessEnvelope(defaultChannelListPayload())
                "supervision_card" -> toolSuccessEnvelope(legacyPayload)
                "list_tasks" -> toolSuccessEnvelope(JSONObject("""{"tasks":[]}"""))
                else -> fail("Unexpected tool: ${call.toolName}") as Nothing
            }
        }
        val legacySnap = legacyProvider.loadSnapshot()
        assertTrue("Missing device_groups must fall back to empty list", legacySnap.deviceGroups.isEmpty())
        assertEquals(1, legacySnap.seats.size)
        assertNull("Missing presence must remain null rather than fabricating online", legacySnap.seats.single().presenceState)
        assertEquals("idle", legacySnap.seats.single().displayTurnState)

        // 5b: device_groups 滞后（stale=true）、缺可选字段、含无效条目，且 turn.stale=true
        val stalePayload = JSONObject(
            """
            {
              "cards": [
                {
                  "agent_id": "agy",
                  "name": "AGY",
                  "turn": {
                    "state": "running",
                    "stale": true,
                    "device_id": "dev-stale"
                  }
                }
              ],
              "device_groups": [
                {"device_name": "missing id should be skipped"},
                {
                  "device_id": "dev-stale",
                  "stale": true,
                  "agent_count": 1,
                  "active_agent_count": 0,
                  "agents": [
                    {"name": "missing agent_id skipped"},
                    {"agent_id": "agy", "stale": true}
                  ]
                }
              ]
            }
            """.trimIndent(),
        )
        val (staleProvider, _) = makeProvider { call ->
            when (call.toolName) {
                "agent_channel_list" -> toolSuccessEnvelope(defaultChannelListPayload())
                "supervision_card" -> toolSuccessEnvelope(stalePayload)
                "list_tasks" -> toolSuccessEnvelope(JSONObject("""{"tasks":[]}"""))
                else -> fail("Unexpected tool: ${call.toolName}") as Nothing
            }
        }
        val staleSnap = staleProvider.loadSnapshot()
        assertEquals("stale", staleSnap.seats.single().displayTurnState)
        assertEquals(1, staleSnap.deviceGroups.size)
        val group = staleSnap.deviceGroups.single()
        assertEquals("dev-stale", group.id)
        assertEquals("dev-stale", group.name)
        assertTrue(group.stale)
        assertNull(group.online)
        assertNull(group.healthy)
        assertNull(group.lastReportAt)
        assertEquals(1, group.agents.size)
        assertEquals("agy", group.agents.single().id)
        assertEquals("agy", group.agents.single().name)
        assertTrue(group.agents.single().stale)
        assertNull(group.agents.single().online)
    }

    @Test
    fun `session live calls snapshot and input tools with contract arguments`() = runTest {
        val (provider, http) = makeProvider { call ->
            when (call.toolName) {
                "session_live_snapshot" -> toolSuccessEnvelope(
                    JSONObject(
                        """{"agent_id":"muse3","session":{"session_id":"sess-1","state":"running","last_seq":3},"""
                            + """"frames":[{"seq":3,"kind":"text","text":"hi","source":"seat"}],"""
                            + """"next_after_seq":3,"inputs":[],"activity":[],"as_of":"2026-12-11T01:03:00Z"}""",
                    ),
                )
                "session_live_input" -> toolSuccessEnvelope(
                    JSONObject(
                        """{"ok":true,"input_id":"in-1","agent_id":"muse3","kind":"tap","""
                            + """"status":"queued","created_at":"2026-12-11T01:04:00Z","replayed":false}""",
                    ),
                )
                else -> fail("Unexpected tool: ${call.toolName}") as Nothing
            }
        }
        val snapshot = provider.loadSessionLive("muse3", afterSeq = 2L)
        assertEquals("sess-1", snapshot.session?.sessionId)
        assertEquals(listOf(3L), snapshot.frames.map { it.seq })
        val result = provider.sendSessionInput(
            agentId = "muse3",
            kind = SessionLiveInputKind.TAP,
            x = 0.25,
            y = 0.75,
            sessionId = "sess-1",
            idempotencyKey = "idem-1",
        )
        assertTrue(result.ok)
        assertEquals("queued", result.status)
        assertEquals(
            listOf("session_live_snapshot", "session_live_input"),
            http.calls.map { it.toolName },
        )
        assertEquals("muse3", http.calls[0].arguments.getString("agent_id"))
        assertEquals(2L, http.calls[0].arguments.getLong("after_seq"))
        assertEquals("tap", http.calls[1].arguments.getString("kind"))
        assertEquals(0.25, http.calls[1].arguments.getDouble("x"), 0.0)
        assertEquals(0.75, http.calls[1].arguments.getDouble("y"), 0.0)
        assertEquals("sess-1", http.calls[1].arguments.getString("session_id"))
        assertEquals("idem-1", http.calls[1].arguments.getString("idempotency_key"))
    }

    @Test
    fun `session live input surfaces platform rejection as error`() = runTest {
        val (provider, _) = makeProvider { call ->
            when (call.toolName) {
                "session_live_input" -> toolSuccessEnvelope(
                    JSONObject("""{"ok":false,"error":"seat offline"}"""),
                )
                else -> fail("Unexpected tool: ${call.toolName}") as Nothing
            }
        }
        try {
            provider.sendSessionInput(
                agentId = "muse3",
                kind = SessionLiveInputKind.INSTRUCTION,
                text = "hi",
            )
            fail("expected IllegalStateException")
        } catch (e: IllegalStateException) {
            assertEquals("seat offline", e.message)
        }
    }

    @Test
    fun `reassign wake exception is isolated and task stays reassigned`() = runTest {
        val http = FakeMcpHttpClient { call ->
            when (call.toolName) {
                "reassign_task" -> toolSuccessEnvelope(
                    JSONObject("""{"ok":true,"state":"queued","task":{"assignee_name":"muse2"}}"""),
                )
                else -> fail("Unexpected tool: ${call.toolName}") as Nothing
            }
        }
        val transport = PlatformChannelMcpTransport(
            tokenProvider = { "tok" },
            httpClient = http,
            endpoint = "https://platform.example.test/api/open/v1/mcp",
        )
        val provider = PlatformSupervisorProvider(
            transport,
            wakeAfterAssign = { _, _ -> throw IllegalStateException("keystore boom") },
        )
        val result = provider.reassignTask("task-1", "muse2", "why", 3)
        assertTrue(result.ok)
        assertTrue(result.message.contains("任务已转派"))
        assertTrue(result.message.contains("唤醒失败"))
    }

    @Test
    fun `reassign and requeue wake once on ok and zero on failure`() = runTest {
        var wakes = 0
        fun providerFor(ok: Boolean): PlatformSupervisorProvider {
            val http = FakeMcpHttpClient { call ->
                val payload = if (ok) {
                    JSONObject("""{"ok":true,"state":"queued","task":{"assignee_id":"muse2","assignee_name":"muse2"}}""")
                } else {
                    JSONObject("""{"ok":false,"error":"nope"}""")
                }
                toolSuccessEnvelope(payload)
            }
            val transport = PlatformChannelMcpTransport(
                tokenProvider = { "tok" }, httpClient = http,
                endpoint = "https://platform.example.test/api/open/v1/mcp",
            )
            return PlatformSupervisorProvider(transport, wakeAfterAssign = { _, _ -> wakes++; "woke" })
        }
        assertTrue(providerFor(true).reassignTask("t1", "muse2", "why", 1).ok)
        assertEquals(1, wakes)
        try { providerFor(false).reassignTask("t1", "muse2", "why", 1); fail("expected rejection") }
        catch (e: IllegalStateException) { assertEquals("nope", e.message) }
        assertEquals(1, wakes)
        assertTrue(providerFor(true).requeueTask("t1", "again", 2).ok)
        assertEquals(2, wakes)
        try { providerFor(false).requeueTask("t1", "again", 2); fail("expected rejection") }
        catch (e: IllegalStateException) { assertEquals("nope", e.message) }
        assertEquals(2, wakes)
    }
}

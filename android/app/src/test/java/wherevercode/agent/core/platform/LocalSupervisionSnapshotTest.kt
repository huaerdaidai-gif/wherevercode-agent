package wherevercode.agent.core.platform

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import wherevercode.agent.ui.supervisor.SupervisorSeatJson
import wherevercode.agent.ui.supervisor.SupervisorSourceMode

/**
 * 本地模式监督数据源（supervision_card / supervision_snapshot）口径测试。
 * 与 iOS LocalSupervisionSnapshotTests 同口径断言：
 * - 领单即执行中、300s 停摆、600s 租约预警、待审/待决/排队计数
 * - 本地无对应概念字段如实置空/空数组，不编造在线状态或实例
 * - source="local" 明确标注，不假装连着远程平台
 */
class LocalSupervisionSnapshotTest {

    private class ClockBox(var now: Double = 10_000.0)

    private fun newService(clock: ClockBox): LocalChannelService {
        val service = LocalChannelService(
            persistence = InMemoryLocalChannelPersistence(),
            taskPersistence = InMemoryTaskDispatchPersistence(),
            clock = { clock.now },
        )
        service.registerAgent("dev_1", "Dev One", listOf("dev"))
        service.registerAgent("rev_1", "Reviewer One", listOf("review"))
        return service
    }

    private fun callOwner(service: LocalChannelService, tool: String, args: JSONObject = JSONObject()): JSONObject =
        service.dispatch(tool, args, LocalPlatform.APP_AGENT_ID, LocalPlatform.APP_AGENT_NAME)

    private fun callAgent(
        service: LocalChannelService,
        agentId: String,
        agentName: String,
        tool: String,
        args: JSONObject = JSONObject(),
    ): JSONObject = service.dispatch(tool, args, agentId, agentName)

    @Test
    fun `supervision roster includes local app agent without tasks`() {
        val service = newService(ClockBox())

        val card = callOwner(service, "supervision_card")
        val seatIds = SupervisorSeatJson.parseSeats(card).map { it.id }

        assertTrue(seatIds.contains(LocalPlatform.APP_AGENT_ID))
    }

    @Test
    fun `supervision_card matches platform thresholds for working stalled lease_expiring and honest local fields`() {
        val clock = ClockBox(10_000.0)
        val service = newService(clock)

        val started = callOwner(
            service,
            "start_task",
            JSONObject()
                .put("project_id", "proj_local")
                .put("agent", "dev_1")
                .put("title", "本地执行单")
                .put("goal", "验证本地监督口径"),
        )
        val taskId = started.getJSONObject("task").getString("task_id")

        // 1) 刚建单：queued_tasks=1, working_tasks=0
        val beforeClaim = callOwner(service, "supervision_card")
        assertEquals("local", beforeClaim.getString("source"))
        assertEquals(300.0, beforeClaim.getDouble("stall_after_seconds"), 0.001)
        assertEquals(600.0, beforeClaim.getDouble("lease_expiring_within_seconds"), 0.001)
        val beforeSummary = beforeClaim.getJSONObject("summary")
        assertEquals(0, beforeSummary.getInt("working_tasks"))
        assertEquals(1, beforeSummary.getInt("queued_tasks"))

        // 2) 领单即执行中，未停摆，未临近租约到期
        callAgent(service, "dev_1", "Dev One", "claim_task", JSONObject().put("task_id", taskId))
        val claimedCard = callOwner(service, "supervision_card")
        val claimedSummary = claimedCard.getJSONObject("summary")
        assertEquals(1, claimedSummary.getInt("working_tasks"))
        assertEquals(0, claimedSummary.getInt("queued_tasks"))
        assertEquals(0, claimedSummary.getInt("stalled_seats"))

        val seats = SupervisorSeatJson.parseSeats(claimedCard)
        val devSeat = seats.first { it.id == "dev_1" }
        assertEquals("claimed", devSeat.currentTask?.status)
        assertEquals(false, devSeat.cardStalled)
        assertEquals(false, devSeat.cardLeaseExpiring)
        // 本地不编造在线态
        assertNull(devSeat.presenceState)
        assertEquals(SupervisorSourceMode.LOCAL, SupervisorSeatJson.parseSourceMode(claimedCard))

        // 3) 推进 301 秒无进度 -> 停摆（>300s）
        clock.now += 901.0
        val stalledCard = callOwner(service, "supervision_card")
        assertEquals(1, stalledCard.getJSONObject("summary").getInt("stalled_seats"))
        val stalledSeat = SupervisorSeatJson.parseSeats(stalledCard).first { it.id == "dev_1" }
        assertEquals(true, stalledSeat.cardStalled)
        assertEquals(15, stalledSeat.stalledMinutes)
        assertEquals("停摆 15 分钟", stalledSeat.stalledText(clock.now))

        // 4) 上报进度 -> 停摆解除
        callAgent(
            service,
            "dev_1",
            "Dev One",
            "report_progress",
            JSONObject().put("task_id", taskId).put("text", "正在跑测试"),
        )
        val resumedCard = callOwner(service, "supervision_card")
        assertEquals(0, resumedCard.getJSONObject("summary").getInt("stalled_seats"))
        val resumedSeat = SupervisorSeatJson.parseSeats(resumedCard).first { it.id == "dev_1" }
        assertEquals(false, resumedSeat.cardStalled)
        assertEquals(0, resumedSeat.stalledMinutes)
        assertNull(resumedSeat.stalledText(clock.now))

        // 5) 推进至租约剩余 <600s（7200s 租约，推进 6700s 剩 500s）-> lease_expiring=true
        clock.now += 6700.0
        val expiringCard = callOwner(service, "supervision_card")
        val expiringSeat = SupervisorSeatJson.parseSeats(expiringCard).first { it.id == "dev_1" }
        assertEquals(true, expiringSeat.cardLeaseExpiring)
    }

    @Test
    fun `supervision_snapshot counts reviewing needs_decision queued and keeps local unmapped fields empty`() {
        val clock = ClockBox(20_000.0)
        val service = newService(clock)

        val tQueued = callOwner(
            service,
            "start_task",
            JSONObject().put("project_id", "p1").put("agent", "dev_1").put("title", "排队单").put("goal", "g1"),
        ).getJSONObject("task").getString("task_id")

        val tReview = callOwner(
            service,
            "start_task",
            JSONObject()
                .put("project_id", "p1")
                .put("agent", "dev_1")
                .put("reviewer", "rev_1")
                .put("title", "待审单")
                .put("goal", "g2"),
        ).getJSONObject("task").getString("task_id")
        callAgent(service, "dev_1", "Dev One", "claim_task", JSONObject().put("task_id", tReview))
        callAgent(
            service,
            "dev_1",
            "Dev One",
            "submit_result",
            JSONObject().put("task_id", tReview).put("summary", "完成提交").put("commit", "abcdef1234567"),
        )

        val tDecision = callOwner(
            service,
            "start_task",
            JSONObject().put("project_id", "p1").put("agent", "dev_1").put("title", "待决单").put("goal", "g3"),
        ).getJSONObject("task").getString("task_id")
        callAgent(service, "dev_1", "Dev One", "claim_task", JSONObject().put("task_id", tDecision))
        callAgent(
            service,
            "dev_1",
            "Dev One",
            "release_task",
            JSONObject().put("task_id", tDecision).put("reason", "本地阻塞释放"),
        )

        val snap = callOwner(service, "supervision_snapshot", JSONObject().put("project_id", "p1"))
        assertTrue(snap.getBoolean("authorized"))
        assertEquals("local", snap.getString("source"))
        assertEquals(0, snap.getJSONArray("instances").length())
        assertEquals(0, snap.getJSONArray("claims").length())
        assertEquals(0, snap.getJSONArray("device_groups").length())
        assertTrue(snap.getJSONArray("tasks").length() >= 3)
        assertTrue(snap.getJSONArray("events").length() > 0)

        val summary = SupervisorSeatJson.parseSummary(snap)!!
        assertEquals(0, summary.workingTasks)
        assertEquals(1, summary.reviewingTasks)
        assertEquals(1, summary.needsDecisionTasks)
        // tQueued (dev_1) + 可能的 review 子任务（若自动派生为 queued）
        assertTrue(summary.queuedTasks >= 1)
        assertFalse(tQueued.isBlank())
    }

    @Test
    fun `supervision_card rejects unknown arguments`() {
        val service = newService(ClockBox())
        try {
            callOwner(service, "supervision_card", JSONObject().put("bad_key", 1))
            fail("supervision_card should reject unknown arguments")
        } catch (e: LocalServiceException) {
            assertTrue((e.message ?: "").contains("不接受参数"))
        }
    }
}

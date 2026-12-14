package wherevercode.agent.ui.supervisor

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * 监督页执行动作（重排 / 转派 / 取消）可用性矩阵与契约载荷测试。
 * 覆盖所有任务状态显隐、边界条件（租约过期/未过期、下发时长、released 待裁定版本围栏）
 * 以及严格参数校验，确保与 server/wherevercode coordinator_* 与 iOS 同口径。
 */
class SupervisorExecutionActionTest {

    private val now = 10_000.0

    private fun task(
        status: String,
        leaseExpiresAt: Double? = null,
        updatedAt: Double? = null,
        version: Int? = 3,
        decisionReason: String? = null,
        channelId: String? = "ch_main",
        assigneeId: String? = "agent_a",
    ) = SupervisorCurrentTask(
        id = "task_1",
        title = "测试任务",
        status = status,
        claimedAt = 8_000.0,
        leaseExpiresAt = leaseExpiresAt,
        lastProgressAt = 8_500.0,
        version = version,
        decisionReason = decisionReason,
        updatedAt = updatedAt,
        channelId = channelId,
        assigneeId = assigneeId,
        assigneeName = "Seat A",
    )

    @Test
    fun `availability matrix for queued allows reassign and cancel but not requeue`() {
        val actions = SupervisorTaskActionMatrix.availableActions(task("queued"), now)
        assertEquals(
            listOf(SupervisorTaskExecutionAction.REASSIGN, SupervisorTaskExecutionAction.CANCEL),
            actions,
        )
    }

    @Test
    fun `availability matrix for claimed depends on lease expiration`() {
        val activeLease = task("claimed", leaseExpiresAt = now + 120.0)
        assertEquals(
            listOf(SupervisorTaskExecutionAction.CANCEL),
            SupervisorTaskActionMatrix.availableActions(activeLease, now),
        )

        val expiredLease = task("claimed", leaseExpiresAt = now - 1.0)
        assertEquals(
            listOf(SupervisorTaskExecutionAction.REQUEUE, SupervisorTaskExecutionAction.CANCEL),
            SupervisorTaskActionMatrix.availableActions(expiredLease, now),
        )

        val exactBoundary = task("claimed", leaseExpiresAt = now)
        assertTrue(SupervisorTaskActionMatrix.canRequeue(exactBoundary, now))

        val missingLease = task("claimed", leaseExpiresAt = null)
        assertFalse(SupervisorTaskActionMatrix.canRequeue(missingLease, now))
    }

    @Test
    fun `availability matrix for dispatched requires 1h age to requeue`() {
        val fresh = task("dispatched", updatedAt = now - 3599.0)
        assertEquals(
            listOf(SupervisorTaskExecutionAction.REASSIGN, SupervisorTaskExecutionAction.CANCEL),
            SupervisorTaskActionMatrix.availableActions(fresh, now),
        )

        val stale = task("dispatched", updatedAt = now - 3600.0)
        assertEquals(
            listOf(
                SupervisorTaskExecutionAction.REQUEUE,
                SupervisorTaskExecutionAction.REASSIGN,
                SupervisorTaskExecutionAction.CANCEL,
            ),
            SupervisorTaskActionMatrix.availableActions(stale, now),
        )
    }

    @Test
    fun `availability matrix for needs_decision requires released reason and version for requeue`() {
        val releasedWithVersion = task("needs_decision", version = 7, decisionReason = "released")
        assertEquals(
            listOf(
                SupervisorTaskExecutionAction.REQUEUE,
                SupervisorTaskExecutionAction.REASSIGN,
                SupervisorTaskExecutionAction.CANCEL,
            ),
            SupervisorTaskActionMatrix.availableActions(releasedWithVersion, now),
        )

        val releasedNoVersion = task("needs_decision", version = null, decisionReason = "released")
        assertFalse(SupervisorTaskActionMatrix.canRequeue(releasedNoVersion, now))
        assertTrue(SupervisorTaskActionMatrix.canReassign(releasedNoVersion))
        assertTrue(SupervisorTaskActionMatrix.canCancel(releasedNoVersion))

        val otherDecision = task("needs_decision", version = 7, decisionReason = "review_exhausted")
        assertFalse(SupervisorTaskActionMatrix.canRequeue(otherDecision, now))
        assertEquals(
            listOf(SupervisorTaskExecutionAction.REASSIGN, SupervisorTaskExecutionAction.CANCEL),
            SupervisorTaskActionMatrix.availableActions(otherDecision, now),
        )
    }

    @Test
    fun `availability matrix hides all execution actions for review and terminal states`() {
        for (state in listOf("in_review", "reviewing", "done", "completed", "cancelled", "failed", "")) {
            assertEquals(
                "state=$state should have no execution actions",
                emptyList<SupervisorTaskExecutionAction>(),
                SupervisorTaskActionMatrix.availableActions(task(state, leaseExpiresAt = now - 10.0), now),
            )
        }
    }

    @Test
    fun `cancel action is marked dangerous while requeue and reassign are not`() {
        assertTrue(SupervisorTaskExecutionAction.CANCEL.isDangerous)
        assertFalse(SupervisorTaskExecutionAction.REQUEUE.isDangerous)
        assertFalse(SupervisorTaskExecutionAction.REASSIGN.isDangerous)
    }

    @Test
    fun `payload builders emit exact platform schema keys and reject blank fields`() {
        val requeue = SupervisorTaskActionPayload.buildRequeueArgs("t1", "租约过期重排", expectedVersion = 5)
        assertEquals(setOf("task_id", "reason", "expected_version"), requeue.keys().asSequence().toSet())
        assertEquals("t1", requeue.getString("task_id"))
        assertEquals("租约过期重排", requeue.getString("reason"))
        assertEquals(5, requeue.getInt("expected_version"))

        val cancelNoVer = SupervisorTaskActionPayload.buildCancelArgs("t2", "重复单清理", expectedVersion = null)
        assertEquals(setOf("task_id", "reason"), cancelNoVer.keys().asSequence().toSet())
        assertFalse(cancelNoVer.has("expected_version"))

        val reassign = SupervisorTaskActionPayload.buildReassignArgs("t3", "agent_b", "改派空闲席位", expectedVersion = 2)
        assertEquals(setOf("task_id", "agent", "reason", "expected_version"), reassign.keys().asSequence().toSet())
        assertEquals("agent_b", reassign.getString("agent"))

        try {
            SupervisorTaskActionPayload.buildCancelArgs("t2", "   ", null)
            fail("blank reason should be rejected")
        } catch (_: IllegalArgumentException) {
            // expected
        }

        try {
            SupervisorTaskActionPayload.buildReassignArgs("t3", " ", "理由", null)
            fail("blank agent should be rejected")
        } catch (_: IllegalArgumentException) {
            // expected
        }
    }

    @Test
    fun `parseTask preserves version decision_reason updated_at channel_id and assignee fields`() {
        val obj = JSONObject(
            """{"task_id":"t99","title":"单子","state":"needs_decision","version":12,"decision_reason":"released","updated_at":9000,"channel_id":"ch_dev","assignee_id":"ag_1","assignee_name":"AGY"}""",
        )
        val parsed = SupervisorSeatJson.parseTask(obj)!!
        assertEquals("t99", parsed.id)
        assertEquals("needs_decision", parsed.status)
        assertEquals(12, parsed.version)
        assertEquals("released", parsed.decisionReason)
        assertEquals(9000.0, parsed.updatedAt!!, 0.001)
        assertEquals("ch_dev", parsed.channelId)
        assertEquals("ag_1", parsed.assigneeId)
        assertEquals("AGY", parsed.assigneeName)
        assertTrue(SupervisorTaskActionMatrix.canRequeue(parsed, now))

        val minimal = SupervisorSeatJson.parseTask(JSONObject("""{"task_id":"t1","state":"queued"}"""))!!
        assertNull(minimal.version)
        assertNull(minimal.decisionReason)
        assertNull(minimal.channelId)
    }
}

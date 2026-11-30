package wherevercode.agent.core.team

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SupervisionSnapshotTest {

    private val now = 1_796_048_000.0

    private fun task(
        leaseUntilSeconds: Double? = null,
        verdict: String? = null,
        feedback: String? = null,
        decisionReason: String? = null,
    ) = SupervisionTask(
        id = "t1",
        state = "claimed",
        stateLabel = "执行中",
        assignee = "a1",
        claimedBy = "a1",
        leaseUntilSeconds = leaseUntilSeconds,
        verdict = verdict,
        feedback = feedback,
        decisionReason = decisionReason,
        reworkPending = false,
        branch = null,
        commit = null,
        prUrl = null,
        version = 1,
        createdAtSeconds = now - 600,
        updatedAtSeconds = now - 60,
    )

    private fun instance(
        lastHeartbeatSeconds: Double = now - 10,
        ageSeconds: Double? = null,
        fresh: Boolean? = null,
    ) = SupervisionInstance(
        agentId = "a1",
        alias = "席位",
        state = "online",
        lastHeartbeatSeconds = lastHeartbeatSeconds,
        ageSeconds = ageSeconds,
        fresh = fresh,
    )

    @Test
    fun `quota null shows unknown label`() {
        assertEquals("未知", SupervisionSnapshotLogic.quotaLabel(SupervisionQuota("a1", null, null)))
        assertEquals("未知", SupervisionSnapshotLogic.quotaLabel(SupervisionQuota("a1", "  ", null)))
        assertEquals("剩 120 次", SupervisionSnapshotLogic.quotaLabel(SupervisionQuota("a1", "剩 120 次", now)))
    }

    @Test
    fun `lease remaining text covers missing expired and future`() {
        assertEquals("", SupervisionSnapshotLogic.leaseRemainingText(null, now))
        assertEquals("租约已过期", SupervisionSnapshotLogic.leaseRemainingText(now - 10, now))
        assertEquals("剩 30 分钟", SupervisionSnapshotLogic.leaseRemainingText(now + 1800, now))
        assertEquals("剩 2 小时", SupervisionSnapshotLogic.leaseRemainingText(now + 7200, now))
    }

    @Test
    fun `stuck reason prefers decision reason then feedback then verdict`() {
        assertEquals("等审查", SupervisionSnapshotLogic.stuckReason(task(decisionReason = "等审查", feedback = "反馈", verdict = "结论")))
        assertEquals("反馈", SupervisionSnapshotLogic.stuckReason(task(feedback = "反馈", verdict = "结论")))
        assertEquals("结论", SupervisionSnapshotLogic.stuckReason(task(verdict = "结论")))
        assertEquals("", SupervisionSnapshotLogic.stuckReason(task()))
    }

    @Test
    fun `stale instance follows fresh flag when present`() {
        assertFalse(SupervisionSnapshotLogic.isStaleInstance(instance(fresh = true), now))
        assertTrue(SupervisionSnapshotLogic.isStaleInstance(instance(fresh = false), now))
    }

    @Test
    fun `stale instance falls back to heartbeat age`() {
        assertFalse(SupervisionSnapshotLogic.isStaleInstance(instance(lastHeartbeatSeconds = now - 10), now))
        assertTrue(SupervisionSnapshotLogic.isStaleInstance(instance(lastHeartbeatSeconds = now - 3600), now))
        assertTrue(SupervisionSnapshotLogic.isStaleInstance(instance(lastHeartbeatSeconds = 0.0), now))
    }

    @Test
    fun `three state samples are distinct and honest`() {
        val normal = SupervisionSnapshotLogic.sampleNormal(now)
        assertFalse(normal.unauthorized)
        assertEquals(1, normal.tasks.size)
        assertFalse(SupervisionSnapshotLogic.isStaleInstance(normal.instances.first(), now))
        assertEquals("剩 1 小时", SupervisionSnapshotLogic.leaseRemainingText(normal.tasks.first().leaseUntilSeconds, now))

        val stale = SupervisionSnapshotLogic.sampleStale(now)
        assertFalse(stale.unauthorized)
        assertTrue(SupervisionSnapshotLogic.isStaleInstance(stale.instances.first(), now))
        assertEquals("租约已过期", SupervisionSnapshotLogic.leaseRemainingText(stale.tasks.first().leaseUntilSeconds, now))
        assertEquals("等待审查结论", SupervisionSnapshotLogic.stuckReason(stale.tasks.first()))
        assertEquals("未知", SupervisionSnapshotLogic.quotaLabel(stale.quotas.first()))

        val unauthorized = SupervisionSnapshotLogic.sampleUnauthorized()
        assertTrue(unauthorized.unauthorized)
        assertTrue(unauthorized.tasks.isEmpty())
        assertTrue(unauthorized.instances.isEmpty())
    }
}

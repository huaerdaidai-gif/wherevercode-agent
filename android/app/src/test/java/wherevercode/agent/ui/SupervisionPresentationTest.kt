package wherevercode.agent.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import wherevercode.agent.core.team.SupervisionClaim
import wherevercode.agent.core.team.SupervisionInstance
import wherevercode.agent.core.team.SupervisionSnapshotLogic

class SupervisionPresentationTest {

    private val now = 1_796_048_000.0

    @Test
    fun `heartbeat age text covers missing and ranges`() {
        fun inst(hb: Double, age: Double? = null) =
            SupervisionInstance("a1", null, "online", hb, age, null)
        assertEquals("无心跳记录", SupervisionPresentation.heartbeatAgeText(inst(0.0), now))
        assertEquals("10 秒前", SupervisionPresentation.heartbeatAgeText(inst(now - 10), now))
        assertEquals("30 分钟前", SupervisionPresentation.heartbeatAgeText(inst(now - 1800), now))
        assertEquals("2 小时前", SupervisionPresentation.heartbeatAgeText(inst(now - 7200), now))
        assertEquals("3 天前", SupervisionPresentation.heartbeatAgeText(inst(now - 259200), now))
    }

    @Test
    fun `normal sample maps to fresh rows`() {
        val page = SupervisionPresentation.page(SupervisionSnapshotLogic.sampleNormal(now), now)
        assertFalse(page.unauthorized)
        assertEquals(1, page.tasks.size)
        assertEquals("执行中", page.tasks.first().stateLabel)
        assertEquals("剩 1 小时", page.tasks.first().leaseText)
        assertEquals("", page.tasks.first().stuckReason)
        assertFalse(page.instances.first().stale)
        assertEquals("10 秒前", page.instances.first().ageText)
        assertEquals(listOf("sample-agent · claimed ×1"), page.claimLines)
        assertEquals("剩 120 次", page.quotas.first().label)
    }

    @Test
    fun `stale sample maps to stale rows with reason`() {
        val page = SupervisionPresentation.page(SupervisionSnapshotLogic.sampleStale(now), now)
        assertFalse(page.unauthorized)
        assertTrue(page.instances.first().stale)
        assertEquals("租约已过期", page.tasks.first().leaseText)
        assertEquals("等待审查结论", page.tasks.first().stuckReason)
        assertTrue(page.tasks.first().reworkPending)
        assertEquals("未知", page.quotas.first().label)
    }

    @Test
    fun `unauthorized sample maps to labelled empty page`() {
        val page = SupervisionPresentation.page(SupervisionSnapshotLogic.sampleUnauthorized(), now)
        assertTrue(page.unauthorized)
        assertTrue(page.tasks.isEmpty())
        assertTrue(page.instances.isEmpty())
        assertTrue(page.claimLines.isEmpty())
        assertTrue(page.quotas.isEmpty())
    }

    @Test
    fun `claim line handles unassigned`() {
        assertEquals("未归属 · queued ×2", SupervisionPresentation.claimLine(SupervisionClaim(null, "queued", 2)))
    }
}

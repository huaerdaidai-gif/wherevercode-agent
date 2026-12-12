package wherevercode.agent.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import wherevercode.agent.core.task.TaskRecord

/** 271 任务中心合一页 + Webhook 双段规则测试（纯 JVM）。 */
class TaskCenterRulesTest {

    private fun task(id: String, state: String) =
        TaskRecord(taskId = id, title = id, state = state, updatedAt = 100)

    private val tasks = listOf(
        task("q1", "queued"),
        task("w1", "working"),
        task("b1", "blocked"),
        task("r1", "review"),
        task("c1", "completed"),
        task("f1", "failed"),
        task("x1", "cancelled"),
    )

    @Test
    fun `queue filter keeps claimable and active but not review or history`() {
        val ids = TaskCenterRules.localTasks(tasks, TaskCenterRules.Filter.QUEUE)
            .map { it.taskId }
        assertEquals(listOf("q1", "w1", "b1"), ids)
    }

    @Test
    fun `pending filter is review tasks plus tool approval count`() {
        val ids = TaskCenterRules.localTasks(tasks, TaskCenterRules.Filter.PENDING)
            .map { it.taskId }
        assertEquals(listOf("r1"), ids)
        assertEquals(2, TaskCenterRules.localPendingCount(tasks, hasPendingApproval = true))
        assertEquals(1, TaskCenterRules.localPendingCount(tasks, hasPendingApproval = false))
    }

    @Test
    fun `history filter keeps finished tasks only`() {
        val ids = TaskCenterRules.localTasks(tasks, TaskCenterRules.Filter.HISTORY)
            .map { it.taskId }
        assertEquals(listOf("c1", "f1", "x1"), ids)
    }

    @Test
    fun `platform counts come from summary and history stays unknown`() {
        val summary = ConsoleSnapshot.PlatformSummary(
            totalSeats = 5,
            workingTasks = 2,
            reviewingTasks = 1,
            needsDecisionTasks = 3,
            queuedTasks = 4,
            stalledSeats = 0,
        )
        assertEquals(6, TaskCenterRules.platformCount(summary, TaskCenterRules.Filter.QUEUE))
        assertEquals(4, TaskCenterRules.platformCount(summary, TaskCenterRules.Filter.PENDING))
        assertNull(TaskCenterRules.platformCount(summary, TaskCenterRules.Filter.HISTORY))
        assertNull(TaskCenterRules.platformCount(null, TaskCenterRules.Filter.QUEUE))
    }

    @Test
    fun `webhook page has inbound and outbound sections with registration open`() {
        assertEquals(listOf("入站 Webhook", "出站 Webhook"), WebhookPageRules.sections.map { it.title })
        assertTrue(WebhookPageRules.registrationAvailable)
        assertEquals(
            listOf("dispatch", "review", "rework", "mention"),
            WebhookPageRules.eventScopes.map { it.first },
        )
    }

    @Test
    fun `webhook port defaults to 18745 and validates range`() {
        assertEquals(18745, WebhookPageRules.DEFAULT_PORT)
        assertEquals(18745, WebhookPageRules.parsePort(""))
        assertEquals(18745, WebhookPageRules.parsePort(null))
        assertEquals(1024, WebhookPageRules.parsePort("1024"))
        assertEquals(65535, WebhookPageRules.parsePort("65535"))
        assertNull(WebhookPageRules.parsePort("1023"))
        assertNull(WebhookPageRules.parsePort("65536"))
        assertNull(WebhookPageRules.parsePort("abc"))
        // 出站端口留空 = 不带端口（公网地址默认端口），非法 = -1。
        assertNull(WebhookPageRules.parseOptionalPort(""))
        assertNull(WebhookPageRules.parseOptionalPort(null))
        assertEquals(18745, WebhookPageRules.parseOptionalPort("18745"))
        assertEquals(-1, WebhookPageRules.parseOptionalPort("80"))
        assertEquals(-1, WebhookPageRules.parseOptionalPort("abc"))
        assertTrue(WebhookPageRules.isValidPort(18745))
        assertFalse(WebhookPageRules.isValidPort(80))
    }
}

package wherevercode.agent.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 单聊中间区呈现规则（2026-12-13，安卓与 iOS DmMiddlePresentation
 * 同口径）：一问一答去重（含同 taskId 跨轮保留）、状态行内标签
 * 不外露内部字段、过程折叠文案、交付文件芯片、底部图标行口径。
 */
class DmMiddlePresentationTest {

    private fun msg(
        id: String,
        role: String,
        content: String,
        taskId: String? = null,
    ) = DmMiddlePresentation.DmMessage(id, role, content, taskId)

    @Test
    fun `status label never exposes internal state`() {
        assertEquals("进行中", DmMiddlePresentation.statusLabel("working"))
        assertEquals("已完成", DmMiddlePresentation.statusLabel("completed"))
        assertEquals("已停止", DmMiddlePresentation.statusLabel("cancelled"))
        assertEquals("已暂停", DmMiddlePresentation.statusLabel("working", isPaused = true))
        assertNull(DmMiddlePresentation.statusLabel("P0"))
        assertNull(DmMiddlePresentation.statusLabel("some_internal_state"))
        assertNull(DmMiddlePresentation.statusLabel(null))
    }

    @Test
    fun `turn status label matches ios wording`() {
        assertEquals("进行中", DmMiddlePresentation.turnStatusLabel(TurnStatus.RUNNING))
        assertEquals("已完成", DmMiddlePresentation.turnStatusLabel(TurnStatus.DONE))
        assertEquals("已停止", DmMiddlePresentation.turnStatusLabel(TurnStatus.CANCELLED))
        assertEquals("已暂停", DmMiddlePresentation.turnStatusLabel(TurnStatus.PAUSED))
    }

    @Test
    fun `process label and elapsed`() {
        assertEquals("已处理 12s ›", DmMiddlePresentation.processLabel(12))
        assertEquals("已处理 1m 23s ›", DmMiddlePresentation.processLabel(83))
        assertNull(DmMiddlePresentation.processLabel(null))
        assertNull(DmMiddlePresentation.processLabel(-1))
        assertEquals(12L, DmMiddlePresentation.elapsedSeconds(100, 112))
        assertNull(DmMiddlePresentation.elapsedSeconds(112, 100))
        assertNull(DmMiddlePresentation.elapsedSeconds(null, 100))
    }

    @Test
    fun `process steps are honest state only`() {
        assertEquals(
            listOf("已发送", "对方已回复"),
            DmMiddlePresentation.processSteps("completed"),
        )
        assertEquals(
            listOf("已发送", "正在处理"),
            DmMiddlePresentation.processSteps("working"),
        )
        assertEquals(listOf("已发送"), DmMiddlePresentation.processSteps("???"))
        assertEquals(
            listOf("已发送", "对方已回复"),
            DmMiddlePresentation.processStepsForTurn(TurnStatus.DONE),
        )
    }

    @Test
    fun `deduplicated keeps one reply per user message`() {
        val messages = listOf(
            msg("u1", "user", "做个报告", "t1"),
            msg("a1", "assistant", "报告好了", "t1"),
            msg("a2", "assistant", "报告好了", "t1"),
            msg("u2", "user", "再来一份", "t2"),
            msg("a3", "assistant", "报告好了", "t2"),
        )
        assertEquals(
            listOf("u1", "a1", "u2", "a3"),
            DmMiddlePresentation.deduplicated(messages).map { it.id },
        )
    }

    @Test
    fun `deduplicated keeps same task same reply across rounds`() {
        val messages = listOf(
            msg("u1", "user", "做个报告", "t1"),
            msg("a1", "assistant", "报告好了", "t1"),
            msg("a2", "assistant", "报告好了", "t1"),
            msg("u2", "user", "再确认一次", "t1"),
            msg("a3", "assistant", "报告好了", "t1"),
        )
        assertEquals(
            listOf("u1", "a1", "u2", "a3"),
            DmMiddlePresentation.deduplicated(messages).map { it.id },
        )
    }

    @Test
    fun `deduplicated consecutive replies without task`() {
        val messages = listOf(
            msg("u1", "user", "在吗"),
            msg("a1", "assistant", "在的"),
            msg("a2", "assistant", "在的"),
            msg("u2", "user", "在吗"),
            msg("a3", "assistant", "在的"),
        )
        assertEquals(
            listOf("u1", "a1", "u2", "a3"),
            DmMiddlePresentation.deduplicated(messages).map { it.id },
        )
    }

    @Test
    fun `file chips extract dedupe cap and exclude attachment cards`() {
        val content = "已交付 report.pdf 和 数据表.xlsx，另见 report.pdf 与 notes.md。"
        assertEquals(
            listOf("report.pdf", "数据表.xlsx", "notes.md"),
            DmMiddlePresentation.fileChips(content),
        )
        assertEquals(
            listOf("数据表.xlsx", "notes.md"),
            DmMiddlePresentation.fileChips(content, excluding = setOf("report.pdf")),
        )
        assertEquals(emptyList<String>(), DmMiddlePresentation.fileChips("没有文件，只是聊天。"))
    }

    @Test
    fun `action row only after finished turn with conclusion text`() {
        assertTrue(DmMiddlePresentation.showsActionRow(TurnStatus.DONE, "结论"))
        assertFalse(DmMiddlePresentation.showsActionRow(TurnStatus.RUNNING, "结论"))
        assertFalse(DmMiddlePresentation.showsActionRow(TurnStatus.DONE, "  "))
    }
}

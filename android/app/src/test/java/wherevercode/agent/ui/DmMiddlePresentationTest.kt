package wherevercode.agent.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import wherevercode.agent.ui.DmMiddlePresentation.BottomAction

class DmMiddlePresentationTest {

    @Test
    fun `fold label is one line with elapsed seconds`() {
        assertEquals("已处理 12s ›", DmMiddlePresentation.foldLabel(12, 3))
        assertEquals("已处理 1m 5s ›", DmMiddlePresentation.foldLabel(65, 3))
    }

    @Test
    fun `fold label hides without steps and never invents duration`() {
        assertNull(DmMiddlePresentation.foldLabel(12, 0))
        assertEquals("已处理 2 步 ›", DmMiddlePresentation.foldLabel(0, 2))
    }

    @Test
    fun `status tag localizes and never exposes internal fields`() {
        assertEquals("进行中", DmMiddlePresentation.statusTag("working"))
        assertEquals("已完成", DmMiddlePresentation.statusTag("completed"))
        assertEquals("已暂停", DmMiddlePresentation.statusTag("paused"))
        // 未知内部状态宁可不显示，也不原样外露。
        assertNull(DmMiddlePresentation.statusTag("P0"))
        assertNull(DmMiddlePresentation.statusTag("some_internal_state"))
        assertNull(DmMiddlePresentation.statusTag(null))
    }

    @Test
    fun `artifact chips dedupe keep order and label kind`() {
        val chips = DmMiddlePresentation.artifactChips(
            listOf("out/report.md", "report.md", "  ", "shot.PNG", "data.csv"),
        )
        assertEquals(listOf("report.md", "shot.PNG", "data.csv"), chips.map { it.fileName })
        assertEquals(listOf("文档", "图片", "表格"), chips.map { it.kindLabel })
    }

    @Test
    fun `bottom actions keep fixed order and drop unsupported`() {
        val actions = DmMiddlePresentation.bottomActions(
            setOf(BottomAction.SHARE, BottomAction.COPY),
        )
        assertEquals(listOf(BottomAction.COPY, BottomAction.SHARE), actions)
    }

    @Test
    fun `one user message maps to one reply card`() {
        data class Card(val turn: String, val task: String?)
        val cards = listOf(
            Card("t1", "task-a"),
            Card("t1", "task-a"),
            Card("t2", "task-a"),
            Card("t3", null),
            Card("t4", "task-b"),
        )
        val deduped = DmMiddlePresentation.dedupeTurnCards(cards, { it.turn }, { it.task })
        assertEquals(listOf("t1", "t3", "t4"), deduped.map { it.turn })
    }

    @Test
    fun `artifact file names extracted from result text deduped`() {
        val names = DmMiddlePresentation.artifactFileNamesIn(
            "已交付 out/report.md 与 shot.png，report.md 重复，普通词不算",
        )
        assertEquals(listOf("report.md", "shot.png"), names)
        assertEquals(emptyList<String>(), DmMiddlePresentation.artifactFileNamesIn(null))
        assertEquals("已完成", DmMiddlePresentation.statusTag("done"))
        assertEquals("进行中", DmMiddlePresentation.statusTag("RUNNING"))
    }

    @Test
    fun `plan never shows working card or resident buttons`() {
        val plan = DmMiddlePresentation.plan(
            elapsedSeconds = 8,
            stepCount = 2,
            rawState = "working",
            artifactFileNames = listOf("a.md"),
            supportedActions = setOf(BottomAction.COPY),
        )
        assertFalse(plan.showWorkingTaskCard)
        assertFalse(plan.showResidentTaskButtons)
        assertEquals("进行中", plan.statusTag)
        assertTrue(plan.foldLabel!!.startsWith("已处理 8s"))
    }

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

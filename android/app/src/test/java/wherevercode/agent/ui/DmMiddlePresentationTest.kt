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
}

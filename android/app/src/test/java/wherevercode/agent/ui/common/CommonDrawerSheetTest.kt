package wherevercode.agent.ui.common

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

/** CommonDrawerSheet 渲染顺序、禁用态与点击回调测试。 */
@RunWith(RobolectricTestRunner::class)
class CommonDrawerSheetTest {

    private fun sheet() = CommonDrawerSheet(RuntimeEnvironment.getApplication())

    @Test
    fun `render keeps item order and ids`() {
        val sheet = sheet()
        val items = listOf(
            CommonDrawerSheet.DrawerItem("a", "聊天"),
            CommonDrawerSheet.DrawerItem("b", "项目"),
            CommonDrawerSheet.DrawerItem("c", "设置"),
        )
        sheet.render(items)
        assertEquals(listOf("a", "b", "c"), sheet.renderedItemIds())
        assertEquals(3, sheet.itemCount())
        assertEquals(0, sheet.indexOfChild(sheet.handleView()))
        assertSame(sheet.handleView(), sheet.getChildAt(0))
        assertEquals(1, sheet.indexOfChild(sheet.itemRowAt(0)))
    }

    @Test
    fun `item subtitle is rendered inside its row`() {
        val sheet = sheet()
        sheet.render(
            listOf(
                CommonDrawerSheet.DrawerItem("a", "聊天", subtitle = "12 个会话"),
                CommonDrawerSheet.DrawerItem("b", "项目"),
            ),
        )
        assertEquals("12 个会话", sheet.subtitleTextAt(0))
        assertEquals(null, sheet.subtitleTextAt(1))
    }

    @Test
    fun `render rebuilds list on second call`() {
        val sheet = sheet()
        sheet.render(listOf(CommonDrawerSheet.DrawerItem("x", "X")))
        sheet.render(listOf(CommonDrawerSheet.DrawerItem("y", "Y")))
        assertEquals(listOf("y"), sheet.renderedItemIds())
    }

    @Test
    fun `click callback receives selected item`() {
        val sheet = sheet()
        val selected = mutableListOf<String>()
        sheet.setOnItemSelected { selected += it.id }
        val items = listOf(
            CommonDrawerSheet.DrawerItem("a", "聊天"),
            CommonDrawerSheet.DrawerItem("b", "项目"),
        )
        sheet.render(items)
        // 内部条目行按顺序排列；触发第二个条目的点击（把手位于 index 0）。
        val row = sheet.itemRowAt(1)
        row.performClick()
        assertEquals(listOf("b"), selected)
    }

    @Test
    fun `disabled row performClick does not invoke callback`() {
        val sheet = sheet()
        val selected = mutableListOf<String>()
        sheet.setOnItemSelected { selected += it.id }
        sheet.render(
            listOf(
                CommonDrawerSheet.DrawerItem("a", "可用", enabled = true),
                CommonDrawerSheet.DrawerItem("b", "禁用", enabled = false),
            ),
        )

        val disabledRow = sheet.itemRowAt(1)
        assertFalse(disabledRow.isClickable)
        disabledRow.performClick()
        assertEquals(emptyList<String>(), selected)

        val enabledRow = sheet.itemRowAt(0)
        enabledRow.performClick()
        assertEquals(listOf("a"), selected)
    }
}

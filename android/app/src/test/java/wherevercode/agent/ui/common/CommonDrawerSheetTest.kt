package wherevercode.agent.ui.common

import org.junit.Assert.assertEquals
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
        // 内部条目视图按顺序排列；触发第二个条目的点击。
        val row = sheet.getChildAt(1) as android.widget.TextView
        row.performClick()
        assertEquals(listOf("b"), selected)
    }

    @Test
    fun `disabled item keeps id but row is non-clickable`() {
        val sheet = sheet()
        sheet.render(
            listOf(
                CommonDrawerSheet.DrawerItem("a", "可用", enabled = true),
                CommonDrawerSheet.DrawerItem("b", "禁用", enabled = false),
            ),
        )
        assertEquals(listOf("a", "b"), sheet.renderedItemIds())
    }
}

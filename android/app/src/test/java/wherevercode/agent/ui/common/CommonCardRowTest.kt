package wherevercode.agent.ui.common

import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

/** CommonCardRow 绑定数据、尾随文本与点击回调测试。 */
@RunWith(RobolectricTestRunner::class)
class CommonCardRowTest {

    private fun row() = CommonCardRow(RuntimeEnvironment.getApplication())

    @Test
    fun `bind stores title and trailing text`() {
        val row = row()
        row.bind(
            CommonCardRow.RowData(
                id = "r1",
                title = "设备列表",
                subtitle = "3 台在线",
                trailing = "›",
            ),
        )
        assertEquals("设备列表", row.titleText())
        assertEquals("3 台在线", row.subtitleText())
        assertEquals("›", row.trailingText())
        assertEquals("r1", row.boundData()?.id)
    }

    @Test
    fun `title and subtitle sit in left column, trailing stays separate`() {
        val row = row()
        row.bind(
            CommonCardRow.RowData("r1", "设备列表", subtitle = "3 台在线", trailing = "›"),
        )
        val column = row.contentColumn()
        assertSame(column, row.getChildAt(0))
        assertEquals(2, column.childCount)
        assertEquals("设备列表", (column.getChildAt(0) as android.widget.TextView).text.toString())
        assertEquals("3 台在线", row.subtitleText())
        val trailing = row.getChildAt(1) as android.widget.TextView
        assertEquals("›", trailing.text.toString())
    }

    @Test
    fun `second bind replaces previous data`() {
        val row = row()
        row.bind(CommonCardRow.RowData("r1", "旧标题", trailing = "旧"))
        row.bind(CommonCardRow.RowData("r2", "新标题", trailing = "新"))
        assertEquals("新标题", row.titleText())
        assertEquals("新", row.trailingText())
        assertEquals("r2", row.boundData()?.id)
    }

    @Test
    fun `row click callback receives bound data`() {
        val row = row()
        val clicked = mutableListOf<String>()
        row.setOnRowClick { clicked += it.id }
        val data = CommonCardRow.RowData("r9", "工具连接", trailing = "2")
        row.bind(data)
        row.performClick()
        assertEquals(listOf("r9"), clicked)
    }

    @Test
    fun `disabled row has no click listener`() {
        val row = row()
        row.bind(CommonCardRow.RowData("r1", "禁用", enabled = false))
        // 禁用行不挂点击回调；触发点击不应回调监听器。
        val clicked = mutableListOf<String>()
        row.setOnRowClick { clicked += it.id }
        row.performClick()
        assertEquals(emptyList<String>(), clicked)
    }
}

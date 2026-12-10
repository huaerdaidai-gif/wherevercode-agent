package wherevercode.agent.ui

import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "w360dp-h800dp-xhdpi")
class UsageScreenControllerTest {

    private fun findTextView(view: View, expected: String): TextView? {
        if (view is TextView && view.text.toString().filterNot { it.isWhitespace() } == expected.filterNot { it.isWhitespace() }) return view
        if (view is ViewGroup) {
            for (i in 0 until view.childCount) {
                findTextView(view.getChildAt(i), expected)?.let { return it }
            }
        }
        return null
    }

    @Test
    fun `long task counts wrap below label without overlap`() {
        val context = RuntimeEnvironment.getApplication()
        val controller = UsageScreenController(context) {}
        val taskCounts = "进行中 12345 · 等待 12345 · 已完成 12345 · 失败 12345 · 已停止 12345"
        controller.root.visibility = View.VISIBLE
        controller.render(
            UsageScreenController.UsageData(
                available = true,
                modelCallCount = 0,
                modelCallDetails = emptyList(),
                totalEvents = 0,
                kindCounts = emptyList(),
                taskCountsLine = taskCounts,
            ),
        )

        val density = context.resources.displayMetrics.density
        val width = (360 * density).toInt()
        val height = (800 * density).toInt()
        controller.root.measure(
            View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.AT_MOST),
        )
        controller.root.layout(0, 0, controller.root.measuredWidth, controller.root.measuredHeight)

        val label = findTextView(controller.root, "任务计数")
        val value = findTextView(controller.root, taskCounts)
        assertNotNull(label)
        assertNotNull(value)
        assertTrue("长统计值应排在标签下方", value!!.top >= label!!.bottom)
        assertTrue("长统计值应在窄屏内换行", value.lineCount > 1)
    }
}

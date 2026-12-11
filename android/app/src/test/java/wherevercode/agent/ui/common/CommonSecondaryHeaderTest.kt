package wherevercode.agent.ui.common

import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

/** CommonSecondaryHeader 标题与返回回调测试。 */
@RunWith(RobolectricTestRunner::class)
class CommonSecondaryHeaderTest {

    private fun header() = CommonSecondaryHeader(RuntimeEnvironment.getApplication())

    @Test
    fun `setTitle updates displayed title`() {
        val header = header()
        header.setTitle("项目详情")
        assertEquals("项目详情", header.titleText())
    }

    @Test
    fun `back callback fires on back affordance click`() {
        val header = header()
        var backCount = 0
        header.setOnBack { backCount++ }
        // 第一个子视图为返回占位。
        header.getChildAt(0).performClick()
        assertEquals(1, backCount)
    }

    @Test
    fun `title defaults to empty`() {
        assertEquals("", header().titleText())
    }
}

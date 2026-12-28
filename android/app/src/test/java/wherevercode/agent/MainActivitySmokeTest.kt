package wherevercode.agent

import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Launch smoke test for the UI V2 shell. It intentionally does not wait for
 * the background brain wiring (Room/Keystore/network); it proves the Activity
 * itself inflates, binds the WhereverCode home + drawer chrome and survives onCreate.
 */
@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "w360dp-h800dp-xhdpi")
class MainActivitySmokeTest {

    @After
    fun tearDown() {
        AgentGraph.resetForTests()
        AndroidApprovalGate.resetForTests()
    }

    @Test
    fun `activity launches on the wherevercode home with drawer chrome`() {
        val controller = Robolectric.buildActivity(MainActivity::class.java)
            .create()
            .start()
            .resume()
            .visible()
        val activity = controller.get()

        // WhereverCode C2-3-R4 (v4.3-01)：顶栏是品牌行——汉堡 / ∞ / WhereverCode /
        // WhereverCode / 搜索 / 铃铛 + 抽屉宿主 / 遮罩是首页 chrome。大脑 pill 与
        // 新建已删（大脑状态在设置页大脑分节，新对话走抽屉“对话”入口）。
        assertNotNull(activity.findViewById<View>(R.id.buttonMenu))
        assertNotNull(activity.findViewById<View>(R.id.topBrandLogo))
        assertNotNull(activity.findViewById<View>(R.id.topBrandName))
        assertNotNull(activity.findViewById<View>(R.id.topBrandVersion))
        assertNotNull(activity.findViewById<View>(R.id.buttonSearch))
        assertNotNull(activity.findViewById<View>(R.id.buttonBell))
        assertNotNull(activity.findViewById<View>(R.id.drawerContainer))
        assertNotNull(activity.findViewById<View>(R.id.drawerScrim))
        // 设置清理 2（2026-11-11，Claude 标准）：聊天输入框里常驻当前大脑
        // 胶囊，点按打开设置页大脑列表切换。
        val capsule = activity.findViewById<TextView>(R.id.brainCapsule)
        assertNotNull(capsule)
        assertTrue(capsule.isClickable)
        val container = activity.findViewById<android.widget.FrameLayout>(R.id.screenContainer)
        // 6 个屏（聊天/项目/任务/Agent/设置/模型——模型页 2026-11-19 起
        // 是独立一页，不再与设置页共用一屏）+ 1 个任务详情浮层（阶段 3 批 3a，
        // 复用设置浮层的宿主模式）+ 1 个会话列表（阶段 3 批 3c，聊天 Tab 首屏）
        // + 2 个 WhereverCode C2 批 2 占位屏（成果、帮助）+ 1 个 WhereverCode 控制台（2026-11-11，
        // 按需展开的专业工作台，抽屉“控制台”进入）+ 1 个 MCP/插件屏
        // （2026-11-11，抽屉“扩展与资源”→“MCP / 插件”进入）+ 1 个团队频道屏
        // （P3 频道，抽屉“扩展与资源”→“团队频道”进入）+ 1 个消息中心屏
        // （P3-MSG 三期，频道页“＋ 新建”→“打开消息中心”进入；注册表
        // feature_message_center 仍 TODO，翻转留到组装步）
        // + 3 个设置信息屏（控制对齐批五，2026-11-27：个人资料/隐私与
        // 安全/用量，覆盖层，排在 6 个屏之后、任务详情之前）；
        // + 1 个已连接应用屏（公开 MCP 机主确认页，MCP/插件页顶部入口进入）；
        // 初始入口是新对话（首页），聊天屏 VISIBLE，其余全部 GONE。
        assertEquals(22, container.childCount) // +4 设置对齐屏（备份/记忆/上下文/偏好，09165bfa）
        assertEquals(View.VISIBLE, container.getChildAt(0).visibility)
        assertEquals(View.GONE, container.getChildAt(1).visibility)
        assertEquals(View.GONE, container.getChildAt(2).visibility)
        assertEquals(View.GONE, container.getChildAt(3).visibility)
        assertEquals(View.GONE, container.getChildAt(4).visibility)
        // 第 6 个子视图即模型屏（排在设置屏之后），初始同样 GONE。
        assertEquals(View.GONE, container.getChildAt(5).visibility)
        assertEquals(View.GONE, container.getChildAt(6).visibility)
        assertEquals(View.GONE, container.getChildAt(7).visibility)
        assertEquals(View.GONE, container.getChildAt(8).visibility)
        assertEquals(View.GONE, container.getChildAt(9).visibility)
        assertEquals(View.GONE, container.getChildAt(10).visibility)
        assertEquals(View.GONE, container.getChildAt(11).visibility)
        // 第 16 个子视图是团队频道屏，第 17 个是消息中心屏（消息中心初始 GONE，
        // 经频道页菜单进入）。
        assertEquals(View.GONE, container.getChildAt(12).visibility)
        assertEquals(View.GONE, container.getChildAt(13).visibility)

        // UI：首屏保持轻量问候 + 两个建议 pill（点按填输入框）。用户名不写死：无登录用户名时
        // 只显示“你好”。
        val texts = collectTexts(activity.window.decorView)
        assertTrue(texts.contains("WhereverCode"))
        assertTrue(texts.contains("今天想做什么？"))
        // 照片走查批 B：「项目 · 选择或切换 ›」行已删（iOS 首页没有）——
        // 切换功能在状态行「· 项目：…」段与作曲区项目 chip 里。
        assertFalse(texts.contains("项目 · 选择或切换 ›"))
        // 收敛后首页建议 chips = 注册表四条（EntryRegistry.homeSuggestions）。
        assertTrue(texts.contains("开发一个 App"))
        assertTrue(texts.contains("导入项目并交付"))
        assertTrue(texts.contains("组织多 Agent 团队"))
        assertTrue(texts.contains("自动化任务"))

        controller.pause().stop().destroy()
    }

    /** The historical bell resource id now opens a real conversation. */
    @Test
    fun `top action opens real new conversation`() {
        val controller = Robolectric.buildActivity(MainActivity::class.java)
            .create()
            .start()
            .resume()
            .visible()
        val activity = controller.get()

        activity.findViewById<View>(R.id.buttonBell).performClick()

        assertTrue(collectTexts(activity.window.decorView).contains("今天想做什么？"))
        assertEquals("新对话", activity.findViewById<View>(R.id.buttonBell).contentDescription)

        controller.pause().stop().destroy()
    }

    private fun collectTexts(root: View): List<String> {
        val out = mutableListOf<String>()
        fun walk(v: View) {
            if (v is TextView) out.add(v.text.toString())
            if (v is ViewGroup) {
                for (i in 0 until v.childCount) walk(v.getChildAt(i))
            }
        }
        walk(root)
        return out
    }
}

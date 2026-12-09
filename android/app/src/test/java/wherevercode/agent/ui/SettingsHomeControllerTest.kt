package wherevercode.agent.ui

import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

/**
 * 照片批 F：设置首页与 iOS 设置页同构——用户卡（平台状态现取）+
 * 平台连接/账户/应用三节菜单；行点击路由到分节、独立页或诚实
 * 「待开发」；大脑行在应用节最末（角落），点开进大脑分节。
 */
@RunWith(RobolectricTestRunner::class)
class SettingsHomeControllerTest {

    private class Recorder {
        var backCount = 0
        var section: SettingsSections.Section? = null
        var screen: String? = null
        var themeCount = 0
        var todo: String? = null
    }

    private fun controller(
        rec: Recorder,
        connectionStatus: String = "尚未检查连接",
        hasCredential: Boolean = false,
    ) =
        SettingsHomeController(
            RuntimeEnvironment.getApplication(),
            onBack = { rec.backCount++ },
            onOpenSection = { rec.section = it },
            onOpenScreen = { rec.screen = it },
            onCycleTheme = { rec.themeCount++ },
            onTodo = { rec.todo = it },
            connectionStatus = { connectionStatus },
            hasCredential = { hasCredential },
        )

    private fun allTexts(view: View): List<String> {
        val out = mutableListOf<String>()
        if (view is TextView) out += view.text.toString()
        if (view is ViewGroup) {
            for (i in 0 until view.childCount) out += allTexts(view.getChildAt(i))
        }
        return out
    }

    /** 点某一行：找到标题 TextView，点它的父行容器。 */
    private fun clickRow(root: View, title: String) {
        fun find(view: View): View? {
            if (view is TextView && view.text.toString() == title) {
                return view.parent as? View
            }
            if (view is ViewGroup) {
                for (i in 0 until view.childCount) {
                    find(view.getChildAt(i))?.let { return it }
                }
            }
            return null
        }
        val row = find(root) ?: error("row not found: $title")
        row.performClick()
    }

    @Test
    fun `home renders the three sections and the platform status`() {
        val c = controller(Recorder(), connectionStatus = "已连接，平台可用", hasCredential = true)
        c.render() // 生产里由 showSettingsHome() 在进设置时调；构造时不再现取状态
        val texts = allTexts(c.root)
        assertTrue(texts.any { it == "设置" })
        assertTrue(texts.any { it == "WhereverCode 用户" })
        assertTrue(texts.any { it == "凭证：已保存在本机" })
        assertTrue(texts.any { it == "平台连接" })
        assertTrue(texts.any { it == "账户" })
        assertTrue(texts.any { it == "更多方式/高级设置" })
        assertTrue(texts.any { it == "模型配置" })
        assertTrue(texts.any { it == "仓库授权" })
        assertTrue(texts.any { it == "大脑" })
    }

    @Test
    fun `rows follow iOS account and app order with Android additions`() {
        val texts = allTexts(controller(Recorder()).root).filterNot { it == "›" }
        assertEquals(1, texts.count { it == "号池" })
        assertEquals(
            listOf(
                "账户", "个人资料", "号池", "仓库授权", "隐私与安全",
                "跨端同步", "备份与恢复", "用量与预算",
                "更多方式/高级设置", "模型配置", "插件与工具",
                "Webhook 唤醒与自动触发", "语音与多模态", "消息与通知", "长期记忆",
                "项目上下文规则", "工作区", "Agent 偏好与技能", "切换深色模式",
                "首次使用指南", "自主度", "大脑",
                "开发者选项", "关于",
            ),
            texts.dropWhile { it != "账户" },
        )
    }

    @Test
    fun `rows route to sections screens theme and honest todos`() {
        val rec = Recorder()
        val c = controller(rec)
        clickRow(c.root, "大脑")
        assertEquals(SettingsSections.Section.BRAIN, rec.section)
        clickRow(c.root, "跨端同步")
        assertEquals(SettingsSections.Section.HAND, rec.section)
        clickRow(c.root, "平台连接")
        assertEquals(SettingsSections.Section.CONNECTIONS, rec.section)
        clickRow(c.root, "模型配置")
        assertEquals(DrawerController.ID_MODELS, rec.screen)
        clickRow(c.root, "插件与工具")
        assertEquals(DrawerController.ID_MCP_PLUGINS, rec.screen)
        clickRow(c.root, "切换深色模式")
        assertEquals(1, rec.themeCount)
        clickRow(c.root, "Webhook 唤醒与自动触发")
        assertEquals("Webhook 唤醒与自动触发", rec.todo)
    }
}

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

    private fun controller(rec: Recorder, status: String = "平台未配置（本地优先）") =
        SettingsHomeController(
            RuntimeEnvironment.getApplication(),
            onBack = { rec.backCount++ },
            onOpenSection = { rec.section = it },
            onOpenScreen = { rec.screen = it },
            onCycleTheme = { rec.themeCount++ },
            onTodo = { rec.todo = it },
            platformStatus = { status },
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
        val c = controller(Recorder(), status = "平台已配置（凭证已存本机）")
        c.render() // 生产里由 showSettingsHome() 在进设置时调；构造时不再现取状态
        val texts = allTexts(c.root)
        assertTrue(texts.any { it == "设置" })
        assertTrue(texts.any { it == "WhereverCode 用户" })
        assertTrue(texts.any { it == "平台已配置（凭证已存本机）" })
        assertTrue(texts.any { it == "平台连接" })
        assertTrue(texts.any { it == "账户" })
        assertTrue(texts.any { it == "应用" })
        assertTrue(texts.any { it == "模型配置" })
        assertTrue(texts.any { it == "仓库授权" })
        assertTrue(texts.any { it == "大脑" })
        // 自由度在设置页第一组（2026-12-09 从控制页页头挪来）
        assertTrue(texts.any { it == "自由度" })
        assertTrue(texts.any { it == "3 标准" })
    }

    @Test
    fun `rows follow iOS account and app order with Android additions`() {
        val texts = allTexts(controller(Recorder()).root).filterNot { it == "›" }
        assertEquals(1, texts.count { it == "席位池（小号池）" })
        assertEquals(
            listOf(
                "账户", "个人资料", "连接管理", "席位池（小号池）", "仓库授权", "隐私与安全",
                "跨端同步", "备份与恢复", "用量与预算",
                "应用", "模型配置", "平台连接与令牌签发", "插件与工具",
                "Webhook 唤醒与自动触发", "语音与多模态", "消息与通知",
                "长期记忆", "项目上下文规则",
                "工作区", "Agent 偏好与技能", "切换深色模式",
                "首次使用指南", "自主度", "大脑", "网关（App 内）",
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
        clickRow(c.root, "连接管理")
        assertEquals(SettingsSections.Section.CONNECTIONS, rec.section)
        clickRow(c.root, "模型配置")
        assertEquals(DrawerController.ID_MODELS, rec.screen)
        clickRow(c.root, "插件与工具")
        assertEquals(DrawerController.ID_MCP_PLUGINS, rec.screen)
        clickRow(c.root, "切换深色模式")
        assertEquals(1, rec.themeCount)
    }

    @Test
    fun `A14 rows route to real screens or honest todos without chevron`() {
        val rec = Recorder()
        val c = controller(rec)
        // 有真实落点：Webhook 控制台页 / 语音听写 / 消息中心。
        clickRow(c.root, "Webhook 唤醒与自动触发")
        assertEquals("settings_webhook", rec.screen)
        clickRow(c.root, "语音与多模态")
        assertEquals("settings_voice", rec.screen)
        clickRow(c.root, "消息与通知")
        assertEquals("notifications", rec.screen)
        // 09165bfa：四行已接真实屏（与 iOS 同名），网关行同序。
        val expectedScreen = mapOf(
            "备份与恢复" to "settings_backup",
            "长期记忆" to "settings_memory",
            "项目上下文规则" to "settings_context",
            "Agent 偏好与技能" to "settings_personas",
            "网关（App 内）" to "settings_gateway",
        )
        for ((title, screen) in expectedScreen) {
            rec.todo = null; rec.screen = null; rec.section = null
            clickRow(c.root, title)
            assertEquals(screen, rec.screen)
            assertEquals(null, rec.todo)
        }
        val texts = allTexts(c.root)
        assertEquals(0, texts.count { it == "待开发" })
        assertEquals(25, texts.count { it == "›" })
    }
}

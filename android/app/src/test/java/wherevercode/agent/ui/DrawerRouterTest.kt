package wherevercode.agent.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 270 安卓控制导航返工：真实导航判定测试（纯 JVM）。
 *
 * DrawerRouter 是 MainActivity.showEntry / onSettingsBack 的唯一判定来源，
 * 这里直接驱动判定函数本身，覆盖前三项修复的决策矩阵：
 * 1) 连接管理返回控制页；2) 控制→用量切屏不残留（入口路由到控制屏、
 * 覆盖层由 showEntry 先收，控制器层行为见 ConsoleScreenControllerTest）；
 * 3) 二级页无首页顶栏残留（搜索/新建只在对话页）。
 * 不断言源码字符串，不断言常量拼写。
 */
class DrawerRouterTest {

    @Test
    fun `270 connection management opened from console returns to console`() {
        // 从控制页进连接管理（设置分节）：返回直接回控制页，
        // 不能先落设置首页，哪怕当前正停在分节里。
        assertEquals(
            DrawerRouter.SettingsBack.CONSOLE,
            DrawerRouter.settingsBack(fromConsole = true, hasSection = true),
        )
        assertEquals(
            DrawerRouter.SettingsBack.CONSOLE,
            DrawerRouter.settingsBack(fromConsole = true, hasSection = false),
        )
    }

    @Test
    fun `270 plain settings section returns to settings home then leaves`() {
        // 对照组：不是从控制页进的普通设置分节，先回设置首页；
        // 已在设置首页时返回才离开设置。证明上一条不是无条件回控制页。
        assertEquals(
            DrawerRouter.SettingsBack.SETTINGS_HOME,
            DrawerRouter.settingsBack(fromConsole = false, hasSection = true),
        )
        assertEquals(
            DrawerRouter.SettingsBack.LEAVE_SETTINGS,
            DrawerRouter.settingsBack(fromConsole = false, hasSection = false),
        )
    }

    @Test
    fun `270 home top bar actions only on chat page`() {
        // 对话页（HOME）显示搜索/新建；其余每个二级页都不显示，
        // 逐个枚举 EntryScreen，新增页面默认也不残留。
        assertTrue(DrawerRouter.showHomeTopBarActions(EntryScreen.HOME))
        for (screen in EntryScreen.values()) {
            if (screen == EntryScreen.HOME) continue
            assertFalse(
                "二级页 $screen 不得残留首页顶栏搜索/新建",
                DrawerRouter.showHomeTopBarActions(screen),
            )
        }
    }

    @Test
    fun `270 console and connection entries route to secondary screens without top bar`() {
        // 从抽屉入口 id 实际路由：控制入口进控制屏、工具与连接入口进
        // 工具屏，两者都是二级页，顶栏动作必须隐藏。
        val console = DrawerRouter.screenFor(DrawerController.ID_CONSOLE)
        assertEquals(EntryScreen.CONSOLE, console)
        assertFalse(DrawerRouter.showHomeTopBarActions(console))

        val connections = DrawerRouter.screenFor(DrawerController.ID_TOOLS_CONNECTIONS)
        assertEquals(EntryScreen.TOOLS, connections)
        assertFalse(DrawerRouter.showHomeTopBarActions(connections))

        // 对照组：新建对话入口回对话页，顶栏动作恢复显示。
        val home = DrawerRouter.screenFor(DrawerController.ID_NEW_CONVERSATION)
        assertEquals(EntryScreen.HOME, home)
        assertTrue(DrawerRouter.showHomeTopBarActions(home))
    }
}

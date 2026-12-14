package wherevercode.agent.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

/**
 * WhereverCode Phase B C2（批 2，第 3 步，T5）：抽屉路由表测试（纯 JVM JUnit 4）。
 * 入口 id → 屏幕的映射逐项断言；未知 id 路由到首页，不崩溃。
 * 只断言路由函数返回的屏幕 key，不启动 Activity、不碰 UI。
 */
class DrawerRoutingTest {

    @Test
    fun `all ten default entries route to their screens`() {
        val expected = mapOf(
            DrawerController.ID_NEW_CONVERSATION to EntryScreen.HOME,
            DrawerController.ID_HISTORY_SEARCH to EntryScreen.HISTORY,
            DrawerController.ID_PROJECTS to EntryScreen.PROJECTS,
            DrawerController.ID_TASKS to EntryScreen.TASKS,
            DrawerController.ID_AGENTS_TEAM to EntryScreen.AGENTS,
            DrawerController.ID_DEVICES to EntryScreen.DEVICES,
            DrawerController.ID_TOOLS_CONNECTIONS to EntryScreen.TOOLS,
            DrawerController.ID_RESULTS to EntryScreen.RESULTS,
            DrawerController.ID_HELP to EntryScreen.HELP,
            DrawerController.ID_SETTINGS to EntryScreen.SETTINGS,
        )
        assertEquals(DrawerController.DEFAULT_ORDER.toSet(), expected.keys)
        expected.forEach { (id, screen) ->
            assertEquals("entry $id", screen, DrawerRouter.screenFor(id))
        }
    }

    @Test
    fun `console entry routes to the console workbench`() {
        // WhereverCode 控制台（2026-11-11）：抽屉“扩展与资源”分组的 nav_console
        // 指向 DrawerController.ID_CONSOLE，不在 10 项默认一级入口里。
        assertEquals(EntryScreen.CONSOLE, DrawerRouter.screenFor(DrawerController.ID_CONSOLE))
        assertEquals(EntryScreen.CONSOLE, DrawerRouter.screenFor("nav_control"))
        assertEquals(EntryScreen.TEAM_CHANNEL, DrawerRouter.screenFor("nav_channels"))
        assertFalse(DrawerController.DEFAULT_ORDER.contains(DrawerController.ID_CONSOLE))
    }

    @Test
    fun `models entry routes to the models page under control`() {
        // WhereverCode 三件套（2026-11-19）：模型是控制菜单下与设备、Agent 并列的一页，
        // 不在 10 项默认一级入口里。
        assertEquals(EntryScreen.MODELS, DrawerRouter.screenFor(DrawerController.ID_MODELS))
        assertEquals(EntryScreen.MODELS, DrawerRouter.screenFor("nav_models"))
        assertEquals(EntryScreen.MODELS, DrawerRouter.screenFor("models"))
        assertFalse(DrawerController.DEFAULT_ORDER.contains(DrawerController.ID_MODELS))
    }

    @Test
    fun `270 home top bar actions only on chat screen`() {
        org.junit.Assert.assertTrue(DrawerRouter.showHomeTopBarActions(EntryScreen.HOME))
        listOf(
            EntryScreen.CONSOLE, EntryScreen.SETTINGS, EntryScreen.TOOLS,
            EntryScreen.AGENTS, EntryScreen.DEVICES, EntryScreen.MODELS,
            EntryScreen.TASKS, EntryScreen.MCP_PLUGINS, EntryScreen.HISTORY,
        ).forEach {
            org.junit.Assert.assertFalse("$it", DrawerRouter.showHomeTopBarActions(it))
        }
    }

    @Test
    fun `270 connection management from console returns to console`() {
        // 控制→连接管理（设置分节）：返回回控制页，不落设置首页。
        assertEquals(
            DrawerRouter.SettingsBack.CONSOLE,
            DrawerRouter.settingsBack(fromConsole = true, hasSection = true),
        )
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
    fun `unknown entry id routes home`() {
        assertEquals(EntryScreen.HOME, DrawerRouter.screenFor("no_such_entry"))
        assertEquals(EntryScreen.HOME, DrawerRouter.screenFor(""))
    }

    @Test
    fun `devices and agents route distinctly although they share one root view`() {
        // 设备入口与 Agent 入口共用 screenAgents 根视图（showEntry 内处理），
        // 但路由表本身必须区分两者，以便设备入口附加“滚动到设备区段”。
        assertEquals(EntryScreen.DEVICES, DrawerRouter.screenFor(DrawerController.ID_DEVICES))
        assertEquals(EntryScreen.AGENTS, DrawerRouter.screenFor(DrawerController.ID_AGENTS_TEAM))
    }
}

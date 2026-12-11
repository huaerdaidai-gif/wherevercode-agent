package wherevercode.agent.ui

import android.view.View
import android.widget.FrameLayout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

/**
 * 270 安卓控制导航返工（第 2 轮）：Activity 层导航协调器的真实
 * 页面行为测试（Robolectric，真实 View 层级）。
 *
 * 驱动的是 MainActivity 实际调用的 ActivityNavigationCoordinator：
 * showEntry 的屏幕可见性、连接管理返回、用量覆盖层整屏切换与
 * 顶栏动作收放都在这里断言真实 visibility / 层级顺序，
 * 不再只断言纯路由判定或回调计数。
 */
@RunWith(RobolectricTestRunner::class)
class ActivityNavigationCoordinatorTest {

    /** 与 MainActivity 相同的根层级形状：覆盖层先加、入口屏后加。 */
    private class Fixture {
        val root = FrameLayout(RuntimeEnvironment.getApplication())
        val usage = View(root.context)
        val profile = View(root.context)
        val chat = View(root.context)
        val settings = View(root.context)
        val console = View(root.context)
        val projects = View(root.context)
        val topBar = View(root.context)
        val search = View(root.context)
        val bell = View(root.context)

        val coordinator = ActivityNavigationCoordinator(
            screens = listOf(
                chat to setOf(EntryScreen.HOME),
                settings to setOf(EntryScreen.SETTINGS, EntryScreen.TOOLS),
                console to setOf(EntryScreen.CONSOLE),
                projects to setOf(EntryScreen.PROJECTS),
            ),
            topBar = topBar,
            homeTopBarActions = listOf(search, bell),
        )

        init {
            // 信息覆盖层添加序早于控制等后加屏（270 叠层根因的层级形状）。
            root.addView(usage)
            root.addView(profile)
            root.addView(chat)
            root.addView(settings)
            root.addView(console)
            root.addView(projects)
        }
    }

    @Test
    fun `270 connection management from console returns to console page`() {
        val f = Fixture()
        var currentEntry = DrawerController.ID_CONSOLE
        f.coordinator.applyEntry(EntryScreen.CONSOLE)
        assertEquals(View.VISIBLE, f.console.visibility)
        assertEquals(View.GONE, f.settings.visibility)

        // 从控制页打开连接管理：实际切到设置屏（工具与连接分节）。
        var sectionOpened = false
        val backTarget = f.coordinator.openConnectionManagement(
            currentEntry = currentEntry,
            consoleEntryId = DrawerController.ID_CONSOLE,
            toolsEntryId = DrawerController.ID_TOOLS_CONNECTIONS,
            showEntry = { entryId ->
                currentEntry = entryId
                f.coordinator.applyEntry(DrawerRouter.screenFor(entryId))
            },
            openConnectionsSection = { sectionOpened = true },
        )
        assertTrue(sectionOpened)
        assertEquals(DrawerController.ID_TOOLS_CONNECTIONS, backTarget)
        assertEquals(View.VISIBLE, f.settings.visibility)
        assertEquals(View.GONE, f.console.visibility)
        assertEquals(View.GONE, f.search.visibility)
        assertEquals(View.GONE, f.bell.visibility)

        // 执行实际返回处理：直接回控制页，不落设置首页。
        var cleared = false
        var settingsHomeShown = false
        val decision = f.coordinator.handleSettingsBack(
            consoleBackTarget = backTarget,
            currentEntry = currentEntry,
            hasSection = true,
            clearConsoleBack = { cleared = true },
            showConsole = {
                currentEntry = DrawerController.ID_CONSOLE
                f.coordinator.applyEntry(EntryScreen.CONSOLE)
            },
            showSettingsHome = { settingsHomeShown = true },
            leaveSettings = {},
        )
        assertEquals(DrawerRouter.SettingsBack.CONSOLE, decision)
        assertTrue(cleared)
        assertEquals(false, settingsHomeShown)
        assertEquals(View.VISIBLE, f.console.visibility)
        assertEquals(View.GONE, f.settings.visibility)
        assertEquals(View.GONE, f.search.visibility)
        assertEquals(View.GONE, f.bell.visibility)
    }

    @Test
    fun `270 plain settings back goes home then leaves`() {
        val f = Fixture()
        f.coordinator.applyEntry(EntryScreen.SETTINGS)
        var homeShown = false
        var left = false
        // 对照组：不是从控制页进的分节，先回设置首页。
        val first = f.coordinator.handleSettingsBack(
            consoleBackTarget = null,
            currentEntry = DrawerController.ID_SETTINGS,
            hasSection = true,
            clearConsoleBack = {},
            showConsole = {},
            showSettingsHome = { homeShown = true },
            leaveSettings = { left = true },
        )
        assertEquals(DrawerRouter.SettingsBack.SETTINGS_HOME, first)
        assertTrue(homeShown)
        assertEquals(false, left)
        // 已在设置首页时返回才离开设置。
        val second = f.coordinator.handleSettingsBack(
            consoleBackTarget = null,
            currentEntry = DrawerController.ID_SETTINGS,
            hasSection = false,
            clearConsoleBack = {},
            showConsole = {},
            showSettingsHome = {},
            leaveSettings = { left = true },
        )
        assertEquals(DrawerRouter.SettingsBack.LEAVE_SETTINGS, second)
        assertTrue(left)
    }

    @Test
    fun `270 usage overlay replaces console without stacking and back restores`() {
        val f = Fixture()
        f.coordinator.applyEntry(EntryScreen.CONSOLE)
        assertEquals(View.VISIBLE, f.console.visibility)

        // 从控制页打开用量页：整屏切换，底下不残留控制/设置/对话内容。
        val overlay = f.coordinator.showInfoOverlay(previous = null, root = f.usage)
        assertEquals(f.usage, overlay)
        assertEquals(View.VISIBLE, f.usage.visibility)
        assertEquals(View.GONE, f.console.visibility)
        assertEquals(View.GONE, f.settings.visibility)
        assertEquals(View.GONE, f.chat.visibility)
        assertEquals(View.GONE, f.projects.visibility)
        assertEquals(View.GONE, f.search.visibility)
        assertEquals(View.GONE, f.bell.visibility)
        // 覆盖层被提到根层级最前，不被后加的控制屏盖住。
        assertEquals(f.root.childCount - 1, f.root.indexOfChild(f.usage))

        // 覆盖层之间切换也不叠加：打开个人资料后用量收起。
        val profile = f.coordinator.showInfoOverlay(previous = overlay, root = f.profile)
        assertEquals(View.GONE, f.usage.visibility)
        assertEquals(View.VISIBLE, f.profile.visibility)
        assertEquals(View.GONE, f.console.visibility)

        // 返回：覆盖层收起，恢复控制页，顶栏动作仍不残留。
        f.coordinator.hideInfoOverlay(profile, EntryScreen.CONSOLE)
        assertEquals(View.GONE, f.profile.visibility)
        assertEquals(View.VISIBLE, f.console.visibility)
        assertEquals(View.GONE, f.settings.visibility)
        assertEquals(View.GONE, f.search.visibility)
        assertEquals(View.GONE, f.bell.visibility)
    }

    @Test
    fun `270 secondary pages hide home top bar actions and home restores`() {
        val f = Fixture()
        f.coordinator.applyEntry(EntryScreen.HOME)
        assertEquals(View.VISIBLE, f.chat.visibility)
        assertEquals(View.VISIBLE, f.search.visibility)
        assertEquals(View.VISIBLE, f.bell.visibility)
        assertEquals(View.VISIBLE, f.topBar.visibility)

        // 代表性二级页：控制、工具与连接，搜索/新建直接 GONE。
        f.coordinator.applyEntry(EntryScreen.CONSOLE)
        assertEquals(View.VISIBLE, f.console.visibility)
        assertEquals(View.GONE, f.chat.visibility)
        assertEquals(View.GONE, f.search.visibility)
        assertEquals(View.GONE, f.bell.visibility)

        f.coordinator.applyEntry(EntryScreen.TOOLS)
        assertEquals(View.VISIBLE, f.settings.visibility)
        assertEquals(View.GONE, f.console.visibility)
        assertEquals(View.GONE, f.search.visibility)
        assertEquals(View.GONE, f.bell.visibility)

        // 项目页自带页眉：全局顶栏也收起。
        f.coordinator.applyEntry(EntryScreen.PROJECTS)
        assertEquals(View.VISIBLE, f.projects.visibility)
        assertEquals(View.GONE, f.topBar.visibility)
        assertEquals(View.GONE, f.search.visibility)

        // 回对话页：搜索/新建与顶栏恢复 VISIBLE。
        f.coordinator.applyEntry(EntryScreen.HOME)
        assertEquals(View.VISIBLE, f.chat.visibility)
        assertEquals(View.GONE, f.projects.visibility)
        assertEquals(View.VISIBLE, f.topBar.visibility)
        assertEquals(View.VISIBLE, f.search.visibility)
        assertEquals(View.VISIBLE, f.bell.visibility)
    }
}

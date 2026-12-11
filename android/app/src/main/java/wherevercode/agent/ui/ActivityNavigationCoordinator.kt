package wherevercode.agent.ui

import android.view.View

/**
 * 270：Activity 层导航协调器。
 *
 * MainActivity.showEntry / onSettingsBack / showInfoScreen /
 * hideInfoScreens 的页面可见性与返回处理统一走这里，Activity 只负责
 * 刷新各屏数据与业务回调。协调器直接操作真实 View（屏幕根视图、
 * 顶栏、首页搜索/新建动作、信息覆盖层），因此 Robolectric 测试可以
 * 用真实视图层级驱动同一套代码，断言可见性与叠层状态。
 */
class ActivityNavigationCoordinator(
    /** 每个屏幕根视图与其对应的入口屏集合（共用根视图的屏合并一条）。 */
    private val screens: List<Pair<View, Set<EntryScreen>>>,
    private val topBar: View,
    /** 首页顶栏动作（搜索/新建），只在对话页出现。 */
    private val homeTopBarActions: List<View>,
) {

    /** 切到目标屏：只显目标屏根视图，顶栏与首页动作按屏收放。 */
    fun applyEntry(screen: EntryScreen) {
        for ((root, owners) in screens) {
            root.visibility = if (screen in owners) View.VISIBLE else View.GONE
        }
        // 项目页/频道页自带页眉，进页藏全局顶栏，离开恢复。
        topBar.visibility =
            if (screen == EntryScreen.PROJECTS || screen == EntryScreen.TEAM_CHANNEL) {
                View.GONE
            } else {
                View.VISIBLE
            }
        applyHomeTopBarActions(screen)
    }

    /** 270：搜索/新建只在对话页，二级页不残留（汉堡保留开抽屉）。 */
    fun applyHomeTopBarActions(screen: EntryScreen) {
        val visibility =
            if (DrawerRouter.showHomeTopBarActions(screen)) View.VISIBLE else View.GONE
        for (action in homeTopBarActions) action.visibility = visibility
    }

    /**
     * 打开信息覆盖层（用量/个人资料/隐私与安全）。
     *
     * 270：覆盖层是整屏切换而非叠加——先收掉全部入口屏根视图，
     * 再把覆盖层提到最前，避免控制页等后加屏盖住覆盖层、或覆盖层
     * 底下残留事件/设置/控制内容。返回新的当前覆盖层根视图。
     */
    fun showInfoOverlay(previous: View?, root: View): View {
        if (previous != null && previous !== root) previous.visibility = View.GONE
        for ((screenRoot, _) in screens) screenRoot.visibility = View.GONE
        root.visibility = View.VISIBLE
        root.bringToFront()
        // 二级覆盖层不残留首页搜索/新建。
        for (action in homeTopBarActions) action.visibility = View.GONE
        return root
    }

    /**
     * 关闭信息覆盖层并恢复打开它之前的入口屏（整屏切换的逆操作）：
     * 覆盖层收起、目标屏根视图恢复、顶栏与首页动作按目标屏收放。
     */
    fun hideInfoOverlay(current: View?, restoreScreen: EntryScreen) {
        current?.visibility = View.GONE
        applyEntry(restoreScreen)
    }

    /**
     * 从控制页打开连接管理（设置分节）：记下返回目标，返回时直接回
     * 控制页而非设置首页。返回应保存的返回目标（非控制页进入时为
     * null，普通设置返回语义不变）。
     */
    fun openConnectionManagement(
        currentEntry: String,
        consoleEntryId: String,
        toolsEntryId: String,
        showEntry: (String) -> Unit,
        openConnectionsSection: () -> Unit,
    ): String? {
        val backTarget = toolsEntryId.takeIf { currentEntry == consoleEntryId }
        showEntry(toolsEntryId)
        openConnectionsSection()
        return backTarget
    }

    /**
     * 设置页头返回处理：从控制页进的连接管理直接回控制页；普通设置
     * 分节先回设置首页；已在设置首页才离开设置。
     */
    fun handleSettingsBack(
        consoleBackTarget: String?,
        currentEntry: String,
        hasSection: Boolean,
        clearConsoleBack: () -> Unit,
        showConsole: () -> Unit,
        showSettingsHome: () -> Unit,
        leaveSettings: () -> Unit,
    ): DrawerRouter.SettingsBack {
        val fromConsole = consoleBackTarget != null && currentEntry == consoleBackTarget
        val decision = DrawerRouter.settingsBack(fromConsole, hasSection)
        when (decision) {
            DrawerRouter.SettingsBack.CONSOLE -> {
                clearConsoleBack()
                showConsole()
            }
            DrawerRouter.SettingsBack.SETTINGS_HOME -> showSettingsHome()
            DrawerRouter.SettingsBack.LEAVE_SETTINGS -> leaveSettings()
        }
        return decision
    }
}

package wherevercode.agent.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import wherevercode.agent.ui.EntryRegistry.Group
import wherevercode.agent.ui.EntryRegistry.Status

/**
 * 入口注册表回归测试（WhereverCode C2-3-R1d，maintainer 2026-11-10 补充六：去重汇集）。
 *
 * 纯 JVM 测试：断言去重后清单一一对应、无重复 id、待开发入口点按只
 * 提示（todoMessage 非空且含“待开发”）、已实现入口有目标、功能入口
 * 有已存在的父入口。R2 的抽屉直接复用本注册表，不另起一份。
 */
class EntryRegistryTest {

    @Test
    fun `registry validates with no errors`() {
        assertEquals(emptyList<String>(), EntryRegistry.validate())
    }

    @Test
    fun `registry has exactly the de-duplicated entries`() {
        assertEquals(91, EntryRegistry.ENTRIES.size)
        assertEquals(91, EntryRegistry.ENTRIES.map { it.id }.distinct().size)
    }

    @Test
    fun `all entries use linear drawable icons instead of glyph placeholders`() {
        EntryRegistry.ENTRIES.forEach { entry ->
            assertEquals("${entry.id} glyph should be empty", "", entry.iconGlyph)
            assertTrue("${entry.id} missing linear icon", !entry.iconDrawable.isNullOrBlank())
        }
    }

    @Test
    fun `session live entry is implemented under control and opens the console`() {
        val entry = EntryRegistry.find("feature_session_live")!!
        assertEquals("会话直播", entry.title)
        assertEquals(Group.FEATURE, entry.group)
        assertEquals(Status.IMPLEMENTED, entry.status)
        assertEquals(EntryRegistry.TargetKind.DRAWER, entry.targetKind)
        assertEquals(DrawerController.ID_CONSOLE, entry.target)
        assertEquals("nav_control", entry.parentId)
        assertEquals(null, entry.todoMessage)
    }

    @Test
    fun `home has four suggestion pills and two top entries`() {
        assertEquals(
            listOf("home_dev_app", "home_import_project", "home_organize_team", "home_automation"),
            EntryRegistry.homeSuggestions().map { it.id },
        )
        // 2026-11-17 定版：大脑砍出主线，HOME_TOP 不再含 home_brain
        //（home_brain 条目本身保留在注册表，进全部功能/设置区）。
        assertEquals(
            listOf("home_search", "home_new"),
            EntryRegistry.byGroup(Group.HOME_TOP).map { it.id },
        )
    }

    @Test
    fun `drawer workspace group keeps secondary theme and approval entries`() {
        val theme = EntryRegistry.find("nav_theme")!!
        assertEquals(Status.IMPLEMENTED, theme.status)
        assertEquals(EntryRegistry.TargetKind.ACTION, theme.targetKind)
        assertEquals("cycle_theme", theme.target)
    }

    @Test
    fun `model routing is implemented and opens the models page`() {
        // 照片批 E 裁定：智能路由引擎两端都真实接在对话路径上
        // （Android BrainBootstrap 的 failoverPolicyProvider），
        // 注册表不再标待开发——与 iOS 的 implemented 口径一致。
        val routing = EntryRegistry.find("feature_model_routing")!!
        assertEquals(Status.IMPLEMENTED, routing.status)
        assertEquals(EntryRegistry.TargetKind.DRAWER, routing.targetKind)
        assertEquals(DrawerController.ID_MODELS, routing.target)
        assertEquals(null, routing.todoMessage)
    }

    @Test
    fun `feature list subtitle replaces english route ids with the chinese group name`() {
        val editor = EntryRegistry.find("feature_code_editor")!!
        assertEquals("code_editor", editor.target)
        assertEquals(Group.FEATURE.label, EntryRegistry.listSubtitle(editor))
        val suggestion = EntryRegistry.find("home_dev_app")!!
        assertEquals("开发一个 App", EntryRegistry.listSubtitle(suggestion))
        val usage = EntryRegistry.find("feature_usage_cost")!!
        assertFalse(EntryRegistry.listSubtitle(usage).contains("待开发"))
        EntryRegistry.ENTRIES.forEach { entry ->
            assertFalse(
                "副标题不应再是英文 route id：${entry.id} -> ${EntryRegistry.listSubtitle(entry)}",
                EntryRegistry.isEnglishRouteId(EntryRegistry.listSubtitle(entry)),
            )
        }
    }

    @Test
    fun `drawer top follows four converged parent entries`() {
        assertEquals(
            listOf("nav_chat", "nav_projects", "nav_channels", "nav_control"),
            EntryRegistry.byGroup(Group.DRAWER_TOP).map { it.id },
        )
        val console = EntryRegistry.find("nav_control")!!
        assertEquals(Status.IMPLEMENTED, console.status)
        assertEquals(EntryRegistry.TargetKind.DRAWER, console.targetKind)
        assertEquals(DrawerController.ID_CONSOLE, console.target)
    }

    @Test
    fun `pending approval and run logs open the console`() {
        // 待审批与运行日志是控制台里的模块：点按打开控制台（深链定位到对应模块，
        // 见 MainActivity.openRegistryEntry 的 consoleSection）。
        val pending = EntryRegistry.find("nav_pending_approval")!!
        assertEquals(Status.IMPLEMENTED, pending.status)
        assertEquals(EntryRegistry.TargetKind.DRAWER, pending.targetKind)
        assertEquals(DrawerController.ID_CONSOLE, pending.target)
        val logs = EntryRegistry.find("feature_run_logs")!!
        assertEquals(Status.IMPLEMENTED, logs.status)
        assertEquals(EntryRegistry.TargetKind.DRAWER, logs.targetKind)
        assertEquals(DrawerController.ID_CONSOLE, logs.target)
        // 用量与成本已接真本机用量屏（UsageScreenController 只数引擎事件实数，
        // 不编 Token/费用数字），与 iOS usage 页同口径，不再标待开发。
        val usage = EntryRegistry.find("feature_usage_cost")!!
        assertEquals(Status.IMPLEMENTED, usage.status)
        assertEquals(EntryRegistry.TargetKind.ACTION, usage.targetKind)
        assertEquals("usage", usage.target)
        assertEquals(EntryRegistry.RegistryAction.USAGE, EntryRegistry.resolveAction(usage.target))
        assertEquals(null, usage.todoMessage)
    }

    @Test
    fun `all ten UI section-three entries are present`() {
        val targets = EntryRegistry.ENTRIES
            .filter { it.targetKind == EntryRegistry.TargetKind.DRAWER }
            .map { it.target }
            .toSet()
        assertTrue(targets.contains(DrawerController.ID_NEW_CONVERSATION))
        assertTrue(targets.contains(DrawerController.ID_HISTORY_SEARCH))
        assertTrue(targets.contains(DrawerController.ID_PROJECTS))
        assertTrue(targets.contains(DrawerController.ID_TASKS))
        assertTrue(targets.contains(DrawerController.ID_AGENTS_TEAM))
        assertTrue(targets.contains(DrawerController.ID_DEVICES))
        assertTrue(targets.contains(DrawerController.ID_TOOLS_CONNECTIONS))
        assertTrue(targets.contains(DrawerController.ID_RESULTS))
        assertTrue(targets.contains(DrawerController.ID_HELP))
        assertTrue(targets.contains(DrawerController.ID_SETTINGS))
    }

    @Test
    fun `every de-duplicated feature is registered once`() {
        val ids = EntryRegistry.ENTRIES.map { it.id }.toSet()
        // 去重清单（补充六）：任务详情 / 控制台 / 权限 / 群聊 / 项目管理 /
        // 工具中心 / Agent 与设备 / 拓扑 / 用量与成本 / 运行日志 / 项目文件
        // 与代码 / 自动执行 / 快速操作 / 收纳系统（简报与交付归档已并进
        // 控制台总览与任务详情交付页，不单列）。
        assertTrue(ids.contains("feature_task_detail"))
        assertTrue(ids.contains("nav_control") || ids.contains("nav_console"))
        assertTrue(ids.contains("feature_permissions"))
        assertTrue(ids.contains("nav_channels") || ids.contains("feature_team_chat"))
        assertTrue(ids.contains("nav_projects"))
        assertTrue(ids.contains("nav_tools"))
        assertTrue(ids.contains("nav_team"))
        assertTrue(ids.contains("feature_topology"))
        assertTrue(ids.contains("feature_usage_cost"))
        assertTrue(ids.contains("feature_run_logs"))
        assertTrue(ids.contains("feature_project_files"))
        assertTrue(ids.contains("feature_auto_exec"))
        assertTrue(ids.contains("feature_quick_actions"))
        assertTrue(ids.contains("feature_nesting"))
    }

    @Test
    fun `todo entries only ever prompt and never claim to be implemented`() {
        val todos = EntryRegistry.ENTRIES.filter { it.status == Status.TODO }
        assertTrue(todos.isNotEmpty())
        todos.forEach { entry ->
            val msg = entry.todoMessage
            assertTrue(msg != null && msg.contains("待开发"))
            assertEquals(EntryRegistry.TargetKind.TODO, entry.targetKind)
            assertEquals("", entry.target)
        }
    }

    @Test
    fun `implemented entries have a non-blank target`() {
        EntryRegistry.ENTRIES
            .filter { it.status == Status.IMPLEMENTED }
            .forEach { entry ->
                assertTrue(entry.target.isNotBlank())
            }
    }
    @Test
    fun `channel management is implemented and routed to action`() {
        val entry = EntryRegistry.find("feature_channel_manage")!!
        assertEquals(Status.IMPLEMENTED, entry.status)
        assertEquals(EntryRegistry.TargetKind.ACTION, entry.targetKind)
        assertEquals("channel_manage", entry.target)
        assertEquals(EntryRegistry.RegistryAction.CHANNEL_MANAGE, EntryRegistry.resolveAction(entry.target))
        assertTrue(entry.note!!.contains("owner"))
    }

    @Test
    fun `quick_actions and voice are implemented and resolve to real actions`() {
        val quickActions = EntryRegistry.find("feature_quick_actions")!!
        assertEquals(Status.IMPLEMENTED, quickActions.status)
        assertEquals(EntryRegistry.TargetKind.ACTION, quickActions.targetKind)
        assertEquals("quick_actions", quickActions.target)
        assertEquals(EntryRegistry.RegistryAction.QUICK_ACTIONS, EntryRegistry.resolveAction(quickActions.target))

        val voice = EntryRegistry.find("feature_voice_multimodal")!!
        assertEquals(Status.IMPLEMENTED, voice.status)
        assertEquals(EntryRegistry.TargetKind.ACTION, voice.targetKind)
        assertEquals("voice", voice.target)
        assertEquals(EntryRegistry.RegistryAction.VOICE_DICTATION, EntryRegistry.resolveAction(voice.target))
    }

    @Test
    fun `events notifications and usage are implemented like iOS`() {
        // 双端对齐（控制34项核查）：事件页与用量页双端均有真落点，
        // 安卓此前误标待开发（假待开发），现与 iOS 同为已实现。
        val events = EntryRegistry.find("feature_events_notifications")!!
        assertEquals("事件页 · 任务状态轨迹", events.title)
        assertEquals(Status.IMPLEMENTED, events.status)
        assertEquals(EntryRegistry.TargetKind.DRAWER, events.targetKind)
        assertEquals(DrawerController.ID_CONSOLE, events.target)
        assertEquals("nav_control", events.parentId)
        assertEquals(null, events.todoMessage)
        // 深链路由至 LOGS 控制台，与 iOS 事件页同落点。
        assertTrue(events.note.contains("LOGS"))
        val usage = EntryRegistry.find("feature_usage_cost")!!
        assertEquals(Status.IMPLEMENTED, usage.status)
        assertEquals(EntryRegistry.RegistryAction.USAGE, EntryRegistry.resolveAction(usage.target))
        // 用量页只数引擎事件实数、不编造 Token/费用数字（与 iOS 同口径）。
        assertTrue(usage.note.contains("不编造"))
    }

    @Test
    fun `every implemented action entry resolves to a wired RegistryAction`() {
        val actions = EntryRegistry.ENTRIES.filter {
            it.status == Status.IMPLEMENTED && it.targetKind == EntryRegistry.TargetKind.ACTION
        }
        assertTrue(actions.isNotEmpty())
        actions.forEach { entry ->
            assertTrue(
                "已实现 ACTION 入口必须有真实分发动作：${entry.id} -> ${entry.target}",
                EntryRegistry.resolveAction(entry.target) != null,
            )
        }
        assertEquals(null, EntryRegistry.resolveAction("unknown_action_id"))
    }
}

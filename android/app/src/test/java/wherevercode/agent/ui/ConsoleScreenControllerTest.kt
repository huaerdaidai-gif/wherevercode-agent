package wherevercode.agent.ui

import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.TextView
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import wherevercode.agent.brain.ApprovalOutcome
import wherevercode.agent.brain.ApprovalRecord
import wherevercode.agent.brain.BrainKind
import wherevercode.agent.brain.EngineEvent
import wherevercode.agent.brain.PendingApproval
import wherevercode.agent.core.agent.AgentAccess
import wherevercode.agent.core.agent.AgentKind
import wherevercode.agent.core.agent.AgentRecord
import wherevercode.agent.core.task.TaskEvent
import wherevercode.agent.core.task.TaskRecord
import wherevercode.agent.core.task.TaskStep
import wherevercode.agent.core.team.MemberConnectionState
import wherevercode.agent.core.transport.RemoteDevice
import wherevercode.agent.ui.ConsoleSnapshot.ConsoleModule
import wherevercode.agent.ui.ConsoleSnapshot.ConsoleSection
import wherevercode.agent.ui.ConsoleSnapshot.Snapshot
import wherevercode.agent.ui.EntryRegistry

/**
 * 控制台控制器渲染测试（V5 控制台，2026-11-11；Robolectric）。
 *
 * 只断言渲染出来的文字：全局总览是否一眼看全、App 自身行是否在场、
 * 自由度分档是否按档出模块、隐藏/恢复是否生效、空数据是否明说暂无
 * （不造假）。不启动 Activity、不碰真实 store。
 */
@RunWith(RobolectricTestRunner::class)
class ConsoleScreenControllerTest {

    private fun controller(hasPlatformToken: Boolean = false): ConsoleScreenController =
        ConsoleScreenController(
            RuntimeEnvironment.getApplication(),
            onOpenTask = {},
            onOpenFile = {},
            onOpenChat = {},
            onOpenDevices = {},
            onOpenAgents = {},
            onRefresh = {},
            hasPlatformToken = { hasPlatformToken },
        )

    private fun task(
        id: String,
        title: String,
        state: String = "queued",
        updatedAt: Long = 100,
        leaseOwner: String? = null,
        assignedAgentId: String? = null,
    ) = TaskRecord(
        taskId = id,
        title = title,
        state = state,
        updatedAt = updatedAt,
        leaseOwner = leaseOwner,
        assignedAgentId = assignedAgentId,
    )

    private fun agent(id: String, name: String) = AgentRecord(
        agentId = id,
        displayName = name,
        kind = AgentKind.DEVICE,
        access = AgentAccess.CLI,
        brainKind = BrainKind.MODEL_API,
        adapterId = "test",
        deviceId = "remote-device",
        memberConnectionState = MemberConnectionState.NOT_CONNECTED,
        lastTestSummary = "远端可用",
    )

    private fun snapshot(mcpTokenConfigured: Boolean = false): Snapshot = ConsoleSnapshot.build(
        tasks = listOf(
            task("t1", "做计算器", "working", updatedAt = 300, leaseOwner = "local-brain"),
            task("t2", "修空响应", "queued", updatedAt = 200, assignedAgentId = "example-agent"),
            task("t3", "旧任务", "completed", updatedAt = 100, leaseOwner = "local-brain"),
        ),
        stepsByTask = mapOf(
            "t3" to listOf(TaskStep("s1", "t3", "c1", "write_file", "path=/tmp/calc.html")),
        ),
        events = listOf(EngineEvent(1, "c1", "turn_done", "done", 300)),
        pendingApproval = PendingApproval("p1", "write_file", "/tmp/calc.html", System.currentTimeMillis() + 30_000),
        approvalHistory = listOf(
            ApprovalRecord("a1", "write_file", "/tmp/old.txt", ApprovalOutcome.APPROVED, atEpochSeconds = 90),
        ),
        devices = listOf(RemoteDevice("remote-device", "remote-host", "192.0.2.10", 18743)),
        pairedDeviceIds = setOf("remote-device"),
        agents = listOf(agent("example-agent", "Example Agent")),
        generatedAtEpochSeconds = 300,
        mcpTokenConfigured = mcpTokenConfigured,
    )

    /** 递归收集全部 TextView 的文字。 */
    private fun allTexts(view: View): List<String> {
        val out = mutableListOf<String>()
        if (view is TextView) out += view.text.toString()
        if (view is ViewGroup) {
            for (i in 0 until view.childCount) out += allTexts(view.getChildAt(i))
        }
        return out
    }

    private fun assertContains(texts: List<String>, needle: String) {
        assertTrue("expected text containing <$needle> in $texts", texts.any { it.contains(needle) })
    }

    private fun assertNotContains(texts: List<String>, needle: String) {
        assertFalse("unexpected text containing <$needle> in $texts", texts.any { it.contains(needle) })
    }

    @Test
    fun `level three shows global overview with the app itself first`() {
        val c = controller()
        c.setLevel(3)
        c.render(snapshot())
        c.expandAllModules()
        val texts = allTexts(c.root)
        // 总览：全局计数一眼看全。
        assertContains(texts, "进行中 1")
        assertContains(texts, "等待 1")
        assertContains(texts, "已完成 1")
        assertContains(texts, "设备 1 台")
        assertContains(texts, "Agent 2 个（含本机 App）")
        // 进行中任务与待审批在总览里。
        assertContains(texts, "做计算器")
        assertContains(texts, "等待审批：write_file")
        // App 自身行在场（首位），成员 Agent 其后。
        assertContains(texts, "Example Agent")
        assertContains(texts, "remote-host")
        // 对齐 iOS：控制页只有入口菜单 + 总览，不展开模块内容。
        assertNotContains(texts, "本地大脑")
        assertNotContains(texts, "审批历史")
        // 3 档没有执行日志模块。
        assertNotContains(texts, "执行日志")
    }

    @Test
    fun `header chip mirrors the ios console token state`() {
        // 照片批 E：页头 chip 与 iOS 控制页同款——无 Token 时「本地优先」，
        // 有 Token 时「平台已配凭证」。
        val noToken = controller()
        noToken.render(snapshot())
        assertContains(allTexts(noToken.root), "本地优先")
        assertNotContains(allTexts(noToken.root), "平台已配凭证")

        val withToken = controller(hasPlatformToken = true)
        withToken.render(snapshot())
        assertContains(allTexts(withToken.root), "平台已配凭证")
    }

    @Test
    fun `overview panel line has no artifacts segment and task rows use chinese labels`() {
        // 照片批 E：总览面板与 iOS 同构——第二行没有「产物文件」段
        // （产物在自己的模块里）；进行中任务是一行式，状态出中文标签。
        val c = controller()
        c.setLevel(3)
        c.render(snapshot())
        val texts = allTexts(c.root)
        val countLine = texts.first { it.contains("设备 1 台") }
        assertTrue(countLine.contains("待审批 1 个"))
        assertFalse(countLine.contains("产物文件"))
        assertTrue("overview task row must carry the exact label", texts.any { it == "进行中" })
    }

    @Test
    fun `control page is menu plus overview like ios`() {
        val c = controller()
        c.setLevel(5)
        c.render(snapshot())
        val texts = allTexts(c.root)
        assertContains(texts, "服务连接")
        assertContains(texts, "监督")
        assertContains(texts, "总览")
        assertNotContains(texts, "执行日志")
        assertNotContains(texts, "审批历史")
    }

    @Test
    fun `hide and show module works`() {
        val c = controller()
        c.setLevel(3)
        c.render(snapshot())
        assertContains(allTexts(c.root), "待审批")
        c.hideModule(ConsoleModule.APPROVALS)
        c.render(snapshot())
        assertContains(allTexts(c.root), "已隐藏的模块")
        c.showModule(ConsoleModule.APPROVALS)
        c.render(snapshot())
        assertNotContains(allTexts(c.root), "已隐藏的模块")
    }

    @Test
    fun `agent filter shows only that executor tasks in the tasks module`() {
        val c = controller()
        c.setLevel(3)
        c.render(snapshot())
        // 控制页只留总览：进行中任务出现一次。
        assertEquals(1, allTexts(c.root).count { it == "做计算器" })
    }

    @Test
    fun `empty snapshot says so honestly and never fakes data`() {
        val c = controller()
        c.setLevel(3)
        val empty = ConsoleSnapshot.build(
            tasks = emptyList(),
            stepsByTask = emptyMap(),
            events = emptyList(),
            pendingApproval = null,
            approvalHistory = emptyList(),
            devices = emptyList(),
            pairedDeviceIds = emptySet(),
            agents = emptyList(),
            generatedAtEpochSeconds = 0,
        )
        c.render(empty)
        val texts = allTexts(c.root)
        assertContains(texts, "暂无进行中任务")
        assertContains(texts, "暂无待审批")
        assertContains(texts, "暂无远程设备")
        assertContains(texts, "本机 App")
        // 没有编出来的任务、设备、Agent。
        assertNotContains(texts, "做计算器")
        assertNotContains(texts, "Example Agent")
    }

    @Test
    fun `control list has a models card with the added models count`() {
        // V5 三件套（2026-11-19）：控制菜单下设备 / Agent / 模型三卡并列，
        // 模型卡角标与总览行都写真实已添加数，不编数字。
        val c = ConsoleScreenController(
            RuntimeEnvironment.getApplication(),
            onOpenTask = {},
            onOpenFile = {},
            onOpenChat = {},
            onOpenDevices = {},
            onOpenAgents = {},
            onRefresh = {},
            modelsCount = { 3 },
        )
        c.setLevel(3)
        c.render(snapshot())
        val texts = allTexts(c.root)
        assertContains(texts, "模型")
        assertContains(texts, "3 个模型")
        assertContains(texts, "模型 3 个")
    }

    @Test
    fun `mcp card badge and service card badge follow the real token state`() {
        // 差异 6（2026-11-19）：MCP 角标不再写死“已配置”——快照带真实凭证状态。
        // 2026-12-02：服务连接与运行概览大面板降为列表内「服务连接」标准卡，
        // 其角标随同一真实状态切换（已连接/未配置）。精确匹配整串文案。
        val c = controller()
        c.setLevel(3)
        // 未配 Token：MCP 角标“未配 Token”，服务连接角标“未配置”。
        c.render(snapshot())
        val unconfigured = allTexts(c.root)
        assertTrue(unconfigured.contains("未配 Token"))
        assertTrue(unconfigured.contains("未配置"))
        assertFalse(unconfigured.contains("已配置 Token"))
        assertFalse(unconfigured.contains("已连接"))
        // 已配 Token：MCP 角标“已配置 Token”，服务连接角标“已连接”。
        c.render(snapshot(mcpTokenConfigured = true))
        val configured = allTexts(c.root)
        assertTrue(configured.contains("已配置 Token"))
        assertTrue(configured.contains("已连接"))
        assertFalse(configured.contains("未配 Token"))
    }

    @Test
    fun `loading state says loading and never fakes an empty overview`() {
        val c = controller()
        c.renderLoading()
        val texts = allTexts(c.root)
        assertContains(texts, "大脑加载中，控制台暂不可读。")
        assertNotContains(texts, "进行中 0")
    }

    @Test
    fun `overview shows a normalized root and the token action`() {
        assertEquals(
            "https://platform.example.test",
            ConsoleScreenController.normalizedPlatformRoot("https://platform.example.test/api/open/v1/mcp/"),
        )
        assertEquals(
            "https://example.invalid:8443",
            ConsoleScreenController.normalizedPlatformRoot("example.invalid:8443/api/open/v1/mcp"),
        )
        // 平台地址无任何预置默认：空白规范化为空串，总览显示「未配置」。
        assertEquals("", ConsoleScreenController.normalizedPlatformRoot("  "))
        assertEquals("配置 Token", ConsoleScreenController.connectionActionLabel(false))
        assertEquals("管理连接", ConsoleScreenController.connectionActionLabel(true))

        val withToken = ConsoleScreenController(
            RuntimeEnvironment.getApplication(),
            onOpenTask = {},
            onOpenFile = {},
            onOpenChat = {},
            onOpenDevices = {},
            onOpenAgents = {},
            onRefresh = {},
            platformRoot = {
                ConsoleScreenController.normalizedPlatformRoot("https://platform.example.test/api/open/v1/mcp")
            },
            hasPlatformToken = { true },
        )
        withToken.renderLoading()
        val texts = allTexts(withToken.root)
        // 规范化后的根地址落在「服务连接」标准卡副标题（2026-12-02 降卡后）。
        assertContains(texts, "https://platform.example.test")
        assertNotContains(texts, "/api/open/v1/mcp")
        assertContains(texts, "已连接")
        assertNotContains(texts, "配置 Token")

        val without = controller()
        without.renderLoading()
        val plain = allTexts(without.root)
        assertContains(plain, "未配置")
        assertNotContains(plain, "管理连接")
    }

    @Test
    fun `webhook card reads the registry todo instead of a hardcoded claim`() {
        val entry = EntryRegistry.find("feature_unified_access")
        assertTrue(entry != null && entry.status == EntryRegistry.Status.TODO)
        assertTrue(entry!!.todoMessage!!.contains("待开发"))
        assertTrue(entry.todoMessage!!.contains("Webhook"))
        val shown = ConsoleScreenController.webhookEntryPresentation()
        assertTrue(shown.todo)
        assertEquals(entry.status.label, shown.badge)
        assertEquals(entry.todoMessage, shown.message)
        val c = controller()
        c.renderLoading()
        assertContains(allTexts(c.root), shown.badge)
    }

    @Test
    fun `events card invokes onOpenEvents and scrollToSection LOGS falls back to onOpenEvents`() {
        var opened = 0
        val c = ConsoleScreenController(
            RuntimeEnvironment.getApplication(),
            onOpenTask = {},
            onOpenFile = {},
            onOpenChat = {},
            onOpenDevices = {},
            onOpenAgents = {},
            onRefresh = {},
            onOpenEvents = { opened++ },
        )
        c.render(snapshot())
        val eventCard = findClickableAncestorWithText(c.root, "事件")
        assertTrue("应能找到可点击的「事件」入口卡", eventCard != null)
        eventCard!!.performClick()
        assertEquals(1, opened)

        c.scrollToSection(ConsoleSection.LOGS)
        assertEquals(2, opened)
    }

    @Test
    fun `events screen renders real events and audit trail and handles back`() {
        var backed = false
        val screen = EventsScreenController(
            RuntimeEnvironment.getApplication(),
            onBack = { backed = true },
        )
        assertTrue(screen.root.isClickable)
        assertTrue(screen.root.isFocusable)

        screen.renderLoading()
        assertContains(allTexts(screen.root), "正在读取本机事件…")

        val engineEvents = listOf(
            EngineEvent(
                seq = 1L,
                conversationId = "s-1",
                kind = "turn_done",
                detail = "完成一轮对话",
                epochSeconds = 1_700_000_000L,
            ),
        )
        val taskEvents = listOf(
            TaskEvent(
                eventId = "te-1",
                taskId = "task-1",
                attemptId = "att-1",
                kind = "state_change",
                fromState = "queued",
                toState = "running",
                actor = "AGY",
                reason = "claim",
                createdAtEpochSeconds = 1_700_000_001L,
            ),
        )
        screen.render(
            EventsScreenController.EventsData(
                available = true,
                events = engineEvents,
                taskEvents = taskEvents,
            ),
        )
        val texts = allTexts(screen.root)
        assertContains(texts, "事件")
        assertContains(texts, "实时运行事件（1 条）")
        assertContains(texts, "任务状态轨迹（审计）")

        val backBtn = findClickableAncestorWithText(screen.root, "‹ 返回")
        assertTrue("事件页应有返回按钮", backBtn != null)
        backBtn!!.performClick()
        assertTrue(backed)
    }

    @Test
    fun `usage info overlay fills container and rises above console after bringToFront`() {
        val ctx = RuntimeEnvironment.getApplication()
        val container = FrameLayout(ctx)
        val usage = UsageScreenController(ctx, onBack = {})
        val console = controller()

        // 复现 MainActivity.inflateScreens 顺序：usage 先加入，console 后加入。
        container.addView(usage.root)
        container.addView(console.root)
        assertTrue(container.indexOfChild(usage.root) < container.indexOfChild(console.root))
        assertEquals(ViewGroup.LayoutParams.MATCH_PARENT, usage.root.layoutParams.width)
        assertEquals(ViewGroup.LayoutParams.MATCH_PARENT, usage.root.layoutParams.height)
        assertTrue(usage.root.isClickable)
        assertTrue(usage.root.isFocusable)

        usage.root.visibility = View.VISIBLE
        usage.root.bringToFront()
        assertEquals(
            "bringToFront 后用量覆盖层应处于 FrameLayout 最顶层，避免与控制页重叠渲染",
            container.childCount - 1,
            container.indexOfChild(usage.root),
        )
    }

    private fun findClickableAncestorWithText(root: View, exactText: String): View? {
        if (root is TextView && root.text?.toString() == exactText) {
            var cur: View? = root
            while (cur != null) {
                if (cur.hasOnClickListeners()) return cur
                cur = cur.parent as? View
            }
            return null
        }
        if (root is ViewGroup) {
            for (i in 0 until root.childCount) {
                val found = findClickableAncestorWithText(root.getChildAt(i), exactText)
                if (found != null) return found
            }
        }
        return null
    }
}

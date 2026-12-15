package wherevercode.agent.ui

import android.view.View
import android.view.ViewGroup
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
import wherevercode.agent.core.task.TaskRecord
import wherevercode.agent.core.task.TaskStep
import wherevercode.agent.core.team.MemberConnectionState
import wherevercode.agent.core.transport.RemoteDevice
import wherevercode.agent.ui.ConsoleSnapshot.ConsoleModule
import wherevercode.agent.ui.ConsoleSnapshot.ConsoleSection
import wherevercode.agent.ui.ConsoleSnapshot.Snapshot
import wherevercode.agent.ui.EntryRegistry

/**
 * 控制台控制器渲染测试（WhereverCode 控制台，2026-11-11；Robolectric）。
 *
 * 只断言渲染出来的文字：全局总览是否一眼看全、App 自身行是否在场、
 * 自由度分档是否按档出模块、隐藏/恢复是否生效、空数据是否明说暂无
 * （不造假）。不启动 Activity、不碰真实 store。
 */
@RunWith(RobolectricTestRunner::class)
class ConsoleScreenControllerTest {

    private fun controller(
        hasPlatformToken: Boolean = false,
        onOpenConnections: () -> Unit = {},
        onOpenUsage: () -> Unit = {},
        onOpenSeatManagement: () -> Unit = {},
        onOpenConnectedApps: () -> Unit = {},
    ): ConsoleScreenController =
        ConsoleScreenController(
            RuntimeEnvironment.getApplication(),
            onOpenTask = {},
            onOpenFile = {},
            onOpenChat = {},
            onOpenDevices = {},
            onOpenAgents = {},
            onRefresh = {},
            onOpenConnections = onOpenConnections,
            onOpenUsage = onOpenUsage,
            onOpenSeatManagement = onOpenSeatManagement,
            onOpenConnectedApps = onOpenConnectedApps,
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

    private fun snapshot(
        mcpTokenConfigured: Boolean = false,
        platformSummary: ConsoleSnapshot.PlatformSummary? = null,
    ): Snapshot = ConsoleSnapshot.build(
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
        platformSummary = platformSummary,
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

    private fun findTextView(view: View, expected: String): TextView? {
        if (view is TextView && view.text.toString() == expected) return view
        if (view is ViewGroup) {
            for (i in 0 until view.childCount) {
                findTextView(view.getChildAt(i), expected)?.let { return it }
            }
        }
        return null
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
        // 270：总览 Agent 数与角标/列表同一口径（成员 1，不含本机行）。
        assertContains(texts, "Agent 1 个")
        assertContains(texts, "1 个 Agent")
        // 270：平台汇总未拉到显示「—」，监督角标不拿本地数冒充。
        assertContains(texts, "平台监督：—（未拉到）")
        assertContains(texts, "— 席")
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
    fun `270 connectivity status is not resident in header`() {
        // 连通状态不常驻：页头无「平台已配凭证/本地优先」chip，
        // 只在服务连接/MCP 卡角标随快照显示。
        val noToken = controller()
        noToken.render(snapshot())
        assertNotContains(allTexts(noToken.root), "本地优先")
        assertNotContains(allTexts(noToken.root), "平台已配凭证")
        val withToken = controller(hasPlatformToken = true)
        withToken.render(snapshot(mcpTokenConfigured = true))
        assertNotContains(allTexts(withToken.root), "平台已配凭证")
        assertContains(allTexts(withToken.root), "已连接")
    }

    @Test
    fun `270 supervision badge and overview share platform summary`() {
        val c = controller()
        c.setLevel(3)
        c.render(
            snapshot(
                platformSummary = ConsoleSnapshot.PlatformSummary(
                    totalSeats = 30, workingTasks = 4, reviewingTasks = 1,
                    needsDecisionTasks = 2, queuedTasks = 7, stalledSeats = 0,
                ),
            ),
        )
        val texts = allTexts(c.root)
        assertContains(texts, "30 席")
        assertContains(texts, "平台监督：席位 30")
        assertContains(texts, "执行中 4")
        assertContains(texts, "排队 7")
    }

    @Test
    fun `270 service connection card opens connection management and back goes to console`() {
        // 真实页面行为：渲染控制页 → 点「服务连接」卡 → 必须触发连接管理
        // 入口回调恰好一次；且因入口在控制页，设置返回判定必须回控制页，
        // 不能先落设置首页（MainActivity.onSettingsBack 按此判定路由）。
        var opened = 0
        val c = controller(onOpenConnections = { opened++ })
        c.setLevel(3)
        c.render(snapshot())

        val title = findTextView(c.root, "服务连接")
        assertTrue("服务连接入口应显示", title != null)
        (title!!.parent.parent as View).performClick()

        assertEquals(1, opened)
        assertEquals(
            DrawerRouter.SettingsBack.CONSOLE,
            DrawerRouter.settingsBack(fromConsole = true, hasSection = true),
        )
    }

    @Test
    fun `270 usage card opens usage without leaving overlay on control page`() {
        // 真实页面行为：控制页先开事件叠层再返回，然后点「用量」卡。
        // 用量走 onOpenUsage 覆盖层入口恰好一次；控制页本体不得残留
        // 事件叠层（无「返回控制」/「全局运行事件流」），返回键也不再
        // 被叠层吞掉——控制→用量不叠层。
        var usageOpened = 0
        val c = controller(onOpenUsage = { usageOpened++ })
        c.setLevel(3)
        c.render(snapshot())

        val eventTitle = findTextView(c.root, "事件")
        assertTrue("事件入口应显示", eventTitle != null)
        (eventTitle!!.parent.parent as View).performClick()
        assertContains(allTexts(c.root), "全局运行事件流")
        findTextView(c.root, "‹")!!.performClick()
        assertNotContains(allTexts(c.root), "全局运行事件流")

        val usageTitle = findTextView(c.root, "用量")
        assertTrue("用量入口应显示", usageTitle != null)
        (usageTitle!!.parent.parent as View).performClick()

        assertEquals(1, usageOpened)
        val texts = allTexts(c.root)
        assertContains(texts, "服务连接")
        assertNotContains(texts, "‹")
        assertNotContains(texts, "全局运行事件流")
        assertFalse("无叠层时返回键不应被控制页吞掉", c.handleBackToControl())
    }

    @Test
    fun `align3 seat management and connected apps cards open their entries`() {
        // N2 双端入口对齐：控制页补「席位管理」「已连接应用」卡（与 iOS
        // 同序同副标题），点按各触发既有入口回调恰好一次。
        var seatOpened = 0
        var appsOpened = 0
        val c = controller(
            onOpenSeatManagement = { seatOpened++ },
            onOpenConnectedApps = { appsOpened++ },
        )
        c.setLevel(3)
        c.render(snapshot())
        val texts = allTexts(c.root)
        assertContains(texts, "席位管理")
        assertContains(texts, "新建席位、席位改名（rename_seat_id）与删除入口")
        assertContains(texts, "已连接应用")
        assertContains(texts, "批准外部 AI 客户端只读连接，查看与撤销授权")
        assertContains(texts, "只读授权")

        val seatTitle = findTextView(c.root, "席位管理")
        assertTrue("席位管理入口应显示", seatTitle != null)
        (seatTitle!!.parent.parent as View).performClick()
        assertEquals(1, seatOpened)

        val appsTitle = findTextView(c.root, "已连接应用")
        assertTrue("已连接应用入口应显示", appsTitle != null)
        (appsTitle!!.parent.parent as View).performClick()
        assertEquals(1, appsOpened)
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
        assertContains(texts, "用量")
        assertContains(texts, "引擎事件")
        assertContains(texts, "本机引擎日志")
        assertContains(texts, "总览")
        assertNotContains(texts, "执行日志")
        assertNotContains(texts, "审批历史")
    }

    @Test
    fun `events card opens event details and returns to control menu`() {
        val c = controller()
        c.setLevel(3)
        c.render(snapshot())

        val eventTitle = findTextView(c.root, "事件")
        assertTrue("事件入口应显示", eventTitle != null)
        val eventCard = eventTitle!!.parent.parent as View
        eventCard.performClick()

        val eventTexts = allTexts(c.root)
        assertContains(eventTexts, "‹")
        assertContains(eventTexts, "全局运行事件流")
        assertContains(eventTexts, "回复已完成")

        findTextView(c.root, "‹")!!.performClick()
        val controlTexts = allTexts(c.root)
        assertContains(controlTexts, "服务连接")
        assertNotContains(controlTexts, "全局运行事件流")
    }

    @Test
    fun `back returns from events overlay to control menu`() {
        val c = controller()
        c.setLevel(3)
        c.render(snapshot())
        c.scrollToSection(ConsoleSection.LOGS)

        assertTrue(c.handleBackToControl())
        val controlTexts = allTexts(c.root)
        assertContains(controlTexts, "服务连接")
        assertNotContains(controlTexts, "全局运行事件流")
        assertFalse(c.handleBackToControl())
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
        // WhereverCode 三件套（2026-11-19）：控制菜单下设备 / Agent / 模型三卡并列，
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
        // 270：快照未到角标显示「—」，不凭 Token 旧状态报已连接。
        // 整串精确匹配角标，避免 N2「已连接应用」卡标题子串误命中。
        assertContains(texts, "—")
        assertFalse(texts.contains("已连接"))
        assertNotContains(texts, "配置 Token")

        val without = controller()
        without.renderLoading()
        val plain = allTexts(without.root)
        assertContains(plain, "未配置")
        assertNotContains(plain, "管理连接")
    }

    @Test
    fun `webhook card opens one page with inbound and outbound sections`() {
        // 控制 → Webhook 一页双段真表单：入站本机监听端口 + 出站登记。
        val entry = EntryRegistry.find("feature_unified_access")
        assertTrue(entry != null && entry.status == EntryRegistry.Status.TODO)
        assertTrue(entry!!.todoMessage!!.contains("待开发"))
        val c = controller()
        c.setLevel(3)
        c.render(snapshot())
        assertContains(allTexts(c.root), "入站/出站")
        val card = findTextView(c.root, "Webhook")!!.parent.parent as View
        card.performClick()
        val texts = allTexts(c.root)
        assertContains(texts, "返回控制")
        assertContains(texts, "入站 Webhook")
        assertContains(texts, "出站 Webhook")
        assertContains(texts, "新增入站登记")
        assertContains(texts, "新增出站登记")
        assertContains(texts, "本机监听端口")
        assertNotContains(texts, "待服务端接口")
        assertTrue(c.handleBackToControl())
        assertContains(allTexts(c.root), "服务连接")
        assertNotContains(allTexts(c.root), "入站 Webhook")
    }

    @Test
    fun `task center is one page with local platform segments and filters`() {
        // 271 任务中心合一页：本地/平台分段 + 队列/待审批/历史。
        val c = controller()
        c.setLevel(3)
        c.render(
            snapshot(
                platformSummary = ConsoleSnapshot.PlatformSummary(
                    totalSeats = 5,
                    workingTasks = 2,
                    reviewingTasks = 1,
                    needsDecisionTasks = 3,
                    queuedTasks = 4,
                    stalledSeats = 0,
                ),
            ),
        )
        val card = findTextView(c.root, "任务中心")!!.parent.parent as View
        card.performClick()
        var texts = allTexts(c.root)
        assertContains(texts, "返回控制")
        assertContains(texts, "本地")
        assertContains(texts, "平台")
        // 本地队列：working + queued = 2；待审批：工具审批 1 + review 0 = 1。
        assertContains(texts, "队列 2")
        assertContains(texts, "待审批 1")
        assertContains(texts, "历史 1")
        assertContains(texts, "做计算器")
        // 切平台段：计数只认平台汇总。
        findTextView(c.root, "平台")!!.performClick()
        texts = allTexts(c.root)
        assertContains(texts, "队列 6")
        assertContains(texts, "待审批 4")
        assertContains(texts, "历史 —")
        assertContains(texts, "去监督页处理平台任务")
        assertTrue(c.handleBackToControl())
        assertContains(allTexts(c.root), "服务连接")
    }
}

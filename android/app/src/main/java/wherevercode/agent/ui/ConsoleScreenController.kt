package wherevercode.agent.ui

import android.content.Context
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import wherevercode.agent.R
import wherevercode.agent.core.agent.PlatformAgent
import wherevercode.agent.core.task.TaskRecord
import wherevercode.agent.ui.ConsoleSnapshot.ConsoleModule
import wherevercode.agent.ui.ConsoleSnapshot.ConsoleSection
import wherevercode.agent.ui.ConsoleSnapshot.Snapshot
import wherevercode.agent.ui.common.CommonSecondaryHeader
import wherevercode.agent.ui.common.CommonTokens

/**
 * WhereverCode 控制台（2026-11-11，控制台第一版）。
 *
 * 按需展开的专业工作台（UI.md §三）：从抽屉“控制台”入口或聊天页
 * 控制行的控制台按钮进入，不是首页常驻仪表盘（UI §七红线）。
 * 结构与 [ResultsScreenController] 同款：控制器 + `root` +
 * `render()`，`MainActivity` 只保留 `showEntry` 路由与数据组装
 * （`refreshConsole`）。固定头（标题 / 刷新）建一次；自由度选择已挪到设置页第一组；
 * `render()` 只重建其下的模块段。
 *
 * 控制台存在的意义（maintainer 2026-11-11 05:04，验收标准）：全局可见性——
 * 一个地方看全所有设备、所有 Agent、所有任务、进度、日志、状态；maintainer
 * 在控制台里一眼看到全局，不用再问 Muse 进度、不用再问屏幕上有什么。
 * 所以总览模块是“全局一眼看全”：计数、进行中任务、待审批、设备与
 * Agent 状态、最近事件都在总览里；下面各模块是钻进去看的完整列表。
 * 不是单个任务的详情页（详情已有任务详情页，点任务行进去）。
 *
 * 全部数据来自 [Snapshot]（MainActivity 在后台线程从现有 store 组装）；
 * 本控制器不读任何 store、不造数据。没有真实数据就明标“暂无……”，
 * 绝不造假、不写 mock。
 *
 * 自由度（PROJECT.md §3.2）：1 小白 / 2 普通 / 3 标准 / 4 进阶 / 5 高阶；
 * 等级只改变呈现与引导，不删除功能、数据。用户可单独隐藏/恢复任意
 * 模块（每节标题旁的“隐藏”与底部的“已隐藏的模块”）。5 档时执行日志
 * 模块称“Matrix 实时事件流”（仍是同一份真实事件流，只加自动刷新）。
 *
 * App 自己也是一个 Agent（maintainer 2026-11-11 04:56 纠正）：设备与 Agent
 * 模块首位是“本机 App”（本地大脑，自研核心引擎），任务数与最近活动
 * 按 leaseOwner == "local-brain" 的真实任务统计；其后才是成员 Agent。
 */
class ConsoleScreenController(
    private val context: Context,
    private val onOpenTask: (String) -> Unit,
    private val onOpenFile: (String) -> Unit,
    private val onOpenChat: () -> Unit,
    private val onOpenDevices: () -> Unit,
    private val onOpenAgents: () -> Unit,
    private val onRefresh: () -> Unit,
    private val onOpenTasks: () -> Unit = {},
    private val onOpenMcp: () -> Unit = {},
    private val onOpenConnections: () -> Unit = {},
    private val onOpenSupervision: () -> Unit = {},
    /** N2 席位管理卡：对齐 iOS 控制页同位卡，复用监督页「管理席位」rename/delete。 */
    private val onOpenSeatManagement: () -> Unit = {},
    /** N2：已连接应用卡（对齐 iOS 控制页同位卡；复用公开 MCP 已连接应用屏）。 */
    private val onOpenConnectedApps: () -> Unit = {},
    private val onToast: (String) -> Unit = {},
    private val onOpenModels: () -> Unit = {},
    private val onOpenUsage: () -> Unit = {},
    private val modelsCount: () -> Int = { 0 },
    /** 平台根地址（已规范化：只要 scheme + host + 可选端口）。未配置时为空串。 */
    private val platformRoot: () -> String = { "" },
    /** 本机是否已保存平台 Token。无 Token 时总览按钮是「配置 Token」。 */
    private val hasPlatformToken: () -> Boolean = { false },
    /** Webhook 页动作（MainActivity 接线到 teamChannelTransport）；未接线为 null。 */
    private val webhookActions: WebhookActions? = null,
) {
    val root: ScrollView = ScrollView(context).apply {
        visibility = View.GONE
        isFillViewport = true
    }

    private val content: LinearLayout = UiKit.vertical(context).apply {
        setPadding(dp(16), dp(8), dp(16), dp(20))
    }

    /** 模块段容器：每次 render() 重建。固定头不在其中。 */
    private val modulesContainer: LinearLayout = UiKit.vertical(context)

    /** 各模块标题行的视图（供 scrollToSection 定位）。 */
    private val moduleHeaders: MutableMap<ConsoleModule, View> = mutableMapOf()

    private val prefs = context.getSharedPreferences("console_prefs", Context.MODE_PRIVATE)

    /** 自由度档位（SharedPreferences 持久化，默认 3 标准）。 */
    var freedomLevel: Int = prefs.getInt(KEY_LEVEL, ConsoleSnapshot.DEFAULT_LEVEL)
        .coerceIn(ConsoleSnapshot.MIN_LEVEL, ConsoleSnapshot.MAX_LEVEL)
        private set

    /** 用户单独隐藏的模块（SharedPreferences 持久化，逗号分隔）。 */
    var hiddenModules: Set<ConsoleModule> = readHidden()
        private set

    /** 内存内折叠的模块（不持久化；旋转重建后回到默认展开）。 */
    private val collapsedModules: MutableSet<ConsoleModule> =
        ConsoleModule.values().filter { it != ConsoleModule.OVERVIEW }.toMutableSet()

    /** 2026-11-11（事件密度）：执行日志分组的展开状态（刷新后不丢）。 */
    private val expandedLogGroupKeys = mutableSetOf<String>()
    private var showAllLogGroups = false

    /** 任务模块的执行者筛选：null = 全部；"local-brain" = 本机 App；其余 = 成员 id。 */
    var agentFilter: String? = null
        private set

    private var snapshot: Snapshot? = null
    private var loading = false
    private var loadError = false
    private var showingLogs = false
    /** 271：控制 → Webhook 一页（入站/出站双段）叠层。 */
    private var showingWebhook = false

    // Webhook 表单状态（渲染重建不丢输入；端口持久化在 console_prefs）。
    private var webhookChannelsRequested = false
    private var webhookSelectedChannelId: String? = null
    private var webhookInboundName = ""
    private var webhookInboundPortText: String? = null
    private var webhookRegistrations: List<WebhookRegistration> = emptyList()
    private var webhookListLoadedFor: String? = null
    private var webhookStatus: String? = null
    private var webhookCreatedDetail: String? = null
    private var webhookOutboundName = ""
    private var webhookOutboundUrl = ""
    private var webhookOutboundPortText = ""
    private val webhookOutboundEvents = mutableSetOf("dispatch", "review", "rework", "mention")
    private var webhookOutboundDetail: String? = null
    private var webhookBusy = false
    /** 271：任务中心合一页（本地/平台分段）叠层。 */
    private var showingTaskCenter = false
    private var taskCenterSegment = TaskCenterRules.Segment.LOCAL
    private var taskCenterFilter = TaskCenterRules.Filter.QUEUE

    // 270：连通状态不常驻——页头不再挂「平台已配凭证/本地优先」chip，
    // 连通状态只在服务连接/MCP 卡的角标里随快照显示。
    /** 本轮渲染的模型数（角标与总览共用同一读数）；快照未到为 null。 */
    private var renderedModelsCount: Int? = null

    init {
        root.addView(content)
        val titleRow = UiKit.horizontal(context).apply { gravity = Gravity.CENTER_VERTICAL }
        titleRow.addView(
            UiKit.text(context, "控制", 20f, R.color.text_primary, bold = true).apply {
                setPadding(0, dp(4), 0, dp(2))
            },
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f),
        )
        content.addView(titleRow)
        val refreshRow = UiKit.horizontal(context).apply { setPadding(0, 0, 0, dp(10)) }
        refreshRow.addView(
            UiKit.text(context, "刷新", 12f, R.color.accent, bold = true).apply {
                setBackgroundResource(R.drawable.bg_chip_accent)
                setPadding(dp(14), dp(8), dp(14), dp(8))
                setOnClickListener { onRefresh() }
            },
        )
        content.addView(refreshRow)
        content.addView(modulesContainer)
        renderLoading()
    }

    /** 大脑未建好时：只说暂不可读，不伪造空总览。 */
    fun renderLoading() {
        renderedModelsCount = null
        loading = true
        loadError = false
        snapshot = null
        modulesContainer.removeAllViews()
        modulesContainer.addView(buildControlModulesList(null))
        modulesContainer.addView(note("大脑加载中，控制台暂不可读。"))
    }

    /** 读任务库失败时：明说失败，不渲染空总览。 */
    fun renderError() {
        renderedModelsCount = null
        loading = false
        loadError = true
        snapshot = null
        modulesContainer.removeAllViews()
        modulesContainer.addView(buildControlModulesList(null))
        modulesContainer.addView(note("读取持久任务库失败；详见运行事件/日志。"))
    }

    fun render(snapshot: Snapshot) {
        // 自由度在设置页改，控制页每次渲染前现读同一 key，不缓存旧档。
        freedomLevel = prefs.getInt(KEY_LEVEL, ConsoleSnapshot.DEFAULT_LEVEL)
            .coerceIn(ConsoleSnapshot.MIN_LEVEL, ConsoleSnapshot.MAX_LEVEL)
        loading = false
        loadError = false
        this.snapshot = snapshot
        renderModules()
    }

    /** 滚动到指定模块（抽屉深链：待审批 → 审批模块；运行日志 → 日志模块）。 */
    fun scrollToSection(section: ConsoleSection) {
        if (section == ConsoleSection.LOGS) {
            showingLogs = true
            renderModules()
            root.post { root.scrollTo(0, 0) }
            return
        }
        val target = moduleHeaders[section.module] ?: return
        root.post { root.scrollTo(0, target.top) }
    }

    /** 返回键先退出叠层页（事件/Webhook/任务中心）；非叠层页返回 false。 */
    fun handleBackToControl(): Boolean {
        if (!showingLogs && !showingWebhook && !showingTaskCenter) return false
        showingLogs = false
        showingWebhook = false
        webhookChannelsRequested = false
        showingTaskCenter = false
        renderModules()
        root.post { root.scrollTo(0, 0) }
        return true
    }

    /** 设置页「Webhook 唤醒与自动触发」直达：打开 Webhook 一页叠层（A14）。 */
    fun openWebhookPage() {
        showingLogs = false
        showingTaskCenter = false
        showingWebhook = true
        renderModules()
        root.post { root.scrollTo(0, 0) }
    }

    /** 离开控制台时清理叠层状态，避免下次进入仍停留在叠层页。 */
    fun clearLogsOverlayState() {
        showingLogs = false
        showingWebhook = false
        webhookChannelsRequested = false
        showingTaskCenter = false
    }

    fun setLevel(level: Int) {
        val clamped = level.coerceIn(ConsoleSnapshot.MIN_LEVEL, ConsoleSnapshot.MAX_LEVEL)
        if (clamped == freedomLevel) return
        freedomLevel = clamped
        prefs.edit().putInt(KEY_LEVEL, clamped).apply()
        renderModules()
    }

    /** 展开全部模块（测试与深链定位用）。 */
    fun expandAllModules() {
        collapsedModules.clear()
        renderModules()
    }

    fun hideModule(module: ConsoleModule) {
        if (module in hiddenModules) return
        hiddenModules = hiddenModules + module
        persistHidden()
        renderModules()
    }

    fun showModule(module: ConsoleModule) {
        if (module !in hiddenModules) return
        hiddenModules = hiddenModules - module
        persistHidden()
        renderModules()
    }

    fun setAgentFilter(agentId: String?) {
        if (agentFilter == agentId) return
        agentFilter = agentId
        renderModules()
    }

    private fun renderModules() {
        val current = snapshot
        // 270：模型数本轮只读一次，角标与总览同一读数；无快照不读旧值。
        renderedModelsCount = if (current != null) modelsCount() else null
        modulesContainer.removeAllViews()
        moduleHeaders.clear()

        if (showingLogs) {
            renderLogsPage(current)
            return
        }
        if (showingWebhook) {
            renderWebhookPage()
            return
        }
        if (showingTaskCenter) {
            renderTaskCenterPage(current)
            return
        }

        // WhereverCode 控制页对齐 iOS 控制页结构：控制模块入口列表（常驻）；
        // 服务连接已降为列表内标准卡，运行概览数字并入监督看板汇总。
        modulesContainer.addView(buildControlModulesList(current))

        if (current == null) {
            // 大脑未建好 / 读库失败时保持提示，不渲染空任务模块。
            if (loading) modulesContainer.addView(note("大脑加载中，控制台暂不可读。"))
            if (loadError) modulesContainer.addView(note("读取持久任务库失败；详见运行事件/日志。"))
            return
        }

        // 对齐 iOS 控制页：只留入口菜单列表 + 总览面板，
        // 各模块内容在各自页面里，不在控制页展开堆叠。
        modulesContainer.addView(buildOverviewPanel(current))
        val hidden = ConsoleModule.values().filter { it in hiddenModules }
        if (hidden.isNotEmpty()) {
            val row = UiKit.horizontal(context).apply { setPadding(0, dp(6), 0, 0) }
            row.addView(
                UiKit.text(context, "已隐藏的模块：", 11f, R.color.text_tertiary).apply {
                    setPadding(0, 0, dp(6), 0)
                },
            )
            hidden.forEach { module ->
                row.addView(
                    UiKit.text(context, module.title, 11f, CommonTokens.link).apply {
                        setBackgroundResource(R.drawable.bg_chip)
                        setPadding(dp(9), dp(5), dp(9), dp(5))
                        setOnClickListener { showModule(module) }
                        layoutParams = LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.WRAP_CONTENT,
                            LinearLayout.LayoutParams.WRAP_CONTENT,
                        ).apply { rightMargin = dp(6) }
                    },
                )
            }
            modulesContainer.addView(row)
        }
    }

    private fun renderLogsPage(current: Snapshot?) {
        val header = CommonSecondaryHeader(context)
        header.setTitle("事件")
        header.setOnBack {
            showingLogs = false
            renderModules()
            root.post { root.scrollTo(0, 0) }
        }
        modulesContainer.addView(header)

        when {
            current != null -> renderLogs(modulesContainer, current)
            loading -> modulesContainer.addView(note("大脑加载中，控制台暂不可读。"))
            loadError -> modulesContainer.addView(note("读取持久任务库失败；详见运行事件/日志。"))
        }
    }


    /** 271 叠层页头：返回控制 + 标题（事件/Webhook/任务中心共用形态）。 */
    private fun overlayHeader(title: String, onBack: () -> Unit): LinearLayout {
        val header = UiKit.horizontal(context).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, dp(8))
        }
        header.addView(
            UiKit.text(context, "返回控制", 13f, R.color.accent, bold = true).apply {
                setPadding(dp(8), dp(8), dp(12), dp(8))
                setOnClickListener {
                    onBack()
                    renderModules()
                    root.post { root.scrollTo(0, 0) }
                }
            },
        )
        header.addView(UiKit.text(context, title, 18f, R.color.text_primary, bold = true))
        return header
    }

    /**
     * 控制 → Webhook 一页：入站/出站双段真表单。
     * 入站选频道（chips）+ 名称 + 本机监听端口，经
     * [WebhookActions] 走既有 teamChannelTransport 创建/列表/删除，
     * 创建后显示 POST 地址与一次性密钥；出站填名称/回调地址/端口/
     * 事件范围，登记走服务端 register_webhook_seat。
     * 未接线（webhookActions=null）时表单照常呈现、动作诚实提示，
     * 绝不伪造登记成功。
     */
    private fun renderWebhookPage() {
        modulesContainer.addView(
            overlayHeader("Webhook") {
                showingWebhook = false
                webhookChannelsRequested = false
            },
        )
        val rootLabel = platformRoot().ifBlank { "未配置平台地址" }
        modulesContainer.addView(note("平台地址：$rootLabel"))
        val actions = webhookActions
        if (actions != null && !webhookChannelsRequested) {
            webhookChannelsRequested = true
            actions.refreshChannels {
                if (showingWebhook) renderModules()
            }
        }
        val channels = actions?.channels().orEmpty()
        if (webhookSelectedChannelId == null ||
            channels.none { it.id == webhookSelectedChannelId }
        ) {
            webhookSelectedChannelId = channels.firstOrNull()?.id
        }
        val selectedChannelId = webhookSelectedChannelId
        if (actions != null && selectedChannelId != null &&
            webhookListLoadedFor != selectedChannelId && !webhookBusy
        ) {
            loadInboundWebhooks(actions, selectedChannelId)
        }
        if (webhookInboundPortText == null) {
            webhookInboundPortText = prefs
                .getInt(KEY_WEBHOOK_PORT, WebhookPageRules.DEFAULT_PORT)
                .toString()
        }

        // ---- 入站 ----
        val inboundSection = WebhookPageRules.sections[0]
        val inbound = webhookCard(inboundSection.title, inboundSection.subtitle)
        inbound.addView(webhookNote(inboundSection.note))
        if (channels.isEmpty()) {
            inbound.addView(webhookNote("暂无可选频道：先在频道页建频道或等频道列表拉回。"))
        } else {
            val chipRow = UiKit.horizontal(context)
            channels.forEach { channel ->
                chipRow.addView(
                    filterChip(channel.name, channel.id == selectedChannelId) {
                        webhookSelectedChannelId = channel.id
                        renderModules()
                    },
                )
            }
            inbound.addView(
                HorizontalScrollView(context).apply {
                    isHorizontalScrollBarEnabled = false
                    addView(chipRow)
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                    ).apply { topMargin = dp(8) }
                },
            )
        }
        inbound.addView(webhookFieldLabel("名称"))
        inbound.addView(
            webhookField("入帖来源显示名，如 CI 通知", webhookInboundName) {
                webhookInboundName = it
            },
        )
        inbound.addView(webhookFieldLabel("本机监听端口"))
        inbound.addView(
            webhookField(
                "默认 ${WebhookPageRules.DEFAULT_PORT}（1024–65535）",
                webhookInboundPortText.orEmpty(),
                numeric = true,
            ) { webhookInboundPortText = it },
        )
        inbound.addView(
            webhookButton(inboundSection.actionLabel) {
                createInboundWebhook(actions, selectedChannelId)
            },
        )
        webhookCreatedDetail?.let { inbound.addView(webhookNote(it)) }
        webhookStatus?.let { inbound.addView(webhookNote(it)) }
        inbound.addView(webhookFieldLabel("已登记"))
        if (webhookRegistrations.isEmpty()) {
            inbound.addView(webhookNote("暂无登记"))
        } else {
            webhookRegistrations.forEach { registration ->
                val row = UiKit.vertical(context).apply {
                    setPadding(0, dp(6), 0, dp(6))
                }
                row.addView(
                    UiKit.text(context, registration.name, 13f, R.color.text_primary, bold = true),
                )
                row.addView(
                    UiKit.text(
                        context,
                        "POST ${registration.postAddress}",
                        11f,
                        R.color.text_secondary,
                    ).apply { setPadding(0, dp(2), 0, 0) },
                )
                row.addView(
                    UiKit.text(context, "删除", 12f, R.color.home_warning, bold = true).apply {
                        setBackgroundResource(R.drawable.bg_chip)
                        setPadding(dp(10), dp(5), dp(10), dp(5))
                        layoutParams = LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.WRAP_CONTENT,
                            LinearLayout.LayoutParams.WRAP_CONTENT,
                        ).apply { topMargin = dp(6) }
                        setOnClickListener {
                            deleteInboundWebhook(actions, selectedChannelId, registration.id)
                        }
                    },
                )
                inbound.addView(row)
            }
        }
        inbound.addView(
            webhookButton("刷新列表") {
                webhookListLoadedFor = null
                renderModules()
            },
        )
        modulesContainer.addView(inbound)

        // ---- 出站 ----
        val outboundSection = WebhookPageRules.sections[1]
        val outbound = webhookCard(outboundSection.title, outboundSection.subtitle)
        outbound.addView(webhookNote(outboundSection.note))
        outbound.addView(webhookFieldLabel("名称"))
        outbound.addView(
            webhookField("席位名称（登记 id 由名称派生）", webhookOutboundName) {
                webhookOutboundName = it
            },
        )
        outbound.addView(webhookFieldLabel("回调地址"))
        outbound.addView(
            webhookField("https://example.com/webhook", webhookOutboundUrl) {
                webhookOutboundUrl = it
            },
        )
        outbound.addView(webhookFieldLabel("端口（公网地址留空）"))
        outbound.addView(
            webhookField(
                "留空用地址默认端口；内网地址才填（1024–65535）",
                webhookOutboundPortText,
                numeric = true,
            ) { webhookOutboundPortText = it },
        )
        outbound.addView(webhookFieldLabel("事件"))
        val eventRow = UiKit.horizontal(context)
        WebhookPageRules.eventScopes.forEach { (scope, label) ->
            eventRow.addView(
                filterChip(label, scope in webhookOutboundEvents) {
                    if (scope in webhookOutboundEvents) {
                        webhookOutboundEvents.remove(scope)
                    } else {
                        webhookOutboundEvents.add(scope)
                    }
                    renderModules()
                },
            )
        }
        outbound.addView(
            HorizontalScrollView(context).apply {
                isHorizontalScrollBarEnabled = false
                addView(eventRow)
            },
        )
        outbound.addView(
            webhookButton(outboundSection.actionLabel) {
                registerOutboundWebhook(actions)
            },
        )
        webhookOutboundDetail?.let { outbound.addView(webhookNote(it)) }
        modulesContainer.addView(outbound)
    }

    private fun webhookCard(title: String, subtitle: String): LinearLayout {
        val card = UiKit.vertical(context).apply {
            setBackgroundResource(R.drawable.bg_card)
            setPadding(dp(14), dp(12), dp(14), dp(12))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(10) }
        }
        card.addView(UiKit.text(context, title, 15f, R.color.text_primary, bold = true))
        card.addView(
            UiKit.text(context, subtitle, 12f, R.color.text_secondary)
                .apply { setPadding(0, dp(3), 0, 0) },
        )
        return card
    }

    private fun webhookNote(text: String): TextView =
        UiKit.text(context, text, 11f, R.color.text_tertiary)
            .apply { setPadding(0, dp(8), 0, 0) }

    private fun webhookFieldLabel(text: String): TextView =
        UiKit.text(context, text, 12f, R.color.text_secondary, bold = true)
            .apply { setPadding(0, dp(10), 0, dp(4)) }

    private fun webhookField(
        hint: String,
        value: String,
        numeric: Boolean = false,
        onChange: (String) -> Unit,
    ): EditText = EditText(context).apply {
        this.hint = hint
        setText(value)
        setSelection(text.length)
        isSingleLine = true
        inputType = if (numeric) {
            InputType.TYPE_CLASS_NUMBER
        } else {
            InputType.TYPE_CLASS_TEXT
        }
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT,
        )
        addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) = Unit
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                onChange(s?.toString().orEmpty())
            }
        })
    }

    private fun webhookButton(label: String, onClick: () -> Unit): TextView =
        UiKit.text(context, label, 13f, R.color.accent, bold = true).apply {
            setBackgroundResource(R.drawable.bg_chip_accent)
            setPadding(dp(14), dp(8), dp(14), dp(8))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(10) }
            setOnClickListener { onClick() }
        }

    private fun loadInboundWebhooks(actions: WebhookActions, channelId: String) {
        // 先占位防渲染重入反复拉；失败靠「刷新列表」重试。
        webhookListLoadedFor = channelId
        webhookBusy = true
        actions.listInbound(channelId) { registrations, error ->
            webhookBusy = false
            if (error != null) {
                webhookStatus = "取 Webhook 列表失败：$error"
            } else {
                webhookRegistrations = registrations
            }
            if (showingWebhook) renderModules()
        }
    }

    private fun createInboundWebhook(actions: WebhookActions?, channelId: String?) {
        if (webhookBusy) {
            onToast("正在处理，请稍候。")
            return
        }
        if (actions == null) {
            onToast("Webhook 登记尚未接线。")
            return
        }
        if (channelId.isNullOrBlank()) {
            onToast("请先选择频道。")
            return
        }
        val name = webhookInboundName.trim()
        if (name.isEmpty()) {
            onToast("请填写入站 Webhook 名称。")
            return
        }
        val port = WebhookPageRules.parsePort(webhookInboundPortText)
        if (port == null) {
            onToast("端口须在 ${WebhookPageRules.MIN_PORT}–${WebhookPageRules.MAX_PORT} 之间。")
            return
        }
        prefs.edit().putInt(KEY_WEBHOOK_PORT, port).apply()
        webhookBusy = true
        webhookStatus = "正在创建入站登记…"
        renderModules()
        actions.createInbound(channelId, name, port) { created, error ->
            webhookBusy = false
            if (error != null || created == null) {
                webhookStatus = "建 Webhook 失败：${error ?: "平台无返回"}"
            } else {
                webhookStatus = "入站登记已创建（本机监听端口 $port）。"
                webhookCreatedDetail = "POST 地址：${created.postAddress}\n" +
                    "密钥（只显示这一次，请自行保存）：${created.secretValue}" +
                    if (created.signatureNote.isNotBlank()) {
                        "\n${created.signatureNote}"
                    } else {
                        ""
                    }
                webhookListLoadedFor = null
            }
            if (showingWebhook) renderModules()
        }
    }

    private fun deleteInboundWebhook(
        actions: WebhookActions?,
        channelId: String?,
        webhookId: String,
    ) {
        if (webhookBusy) {
            onToast("正在处理，请稍候。")
            return
        }
        if (actions == null || channelId.isNullOrBlank()) {
            onToast("Webhook 登记尚未接线。")
            return
        }
        webhookBusy = true
        actions.deleteInbound(channelId, webhookId) { error ->
            webhookBusy = false
            webhookStatus = if (error != null) {
                "删 Webhook 失败：$error"
            } else {
                "Webhook 已删除，原地址立即失效。"
            }
            if (error == null) webhookListLoadedFor = null
            if (showingWebhook) renderModules()
        }
    }

    private fun registerOutboundWebhook(actions: WebhookActions?) {
        if (webhookBusy) {
            onToast("正在处理，请稍候。")
            return
        }
        if (actions == null) {
            onToast("Webhook 登记尚未接线。")
            return
        }
        val name = webhookOutboundName.trim()
        val url = webhookOutboundUrl.trim()
        if (name.isEmpty()) {
            onToast("请填写出站 Webhook 名称。")
            return
        }
        if (!url.startsWith("https://") && !url.startsWith("http://")) {
            onToast("回调地址须以 http:// 或 https:// 开头。")
            return
        }
        val port = WebhookPageRules.parseOptionalPort(webhookOutboundPortText)
        if (port == -1) {
            onToast("端口须在 ${WebhookPageRules.MIN_PORT}–${WebhookPageRules.MAX_PORT} 之间。")
            return
        }
        if (webhookOutboundEvents.isEmpty()) {
            onToast("请至少选一个事件。")
            return
        }
        webhookBusy = true
        webhookOutboundDetail = "正在登记出站 Webhook…"
        renderModules()
        val scopes = WebhookPageRules.eventScopes.map { it.first }
            .filter { it in webhookOutboundEvents }
        actions.registerOutbound(name, url, port, scopes) { detail, error ->
            webhookBusy = false
            webhookOutboundDetail = if (error != null) {
                "出站登记失败：$error"
            } else {
                detail ?: "出站登记已提交。"
            }
            if (showingWebhook) renderModules()
        }
    }

    /**
     * 271 任务中心合一页（与 iOS 对齐）：本地/平台分段 +
     * 队列/待审批/历史筛选。本地段列真实本地任务；平台段只认
     * 平台汇总计数，未拉到显示「—」，历史总数服务端未提供明说。
     */
    private fun renderTaskCenterPage(current: Snapshot?) {
        modulesContainer.addView(overlayHeader("任务中心") { showingTaskCenter = false })
        val segmentRow = UiKit.horizontal(context).apply { setPadding(0, 0, 0, dp(8)) }
        TaskCenterRules.Segment.values().forEach { segment ->
            segmentRow.addView(
                filterChip(segment.label, taskCenterSegment == segment) {
                    taskCenterSegment = segment
                    renderModules()
                }.apply {
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                    ).apply { rightMargin = dp(8) }
                },
            )
        }
        modulesContainer.addView(segmentRow)
        val filterRow = UiKit.horizontal(context).apply { setPadding(0, 0, 0, dp(10)) }
        TaskCenterRules.Filter.values().forEach { filter ->
            val count = when (taskCenterSegment) {
                TaskCenterRules.Segment.LOCAL -> current?.let {
                    if (filter == TaskCenterRules.Filter.PENDING) {
                        TaskCenterRules.localPendingCount(it.tasks, it.pendingApproval != null)
                    } else {
                        TaskCenterRules.localTasks(it.tasks, filter).size
                    }
                }
                TaskCenterRules.Segment.PLATFORM ->
                    TaskCenterRules.platformCount(current?.platformSummary, filter)
            }
            filterRow.addView(
                filterChip("${filter.label} ${count?.toString() ?: "—"}", taskCenterFilter == filter) {
                    taskCenterFilter = filter
                    renderModules()
                }.apply {
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                    ).apply { rightMargin = dp(8) }
                },
            )
        }
        modulesContainer.addView(filterRow)
        when {
            current == null -> modulesContainer.addView(
                note(if (loadError) "读取持久任务库失败；详见运行事件/日志。" else "大脑加载中，任务中心暂不可读。"),
            )
            taskCenterSegment == TaskCenterRules.Segment.PLATFORM -> {
                val summary = current.platformSummary
                if (summary == null) {
                    modulesContainer.addView(note("平台任务汇总未拉到，暂不能显示平台段；不拿本地数冒充。"))
                } else {
                    modulesContainer.addView(
                        note(
                            "平台队列 ${summary.queuedTasks} · 执行中 ${summary.workingTasks} · " +
                                "待审批 ${summary.needsDecisionTasks + summary.reviewingTasks}" +
                                "（待决 ${summary.needsDecisionTasks} + 待审核 ${summary.reviewingTasks}）",
                        ),
                    )
                    if (taskCenterFilter == TaskCenterRules.Filter.HISTORY) {
                        modulesContainer.addView(note("平台历史总数与 approved 待合数服务端汇总未提供，暂不显示；待合单在待审批筛选内标识。"))
                    }
                    modulesContainer.addView(
                        UiKit.text(context, "去监督页处理平台任务", 13f, R.color.accent, bold = true).apply {
                            setBackgroundResource(R.drawable.bg_chip_accent)
                            setPadding(dp(14), dp(8), dp(14), dp(8))
                            layoutParams = LinearLayout.LayoutParams(
                                LinearLayout.LayoutParams.WRAP_CONTENT,
                                LinearLayout.LayoutParams.WRAP_CONTENT,
                            ).apply { topMargin = dp(10) }
                            setOnClickListener { onOpenSupervision() }
                        },
                    )
                }
            }
            else -> {
                if (taskCenterFilter == TaskCenterRules.Filter.PENDING &&
                    current.pendingApproval != null
                ) {
                    modulesContainer.addView(pendingApprovalRow(current.pendingApproval))
                    modulesContainer.addView(
                        UiKit.text(context, "去对话处理审批", 12f, R.color.accent, bold = true).apply {
                            setBackgroundResource(R.drawable.bg_chip_accent)
                            setPadding(dp(14), dp(8), dp(14), dp(8))
                            layoutParams = LinearLayout.LayoutParams(
                                LinearLayout.LayoutParams.WRAP_CONTENT,
                                LinearLayout.LayoutParams.WRAP_CONTENT,
                            ).apply { topMargin = dp(8) }
                            setOnClickListener { onOpenChat() }
                        },
                    )
                }
                val shown = TaskCenterRules.localTasks(current.tasks, taskCenterFilter)
                if (shown.isEmpty()) {
                    modulesContainer.addView(note("本地${taskCenterFilter.label}暂无任务。"))
                } else {
                    shown.forEach { task -> modulesContainer.addView(overviewTaskRow(task)) }
                }
                modulesContainer.addView(
                    UiKit.text(context, "打开完整任务页", 12f, R.color.accent, bold = true).apply {
                        setPadding(dp(4), dp(12), dp(4), dp(8))
                        setOnClickListener { onOpenTasks() }
                    },
                )
            }
        }
    }

    private fun buildControlModulesList(snapshot: Snapshot?): View {
        val container = UiKit.vertical(context).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(10) }
        }

        fun controlCard(
            title: String,
            subtitle: String,
            iconRes: Int,
            badge: String,
            isTodo: Boolean,
            onClick: () -> Unit,
        ): View {
            val card = UiKit.horizontal(context).apply {
                setBackgroundResource(R.drawable.bg_card)
                setPadding(dp(14), dp(10), dp(14), dp(10))
                gravity = Gravity.CENTER_VERTICAL
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { bottomMargin = dp(6) }
                setOnClickListener { onClick() }
            }
            card.addView(UiKit.icon(context, iconRes, R.color.text_secondary).apply {
                layoutParams = LinearLayout.LayoutParams(dp(22), dp(22)).apply { marginEnd = dp(12) }
            })
            val textCol = UiKit.vertical(context).apply {
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
            textCol.addView(UiKit.text(context, title, 14f, R.color.text_primary, bold = true))
            textCol.addView(UiKit.text(context, subtitle, 11f, R.color.text_secondary).apply {
                setPadding(0, dp(2), 0, 0)
            })
            card.addView(textCol)

            val badgeView = UiKit.text(
                context,
                badge,
                11f,
                if (isTodo) R.color.home_warning else R.color.accent,
                bold = true,
            ).apply {
                setBackgroundResource(if (isTodo) R.drawable.bg_chip_warning else R.drawable.bg_chip_accent)
                setPadding(dp(8), dp(3), dp(8), dp(3))
            }
            card.addView(badgeView)
            card.addView(UiKit.text(context, "›", 14f, R.color.text_tertiary).apply {
                setPadding(dp(6), 0, 0, 0)
            })
            return card
        }

        // 270：角标与详情同源同一快照；快照/平台汇总未拉到显示「—」，
        // 不显示旧值，也不拿本地数冒充平台席位数。
        val devicesBadge = ConsoleSnapshot.countBadge(snapshot?.devices?.size, "台设备")
        val agentsBadge = ConsoleSnapshot.countBadge(snapshot?.memberAgentCount, "个 Agent")
        val modelsBadge = ConsoleSnapshot.countBadge(renderedModelsCount, "个模型")
        val pendingCount = if (snapshot?.pendingApproval != null) 1 else 0
        val tasksBadge = when {
            snapshot == null -> "队列 —"
            pendingCount > 0 -> "$pendingCount 待审批"
            else -> "队列 ${snapshot.queuedTasks.size}"
        }
        val serviceBadge = when {
            snapshot == null -> "—"
            snapshot.mcpTokenConfigured -> "已连接"
            else -> "未配置"
        }
        container.addView(controlCard(
            title = "服务连接",

            subtitle = platformRoot().ifBlank { "未配置" },
            iconRes = R.drawable.ic_dashboard,
            badge = serviceBadge,
            isTodo = serviceBadge == "未配置",
            onClick = { onOpenConnections() },
        ))
        container.addView(controlCard(
            title = "设备",
            subtitle = "添加局域网电脑、远程设备、VPS 及授权工作目录",
            iconRes = R.drawable.ic_device,
            badge = devicesBadge,
            isTodo = false,
            onClick = { onOpenDevices() },
        ))
        container.addView(controlCard(
            title = "Agent",
            subtitle = "添加云端、设备或 CLI Agent，配置角色与分工",
            iconRes = R.drawable.ic_team,
            badge = agentsBadge,
            isTodo = false,
            onClick = { onOpenAgents() },
        ))
        container.addView(controlCard(
            title = "监督",
            subtitle = "席位健康度、当前任务与实时事件流",
            iconRes = R.drawable.ic_gauge,
            badge = ConsoleSnapshot.supervisionBadge(snapshot?.platformSummary),
            isTodo = false,
            onClick = { onOpenSupervision() },
        ))
        // N2 双端入口对齐：与 iOS 控制页同序补「席位管理」卡（监督之后、
        // 模型之前）；能力复用监督页席位卡「管理席位」的 rename/delete，
        // 不新做一套席位能力。角标与监督卡同源同一汇总。
        container.addView(controlCard(
            title = "席位管理",
            subtitle = "新建席位、席位改名（rename_seat_id）与删除入口",
            iconRes = R.drawable.ic_team,
            badge = ConsoleSnapshot.supervisionBadge(snapshot?.platformSummary),
            isTodo = false,
            onClick = { onOpenSeatManagement() },
        ))
        container.addView(controlCard(
            title = "模型",
            subtitle = "添加模型服务商与免费 Token，配置智能路由",
            iconRes = R.drawable.ic_cube,
            badge = modelsBadge,
            isTodo = false,
            onClick = { onOpenModels() },
        ))
        // 差异 6（2026-11-19）：MCP 角标不再写死“已配置”，读快照里的真实凭证状态。
        // 快照为空（加载中/读库失败）时只写中性词，不谎报。
        val mcpBadge = when {
            snapshot == null -> "—"
            snapshot.mcpTokenConfigured -> "已配置 Token"
            else -> "未配 Token"
        }
        container.addView(controlCard(
            title = "MCP",

            subtitle = "保存或签发平台 Token、探测远端工具清单",
            iconRes = R.drawable.ic_puzzle,
            badge = mcpBadge,
            isTodo = snapshot != null && !snapshot.mcpTokenConfigured,
            onClick = { onOpenMcp() },
        ))
        container.addView(controlCard(
            title = "Webhook",
            subtitle = "入站唤醒与出站事件回调，一页双段",
            iconRes = R.drawable.ic_clock,
            badge = "入站/出站",
            isTodo = false,
            onClick = {
                showingWebhook = true
                renderModules()
                root.post { root.scrollTo(0, 0) }
            },
        ))
        // N2 双端入口对齐：与 iOS 控制页同序补「已连接应用」卡（Webhook
        // 之后、任务中心之前）；复用 MCP 页既有已连接应用屏（批准/撤销），
        // 不新做授权能力。
        container.addView(controlCard(
            title = "已连接应用",
            subtitle = "批准外部 AI 客户端只读连接，查看与撤销授权",
            iconRes = R.drawable.ic_grid,
            badge = "只读授权",
            isTodo = false,
            onClick = { onOpenConnectedApps() },
        ))
        container.addView(controlCard(
            title = "任务中心",
            subtitle = "本地/平台分段，队列、待审批与历史一页看全",
            iconRes = R.drawable.ic_approval,
            badge = tasksBadge,
            isTodo = false,
            onClick = {
                showingTaskCenter = true
                renderModules()
                root.post { root.scrollTo(0, 0) }
            },
        ))
        container.addView(controlCard(
            title = "事件",
            subtitle = "查看任务派发、审批请求与完成回执",
            iconRes = R.drawable.ic_results,
            badge = "动态",
            isTodo = false,
            onClick = { scrollToSection(ConsoleSection.LOGS) },
        ))
        container.addView(controlCard(
            title = "用量",
            subtitle = "查看已完成模型对话与运行事件（本机引擎日志）",
            iconRes = R.drawable.ic_settings,
            // UsageScreenController counts real turn_done events; it does not
            // report token totals or costs for the local engine.
            badge = "引擎事件",
            isTodo = false,
            onClick = { onOpenUsage() },
        ))

        return container
    }

    /**
     * 总览面板（照片批 E，与 iOS 控制页的总览面板同构）：一张平卡、
     * 小字分节标题、纯分节内容，没有折叠/隐藏把手——iOS 那张面板
     * 同样不可折叠。其余模块（待审批/产物/任务/设备与 Agent/日志）
     * 仍是可折叠模块：它们的 iOS 对应物在 8 卡背后的独立页里，
     * 不在本页形态内，故不并入本面板。
     */
    private fun buildOverviewPanel(snapshot: Snapshot): LinearLayout {
        val panel = UiKit.vertical(context).apply {
            setBackgroundResource(R.drawable.bg_card)
            setPadding(dp(14), dp(12), dp(14), dp(12))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(10) }
        }
        panel.addView(UiKit.text(context, "总览", 12f, R.color.text_secondary, bold = true))
        renderOverview(panel, snapshot)
        return panel
    }

    /** 总览面板里的一行式任务行（与 iOS 总览面板同形：标题 + 中文状态标签，点按进任务详情；富信息行在任务模块里）。 */
    private fun overviewTaskRow(task: TaskRecord): LinearLayout {
        val row = UiKit.horizontal(context).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(3), 0, dp(3))
            setOnClickListener { onOpenTask(task.taskId) }
        }
        row.addView(
            UiKit.text(context, task.title.ifBlank { task.taskId }, 12f, R.color.text_primary).apply {
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
            },
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f),
        )
        val stale = TaskCenterFilter.staleLabel(
            when (task.state) { "review" -> "reviewing"; else -> task.state },
            task.updatedAt, System.currentTimeMillis() / 1000,
        )
        row.addView(UiKit.text(context, listOfNotNull(taskStateLabel(task.state), stale).joinToString(" · "), 11f, R.color.text_secondary))
        return row
    }

    private fun moduleSection(module: ConsoleModule, snapshot: Snapshot): LinearLayout {
        val section = UiKit.vertical(context).apply {
            setBackgroundResource(R.drawable.bg_card)
            setPadding(dp(14), dp(12), dp(14), dp(12))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(10) }
        }
        val header = UiKit.horizontal(context)
        val title = if (module == ConsoleModule.LOGS && freedomLevel >= ConsoleSnapshot.MAX_LEVEL) {
            "执行日志 · Matrix 实时事件流"
        } else {
            module.title
        }
        header.addView(
            UiKit.text(context, title, 15f, R.color.text_primary, bold = true),
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f),
        )
        header.addView(
            UiKit.text(context, if (module in collapsedModules) "展开" else "折叠", 11f, CommonTokens.link).apply {
                setPadding(dp(8), dp(4), dp(8), dp(4))
                setOnClickListener {
                    if (module in collapsedModules) collapsedModules.remove(module)
                    else collapsedModules.add(module)
                    renderModules()
                }
            },
        )
        header.addView(
            UiKit.text(context, "隐藏", 11f, R.color.text_tertiary).apply {
                setPadding(dp(8), dp(4), 0, dp(4))
                setOnClickListener { hideModule(module) }
            },
        )
        section.addView(header)
        moduleHeaders[module] = header
        if (module !in collapsedModules) {
            when (module) {
                ConsoleModule.OVERVIEW -> renderOverview(section, snapshot)
                ConsoleModule.APPROVALS -> renderApprovals(section, snapshot)
                ConsoleModule.ARTIFACTS -> renderArtifacts(section, snapshot)
                ConsoleModule.TASKS -> renderTasks(section, snapshot)
                ConsoleModule.DEVICES_AGENTS -> renderDevicesAgents(section, snapshot)
                ConsoleModule.LOGS -> renderLogs(section, snapshot)
            }
        }
        return section
    }

    // ── 总览：全局一眼看全 ──────────────────────────────────────────

    private fun renderOverview(section: LinearLayout, snapshot: Snapshot) {
        section.addView(
            UiKit.text(
                context,
                "本机任务：进行中 ${snapshot.activeTasks.size} · 等待 ${snapshot.queuedTasks.size} · " +
                    "已完成 ${snapshot.completedCount} · 失败 ${snapshot.failedCount} · " +
                    "已停止 ${snapshot.cancelledCount}",
                12f,
                R.color.text_primary,
            ).apply { setPadding(0, dp(8), 0, 0) },
        )
        // 270：平台监督与监督详情/监督角标同一汇总；未拉到显示「—」，
        // 不再让总览只剩本机全 0 冒充全局。
        val platform = snapshot.platformSummary
        section.addView(
            UiKit.text(
                context,
                if (platform == null) {
                    "平台监督：—（未拉到）"
                } else {
                    "平台监督：席位 ${platform.totalSeats} · 执行中 ${platform.workingTasks} · " +
                        "排队 ${platform.queuedTasks} · 待决 ${platform.needsDecisionTasks} · " +
                        "审查 ${platform.reviewingTasks} · 停摆 ${platform.stalledSeats}"
                },
                12f,
                R.color.text_primary,
            ).apply { setPadding(0, dp(4), 0, 0) },
        )
        section.addView(
            UiKit.text(
                context,
                // 270：Agent 数与 Agent 角标/列表同一口径（成员数，不含本机行）。
                "设备 ${snapshot.devices.size} 台 · Agent ${snapshot.memberAgentCount} 个 · " +
                    "模型 ${renderedModelsCount ?: 0} 个 · " +
                    "待审批 ${if (snapshot.pendingApproval != null) 1 else 0} 个",
                12f,
                R.color.text_primary,
            ).apply { setPadding(0, dp(4), 0, 0) },
        )
        section.addView(sectionLabel("进行中任务"))
        if (snapshot.activeTasks.isEmpty()) {
            section.addView(noteText("暂无进行中任务。"))
        } else {
            snapshot.activeTasks.take(5).forEach { task ->
                section.addView(overviewTaskRow(task))
            }
            if (snapshot.activeTasks.size > 5) {
                section.addView(
                    UiKit.text(context, "还有 ${snapshot.activeTasks.size - 5} 个进行中任务，见任务模块。", 11f, R.color.text_tertiary),
                )
            }
        }
        section.addView(sectionLabel("待审批"))
        val pending = snapshot.pendingApproval
        if (pending == null) {
            section.addView(noteText("暂无待审批。"))
        } else {
            section.addView(pendingApprovalRow(pending))
        }
        section.addView(sectionLabel("设备与 Agent 状态"))
        if (snapshot.devices.isEmpty() && snapshot.memberAgentCount == 0) {
            section.addView(noteText("暂无远程设备；本机 App 在运行。"))
        }
        snapshot.devices.forEach { device ->
            section.addView(
                UiKit.text(
                    context,
                    "▸ ${device.displayName} · ${device.host}:${device.port}",
                    12f,
                    R.color.text_secondary,
                ).apply { setPadding(0, dp(2), 0, 0) },
            )
        }
        snapshot.agents.filter { !it.isSelf }.forEach { agent ->
            section.addView(
                UiKit.text(
                    context,
                    "▸ ${agent.displayName} · ${agent.taskCount} 个任务",
                    12f,
                    R.color.text_secondary,
                ).apply { setPadding(0, dp(2), 0, 0) },
            )
        }
        section.addView(sectionLabel("最近事件"))
        if (snapshot.events.isEmpty()) {
            section.addView(noteText("暂无运行事件。"))
        } else {
            snapshot.events.take(3).forEach { event ->
                section.addView(taskEventRow(context, event))
            }
        }
    }

    // ── 待审批 ──────────────────────────────────────────────────────

    private fun renderApprovals(section: LinearLayout, snapshot: Snapshot) {
        val pending = snapshot.pendingApproval
        if (pending == null) {
            section.addView(noteText("暂无待审批。审批由 App 在执行工具前发起，超时自动拒绝。"))
        } else {
            section.addView(pendingApprovalRow(pending))
            section.addView(
                UiKit.text(context, "去对话处理", 12f, R.color.accent, bold = true).apply {
                    setBackgroundResource(R.drawable.bg_chip_accent)
                    setPadding(dp(14), dp(8), dp(14), dp(8))
                    setOnClickListener { onOpenChat() }
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                    ).apply { topMargin = dp(8) }
                },
            )
            section.addView(
                UiKit.text(
                    context,
                    "审批只在对话里的审批弹窗决定；控制台只展示，不另开一条审批路径，避免重复决定。",
                    10f,
                    R.color.text_tertiary,
                ).apply { setPadding(0, dp(6), 0, 0) },
            )
        }
        section.addView(sectionLabel("审批历史"))
        if (snapshot.approvalHistory.isEmpty()) {
            section.addView(noteText("暂无审批记录。"))
        } else {
            snapshot.approvalHistory.forEach { record ->
                val line = buildString {
                    append("${UiKit.shortTime(record.atEpochSeconds)} · ${record.tool}")
                    record.target?.takeIf { it.isNotBlank() }?.let { append(" · $it") }
                    append(" · ${approvalOutcomeLabel(record.outcome, record.cached)}")
                }
                section.addView(
                    UiKit.text(context, line, 11f, R.color.text_secondary).apply {
                        setBackgroundResource(R.drawable.bg_system_note)
                        setPadding(dp(10), dp(8), dp(10), dp(8))
                        layoutParams = LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.MATCH_PARENT,
                            LinearLayout.LayoutParams.WRAP_CONTENT,
                        ).apply { bottomMargin = dp(5) }
                    },
                )
            }
        }
    }

    private fun pendingApprovalRow(pending: wherevercode.agent.brain.PendingApproval): LinearLayout {
        val row = UiKit.vertical(context).apply {
            setBackgroundResource(R.drawable.bg_system_note)
            setPadding(dp(10), dp(8), dp(10), dp(8))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(8) }
        }
        val remainingSeconds = ((pending.deadlineEpochMillis - System.currentTimeMillis()) / 1000)
            .coerceAtLeast(0)
        val line = buildString {
            append("等待审批：${pending.tool}")
            pending.target?.takeIf { it.isNotBlank() }?.let { append(" · $it") }
            append(" · 剩余 ${remainingSeconds} 秒，超时自动拒绝")
        }
        row.addView(UiKit.text(context, line, 12f, R.color.text_primary, bold = true))
        return row
    }

    // ── 产物 ────────────────────────────────────────────────────────

    private fun renderArtifacts(section: LinearLayout, snapshot: Snapshot) {
        val results = snapshot.results
        section.addView(
            UiKit.text(
                context,
                "任务：${results.taskCount} 个 · 有产物任务：${results.tasksWithArtifacts} 个 · " +
                    "产物文件（去重）：${results.distinctArtifactCount} 个",
                12f,
                R.color.text_primary,
            ).apply { setPadding(0, dp(8), 0, 0) },
        )
        val empty = ResultsAggregation.emptyMessage(results.totalTaskCount, results.tasksWithArtifacts)
        if (empty != null) {
            section.addView(noteText(empty))
            return
        }
        results.tasks.forEach { taskResults ->
            if (taskResults.artifactPaths.isEmpty()) return@forEach
            section.addView(
                UiKit.text(
                    context,
                    taskResults.task.title.ifBlank { taskResults.task.taskId },
                    12f,
                    R.color.text_primary,
                    bold = true,
                ).apply { setPadding(0, dp(8), 0, dp(2)) },
            )
            taskResults.artifactPaths.forEach { path ->
                section.addView(artifactRow(path))
            }
        }
        section.addView(
            noteText(
                "只列写文件步骤的路径；行级 Diff（+N/−M）待接改动记录后显示。" +
                    "未校验文件是否仍存在，点开后由项目页如实报错；" +
                    "run_command 产物与任务结果文本不在此列。",
            ),
        )
    }

    private fun artifactRow(path: String): TextView =
        UiKit.text(context, "▸ $path", 12f, CommonTokens.link, mono = true).apply {
            setBackgroundResource(R.drawable.bg_card)
            setPadding(dp(10), dp(9), dp(10), dp(9))
            setOnClickListener { onOpenFile(path) }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(5) }
        }

    // ── 任务时间线 ──────────────────────────────────────────────────

    private fun renderTasks(section: LinearLayout, snapshot: Snapshot) {
        val filterRow = UiKit.horizontal(context).apply { setPadding(0, dp(8), 0, dp(8)) }
        filterRow.addView(filterChip("全部", agentFilter == null) { setAgentFilter(null) })
        snapshot.agents.forEach { agent ->
            filterRow.addView(
                filterChip(agent.displayName, agentFilter == agent.id) { setAgentFilter(agent.id) },
            )
        }
        section.addView(filterRow)
        val tasks = when (val filter = agentFilter) {
            null -> snapshot.tasks
            else -> snapshot.tasks.filter { task ->
                when (val executor = ConsoleSnapshot.executorOf(task)) {
                    is ConsoleSnapshot.TaskExecutor.Self -> filter == TurnTaskRecorder.LOCAL_AGENT_ID
                    is ConsoleSnapshot.TaskExecutor.Member -> executor.agentId == filter
                    ConsoleSnapshot.TaskExecutor.Unclaimed -> false
                }
            }
        }
        if (tasks.isEmpty()) {
            section.addView(
                noteText(
                    if (agentFilter == null) "暂时没有任务。对话任务与分派任务会在有记录时显示在这里。"
                    else "该执行者暂无任务。",
                ),
            )
            return
        }
        val active = tasks.filter { it.state in ConsoleSnapshot.Snapshot.ACTIVE_STATES }
        val recent = tasks.filter { it.state !in ConsoleSnapshot.Snapshot.ACTIVE_STATES }
        if (active.isNotEmpty()) {
            section.addView(sectionLabel("进行中（${active.size}）"))
            active.forEach { task -> section.addView(taskRow(task, snapshot)) }
        }
        if (recent.isNotEmpty()) {
            section.addView(sectionLabel("最近（${recent.size}）"))
            recent.take(8).forEach { task -> section.addView(taskRow(task, snapshot)) }
            if (recent.size > 8) {
                section.addView(
                    UiKit.text(context, "还有 ${recent.size - 8} 个历史任务，见任务页。", 11f, R.color.text_tertiary),
                )
            }
        }
    }

    private fun taskRow(task: TaskRecord, snapshot: Snapshot): LinearLayout {
        val card = UiKit.vertical(context).apply {
            setBackgroundResource(R.drawable.bg_card)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(6) }
            setOnClickListener { onOpenTask(task.taskId) }
        }
        val top = UiKit.horizontal(context)
        top.addView(
            UiKit.text(
                context,
                task.title.ifBlank { "未命名任务" },
                13f,
                R.color.text_primary,
                bold = true,
            ),
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f),
        )
        top.addView(stateChip(task.state))
        card.addView(top)
        val agentsById = snapshot.agents.associateBy { it.id }
        val executorName = when (val executor = ConsoleSnapshot.executorOf(task)) {
            ConsoleSnapshot.TaskExecutor.Self -> "本机 App"
            is ConsoleSnapshot.TaskExecutor.Member -> agentsById[executor.agentId]?.displayName
                ?: executor.agentId
            ConsoleSnapshot.TaskExecutor.Unclaimed -> "未认领"
        }
        card.addView(
            UiKit.text(
                context,
                "$executorName · ${taskStateLabel(task.state)} · 更新：${UiKit.shortTime(task.updatedAt)}",
                10f,
                R.color.text_tertiary,
            ).apply { setPadding(0, dp(5), 0, 0) },
        )
        task.error?.takeIf { it.isNotBlank() }?.let { error ->
            card.addView(
                UiKit.text(context, error, 11f, R.color.text_secondary).apply {
                    setPadding(0, dp(4), 0, 0)
                    maxLines = 2
                    ellipsize = android.text.TextUtils.TruncateAt.END
                },
            )
        }
        return card
    }

    private fun stateChip(state: String): TextView =
        UiKit.text(context, taskStateLabel(state), 10f, R.color.text_secondary).apply {
            setBackgroundResource(R.drawable.bg_chip)
            setPadding(dp(9), dp(4), dp(9), dp(4))
        }

    // ── 设备与 Agent ────────────────────────────────────────────────

    private fun renderDevicesAgents(section: LinearLayout, snapshot: Snapshot) {
        section.addView(sectionLabel("Agent"))
        snapshot.agents.forEach { agent ->
            val row = UiKit.vertical(context).apply {
                setBackgroundResource(
                    if (agent.isSelf) R.drawable.bg_chip_accent else R.drawable.bg_card,
                )
                setPadding(dp(12), dp(10), dp(12), dp(10))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { bottomMargin = dp(6) }
                setOnClickListener {
                    // 点 Agent 行 = 只看该执行者的任务；任务模块在 2 档才出现，
                    // 档位不够时自动提到 2 档，否则筛选后用户看不到任务模块。
                    if (freedomLevel < 2) setLevel(2)
                    if (agent.isSelf) setAgentFilter(TurnTaskRecorder.LOCAL_AGENT_ID)
                    else setAgentFilter(agent.id)
                    scrollToSection(ConsoleSection.TASKS)
                }
            }
            row.addView(
                UiKit.text(
                    context,
                    (if (agent.isSelf) "本机 App" else agent.displayName) +
                        if (agent.isSelf) " · 本地大脑" else "",
                    13f,
                    R.color.text_primary,
                    bold = true,
                ),
            )
            row.addView(
                UiKit.text(context, agent.statusLabel, 11f, R.color.text_secondary).apply {
                    setPadding(0, dp(4), 0, 0)
                },
            )
            val detail = UiKit.text(context, agent.detail, 10f, R.color.text_tertiary).apply {
                visibility = View.GONE
                setPadding(0, dp(4), 0, 0)
            }
            val detailToggle = UiKit.text(context, "查看连接诊断", 10f, CommonTokens.link).apply {
                setPadding(0, dp(3), 0, 0)
                setOnClickListener {
                    detail.visibility = if (detail.visibility == View.VISIBLE) View.GONE else View.VISIBLE
                    text = if (detail.visibility == View.VISIBLE) "收起连接诊断" else "查看连接诊断"
                }
            }
            row.addView(detailToggle)
            row.addView(detail)
            row.addView(
                UiKit.text(
                    context,
                    "任务 ${agent.taskCount} 个" +
                        (agent.lastActivityEpochSeconds?.let { " · 最近 ${UiKit.shortTime(it)}" } ?: ""),
                    11f,
                    R.color.text_secondary,
                ).apply { setPadding(0, dp(4), 0, 0) },
            )
            if (agent.isSelf) {
                row.addView(
                    UiKit.text(
                        context,
                        "点按只看本机 App 自己的任务（任务模块自动筛选）。",
                        10f,
                        R.color.text_tertiary,
                    ).apply { setPadding(0, dp(4), 0, 0) },
                )
            }
            section.addView(row)
        }
        section.addView(
            UiKit.text(context, "去 Agent 页", 12f, R.color.accent, bold = true).apply {
                setBackgroundResource(R.drawable.bg_chip_accent)
                setPadding(dp(14), dp(8), dp(14), dp(8))
                setOnClickListener { onOpenAgents() }
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { topMargin = dp(4) }
            },
        )
        section.addView(sectionLabel("设备"))
        if (snapshot.devices.isEmpty()) {
            section.addView(noteText("暂无远程设备。加设备后，设备与它上面的 Agent 会出现在这里。"))
        } else {
            snapshot.devices.forEach { device ->
                val row = UiKit.vertical(context).apply {
                    setBackgroundResource(R.drawable.bg_card)
                    setPadding(dp(12), dp(10), dp(12), dp(10))
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                    ).apply { bottomMargin = dp(6) }
                    setOnClickListener { onOpenDevices() }
                }
                row.addView(
                    UiKit.text(context, device.displayName, 13f, R.color.text_primary, bold = true),
                )
                row.addView(
                    UiKit.text(
                        context,
                        "配对：${if (device.paired) "已完成" else "未完成"} · 当前在线：未检测 · ${device.agentCount} 个 Agent",
                        11f,
                        R.color.text_secondary,
                    ).apply { setPadding(0, dp(4), 0, 0) },
                )
                val networkDetails = UiKit.text(
                    context,
                    // 只有配对记录的设备没有登记过地址：照实说，不拼假地址。
                    if (device.host.isBlank()) "高级诊断 · 无地址记录（仅有配对记录）"
                    else "高级诊断 · ${device.host}:${device.port}",
                    10f,
                    R.color.text_tertiary,
                ).apply { visibility = View.GONE; setPadding(0, dp(4), 0, 0) }
                val detailsToggle = UiKit.text(context, "查看网络诊断", 10f, CommonTokens.link).apply {
                    setPadding(0, dp(4), 0, 0)
                    setOnClickListener {
                        networkDetails.visibility = if (networkDetails.visibility == View.VISIBLE) View.GONE else View.VISIBLE
                        text = if (networkDetails.visibility == View.VISIBLE) "收起网络诊断" else "查看网络诊断"
                    }
                }
                row.addView(detailsToggle)
                row.addView(networkDetails)
                section.addView(row)
            }
        }
        section.addView(
            noteText("设备“在线/离线”没有心跳数据就不猜；只显示已配对/未配对与地址。"),
        )
    }

    // ── 执行日志 ────────────────────────────────────────────────────

    private fun renderLogs(section: LinearLayout, snapshot: Snapshot) {
        section.addView(
            UiKit.text(
                context,
                if (freedomLevel >= ConsoleSnapshot.MAX_LEVEL) {
                    "Matrix 实时事件流：只展示真实运行事件，不播放装饰日志；控制台打开时每 5 秒刷新。"
                } else {
                    "全局运行事件流：只展示真实运行事件，不播放装饰日志；控制台打开时每 5 秒刷新。"
                },
                10f,
                R.color.text_tertiary,
            ).apply { setPadding(0, dp(8), 0, dp(4)) },
        )
        if (snapshot.events.isEmpty()) {
            section.addView(noteText("暂无运行事件。"))
        } else {
            // 2026-11-11（事件密度）：执行日志与任务屏同款分组折叠
            // （会话 + 10 分钟簇，默认只展最新 3 组；无实质内容事件
            // 不单独占行）。总览里的“最近事件”只取 3 条，本就有限，
            // 不分组。展开状态记在字段里，刷新后不丢。
            val logContainer = UiKit.vertical(context)
            section.addView(logContainer)
            EventGroupViews.render(
                context = context,
                container = logContainer,
                groups = EventLogGrouping.groupEvents(snapshot.events),
                expandedKeys = expandedLogGroupKeys,
                showAll = showAllLogGroups,
                onStateChanged = { renderModules() },
                onToggleShowAll = {
                    if (showAllLogGroups) {
                        showAllLogGroups = false
                        expandedLogGroupKeys.clear()
                    } else {
                        showAllLogGroups = true
                    }
                    renderModules()
                },
            )
        }
        // P0：任务状态轨迹（审计）——持久的任务转移记录（Room，重启
        // 仍在），不是动态 feed；控制台既是动态也是审计轨迹。
        section.addView(sectionLabel("任务状态轨迹（审计）"))
        section.addView(
            UiKit.text(
                context,
                "每次任务状态转移、每次租约过期回队/入死信都落盘一条；只增不改，重启仍在。",
                10f,
                R.color.text_tertiary,
            ).apply { setPadding(0, dp(4), 0, dp(4)) },
        )
        if (snapshot.taskEvents.isEmpty()) {
            section.addView(noteText("暂无任务状态事件：旧任务在事件日志落地前创建，或尚无转移。"))
        } else {
            snapshot.taskEvents.forEach { event ->
                section.addView(taskStateEventRow(context, event))
            }
        }
    }

    // ── 小组件 ──────────────────────────────────────────────────────

    private fun filterChip(label: String, selected: Boolean, onClick: () -> Unit): TextView =
        UiKit.text(context, label, 11f, R.color.text_primary, bold = selected).apply {
            setBackgroundResource(
                if (selected) R.drawable.bg_chip_accent else R.drawable.bg_chip,
            )
            setPadding(dp(10), dp(6), dp(10), dp(6))
            setOnClickListener { onClick() }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { rightMargin = dp(6) }
        }

    private fun sectionLabel(text: String): TextView =
        UiKit.text(context, text, 12f, R.color.text_primary, bold = true).apply {
            setPadding(0, dp(10), 0, dp(4))
        }

    private fun noteText(text: String): TextView =
        UiKit.text(context, text, 11f, R.color.text_tertiary).apply {
            setBackgroundResource(R.drawable.bg_system_note)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(8); bottomMargin = dp(4) }
        }

    private fun note(text: String): TextView = noteText(text)

    private fun readHidden(): Set<ConsoleModule> {
        val raw = prefs.getString(KEY_HIDDEN, "") ?: ""
        if (raw.isBlank()) return emptySet()
        return raw.split(",").mapNotNull { name ->
            runCatching { ConsoleModule.valueOf(name) }.getOrNull()
        }.toSet()
    }

    private fun persistHidden() {
        prefs.edit().putString(KEY_HIDDEN, hiddenModules.joinToString(",") { it.name }).apply()
    }

    private fun dp(value: Int): Int = UiKit.dp(context, value)

    companion object {
        private const val KEY_LEVEL = "freedom_level"
        const val KEY_WEBHOOK_PORT = "webhook_port"
        private const val KEY_HIDDEN = "hidden_modules"

        /**
         * 总览卡上的根地址：只要 `<协议>://host` 或 `<协议>://host:port`。
         * 去掉协议重复、路径（如 `/api/open/v1/mcp`）、查询和末尾斜杠。
         * 协议与端点同口径（[PlatformAgent.isLanAddress]）：内网地址
         * 显示 http、公网显示 https，不把内网地址粉饰成 https。
         * 平台地址不预置任何默认值：空白或解析失败时返回空串，
         * 总览卡按空串显示「未配置」，不拿任何写死的主机冒充已配置。
         */
        fun normalizedPlatformRoot(raw: String?): String {
            val trimmed = raw?.trim()?.trimEnd('/').orEmpty()
            if (trimmed.isBlank()) return ""
            val bare = when {
                trimmed.startsWith("https://", ignoreCase = true) ->
                    trimmed.substring("https://".length)
                trimmed.startsWith("http://", ignoreCase = true) ->
                    trimmed.substring("http://".length)
                else -> trimmed
            }
            return try {
                val uri = java.net.URI("https://$bare")
                val host = uri.host?.trim().orEmpty()
                if (host.isEmpty()) {
                    ""
                } else {
                    val hostPort = if (uri.port > 0) "$host:${uri.port}" else host
                    val scheme = if (PlatformAgent.isLanAddress(hostPort)) "http" else "https"
                    "$scheme://$hostPort"
                }
            } catch (_: Exception) {
                ""
            }
        }

        /** 有 Token 才能管理连接；没有就直说去配置。 */
        fun connectionActionLabel(hasToken: Boolean): String =
            if (hasToken) "管理连接" else "配置 Token"

        /**
         * 控制台 Webhook 卡的角标和点按提示，只读 [EntryRegistry]。
         * 注册表里带 Webhook 的待开发条目是 feature_unified_access。
         */
        fun webhookEntryPresentation(): WebhookEntryPresentation {
            val entry = EntryRegistry.find("feature_unified_access")
                ?: EntryRegistry.ENTRIES.firstOrNull { candidate ->
                    candidate.title.contains("Webhook") ||
                        candidate.todoMessage?.contains("Webhook") == true
                }
            val todo = entry == null || entry.status == EntryRegistry.Status.TODO
            val badge = when {
                entry == null -> EntryRegistry.Status.TODO.label
                todo -> entry.status.label
                else -> entry.status.label
            }
            val message = entry?.todoMessage?.takeIf { it.contains("待开发") }
                ?: "【待开发】Webhook 尚未开发"
            return WebhookEntryPresentation(badge = badge, message = message, todo = todo)
        }
    }
}

/** Webhook 控制卡从注册表读出的呈现（角标 + 点按的诚实提示）。 */
data class WebhookEntryPresentation(
    val badge: String,
    val message: String,
    val todo: Boolean,
)

/** Webhook 页可选频道（MainActivity 从频道列表缓存供数）。 */
data class WebhookChannelOption(val id: String, val name: String)

/** 一条已登记入站 Webhook（不含密钥，服务端只存哈希）。 */
data class WebhookRegistration(
    val id: String,
    val name: String,
    val postAddress: String,
)

/** 入站创建回执：POST 地址 + 一次性密钥 + 签名说明。 */
data class WebhookCreated(
    val postAddress: String,
    val secretValue: String,
    val signatureNote: String = "",
)

/**
 * Webhook 页动作口：MainActivity 实现，内部走既有
 * teamChannelTransport（入站 create/list/delete、出站
 * register_webhook_seat）并在本机开入帖监听。
 * 所有回调必须在 UI 线程调用；error 非空即失败原文，不假成功。
 */
interface WebhookActions {
    fun channels(): List<WebhookChannelOption>
    fun refreshChannels(done: () -> Unit)
    fun listInbound(
        channelId: String,
        done: (List<WebhookRegistration>, String?) -> Unit,
    )
    fun createInbound(
        channelId: String,
        name: String,
        port: Int,
        done: (WebhookCreated?, String?) -> Unit,
    )
    fun deleteInbound(
        channelId: String,
        webhookId: String,
        done: (String?) -> Unit,
    )
    fun registerOutbound(
        name: String,
        url: String,
        port: Int?,
        eventScopes: List<String>,
        done: (String?, String?) -> Unit,
    )
}

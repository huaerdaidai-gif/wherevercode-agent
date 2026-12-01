package wherevercode.agent.ui

import android.content.Context
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import wherevercode.agent.R
import wherevercode.agent.core.agent.PlatformAgent
import wherevercode.agent.core.task.TaskRecord
import wherevercode.agent.ui.ConsoleSnapshot.ConsoleModule
import wherevercode.agent.ui.ConsoleSnapshot.ConsoleSection
import wherevercode.agent.ui.ConsoleSnapshot.Snapshot

/**
 * V5 控制台（2026-11-11，控制台第一版）。
 *
 * 按需展开的专业工作台（V5-UI.md §三）：从抽屉“控制台”入口或聊天页
 * 控制行的控制台按钮进入，不是首页常驻仪表盘（V5-UI §七红线）。
 * 结构与 [ResultsScreenController] 同款：控制器 + `root` +
 * `render()`，`MainActivity` 只保留 `showEntry` 路由与数据组装
 * （`refreshConsole`）。固定头（标题 / 自由度选择 / 刷新）建一次；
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
    private val onToast: (String) -> Unit = {},
    private val onOpenModels: () -> Unit = {},
    private val onOpenUsage: () -> Unit = {},
    private val modelsCount: () -> Int = { 0 },
    /** 平台根地址（已规范化：只要 scheme + host + 可选端口）。未配置时为空串。 */
    private val platformRoot: () -> String = { "" },
    /** 本机是否已保存平台 Token。无 Token 时总览按钮是「配置 Token」。 */
    private val hasPlatformToken: () -> Boolean = { false },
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
    private val collapsedModules: MutableSet<ConsoleModule> = mutableSetOf()

    /** 2026-11-11（事件密度）：执行日志分组的展开状态（刷新后不丢）。 */
    private val expandedLogGroupKeys = mutableSetOf<String>()
    private var showAllLogGroups = false

    /** 任务模块的执行者筛选：null = 全部；"local-brain" = 本机 App；其余 = 成员 id。 */
    var agentFilter: String? = null
        private set

    private var snapshot: Snapshot? = null
    private var loading = false
    private var loadError = false

    private val levelChips: List<TextView> = (ConsoleSnapshot.MIN_LEVEL..ConsoleSnapshot.MAX_LEVEL)
        .map { level -> levelChip(level) }

    /**
     * 页头状态 chip（照片批 E，与 iOS 控制页页头同款）：圆点 + 文案，
     * 有平台 Token 时绿点「平台已配凭证」，无 Token 时橙点「本地优先」。
     * 固定头建一次，render 时按 [hasPlatformToken] 刷新（见 updateStatusChip）。
     */
    private val statusChipDot: View = View(context).apply {
        setBackgroundResource(R.drawable.bg_dot_warning)
    }
    private val statusChipText: TextView =
        UiKit.text(context, "本地优先", 11f, R.color.text_secondary, bold = true)

    init {
        root.addView(content)
        val titleRow = UiKit.horizontal(context).apply { gravity = Gravity.CENTER_VERTICAL }
        titleRow.addView(
            UiKit.text(context, "控制", 20f, R.color.text_primary, bold = true).apply {
                setPadding(0, dp(4), 0, dp(2))
            },
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f),
        )
        val statusChip = UiKit.horizontal(context).apply {
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundResource(R.drawable.bg_chip)
            setPadding(dp(10), dp(5), dp(10), dp(5))
        }
        statusChip.addView(
            statusChipDot,
            LinearLayout.LayoutParams(dp(8), dp(8)).apply { rightMargin = dp(6) },
        )
        statusChip.addView(statusChipText)
        titleRow.addView(statusChip)
        content.addView(titleRow)
        content.addView(
            UiKit.text(
                context,
                "全局总览：所有设备、所有 Agent、所有任务、进度、日志、状态都在这里，" +
                    "一眼看全，不用再问进度。",
                11f,
                R.color.text_tertiary,
            ).apply { setPadding(0, 0, 0, dp(8)) },
        )
        // 自由度标签自成一行、档位 chip 行独占整行宽度：标签与 5 个 chip 同行时总宽
        // 超过屏幕宽，chip 文字会被挤截断（曾见「3 标准」截成「3…」），双端口径一致。
        content.addView(
            UiKit.text(context, "自由度", 12f, R.color.text_primary, bold = true).apply {
                setPadding(0, dp(2), 0, dp(4))
            },
        )
        val levelRow = UiKit.horizontal(context).apply { setPadding(0, 0, 0, dp(6)) }
        levelChips.forEach { levelRow.addView(it) }
        content.addView(levelRow)
        val refreshRow = UiKit.horizontal(context).apply { setPadding(0, 0, 0, dp(10)) }
        refreshRow.addView(
            UiKit.text(context, "刷新", 12f, R.color.accent, bold = true).apply {
                setBackgroundResource(R.drawable.bg_chip_accent)
                setPadding(dp(14), dp(8), dp(14), dp(8))
                setOnClickListener { onRefresh() }
            },
        )
        refreshRow.addView(
            UiKit.text(context, "数据全部来自本机真实记录；没有数据就明说暂无，不编数字。", 10f, R.color.text_tertiary).apply {
                setPadding(dp(10), 0, 0, 0)
            },
        )
        content.addView(refreshRow)
        content.addView(modulesContainer)
        refreshLevelChips()
        renderLoading()
    }

    /** 页头状态 chip 刷新：与 iOS 控制页页头同一口径（有平台 Token → 平台已配凭证）。 */
    private fun updateStatusChip() {
        val hasToken = hasPlatformToken()
        statusChipText.text = if (hasToken) "平台已配凭证" else "本地优先"
        statusChipDot.setBackgroundResource(
            if (hasToken) R.drawable.bg_dot_success else R.drawable.bg_dot_warning,
        )
    }

    /** 大脑未建好时：只说暂不可读，不伪造空总览。 */
    fun renderLoading() {
        updateStatusChip()
        loading = true
        loadError = false
        snapshot = null
        modulesContainer.removeAllViews()
        modulesContainer.addView(buildServiceOverviewCard(null))
        modulesContainer.addView(buildControlModulesList(null))
        modulesContainer.addView(note("大脑加载中，控制台暂不可读。"))
    }

    /** 读任务库失败时：明说失败，不渲染空总览。 */
    fun renderError() {
        updateStatusChip()
        loading = false
        loadError = true
        snapshot = null
        modulesContainer.removeAllViews()
        modulesContainer.addView(buildServiceOverviewCard(null))
        modulesContainer.addView(buildControlModulesList(null))
        modulesContainer.addView(note("读取持久任务库失败；详见运行事件/日志。"))
    }

    fun render(snapshot: Snapshot) {
        loading = false
        loadError = false
        this.snapshot = snapshot
        renderModules()
    }

    /** 滚动到指定模块（抽屉深链：待审批 → 审批模块；运行日志 → 日志模块）。 */
    fun scrollToSection(section: ConsoleSection) {
        val target = moduleHeaders[section.module] ?: return
        root.post { root.scrollTo(0, target.top) }
    }

    fun setLevel(level: Int) {
        val clamped = level.coerceIn(ConsoleSnapshot.MIN_LEVEL, ConsoleSnapshot.MAX_LEVEL)
        if (clamped == freedomLevel) return
        freedomLevel = clamped
        prefs.edit().putInt(KEY_LEVEL, clamped).apply()
        refreshLevelChips()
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
        updateStatusChip()
        val current = snapshot
        modulesContainer.removeAllViews()
        moduleHeaders.clear()

        // V5 控制页对齐 iOS 控制页结构：服务连接与运行概览 + 控制模块入口列表（常驻）
        modulesContainer.addView(buildServiceOverviewCard(current))
        modulesContainer.addView(buildControlModulesList(current))

        if (current == null) {
            // 大脑未建好 / 读库失败时保持提示，不渲染空任务模块。
            if (loading) modulesContainer.addView(note("大脑加载中，控制台暂不可读。"))
            if (loadError) modulesContainer.addView(note("读取持久任务库失败；详见运行事件/日志。"))
            return
        }

        val visible = ConsoleSnapshot.visibleModules(freedomLevel, hiddenModules)
        visible.forEach { module ->
            if (module == ConsoleModule.OVERVIEW) {
                modulesContainer.addView(buildOverviewPanel(current))
            } else {
                modulesContainer.addView(moduleSection(module, current))
            }
        }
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
                    UiKit.text(context, module.title, 11f, R.color.accent).apply {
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

    private fun buildServiceOverviewCard(snapshot: Snapshot?): View {
        val card = UiKit.vertical(context).apply {
            setBackgroundResource(R.drawable.bg_card)
            setPadding(dp(14), dp(12), dp(14), dp(12))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(10) }
        }
        val topRow = UiKit.horizontal(context)
        val titleGroup = UiKit.vertical(context).apply {
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        titleGroup.addView(UiKit.text(context, "服务连接与运行概览", 11f, R.color.text_secondary, bold = true))
        titleGroup.addView(UiKit.text(context, platformRoot().ifBlank { "未配置" }, 14f, R.color.text_primary, bold = true).apply {
            setPadding(0, dp(2), 0, 0)
        })
        topRow.addView(titleGroup)

        // 差异 6（B1）与 D 类文案（B4）的合并口径：概览卡按钮随 Token
        // 真实状态切换——有快照时以快照的 mcpTokenConfigured 为准
        // （快照由真实凭证状态构建），加载中（快照为空）时读实时
        // hasPlatformToken。两路同源，不会互相矛盾。
        val btnManage = UiKit.text(
            context,
            connectionActionLabel(snapshot?.mcpTokenConfigured ?: hasPlatformToken()),
            11f, R.color.accent, bold = true,
        ).apply {
            setBackgroundResource(R.drawable.bg_chip_accent)
            setPadding(dp(10), dp(5), dp(10), dp(5))
            setOnClickListener { onOpenConnections() }
        }
        topRow.addView(btnManage)
        card.addView(topRow)

        val divider = View(context).apply {
            setBackgroundColor(UiKit.color(context, R.color.divider))
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(1)).apply {
                topMargin = dp(8)
                bottomMargin = dp(8)
            }
        }
        card.addView(divider)

        val statsRow = UiKit.horizontal(context)
        fun stat(label: String, value: String): View {
            val col = UiKit.vertical(context).apply {
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
            col.addView(UiKit.text(context, label, 10f, R.color.text_tertiary))
            col.addView(UiKit.text(context, value, 13f, R.color.text_primary, bold = true).apply {
                setPadding(0, dp(2), 0, 0)
            })
            return col
        }
        statsRow.addView(stat("已登记 Agent", snapshot?.let { "${it.memberAgentCount}" } ?: "-"))
        statsRow.addView(stat("执行中任务", snapshot?.let { "${it.activeTasks.size}" } ?: "-"))
        statsRow.addView(stat("排队/待审", snapshot?.let { "${it.queuedTasks.size}" } ?: "-"))
        statsRow.addView(stat("待决审批", snapshot?.let { if (it.pendingApproval != null) "1" else "0" } ?: "-"))
        card.addView(statsRow)

        return card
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

        val devicesBadge = if (snapshot != null) "${snapshot.devices.size} 台设备" else "设备"
        val agentsBadge = if (snapshot != null) "${snapshot.memberAgentCount} 个 Agent" else "Agent"
        val modelsBadge = modelsCount().let { if (it > 0) "$it 个模型" else "模型" }
        val pendingCount = if (snapshot?.pendingApproval != null) 1 else 0
        val tasksBadge = when {
            snapshot == null -> "任务"
            pendingCount > 0 -> "$pendingCount 待审批"
            else -> "队列 ${snapshot.queuedTasks.size}"
        }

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
            snapshot == null -> "MCP"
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
        val webhook = webhookEntryPresentation()
        container.addView(controlCard(
            title = "Webhook",
            subtitle = "配置 Webhook、定时巡检、触发器与自主执行护栏",
            iconRes = R.drawable.ic_clock,
            badge = webhook.badge,
            isTodo = webhook.todo,
            onClick = { onToast(webhook.message) },
        ))
        container.addView(controlCard(
            title = "任务",
            subtitle = "查看排队任务、调整优先级与批准敏感写入操作",
            iconRes = R.drawable.ic_approval,
            badge = tasksBadge,
            isTodo = false,
            onClick = { onOpenTasks() },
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
            subtitle = "查看模型调用消耗与任务预算策略",
            iconRes = R.drawable.ic_settings,
            badge = "本机记录",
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
        row.addView(UiKit.text(context, taskStateLabel(task.state), 11f, R.color.text_secondary))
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
            UiKit.text(context, if (module in collapsedModules) "展开" else "折叠", 11f, R.color.accent).apply {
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
                ConsoleModule.SUPERVISION -> renderSupervision(section, snapshot)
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
                "任务：进行中 ${snapshot.activeTasks.size} · 等待 ${snapshot.queuedTasks.size} · " +
                    "已完成 ${snapshot.completedCount} · 失败 ${snapshot.failedCount} · " +
                    "已停止 ${snapshot.cancelledCount}",
                12f,
                R.color.text_primary,
            ).apply { setPadding(0, dp(8), 0, 0) },
        )
        section.addView(
            UiKit.text(
                context,
                "设备 ${snapshot.devices.size} 台 · Agent ${snapshot.agents.size} 个（含本机 App） · " +
                    "模型 ${modelsCount()} 个 · " +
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
        UiKit.text(context, "▸ $path", 12f, R.color.accent, mono = true).apply {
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

    /** S3 只读监督：平台 supervision_snapshot 的呈现页（数据由 MainActivity 组装，本控制器不发请求）。 */
    private fun renderSupervision(section: LinearLayout, snapshot: Snapshot) {
        when (val state = snapshot.supervision) {
            ConsoleSnapshot.SupervisionConsoleState.NotLoaded ->
                section.addView(noteText("平台未配置，暂无监督数据。"))
            is ConsoleSnapshot.SupervisionConsoleState.Failed ->
                section.addView(noteText("监督数据读取失败：${state.message}"))
            is ConsoleSnapshot.SupervisionConsoleState.Loaded ->
                renderSupervisionPage(section, state.page)
        }
    }

    private fun renderSupervisionPage(section: LinearLayout, page: SupervisionPageModel) {
        if (page.authUnknown) {
            section.addView(noteText("授权状态未知：服务端未明确返回授权标记，不展示快照数据。"))
            return
        }
        if (page.unauthorized) {
            section.addView(noteText("无权查看该项目的监督数据。"))
            return
        }
        if (page.tasks.isEmpty() && page.instances.isEmpty() && page.quotas.isEmpty()) {
            section.addView(noteText("暂无监督数据。"))
            return
        }
        if (page.tasks.isNotEmpty()) {
            section.addView(supervisionSubHeader("任务"))
            page.tasks.forEach { row ->
                val line = buildString {
                    append(row.stateLabel)
                    if (row.ownerLine.isNotBlank()) append(" · ").append(row.ownerLine)
                    if (row.reworkPending) append(" · 待返工")
                    if (row.leaseText.isNotBlank()) append(" · ").append(row.leaseText)
                    if (row.stuckReason.isNotBlank()) append("\n").append(row.stuckReason)
                }
                section.addView(supervisionBody(line))
            }
        }
        if (page.instances.isNotEmpty()) {
            section.addView(supervisionSubHeader("席位实例"))
            page.instances.forEach { row ->
                val name = row.alias?.takeIf { it.isNotBlank() } ?: row.agentId
                val line = buildString {
                    append(name).append(" · ").append(row.state).append(" · ").append(row.ageText)
                    if (row.stale) append(" · 已失联")
                }
                section.addView(supervisionBody(line))
            }
        }
        if (page.claimLines.isNotEmpty()) {
            section.addView(supervisionSubHeader("认领"))
            page.claimLines.forEach { section.addView(supervisionBody(it)) }
        }
        if (page.quotas.isNotEmpty()) {
            section.addView(supervisionSubHeader("额度"))
            page.quotas.forEach { row ->
                section.addView(supervisionBody("${row.agentId} · ${row.label}"))
            }
        }
    }

    private fun supervisionSubHeader(text: String): TextView =
        UiKit.text(context, text, 12f, R.color.text_primary, bold = true).apply {
            setPadding(0, dp(8), 0, dp(2))
        }

    private fun supervisionBody(text: String): TextView =
        UiKit.text(context, text, 12f, R.color.text_primary).apply {
            setPadding(0, dp(2), 0, dp(2))
        }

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
            val detailToggle = UiKit.text(context, "查看连接诊断", 10f, R.color.accent).apply {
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
                val detailsToggle = UiKit.text(context, "查看网络诊断", 10f, R.color.accent).apply {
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

    private fun levelChip(level: Int): TextView =
        UiKit.text(
            context,
            "$level ${ConsoleSnapshot.levelName(level)}",
            12f,
            R.color.text_primary,
            bold = true,
        ).apply {
            setBackgroundResource(R.drawable.bg_chip)
            setPadding(dp(10), dp(6), dp(10), dp(6))
            setOnClickListener { setLevel(level) }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { rightMargin = dp(6) }
        }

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

    private fun refreshLevelChips() {
        levelChips.forEachIndexed { index, chip ->
            val level = index + ConsoleSnapshot.MIN_LEVEL
            chip.setBackgroundResource(
                if (level == freedomLevel) R.drawable.bg_chip_accent else R.drawable.bg_chip,
            )
        }
    }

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

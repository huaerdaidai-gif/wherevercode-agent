package wherevercode.agent.ui

import android.content.Context
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import wherevercode.agent.R

/**
 * 设置首页（照片批 F，与 iOS 设置页 AccountSettingsView 同构）：
 * 用户卡 + 分节菜单行，点一行进对应分节（旧长表单的对应块，
 * 内容一字不动，见 [SettingsSections]）或跳到独立页。
 * A14：与 iOS 设置页同行同序补齐备份与恢复、Webhook 唤醒与
 * 自动触发、语音与多模态、消息与通知、长期记忆、项目上下文
 * 规则、Agent 偏好与技能。有真实落点的行（Webhook 控制台页、
 * 语音听写、消息中心）给箭头可进入；没有真实功能的行标
 * 「待开发」徽标且不留可进入箭头，点开只给诚实提示。
 *
 * 本控制器只管首页这一屏的呈现与点击路由，不读任何 store；
 * 平台状态文案由调用方以 [platformStatus] 现取传入。
 */
class SettingsHomeController(
    private val context: Context,
    private val onBack: () -> Unit,
    private val onOpenSection: (SettingsSections.Section) -> Unit,
    private val onOpenScreen: (String) -> Unit,
    private val onCycleTheme: () -> Unit,
    private val onTodo: (String) -> Unit,
    private val platformStatus: () -> String,
    private val platformAddress: () -> String = { "" },
    /** 用户卡昵称（个人资料里保存的值，现取；未保存时回落默认名）。 */
    private val profileName: () -> String = { "WhereverCode 用户" },
) {
    val root: LinearLayout = UiKit.vertical(context).apply {
        tag = SettingsSections.HOME_TAG
        setPadding(dp(16), dp(8), dp(16), dp(20))
        visibility = View.GONE
    }

    private val statusText: TextView =
        UiKit.text(context, "", 12f, R.color.text_secondary)

    private val userNameText: TextView =
        UiKit.text(context, "WhereverCode 用户", 14f, R.color.text_primary, bold = true)

    private val addressText = UiKit.text(context, "", 14f, R.color.text_primary)
    private val addressState = UiKit.text(context, "", 14f, R.color.text_primary)

    /** 自由度与控制页同一存储（console_prefs / freedom_level，默认 3 标准）。 */
    private val consolePrefs = context.getSharedPreferences("console_prefs", Context.MODE_PRIVATE)
    private var freedomLevel: Int = consolePrefs.getInt("freedom_level", ConsoleSnapshot.DEFAULT_LEVEL)
        .coerceIn(ConsoleSnapshot.MIN_LEVEL, ConsoleSnapshot.MAX_LEVEL)
    private val freedomNote = UiKit.text(context, "", 12f, R.color.text_secondary)
    private val freedomChips: List<TextView> = (ConsoleSnapshot.MIN_LEVEL..ConsoleSnapshot.MAX_LEVEL)
        .map { level -> freedomChip(level) }

    private sealed interface Dest {
        data class Section(val section: SettingsSections.Section) : Dest
        data class Screen(val entryId: String) : Dest
        /** 待开发行：message 逐行写清尚未开发什么、不会发生什么，不伪装可用。 */
        data class Todo(val title: String, val message: String) : Dest
        object Theme : Dest
    }

    private data class Row(val title: String, val dest: Dest)

    private data class SectionGroup(val title: String?, val rows: List<Row>)

    private val groups: List<SectionGroup> = listOf(
        SectionGroup(
            "平台连接",
            emptyList(),
        ),
        SectionGroup(
            "账户",
            listOf(
                Row("个人资料", Dest.Screen("settings_profile")),
                Row("连接管理", Dest.Section(SettingsSections.Section.CONNECTIONS)),
                Row("席位池（小号池）", Dest.Screen("seat_pool")),
                Row("仓库授权", Dest.Section(SettingsSections.Section.REPOS)),
                Row("隐私与安全", Dest.Screen("settings_privacy")),
                Row("跨端同步", Dest.Section(SettingsSections.Section.HAND)),
                Row(
                    "备份与恢复",
                    Dest.Todo(
                        "备份与恢复",
                        "【待开发】备份与恢复尚未开发：当前不会备份或恢复任何数据，请勿依赖此入口保存资料。",
                    ),
                ),
                Row("用量与预算", Dest.Screen("settings_usage")),
            ),
        ),
        SectionGroup(
            "应用",
            listOf(
                Row("模型配置", Dest.Screen(DrawerController.ID_MODELS)),
                Row("平台连接与令牌签发", Dest.Section(SettingsSections.Section.TOKEN)),
                Row("插件与工具", Dest.Screen(DrawerController.ID_MCP_PLUGINS)),
                Row("Webhook 唤醒与自动触发", Dest.Screen("settings_webhook")),
                Row("语音与多模态", Dest.Screen("settings_voice")),
                Row("消息与通知", Dest.Screen("notifications")),
                Row(
                    "长期记忆",
                    Dest.Todo(
                        "长期记忆",
                        "【待开发】长期记忆尚未开发：当前不会在此保存或读取长期记忆。",
                    ),
                ),
                Row(
                    "项目上下文规则",
                    Dest.Todo(
                        "项目上下文规则",
                        "【待开发】项目上下文规则尚未开发：当前不会在此设置任何规则，也不会对项目生效。",
                    ),
                ),
                Row("工作区", Dest.Section(SettingsSections.Section.WORKSPACE)),
                Row(
                    "Agent 偏好与技能",
                    Dest.Todo(
                        "Agent 偏好与技能",
                        "【待开发】Agent 偏好与技能尚未开发：当前不会在此保存偏好，也不会启用任何技能。",
                    ),
                ),
                Row("切换深色模式", Dest.Theme),
                Row("首次使用指南", Dest.Screen(DrawerController.ID_HELP)),
                Row("自主度", Dest.Section(SettingsSections.Section.AUTONOMY)),
                // 大脑是已砍下放一边的分节：入口留在应用节最末（角落），
                // 分节内容与文案一字不动。
                Row("大脑", Dest.Section(SettingsSections.Section.BRAIN)),
            ),
        ),
        SectionGroup(
            null,
            listOf(
                Row("开发者选项", Dest.Section(SettingsSections.Section.DEV)),
                Row("关于", Dest.Section(SettingsSections.Section.ABOUT)),
            ),
        ),
    )

    init {
        val header = UiKit.horizontal(context).apply { gravity = Gravity.CENTER_VERTICAL }
        header.addView(UiKit.text(context, "设置", 20f, R.color.text_primary, bold = true),
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        header.addView(UiKit.text(context, "完成", 16f, R.color.text_primary).apply {
            setPadding(dp(12), dp(8), dp(4), dp(8))
            setOnClickListener { onBack() }
        })
        root.addView(header)

        val card = UiKit.vertical(context).apply {
            setBackgroundResource(R.drawable.bg_card)
            setPadding(dp(14), dp(12), dp(14), dp(12))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(12); bottomMargin = dp(4) }
        }
        card.addView(userNameText)
        card.addView(UiKit.text(context, "本地优先 · 无需强制登录即可使用本地对话与项目工作区", 12f, R.color.text_secondary))
        root.addView(card)

        // 自由度（设置页第一组，原在控制页页头，2026-12-09 挪来）：
        // 档位只改变控制页呈现与引导，不删除功能，也不自动授予执行权限。
        root.addView(
            UiKit.text(context, "自由度", 12f, R.color.text_secondary, bold = true).apply {
                setPadding(0, dp(14), 0, dp(6))
            },
        )
        val freedomCard = UiKit.vertical(context).apply {
            setBackgroundResource(R.drawable.bg_card)
            setPadding(dp(14), dp(12), dp(14), dp(12))
        }
        val freedomRow = UiKit.horizontal(context)
        freedomChips.forEach { freedomRow.addView(it) }
        freedomCard.addView(freedomRow)
        freedomNote.setPadding(0, dp(8), 0, 0)
        freedomCard.addView(freedomNote)
        root.addView(freedomCard)
        refreshFreedomChips()

        groups.forEach { group ->
            group.title?.let { title ->
                root.addView(
                    UiKit.text(context, title, 12f, R.color.text_secondary, bold = true).apply {
                        setPadding(0, dp(14), 0, dp(6))
                    },
                )
            }
            val cardRows = UiKit.vertical(context).apply {
                setBackgroundResource(R.drawable.bg_card)
                setPadding(dp(14), dp(4), dp(14), dp(4))
                if (group.title == null) {
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                    ).apply { topMargin = dp(14) }
                }
            }
            if (group.title == "平台连接") {
                cardRows.addView(addressText)
                cardRows.addView(addressState)
                cardRows.addView(statusText)
            }
            group.rows.forEach { row -> cardRows.addView(rowView(row)) }
            root.addView(cardRows)
        }
        // 注意：这里不调 render()。platformStatus() 会读 Keystore 凭证，
        // 而 MainActivity 启动期（inflateScreens）Robolectric 下 AndroidKeyStore
        // 尚不可用——构造时现取会让 10 个与设置无关的启动测试在 create() 里
        // 同错 KeyStoreException。状态只在进设置首页时由 showSettingsHome()
        // 经 render() 现取，首页根布局初始即 GONE，用户看不到空文案。
    }

    /** 每次进首页时刷新平台状态文案（现取，不缓存）。 */
    fun render() {
        freedomLevel = consolePrefs.getInt("freedom_level", ConsoleSnapshot.DEFAULT_LEVEL)
            .coerceIn(ConsoleSnapshot.MIN_LEVEL, ConsoleSnapshot.MAX_LEVEL)
        refreshFreedomChips()
        userNameText.text = profileName()
        val address = platformAddress()
        addressText.text = "平台地址　" + address.ifBlank { "未配置" }
        addressState.text = "地址状态　" + if (address.isBlank()) "未配置" else "已配置"
        statusText.text = platformStatus()
    }

    private fun freedomChip(level: Int): TextView =
        UiKit.text(
            context,
            "$level ${ConsoleSnapshot.levelName(level)}",
            12f,
            R.color.text_primary,
            bold = true,
        ).apply {
            setBackgroundResource(R.drawable.bg_chip)
            setPadding(dp(10), dp(6), dp(10), dp(6))
            setOnClickListener {
                freedomLevel = level
                consolePrefs.edit().putInt("freedom_level", level).apply()
                refreshFreedomChips()
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { rightMargin = dp(6) }
        }

    private fun refreshFreedomChips() {
        freedomChips.forEachIndexed { index, chip ->
            val level = index + ConsoleSnapshot.MIN_LEVEL
            chip.setBackgroundResource(
                if (level == freedomLevel) R.drawable.bg_chip_accent else R.drawable.bg_chip,
            )
        }
        freedomNote.text = when (freedomLevel) {
            1 -> "只看总览、待审批与产物"
            2 -> "加上任务列表"
            4 -> "加上执行日志"
            5 -> "执行日志称 Matrix 实时事件流并自动刷新"
            else -> "加上设备与 Agent"
        }
    }

    private fun rowView(row: Row): LinearLayout {
        val line = UiKit.horizontal(context).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(11), 0, dp(11))
            setOnClickListener {
                when (val dest = row.dest) {
                    is Dest.Section -> onOpenSection(dest.section)
                    is Dest.Screen -> onOpenScreen(dest.entryId)
                    is Dest.Todo -> onTodo(dest.message)
                    Dest.Theme -> onCycleTheme()
                }
            }
        }
        line.addView(
            UiKit.text(context, row.title, 14f, R.color.text_primary),
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f),
        )
        if (row.dest is Dest.Todo) {
            // 未实现入口：标「待开发」且不留可进入箭头误导（A14）。
            line.addView(UiKit.text(context, "待开发", 12f, R.color.text_tertiary))
        } else {
            line.addView(UiKit.text(context, "›", 16f, R.color.text_tertiary))
        }
        return line
    }

    private fun dp(value: Int): Int = (value * context.resources.displayMetrics.density).toInt()
}

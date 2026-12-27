// 09165bfa round3: 项目上下文/Agent偏好仅保存明标，长期记忆为本机手动备忘录。
package wherevercode.agent.ui

import android.content.Context
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import wherevercode.agent.R

/**
 * 设置页三个信息屏（控制对齐批五，2026-11-27）：个人资料 / 隐私与安全 /
 * 用量。与 iOS 设置页同构（ProfileEditScreen / PrivacyAndSecurityScreen /
 * 控制台 usage 子页）：
 *
 * - 个人资料：昵称/邮箱表单＋「工作模式」两行；读写由调用方经回调
 *   持久化，本控制器不直接碰存储。
 * - 隐私与安全：三段说明，文案与 iOS 逐字同。
 * - 用量：分节「Token 用量与成本统计」——已记录模型调用事件数＝引擎
 *   事件里 kind=turn_done 的条数（每条对应一轮已完成的模型对话，与
 *   iOS 统计 USAGE 事件同口径）；本机引擎不记录 Token 数与费用，
 *   明说不给数字，绝不编造。数据由调用方现取传入，本控制器不读
 *   任何 store。
 */
private object InfoScreenChrome {

    fun dp(context: Context, value: Int): Int = UiKit.dp(context, value)

    fun scrollRoot(context: Context): ScrollView = ScrollView(context).apply {
        visibility = View.GONE
        isFillViewport = true
        setBackgroundColor(UiKit.color(context, R.color.bg))
    }

    fun content(context: Context): LinearLayout = UiKit.vertical(context).apply {
        setPadding(dp(context, 16), dp(context, 8), dp(context, 16), dp(context, 20))
    }

    fun header(context: Context, title: String, onBack: () -> Unit): View {
        val row = UiKit.horizontal(context).apply { gravity = Gravity.CENTER_VERTICAL }
        row.addView(
            UiKit.text(context, "‹ 返回", 14f, R.color.accent, bold = true).apply {
                setPadding(0, dp(context, 8), dp(context, 12), dp(context, 8))
                setOnClickListener { onBack() }
            },
        )
        row.addView(UiKit.text(context, title, 18f, R.color.text_primary, bold = true))
        return row
    }

    fun sectionLabel(context: Context, text: String): TextView =
        UiKit.text(context, text, 12f, R.color.text_secondary, bold = true).apply {
            setPadding(0, dp(context, 14), 0, dp(context, 6))
        }

    fun card(context: Context): LinearLayout = UiKit.vertical(context).apply {
        setBackgroundResource(R.drawable.bg_card)
        setPadding(dp(context, 14), dp(context, 10), dp(context, 14), dp(context, 10))
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT,
        )
    }

    /** 左标签右值一行（与 iOS LabeledContent 同形）。 */
    fun labeledRow(context: Context, label: String, value: String): View {
        val row = UiKit.horizontal(context).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(context, 6), 0, dp(context, 6))
        }
        row.addView(
            UiKit.text(context, label, 13f, R.color.text_primary),
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f),
        )
        row.addView(UiKit.text(context, value, 13f, R.color.text_secondary))
        return row
    }

    /** 长统计值单独换行，避免窄屏上右侧内容挤压或覆盖标签。 */
    fun multilineLabeledRow(context: Context, label: String, value: String): View {
        // ScrollView 下的 wrap-content 子视图可能拿到不受限的宽度；为窄屏内容区
        // 和卡片留出更充足的边距，避免长统计值仍被测成一行。
        val valueMaxWidth = (context.resources.displayMetrics.widthPixels - dp(context, 120))
            .coerceAtLeast(dp(context, 180))
        val valueView = UiKit.text(context, value, 12f, R.color.text_secondary).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            )
            maxWidth = valueMaxWidth
            setPadding(0, dp(context, 2), 0, 0)
            isSingleLine = false
            setHorizontallyScrolling(false)
        }
        val segments = value.split(" · ")
        val limitSegmentsPerLine = valueMaxWidth <= dp(context, 260)
        var lineWidth = 0f
        var segmentsOnLine = 0
        valueView.text = buildString {
            segments.forEachIndexed { index, segment ->
                val separator = if (index == 0) "" else " · "
                val segmentWidth = valueView.paint.measureText(separator + segment)
                val exceedsWidth = lineWidth + segmentWidth > valueMaxWidth
                val exceedsNarrowLineLimit = limitSegmentsPerLine && segmentsOnLine >= 2
                if (index > 0 && (exceedsWidth || exceedsNarrowLineLimit)) {
                    append("\n· ")
                    append(segment)
                    lineWidth = valueView.paint.measureText("· $segment")
                    segmentsOnLine = 1
                } else {
                    append(separator)
                    append(segment)
                    lineWidth += segmentWidth
                    segmentsOnLine += 1
                }
            }
        }
        return UiKit.vertical(context).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            )
            setPadding(0, dp(context, 6), 0, dp(context, 6))
            addView(UiKit.text(context, label, 13f, R.color.text_primary))
            addView(valueView)
        }
    }

    fun bodyText(context: Context, text: String): TextView =
        UiKit.text(context, text, 12f, R.color.text_secondary).apply {
            setPadding(0, dp(context, 4), 0, dp(context, 4))
        }

    fun detailText(context: Context, text: String): TextView =
        UiKit.text(context, text, 11f, R.color.text_secondary).apply {
            setPadding(0, dp(context, 2), 0, 0)
        }
}

/** 个人资料（与 iOS ProfileEditScreen 同构）。 */
class ProfileScreenController(
    private val context: Context,
    private val onBack: () -> Unit,
    private val initial: () -> Pair<String, String>,
    private val onSave: (String, String) -> Unit,
) {
    val root: ScrollView = InfoScreenChrome.scrollRoot(context)

    private val nicknameInput: EditText = EditText(context).apply {
        hint = "昵称（如 WhereverCode 用户）"
        inputType = InputType.TYPE_CLASS_TEXT
        setSingleLine(true)
    }

    private val emailInput: EditText = EditText(context).apply {
        hint = "邮箱（如 user@wherevercode.local）"
        inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS
        setSingleLine(true)
    }

    init {
        val content = InfoScreenChrome.content(context)
        content.addView(InfoScreenChrome.header(context, "个人资料", onBack))
        content.addView(InfoScreenChrome.sectionLabel(context, "基本信息"))
        val formCard = InfoScreenChrome.card(context)
        formCard.addView(nicknameInput)
        formCard.addView(emailInput)
        content.addView(formCard)
        content.addView(InfoScreenChrome.sectionLabel(context, "工作模式"))
        val modeCard = InfoScreenChrome.card(context)
        modeCard.addView(InfoScreenChrome.labeledRow(context, "默认模式", "本地优先"))
        modeCard.addView(InfoScreenChrome.labeledRow(context, "凭证存储", "仅保存在本设备安全区域"))
        content.addView(modeCard)
        content.addView(
            UiKit.text(context, "保存", 13f, R.color.accent, bold = true).apply {
                setBackgroundResource(R.drawable.bg_chip_accent)
                setPadding(
                    InfoScreenChrome.dp(context, 16), InfoScreenChrome.dp(context, 9),
                    InfoScreenChrome.dp(context, 16), InfoScreenChrome.dp(context, 9),
                )
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { topMargin = InfoScreenChrome.dp(context, 16) }
                setOnClickListener {
                    onSave(
                        nicknameInput.text.toString().trim(),
                        emailInput.text.toString().trim(),
                    )
                }
            },
        )
        root.addView(content)
    }

    /** 每次打开时回填已保存值（现取，不缓存）。 */
    fun refresh() {
        val (nickname, email) = initial()
        nicknameInput.setText(nickname)
        emailInput.setText(email)
    }
}

/** 隐私与安全（三段说明与 iOS PrivacyAndSecurityScreen 逐字同）。 */
class PrivacyScreenController(
    private val context: Context,
    private val onBack: () -> Unit,
) {
    val root: ScrollView = InfoScreenChrome.scrollRoot(context)

    init {
        val content = InfoScreenChrome.content(context)
        content.addView(InfoScreenChrome.header(context, "隐私与安全", onBack))
        val sections = listOf(
            "凭证安全保护" to
                "所有模型 API Key 与平台令牌均仅保存在本机系统安全存储中，不会随云端备份自动外泄，也不会写入对话记录。",
            "加密传输保护" to
                "应用默认要求使用加密的 HTTPS 连接，防止凭证与代码在网络传输中被窃听。",
            "敏感信息自动屏蔽" to
                "界面与日志若检测到密钥或访问令牌格式的字符串，将在展示前自动隐藏。",
        )
        sections.forEach { (title, body) ->
            content.addView(InfoScreenChrome.sectionLabel(context, title))
            val card = InfoScreenChrome.card(context)
            card.addView(InfoScreenChrome.bodyText(context, body))
            content.addView(card)
        }
        root.addView(content)
    }
}

/** 用量（与 iOS 控制台 usage 子页同节名同口径，内容只用本机真实计数）。 */
class UsageScreenController(
    private val context: Context,
    private val onBack: () -> Unit,
) {
    data class UsageData(
        val available: Boolean,
        val modelCallCount: Int,
        val modelCallDetails: List<String>,
        val totalEvents: Int,
        val kindCounts: List<Pair<String, Int>>,
        val taskCountsLine: String,
    )

    val root: ScrollView = InfoScreenChrome.scrollRoot(context)

    private val container: LinearLayout = InfoScreenChrome.content(context)

    init {
        container.addView(InfoScreenChrome.header(context, "用量", onBack))
        root.addView(container)
    }

    fun renderLoading() {
        rebuild { container.addView(InfoScreenChrome.bodyText(context, "正在读取本机记录…")) }
    }

    fun render(data: UsageData) {
        rebuild {
            container.addView(InfoScreenChrome.sectionLabel(context, "Token 用量与成本统计"))
            val usageCard = InfoScreenChrome.card(context)
            if (!data.available) {
                usageCard.addView(InfoScreenChrome.bodyText(context, "大脑还在加载，用量暂不可读。"))
            } else {
                usageCard.addView(
                    InfoScreenChrome.labeledRow(context, "已记录模型调用事件数", "${data.modelCallCount}"),
                )
                usageCard.addView(
                    InfoScreenChrome.bodyText(
                        context,
                        "每条对应一轮已完成的模型对话（引擎事件 turn_done）。本机引擎不记录 Token 数与费用，这里不给出 Token/成本数字。",
                    ),
                )
                if (data.modelCallDetails.isEmpty()) {
                    usageCard.addView(InfoScreenChrome.bodyText(context, "暂无已完成的模型对话记录。"))
                } else {
                    data.modelCallDetails.forEach { detail ->
                        usageCard.addView(InfoScreenChrome.detailText(context, detail))
                    }
                }
            }
            container.addView(usageCard)
            container.addView(InfoScreenChrome.sectionLabel(context, "任务与运行事件"))
            val taskCard = InfoScreenChrome.card(context)
            if (!data.available) {
                taskCard.addView(InfoScreenChrome.bodyText(context, "暂无数据。"))
            } else {
                taskCard.addView(InfoScreenChrome.multilineLabeledRow(context, "任务计数", data.taskCountsLine))
                taskCard.addView(
                    InfoScreenChrome.labeledRow(context, "已记录运行事件", "${data.totalEvents} 条"),
                )
                data.kindCounts.forEach { (kind, count) ->
                    taskCard.addView(InfoScreenChrome.detailText(context, "$kind · $count 条"))
                }
            }
            container.addView(taskCard)
        }
    }

    private fun rebuild(fill: () -> Unit) {
        // 保留页头（第一个子级），其余重建。
        while (container.childCount > 1) container.removeViewAt(1)
        fill()
        root.scrollTo(0, 0)
    }
}
/** 设置备份纯逻辑（与 iOS SettingsBackup 同口径）：严格 JSON，白名单键+字符串值，
 * 未知键/错型/尾随内容/空对象一律拒绝；自主度与长期记忆不进备份。 */
object SettingsBackupCodec {
    val WHITELIST = listOf("project_context_rules", "agent_preferences", "hand_auto_sync")
    fun export(values: Map<String, String>): String {
        val obj = org.json.JSONObject()
        for (k in WHITELIST) obj.put(k, values[k] ?: "")
        return obj.toString()
    }
    /** 严格解析：非法/未知键/非字符串（hand_auto_sync 兼容布尔）返回 null。 */
    fun parse(json: String): Map<String, String>? {
        // org.json 对尾随逗号宽容，严格 JSON 先拒字符串外的 ",}"/",]"。
        var inString = false
        var escaped = false
        var prevNonSpace = ' '
        var i = 0
        while (i < json.length) {
            val ch = json[i]
            if (inString) {
                if (escaped) escaped = false
                else if (ch == '\\') escaped = true
                else if (ch == '"') { inString = false; prevNonSpace = ch }
                i++
            } else if (ch == '"') { inString = true; prevNonSpace = ch; i++ }
            else if (ch.isLetter()) {
                // 字符串外字母只许完整 true/false/null，残缺字面量拒。
                val lit = listOf("true", "false", "null")
                    .firstOrNull { json.startsWith(it, i) } ?: return null
                val end = i + lit.length
                if (end < json.length &&
                    (json[end].isLetterOrDigit() || json[end] == '_')) return null
                prevNonSpace = lit.last(); i = end
            } else if (!ch.isWhitespace()) {
                if ((ch == '}' || ch == ']') && prevNonSpace == ',') return null
                if (ch !in "{}[],:-+.eE0123456789") return null
                prevNonSpace = ch; i++
            } else i++
        }
        return try {
            val tokener = org.json.JSONTokener(json.trim())
            val value = tokener.nextValue()
            if (tokener.more()) return null
            val obj = value as? org.json.JSONObject ?: return null
            if (obj.length() == 0) return null
            val out = mutableMapOf<String, String>()
            val keys = obj.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                if (k !in WHITELIST) return null
                val v = obj.get(k)
                out[k] = when {
                    v is String -> v
                    k == "hand_auto_sync" && v is Boolean -> v.toString()
                    else -> return null
                }
            }
            out
        } catch (e: Exception) {
            null
        }
    }
}

/** 通用文本设置屏（项目上下文规则 / Agent 偏好与技能，与 iOS 同名同保存口径）。 */
class SettingsTextScreenController(
    private val context: Context,
    private val title: String,
    private val hint: String,
    private val onBack: () -> Unit,
    private val initial: () -> String,
    private val onSave: (String) -> Unit,
) {
    val root: ScrollView = InfoScreenChrome.scrollRoot(context)
    private val input = EditText(context).apply {
        hint = this@SettingsTextScreenController.hint
        minLines = 4
    }
    private val status = InfoScreenChrome.bodyText(context, "")
    init {
        val content = InfoScreenChrome.content(context)
        content.addView(InfoScreenChrome.header(context, title, onBack))
        content.addView(InfoScreenChrome.sectionLabel(context, title))
        val card = InfoScreenChrome.card(context)
        card.addView(InfoScreenChrome.bodyText(context, "$title（本机持久保存，纳入设置备份；仅保存，不影响 Agent/项目执行）："))
        card.addView(input)
        card.addView(status)
        content.addView(card)
        content.addView(UiKit.text(context, "保存", 13f, R.color.accent, bold = true).apply {
            setBackgroundResource(R.drawable.bg_chip_accent)
            setPadding(InfoScreenChrome.dp(context, 16), InfoScreenChrome.dp(context, 9),
                InfoScreenChrome.dp(context, 16), InfoScreenChrome.dp(context, 9))
            setOnClickListener {
                onSave(input.text.toString())
                status.text = if (input.text.isEmpty()) "尚未填写。" else "已保存 ${input.text.length} 字，重启保留。"
            }
        })
        root.addView(content)
    }
    fun refresh() {
        input.setText(initial())
        status.text = if (input.text.isEmpty()) "尚未填写。" else "已保存 ${input.text.length} 字，重启保留。"
    }
}

/** 长期记忆屏（与 iOS memory 同口径：本机新增/列表）。 */
class SettingsMemoryScreenController(
    private val context: Context,
    private val onBack: () -> Unit,
    private val entries: () -> List<String>,
    private val onAdd: (String) -> Unit,
) {
    val root: ScrollView = InfoScreenChrome.scrollRoot(context)
    private val container = InfoScreenChrome.content(context)
    private val input = EditText(context).apply { hint = "新增长期记忆"; setSingleLine(true) }
    init {
        container.addView(InfoScreenChrome.header(context, "长期记忆", onBack))
        root.addView(container)
    }
    fun refresh() {
        while (container.childCount > 1) container.removeViewAt(1)
        container.addView(InfoScreenChrome.sectionLabel(context, "新增长期记忆"))
        container.addView(InfoScreenChrome.bodyText(context, "本机手动备忘录：仅存本机供手动查看，Agent 不会读取或使用，不称 Agent 可用长期记忆；隐私刻意排除在设置备份之外，导出/恢复不会保留。"))
        val addCard = InfoScreenChrome.card(context)
        addCard.addView(input)
        addCard.addView(UiKit.text(context, "添加", 13f, R.color.accent, bold = true).apply {
            setOnClickListener {
                val v = input.text.toString().trim()
                if (v.isNotEmpty()) { onAdd(v); input.setText(""); refresh() }
            }
        })
        container.addView(addCard)
        val list = entries()
        container.addView(InfoScreenChrome.sectionLabel(context, "已保存记忆 (${list.size})"))
        val card = InfoScreenChrome.card(context)
        if (list.isEmpty()) card.addView(InfoScreenChrome.bodyText(context, "暂无长期记忆条目"))
        list.forEach { card.addView(InfoScreenChrome.bodyText(context, it)) }
        container.addView(card)
    }
}

/** 备份与恢复屏（与 iOS recovery 同口径：导出 JSON / 粘贴恢复白名单键）。 */
class SettingsBackupScreenController(
    private val context: Context,
    private val onBack: () -> Unit,
    private val exportJson: () -> String,
    private val onRestore: (String) -> String,
) {
    val root: ScrollView = InfoScreenChrome.scrollRoot(context)
    private val exportView = InfoScreenChrome.bodyText(context, "")
    private val restoreInput = EditText(context).apply { hint = "粘贴备份 JSON 恢复"; minLines = 3 }
    private val status = InfoScreenChrome.bodyText(context, "")
    init {
        val content = InfoScreenChrome.content(context)
        content.addView(InfoScreenChrome.header(context, "备份与恢复", onBack))
        content.addView(InfoScreenChrome.sectionLabel(context, "备份与恢复（本机设置）"))
        val card = InfoScreenChrome.card(context)
        card.addView(InfoScreenChrome.bodyText(context,
            "导出本机设置（上下文规则/Agent偏好/同步策略）为 JSON；恢复时粘贴 JSON 只写回白名单键，自主度全权开关与长期记忆不进备份（隐私刻意排除）、恢复不能开启，非法内容拒绝并报错。"))
        card.addView(exportView)
        card.addView(restoreInput)
        card.addView(status)
        card.addView(UiKit.text(context, "恢复", 13f, R.color.accent, bold = true).apply {
            setOnClickListener { status.text = onRestore(restoreInput.text.toString()); refresh() }
        })
        content.addView(card)
        root.addView(content)
    }
    fun refresh() { exportView.text = exportJson() }
}
package wherevercode.agent.ui

import android.content.Context
import android.view.View
import android.widget.ImageView
import android.widget.LinearLayout
import wherevercode.agent.R

/**
 * 单聊中间区双端对齐口径（2026-12-13，见 docs/dm-middle-fold-chip-spec-20261213.md）。
 *
 * 只管中间消息区的呈现决策，不碰顶栏、输入区、本机沙盒胶囊、任务中心
 * 独立按钮与频道：
 * - 不再出重复 working 任务卡，也不再常驻三按钮
 *   （暂停任务 / 任务中心 / 交付成果）；一条用户消息只对应一轮回复。
 * - 过程收成一行「已处理 Ns ›」折叠，点开才看步骤。
 * - 结论正文直露，状态只做行内标签；working / P0 等内部字段永不外露
 *   （未知状态宁可不显示，也不把原始字段贴给用户）。
 * - 交付成果做回复末尾文件芯片；底部小图标行只显示真支持的动作。
 *
 * 本文件是纯逻辑 + 小组件构建，供单聊页接线时调用；与 iOS
 * DmMiddlePresentation.swift 同口径，改一处必须双端同步。
 */
object DmMiddlePresentation {

    enum class BottomAction(val label: String) {
        COPY("复制"),
        FEEDBACK("反馈"),
        READ_ALOUD("朗读"),
        SHARE("分享"),
        MORE("更多"),
    }

    data class ArtifactChip(val fileName: String, val kindLabel: String)

    data class Plan(
        /** 折叠行文案；无过程步骤时为 null（不显示折叠行）。 */
        val foldLabel: String?,
        /** 状态行内标签；未知/内部状态为 null（不显示，绝不外露原值）。 */
        val statusTag: String?,
        /** 回复末尾文件芯片（已去重、保序）。 */
        val artifactChips: List<ArtifactChip>,
        /** 底部小图标行动作（只含真支持的，按固定顺序）。 */
        val bottomActions: List<BottomAction>,
        /** 中间区永不常驻三按钮。 */
        val showResidentTaskButtons: Boolean = false,
        /** 中间区永不重复出 working 任务卡。 */
        val showWorkingTaskCard: Boolean = false,
    )

    fun plan(
        elapsedSeconds: Long,
        stepCount: Int,
        rawState: String?,
        artifactFileNames: List<String>,
        supportedActions: Set<BottomAction>,
    ): Plan = Plan(
        foldLabel = foldLabel(elapsedSeconds, stepCount),
        statusTag = statusTag(rawState),
        artifactChips = artifactChips(artifactFileNames),
        bottomActions = bottomActions(supportedActions),
    )

    /** 「已处理 Ns ›」；无步骤返回 null。时长未知时只报步数，不编造秒数。 */
    fun foldLabel(elapsedSeconds: Long, stepCount: Int): String? {
        if (stepCount <= 0) return null
        if (elapsedSeconds <= 0) return "已处理 $stepCount 步 ›"
        val duration = if (elapsedSeconds < 60) {
            "${elapsedSeconds}s"
        } else {
            "${elapsedSeconds / 60}m ${elapsedSeconds % 60}s"
        }
        return "已处理 $duration ›"
    }

    /**
     * 内部状态 → 行内标签。只认已知状态；working 等内部词、优先级
     * （P0…）一律不进文案，未知状态返回 null 而不是原样外露。
     */
    fun statusTag(rawState: String?): String? =
        when (rawState?.trim()?.lowercase()) {
            "working", "running", "claimed", "in_progress", "executing" -> "进行中"
            "queued", "pending", "pending_claim" -> "排队中"
            "paused" -> "已暂停"
            "reviewing", "in_review" -> "审查中"
            "completed", "done", "approved" -> "已完成"
            "failed", "error" -> "失败"
            "cancelled", "canceled" -> "已取消"
            "empty" -> "空响应"
            "stopped" -> "已停止"
            "goal_changed" -> "已改目标"
            else -> null
        }

    /** 成果文件芯片：取文件名、去空、去重、保序，并给出粗粒度类型标签。 */
    fun artifactChips(fileNames: List<String>): List<ArtifactChip> {
        val seen = LinkedHashSet<String>()
        val chips = mutableListOf<ArtifactChip>()
        for (raw in fileNames) {
            val name = raw.trim().substringAfterLast('/').substringAfterLast('\\')
            if (name.isBlank() || !seen.add(name)) continue
            chips += ArtifactChip(name, kindLabel(name))
        }
        return chips
    }

    private fun kindLabel(fileName: String): String =
        when (fileName.substringAfterLast('.', "").lowercase()) {
            "md", "txt", "pdf", "doc", "docx" -> "文档"
            "html", "htm" -> "网页"
            "png", "jpg", "jpeg", "webp", "gif" -> "图片"
            "csv", "xls", "xlsx" -> "表格"
            "kt", "swift", "py", "js", "ts", "json" -> "代码"
            else -> "文件"
        }

    /** 底部动作固定顺序：复制 / 反馈 / 朗读 / 分享 / 更多；不支持的不显示。 */
    fun bottomActions(supported: Set<BottomAction>): List<BottomAction> =
        BottomAction.entries.filter { it in supported }

    /**
     * 从结论/成果文本里提取成果文件名（iOS 任务 result 无结构化附件字段
     * 时用；Android 有结构化 attachments 时直接传文件名列表）。
     * 只认已知扩展名，去重保序，不把普通词当文件。
     */
    fun artifactFileNamesIn(text: String?): List<String> {
        if (text.isNullOrBlank()) return emptyList()
        val pattern = Regex(
            """[\w\-./\\]+\.(?:md|txt|pdf|docx?|html?|png|jpe?g|webp|gif|csv|xlsx?|kt|swift|py|js|ts|json)""",
            RegexOption.IGNORE_CASE,
        )
        return artifactChips(pattern.findAll(text).map { it.value }.toList())
            .map { it.fileName }
    }

    /**
     * 一问一答去重：同一轮次（turnId）只保留第一张卡；同一任务
     * （taskId 非空）跨轮次也只保留第一张，避免重复 working 卡刷屏。
     */
    fun <T> dedupeTurnCards(
        items: List<T>,
        turnId: (T) -> String,
        taskId: (T) -> String?,
    ): List<T> {
        val seenTurns = HashSet<String>()
        val seenTasks = HashSet<String>()
        return items.filter { item ->
            val turn = turnId(item)
            val task = taskId(item)?.takeIf { it.isNotBlank() }
            if (turn in seenTurns) return@filter false
            if (task != null && task in seenTasks) return@filter false
            seenTurns += turn
            if (task != null) seenTasks += task
            true
        }
    }
}

/** 折叠行 View：点按切换步骤区显隐；文案来自 [DmMiddlePresentation.foldLabel]。 */
fun dmFoldRow(
    context: Context,
    label: String,
    stepsView: View,
    initiallyExpanded: Boolean = false,
    onToggle: ((Boolean) -> Unit)? = null,
): View {
    val row = UiKit.text(context, label, 12f, R.color.text_secondary).apply {
        setPadding(UiKit.dp(context, 2), UiKit.dp(context, 4), UiKit.dp(context, 2), UiKit.dp(context, 4))
        isClickable = true
        isFocusable = true
        contentDescription = "展开处理过程"
    }
    row.tag = "dm-fold-row"
    stepsView.visibility = if (initiallyExpanded) View.VISIBLE else View.GONE
    row.text = if (initiallyExpanded) label.replace('›', '⌄') else label
    row.contentDescription = if (initiallyExpanded) "收起处理过程" else "展开处理过程"
    row.setOnClickListener {
        val expand = stepsView.visibility != View.VISIBLE
        stepsView.visibility = if (expand) View.VISIBLE else View.GONE
        row.text = if (expand) label.replace('›', '⌄') else label
        row.contentDescription = if (expand) "收起处理过程" else "展开处理过程"
        onToggle?.invoke(expand)
    }
    return row
}

/** 回复末尾文件芯片行；无芯片返回 null，调用方不占位。 */
fun dmArtifactChipRow(
    context: Context,
    chips: List<DmMiddlePresentation.ArtifactChip>,
    onOpen: (String) -> Unit,
): View? {
    if (chips.isEmpty()) return null
    val row = UiKit.horizontal(context).apply {
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT,
        )
    }
    for (chip in chips) {
        val view = UiKit.text(
            context,
            "${chip.kindLabel} · ${chip.fileName}",
            11f,
            R.color.text_secondary,
        ).apply {
            setBackgroundResource(R.drawable.bg_chip)
            setPadding(
                UiKit.dp(context, 10), UiKit.dp(context, 5),
                UiKit.dp(context, 10), UiKit.dp(context, 5),
            )
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { marginEnd = UiKit.dp(context, 6) }
            isClickable = true
            isFocusable = true
            contentDescription = "打开成果文件 ${chip.fileName}"
            setOnClickListener { onOpen(chip.fileName) }
        }
        row.addView(view)
    }
    return row
}

/** 底部小图标行：双端同为小图标（与 iOS DmBottomActionRow 同序同义），
 *  文字只作无障碍标签；无动作返回 null。 */
fun dmBottomActionRow(
    context: Context,
    actions: List<DmMiddlePresentation.BottomAction>,
    onAction: (DmMiddlePresentation.BottomAction) -> Unit,
): View? {
    if (actions.isEmpty()) return null
    val row = UiKit.horizontal(context).apply {
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT,
        )
    }
    for (action in actions) {
        val iconRes = when (action) {
            DmMiddlePresentation.BottomAction.COPY -> R.drawable.ic_copy
            DmMiddlePresentation.BottomAction.FEEDBACK -> R.drawable.ic_thumb_up
            DmMiddlePresentation.BottomAction.READ_ALOUD -> R.drawable.ic_volume
            DmMiddlePresentation.BottomAction.SHARE -> R.drawable.ic_share
            DmMiddlePresentation.BottomAction.MORE -> R.drawable.ic_more
        }
        val view = ImageView(context).apply {
            setImageResource(iconRes)
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            setColorFilter(UiKit.color(context, R.color.text_secondary))
            setPadding(
                UiKit.dp(context, 8), UiKit.dp(context, 8),
                UiKit.dp(context, 8), UiKit.dp(context, 8),
            )
            layoutParams = LinearLayout.LayoutParams(
                UiKit.dp(context, 36), UiKit.dp(context, 36),
            ).apply { marginEnd = UiKit.dp(context, 2) }
            tag = action.name
            contentDescription = action.label
            isClickable = true
            isFocusable = true
            setOnClickListener { onAction(action) }
        }
        row.addView(view)
    }
    return row
}

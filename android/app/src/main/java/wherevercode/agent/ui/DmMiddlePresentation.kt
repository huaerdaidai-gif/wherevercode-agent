package wherevercode.agent.ui

/**
 * 单聊中间区呈现规则（2026-12-13，GPT 网页版呈现对齐，安卓与 iOS
 * DmMiddlePresentation 同口径）：只改中间消息区的呈现，不动顶栏/
 * 输入区/频道。一条用户消息只对应一轮回复（同 taskId 同内容的
 * 重复回复只留一条，不重复出卡）；过程收成一行折叠；状态只做
 * 行内中文标签，内部字段（working / 优先级 P 等）永不外露，未知
 * 状态宁可不显示也不露原值；交付成果以回复末尾文件芯片呈现
 * （正文提及的文件名去重提取）；底部图标行只在轮次结束且有正文
 * 时出现，暂停任务/任务中心/交付成果三按钮不常驻。纯 JVM，
 * 可直接单测；[ChatTurnView] 只负责按这些规则渲染。
 * iOS 对应实现：ConversationStore.swift 的 DmMiddlePresentation。
 */
object DmMiddlePresentation {

    /** 中间区一条消息的最小呈现模型（去重用）。 */
    data class DmMessage(
        val id: String,
        val role: String,
        val content: String,
        val taskId: String? = null,
    )

    /** 内部任务状态 → 行内标签。未知/空状态返回 null（不外露原值）。 */
    fun statusLabel(state: String?, isPaused: Boolean = false): String? {
        if (isPaused) return "已暂停"
        return when (state?.lowercase()) {
            "queued", "pending", "waiting" -> "等待中"
            "working", "running", "claimed", "in_progress" -> "进行中"
            "completed", "complete", "done", "succeeded" -> "已完成"
            "failed", "error" -> "失败"
            "cancelled", "canceled", "stopped" -> "已停止"
            "paused" -> "已暂停"
            else -> null
        }
    }

    /** 本轮状态 → 行内标签（与 iOS 状态标签同文案）。 */
    fun turnStatusLabel(status: TurnStatus): String = when (status) {
        TurnStatus.RUNNING -> "进行中"
        TurnStatus.DONE -> "已完成"
        TurnStatus.EMPTY -> "空响应"
        TurnStatus.ERROR -> "错误"
        TurnStatus.CANCELLED -> "已停止"
        TurnStatus.PAUSED -> "已暂停"
        TurnStatus.STOPPED -> "已停止"
        TurnStatus.GOAL_CHANGED -> "已改目标"
    }

    /** 过程折叠行文案：「已处理 Ns ›」（满分钟写 Mm Ss）。负数/未知不显示。 */
    fun processLabel(elapsedSeconds: Long?): String? {
        if (elapsedSeconds == null || elapsedSeconds < 0) return null
        if (elapsedSeconds < 60) return "已处理 ${elapsedSeconds}s ›"
        return "已处理 ${elapsedSeconds / 60}m ${elapsedSeconds % 60}s ›"
    }

    /** 本轮耗时：用户消息 → 回复消息的时间差（秒）；倒挂/缺失返回 null。 */
    fun elapsedSeconds(userAt: Long?, replyAt: Long): Long? {
        if (userAt == null || replyAt < userAt) return null
        return replyAt - userAt
    }

    /** 展开过程折叠后看到的步骤：只写真实状态，不编造工具步骤。 */
    fun processSteps(state: String?, isPaused: Boolean = false): List<String> =
        when (statusLabel(state, isPaused)) {
            "已完成" -> listOf("已发送", "对方已回复")
            "进行中" -> listOf("已发送", "正在处理")
            "等待中" -> listOf("已发送", "等待处理")
            "已暂停" -> listOf("已发送", "已暂停")
            "已停止" -> listOf("已发送", "已停止")
            "失败" -> listOf("已发送", "处理失败")
            else -> listOf("已发送")
        }

    /** 本轮过程折叠展开后的步骤（按轮次状态，口径同 [processSteps]）。 */
    fun processStepsForTurn(status: TurnStatus): List<String> = when (status) {
        TurnStatus.DONE -> listOf("已发送", "对方已回复")
        TurnStatus.RUNNING -> listOf("已发送", "正在处理")
        TurnStatus.PAUSED -> listOf("已发送", "已暂停")
        TurnStatus.CANCELLED, TurnStatus.STOPPED -> listOf("已发送", "已停止")
        TurnStatus.ERROR -> listOf("已发送", "处理失败")
        else -> listOf("已发送")
    }

    /**
     * 一问一答去重：同 taskId 且内容相同的后续回复丢弃；无 user
     * 消息相隔的连续同内容回复也只留一条。去重按轮次清理：新
     * user 轮次重置 seen 集合，跨轮（中间有 user）的相同回复
     * 保留——同 taskId 跨轮相同回复也不丢。
     */
    fun deduplicated(messages: List<DmMessage>): List<DmMessage> {
        val seenTaskReply = mutableSetOf<String>()
        var lastKeptReply: String? = null
        val out = mutableListOf<DmMessage>()
        for (message in messages) {
            if (message.role == "user") {
                seenTaskReply.clear()
                lastKeptReply = null
                out += message
                continue
            }
            val body = message.content.trim()
            if (message.role == "assistant" && body.isNotEmpty()) {
                val taskId = message.taskId
                if (!taskId.isNullOrEmpty()) {
                    val key = taskId + "\u0001" + body
                    if (key in seenTaskReply) continue
                    seenTaskReply += key
                } else if (body == lastKeptReply) {
                    continue
                }
                lastKeptReply = body
            }
            out += message
        }
        return out
    }

    private val fileChipRegex = Regex(
        """[A-Za-z0-9_\-\u4e00-\u9fff]+(?:\.[A-Za-z0-9]+)?\.(?:pdf|docx?|xlsx?|pptx?|md|txt|csv|json|zip|png|jpe?g|gif|webp|mp3|mp4|swift|kt|py|js|ts|html|css)\b""",
        RegexOption.IGNORE_CASE,
    )

    /**
     * 回复正文里提及的交付文件名（芯片）：已知扩展名、去重、保序、
     * 上限 6；[excluding] 里已以附件卡呈现的文件不再出芯片。
     */
    fun fileChips(content: String, excluding: Set<String> = emptySet()): List<String> {
        val excluded = excluding.map { it.lowercase() }.toSet()
        val seen = mutableSetOf<String>()
        val chips = mutableListOf<String>()
        for (match in fileChipRegex.findAll(content)) {
            val name = match.value
            val key = name.lowercase()
            if (key in seen || key in excluded) continue
            seen += key
            chips += name
            if (chips.size >= 6) break
        }
        return chips
    }

    /** 底部图标行（复制/反馈/朗读/分享/更多）：只在轮次结束且有结论正文时出现。 */
    fun showsActionRow(status: TurnStatus, assistantText: String): Boolean =
        status != TurnStatus.RUNNING && assistantText.isNotBlank()
}

package wherevercode.agent.brain

import java.security.MessageDigest
import wherevercode.agent.core.security.SecretRedactor

/**
 * ContextManager: assemble the message list for one brain call (stage 2).
 *
 * Order (audit section 4.4): system prompt + long-term memory summary +
 * recent N rounds (within budget) + current user message + tool
 * definitions (carried in ChatRequest.tools, not inlined here).
 *
 * Budget: 24,000 ESTIMATED tokens by default, the same conservative
 * estimate as the old `deepseek_context.py:DEFAULT_BUDGET_TOKENS`.
 * Every token figure in this file is an estimate: fields and names use
 * `estimatedTokens`, and an estimate must NEVER be presented as provider
 * usage. Real usage comes only from BrainEvent.Usage (provider-reported).
 *
 * Estimation rule: roughly 1 token per 4 characters (conservative
 * Chinese/English mix). Over budget, compress from the OLDEST round
 * first: drop raw tool outputs (keep the conclusion), then summarise
 * whole old rounds. Every compression is reported in [AssembledContext]
 * so the caller can log it as an event.
 */
data class AssembledContext(
    val messages: List<ChatMessage>,
    val estimatedTokens: Int,
    val compressedRounds: Int,
    val compressionNotes: List<String>,
    /**
     * 本轮上下文治理判定（任务 13aee189 第 3 轮 P1-1 接线）：调用方
     * 传入 provider 真实 capability 时由
     * [ContextLifecyclePolicy.evaluateAdaptive] 在组装路径上实际
     * 算出；未传入时为 null（旧调用方行为不变）。percent 只在真实
     * 容量已知时非空，容量未知恒 null，不伪造使用率。
     */
    val lifecycleDecision: ContextLifecyclePolicy.AdaptiveDecision? = null,
)

class ContextManager(
    private val budgetEstimatedTokens: Int = DEFAULT_BUDGET_ESTIMATED_TOKENS,
    private val charsPerToken: Int = 4,
) {
    companion object {
        const val DEFAULT_BUDGET_ESTIMATED_TOKENS: Int = 24000
        const val TOOL_OUTPUT_KEEP_CHARS: Int = 500
        const val ROUND_SUMMARY_KEEP_CHARS: Int = 200
        /**
         * 每张随附图片的估算 token（WhereverCode 按主流改，maintainer 2026-11-11）。
         * 粗估：1024px 以内的 JPEG 在 OpenAI / xAI 的计价里约几百到
         * 一千 token；这里按 1000 估，宁可高估不少报。真实用量只认
         * BrainEvent.Usage（厂商返回的数字），估算永不对外宣称用量。
         */
        const val ESTIMATED_TOKENS_PER_IMAGE: Int = 1000
        const val DEFAULT_TOOL_RESULT_CHARS_PER_ROUND = 100_000
        const val OLD_READ_FOLD_CHARS = 15_000
        const val OLD_READ_ROUNDS = 7
    }

    /** Replace read results older than seven tool rounds only in model context. Full, redacted text remains in local history for SHA lookup. */
    fun foldOldReadResults(history: List<Message>): List<Message> {
        val toolRounds = history.indices.filter { i -> history[i].role == "assistant" && history[i].toolCalls.isNotEmpty() }
        if (toolRounds.size < 8) return history
        return history.mapIndexed { index, message ->
            if (message.role != "tool" || !message.source.startsWith("tool:read_file") || charCount(message.content) <= OLD_READ_FOLD_CHARS) return@mapIndexed message
            val laterRounds = toolRounds.count { it > index }
            if (laterRounds < OLD_READ_ROUNDS) return@mapIndexed message
            val parsed = runCatching { org.json.JSONObject(message.content) }.getOrNull()
            val body = parsed?.optString("data")?.takeIf { it.isNotEmpty() } ?: message.content
            if (charCount(body) <= OLD_READ_FOLD_CHARS) return@mapIndexed message
            val sha = sha256(body)
            val path = parsed?.optString("path")?.takeIf { !it.isNullOrBlank() && it != "null" } ?: "unknown"
            val explicitRange = Regex("""(?i)(?:line(?:s)?\\s*)?(\\d+)\\s*[-–:]\\s*(\\d+)""").find(body)?.let { "${it.groupValues[1]}-${it.groupValues[2]}" }
            val numberedLines = Regex("""(?m)^\\s*(?:\\[L)?(\\d+)(?:\\])?\\s*[:|]""").findAll(body).mapNotNull { it.groupValues[1].toIntOrNull() }.toList()
            val lineRange = explicitRange ?: if (numberedLines.isNotEmpty()) "${numberedLines.first()}-${numberedLines.last()}" else "unknown"
            message.copy(content = "[旧 read_file 结果已折叠；原文保存在本地历史，可按 SHA-256 $sha 回取。path=$path; lines=$lineRange; chars=${charCount(body)}] 请求 read_file 时使用该 SHA-256 定位原文，或按 path/行号范围分段重读。")
        }
    }

    /** Keep full outputs within a round cap; overflow is represented by stable retrieval metadata. */
    fun budgetedToolResult(fullText: String, tool: String, body: String, path: String?, summary: String, errorCode: String?, remainingChars: Int): String {
        if (charCount(body) <= remainingChars.coerceAtLeast(0)) return fullText
        val safeBody = SecretRedactor.redact(body, Int.MAX_VALUE)
        val sha = sha256(safeBody)
        val metadata = org.json.JSONObject()
            .put("tool", tool).put("originalChars", charCount(safeBody)).put("sha256", sha)
            .put("summary", SecretRedactor.redact(summary, 500))
            .put("notice", "本轮 App 工具结果预算已满；正文保留在本地历史，可按 SHA-256 $sha 回取，或下一轮按 path/行号分段读取。")
        if (path != null) metadata.put("path", path)
        if (errorCode != null) metadata.put("errorCode", errorCode)
        return metadata.toString()
    }

    /** Resolve an exact archived result by SHA-256 without adding a tool or changing storage. */
    fun readResultBySha256(history: List<Message>, expectedSha256: String): String? = history.asReversed().firstNotNullOfOrNull { message ->
        if (message.role != "tool" || !message.source.startsWith("tool:read_file")) return@firstNotNullOfOrNull null
        val parsed = runCatching { org.json.JSONObject(message.content) }.getOrNull()
        val body = parsed?.optString("data")?.takeIf { it.isNotEmpty() } ?: message.content
        body.takeIf { sha256(body).equals(expectedSha256, ignoreCase = true) }
    }

    private fun charCount(value: String): Int = value.codePointCount(0, value.length)

    private fun sha256(value: String): String = MessageDigest.getInstance("SHA-256")
        .digest(value.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }

    /** Conservative character-based estimate. Never provider usage. */
    fun estimateTokens(text: String): Int {
        if (text.isEmpty()) return 0
        return (text.length + charsPerToken - 1) / charsPerToken
    }

    private fun estimateMessages(messages: List<ChatMessage>): Int =
        messages.sumOf {
            estimateTokens(it.content) + 4 + it.images.size * ESTIMATED_TOKENS_PER_IMAGE
        } // +4: per-message framing overhead, estimated

    fun build(
        systemPrompt: String,
        memorySummary: String,
        history: List<Message>,
        currentMessage: String,
        tools: List<ToolDef>,
        // WhereverCode 技能记忆（2026-11-11）：本项目积累的相关技能（已按任务
        // 内容捞过、最多 3 条、约 300 token），无相关技能时传 ""、
        // 不注入。放在记忆摘要之后、工具之前：做法偏好先于工具清单。
        skillSummary: String = "",
        /**
         * 当轮用户消息随附的图片（WhereverCode 按主流改，maintainer 2026-11-11）。
         * 只贴在当轮的 user 消息上，不进历史；不支持 vision 的大脑由
         * BrainEngine 在发请求前逐轮过滤掉，这里只负责组装。
         */
        currentImages: List<ChatImage> = emptyList(),
        /**
         * 当前 provider 的真实 capability（任务 13aee189 第 3 轮
         * P1-1）：由 BrainEngine 从适配入口解析后传入。非空时本
         * 方法在组装前实际调用
         * [ContextLifecyclePolicy.evaluateAdaptive]，并按有效容量
         * 的触发阈值收紧压缩预算；容量未知（UNKNOWN）时 percent
         * 恒 null、预算保持保守默认，绝不猜上限。null = 旧行为。
         */
        providerCapability: ContextLifecyclePolicy.ProviderCapability? = null,
    ): AssembledContext {
        val notes = mutableListOf<String>()
        var compressedRounds = 0
        val systemMessages = mutableListOf<ChatMessage>()
        if (systemPrompt.isNotBlank()) {
            systemMessages += ChatMessage(role = "system", content = systemPrompt)
        }
        if (memorySummary.isNotBlank()) {
            systemMessages += ChatMessage(role = "system", content = "长期记忆摘要：\n$memorySummary")
        }
        if (skillSummary.isNotBlank()) {
            systemMessages +=
                ChatMessage(
                    role = "system",
                    content =
                        "相关技能（本项目积累，走通的做法优先用，坑主动避开）：\n$skillSummary",
                )
        }
        // Tool definitions travel in ChatRequest.tools; a short textual
        // reminder is kept so text-fallback brains still see them.
        if (tools.isNotEmpty()) {
            val toolText = tools.joinToString("\n") { "- ${it.name}：${it.description}" }
            systemMessages += ChatMessage(role = "system", content = "可用工具：\n$toolText")
        }

        val foldedHistory = foldOldReadResults(history)
        var roundMessages: List<ChatMessage> = foldedHistory
            .filter { it.role != "system" }
            .map {
                ChatMessage(
                    role = it.role,
                    content = it.content,
                    name = it.source,
                    toolCallId = it.toolCallId,
                    toolCalls = it.toolCalls,
                )
            }
        val current = ChatMessage(role = "user", content = currentMessage, images = currentImages)

        fun total(msgs: List<ChatMessage>): Int = estimateMessages(systemMessages + msgs + current)

        // 上下文治理接线（13aee189 P1-1）：容量来自 provider 真实
        // capability，用量是本地估算（usedIsRealUsage=false，估算
        // 永不标成厂商用量；容量≠用量，不由容量推算真实使用率）。
        // 有效容量已知时，压缩预算收紧到触发阈值（70–80%）以内，
        // 小容量 provider 不再套用 24000 的保守默认；大容量时仍以
        // 默认预算为上限，不因容量大就无限塞历史。容量未知时判定
        // percent=null、预算不变，保守回退。
        val lifecycleDecision = providerCapability?.let { capability ->
            ContextLifecyclePolicy.evaluateAdaptive(
                capability = capability,
                usedTokens = total(roundMessages).toLong(),
                usedIsRealUsage = false,
            )
        }
        val effectiveBudgetEstimatedTokens: Int = run {
            val effectiveCapacity = lifecycleDecision?.effectiveCapacityTokens
            if (effectiveCapacity == null) {
                budgetEstimatedTokens
            } else {
                val triggerBudget = effectiveCapacity *
                    (lifecycleDecision.triggerPercent.toLong()) / 100L
                minOf(
                    budgetEstimatedTokens.toLong(),
                    triggerBudget.coerceAtLeast(1L),
                ).toInt().coerceAtLeast(1)
            }
        }
        if (providerCapability != null && lifecycleDecision != null) {
            notes += "上下文治理：provider=${providerCapability.providerId}" +
                " source=${lifecycleDecision.capacitySource}" +
                " capacityKnown=${lifecycleDecision.capacityKnown}" +
                " percent=${lifecycleDecision.percent ?: "未知"}" +
                " stage=${lifecycleDecision.stage}" +
                "（容量为 provider 真实 capability，用量为本地估算）"
        }

        // Step 1: shrink raw tool outputs first, keep the conclusion.
        if (total(roundMessages) > effectiveBudgetEstimatedTokens) {
            roundMessages = roundMessages.map { msg ->
                if (msg.role == "tool" && msg.content.length > TOOL_OUTPUT_KEEP_CHARS) {
                    val kept = msg.content.take(TOOL_OUTPUT_KEEP_CHARS)
                    notes += "工具原始输出已压缩，仅保留前 $TOOL_OUTPUT_KEEP_CHARS 字符（结论优先）"
                    msg.copy(content = "[工具输出已压缩，仅保留结论]\n$kept")
                } else {
                    msg
                }
            }
        }

        // Step 2: compress whole rounds from the OLDEST first.
        // A "round" is a user message plus the assistant/tool messages
        // that follow it, up to the next user message.
        var working: MutableList<ChatMessage> = roundMessages.toMutableList()
        while (total(working) > effectiveBudgetEstimatedTokens && working.size > 1) {
            val firstUser = working.indexOfFirst { it.role == "user" }
            val start = if (firstUser >= 0) firstUser else 0
            var end = start + 1
            while (end < working.size && working[end].role != "user") end++
            val round = working.subList(start, end)
            val roundText = round.joinToString(" ") { it.content }.trim()
            val summary = roundText.take(ROUND_SUMMARY_KEEP_CHARS)
            val replacement = ChatMessage(
                role = "system",
                content = "[上下文压缩]此前一轮对话摘要（估算 token，已压缩）：$summary",
            )
            val next = mutableListOf<ChatMessage>()
            next += working.subList(0, start)
            next += replacement
            next += working.subList(end, working.size)
            working = next
            compressedRounds += 1
            notes += "已压缩最旧一轮对话（第 $compressedRounds 轮），仅保留要点"
        }

        val assembled = systemMessages + working + current
        return AssembledContext(
            messages = assembled,
            estimatedTokens = estimateMessages(assembled),
            compressedRounds = compressedRounds,
            compressionNotes = notes,
            lifecycleDecision = lifecycleDecision,
        )
    }
}

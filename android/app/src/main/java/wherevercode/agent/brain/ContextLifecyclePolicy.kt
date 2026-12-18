package wherevercode.agent.brain

/**
 * 上下文治理阶段 A 地基（任务 13aee189，2026-12-18）。
 *
 * 纯 JVM 逻辑，不接线、不读真机：把「全部 agent 自适应上下文上限、
 * 独立对话新开、话题续聊、超限摘要续新」先落成可测的判定规则，
 * 供阶段 A 接口冻结后各席位接入。真机探针 anchors 未跑（NOT_RUN），
 * 本文件不声称任何站点已通。
 *
 * 口径（频道分工方案 73b03e34）：
 * - 能读真实用量才用真实值；读不到标记 unknown，禁止伪造精确百分比。
 * - 约 60% 准备摘要、70% 写阶段检查点、80% 完成结构化摘要并准备
 *   交接、85% 停止接新非必要工作并安全续接。
 * - 容量未知时按保守预算（与 [ContextManager] 默认 24000 估算 token
 *   对齐）分级，但 percent 恒为 null，basis 标明是保守回退。
 * - 零候选不猜：assistant 候选为 0 或多于 1 个、或没有正面
 *   assistant 角色证据时，一律不选。
 */
object ContextLifecyclePolicy {

    const val PREPARE_SUMMARY_PERCENT: Int = 60
    const val CHECKPOINT_PERCENT: Int = 70
    const val SUMMARIZE_PERCENT: Int = 80
    const val STOP_NEW_WORK_PERCENT: Int = 85

    /** 容量未知时的保守预算，与 ContextManager 默认估算预算对齐。 */
    const val CONSERVATIVE_FALLBACK_TOKENS: Long = 24_000L

    enum class Stage {
        NORMAL,
        PREPARE_SUMMARY,
        CHECKPOINT,
        SUMMARIZE_AND_HANDOFF,
        STOP_NEW_WORK,
    }

    enum class Basis {
        /** 厂商/运行器返回的真实用量与真实容量。 */
        REAL_USAGE,

        /** 本地估算用量（永不对外宣称厂商用量）。 */
        ESTIMATED_USAGE,

        /** 容量或用量未知，按保守预算分级，percent 不可知。 */
        CONSERVATIVE_FALLBACK,
    }

    data class Observation(
        /** 真实上下文容量；未知传 null，禁止填猜测值。 */
        val capacityTokens: Long?,
        /** 已用量；未知传 null。 */
        val usedTokens: Long?,
        /** usedTokens 是否为厂商真实用量；false 表示本地估算。 */
        val usedIsRealUsage: Boolean = false,
    )

    data class Decision(
        val stage: Stage,
        val basis: Basis,
        /** 仅真实容量+已用量齐备时给出；未知时恒 null，不伪造。 */
        val percent: Int?,
        val capacityKnown: Boolean,
    )

    fun evaluate(
        observation: Observation,
        conservativeFallbackTokens: Long = CONSERVATIVE_FALLBACK_TOKENS,
    ): Decision {
        val capacity = observation.capacityTokens?.takeIf { it > 0 }
        val used = observation.usedTokens?.takeIf { it >= 0 }
        if (capacity != null && used != null) {
            val percent = ((used * 100) / capacity).toInt().coerceIn(0, 100)
            return Decision(
                stage = stageForPercent(percent),
                basis = if (observation.usedIsRealUsage) Basis.REAL_USAGE else Basis.ESTIMATED_USAGE,
                percent = percent,
                capacityKnown = true,
            )
        }
        // 容量或用量未知：percent 不可知。已用量可知时按保守预算分级；
        // 两者都未知时停在 PREPARE_SUMMARY 提醒补观测，不假装 NORMAL。
        val fallback = conservativeFallbackTokens.takeIf { it > 0 } ?: CONSERVATIVE_FALLBACK_TOKENS
        val stage = if (used != null) {
            stageForPercent(((used * 100) / fallback).toInt().coerceIn(0, 100))
        } else {
            Stage.PREPARE_SUMMARY
        }
        return Decision(
            stage = stage,
            basis = Basis.CONSERVATIVE_FALLBACK,
            percent = null,
            capacityKnown = false,
        )
    }

    fun stageForPercent(percent: Int): Stage = when {
        percent >= STOP_NEW_WORK_PERCENT -> Stage.STOP_NEW_WORK
        percent >= SUMMARIZE_PERCENT -> Stage.SUMMARIZE_AND_HANDOFF
        percent >= CHECKPOINT_PERCENT -> Stage.CHECKPOINT
        percent >= PREPARE_SUMMARY_PERCENT -> Stage.PREPARE_SUMMARY
        else -> Stage.NORMAL
    }

    enum class ConversationMode {
        /** 独立对话：新话题开新会话，不带旧话题上下文。 */
        INDEPENDENT_NEW,

        /** 话题续聊：同话题且未超限，沿用当前会话。 */
        TOPIC_CONTINUE,

        /** 超限摘要续新：先写结构化摘要，再开新会话续接原任务。 */
        OVER_LIMIT_SUMMARY_NEW,
    }

    fun conversationMode(stage: Stage, sameTopic: Boolean): ConversationMode = when {
        stage >= Stage.SUMMARIZE_AND_HANDOFF -> ConversationMode.OVER_LIMIT_SUMMARY_NEW
        sameTopic -> ConversationMode.TOPIC_CONTINUE
        else -> ConversationMode.INDEPENDENT_NEW
    }

    /**
     * 结构化摘要/续接检查点。字段齐备才允许续新；缺字段返回缺失清单，
     * 调用方不得把「生成了摘要」当「续接成功」。
     */
    data class Checkpoint(
        val taskId: String,
        val goal: String,
        val repo: String,
        val branch: String,
        val baseSha: String,
        val headSha: String,
        val done: List<String>,
        val inProgress: List<String>,
        val todo: List<String>,
        val decisions: List<String>,
        val changedFiles: List<String>,
        val tests: List<String>,
        val blockers: List<String>,
        val nextStep: String,
        val summaryVersion: Int,
        val resumeCount: Int,
    ) {
        fun missingFields(): List<String> {
            val missing = mutableListOf<String>()
            if (taskId.isBlank()) missing += "taskId"
            if (goal.isBlank()) missing += "goal"
            if (repo.isBlank()) missing += "repo"
            if (branch.isBlank()) missing += "branch"
            if (!isFullSha(baseSha)) missing += "baseSha"
            if (!isFullSha(headSha)) missing += "headSha"
            if (done.isEmpty() && inProgress.isEmpty() && todo.isEmpty()) {
                missing += "done/inProgress/todo"
            }
            if (nextStep.isBlank()) missing += "nextStep"
            if (summaryVersion < 1) missing += "summaryVersion"
            if (resumeCount < 0) missing += "resumeCount"
            return missing
        }

        fun isComplete(): Boolean = missingFields().isEmpty()

        private fun isFullSha(value: String): Boolean =
            value.length == 40 && value.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }
    }

    /** assistant 候选：必须带正面 assistant 角色证据才可被选。 */
    data class AssistantCandidate(
        val id: String,
        val hasPositiveAssistantRoleEvidence: Boolean,
    )

    /**
     * 零候选不猜、多候选不猜、无正面角色证据不猜：
     * 恰好一个带正面证据的候选才返回它，其余一律 null。
     */
    fun selectAssistantCandidate(candidates: List<AssistantCandidate>): AssistantCandidate? {
        val eligible = candidates.filter { it.hasPositiveAssistantRoleEvidence && it.id.isNotBlank() }
        return if (eligible.size == 1) eligible.single() else null
    }
}

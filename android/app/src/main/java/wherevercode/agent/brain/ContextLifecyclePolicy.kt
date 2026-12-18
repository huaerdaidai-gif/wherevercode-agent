package wherevercode.agent.brain

import java.math.BigInteger
import java.security.MessageDigest

/**
 * 上下文治理阶段 A 地基（任务 13aee189，2026-12-18；第 2 轮按 GPT
 * 初审 changes_requested 返工）。
 *
 * 纯 JVM 逻辑；第 3 轮已接线生产路径（BrainEngine 组装前解析
 * provider 真实 capability，ContextManager.build 实际调用
 * [evaluateAdaptive] 并按有效容量收紧压缩预算），仍不读真机：
 * 把「全部 agent
 * 自适应上下文上限、独立对话新开、话题续聊、超限摘要续新」落成可测
 * 的判定规则，供各 provider 接入层调用。真机探针 anchors 未跑
 * （NOT_RUN），本文件不声称任何站点已通。
 *
 * 口径：
 * - provider 的真实 context limit 只能来自厂商/模型元数据
 *   （[CapabilitySource] 标明来源）；未知就是未知，禁止填猜测值，
 *   估算用量永不标成真实用量。
 * - 按可用上限（limit 减预留输出）自适应在 70–80% 触发摘要/续新：
 *   容量越小触发越早。截断/上下文溢出等错误反馈会下调有效容量估算
 *   与触发阈值（错误本身就是「估算偏高」的证据）。
 * - 容量未知时按保守预算分级，但 percent 恒为 null。
 * - checkpoint 带 conversationId/旧 conversation id/provider，
 *   confirmed 与 unconfirmed 分栏，带内容哈希做完整性校验；续新首轮
 *   必须重述目标，conversation/provider/目标任一不匹配立即 abort。
 * - 零候选不猜：assistant 候选为 0 或多于 1 个、或没有正面
 *   assistant 角色证据时，一律不选。
 */
object ContextLifecyclePolicy {

    const val PREPARE_SUMMARY_PERCENT: Int = 60
    const val CHECKPOINT_PERCENT: Int = 70
    const val SUMMARIZE_PERCENT: Int = 80
    const val STOP_NEW_WORK_PERCENT: Int = 85

    /** 自适应触发带下限/上限：正常情况下触发点落在 70–80%。 */
    const val ADAPTIVE_TRIGGER_MIN_PERCENT: Int = 70
    const val ADAPTIVE_TRIGGER_MAX_PERCENT: Int = 80

    /** 错误反馈下调后的触发点地板，避免无限下调到不可用。 */
    const val ERROR_ADJUSTED_TRIGGER_FLOOR_PERCENT: Int = 50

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

    /** context limit 的来源；只有前两类算「真实 capability」。 */
    enum class CapabilitySource {
        /** 厂商 API/响应头/错误信息明确给出的上限。 */
        VENDOR_REPORTED,

        /** 模型元数据（如 /models 返回）给出的上限。 */
        MODEL_METADATA,

        /** 未知：不得用经验值冒充。 */
        UNKNOWN,
    }

    /**
     * 某 provider 的真实 capability。接入层从厂商/模型元数据填
     * [contextLimitTokens]；拿不到就传 null + [CapabilitySource.UNKNOWN]，
     * 本策略按保守回退处理，绝不替接入层猜一个上限。
     */
    data class ProviderCapability(
        val providerId: String,
        val contextLimitTokens: Long?,
        val source: CapabilitySource = CapabilitySource.UNKNOWN,
        /** 预留给输出的 token，从可用上限里扣除。 */
        val reservedOutputTokens: Long = 0L,
    ) {
        /** 可用上限；来源未知或数值非法时为 null（未知不伪造）。 */
        fun usableLimitTokens(): Long? {
            if (source == CapabilitySource.UNKNOWN) return null
            val limit = contextLimitTokens?.takeIf { it > 0 } ?: return null
            val usable = limit - reservedOutputTokens.coerceAtLeast(0L)
            return usable.takeIf { it > 0 }
        }
    }

    /** 上一轮的错误反馈：截断/溢出说明此前的容量估算偏高。 */
    enum class ErrorFeedback {
        NONE,
        TRUNCATION,
        CONTEXT_OVERFLOW,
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

    data class AdaptiveDecision(
        val stage: Stage,
        val basis: Basis,
        /** 相对有效容量（已按错误反馈下调）的百分比；未知恒 null。 */
        val percent: Int?,
        val capacityKnown: Boolean,
        val capacitySource: CapabilitySource,
        /** 错误反馈下调后的有效容量估算；容量未知为 null。 */
        val effectiveCapacityTokens: Long?,
        /** 本次实际触发摘要/续新的百分比阈值。 */
        val triggerPercent: Int,
        val shouldSummarizeAndRenew: Boolean,
    )

    /**
     * 溢出安全的百分比：used 接近 Long.MAX_VALUE 时 used*100 会溢出
     * 成负数，故用 BigInteger 精确计算，结果封顶 100。
     */
    fun percentOf(usedTokens: Long, capacityTokens: Long): Int {
        if (capacityTokens <= 0L || usedTokens <= 0L) return 0
        if (usedTokens >= capacityTokens) return 100
        return (BigInteger.valueOf(usedTokens) * BigInteger.valueOf(100L) /
            BigInteger.valueOf(capacityTokens)).toInt().coerceIn(0, 100)
    }

    fun evaluate(
        observation: Observation,
        conservativeFallbackTokens: Long = CONSERVATIVE_FALLBACK_TOKENS,
    ): Decision {
        val capacity = observation.capacityTokens?.takeIf { it > 0 }
        val used = observation.usedTokens?.takeIf { it >= 0 }
        if (capacity != null && used != null) {
            val percent = percentOf(used, capacity)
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
            stageForPercent(percentOf(used, fallback))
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

    /**
     * 自适应触发点（70–80%）：小容量会话一轮就可能涨很多，70% 就
     * 触发；大容量有余量，80% 再触发。容量未知按带下限 70%。
     */
    fun adaptiveTriggerPercent(usableLimitTokens: Long?): Int = when {
        usableLimitTokens == null -> ADAPTIVE_TRIGGER_MIN_PERCENT
        usableLimitTokens <= 32_768L -> 70
        usableLimitTokens <= 131_072L -> 75
        else -> ADAPTIVE_TRIGGER_MAX_PERCENT
    }

    /**
     * 按 provider 真实 capability 判定。错误反馈下调规则：
     * - 有效容量估算：截断打九折、溢出打八折，此前每多一次同类
     *   错误再降 5 个百分点，地板为原可用上限的 50%；
     * - 触发阈值：截断降 5、溢出降 10，此前每多一次再降 2，
     *   地板 [ERROR_ADJUSTED_TRIGGER_FLOOR_PERCENT]。
     * 容量未知时溢出错误本身即超限证据，直接判摘要续新；
     * 截断至少判 CHECKPOINT。估算用量 basis 恒为 ESTIMATED_USAGE。
     */
    fun evaluateAdaptive(
        capability: ProviderCapability,
        usedTokens: Long?,
        usedIsRealUsage: Boolean = false,
        errorFeedback: ErrorFeedback = ErrorFeedback.NONE,
        priorErrorCount: Int = 0,
    ): AdaptiveDecision {
        val usable = capability.usableLimitTokens()
        val used = usedTokens?.takeIf { it >= 0 }
        val priors = priorErrorCount.coerceAtLeast(0)
        val trigger = adjustedTriggerPercent(
            base = adaptiveTriggerPercent(usable),
            errorFeedback = errorFeedback,
            priorErrorCount = priors,
        )
        if (usable == null || used == null) {
            val fallbackStage = when (errorFeedback) {
                ErrorFeedback.CONTEXT_OVERFLOW -> Stage.SUMMARIZE_AND_HANDOFF
                ErrorFeedback.TRUNCATION -> Stage.CHECKPOINT
                ErrorFeedback.NONE ->
                    if (used != null) {
                        stageForPercent(percentOf(used, CONSERVATIVE_FALLBACK_TOKENS))
                    } else {
                        Stage.PREPARE_SUMMARY
                    }
            }
            return AdaptiveDecision(
                stage = fallbackStage,
                basis = Basis.CONSERVATIVE_FALLBACK,
                percent = null,
                capacityKnown = usable != null,
                capacitySource = capability.source,
                effectiveCapacityTokens = usable?.let {
                    downgradedCapacity(it, errorFeedback, priors)
                },
                triggerPercent = trigger,
                shouldSummarizeAndRenew =
                    fallbackStage >= Stage.SUMMARIZE_AND_HANDOFF,
            )
        }
        val effective = downgradedCapacity(usable, errorFeedback, priors)
        val percent = percentOf(used, effective)
        val stage = when {
            percent >= STOP_NEW_WORK_PERCENT || percent >= trigger + 10 ->
                Stage.STOP_NEW_WORK
            percent >= trigger -> Stage.SUMMARIZE_AND_HANDOFF
            percent >= trigger - 10 -> Stage.CHECKPOINT
            percent >= PREPARE_SUMMARY_PERCENT -> Stage.PREPARE_SUMMARY
            else -> Stage.NORMAL
        }
        return AdaptiveDecision(
            stage = stage,
            basis = if (usedIsRealUsage) Basis.REAL_USAGE else Basis.ESTIMATED_USAGE,
            percent = percent,
            capacityKnown = true,
            capacitySource = capability.source,
            effectiveCapacityTokens = effective,
            triggerPercent = trigger,
            shouldSummarizeAndRenew = percent >= trigger,
        )
    }

    private fun adjustedTriggerPercent(
        base: Int,
        errorFeedback: ErrorFeedback,
        priorErrorCount: Int,
    ): Int {
        val drop = when (errorFeedback) {
            ErrorFeedback.NONE -> 0
            ErrorFeedback.TRUNCATION -> 5
            ErrorFeedback.CONTEXT_OVERFLOW -> 10
        } + priorErrorCount * 2
        return (base - drop).coerceAtLeast(ERROR_ADJUSTED_TRIGGER_FLOOR_PERCENT)
    }

    private fun downgradedCapacity(
        usableLimitTokens: Long,
        errorFeedback: ErrorFeedback,
        priorErrorCount: Int,
    ): Long {
        val basePercent = when (errorFeedback) {
            ErrorFeedback.NONE -> 100
            ErrorFeedback.TRUNCATION -> 90
            ErrorFeedback.CONTEXT_OVERFLOW -> 80
        }
        val factorPercent = (basePercent - priorErrorCount * 5).coerceAtLeast(50)
        // BigInteger 防 usable 接近 Long.MAX_VALUE 时乘法溢出。
        val downgraded = (BigInteger.valueOf(usableLimitTokens) *
            BigInteger.valueOf(factorPercent.toLong()) /
            BigInteger.valueOf(100L)).toLong()
        return downgraded.coerceAtLeast(1L)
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
     *
     * [confirmed] 是已确认事实、[unconfirmed] 是待确认事项，两栏不得
     * 混写、不得重复；[contentHash] 是 [computeContentHash] 对其余
     * 字段的 SHA-256，截断/篡改会在 [integrityIssues] 里暴露。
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
        /** 当前（新）会话 id；续新后首轮要核对它没串话。 */
        val conversationId: String = "",
        /** 旧会话 id；续新检查点必须能指回来源会话。 */
        val previousConversationId: String = "",
        val providerId: String = "",
        /** 已确认内容（事实/已验证结果）。 */
        val confirmed: List<String> = emptyList(),
        /** 待确认内容（猜测/未验证），不得当事实续接。 */
        val unconfirmed: List<String> = emptyList(),
        /** 其余字段的 SHA-256 十六进制；写入时用 computeContentHash。 */
        val contentHash: String = "",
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
            if (conversationId.isBlank()) missing += "conversationId"
            if (previousConversationId.isBlank()) missing += "previousConversationId"
            if (providerId.isBlank()) missing += "providerId"
            if (confirmed.isEmpty()) missing += "confirmed"
            if (contentHash.isBlank()) missing += "contentHash"
            return missing
        }

        fun isComplete(): Boolean = missingFields().isEmpty()

        /** 除 contentHash 外全部字段的规范序列化（哈希输入）。 */
        fun canonicalContent(): String {
            fun list(values: List<String>): String = values.joinToString("\u001E")
            return listOf(
                taskId, goal, repo, branch, baseSha, headSha,
                list(done), list(inProgress), list(todo), list(decisions),
                list(changedFiles), list(tests), list(blockers), nextStep,
                summaryVersion.toString(), resumeCount.toString(),
                conversationId, previousConversationId, providerId,
                list(confirmed), list(unconfirmed),
            ).joinToString("\u001F")
        }

        fun computeContentHash(): String =
            MessageDigest.getInstance("SHA-256")
                .digest(canonicalContent().toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it.toInt() and 0xFF) }

        /**
         * 真实完整性校验：缺字段、错会话、错 provider、目标不匹配、
         * 新旧会话同 id、confirmed/unconfirmed 空条目/重复/串栏、
         * 截断标记、哈希不符（截断或篡改）逐项报问题码。
         * 返回空列表才允许续接。
         */
        fun integrityIssues(
            expectedConversationId: String,
            expectedProviderId: String,
            expectedGoal: String,
        ): List<String> {
            val issues = mutableListOf<String>()
            missingFields().forEach { issues += "missing:$it" }
            if (conversationId.isNotBlank() &&
                conversationId != expectedConversationId
            ) {
                issues += "conversation_mismatch"
            }
            if (providerId.isNotBlank() && providerId != expectedProviderId) {
                issues += "provider_mismatch"
            }
            if (goal.isNotBlank() && goal != expectedGoal) {
                issues += "goal_mismatch"
            }
            if (conversationId.isNotBlank() &&
                conversationId == previousConversationId
            ) {
                issues += "same_old_and_new_conversation"
            }
            val columns = confirmed + unconfirmed
            if (columns.any { it.isBlank() }) issues += "blank_entry"
            if (columns.size != columns.distinct().size) {
                issues += "duplicate_entry"
            }
            if (confirmed.intersect(unconfirmed.toSet()).isNotEmpty()) {
                issues += "confirmed_unconfirmed_overlap"
            }
            if (columns.any { it.endsWith("…") || it.endsWith("[truncated]") }) {
                issues += "truncated_entry"
            }
            if (contentHash.isNotBlank() && contentHash != computeContentHash()) {
                issues += "hash_mismatch_or_truncated"
            }
            return issues
        }

        private fun isFullSha(value: String): Boolean =
            value.length == 40 && value.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }
    }

    data class ResumeDecision(
        val allowed: Boolean,
        val issues: List<String>,
        /** 允许续接时，续新首轮必须先重述的目标文本；abort 时为 null。 */
        val firstTurnRestatement: String?,
    )

    /**
     * 续新判定：完整性校验全过才允许，且首轮必须重述目标；
     * conversation/provider/目标任一不匹配立即 abort（allowed=false），
     * 不得带着错会话/错目标继续。
     */
    fun resumeDecision(
        checkpoint: Checkpoint,
        expectedConversationId: String,
        expectedProviderId: String,
        expectedGoal: String,
    ): ResumeDecision {
        val issues = checkpoint.integrityIssues(
            expectedConversationId = expectedConversationId,
            expectedProviderId = expectedProviderId,
            expectedGoal = expectedGoal,
        )
        if (issues.isNotEmpty()) {
            return ResumeDecision(allowed = false, issues = issues, firstTurnRestatement = null)
        }
        return ResumeDecision(
            allowed = true,
            issues = emptyList(),
            firstTurnRestatement = "续接目标：${checkpoint.goal}" +
                "（taskId=${checkpoint.taskId}，" +
                "conversationId=${checkpoint.conversationId}，" +
                "previousConversationId=${checkpoint.previousConversationId}，" +
                "provider=${checkpoint.providerId}）。" +
                "先核对目标无误再继续；已确认与待确认分栏见检查点。",
        )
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

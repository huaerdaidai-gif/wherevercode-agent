package wherevercode.agent.core.team

/**
 * S3 只读监督控制台 · 快照数据模型（纯逻辑，无 Android 依赖，单测直覆盖）。
 * 对应平台 supervision_snapshot 契约（见 docs/S3_SUPERVISION_INVENTORY.md）：
 * tasks（owner_view）、events 游标、instances、claims 聚合、quotas。
 * 本文件只定义数据形状与呈现口径，不发任何写操作、不调任何写工具。
 *
 * 新鲜度口径（S3 首批声明）：S1 的 ageSeconds/fresh 尚未合入 main，
 * 本批以实例 lastHeartbeatSeconds 与 now 的差值判定陈旧（阈值
 * [STALE_AFTER_SECONDS]）；S1 合入后切到服务端 fresh 字段。
 * 无权态与无数据态严格区分：越权项目快照全空且 [SupervisionSnapshot.unauthorized]
 * 为 true，界面据此标注“无权”而不是“无数据”。
 */
object SupervisionSnapshotLogic {

    /** 实例心跳超过该秒数未更新即判陈旧（S1 合入前口径）。 */
    const val STALE_AFTER_SECONDS: Double = 120.0

    /** 未自报额度时的呈现（契约：未报一律 unknown）。 */
    const val QUOTA_UNKNOWN_LABEL: String = "未知"

    /** 额度呈现：未报/空白一律“未知”，否则原文。 */
    fun quotaLabel(quota: SupervisionQuota): String =
        quota.quota?.trim().takeUnless { it.isNullOrEmpty() } ?: QUOTA_UNKNOWN_LABEL

    /**
     * 租约剩余呈现：无租约返回空串；已过返回“租约已过期”；
     * 未过按分钟/小时/天粗粒度呈现（精确时间由界面另显）。
     */
    fun leaseRemainingText(leaseUntilSeconds: Double?, nowSeconds: Double): String {
        if (leaseUntilSeconds == null || leaseUntilSeconds <= 0) return ""
        val remaining = (leaseUntilSeconds - nowSeconds).toLong()
        if (remaining <= 0) return "租约已过期"
        return when {
            remaining < 3600 -> "剩 ${remaining / 60} 分钟"
            remaining < 86400 -> "剩 ${remaining / 3600} 小时"
            else -> "剩 ${remaining / 86400} 天"
        }
    }

    /**
     * 卡住原因（监督语境逐任务呈现）：优先裁定理由，其次反馈，
     * 再次裁定结论；三者皆空返回空串——不编造原因。
     */
    fun stuckReason(task: SupervisionTask): String =
        task.decisionReason?.trim().takeUnless { it.isNullOrEmpty() }
            ?: task.feedback?.trim().takeUnless { it.isNullOrEmpty() }
            ?: task.verdict?.trim().takeUnless { it.isNullOrEmpty() }
            ?: ""

    /**
     * 实例是否陈旧：S1 的 fresh 字段在位时以它为准；否则按心跳时间
     * 差判定；无有效心跳时间视为陈旧（无存活证据，不冒充新鲜）。
     */
    fun isStaleInstance(
        instance: SupervisionInstance,
        nowSeconds: Double,
        staleAfterSeconds: Double = STALE_AFTER_SECONDS,
    ): Boolean {
        instance.fresh?.let { return !it }
        if (instance.lastHeartbeatSeconds <= 0) return true
        val age = instance.ageSeconds ?: (nowSeconds - instance.lastHeartbeatSeconds)
        return age > staleAfterSeconds
    }

    /** 三态样本：正常（均有值，实例新鲜）。走查注入用，非线上数据。 */
    fun sampleNormal(nowSeconds: Double): SupervisionSnapshot = SupervisionSnapshot(
        tasks = listOf(
            SupervisionTask(
                id = "sample-task-1",
                state = "claimed",
                stateLabel = "执行中",
                assignee = "sample-agent",
                claimedBy = "sample-agent",
                leaseUntilSeconds = nowSeconds + 3600,
                verdict = null,
                feedback = null,
                decisionReason = null,
                reworkPending = false,
                branch = "task/sample-task-1",
                commit = "0000000000000000000000000000000000000000",
                prUrl = null,
                version = 1,
                createdAtSeconds = nowSeconds - 600,
                updatedAtSeconds = nowSeconds - 60,
            ),
        ),
        instances = listOf(
            SupervisionInstance(
                agentId = "sample-agent",
                alias = "示例席位",
                state = "online",
                lastHeartbeatSeconds = nowSeconds - 10,
                ageSeconds = 10.0,
                fresh = true,
            ),
        ),
        claims = listOf(SupervisionClaim(agentId = "sample-agent", state = "claimed", count = 1)),
        quotas = listOf(SupervisionQuota(agentId = "sample-agent", quota = "剩 120 次", lastReportSeconds = nowSeconds - 60)),
        nextAfterSeq = 1,
        unauthorized = false,
        authUnknown = false,
    )

    /** 三态样本：陈旧（实例不新鲜、租约已过）。走查注入用，非线上数据。 */
    fun sampleStale(nowSeconds: Double): SupervisionSnapshot = SupervisionSnapshot(
        tasks = listOf(
            SupervisionTask(
                id = "sample-task-2",
                state = "claimed",
                stateLabel = "执行中",
                assignee = "sample-agent",
                claimedBy = "sample-agent",
                leaseUntilSeconds = nowSeconds - 300,
                verdict = null,
                feedback = "等 review",
                decisionReason = "等待审查结论",
                reworkPending = true,
                branch = "task/sample-task-2",
                commit = null,
                prUrl = null,
                version = 3,
                createdAtSeconds = nowSeconds - 7200,
                updatedAtSeconds = nowSeconds - 3600,
            ),
        ),
        instances = listOf(
            SupervisionInstance(
                agentId = "sample-agent",
                alias = "示例席位",
                state = "online",
                lastHeartbeatSeconds = nowSeconds - 3600,
                ageSeconds = 3600.0,
                fresh = false,
            ),
        ),
        claims = listOf(SupervisionClaim(agentId = "sample-agent", state = "claimed", count = 1)),
        quotas = listOf(SupervisionQuota(agentId = "sample-agent", quota = null, lastReportSeconds = null)),
        nextAfterSeq = 2,
        unauthorized = false,
        authUnknown = false,
    )

    /** 三态样本：无权（全空 + 无权标注，与“无数据”区分）。走查注入用，非线上数据。 */
    fun sampleUnauthorized(): SupervisionSnapshot = SupervisionSnapshot(
        tasks = emptyList(),
        instances = emptyList(),
        claims = emptyList(),
        quotas = emptyList(),
        nextAfterSeq = 0,
        unauthorized = true,
        authUnknown = false,
    )

    /** 样本：授权未知（服务端未明确返回 authorized，数据不展示）。走查注入用。 */
    fun sampleUnknown(): SupervisionSnapshot = SupervisionSnapshot(
        tasks = emptyList(),
        instances = emptyList(),
        claims = emptyList(),
        quotas = emptyList(),
        nextAfterSeq = 0,
        unauthorized = false,
        authUnknown = true,
    )
}

/** supervision_snapshot 的一页快照（只读）。 */
data class SupervisionSnapshot(
    val tasks: List<SupervisionTask>,
    val instances: List<SupervisionInstance>,
    val claims: List<SupervisionClaim>,
    val quotas: List<SupervisionQuota>,
    val nextAfterSeq: Long,
    /** 越权项目：全空 + true；正常空数据：全空 + false。 */
    val unauthorized: Boolean,
    /** 授权未知：authorized 缺失/类型错误时 true，四组数据已被解析层丢弃。 */
    val authUnknown: Boolean,
)

/** 快照内一项任务（平台 owner_view 的子集，只读呈现用）。 */
data class SupervisionTask(
    val id: String,
    val state: String,
    val stateLabel: String,
    val assignee: String?,
    val claimedBy: String?,
    val leaseUntilSeconds: Double?,
    val verdict: String?,
    val feedback: String?,
    val decisionReason: String?,
    val reworkPending: Boolean,
    val branch: String?,
    val commit: String?,
    val prUrl: String?,
    val version: Int,
    val createdAtSeconds: Double,
    val updatedAtSeconds: Double,
)

/** 快照内一个席位实例。 */
data class SupervisionInstance(
    val agentId: String,
    val alias: String?,
    val state: String,
    val lastHeartbeatSeconds: Double,
    /** S1 字段：服务端给的 age_seconds，未合入前为 null。 */
    val ageSeconds: Double?,
    /** S1 字段：服务端给的 fresh，未合入前为 null。 */
    val fresh: Boolean?,
)

/** 认领聚合（一席位一状态一计数）。 */
data class SupervisionClaim(
    val agentId: String?,
    val state: String,
    val count: Int,
)

/** 席位额度自报（未报时 quota 与 lastReportSeconds 均为 null）。 */
data class SupervisionQuota(
    val agentId: String,
    val quota: String?,
    val lastReportSeconds: Double?,
)

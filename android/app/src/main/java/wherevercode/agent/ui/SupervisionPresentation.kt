package wherevercode.agent.ui

import wherevercode.agent.core.team.SupervisionClaim
import wherevercode.agent.core.team.SupervisionInstance
import wherevercode.agent.core.team.SupervisionQuota
import wherevercode.agent.core.team.SupervisionSnapshot
import wherevercode.agent.core.team.SupervisionSnapshotLogic
import wherevercode.agent.core.team.SupervisionTask

/**
 * S3 只读监督页 · 呈现映射（纯逻辑，无 Android 依赖，单测直覆盖）。
 *
 * 把平台 supervision_snapshot 的一页快照映射成监督页直接可渲染的行模型：
 * 任务（状态标签＋卡住原因＋租约剩余＋返工标记）、实例（新鲜/陈旧＋年龄）、
 * 认领聚合、额度（未报如实“未知”）。无权态只出标注、不出任何行，
 * 与“无数据”严格区分（见 SupervisionSnapshot 的 unauthorized 口径）。
 * 本文件不发请求、不调写工具；快照从哪来（平台消费方）由接入层负责。
 */
object SupervisionPresentation {

    /** 心跳年龄粗粒度呈现：无有效心跳返回“无心跳记录”。 */
    fun heartbeatAgeText(instance: SupervisionInstance, nowSeconds: Double): String {
        if (instance.lastHeartbeatSeconds <= 0) return "无心跳记录"
        val age = (instance.ageSeconds ?: (nowSeconds - instance.lastHeartbeatSeconds)).toLong()
        if (age < 0) return "刚刚"
        return when {
            age < 60 -> "${age} 秒前"
            age < 3600 -> "${age / 60} 分钟前"
            age < 86400 -> "${age / 3600} 小时前"
            else -> "${age / 86400} 天前"
        }
    }

    fun taskRow(task: SupervisionTask, nowSeconds: Double): SupervisionTaskRow = SupervisionTaskRow(
        id = task.id,
        ownerLine = listOfNotNull(task.claimedBy ?: task.assignee).firstOrNull() ?: "",
        stateLabel = task.stateLabel,
        stuckReason = SupervisionSnapshotLogic.stuckReason(task),
        leaseText = SupervisionSnapshotLogic.leaseRemainingText(task.leaseUntilSeconds, nowSeconds),
        reworkPending = task.reworkPending,
        branch = task.branch,
    )

    fun instanceRow(instance: SupervisionInstance, nowSeconds: Double): SupervisionInstanceRow =
        SupervisionInstanceRow(
            agentId = instance.agentId,
            alias = instance.alias,
            state = instance.state,
            stale = SupervisionSnapshotLogic.isStaleInstance(instance, nowSeconds),
            ageText = heartbeatAgeText(instance, nowSeconds),
        )

    fun quotaRow(quota: SupervisionQuota): SupervisionQuotaRow = SupervisionQuotaRow(
        agentId = quota.agentId,
        label = SupervisionSnapshotLogic.quotaLabel(quota),
    )

    fun claimLine(claim: SupervisionClaim): String =
        "${claim.agentId ?: "未归属"} · ${claim.state} ×${claim.count}"

    /** 一页快照 → 监督页行模型。无权/未知：标注为真且各行皆空。 */
    fun page(snapshot: SupervisionSnapshot, nowSeconds: Double): SupervisionPageModel {
        if (snapshot.authUnknown) {
            return SupervisionPageModel(
                unauthorized = false,
                authUnknown = true,
                tasks = emptyList(),
                instances = emptyList(),
                claimLines = emptyList(),
                quotas = emptyList(),
            )
        }
        if (snapshot.unauthorized) {
            return SupervisionPageModel(
                unauthorized = true,
                tasks = emptyList(),
                instances = emptyList(),
                claimLines = emptyList(),
                quotas = emptyList(),
            )
        }
        return SupervisionPageModel(
            unauthorized = false,
            tasks = snapshot.tasks.map { taskRow(it, nowSeconds) },
            instances = snapshot.instances.map { instanceRow(it, nowSeconds) },
            claimLines = snapshot.claims.map { claimLine(it) },
            quotas = snapshot.quotas.map { quotaRow(it) },
        )
    }
}

/** 监督页一页的行模型（只读）。 */
data class SupervisionPageModel(
    val unauthorized: Boolean,
    val authUnknown: Boolean = false,
    val tasks: List<SupervisionTaskRow>,
    val instances: List<SupervisionInstanceRow>,
    val claimLines: List<String>,
    val quotas: List<SupervisionQuotaRow>,
)

data class SupervisionTaskRow(
    val id: String,
    val ownerLine: String,
    val stateLabel: String,
    val stuckReason: String,
    val leaseText: String,
    val reworkPending: Boolean,
    val branch: String?,
)

data class SupervisionInstanceRow(
    val agentId: String,
    val alias: String?,
    val state: String,
    val stale: Boolean,
    val ageText: String,
)

data class SupervisionQuotaRow(
    val agentId: String,
    val label: String,
)

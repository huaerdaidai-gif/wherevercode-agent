import Foundation

/// S3 只读监督页 · 呈现映射（纯逻辑，单测直覆盖）。
///
/// 把平台 supervision_snapshot 的一页快照映射成监督页直接可渲染的行模型：
/// 任务（状态标签＋卡住原因＋租约剩余＋返工标记）、实例（新鲜/陈旧＋年龄）、
/// 认领聚合、额度（未报如实“未知”）。无权态只出标注、不出任何行，
/// 与“无数据”严格区分（见 SupervisionSnapshot 的 unauthorized 口径）。
/// 本文件不发请求、不调写工具；快照从哪来（平台消费方）由接入层负责。
/// 与安卓 SupervisionPresentation.kt 同构，双端口径一致。
enum SupervisionPresentation {

    /// 心跳年龄粗粒度呈现：无有效心跳返回“无心跳记录”。
    static func heartbeatAgeText(_ instance: SupervisionInstance, nowSeconds: Double) -> String {
        if instance.lastHeartbeatSeconds <= 0 { return "无心跳记录" }
        let age = Int(instance.ageSeconds ?? (nowSeconds - instance.lastHeartbeatSeconds))
        if age < 0 { return "刚刚" }
        if age < 60 { return "\(age) 秒前" }
        if age < 3600 { return "\(age / 60) 分钟前" }
        if age < 86400 { return "\(age / 3600) 小时前" }
        return "\(age / 86400) 天前"
    }

    static func taskRow(_ task: SupervisionTask, nowSeconds: Double) -> SupervisionTaskRow {
        SupervisionTaskRow(
            id: task.id,
            ownerLine: task.claimedBy ?? task.assignee ?? "",
            stateLabel: task.stateLabel,
            stuckReason: SupervisionSnapshotLogic.stuckReason(task),
            leaseText: SupervisionSnapshotLogic.leaseRemainingText(leaseUntilSeconds: task.leaseUntilSeconds, nowSeconds: nowSeconds),
            reworkPending: task.reworkPending,
            branch: task.branch
        )
    }

    static func instanceRow(_ instance: SupervisionInstance, nowSeconds: Double) -> SupervisionInstanceRow {
        SupervisionInstanceRow(
            agentId: instance.agentId,
            alias: instance.alias,
            state: instance.state,
            stale: SupervisionSnapshotLogic.isStaleInstance(instance, nowSeconds: nowSeconds),
            ageText: heartbeatAgeText(instance, nowSeconds: nowSeconds)
        )
    }

    static func quotaRow(_ quota: SupervisionQuota) -> SupervisionQuotaRow {
        SupervisionQuotaRow(agentId: quota.agentId, label: SupervisionSnapshotLogic.quotaLabel(quota))
    }

    static func claimLine(_ claim: SupervisionClaim) -> String {
        "\(claim.agentId ?? "未归属") · \(claim.state) ×\(claim.count)"
    }

    /// 一页快照 → 监督页行模型。无权/未知：标注为真且各行皆空。
    static func page(_ snapshot: SupervisionSnapshot, nowSeconds: Double) -> SupervisionPageModel {
        if snapshot.unauthorized {
            return SupervisionPageModel(unauthorized: true, tasks: [], instances: [], claimLines: [], quotas: [])
        }
        if snapshot.authUnknown {
            return SupervisionPageModel(unauthorized: false, authUnknown: true, tasks: [], instances: [], claimLines: [], quotas: [])
        }
        return SupervisionPageModel(
            unauthorized: false,
            tasks: snapshot.tasks.map { taskRow($0, nowSeconds: nowSeconds) },
            instances: snapshot.instances.map { instanceRow($0, nowSeconds: nowSeconds) },
            claimLines: snapshot.claims.map { claimLine($0) },
            quotas: snapshot.quotas.map { quotaRow($0) }
        )
    }
}

/// 监督页一页的行模型（只读）。
struct SupervisionPageModel {
    let unauthorized: Bool
    var authUnknown: Bool = false
    let tasks: [SupervisionTaskRow]
    let instances: [SupervisionInstanceRow]
    let claimLines: [String]
    let quotas: [SupervisionQuotaRow]
}

struct SupervisionTaskRow {
    let id: String
    let ownerLine: String
    let stateLabel: String
    let stuckReason: String
    let leaseText: String
    let reworkPending: Bool
    let branch: String?
}

struct SupervisionInstanceRow {
    let agentId: String
    let alias: String?
    let state: String
    let stale: Bool
    let ageText: String
}

struct SupervisionQuotaRow {
    let agentId: String
    let label: String
}

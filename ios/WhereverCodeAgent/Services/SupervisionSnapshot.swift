import Foundation

/// S3 只读监督控制台 · 快照数据模型（纯逻辑，单测直覆盖）。
/// 对应平台 supervision_snapshot 契约（见 docs/S3_SUPERVISION_INVENTORY.md）：
/// tasks（owner_view）、events 游标、instances、claims 聚合、quotas。
/// 本文件只定义数据形状与呈现口径，不发任何写操作、不调任何写工具。
///
/// 新鲜度口径（S3 首批声明）：S1 的 ageSeconds/fresh 尚未合入 main，
/// 本批以实例 lastHeartbeatSeconds 与 now 的差值判定陈旧（阈值
/// staleAfterSeconds）；S1 合入后切到服务端 fresh 字段。
/// 无权态与无数据态严格区分：越权项目快照全空且 unauthorized
/// 为 true，界面据此标注“无权”而不是“无数据”。
/// 与安卓 SupervisionSnapshot.kt 同构，双端口径一致。
enum SupervisionSnapshotLogic {

    /// 实例心跳超过该秒数未更新即判陈旧（S1 合入前口径）。
    static let staleAfterSeconds: Double = 120.0

    /// 未自报额度时的呈现（契约：未报一律 unknown）。
    static let quotaUnknownLabel = "未知"

    /// 额度呈现：未报/空白一律“未知”，否则原文。
    static func quotaLabel(_ quota: SupervisionQuota) -> String {
        let trimmed = quota.quota?.trimmingCharacters(in: .whitespacesAndNewlines)
        if let trimmed, !trimmed.isEmpty { return trimmed }
        return quotaUnknownLabel
    }

    /// 租约剩余呈现：无租约返回空串；已过返回“租约已过期”；
    /// 未过按分钟/小时/天粗粒度呈现（精确时间由界面另显）。
    static func leaseRemainingText(leaseUntilSeconds: Double?, nowSeconds: Double) -> String {
        guard let leaseUntilSeconds, leaseUntilSeconds > 0 else { return "" }
        let remaining = Int(leaseUntilSeconds - nowSeconds)
        if remaining <= 0 { return "租约已过期" }
        if remaining < 3600 { return "剩 \(remaining / 60) 分钟" }
        if remaining < 86400 { return "剩 \(remaining / 3600) 小时" }
        return "剩 \(remaining / 86400) 天"
    }

    /// 卡住原因（监督语境逐任务呈现）：优先裁定理由，其次反馈，
    /// 再次裁定结论；三者皆空返回空串——不编造原因。
    static func stuckReason(_ task: SupervisionTask) -> String {
        for candidate in [task.decisionReason, task.feedback, task.verdict] {
            let trimmed = candidate?.trimmingCharacters(in: .whitespacesAndNewlines)
            if let trimmed, !trimmed.isEmpty { return trimmed }
        }
        return ""
    }

    /// 实例是否陈旧：S1 的 fresh 字段在位时以它为准；否则按心跳时间
    /// 差判定；无有效心跳时间视为陈旧（无存活证据，不冒充新鲜）。
    static func isStaleInstance(
        _ instance: SupervisionInstance,
        nowSeconds: Double,
        staleAfterSeconds: Double = SupervisionSnapshotLogic.staleAfterSeconds
    ) -> Bool {
        if let fresh = instance.fresh { return !fresh }
        if instance.lastHeartbeatSeconds <= 0 { return true }
        let age = instance.ageSeconds ?? (nowSeconds - instance.lastHeartbeatSeconds)
        return age > staleAfterSeconds
    }

    /// 三态样本：正常（均有值，实例新鲜）。走查注入用，非线上数据。
    static func sampleNormal(nowSeconds: Double) -> SupervisionSnapshot {
        SupervisionSnapshot(
            tasks: [
                SupervisionTask(
                    id: "sample-task-1",
                    state: "claimed",
                    stateLabel: "执行中",
                    assignee: "sample-agent",
                    claimedBy: "sample-agent",
                    leaseUntilSeconds: nowSeconds + 3600,
                    verdict: nil,
                    feedback: nil,
                    decisionReason: nil,
                    reworkPending: false,
                    branch: "task/sample-task-1",
                    commit: "0000000000000000000000000000000000000000",
                    prUrl: nil,
                    version: 1,
                    createdAtSeconds: nowSeconds - 600,
                    updatedAtSeconds: nowSeconds - 60
                ),
            ],
            instances: [
                SupervisionInstance(
                    agentId: "sample-agent",
                    alias: "示例席位",
                    state: "online",
                    lastHeartbeatSeconds: nowSeconds - 10,
                    ageSeconds: 10.0,
                    fresh: true
                ),
            ],
            claims: [SupervisionClaim(agentId: "sample-agent", state: "claimed", count: 1)],
            quotas: [SupervisionQuota(agentId: "sample-agent", quota: "剩 120 次", lastReportSeconds: nowSeconds - 60)],
            nextAfterSeq: 1,
            unauthorized: false,
            authUnknown: false
        )
    }

    /// 三态样本：陈旧（实例不新鲜、租约已过）。走查注入用，非线上数据。
    static func sampleStale(nowSeconds: Double) -> SupervisionSnapshot {
        SupervisionSnapshot(
            tasks: [
                SupervisionTask(
                    id: "sample-task-2",
                    state: "claimed",
                    stateLabel: "执行中",
                    assignee: "sample-agent",
                    claimedBy: "sample-agent",
                    leaseUntilSeconds: nowSeconds - 300,
                    verdict: nil,
                    feedback: "等 review",
                    decisionReason: "等待审查结论",
                    reworkPending: true,
                    branch: "task/sample-task-2",
                    commit: nil,
                    prUrl: nil,
                    version: 3,
                    createdAtSeconds: nowSeconds - 7200,
                    updatedAtSeconds: nowSeconds - 3600
                ),
            ],
            instances: [
                SupervisionInstance(
                    agentId: "sample-agent",
                    alias: "示例席位",
                    state: "online",
                    lastHeartbeatSeconds: nowSeconds - 3600,
                    ageSeconds: 3600.0,
                    fresh: false
                ),
            ],
            claims: [SupervisionClaim(agentId: "sample-agent", state: "claimed", count: 1)],
            quotas: [SupervisionQuota(agentId: "sample-agent", quota: nil, lastReportSeconds: nil)],
            nextAfterSeq: 2,
            unauthorized: false,
            authUnknown: false
        )
    }

    /// 三态样本：无权（全空 + 无权标注，与“无数据”区分）。走查注入用，非线上数据。
    static func sampleUnauthorized() -> SupervisionSnapshot {
        SupervisionSnapshot(
            tasks: [],
            instances: [],
            claims: [],
            quotas: [],
            nextAfterSeq: 0,
            unauthorized: true,
            authUnknown: false
        )
    }

    /// 样本：授权未知（服务端未明确返回 authorized，数据不展示）。走查注入用。
    static func sampleUnknown() -> SupervisionSnapshot {
        SupervisionSnapshot(
            tasks: [],
            instances: [],
            claims: [],
            quotas: [],
            nextAfterSeq: 0,
            unauthorized: false,
            authUnknown: true
        )
    }
}

/// supervision_snapshot 的一页快照（只读）。
struct SupervisionSnapshot {
    let tasks: [SupervisionTask]
    let instances: [SupervisionInstance]
    let claims: [SupervisionClaim]
    let quotas: [SupervisionQuota]
    let nextAfterSeq: Int64
    /// 越权项目：全空 + true；正常空数据：全空 + false。
    let unauthorized: Bool
    /// 授权未知：authorized 缺失/类型错误时 true，四组数据已被解析层丢弃。
    let authUnknown: Bool
}

/// 快照内一项任务（平台 owner_view 的子集，只读呈现用）。
struct SupervisionTask {
    let id: String
    let state: String
    let stateLabel: String
    let assignee: String?
    let claimedBy: String?
    let leaseUntilSeconds: Double?
    let verdict: String?
    let feedback: String?
    let decisionReason: String?
    let reworkPending: Bool
    let branch: String?
    let commit: String?
    let prUrl: String?
    let version: Int
    let createdAtSeconds: Double
    let updatedAtSeconds: Double
}

/// 快照内一个席位实例。
struct SupervisionInstance {
    let agentId: String
    let alias: String?
    let state: String
    let lastHeartbeatSeconds: Double
    /// S1 字段：服务端给的 age_seconds，未合入前为 nil。
    let ageSeconds: Double?
    /// S1 字段：服务端给的 fresh，未合入前为 nil。
    let fresh: Bool?
}

/// 认领聚合（一席位一状态一计数）。
struct SupervisionClaim {
    let agentId: String?
    let state: String
    let count: Int
}

/// 席位额度自报（未报时 quota 与 lastReportSeconds 均为 nil）。
struct SupervisionQuota {
    let agentId: String
    let quota: String?
    let lastReportSeconds: Double?
}

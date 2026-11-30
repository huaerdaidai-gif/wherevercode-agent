import Foundation

/// S3 只读监督控制台 · supervision_snapshot 线格式解析（纯函数，单测直覆盖）。
///
/// 线格式以平台候选实现为准（owner_view / seat_instances 行 /
/// claim_aggregates / quotas），与安卓 SupervisionWireParser.kt 同构：
/// - 任务：task_id、state_label、assignee_name/claimed_by_name（缺名回落 id）、
///   lease_until、verdict/feedback/decision_reason、rework_pending、branch、
///   commit、pr_url、version、created_at/updated_at。
/// - 实例：seat_instances 原行——只有 last_seen，没有 age_seconds/fresh；
///   两者留空，呈现层按心跳年龄推导（S1 合入后切换服务端值）。
/// - 认领：按**频道**聚合 {channel_id, state, n}（不是按 Agent），
///   group 槽位存 channel_id，呈现文案据此读。
/// - 额度：quota 恒为 "unknown"、真实自报在 last_report.quota_text；
///   有自报文本用文本，否则归 nil（呈现层显示“未知”）。
/// - 无权：只认服务端显式 authorized 字段——未授权 project 返回
///   authorized=false＋全空数组；字段缺失（旧服务端）不猜，按有权
///   处理，避免把「有权但暂无数据」误报无权（S3 审查修正）。
///   requestedProject 参数保留兼容调用点，不再参与无权判定。
enum SupervisionWireParser {

    static func parse(_ root: [String: Any], requestedProject: Bool) -> SupervisionSnapshot {
        let tasks = parseTasks(root)
        let instances = parseInstances(root)
        let claims = parseClaims(root)
        let quotas = parseQuotas(root)
        let unauthorized = (root["authorized"] as? Bool) == false
        return SupervisionSnapshot(
            tasks: tasks,
            instances: instances,
            claims: claims,
            quotas: quotas,
            nextAfterSeq: int64(root["next_after_seq"]),
            unauthorized: unauthorized
        )
    }

    private static func parseTasks(_ root: [String: Any]) -> [SupervisionTask] {
        (root["tasks"] as? [[String: Any]] ?? []).compactMap { o in
            let id = string(o["task_id"])
            guard !id.isEmpty else { return nil }
            let state = string(o["state"])
            return SupervisionTask(
                id: id,
                state: state,
                stateLabel: string(o["state_label"]).isEmpty ? state : string(o["state_label"]),
                assignee: stringOrNil(o["assignee_name"]) ?? stringOrNil(o["assignee_id"]),
                claimedBy: stringOrNil(o["claimed_by_name"]) ?? stringOrNil(o["claimed_by_id"]),
                leaseUntilSeconds: doubleOrNil(o["lease_until"]),
                verdict: stringOrNil(o["verdict"]),
                feedback: stringOrNil(o["feedback"]),
                decisionReason: stringOrNil(o["decision_reason"]),
                reworkPending: (o["rework_pending"] as? NSNumber)?.boolValue ?? false,
                branch: stringOrNil(o["branch"]),
                commit: stringOrNil(o["commit"]),
                prUrl: stringOrNil(o["pr_url"]),
                version: (o["version"] as? NSNumber)?.intValue ?? 1,
                createdAtSeconds: double(o["created_at"]),
                updatedAtSeconds: double(o["updated_at"])
            )
        }
    }

    private static func parseInstances(_ root: [String: Any]) -> [SupervisionInstance] {
        (root["instances"] as? [[String: Any]] ?? []).compactMap { o in
            let agentId = string(o["agent_id"])
            guard !agentId.isEmpty else { return nil }
            return SupervisionInstance(
                agentId: agentId,
                alias: stringOrNil(o["alias"]),
                state: string(o["state"]),
                lastHeartbeatSeconds: double(o["last_seen"]),
                ageSeconds: nil,
                fresh: nil
            )
        }
    }

    private static func parseClaims(_ root: [String: Any]) -> [SupervisionClaim] {
        (root["claims"] as? [[String: Any]] ?? []).map { o in
            SupervisionClaim(
                agentId: stringOrNil(o["channel_id"]),
                state: string(o["state"]),
                count: (o["n"] as? NSNumber)?.intValue ?? 0
            )
        }
    }

    private static func parseQuotas(_ root: [String: Any]) -> [SupervisionQuota] {
        (root["quotas"] as? [[String: Any]] ?? []).compactMap { o in
            let agentId = string(o["agent_id"])
            guard !agentId.isEmpty else { return nil }
            let report = o["last_report"] as? [String: Any]
            var quota: String? = nil
            if let text = report.flatMap({ stringOrNil($0["quota_text"]) }) {
                quota = text
            } else if let raw = o["quota"] as? String, !raw.isEmpty, raw != "unknown" {
                quota = raw
            } else if let number = o["quota"] as? NSNumber {
                quota = "剩 \(number.intValue) 次"
            }
            return SupervisionQuota(
                agentId: agentId,
                quota: quota,
                lastReportSeconds: report.flatMap { doubleOrNil($0["reported_at"]) }
            )
        }
    }

    private static func string(_ value: Any?) -> String {
        (value as? String) ?? ""
    }

    private static func stringOrNil(_ value: Any?) -> String? {
        guard let text = value as? String, !text.isEmpty else { return nil }
        return text
    }

    private static func double(_ value: Any?) -> Double {
        (value as? NSNumber)?.doubleValue ?? 0
    }

    private static func doubleOrNil(_ value: Any?) -> Double? {
        (value as? NSNumber)?.doubleValue
    }

    private static func int64(_ value: Any?) -> Int64 {
        (value as? NSNumber)?.int64Value ?? 0
    }
}

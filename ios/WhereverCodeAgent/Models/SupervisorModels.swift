// WhereverCode Agent — iOS
//
// 席位监督卡数据模型。字段口径与安卓 Compose 版本一致：
// presence（last_action_at、实例状态）、current_task（标题/状态/领取时间/
// 租约到期/最后进度时间）、queued_count，以及由时间阈值派生的
// stalled（>900 秒无进度）和 lease_expiring（租约 <600 秒）。
//
// 本文件只做容错解析与派生状态，不直接调用平台工具；取数接线见集成说明。

import Foundation

public enum SupervisorSpec {
    /// 超过该秒数没有进度视为停摆。
    public static let stalledAfterSeconds: TimeInterval = 900
    /// 租约剩余时间少于该秒数视为即将到期。
    public static let leaseExpiringBeforeSeconds: TimeInterval = 600
}

public struct SupervisorCurrentTask: Identifiable, Equatable, Sendable {
    public let id: String
    public let title: String
    public let status: String
    public let claimedAt: Date?
    public let leaseExpiresAt: Date?
    public let lastProgressAt: Date?

    public init(
        id: String,
        title: String,
        status: String,
        claimedAt: Date?,
        leaseExpiresAt: Date?,
        lastProgressAt: Date?
    ) {
        self.id = id
        self.title = title
        self.status = status
        self.claimedAt = claimedAt
        self.leaseExpiresAt = leaseExpiresAt
        self.lastProgressAt = lastProgressAt
    }

    public init?(dict: [String: Any]) {
        let id = SupervisorJson.string(dict, keys: ["task_id", "id"])
        guard let id, !id.isEmpty else { return nil }
        self.id = id
        self.title = SupervisorJson.string(dict, keys: ["title"]) ?? ""
        self.status = SupervisorJson.string(dict, keys: ["status", "state", "state_label"]) ?? ""
        self.claimedAt = SupervisorJson.date(dict, keys: ["claimed_at", "claimed_at_epoch"])
        self.leaseExpiresAt = SupervisorJson.date(dict, keys: ["lease_expires_at", "lease_until", "lease_expires_at_epoch"])
        self.lastProgressAt = SupervisorJson.date(dict, keys: ["last_progress_at", "progress_at", "last_progress_at_epoch"])
    }
}

public struct SupervisorSeat: Identifiable, Equatable, Sendable {
    public let id: String
    public let name: String
    public let presenceState: String?
    public let lastActionAt: Date?
    public let currentTask: SupervisorCurrentTask?
    public let queuedCount: Int

    public init(
        id: String,
        name: String,
        presenceState: String?,
        lastActionAt: Date?,
        currentTask: SupervisorCurrentTask?,
        queuedCount: Int
    ) {
        self.id = id
        self.name = name
        self.presenceState = presenceState
        self.lastActionAt = lastActionAt
        self.currentTask = currentTask
        self.queuedCount = queuedCount
    }

    /// 有当前任务，且最后进度时间距当前超过 900 秒。
    public var stalled: Bool {
        guard let currentTask, let lastProgressAt = currentTask.lastProgressAt else { return false }
        return Date().timeIntervalSince(lastProgressAt) > SupervisorSpec.stalledAfterSeconds
    }

    /// 租约仍有效，但剩余时间不足 600 秒。
    public var leaseExpiring: Bool {
        guard let leaseExpiresAt = currentTask?.leaseExpiresAt else { return false }
        let remaining = leaseExpiresAt.timeIntervalSinceNow
        return remaining > 0 && remaining <= SupervisorSpec.leaseExpiringBeforeSeconds
    }

    public init?(dict: [String: Any]) {
        let id = SupervisorJson.string(dict, keys: ["seat_id", "agent_id", "id"])
        guard let id, !id.isEmpty else { return nil }
        self.id = id
        self.name = SupervisorJson.string(dict, keys: ["seat_name", "agent_name", "name"]) ?? id

        let presence = SupervisorJson.object(dict, keys: ["presence"])
        self.presenceState = SupervisorJson.string(presence, keys: ["state", "status"])
        self.lastActionAt = SupervisorJson.date(presence, keys: ["last_action_at", "last_seen", "last_action_at_epoch"])

        if let taskDict = SupervisorJson.object(dict, keys: ["current_task"]) {
            self.currentTask = SupervisorCurrentTask(dict: taskDict)
        } else {
            self.currentTask = nil
        }
        self.queuedCount = SupervisorJson.int(dict, keys: ["queued_count", "queued"])
    }

    public static func list(from dict: [String: Any]) -> [SupervisorSeat] {
        guard let raw = SupervisorJson.array(dict, keys: ["seats"]) else { return [] }
        return raw.compactMap(SupervisorSeat.init(dict:))
    }
}

public enum SupervisorTime {
    public static func minutesAgo(_ date: Date?, now: Date = Date()) -> String {
        guard let date else { return "—" }
        let elapsed = max(0, now.timeIntervalSince(date))
        let minutes = Int(elapsed / 60)
        if minutes < 1 { return "刚刚" }
        return "\(minutes) 分钟前"
    }
}

/// 容错解析辅助：服务端缺字段时回落空值，不抛解析异常、不伪造默认在线状态。
enum SupervisorJson {
    static func string(_ dict: [String: Any]?, keys: [String]) -> String? {
        guard let dict else { return nil }
        for key in keys {
            if let value = dict[key] as? String, !value.isEmpty { return value }
        }
        return nil
    }

    static func int(_ dict: [String: Any]?, keys: [String]) -> Int {
        guard let dict else { return 0 }
        for key in keys {
            if let number = dict[key] as? NSNumber { return number.intValue }
            if let value = dict[key] as? String, let number = Double(value) { return Int(number) }
        }
        return 0
    }

    static func object(_ dict: [String: Any]?, keys: [String]) -> [String: Any]? {
        guard let dict else { return nil }
        for key in keys {
            if let value = dict[key] as? [String: Any] { return value }
        }
        return nil
    }

    static func array(_ dict: [String: Any]?, keys: [String]) -> [[String: Any]]? {
        guard let dict else { return nil }
        for key in keys {
            if let value = dict[key] as? [[String: Any]] { return value }
        }
        return nil
    }

    static func date(_ dict: [String: Any]?, keys: [String]) -> Date? {
        guard let dict else { return nil }
        for key in keys {
            if let number = dict[key] as? NSNumber {
                let seconds = number.doubleValue
                return seconds > 0 ? Date(timeIntervalSince1970: seconds) : nil
            }
            if let text = dict[key] as? String, let seconds = Double(text) {
                return seconds > 0 ? Date(timeIntervalSince1970: seconds) : nil
            }
        }
        return nil
    }
}

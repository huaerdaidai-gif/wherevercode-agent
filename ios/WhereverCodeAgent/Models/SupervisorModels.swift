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
    public let turnState: String?
    public let stage: String?
    public let stepsTotal: Int?
    public let stepsDone: Int?
    public let currentStep: String?
    public let version: Int?
    public let decisionReason: String?
    public let updatedAt: Date?
    public let channelId: String?
    public let assigneeId: String?
    public let assigneeName: String?

    public var verifiedProgressPercent: Int? {
        guard let stepsTotal, stepsTotal > 0, let stepsDone, (0...stepsTotal).contains(stepsDone) else { return nil }
        return Int((100.0 * Double(stepsDone) / Double(stepsTotal)).rounded(.toNearestOrEven))
    }

    public init(
        id: String,
        title: String,
        status: String,
        claimedAt: Date?,
        leaseExpiresAt: Date?,
        lastProgressAt: Date?,
        turnState: String? = nil,
        stage: String? = nil,
        stepsTotal: Int? = nil,
        stepsDone: Int? = nil,
        currentStep: String? = nil,
        version: Int? = nil,
        decisionReason: String? = nil,
        updatedAt: Date? = nil,
        channelId: String? = nil,
        assigneeId: String? = nil,
        assigneeName: String? = nil
    ) {
        self.id = id
        self.title = title
        self.status = status
        self.claimedAt = claimedAt
        self.leaseExpiresAt = leaseExpiresAt
        self.lastProgressAt = lastProgressAt
        self.turnState = turnState
        self.stage = stage
        self.stepsTotal = stepsTotal
        self.stepsDone = stepsDone
        self.currentStep = currentStep
        self.version = version
        self.decisionReason = decisionReason
        self.updatedAt = updatedAt
        self.channelId = channelId
        self.assigneeId = assigneeId
        self.assigneeName = assigneeName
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
        self.turnState = nil
        self.stage = nil
        self.stepsTotal = nil
        self.stepsDone = nil
        self.currentStep = nil
        self.version = SupervisorJson.optionalInt(dict, keys: ["version"])
        self.decisionReason = SupervisorJson.string(dict, keys: ["decision_reason"])
        self.updatedAt = SupervisorJson.date(dict, keys: ["updated_at"])
        self.channelId = SupervisorJson.string(dict, keys: ["channel_id"])
        self.assigneeId = SupervisorJson.string(dict, keys: ["assignee_id"])
        self.assigneeName = SupervisorJson.string(dict, keys: ["assignee_name"])
    }
}

public struct SupervisorSeat: Identifiable, Equatable, Sendable {
    public let id: String
    public let name: String
    public let presenceState: String?
    public let lastActionAt: Date?
    public let currentTask: SupervisorCurrentTask?
    public let queuedCount: Int
    public let turnState: String?
    public let stage: String?
    public let deviceId: String?
    public let deviceName: String?
    public let lastReportAt: Date?
    public let stepsTotal: Int?
    public let stepsDone: Int?
    public let currentStep: String?
    public let progressMessage: String?
    public let turnLastActivityAt: Date?
    public let turnStale: Bool
    public let turnPaused: Bool
    public let turnOnline: Bool?
    public let turnHealthy: Bool?
    public let agentKind: String?
    public let turnTaskId: String?
    public let cardStalled: Bool?
    public let cardLeaseExpiring: Bool?

    public var verifiedProgressPercent: Int? {
        guard let stepsTotal, stepsTotal > 0, let stepsDone, (0...stepsTotal).contains(stepsDone) else { return nil }
        return Int((100.0 * Double(stepsDone) / Double(stepsTotal)).rounded(.toNearestOrEven))
    }

    public var displayTurnState: String? {
        if turnStale { return "stale" }
        if turnPaused { return "paused" }
        if let turnState, !turnState.isEmpty { return turnState }
        guard let currentTask else { return "idle" }
        if currentTask.status.lowercased() == "claimed" {
            return (stepsDone ?? currentTask.stepsDone ?? 0) > 0
                || !(currentStep ?? currentTask.currentStep ?? "").isEmpty ? "running" : "accepted"
        }
        return SupervisorTurnMapping.fromTaskStatus(currentTask.status.lowercased())
    }

    public var displayStage: String? { stage?.isEmpty == false ? stage : nil }

    public init(
        id: String,
        name: String,
        presenceState: String?,
        lastActionAt: Date?,
        currentTask: SupervisorCurrentTask?,
        queuedCount: Int,
        turnState: String? = nil,
        stage: String? = nil,
        deviceId: String? = nil,
        deviceName: String? = nil,
        lastReportAt: Date? = nil,
        stepsTotal: Int? = nil,
        stepsDone: Int? = nil,
        currentStep: String? = nil,
        progressMessage: String? = nil,
        turnLastActivityAt: Date? = nil,
        turnStale: Bool = false,
        turnPaused: Bool = false,
        turnOnline: Bool? = nil,
        turnHealthy: Bool? = nil,
        agentKind: String? = nil,
        turnTaskId: String? = nil,
        cardStalled: Bool? = nil,
        cardLeaseExpiring: Bool? = nil
    ) {
        self.id = id
        self.name = name
        self.presenceState = presenceState
        self.lastActionAt = lastActionAt
        self.currentTask = currentTask
        self.queuedCount = queuedCount
        self.turnState = turnState
        self.stage = stage
        self.deviceId = deviceId
        self.deviceName = deviceName
        self.lastReportAt = lastReportAt
        self.stepsTotal = stepsTotal
        self.stepsDone = stepsDone
        self.currentStep = currentStep
        self.progressMessage = progressMessage
        self.turnLastActivityAt = turnLastActivityAt
        self.turnStale = turnStale
        self.turnPaused = turnPaused
        self.turnOnline = turnOnline
        self.turnHealthy = turnHealthy
        self.agentKind = agentKind
        self.turnTaskId = turnTaskId
        self.cardStalled = cardStalled
        self.cardLeaseExpiring = cardLeaseExpiring
    }

    /// 有当前任务，且最后进度时间距当前超过 900 秒。
    public var stalled: Bool {
        if let cardStalled { return cardStalled }
        guard let currentTask, let lastProgressAt = currentTask.lastProgressAt else { return false }
        return Date().timeIntervalSince(lastProgressAt) > SupervisorSpec.stalledAfterSeconds
    }

    /// 租约仍有效，但剩余时间不足 600 秒。
    public var leaseExpiring: Bool {
        if let cardLeaseExpiring { return cardLeaseExpiring }
        guard let leaseExpiresAt = currentTask?.leaseExpiresAt else { return false }
        let remaining = leaseExpiresAt.timeIntervalSinceNow
        return remaining > 0 && remaining < SupervisorSpec.leaseExpiringBeforeSeconds
    }

    public init?(dict: [String: Any]) {
        let id = SupervisorJson.string(dict, keys: ["seat_id", "agent_id", "id"])
        guard let id, !id.isEmpty else { return nil }
        self.id = id
        self.name = SupervisorJson.string(dict, keys: ["seat_name", "agent_name", "name"]) ?? id

        let presence = SupervisorJson.object(dict, keys: ["presence"])
        let turn = SupervisorJson.object(dict, keys: ["turn"])
        // Both counts must come from the same declared snapshot object before a percentage is shown.
        let stepSource = [turn].compactMap { $0 }.first {
            SupervisorJson.optionalInt($0, keys: ["steps_total"]) != nil
                && SupervisorJson.optionalInt($0, keys: ["steps_done"]) != nil
        }
        self.presenceState = SupervisorJson.string(presence, keys: ["state", "status"])
            ?? SupervisorJson.bool(turn, key: "online").map { $0 ? "online" : "offline" }
        self.lastActionAt = SupervisorJson.date(presence, keys: ["last_action_at", "last_seen", "last_action_at_epoch"])

        if let taskDict = SupervisorJson.object(dict, keys: ["current_task"]) {
            self.currentTask = SupervisorCurrentTask(dict: taskDict)
        } else {
            self.currentTask = nil
        }
        self.queuedCount = SupervisorJson.int(dict, keys: ["queued_count", "queued"])
        self.turnState = SupervisorJson.string(turn, keys: ["state"])
        self.stage = SupervisorJson.string(turn, keys: ["stage"])
        self.deviceId = SupervisorJson.string(turn, keys: ["device_id"])
        self.deviceName = SupervisorJson.string(turn, keys: ["device_name"])
        self.lastReportAt = SupervisorJson.date(turn, keys: ["last_report_at"])
        self.stepsTotal = SupervisorJson.optionalInt(stepSource, keys: ["steps_total"])
        self.stepsDone = SupervisorJson.optionalInt(stepSource, keys: ["steps_done"])
        self.currentStep = SupervisorJson.string(turn, keys: ["current_step"])
        self.progressMessage = SupervisorJson.string(turn, keys: ["message"])
        self.turnLastActivityAt = SupervisorJson.date(turn, keys: ["last_activity_at"])
        self.turnStale = SupervisorJson.bool(turn, key: "stale") ?? false
        self.turnPaused = SupervisorJson.bool(turn, key: "paused") ?? false
        self.turnOnline = SupervisorJson.bool(turn, key: "online")
        self.turnHealthy = SupervisorJson.bool(turn, key: "healthy")
        self.agentKind = SupervisorJson.string(turn, keys: ["agent_kind"])
        self.turnTaskId = SupervisorJson.string(turn, keys: ["task_id"])
        self.cardStalled = SupervisorJson.bool(dict, key: "stalled")
        self.cardLeaseExpiring = SupervisorJson.bool(dict, key: "lease_expiring")
    }

    public static func list(from dict: [String: Any]) -> [SupervisorSeat] {
        guard let raw = SupervisorJson.array(dict, keys: ["cards"]) else { return [] }
        return raw.compactMap(SupervisorSeat.init(dict:))
    }

    public static func deviceGroups(from dict: [String: Any]) -> [SupervisorDeviceGroup] {
        guard let raw = SupervisorJson.array(dict, keys: ["device_groups"]) else { return [] }
        return raw.compactMap(SupervisorDeviceGroup.init(dict:))
    }
}

public struct SupervisorDeviceGroup: Identifiable, Equatable, Sendable {
    public let id: String
    public let name: String
    public let online: Bool?
    public let healthy: Bool?
    public let agentCount: Int
    public let activeAgentCount: Int
    public let lastReportAt: Date?
    public let stale: Bool
    public let agents: [SupervisorDeviceAgent]

    public init?(dict: [String: Any]) {
        guard let id = SupervisorJson.string(dict, keys: ["device_id"]), !id.isEmpty else { return nil }
        self.id = id
        self.name = SupervisorJson.string(dict, keys: ["device_name"]) ?? id
        self.online = SupervisorJson.bool(dict, key: "online")
        self.healthy = SupervisorJson.bool(dict, key: "healthy")
        self.agentCount = SupervisorJson.int(dict, keys: ["agent_count"])
        self.activeAgentCount = SupervisorJson.int(dict, keys: ["active_agent_count"])
        self.lastReportAt = SupervisorJson.date(dict, keys: ["last_report_at"])
        self.stale = SupervisorJson.bool(dict, key: "stale") ?? false
        self.agents = SupervisorJson.array(dict, keys: ["agents"])?.compactMap(SupervisorDeviceAgent.init(dict:)) ?? []
    }
}

public struct SupervisorDeviceAgent: Identifiable, Equatable, Sendable {
    public let id: String
    public let name: String
    public let state: String?
    public let stage: String?
    public let stepsTotal: Int?
    public let stepsDone: Int?
    public let currentStep: String?
    public let message: String?
    public let taskId: String?

    public var verifiedProgressPercent: Int? {
        guard let stepsTotal, stepsTotal > 0, let stepsDone, (0...stepsTotal).contains(stepsDone) else { return nil }
        return Int((100.0 * Double(stepsDone) / Double(stepsTotal)).rounded(.toNearestOrEven))
    }

    public init?(dict: [String: Any]) {
        guard let id = SupervisorJson.string(dict, keys: ["agent_id", "id"]), !id.isEmpty else { return nil }
        self.id = id
        self.name = SupervisorJson.string(dict, keys: ["agent_name", "name"]) ?? id
        self.state = SupervisorJson.string(dict, keys: ["state"])
        self.stage = SupervisorJson.string(dict, keys: ["stage"])
        self.stepsTotal = SupervisorJson.optionalInt(dict, keys: ["steps_total"])
        self.stepsDone = SupervisorJson.optionalInt(dict, keys: ["steps_done"])
        self.currentStep = SupervisorJson.string(dict, keys: ["current_step"])
        self.message = SupervisorJson.string(dict, keys: ["message"])
        self.taskId = SupervisorJson.string(dict, keys: ["task_id"])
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

    static func bool(_ dict: [String: Any]?, key: String) -> Bool? {
        guard let dict, let value = dict[key] else { return nil }
        if let value = value as? Bool { return value }
        if let value = value as? NSNumber { return value.boolValue }
        return nil
    }

    static func optionalInt(_ dict: [String: Any]?, keys: [String]) -> Int? {
        guard let dict else { return nil }
        for key in keys {
            if let number = dict[key] as? NSNumber { return number.intValue }
            if let value = dict[key] as? String, let number = Int(value) { return number }
        }
        return nil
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

// MARK: - 派生态与汇总（定稿设计：GPT 信息架构 + 图形化卡面）

/// 席位在看板上的展示态。优先级：停摆 > 租约将尽 > 任务状态 > 排队 > 闲置。
public enum SupervisorTurnMapping {
    public static func fromTaskStatus(_ status: String) -> String? {
        switch status.lowercased() {
        // Queued does not prove this seat has been assigned the task.
        case "queued": return "idle"
        case "claimed": return "accepted"
        case "submitted", "needs_decision", "rework": return "review_ready"
        case "reviewing", "review": return "reviewing"
        case "approved": return "approved"
        case "done", "completed": return "completed"
        case "cancelled": return "cancelled"
        case "failed": return "failed"
        case "assigned", "requeued": return "dispatched"
        case "working": return "running"
        case "blocked": return "waiting_blocked"
        default: return nil
        }
    }

    public static func label(_ state: String?) -> String? {
        guard let state else { return nil }
        switch state.lowercased() {
        case "idle": return "空闲"
        case "dispatched": return "已派发"
        case "accepted": return "已认领"
        case "preparing": return "准备中"
        case "running": return "执行中"
        case "waiting_blocked": return "阻塞等待"
        case "review_ready": return "待审核/决策"
        case "reviewing": return "审核中"
        case "approved": return "审核通过"
        case "completed": return "已完成"
        case "failed": return "失败"
        case "cancelled": return "已取消"
        case "paused": return "已暂停"
        case "stale": return "报告滞后"
        default: return state
        }
    }
}

public enum SupervisorSeatState: String, Equatable, Sendable {
    case stalled
    case leaseExpiring
    case working
    case reviewing
    case needsDecision
    case queued
    case idle

    public var label: String {
        switch self {
        case .stalled: return "停摆"
        case .leaseExpiring: return "租约将尽"
        case .working: return "执行中"
        case .reviewing: return "待审"
        case .needsDecision: return "待决"
        case .queued: return "排队"
        case .idle: return "闲置"
        }
    }

    /// 列表排序权重：越小越靠前（异常先行）。
    public var sortPriority: Int {
        switch self {
        case .stalled: return 0
        case .leaseExpiring: return 1
        case .needsDecision: return 2
        case .reviewing: return 3
        case .working: return 4
        case .queued: return 5
        case .idle: return 6
        }
    }

    /// 是否属于「异常」筛选（停摆或租约将尽）。
    public var isAbnormal: Bool { self == .stalled || self == .leaseExpiring }
}

public extension SupervisorSeat {
    var displayState: SupervisorSeatState {
        if stalled { return .stalled }
        if leaseExpiring { return .leaseExpiring }
        guard let task = currentTask else {
            return queuedCount > 0 ? .queued : .idle
        }
        switch task.status {
        case "reviewing": return .reviewing
        case "needs_decision": return .needsDecision
        case "queued": return .queued
        default: return .working
        }
    }

    /// 进度新鲜度 0...1：最后进度距今越久越低；900 秒归零（与停摆阈值同口径）。
    /// 这是时间新鲜度，不是任务完成百分比——平台没有百分比数据源，不许冒充。
    var progressFreshness: Double? {
        guard let lastProgressAt = currentTask?.lastProgressAt else { return nil }
        let age = Date().timeIntervalSince(lastProgressAt)
        if age <= 0 { return 1 }
        return max(0, 1 - age / SupervisorSpec.stalledAfterSeconds)
    }

    /// 租约剩余占整个租约窗口（领取→到期）的比例 0...1；缺领取时间返回 nil。
    var leaseFraction: Double? {
        guard let task = currentTask,
              let claimedAt = task.claimedAt,
              let leaseExpiresAt = task.leaseExpiresAt else { return nil }
        let window = leaseExpiresAt.timeIntervalSince(claimedAt)
        guard window > 0 else { return nil }
        let remaining = leaseExpiresAt.timeIntervalSinceNow
        return min(1, max(0, remaining / window))
    }

    static func sortedForBoard(_ seats: [SupervisorSeat]) -> [SupervisorSeat] {
        seats.sorted {
            if $0.displayState.sortPriority != $1.displayState.sortPriority {
                return $0.displayState.sortPriority < $1.displayState.sortPriority
            }
            return $0.name.localizedCompare($1.name) == .orderedAscending
        }
    }
}

/// 看板汇总：席位总数 + 按任务状态计的任务数 + 停摆席位数。
/// 任务状态口径与平台一致：claimed=执行中、reviewing=待审、
/// needs_decision=待决、queued=排队。
public struct SupervisorSummary: Equatable, Sendable {
    public let totalSeats: Int
    public let workingTasks: Int
    public let reviewingTasks: Int
    public let needsDecisionTasks: Int
    public let queuedTasks: Int
    public let stalledSeats: Int

    public init(totalSeats: Int, workingTasks: Int, reviewingTasks: Int,
                needsDecisionTasks: Int, queuedTasks: Int, stalledSeats: Int) {
        self.totalSeats = totalSeats
        self.workingTasks = workingTasks
        self.reviewingTasks = reviewingTasks
        self.needsDecisionTasks = needsDecisionTasks
        self.queuedTasks = queuedTasks
        self.stalledSeats = stalledSeats
    }

    public static let empty = SupervisorSummary(
        totalSeats: 0, workingTasks: 0, reviewingTasks: 0,
        needsDecisionTasks: 0, queuedTasks: 0, stalledSeats: 0)
}

/// provider 一次取回的完整快照。
public struct SupervisorSnapshot: Equatable, Sendable {
    public let seats: [SupervisorSeat]
    public let summary: SupervisorSummary
    public let deviceGroups: [SupervisorDeviceGroup]

    public init(seats: [SupervisorSeat], summary: SupervisorSummary, deviceGroups: [SupervisorDeviceGroup] = []) {
        self.seats = seats
        self.summary = summary
        self.deviceGroups = deviceGroups
    }
}

/// 席位详情页的任务轨迹点：优先用 get_task 的真实事件，
/// 取不到事件时由任务字段合成（领取/最后进度/租约到期），合成点会标明。
public struct SupervisorTaskEvent: Identifiable, Equatable, Sendable {
    public let id: String
    public let label: String
    public let at: Date?
    public let isAlert: Bool
    public let synthesized: Bool

    public init(id: String, label: String, at: Date?, isAlert: Bool = false, synthesized: Bool = false) {
        self.id = id
        self.label = label
        self.at = at
        self.isAlert = isAlert
        self.synthesized = synthesized
    }
}

public extension SupervisorTime {
    /// 倒计时文案：65 秒 -> "01:05"，3661 秒 -> "1:01:01"，过期 -> "已过期"。
    static func countdown(_ interval: TimeInterval) -> String {
        if interval <= 0 { return "已过期" }
        let total = Int(interval)
        let hours = total / 3600
        let minutes = (total % 3600) / 60
        let seconds = total % 60
        if hours > 0 { return String(format: "%d:%02d:%02d", hours, minutes, seconds) }
        return String(format: "%02d:%02d", minutes, seconds)
    }

    /// 完整时间文案（详情页轨迹用）：MM-dd HH:mm。
    static func dateTime(_ date: Date?) -> String {
        guard let date else { return "—" }
        let formatter = DateFormatter()
        formatter.dateFormat = "MM-dd HH:mm"
        return formatter.string(from: date)
    }
}

// MARK: - 监督页执行动作（重排 / 转派 / 取消；与安卓及 server/v5 协调工具同口径）

public struct SupervisorChannelMember: Identifiable, Equatable, Hashable, Sendable {
    public let id: String
    public let name: String
    public let role: String?

    public init(id: String, name: String, role: String? = nil) {
        self.id = id
        self.name = name
        self.role = role
    }
}

public enum SupervisorTaskExecutionAction: String, CaseIterable, Identifiable, Equatable, Sendable {
    case requeue = "requeue_task"
    case reassign = "reassign_task"
    case cancel = "cancel_task"

    public var id: String { rawValue }
    public var toolName: String { rawValue }

    public var label: String {
        switch self {
        case .requeue: return "重排入队"
        case .reassign: return "转派席位"
        case .cancel: return "取消任务"
        }
    }

    public var isDangerous: Bool { self == .cancel }
}

public struct SupervisorTaskDetail: Equatable, Sendable {
    public let task: SupervisorCurrentTask
    public let events: [SupervisorTaskEvent]

    public init(task: SupervisorCurrentTask, events: [SupervisorTaskEvent]) {
        self.task = task
        self.events = events
    }
}

public struct SupervisorTaskActionResult: Equatable, Sendable {
    public let ok: Bool
    public let action: SupervisorTaskExecutionAction
    public let message: String
    public let newState: String?

    public init(ok: Bool, action: SupervisorTaskExecutionAction, message: String, newState: String? = nil) {
        self.ok = ok
        self.action = action
        self.message = message
        self.newState = newState
    }
}

/// 动作可用性矩阵（按任务状态与租约/裁定原因显隐，与安卓及 server/v5 coordinator_* 同口径）。
public enum SupervisorTaskActionMatrix {
    public static let dispatchedRequeueMinAgeSeconds: TimeInterval = 3600

    public static func canRequeue(_ task: SupervisorCurrentTask, now: Date = Date()) -> Bool {
        switch task.status.trimmingCharacters(in: .whitespacesAndNewlines).lowercased() {
        case "claimed":
            guard let leaseExpiresAt = task.leaseExpiresAt else { return false }
            return leaseExpiresAt <= now
        case "dispatched":
            guard let updatedAt = task.updatedAt else { return false }
            return now.timeIntervalSince(updatedAt) >= dispatchedRequeueMinAgeSeconds
        case "needs_decision":
            let reason = task.decisionReason?.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
            return reason == "released" && task.version != nil
        default:
            return false
        }
    }

    public static func canReassign(_ task: SupervisorCurrentTask) -> Bool {
        switch task.status.trimmingCharacters(in: .whitespacesAndNewlines).lowercased() {
        case "queued", "dispatched", "needs_decision":
            return true
        default:
            return false
        }
    }

    public static func canCancel(_ task: SupervisorCurrentTask) -> Bool {
        switch task.status.trimmingCharacters(in: .whitespacesAndNewlines).lowercased() {
        case "queued", "dispatched", "claimed", "needs_decision":
            return true
        default:
            return false
        }
    }

    public static func availableActions(for task: SupervisorCurrentTask, now: Date = Date()) -> [SupervisorTaskExecutionAction] {
        var actions: [SupervisorTaskExecutionAction] = []
        if canRequeue(task, now: now) { actions.append(.requeue) }
        if canReassign(task) { actions.append(.reassign) }
        if canCancel(task) { actions.append(.cancel) }
        return actions
    }
}

public enum SupervisorTaskActionPayload {
    public static func buildRequeueArgs(taskID: String, reason: String, expectedVersion: Int? = nil) throws -> [String: Any] {
        let cleanTaskID = taskID.trimmingCharacters(in: .whitespacesAndNewlines)
        let cleanReason = reason.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !cleanTaskID.isEmpty else {
            throw NSError(domain: "Supervisor", code: -10, userInfo: [NSLocalizedDescriptionKey: "task_id 不能为空"])
        }
        guard !cleanReason.isEmpty else {
            throw NSError(domain: "Supervisor", code: -11, userInfo: [NSLocalizedDescriptionKey: "重排理由不能为空"])
        }
        var args: [String: Any] = ["task_id": cleanTaskID, "reason": cleanReason]
        if let expectedVersion { args["expected_version"] = expectedVersion }
        return args
    }

    public static func buildCancelArgs(taskID: String, reason: String, expectedVersion: Int? = nil) throws -> [String: Any] {
        let cleanTaskID = taskID.trimmingCharacters(in: .whitespacesAndNewlines)
        let cleanReason = reason.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !cleanTaskID.isEmpty else {
            throw NSError(domain: "Supervisor", code: -10, userInfo: [NSLocalizedDescriptionKey: "task_id 不能为空"])
        }
        guard !cleanReason.isEmpty else {
            throw NSError(domain: "Supervisor", code: -12, userInfo: [NSLocalizedDescriptionKey: "取消理由不能为空"])
        }
        var args: [String: Any] = ["task_id": cleanTaskID, "reason": cleanReason]
        if let expectedVersion { args["expected_version"] = expectedVersion }
        return args
    }

    public static func buildReassignArgs(
        taskID: String,
        agentID: String,
        reason: String,
        expectedVersion: Int? = nil
    ) throws -> [String: Any] {
        let cleanTaskID = taskID.trimmingCharacters(in: .whitespacesAndNewlines)
        let cleanAgentID = agentID.trimmingCharacters(in: .whitespacesAndNewlines)
        let cleanReason = reason.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !cleanTaskID.isEmpty else {
            throw NSError(domain: "Supervisor", code: -10, userInfo: [NSLocalizedDescriptionKey: "task_id 不能为空"])
        }
        guard !cleanAgentID.isEmpty else {
            throw NSError(domain: "Supervisor", code: -13, userInfo: [NSLocalizedDescriptionKey: "新执行者不能为空"])
        }
        guard !cleanReason.isEmpty else {
            throw NSError(domain: "Supervisor", code: -14, userInfo: [NSLocalizedDescriptionKey: "转交理由不能为空"])
        }
        var args: [String: Any] = ["task_id": cleanTaskID, "agent": cleanAgentID, "reason": cleanReason]
        if let expectedVersion { args["expected_version"] = expectedVersion }
        return args
    }
}

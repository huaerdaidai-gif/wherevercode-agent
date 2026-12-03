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

    public var isNeedsDecision: Bool {
        status.lowercased() == "needs_decision"
    }

    public var isReviewing: Bool {
        status.lowercased() == "reviewing"
    }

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
        decisionReason: String? = nil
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
    public let pendingDecisions: [SupervisorDecisionTask]
    public let pendingReviews: [SupervisorDecisionTask]

    public init(
        seats: [SupervisorSeat],
        summary: SupervisorSummary,
        deviceGroups: [SupervisorDeviceGroup] = [],
        pendingDecisions: [SupervisorDecisionTask] = [],
        pendingReviews: [SupervisorDecisionTask] = []
    ) {
        self.seats = seats
        self.summary = summary
        self.deviceGroups = deviceGroups
        self.pendingDecisions = pendingDecisions
        self.pendingReviews = pendingReviews
    }
}

/// 机主对 needs_decision 云端任务的裁定动作（与平台 decide_task action 字段一致）。
public enum SupervisorDecisionAction: String, Equatable, Sendable {
    case done
    case cancel

    public var label: String {
        switch self {
        case .done: return "确认完成"
        case .cancel: return "取消任务"
        }
    }
}

/// 监督面待决/裁定云端任务模型（字段口径与平台 owner_view / 安卓端一致）。
public struct SupervisorDecisionTask: Identifiable, Equatable, Sendable {
    public let id: String
    public let title: String
    public let state: String
    public let stateLabel: String?
    public let goal: String?
    public let assigneeId: String?
    public let assigneeName: String?
    public let reviewerName: String?
    public let round: Int?
    public let maxRounds: Int?
    public let decisionReason: String?
    public let summary: String?
    public let branch: String?
    public let commit: String?
    public let version: Int?
    public let updatedAt: Date?

    public var isNeedsDecision: Bool {
        state.lowercased() == "needs_decision"
    }

    public var isReviewing: Bool {
        state.lowercased() == "reviewing"
    }

    public var isActionable: Bool {
        isNeedsDecision || isReviewing
    }

    public var displayStateLabel: String {
        switch state.lowercased() {
        case "needs_decision": return "待决"
        case "done": return "已完成"
        case "cancelled": return "已取消"
        case "claimed": return "执行中"
        case "reviewing": return "待审"
        case "approved": return "已通过"
        case "queued": return "排队"
        case "submitted": return "已提交"
        default:
            if let stateLabel, !stateLabel.isEmpty { return stateLabel }
            return state.isEmpty ? "未知" : state
        }
    }

    public var displayDecisionReason: String? {
        guard let raw = decisionReason?.trimmingCharacters(in: .whitespacesAndNewlines), !raw.isEmpty else {
            return nil
        }
        switch raw.lowercased() {
        case "no_reviewer": return "未指定审查者，等待机主决定"
        case "rounds_exceeded": return "已达最大返工轮次，等待机主决定"
        case "released": return "执行者已释放任务，等待机主决定"
        default: return raw
        }
    }

    public init(
        id: String,
        title: String,
        state: String,
        stateLabel: String? = nil,
        goal: String? = nil,
        assigneeId: String? = nil,
        assigneeName: String? = nil,
        reviewerName: String? = nil,
        round: Int? = nil,
        maxRounds: Int? = nil,
        decisionReason: String? = nil,
        summary: String? = nil,
        branch: String? = nil,
        commit: String? = nil,
        version: Int? = nil,
        updatedAt: Date? = nil
    ) {
        self.id = id
        self.title = title
        self.state = state
        self.stateLabel = stateLabel
        self.goal = goal
        self.assigneeId = assigneeId
        self.assigneeName = assigneeName
        self.reviewerName = reviewerName
        self.round = round
        self.maxRounds = maxRounds
        self.decisionReason = decisionReason
        self.summary = summary
        self.branch = branch
        self.commit = commit
        self.version = version
        self.updatedAt = updatedAt
    }

    public init?(dict: [String: Any]) {
        guard let id = SupervisorJson.string(dict, keys: ["task_id", "id"]), !id.isEmpty else { return nil }
        self.id = id
        self.title = SupervisorJson.string(dict, keys: ["title"]) ?? id
        self.state = SupervisorJson.string(dict, keys: ["state", "status"]) ?? ""
        self.stateLabel = SupervisorJson.string(dict, keys: ["state_label"])
        self.goal = SupervisorJson.string(dict, keys: ["goal"])
        self.assigneeId = SupervisorJson.string(dict, keys: ["assignee_id", "claimed_by_id"])
        self.assigneeName = SupervisorJson.string(dict, keys: ["assignee_name", "claimed_by_name"])
        self.reviewerName = SupervisorJson.string(dict, keys: ["reviewer_name", "reviewer_id"])
        self.round = SupervisorJson.optionalInt(dict, keys: ["round"])
        self.maxRounds = SupervisorJson.optionalInt(dict, keys: ["max_rounds"])
        self.decisionReason = SupervisorJson.string(dict, keys: ["decision_reason"])
        self.summary = SupervisorJson.string(dict, keys: ["summary"])
        self.branch = SupervisorJson.string(dict, keys: ["branch"])
        self.commit = SupervisorJson.string(dict, keys: ["commit", "commit_sha"])
        self.version = SupervisorJson.optionalInt(dict, keys: ["version"])
        self.updatedAt = SupervisorJson.date(dict, keys: ["updated_at", "created_at"])
    }

    public func withUpdatedState(_ newState: String) -> SupervisorDecisionTask {
        SupervisorDecisionTask(
            id: id,
            title: title,
            state: newState,
            stateLabel: nil,
            goal: goal,
            assigneeId: assigneeId,
            assigneeName: assigneeName,
            reviewerName: reviewerName,
            round: round,
            maxRounds: maxRounds,
            decisionReason: nil,
            summary: summary,
            branch: branch,
            commit: commit,
            version: version,
            updatedAt: Date()
        )
    }

    public static func list(from dict: [String: Any]) -> [SupervisorDecisionTask] {
        guard let raw = SupervisorJson.array(dict, keys: ["tasks"]) else { return [] }
        return raw.compactMap(SupervisorDecisionTask.init(dict:))
    }

    public static func mergePendingDecisions(
        listed: [SupervisorDecisionTask],
        seats: [SupervisorSeat]
    ) -> [SupervisorDecisionTask] {
        var seen = Set<String>()
        var result: [SupervisorDecisionTask] = []
        for task in listed where task.isNeedsDecision {
            if seen.insert(task.id).inserted {
                result.append(task)
            }
        }
        for seat in seats {
            guard let task = seat.currentTask, task.isNeedsDecision else { continue }
            if seen.insert(task.id).inserted {
                result.append(SupervisorDecisionTask(
                    id: task.id,
                    title: task.title.isEmpty ? task.id : task.title,
                    state: task.status,
                    assigneeId: seat.id,
                    assigneeName: seat.name,
                    decisionReason: task.decisionReason,
                    version: task.version,
                    updatedAt: task.lastProgressAt ?? task.claimedAt
                ))
            }
        }
        return result
    }

    public static func mergePendingReviews(
        listed: [SupervisorDecisionTask],
        seats: [SupervisorSeat]
    ) -> [SupervisorDecisionTask] {
        var seen = Set<String>()
        var result: [SupervisorDecisionTask] = []
        for task in listed where task.isReviewing {
            if seen.insert(task.id).inserted {
                result.append(task)
            }
        }
        for seat in seats {
            guard let task = seat.currentTask, task.isReviewing else { continue }
            if seen.insert(task.id).inserted {
                result.append(SupervisorDecisionTask(
                    id: task.id,
                    title: task.title.isEmpty ? task.id : task.title,
                    state: task.status,
                    assigneeId: seat.id,
                    assigneeName: seat.name,
                    version: task.version,
                    updatedAt: task.lastProgressAt ?? task.claimedAt
                ))
            }
        }
        return result
    }
}

/// 平台 decide_task 调用结果。
public struct SupervisorDecisionResult: Equatable, Sendable {
    public let taskId: String
    public let state: String
    public let task: SupervisorDecisionTask?

    public init(taskId: String, state: String, task: SupervisorDecisionTask? = nil) {
        self.taskId = taskId
        self.state = state
        self.task = task
    }
}

/// 裁定参数校验与严格白名单构造（与平台 decide_task schema 对齐）。
public enum SupervisorDecisionInput {
    public static let maxReasonChars = 2000

    public static func validateReason(_ rawReason: String) throws -> String {
        let trimmed = rawReason.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty else {
            throw NSError(domain: "SupervisorDecision", code: -10,
                          userInfo: [NSLocalizedDescriptionKey: "请填写裁定理由"])
        }
        guard trimmed.count <= maxReasonChars else {
            throw NSError(domain: "SupervisorDecision", code: -11,
                          userInfo: [NSLocalizedDescriptionKey: "裁定理由不能超过 \(maxReasonChars) 字"])
        }
        return trimmed
    }

    public static func buildArguments(
        taskID: String,
        action: SupervisorDecisionAction,
        rawReason: String,
        expectedVersion: Int? = nil
    ) throws -> [String: Any] {
        let cleanTaskID = taskID.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !cleanTaskID.isEmpty else {
            throw NSError(domain: "SupervisorDecision", code: -12,
                          userInfo: [NSLocalizedDescriptionKey: "任务编号不能为空"])
        }
        let cleanReason = try validateReason(rawReason)
        var args: [String: Any] = [
            "task_id": cleanTaskID,
            "action": action.rawValue,
            "reason": cleanReason,
        ]
        if let expectedVersion, expectedVersion > 0 {
            args["expected_version"] = expectedVersion
        }
        return args
    }

    public static func parseDecisionResult(
        fallbackTaskID: String,
        dict: [String: Any]
    ) throws -> SupervisorDecisionResult {
        if let ok = SupervisorJson.bool(dict, key: "ok"), !ok {
            let detail = SupervisorJson.string(dict, keys: ["error", "message", "detail"]) ?? "平台拒绝了本次裁定"
            throw NSError(domain: "SupervisorDecision", code: -13,
                          userInfo: [NSLocalizedDescriptionKey: detail])
        }
        let task = SupervisorJson.object(dict, keys: ["task"]).flatMap(SupervisorDecisionTask.init(dict:))
        let state = SupervisorJson.string(dict, keys: ["state"]) ?? task?.state ?? ""
        guard !state.isEmpty else {
            throw NSError(domain: "SupervisorDecision", code: -14,
                          userInfo: [NSLocalizedDescriptionKey: "平台未返回裁定后的任务状态"])
        }
        return SupervisorDecisionResult(
            taskId: task?.id ?? fallbackTaskID,
            state: state,
            task: task
        )
    }
}

/// 机主对 reviewing 云端任务的代审结论（与平台 submit_result verdict 字段一致）。
public enum SupervisorReviewVerdict: String, Equatable, Sendable {
    case approve
    case changesRequested = "changes_requested"

    public var label: String {
        switch self {
        case .approve: return "审查通过"
        case .changesRequested: return "要求修改"
        }
    }
}

/// 平台审查子单（kind=review）快照。
public struct SupervisorReviewSubtask: Identifiable, Equatable, Sendable {
    public let id: String
    public let parentId: String?
    public let kind: String
    public let state: String
    public let assigneeId: String?
    public let assigneeName: String?
    public let round: Int?
    public let version: Int?
    public let commit: String?

    public var isQueued: Bool {
        state.lowercased() == "queued"
    }

    public var isClaimed: Bool {
        state.lowercased() == "claimed"
    }

    public var isActiveForReview: Bool {
        (kind.isEmpty || kind.lowercased() == "review") && (isQueued || isClaimed)
    }

    public init(
        id: String,
        parentId: String? = nil,
        kind: String = "review",
        state: String = "",
        assigneeId: String? = nil,
        assigneeName: String? = nil,
        round: Int? = nil,
        version: Int? = nil,
        commit: String? = nil
    ) {
        self.id = id
        self.parentId = parentId
        self.kind = kind
        self.state = state
        self.assigneeId = assigneeId
        self.assigneeName = assigneeName
        self.round = round
        self.version = version
        self.commit = commit
    }

    public init?(dict: [String: Any]) {
        guard let id = SupervisorJson.string(dict, keys: ["task_id", "id"]), !id.isEmpty else { return nil }
        self.id = id
        self.parentId = SupervisorJson.string(dict, keys: ["parent_id", "parent_task_id"])
        self.kind = SupervisorJson.string(dict, keys: ["kind"]) ?? "review"
        self.state = SupervisorJson.string(dict, keys: ["state", "status"]) ?? ""
        self.assigneeId = SupervisorJson.string(dict, keys: ["assignee_id", "reviewer_id"])
        self.assigneeName = SupervisorJson.string(dict, keys: ["assignee_name", "reviewer_name"])
        self.round = SupervisorJson.optionalInt(dict, keys: ["round"])
        self.version = SupervisorJson.optionalInt(dict, keys: ["version"])
        self.commit = SupervisorJson.string(dict, keys: ["commit", "commit_sha"])
    }
}

/// 领取审查子单后获得的绑定凭证。
public struct SupervisorReviewClaim: Equatable, Sendable {
    public let reviewTaskId: String
    public let executionGeneration: Int
    public let executionNonce: String
    public let version: Int?

    public init(reviewTaskId: String, executionGeneration: Int, executionNonce: String, version: Int? = nil) {
        self.reviewTaskId = reviewTaskId
        self.executionGeneration = executionGeneration
        self.executionNonce = executionNonce
        self.version = version
    }
}

/// 经审查子单提交审查结论的结果。
public struct SupervisorReviewResult: Equatable, Sendable {
    public let workTaskId: String
    public let reviewTaskId: String
    public let verdict: SupervisorReviewVerdict
    public let state: String
    public let note: String?
    public let executionGeneration: Int?

    public init(
        workTaskId: String,
        reviewTaskId: String,
        verdict: SupervisorReviewVerdict,
        state: String,
        note: String? = nil,
        executionGeneration: Int? = nil
    ) {
        self.workTaskId = workTaskId
        self.reviewTaskId = reviewTaskId
        self.verdict = verdict
        self.state = state
        self.note = note
        self.executionGeneration = executionGeneration
    }
}

/// 审查参数校验、白名单构造与响应解析（与平台 list_tasks / claim_task / submit_result 对齐）。
public enum SupervisorReviewInput {
    public static let maxFeedbackChars = 8000

    public static func validateFeedback(_ rawFeedback: String) throws -> String {
        let trimmed = rawFeedback.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty else {
            throw NSError(domain: "SupervisorReview", code: -20,
                          userInfo: [NSLocalizedDescriptionKey: "请填写审查意见"])
        }
        guard trimmed.count <= maxFeedbackChars else {
            throw NSError(domain: "SupervisorReview", code: -21,
                          userInfo: [NSLocalizedDescriptionKey: "审查意见不能超过 \(maxFeedbackChars) 字"])
        }
        return trimmed
    }

    public static func buildListReviewSubtasksArguments(workTaskID: String) throws -> [String: Any] {
        let cleanID = workTaskID.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !cleanID.isEmpty else {
            throw NSError(domain: "SupervisorReview", code: -22,
                          userInfo: [NSLocalizedDescriptionKey: "任务编号不能为空"])
        }
        return [
            "kind": "review",
            "parent_task_id": cleanID,
            "limit": 20,
        ]
    }

    public static func buildClaimReviewArguments(
        reviewTaskID: String,
        expectedVersion: Int? = nil
    ) throws -> [String: Any] {
        let cleanID = reviewTaskID.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !cleanID.isEmpty else {
            throw NSError(domain: "SupervisorReview", code: -23,
                          userInfo: [NSLocalizedDescriptionKey: "审查子单编号不能为空"])
        }
        var args: [String: Any] = ["task_id": cleanID]
        if let expectedVersion, expectedVersion > 0 {
            args["expected_version"] = expectedVersion
        }
        return args
    }

    public static func buildSubmitVerdictArguments(
        reviewTaskID: String,
        verdict: SupervisorReviewVerdict,
        rawFeedback: String,
        executionGeneration: Int,
        executionNonce: String,
        expectedVersion: Int? = nil
    ) throws -> [String: Any] {
        let cleanID = reviewTaskID.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !cleanID.isEmpty else {
            throw NSError(domain: "SupervisorReview", code: -24,
                          userInfo: [NSLocalizedDescriptionKey: "审查子单编号不能为空"])
        }
        let cleanFeedback = try validateFeedback(rawFeedback)
        guard executionGeneration > 0 else {
            throw NSError(domain: "SupervisorReview", code: -25,
                          userInfo: [NSLocalizedDescriptionKey: "缺少有效的审查子单执行代次（execution_generation）"])
        }
        let cleanNonce = executionNonce.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !cleanNonce.isEmpty else {
            throw NSError(domain: "SupervisorReview", code: -26,
                          userInfo: [NSLocalizedDescriptionKey: "缺少有效的审查子单执行凭证（execution_nonce）"])
        }
        var args: [String: Any] = [
            "task_id": cleanID,
            "verdict": verdict.rawValue,
            "summary": cleanFeedback,
            "execution_generation": executionGeneration,
            "execution_nonce": cleanNonce,
        ]
        if let expectedVersion, expectedVersion > 0 {
            args["expected_version"] = expectedVersion
        }
        return args
    }

    public static func parseSubtasks(from dict: [String: Any]) -> [SupervisorReviewSubtask] {
        guard let raw = SupervisorJson.array(dict, keys: ["tasks"]) else { return [] }
        return raw.compactMap(SupervisorReviewSubtask.init(dict:))
    }

    /// 挑选当前活跃的审查子单：优先 queued，其次 claimed；同状态取轮次最新。
    public static func pickActiveReviewSubtask(from subtasks: [SupervisorReviewSubtask]) throws -> SupervisorReviewSubtask {
        let active = subtasks.filter { $0.isActiveForReview }
        let queued = active.filter { $0.isQueued }.max { ($0.round ?? 0) < ($1.round ?? 0) }
        if let queued { return queued }
        let claimed = active.filter { $0.isClaimed }.max { ($0.round ?? 0) < ($1.round ?? 0) }
        if let claimed { return claimed }
        throw NSError(domain: "SupervisorReview", code: -27,
                      userInfo: [NSLocalizedDescriptionKey: "未找到该任务的待审审查子单（可能已完成审查或已作废）"])
    }

    public static func parseClaim(
        fallbackReviewTaskID: String,
        dict: [String: Any]
    ) throws -> SupervisorReviewClaim {
        if let ok = SupervisorJson.bool(dict, key: "ok"), !ok {
            let detail = SupervisorJson.string(dict, keys: ["error", "message", "detail"]) ?? "领取审查子单失败"
            throw NSError(domain: "SupervisorReview", code: -28,
                          userInfo: [NSLocalizedDescriptionKey: detail])
        }
        let taskDict = SupervisorJson.object(dict, keys: ["task"])
        let reviewID = SupervisorJson.string(taskDict, keys: ["task_id", "id"]) ?? fallbackReviewTaskID
        let generation = SupervisorJson.optionalInt(dict, keys: ["execution_generation"])
            ?? SupervisorJson.optionalInt(taskDict, keys: ["execution_generation", "attempt"])
            ?? 0
        let nonce = SupervisorJson.string(dict, keys: ["execution_nonce"]) ?? ""
        guard generation > 0, !nonce.isEmpty else {
            throw NSError(
                domain: "SupervisorReview",
                code: -29,
                userInfo: [
                    NSLocalizedDescriptionKey: "平台未签发本次审查子单的执行凭证（execution_generation/execution_nonce），可能该审查子单已被其他会话领取；请等待租约过期或使用原会话提交"
                ]
            )
        }
        let version = SupervisorJson.optionalInt(taskDict, keys: ["version"])
            ?? SupervisorJson.optionalInt(dict, keys: ["version"])
        return SupervisorReviewClaim(
            reviewTaskId: reviewID,
            executionGeneration: generation,
            executionNonce: nonce,
            version: version
        )
    }

    public static func parseSubmitResult(
        workTaskID: String,
        reviewTaskID: String,
        verdict: SupervisorReviewVerdict,
        executionGeneration: Int,
        dict: [String: Any]
    ) throws -> SupervisorReviewResult {
        if let ok = SupervisorJson.bool(dict, key: "ok"), !ok {
            let detail = SupervisorJson.string(dict, keys: ["error", "message", "detail"]) ?? "平台拒绝了本次审查结论"
            throw NSError(domain: "SupervisorReview", code: -30,
                          userInfo: [NSLocalizedDescriptionKey: detail])
        }
        let state = SupervisorJson.string(dict, keys: ["state"]) ?? "done"
        let note = SupervisorJson.string(dict, keys: ["note"])
        return SupervisorReviewResult(
            workTaskId: workTaskID,
            reviewTaskId: reviewTaskID,
            verdict: verdict,
            state: state,
            note: note,
            executionGeneration: executionGeneration
        )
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

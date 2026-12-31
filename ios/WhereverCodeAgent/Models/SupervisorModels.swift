// WhereverCode Agent — iOS
//
// 席位监督卡数据模型。字段口径与安卓 Compose 版本一致：
// presence（last_action_at、实例状态）、current_task（标题/状态/领取时间/
// 租约到期/最后进度时间）、queued_count，以及由时间阈值派生的
// stalled（>300 秒无进度）和 lease_expiring（租约 <600 秒）。
//
// 本文件只做容错解析与派生状态，不直接调用平台工具；取数接线见集成说明。

import Foundation

public enum SupervisorSpec {
    /// 超过该秒数没有进度视为停摆。
    public static let stalledAfterSeconds: TimeInterval = 300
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
    public let latestProgressText: String?
    public let round: Int?
    public let updatedMinutesAgo: Int?
    public let taskStalled: Bool
    public let taskStalledMinutes: Int

    /// 逐单行文案：状态/轮次/距今/停摆（服务端 tasks 口径）。
    public var supervisionLine: String {
        var parts = [status.isEmpty ? "unknown" : status]
        if let who = assigneeName ?? assigneeId, !who.isEmpty { parts.append(who) }
        if let round { parts.append("round \(round)") }
        if let updatedMinutesAgo { parts.append("\(updatedMinutesAgo) 分钟前更新") }
        if taskStalled { parts.append("停摆 \(taskStalledMinutes) 分钟") }
        return parts.joined(separator: " · ")
    }

    public var isNeedsDecision: Bool {
        status.lowercased() == "needs_decision"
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
        decisionReason: String? = nil,
        updatedAt: Date? = nil,
        channelId: String? = nil,
        assigneeId: String? = nil,
        assigneeName: String? = nil,
        latestProgressText: String? = nil,
        round: Int? = nil,
        updatedMinutesAgo: Int? = nil,
        taskStalled: Bool = false,
        taskStalledMinutes: Int = 0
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
        self.latestProgressText = latestProgressText
        self.round = round
        self.updatedMinutesAgo = updatedMinutesAgo
        self.taskStalled = taskStalled
        self.taskStalledMinutes = max(0, taskStalledMinutes)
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
        self.assigneeId = SupervisorJson.string(dict, keys: ["display_assignee_id", "assignee_id"])
        self.assigneeName = SupervisorJson.string(dict, keys: ["assignee", "display_assignee_name", "assignee_name"])
        self.latestProgressText = SupervisorJson.string(dict, keys: ["latest_progress_text"])
        self.round = SupervisorJson.optionalInt(dict, keys: ["round"])
        self.updatedMinutesAgo = SupervisorJson.optionalInt(dict, keys: ["updated_minutes_ago"])
        self.taskStalled = SupervisorJson.bool(dict, key: "stalled") ?? false
        self.taskStalledMinutes = max(0, SupervisorJson.optionalInt(dict, keys: ["stalled_minutes"]) ?? 0)
    }
}

/// 服务端五类任务计数：排队/待审/僵尸/在办/待决，互不串算。
public struct SupervisorTaskCounts: Equatable, Sendable {
    public let queuedWork: Int
    public let pendingReview: Int
    public let zombieSubtask: Int
    public let inProgress: Int
    public let needsDecision: Int
    public init(queuedWork: Int = 0, pendingReview: Int = 0, zombieSubtask: Int = 0,
                inProgress: Int = 0, needsDecision: Int = 0) {
        self.queuedWork = queuedWork; self.pendingReview = pendingReview
        self.zombieSubtask = zombieSubtask; self.inProgress = inProgress
        self.needsDecision = needsDecision
    }
    public static func + (a: SupervisorTaskCounts, b: SupervisorTaskCounts) -> SupervisorTaskCounts {
        SupervisorTaskCounts(queuedWork: a.queuedWork + b.queuedWork,
            pendingReview: a.pendingReview + b.pendingReview,
            zombieSubtask: a.zombieSubtask + b.zombieSubtask,
            inProgress: a.inProgress + b.inProgress,
            needsDecision: a.needsDecision + b.needsDecision)
    }
    /// task_counts 优先，平铺 *_count 次之，旧字段最后；异常/负数 fail-safe。
    public static func parse(_ dict: [String: Any], task: SupervisorCurrentTask? = nil) -> SupervisorTaskCounts {
        let counts = SupervisorJson.object(dict, keys: ["task_counts"])
        // 旧服务端可能只有 turn.state（无 task_counts/current_task）：running 计在办、
        // reviewing 计待审；stale/paused 时 displayTurnState 已覆盖，不再计入。
        let turn = SupervisorJson.object(dict, keys: ["turn"])
        let turnState: String? = (SupervisorJson.bool(turn, key: "stale") == true
            || SupervisorJson.bool(turn, key: "paused") == true)
            ? nil
            : (SupervisorJson.string(turn, keys: ["state"]) ?? task?.turnState)?.lowercased()
        func pick(_ key: String, _ flat: String, _ legacy: () -> Int) -> Int {
            let raw = counts.flatMap { SupervisorJson.optionalInt($0, keys: [key]) }
                ?? SupervisorJson.optionalInt(dict, keys: [flat])
            return max(0, raw ?? legacy())
        }
        return SupervisorTaskCounts(
            queuedWork: pick("queued_work", "queued_work_count") {
                SupervisorJson.int(dict, keys: ["queued_count", "queued"]) },
            pendingReview: pick("pending_review", "pending_review_count") {
                max(SupervisorJson.int(dict, keys: ["reviewing_count"]),
                    SupervisorJson.array(dict, keys: ["reviewing_tasks"])?.count ?? 0,
                    (task?.status.lowercased() == "reviewing" || turnState == "reviewing") ? 1 : 0) },
            zombieSubtask: pick("zombie_subtask", "zombie_subtask_count") { 0 },
            inProgress: pick("in_progress", "in_progress_count") {
                (task?.status.lowercased() == "claimed" || turnState == "running") ? 1 : 0 },
            needsDecision: pick("needs_decision", "needs_decision_count") {
                task?.isNeedsDecision == true ? 1 : 0 })
    }
}

/// 派单全流程时间线事件（服务端 task_events 原文，含 pack/review 子单）。
public struct SupervisorTimelineEvent: Identifiable, Equatable, Sendable {
    public let seq: Int
    public let taskId: String
    public let at: Date?
    public let who: String
    public let kind: String
    public let text: String
    public var id: Int { seq }
}

/// 一张单的全流程：派单到审查结论，交单后不消失。
public struct SupervisorTimelineTask: Identifiable, Equatable, Sendable {
    public let id: String
    public let title: String
    public let state: String
    public let role: String
    public let updatedAt: Date?
    public let verdict: String?
    public let events: [SupervisorTimelineEvent]
    public let eventsTruncated: Bool
}

public struct SupervisorSeat: Identifiable, Equatable, Sendable {
    public let id: String
    public let name: String
    public let presenceState: String?
    public let lastActionAt: Date?
    public let currentTask: SupervisorCurrentTask?
    public let queuedCount: Int
    public let reviewingCount: Int
    public let reviewingTasks: [SupervisorCurrentTask]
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
    public let stalledMinutes: Int
    public let cardLeaseExpiring: Bool?
    public let lastToolName: String?
    public let activitySummary: String?
    public let reportStatus: String?
    public let taskCounts: SupervisorTaskCounts
    public let blockedCount: Int
    public let quotaText: String?
    public let wakeMethod: String?
    public let latestDeliveryText: String?
    public let anomalyCount: Int
    public let anomalyText: String?
    public let reviewerText: String?
    public let taskTimeline: [SupervisorTimelineTask]
    public let tasks: [SupervisorCurrentTask]

    /// 实时展示该席位当前在干什么；无任何汇报时返回 nil（绝不编造）。
    public func liveDoingText(liveItem: SupervisionLiveFeedItem? = nil) -> String? {
        if let text = liveItem?.displayText, !text.isEmpty { return text }
        if let step = currentStep, !step.isEmpty { return step }
        if let msg = progressMessage, !msg.isEmpty { return msg }
        if let prog = currentTask?.latestProgressText, !prog.isEmpty { return prog }
        if let summary = activitySummary, !summary.isEmpty { return summary }
        if let tool = lastToolName, !tool.isEmpty { return "调用工具 \(tool)" }
        return nil
    }

    /// 云席或静默席位未上报进度/工具/轮次时，如实标注无汇报。
    public func isUnreported(liveItem: SupervisionLiveFeedItem? = nil) -> Bool {
        if liveDoingText(liveItem: liveItem) != nil { return false }
        if reportStatus?.lowercased() == "no_report" { return true }
        return currentTask != nil
    }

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
        reviewingCount: Int = 0,
        reviewingTasks: [SupervisorCurrentTask] = [],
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
        stalledMinutes: Int = 0,
        cardLeaseExpiring: Bool? = nil,
        lastToolName: String? = nil,
        activitySummary: String? = nil,
        reportStatus: String? = nil,
        taskCounts: SupervisorTaskCounts? = nil,
        blockedCount: Int = 0,
        quotaText: String? = nil,
        wakeMethod: String? = nil,
        latestDeliveryText: String? = nil,
        anomalyCount: Int = 0,
        anomalyText: String? = nil,
        reviewerText: String? = nil,
        taskTimeline: [SupervisorTimelineTask] = [],
        tasks: [SupervisorCurrentTask] = []
    ) {
        self.id = id
        self.name = name
        self.presenceState = presenceState
        self.lastActionAt = lastActionAt
        self.currentTask = currentTask
        self.queuedCount = queuedCount
        self.reviewingCount = reviewingCount
        self.reviewingTasks = reviewingTasks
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
        self.stalledMinutes = max(0, stalledMinutes)
        self.cardLeaseExpiring = cardLeaseExpiring
        self.lastToolName = lastToolName
        self.activitySummary = activitySummary
        self.reportStatus = reportStatus
        self.taskCounts = taskCounts ?? SupervisorTaskCounts(
            queuedWork: queuedCount, pendingReview: reviewingCount)
        self.blockedCount = blockedCount
        self.quotaText = quotaText
        self.wakeMethod = wakeMethod
        self.latestDeliveryText = latestDeliveryText
        self.anomalyCount = anomalyCount
        self.anomalyText = anomalyText
        self.reviewerText = reviewerText
        self.taskTimeline = taskTimeline
        self.tasks = tasks
    }

    /// 有当前任务，且最后进度时间距当前超过 300 秒。
    public var stalled: Bool {
        if let cardStalled { return cardStalled }
        guard let currentTask, let lastProgressAt = currentTask.lastProgressAt else { return false }
        return Date().timeIntervalSince(lastProgressAt) > SupervisorSpec.stalledAfterSeconds
    }

    /// 服务端 stalled_minutes 优先；旧服务端缺字段时按最后进度本地推导。
    public var stalledText: String? {
        guard stalled else { return nil }
        let minutes = stalledMinutes > 0 ? stalledMinutes
            : currentTask?.lastProgressAt.map { Int(Date().timeIntervalSince($0) / 60) } ?? 0
        return "停摆 \(minutes) 分钟"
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
        let counts = SupervisorTaskCounts.parse(dict, task: self.currentTask)
        self.taskCounts = counts
        self.queuedCount = counts.queuedWork
        let reviewing = SupervisorJson.array(dict, keys: ["reviewing_tasks"]) ?? []
        self.reviewingTasks = reviewing.compactMap(SupervisorCurrentTask.init(dict:))
        self.reviewingCount = counts.pendingReview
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
        self.stalledMinutes = max(0, SupervisorJson.optionalInt(dict, keys: ["stalled_minutes"]) ?? 0)
        self.cardLeaseExpiring = SupervisorJson.bool(dict, key: "lease_expiring")
        self.lastToolName = SupervisorJson.string(presence, keys: ["last_tool", "tool_name"])
        self.activitySummary = SupervisorJson.string(dict, keys: ["activity_summary"])
        self.reportStatus = SupervisorJson.string(dict, keys: ["report_status"])
        self.blockedCount = max(0, SupervisorJson.optionalInt(dict, keys: ["blocked_count"])
            ?? SupervisorJson.array(dict, keys: ["blocked_tasks"])?.count ?? 0)
        self.quotaText = SupervisorJson.object(dict, keys: ["quota"])
            .flatMap { SupervisorJson.string($0, keys: ["quota_text"]) }
        self.wakeMethod = SupervisorJson.string(dict, keys: ["wake_method"])
        self.latestDeliveryText = SupervisorJson.object(dict, keys: ["latest_delivery"]).flatMap { d in
            let parts = [SupervisorJson.string(d, keys: ["title"]),
                         SupervisorJson.string(d, keys: ["verdict", "state"])].compactMap { $0 }
            return parts.isEmpty ? nil : parts.joined(separator: " · ") }
        self.anomalyCount = max(0, SupervisorJson.optionalInt(dict, keys: ["anomaly_count"])
            ?? SupervisorJson.array(dict, keys: ["anomalies"])?.count ?? 0)
        self.anomalyText = SupervisorJson.array(dict, keys: ["anomalies"])?.first.flatMap { a in
            let parts = [SupervisorJson.string(a, keys: ["type"]),
                         SupervisorJson.string(a, keys: ["reason"])].compactMap { $0 }
            return parts.isEmpty ? nil : parts.joined(separator: " · ") }
        self.reviewerText = reviewing.compactMap { t -> String? in
            guard let r = SupervisorJson.string(t, keys: ["reviewer_id"]) else { return nil }
            return SupervisorJson.bool(t, key: "review_consistent") == false ? "\(r)（不一致）" : r
        }.first
        self.taskTimeline = Self.parseTaskTimeline(dict)
        // 逐单列表：服务端 tasks 优先去重；旧服务端回落 current+reviewing。
        let parsedTasks = (SupervisorJson.array(dict, keys: ["tasks"]) ?? [])
            .compactMap(SupervisorCurrentTask.init(dict:))
        let source = parsedTasks.isEmpty
            ? ([self.currentTask].compactMap { $0 } + self.reviewingTasks)
            : parsedTasks
        var seen = Set<String>()
        self.tasks = source.filter { seen.insert($0.id).inserted }
    }

    /// task_timeline 解析：旧服务端缺字段时空表，不伪造流程。
    static func parseTaskTimeline(_ dict: [String: Any]) -> [SupervisorTimelineTask] {
        guard let raw = SupervisorJson.array(dict, keys: ["task_timeline"]) else { return [] }
        return raw.compactMap { t in
            guard let id = SupervisorJson.string(t, keys: ["task_id", "id"]), !id.isEmpty else { return nil }
            let events = (SupervisorJson.array(t, keys: ["events"]) ?? []).map { e in
                SupervisorTimelineEvent(
                    seq: SupervisorJson.optionalInt(e, keys: ["seq"]) ?? 0,
                    taskId: SupervisorJson.string(e, keys: ["task_id"]) ?? "",
                    at: SupervisorJson.date(e, keys: ["at"]),
                    who: SupervisorJson.string(e, keys: ["who"]) ?? "",
                    kind: SupervisorJson.string(e, keys: ["kind"]) ?? "",
                    text: SupervisorJson.string(e, keys: ["text"]) ?? "")
            }
            return SupervisorTimelineTask(
                id: id,
                title: SupervisorJson.string(t, keys: ["title"]) ?? "",
                state: SupervisorJson.string(t, keys: ["state", "status"]) ?? "",
                role: SupervisorJson.string(t, keys: ["role"]) ?? "",
                updatedAt: SupervisorJson.date(t, keys: ["updated_at"]),
                verdict: SupervisorJson.string(t, keys: ["verdict"]),
                events: events,
                eventsTruncated: SupervisorJson.bool(t, key: "events_truncated") ?? false)
        }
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
        case "running": return "在办"
        case "waiting_blocked": return "阻塞等待"
        case "review_ready": return "待审核/决策"
        case "reviewing": return "审核中"
        case "approved": return "审核通过"
        case "completed": return "已完成"
        case "failed": return "失败"
        case "cancelled": return "已停止"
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
        case .working: return "在办"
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

    /// 进度新鲜度 0...1：最后进度距今越久越低；300 秒归零（与停摆阈值同口径）。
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
    public let zombieTasks: Int
    public let stalledSeats: Int
    public let blockedTasks: Int
    public let leaseExpiringSeats: Int
    public let quotaSeats: Int
    public let wakeSeats: Int
    public let anomalyTasks: Int
    public let hasTaskCounts: Bool
    /// 服务端五类计数中缺失/无效的字段；非空时对应格为未知。
    public let missingTaskCountFields: [String]
    public static let allTaskCountFields = ["queued_work", "pending_review",
        "zombie_subtask", "in_progress", "needs_decision"]
    public var missingTaskCountsText: String? {
        missingTaskCountFields.isEmpty ? nil
            : "服务端计数未知：" + missingTaskCountFields.joined(separator: "、")
                + "（回退值不作完整计数）"
    }
    public var taskCounts: SupervisorTaskCounts {
        SupervisorTaskCounts(queuedWork: queuedTasks, pendingReview: reviewingTasks,
            zombieSubtask: zombieTasks, inProgress: workingTasks,
            needsDecision: needsDecisionTasks)
    }

    public init(totalSeats: Int, workingTasks: Int, reviewingTasks: Int,
                needsDecisionTasks: Int, queuedTasks: Int, stalledSeats: Int,
                zombieTasks: Int = 0, hasTaskCounts: Bool = false,
                blockedTasks: Int = 0, leaseExpiringSeats: Int = 0,
                quotaSeats: Int = 0, wakeSeats: Int = 0, anomalyTasks: Int = 0,
                missingTaskCountFields: [String] = SupervisorSummary.allTaskCountFields) {
        self.totalSeats = totalSeats
        self.workingTasks = workingTasks
        self.reviewingTasks = reviewingTasks
        self.needsDecisionTasks = needsDecisionTasks
        self.queuedTasks = queuedTasks
        self.zombieTasks = zombieTasks
        self.stalledSeats = stalledSeats
        self.hasTaskCounts = hasTaskCounts
        self.blockedTasks = blockedTasks
        self.leaseExpiringSeats = leaseExpiringSeats
        self.quotaSeats = quotaSeats
        self.wakeSeats = wakeSeats
        self.anomalyTasks = anomalyTasks
        self.missingTaskCountFields = missingTaskCountFields
    }

    public static let empty = SupervisorSummary(
        totalSeats: 0, workingTasks: 0, reviewingTasks: 0,
        needsDecisionTasks: 0, queuedTasks: 0, stalledSeats: 0)

    public static func from(dict: [String: Any]) -> SupervisorSummary? {
        let obj = SupervisorJson.object(dict, keys: ["summary"])
        let flatKeys = ["queued_work_count", "pending_review_count", "zombie_subtask_count",
                        "in_progress_count", "needs_decision_count"]
        let hasCounts = SupervisorJson.object(dict, keys: ["task_counts"]) != nil
            || (obj.flatMap { SupervisorJson.object($0, keys: ["task_counts"]) } != nil)
            || flatKeys.contains { dict[$0] != nil || obj?[$0] != nil }
        guard obj != nil || hasCounts || dict["seat_count"] != nil else { return nil }
        let counts: SupervisorTaskCounts?
        if SupervisorJson.object(dict, keys: ["task_counts"]) != nil
            || flatKeys.contains(where: { dict[$0] != nil }) {
            counts = SupervisorTaskCounts.parse(dict)
        } else if let obj, SupervisorJson.object(obj, keys: ["task_counts"]) != nil
                    || flatKeys.contains(where: { obj[$0] != nil }) {
            counts = SupervisorTaskCounts.parse(obj)
        } else { counts = nil }
        let s = obj ?? dict
        let countsSource: [String: Any]? = {
            if SupervisorJson.object(dict, keys: ["task_counts"]) != nil
                || flatKeys.contains(where: { dict[$0] != nil }) { return dict }
            if let obj, SupervisorJson.object(obj, keys: ["task_counts"]) != nil
                || flatKeys.contains(where: { obj[$0] != nil }) { return obj }
            return nil
        }()
        let missingFields = allTaskCountFields.filter { key in
            let nested = countsSource.flatMap { SupervisorJson.object($0, keys: ["task_counts"]) }
                .flatMap { SupervisorJson.optionalInt($0, keys: [key]) }
            let flat = countsSource.flatMap { SupervisorJson.optionalInt($0, keys: [key + "_count"]) }
            guard let value = nested ?? flat else { return true }
            return value < 0
        }
        return SupervisorSummary(
            totalSeats: SupervisorJson.int(s, keys: ["total_seats", "seat_count"]),
            workingTasks: counts?.inProgress ?? SupervisorJson.int(s, keys: ["working_tasks"]),
            reviewingTasks: counts?.pendingReview ?? SupervisorJson.int(s, keys: ["reviewing_tasks"]),
            needsDecisionTasks: counts?.needsDecision ?? SupervisorJson.int(s, keys: ["needs_decision_tasks"]),
            queuedTasks: counts?.queuedWork ?? SupervisorJson.int(s, keys: ["queued_tasks"]),
            stalledSeats: SupervisorJson.int(s, keys: ["stalled_seats", "stalled_count"]),
            zombieTasks: counts?.zombieSubtask ?? 0,
            hasTaskCounts: counts != nil,
            blockedTasks: max(0, SupervisorJson.optionalInt(dict, keys: ["blocked_count"])
                ?? SupervisorJson.optionalInt(s, keys: ["blocked_count"]) ?? 0),
            leaseExpiringSeats: max(0, SupervisorJson.optionalInt(dict, keys: ["lease_expiring_count"])
                ?? SupervisorJson.optionalInt(s, keys: ["lease_expiring_count"]) ?? 0),
            quotaSeats: (SupervisorJson.array(dict, keys: ["cards"]) ?? []).filter {
                SupervisorJson.object($0, keys: ["quota"])
                    .flatMap { SupervisorJson.string($0, keys: ["quota_text"]) } != nil }.count,
            wakeSeats: (SupervisorJson.array(dict, keys: ["cards"]) ?? []).filter {
                SupervisorJson.string($0, keys: ["wake_method"]) != nil }.count,
            anomalyTasks: max(0, SupervisorJson.optionalInt(dict, keys: ["anomaly_count"])
                ?? SupervisorJson.optionalInt(s, keys: ["anomaly_count"]) ?? 0),
            missingTaskCountFields: missingFields
        )
    }
}

/// 监督数据源模式：如实区分平台连接（云端/自托管/局域网平台）与纯本地模式。
public enum SupervisorSourceMode: String, Equatable, Sendable {
    case platform
    case local

    public var label: String {
        switch self {
        case .platform: return "平台连接"
        case .local: return "本地模式 · 仅本机任务库（未连平台）"
        }
    }

    public static func from(dict: [String: Any], fallbackLocal: Bool = false) -> SupervisorSourceMode {
        if let source = SupervisorJson.string(dict, keys: ["source", "source_mode", "sourceMode"])?.lowercased() {
            return source == "local" ? .local : .platform
        }
        return fallbackLocal ? .local : .platform
    }
}

/// provider 一次取回的完整快照。
public struct SupervisorSnapshot: Equatable, Sendable {
    public let seats: [SupervisorSeat]
    public let summary: SupervisorSummary
    public let deviceGroups: [SupervisorDeviceGroup]
    public let sourceMode: SupervisorSourceMode
    public let pendingDecisions: [SupervisorDecisionTask]

    public init(
        seats: [SupervisorSeat],
        summary: SupervisorSummary,
        deviceGroups: [SupervisorDeviceGroup] = [],
        sourceMode: SupervisorSourceMode = .platform,
        pendingDecisions: [SupervisorDecisionTask] = []
    ) {
        self.seats = seats
        self.summary = summary
        self.deviceGroups = deviceGroups
        self.sourceMode = sourceMode
        self.pendingDecisions = pendingDecisions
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

    public var displayStateLabel: String {
        switch state.lowercased() {
        case "needs_decision": return "待决"
        case "done": return "已完成"
        case "cancelled": return "已停止"
        case "claimed": return "在办"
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

// MARK: - 监督实时事件流契约（docs/SUPERVISION_EVENT_STREAM.md, v=1）

/// 监督页连接状态（诚实呈现，不许假装实时）。
public enum SupervisorConnectionState: String, Equatable, Sendable {
    case connecting
    case live
    case fallbackDisconnected
    case fallbackUnsupported
    case disconnected

    public var label: String {
        switch self {
        case .connecting: return "连接中"
        case .live: return "实时"
        case .fallbackDisconnected, .fallbackUnsupported: return "已断线回退"
        case .disconnected: return "已断开"
        }
    }

    public var isLive: Bool { self == .live }

    public var isFallback: Bool {
        self == .fallbackDisconnected || self == .fallbackUnsupported
    }
}

/// 平台监督事件流帧类型（v=1）。
public enum SupervisionStreamEventType: String, Equatable, Sendable {
    case snapshot = "snapshot"
    case taskClaimed = "task.claimed"
    case taskProgress = "task.progress"
    case taskSubmitted = "task.submitted"
    case taskVerdict = "task.verdict"
    case taskRequeued = "task.requeued"
    case toolCall = "tool.call"
    case seatPresence = "seat.presence"
    case supervisionCounts = "supervision.counts"
    case heartbeat = "heartbeat"
    case unknown = "unknown"

    public init(wire raw: String?) {
        let trimmed = (raw ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
        self = SupervisionStreamEventType(rawValue: trimmed) ?? .unknown
    }

    public var shouldRefreshSnapshot: Bool {
        switch self {
        case .snapshot,
             .taskClaimed, .taskProgress, .taskSubmitted, .taskVerdict, .taskRequeued,
             .seatPresence, .supervisionCounts:
            return true
        case .toolCall, .heartbeat, .unknown:
            return false
        }
    }

    public var isLiveFeedEvent: Bool {
        switch self {
        case .taskClaimed, .taskProgress, .taskSubmitted, .taskVerdict, .taskRequeued, .toolCall:
            return true
        default:
            return false
        }
    }

    public var badgeLabel: String {
        switch self {
        case .taskClaimed: return "领单"
        case .taskProgress: return "进度"
        case .taskSubmitted: return "提交"
        case .taskVerdict: return "裁定"
        case .taskRequeued: return "重排"
        case .toolCall: return "工具"
        case .seatPresence: return "在场"
        case .supervisionCounts: return "计数"
        case .snapshot: return "快照"
        case .heartbeat: return "心跳"
        case .unknown: return "事件"
        }
    }
}

/// 监督实时流水单条记录（任务状态 / progress / 工具调用）。
public struct SupervisionLiveFeedItem: Identifiable, Equatable, Sendable {
    public let id: String
    public let type: SupervisionStreamEventType
    public let seq: Int64
    public let toolSeq: Int64
    public let agentID: String?
    public let agentName: String?
    public let taskID: String?
    public let toolName: String?
    public let summary: String
    public let at: Date?

    public init(
        id: String,
        type: SupervisionStreamEventType,
        seq: Int64 = 0,
        toolSeq: Int64 = 0,
        agentID: String? = nil,
        agentName: String? = nil,
        taskID: String? = nil,
        toolName: String? = nil,
        summary: String,
        at: Date? = nil
    ) {
        self.id = id
        self.type = type
        self.seq = seq
        self.toolSeq = toolSeq
        self.agentID = agentID
        self.agentName = agentName
        self.taskID = taskID
        self.toolName = toolName
        self.summary = summary
        self.at = at
    }

    public var displayActor: String {
        if let name = agentName, !name.isEmpty { return name }
        if let aid = agentID, !aid.isEmpty { return aid }
        if let tid = taskID, !tid.isEmpty { return String(tid.prefix(8)) }
        return "系统"
    }

    public var displayText: String {
        if !summary.isEmpty { return summary }
        if let tool = toolName, !tool.isEmpty { return "调用工具 \(tool)" }
        return type.badgeLabel
    }
}

/// 解析后的单条监督事件流帧。
public struct SupervisionStreamEvent: Equatable, Sendable {
    public let version: Int
    public let type: SupervisionStreamEventType
    public let seq: Int64
    public let subjectID: String?
    public let authorized: Bool
    public let toolSeq: Int64
    public let agentID: String?
    public let agentName: String?
    public let taskID: String?
    public let toolName: String?
    public let summary: String?
    public let at: Date?
    public let nextAfterToolSeq: Int64
    public let recentEvents: [SupervisionLiveFeedItem]

    public init(
        version: Int = 1,
        type: SupervisionStreamEventType,
        seq: Int64 = 0,
        subjectID: String? = nil,
        authorized: Bool = true,
        toolSeq: Int64 = 0,
        agentID: String? = nil,
        agentName: String? = nil,
        taskID: String? = nil,
        toolName: String? = nil,
        summary: String? = nil,
        at: Date? = nil,
        nextAfterToolSeq: Int64 = 0,
        recentEvents: [SupervisionLiveFeedItem] = []
    ) {
        self.version = version
        self.type = type
        self.seq = seq
        self.subjectID = subjectID
        self.authorized = authorized
        self.toolSeq = toolSeq
        self.agentID = agentID
        self.agentName = agentName
        self.taskID = taskID
        self.toolName = toolName
        self.summary = summary
        self.at = at
        self.nextAfterToolSeq = nextAfterToolSeq
        self.recentEvents = recentEvents
    }

    public func toLiveFeedItem() -> SupervisionLiveFeedItem? {
        guard type.isLiveFeedEvent else { return nil }
        let itemID: String
        if type == .toolCall && toolSeq > 0 {
            itemID = "tool:\(toolSeq)"
        } else if seq > 0 {
            itemID = "task:\(type.rawValue):\(seq)"
        } else {
            itemID = "ev:\(type.rawValue):\(subjectID ?? ""):\(Int(at?.timeIntervalSince1970 ?? 0))"
        }
        let text: String
        if let s = summary?.trimmingCharacters(in: .whitespacesAndNewlines), !s.isEmpty {
            text = s
        } else if type == .toolCall, let t = toolName, !t.isEmpty {
            text = "调用工具 \(t)"
        } else {
            text = type.badgeLabel
        }
        return SupervisionLiveFeedItem(
            id: itemID,
            type: type,
            seq: seq,
            toolSeq: toolSeq,
            agentID: agentID ?? (type == .toolCall ? subjectID : nil),
            agentName: agentName,
            taskID: taskID ?? (type != .toolCall ? subjectID : nil),
            toolName: toolName,
            summary: text,
            at: at
        )
    }
}

public enum SupervisionStreamCloseReason: Equatable, Sendable {
    case unsupported
    case unauthorized
    case rateLimited(retryAfterSeconds: TimeInterval?)
    case disconnected
}

/// HTTP 429 限流识别与退避策略（与 Android `SupervisionRateLimitPolicy` 完全同口径：
/// 5s → 10s → 20s → 40s → 60s，尊重 Retry-After 上限 120s）。
public enum SupervisionRateLimitPolicy {
    public static let defaultPollIntervalNs: UInt64 = 45_000_000_000
    public static let defaultEventRefreshDebounceNs: UInt64 = 1_500_000_000
    public static let defaultMinAutoRefreshIntervalNs: UInt64 = 5_000_000_000
    public static let maxRetryAfterSeconds: TimeInterval = 120

    public static let defaultReconnectDelaysNs: [UInt64] = [
        3_000_000_000,
        6_000_000_000,
        12_000_000_000,
        24_000_000_000,
        45_000_000_000,
    ]
    public static let defaultBackoffDelaysNs: [UInt64] = [
        5_000_000_000,
        10_000_000_000,
        20_000_000_000,
        40_000_000_000,
        60_000_000_000,
    ]

    public struct RateLimitInfo: Equatable, Sendable {
        public let retryAfterSeconds: TimeInterval?

        public init(retryAfterSeconds: TimeInterval? = nil) {
            self.retryAfterSeconds = retryAfterSeconds
        }
    }

    public static func parseRetryAfterSeconds(_ raw: String?) -> TimeInterval? {
        guard let raw else { return nil }
        let trimmed = raw.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty, let seconds = Double(trimmed), seconds.isFinite, seconds >= 0 else {
            return nil
        }
        return min(seconds, maxRetryAfterSeconds)
    }

    public static func detectRateLimit(_ error: Error) -> RateLimitInfo? {
        if let mcpError = error as? McpError {
            if case .rateLimited(_, let retryAfter) = mcpError {
                return RateLimitInfo(retryAfterSeconds: retryAfter)
            }
            if isRateLimitMessage(mcpError.message) {
                return RateLimitInfo(retryAfterSeconds: extractRetryAfterSeconds(from: mcpError.message))
            }
        }
        let desc = error.localizedDescription
        if isRateLimitMessage(desc) {
            return RateLimitInfo(retryAfterSeconds: extractRetryAfterSeconds(from: desc))
        }
        let nsError = error as NSError
        if nsError.code == 429 {
            return RateLimitInfo(retryAfterSeconds: extractRetryAfterSeconds(from: desc))
        }
        return nil
    }

    public static func isRateLimitMessage(_ message: String) -> Bool {
        let lower = message.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
        guard !lower.isEmpty else { return false }
        return lower.contains("http 429")
            || lower.contains("status 429")
            || lower.contains("code 429")
            || lower.contains("(429")
            || lower.contains("（429")
            || lower.contains("too many requests")
            || lower.contains("rate_limited")
            || lower.contains("rate limited")
    }

    public static func extractRetryAfterSeconds(from message: String) -> TimeInterval? {
        guard let regex = try? NSRegularExpression(
            pattern: #"retry[-_\s]?after\s*[:=]\s*([0-9]+(?:\.[0-9]+)?)"#,
            options: .caseInsensitive
        ) else {
            return nil
        }
        let range = NSRange(message.startIndex..., in: message)
        guard let match = regex.firstMatch(in: message, range: range),
              match.numberOfRanges > 1,
              let valueRange = Range(match.range(at: 1), in: message) else {
            return nil
        }
        return parseRetryAfterSeconds(String(message[valueRange]))
    }

    public static func nextBackoffNs(
        attempt: Int,
        delaysNs: [UInt64] = defaultBackoffDelaysNs,
        retryAfterSeconds: TimeInterval? = nil
    ) -> UInt64 {
        let safeAttempt = max(0, attempt)
        let base: UInt64
        if delaysNs.isEmpty {
            base = 5_000_000_000
        } else {
            let idx = min(safeAttempt, delaysNs.count - 1)
            base = delaysNs[idx]
        }
        let retryNs: UInt64
        if let retryAfterSeconds, retryAfterSeconds.isFinite, retryAfterSeconds > 0 {
            let clamped = min(retryAfterSeconds, maxRetryAfterSeconds)
            retryNs = UInt64(clamped * 1_000_000_000)
        } else {
            retryNs = 0
        }
        return max(base, retryNs)
    }
}

public enum SupervisionStreamSignal: Equatable, Sendable {
    case event(SupervisionStreamEvent)
    case closed(SupervisionStreamCloseReason)
}

/// 增量 SSE 帧解析器（逐行喂入，支持 `\r\n`/`\n`、注释行、多行 data）。
public struct SupervisionSseParser: Sendable {
    private var currentID: String?
    private var currentEvent: String?
    private var dataLines: [String] = []

    public init() {}

    public mutating func feedLine(_ rawLine: String) -> SupervisionStreamEvent? {
        let line = rawLine.hasSuffix("\r") ? String(rawLine.dropLast()) : rawLine
        if line.isEmpty {
            return flush()
        }
        if line.hasPrefix(":") {
            return nil
        }
        let field: String
        let value: String
        if let colonIndex = line.firstIndex(of: ":") {
            field = String(line[..<colonIndex])
            let afterColon = line[line.index(after: colonIndex)...]
            value = afterColon.hasPrefix(" ") ? String(afterColon.dropFirst()) : String(afterColon)
        } else {
            field = line
            value = ""
        }
        switch field {
        case "id":
            currentID = value.trimmingCharacters(in: .whitespacesAndNewlines)
        case "event":
            currentEvent = value.trimmingCharacters(in: .whitespacesAndNewlines)
        case "data":
            dataLines.append(value)
        default:
            break
        }
        return nil
    }

    public mutating func flush() -> SupervisionStreamEvent? {
        guard !dataLines.isEmpty else {
            currentID = nil
            currentEvent = nil
            return nil
        }
        let payload = dataLines.joined(separator: "\n")
        let idHint = currentID
        let eventHint = currentEvent
        dataLines.removeAll(keepingCapacity: true)
        currentID = nil
        currentEvent = nil
        return Self.parseEventJSON(data: payload, eventHint: eventHint, idHint: idHint)
    }

    public static func parseEventJSON(
        data: String,
        eventHint: String? = nil,
        idHint: String? = nil
    ) -> SupervisionStreamEvent? {
        let trimmed = data.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty,
              let rawData = trimmed.data(using: .utf8),
              let obj = try? JSONSerialization.jsonObject(with: rawData) as? [String: Any] else {
            return nil
        }
        let version = (obj["v"] as? NSNumber)?.intValue ?? 1
        let jsonType = (obj["type"] as? String)?.trimmingCharacters(in: .whitespacesAndNewlines)
        let rawType = (jsonType?.isEmpty == false ? jsonType : eventHint)
        let type = SupervisionStreamEventType(wire: rawType)

        let snapshotObj = obj["snapshot"] as? [String: Any]
        let seqFromJSON = (obj["seq"] as? NSNumber).flatMap {
            CFGetTypeID($0) == CFBooleanGetTypeID() ? nil : $0.int64Value
        }
        let seqFromSnapshot = (snapshotObj?["next_after_seq"] as? NSNumber).flatMap {
            CFGetTypeID($0) == CFBooleanGetTypeID() ? nil : $0.int64Value
        }
        let seqFromID = idHint.flatMap { Int64($0) }
        let seq: Int64
        if let s = seqFromJSON, s >= 0 {
            seq = s
        } else if let s = seqFromSnapshot, s >= 0 {
            seq = s
        } else if let s = seqFromID, s >= 0 {
            seq = s
        } else {
            seq = 0
        }

        let subjectRaw = (obj["subject_id"] as? String)?.trimmingCharacters(in: .whitespacesAndNewlines)
        let subjectID = (subjectRaw?.isEmpty == false) ? subjectRaw : nil
        let authorized = (snapshotObj?["authorized"] as? Bool) ?? true
        let toolSeq = (obj["tool_seq"] as? NSNumber).flatMap {
            CFGetTypeID($0) == CFBooleanGetTypeID() ? nil : $0.int64Value
        } ?? 0
        let nextAfterToolSeq = (obj["next_after_tool_seq"] as? NSNumber).flatMap {
            CFGetTypeID($0) == CFBooleanGetTypeID() ? nil : $0.int64Value
        } ?? 0
        let agentID = Self.nonBlankString(obj["agent_id"])
        let agentName = Self.nonBlankString(obj["agent_name"])
        let taskID = Self.nonBlankString(obj["task_id"])
        let toolName = Self.nonBlankString(obj["tool_name"])
        let summary = Self.nonBlankString(obj["summary"])
        let at: Date? = (obj["at"] as? NSNumber).flatMap {
            CFGetTypeID($0) == CFBooleanGetTypeID() ? nil : ($0.doubleValue > 0 ? Date(timeIntervalSince1970: $0.doubleValue) : nil)
        }
        var recentEvents: [SupervisionLiveFeedItem] = []
        if let rawRecent = obj["recent_stream_events"] as? [[String: Any]] {
            for item in rawRecent {
                if let itemData = try? JSONSerialization.data(withJSONObject: item),
                   let itemStr = String(data: itemData, encoding: .utf8),
                   let parsed = parseEventJSON(data: itemStr),
                   let feedItem = parsed.toLiveFeedItem() {
                    recentEvents.append(feedItem)
                }
            }
        }

        return SupervisionStreamEvent(
            version: version,
            type: type,
            seq: seq,
            subjectID: subjectID,
            authorized: authorized,
            toolSeq: toolSeq,
            agentID: agentID,
            agentName: agentName,
            taskID: taskID,
            toolName: toolName,
            summary: summary,
            at: at,
            nextAfterToolSeq: nextAfterToolSeq,
            recentEvents: recentEvents
        )
    }

    private static func nonBlankString(_ raw: Any?) -> String? {
        guard let str = raw as? String else { return nil }
        let trimmed = str.trimmingCharacters(in: .whitespacesAndNewlines)
        return trimmed.isEmpty ? nil : trimmed
    }
}

/// 监督事件流 URL 推导：`GET /api/open/v1/supervision/events`。
public enum SupervisionEventStreamURL {
    public static let streamPath = "/api/open/v1/supervision/events"

    public static func isLocalOnlyEndpoint(_ url: URL) -> Bool {
        guard let host = url.host?.lowercased(), !host.isEmpty else { return true }
        return host == "example.invalid" || host.hasSuffix(".invalid")
    }

    public static func build(
        fromMCPEndpoint endpoint: URL,
        afterSeq: Int64 = 0,
        projectID: String? = nil,
        detail: Bool = false,
        afterToolSeq: Int64 = 0
    ) -> URL? {
        guard var components = URLComponents(url: endpoint, resolvingAgainstBaseURL: false),
              components.scheme != nil,
              components.host != nil else {
            return nil
        }
        components.path = streamPath
        var items: [URLQueryItem] = []
        if afterSeq > 0 {
            items.append(URLQueryItem(name: "after_seq", value: String(afterSeq)))
        }
        let cleanProject = projectID?.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
        if !cleanProject.isEmpty {
            items.append(URLQueryItem(name: "project_id", value: cleanProject))
        }
        if detail {
            items.append(URLQueryItem(name: "detail", value: "1"))
        }
        if afterToolSeq > 0 {
            items.append(URLQueryItem(name: "after_tool_seq", value: String(afterToolSeq)))
        }
        components.queryItems = items.isEmpty ? nil : items
        return components.url
    }
}

// MARK: - 监督页执行动作（重排 / 转派 / 取消；与安卓及 server/wherevercode 协调工具同口径）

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

/// 动作可用性矩阵（按任务状态与租约/裁定原因显隐，与安卓及 server/wherevercode coordinator_* 同口径）。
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


// MARK: - 会话直播（session_live_snapshot / session_live_input 契约）

public struct SessionLiveSession: Equatable, Sendable {
    public let sessionId: String
    public let title: String?
    public let state: String?
    public let startedAt: Date?
    public let lastFrameAt: Date?
    public let lastSeq: Int64
}

public struct SessionLiveFrame: Identifiable, Equatable, Sendable {
    public var id: Int64 { seq }
    public let seq: Int64
    public let kind: String
    public let text: String
    public let at: Date?
    public let source: String?
}

public struct SessionLiveInputRecord: Identifiable, Equatable, Sendable {
    public var id: String { inputId }
    public let inputId: String
    public let kind: String
    public let status: String
    public let createdAt: Date?
    public let deliveredAt: Date?
    public let ackedAt: Date?
}

public struct SessionLiveActivity: Identifiable, Equatable, Sendable {
    public var id: String { "\(taskId)|\(kind)|\(at?.timeIntervalSince1970 ?? 0)|\(text)" }
    public let taskId: String
    public let title: String?
    public let kind: String
    public let text: String
    public let at: Date?
}

public struct SessionLiveSnapshot: Equatable, Sendable {
    public let agentId: String
    public let session: SessionLiveSession?
    public let frames: [SessionLiveFrame]
    public let nextAfterSeq: Int64
    public let inputs: [SessionLiveInputRecord]
    public let activity: [SessionLiveActivity]
    public let asOf: Date?

    public static func parse(_ dict: [String: Any], fallbackAgentId: String = "") -> SessionLiveSnapshot {
        let sessionDict = SupervisorJson.object(dict, keys: ["session"])
        let session = sessionDict.flatMap { raw -> SessionLiveSession? in
            guard let sid = SupervisorJson.string(raw, keys: ["session_id", "id"]) else { return nil }
            return SessionLiveSession(
                sessionId: sid,
                title: SupervisorJson.string(raw, keys: ["title"]),
                state: SupervisorJson.string(raw, keys: ["state", "status"]),
                startedAt: SessionLivePayload.date(raw, keys: ["started_at"]),
                lastFrameAt: SessionLivePayload.date(raw, keys: ["last_frame_at"]),
                lastSeq: Int64(SupervisorJson.int(raw, keys: ["last_seq"])))
        }
        let frames = (SupervisorJson.array(dict, keys: ["frames"]) ?? []).map { raw in
            SessionLiveFrame(
                seq: Int64(SupervisorJson.int(raw, keys: ["seq"])),
                kind: SupervisorJson.string(raw, keys: ["kind", "type"]) ?? "",
                text: SupervisorJson.string(raw, keys: ["text"]) ?? "",
                at: SessionLivePayload.date(raw, keys: ["at", "created_at"]),
                source: SupervisorJson.string(raw, keys: ["source"]))
        }
        let inputs = (SupervisorJson.array(dict, keys: ["inputs"]) ?? []).compactMap { raw -> SessionLiveInputRecord? in
            guard let iid = SupervisorJson.string(raw, keys: ["input_id", "id"]) else { return nil }
            return SessionLiveInputRecord(
                inputId: iid,
                kind: SupervisorJson.string(raw, keys: ["kind"]) ?? "",
                status: SupervisorJson.string(raw, keys: ["status", "state"]) ?? "",
                createdAt: SessionLivePayload.date(raw, keys: ["created_at"]),
                deliveredAt: SessionLivePayload.date(raw, keys: ["delivered_at"]),
                ackedAt: SessionLivePayload.date(raw, keys: ["acked_at"]))
        }
        let activity = (SupervisorJson.array(dict, keys: ["activity"]) ?? []).map { raw in
            SessionLiveActivity(
                taskId: SupervisorJson.string(raw, keys: ["task_id"]) ?? "",
                title: SupervisorJson.string(raw, keys: ["title"]),
                kind: SupervisorJson.string(raw, keys: ["kind", "type"]) ?? "",
                text: SupervisorJson.string(raw, keys: ["text", "message"]) ?? "",
                at: SessionLivePayload.date(raw, keys: ["at", "created_at"]))
        }
        return SessionLiveSnapshot(
            agentId: SupervisorJson.string(dict, keys: ["agent_id"]) ?? fallbackAgentId,
            session: session,
            frames: frames,
            nextAfterSeq: Int64(SupervisorJson.int(dict, keys: ["next_after_seq"])),
            inputs: inputs,
            activity: activity,
            asOf: SessionLivePayload.date(dict, keys: ["as_of"]))
    }
}

public struct SessionLiveInputResult: Equatable, Sendable {
    public let ok: Bool
    public let inputId: String?
    public let agentId: String?
    public let kind: String?
    public let status: String?
    public let createdAt: Date?
    public let replayed: Bool

    public static func parse(_ dict: [String: Any]) throws -> SessionLiveInputResult {
        let ok = SupervisorJson.bool(dict, key: "ok") ?? false
        guard ok else {
            let err = SupervisorJson.string(dict, keys: ["error", "message", "detail"])
                ?? "平台未确认 session_live_input 执行成功"
            throw NSError(domain: "SessionLive", code: -31, userInfo: [NSLocalizedDescriptionKey: err])
        }
        return SessionLiveInputResult(
            ok: ok,
            inputId: SupervisorJson.string(dict, keys: ["input_id", "id"]),
            agentId: SupervisorJson.string(dict, keys: ["agent_id"]),
            kind: SupervisorJson.string(dict, keys: ["kind"]),
            status: SupervisorJson.string(dict, keys: ["status", "state"]),
            createdAt: SessionLivePayload.date(dict, keys: ["created_at"]),
            replayed: SupervisorJson.bool(dict, key: "replayed") ?? false)
    }
}

public enum SessionLivePayload {
    public static func snapshotArgs(agentID: String, afterSeq: Int64? = nil, limit: Int? = nil) throws -> [String: Any] {
        let agent = agentID.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !agent.isEmpty else {
            throw NSError(domain: "SessionLive", code: -32, userInfo: [NSLocalizedDescriptionKey: "agent_id 不能为空"])
        }
        var args: [String: Any] = ["agent_id": agent]
        if let afterSeq { args["after_seq"] = afterSeq }
        if let limit { args["limit"] = limit }
        return args
    }

    public static func inputArgs(
        agentID: String,
        kind: String,
        text: String? = nil,
        x: Double? = nil,
        y: Double? = nil,
        key: String? = nil,
        sessionID: String? = nil,
        idempotencyKey: String? = nil
    ) throws -> [String: Any] {
        let agent = agentID.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !agent.isEmpty else {
            throw NSError(domain: "SessionLive", code: -32, userInfo: [NSLocalizedDescriptionKey: "agent_id 不能为空"])
        }
        var args: [String: Any] = ["agent_id": agent, "kind": kind]
        switch kind {
        case "instruction":
            let clean = (text ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
            guard !clean.isEmpty else {
                throw NSError(domain: "SessionLive", code: -33, userInfo: [NSLocalizedDescriptionKey: "指令不能为空"])
            }
            args["text"] = clean
        case "tap":
            guard let x, let y, x.isFinite, y.isFinite, (0...1).contains(x), (0...1).contains(y) else {
                throw NSError(domain: "SessionLive", code: -34, userInfo: [NSLocalizedDescriptionKey: "tap 坐标须为 0...1 归一化值"])
            }
            args["x"] = x
            args["y"] = y
        case "key":
            let clean = (key ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
            guard !clean.isEmpty else {
                throw NSError(domain: "SessionLive", code: -35, userInfo: [NSLocalizedDescriptionKey: "key 不能为空"])
            }
            args["key"] = clean
        default:
            throw NSError(domain: "SessionLive", code: -36, userInfo: [NSLocalizedDescriptionKey: "不支持的输入类型：\(kind)"])
        }
        if let sessionID, !sessionID.isEmpty { args["session_id"] = sessionID }
        if let idempotencyKey, !idempotencyKey.isEmpty { args["idempotency_key"] = idempotencyKey }
        return args
    }

    /// 点按区内坐标 -> 0...1 归一化坐标（越界钳制；尺寸无效返回 nil）。
    public static func normalizedTap(x: Double, y: Double, width: Double, height: Double) -> (x: Double, y: Double)? {
        guard width > 0, height > 0, x.isFinite, y.isFinite else { return nil }
        return (min(max(x / width, 0), 1), min(max(y / height, 0), 1))
    }

    static func date(_ dict: [String: Any]?, keys: [String]) -> Date? {
        if let epoch = SupervisorJson.date(dict, keys: keys) { return epoch }
        guard let dict else { return nil }
        for key in keys {
            guard let text = dict[key] as? String, !text.isEmpty else { continue }
            let fractional = ISO8601DateFormatter()
            fractional.formatOptions = [.withInternetDateTime, .withFractionalSeconds]
            if let parsed = fractional.date(from: text) { return parsed }
            let plain = ISO8601DateFormatter()
            plain.formatOptions = [.withInternetDateTime]
            if let parsed = plain.date(from: text) { return parsed }
        }
        return nil
    }
}

// MARK: - Whole-task Diff review MVP
public enum SupervisorDiffSource: String, Equatable, Sendable { case githubCompare = "github_compare"; case platformPatch = "platform_patch"; case unavailable = "unavailable"; var displayLabel: String { switch self { case .githubCompare: return "GitHub Compare"; case .platformPatch: return "平台本地 Patch 兜底"; case .unavailable: return "暂无可用 Diff" } }; static func from(_ raw: String?) -> Self { Self(rawValue: raw?.lowercased() ?? "") ?? .unavailable } }
public enum SupervisorDiffLineKind: Equatable, Sendable { case added, removed, hunk, context }
public struct SupervisorDiffLine: Identifiable, Equatable, Sendable { public let id: Int; public let text: String; public let kind: SupervisorDiffLineKind; public static func parse(patch: String) -> [Self] { patch.split(separator: "\\n", omittingEmptySubsequences: false).enumerated().map { i, part in let text = String(part); let kind: SupervisorDiffLineKind = text.hasPrefix("@@") ? .hunk : (text.hasPrefix("+") && !text.hasPrefix("+++") ? .added : (text.hasPrefix("-") && !text.hasPrefix("---") ? .removed : .context)); return Self(id: i, text: text, kind: kind) } } }
public struct SupervisorDiffFile: Identifiable, Equatable, Sendable { public var id: String { filename }; public let filename: String; public let status: String; public let previousFilename: String?; public let additions: Int; public let deletions: Int; public let changes: Int; public let patch: String; public let patchTruncated: Bool; public let patchTotalChars: Int; public let patchReturnedChars: Int; public let binaryOrOmitted: Bool; public var parsedLines: [SupervisorDiffLine] { SupervisorDiffLine.parse(patch: patch) }; init(filename: String, status: String = "modified", previousFilename: String? = nil, additions: Int = 0, deletions: Int = 0, changes: Int = 0, patch: String = "", patchTruncated: Bool = false, patchTotalChars: Int = 0, patchReturnedChars: Int = 0, binaryOrOmitted: Bool = false) { self.filename = filename; self.status = status; self.previousFilename = previousFilename; self.additions = additions; self.deletions = deletions; self.changes = changes == 0 ? additions + deletions : changes; self.patch = patch; self.patchTruncated = patchTruncated; self.patchTotalChars = patchTotalChars == 0 ? patch.count : patchTotalChars; self.patchReturnedChars = patchReturnedChars == 0 ? patch.count : patchReturnedChars; self.binaryOrOmitted = binaryOrOmitted } }
public struct SupervisorTaskDiff: Equatable, Sendable { public let taskId: String; public let reviewTaskId: String?; public let reviewState: String?; public let taskKind: String; public let taskState: String; public let taskVersion: Int?; public let repo: String?; public let base: String; public let head: String?; public let branch: String?; public let commitSha: String?; public let prUrl: String?; public let source: SupervisorDiffSource; public let sourceLabel: String; public let fallbackReason: String?; public let canSubmitVerdict: Bool; public let canDecide: Bool; public let totalFiles: Int; public let returnedFiles: Int; public let filesTruncated: Bool; public let totalAdditions: Int; public let totalDeletions: Int; public let truncated: Bool; public let truncationReason: String?; public let files: [SupervisorDiffFile]; init(taskId: String, reviewTaskId: String? = nil, reviewState: String? = nil, taskKind: String = "work", taskState: String = "", taskVersion: Int? = nil, repo: String? = nil, base: String = "main", head: String? = nil, branch: String? = nil, commitSha: String? = nil, prUrl: String? = nil, source: SupervisorDiffSource = .unavailable, sourceLabel: String? = nil, fallbackReason: String? = nil, canSubmitVerdict: Bool = false, canDecide: Bool = false, totalFiles: Int = 0, returnedFiles: Int = 0, filesTruncated: Bool = false, totalAdditions: Int = 0, totalDeletions: Int = 0, truncated: Bool = false, truncationReason: String? = nil, files: [SupervisorDiffFile] = []) { self.taskId = taskId; self.reviewTaskId = reviewTaskId; self.reviewState = reviewState; self.taskKind = taskKind; self.taskState = taskState; self.taskVersion = taskVersion; self.repo = repo; self.base = base; self.head = head; self.branch = branch; self.commitSha = commitSha; self.prUrl = prUrl; self.source = source; self.sourceLabel = sourceLabel ?? source.displayLabel; self.fallbackReason = fallbackReason; self.canSubmitVerdict = canSubmitVerdict; self.canDecide = canDecide; self.totalFiles = totalFiles; self.returnedFiles = returnedFiles; self.filesTruncated = filesTruncated; self.totalAdditions = totalAdditions; self.totalDeletions = totalDeletions; self.truncated = truncated; self.truncationReason = truncationReason; self.files = files } }
public enum SupervisorReviewVerdict: String, Equatable, Sendable { case approve, changesRequested = "changes_requested"; var label: String { self == .approve ? "整单批准" : "打回返工" } }
public struct SupervisorReviewVerdictResult: Equatable, Sendable { public let reviewTaskId: String; public let verdict: SupervisorReviewVerdict; public let note: String }
public enum SupervisorReviewVerdictInput { public static let maxSummaryChars = 2000; public static func validateSummary(_ raw: String) throws -> String { let value = raw.trimmingCharacters(in: .whitespacesAndNewlines); guard !value.isEmpty else { throw NSError(domain: "SupervisorReview", code: -21, userInfo: [NSLocalizedDescriptionKey: "请填写审查总评"]) }; guard value.count <= maxSummaryChars else { throw NSError(domain: "SupervisorReview", code: -22, userInfo: [NSLocalizedDescriptionKey: "审查总评不能超过 2000 字"]) }; return value } }

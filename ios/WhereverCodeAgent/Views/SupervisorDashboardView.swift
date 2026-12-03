// WhereverCode Agent — iOS
//
// 席位监督看板（定稿设计：GPT 信息架构 + 图形化卡面）。
// 顶部汇总（总席位/执行中/待审/待决/排队/停摆 + 状态分段条）、状态筛选、
// 席位卡列表；点卡进席位详情（任务轨迹 + 运行数据 + 查看任务/催办）。
// 取数由注入的 [SupervisorDataProvider] 完成；失败时保留真实错误文本，
// 不用空列表假装成功。

import SwiftUI

public protocol SupervisorDataProvider: Sendable {
    func loadSnapshot() async throws -> SupervisorSnapshot
    func loadTaskEvents(taskID: String) async throws -> [SupervisorTaskEvent]
    func loadTaskDetail(taskID: String) async throws -> SupervisorDecisionTask?
    func decideTask(
        taskID: String,
        action: SupervisorDecisionAction,
        reason: String,
        expectedVersion: Int?
    ) async throws -> SupervisorDecisionResult
    func submitReviewVerdict(
        workTaskID: String,
        verdict: SupervisorReviewVerdict,
        feedback: String
    ) async throws -> SupervisorReviewResult
    /// 催办：向席位所在频道发一条带 @ 的催办帖（门铃纪律：带 @ 才触发席位）。
    func nudge(seat: SupervisorSeat) async throws
}

public extension SupervisorDataProvider {
    func loadTaskEvents(taskID: String) async throws -> [SupervisorTaskEvent] { [] }
    func loadTaskDetail(taskID: String) async throws -> SupervisorDecisionTask? { nil }
    func decideTask(
        taskID: String,
        action: SupervisorDecisionAction,
        reason: String,
        expectedVersion: Int?
    ) async throws -> SupervisorDecisionResult {
        throw NSError(domain: "Supervisor", code: -5,
                      userInfo: [NSLocalizedDescriptionKey: "当前数据源不支持任务裁定"])
    }
    func submitReviewVerdict(
        workTaskID: String,
        verdict: SupervisorReviewVerdict,
        feedback: String
    ) async throws -> SupervisorReviewResult {
        throw NSError(domain: "Supervisor", code: -6,
                      userInfo: [NSLocalizedDescriptionKey: "当前数据源不支持任务审查"])
    }
    func nudge(seat: SupervisorSeat) async throws {
        throw NSError(domain: "Supervisor", code: -1,
                      userInfo: [NSLocalizedDescriptionKey: "当前数据源不支持催办"])
    }
}

@MainActor
public final class SupervisorDashboardViewModel: ObservableObject {
    @Published public private(set) var snapshot: SupervisorSnapshot?
    @Published public private(set) var errorText: String?
    @Published public private(set) var isLoading = false
    @Published public var filter: SupervisorFilter = .all

    private let provider: SupervisorDataProvider

    public init(provider: SupervisorDataProvider) {
        self.provider = provider
    }

    public var seats: [SupervisorSeat] { snapshot?.seats ?? [] }
    public var deviceGroups: [SupervisorDeviceGroup] { snapshot?.deviceGroups ?? [] }
    public var pendingDecisions: [SupervisorDecisionTask] { snapshot?.pendingDecisions ?? [] }
    public var pendingReviews: [SupervisorDecisionTask] { snapshot?.pendingReviews ?? [] }
    public var actionableTasks: [SupervisorDecisionTask] {
        var seen = Set<String>()
        var result: [SupervisorDecisionTask] = []
        for task in pendingDecisions where seen.insert(task.id).inserted {
            result.append(task)
        }
        for task in pendingReviews where seen.insert(task.id).inserted {
            result.append(task)
        }
        return result
    }
    public var summary: SupervisorSummary { snapshot?.summary ?? .empty }

    public var filteredSeats: [SupervisorSeat] {
        SupervisorSeat.sortedForBoard(seats.filter { filter.includes($0.displayState) })
    }

    public func refresh() async {
        isLoading = true
        do {
            snapshot = try await provider.loadSnapshot()
            errorText = nil
        } catch {
            errorText = (error as? McpError)?.message ?? error.localizedDescription
            snapshot = nil
        }
        isLoading = false
    }

    public func loadTaskEvents(taskID: String) async throws -> [SupervisorTaskEvent] {
        try await provider.loadTaskEvents(taskID: taskID)
    }

    public func loadTaskDetail(taskID: String) async throws -> SupervisorDecisionTask? {
        try await provider.loadTaskDetail(taskID: taskID)
    }

    public func decideTask(
        taskID: String,
        action: SupervisorDecisionAction,
        reason: String,
        expectedVersion: Int? = nil
    ) async throws -> SupervisorDecisionResult {
        let result = try await provider.decideTask(
            taskID: taskID,
            action: action,
            reason: reason,
            expectedVersion: expectedVersion
        )
        await refresh()
        return result
    }

    public func submitReviewVerdict(
        workTaskID: String,
        verdict: SupervisorReviewVerdict,
        feedback: String
    ) async throws -> SupervisorReviewResult {
        let result = try await provider.submitReviewVerdict(
            workTaskID: workTaskID,
            verdict: verdict,
            feedback: feedback
        )
        await refresh()
        return result
    }

    public func nudge(seat: SupervisorSeat) async throws {
        try await provider.nudge(seat: seat)
    }
}

/// 看板筛选：全部 / 异常（停摆+租约将尽）/ 执行中 / 等待（待审+待决+排队）。
public enum SupervisorFilter: String, CaseIterable, Sendable {
    case all
    case abnormal
    case working
    case waiting

    public var label: String {
        switch self {
        case .all: return "全部"
        case .abnormal: return "异常"
        case .working: return "执行中"
        case .waiting: return "等待"
        }
    }

    public func includes(_ state: SupervisorSeatState) -> Bool {
        switch self {
        case .all: return true
        case .abnormal: return state.isAbnormal
        case .working: return state == .working || state == .leaseExpiring
        case .waiting: return state == .reviewing || state == .needsDecision || state == .queued
        }
    }
}

public struct SupervisorDashboardView: View {
    @ObservedObject public var viewModel: SupervisorDashboardViewModel
    public var onNavigateRoute: (String) -> Void = { _ in }

    public init(viewModel: SupervisorDashboardViewModel, onNavigateRoute: @escaping (String) -> Void = { _ in }) {
        self.viewModel = viewModel
        self.onNavigateRoute = onNavigateRoute
    }

    public var body: some View {
        List {
            if let errorText = viewModel.errorText {
                Section {
                    Text(errorText)
                        .font(.system(size: 13))
                        .foregroundStyle(.red)
                }
            }

            if viewModel.snapshot != nil {
                Section {
                    SupervisorSummaryView(summary: viewModel.summary)
                        .listRowInsets(EdgeInsets(top: 8, leading: 12, bottom: 8, trailing: 12))
                }
                Section {
                    filterRow
                        .listRowInsets(EdgeInsets(top: 4, leading: 12, bottom: 4, trailing: 12))
                }
                if !viewModel.deviceGroups.isEmpty {
                    Section("设备") {
                        ForEach(viewModel.deviceGroups) { group in
                            SupervisorDeviceGroupRow(group: group)
                        }
                    }
                }
                if !viewModel.actionableTasks.isEmpty && (viewModel.filter == .all || viewModel.filter == .waiting) {
                    Section(actionableSectionTitle) {
                        ForEach(viewModel.actionableTasks) { task in
                            NavigationLink {
                                SupervisorDecisionTaskDetailView(initialTask: task, viewModel: viewModel)
                            } label: {
                                SupervisorPendingDecisionRow(task: task)
                            }
                            .listRowInsets(EdgeInsets(top: 6, leading: 12, bottom: 6, trailing: 12))
                        }
                    }
                }
            }

            if viewModel.isLoading && viewModel.snapshot == nil {
                HStack {
                    Spacer()
                    ProgressView()
                    Spacer()
                }
            } else if viewModel.errorText == nil && viewModel.filteredSeats.isEmpty && !(!viewModel.actionableTasks.isEmpty && (viewModel.filter == .all || viewModel.filter == .waiting)) {
                Text(viewModel.seats.isEmpty && viewModel.actionableTasks.isEmpty ? "暂无席位数据" : "该筛选下暂无席位")
                    .font(.subheadline)
                    .foregroundStyle(.secondary)
            } else {
                ForEach(viewModel.filteredSeats) { seat in
                    NavigationLink {
                        SupervisorSeatDetailView(seat: seat, viewModel: viewModel, onNavigateRoute: onNavigateRoute)
                    } label: {
                        SupervisorSeatCardView(seat: seat)
                    }
                    .listRowSeparator(.hidden)
                    .listRowInsets(EdgeInsets(top: 6, leading: 12, bottom: 6, trailing: 12))
                }
            }
        }
        .navigationTitle("席位监督")
        .task {
            await viewModel.refresh()
            // 在页期间每 30 秒自动刷新一次；离页自动取消，不留后台轮询。
            while !Task.isCancelled {
                try? await Task.sleep(nanoseconds: 30_000_000_000)
                if Task.isCancelled { break }
                await viewModel.refresh()
            }
        }
        .refreshable { await viewModel.refresh() }
    }

    private var actionableSectionTitle: String {
        if !viewModel.pendingDecisions.isEmpty && !viewModel.pendingReviews.isEmpty {
            return "待处理任务（待决 \(viewModel.pendingDecisions.count) · 待审 \(viewModel.pendingReviews.count)）"
        }
        if !viewModel.pendingDecisions.isEmpty {
            return "待决任务（\(viewModel.pendingDecisions.count)）"
        }
        return "待审任务（\(viewModel.pendingReviews.count)）"
    }

    private var filterRow: some View {
        HStack(spacing: 8) {
            ForEach(SupervisorFilter.allCases, id: \.self) { option in
                Button {
                    viewModel.filter = option
                } label: {
                    Text(option.label)
                        .font(.caption.weight(.semibold))
                        .padding(.horizontal, 12)
                        .padding(.vertical, 6)
                        .background(viewModel.filter == option ? Color(red: 0.16, green: 0.15, blue: 0.14) : Color.white, in: Capsule())
                        .overlay(Capsule().stroke(Color(red: 0.88, green: 0.87, blue: 0.85), lineWidth: 1))
                        .foregroundStyle(viewModel.filter == option ? Color.white : Color(red: 0.16, green: 0.15, blue: 0.14))
                }
                .buttonStyle(.plain)
            }
            Spacer()
        }
    }
}

/// 顶部汇总：六个数字 + 任务状态分段条（执行中/待审/待决/排队按任务数占比）。
public struct SupervisorSummaryView: View {
    public let summary: SupervisorSummary

    public init(summary: SupervisorSummary) {
        self.summary = summary
    }

    public var body: some View {
        VStack(alignment: .leading, spacing: 10) {
            HStack(alignment: .top, spacing: 0) {
                stat("总席位", summary.totalSeats, .primary)
                stat("执行中", summary.workingTasks, SupervisorSeatState.working.color)
                stat("待审", summary.reviewingTasks, SupervisorSeatState.reviewing.color)
                stat("待决", summary.needsDecisionTasks, SupervisorSeatState.needsDecision.color)
                stat("排队", summary.queuedTasks, SupervisorSeatState.queued.color)
                stat("停摆", summary.stalledSeats, SupervisorSeatState.stalled.color)
            }
            segmentedBar
        }
        .padding(12)
        .background(Color.white, in: RoundedRectangle(cornerRadius: 12))
        .overlay(RoundedRectangle(cornerRadius: 12).stroke(Color(red: 0.90, green: 0.89, blue: 0.87), lineWidth: 1))
    }

    private func stat(_ label: String, _ value: Int, _ color: Color) -> some View {
        VStack(spacing: 2) {
            Text("\(value)")
                .font(.system(size: 17, weight: .bold))
                .foregroundStyle(color)
            Text(label)
                .font(.caption2)
                .foregroundStyle(.secondary)
        }
        .frame(maxWidth: .infinity)
    }

    private var segmentedBar: some View {
        let parts: [(Int, Color)] = [
            (summary.workingTasks, SupervisorSeatState.working.color),
            (summary.reviewingTasks, SupervisorSeatState.reviewing.color),
            (summary.needsDecisionTasks, SupervisorSeatState.needsDecision.color),
            (summary.queuedTasks, SupervisorSeatState.queued.color),
        ]
        let total = parts.reduce(0) { $0 + $1.0 }
        return GeometryReader { proxy in
            HStack(spacing: 2) {
                if total <= 0 {
                    Capsule().fill(Color(red: 0.92, green: 0.91, blue: 0.89))
                } else {
                    ForEach(Array(parts.enumerated()), id: \.offset) { _, part in
                        if part.0 > 0 {
                            Capsule()
                                .fill(part.1)
                                .frame(width: max(6, proxy.size.width * CGFloat(part.0) / CGFloat(total)))
                        }
                    }
                    Spacer(minLength: 0)
                }
            }
        }
        .frame(height: 6)
    }
}

// MARK: - 席位详情

private struct SupervisorDeviceGroupRow: View {
    let group: SupervisorDeviceGroup

    var body: some View {
        let online = group.online.map { $0 ? "在线" : "离线" } ?? "在线未知"
        let health = group.healthy.map { $0 ? "健康" : "异常" } ?? "健康未知"
        VStack(alignment: .leading, spacing: 3) {
            Text(group.name).font(.system(size: 13, weight: .semibold))
            Text("\(online) · \(health) · Agent \(group.agentCount) · 活动 \(group.activeAgentCount)\(group.stale ? " · 报告滞后" : "")")
                .font(.caption)
                .foregroundStyle(group.stale || group.online == false || group.healthy == false ? Color.red : Color.secondary)
            ForEach(group.agents) { agent in
                Text("· \(agent.name) · \(agent.state ?? "状态未知")\(agent.verifiedProgressPercent.map { " · \($0)%" } ?? "")\(agent.currentStep.map { " · \($0)" } ?? "")")
                    .font(.caption2).foregroundStyle(Color.secondary)
            }
        }
    }
}

public struct SupervisorSeatDetailView: View {
    public let seat: SupervisorSeat
    @ObservedObject public var viewModel: SupervisorDashboardViewModel
    public var onNavigateRoute: (String) -> Void = { _ in }

    @State private var events: [SupervisorTaskEvent] = []
    @State private var eventsLoaded = false
    @State private var nudgeState: NudgeState = .idle
    @State private var decidedState: String?
    @State private var decisionBanner: String?

    private enum NudgeState: Equatable {
        case idle
        case sending
        case sent
        case failed(String)
    }

    public init(seat: SupervisorSeat, viewModel: SupervisorDashboardViewModel, onNavigateRoute: @escaping (String) -> Void = { _ in }) {
        self.seat = seat
        self.viewModel = viewModel
        self.onNavigateRoute = onNavigateRoute
    }

    public var body: some View {
        List {
            Section {
                SupervisorSeatCardView(seat: seat)
                    .listRowInsets(EdgeInsets(top: 8, leading: 12, bottom: 8, trailing: 12))
            }

            Section("运行数据") {
                dataRow("在场", "\(seat.presenceState ?? "未知") · \(SupervisorTime.minutesAgo(seat.lastActionAt))")
                dataRow("轮次状态", SupervisorTurnMapping.label(seat.displayTurnState) ?? "—")
                if let stage = seat.displayStage, !stage.isEmpty { dataRow("阶段", stage) }
                if let deviceId = seat.deviceId { dataRow("设备 ID", deviceId) }
                if let deviceName = seat.deviceName { dataRow("设备名称", deviceName) }
                if let lastReportAt = seat.lastReportAt { dataRow("最后报告", SupervisorTime.minutesAgo(lastReportAt)) }
                if let agentKind = seat.agentKind { dataRow("Agent 类型", agentKind) }
                if let online = seat.turnOnline { dataRow("设备在线", online ? "在线" : "离线") }
                if let healthy = seat.turnHealthy { dataRow("设备健康", healthy ? "健康" : "异常") }
                if seat.turnPaused { dataRow("轮次覆盖", "已暂停") }
                if seat.turnStale { dataRow("轮次覆盖", "报告滞后") }
                if let percent = seat.verifiedProgressPercent,
                   let done = seat.stepsDone,
                   let total = seat.stepsTotal {
                    dataRow("步骤进度", "\(done)/\(total) 步 · \(percent)%")
                }
                if let currentStep = seat.currentStep, !currentStep.isEmpty { dataRow("当前步骤", currentStep) }
                dataRow("最后活动", SupervisorTime.minutesAgo(seat.turnLastActivityAt ?? seat.currentTask?.lastProgressAt))
                if let message = seat.progressMessage, !message.isEmpty { dataRow("进度说明", message) }
                dataRow("租约剩余", leaseText)
                dataRow("排队数", "\(seat.queuedCount)")
            }

            if let task = seat.currentTask {
                if task.isNeedsDecision && decidedState == nil {
                    SupervisorDecisionSectionView(
                        taskID: task.id,
                        expectedVersion: task.version,
                        viewModel: viewModel,
                        onDecided: { result in
                            decidedState = result.state
                            decisionBanner = result.state == "done"
                                ? "裁定已生效：已确认完成。"
                                : "裁定已生效：已取消任务。"
                            Task {
                                events = (try? await viewModel.loadTaskEvents(taskID: task.id)) ?? events
                            }
                        }
                    )
                } else if task.isReviewing && decidedState == nil {
                    SupervisorReviewSectionView(
                        workTaskID: task.id,
                        viewModel: viewModel,
                        onReviewed: { result in
                            decidedState = result.verdict.rawValue
                            if let note = result.note, !note.isEmpty {
                                decisionBanner = note
                            } else {
                                decisionBanner = result.verdict == .approve ? "审查已通过。" : "已提交修改意见。"
                            }
                            Task {
                                events = (try? await viewModel.loadTaskEvents(taskID: task.id)) ?? events
                            }
                        }
                    )
                }

                if let banner = decisionBanner {
                    Section {
                        Text(banner)
                            .font(.system(size: 13, weight: .medium))
                            .foregroundStyle(Color(red: 0.12, green: 0.56, blue: 0.24))
                    }
                }

                Section("任务轨迹") {
                    if !eventsLoaded {
                        HStack {
                            Spacer()
                            ProgressView()
                            Spacer()
                        }
                    } else if events.isEmpty {
                        Text("暂无轨迹记录")
                            .font(.caption)
                            .foregroundStyle(.secondary)
                    } else {
                        ForEach(events) { event in
                            HStack(alignment: .top, spacing: 8) {
                                Circle()
                                    .fill(event.isAlert ? Color.red : Color.green)
                                    .frame(width: 8, height: 8)
                                    .padding(.top, 4)
                                VStack(alignment: .leading, spacing: 2) {
                                    Text(event.label)
                                        .font(.system(size: 13))
                                        .foregroundStyle(event.isAlert ? Color.red : .primary)
                                    Text(SupervisorTime.dateTime(event.at))
                                        .font(.caption2)
                                        .foregroundStyle(.secondary)
                                }
                            }
                        }
                        if events.contains(where: { $0.synthesized }) {
                            Text("平台未返回事件流，以上为任务字段记录点。")
                                .font(.caption2)
                                .foregroundStyle(.secondary)
                        }
                    }
                }

                Section {
                    HStack(spacing: 12) {
                        Button {
                            onNavigateRoute("tasks")
                        } label: {
                            Text("查看任务")
                                .frame(maxWidth: .infinity)
                        }
                        .buttonStyle(.bordered)

                        Button {
                            Task { await sendNudge() }
                        } label: {
                            Text(nudgeButtonTitle)
                                .frame(maxWidth: .infinity)
                        }
                        .buttonStyle(.borderedProminent)
                        .disabled(nudgeState == .sending)
                    }
                    .listRowInsets(EdgeInsets(top: 8, leading: 12, bottom: 8, trailing: 12))

                    switch nudgeState {
                    case .sent:
                        Text("催办已发出（频道 @ 帖）。")
                            .font(.caption)
                            .foregroundStyle(.secondary)
                    case .failed(let message):
                        Text(message)
                            .font(.caption)
                            .foregroundStyle(.red)
                    default:
                        EmptyView()
                    }
                }
            }
        }
        .navigationTitle(seat.name)
        .task {
            if let task = seat.currentTask {
                events = (try? await viewModel.loadTaskEvents(taskID: task.id)) ?? []
            }
            eventsLoaded = true
        }
    }

    private var leaseText: String {
        guard let leaseExpiresAt = seat.currentTask?.leaseExpiresAt else { return "—" }
        return SupervisorTime.countdown(leaseExpiresAt.timeIntervalSinceNow)
    }

    private var nudgeButtonTitle: String {
        nudgeState == .sending ? "发送中…" : "催办"
    }

    private func dataRow(_ label: String, _ value: String) -> some View {
        HStack {
            Text(label)
                .font(.system(size: 13))
                .foregroundStyle(.secondary)
            Spacer()
            Text(value)
                .font(.system(size: 13))
        }
    }

    private func sendNudge() async {
        nudgeState = .sending
        do {
            try await viewModel.nudge(seat: seat)
            nudgeState = .sent
        } catch {
            nudgeState = .failed((error as? McpError)?.message ?? error.localizedDescription)
        }
    }
}

// MARK: - 云端待决任务卡、详情与机主裁定

private struct SupervisorPendingDecisionRow: View {
    let task: SupervisorDecisionTask

    var body: some View {
        let accent = task.isReviewing ? SupervisorSeatState.reviewing.color : SupervisorSeatState.needsDecision.color
        HStack(alignment: .top, spacing: 10) {
            RoundedRectangle(cornerRadius: 2)
                .fill(accent)
                .frame(width: 4, height: 56)

            VStack(alignment: .leading, spacing: 5) {
                HStack(alignment: .center, spacing: 6) {
                    Text(task.title.isEmpty ? task.id : task.title)
                        .font(.system(size: 14, weight: .semibold))
                        .lineLimit(1)
                    Spacer()
                    Text(task.displayStateLabel)
                        .font(.system(size: 11, weight: .bold))
                        .foregroundStyle(accent)
                        .padding(.horizontal, 8)
                        .padding(.vertical, 3)
                        .background(accent.opacity(0.14), in: Capsule())
                }

                let metaParts: [String] = [
                    task.assigneeName,
                    task.isReviewing ? task.reviewerName.flatMap { $0.isEmpty ? nil : "审：\($0)" } : nil,
                    (task.round != nil && task.maxRounds != nil) ? "第 \(task.round!)/\(task.maxRounds!) 轮" : nil,
                    task.updatedAt.map { SupervisorTime.minutesAgo($0) },
                ].compactMap { $0 }.filter { !$0.isEmpty }
                if !metaParts.isEmpty {
                    Text(metaParts.joined(separator: " · "))
                        .font(.caption)
                        .foregroundStyle(.secondary)
                        .lineLimit(1)
                }

                if task.isNeedsDecision {
                    if let reason = task.displayDecisionReason {
                        Text(reason)
                            .font(.system(size: 12))
                            .foregroundStyle(accent)
                            .lineLimit(2)
                    }
                    Text("点进详情裁定 ›")
                        .font(.system(size: 11, weight: .semibold))
                        .foregroundStyle(accent)
                } else if task.isReviewing {
                    if let commit = task.commit, !commit.isEmpty {
                        Text("提交 \(String(commit.prefix(12)))")
                            .font(.system(size: 12))
                            .foregroundStyle(.secondary)
                            .lineLimit(1)
                    }
                    Text("点进详情审查 ›")
                        .font(.system(size: 11, weight: .semibold))
                        .foregroundStyle(accent)
                }
            }
        }
        .padding(.vertical, 4)
    }
}

public struct SupervisorDecisionTaskDetailView: View {
    public let initialTask: SupervisorDecisionTask
    @ObservedObject public var viewModel: SupervisorDashboardViewModel

    @State private var task: SupervisorDecisionTask
    @State private var events: [SupervisorTaskEvent] = []
    @State private var eventsLoaded = false
    @State private var decisionBanner: String?

    public init(initialTask: SupervisorDecisionTask, viewModel: SupervisorDashboardViewModel) {
        self.initialTask = initialTask
        self.viewModel = viewModel
        _task = State(initialValue: initialTask)
    }

    public var body: some View {
        List {
            Section("任务信息") {
                Text(task.title.isEmpty ? task.id : task.title)
                    .font(.system(size: 15, weight: .semibold))
                detailRow("任务编号", task.id)
                detailRow("当前状态", task.displayStateLabel)
                if let assignee = task.assigneeName, !assignee.isEmpty {
                    detailRow("执行席位", assignee)
                }
                if let reviewer = task.reviewerName, !reviewer.isEmpty {
                    detailRow("审查席位", reviewer)
                }
                if let round = task.round, let maxRounds = task.maxRounds {
                    detailRow("轮次", "\(round)/\(maxRounds)")
                }
                if let reason = task.displayDecisionReason {
                    detailRow("待决原因", reason)
                }
                if let branch = task.branch, !branch.isEmpty {
                    detailRow("分支", branch)
                }
                if let commit = task.commit, !commit.isEmpty {
                    detailRow("提交", String(commit.prefix(12)))
                }
                if let updatedAt = task.updatedAt {
                    detailRow("更新时间", SupervisorTime.dateTime(updatedAt))
                }
                if let summary = task.summary, !summary.isEmpty {
                    VStack(alignment: .leading, spacing: 4) {
                        Text("交付摘要")
                            .font(.caption.weight(.semibold))
                            .foregroundStyle(.secondary)
                        Text(summary)
                            .font(.system(size: 13))
                    }
                    .padding(.vertical, 2)
                }
            }

            if let banner = decisionBanner {
                Section {
                    Text(banner)
                        .font(.system(size: 13, weight: .medium))
                        .foregroundStyle(Color(red: 0.12, green: 0.56, blue: 0.24))
                }
            }

            // 按任务状态呈现对应操作区：待决走 decide，待审走 verdict，其他状态不显示。
            if task.isNeedsDecision {
                SupervisorDecisionSectionView(
                    taskID: task.id,
                    expectedVersion: task.version,
                    viewModel: viewModel,
                    onDecided: { result in
                        task = result.task ?? task.withUpdatedState(result.state)
                        decisionBanner = result.state == "done"
                            ? "裁定已生效：任务已确认完成。"
                            : "裁定已生效：任务已取消。"
                        Task {
                            events = (try? await viewModel.loadTaskEvents(taskID: task.id)) ?? events
                        }
                    }
                )
            } else if task.isReviewing {
                SupervisorReviewSectionView(
                    workTaskID: task.id,
                    viewModel: viewModel,
                    onReviewed: { result in
                        if let note = result.note, !note.isEmpty {
                            decisionBanner = note
                        } else {
                            decisionBanner = result.verdict == .approve ? "审查已通过。" : "已提交修改意见。"
                        }
                        Task {
                            if let refreshed = try? await viewModel.loadTaskDetail(taskID: task.id) {
                                task = refreshed
                            } else {
                                task = task.withUpdatedState(result.verdict == .approve ? "approved" : "queued")
                            }
                            events = (try? await viewModel.loadTaskEvents(taskID: task.id)) ?? events
                        }
                    }
                )
            }

            Section("任务轨迹") {
                if !eventsLoaded {
                    HStack {
                        Spacer()
                        ProgressView()
                        Spacer()
                    }
                } else if events.isEmpty {
                    Text("暂无轨迹记录")
                        .font(.caption)
                        .foregroundStyle(.secondary)
                } else {
                    ForEach(events) { event in
                        HStack(alignment: .top, spacing: 8) {
                            Circle()
                                .fill(event.isAlert ? Color.red : Color.green)
                                .frame(width: 8, height: 8)
                                .padding(.top, 4)
                            VStack(alignment: .leading, spacing: 2) {
                                Text(event.label)
                                    .font(.system(size: 13))
                                    .foregroundStyle(event.isAlert ? Color.red : .primary)
                                Text(SupervisorTime.dateTime(event.at))
                                    .font(.caption2)
                                    .foregroundStyle(.secondary)
                            }
                        }
                    }
                }
            }
        }
        .navigationTitle("任务详情")
        .task {
            if let refreshed = try? await viewModel.loadTaskDetail(taskID: initialTask.id) {
                task = refreshed
            }
            events = (try? await viewModel.loadTaskEvents(taskID: initialTask.id)) ?? []
            eventsLoaded = true
        }
    }

    private func detailRow(_ label: String, _ value: String) -> some View {
        HStack {
            Text(label)
                .font(.system(size: 13))
                .foregroundStyle(.secondary)
            Spacer()
            Text(value)
                .font(.system(size: 13))
                .multilineTextAlignment(.trailing)
        }
    }
}

private struct SupervisorDecisionSectionView: View {
    let taskID: String
    let expectedVersion: Int?
    @ObservedObject var viewModel: SupervisorDashboardViewModel
    let onDecided: (SupervisorDecisionResult) -> Void

    @State private var reason: String = ""
    @State private var submitting = false
    @State private var errorText: String?

    private var trimmedReason: String {
        reason.trimmingCharacters(in: .whitespacesAndNewlines)
    }

    var body: some View {
        Section {
            VStack(alignment: .leading, spacing: 10) {
                Text("机主裁定")
                    .font(.system(size: 14, weight: .semibold))
                    .foregroundStyle(SupervisorSeatState.needsDecision.color)
                Text("直接提交至云端平台，裁定后看板与详情状态即时刷新。")
                    .font(.caption)
                    .foregroundStyle(.secondary)

                TextField("填写裁定理由（必填）", text: $reason, axis: .vertical)
                    .lineLimit(2...4)
                    .textFieldStyle(.roundedBorder)
                    .disabled(submitting)
                    .onChange(of: reason) { _, _ in
                        if errorText != nil { errorText = nil }
                    }

                HStack(spacing: 10) {
                    Button {
                        Task { await submit(.done) }
                    } label: {
                        Text(submitting ? "提交中…" : SupervisorDecisionAction.done.label)
                            .frame(maxWidth: .infinity)
                    }
                    .buttonStyle(.borderedProminent)
                    .tint(Color(red: 0.12, green: 0.56, blue: 0.24))
                    .disabled(submitting || trimmedReason.isEmpty)

                    Button(role: .destructive) {
                        Task { await submit(.cancel) }
                    } label: {
                        Text(submitting ? "提交中…" : SupervisorDecisionAction.cancel.label)
                            .frame(maxWidth: .infinity)
                    }
                    .buttonStyle(.bordered)
                    .disabled(submitting || trimmedReason.isEmpty)
                }

                if let errorText {
                    Text(errorText)
                        .font(.caption)
                        .foregroundStyle(.red)
                }
            }
            .padding(.vertical, 4)
        }
    }

    private func submit(_ action: SupervisorDecisionAction) async {
        guard !trimmedReason.isEmpty else {
            errorText = "请填写裁定理由"
            return
        }
        submitting = true
        errorText = nil
        do {
            let result = try await viewModel.decideTask(
                taskID: taskID,
                action: action,
                reason: trimmedReason,
                expectedVersion: expectedVersion
            )
            onDecided(result)
        } catch {
            errorText = (error as? McpError)?.message ?? error.localizedDescription
        }
        submitting = false
    }
}

private struct SupervisorReviewSectionView: View {
    let workTaskID: String
    @ObservedObject var viewModel: SupervisorDashboardViewModel
    let onReviewed: (SupervisorReviewResult) -> Void

    @State private var feedback: String = ""
    @State private var submitting = false
    @State private var errorText: String?

    private var trimmedFeedback: String {
        feedback.trimmingCharacters(in: .whitespacesAndNewlines)
    }

    var body: some View {
        Section {
            VStack(alignment: .leading, spacing: 10) {
                Text("机主代审")
                    .font(.system(size: 14, weight: .semibold))
                    .foregroundStyle(SupervisorSeatState.reviewing.color)
                Text("经平台审查子单流程提交（自动领取审查子单并校验绑定凭证），失败原样报错。")
                    .font(.caption)
                    .foregroundStyle(.secondary)

                TextField("填写审查意见（必填）", text: $feedback, axis: .vertical)
                    .lineLimit(2...4)
                    .textFieldStyle(.roundedBorder)
                    .disabled(submitting)
                    .onChange(of: feedback) { _, _ in
                        if errorText != nil { errorText = nil }
                    }

                HStack(spacing: 10) {
                    Button {
                        Task { await submit(.approve) }
                    } label: {
                        Text(submitting ? "提交中…" : SupervisorReviewVerdict.approve.label)
                            .frame(maxWidth: .infinity)
                    }
                    .buttonStyle(.borderedProminent)
                    .tint(Color(red: 0.12, green: 0.56, blue: 0.24))
                    .disabled(submitting || trimmedFeedback.isEmpty)

                    Button(role: .destructive) {
                        Task { await submit(.changesRequested) }
                    } label: {
                        Text(submitting ? "提交中…" : SupervisorReviewVerdict.changesRequested.label)
                            .frame(maxWidth: .infinity)
                    }
                    .buttonStyle(.bordered)
                    .disabled(submitting || trimmedFeedback.isEmpty)
                }

                if let errorText {
                    Text(errorText)
                        .font(.caption)
                        .foregroundStyle(.red)
                }
            }
            .padding(.vertical, 4)
        }
    }

    private func submit(_ verdict: SupervisorReviewVerdict) async {
        guard !trimmedFeedback.isEmpty else {
            errorText = "请填写审查意见"
            return
        }
        submitting = true
        errorText = nil
        do {
            let result = try await viewModel.submitReviewVerdict(
                workTaskID: workTaskID,
                verdict: verdict,
                feedback: trimmedFeedback
            )
            onReviewed(result)
        } catch {
            errorText = (error as? McpError)?.message ?? error.localizedDescription
        }
        submitting = false
    }
}

// MARK: - 平台取数 provider

/// 监督卡片是展示侧唯一快照来源；任务/轮次字段都只读消费。
/// 频道客户端在远程未配全时自动回落本地平台，本地/远程同一条路径。
public final class PlatformSupervisorProvider: SupervisorDataProvider, @unchecked Sendable {
    private let client: McpClient
    private let channelID: String

    public init(client: McpClient, channelID: String) {
        self.client = client
        self.channelID = channelID
    }

    public func loadSnapshot() async throws -> SupervisorSnapshot {
        let cardResult = try await client.callTool(name: "supervision_card", arguments: [:])
        let seats = SupervisorSeat.list(from: cardResult)
        let deviceGroups = SupervisorSeat.deviceGroups(from: cardResult)
        let listedDecisions: [SupervisorDecisionTask]
        if let listResult = try? await client.callTool(
            name: "list_tasks",
            arguments: ["state": "needs_decision", "limit": 50]
        ) {
            listedDecisions = SupervisorDecisionTask.list(from: listResult)
        } else {
            listedDecisions = []
        }
        let pendingDecisions = SupervisorDecisionTask.mergePendingDecisions(
            listed: listedDecisions,
            seats: seats
        )
        let listedReviews: [SupervisorDecisionTask]
        if let listResult = try? await client.callTool(
            name: "list_tasks",
            arguments: ["state": "reviewing", "limit": 50]
        ) {
            listedReviews = SupervisorDecisionTask.list(from: listResult)
        } else {
            listedReviews = []
        }
        let pendingReviews = SupervisorDecisionTask.mergePendingReviews(
            listed: listedReviews,
            seats: seats
        )

        let seatReviewingCount = seats.filter { $0.currentTask?.status == "reviewing" || $0.displayTurnState == "reviewing" }.count
        let summary = SupervisorSummary(
            totalSeats: seats.count,
            workingTasks: seats.filter { $0.currentTask?.status == "claimed" || $0.displayTurnState == "running" }.count,
            reviewingTasks: max(seatReviewingCount, pendingReviews.count),
            needsDecisionTasks: pendingDecisions.count,
            queuedTasks: seats.reduce(0) { $0 + $1.queuedCount },
            stalledSeats: seats.filter { $0.stalled }.count)
        return SupervisorSnapshot(
            seats: seats,
            summary: summary,
            deviceGroups: deviceGroups,
            pendingDecisions: pendingDecisions,
            pendingReviews: pendingReviews
        )
    }

    public func loadTaskDetail(taskID: String) async throws -> SupervisorDecisionTask? {
        let result = try await client.callTool(name: "get_task", arguments: ["task_id": taskID])
        let taskDict = (result["task"] as? [String: Any]) ?? result
        return SupervisorDecisionTask(dict: taskDict)
    }

    public func decideTask(
        taskID: String,
        action: SupervisorDecisionAction,
        reason: String,
        expectedVersion: Int?
    ) async throws -> SupervisorDecisionResult {
        let args = try SupervisorDecisionInput.buildArguments(
            taskID: taskID,
            action: action,
            rawReason: reason,
            expectedVersion: expectedVersion
        )
        let result = try await client.callTool(name: "decide_task", arguments: args)
        return try SupervisorDecisionInput.parseDecisionResult(fallbackTaskID: taskID, dict: result)
    }

    public func submitReviewVerdict(
        workTaskID: String,
        verdict: SupervisorReviewVerdict,
        feedback: String
    ) async throws -> SupervisorReviewResult {
        let cleanFeedback = try SupervisorReviewInput.validateFeedback(feedback)
        let listArgs = try SupervisorReviewInput.buildListReviewSubtasksArguments(workTaskID: workTaskID)
        let listResult = try await client.callTool(name: "list_tasks", arguments: listArgs)
        let subtasks = SupervisorReviewInput.parseSubtasks(from: listResult)
        let subtask = try SupervisorReviewInput.pickActiveReviewSubtask(from: subtasks)

        let claimArgs = try SupervisorReviewInput.buildClaimReviewArguments(
            reviewTaskID: subtask.id,
            expectedVersion: subtask.version
        )
        let claimResult = try await client.callTool(name: "claim_task", arguments: claimArgs)
        let claim = try SupervisorReviewInput.parseClaim(fallbackReviewTaskID: subtask.id, dict: claimResult)

        let submitArgs = try SupervisorReviewInput.buildSubmitVerdictArguments(
            reviewTaskID: claim.reviewTaskId,
            verdict: verdict,
            rawFeedback: cleanFeedback,
            executionGeneration: claim.executionGeneration,
            executionNonce: claim.executionNonce,
            expectedVersion: claim.version
        )
        let submitResult = try await client.callTool(name: "submit_result", arguments: submitArgs)
        return try SupervisorReviewInput.parseSubmitResult(
            workTaskID: workTaskID.trimmingCharacters(in: .whitespacesAndNewlines),
            reviewTaskID: claim.reviewTaskId,
            verdict: verdict,
            executionGeneration: claim.executionGeneration,
            dict: submitResult
        )
    }

    public func loadTaskEvents(taskID: String) async throws -> [SupervisorTaskEvent] {
        let result = try await client.callTool(name: "get_task", arguments: ["task_id": taskID])
        let rawEvents = (result["events"] as? [[String: Any]])
            ?? ((result["task"] as? [String: Any])?["events"] as? [[String: Any]])
            ?? []
        if !rawEvents.isEmpty {
            return rawEvents.enumerated().map { index, dict in
                let kind = SupervisorJson.string(dict, keys: ["kind", "type", "event"]) ?? ""
                let text = SupervisorJson.string(dict, keys: ["text", "message", "summary"])
                let at = SupervisorJson.date(dict, keys: ["at", "created_at", "ts"])
                let label = Self.eventLabel(kind: kind, text: text)
                return SupervisorTaskEvent(id: "\(index)", label: label, at: at,
                                           isAlert: kind == "stalled" || label.contains("停摆"))
            }
        }
        // 无事件流：由任务字段合成记录点，并如实标注。
        let taskDict = (result["task"] as? [String: Any]) ?? result
        guard let task = SupervisorCurrentTask(dict: taskDict) else { return [] }
        var points: [SupervisorTaskEvent] = []
        if let claimedAt = task.claimedAt {
            points.append(SupervisorTaskEvent(id: "claimed", label: "任务领取", at: claimedAt, synthesized: true))
        }
        if let lastProgressAt = task.lastProgressAt {
            points.append(SupervisorTaskEvent(id: "progress", label: "最后进度", at: lastProgressAt, synthesized: true))
        }
        if let leaseExpiresAt = task.leaseExpiresAt {
            points.append(SupervisorTaskEvent(id: "lease", label: "租约到期", at: leaseExpiresAt, synthesized: true))
        }
        return points.sorted { ($0.at ?? .distantPast) < ($1.at ?? .distantPast) }
    }

    public func nudge(seat: SupervisorSeat) async throws {
        guard !channelID.isEmpty else {
            throw NSError(domain: "Supervisor", code: -2,
                          userInfo: [NSLocalizedDescriptionKey: "未配置频道，无法催办"])
        }
        guard let task = seat.currentTask else {
            throw NSError(domain: "Supervisor", code: -3,
                          userInfo: [NSLocalizedDescriptionKey: "该席位当前无任务，无需催办"])
        }
        let idleText = task.lastProgressAt.map { SupervisorTime.minutesAgo($0) } ?? "未知"
        let leaseText = task.leaseExpiresAt.map { "，租约剩 \(SupervisorTime.countdown($0.timeIntervalSinceNow))" } ?? ""
        let text = "@\(seat.name) 催办：任务「\(task.title.isEmpty ? task.id : task.title)」最后进度在 \(idleText)\(leaseText)，请汇报当前进度或说明阻塞。"
        let transport = ChannelTransport(client: client)
        let seatID = seat.id.trimmingCharacters(in: .whitespacesAndNewlines)
        var mentions: [String]? = nil
        if !seatID.isEmpty,
           let channels = try? await transport.listChannels(),
           let channel = channels.first(where: { $0.id == channelID }),
           channel.participantDetails.contains(where: { $0.id == seatID }) {
            mentions = [seatID]
        }
        _ = try await transport.postMessage(channelID: channelID, text: text, mentions: mentions)
    }

    private static func eventLabel(kind: String, text: String?) -> String {
        let base: String
        switch kind {
        case "created": base = "任务创建"
        case "claimed": base = "任务领取"
        case "progress": base = "进度更新"
        case "submitted": base = "已提交交付"
        case "verdict": base = "审查结论"
        case "approved": base = "审查通过"
        case "changes_requested": base = "要求修改"
        case "rounds_exceeded": base = "返工轮次用尽"
        case "review_invalidated": base = "审查子单已作废"
        case "needs_decision": base = "等待决定"
        case "decided": base = "已裁定"
        case "task_closed": base = "已关闭收口"
        case "requeued": base = "已重排"
        case "released": base = "已释放"
        case "cancelled": base = "已取消"
        case "done": base = "已完成"
        default: base = kind.isEmpty ? "事件" : kind
        }
        if let text, !text.isEmpty { return "\(base)：\(text)" }
        return base
    }
}

/// 路由入口：从 AppState 组装 provider；平台未配置时给出诚实错误态。
public struct SupervisorScreen: View {
    @ObservedObject public var appState: AppState
    public var onNavigateRoute: (String) -> Void

    @StateObject private var viewModel: SupervisorDashboardViewModel

    public init(appState: AppState, onNavigateRoute: @escaping (String) -> Void = { _ in }) {
        self.appState = appState
        self.onNavigateRoute = onNavigateRoute
        let provider: SupervisorDataProvider
        if let client = appState.makeChannelMcpClient() {
            provider = PlatformSupervisorProvider(client: client, channelID: appState.settings.channelID)
        } else {
            provider = UnconfiguredSupervisorProvider()
        }
        _viewModel = StateObject(wrappedValue: SupervisorDashboardViewModel(provider: provider))
    }

    public var body: some View {
        SupervisorDashboardView(viewModel: viewModel, onNavigateRoute: onNavigateRoute)
    }
}

private struct UnconfiguredSupervisorProvider: SupervisorDataProvider {
    func loadSnapshot() async throws -> SupervisorSnapshot {
        throw NSError(domain: "Supervisor", code: -4,
                      userInfo: [NSLocalizedDescriptionKey: "平台未配置：请先在控制页「服务连接」里配置平台地址与凭证。"])
    }
}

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
    func loadTaskDetail(taskID: String) async throws -> SupervisorTaskDetail?
    func loadReassignCandidates(channelID: String?) async throws -> [SupervisorChannelMember]
    func requeueTask(taskID: String, reason: String, expectedVersion: Int?) async throws -> SupervisorTaskActionResult
    func cancelTask(taskID: String, reason: String, expectedVersion: Int?) async throws -> SupervisorTaskActionResult
    func reassignTask(taskID: String, agentID: String, reason: String, expectedVersion: Int?) async throws -> SupervisorTaskActionResult
    /// 催办：向席位所在频道发一条带 @ 的催办帖（门铃纪律：带 @ 才触发席位）。
    func nudge(seat: SupervisorSeat) async throws
}

public extension SupervisorDataProvider {
    func loadTaskEvents(taskID: String) async throws -> [SupervisorTaskEvent] { [] }
    func loadTaskDetail(taskID: String) async throws -> SupervisorTaskDetail? { nil }
    func loadReassignCandidates(channelID: String?) async throws -> [SupervisorChannelMember] { [] }
    func requeueTask(taskID: String, reason: String, expectedVersion: Int?) async throws -> SupervisorTaskActionResult {
        throw NSError(domain: "Supervisor", code: -1,
                      userInfo: [NSLocalizedDescriptionKey: "当前数据源不支持重排任务"])
    }
    func cancelTask(taskID: String, reason: String, expectedVersion: Int?) async throws -> SupervisorTaskActionResult {
        throw NSError(domain: "Supervisor", code: -1,
                      userInfo: [NSLocalizedDescriptionKey: "当前数据源不支持取消任务"])
    }
    func reassignTask(taskID: String, agentID: String, reason: String, expectedVersion: Int?) async throws -> SupervisorTaskActionResult {
        throw NSError(domain: "Supervisor", code: -1,
                      userInfo: [NSLocalizedDescriptionKey: "当前数据源不支持转派任务"])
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
            errorText = error.localizedDescription
            snapshot = nil
        }
        isLoading = false
    }

    public func loadTaskEvents(taskID: String) async throws -> [SupervisorTaskEvent] {
        try await provider.loadTaskEvents(taskID: taskID)
    }

    public func loadTaskDetail(taskID: String) async throws -> SupervisorTaskDetail? {
        try await provider.loadTaskDetail(taskID: taskID)
    }

    public func loadReassignCandidates(channelID: String?) async throws -> [SupervisorChannelMember] {
        try await provider.loadReassignCandidates(channelID: channelID)
    }

    public func requeueTask(taskID: String, reason: String, expectedVersion: Int?) async throws -> SupervisorTaskActionResult {
        let result = try await provider.requeueTask(taskID: taskID, reason: reason, expectedVersion: expectedVersion)
        await refresh()
        return result
    }

    public func cancelTask(taskID: String, reason: String, expectedVersion: Int?) async throws -> SupervisorTaskActionResult {
        let result = try await provider.cancelTask(taskID: taskID, reason: reason, expectedVersion: expectedVersion)
        await refresh()
        return result
    }

    public func reassignTask(taskID: String, agentID: String, reason: String, expectedVersion: Int?) async throws -> SupervisorTaskActionResult {
        let result = try await provider.reassignTask(taskID: taskID, agentID: agentID, reason: reason, expectedVersion: expectedVersion)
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
            }

            if viewModel.isLoading && viewModel.snapshot == nil {
                HStack {
                    Spacer()
                    ProgressView()
                    Spacer()
                }
            } else if viewModel.errorText == nil && viewModel.filteredSeats.isEmpty {
                Text(viewModel.seats.isEmpty ? "暂无席位数据" : "该筛选下暂无席位")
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
    @State private var detailTask: SupervisorCurrentTask?
    @State private var eventsLoaded = false
    @State private var nudgeState: NudgeState = .idle
    @State private var executingAction: SupervisorTaskExecutionAction?
    @State private var activeActionSheet: SupervisorTaskExecutionAction?
    @State private var actionReason = ""
    @State private var actionFeedback: String?
    @State private var actionFeedbackIsError = false
    @State private var reassignCandidates: [SupervisorChannelMember] = []
    @State private var loadingCandidates = false
    @State private var candidatesError: String?
    @State private var selectedReassignAgentID = ""

    private var effectiveTask: SupervisorCurrentTask? {
        detailTask ?? seat.currentTask
    }

    private var availableActions: [SupervisorTaskExecutionAction] {
        guard let task = effectiveTask else { return [] }
        return SupervisorTaskActionMatrix.availableActions(for: task)
    }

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

                if !availableActions.isEmpty {
                    Section("执行动作") {
                        HStack(spacing: 8) {
                            if availableActions.contains(.requeue) {
                                Button {
                                    actionReason = "监督页重排入队"
                                    activeActionSheet = .requeue
                                } label: {
                                    Text(executingAction == .requeue ? "重排中…" : "重排入队")
                                        .font(.caption.weight(.semibold))
                                        .frame(maxWidth: .infinity)
                                }
                                .buttonStyle(.bordered)
                                .disabled(executingAction != nil)
                            }
                            if availableActions.contains(.reassign) {
                                Button {
                                    actionReason = "监督页转派席位"
                                    selectedReassignAgentID = ""
                                    candidatesError = nil
                                    activeActionSheet = .reassign
                                    Task { await loadCandidates() }
                                } label: {
                                    Text(executingAction == .reassign ? "转派中…" : "转派席位")
                                        .font(.caption.weight(.semibold))
                                        .frame(maxWidth: .infinity)
                                }
                                .buttonStyle(.bordered)
                                .disabled(executingAction != nil)
                            }
                            if availableActions.contains(.cancel) {
                                Button(role: .destructive) {
                                    actionReason = "监督页取消任务"
                                    activeActionSheet = .cancel
                                } label: {
                                    Text(executingAction == .cancel ? "取消中…" : "取消任务")
                                        .font(.caption.weight(.semibold))
                                        .frame(maxWidth: .infinity)
                                }
                                .buttonStyle(.borderedProminent)
                                .tint(.red)
                                .disabled(executingAction != nil)
                            }
                        }
                        .listRowInsets(EdgeInsets(top: 8, leading: 12, bottom: 8, trailing: 12))

                        if let actionFeedback {
                            Text(actionFeedback)
                                .font(.caption)
                                .foregroundStyle(actionFeedbackIsError ? Color.red : Color.green)
                        }
                    }
                }
            }
        }
        .navigationTitle(seat.name)
        .task {
            await reloadTaskDetail()
        }
        .sheet(item: $activeActionSheet) { action in
            actionDialogSheet(for: action)
        }
    }

    @ViewBuilder
    private func actionDialogSheet(for action: SupervisorTaskExecutionAction) -> some View {
        let taskTitle = (effectiveTask?.title.isEmpty == false ? effectiveTask?.title : effectiveTask?.id) ?? ""
        NavigationStack {
            Form {
                switch action {
                case .requeue:
                    Section {
                        Text("将任务「\(taskTitle)」重新放回排队（queued），清除当前过期租约或释放待裁定状态。")
                            .font(.subheadline)
                        TextField("重排理由", text: $actionReason)
                    }
                case .cancel:
                    Section {
                        Text("任务：「\(taskTitle)」")
                            .font(.subheadline.weight(.semibold))
                        Text("影响：取消后任务将进入终态（cancelled），不可直接恢复；若当前正在执行，将清除认领与租约并作废待派发记录。")
                            .font(.subheadline)
                            .foregroundStyle(.red)
                        TextField("取消理由", text: $actionReason)
                    }
                case .reassign:
                    Section("选择新的频道成员席位") {
                        if loadingCandidates {
                            HStack {
                                Spacer()
                                ProgressView()
                                Spacer()
                            }
                        } else if let candidatesError {
                            Text(candidatesError)
                                .font(.caption)
                                .foregroundStyle(.red)
                        } else if reassignCandidates.isEmpty {
                            Text("未获取到频道成员名单，无法转派。")
                                .font(.caption)
                                .foregroundStyle(.secondary)
                        } else {
                            Picker("目标席位", selection: $selectedReassignAgentID) {
                                ForEach(reassignCandidates) { member in
                                    let suffix = (member.role?.isEmpty == false) ? " (\(member.role!))" : ""
                                    Text("\(member.name)\(suffix)").tag(member.id)
                                }
                            }
                            .pickerStyle(.inline)
                        }
                    }
                    Section("转交理由") {
                        TextField("转交理由", text: $actionReason)
                    }
                }
            }
            .navigationTitle(action == .cancel ? "确认取消任务？" : action.label)
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button("返回") { activeActionSheet = nil }
                }
                ToolbarItem(placement: .confirmationAction) {
                    Button(action == .cancel ? "确认取消" : "确认", role: action.isDangerous ? .destructive : nil) {
                        Task { await runExecutionAction(action) }
                    }
                    .disabled(isConfirmDisabled(for: action))
                }
            }
        }
    }

    private func isConfirmDisabled(for action: SupervisorTaskExecutionAction) -> Bool {
        if executingAction != nil { return true }
        if actionReason.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty { return true }
        if action == .reassign && selectedReassignAgentID.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty {
            return true
        }
        return false
    }

    private func reloadTaskDetail() async {
        guard let task = seat.currentTask else {
            detailTask = nil
            events = []
            eventsLoaded = true
            return
        }
        if let detail = try? await viewModel.loadTaskDetail(taskID: task.id) {
            detailTask = detail.task
            events = detail.events
        } else {
            detailTask = nil
            events = (try? await viewModel.loadTaskEvents(taskID: task.id)) ?? []
        }
        eventsLoaded = true
    }

    private func loadCandidates() async {
        loadingCandidates = true
        defer { loadingCandidates = false }
        do {
            let members = try await viewModel.loadReassignCandidates(channelID: effectiveTask?.channelId)
            reassignCandidates = members
            let currentAssignee = effectiveTask?.assigneeId ?? seat.id
            selectedReassignAgentID = members.first(where: { $0.id != currentAssignee })?.id ?? members.first?.id ?? ""
        } catch {
            reassignCandidates = []
            candidatesError = error.localizedDescription
        }
    }

    private func runExecutionAction(_ action: SupervisorTaskExecutionAction) async {
        guard let task = effectiveTask else { return }
        let reason = actionReason.trimmingCharacters(in: .whitespacesAndNewlines)
        let targetAgent = selectedReassignAgentID
        activeActionSheet = nil
        executingAction = action
        defer { executingAction = nil }
        do {
            let result: SupervisorTaskActionResult
            switch action {
            case .requeue:
                result = try await viewModel.requeueTask(taskID: task.id, reason: reason, expectedVersion: task.version)
            case .cancel:
                result = try await viewModel.cancelTask(taskID: task.id, reason: reason, expectedVersion: task.version)
            case .reassign:
                result = try await viewModel.reassignTask(taskID: task.id, agentID: targetAgent, reason: reason, expectedVersion: task.version)
            }
            actionFeedback = result.message
            actionFeedbackIsError = false
            await reloadTaskDetail()
        } catch {
            actionFeedback = error.localizedDescription
            actionFeedbackIsError = true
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
            nudgeState = .failed(error.localizedDescription)
        }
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

        let summary = SupervisorSummary(
            totalSeats: seats.count,
            workingTasks: seats.filter { $0.currentTask?.status == "claimed" || $0.displayTurnState == "running" }.count,
            reviewingTasks: seats.filter { $0.currentTask?.status == "reviewing" || $0.displayTurnState == "reviewing" }.count,
            needsDecisionTasks: seats.filter { $0.currentTask?.status == "needs_decision" }.count,
            queuedTasks: seats.reduce(0) { $0 + $1.queuedCount },
            stalledSeats: seats.filter { $0.stalled }.count)
        return SupervisorSnapshot(seats: seats, summary: summary, deviceGroups: deviceGroups)
    }

    public func loadTaskEvents(taskID: String) async throws -> [SupervisorTaskEvent] {
        let result = try await client.callTool(name: "get_task", arguments: ["task_id": taskID])
        return Self.parseTaskEvents(result: result)
    }

    public func loadTaskDetail(taskID: String) async throws -> SupervisorTaskDetail? {
        let result = try await client.callTool(name: "get_task", arguments: ["task_id": taskID])
        let taskDict = (result["task"] as? [String: Any]) ?? result
        guard let task = SupervisorCurrentTask(dict: taskDict) else { return nil }
        return SupervisorTaskDetail(task: task, events: Self.parseTaskEvents(result: result))
    }

    public func loadReassignCandidates(channelID: String?) async throws -> [SupervisorChannelMember] {
        let transport = ChannelTransport(client: client)
        let channels = try await transport.listChannels()
        let targetID = (channelID?.isEmpty == false ? channelID : nil) ?? (self.channelID.isEmpty ? nil : self.channelID)
        let channel = targetID.flatMap { id in channels.first(where: { $0.id == id }) }
            ?? channels.first(where: { !$0.isDM })
        guard let channel else { return [] }
        if !channel.participantDetails.isEmpty {
            return channel.participantDetails
                .filter { !$0.id.isEmpty }
                .map { SupervisorChannelMember(id: $0.id, name: $0.name.isEmpty ? $0.id : $0.name, role: $0.role) }
        }
        return channel.participants
            .filter { !$0.isEmpty }
            .map { SupervisorChannelMember(id: $0, name: $0, role: nil) }
    }

    public func requeueTask(taskID: String, reason: String, expectedVersion: Int?) async throws -> SupervisorTaskActionResult {
        let args = try SupervisorTaskActionPayload.buildRequeueArgs(taskID: taskID, reason: reason, expectedVersion: expectedVersion)
        let result = try await client.callTool(name: SupervisorTaskExecutionAction.requeue.toolName, arguments: args)
        return try Self.parseActionResult(action: .requeue, result: result, successMessage: "任务已重新入队。")
    }

    public func cancelTask(taskID: String, reason: String, expectedVersion: Int?) async throws -> SupervisorTaskActionResult {
        let args = try SupervisorTaskActionPayload.buildCancelArgs(taskID: taskID, reason: reason, expectedVersion: expectedVersion)
        let result = try await client.callTool(name: SupervisorTaskExecutionAction.cancel.toolName, arguments: args)
        return try Self.parseActionResult(action: .cancel, result: result, successMessage: "任务已取消。")
    }

    public func reassignTask(taskID: String, agentID: String, reason: String, expectedVersion: Int?) async throws -> SupervisorTaskActionResult {
        let args = try SupervisorTaskActionPayload.buildReassignArgs(taskID: taskID, agentID: agentID, reason: reason, expectedVersion: expectedVersion)
        let result = try await client.callTool(name: SupervisorTaskExecutionAction.reassign.toolName, arguments: args)
        let taskDict = result["task"] as? [String: Any]
        let newAssignee = SupervisorJson.string(taskDict, keys: ["assignee_name"]) ?? agentID
        return try Self.parseActionResult(action: .reassign, result: result, successMessage: "任务已转派给 \(newAssignee)。")
    }

    private static func parseActionResult(
        action: SupervisorTaskExecutionAction,
        result: [String: Any],
        successMessage: String
    ) throws -> SupervisorTaskActionResult {
        let ok = SupervisorJson.bool(result, key: "ok") ?? false
        guard ok else {
            let err = SupervisorJson.string(result, keys: ["error", "message", "detail"])
                ?? "平台未确认 \(action.toolName) 执行成功"
            throw NSError(domain: "Supervisor", code: -15, userInfo: [NSLocalizedDescriptionKey: err])
        }
        let taskDict = result["task"] as? [String: Any]
        let newState = SupervisorJson.string(result, keys: ["state"])
            ?? SupervisorJson.string(taskDict, keys: ["state", "status"])
        return SupervisorTaskActionResult(ok: true, action: action, message: successMessage, newState: newState)
    }

    private static func parseTaskEvents(result: [String: Any]) -> [SupervisorTaskEvent] {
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
        case "approved": base = "审查通过"
        case "needs_decision": base = "等待决定"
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

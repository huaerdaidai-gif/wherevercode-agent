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
    /// 催办：向席位所在频道发一条带 @ 的催办帖（门铃纪律：带 @ 才触发席位）。
    func nudge(seat: SupervisorSeat) async throws
}

public extension SupervisorDataProvider {
    func loadTaskEvents(taskID: String) async throws -> [SupervisorTaskEvent] { [] }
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

public struct SupervisorSeatDetailView: View {
    public let seat: SupervisorSeat
    @ObservedObject public var viewModel: SupervisorDashboardViewModel
    public var onNavigateRoute: (String) -> Void = { _ in }

    @State private var events: [SupervisorTaskEvent] = []
    @State private var eventsLoaded = false
    @State private var nudgeState: NudgeState = .idle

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
                if let percent = seat.verifiedProgressPercent,
                   let done = seat.stepsDone ?? seat.currentTask?.stepsDone,
                   let total = seat.stepsTotal ?? seat.currentTask?.stepsTotal {
                    dataRow("步骤进度", "\(done)/\(total) 步 · \(percent)%")
                }
                dataRow("最后进度", SupervisorTime.minutesAgo(seat.currentTask?.lastProgressAt))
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
            nudgeState = .failed(error.localizedDescription)
        }
    }
}

// MARK: - 平台取数 provider

/// 组合取数：频道名册（在场）+ list_tasks（当前任务/排队/状态汇总）。
/// 频道客户端在远程未配全时自动回落本地平台，本地/远程同一条路径。
public final class PlatformSupervisorProvider: SupervisorDataProvider, @unchecked Sendable {
    private let client: McpClient
    private let channelID: String

    public init(client: McpClient, channelID: String) {
        self.client = client
        self.channelID = channelID
    }

    public func loadSnapshot() async throws -> SupervisorSnapshot {
        let transport = ChannelTransport(client: client)
        let channels = try await transport.listChannels()
        let channel = channels.first { $0.id == channelID } ?? channels.first { !$0.isDM }

        let taskResult = try await client.callTool(name: "list_tasks", arguments: [:])
        let taskDicts = (taskResult["tasks"] as? [[String: Any]]) ?? []
        let tasks = taskDicts.compactMap(ParsedTask.init(dict:))

        var seats: [SupervisorSeat] = []
        var seen = Set<String>()
        for participant in channel?.participantDetails ?? [] {
            if participant.isAgent == false { continue }
            seen.insert(participant.id)
            seats.append(makeSeat(id: participant.id, name: participant.name,
                                  presenceState: participant.presenceState,
                                  lastActionAt: participant.presenceLastSeen.map { Date(timeIntervalSince1970: $0) },
                                  tasks: tasks))
        }
        // 名册里没有、但持有活跃任务的席位也上看板（名册滞后时不漏人）。
        for holderId in Set(tasks.filter { $0.isActive }.compactMap { $0.holderId }) where !seen.contains(holderId) {
            let holderTasks = tasks.filter { $0.holderId == holderId }
            let name = holderTasks.first?.holderName ?? holderId
            seats.append(makeSeat(id: holderId, name: name, presenceState: nil, lastActionAt: nil, tasks: tasks))
        }

        let summary = SupervisorSummary(
            totalSeats: seats.count,
            workingTasks: tasks.filter { $0.state == "claimed" }.count,
            reviewingTasks: tasks.filter { $0.state == "reviewing" }.count,
            needsDecisionTasks: tasks.filter { $0.state == "needs_decision" }.count,
            queuedTasks: tasks.filter { $0.state == "queued" }.count,
            stalledSeats: seats.filter { $0.stalled }.count)
        return SupervisorSnapshot(seats: seats, summary: summary)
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
        _ = try await transport.postMessage(channelID: channelID, text: text)
    }

    private func makeSeat(id: String, name: String, presenceState: String?, lastActionAt: Date?, tasks: [ParsedTask]) -> SupervisorSeat {
        let mine = tasks.filter { $0.holderId == id }
        let active = mine.filter { $0.isActive }
            .sorted { $0.updatedAt > $1.updatedAt }
            .first
        let currentTask = active.map {
            SupervisorCurrentTask(
                id: $0.id,
                title: $0.title,
                status: $0.state,
                claimedAt: $0.claimedAt,
                leaseExpiresAt: $0.leaseExpiresAt,
                lastProgressAt: $0.lastProgressAt)
        }
        let queuedCount = tasks.filter { $0.state == "queued" && ($0.reservedForId ?? $0.assigneeId) == id }.count
        return SupervisorSeat(id: id, name: name, presenceState: presenceState,
                              lastActionAt: lastActionAt, currentTask: currentTask,
                              queuedCount: queuedCount)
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

/// list_tasks 返回行的容错解析（远程平台与本地平台同一口径）。
private struct ParsedTask {
    let id: String
    let title: String
    let state: String
    let assigneeId: String?
    let claimedById: String?
    let claimedByName: String?
    let reservedForId: String?
    let claimedAt: Date?
    let leaseExpiresAt: Date?
    let lastProgressAt: Date?
    let updatedAt: Date

    var holderId: String? { claimedById ?? assigneeId }
    var holderName: String? { claimedByName }
    var isActive: Bool { state == "claimed" || state == "reviewing" || state == "needs_decision" }

    init?(dict: [String: Any]) {
        guard let id = SupervisorJson.string(dict, keys: ["task_id", "id"]), !id.isEmpty else { return nil }
        self.id = id
        self.title = SupervisorJson.string(dict, keys: ["title"]) ?? ""
        self.state = SupervisorJson.string(dict, keys: ["state", "status"]) ?? ""
        self.assigneeId = SupervisorJson.string(dict, keys: ["assignee_id", "assigneeId"])
        self.claimedById = SupervisorJson.string(dict, keys: ["claimed_by_id", "claimedById"])
        self.claimedByName = SupervisorJson.string(dict, keys: ["claimed_by_name", "claimedByName", "assignee_name"])
        self.reservedForId = SupervisorJson.string(dict, keys: ["reserved_for_id", "reservedForId"])
        self.claimedAt = SupervisorJson.date(dict, keys: ["claimed_at"])
        self.leaseExpiresAt = SupervisorJson.date(dict, keys: ["lease_until", "lease_expires_at"])
        let updated = SupervisorJson.date(dict, keys: ["updated_at"]) ?? Date(timeIntervalSince1970: 0)
        self.updatedAt = updated
        // 最后进度：平台有 last_progress_at 用之，否则以任务最后动态时间兜底
        //（report_progress 本就会刷新 updated_at；无进度事件时不伪造时间）。
        self.lastProgressAt = SupervisorJson.date(dict, keys: ["last_progress_at", "progress_at"]) ?? (updated.timeIntervalSince1970 > 0 ? updated : nil)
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

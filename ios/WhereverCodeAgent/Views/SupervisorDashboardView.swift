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
    func renameSeatID(oldID: String, newID: String) async throws -> SupervisorSeatRenameResult
    func deleteSeat(agentID: String) async throws
    func loadTaskEvents(taskID: String) async throws -> [SupervisorTaskEvent]
    func loadTaskDetail(taskID: String) async throws -> SupervisorDecisionTask?
    func decideTask(
        taskID: String,
        action: SupervisorDecisionAction,
        reason: String,
        expectedVersion: Int?
    ) async throws -> SupervisorDecisionResult
    func loadSeatTaskDetail(taskID: String) async throws -> SupervisorTaskDetail?
    func loadReassignCandidates(channelID: String?) async throws -> [SupervisorChannelMember]
    func requeueTask(taskID: String, reason: String, expectedVersion: Int?) async throws -> SupervisorTaskActionResult
    func cancelTask(taskID: String, reason: String, expectedVersion: Int?) async throws -> SupervisorTaskActionResult
    func reassignTask(taskID: String, agentID: String, reason: String, expectedVersion: Int?) async throws -> SupervisorTaskActionResult
    /// 催办：向席位所在频道发一条带 @ 的催办帖（门铃纪律：带 @ 才触发席位）。
    func nudge(seat: SupervisorSeat) async throws
    /// 订阅平台监督事件流；返回 nil 表示不支持，视图自动回退现行快照轮询。
    func observeSupervisionEvents(afterSeq: Int64, projectID: String?) -> AsyncStream<SupervisionStreamSignal>?
    /// 会话直播快照（轮询刷新，非推送）：通用所有席位，以 agent_id 为键。
    func loadSessionLive(agentID: String, afterSeq: Int64?) async throws -> SessionLiveSnapshot
    /// 会话直播远程输入：instruction 文本 / tap 归一化坐标 / key 按键。
    func sendSessionInput(
        agentID: String, kind: String, text: String?, x: Double?, y: Double?, sessionID: String?
    ) async throws -> SessionLiveInputResult
}

public struct SupervisorSeatRenameResult: Equatable, Sendable {
    public let oldID: String
    public let newID: String
    public let aliasExpiresAt: String

    public init(oldID: String, newID: String, aliasExpiresAt: String) {
        self.oldID = oldID
        self.newID = newID
        self.aliasExpiresAt = aliasExpiresAt
    }
}

public extension SupervisorDataProvider {
    func renameSeatID(oldID: String, newID: String) async throws -> SupervisorSeatRenameResult {
        throw NSError(domain: "Supervisor", code: -1,
                      userInfo: [NSLocalizedDescriptionKey: "当前数据源不支持修改席位 ID"])
    }
    func deleteSeat(agentID: String) async throws {
        throw NSError(domain: "Supervisor", code: -18,
                      userInfo: [NSLocalizedDescriptionKey: "当前数据源不支持删除席位"])
    }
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
    func loadSeatTaskDetail(taskID: String) async throws -> SupervisorTaskDetail? { nil }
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
    func observeSupervisionEvents(afterSeq: Int64, projectID: String?) -> AsyncStream<SupervisionStreamSignal>? { nil }
    func loadSessionLive(agentID: String, afterSeq: Int64?) async throws -> SessionLiveSnapshot {
        throw NSError(domain: "SessionLive", code: -30,
                      userInfo: [NSLocalizedDescriptionKey: "当前数据源不支持会话直播"])
    }
    func sendSessionInput(
        agentID: String, kind: String, text: String?, x: Double?, y: Double?, sessionID: String?
    ) async throws -> SessionLiveInputResult {
        throw NSError(domain: "SessionLive", code: -30,
                      userInfo: [NSLocalizedDescriptionKey: "当前数据源不支持会话直播输入"])
    }
}

/// 进程级监督快照缓存：离开再进入先显上次数据静默增量刷新，不整页重载。
@MainActor
public enum SupervisorSnapshotCache {
    public static var lastSnapshot: SupervisorSnapshot?
    public static var lastSeq: Int64 = 0
    public static var lastToolSeq: Int64 = 0
    public static var lastLiveFeed: [SupervisionLiveFeedItem] = []
    public static func clearForTest() { lastSnapshot = nil; lastSeq = 0; lastToolSeq = 0; lastLiveFeed = [] }
}

@MainActor
public final class SupervisorDashboardViewModel: ObservableObject {
    @Published public private(set) var snapshot: SupervisorSnapshot?
    @Published public private(set) var sourceMode: SupervisorSourceMode = .platform
    @Published public private(set) var errorText: String?
    @Published public private(set) var isLoading = false
    @Published public private(set) var connectionState: SupervisorConnectionState = .connecting
    @Published public private(set) var liveFeed: [SupervisionLiveFeedItem] = []
    @Published public private(set) var seatLiveActivity: [String: SupervisionLiveFeedItem] = [:]
    @Published public var filter: SupervisorFilter = .all

    public private(set) var lastSeq: Int64 = 0
    public private(set) var lastToolSeq: Int64 = 0
    public private(set) var rateLimitAttempt: Int = 0
    private let maxLiveFeedItems = 60

    private let provider: SupervisorDataProvider
    private let pollIntervalNs: UInt64
    private let reconnectDelaysNs: [UInt64]
    private let eventRefreshDebounceNs: UInt64
    private let effectiveMinAutoRefreshIntervalNs: UInt64
    private let rateLimitBackoffDelaysNs: [UInt64]
    private let clockNs: () -> UInt64

    private var visible = false
    private var reconnectAttempt = 0
    private var rateLimitUntilNs: UInt64 = 0
    private var lastSuccessfulRefreshAtNs: UInt64? = nil
    private var streamTask: Task<Void, Never>?
    private var pollTask: Task<Void, Never>?
    private var reconnectTask: Task<Void, Never>?
    private var refreshTask: Task<Void, Never>?
    private var rateLimitRetryTask: Task<Void, Never>?
    private var pendingRefresh = false

    public init(
        provider: SupervisorDataProvider,
        pollIntervalNs: UInt64 = SupervisionRateLimitPolicy.defaultPollIntervalNs,
        reconnectDelaysNs: [UInt64] = SupervisionRateLimitPolicy.defaultReconnectDelaysNs,
        eventRefreshDebounceNs: UInt64 = SupervisionRateLimitPolicy.defaultEventRefreshDebounceNs,
        minAutoRefreshIntervalNs: UInt64? = nil,
        rateLimitBackoffDelaysNs: [UInt64] = SupervisionRateLimitPolicy.defaultBackoffDelaysNs,
        clockNs: @escaping () -> UInt64 = { DispatchTime.now().uptimeNanoseconds }
    ) {
        self.provider = provider
        self.pollIntervalNs = pollIntervalNs
        self.reconnectDelaysNs = reconnectDelaysNs
        self.eventRefreshDebounceNs = eventRefreshDebounceNs
        self.effectiveMinAutoRefreshIntervalNs = minAutoRefreshIntervalNs
            ?? (eventRefreshDebounceNs == 0 ? 0 : SupervisionRateLimitPolicy.defaultMinAutoRefreshIntervalNs)
        self.rateLimitBackoffDelaysNs = rateLimitBackoffDelaysNs
        self.clockNs = clockNs
        self.snapshot = SupervisorSnapshotCache.lastSnapshot
        self.sourceMode = SupervisorSnapshotCache.lastSnapshot?.sourceMode ?? .platform
        self.lastSeq = SupervisorSnapshotCache.lastSeq
        self.lastToolSeq = SupervisorSnapshotCache.lastToolSeq
        self.liveFeed = SupervisorSnapshotCache.lastLiveFeed
        // 仅有缓存快照时非 loading 种子启动；无缓存保留首次加载态。
        self.isLoading = SupervisorSnapshotCache.lastSnapshot == nil
    }

    /// 把当前有效快照与已推进的 seq/toolSeq/liveFeed 同步回进程缓存，
    /// 离开再进入可按游标续接、不整页重载。失败路径不调用，快照不被错误态覆盖。
    private func persistSnapshotCache() {
        if let snapshot {
            SupervisorSnapshotCache.lastSnapshot = snapshot
        }
        SupervisorSnapshotCache.lastSeq = lastSeq
        SupervisorSnapshotCache.lastToolSeq = lastToolSeq
        SupervisorSnapshotCache.lastLiveFeed = liveFeed
    }

    deinit {
        streamTask?.cancel()
        pollTask?.cancel()
        reconnectTask?.cancel()
        refreshTask?.cancel()
        rateLimitRetryTask?.cancel()
    }

    public var seats: [SupervisorSeat] { snapshot?.seats ?? [] }
    public var deviceGroups: [SupervisorDeviceGroup] { snapshot?.deviceGroups ?? [] }
    public var pendingDecisions: [SupervisorDecisionTask] { snapshot?.pendingDecisions ?? [] }
    public var summary: SupervisorSummary { snapshot?.summary ?? .empty }

    public var filteredSeats: [SupervisorSeat] {
        SupervisorSeat.sortedForBoard(seats.filter { filter.includes($0) })
    }

    public func selectSummaryItem(_ item: SupervisorSummaryItem) {
        filter = item.targetFilter
    }

    public func setVisible(_ isVisible: Bool) {
        guard visible != isVisible else { return }
        visible = isVisible
        if isVisible {
            reconnectAttempt = 0
            let remainingCooldown = remainingRateLimitCooldownNs()
            if remainingCooldown > 0 {
                scheduleRateLimitSilentRetry(waitNs: remainingCooldown)
            } else {
                requestRefresh(showLoading: snapshot == nil, force: true)
            }
            startStream()
        } else {
            stopAllActiveTasks()
            connectionState = .disconnected
        }
    }

    public func manualRefresh() async {
        rateLimitRetryTask?.cancel()
        rateLimitRetryTask = nil
        await refresh()
        if visible && connectionState == .fallbackDisconnected && remainingRateLimitCooldownNs() == 0 {
            reconnectTask?.cancel()
            reconnectAttempt = 0
            startStream()
        }
    }

    public func refresh() async {
        isLoading = snapshot == nil
        do {
            let loaded = try await provider.loadSnapshot()
            lastSuccessfulRefreshAtNs = clockNs()
            rateLimitAttempt = 0
            rateLimitUntilNs = 0
            rateLimitRetryTask?.cancel()
            rateLimitRetryTask = nil
            snapshot = loaded
            persistSnapshotCache()
            sourceMode = loaded.sourceMode
            errorText = nil
        } catch is CancellationError {
            isLoading = false
            return
        } catch {
            if let rateLimit = SupervisionRateLimitPolicy.detectRateLimit(error) {
                let waitNs = recordRateLimitBackoff(retryAfterSeconds: rateLimit.retryAfterSeconds)
                scheduleRateLimitSilentRetry(waitNs: waitNs)
            } else {
                errorText = (error as? McpError)?.message ?? error.localizedDescription
                if snapshot == nil { sourceMode = .platform }
            }
        }
        isLoading = false
    }

    public func loadTaskEvents(taskID: String) async throws -> [SupervisorTaskEvent] {
        try await provider.loadTaskEvents(taskID: taskID)
    }

    public func renameSeatID(oldID: String, newID: String) async throws -> SupervisorSeatRenameResult {
        let result = try await provider.renameSeatID(oldID: oldID, newID: newID)
        await refresh()
        return result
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

    public func loadSeatTaskDetail(taskID: String) async throws -> SupervisorTaskDetail? {
        try await provider.loadSeatTaskDetail(taskID: taskID)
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

    public func loadSessionLive(agentID: String, afterSeq: Int64? = nil) async throws -> SessionLiveSnapshot {
        try await provider.loadSessionLive(agentID: agentID, afterSeq: afterSeq)
    }

    public func sendSessionInput(
        agentID: String, kind: String, text: String? = nil,
        x: Double? = nil, y: Double? = nil, sessionID: String? = nil
    ) async throws -> SessionLiveInputResult {
        try await provider.sendSessionInput(
            agentID: agentID, kind: kind, text: text, x: x, y: y, sessionID: sessionID)
    }

    private func stopAllActiveTasks() {
        streamTask?.cancel()
        streamTask = nil
        pollTask?.cancel()
        pollTask = nil
        reconnectTask?.cancel()
        reconnectTask = nil
        refreshTask?.cancel()
        refreshTask = nil
        rateLimitRetryTask?.cancel()
        rateLimitRetryTask = nil
        pendingRefresh = false
    }

    private func remainingRateLimitCooldownNs() -> UInt64 {
        guard rateLimitUntilNs > 0 else { return 0 }
        let now = clockNs()
        return rateLimitUntilNs > now ? (rateLimitUntilNs - now) : 0
    }

    private func startStream() {
        guard visible else { return }
        streamTask?.cancel()
        reconnectTask?.cancel()
        guard let stream = provider.observeSupervisionEvents(afterSeq: lastSeq, projectID: nil) else {
            enterFallback(.fallbackUnsupported, scheduleReconnect: false)
            return
        }
        connectionState = .connecting
        streamTask = Task { [weak self] in
            var endedExplicitly = false
            for await signal in stream {
                guard let self, self.visible, !Task.isCancelled else { return }
                switch signal {
                case .event(let event):
                    self.handleStreamEvent(event)
                case .closed(let reason):
                    endedExplicitly = true
                    self.handleStreamClosed(reason)
                }
            }
            guard let self, self.visible, !Task.isCancelled else { return }
            if !endedExplicitly {
                self.handleStreamClosed(.disconnected)
            }
        }
    }

    private func handleStreamEvent(_ event: SupervisionStreamEvent) {
        if event.seq > lastSeq {
            lastSeq = event.seq
        }
        if event.toolSeq > lastToolSeq {
            lastToolSeq = event.toolSeq
        }
        if event.nextAfterToolSeq > lastToolSeq {
            lastToolSeq = event.nextAfterToolSeq
        }
        switch event.type {
        case .snapshot:
            if !event.authorized {
                streamTask?.cancel()
                streamTask = nil
                enterFallback(.fallbackUnsupported, scheduleReconnect: false)
                return
            }
            reconnectAttempt = 0
            pollTask?.cancel()
            pollTask = nil
            reconnectTask?.cancel()
            reconnectTask = nil
            mergeLiveFeed(event.recentEvents)
            connectionState = .live
            requestRefresh(showLoading: false, debounce: false, force: false)
        case .heartbeat:
            // 心跳只保活，不触发快照拉取。
            break
        default:
            if let feedItem = event.toLiveFeedItem() {
                mergeLiveFeed([feedItem])
            }
            if event.type.shouldRefreshSnapshot {
                requestRefresh(showLoading: false, debounce: true, force: false)
            }
        }
        // 事件流推进的 seq/toolSeq（含心跳）与 liveFeed 回写缓存，重建后按游标续接。
        persistSnapshotCache()
    }

    private func mergeLiveFeed(_ incoming: [SupervisionLiveFeedItem]) {
        guard !incoming.isEmpty else { return }
        var orderedIDs: [String] = []
        var byID: [String: SupervisionLiveFeedItem] = [:]
        for item in liveFeed {
            if byID[item.id] == nil {
                orderedIDs.append(item.id)
            }
            byID[item.id] = item
        }
        var updatedSeatMap = seatLiveActivity
        for item in incoming {
            if byID[item.id] == nil {
                orderedIDs.append(item.id)
            }
            byID[item.id] = item
            if let aid = item.agentID, !aid.isEmpty {
                updatedSeatMap[aid] = item
            }
        }
        let all = orderedIDs.compactMap { byID[$0] }
        liveFeed = all.count > maxLiveFeedItems ? Array(all.suffix(maxLiveFeedItems)) : all
        seatLiveActivity = updatedSeatMap
        persistSnapshotCache()
    }

    private func handleStreamClosed(_ reason: SupervisionStreamCloseReason) {
        streamTask = nil
        switch reason {
        case .unsupported, .unauthorized:
            enterFallback(.fallbackUnsupported, scheduleReconnect: false)
        case .rateLimited(let retryAfterSeconds):
            let waitNs = recordRateLimitBackoff(retryAfterSeconds: retryAfterSeconds)
            enterFallback(.fallbackDisconnected, scheduleReconnect: true, reconnectOverrideNs: waitNs)
        case .disconnected:
            let cooldown = remainingRateLimitCooldownNs()
            enterFallback(
                .fallbackDisconnected,
                scheduleReconnect: true,
                reconnectOverrideNs: cooldown > 0 ? cooldown : nil
            )
        }
    }

    private func enterFallback(
        _ state: SupervisorConnectionState,
        scheduleReconnect: Bool,
        reconnectOverrideNs: UInt64? = nil
    ) {
        guard visible else { return }
        connectionState = state
        ensureFallbackPolling()
        if scheduleReconnect {
            scheduleStreamReconnect(overrideWaitNs: reconnectOverrideNs)
        }
    }

    private func ensureFallbackPolling() {
        guard visible, pollTask == nil else { return }
        let interval = pollIntervalNs
        pollTask = Task { [weak self] in
            while !Task.isCancelled {
                try? await Task.sleep(nanoseconds: interval)
                guard let self, self.visible, !Task.isCancelled else { break }
                if self.remainingRateLimitCooldownNs() > 0 {
                    // 处于 429 退避冷却期：跳过本次轮询，由静默重试任务到期统一重试。
                    continue
                }
                self.requestRefresh(showLoading: false, debounce: false, force: false)
            }
        }
    }

    private func scheduleStreamReconnect(overrideWaitNs: UInt64? = nil) {
        guard visible else { return }
        reconnectTask?.cancel()
        let waitNs: UInt64
        if let overrideWaitNs {
            waitNs = overrideWaitNs
        } else {
            let idx = min(reconnectAttempt, max(0, reconnectDelaysNs.count - 1))
            let baseWait = reconnectDelaysNs.isEmpty ? 45_000_000_000 : reconnectDelaysNs[idx]
            reconnectAttempt += 1
            waitNs = max(baseWait, remainingRateLimitCooldownNs())
        }
        reconnectTask = Task { [weak self] in
            try? await Task.sleep(nanoseconds: waitNs)
            guard let self, self.visible, !Task.isCancelled else { return }
            self.startStream()
        }
    }

    @discardableResult
    private func recordRateLimitBackoff(retryAfterSeconds: TimeInterval?) -> UInt64 {
        let waitNs = SupervisionRateLimitPolicy.nextBackoffNs(
            attempt: rateLimitAttempt,
            delaysNs: rateLimitBackoffDelaysNs,
            retryAfterSeconds: retryAfterSeconds
        )
        rateLimitAttempt += 1
        let now = clockNs()
        let candidateUntil = now &+ waitNs
        if candidateUntil > rateLimitUntilNs {
            rateLimitUntilNs = candidateUntil
        }
        return waitNs
    }

    private func scheduleRateLimitSilentRetry(waitNs: UInt64) {
        guard visible else { return }
        rateLimitRetryTask?.cancel()
        rateLimitRetryTask = Task { [weak self] in
            try? await Task.sleep(nanoseconds: waitNs)
            guard let self, self.visible, !Task.isCancelled else { return }
            self.rateLimitRetryTask = nil
            self.requestRefresh(showLoading: false, debounce: false, force: true)
        }
    }

    private func computeAutoRefreshDelayNs(debounce: Bool) -> UInt64 {
        let debounceWait: UInt64 = (debounce && eventRefreshDebounceNs > 0) ? eventRefreshDebounceNs : 0
        let throttleWait: UInt64
        if effectiveMinAutoRefreshIntervalNs > 0, let lastRefreshAt = lastSuccessfulRefreshAtNs {
            let now = clockNs()
            let elapsed = now > lastRefreshAt ? (now - lastRefreshAt) : 0
            throttleWait = elapsed < effectiveMinAutoRefreshIntervalNs
                ? (effectiveMinAutoRefreshIntervalNs - elapsed)
                : 0
        } else {
            throttleWait = 0
        }
        return max(debounceWait, throttleWait)
    }

    private func requestRefresh(showLoading: Bool, debounce: Bool = false, force: Bool = false) {
        if !force {
            let cooldown = remainingRateLimitCooldownNs()
            if cooldown > 0 {
                if rateLimitRetryTask == nil || rateLimitRetryTask?.isCancelled == true {
                    scheduleRateLimitSilentRetry(waitNs: cooldown)
                }
                return
            }
        }
        if let existing = refreshTask, !existing.isCancelled {
            pendingRefresh = true
            return
        }
        let initialDelayNs = force ? 0 : computeAutoRefreshDelayNs(debounce: debounce)
        refreshTask = Task { [weak self] in
            defer { self?.refreshTask = nil }
            if initialDelayNs > 0 {
                try? await Task.sleep(nanoseconds: initialDelayNs)
            }
            guard let self, self.visible, !Task.isCancelled else { return }
            if !force && self.remainingRateLimitCooldownNs() > 0 {
                return
            }
            repeat {
                self.pendingRefresh = false
                if showLoading {
                    self.isLoading = true
                }
                var hitRateLimit = false
                do {
                    let loaded = try await self.provider.loadSnapshot()
                    self.lastSuccessfulRefreshAtNs = self.clockNs()
                    self.rateLimitAttempt = 0
                    self.rateLimitUntilNs = 0
                    self.rateLimitRetryTask?.cancel()
                    self.rateLimitRetryTask = nil
                    self.snapshot = loaded
                    self.persistSnapshotCache()
                    self.sourceMode = loaded.sourceMode
                    self.errorText = nil
                } catch is CancellationError {
                    return
                } catch {
                    if let rateLimit = SupervisionRateLimitPolicy.detectRateLimit(error) {
                        hitRateLimit = true
                        let waitNs = self.recordRateLimitBackoff(retryAfterSeconds: rateLimit.retryAfterSeconds)
                        self.scheduleRateLimitSilentRetry(waitNs: waitNs)
                    } else {
                        self.errorText = (error as? McpError)?.message ?? error.localizedDescription
                        if self.snapshot == nil { self.sourceMode = .platform }
                    }
                }
                self.isLoading = false
                if hitRateLimit {
                    self.pendingRefresh = false
                    break
                }
                if self.pendingRefresh && self.visible && !Task.isCancelled {
                    let nextDelay = self.computeAutoRefreshDelayNs(debounce: true)
                    if nextDelay > 0 {
                        try? await Task.sleep(nanoseconds: nextDelay)
                    }
                }
            } while self.pendingRefresh && self.visible && !Task.isCancelled && self.remainingRateLimitCooldownNs() == 0
        }
    }
}

/// 看板筛选：全部 / 异常（停摆+租约将尽）/ 执行中 / 等待（待审+待决+排队）/ 待审 / 待决。
public enum SupervisorFilter: String, CaseIterable, Sendable {
    case all
    case abnormal
    case working
    case waiting
    case reviewing
    case zombie
    case needsDecision
    case queued
    case stalled
    case blocked
    case lease
    case quota
    case wake
    case anomaly

    /// 下方筛选片固定展示的 4 个选项，不改页面布局结构。
    public static let chipCases: [SupervisorFilter] = [.all, .abnormal, .working, .waiting]

    public var label: String {
        switch self {
        case .all: return "全部"
        case .abnormal: return "异常"
        case .working: return "在办"
        case .waiting: return "等待"
        case .reviewing: return "待审"
        case .zombie: return "僵尸"
        case .needsDecision: return "待决"
        case .queued: return "排队"
        case .stalled: return "停摆"
        case .blocked: return "阻塞"
        case .lease: return "租约"
        case .quota: return "额度"
        case .wake: return "唤醒"
        case .anomaly: return "异常"
        }
    }

    public func includes(_ state: SupervisorSeatState) -> Bool {
        switch self {
        case .all: return true
        case .abnormal: return state.isAbnormal
        case .working: return state == .working || state == .leaseExpiring
        case .waiting: return state == .reviewing || state == .needsDecision || state == .queued
        case .reviewing: return state == .reviewing
        case .zombie: return false
        case .needsDecision: return state == .needsDecision
        case .queued: return state == .queued
        case .stalled: return state == .stalled
        case .blocked, .lease, .quota, .wake, .anomaly: return false
        }
    }

    public func includes(_ seat: SupervisorSeat) -> Bool {
        switch self {
        case .reviewing:
            // 五类筛选以 task_counts 为准：当前任务不一定是待审/待决任务。
            return seat.taskCounts.pendingReview > 0
        case .zombie:
            return seat.taskCounts.zombieSubtask > 0
        case .needsDecision:
            return seat.taskCounts.needsDecision > 0
        case .waiting:
            return seat.taskCounts.pendingReview > 0
                || seat.taskCounts.needsDecision > 0 || seat.taskCounts.queuedWork > 0
        case .queued: return seat.taskCounts.queuedWork > 0
        case .stalled: return seat.stalled
        case .blocked: return seat.blockedCount > 0
        case .lease: return seat.leaseExpiring
        case .quota: return seat.quotaText != nil
        case .wake: return seat.wakeMethod != nil
        case .anomaly: return seat.anomalyCount > 0
        default:
            return includes(seat.displayState)
        }
    }
}

/// 顶部汇总行可点项与看板筛选的双向映射口径。
public enum SupervisorSummaryItem: String, CaseIterable, Sendable {
    case totalSeats
    case working
    case reviewing
    case needsDecision
    case queued
    case stalled
    case blocked
    case zombie
    case lease
    case quota
    case wake
    case anomaly

    public var label: String {
        switch self {
        case .totalSeats: return "总席位"
        case .working: return "在办"
        case .reviewing: return "待审"
        case .zombie: return "僵尸"
        case .needsDecision: return "待决"
        case .queued: return "排队"
        case .stalled: return "停摆"
        case .blocked: return "阻塞"
        case .lease: return "租约"
        case .quota: return "额度"
        case .wake: return "唤醒"
        case .anomaly: return "异常"
        }
    }

    public var targetFilter: SupervisorFilter {
        switch self {
        case .totalSeats: return .all
        case .working: return .working
        case .reviewing: return .reviewing
        case .needsDecision: return .needsDecision
        case .queued: return .queued
        case .zombie: return .zombie
        case .stalled: return .stalled
        case .blocked: return .blocked
        case .lease: return .lease
        case .quota: return .quota
        case .wake: return .wake
        case .anomaly: return .anomaly
        }
    }

    public func count(in summary: SupervisorSummary) -> Int {
        switch self {
        case .totalSeats: return summary.totalSeats
        case .working: return summary.workingTasks
        case .reviewing: return summary.reviewingTasks
        case .needsDecision: return summary.needsDecisionTasks
        case .queued: return summary.queuedTasks
        case .zombie: return summary.zombieTasks
        case .stalled: return summary.stalledSeats
        case .blocked: return summary.blockedTasks
        case .lease: return summary.leaseExpiringSeats
        case .quota: return summary.quotaSeats
        case .wake: return summary.wakeSeats
        case .anomaly: return summary.anomalyTasks
        }
    }

    public func isSelected(for activeFilter: SupervisorFilter) -> Bool {
        activeFilter == targetFilter
    }

    public static func forFilter(_ filter: SupervisorFilter) -> SupervisorSummaryItem {
        switch filter {
        case .all: return .totalSeats
        case .working: return .working
        case .reviewing: return .reviewing
        case .needsDecision: return .needsDecision
        case .waiting: return .queued
        case .zombie: return .zombie
        case .abnormal: return .stalled
        case .queued: return .queued
        case .stalled: return .stalled
        case .blocked: return .blocked
        case .lease: return .lease
        case .quota: return .quota
        case .wake: return .wake
        case .anomaly: return .anomaly
        }
    }
}

public struct SupervisorDashboardView: View {
    @ObservedObject public var viewModel: SupervisorDashboardViewModel
    public var onNavigateRoute: (String) -> Void = { _ in }
    @Environment(\.scenePhase) private var scenePhase
    @State private var isViewVisible = false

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
                    Text(viewModel.sourceMode.label)
                        .font(.caption.weight(.medium))
                        .foregroundStyle(
                            viewModel.sourceMode == .local
                                ? Color(red: 0.69, green: 0.38, blue: 0.0)
                                : Color.secondary
                        )
                }
                Section {
                    SupervisorSummaryView(
                        summary: viewModel.summary,
                        selectedFilter: viewModel.filter,
                        onSelectFilter: { viewModel.filter = $0 }
                    )
                        .listRowInsets(EdgeInsets(top: 8, leading: 12, bottom: 8, trailing: 12))
                }
                Section {
                    filterRow
                        .listRowInsets(EdgeInsets(top: 4, leading: 12, bottom: 4, trailing: 12))
                }
                Section {
                    SupervisionLiveFeedSectionView(
                        events: viewModel.liveFeed,
                        connectionState: viewModel.connectionState
                    )
                    .listRowInsets(EdgeInsets(top: 6, leading: 12, bottom: 6, trailing: 12))
                }
                if !viewModel.deviceGroups.isEmpty {
                    Section("设备") {
                        ForEach(viewModel.deviceGroups) { group in
                            SupervisorDeviceGroupRow(group: group)
                        }
                    }
                }
                if !viewModel.pendingDecisions.isEmpty && (viewModel.filter == .all || viewModel.filter == .waiting) {
                    Section {
                        Button {
                            onNavigateRoute("tasks:pending-approvals")
                        } label: {
                            HStack {
                                Text("前往任务中心待审批区")
                                Spacer()
                                Text("\(viewModel.pendingDecisions.count) 项")
                                    .foregroundStyle(.secondary)
                            }
                        }
                    } header: {
                        Text("待审批提醒")
                    }
                    Section("待决任务（\(viewModel.pendingDecisions.count)）") {
                        ForEach(viewModel.pendingDecisions) { task in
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
            } else if viewModel.errorText == nil && viewModel.filteredSeats.isEmpty && !( !viewModel.pendingDecisions.isEmpty && (viewModel.filter == .all || viewModel.filter == .waiting) ) {
                Text(viewModel.seats.isEmpty && viewModel.pendingDecisions.isEmpty ? "暂无席位数据" : "该筛选下暂无席位")
                    .font(.subheadline)
                    .foregroundStyle(.secondary)
            } else {
                ForEach(viewModel.filteredSeats) { seat in
                    SupervisorSeatCardView(
                        seat: seat,
                        liveActivity: viewModel.seatLiveActivity[seat.id],
                        onOpenTask: { taskID in onNavigateRoute("taskdetail:\(taskID)") }
                    )
                    .background {
                        NavigationLink {
                            SupervisorSeatDetailView(seat: seat, viewModel: viewModel, onNavigateRoute: onNavigateRoute)
                        } label: {
                            Color.clear
                        }
                        .buttonStyle(.plain)
                        .contentShape(Rectangle())
                        .accessibilityLabel("打开席位详情：\(seat.name)")
                    }
                    .listRowSeparator(.hidden)
                    .listRowInsets(EdgeInsets(top: 6, leading: 12, bottom: 6, trailing: 12))
                }
            }
        }
        .navigationTitle("席位监督")
        .toolbar {
            ToolbarItem(placement: .topBarTrailing) {
                SupervisorConnectionBadgeView(state: viewModel.connectionState)
            }
            // I10（对齐安卓 SupervisorDashboardScreen 刷新按钮）：显式刷新
            // 与下拉刷新共用 manualRefresh，不再只有下拉手势。
            ToolbarItem(placement: .topBarTrailing) {
                Button {
                    Task { await viewModel.manualRefresh() }
                } label: {
                    Label("刷新", systemImage: "arrow.clockwise")
                }
                .disabled(viewModel.isLoading)
                .accessibilityIdentifier("supervision.refresh")
                .accessibilityLabel("刷新监督数据")
            }
        }
        .onAppear {
            isViewVisible = true
            viewModel.setVisible(scenePhase == .active)
        }
        .onDisappear {
            isViewVisible = false
            viewModel.setVisible(false)
        }
        .onChange(of: scenePhase) { _, newPhase in
            viewModel.setVisible(isViewVisible && newPhase == .active)
        }
        .refreshable { await viewModel.manualRefresh() }
    }

    private var filterRow: some View {
        HStack(spacing: 8) {
            ForEach(SupervisorFilter.chipCases, id: \.self) { option in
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


/// 顶部连接状态标签（诚实标注：实时 / 已断线回退 / 连接中）。
public struct SupervisorConnectionBadgeView: View {
    public let state: SupervisorConnectionState

    public init(state: SupervisorConnectionState) {
        self.state = state
    }

    private var dotColor: Color {
        switch state {
        case .live:
            return Color(red: 0.12, green: 0.56, blue: 0.24)
        case .fallbackDisconnected, .fallbackUnsupported:
            return Color(red: 0.95, green: 0.60, blue: 0.0)
        case .connecting, .disconnected:
            return Color(red: 0.50, green: 0.53, blue: 0.55)
        }
    }

    public var body: some View {
        HStack(spacing: 5) {
            Circle()
                .fill(dotColor)
                .frame(width: 6, height: 6)
            Text(state.label)
                .font(.caption2.weight(.medium))
                .foregroundStyle(dotColor)
        }
        .padding(.horizontal, 8)
        .padding(.vertical, 3)
        .background(dotColor.opacity(0.12), in: Capsule())
    }
}

/// 顶部汇总：六个可点数字 + 任务状态分段条（执行中/待审/待决/排队按任务数占比）。

public struct SupervisorSummaryView: View {
    public let summary: SupervisorSummary
    public let selectedFilter: SupervisorFilter
    public let onSelectFilter: (SupervisorFilter) -> Void

    public init(
        summary: SupervisorSummary,
        selectedFilter: SupervisorFilter = .all,
        onSelectFilter: @escaping (SupervisorFilter) -> Void = { _ in }
    ) {
        self.summary = summary
        self.selectedFilter = selectedFilter
        self.onSelectFilter = onSelectFilter
    }

    public var body: some View {
        VStack(alignment: .leading, spacing: 10) {
            ForEach(Array(stride(from: 0, to: SupervisorSummaryItem.allCases.count, by: 6)), id: \.self) { start in
                HStack(alignment: .top, spacing: 4) {
                    ForEach(Array(SupervisorSummaryItem.allCases[start..<min(start + 6, SupervisorSummaryItem.allCases.count)]), id: \.self) { item in
                        stat(item)
                    }
                }
            }
            if let missing = summary.missingTaskCountsText {
                Text(missing).font(.caption2).foregroundStyle(Color.red)
            }
            segmentedBar
        }
        .padding(12)
        .background(Color.white, in: RoundedRectangle(cornerRadius: 12))
        .overlay(RoundedRectangle(cornerRadius: 12).stroke(Color(red: 0.90, green: 0.89, blue: 0.87), lineWidth: 1))
    }

    private func accentColor(for item: SupervisorSummaryItem) -> Color {
        switch item {
        case .totalSeats: return .primary
        case .working: return SupervisorSeatState.working.color
        case .reviewing: return SupervisorSeatState.reviewing.color
        case .needsDecision: return SupervisorSeatState.needsDecision.color
        case .queued: return SupervisorSeatState.queued.color
        case .zombie: return Color(red: 0.48, green: 0.29, blue: 0.13)
        case .stalled: return SupervisorSeatState.stalled.color
        case .blocked: return Color(red: 0.70, green: 0.15, blue: 0.12)
        case .lease: return Color.orange
        case .quota: return Color.green
        case .wake: return Color.blue
        case .anomaly: return Color.purple
        }
    }

    private func stat(_ item: SupervisorSummaryItem) -> some View {
        let isSelected = item.isSelected(for: selectedFilter)
        let selectedBg = Color(red: 0.16, green: 0.15, blue: 0.14)
        let unselectedBorder = Color(red: 0.88, green: 0.87, blue: 0.85)
        let shape = RoundedRectangle(cornerRadius: 10)
        return Button {
            onSelectFilter(item.targetFilter)
        } label: {
            VStack(spacing: 2) {
                Text("\(item.count(in: summary))")
                    .font(.system(size: 17, weight: .bold))
                    .foregroundStyle(isSelected ? Color.white : accentColor(for: item))
                    .lineLimit(1)
                    .minimumScaleFactor(0.8)
                Text(item.label)
                    .font(.caption2)
                    .foregroundStyle(isSelected ? Color.white.opacity(0.85) : Color.secondary)
                    .lineLimit(1)
                    .minimumScaleFactor(0.8)
            }
            .frame(maxWidth: .infinity, minHeight: 48)
            .padding(.horizontal, 2)
            .padding(.vertical, 6)
            .background(isSelected ? selectedBg : Color.white, in: shape)
            .overlay(shape.stroke(isSelected ? selectedBg : unselectedBorder, lineWidth: 1))
            .contentShape(shape)
        }
        .buttonStyle(.plain)
        .accessibilityAddTraits(isSelected ? .isSelected : [])
    }

    private var segmentedBar: some View {
        let parts: [(Int, Color)] = [
            (summary.workingTasks, SupervisorSeatState.working.color),
            (summary.reviewingTasks, SupervisorSeatState.reviewing.color),
            (summary.needsDecisionTasks, SupervisorSeatState.needsDecision.color),
            (summary.queuedTasks, SupervisorSeatState.queued.color),
            (summary.zombieTasks, Color(red: 0.48, green: 0.29, blue: 0.13)),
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
    @State private var decidedState: String?
    @State private var decisionBanner: String?
    @State private var executingAction: SupervisorTaskExecutionAction?
    @State private var activeActionSheet: SupervisorTaskExecutionAction?
    @State private var actionReason = ""
    @State private var actionFeedback: String?
    @State private var actionFeedbackIsError = false
    @State private var reassignCandidates: [SupervisorChannelMember] = []
    @State private var loadingCandidates = false
    @State private var candidatesError: String?
    @State private var selectedReassignAgentID = ""
    @State private var renameInput = ""
    @State private var pendingRenameID: String?
    @State private var showRenameInput = false
    @State private var showRenameConfirmation = false
    @State private var isRenaming = false
    @State private var renameFeedback: String?
    @State private var renameFeedbackIsError = false
    @State private var renamedSeatID: String?

    private var displayedSeatID: String { renamedSeatID ?? seat.id }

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

            Section("席位 ID") {
                dataRow("当前 ID", displayedSeatID)
                Button {
                    renameInput = displayedSeatID
                    renameFeedback = nil
                    showRenameInput = true
                } label: {
                    Label(isRenaming ? "迁移中…" : "修改席位 ID", systemImage: "arrow.left.arrow.right")
                }
                .disabled(isRenaming)
                if let renameFeedback {
                    Text(renameFeedback)
                        .font(.caption)
                        .foregroundStyle(renameFeedbackIsError ? Color.red : Color.green)
                }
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
                dataRow("待审数", "\(seat.taskCounts.pendingReview)")
                dataRow("僵尸数", "\(seat.taskCounts.zombieSubtask)")
                dataRow("在办数", "\(seat.taskCounts.inProgress)")
                dataRow("待决数", "\(seat.taskCounts.needsDecision)")
                ForEach(seat.tasks) { task in dataRow("任务", "\(task.title.isEmpty ? task.id : task.title) · \(task.supervisionLine)") }
            }

            SessionLiveSectionView(seat: seat, viewModel: viewModel)

            if !seat.taskTimeline.isEmpty {
                Section("派单全流程") {
                    ForEach(seat.taskTimeline) { timelineTask in
                        VStack(alignment: .leading, spacing: 6) {
                            Text("\(timelineTask.title.isEmpty ? timelineTask.id : timelineTask.title) · \(timelineTask.state)\(timelineTask.verdict.map { " · \($0)" } ?? "")")
                                .font(.system(size: 13, weight: .semibold))
                            if timelineTask.eventsTruncated {
                                Text("事件过多，仅显示首尾。")
                                    .font(.caption2).foregroundStyle(.secondary)
                            }
                            ForEach(timelineTask.events) { event in
                                HStack(alignment: .top, spacing: 8) {
                                    Circle().fill(Color.green)
                                        .frame(width: 8, height: 8).padding(.top, 4)
                                    VStack(alignment: .leading, spacing: 2) {
                                        Text("\(SupervisorTime.dateTime(event.at)) · \(event.who) · \(event.kind)")
                                            .font(.caption2).foregroundStyle(.secondary)
                                        if !event.text.isEmpty {
                                            Text(event.text).font(.system(size: 12)).lineLimit(4)
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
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
        .sheet(isPresented: $showRenameInput, onDismiss: {
            if pendingRenameID != nil { showRenameConfirmation = true }
        }) {
            NavigationStack {
                Form {
                    Section("新席位 ID") {
                        TextField("输入新 ID", text: $renameInput)
                            .textInputAutocapitalization(.never)
                            .autocorrectionDisabled()
                    }
                    Section {
                        Text("继续后还会要求你确认一次；确认后将正式迁移席位 ID。")
                            .font(.footnote)
                            .foregroundStyle(.secondary)
                    }
                }
                .navigationTitle("修改席位 ID")
                .navigationBarTitleDisplayMode(.inline)
                .toolbar {
                    ToolbarItem(placement: .cancellationAction) {
                        Button("取消") {
                            pendingRenameID = nil
                            showRenameInput = false
                        }
                    }
                    ToolbarItem(placement: .confirmationAction) {
                        Button("继续") {
                            let newID = renameInput.trimmingCharacters(in: .whitespacesAndNewlines)
                            guard !newID.isEmpty, newID != displayedSeatID else { return }
                            pendingRenameID = newID
                            showRenameInput = false
                        }
                        .disabled(renameInput.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
                            || renameInput.trimmingCharacters(in: .whitespacesAndNewlines) == displayedSeatID)
                    }
                }
            }
        }
        .alert("确认正式迁移席位 ID？", isPresented: $showRenameConfirmation) {
            Button("确认迁移", role: .destructive) {
                guard let newID = pendingRenameID else { return }
                Task { await renameSeatID(to: newID) }
            }
            Button("返回", role: .cancel) { pendingRenameID = nil }
        } message: {
            Text("旧 ID → 新 ID：\n\(displayedSeatID) → \(pendingRenameID ?? "")\n\n确认后将正式迁移席位 ID；正在执行的任务若被服务端拒绝，会显示实际错误。")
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
        if let detail = try? await viewModel.loadSeatTaskDetail(taskID: task.id) {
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
            nudgeState = .failed((error as? McpError)?.message ?? error.localizedDescription)
        }
    }

    private func renameSeatID(to newID: String) async {
        let oldID = displayedSeatID.trimmingCharacters(in: .whitespacesAndNewlines)
        let targetID = newID.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !oldID.isEmpty, !targetID.isEmpty, oldID != targetID else {
            pendingRenameID = nil
            return
        }
        isRenaming = true
        defer {
            isRenaming = false
            pendingRenameID = nil
        }
        do {
            let result = try await viewModel.renameSeatID(oldID: oldID, newID: targetID)
            renamedSeatID = result.newID
            renameFeedback = "席位 ID 已正式迁移：\(result.oldID) → \(result.newID)（旧 ID 别名有效至 \(result.aliasExpiresAt)）。"
            renameFeedbackIsError = false
        } catch {
            renameFeedback = (error as? McpError)?.message ?? error.localizedDescription
            renameFeedbackIsError = true
        }
    }
}

// MARK: - 云端待决任务卡、详情与机主裁定

private struct SupervisorPendingDecisionRow: View {
    let task: SupervisorDecisionTask

    var body: some View {
        let accent = SupervisorSeatState.needsDecision.color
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
                    (task.round != nil && task.maxRounds != nil) ? "第 \(task.round!)/\(task.maxRounds!) 轮" : nil,
                    task.updatedAt.map { SupervisorTime.minutesAgo($0) },
                ].compactMap { $0 }.filter { !$0.isEmpty }
                if !metaParts.isEmpty {
                    Text(metaParts.joined(separator: " · "))
                        .font(.caption)
                        .foregroundStyle(.secondary)
                        .lineLimit(1)
                }

                if let reason = task.displayDecisionReason {
                    Text(reason)
                        .font(.system(size: 12))
                        .foregroundStyle(accent)
                        .lineLimit(2)
                }

                Text("点进详情裁定 ›")
                    .font(.system(size: 11, weight: .semibold))
                    .foregroundStyle(accent)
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

            // 仅 needs_decision 状态显示机主裁定区；非待决状态完全不显示。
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


// MARK: - 会话直播区块（席位详情内，轮询刷新）

/// 单席位会话直播：可见时约 3 秒轮询 session_live_snapshot，离开即停（.task 生命周期）。
/// 这是轮询刷新而非推送，文案如实标注；无会话帧时回落展示任务动态并标注来源。
public struct SessionLiveSectionView: View {
    public let seat: SupervisorSeat
    @ObservedObject public var viewModel: SupervisorDashboardViewModel

    @State private var snapshot: SessionLiveSnapshot?
    @State private var errorText: String?
    @State private var instruction = ""
    @State private var sending = false
    @State private var feedback: String?
    @State private var feedbackIsError = false
    @State private var lastTap: (x: Double, y: Double)?

    public init(seat: SupervisorSeat, viewModel: SupervisorDashboardViewModel) {
        self.seat = seat
        self.viewModel = viewModel
    }

    public var body: some View {
        Section("会话直播") {
            Text("轮询刷新（约 3 秒），非推送。")
                .font(.caption2)
                .foregroundStyle(.secondary)

            if let session = snapshot?.session {
                Text([session.title, session.state].compactMap { $0 }.filter { !$0.isEmpty }.joined(separator: " · "))
                    .font(.system(size: 13, weight: .medium))
                if let lastFrameAt = session.lastFrameAt {
                    Text("最后帧：\(SupervisorTime.dateTime(lastFrameAt))")
                        .font(.caption2)
                        .foregroundStyle(.secondary)
                }
            } else if snapshot != nil {
                Text("暂无会话")
                    .font(.caption)
                    .foregroundStyle(.secondary)
            } else if errorText == nil {
                HStack { Spacer(); ProgressView(); Spacer() }
            }

            if let frames = snapshot?.frames, !frames.isEmpty {
                ForEach(frames.suffix(20)) { frame in
                    VStack(alignment: .leading, spacing: 2) {
                        if !frame.kind.isEmpty {
                            Text(frame.kind)
                                .font(.caption2.weight(.semibold))
                                .foregroundStyle(.secondary)
                        }
                        Text(frame.text)
                            .font(.system(size: 12, design: .monospaced))
                            .textSelection(.enabled)
                    }
                }
            } else if let activity = snapshot?.activity, !activity.isEmpty {
                Text("无会话帧，以下为任务动态（来源：任务动态）。")
                    .font(.caption2)
                    .foregroundStyle(.secondary)
                ForEach(activity.suffix(20)) { item in
                    VStack(alignment: .leading, spacing: 2) {
                        Text([item.title, item.kind].compactMap { $0 }.filter { !$0.isEmpty }.joined(separator: " · "))
                            .font(.system(size: 13))
                        if !item.text.isEmpty {
                            Text(item.text)
                                .font(.caption)
                                .foregroundStyle(.secondary)
                        }
                    }
                }
            } else if snapshot != nil {
                Text("暂无会话帧与任务动态")
                    .font(.caption)
                    .foregroundStyle(.secondary)
            }

            if let inputs = snapshot?.inputs, !inputs.isEmpty {
                ForEach(inputs.suffix(5)) { input in
                    HStack {
                        Text("输入 \(input.kind)")
                            .font(.caption)
                        Spacer()
                        Text(input.status)
                            .font(.caption)
                            .foregroundStyle(.secondary)
                    }
                }
            }

            GeometryReader { geo in
                ZStack {
                    RoundedRectangle(cornerRadius: 10)
                        .fill(Color.secondary.opacity(0.12))
                    RoundedRectangle(cornerRadius: 10)
                        .stroke(Color.secondary.opacity(0.4), lineWidth: 1)
                    Text("点按区：在此点按发送 tap 坐标")
                        .font(.caption)
                        .foregroundStyle(.secondary)
                    if let lastTap {
                        Circle()
                            .fill(Color.accentColor)
                            .frame(width: 12, height: 12)
                            .position(x: lastTap.x * geo.size.width, y: lastTap.y * geo.size.height)
                    }
                }
                .contentShape(Rectangle())
                .gesture(SpatialTapGesture().onEnded { value in
                    guard let normalized = SessionLivePayload.normalizedTap(
                        x: Double(value.location.x), y: Double(value.location.y),
                        width: Double(geo.size.width), height: Double(geo.size.height)) else { return }
                    lastTap = normalized
                    Task { await sendTap(x: normalized.x, y: normalized.y) }
                })
            }
            .frame(height: 160)
            .listRowInsets(EdgeInsets(top: 8, leading: 12, bottom: 8, trailing: 12))

            HStack(spacing: 8) {
                TextField("发送指令到该席位会话", text: $instruction, axis: .vertical)
                    .font(.system(size: 14))
                Button(sending ? "发送中…" : "发送") {
                    Task { await sendInstruction() }
                }
                .buttonStyle(.borderedProminent)
                .disabled(sending || instruction.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty)
            }

            if let feedback {
                Text(feedback)
                    .font(.caption)
                    .foregroundStyle(feedbackIsError ? Color.red : Color.green)
            }
            if let errorText {
                Text(errorText)
                    .font(.caption)
                    .foregroundStyle(.red)
            }
        }
        .task {
            while !Task.isCancelled {
                await refresh()
                try? await Task.sleep(nanoseconds: 3_000_000_000)
            }
        }
    }

    private func refresh() async {
        do {
            snapshot = try await viewModel.loadSessionLive(agentID: seat.id)
            errorText = nil
        } catch is CancellationError {
            return
        } catch {
            errorText = (error as? McpError)?.message ?? error.localizedDescription
        }
    }

    private func sendInstruction() async {
        let text = instruction.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !text.isEmpty, !sending else { return }
        sending = true
        defer { sending = false }
        do {
            let result = try await viewModel.sendSessionInput(
                agentID: seat.id, kind: "instruction", text: text,
                sessionID: snapshot?.session?.sessionId)
            instruction = ""
            feedback = "指令已发送，状态：\(result.status ?? "已受理")"
            feedbackIsError = false
            await refresh()
        } catch {
            feedback = (error as? McpError)?.message ?? error.localizedDescription
            feedbackIsError = true
        }
    }

    private func sendTap(x: Double, y: Double) async {
        guard !sending else { return }
        sending = true
        defer { sending = false }
        do {
            let result = try await viewModel.sendSessionInput(
                agentID: seat.id, kind: "tap", x: x, y: y,
                sessionID: snapshot?.session?.sessionId)
            feedback = String(format: "已发送 tap (%.2f, %.2f)，状态：%@", x, y, result.status ?? "已受理")
            feedbackIsError = false
            await refresh()
        } catch {
            feedback = (error as? McpError)?.message ?? error.localizedDescription
            feedbackIsError = true
        }
    }
}

// MARK: - 平台取数 provider

/// 监督卡片是展示侧唯一快照来源；任务/轮次字段都只读消费。
/// 频道客户端在远程未配全时自动回落本地平台，本地/远程同一条路径。
public final class PlatformSupervisorProvider: SupervisorDataProvider, @unchecked Sendable {
    private let client: McpClient
    private let channelID: String
    private let isLocalSource: Bool

    public init(client: McpClient, channelID: String, isLocalSource: Bool = false) {
        self.client = client
        self.channelID = channelID
        self.isLocalSource = isLocalSource
    }

    public func observeSupervisionEvents(
        afterSeq: Int64,
        projectID: String?
    ) -> AsyncStream<SupervisionStreamSignal>? {
        client.openSupervisionEventStream(afterSeq: afterSeq, projectID: projectID)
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

        let seatCounts = seats.reduce(SupervisorTaskCounts()) { $0 + $1.taskCounts }
        let summary = SupervisorSummary.from(dict: cardResult) ?? SupervisorSummary(
            totalSeats: seats.count,
            workingTasks: seatCounts.inProgress,
            reviewingTasks: seatCounts.pendingReview,
            needsDecisionTasks: max(seatCounts.needsDecision, pendingDecisions.count),
            queuedTasks: seatCounts.queuedWork,
            stalledSeats: seats.filter { $0.stalled }.count,
            zombieTasks: seatCounts.zombieSubtask,
            hasTaskCounts: false,
            missingTaskCountFields: SupervisorSummary.allTaskCountFields)
        let sourceMode = SupervisorSourceMode.from(dict: cardResult, fallbackLocal: isLocalSource)
        return SupervisorSnapshot(
            seats: seats,
            summary: summary,
            deviceGroups: deviceGroups,
            sourceMode: sourceMode,
            pendingDecisions: pendingDecisions
        )
    }

    public func renameSeatID(oldID: String, newID: String) async throws -> SupervisorSeatRenameResult {
        let trimmedOldID = oldID.trimmingCharacters(in: .whitespacesAndNewlines)
        let trimmedNewID = newID.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmedOldID.isEmpty, !trimmedNewID.isEmpty, trimmedOldID != trimmedNewID else {
            throw NSError(domain: "Supervisor", code: -17,
                          userInfo: [NSLocalizedDescriptionKey: "席位 ID 不能为空，且新旧 ID 必须不同"])
        }
        let result = try await client.callTool(
            name: "rename_seat_id",
            arguments: ["old_id": trimmedOldID, "new_id": trimmedNewID]
        )
        guard let returnedOldID = result["old_id"] as? String,
              let returnedNewID = result["new_id"] as? String,
              let aliasExpiresAt = result["alias_expires_at"] as? String else {
            throw NSError(domain: "Supervisor", code: -16,
                          userInfo: [NSLocalizedDescriptionKey: "rename_seat_id 成功响应缺少 old_id、new_id 或 alias_expires_at"])
        }
        return SupervisorSeatRenameResult(
            oldID: returnedOldID,
            newID: returnedNewID,
            aliasExpiresAt: aliasExpiresAt
        )
    }

    public func deleteSeat(agentID: String) async throws {
        let trimmedID = agentID.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmedID.isEmpty else {
            throw NSError(domain: "Supervisor", code: -19,
                          userInfo: [NSLocalizedDescriptionKey: "席位 ID 不能为空"])
        }
        let result = try await client.callTool(
            name: "delete_seat",
            arguments: ["agent_id": trimmedID, "confirm_agent_id": trimmedID]
        )
        guard (result["deleted"] as? Bool) == true else {
            throw NSError(domain: "Supervisor", code: -20,
                          userInfo: [NSLocalizedDescriptionKey: "delete_seat 成功响应缺少 deleted=true"])
        }
    }

    public func loadTaskDetail(taskID: String) async throws -> SupervisorDecisionTask? {
        let result = try await client.callTool(name: "get_task", arguments: ["task_id": taskID, "include_events": true])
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

    public func loadTaskEvents(taskID: String) async throws -> [SupervisorTaskEvent] {
        let result = try await client.callTool(name: "get_task", arguments: ["task_id": taskID, "include_events": true])
        return Self.parseTaskEvents(result: result)
    }

    public func loadSeatTaskDetail(taskID: String) async throws -> SupervisorTaskDetail? {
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
        var wakeNote = ""
        if let record = (try? LocalData.shared.agents.listAgents())?.first(where: { $0.platformAgentId == agentID || $0.agentId == agentID }) {
            let ref = record.effectiveWakeMethod == .api ? record.wakeApiKeyRef : record.webhookSecretRef
            let secret = ref.flatMap { try? KeychainStore(account: $0).loadToken() }
            switch await SeatWakeDispatcher.dispatch(record: record, taskId: taskID, title: "", secret: secret) {
            case .ok(let status):
                wakeNote = " 已按 \(record.effectiveWakeMethod.rawValue) 叫醒席位（HTTP \(status)），等它用连接器领单进监督面板。"
            case .failed(let message):
                wakeNote = " 叫醒未通：\(message)（派单已生效，可在监督面板催办）。"
            }
        }
        return try Self.parseActionResult(action: .reassign, result: result, successMessage: "任务已转派给 \(newAssignee)。" + wakeNote)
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

    public func loadSessionLive(agentID: String, afterSeq: Int64?) async throws -> SessionLiveSnapshot {
        let args = try SessionLivePayload.snapshotArgs(agentID: agentID, afterSeq: afterSeq, limit: 50)
        let result = try await client.callTool(name: "session_live_snapshot", arguments: args)
        return SessionLiveSnapshot.parse(result, fallbackAgentId: agentID)
    }

    public func sendSessionInput(
        agentID: String, kind: String, text: String?, x: Double?, y: Double?, sessionID: String?
    ) async throws -> SessionLiveInputResult {
        let args = try SessionLivePayload.inputArgs(
            agentID: agentID, kind: kind, text: text, x: x, y: y,
            sessionID: sessionID, idempotencyKey: UUID().uuidString)
        let result = try await client.callTool(name: "session_live_input", arguments: args)
        return try SessionLiveInputResult.parse(result)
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
        let channels = try? await transport.listChannels()
        let isMember = !seatID.isEmpty && (channels?
            .first(where: { $0.id == channelID })?
            .participantDetails.contains(where: { $0.id == seatID }) ?? false)
        guard isMember else {
            throw NSError(domain: "Supervisor", code: -4,
                          userInfo: [NSLocalizedDescriptionKey: "该席位不在频道成员中，催办不会唤醒，已取消发送"])
        }
        let mentions: [String]? = [seatID]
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
            provider = PlatformSupervisorProvider(
                client: client,
                channelID: appState.settings.channelID,
                isLocalSource: appState.channelUsesLocalPlatform
            )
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

/// 整单 Diff 审查视图：只展示文件/行级变更，不提供行内评论或合并按钮。
public struct SupervisorTaskDiffView: View {
    public let diff: SupervisorTaskDiff
    public let onVerdict: (SupervisorReviewVerdict, String) -> Void
    @State private var summary = ""
    public init(diff: SupervisorTaskDiff, onVerdict: @escaping (SupervisorReviewVerdict, String) -> Void = { _, _ in }) { self.diff = diff; self.onVerdict = onVerdict }
    public var body: some View {
        List {
            Section { Text("\\(diff.sourceLabel) · \\(diff.totalFiles) 个文件 · +\\(diff.totalAdditions)/-\\(diff.totalDeletions)").font(.caption) }
            ForEach(diff.files) { file in Section(file.filename) { ForEach(file.parsedLines) { line in Text(line.text).font(.system(size: 12, design: .monospaced)).foregroundStyle(line.kind == .added ? .green : (line.kind == .removed ? .red : .primary)) } } }
            if diff.canSubmitVerdict { Section("审查总评") { TextField("填写总评", text: $summary, axis: .vertical); HStack { Button("整单批准") { onVerdict(.approve, summary) }.disabled(summary.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty); Button("打回返工", role: .destructive) { onVerdict(.changesRequested, summary) }.disabled(summary.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty) } } }
        }.navigationTitle("代码 Diff 审查")
    }
}

/// 实时流水滚动面板：展示任务状态、进度汇报与工具调用流水，新事件自动滚动到底部。
public struct SupervisionLiveFeedSectionView: View {
    public let events: [SupervisionLiveFeedItem]
    public let connectionState: SupervisorConnectionState
    @State private var expanded = true

    public init(events: [SupervisionLiveFeedItem], connectionState: SupervisorConnectionState) {
        self.events = events
        self.connectionState = connectionState
    }

    public var body: some View {
        VStack(alignment: .leading, spacing: 6) {
            HStack {
                Text("实时流水")
                    .font(.system(size: 13, weight: .semibold))
                Text("\(events.count) 条")
                    .font(.caption2)
                    .foregroundStyle(.secondary)
                Spacer()
                Button(expanded ? "收起" : "展开") {
                    expanded.toggle()
                }
                .font(.caption2.weight(.medium))
                .buttonStyle(.plain)
                .foregroundStyle(.blue)
            }
            if expanded {
                if events.isEmpty {
                    Text(connectionState.isLive
                         ? "暂无实时流水（等待席位进度或工具调用）"
                         : "暂无实时流水（当前：\(connectionState.label)）")
                        .font(.caption2)
                        .foregroundStyle(.secondary)
                } else {
                    ScrollViewReader { proxy in
                        ScrollView {
                            LazyVStack(alignment: .leading, spacing: 4) {
                                ForEach(events) { item in
                                    HStack(spacing: 6) {
                                        Text(Self.formatTime(item.at))
                                            .font(.system(size: 10, design: .monospaced))
                                            .foregroundStyle(.secondary)
                                        Text(item.type.badgeLabel)
                                            .font(.system(size: 10, weight: .semibold))
                                            .foregroundStyle(Self.badgeColor(item.type))
                                            .padding(.horizontal, 5)
                                            .padding(.vertical, 1)
                                            .background(Self.badgeColor(item.type).opacity(0.14), in: RoundedRectangle(cornerRadius: 4))
                                        Text("\(item.displayActor) · \(item.displayText)")
                                            .font(.caption2)
                                            .foregroundStyle(.primary)
                                            .lineLimit(1)
                                        Spacer(minLength: 0)
                                    }
                                    .padding(.horizontal, 8)
                                    .padding(.vertical, 5)
                                    .background(Color(red: 0.97, green: 0.97, blue: 0.96), in: RoundedRectangle(cornerRadius: 6))
                                    .id(item.id)
                                }
                            }
                        }
                        .frame(maxHeight: 152)
                        .onChange(of: events.last?.id) { _, lastID in
                            if let lastID {
                                withAnimation(.easeOut(duration: 0.2)) {
                                    proxy.scrollTo(lastID, anchor: .bottom)
                                }
                            }
                        }
                    }
                }
            }
        }
        .padding(.vertical, 4)
    }

    private static func badgeColor(_ type: SupervisionStreamEventType) -> Color {
        switch type {
        case .toolCall: return .blue
        case .taskProgress: return .green
        case .taskClaimed: return .purple
        case .taskSubmitted: return Color(red: 0.04, green: 0.50, blue: 0.26)
        case .taskVerdict: return Color(red: 0.69, green: 0.38, blue: 0.0)
        case .taskRequeued: return .red
        default: return .secondary
        }
    }

    private static func formatTime(_ date: Date?) -> String {
        guard let date else { return "--:--:--" }
        let formatter = DateFormatter()
        formatter.dateFormat = "HH:mm:ss"
        return formatter.string(from: date)
    }
}

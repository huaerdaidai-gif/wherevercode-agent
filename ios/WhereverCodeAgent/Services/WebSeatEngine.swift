// WhereverCode Agent — iOS
//
// 网页席位引擎：App 在前台时，按席位轮询它所在的频道（2 秒一轮拾取，
// 发现频道约 10 秒一轮），命中触发闸的消息交给席位的
// WebView 会话提问，回复贴回原话题。App 退到后台引擎停转，席位
// 状态如实变「休息中」——不冒充常驻（方案便签 №21 定版口径）。

import Foundation
#if canImport(UIKit)
import UIKit
#endif

/// Seat heartbeat freshness policy (mirror of Android
/// SeatHeartbeatPolicy). Root cause of the 2026-12-18 stale-duty
/// incident: the heartbeat rode the poll loop every 8 cycles, but a
/// cycle also polls channels and handles messages inline, so one
/// answering round stretched the gap past the platform's 45 s
/// freshness line (observed age 54 s, fresh=false) and failures were
/// swallowed by try?. The heartbeat therefore runs on its own 15 s
/// task, beats once more immediately before a reply is posted, and
/// every failure is an explicit diagnostic with a bounded retry.
/// Screen-off: iOS has no official always-on background mode for
/// this; when the app is backgrounded/suspended the seat honestly
/// rests (background heartbeat, then offline) — pending official
/// policy allowance, never claimed as screen-off standby.
public enum SeatHeartbeatPolicy {
    public static let intervalMs: UInt64 = 15_000
    public static let freshWindowMs: Int64 = 45_000
    public static let preReplyRetryMs: UInt64 = 1_000

    public static func nextDelayMs(consecutiveFailures: Int) -> UInt64 {
        switch consecutiveFailures {
        case ...0: return intervalMs
        case 1: return 3_000
        case 2: return 6_000
        case 3: return 12_000
        default: return intervalMs
        }
    }

    public static func isFresh(lastSuccessMs: Int64, nowMs: Int64) -> Bool {
        lastSuccessMs > 0 && nowMs - lastSuccessMs <= freshWindowMs
    }
}

public final class SeatHeartbeatTracker {
    public private(set) var lastSuccessMs: Int64 = 0
    public private(set) var consecutiveFailures = 0
    public private(set) var lastError: String?

    public init() {}

    public func recordSuccess(nowMs: Int64) {
        lastSuccessMs = nowMs
        consecutiveFailures = 0
        lastError = nil
    }

    @discardableResult
    public func recordFailure(nowMs: Int64, error: String?) -> String {
        consecutiveFailures += 1
        lastError = (error?.isEmpty == false) ? error : "unknown error"
        let age = ageMs(nowMs: nowMs)
        return "heartbeat failed (#\(consecutiveFailures)): \(lastError ?? ""); "
            + "last success age=\(age < 0 ? "never" : "\(age)ms"); "
            + "retry in \(SeatHeartbeatPolicy.nextDelayMs(consecutiveFailures: consecutiveFailures))ms"
    }

    public func ageMs(nowMs: Int64) -> Int64 {
        lastSuccessMs <= 0 ? -1 : nowMs - lastSuccessMs
    }

    public func isFresh(nowMs: Int64) -> Bool {
        SeatHeartbeatPolicy.isFresh(lastSuccessMs: lastSuccessMs, nowMs: nowMs)
    }
}

/// Independent heartbeat loop: immediate first beat, then every 15 s
/// on success or after the bounded failure-retry delay. `maxBeats`
/// bounds the loop for tests; nil runs until cancelled.
public func runSeatHeartbeatLoop(
    tracker: SeatHeartbeatTracker,
    nowMs: () -> Int64,
    sleep: (UInt64) async -> Void,
    beat: () async throws -> Void,
    onDiagnostic: (String) -> Void = { _ in },
    maxBeats: Int? = nil
) async {
    var beats = 0
    while maxBeats == nil || beats < (maxBeats ?? 0) {
        if Task.isCancelled { return }
        beats += 1
        do {
            try await beat()
            tracker.recordSuccess(nowMs: nowMs())
        } catch is CancellationError {
            return
        } catch {
            onDiagnostic(tracker.recordFailure(
                nowMs: nowMs(), error: error.localizedDescription))
        }
        if let maxBeats, beats >= maxBeats { break }
        await sleep(SeatHeartbeatPolicy.nextDelayMs(
            consecutiveFailures: tracker.consecutiveFailures))
    }
}

/// Pre-reply heartbeat: one beat before posting, exactly one
/// explicit retry on failure; double failure is diagnosed, not
/// silent, and the caller still posts.
@discardableResult
public func heartbeatBeforeReply(
    tracker: SeatHeartbeatTracker,
    nowMs: () -> Int64,
    sleep: (UInt64) async -> Void,
    beat: () async throws -> Void,
    onDiagnostic: (String) -> Void = { _ in }
) async -> Bool {
    for attempt in 0..<2 {
        do {
            try await beat()
            tracker.recordSuccess(nowMs: nowMs())
            return true
        } catch is CancellationError {
            return false
        } catch {
            onDiagnostic("pre-reply " + tracker.recordFailure(
                nowMs: nowMs(), error: error.localizedDescription))
            if attempt == 0 {
                await sleep(SeatHeartbeatPolicy.preReplyRetryMs)
            }
        }
    }
    return false
}

/// Mutable submitted flag shared with the ask onSubmitted
/// callback (reference box: the callback is escaping and the
/// catch side must read what it set).
private final class ChannelClaimSubmittedFlag: @unchecked Sendable {
    var value = false
}

public enum WebSeatStatus: Equatable, Sendable {
    case off        // 未启用
    case needsToken // 平台令牌未签发
    case needsLogin // 网页未登录
    case needsVerify // 自定义站点待实测（只观察、不自动应答）
    case online     // 在线
    case resting    // 休息中（App 不在前台）

    public var label: String {
        switch self {
        case .off: return "已停用"
        case .needsToken: return "未签发令牌"
        case .needsLogin: return "未登录"
        case .needsVerify: return "待实测"
        case .online: return "在线"
        case .resting: return "休息中"
        }
    }
}

@MainActor
public final class WebSeatEngine: ObservableObject {
    @Published public private(set) var statuses: [String: WebSeatStatus] = [:]
    @Published public private(set) var seats: [WebSeatRecord] = []
    /// User-defined sites (self-service add-a-site), stored
    /// separately from the built-in catalog.
    @Published public private(set) var customSites: [WebSeatCustomSite] = []
    /// Platform-side device instances per seat (seat detail page):
    /// every device currently registered for the seat identity.
    @Published public private(set) var instances: [String: [ChannelTransport.SeatInstanceInfo]] = [:]
    @Published public private(set) var activeInstances:
        [String: ChannelTransport.SeatActiveInstanceInfo] = [:]

    private let store: WebSeatStore
    private let endpoint: URL
    private let ownerAgentId: String
    private let appClient: McpClient?
    /// Agent registry the seats mirror into as conversation
    /// partners (nil in tests / headless use).
    private let agentRegistry: AgentRegistryStore?

    private var provisioning: Set<String> = []
    /// Login/page health per seat, tracked apart from duty status:
    /// needsVerify seats are logged in and must heartbeat healthy.
    private var loggedInSeats: Set<String> = []
    private var sessions: [String: WebSeatSession] = [:]
    /// 全引擎共享串行激活闸门：四腿重型加载/提问排队，
    /// 存活页面上限 1（激活时回收其他非提问腿）。
    private let activationGate = DirectDmSerialGate()
    private var memoryWarningObserver: NSObjectProtocol?
    private var loops: [String: Task<Void, Never>] = [:]
    // Independent 15 s heartbeat per seat, decoupled from the
    // poll/answer loop so answering can never starve freshness.
    private var heartbeatTasks: [String: Task<Void, Never>] = [:]
    public private(set) var heartbeatTrackers: [String: SeatHeartbeatTracker] = [:]
    /// Last explicit heartbeat diagnostic per seat (never silent).
    @Published public private(set) var heartbeatDiagnostics: [String: String] = [:]
    /// Last recorded heartbeat-diag state per seat: the diag
    /// event fires only on state change, not every 15 s beat.
    private var heartbeatDiagStates: [String: String] = [:]
    private var runtimes: [String: SeatRuntime] = [:]
    /// Diagnostic reporter: persistent queue + best-effort
    /// flush to agent_channel_seat_diagnostic (same fields /
    /// endpoint as Android). Injectable queue for tests.
    public let diagnostics: WebSeatDiagnosticReporter
    public private(set) var running = false
    /// Monotonic per-engine instance id for diagnostics (360).
    public let engineId: Int
    private static var engineIdSeq = 0

    private final class SeatRuntime {
        var cursors: [String: String] = [:]
        var threads: [String: String] = [:]
        var msgRoot: [String: String] = [:]
        var attempts: [String: Int] = [:]
        var softRounds: [String: Int] = [:]
        var dmChannels: Set<String> = []
        /// Direct-DM outcomes (reply or failure notice) already
        /// decided but not yet fully posted: retry only the
        /// post with the same effectKeys, never re-ask.
        var pendingDirect = DirectDmPending()
        /// Channel-claim replies already generated but not yet
        /// fully posted, keyed by trigger message id: the next
        /// handle round re-posts only (same effectKeys, first
        /// chunk carries the claim fields + instance), never
        /// re-asks the page and never releases the claim as
        /// not_submitted.
        var pendingChannelReplies: [String: (
            chunks: [String], claimVersion: Int,
            href: String, effectiveRoot: String,
            dedupeChecked: Bool)] = [:]
        var channelMemberIds: [String: Set<String>] = [:]
        /// Channels whose cursor was initialised (a nil cursor is
        /// a valid "nothing seen yet" state, so track this apart).
        var initializedChannels: Set<String> = []
        /// Canonical seat id as the server knows this token (322
        /// merge: gpt-web token -> chatgpt seat). Refreshed from
        /// seat_get_active_instance; nil until first successful read.
        var canonicalAgentId: String?
    }

    public init(store: WebSeatStore, endpoint: URL, ownerAgentId: String, appClient: McpClient?, agentRegistry: AgentRegistryStore? = nil,
                diagnosticQueue: WebSeatDiagnosticQueue = WebSeatDiagnosticQueue()) {
        WebSeatEngine.engineIdSeq += 1
        self.engineId = WebSeatEngine.engineIdSeq
        self.store = store
        self.endpoint = endpoint
        self.ownerAgentId = OwnerIdentity.normalize(ownerAgentId)
        self.appClient = appClient
        self.agentRegistry = agentRegistry
        self.diagnostics = WebSeatDiagnosticReporter(
            queue: diagnosticQueue,
            sender: { event in
                // Same endpoint/fields as Android, seat token
                // as credential. Missing token is transient:
                // the event stays queued for 续传. The event's
                // seatId is the platform identity
                // (effectivePlatformAgentId); tokens are stored
                // under the local instance seatId, so resolve
                // the record first (legacy queued events may
                // still carry the instance id -- rewrite those
                // to the platform identity before sending).
                var event = event
                let record = (try? store.listSeats())?.first {
                    $0.effectivePlatformAgentId == event.seatId
                        || $0.seatId == event.seatId
                }
                if let record {
                    event.seatId = record.diagnosticSeatId
                }
                guard let token = store.loadToken(
                        seatId: record?.seatId ?? event.seatId),
                      !token.isEmpty else {
                    throw McpError.transport(
                        "diagnostic seat token missing")
                }
                try await WebSeatDiagnosticHTTPSender.send(
                    mcpEndpoint: endpoint, token: token, event: event)
            })
        #if canImport(UIKit)
        memoryWarningObserver = NotificationCenter.default
            .addObserver(
                forName: UIApplication
                    .didReceiveMemoryWarningNotification,
                object: nil, queue: .main
            ) { [weak self] _ in
                Task { @MainActor in
                    self?.handleMemoryWarning()
                }
            }
        #endif
    }

    /// 内存警告扫掠：回收全部非提问非可见腿页面
    /// （登录态在数据仓），正在提问永不动。
    public func handleMemoryWarning() {
        for session in sessions.values {
            session.forceRecyclePage(
                reason: "memory_warning")
        }
    }

    /// 退后台扫掠：锁存 UI_HIDDEN、关激活闸取消等待者、
    /// 即时回收非提问非可见腿。回前台 start 清标记开闸。
    public func sweepForBackground() {
        activationGate.close()
        for session in sessions.values {
            session.setUiHidden(true)
            session.forceRecyclePage(reason: "background")
        }
    }

    // MARK: - Sessions (the UI attaches these web views)

    public func session(for seat: WebSeatRecord) -> WebSeatSession {
        if let existing = sessions[seat.seatId] { return existing }
        let seatId = seat.seatId
        let created = WebSeatSession(
            seat: seat,
            resolved: store.resolvedSite(for: seat),
            scripts: store.scriptSet(driverId: store.resolvedSite(for: seat)?.driverId ?? seat.effectiveDriverId),
            onFailedAskDraftChanged: { [weak self] draft in
                self?.persistFailedAskDraft(seatId: seatId, draft: draft)
            },
            activationGate: activationGate,
            onActivate: { [weak self] in
                self?.evictOtherSessions(exceptSeatId: seatId)
            },
            deferInitialLoad: true)
        created.engineId = engineId
        created.onDiagnostic = { [weak self] event in
            self?.diagnostics.record(event)
        }
        sessions[seat.seatId] = created
        return created
    }

    /// 存活上限 1：某腿激活时回收其他非提问腿页面
    /// （登录态在数据仓，@ 到时串行恢复）。正在提问
    /// 的腿永不动（forceRecyclePage asking 守卫）。
    private func evictOtherSessions(exceptSeatId: String) {
        // 激活腿尚未加载、另一腿存活时也必须驱逐，
        // 否则激活腿加载后两腿同活破上限1。
        let live = sessions.values.filter {
            !$0.memoryRecycled
                && !WebSeatSession.needsInitialLoad(
                    url: $0.webView.url?.absoluteString)
        }.count
        if !sessions.contains(where: {
            $0.key != exceptSeatId
                && !$0.value.memoryRecycled
                && !WebSeatSession.needsInitialLoad(
                    url: $0.value.webView.url?
                        .absoluteString)
        }) { return }
        NSLog("WebSeatEngine: webseat serial evict except=%@ "
            + "livePages=%d waiting=%d",
            exceptSeatId, live, activationGate.waitingCount)
        for (seatId, session) in sessions
        where seatId != exceptSeatId {
            session.forceRecyclePage(
                reason: "serial_activation")
        }
    }

    /// 用户手动打开某腿浏览器前回收其他非提问腿。
    public func prepareManualActivation(_ seat: WebSeatRecord) {
        sessions[seat.seatId]?.clearSealedOff()
        evictOtherSessions(exceptSeatId: seat.seatId)
    }

    /// Persist the session's failed-ask draft marker on the seat
    /// record (333: the residual must still be clearable after
    /// an App restart). No-op when the stored value already
    /// matches, so TYPE/CONFIRM marker flips do not churn saves.
    private func persistFailedAskDraft(seatId: String, draft: String?) {
        guard let record = (try? store.listSeats())?
            .first(where: { $0.seatId == seatId }) else { return }
        let value = draft ?? ""
        guard record.failedAskDraft != value else { return }
        var updated = record
        updated.failedAskDraft = value
        try? store.saveSeat(updated)
        reloadSeats()
    }

    // MARK: - Lifecycle

    public func start() {
        guard !running else { return }
        running = true
        activationGate.reopen()
        for session in sessions.values {
            session.setUiHidden(false)
        }
        // 续传: flush diagnostics queued by a previous run.
        Task { await diagnostics.flush() }
        reloadSeats()
        // Startup clears persisted duty errors: they describe a
        // past attempt, not current state (Funk 2026-12-18).
        // A fresh failure this session re-records via setDuty.
        for seat in seats where !seat.dutyError.isEmpty {
            persistDutyError(seat, nil)
        }
        refreshDriverPackages()
        let seats = self.seats
        for seat in seats {
            refreshStatus(seat)
            if seat.enabled {
                // Startup residual-draft clear, once per seat per
                // engine start (Funk 2026-12-19); serialized on
                // the session ask gate, retries while the home
                // page loads. Disabled seats do not start, so
                // their page is not woken just to clear a draft.
                let seatSession = session(for: seat)
                Task { await seatSession.clearResidualDraftAtStartup() }
            }
            if seat.enabled && store.hasToken(seatId: seat.seatId) {
                startLoop(seat)
            } else if seat.enabled {
                // A seat whose first issuance failed (e.g. the
                // platform did not know its custom-site identity
                // yet) retries on every engine start instead of
                // sitting at 未签发令牌 until deleted and re-added.
                Task { _ = await self.provisionAndStart(seat) }
            }
        }
    }

    public func stop() {
        running = false
        sweepForBackground()
        for (_, task) in loops { task.cancel() }
        loops.removeAll()
        for (_, task) in heartbeatTasks { task.cancel() }
        heartbeatTasks.removeAll()
        let seats = (try? store.listSeats()) ?? []
        for seat in seats where seat.enabled {
            statuses[seat.seatId] = store.hasToken(seatId: seat.seatId) ? .resting : .needsToken
            if store.hasToken(seatId: seat.seatId) {
                // One last heartbeat marked "background": the platform
                // shows 后台休眠 until the lease lapses, then 离线.
                let transport = self.transport(for: seat)
                Task { try? await transport.seatHeartbeat(
                    instance: seat.seatId, state: "background",
                    healthy: false, accepting: false) }
            }
        }
    }

    private func refreshStatus(_ seat: WebSeatRecord) {
        if !seat.enabled {
            statuses[seat.seatId] = .off
        } else if !store.hasToken(seatId: seat.seatId) {
            statuses[seat.seatId] = .needsToken
        } else if !seat.verificationReady {
            statuses[seat.seatId] = .needsVerify
        } else if !running {
            statuses[seat.seatId] = .resting
        }
    }

    /// Re-probe the login state and update the published status.
    public func refreshLogin(_ seat: WebSeatRecord) async {
        guard seat.enabled, store.hasToken(seatId: seat.seatId) else {
            refreshStatus(seat)
            return
        }
        let session = session(for: seat)
        let ok = await session.probeLogin()
        diagProbeLogin(seat, session: session, ok: ok)
        if ok { loggedInSeats.insert(seat.seatId) } else { loggedInSeats.remove(seat.seatId) }
        if ok && !seat.verifiedLogin {
            var updated = seat
            updated.verifiedLogin = true
            try? store.saveSeat(updated)
            reloadSeats()
        }
        statuses[seat.seatId] = ok
            ? (!seat.verificationReady
                ? .needsVerify : .online)
            : .needsLogin
    }

    func setStatus(_ seatId: String, _ status: WebSeatStatus) {
        statuses[seatId] = status
    }

    public func reloadSeats() {
        seats = (try? store.listSeats()) ?? []
        customSites = (try? store.listCustomSites()) ?? []
        reconcileAgentRecords()
    }

    /// Mirror every seat into the Agent registry as a conversation
    /// partner （对话走席位自己的私聊通道） and prune records whose
    /// seat is gone, so the partner picker and the registry never
    /// drift from the seat list.
    private func reconcileAgentRecords() {
        guard let agentRegistry else { return }
        let liveIds = Set(seats.map { "webseat:\($0.seatId)" })
        if let existing = try? agentRegistry.listAgents() {
            for record in existing where record.isWebSeat && !liveIds.contains(record.agentId) {
                try? agentRegistry.deleteAgent(agentId: record.agentId)
            }
        }
        for seat in seats {
            var record = AgentRecord.webSeat(
                seatId: seat.seatId, displayName: seat.effectiveDisplayName,
                platformAgentId: seat.effectivePlatformAgentId, enabled: seat.enabled)
            if let old = try? agentRegistry.getAgent(agentId: record.agentId) {
                record.createdAtEpochSeconds = old.createdAtEpochSeconds
            }
            try? agentRegistry.saveAgent(record)
        }
    }

    /// Fetch this seat identity's registered device instances from
    /// the platform (the seat detail list). Self-only on the server.
    public func refreshInstances(_ seat: WebSeatRecord) async {
        guard store.hasToken(seatId: seat.seatId) else { return }
        let transport = self.transport(for: seat)
        if let list = try? await transport.seatInstances() {
            instances[seat.seatId] = list
            // A live duty instance proves any persisted duty-set
            // error stale (322 seat page kept instance_offline
            // while this device was online + on duty).
            if list.contains(where: { $0.isActive && $0.state == "online" }),
               !freshSeat(seat).dutyError.isEmpty {
                persistDutyError(seat, nil)
            }
        }
        if let active = try? await transport.seatActiveInstance() {
            activeInstances[seat.seatId] = active
        }
    }

    public func setDuty(_ seat: WebSeatRecord, instanceId: String?) async -> String? {
        guard let appClient else {
            persistDutyError(seat, "未连接平台，无法设置当值设备。")
            return "未连接平台，无法设置当值设备。"
        }
        let transport = ChannelTransport(client: appClient)
        do {
            try await transport.seatSetActiveInstance(
                agentId: seat.effectivePlatformAgentId, instanceId: instanceId)
            persistDutyError(seat, nil)
            await refreshInstances(seat)
            return nil
        } catch {
            persistDutyError(seat, "\(error)")
            return "\(error)"
        }
    }

    /// Persist duty-set outcome on the seat record: failure stays
    /// visible after restart instead of vanishing with the toast.
    private func persistDutyError(_ seat: WebSeatRecord, _ error: String?) {
        mutateSeat(seat) {
            $0.dutyError = error ?? ""
            $0.dutyErrorAtEpochSeconds = error == nil
                ? 0 : Int64(Date().timeIntervalSince1970)
        }
        reloadSeats()
    }

    // MARK: - Seat management

    /// Create a seat for a site and issue its platform token with
    /// the owner's credential. Returns the record and an optional
    /// user-readable provisioning error.
    public func addSeat(site: WebSeatSite, channelIds: [String]) async -> (WebSeatRecord, String?) {
        // Presets only prefill the unified custom-site form.
        let custom = WebSeatCustomSite(
            id: "preset-\(site.platformAgentId)", name: site.shortName,
            homeURL: site.homeURL, loginURL: site.homeURL)
        try? store.saveCustomSite(custom)
        reloadSeats()
        return await addSeatForCustomSite(custom, channelIds: channelIds, dutySelf: false)
    }

    /// Create a seat for a user-defined site (the entry must
    /// already be saved). Same provisioning as a built-in seat.
    public func addSeatForCustomSite(
        _ custom: WebSeatCustomSite, channelIds: [String], dutySelf: Bool = false
    ) async -> (WebSeatRecord, String?) {
        let platformAgentId = custom.platformAgentId
        if var existing = seats.first(where: {
            $0.platformAgentId == platformAgentId
        }) {
            existing.channelIds = Array(Set(existing.channelIds + channelIds))
            existing.accountLabel = custom.accountLabel
            existing.dutyRole = custom.dutyRole
            existing.providerId = custom.providerId
            existing.pendingDutySelf = dutySelf
            existing.pendingDutyAtEpochSeconds = dutySelf
                ? Int64(Date().timeIntervalSince1970) : 0
            try? store.saveSeat(existing)
            reloadSeats()
            let error = await provision(existing)
            refreshStatus(existing)
            if running && error == nil { startLoop(existing) }
            return (existing, error)
        }
        let suffix = String(UUID().uuidString.prefix(4)).lowercased()
        var record = WebSeatRecord(
            seatId: "\(platformAgentId)-\(suffix)",
            customSite: custom,
            platformAgentId: platformAgentId,
            dataStoreId: UUID().uuidString)
        record.channelIds = channelIds
        record.pendingDutySelf = dutySelf
        record.pendingDutyAtEpochSeconds = dutySelf
            ? Int64(Date().timeIntervalSince1970) : 0
        try? store.saveSeat(record)
        reloadSeats()
        let error = await provision(record)
        refreshStatus(record)
        if running && error == nil { startLoop(record) }
        return (record, error)
    }

    /// Self-service add-a-site: validate the form, save the
    /// custom entry (marked 「自定义」, stored separately), then
    /// create its seat. The seat is born observe-only; it starts
    /// answering only after the live verification round.
    public func addCustomSite(
        name: String, homeText: String, loginText: String,
        channelIds: [String], accountLabel: String = "",
        dutyRole: String = "review", dutySelf: Bool = false
    ) async -> (WebSeatRecord?, String?) {
        let provisional = WebSeatCustomSite.validated(
            id: "pending", name: name, homeText: homeText,
            loginText: loginText, accountLabel: accountLabel,
            dutyRole: dutyRole)
        guard var site = provisional.site else { return (nil, provisional.error) }
        site.id = "site-\(site.platformAgentId)"
        do {
            try store.saveCustomSite(site)
        } catch {
            return (nil, "保存自定义站点失败。")
        }
        reloadSeats()
        let (record, seatError) = await addSeatForCustomSite(
            site, channelIds: channelIds, dutySelf: dutySelf)
        return (record, seatError)
    }

    /// Delete a custom catalog entry and every seat bound to it.
    /// Built-in seats and other custom entries are untouched.
    public func deleteCustomSite(_ site: WebSeatCustomSite) {
        for seat in seats where seat.customSiteId == site.id {
            deleteSeat(seat)
        }
        try? store.deleteCustomSite(id: site.id)
        reloadSeats()
    }

    /// One guided live-verification round for an unverified
    /// seat: a real question is asked on the site's own page and
    /// each phase the round reaches is recorded as a gate on
    /// the record (gates reached before a later failure are
    /// kept — they were really observed). All three gates =
    /// the seat is promoted and may answer on its own.
    public func verifyGenericSeat(_ seat: WebSeatRecord) async -> String? {
        guard seat.requiresLiveVerification else { return "该席位已验证，无需实测验证。" }
        let marks = GenericAskMarks()
        var failure: String? = nil
        do {
            _ = try await session(for: seat).runGenericVerification(
                question: "请用一句话回复：自助加站实测验证。", marks: marks)
        } catch let error as WebSeatError {
            failure = error.message
        } catch {
            failure = "\(error)"
        }
        var updated = seat
        if await session(for: seat).probeLogin() { updated.verifiedLogin = true }
        if marks.sendConfirmed { updated.verifiedSend = true }
        if marks.replyExtracted { updated.verifiedExtract = true }
        if marks.completionObserved { updated.verifiedCompletion = true }
        try? store.saveSeat(updated)
        reloadSeats()
        refreshStatus(updated)
        restartLoop(updated)
        return failure
    }

    /// Fetch the newest driver script package published next to
    /// the platform's MCP endpoint. Any failure — offline, not
    /// published yet (404), bad checksum, older version —
    /// silently keeps the current scripts (built-in fallback).
    public func refreshDriverPackages() {
        Task { [weak self] in
            guard let self else { return }
            var components = URLComponents(url: endpoint, resolvingAgainstBaseURL: false)
            components?.path = "/api/open/v1/webseat-drivers.json"
            components?.query = nil
            guard let url = components?.url else { return }
            guard let (data, response) = try? await URLSession.shared.data(from: url),
                  (response as? HTTPURLResponse)?.statusCode == 200,
                  let package = try? JSONDecoder().decode(WebSeatScriptPackage.self, from: data)
            else { return }
            if store.installDriverPackage(package) {
                NSLog("WebSeatEngine: driver package v\(package.version) installed")
            }
        }
    }

    /// Issue (or re-issue) the seat's platform token. The token
    /// value passes through memory only, straight into the Keychain.
    public func provision(_ seat: WebSeatRecord) async -> String? {
        guard let appClient else {
            return "未连接平台：先在设置里连好平台，再添加席位。"
        }
        if let custom = store.customSite(id: seat.customSiteId) {
            let transport = ChannelTransport(client: appClient)
            do {
                try await transport.webSeatSiteUpsert(
                    name: custom.name,
                    entryUrl: custom.homeURL.absoluteString,
                    loginUrl: custom.loginURL.absoluteString,
                    accountLabel: custom.accountLabel,
                    dutyRole: custom.dutyRole,
                    channelIds: seat.channelIds)
            } catch {
                return "\(error)"
            }
        }
        let issuer = PlatformTokenIssuer(callTool: { name, args in
            try await appClient.callTool(name: name, arguments: args)
        })
        switch await issuer.issueToken(
            agentId: seat.effectivePlatformAgentId, name: "App 网页席位",
            displayName: seat.effectiveDisplayName, channelIds: seat.channelIds) {
        case .issued(let issued):
            do {
                try store.saveToken(issued.token, seatId: seat.seatId)
                return nil
            } catch {
                return "令牌已签发但存入钥匙串失败。"
            }
        case .failed(let message):
            return message
        }
    }

    /// Re-issue a tokenless seat's platform token (management
    /// page 「重新签发令牌」 and the engine-start retry) and start
    /// its loop on success. Returns a user-readable error, nil on
    /// success. Concurrent calls for one seat collapse into one.
    public func provisionAndStart(_ seat: WebSeatRecord) async -> String? {
        guard !provisioning.contains(seat.seatId) else { return nil }
        provisioning.insert(seat.seatId)
        defer { provisioning.remove(seat.seatId) }
        let error = await provision(seat)
        refreshStatus(seat)
        if error == nil && running && seat.enabled {
            startLoop(seat)
        }
        return error
    }

    public func deleteSeat(_ seat: WebSeatRecord) {
        // Deregister the platform instance while the token still
        // exists (deleting the seat wipes the Keychain entry).
        if let token = store.loadToken(seatId: seat.seatId) {
            let client = McpClient(endpoint: endpoint, tokenProvider: { token })
            let transport = ChannelTransport(client: client)
            Task { try? await transport.seatUnregister(instance: seat.seatId) }
        }
        loops[seat.seatId]?.cancel()
        loops.removeValue(forKey: seat.seatId)
        heartbeatTasks[seat.seatId]?.cancel()
        heartbeatTasks.removeValue(forKey: seat.seatId)
        heartbeatTrackers.removeValue(forKey: seat.seatId)
        heartbeatDiagnostics.removeValue(forKey: seat.seatId)
        heartbeatDiagStates.removeValue(forKey: seat.seatId)
        runtimes.removeValue(forKey: seat.seatId)
        sessions[seat.seatId]?.disableAndUnload(
            reason: "deleted")
        sessions.removeValue(forKey: seat.seatId)
        statuses.removeValue(forKey: seat.seatId)
        try? store.deleteSeat(seatId: seat.seatId)
        reloadSeats()
    }

    public func setEnabled(_ seat: WebSeatRecord, enabled: Bool) {
        var updated = seat
        updated.enabled = enabled
        try? store.saveSeat(updated)
        reloadSeats()
        if enabled {
            sessions[seat.seatId]?.clearSealedOff()
            refreshStatus(updated)
            if running && store.hasToken(seatId: seat.seatId) { startLoop(updated) }
        } else {
            loops[seat.seatId]?.cancel()
            loops.removeValue(forKey: seat.seatId)
            heartbeatTasks[seat.seatId]?.cancel()
            heartbeatTasks.removeValue(forKey: seat.seatId)
            sessions[seat.seatId]?.disableAndUnload(
                reason: "disabled")
            statuses[seat.seatId] = .off
            if store.hasToken(seatId: seat.seatId) {
                let transport = self.transport(for: seat)
                Task { try? await transport.seatUnregister(instance: seat.seatId) }
            }
        }
    }

    public func setChannels(_ seat: WebSeatRecord, channelIds: [String]) {
        var updated = seat
        updated.channelIds = channelIds
        try? store.saveSeat(updated)
        reloadSeats()
        if running && updated.enabled && store.hasToken(seatId: seat.seatId) {
            restartLoop(updated)
        }
    }

    private func restartLoop(_ seat: WebSeatRecord) {
        guard running, seat.enabled, store.hasToken(seatId: seat.seatId)
        else { return }
        loops[seat.seatId]?.cancel()
        loops.removeValue(forKey: seat.seatId)
        startLoop(seat)
    }

    // MARK: - Poll loop

    /// Freshest stored record (verification gates / thread map may
    /// have moved since the loop captured its copy).
    private func freshSeat(_ seat: WebSeatRecord) -> WebSeatRecord {
        (try? store.listSeats())?.first { $0.seatId == seat.seatId } ?? seat
    }

    private func mutateSeat(
        _ seat: WebSeatRecord, _ change: (inout WebSeatRecord) -> Void
    ) {
        var record = freshSeat(seat)
        change(&record)
        try? store.saveSeat(record)
        reloadSeats()
    }

    /// Remember provider thread URL for a thread root, in memory
    /// and persisted on the seat record (survives App restart).
    private func rememberThread(
        _ seat: WebSeatRecord, runtime: SeatRuntime,
        root: String, href: String
    ) {
        // A local pseudo-conversation href is not a real thread:
        // storing it made the next ask verify as a continuation
        // against the fresh home page and refuse every poll (333).
        guard !href.isEmpty,
              !WebSeatVerifyPolicy.isLocalPseudoTarget(href) else { return }
        runtime.threads[root] = href
        mutateSeat(seat) { record in
            record.providerThreads[root] = href
            while record.providerThreads.count > 200 {
                guard let stale = record.providerThreads.keys
                    .first(where: { $0 != root }) else { break }
                record.providerThreads.removeValue(forKey: stale)
            }
        }
    }

    /// Record verification gates a real ask round actually reached
    /// (owner single-chat counts: it is a real send/receive round).
    private func recordVerificationGates(
        _ seat: WebSeatRecord, marks: GenericAskMarks?,
        session: WebSeatSession
    ) async {
        guard seat.requiresLiveVerification, let marks else { return }
        // No probeLogin here: it polls the current page for up
        // to 10 s, which delayed the failure notice past the
        // single-chat window. Health already proved login
        // before ask; a reached send proves it too.
        let loggedIn = loggedInSeats.contains(seat.seatId) || marks.sendConfirmed
        mutateSeat(seat) { record in
            if loggedIn { record.verifiedLogin = true }
            if marks.sendConfirmed { record.verifiedSend = true }
            if marks.replyExtracted { record.verifiedExtract = true }
            if marks.completionObserved { record.verifiedCompletion = true }
        }
    }

    private func heartbeatTracker(_ seat: WebSeatRecord) -> SeatHeartbeatTracker {
        if let existing = heartbeatTrackers[seat.seatId] { return existing }
        let created = SeatHeartbeatTracker()
        heartbeatTrackers[seat.seatId] = created
        return created
    }

    private func beatOnce(_ seat: WebSeatRecord) async throws {
        // 渲染内存守卫调度（审查 daf896c6：回收方法此前
        // 无调用路径）：15 秒心跳顺带扫本腿闲置，超限
        // 卸页释放内容进程；正在提问永不回收，登录态
        // 在数据仓不丢。本拍只发平台心跳、不 probe/
        // 不导航，回收后页面保持 about:blank 不被心跳
        // 立刻重建；真实需求（healthGate/probeLogin/
        // 提问）才恢复原站点。
        if sessions[seat.seatId]?.recycleIdlePage() == true {
            NSLog("WebSeatEngine: renderer memory recycle seat=%@ count=%d",
                  seat.seatId,
                  sessions[seat.seatId]?.memoryRecycleCount ?? -1)
        }
        let fresh = freshSeat(seat)
        let healthy = DirectDmPolicy.heartbeatHealthy(
            loggedIn: loggedInSeats.contains(seat.seatId))
        let accepting = fresh.verificationReady && healthy
        let msSinceProbeLogin =
            sessions[seat.seatId]?.msSinceProbeLogin() ?? -1
        do {
            try await transport(for: seat).seatHeartbeat(
                instance: seat.seatId, state: "online",
                healthy: healthy,
                accepting: accepting)
        } catch let error as CancellationError {
            // Cancellation is not a heartbeat failure: no diag,
            // never swallowed.
            throw error
        } catch {
            if seat.effectiveProviderId.lowercased() == "claude" {
                let state = "fail:\(healthy):\(accepting):\(type(of: error))"
                if WebSeatDiagPolicy.heartbeatShouldRecord(
                    previous: heartbeatDiagStates[seat.seatId],
                    state: state) {
                    heartbeatDiagStates[seat.seatId] = state
                    recordDiag(seat, phase: "HEARTBEAT",
                        event: "heartbeat_result",
                        status: "FAILED", outcome: "fail",
                        detail: "heartbeat_ok=0 healthy=\(healthy ? 1 : 0) healthy_source_snapshot=1 accepting=\(accepting ? 1 : 0) ms_since_probe_login=\(msSinceProbeLogin) error=\(type(of: error))")
                }
            }
            throw error
        }
        if healthy {
            // Recovered: next unhealthy/failing state records again.
            heartbeatDiagStates.removeValue(forKey: seat.seatId)
        } else if seat.effectiveProviderId.lowercased() == "claude" {
            let state = "ok_unhealthy:\(accepting)"
            if WebSeatDiagPolicy.heartbeatShouldRecord(
                previous: heartbeatDiagStates[seat.seatId],
                state: state) {
                heartbeatDiagStates[seat.seatId] = state
                recordDiag(seat, phase: "HEARTBEAT",
                    event: "heartbeat_result",
                    status: "OK", outcome: "ok",
                    detail: "heartbeat_ok=1 healthy=0 healthy_source_snapshot=1 accepting=0 ms_since_probe_login=\(msSinceProbeLogin)")
            }
        }
        // Recovered: a stale failure diagnostic must not linger.
        heartbeatDiagnostics.removeValue(forKey: seat.seatId)
    }

    private func noteHeartbeatDiagnostic(_ seat: WebSeatRecord, _ diagnostic: String) {
        heartbeatDiagnostics[seat.seatId] = diagnostic
        NSLog("WebSeatEngine: seat=%@ %@", seat.seatId, diagnostic)
    }

    /// Own 15 s task; failures diagnose + retry, never silent.
    private func startHeartbeatLoop(_ seat: WebSeatRecord) {
        guard heartbeatTasks[seat.seatId] == nil else { return }
        let tracker = heartbeatTracker(seat)
        heartbeatTasks[seat.seatId] = Task { [weak self] in
            await runSeatHeartbeatLoop(
                tracker: tracker,
                nowMs: { Int64(Date().timeIntervalSince1970 * 1000) },
                sleep: { ms in
                    try? await Task.sleep(nanoseconds: ms * 1_000_000)
                },
                beat: {
                    guard let self else { throw CancellationError() }
                    try await self.beatOnce(seat)
                },
                onDiagnostic: { diagnostic in
                    Task { @MainActor [weak self] in
                        self?.noteHeartbeatDiagnostic(seat, diagnostic)
                    }
                })
        }
    }

    /// One extra beat immediately before posting a reply.
    private func beatBeforeReply(_ seat: WebSeatRecord) async {
        await heartbeatBeforeReply(
            tracker: heartbeatTracker(seat),
            nowMs: { Int64(Date().timeIntervalSince1970 * 1000) },
            sleep: { ms in
                try? await Task.sleep(nanoseconds: ms * 1_000_000)
            },
            beat: { try await self.beatOnce(seat) },
            onDiagnostic: { self.noteHeartbeatDiagnostic(seat, $0) })
    }

    private func startLoop(_ seat: WebSeatRecord) {
        startHeartbeatLoop(seat)
        guard loops[seat.seatId] == nil else { return }
        let runtime = runtimes[seat.seatId] ?? SeatRuntime()
        if runtime.threads.isEmpty {
            // Drop stored local pseudo-conversation targets on
            // load: they are fresh conversations, not threads
            // to continue (333).
            runtime.threads = freshSeat(seat).providerThreads.filter {
                !WebSeatVerifyPolicy.isLocalPseudoTarget($0.value)
            }
        }
        runtimes[seat.seatId] = runtime
        loops[seat.seatId] = Task { [weak self] in
            await self?.runSeat(seat, runtime: runtime)
        }
    }

    private func transport(for seat: WebSeatRecord) -> ChannelTransport {
        let client = McpClient(endpoint: endpoint, tokenProvider: { [store] in
            store.loadToken(seatId: seat.seatId)
        })
        return ChannelTransport(client: client)
    }

    /// HEALTH event at probeLogin end (runSeat start +
    /// refreshLogin): result, poll count and the last probe
    /// snapshot class, so a stale loggedIn snapshot behind a
    /// healthy=false heartbeat is provable from diagnostics.
    private func diagProbeLogin(
        _ seat: WebSeatRecord, session: WebSeatSession, ok: Bool
    ) {
        let st = session.lastProbe
        recordDiag(seat, phase: "HEALTH", event: "health",
            status: ok ? "OK" : "FAILED",
            outcome: ok ? "probe_login_ok" : "probe_login_fail",
            detail: "engine_id=\(engineId) probe_login_ok=\(ok ? 1 : 0) probe_polls=\(session.lastProbeLoginPolls) probe_null=\(st == nil ? 1 : 0) href_class=\(WebSeatDiagPolicy.hrefClass(st?.href)) composer=\(st?.composer == true ? 1 : 0) any_composer=\(st?.anyComposer == true ? 1 : 0) vis_composer=\(st?.visibleComposer == true ? 1 : 0) composer_enabled=\(st?.composerEnabled == true ? 1 : 0) login_form=\(st?.loginForm == true ? 1 : 0) challenge=\(st?.challenge == true ? 1 : 0) login_state=\(session.lastLoginState == .loggedIn ? 1 : session.lastLoginState == .loggedOut ? 2 : session.lastLoginState == .unknown ? 3 : -1) login_reason=\(session.lastLoginReasonCode) inner_w=\(st?.innerWidth ?? -1) inner_h=\(st?.innerHeight ?? -1) " + (st?.claudeRejDetail ?? "") + (st?.gptRejDetail ?? "") + " " + session.geometryDiagDetail())
    }

    /// Record one engine-level diagnostic event (claim /
    /// health / poll / post / heartbeat) for a seat.
    nonisolated private func recordDiag(
        _ seat: WebSeatRecord, channelId: String? = nil,
        messageId: String? = nil, phase: String, event: String,
        status: String, outcome: String? = nil,
        submitted: Bool? = nil, detail: String? = nil
    ) {
        diagnostics.record(WebSeatDiagnosticEvent(
            seatId: seat.diagnosticSeatId, instanceId: seat.seatId,
            providerId: seat.effectiveProviderId,
            driverId: seat.effectiveDriverId,
            channelId: channelId, messageId: messageId,
            phase: phase, event: event, status: status,
            outcome: outcome, detail: detail, submitted: submitted))
    }

    /// Server dual-leg intercept (409 duplicate_reply): the
    /// other leg already completed this logical request.
    nonisolated private func isDuplicateReplyError(_ error: Error) -> Bool {
        let text = "\(error)"
        return text.contains("duplicate_reply")
            || text.contains("已被本席位回复")
    }

    /// 内嵌回帖前查防重复: has this seat identity already
    /// fully replied to the trigger in this channel (at
    /// least `expectedChunks` self replies)? Throws when the
    /// check itself fails — callers fail open to effectKey
    /// idempotency + the server duplicate intercept, never
    /// swallow the reply because the check failed.
    private func alreadyReplied(
        _ seat: WebSeatRecord, runtime: SeatRuntime,
        transport: ChannelTransport, channelId: String,
        messageId: String, expectedChunks: Int = 1
    ) async throws -> Bool {
        let page = try await transport.pollMessages(
            channelID: channelId, afterID: messageId, limit: 100)
        var selfIds: Set<String> = [seat.seatId,
                                    seat.effectivePlatformAgentId]
        if let canonical = runtime.canonicalAgentId {
            selfIds.insert(canonical)
        }
        return WebSeatReplyDedupe.alreadyReplied(
            messages: page, triggerId: messageId, selfIds: selfIds,
            expectedChunks: expectedChunks)
    }

    /// Scan the platform channel list and add newly appeared DMs
    /// to the watched set. Only DMs between the owner and this
    /// seat count (the seat is not a member of other agents' DMs;
    /// polling those just earns 403s). Runs once at start and
    /// again every poll cycle, so a DM created after the seat
    /// started is discovered without restarting the seat (the
    /// old code scanned only once at start — new DMs never
    /// arrived; one of the silent-DM root causes).
    private func discoverChannels(
        _ seat: WebSeatRecord, runtime: SeatRuntime,
        transport: ChannelTransport, watched: inout [String]
    ) async -> (ok: Bool, retryAfterMs: UInt64?) {
        // Refresh the server-canonical identity first: after a seat
        // merge the channel roster and structured mentions carry the
        // canonical id (chatgpt), not the preset id (gpt-web).
        do {
            let active = try await transport.seatActiveInstance()
            if !active.agentId.isEmpty {
                runtime.canonicalAgentId = active.agentId
            }
        } catch {
            if let info = SupervisionRateLimitPolicy.detectRateLimit(error) {
                return (false, info.retryAfterSeconds.map {
                    UInt64(max(0, $0) * 1000) })
            }
            // Non-rate-limit identity refresh failure is non-fatal.
        }
        let selfIds: Set<String> = [seat.effectivePlatformAgentId,
                                    runtime.canonicalAgentId].compactMap { $0 }
            .reduce(into: Set<String>()) { $0.insert($1) }
        let channels: [ChannelInfo]
        do {
            channels = try await transport.listChannels()
        } catch {
            // Report failure: caller retries next cycle after
            // backoff instead of waiting 20 cycles (349 blocker).
            let retry = SupervisionRateLimitPolicy.detectRateLimit(error)?
                .retryAfterSeconds.map { UInt64(max(0, $0) * 1000) }
            return (false, retry)
        }
        runtime.dmChannels = Set(channels.filter {
            $0.kind == "dm"
                && $0.participantIds.contains { selfIds.contains($0) }
                && $0.participantIds.contains {
                    OwnerIdentity.isOwner(senderId: $0, ownerAgentId: ownerAgentId)
                }
        }.map { $0.id })
        runtime.channelMemberIds.removeAll(keepingCapacity: true)
        for channel in channels {
            let memberIds = channel.participantDetails.isEmpty
                ? channel.participants : channel.participantDetails.map(\.id)
            if !memberIds.isEmpty {
                runtime.channelMemberIds[channel.id] = Set(memberIds)
            }
        }
        // Served channels are real channels only: prune DM ids
        // wrongly stored there (DMs are watched separately below).
        let dmKindIds = Set(channels.filter { $0.kind == "dm" }.map { $0.id })
        let servedIds = seat.channelIds.filter { !dmKindIds.contains($0) }
        if servedIds != seat.channelIds {
            mutateSeat(seat) { $0.channelIds = servedIds }
        }
        for id in servedIds where !watched.contains(id) { watched.append(id) }
        for dm in runtime.dmChannels where !watched.contains(dm) { watched.append(dm) }
        for channelId in watched where !runtime.initializedChannels.contains(channelId) {
            try? await transport.joinChannel(channelID: channelId)
            await initCursor(transport: transport, runtime: runtime, channelId: channelId)
            runtime.initializedChannels.insert(channelId)
        }
        return (true, nil)
    }

    /// Initial cursor for a newly watched channel: stop at the
    /// last message older than 120 seconds — older history is
    /// never replayed, but fresh messages (e.g. a DM sent while
    /// the seat was resting) are left for the poll loop instead
    /// of being skipped by the cursor.
    private func initCursor(
        transport: ChannelTransport, runtime: SeatRuntime, channelId: String
    ) async {
        let page = (try? await transport.pollMessages(channelID: channelId, afterID: nil)) ?? []
        // Owner DMs get a wide window: a message sent while the App
        // was closed/backgrounded must still be answered on return,
        // never silently skipped by the 120s channel cursor.
        runtime.cursors[channelId] = WebSeatCursorPolicy.initialCursor(
            messages: page.map { (id: $0.id, createdAtSeconds: $0.createdAtSeconds) },
            nowSeconds: Date().timeIntervalSince1970,
            isDM: runtime.dmChannels.contains(channelId))
    }

    private func runSeat(_ seat: WebSeatRecord, runtime: SeatRuntime) async {
        guard let site = store.resolvedSite(for: seat) else { return }
        let transport = self.transport(for: seat)
        var watched: [String] = []
        var pollFailures = 0
        var retryAfterMs: UInt64? = nil
        let initialDiscover = await discoverChannels(
            seat, runtime: runtime, transport: transport, watched: &watched)
        var discoverPending = !initialDiscover.ok
        if discoverPending {
            pollFailures = 1
            retryAfterMs = initialDiscover.retryAfterMs
        }
        let loginSession = session(for: seat)
        let loggedIn = await loginSession.probeLogin()
        diagProbeLogin(seat, session: loginSession, ok: loggedIn)
        if loggedIn { loggedInSeats.insert(seat.seatId) } else { loggedInSeats.remove(seat.seatId) }
        // An unverified seat (generic or dedicated) registers as
        // not-accepting: it observes only, until the live
        // verification round promotes it.
        let accepting = seat.verificationReady
        statuses[seat.seatId] = loggedIn
            ? (accepting ? .online : .needsVerify) : .needsLogin
        // Register this device as an instance of the seat identity
        // (generic alias only — never the system device name, which
        // usually carries the owner's real name).
        try? await transport.seatRegister(
            instance: seat.seatId, alias: "iPhone", platform: "ios",
            state: "online", healthy: loggedIn, accepting: accepting)
        if seat.pendingDutySelf {
            // One-shot, fresh-only: a stale pending flag (legacy
            // record, failed apply) must never steal duty on a
            // later engine start. Clear + persist BEFORE applying;
            // persist the outcome too.
            var updated = seat
            updated.pendingDutySelf = false
            updated.pendingDutyAtEpochSeconds = 0
            try? store.saveSeat(updated)
            reloadSeats()
            let age = Date().timeIntervalSince1970
                - Double(seat.pendingDutyAtEpochSeconds)
            if seat.pendingDutyAtEpochSeconds <= 0 || age < 0 || age >= 600 {
                persistDutyError(
                    seat, "当值设置已过期，未自动抢当值，请手动选择当值设备。")
            } else if let appClient {
                let ownerTransport = ChannelTransport(client: appClient)
                do {
                    try await ownerTransport.seatSetActiveInstance(
                        agentId: seat.effectivePlatformAgentId, instanceId: seat.seatId)
                    persistDutyError(seat, nil)
                } catch {
                    persistDutyError(seat, "\(error)")
                }
            } else {
                persistDutyError(seat, "未连接平台，无法设置当值设备。")
            }
        }
        var cycle = 0
        if discoverPending {
            try? await Task.sleep(nanoseconds: WebSeatPollPolicy.delayMs(
                consecutiveFailures: pollFailures, retryAfterMs: retryAfterMs) * 1_000_000)
        }
        while !Task.isCancelled && running {
            cycle += 1
            var failuresThisCycle = 0
            var maxRetryAfterMs: UInt64? = nil
            // Discovery every 20 cycles (~60 s), sooner when the
            // last discover failed; poll 3 s base with
            // exponential / Retry-After backoff (349).
            if WebSeatPollPolicy.discoverDue(
                cycle: cycle, discoverPending: discoverPending) {
                let result = await discoverChannels(
                    seat, runtime: runtime, transport: transport, watched: &watched)
                discoverPending = !result.ok
                if discoverPending {
                    failuresThisCycle += 1
                    if let retry = result.retryAfterMs {
                        maxRetryAfterMs = max(maxRetryAfterMs ?? 0, retry)
                    }
                }
            }
            for channelId in watched {
                let fresh: [ChannelMessage]
                do {
                    fresh = try await transport.pollMessages(
                        channelID: channelId, afterID: runtime.cursors[channelId])
                    // Success here must not clear a failure or
                    // Retry-After from earlier this cycle.
                } catch {
                    failuresThisCycle += 1
                    if let info = SupervisionRateLimitPolicy.detectRateLimit(error),
                       let secs = info.retryAfterSeconds {
                        maxRetryAfterMs = max(maxRetryAfterMs ?? 0,
                                              UInt64(max(0, secs) * 1000))
                    }
                    NSLog("WebSeatPoll: failures=%d retryAfterMs=%@ error=%@",
                          failuresThisCycle,
                          maxRetryAfterMs.map { "\($0)" } ?? "nil", "\(error)")
                    fresh = []
                }
                for message in fresh {
                    // On failure the cursor does NOT advance: the
                    // next cycle re-reads the message and retries.
                    // Cross-device discipline (health gate + platform
                    // claim) lives inside handle; the aggregate
                    // failure notice is posted by the platform, not
                    // by each device.
                    let done = await handle(seat, site: site, runtime: runtime,
                                            transport: transport, channelId: channelId, message: message)
                    if done {
                        runtime.cursors[channelId] = message.id
                    } else {
                        break
                    }
                }
            }
            // Heartbeat lives on its own 15 s task
            // (startHeartbeatLoop); it must not ride this
            // poll/answer cycle, whose length varies with channel
            // count and answering time.
            let resolved = WebSeatPollPolicy.resolveCycle(
                previousFailures: pollFailures,
                failuresThisCycle: failuresThisCycle,
                maxRetryAfterMs: maxRetryAfterMs)
            pollFailures = resolved.failures
            retryAfterMs = maxRetryAfterMs
            try? await Task.sleep(nanoseconds: resolved.delayMs * 1_000_000)
        }
    }

    /// Handle one message. Returns true when the message can be
    /// passed over (not for this seat, answered, claimed/answered
    /// by another device, or final); false — the cursor must not
    /// advance, the next cycle retries. Answering discipline:
    /// health gate first (an unhealthy seat only registers a skip
    /// and yields), then a platform claim (one device per seat
    /// identity at a time), failures release the claim by phase;
    /// the failure notice is the platform's single aggregate one.
    private func handle(
        _ seat: WebSeatRecord, site: WebSeatResolvedSite, runtime: SeatRuntime,
        transport: ChannelTransport, channelId: String, message: ChannelMessage
    ) async -> Bool {
        let root = message.replyTo.flatMap { runtime.msgRoot[$0] }
        let isDM = runtime.dmChannels.contains(channelId)
        if runtime.canonicalAgentId == nil {
            // Never judge a structured mention before the canonical
            // identity is known: a merged seat would silently swallow
            // it and advance the cursor past the message.
            if let active = try? await transport.seatActiveInstance(),
               !active.agentId.isEmpty {
                runtime.canonicalAgentId = active.agentId
            }
        }
        let hit = WebSeatGate.shouldRespond(
            senderId: message.agentId,
            ownerAgentId: ownerAgentId,
            seatAgentId: seat.effectivePlatformAgentId,
            text: message.text,
            threadRoot: root,
            isDM: isDM,
            handles: site.mentionHandles,
            otherHandles: site.otherHandles(),
            mentions: message.mentions,
            mentionsInvalidReason: message.mentionsInvalidReason,
            mentionsAll: message.mentionsAll,
            channelMemberIds: runtime.channelMemberIds[channelId],
            diagnostic: { reason in
                NSLog("WebSeatEngine: ignored doorbell channel=%@ message=%@ reason=%@",
                      channelId, message.id, reason)
            },
            seatAgentAliases: runtime.canonicalAgentId.map { [$0] } ?? [])
        if let root, OwnerIdentity.isOwner(senderId: message.agentId, ownerAgentId: ownerAgentId) {
            runtime.msgRoot[message.id] = root
        }
        guard hit else { return true }
        if !isDM {
            recordDiag(seat, channelId: channelId,
                       messageId: message.id, phase: "POLL",
                       event: "poll_response", status: "OK")
        }
        // 单聊直连：owner 私聊不走 claim/派单/当值，直接喂本机内嵌页，
        // 回复贴回私聊留历史。频道消息仍走下面的 claim 纪律。
        if isDM {
            return await handleDirectDM(
                seat, runtime: runtime, transport: transport,
                channelId: channelId, message: message)
        }
        let rawRoot = root ?? message.replyTo ?? message.id
        // Pending-first: a reply already generated for this
        // message whose post failed is re-posted only — same
        // effectKeys (server dedupes chunks that landed), first
        // chunk carries claim_message_id + claim_version +
        // instance. Never re-ask, never re-claim.
        if let pending = runtime.pendingChannelReplies[message.id] {
            if !pending.dedupeChecked {
                do {
                    if try await alreadyReplied(
                        seat, runtime: runtime, transport: transport,
                        channelId: channelId, messageId: message.id,
                        expectedChunks: pending.chunks.count) {
                        runtime.pendingChannelReplies
                            .removeValue(forKey: message.id)
                        recordDiag(seat, channelId: channelId,
                                   messageId: message.id, phase: "POST",
                                   event: "post", status: "SKIPPED",
                                   outcome: "duplicate_skipped",
                                   submitted: true)
                        return true
                    }
                    runtime.pendingChannelReplies[message.id] = (
                        chunks: pending.chunks,
                        claimVersion: pending.claimVersion,
                        href: pending.href,
                        effectiveRoot: pending.effectiveRoot,
                        dedupeChecked: true)
                } catch {
                    // Check failed: fail open to effectKey
                    // idempotency + server duplicate intercept.
                    runtime.pendingChannelReplies[message.id] = (
                        chunks: pending.chunks,
                        claimVersion: pending.claimVersion,
                        href: pending.href,
                        effectiveRoot: pending.effectiveRoot,
                        dedupeChecked: true)
                }
            }
            await beatBeforeReply(seat)
            do {
                for (index, chunk) in pending.chunks.enumerated() {
                    let postedId = try await transport.postMessageEx(
                        channelID: channelId, text: chunk,
                        replyTo: message.id,
                        effectKey: "webseat-\(seat.seatId)-\(message.id)-\(index)",
                        claimMessageID: index == 0 ? message.id : nil,
                        claimVersion: index == 0 ? pending.claimVersion : nil,
                        threadKey: message.threadKey,
                        instance: seat.seatId,
                        logicalRequestID: seat.logicalRequestID(
                            channelId: channelId, messageId: message.id),
                        replyPart: index)
                    if !postedId.isEmpty {
                        runtime.msgRoot[postedId] = rawRoot
                    }
                }
            } catch {
                if isDuplicateReplyError(error) {
                    runtime.pendingChannelReplies
                        .removeValue(forKey: message.id)
                    recordDiag(seat, channelId: channelId,
                               messageId: message.id, phase: "POST",
                               event: "post", status: "SKIPPED",
                               outcome: "duplicate_skipped",
                               submitted: true)
                    return true
                }
                // Keep pending; cursor must not advance.
                NSLog("WebSeatEngine: pending channel reply re-post failed, retained")
                return false
            }
            runtime.pendingChannelReplies.removeValue(forKey: message.id)
            runtime.msgRoot[message.id] = rawRoot
            runtime.softRounds.removeValue(forKey: message.id)
            statuses[seat.seatId] = .online
            recordDiag(seat, channelId: channelId,
                       messageId: message.id, phase: "POST",
                       event: "post", status: "OK",
                       outcome: "posted", submitted: true)
            return true
        }
        // 串行整轮租约：健康门→claim→提问同一租约内，
        // 排队发生在 claim 之前，不吃 claim 封顶。
        return (try? await session(for: seat)
            .withActivationRound {
            await self.handleDutyHealthClaimAsk(
                seat, site: site, runtime: runtime,
                transport: transport, channelId: channelId,
                message: message, rawRoot: rawRoot)
            }) ?? false
    }

    private func handleDutyHealthClaimAsk(
        _ seat: WebSeatRecord, site: WebSeatResolvedSite,
        runtime: SeatRuntime, transport: ChannelTransport,
        channelId: String, message: ChannelMessage,
        rawRoot: String
    ) async -> Bool {
        // Duty gate first: standby instances must not touch composer.
        guard let active = try? await transport.seatActiveInstance() else {
            return false
        }
        activeInstances[seat.seatId] = active
        if !active.agentId.isEmpty {
            runtime.canonicalAgentId = active.agentId
        }
        let unified = seat.customSiteId != nil
        if (unified || active.instanceId != nil)
            && active.instanceId != seat.seatId {
            return true
        }
        // Channel: always independent session (Funk 2026-12-19).
        let effectiveRoot = "\(channelId)|\(message.id)"
        let stripped = WebSeatGate.stripMentions(message.text, handles: site.mentionHandles)
        let question = stripped.isEmpty ? message.text : stripped
        let seatSession = session(for: seat)
        let instance = seat.seatId

        // 实测门：未验证席位四门全过前只观察、不自动应答。
        // 与健康门同纪律——只登记跳过、把消息留给其他席位，
        // 状态如实标「待实测」，绝不抢答。
        let fresh = freshSeat(seat)
        if !fresh.verificationReady {
            _ = try? await transport.claimMessage(
                channelID: channelId, messageID: message.id,
                instance: instance, probeOnly: true)
            statuses[seat.seatId] = .needsVerify
            recordDiag(seat, channelId: channelId,
                       messageId: message.id, phase: "HEALTH",
                       event: "health", status: "SKIPPED",
                       outcome: "unverified_skip",
                       detail: seatSession.geometryDiagDetail())
            return true
        }

        // 健康门：不健康的席位只登记跳过（平台据此在总期限后发一条
        // 汇总通知），把消息留给其他健康席位，绝不抢答后只回失败。
        var health = await seatSession.healthGate()
        if health == .soft {
            try? await Task.sleep(nanoseconds: 2_500_000_000)
            health = await seatSession.healthGate()
        }
        do {
            // 351/353 diagnosis only, no behaviour change.
            // Claude B2: every seat, every HEALTH detail
            // carries the four-layer geometry keys, same
            // as Android HEALTH_RESULT.
            let st = seatSession.lastProbe
            recordDiag(seat, channelId: channelId,
                messageId: message.id, phase: "HEALTH",
                event: "health",
                status: health == .ok ? "OK" : "FAILED",
                outcome: health == .ok ? "health_ok"
                    : (health == .hardLogin ? "health_hard_login" : "health_soft"),
                detail: "probe_null=\(st == nil ? 1 : 0) href_class=\(WebSeatDiagPolicy.hrefClass(st?.href)) composer=\(st?.composer == true ? 1 : 0) any_composer=\(st?.anyComposer == true ? 1 : 0) vis_composer=\(st?.visibleComposer == true ? 1 : 0) inner_width=\(st?.innerWidth ?? -1) inner_height=\(st?.innerHeight ?? -1) healthy_snapshot=\(loggedInSeats.contains(seat.seatId) ? 1 : 0) healthy_source_snapshot=1 " + (st?.claudeRejDetail ?? "") + (st?.gptRejDetail ?? "") + " " + seatSession.geometryDiagDetail())
        }
        if health != .ok {
            if health == .soft {
                let rounds = (runtime.softRounds[message.id] ?? 0) + 1
                runtime.softRounds[message.id] = rounds
                if SoftRetryPolicy.decide(roundsSoFar: rounds) == .retry {
                    // Claude B2: same tag as Android.
                    recordDiag(seat, channelId: channelId,
                        messageId: message.id, phase: "HEALTH",
                        event: "health", status: "SOFT",
                        outcome: "health_soft_retry",
                        detail: "tag=health_soft_retry "
                            + "round=\(rounds)/\(SoftRetryPolicy.maxRounds) "
                            + seatSession.geometryDiagDetail())
                    return false
                }
            }
            _ = try? await transport.claimMessage(
                channelID: channelId, messageID: message.id,
                instance: instance, probeOnly: true)
            runtime.softRounds.removeValue(forKey: message.id)
            statuses[seat.seatId] = health == .hardLogin ? .needsLogin : .resting
            recordDiag(seat, channelId: channelId,
                       messageId: message.id, phase: "HEALTH",
                       event: "health", status: "FAILED",
                       outcome: health == .hardLogin
                           ? "health_hard_login" : "health_soft",
                       detail: seatSession.geometryDiagDetail())
            return true
        }

        // 平台认领：同一席位身份同一时刻只许一台设备应答这条消息。
        recordDiag(seat, channelId: channelId,
                   messageId: message.id, phase: "CLAIM",
                   event: "claim_submitted", status: "UNKNOWN")
        var claim: ChannelTransport.ClaimResult
        do {
            claim = try await transport.claimMessage(
                channelID: channelId, messageID: message.id, instance: instance)
        } catch {
            return false
        }
        if claim.state == "held" || claim.state == "priority_wait" {
            let waitNs = UInt64(min(max(claim.retryAfter, 1), 50)) * 1_000_000_000
            try? await Task.sleep(nanoseconds: waitNs)
            do {
                claim = try await transport.claimMessage(
                    channelID: channelId, messageID: message.id, instance: instance)
            } catch {
                return false
            }
        }
        switch claim.state {
        case "completed", "unknown", "exhausted", "standby":
            recordDiag(seat, channelId: channelId,
                       messageId: message.id, phase: "CLAIM",
                       event: "claim_result",
                       status: claim.state == "unknown"
                           ? "UNKNOWN" : "SKIPPED",
                       outcome: claim.state)
            return true
        case "duty_offline", "instance_required",
             "instance_not_registered":
            // Registration/duty state may heal (heartbeat,
            // re-register): do not swallow the cursor, retry
            // next cycle instead of dropping the message.
            return false
        case "claimed":
            break
        default:
            return false
        }
        recordDiag(seat, channelId: channelId,
                   messageId: message.id, phase: "CLAIM",
                   event: "claim_result", status: "OK", outcome: "claimed")
        let claimVersion = claim.claimVersion
        let sharedAttempts = claim.attempts

        // 生成期间每 15 秒续租一次（平台侧总封顶 180 秒）。
        let renewTask = Task {
            while !Task.isCancelled {
                try? await Task.sleep(nanoseconds: 15_000_000_000)
                if Task.isCancelled { break }
                do {
                    _ = try await transport.renewClaim(
                        channelID: channelId, messageID: message.id,
                        claimVersion: claimVersion)
                } catch {
                    break
                }
            }
        }
        seatSession.diagnosticChannelId = channelId
        seatSession.diagnosticMessageId = message.id
        let submittedFlag = ChannelClaimSubmittedFlag()
        let askOutcome: (text: String, href: String)
        do {
            askOutcome = try await seatSession.ask(
                question: question,
                target: WebSeatConversationPolicy.target(
                    isDM: false,
                    storedThread: runtime.threads[effectiveRoot]),
                onSubmitted: {
                    submittedFlag.value = true
                    _ = try? await transport.renewClaim(
                        channelID: channelId, messageID: message.id,
                        claimVersion: claimVersion, submitted: true)
                })
        } catch {
            renewTask.cancel()
            if error is CancellationError {
                _ = try? await transport.releaseClaim(
                    channelID: channelId, messageID: message.id,
                    claimVersion: claimVersion,
                    outcome: submittedFlag.value
                        ? "submitted_unknown" : "not_submitted")
                return false
            }
            // 阶段定界：已提交标志，或 CONFIRM/EXTRACT 阶段 =
            // 可能已提交，转交会造成重复提问，一律标结果未知、
            // 不转交、绝不 not_submitted；其余阶段 = 未提交，
            // 释放给其他席位接手（共享上限 3 次，最后一次由平台
            // 发汇总通知）。
            var submitted = submittedFlag.value
            if let seatError = error as? WebSeatError {
                switch seatError {
                case .phaseFailed(let phase, _, _):
                    submitted = submitted
                        || phase == "CONFIRM" || phase == "EXTRACT"
                case .timeoutNoReply:
                    submitted = true
                default:
                    break
                }
            }
            let outcome = submitted ? "submitted_unknown"
                : (sharedAttempts >= 3 ? "failed_final" : "not_submitted")
            _ = try? await transport.releaseClaim(
                channelID: channelId, messageID: message.id,
                claimVersion: claimVersion, outcome: outcome)
            NSLog("WebSeatEngine: seat answer failed outcome=%@", outcome)
            recordDiag(seat, channelId: channelId,
                       messageId: message.id, phase: "CLAIM",
                       event: "claim",
                       status: outcome == "submitted_unknown"
                           ? "UNKNOWN" : "FAILED",
                       outcome: outcome, submitted: submitted, detail: "\(error)")
            return outcome != "not_submitted"
        }
        renewTask.cancel()
        // Store pending BEFORE posting: a post failure retains
        // the generated reply for a pending-first re-post next
        // cycle (same effectKeys) instead of releasing the
        // claim and letting another device ask again.
        let chunks = Self.chunkText(askOutcome.text)
        runtime.pendingChannelReplies[message.id] = (
            chunks: chunks, claimVersion: claimVersion,
            href: askOutcome.href, effectiveRoot: effectiveRoot,
            dedupeChecked: false)
        // 内嵌回帖前查防重复: if this seat identity already
        // replied to the trigger (lost response, another
        // instance, connector leg), do not post a second copy.
        // A failed check retains pending for a checked retry.
        do {
            if try await alreadyReplied(
                seat, runtime: runtime, transport: transport,
                channelId: channelId, messageId: message.id,
                expectedChunks: chunks.count) {
                runtime.pendingChannelReplies
                    .removeValue(forKey: message.id)
                recordDiag(seat, channelId: channelId,
                           messageId: message.id, phase: "POST",
                           event: "post", status: "SKIPPED",
                           outcome: "duplicate_skipped",
                           submitted: true)
                return true
            }
            runtime.pendingChannelReplies[message.id] = (
                chunks: chunks, claimVersion: claimVersion,
                href: askOutcome.href, effectiveRoot: effectiveRoot,
                dedupeChecked: true)
        } catch {
            // Fail open: effectKey + server duplicate
            // intercept still prevent a second copy.
            recordDiag(seat, channelId: channelId,
                       messageId: message.id, phase: "POST",
                       event: "post", status: "UNKNOWN",
                       outcome: "post_failed", submitted: true, detail: "dedupe check failed: \(error)")
            runtime.pendingChannelReplies[message.id] = (
                chunks: chunks, claimVersion: claimVersion,
                href: askOutcome.href, effectiveRoot: effectiveRoot,
                dedupeChecked: true)
        }
        await beatBeforeReply(seat)
        do {
            for (index, chunk) in chunks.enumerated() {
                let postedId = try await transport.postMessageEx(
                    channelID: channelId, text: chunk, replyTo: message.id,
                    effectKey: "webseat-\(seat.seatId)-\(message.id)-\(index)",
                    claimMessageID: index == 0 ? message.id : nil,
                    claimVersion: index == 0 ? claimVersion : nil,
                    threadKey: message.threadKey,
                    instance: seat.seatId,
                    logicalRequestID: seat.logicalRequestID(
                        channelId: channelId, messageId: message.id),
                    replyPart: index)
                if !postedId.isEmpty { runtime.msgRoot[postedId] = rawRoot }
            }
        } catch {
            if isDuplicateReplyError(error) {
                runtime.pendingChannelReplies
                    .removeValue(forKey: message.id)
                recordDiag(seat, channelId: channelId,
                           messageId: message.id, phase: "POST",
                           event: "post", status: "SKIPPED",
                           outcome: "duplicate_skipped",
                           submitted: true)
                return true
            }
            NSLog("WebSeatEngine: channel reply post failed, pending retained")
            return false
        }
        runtime.pendingChannelReplies.removeValue(forKey: message.id)
        runtime.msgRoot[message.id] = rawRoot
        runtime.softRounds.removeValue(forKey: message.id)
        statuses[seat.seatId] = .online
        recordDiag(seat, channelId: channelId,
                   messageId: message.id, phase: "POST",
                   event: "post", status: "OK",
                   outcome: "posted", submitted: true)
        return true
    }

    /// Direct single-chat: feed the embedded page on this device,
    /// no platform claim, no task dispatch, no duty gate. The reply
    /// is posted back into the DM for history. Failure posts one
    /// honest notice and consumes the message (no retry loop that
    /// would re-ask the page).
    private func handleDirectDM(
        _ seat: WebSeatRecord, runtime: SeatRuntime,
        transport: ChannelTransport, channelId: String,
        message: ChannelMessage
    ) async -> Bool {
        // 整轮租约在预算计时前取得：排队不吃健康预算。
        (try? await session(for: seat).withActivationRound {
            await self.handleDirectDMLocked(
                seat, runtime: runtime, transport: transport,
                channelId: channelId, message: message)
        }) ?? false
    }

    private func handleDirectDMLocked(
        _ seat: WebSeatRecord, runtime: SeatRuntime,
        transport: ChannelTransport, channelId: String,
        message: ChannelMessage
    ) async -> Bool {
        // Owner single-chat is a real send/receive round even for
        // an unverified generic-driver seat: ask the embedded page
        // and record the gates reached. Never silently consume.
        // (Channel @ stays observe-only until verified.)
        let seatSession = session(for: seat)
        seatSession.diagnosticChannelId = channelId
        seatSession.diagnosticMessageId = message.id
        // A reply already pending at entry re-posts by
        // effectKey (server dedupes landed chunks); the
        // pre-post duplicate check only guards a fresh round
        // whose previous life may already have posted.
        let hadPendingReply =
            runtime.pendingDirect.reply(message.id) != nil
        let duplicateReply = ChannelClaimSubmittedFlag()
        let started = Date()
        // Pending-first ordering, notice/reply storage and the
        // post hard budget live in runDirectDmRound so tests can
        // drive the same coordinator with ask/health spies and
        // prove re-entry never re-asks. Here we only inject the
        // real health gate, ask loop and transport posts.
        let outcome = await runDirectDmRound(
            pending: runtime.pendingDirect,
            messageId: message.id,
            chunk: { Self.chunkText($0) },
            healthNotice: {
                // Whole-round deadline: health+ask+post+margin = 165 s
                // inside the bridge's 180 s window (DirectDmPolicy).
                // Cumulative health deadline: first probe + soft-recheck
                // delays/probes share healthBudgetMs in total, so the
                // budget table's health <= 10 s holds in the worst case.
                func healthWithinBudget() async -> WebSeatSession.Health {
                    let remaining = DirectDmPolicy.remainingMs(
                        started: started, offsetMs: DirectDmPolicy.healthBudgetMs)
                    if remaining == 0 { return .soft }
                    let result = try? await withDirectDmTimeout(
                        ms: remaining
                    ) { await seatSession.healthGate() }
                    if let result { return result }
                    return .soft
                }
                var health = await healthWithinBudget()
                // Inline short rechecks only: returning false here used to
                // wait whole 15 s poll cycles (x4), blowing the window.
                for _ in 0..<DirectDmPolicy.softRechecks where health == .soft {
                    let remaining = DirectDmPolicy.remainingMs(
                        started: started, offsetMs: DirectDmPolicy.healthBudgetMs)
                    if remaining == 0 { break }
                    try? await Task.sleep(
                        nanoseconds: min(DirectDmPolicy.softRecheckMs, remaining)
                            * 1_000_000)
                    health = await healthWithinBudget()
                }
                if health == .ok { loggedInSeats.insert(seat.seatId) }
                if health == .hardLogin { loggedInSeats.remove(seat.seatId) }
                // SOFT proceeds to ask: after serial-recycle
                // rebuild the page may still be loading past
                // the 10 s health budget; ask NAV/READY waits
                // and SEND/CONFIRM prove capability. Only
                // hard states fail here without asking.
                switch DirectDmPolicy.healthDecision(health) {
                case .ask:
                    return nil
                case .failLogin:
                    setStatus(seat.seatId, .needsLogin)
                    return "发送失败：网页席位未登录，请在席位页登录后重试。"
                case .failUnavailable:
                    setStatus(seat.seatId, .resting)
                    return "发送失败：网页席位暂时不可用，请稍后重试。"
                }
            },
            ask: {
                let root = message.threadKey ?? "dm:\(channelId)"
                let marks = !seat.verificationReady ? GenericAskMarks() : nil
                var answer: String? = nil
                var lastError: Error? = nil
                for attempt in 0..<DirectDmPolicy.maxAskAttempts {
                    do {
                        // Whole-ask hard deadline: NAV..EXTRACT loops
                        // and eval waits are cancelled at the budget
                        // instead of overrunning the 180 s window; a
                        // submitted request is never re-sent (retry
                        // gate below keys on submitted phase).
                        let askRemaining = DirectDmPolicy.remainingMs(
                            started: started,
                            offsetMs: DirectDmPolicy.healthBudgetMs
                                + DirectDmPolicy.askBudgetMs)
                        // Single chat automatic: same box
                        // continues, new box starts fresh.
                        let target = WebSeatVerifyPolicy.effectiveTarget(
                            WebSeatConversationPolicy.target(
                                isDM: true,
                                storedThread: runtime.threads[root]
                                    ?? freshSeat(seat)
                                        .providerThreads[root]))
                        let outcome = try await withDirectDmTimeout(
                            ms: askRemaining
                        ) { () async throws -> [String] in
                            let (text, href) = try await seatSession.ask(
                                question: message.text, target: target,
                                onSubmitted: {}, marks: marks)
                            return [text, href]
                        }
                        guard let outcome, outcome.count == 2 else {
                            throw WebSeatError.phaseFailed(
                                phase: "EXTRACT",
                                reason: "直连整轮超时（预算内未收尾）。",
                                health: "deadline")
                        }
                        answer = outcome[0]
                        rememberThread(
                            seat, runtime: runtime, root: root, href: outcome[1])
                        break
                    } catch is CancellationError {
                        return .cancelled
                    } catch {
                        lastError = error
                        var submitted = marks?.sendConfirmed ?? false
                        if case .phaseFailed(let phase, _, _) = error as? WebSeatError {
                            submitted = submitted || DirectDmPolicy.isSubmittedPhase(phase)
                        }
                        let elapsed = Date().timeIntervalSince(started)
                        if attempt + 1 < DirectDmPolicy.maxAskAttempts
                            && DirectDmPolicy.shouldRetryAsk(
                                elapsedSeconds: elapsed, submitted: submitted) {
                            continue
                        }
                        break
                    }
                }
                await recordVerificationGates(seat, marks: marks, session: seatSession)
                guard let answer else {
                    // Explicit failure, chunked so it is never
                    // truncated by the 20000-char post limit, and
                    // with the phase/health message
                    // (localizedDescription dropped both).
                    let detail = (lastError as? WebSeatError)?.message
                        ?? lastError?.localizedDescription
                        ?? "网页席位无回复"
                    return .failure(detail + "\n[DM trace] seat=\(seat.effectivePlatformAgentId) provider=\(seat.effectiveProviderId) driver=\(seat.effectiveDriverId) generic=\(seat.isGenericDriver) elapsed=\(Int(Date().timeIntervalSince(started)))s")
                }
                return .answer(answer)
            },
            postFailure: { [weak self] index, chunk in
                if index == 0 { await self?.beatBeforeReply(seat) }
                _ = try await transport.postMessageEx(
                    channelID: channelId, text: chunk,
                    replyTo: message.id,
                    effectKey: "webseat-direct-\(seat.seatId)-\(message.id)-fail-\(index)",
                    threadKey: message.threadKey)
            },
            postReply: { [weak self] index, chunk in
                guard let self else { throw CancellationError() }
                if index == 0 && !hadPendingReply {
                    // 内嵌回帖前查防重复 (DM): already replied
                    // by this seat identity -> skip every chunk;
                    // check failure throws -> pending retained.
                    if try await self.alreadyReplied(
                        seat, runtime: runtime, transport: transport,
                        channelId: channelId, messageId: message.id) {
                        duplicateReply.value = true
                        self.recordDiag(
                            seat, channelId: channelId,
                            messageId: message.id, phase: "POST",
                            event: "post", status: "SKIPPED",
                            outcome: "duplicate_skipped",
                            submitted: true)
                    }
                }
                if duplicateReply.value { return }
                if index == 0 { await self.beatBeforeReply(seat) }
                do {
                    _ = try await transport.postMessageEx(
                        channelID: channelId, text: chunk,
                        replyTo: message.id,
                        effectKey: "webseat-direct-\(seat.seatId)-\(message.id)-\(index)",
                        threadKey: message.threadKey,
                        logicalRequestID: seat.logicalRequestID(
                            channelId: channelId, messageId: message.id),
                        replyPart: index)
                } catch {
                    // Server intercepted a second leg: the
                    // reply already exists, skip the rest.
                    if index == 0
                        && self.isDuplicateReplyError(error) {
                        duplicateReply.value = true
                        return
                    }
                    throw error
                }
            })
        switch outcome {
        case .replyPosted:
            let fresh = freshSeat(seat)
            statuses[seat.seatId] = !fresh.verificationReady
                ? .needsVerify : .online
            return true
        case .failureNoticePosted:
            return true
        case .retryLater:
            // Pending outcome retained; cursor must not advance.
            return false
        }
    }

    /// Split an over-long reply into channel-sized chunks
    /// (server limit 20000; keep headroom).
    public nonisolated static func chunkText(_ text: String, limit: Int = 19900) -> [String] {
        guard text.count > limit else { return [text] }
        var chunks: [String] = []
        var rest = Substring(text)
        while rest.count > limit {
            let cut = rest.index(rest.startIndex, offsetBy: limit)
            if let newline = rest[..<cut].lastIndex(of: "\n") {
                // Split at the newline and drop it; a hard cut must
                // not drop any character.
                chunks.append(String(rest[..<newline]))
                rest = rest[rest.index(after: newline)...]
            } else {
                chunks.append(String(rest[..<cut]))
                rest = rest[cut...]
            }
        }
        if !rest.isEmpty { chunks.append(String(rest)) }
        return chunks
    }
}

// iOS production wiring for Rust runtime whole block. Error contract:
// every operation returns RustBridgeResult — .rust(value) (including
// legitimately empty/nil), .unavailable (not started), or
// .failed(code) (active but failed; caller runs legacy path and
// fallback is counted). No try? swallowing. Startup failure is NOT
// cached, so a later startup() retries; success registers bridge
// hooks used by ChannelFeed/ApprovalGate/LocalTaskStore.
// SPDX-License-Identifier: Apache-2.0
import Foundation

enum RustRuntimeStartup: Equatable {
    case rust(status: String)
    case legacyFallback(code: String)
}

final class RustRuntimeJobExecutor: RuntimeJobExecutor {
    private let handler: (String, Data, UInt32) throws -> Data
    init(handler: @escaping (String, Data, UInt32) throws -> Data) { self.handler = handler }
    func execute(key: String, payload: Data, attempt: UInt32) throws -> Data { try handler(key, payload, attempt) }
}

final class RustRuntimeHandExecutor: RuntimeHandExecutor {
    private let handler: (String, String) throws -> String
    init(handler: @escaping (String, String) throws -> String) { self.handler = handler }
    func execute(action: String, targetPackage: String) throws -> String { try handler(action, targetPackage) }
}

enum RustRuntimeWiring {
    static let failureCode = "RUST_RUNTIME_UNAVAILABLE"
    private static let lock = NSLock()
    private static var handle: RuntimeHandle?
    private static var rootPath: String?
    private(set) static var startupResult: RustRuntimeStartup?
    private(set) static var lastFailureCode: String?
    private(set) static var failureCount = 0
    static let jobOutcomeConflictCode = "RUST_JOB_OUTCOME_CONFLICT"

    private static func nowMs() -> UInt64 {
        UInt64(Date().timeIntervalSince1970 * 1_000)
    }

    /// Claim queued jobs until `key` is running. Jobs claimed
    /// along the way are other working tasks recovered from the
    /// ledger; claiming them is their execution start. Bounded
    /// so a corrupt ledger cannot spin forever.
    private static func claimJobResult(key: String) -> RustBridgeResult<Bool> {
        for _ in 0..<1_024 {
            switch claimNextJobResult(nowMs: nowMs()) {
            case .rust(let claim):
                guard let claim else { return .failed(code: failureCode) }
                if claim.key == key { return .rust(true) }
            case .unavailable: return .unavailable
            case .failed(let code): return .failed(code: code)
            }
        }
        return .failed(code: failureCode)
    }

    /// Production job entry (single ExecutorHost ledger, no
    /// echo async pool: the Rust async host and sync host are
    /// mutually exclusive owners of one ledger, and an async
    /// worker plus a synchronous complete would double-settle).
    /// A working task submits its real execution payload and is
    /// claimed for its assigned agent, whose lifecycle then
    /// settles the job exactly once via `completeTaskJobResult`.
    /// A duplicate submit of a finished job fails closed instead
    /// of resurrecting it.
    static func submitTaskJobResult(key: String, payload: Data) -> RustBridgeResult<Bool> {
        switch submitJobResult(key: key, payload: payload, deadlineMs: nil, nowMs: nowMs()) {
        case .rust(let receipt):
            if receipt.state == "finished" {
                return .failed(code: jobOutcomeConflictCode)
            }
            if receipt.state == "running" { return .rust(true) }
            return claimJobResult(key: key)
        case .unavailable: return .unavailable
        case .failed(let code): return .failed(code: code)
        }
    }

    /// Settle a task job with its real terminal outcome:
    /// completed -> success with result output, failed -> error,
    /// cancelled -> host cancel (outcome `cancelled`, never
    /// success). Repeating the same terminal state is an
    /// idempotent no-op; a different outcome for a finished job
    /// fails closed. A first-seen terminal task (no prior
    /// working submit) is submitted and claimed first, so the
    /// outcome is still recorded exactly once. After a restart
    /// the persisted ledger recovers the job and this path
    /// claims/completes it the same way.
    static func completeTaskJobResult(
        key: String, state: String, output: Data, error: String,
        payload: Data
    ) -> RustBridgeResult<Bool> {
        guard ["completed", "failed", "cancelled"].contains(state) else {
            return .failed(code: jobOutcomeConflictCode)
        }
        switch getJobResult(key: key) {
        case .rust(let receipt):
            if let receipt {
                if receipt.state == "finished" {
                    return receipt.outcomeKind == state
                        ? .rust(true)
                        : .failed(code: jobOutcomeConflictCode)
                }
                if receipt.state == "queued" {
                    switch claimJobResult(key: key) {
                    case .rust: break
                    case .unavailable: return .unavailable
                    case .failed(let code): return .failed(code: code)
                    }
                }
            } else {
                // First-seen terminal: submit + claim, then settle.
                switch submitTaskJobResult(key: key, payload: payload) {
                case .rust: break
                case .unavailable: return .unavailable
                case .failed(let code): return .failed(code: code)
                }
            }
        case .unavailable: return .unavailable
        case .failed(let code): return .failed(code: code)
        }
        switch state {
        case "completed":
            switch completeJobResult(key: key, success: true, output: output, error: "") {
            case .rust: return .rust(true)
            case .unavailable: return .unavailable
            case .failed(let code): return .failed(code: code)
            }
        case "failed":
            switch completeJobResult(
                key: key, success: false, output: Data(),
                error: error.isEmpty ? "task failed" : error) {
            case .rust: return .rust(true)
            case .unavailable: return .unavailable
            case .failed(let code): return .failed(code: code)
            }
        default:  // cancelled
            switch cancelJobResult(key: key) {
            case .rust(true): return .rust(true)
            case .rust(false):
                // Already settled concurrently: idempotent only
                // when the recorded outcome is cancelled.
                if case .rust(let receipt) = getJobResult(key: key),
                   receipt?.outcomeKind == "cancelled" {
                    return .rust(true)
                }
                return .failed(code: jobOutcomeConflictCode)
            case .unavailable: return .unavailable
            case .failed(let code): return .failed(code: code)
            }
        }
    }

    /// Parse a LocalTaskStore job payload (JSON with state /
    /// result / error); a non-JSON payload is the bare state
    /// string from older callers.
    private static func jobOutcomeFields(
        _ payload: String
    ) -> (state: String, output: Data, error: String) {
        if let data = payload.data(using: .utf8),
           let object = try? JSONSerialization.jsonObject(with: data)
               as? [String: Any],
           let state = object["state"] as? String {
            return (state,
                    Data(((object["result"] as? String) ?? "").utf8),
                    (object["error"] as? String) ?? "")
        }
        return (payload, Data(), "")
    }

    /// Persistent root only (verdict D): nil when Application
    /// Support is unavailable — startup then fails explicitly and
    /// legacy path runs; never silently use temporaryDirectory.
    static func defaultRoot() -> String? {
        FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask).first?
            .appendingPathComponent("rust-runtime").path
    }

    @discardableResult
    static func startup(root: String? = defaultRoot(), capacity: UInt32 = 1_024,
                        nowMs: UInt64 = UInt64(Date().timeIntervalSince1970 * 1_000)) -> RustRuntimeStartup {
        lock.lock(); defer { lock.unlock() }
        if let existing = startupResult, case .rust = existing { return existing }
        do {
            guard let root, !root.isEmpty else { throw NSError(domain: failureCode, code: 1) }
            let runtime = try RuntimeHandle.open(rootPath: root, capacity: capacity)
            rootPath = root
            _ = try runtime.auditAppend(atMs: nowMs, actor: "ios-shell", action: "runtime_boot", detail: "whole-block open")
            let status = try runtime.status()
            handle = runtime
            registerBridgeHooks()
            let result = RustRuntimeStartup.rust(status: "audit=\(status.auditLen) inbox=\(status.inboxLen) tasks=\(status.taskCount) pending=\(status.hostPending)")
            startupResult = result
            return result
        } catch {
            handle = nil; failureCount += 1; lastFailureCode = failureCode
            let result = RustRuntimeStartup.legacyFallback(code: failureCode)
            startupResult = result  // not sticky: next startup() retries
            return result
        }
    }

    // Stable local<->Rust task mapping persisted beside runtime
    // root: create once, transitions map to withdraw/reopen,
    // repeat transitions are no-ops. Persistence is fail-closed:
    // absent map (first start) is distinct from corruption / I/O
    // error, a failed save returns .failed (caller records the
    // legacy fallback) instead of .rust, and a terminal
    // transition is persisted as pendingWithdraw before the
    // withdraw call and only committed after it succeeds, so a
    // failed withdraw is retried on the next mirror of the same
    // state instead of being masked as a no-op success. Rust
    // withdraw_task is idempotent on an already-cancelled task,
    // so retrying after a commit-save failure is safe.
    private static let taskMapLock = NSLock()
    static let taskMapFailureCode = "RUST_TASK_MAP_IO_FAILED"
    /// Test-only fault injection for the save-failure path;
    /// cleared by resetForTests.
    static var taskMapWriteFailureForTests = false
    private struct TaskMapEntry: Codable {
        var rustId: String
        var state: String
        var pendingWithdraw: Bool?
    }
    private enum TaskMapLoad {
        case absent
        case loaded([String: TaskMapEntry])
        case failed(code: String)
    }
    private static func taskMapURL() -> URL? {
        rootPath.map { URL(fileURLWithPath: $0).appendingPathComponent("task-map.json") }
    }
    private static func loadTaskMap() -> TaskMapLoad {
        guard let url = taskMapURL() else { return .failed(code: taskMapFailureCode) }
        let data: Data
        do {
            data = try Data(contentsOf: url)
        } catch let error as NSError
            where (error.domain == NSCocoaErrorDomain
                && error.code == CocoaError.fileReadNoSuchFile.rawValue)
                || (error.domain == NSPOSIXErrorDomain && error.code == Int(ENOENT)) {
            return .absent  // first start: no mapping yet
        } catch {
            return .failed(code: taskMapFailureCode)
        }
        do {
            return .loaded(try JSONDecoder().decode([String: TaskMapEntry].self, from: data))
        } catch {
            return .failed(code: taskMapFailureCode)  // corruption, not absent
        }
    }
    private static func saveTaskMap(_ map: [String: TaskMapEntry]) -> RustBridgeResult<Bool> {
        if taskMapWriteFailureForTests { return .failed(code: taskMapFailureCode) }
        guard let url = taskMapURL() else { return .failed(code: taskMapFailureCode) }
        do {
            let data = try JSONEncoder().encode(map)
            try data.write(to: url, options: .atomic)
            return .rust(true)
        } catch {
            return .failed(code: taskMapFailureCode)
        }
    }
    private static func isTerminalState(_ state: String) -> Bool {
        ["completed", "failed", "cancelled"].contains(state)
    }
    static func mirrorTaskResult(localId: String, state: String, agent: String) -> RustBridgeResult<Bool> {
        taskMapLock.lock(); defer { taskMapLock.unlock() }
        switch taskRegisterAgentResult(agentId: agent) {
        case .rust: break
        case .unavailable: return .unavailable
        case .failed(let code): return .failed(code: code)
        }
        var map: [String: TaskMapEntry]
        switch loadTaskMap() {
        case .absent: map = [:]
        case .loaded(let loaded): map = loaded
        case .failed(let code): return .failed(code: code)
        }
        let nowS = UInt64(Date().timeIntervalSince1970)
        let terminal = isTerminalState(state)
        if var entry = map[localId] {
            if entry.pendingWithdraw == true {
                // A previous terminal transition did not commit:
                // finish the withdraw before anything else, even
                // if the new state is the same terminal state.
                switch taskWithdrawResult(taskId: entry.rustId, reason: entry.state, nowS: nowS) {
                case .rust: break
                case .unavailable: return .unavailable
                case .failed(let code): return .failed(code: code)
                }
                entry.pendingWithdraw = nil
                map[localId] = entry
                if entry.state == state {
                    return saveTaskMap(map)  // commit; failure keeps pending on disk
                }
                // Fall through with the withdraw settled; the
                // transition below re-saves before mutating Rust.
            } else if entry.state == state {
                return .rust(true)  // repeat transition: no-op
            }
            let wasTerminal = isTerminalState(entry.state)
            if terminal {
                // Persist pending first: if withdraw fails, the
                // next mirror retries it instead of no-op success.
                entry.state = state; entry.pendingWithdraw = true
                map[localId] = entry
                if case .failed(let code) = saveTaskMap(map) { return .failed(code: code) }
                switch taskWithdrawResult(taskId: entry.rustId, reason: state, nowS: nowS) {
                case .rust: break
                case .unavailable: return .unavailable
                case .failed(let code): return .failed(code: code)
                }
                entry.pendingWithdraw = nil
                map[localId] = entry
                return saveTaskMap(map)
            }
            if wasTerminal {
                // Probe writability before reopening so a save
                // failure surfaces before the Rust mutation.
                if case .failed(let code) = saveTaskMap(map) { return .failed(code: code) }
                switch taskReopenResult(taskId: entry.rustId, nowS: nowS) {
                case .rust: break
                case .unavailable: return .unavailable
                case .failed(let code): return .failed(code: code)
                }
            }
            entry.state = state; entry.pendingWithdraw = nil
            map[localId] = entry
            return saveTaskMap(map)
        }
        // First sight: probe writability before creating the Rust
        // task, so a save failure cannot strand an unmapped task
        // that the next call would duplicate.
        if case .failed(let code) = saveTaskMap(map) { return .failed(code: code) }
        switch taskStartResult(agentId: agent, goal: localId, projectId: "", nowS: nowS) {
        case .rust(let rustId):
            var entry = TaskMapEntry(rustId: rustId, state: state,
                                     pendingWithdraw: terminal ? true : nil)
            map[localId] = entry
            if case .failed(let code) = saveTaskMap(map) { return .failed(code: code) }
            if terminal {
                switch taskWithdrawResult(taskId: rustId, reason: state, nowS: nowS) {
                case .rust: break
                case .unavailable: return .unavailable
                case .failed(let code): return .failed(code: code)
                }
                entry.pendingWithdraw = nil
                map[localId] = entry
                return saveTaskMap(map)
            }
            return .rust(true)
        case .unavailable: return .unavailable
        case .failed(let code): return .failed(code: code)
        }
    }

    private static func registerBridgeHooks() {
        // Whole-block production hooks: inbox/audit/hand/task/
        // gateway + ExecutorHost job ledger + frame + TCP probe
        // (consumed by LoopbackProbe's production network path).
        RustRuntimeBridge.install(RustRuntimeBridge.Hooks(
            inboxOffer: { c, m, s in inboxOfferResult(channelId: c, messageId: m, seatId: s) },
            auditAppend: { entry in
                auditAppendResult(atMs: UInt64(Date().timeIntervalSince1970 * 1_000), actor: "ios-shell", action: "approval_audit", detail: entry)
            },
            handIsStopped: { handIsStoppedResult() },
            taskMirror: { taskId, state, agent in mirrorTaskResult(localId: taskId, state: state, agent: agent) },
            gatewayDecide: { host in gatewayDecideResult(host: host) },
            jobSubmit: { key, payload in
                submitTaskJobResult(key: key, payload: Data(payload.utf8))
            },
            jobComplete: { key, payload in
                let fields = jobOutcomeFields(payload)
                return completeTaskJobResult(
                    key: key, state: fields.state, output: fields.output,
                    error: fields.error, payload: Data(payload.utf8))
            },
            frameRoundTrip: { payload in
                switch frameEncodeResult(messageType: 1, payload: payload) {
                case .rust(let encoded):
                    switch frameDecodeResult(bytes: encoded) {
                    case .rust(let frame): return .rust(frame?.payload == payload)
                    case .unavailable: return .unavailable
                    case .failed(let code): return .failed(code: code)
                    }
                case .unavailable: return .unavailable
                case .failed(let code): return .failed(code: code)
                }
            },
            tcpProbe: { addr in
                // Real TCP data path, not connect-only: connect,
                // send one probe frame, disconnect. Any failure
                // returns .failed so the production caller
                // (LoopbackProbe) records the fallback and runs
                // its legacy NWConnection path.
                switch tcpConnectResult(addr: addr) {
                case .rust:
                    let sent = tcpSendFrameResult(
                        messageType: 1, payload: Data("ios-tcp-probe".utf8))
                    _ = tcpDisconnectResult()
                    switch sent {
                    case .rust: return .rust(true)
                    case .unavailable: return .unavailable
                    case .failed(let code): return .failed(code: code)
                    }
                case .unavailable: return .unavailable
                case .failed(let code): return .failed(code: code)
                }
            }))
    }

    static var isRustActive: Bool { lock.lock(); defer { lock.unlock() }; return handle != nil }

    static func run<T>(_ body: (RuntimeHandle) throws -> T) -> RustBridgeResult<T> {
        lock.lock(); let runtime = handle; lock.unlock()
        guard let runtime else { return .unavailable }
        do { return .rust(try body(runtime)) } catch {
            lock.lock(); failureCount += 1; lastFailureCode = failureCode; lock.unlock()
            return .failed(code: failureCode)
        }
    }
    private static func opt<T>(_ r: RustBridgeResult<T>) -> T? {
        switch r { case .rust(let v): return v; case .unavailable: return nil
        case .failed(let code): RustRuntimeBridge.recordFallback(code: code); return nil }
    }

    // ExecutorHost + Async
    static func submitJobResult(key: String, payload: Data, deadlineMs: UInt64?, nowMs: UInt64) -> RustBridgeResult<RuntimeJobReceipt> { run { try $0.hostSubmit(key: key, payload: payload, deadlineMs: deadlineMs, nowMs: nowMs) } }
    static func claimNextJobResult(nowMs: UInt64) -> RustBridgeResult<RuntimeClaim?> { run { try $0.hostClaimNext(nowMs: nowMs) } }
    static func completeJobResult(key: String, success: Bool, output: Data, error: String) -> RustBridgeResult<RuntimeJobReceipt> { run { try $0.hostComplete(key: key, success: success, output: output, error: error) } }
    static func cancelJobResult(key: String) -> RustBridgeResult<Bool> { run { try $0.hostCancel(key: key) } }
    static func expireJobsResult(nowMs: UInt64) -> RustBridgeResult<UInt64> { run { try $0.hostExpire(nowMs: nowMs) } }
    static func getJobResult(key: String) -> RustBridgeResult<RuntimeJobReceipt?> { run { try $0.hostGet(key: key) } }
    static func pendingJobKeysResult() -> RustBridgeResult<[String]> { run { try $0.hostPendingKeys() } }
    static func startAsyncResult(workers: UInt32, nowMs: UInt64, handler: @escaping (String, Data, UInt32) throws -> Data) -> RustBridgeResult<UInt64> { run { try $0.asyncStart(workers: workers, nowMs: nowMs, executor: RustRuntimeJobExecutor(handler: handler)) } }
    static func asyncSubmitResult(key: String, payload: Data, deadlineMs: UInt64?, nowMs: UInt64) -> RustBridgeResult<RuntimeJobReceipt> { run { try $0.asyncSubmit(key: key, payload: payload, deadlineMs: deadlineMs, nowMs: nowMs) } }
    static func asyncShutdownResult() -> RustBridgeResult<UInt64> { run { try $0.asyncShutdown() } }

    // TCP + frame
    static func tcpConnectResult(addr: String) -> RustBridgeResult<String> { run { try $0.tcpConnect(addr: addr) } }
    static func tcpSendFrameResult(messageType: UInt8, payload: Data) -> RustBridgeResult<Bool> { run { try $0.tcpSendFrame(messageType: messageType, payload: payload); return true } }
    static func tcpRecvFrameResult() -> RustBridgeResult<RuntimeFrame?> { run { try $0.tcpRecvFrame() } }
    static func tcpDisconnectResult() -> RustBridgeResult<Bool> { run { try $0.tcpDisconnect(); return true } }
    static func tcpListenResult(addr: String, capacity: UInt32) -> RustBridgeResult<String> { run { try $0.tcpListen(addr: addr, capacity: capacity) } }
    static func tcpServerRecvResult(timeoutMs: UInt64) -> RustBridgeResult<RuntimeFrame?> { run { try $0.tcpServerRecv(timeoutMs: timeoutMs) } }
    static func tcpServerShutdownResult() -> RustBridgeResult<UInt64> { run { try $0.tcpServerShutdown() } }
    static func frameEncodeResult(messageType: UInt8, payload: Data) -> RustBridgeResult<Data> { run { try $0.frameEncode(messageType: messageType, payload: payload) } }
    static func frameDecodeResult(bytes: Data) -> RustBridgeResult<RuntimeFrame?> { run { try $0.frameDecode(bytes: bytes) } }

    // Audit / inbox / task / hand / gateway
    static func auditAppendResult(atMs: UInt64, actor: String, action: String, detail: String) -> RustBridgeResult<UInt64> { run { try $0.auditAppend(atMs: atMs, actor: actor, action: action, detail: detail) } }
    static func auditLenResult() -> RustBridgeResult<UInt64> { run { try $0.auditLen() } }
    static func auditVerifyResult() -> RustBridgeResult<Bool> { run { try $0.auditVerify() } }
    static func inboxOfferResult(channelId: String, messageId: String, seatId: String) -> RustBridgeResult<Bool> { run { try $0.inboxOffer(channelId: channelId, messageId: messageId, seatId: seatId) == "fresh" } }
    static func inboxLenResult() -> RustBridgeResult<UInt64> { run { try $0.inboxLen() } }
    static func taskRegisterAgentResult(agentId: String) -> RustBridgeResult<Bool> { run { try $0.taskRegisterAgent(agentId: agentId); return true } }
    static func taskStartResult(agentId: String, goal: String, projectId: String, nowS: UInt64) -> RustBridgeResult<String> { run { try $0.taskStart(agentId: agentId, goal: goal, projectId: projectId, nowS: nowS) } }
    static func taskWithdrawResult(taskId: String, reason: String?, nowS: UInt64) -> RustBridgeResult<Bool> { run { try $0.taskWithdraw(taskId: taskId, reason: reason, nowS: nowS); return true } }
    static func taskReopenResult(taskId: String, nowS: UInt64) -> RustBridgeResult<Bool> { run { try $0.taskReopen(taskId: taskId, nowS: nowS); return true } }
    static func taskIdsResult() -> RustBridgeResult<[String]> { run { try $0.taskIds() } }
    static func handIsStoppedResult() -> RustBridgeResult<Bool> { run { try $0.handIsStopped() } }
    static func handEmergencyStopResult(atMs: Int64, actor: String) -> RustBridgeResult<Bool> { run { try $0.handEmergencyStop(atMs: atMs, actor: actor); return true } }
    static func handResetStopResult(atMs: Int64, actor: String) -> RustBridgeResult<Bool> { run { try $0.handResetStop(atMs: atMs, actor: actor); return true } }
    static func handSubmitResult(atMs: Int64, commandId: String, actor: String, actionKind: String, x: UInt32, y: UInt32, text: String, targetPackage: String, passwordField: Bool, dangerous: Bool, timeoutMs: UInt64, userConfirmed: Bool, handler: @escaping (String, String) throws -> String) -> RustBridgeResult<String> {
        run { try $0.handSubmit(atMs: atMs, commandId: commandId, actor: actor, actionKind: actionKind, x: x, y: y, text: text, targetPackage: targetPackage, passwordField: passwordField, dangerous: dangerous, timeoutMs: timeoutMs, userConfirmed: userConfirmed, executor: RustRuntimeHandExecutor(handler: handler)) }
    }
    static func gatewayDecideResult(host: String) -> RustBridgeResult<String> { run { try $0.gatewayDecide(host: host) } }
    static func gatewaySetConfigResult(cnDirect: Bool, foreignNode: Bool, adBlock: Bool) -> RustBridgeResult<Bool> { run { try $0.gatewaySetConfig(cnDirect: cnDirect, foreignNode: foreignNode, adBlock: adBlock); return true } }
    static func gatewaySetUserRulesResult(rules: [RuntimeGatewayRule]) -> RustBridgeResult<Bool> { run { try $0.gatewaySetUserRules(rules: rules); return true } }
    static func statusResult() -> RustBridgeResult<RuntimeStatus> { run { try $0.status() } }

    // Legacy optional wrappers (diagnostics recorded, not silent)
    static func submitJob(key: String, payload: Data, deadlineMs: UInt64?, nowMs: UInt64) -> RuntimeJobReceipt? { opt(submitJobResult(key: key, payload: payload, deadlineMs: deadlineMs, nowMs: nowMs)) }
    static func claimNextJob(nowMs: UInt64) -> RuntimeClaim? { opt(claimNextJobResult(nowMs: nowMs)) ?? nil }
    static func completeJob(key: String, success: Bool, output: Data, error: String) -> RuntimeJobReceipt? { opt(completeJobResult(key: key, success: success, output: output, error: error)) }
    static func startAsync(workers: UInt32, nowMs: UInt64, handler: @escaping (String, Data, UInt32) throws -> Data) -> UInt64? { opt(startAsyncResult(workers: workers, nowMs: nowMs, handler: handler)) }
    static func inboxOffer(channelId: String, messageId: String, seatId: String) -> Bool? { opt(inboxOfferResult(channelId: channelId, messageId: messageId, seatId: seatId)) }
    static func gatewayDecide(host: String) -> String? { opt(gatewayDecideResult(host: host)) }
    static func handIsStopped() -> Bool? { opt(handIsStoppedResult()) }
    static func auditAppend(atMs: UInt64, actor: String, action: String, detail: String) -> UInt64? { opt(auditAppendResult(atMs: atMs, actor: actor, action: action, detail: detail)) }
    static func status() -> RuntimeStatus? { opt(statusResult()) }

    static func resetForTests() {
        _ = asyncShutdownResult()  // stop pool before dropping handle
        lock.lock(); handle = nil; rootPath = nil; startupResult = nil; lastFailureCode = nil; failureCount = 0; lock.unlock()
        taskMapWriteFailureForTests = false
        RustRuntimeBridge.resetForTests()
    }
}

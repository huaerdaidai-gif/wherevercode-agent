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

    // MARK: AsyncExecutorHost production lifecycle (round6)
    //
    // Ownership: the AsyncExecutorHost owns the task job ledger
    // (sync and async hosts are mutually exclusive in Rust).
    // `startup` opens the pool before registering hooks; a
    // working task submitted via `submitTaskJobResult` is
    // dispatched to a worker whose handler waits for the real
    // terminal outcome signalled by `completeTaskJobResult`
    // from the LocalTaskStore lifecycle — the worker settles
    // the job exactly once with that outcome. Recovery: jobs
    // left Running by a crash are re-queued by Rust on open
    // (`asyncRecoveredRunning`) and dispatched again; startup
    // reconciliation replays persisted terminal rows so their
    // outcome is signalled even if no new transition occurs.
    // Shutdown: `shutdownAsync` cancels pending jobs first
    // (recorded Cancelled), then wakes handlers, then joins
    // the pool — a graceful shutdown never hangs and never
    // records a working job as completed/failed.
    private static let asyncCondition = NSCondition()
    private static var asyncOutcomes: [String: (state: String, output: Data, error: String)] = [:]
    private static var asyncJobKeys: Set<String> = []
    private static var asyncShutdownRequested = false
    private(set) static var asyncRecoveredRunning: UInt64 = 0
    private(set) static var asyncRunning = false

    private struct AsyncJobFailure: Error {}

    /// Worker handler: parse a first-seen terminal payload and
    /// settle immediately; otherwise wait for the terminal
    /// signal (or shutdown, which the caller pre-cancelled).
    private static func asyncJobHandler(key: String, payload: Data,
                                        attempt: UInt32) throws -> Data {
        let fields = jobOutcomeFields(String(decoding: payload, as: UTF8.self))
        if ["completed", "failed", "cancelled"].contains(fields.state) {
            switch fields.state {
            case "completed": return fields.output
            default: throw AsyncJobFailure()
            }
        }
        asyncCondition.lock()
        while asyncOutcomes[key] == nil && !asyncShutdownRequested {
            asyncCondition.wait()
        }
        let outcome = asyncOutcomes.removeValue(forKey: key)
        asyncCondition.unlock()
        guard let outcome, outcome.state == "completed" else {
            throw AsyncJobFailure()
        }
        return outcome.output
    }

    private static func signalAsyncOutcome(key: String, state: String,
                                           output: Data, error: String) {
        asyncCondition.lock()
        asyncOutcomes[key] = (state, output, error)
        asyncCondition.broadcast()
        asyncCondition.unlock()
    }

    /// Graceful pool shutdown: cancel pending (recorded
    /// Cancelled), wake handlers, join. Safe when not started.
    @discardableResult
    static func shutdownAsync() -> RustBridgeResult<UInt64> {
        asyncCondition.lock()
        let keys = Array(asyncJobKeys)
        asyncCondition.unlock()
        for key in keys { _ = cancelJobResult(key: key) }
        asyncCondition.lock()
        asyncShutdownRequested = true
        asyncCondition.broadcast()
        asyncCondition.unlock()
        let result = run { try $0.asyncShutdown() }
        asyncCondition.lock()
        asyncJobKeys.removeAll(); asyncOutcomes.removeAll()
        asyncShutdownRequested = false; asyncRunning = false
        asyncCondition.unlock()
        return result
    }

    /// Production job entry: submit the working task's real
    /// payload to the AsyncExecutorHost pool. A duplicate
    /// submit of a finished job fails closed instead of
    /// resurrecting it.
    static func submitTaskJobResult(key: String, payload: Data) -> RustBridgeResult<Bool> {
        // Idempotent replay (startup reconciliation): a job the
        // ledger already holds unfinished is not submitted twice,
        // so recovery never duplicates execution.
        switch getJobResult(key: key) {
        case .rust(let existing):
            if let existing {
                if existing.state == "finished" {
                    return .failed(code: jobOutcomeConflictCode)
                }
                asyncCondition.lock(); asyncJobKeys.insert(key); asyncCondition.unlock()
                return .rust(true)
            }
        case .unavailable: return .unavailable
        case .failed(let code): return .failed(code: code)
        }
        switch asyncSubmitResult(key: key, payload: payload, deadlineMs: nil, nowMs: nowMs()) {
        case .rust(let receipt):
            if receipt.state == "finished" {
                return .failed(code: jobOutcomeConflictCode)
            }
            asyncCondition.lock(); asyncJobKeys.insert(key); asyncCondition.unlock()
            return .rust(true)
        case .unavailable: return .unavailable
        case .failed(let code): return .failed(code: code)
        }
    }

    /// Settle a task job with its real terminal outcome:
    /// completed -> worker returns output, failed -> worker
    /// throws, cancelled -> host cancel (outcome `cancelled`,
    /// never success). Repeating the same terminal state is an
    /// idempotent no-op; a different outcome for a finished job
    /// fails closed. A first-seen terminal task is submitted
    /// first (its payload settles in the worker) so the outcome
    /// is recorded exactly once. Waits bounded for the worker
    /// to record the outcome; on timeout the signal stays
    /// queued for the worker and the caller records fallback.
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
            } else {
                switch submitTaskJobResult(key: key, payload: payload) {
                case .rust: break
                case .unavailable: return .unavailable
                case .failed(let code): return .failed(code: code)
                }
            }
        case .unavailable: return .unavailable
        case .failed(let code): return .failed(code: code)
        }
        if state == "cancelled" {
            switch cancelJobResult(key: key) {
            case .rust, .unavailable: break
            case .failed(let code): return .failed(code: code)
            }
        }
        signalAsyncOutcome(key: key, state: state, output: output,
                           error: error.isEmpty ? "task failed" : error)
        for _ in 0..<400 {
            if case .rust(let receipt) = getJobResult(key: key),
               let receipt, receipt.state == "finished" {
                asyncCondition.lock()
                asyncJobKeys.remove(key)
                asyncOutcomes.removeValue(forKey: key)
                asyncCondition.unlock()
                return receipt.outcomeKind == state
                    ? .rust(true)
                    : .failed(code: jobOutcomeConflictCode)
            }
            Thread.sleep(forTimeInterval: 0.005)
        }
        return .failed(code: failureCode)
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

    /// Startup reconciliation (round7/9 verdicts): replay the
    /// persisted task-map `pendingWithdraw`/`pendingReopen`
    /// entries, then the
    /// caller's persisted local tasks (production:
    /// `LocalTaskStore.reconcilePersistedTasksToRust`, injected
    /// by `RustCoreWiring.startupProbe`). A crash after the
    /// SQLite terminal transition but before `jobComplete`
    /// therefore settles the recovered Running job on next
    /// launch instead of leaving its worker waiting forever,
    /// and a pending withdraw is finished idempotently.
    /// Failures record the legacy fallback; SQLite stays
    /// authoritative. Must run without `lock` held: replay
    /// goes through `run`, which takes `lock`.
    private static func reconcileOnStartup(_ reconcilePersisted: () -> Void) {
        if case .loaded(let map) = loadTaskMap() {
            for localId in map.keys.sorted()
            where map[localId]?.pendingWithdraw == true
                || map[localId]?.pendingReopen == true {
                let entry = map[localId]
                let target = entry?.pendingReopen == true
                    ? (entry?.pendingReopenState ?? entry?.state ?? "queued")
                    : (entry?.state ?? "cancelled")
                if case .failed(let code) = mirrorTaskResult(
                    localId: localId, state: target,
                    agent: "ios-shell") {
                    RustRuntimeBridge.recordFallback(code: code)
                }
            }
        }
        reconcilePersisted()
    }

    @discardableResult
    static func startup(root: String? = defaultRoot(), capacity: UInt32 = 1_024,
                        nowMs: UInt64 = UInt64(Date().timeIntervalSince1970 * 1_000),
                        reconcilePersisted: () -> Void = {}) -> RustRuntimeStartup {
        lock.lock()
        if let existing = startupResult, case .rust = existing {
            lock.unlock()
            reconcileOnStartup(reconcilePersisted)
            return existing
        }
        do {
            guard let root, !root.isEmpty else { throw NSError(domain: failureCode, code: 1) }
            let runtime = try RuntimeHandle.open(rootPath: root, capacity: capacity)
            rootPath = root
            _ = try runtime.auditAppend(atMs: nowMs, actor: "ios-shell", action: "runtime_boot", detail: "whole-block open")
            let status = try runtime.status()
            handle = runtime
            // AsyncExecutorHost takes ledger ownership before any
            // hook can submit; recovered Running jobs dispatch
            // to handlers that wait for their terminal signal.
            asyncRecoveredRunning = try runtime.asyncStart(
                workers: 4, nowMs: nowMs,
                executor: RustRuntimeJobExecutor(handler: asyncJobHandler))
            asyncRunning = true
            registerBridgeHooks()
            let result = RustRuntimeStartup.rust(status: "audit=\(status.auditLen) inbox=\(status.inboxLen) tasks=\(status.taskCount) pending=\(status.hostPending)")
            startupResult = result
            lock.unlock()
            // Workers are enabled and recovered Running jobs are
            // dispatched; reconciliation signals their terminal
            // outcomes from persisted rows (see above).
            reconcileOnStartup(reconcilePersisted)
            return result
        } catch {
            handle = nil; failureCount += 1; lastFailureCode = failureCode
            let result = RustRuntimeStartup.legacyFallback(code: failureCode)
            startupResult = result  // not sticky: next startup() retries
            lock.unlock()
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
    // so retrying after a commit-save failure is safe. A
    // terminal-to-active reopen likewise persists pendingReopen
    // (+ target state) before the Rust mutation; reconciliation
    // queries the Rust task state, reopens only if still
    // terminal, and otherwise just commits/clears the intent,
    // so a crash after a successful reopen never reopens twice.
    private static let taskMapLock = NSLock()
    static let taskMapFailureCode = "RUST_TASK_MAP_IO_FAILED"
    /// Test-only fault injection for the save-failure path;
    /// cleared by resetForTests.
    static var taskMapWriteFailureForTests = false
    /// Test-only: fail the Nth subsequent save (1-based), letting
    /// earlier saves land — models a crash/failure after the
    /// pendingReopen intent save but at the final commit.
    static var taskMapSaveFailureCountdownForTests: Int?
    private struct TaskMapEntry: Codable {
        var rustId: String
        var state: String
        var pendingWithdraw: Bool?
        var pendingReopen: Bool? = nil
        var pendingReopenState: String? = nil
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
        if let countdown = taskMapSaveFailureCountdownForTests {
            if countdown <= 1 {
                taskMapSaveFailureCountdownForTests = nil
                return .failed(code: taskMapFailureCode)
            }
            taskMapSaveFailureCountdownForTests = countdown - 1
        }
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
            } else if entry.pendingReopen == true {
                // A previous reopen did not commit: reconcile
                // against the Rust task state before anything
                // else. Still terminal -> reopen now; already
                // active -> the reopen landed pre-crash, commit
                // without reopening a second time.
                guard let target = entry.pendingReopenState,
                      !target.isEmpty, !isTerminalState(target) else {
                    return .failed(code: taskMapFailureCode)
                }
                switch taskStateResult(taskId: entry.rustId) {
                case .rust(let rustState):
                    switch rustState {
                    case "approved", "done", "cancelled":
                        switch taskReopenResult(taskId: entry.rustId, nowS: nowS) {
                        case .rust: break
                        case .unavailable: return .unavailable
                        case .failed(let code): return .failed(code: code)
                        }
                    case "queued", "claimed", "reviewing", "needs_decision":
                        break  // already reopened; do not reopen again
                    default:
                        return .failed(code: taskMapFailureCode)
                    }
                case .unavailable: return .unavailable
                case .failed(let code): return .failed(code: code)
                }
                entry.state = target
                entry.pendingReopen = nil; entry.pendingReopenState = nil
                map[localId] = entry
                if target == state {
                    return saveTaskMap(map)  // commit; failure keeps pending on disk
                }
                // Fall through with the reopen settled; the
                // transition below re-saves before mutating Rust.
            } else if entry.state == state {
                return .rust(true)  // repeat transition: no-op
            }
            let wasTerminal = isTerminalState(entry.state)
            if terminal {
                // Persist pending first: if withdraw fails, the
                // next mirror retries it instead of no-op success.
                entry.state = state; entry.pendingWithdraw = true
                entry.pendingReopen = nil; entry.pendingReopenState = nil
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
                // Persist the reopen intent before the Rust
                // mutation: a crash/final-save failure after a
                // successful reopen leaves pendingReopen on disk
                // for startup/next-mirror reconciliation instead
                // of a stale terminal entry that would reopen an
                // already-queued task and fail forever.
                entry.pendingReopen = true; entry.pendingReopenState = state
                map[localId] = entry
                if case .failed(let code) = saveTaskMap(map) { return .failed(code: code) }
                switch taskReopenResult(taskId: entry.rustId, nowS: nowS) {
                case .rust: break
                case .unavailable: return .unavailable
                case .failed(let code): return .failed(code: code)
                }
            }
            entry.state = state; entry.pendingWithdraw = nil
            entry.pendingReopen = nil; entry.pendingReopenState = nil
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
                // Connect-only reachability: a generic probe must
                // not inject an application payload into an
                // arbitrary service. Connect, disconnect, report;
                // failure returns .failed so LoopbackProbe
                // records the fallback and its legacy NWConnection
                // path decides (same semantics as legacy).
                switch tcpConnectResult(addr: addr) {
                case .rust:
                    _ = tcpDisconnectResult()
                    return .rust(true)
                case .unavailable: return .unavailable
                case .failed(let code): return .failed(code: code)
                }
            },
            handSubmit: { commandId, kind, x, y, text, target,
                          password, dangerous, confirmed in
                // Approved Hand commands execute through the Rust
                // persistent Hand gate; the shell executor only
                // acknowledges the approved descriptor (the tool
                // itself runs in the legacy executor after the
                // gate allows it).
                handSubmitResult(
                    atMs: Int64(Date().timeIntervalSince1970 * 1_000),
                    commandId: commandId, actor: "ios-shell",
                    actionKind: kind, x: x, y: y, text: text,
                    targetPackage: target, passwordField: password,
                    dangerous: dangerous, timeoutMs: 30_000,
                    userConfirmed: confirmed,
                    handler: { action, _ in "approved:\(action)" })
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
    /// Ledger is AsyncExecutorHost-owned (round6): submit goes
    /// to the pool, completion signals the worker, and there is
    /// no synchronous claim — workers claim by dispatch.
    static func submitJobResult(key: String, payload: Data, deadlineMs: UInt64?, nowMs: UInt64) -> RustBridgeResult<RuntimeJobReceipt> {
        let result = asyncSubmitResult(key: key, payload: payload, deadlineMs: deadlineMs, nowMs: nowMs)
        if case .rust = result {
            asyncCondition.lock(); asyncJobKeys.insert(key); asyncCondition.unlock()
        }
        return result
    }
    static func claimNextJobResult(nowMs: UInt64) -> RustBridgeResult<RuntimeClaim?> {
        // Async-owned ledger: dispatch claims jobs; a sync claim
        // would double-settle. Explicit failure, never fake nil.
        isRustActive ? .failed(code: failureCode) : .unavailable
    }
    static func completeJobResult(key: String, success: Bool, output: Data, error: String) -> RustBridgeResult<RuntimeJobReceipt> {
        switch completeTaskJobResult(key: key,
                                     state: success ? "completed" : "failed",
                                     output: output, error: error,
                                     payload: Data()) {
        case .rust:
            switch getJobResult(key: key) {
            case .rust(let receipt):
                if let receipt { return .rust(receipt) }
                return .failed(code: failureCode)
            case .unavailable: return .unavailable
            case .failed(let code): return .failed(code: code)
            }
        case .unavailable: return .unavailable
        case .failed(let code): return .failed(code: code)
        }
    }
    static func cancelJobResult(key: String) -> RustBridgeResult<Bool> { run { try $0.hostCancel(key: key) } }
    static func expireJobsResult(nowMs: UInt64) -> RustBridgeResult<UInt64> { run { try $0.hostExpire(nowMs: nowMs) } }
    static func getJobResult(key: String) -> RustBridgeResult<RuntimeJobReceipt?> { run { try $0.hostGet(key: key) } }
    static func pendingJobKeysResult() -> RustBridgeResult<[String]> { run { try $0.hostPendingKeys() } }
    static func startAsyncResult(workers: UInt32, nowMs: UInt64, handler: @escaping (String, Data, UInt32) throws -> Data) -> RustBridgeResult<UInt64> { run { try $0.asyncStart(workers: workers, nowMs: nowMs, executor: RustRuntimeJobExecutor(handler: handler)) } }
    static func asyncSubmitResult(key: String, payload: Data, deadlineMs: UInt64?, nowMs: UInt64) -> RustBridgeResult<RuntimeJobReceipt> { run { try $0.asyncSubmit(key: key, payload: payload, deadlineMs: deadlineMs, nowMs: nowMs) } }
    static func asyncShutdownResult() -> RustBridgeResult<UInt64> { shutdownAsync() }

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
    static func taskStateResult(taskId: String) -> RustBridgeResult<String?> { run { try $0.taskState(taskId: taskId) } }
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
        _ = shutdownAsync()  // cancel pending, wake, join pool
        lock.lock(); handle = nil; rootPath = nil; startupResult = nil; lastFailureCode = nil; failureCount = 0; lock.unlock()
        taskMapWriteFailureForTests = false
        taskMapSaveFailureCountdownForTests = nil
        RustRuntimeBridge.resetForTests()
    }
}

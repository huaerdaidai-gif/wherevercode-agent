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
    private(set) static var startupResult: RustRuntimeStartup?
    private(set) static var lastFailureCode: String?
    private(set) static var failureCount = 0

    static func defaultRoot() -> String {
        let base = FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask).first
            ?? FileManager.default.temporaryDirectory
        return base.appendingPathComponent("rust-runtime").path
    }

    @discardableResult
    static func startup(root: String = defaultRoot(), capacity: UInt32 = 1_024,
                        nowMs: UInt64 = UInt64(Date().timeIntervalSince1970 * 1_000)) -> RustRuntimeStartup {
        lock.lock(); defer { lock.unlock() }
        if let existing = startupResult, case .rust = existing { return existing }
        do {
            let runtime = try RuntimeHandle.open(rootPath: root, capacity: capacity)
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

    private static func registerBridgeHooks() {
        RustRuntimeBridge.inboxOfferHook = { c, m, s in inboxOfferResult(channelId: c, messageId: m, seatId: s) }
        RustRuntimeBridge.auditAppendHook = { entry in
            auditAppendResult(atMs: UInt64(Date().timeIntervalSince1970 * 1_000), actor: "ios-shell", action: "approval_audit", detail: entry)
        }
        RustRuntimeBridge.handIsStoppedHook = { handIsStoppedResult() }
        RustRuntimeBridge.taskMirrorHook = { taskId, state, agent in
            // Register agent + start/withdraw mirror; duplicate or
            // unknown transitions surface as .failed for diagnostics.
            switch taskRegisterAgentResult(agentId: agent) {
            case .failed(let code): return .failed(code: code)
            case .unavailable: return .unavailable
            case .rust:
                if state == "queued" || state == "working" {
                    switch taskStartResult(agentId: agent, goal: taskId, projectId: "", nowS: UInt64(Date().timeIntervalSince1970)) {
                    case .rust: return .rust(true)
                    case .unavailable: return .unavailable
                    case .failed(let code): return .failed(code: code)
                    }
                }
                return .rust(true)
            }
        }
        RustRuntimeBridge.gatewayDecideHook = { host in gatewayDecideResult(host: host) }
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
        lock.lock(); handle = nil; startupResult = nil; lastFailureCode = nil; failureCount = 0; lock.unlock()
        RustRuntimeBridge.resetForTests()
    }
}

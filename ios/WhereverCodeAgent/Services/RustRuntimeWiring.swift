// WhereverCode Agent — iOS production wiring for the Rust runtime
// whole block (`wc-runtime` via `wc-bindings` `RuntimeHandle`):
// ExecutorHost claim/complete, AsyncExecutorHost worker pool, TCP
// frame transport, frame stream codec, and the persistent audit /
// task / hand / gateway / channel-inbox blocks, all rooted in the
// app sandbox.
//
// Legacy fallback contract: if the Rust runtime cannot open (corrupt
// or diverged persistence, IO failure), `startup()` reports
// `.legacyFallback` with a fixed code and every wrapper returns nil /
// false so callers keep using the existing Swift paths. Nothing here
// silently mimics a Rust result.
//
// SPDX-License-Identifier: Apache-2.0

import Foundation

enum RustRuntimeStartup: Equatable {
    case rust(status: String)
    case legacyFallback(code: String)
}

/// Shell executor handed to the Rust async worker pool. Jobs run on
/// Rust worker threads; the handler must be thread-safe.
final class RustRuntimeJobExecutor: RuntimeJobExecutor {
    private let handler: (String, Data, UInt32) throws -> Data
    init(handler: @escaping (String, Data, UInt32) throws -> Data) {
        self.handler = handler
    }
    func execute(key: String, payload: Data, attempt: UInt32) throws -> Data {
        try handler(key, payload, attempt)
    }
}

/// Shell executor for persisted hand commands (gate in Rust, device
/// action in Swift).
final class RustRuntimeHandExecutor: RuntimeHandExecutor {
    private let handler: (String, String) throws -> String
    init(handler: @escaping (String, String) throws -> String) {
        self.handler = handler
    }
    func execute(action: String, targetPackage: String) throws -> String {
        try handler(action, targetPackage)
    }
}

enum RustRuntimeWiring {
    static let failureCode = "RUST_RUNTIME_UNAVAILABLE"
    private static let lock = NSLock()
    private static var handle: RuntimeHandle?
    private(set) static var startupResult: RustRuntimeStartup?

    /// Sandbox root for every persistent runtime block.
    static func defaultRoot() -> String {
        let base = FileManager.default.urls(
            for: .applicationSupportDirectory, in: .userDomainMask
        ).first ?? FileManager.default.temporaryDirectory
        return base.appendingPathComponent("rust-runtime").path
    }

    /// Production entry, called from the launch gate after the core
    /// smoke passes. Opens the whole runtime, appends a boot audit
    /// entry, and records the outcome; failure keeps the legacy
    /// Swift paths armed instead of blocking launch.
    @discardableResult
    static func startup(
        root: String = defaultRoot(),
        capacity: UInt32 = 1_024,
        nowMs: UInt64 = UInt64(Date().timeIntervalSince1970 * 1_000)
    ) -> RustRuntimeStartup {
        lock.lock()
        defer { lock.unlock() }
        if let existing = startupResult { return existing }
        do {
            let runtime = try RuntimeHandle.open(
                rootPath: root, capacity: capacity)
            _ = try runtime.auditAppend(
                atMs: nowMs, actor: "ios-shell", action: "runtime_boot",
                detail: "whole-block open")
            let status = try runtime.status()
            handle = runtime
            let result = RustRuntimeStartup.rust(
                status: "audit=\(status.auditLen) inbox=\(status.inboxLen) "
                    + "tasks=\(status.taskCount) pending=\(status.hostPending)")
            startupResult = result
            return result
        } catch {
            handle = nil
            let result = RustRuntimeStartup.legacyFallback(code: failureCode)
            startupResult = result
            return result
        }
    }

    static var isRustActive: Bool {
        lock.lock()
        defer { lock.unlock() }
        return handle != nil
    }

    private static func withHandle<T>(
        _ body: (RuntimeHandle) throws -> T
    ) -> T? {
        lock.lock()
        let runtime = handle
        lock.unlock()
        guard let runtime else { return nil }
        return try? body(runtime)
    }

    // MARK: ExecutorHost (claim/complete; Swift executes)

    static func submitJob(
        key: String, payload: Data, deadlineMs: UInt64?, nowMs: UInt64
    ) -> RuntimeJobReceipt? {
        withHandle {
            try $0.hostSubmit(
                key: key, payload: payload, deadlineMs: deadlineMs,
                nowMs: nowMs)
        }
    }

    static func claimNextJob(nowMs: UInt64) -> RuntimeClaim? {
        withHandle { try $0.hostClaimNext(nowMs: nowMs) } ?? nil
    }

    static func completeJob(
        key: String, success: Bool, output: Data, error: String
    ) -> RuntimeJobReceipt? {
        withHandle {
            try $0.hostComplete(
                key: key, success: success, output: output, error: error)
        }
    }

    // MARK: AsyncExecutorHost

    static func startAsync(
        workers: UInt32, nowMs: UInt64,
        handler: @escaping (String, Data, UInt32) throws -> Data
    ) -> UInt64? {
        withHandle {
            try $0.asyncStart(
                workers: workers, nowMs: nowMs,
                executor: RustRuntimeJobExecutor(handler: handler))
        }
    }

    // MARK: Persistent channel inbox (restart-proof dedup)

    /// `true` fresh, `false` duplicate, `nil` legacy fallback.
    static func inboxOffer(
        channelId: String, messageId: String, seatId: String
    ) -> Bool? {
        withHandle {
            try $0.inboxOffer(
                channelId: channelId, messageId: messageId, seatId: seatId)
                == "fresh"
        }
    }

    // MARK: Persistent gateway / hand / audit

    static func gatewayDecide(host: String) -> String? {
        withHandle { try $0.gatewayDecide(host: host) }
    }

    static func handIsStopped() -> Bool? {
        withHandle { try $0.handIsStopped() }
    }

    static func auditAppend(
        atMs: UInt64, actor: String, action: String, detail: String
    ) -> UInt64? {
        withHandle {
            try $0.auditAppend(
                atMs: atMs, actor: actor, action: action, detail: detail)
        }
    }

    static func status() -> RuntimeStatus? {
        withHandle { try $0.status() }
    }

    /// Test hook: drop the shared handle so a fresh root can open.
    static func resetForTests() {
        lock.lock()
        defer { lock.unlock() }
        handle = nil
        startupResult = nil
    }
}

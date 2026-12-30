// WhereverCode Agent — iOS shell wiring for the Rust core.
//
// The Rust FFI surface is `wc-bindings` (UniFFI): Swift module
// `WhereverCodeBindings`, exported type `CoreHandle` covering the
// channel/task contract that is exposed to shells today
// (health check, queued task snapshot, task transition validation,
// terminal-state and state-name round trips). `wc-channel` itself is
// not exposed across the boundary yet (see
// rust/crates/wc-bindings/README.md surface matrix), so this layer
// deliberately calls only the exported `CoreHandle` surface and does
// not invent a channel API.
//
// Link status at the time of writing: the main app target does NOT
// yet link `WhereverCodeBindings.xcframework` nor compile the
// generated Swift bindings (project.pbxproj contains no
// WhereverCodeBindings reference; the linked XCFramework is
// Shoes.xcframework). The real call sequence below is therefore
// compiled only when the generated module is present
// (`canImport(WhereverCodeBindings)`); until CI links the
// XCFramework plus generated sources into the app target, `smoke()`
// fails closed with `RUST_CORE_NOT_LINKED` instead of pretending the
// Rust core loaded. There is no silent Swift fallback that mimics
// Rust results.
//
// SPDX-License-Identifier: Apache-2.0

import Foundation

#if canImport(WhereverCodeBindings)
import WhereverCodeBindings
#endif

/// Outcome of probing the Rust core from the iOS shell. Mirrors the
/// Android `RustCoreSmokeResult` contract: `.failed` means the Rust
/// core is unavailable and the caller must surface the code/message
/// and refuse Rust-core-backed work.
enum RustCoreSmokeResult: Equatable {
    case ok(health: String)
    case failed(code: String, message: String)
}

enum RustCoreWiringError: Error, Equatable {
    /// The generated `WhereverCodeBindings` module is not linked
    /// into this target yet.
    case notLinked
    /// A smoke invariant did not hold (message is a fixed local
    /// string, never untrusted input echoed back).
    case invariant(String)
}

enum RustCoreWiring {
    /// Whether the generated UniFFI Swift module is compiled into
    /// this target. `false` until the XCFramework + generated
    /// sources are linked into the app target.
    static var isLinked: Bool {
        #if canImport(WhereverCodeBindings)
        return true
        #else
        return false
        #endif
    }

    /// Construct, use, and close one `CoreHandle`, mapping every
    /// failure mode to an explicit `.failed` result:
    ///
    /// - module not linked -> `RUST_CORE_NOT_LINKED`
    /// - any binding/smoke failure -> `RUST_CORE_SMOKE_FAILED`
    ///
    /// `probe` is injectable so unit tests can pin the error surface
    /// without the native library (on-device loading is NOT_RUN).
    static func smoke(
        probe: () throws -> String = runSmoke
    ) -> RustCoreSmokeResult {
        do {
            return .ok(health: try probe())
        } catch RustCoreWiringError.notLinked {
            return .failed(
                code: "RUST_CORE_NOT_LINKED",
                message: "WhereverCodeBindings module is not linked "
                    + "into the iOS app target yet")
        } catch {
            return .failed(
                code: "RUST_CORE_SMOKE_FAILED",
                message: "Rust core smoke check failed")
        }
    }

    /// The real call sequence. Mirrors the contract example in
    /// `rust/crates/wc-bindings/examples/shell/ios/CoreHandleSmoke.swift`
    /// and extends it with the task transition validation surface.
    /// Nothing is swallowed here; `smoke()` owns the error surface.
    /// Throwing calls are evaluated with `try` into locals first,
    /// because `precondition` takes a non-throwing autoclosure.
    static func runSmoke() throws -> String {
        #if canImport(WhereverCodeBindings)
        let handle = try CoreHandle()
        let handleId = try handle.handleId()
        guard handleId != 0 else {
            throw RustCoreWiringError.invariant("handle id must be non-zero")
        }
        let initialState = try handle.state()
        guard initialState == .active else {
            throw RustCoreWiringError.invariant("new handle must be active")
        }
        let health = try handle.healthCheck()
        guard health.contains("wc-bindings") else {
            throw RustCoreWiringError.invariant("unexpected health string")
        }
        // Task surface: fresh queued snapshot, creation transition
        // validation, terminal check, and state-name round trip.
        let queued = try handle.queuedTask(kind: .work)
        guard queued.state == .queued else {
            throw RustCoreWiringError.invariant("fresh task must be queued")
        }
        let created = try handle.validateTaskTransition(
            kind: .work, from: nil, action: "start_task")
        guard created == .queued else {
            throw RustCoreWiringError.invariant(
                "start_task must land in queued")
        }
        let doneIsTerminal = try handle.isTerminalTaskState(state: .done)
        guard doneIsTerminal else {
            throw RustCoreWiringError.invariant("done must be terminal")
        }
        let queuedName = try handle.taskStateName(state: .queued)
        let parsed = try handle.parseTaskState(name: queuedName)
        guard parsed == .queued else {
            throw RustCoreWiringError.invariant(
                "state name round trip must be stable")
        }
        // Explicit close on the successful path: a close failure
        // throws to the caller instead of being swallowed. If an
        // earlier call throws, dropping the generated object without
        // close is safe.
        try handle.close()
        return health
        #else
        throw RustCoreWiringError.notLinked
        #endif
    }
}

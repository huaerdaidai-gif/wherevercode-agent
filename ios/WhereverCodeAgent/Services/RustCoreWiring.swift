// WhereverCode Agent — iOS shell wiring for the Rust core.
//
// The Rust FFI surface is `wc-bindings` (UniFFI). The generated
// Swift bindings (`ios/Generated/WhereverCodeBindings.swift`, built
// by CI from `rust/crates/wc-bindings`, never committed) are compiled
// into this app target, so the generated types (`CoreHandle`,
// `ChannelMentionVerdict`, ...) live in the app module — the same
// pattern as `rust/WhereverCodeWorker/WcBindingsSmoke`. The static
// library inside `ios/Frameworks/WhereverCodeBindings.xcframework`
// (also CI-built, never committed) provides the FFI symbols and is
// linked in the Frameworks phase next to Shoes.xcframework.
//
// There is no silent Swift fallback that mimics Rust results: if the
// Rust core smoke fails at launch, `WhereverCodeAgentApp` refuses to
// arm the seat uplink / web seats (fail-closed) and surfaces the
// fixed error code in `AppState.rustCoreStatus`, which the launch
// banner in `WhereverCodeAgentApp` and the connection-status
// section in `SettingsView` render visibly (see
// `RustCoreStatusDisplay`).
//
// SPDX-License-Identifier: Apache-2.0

import Foundation

/// Outcome of probing the Rust core from the iOS shell. Mirrors the
/// Android `RustCoreSmokeResult` contract: `.failed` means the Rust
/// core is unavailable and the caller must surface the code/message
/// and refuse Rust-core-backed work.
enum RustCoreSmokeResult: Equatable {
    case ok(health: String)
    case failed(code: String, message: String)
}

enum RustCoreWiringError: Error, Equatable {
    /// A smoke invariant did not hold (message is a fixed local
    /// string, never untrusted input echoed back).
    case invariant(String)
}

enum RustCoreWiring {
    /// Construct, use, and close one `CoreHandle`, mapping every
    /// failure mode to an explicit `.failed` result. `probe` is
    /// injectable so unit tests can pin the error surface; the
    /// default probe runs the real FFI sequence.
    static func smoke(
        probe: () throws -> String = runSmoke
    ) -> RustCoreSmokeResult {
        do {
            return .ok(health: try probe())
        } catch {
            return .failed(
                code: RustCoreStatusDisplay.failureCode,
                message: "Rust core smoke check failed")
        }
    }

    /// Launch gate used by `WhereverCodeAgentApp`: returns the
    /// smoke result; the caller must not arm seat/channel work on
    /// `.failed`.
    static func startupProbe(
        probe: () throws -> String = runSmoke,
        runtimeStartup: () -> RustRuntimeStartup = {
            // Production startup reconciliation: replay persisted
            // SQLite task rows into the Rust ledger on launch.
            RustRuntimeWiring.startup(reconcilePersisted: {
                LocalData.shared.tasks.reconcilePersistedTasksToRust()
            })
        }
    ) -> RustCoreSmokeResult {
        let result = smoke(probe: probe)
        if case .ok = result {
            // Whole runtime block opens behind the core gate;
            // hooks register only inside a successful runtime
            // startup, failure keeps legacy Swift paths (see
            // RustRuntimeWiring) and never blocks launch. A
            // failed runtime startup is not cached, so the next
            // launch/seat startup retries this chain.
            _ = runtimeStartup()
        }
        return result
    }

    /// The real call sequence: task surface plus channel surface
    /// (mention verdict, dedup idempotency, sequence ordering),
    /// all delegated to `wc-task-core` / `wc-channel` in Rust.
    /// Nothing is swallowed here; `smoke()` owns the error surface.
    /// Throwing calls are evaluated with `try` into locals first,
    /// because `precondition`-style guards take non-throwing
    /// autoclosures.
    static func runSmoke() throws -> String {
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
        // Channel surface: mention verdict names the seat, the same
        // delivery is fresh once then duplicate, and per-channel
        // sequence numbers must strictly increase.
        let verdict = try handle.channelMentionVerdict(
            channelId: "smoke-channel",
            messageId: "smoke-message",
            fromSeat: "muse",
            targets: ["muse4"],
            sentAtMs: 1_700_000_000_000,
            seatId: "muse4")
        guard verdict.mentionsSeat else {
            throw RustCoreWiringError.invariant(
                "mention must name the queried seat")
        }
        guard verdict.dedupKey == "smoke-channel:smoke-message:muse4"
        else {
            throw RustCoreWiringError.invariant("unexpected dedup key")
        }
        let firstOffer = try handle.channelDedupOffer(
            channelId: "smoke-channel",
            messageId: "smoke-message",
            seatId: "muse4")
        guard firstOffer == .fresh else {
            throw RustCoreWiringError.invariant(
                "first dedup offer must be fresh")
        }
        let secondOffer = try handle.channelDedupOffer(
            channelId: "smoke-channel",
            messageId: "smoke-message",
            seatId: "muse4")
        guard secondOffer == .duplicate else {
            throw RustCoreWiringError.invariant(
                "second dedup offer must be duplicate")
        }
        let lastSeq = try handle.channelSequenceObserve(
            channelId: "smoke-channel", seq: 1)
        guard lastSeq == 1 else {
            throw RustCoreWiringError.invariant(
                "sequence observe must return last accepted")
        }
        // Explicit close on the successful path: a close failure
        // throws to the caller instead of being swallowed. If an
        // earlier call throws, dropping the generated object without
        // close is safe.
        try handle.close()
        return health
    }
}

/// How `AppState.rustCoreStatus` is presented to the user. The
/// launch gate writes either the health string or the fixed
/// failure code into that status; this helper is the single
/// place deciding what counts as a failure and what the visible
/// banner says, so the launch UI and the settings diagnostics
/// row cannot drift apart. Pure value logic, unit-tested in
/// `RustCoreWiringTests`.
enum RustCoreStatusDisplay {
    /// Fixed failure code surfaced when the Rust core smoke
    /// fails. Never carries untrusted input.
    static let failureCode = "RUST_CORE_SMOKE_FAILED"

    /// Whether a `rustCoreStatus` value is the failure code
    /// (health strings and the initial "not probed" are not).
    static func isFailure(status: String) -> Bool {
        status == failureCode
    }

    /// Visible banner text for a failed status, naming the fixed
    /// code so a screenshot or support report carries it;
    /// `nil` when there is nothing to warn about.
    static func bannerText(status: String) -> String? {
        guard isFailure(status: status) else { return nil }
        return "Rust 核心启动检查失败（\(failureCode)），席位连接未启动。"
    }
}

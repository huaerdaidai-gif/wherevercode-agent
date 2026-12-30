// Minimal iOS shell call sequence for the generated wc-bindings Swift
// bindings (module WhereverCodeBindings, from uniffi.toml).
//
// This file lives in rust-lab as the shell-side contract example. CI
// type-checks it against the generated WhereverCodeBindings module
// (swiftc -emit-module for the generated bindings, then
// swiftc -typecheck for this example); it is not linked into an app
// target and has never loaded the staticlib on a device or
// simulator: real shell link and on-device loading are NOT_RUN. To
// use it in the iOS shell, link WhereverCodeBindings.xcframework
// plus the generated Swift sources into the app target (see the
// crate README).
//
// SPDX-License-Identifier: Apache-2.0
import WhereverCodeBindings

/// Construct, use, and close one handle. Every call throws the
/// generated `BindingError`; nothing here catches it, so a closed or
/// invalid handle fails the caller closed instead of silently
/// continuing. Throwing calls are evaluated with `try` into locals
/// first, because `precondition` takes a non-throwing autoclosure.
func coreHandleSmoke() throws -> String {
    let handle = try CoreHandle()
    let handleId = try handle.handleId()
    precondition(handleId != 0, "handle id must be non-zero")
    let initialState = try handle.state()
    precondition(initialState == .active, "new handle must be active")
    let health = try handle.healthCheck()
    precondition(health.contains("wc-bindings"), "unexpected health: \(health)")
    let queued = try handle.queuedTask(kind: .work)
    precondition(queued.state == .queued, "fresh task must be queued")
    let doneIsTerminal = try handle.isTerminalTaskState(state: .done)
    precondition(doneIsTerminal, "done must be terminal")
    // Explicit close on the successful path: a close failure throws
    // BindingError.AlreadyClosed to the caller instead of being
    // swallowed. If an earlier call throws, dropping the generated
    // object without close is safe.
    try handle.close()
    return health
}

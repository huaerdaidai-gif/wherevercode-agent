// Minimal iOS app target that links the wc-bindings XCFramework and
// runs the CoreHandle smoke sequence at launch, then exits with a
// status code so CI can assert the runtime result on a simulator.
//
// The generated UniFFI Swift sources (target/bindings/swift) are
// compiled into this app target by the Xcode project, so the
// generated types (CoreHandle etc.) live in the app module and no
// `import WhereverCodeBindings` is needed here. The static library
// inside WhereverCodeBindings.xcframework provides the FFI symbols.
//
// SPDX-License-Identifier: Apache-2.0
import Foundation
import SwiftUI

@main
struct WcBindingsSmokeApp: App {
    init() {
        // First-line marker: distinguishes "launch never reached app
        // init" (no START in the console log) from a hang inside the
        // smoke sequence below (START without OK/FAIL). Flushed so the
        // marker survives a later hang killed by the CI alarm.
        print("WC_BINDINGS_SMOKE_START")
        fflush(stdout)
        do {
            let health = try coreHandleSmoke()
            print("WC_BINDINGS_SMOKE_OK \(health)")
            fflush(stdout)
            exit(0)
        } catch {
            print("WC_BINDINGS_SMOKE_FAIL \(error)")
            fflush(stdout)
            exit(1)
        }
    }

    var body: some Scene {
        WindowGroup { Text("wc-bindings smoke") }
    }
}

/// Construct, use, and close one handle. Mirrors
/// crates/wc-bindings/examples/shell/ios/CoreHandleSmoke.swift;
/// throwing calls are evaluated with `try` into locals first,
/// because `precondition` takes a non-throwing autoclosure.
func coreHandleSmoke() throws -> String {
    let handle = try CoreHandle()
    print("WC_BINDINGS_SMOKE_HANDLE_READY")
    fflush(stdout)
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
    try handle.close()
    return health
}

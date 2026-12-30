// Minimal Android shell call sequence for the generated wc-bindings
// Kotlin bindings (package com.wherevercode.bindings, from uniffi.toml).
//
// This file lives in rust-lab as the shell-side contract example. It is
// NOT compiled or run by this repository's CI and has never loaded the
// .so on a device or emulator: real shell compile/link and on-device
// loading are NOT_RUN. To use it in the Android shell, add the
// generated Kotlin sources plus the JNA dependency and place
// libwc_bindings.so under jniLibs/<abi>/ (see the crate README).
//
// SPDX-License-Identifier: Apache-2.0
package com.wherevercode.bindings.example

import com.wherevercode.bindings.BindingError
import com.wherevercode.bindings.CoreHandle
import com.wherevercode.bindings.HandleState
import com.wherevercode.bindings.TaskKind
import com.wherevercode.bindings.TaskState

/**
 * Construct, use, and close one handle. Every call can throw the
 * generated [BindingError] exception; nothing here swallows it, so a
 * closed or invalid handle fails the caller closed instead of
 * silently continuing.
 */
fun coreHandleSmoke(): String {
    val handle = CoreHandle()
    try {
        check(handle.handleId() != 0uL) { "handle id must be non-zero" }
        check(handle.state() == HandleState.ACTIVE) { "new handle must be active" }
        val health = handle.healthCheck()
        check(health.contains("wc-bindings")) { "unexpected health: $health" }
        val queued = handle.queuedTask(TaskKind.WORK)
        check(queued.state == TaskState.QUEUED) { "fresh task must be queued" }
        check(handle.isTerminalTaskState(TaskState.DONE)) { "done must be terminal" }
        return health
    } finally {
        // Explicit close invalidates the handle; a second close throws
        // BindingError.AlreadyClosed rather than being silently accepted.
        handle.close()
    }
}

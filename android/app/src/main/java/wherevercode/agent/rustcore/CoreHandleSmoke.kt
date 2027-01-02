package wherevercode.agent.rustcore

// Round-3 CI retrigger: run Android compile + unit tests at this head (no behavior change).

import com.wherevercode.bindings.BindingException
import com.wherevercode.bindings.CoreHandle
import com.wherevercode.bindings.HandleState
import com.wherevercode.bindings.TaskKind
import com.wherevercode.bindings.TaskState

/**
 * Outcome of probing the Rust core (`libwc_bindings.so`, generated UniFFI
 * Kotlin bindings in `com.wherevercode.bindings`) from the Android shell.
 *
 * Fail-closed contract: [Failed] means the Rust core is unavailable and
 * the caller must surface [Failed.code] / [Failed.message] and refuse
 * Rust-core-backed work. There is deliberately no silent fallback that
 * pretends the core loaded.
 */
sealed interface RustCoreSmokeResult {
    data class Ok(val health: String) : RustCoreSmokeResult
    data class Failed(val code: String, val message: String) : RustCoreSmokeResult
}

/**
 * Construct, use, and close one [CoreHandle], mapping every failure mode
 * to an explicit [RustCoreSmokeResult.Failed]:
 *
 * - native library missing/unloadable ([LinkageError], e.g.
 *   [UnsatisfiedLinkError] from the JNA load of `libwc_bindings.so`)
 *   -> `RUST_CORE_LOAD_FAILED`
 * - generated [BindingException] from the Rust side
 *   -> `RUST_CORE_BINDING_ERROR`
 * - any other smoke-check failure -> `RUST_CORE_SMOKE_FAILED`
 *
 * [probe] is injectable so unit tests can pin the error surface without
 * loading the native library (on-device loading is NOT_RUN in CI).
 * The probe also exercises channel dedup + runtime codec wiring (wc-bindings).
 */
fun coreHandleSmoke(
    probe: () -> String = ::runCoreHandleSmoke,
): RustCoreSmokeResult = try {
    RustCoreSmokeResult.Ok(probe())
} catch (e: LinkageError) {
    RustCoreSmokeResult.Failed(
        code = "RUST_CORE_LOAD_FAILED",
        message = "libwc_bindings.so failed to load: ${e.message ?: e.javaClass.simpleName}",
    )
} catch (e: BindingException) {
    RustCoreSmokeResult.Failed(
        code = "RUST_CORE_BINDING_ERROR",
        message = "Rust core returned a binding error: ${e.message ?: e.javaClass.simpleName}",
    )
} catch (e: Exception) {
    RustCoreSmokeResult.Failed(
        code = "RUST_CORE_SMOKE_FAILED",
        message = "Rust core smoke check failed: ${e.message ?: e.javaClass.simpleName}",
    )
}

/**
 * The real call sequence (mirrors the contract example in
 * `rust/crates/wc-bindings/examples/shell/android/CoreHandleSmoke.kt`):
 * construct, health-check, queue a task snapshot, close explicitly.
 * Nothing is swallowed here; [coreHandleSmoke] owns the error surface.
 */
fun runCoreHandleSmoke(): String {
    val handle = CoreHandle()
    try {
        check(handle.handleId() != 0uL) { "handle id must be non-zero" }
        check(handle.state() == HandleState.ACTIVE) { "new handle must be active" }
        val health = handle.healthCheck()
        check(health.contains("wc-bindings")) { "unexpected health: $health" }
        val queued = handle.queuedTask(TaskKind.WORK)
        check(queued.state == TaskState.QUEUED) { "fresh task must be queued" }
        check(handle.isTerminalTaskState(TaskState.DONE)) { "done must be terminal" }
        // Real wc-channel dedup through the Rust core: the first
        // delivery of a mention is fresh, a re-delivery is dropped.
        check(handle.offerMention("chan-smoke", "msg-smoke", "muse2")) {
            "first mention delivery must be fresh"
        }
        check(!handle.offerMention("chan-smoke", "msg-smoke", "muse2")) {
            "re-delivered mention must be a duplicate"
        }
        // Real wc-runtime WCM1 codec round-trip through the Rust core.
        val receipt = handle.mentionCodecRoundtrip(
            "chan-smoke",
            "msg-smoke",
            "muse",
            listOf("muse2"),
            1_700_000_000_000uL,
        )
        check(receipt.channelId == "chan-smoke") { "codec channel mismatch" }
        check(receipt.targets == listOf("muse2")) { "codec targets mismatch" }
        check(receipt.encodedLen > 4uL) { "codec frame too small" }
        // Whole-runtime signal frame roundtrip through the
        // production RustRuntimeRules session when initialised;
        // no verdict (uninitialised) does not fail the smoke.
        val framePayload = "frame-smoke".encodeToByteArray()
        RustRuntimeRules.frameRoundtrip(framePayload)?.let { back ->
            check(back.contentEquals(framePayload)) {
                "runtime frame roundtrip mismatch"
            }
        }
        // Explicit logical close invalidates the handle; a second one
        // throws BindingException.AlreadyClosed rather than being
        // silently accepted. (Named closeHandle in the generated
        // bindings: see build-wc-bindings.sh for the Disposable
        // close() collision this avoids.)
        handle.closeHandle()
        return health
    } finally {
        // UniFFI Disposable close(): releases the Rust handle.
        handle.close()
    }
}

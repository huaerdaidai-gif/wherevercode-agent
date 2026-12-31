package wherevercode.agent.rustcore

// CI retrigger: run android + rust jobs at one head (no behavior change).

import com.wherevercode.bindings.BindingException
import com.wherevercode.bindings.CoreHandle
import com.wherevercode.bindings.TaskKind
import com.wherevercode.bindings.TaskState

/**
 * Real task-path wiring from the Android shell into the Rust core
 * (`wc-task-core` via `wc-bindings` / [CoreHandle]).
 *
 * Platform task statuses shown in the task center are the canonical
 * `wc-task-core` wire names (`queued`, `claimed`, `reviewing`,
 * `approved`, `needs_decision`, `done`, `cancelled`). Whether a status
 * is a real core state, whether it is terminal, and whether an action
 * may advance it are decided by the Rust transition table, not by a
 * second Kotlin copy of the rules. The shell only maps the Rust
 * verdict onto its three task-center buckets.
 *
 * New and old paths coexist: statuses the core does not know (legacy
 * shell vocabulary such as `working`, `in_progress`, `blocked`,
 * `completed`, `failed`), a missing/unloadable native library, or a
 * binding error all return `null` here and the caller falls back to
 * the pre-existing Kotlin sets in `TaskCenterFilter`. Nothing is
 * silently treated as a core verdict.
 */
enum class RustTaskBucket {
    QUEUE,
    PENDING_APPROVAL,
    HISTORY,
}

/**
 * The slice of [CoreHandle] the task center needs. Implementations
 * return `null` for a status/action the core rejects (invalid name,
 * illegal transition, closed handle) and may throw [LinkageError]
 * when the native library cannot load; [RustTaskStateRules] turns
 * both into the legacy fallback. Injectable so JVM unit tests can pin
 * the mapping without loading `libwc_bindings.so`.
 */
interface RustTaskJudge {
    fun parse(name: String): TaskState?
    fun isTerminal(state: TaskState): Boolean
    fun validate(kind: TaskKind, from: TaskState?, action: String): TaskState?
}

/** [RustTaskJudge] backed by one lazily created, reused [CoreHandle]. */
object CoreHandleTaskJudge : RustTaskJudge {
    private var handle: CoreHandle? = null

    @Synchronized
    private fun <T> withHandle(block: (CoreHandle) -> T): T {
        val current = handle ?: CoreHandle().also { handle = it }
        return try {
            block(current)
        } catch (e: BindingException) {
            // A closed/invalid handle must not poison later calls:
            // drop it so the next call recreates one, and surface this
            // call as "no core verdict" to the fallback.
            runCatching { current.close() }
            handle = null
            throw e
        }
    }

    override fun parse(name: String): TaskState? = try {
        withHandle { it.parseTaskState(name) }
    } catch (e: BindingException) {
        null
    }

    override fun isTerminal(state: TaskState): Boolean =
        withHandle { it.isTerminalTaskState(state) }

    override fun validate(kind: TaskKind, from: TaskState?, action: String): TaskState? = try {
        withHandle { it.validateTaskTransition(kind, from, action) }
    } catch (e: BindingException) {
        null
    }
}

object RustTaskStateRules {

    /** Test seam: when set, replaces the native-backed judge. */
    @Volatile
    var judgeOverride: RustTaskJudge? = null

    private fun judge(): RustTaskJudge = judgeOverride ?: CoreHandleTaskJudge

    /**
     * Bucket for a platform status per the Rust core, or `null` when
     * the core has no verdict (unknown/legacy status, native load
     * failure, binding error, or a terminal flag that contradicts the
     * state) and the caller must use the legacy Kotlin sets.
     *
     * `approved` is terminal in the core but stays in the pending
     * bucket: it is approved-yet-unmerged （待合）, not history.
     */
    fun classifyPlatform(status: String): RustTaskBucket? {
        return try {
        val judge = judge()
        val state = judge.parse(status) ?: return null
        val terminal = judge.isTerminal(state)
        when (state) {
            TaskState.QUEUED, TaskState.CLAIMED ->
                if (!terminal) RustTaskBucket.QUEUE else null
            TaskState.REVIEWING, TaskState.NEEDS_DECISION ->
                if (!terminal) RustTaskBucket.PENDING_APPROVAL else null
            TaskState.APPROVED ->
                if (terminal) RustTaskBucket.PENDING_APPROVAL else null
            TaskState.DONE, TaskState.CANCELLED ->
                if (terminal) RustTaskBucket.HISTORY else null
            // Legacy shell states have no core counterpart; the core
            // parser never returns them for platform statuses.
            else -> null
        }
    } catch (e: LinkageError) {
        null
        } catch (e: BindingException) {
            null
        }
    }

    /**
     * Whether a platform status can go stale (>24h without progress),
     * per the Rust core, or `null` for no core verdict. `claimed` is
     * excluded even though it is non-terminal: a claimed task holds a
     * lease with heartbeat/progress, so age alone is not staleness.
     */
    fun staleEligible(status: String): Boolean? {
        return try {
        val judge = judge()
        val state = judge.parse(status) ?: return null
        when (state) {
            TaskState.QUEUED, TaskState.REVIEWING, TaskState.NEEDS_DECISION -> {
                if (!judge.isTerminal(state)) true else null
            }
            TaskState.APPROVED -> if (judge.isTerminal(state)) true else null
            TaskState.CLAIMED -> false
            TaskState.DONE, TaskState.CANCELLED -> false
            else -> null
        }
    } catch (e: LinkageError) {
        null
        } catch (e: BindingException) {
            null
        }
    }

    /**
     * Whether `claim_task` may advance this status, decided by the
     * Rust transition table: `true`/`false` is a core verdict (a
     * duplicate plain claim of an already-claimed task is a conflict
     * and returns `false`; holder re-claim is a different contract
     * action), while `null` means the core has no verdict — a legacy
     * shell status the core does not know (`requeued`, `rework`, …),
     * a missing/unloadable native library, or a binding error — and
     * the caller must fall back to its legacy claimable set. This is
     * the verdict the production claim paths in `TaskScheduler`
     * consume; nothing is silently treated as a core verdict.
     */
    fun canClaimVerdict(status: String): Boolean? {
        return try {
        val judge = judge()
        val state = judge.parse(status) ?: return null
        judge.validate(TaskKind.WORK, state, "claim_task") == TaskState.CLAIMED
    } catch (e: LinkageError) {
        null
        } catch (e: BindingException) {
            null
        }
    }

    /**
     * [canClaimVerdict] with no-verdict collapsed to `false`, for
     * callers that must not guess: unknown statuses and native
     * failures are not claimable here. Callers with a legacy set to
     * fall back to use [canClaimVerdict] directly.
     */
    fun canClaim(status: String): Boolean = canClaimVerdict(status) ?: false
}

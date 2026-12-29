package wherevercode.agent.core.screenleg

import java.io.File
import java.security.MessageDigest

/**
 * Screen-leg safety core (2026-12-16, GPT review round 2 fixes).
 * Pure JVM logic, no Android types, so every gate is unit-testable.
 *
 * Linearization boundary, stated honestly: Android accessibility has no
 * atomic check-and-inject. The inject gate below makes emergencyStop and
 * entering INJECTING mutually exclusive in-process: either stop wins and
 * performAction is never called, or injection wins, the click is submitted
 * to the system and cannot be withdrawn, and its result is UNKNOWN until
 * verified. Nothing stronger is claimed.
 */

data class NodeIdentity(
    val packageName: String,
    val windowId: Int,
    val className: String,
    val text: String,
    val contentDescription: String,
    val viewIdResourceName: String,
    val clickable: Boolean,
    val enabled: Boolean,
    val checked: Boolean,
    val selected: Boolean,
    val bounds: String,
    val password: Boolean = false,
) {
    /** Full SHA-256 fingerprint (round-1 truncated to 8 bytes; fixed). */
    fun fingerprint(): String {
        val raw = listOf(
            packageName, windowId.toString(), className, text, contentDescription,
            viewIdResourceName, clickable.toString(), enabled.toString(),
            checked.toString(), selected.toString(), bounds, password.toString(),
        ).joinToString("|")
        val digest = MessageDigest.getInstance("SHA-256").digest(raw.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }
}

data class NumberedElement(
    val number: Int,
    val identity: NodeIdentity,
    val label: String,
    val password: Boolean,
    val editable: Boolean = false,
    val scrollable: Boolean = false,
)

data class Observation(
    val targetPackage: String,
    val foregroundPackage: String,
    val windowId: Int,
    /**
     * Window epoch at capture (2026-12-27, GPT C-enhanced): advances only
     * on structural window invalidation (window state/windows changed,
     * retarget), never on content refresh. This is the click freshness
     * gate; content churn must not stale an observation.
     */
    val version: Long,
    val elements: List<NumberedElement>,
    /** Traversal counters so an empty observation is diagnosable, never a bare []. */
    val diagnostics: String = "",
    /** Content-event counter at capture; diagnostics/post-verify hint only,
     *  never a freshness gate and never proof a click worked. */
    val contentRevision: Long = 0,
    /** Capture elapsedRealtime (ms) for the observation TTL gate;
     *  monotonic, immune to wall-clock jumps. */
    val observedAtMs: Long = 0,
) {
    fun byNumber(number: Int): NumberedElement? = elements.firstOrNull { it.number == number }
}

/** One interactive window as observe() sees it (pure, unit-testable). */
data class WindowCandidate(
    val packageName: String,
    val isActive: Boolean,
    val isFocused: Boolean,
    val area: Long,
    /** AccessibilityWindowInfo.type; 1 = application, 2 = input method. */
    val type: Int = 1,
    /** AccessibilityWindowInfo.layer; higher is closer to the user. */
    val layer: Int = 0,
    /** Window bounds in screen coords (for cover-overlap judgement). */
    val left: Int = 0,
    val top: Int = 0,
    val right: Int = 0,
    val bottom: Int = 0,
)

object ScreenLegWindowPicker {
    /**
     * Index of the window to observe for [target], or -1. The active
     * window is the input/accessibility focus window, not necessarily
     * the visible target App: an IME or system dialog can hold focus
     * while the user still sees the target (319: connected=true,
     * observe empty). Prefer an active/focused target window, else
     * the largest target window. Never picks another package.
     */
    fun pick(candidates: List<WindowCandidate>, target: String): Int {
        var best = -1
        var bestScore = Long.MIN_VALUE
        candidates.forEachIndexed { i, c ->
            if (c.packageName != target) return@forEachIndexed
            val score = (if (c.isActive) 2L else 0L) +
                (if (c.isFocused) 1L else 0L)
            val ranked = score * 1_000_000_000_000L + c.area
            if (ranked > bestScore) { bestScore = ranked; best = i }
        }
        if (best < 0) return -1
        // Foreground fence: another App's application window above
        // the target means the target is covered (permission dialog,
        // split-screen, floating window) -- observing/clicking/
        // swiping it would act under a covered surface, and a
        // coordinate gesture would land on the covering window.
        // IME/system windows above are fine: that is exactly the
        // focus-stealing case this picker exists for.
        val chosen = candidates[best]
        val covered = candidates.any { other ->
            if (other === chosen) return@any false
            if (other.layer <= chosen.layer) return@any false
            // IME above target is the focus-stealing case we allow.
            if (other.type == TYPE_INPUT_METHOD) return@any false
            if (other.packageName == target) return@any false
            // Application, system and accessibility-overlay windows
            // (incl. rootless ones, packageName="") above the target
            // cover it when they overlap a real share of its area;
            // status/navigation bars overlap only a thin edge.
            val overlapW = minOf(other.right, chosen.right) -
                maxOf(other.left, chosen.left)
            val overlapH = minOf(other.bottom, chosen.bottom) -
                maxOf(other.top, chosen.top)
            if (overlapW <= 0 || overlapH <= 0) return@any false
            val overlap = overlapW.toLong() * overlapH.toLong()
            chosen.area <= 0 || overlap * 4 > chosen.area
        }
        return if (covered) -1 else best
    }

    const val TYPE_APPLICATION = 1
    const val TYPE_INPUT_METHOD = 2
}

enum class ClickOutcome {
    CLICKED,
    /** performAction accepted but no credible post-state evidence within
     *  the verify window: result unknown, must NOT auto-retry. */
    CLICKED_UNCONFIRMED,
    REJECTED_NOT_CONNECTED,
    REJECTED_WRONG_PACKAGE,
    REJECTED_IDENTITY_CHANGED,
    REJECTED_NOT_CLICKABLE,
    REJECTED_PERFORM_FAILED,
    REJECTED_FROZEN,
    REJECTED_STOPPED,
    REJECTED_STALE_OBSERVATION,
    REJECTED_IRREVERSIBLE,
    REJECTED_AMBIGUOUS,
}

data class ClickRequest(
    val id: Long,
    val elementNumber: Int,
    val expectedFingerprint: String,
    /** Window epoch of the source observation (structural gate). */
    val observationVersion: Long,
    val windowId: Int,
    val targetPackage: String,
    val label: String,
    /** Enqueue elapsedRealtime (ms); queue-wait TTL gate, separate
     *  from the observation-age gate on [observedAtMs]. */
    val enqueuedAtMs: Long = 0,
    /** Source observation capture elapsedRealtime (ms). */
    val observedAtMs: Long = 0,
)

/**
 * Freshness/post-verify policy (2026-12-27, GPT C-enhanced review).
 * Content changes (WebView streaming, live feeds) fire constantly and
 * must neither stale an observation nor prove a click worked; only
 * structural window invalidation advances the epoch gate. Element
 * fingerprint + windowId + package checks stay as the identity fence,
 * which also covers SPA-internal route changes that fire no window
 * event: the live element must still match exactly at inject time.
 */
object ScreenLegEpochPolicy {
    // AccessibilityEvent type constants (stable platform values).
    const val TYPE_WINDOW_STATE_CHANGED = 32
    const val TYPE_WINDOWS_CHANGED = 4194304
    const val TYPE_WINDOW_CONTENT_CHANGED = 2048

    /** Structural invalidation: window appeared/switched/vanished. */
    fun isStructural(eventType: Int): Boolean =
        eventType == TYPE_WINDOW_STATE_CHANGED ||
            eventType == TYPE_WINDOWS_CHANGED

    /** Observation/queue TTL: older than this, re-observe instead. */
    const val OBSERVATION_TTL_MS = 5_000L

    fun isFresh(observedAtMs: Long, nowMs: Long): Boolean =
        observedAtMs > 0 && nowMs - observedAtMs in 0..OBSERVATION_TTL_MS

    /**
     * Post-verify verdict. [credibleEvidence] means a trusted post-state
     * signal (window epoch/windowId changed, or the clicked element's
     * fingerprint is gone from a fresh observation) -- contentRevision
     * movement alone is explicitly NOT evidence.
     */
    fun postVerify(performAccepted: Boolean, credibleEvidence: Boolean): ClickOutcome =
        when {
            !performAccepted -> ClickOutcome.REJECTED_PERFORM_FAILED
            credibleEvidence -> ClickOutcome.CLICKED
            else -> ClickOutcome.CLICKED_UNCONFIRMED
        }
}

enum class ActionState { QUEUED, RUNNING, INJECTING, DONE, CANCELLED, UNKNOWN, REJECTED }

/**
 * Irreversible / high-consequence labels: default-deny. A click whose label
 * matches needs a one-time human confirmation outside this queue; the queue
 * itself never injects it. Keyword list is a floor, not a guarantee.
 */
/**
 * Default-deny (GPT round 3): only labels explicitly in the low-risk
 * allowlist may be injected by the queue. Everything else, including
 * unlabelled icon buttons, needs the separate human-confirmation channel
 * bound to package+window+identity+action+expiry (not yet built; until
 * then it is simply refused).
 */
object LowRiskAllowlist {
    private val allowed = setOf(
        "确定", "取消", "返回", "关闭", "知道了", "下一步", "上一步", "完成",
        "ok", "cancel", "back", "close", "next", "done",
    )
    fun isAllowed(label: String): Boolean = label.trim().lowercase() in allowed
}

object IrreversibleClassifier {
    private val keywords = listOf(
        "付款", "支付", "转账", "删除", "发送", "授权", "提交订单", "下单",
        "确认购买", "注销", "解绑", "改密码", "修改密码", "同意并继续",
        "凭证", "密码",
        "pay", "delete", "send", "authorize", "place order", "buy now",
        "password", "credential",
    )

    fun matchedKeyword(label: String): String? {
        val lower = label.lowercase()
        return keywords.firstOrNull { lower.contains(it.lowercase()) }
    }

    fun isIrreversible(label: String): Boolean = matchedKeyword(label) != null
}


/** Pure-JVM snapshot of one accessibility node for label aggregation. */
data class LabelNode(
    val text: String = "",
    val contentDescription: String = "",
    val password: Boolean = false,
    val children: List<LabelNode> = emptyList(),
)

/**
 * Label aggregation for clickable containers (2026-12-17): a clickable
 * container often carries no text itself while a child TextView holds the
 * visible label (e.g. drawer item "新对话"). Without aggregation the safety
 * gate sees a blank label and escalates ordinary navigation to the
 * confirmation tier. Aggregation is bounded (depth, node count, per-part and
 * total length), password subtrees contribute nothing and are never entered,
 * and a dangerous part is never hidden by the length cap: when truncation
 * would occur, dangerous parts are kept first and a long dangerous part is
 * windowed around its keyword, so the confirmation gate still sees it.
 */
object ScreenLegLabelAggregator {
    const val MAX_DEPTH = 4
    const val MAX_NODES = 64
    const val MAX_PART_CHARS = 60
    const val MAX_LABEL_CHARS = 120

    fun aggregate(root: LabelNode): String {
        if (root.password) return ""
        val parts = mutableListOf<String>()
        var visited = 0
        fun visit(node: LabelNode, depth: Int) {
            if (node.password || depth > MAX_DEPTH) return
            if (++visited > MAX_NODES) return
            // Text and description both count: either may carry the
            // dangerous word the gate must see.
            for (raw in listOf(node.text, node.contentDescription)) {
                val part = raw.trim()
                if (part.isNotBlank() && part !in parts) parts += part
            }
            for (child in node.children) visit(child, depth + 1)
        }
        visit(root, 0)
        if (parts.isEmpty()) return ""
        val pieces = parts.map { pieceOf(it) }
        val total = pieces.sumOf { it.length } + pieces.size - 1
        val ordered = if (total <= MAX_LABEL_CHARS) {
            pieces
        } else {
            // Truncation must not hide a dangerous part from the gate.
            pieces.filter { IrreversibleClassifier.isIrreversible(it) } +
                pieces.filterNot { IrreversibleClassifier.isIrreversible(it) }
        }
        val sb = StringBuilder()
        for (piece in ordered) {
            val sep = if (sb.isEmpty()) "" else " "
            if (sb.length + sep.length + piece.length > MAX_LABEL_CHARS) {
                val room = MAX_LABEL_CHARS - sb.length - sep.length
                if (room > 0) sb.append(sep).append(piece.take(room))
                break
            }
            sb.append(sep).append(piece)
        }
        return sb.toString()
    }

    private fun pieceOf(part: String): String {
        if (part.length <= MAX_PART_CHARS) return part
        val keyword = IrreversibleClassifier.matchedKeyword(part)
            ?: return part.take(MAX_PART_CHARS)
        val idx = part.lowercase().indexOf(keyword.lowercase())
        val start = maxOf(0, idx - 20)
        return part.substring(start, minOf(part.length, start + MAX_PART_CHARS))
    }
}

/**
 * Confirmation gate decision, tiered by the measured foreground package
 * (2026-12-17 own-App ruling):
 * - Own App ([OWN_PACKAGE]): every button is clicked directly, including
 *   unlabelled containers, symbol buttons and dangerous-word buttons
 *   (send/delete/...). No per-button authorization; audit and emergency
 *   stop still apply in the service layer.
 * - Any other App: blank labels and dangerous labels need one-time human
 *   confirmation; ordinary navigation and button labels click directly.
 * - Package mismatch: the claimed target package is never trusted on its
 *   own. Direct clicking requires the measured foreground package (from
 *   the live accessibility root) to equal both the claimed target and
 *   [OWN_PACKAGE]; any mismatch is never direct (the service rejects it
 *   as REJECTED_WRONG_PACKAGE before injection).
 * Password handling is package-independent: password text is never
 * collected or aggregated, and password input is always refused
 * ([ScreenLegInputGate]).
 */
object ScreenLegClickGate {
    const val OWN_PACKAGE = "wherevercode.agent"

    /** Label-only gate (other-App tier); kept for existing callers/tests. */
    fun requiresConfirmation(label: String): Boolean =
        label.isBlank() || IrreversibleClassifier.isIrreversible(label)

    fun requiresConfirmation(
        label: String,
        measuredForegroundPackage: String?,
        claimedTargetPackage: String?,
    ): Boolean {
        if (measuredForegroundPackage.isNullOrBlank() ||
            claimedTargetPackage.isNullOrBlank()
        ) {
            return requiresConfirmation(label)
        }
        if (measuredForegroundPackage != claimedTargetPackage) return true
        if (measuredForegroundPackage == OWN_PACKAGE) return false
        return requiresConfirmation(label)
    }

    /** True only when measured foreground and claimed target are both own App. */
    fun isOwnAppDirect(
        measuredForegroundPackage: String?,
        claimedTargetPackage: String?,
    ): Boolean =
        measuredForegroundPackage == OWN_PACKAGE &&
            claimedTargetPackage == OWN_PACKAGE
}

/**
 * Text-input gate: password fields refuse input in every package,
 * including the own App; there is deliberately no package parameter
 * that could exempt them.
 */
object ScreenLegInputGate {
    fun rejection(password: Boolean, editable: Boolean): String? = when {
        password -> "REJECTED_PASSWORD_FIELD"
        !editable -> "REJECTED_NOT_EDITABLE"
        else -> null
    }
}

/**
 * Crash journal (R5): every state transition that matters is appended and
 * fsynced before the action it describes. On restart, a request last seen
 * INJECTING/RUNNING with no DONE is UNKNOWN: frozen, human-verified, never
 * blindly replayed.
 */
class ScreenLegJournal(private val file: File, private val sessionId: String = java.util.UUID.randomUUID().toString()) {
    @Synchronized
    fun record(id: Long, state: ActionState) {
        file.parentFile?.mkdirs()
        if (file.exists() && file.length() > MAX_JOURNAL_BYTES) {
            val keep = file.readLines().takeLast(200)
            file.writeText(keep.joinToString("\n") + "\n")
        }
        file.appendText("$sessionId $id ${state.name} ${System.currentTimeMillis()}\n")
        java.io.FileOutputStream(file, true).use { it.fd.sync() }
    }

    /** Last recorded state per id, or empty if no journal. */
    fun lastStates(): Map<Long, ActionState> {
        if (!file.exists()) return emptyMap()
        val result = mutableMapOf<Long, ActionState>()
        file.readLines().forEach { line ->
            val parts = line.trim().split(" ")
            // Format: sessionId id STATE ts. Corrupt/truncated lines skipped.
            if (parts.size >= 3) {
                val id = parts[1].toLongOrNull() ?: return@forEach
                val state = runCatching { ActionState.valueOf(parts[2]) }.getOrNull() ?: return@forEach
                result[id] = state
            }
        }
        return result
    }

    companion object { const val MAX_JOURNAL_BYTES = 256 * 1024L }

    /** Ids that were mid-flight at crash: must freeze for human verification. */
    fun crashedInFlight(): List<Long> =
        lastStates().filterValues { it == ActionState.RUNNING || it == ActionState.INJECTING }.keys.toList()

    /** Highest id ever journaled, any session: nextId seeds above it, no reuse. */
    fun maxId(): Long = lastStates().keys.maxOrNull() ?: 0L
}

class ScreenLegActionQueue(private val journal: ScreenLegJournal? = null) {
    private val lock = Any()
    private val queue = ArrayDeque<ClickRequest>()
    private var running: ClickRequest? = null
    private var injecting = false
    private var frozen = false
    private var stopped = false
    private var nextId = 1L
    private val states = LinkedHashMap<Long, ActionState>()

    init {
        nextId = (journal?.maxId() ?: 0L) + 1
        // R5: a previous process died mid-flight -> freeze, never replay.
        val crashed = journal?.crashedInFlight().orEmpty()
        if (crashed.isNotEmpty()) {
            frozen = true
            crashed.forEach { states[it] = ActionState.UNKNOWN }
        }
    }

    private fun setState(id: Long, state: ActionState) {
        states[id] = state
        // Bound memory: keep only the newest MAX_STATES entries.
        while (states.size > MAX_STATES) {
            val eldest = states.keys.first()
            if (eldest == running?.id) break
            states.remove(eldest)
        }
        journal?.record(id, state)
    }

    fun enqueue(
        elementNumber: Int,
        expectedFingerprint: String,
        observationVersion: Long,
        windowId: Int,
        targetPackage: String,
        label: String,
        nowElapsedMs: Long = 0,
        observedAtMs: Long = 0,
    ): ClickRequest? = synchronized(lock) {
        if (stopped || frozen) return null
        if (queue.size >= MAX_QUEUE) return null
        val req = ClickRequest(
            nextId++, elementNumber, expectedFingerprint,
            observationVersion, windowId, targetPackage, label,
            enqueuedAtMs = nowElapsedMs,
            observedAtMs = observedAtMs,
        )
        queue.addLast(req)
        setState(req.id, ActionState.QUEUED)
        req
    }

    /** Remove a still-queued request (never the running one). */
    fun cancelQueued(id: Long): Boolean = synchronized(lock) {
        val req = queue.firstOrNull { it.id == id } ?: return false
        queue.remove(req)
        setState(id, ActionState.CANCELLED)
        true
    }

    fun takeNext(): ClickRequest? = synchronized(lock) {
        if (stopped || frozen || running != null) return null
        val req = queue.removeFirstOrNull() ?: return null
        running = req
        setState(req.id, ActionState.RUNNING)
        req
    }

    /**
     * Take exactly the queued request [id] as the running one. The
     * approved-action executor uses this instead of takeNext() so the
     * request it enqueued is the request that injects -- never an
     * earlier queued request whose outcome would be misattributed to
     * the human approval. Refuses while another request is running.
     */
    fun takeQueued(id: Long): ClickRequest? = synchronized(lock) {
        if (stopped || frozen) return null
        // Idempotent for the request that already holds running: the
        // approved executor reserves running for its exact request
        // before beginApprovedInjection, and the service's inject edge
        // re-takes that same request. Any other running request (an
        // ordinary queue execution that won the race) refuses.
        running?.let { return if (it.id == id) it else null }
        val req = queue.firstOrNull { it.id == id } ?: return null
        queue.remove(req)
        running = req
        setState(req.id, ActionState.RUNNING)
        req
    }

    /**
     * Give back a running reservation that never entered injecting
     * (beginApprovedInjection refused after the reservation, or an
     * error before the token existed). Only the reserved id can be
     * abandoned, and never once injecting has started, so this cannot
     * clear another execution or hide a submitted click.
     */
    fun abandonRunning(id: Long): Boolean = synchronized(lock) {
        if (running?.id != id || injecting) return false
        running = null
        setState(id, ActionState.CANCELLED)
        true
    }

    fun hasRunning(): Boolean = synchronized(lock) { running != null }

    /**
     * The inject gate (R3): atomically checks stop/freeze and marks
     * INJECTING. Returns true only if the caller may call performAction.
     * emergencyStop under the same lock either runs before this (gate
     * refuses) or after (click already submitted, result UNKNOWN).
     */
    fun tryEnterInjecting(id: Long): Boolean = synchronized(lock) {
        if (stopped || frozen) return false
        if (running?.id != id) return false
        injecting = true
        setState(id, ActionState.INJECTING)
        true
    }

    fun complete(id: Long, outcome: ClickOutcome) {
        synchronized(lock) {
            // Only the current running id may complete; others cannot pollute state.
            if (running?.id != id) return
            if (states[id] == ActionState.UNKNOWN) { running = null; injecting = false; return }
            running = null
            injecting = false
            when (outcome) {
                ClickOutcome.CLICKED -> setState(id, ActionState.DONE)
                // Accepted-but-unconfirmed freezes like UNKNOWN: the
                // click may have landed, auto-retry could double-submit.
                ClickOutcome.CLICKED_UNCONFIRMED,
                ClickOutcome.REJECTED_PERFORM_FAILED -> {
                    setState(id, ActionState.UNKNOWN)
                    frozen = true
                }
                else -> setState(id, ActionState.REJECTED)
            }
        }
    }

    fun emergencyStop(): Int = synchronized(lock) {
        stopped = true
        var cancelled = 0
        while (true) {
            val req = queue.removeFirstOrNull() ?: break
            setState(req.id, ActionState.CANCELLED)
            cancelled++
        }
        running?.let {
            setState(it.id, ActionState.UNKNOWN)
            frozen = true
        }
        cancelled
    }

    /**
     * Human-only recovery. Refuses while an injection is in flight, so the
     * old executor thread can never overlap a new task (round-1 bug).
     * Returns false if refused.
     */
    fun resetByHuman(): Boolean = synchronized(lock) {
        if (injecting) return false
        stopped = false
        frozen = false
        running = null
        queue.clear()
        true
    }

    /** Target-package switch fence (P0-8): cancel everything, drop old observations. */
    fun retarget(): Int = synchronized(lock) {
        var cancelled = 0
        while (true) {
            val req = queue.removeFirstOrNull() ?: break
            setState(req.id, ActionState.CANCELLED)
            cancelled++
        }
        running?.let {
            setState(it.id, ActionState.UNKNOWN)
            frozen = true
        }
        cancelled
    }

    fun stateOf(id: Long): ActionState? = synchronized(lock) { states[id] }
    fun isFrozen(): Boolean = synchronized(lock) { frozen }
    fun isStopped(): Boolean = synchronized(lock) { stopped }
    fun queuedCount(): Int = synchronized(lock) { queue.size }

    companion object {
        const val MAX_STATES = 512
        const val MAX_QUEUE = 32
    }
}


/** One-time human confirmation bound to a concrete element identity. */
data class PendingConfirmation(
    val id: Long,
    val elementNumber: Int,
    val fingerprint: String,
    val observationVersion: Long,
    val windowId: Int,
    val targetPackage: String,
    val label: String,
    val expiresAtMs: Long,
)

/**
 * One-time human confirmation gate. Every state transition is audited
 * through [audit] at the moment it happens -- approve, reject, expiry,
 * clear, armed-expiry -- so a confirmation can never vanish silently
 * (2026-12-17: approve consumed the pending entry first and the
 * subsequent early returns wrote no audit at all).
 *
 * Approval does not end the story: the approve button lives on the
 * diagnostics page, where the original element is not on screen, so a
 * re-observe-and-match at approve time cannot find it. Approval therefore
 * ARMS the confirmed action for [APPROVED_TTL_MS]; the service injects it
 * immediately if the element is present, otherwise as soon as the user is
 * back on the original page and the exact fingerprint reappears. The
 * execution result is audited separately as confirm_approve_click.
 */
class ConfirmationGate(
    private val audit: ((action: String, detail: String, outcome: String) -> Unit)? = null,
) {
    private var pending: PendingConfirmation? = null
    private var approved: PendingConfirmation? = null
    private var approvedExpiresAtMs: Long = 0
    // Single execution ownership for one approved id, held for the whole
    // retry cycle (not just one attempt). injectionClaimedApprovedId is
    // the atomic pre-inject claim: only the owner can take it, exactly
    // once per attempt, and cancel/expire/clear invalidate it so a stale
    // thread can never inject after the approval is gone.
    private var executingApprovedId: Long? = null
    private var injectionClaimedApprovedId: Long? = null
    // Terminal INJECTING state (round 3, P0-2/3): beginApprovedInjection
    // consumes the armed approval into this state under the gate monitor
    // and hands out a one-time claim token. That transition is the
    // linearization point of the whole approved execution: cancel,
    // expiry and clear either land before it (and win -- nothing
    // injects) or after it (and lose -- they are audited
    // TOO_LATE_ALREADY_INJECTING and cannot stop or replay the
    // injection). Only finishApprovedInjection with the same token
    // leaves this state, exactly once.
    private var injecting: PendingConfirmation? = null
    private var injectingToken: Long? = null
    private var nextInjectionToken = 1L
    private var nextId = 1L

    // Audit detail carries label length only, never the label text.
    private fun detail(p: PendingConfirmation) =
        "id=${p.id} #${p.elementNumber} label_len=${p.label.length}"

    /** Caller must hold this gate's monitor (all public entry points are @Synchronized). */
    private fun expireLocked(nowMs: Long) {
        pending?.takeIf { it.expiresAtMs <= nowMs }?.let {
            pending = null
            audit?.invoke("confirm_expire", detail(it), "EXPIRED")
        }
        approved?.takeIf { approvedExpiresAtMs <= nowMs }?.let {
            approved = null
            if (injectionClaimedApprovedId == it.id) injectionClaimedApprovedId = null
            audit?.invoke("confirm_approve_expire", detail(it), "EXPIRED_NOT_EXECUTED")
        }
    }

    @Synchronized
    fun request(element: NumberedElement, observation: Observation, nowMs: Long, ttlMs: Long = 60_000): PendingConfirmation? {
        expireLocked(nowMs)
        // One confirmation at a time: a live pending or an approved action
        // still waiting to execute both refuse a new request.
        if (pending != null || approved != null || executingApprovedId != null || injecting != null) return null
        val p = PendingConfirmation(nextId++, element.number, element.identity.fingerprint(),
            observation.version, observation.windowId, observation.targetPackage, element.label, nowMs + ttlMs)
        pending = p
        return p
    }

    @Synchronized fun current(nowMs: Long): PendingConfirmation? {
        expireLocked(nowMs)
        return pending
    }

    /** The approved action still armed for execution, if any. */
    @Synchronized fun approved(nowMs: Long): PendingConfirmation? {
        expireLocked(nowMs)
        return approved
    }

    @Synchronized fun approvedExpiresAtMs(): Long = approvedExpiresAtMs

    /** The approved action whose injection has linearized, if any. */
    @Synchronized fun injecting(): PendingConfirmation? = injecting

    /**
     * Approve exactly once and arm execution. Expired, unknown or
     * mismatched ids approve nothing; every outcome is audited here,
     * before any execution attempt, so approval itself always leaves a
     * confirm_approve record even if execution then fails.
     */
    @Synchronized fun approve(id: Long, nowMs: Long): PendingConfirmation? {
        expireLocked(nowMs)
        val p = pending
        if (p == null) {
            audit?.invoke("confirm_approve", "id=$id", "REJECTED_NO_PENDING_OR_EXPIRED")
            return null
        }
        if (p.id != id) {
            audit?.invoke("confirm_approve", "id=$id pending=${detail(p)}", "REJECTED_ID_MISMATCH")
            return null
        }
        pending = null
        approved = p
        approvedExpiresAtMs = nowMs + APPROVED_TTL_MS
        audit?.invoke("confirm_approve", detail(p), "APPROVED_ARMED")
        return p
    }

    /** Execution finished (or definitively failed): disarm exactly once. */
    @Synchronized fun consumeApproved(id: Long): Boolean {
        if (approved?.id != id) return false
        approved = null
        if (injectionClaimedApprovedId == id) injectionClaimedApprovedId = null
        return true
    }

    /**
     * Take single ownership of executing approved [id] for a whole retry
     * cycle. Fails if the approval is gone/expired or another thread
     * already owns execution; the loser must not start a retry thread.
     * Ownership is released only by [endApprovedExecution], after all
     * retries finish, so a waiting thread can never overlap the owner.
     */
    @Synchronized fun tryBeginApprovedExecution(id: Long, nowMs: Long): Boolean {
        expireLocked(nowMs)
        if (approved?.id != id || executingApprovedId != null || injecting != null) return false
        executingApprovedId = id
        injectionClaimedApprovedId = null
        return true
    }

    /** Release execution ownership taken by [tryBeginApprovedExecution]. */
    @Synchronized fun endApprovedExecution(id: Long): Boolean {
        if (executingApprovedId != id) return false
        executingApprovedId = null
        if (injectionClaimedApprovedId == id) injectionClaimedApprovedId = null
        return true
    }

    /**
     * Atomically claim the right to enqueue/inject approved [id], in the
     * same synchronized boundary that re-validates the approval is still
     * armed, unexpired and owned by this execution cycle. Cancel, expiry
     * or clear before this call (or a second claim) makes it fail, so a
     * stale [PendingConfirmation] held by an old thread cannot inject.
     */
    @Synchronized fun tryClaimApprovedInjection(id: Long, nowMs: Long): Boolean {
        expireLocked(nowMs)
        if (approved?.id != id || executingApprovedId != id ||
            injectionClaimedApprovedId != null) return false
        injectionClaimedApprovedId = id
        return true
    }

    /**
     * Re-validate a taken injection claim immediately before injecting:
     * cancel/expire/clear after the claim invalidate it, and this fails.
     */
    @Synchronized fun isApprovedInjectionClaimCurrent(id: Long, nowMs: Long): Boolean {
        expireLocked(nowMs)
        return approved?.id == id && executingApprovedId == id &&
            injectionClaimedApprovedId == id
    }

    /**
     * Give back an injection claim after a transient refusal (enqueue
     * rejected) so the same owner may retry while still armed. Only the
     * owning cycle can release; the approval itself stays armed.
     */
    @Synchronized fun releaseApprovedInjectionClaim(id: Long): Boolean {
        if (executingApprovedId != id || injectionClaimedApprovedId != id) return false
        injectionClaimedApprovedId = null
        return true
    }

    /**
     * Atomically validate the injection claim and consume the armed
     * approval into the terminal INJECTING state, returning the
     * one-time claim token. Final validation (same id, unexpired,
     * owned, claimed) and terminal consumption happen in this single
     * synchronized transition -- there is no separate check-then-inject
     * window in which a cancel/expire/clear can land after validation
     * but before consumption. Returns null if cancel/expire/clear
     * already won; the caller must then not inject.
     */
    @Synchronized fun beginApprovedInjection(id: Long, nowMs: Long): Long? {
        expireLocked(nowMs)
        val armed = approved
        if (armed?.id != id || executingApprovedId != id ||
            injectionClaimedApprovedId != id || injecting != null) return null
        approved = null
        injectionClaimedApprovedId = null
        injecting = armed
        val token = nextInjectionToken++
        injectingToken = token
        audit?.invoke("confirm_approve_injecting", detail(armed), "INJECTING")
        return token
    }

    /**
     * Leave INJECTING exactly once, only for the token holder, and
     * audit the real outcome as confirm_approve_click in the same
     * transition. A second finish (or a wrong token) returns false
     * and writes nothing, so the terminal audit can never duplicate
     * and the approval can never be replayed.
     */
    @Synchronized fun finishApprovedInjection(id: Long, token: Long, outcome: String): Boolean {
        val current = injecting
        if (current?.id != id || injectingToken != token) return false
        injecting = null
        injectingToken = null
        audit?.invoke("confirm_approve_click", detail(current), outcome)
        return true
    }

    /** Reject a pending confirmation, or cancel an approved-but-not-yet-executed one. */
    @Synchronized fun reject(id: Long): Boolean {
        injecting?.takeIf { it.id == id }?.let {
            // Injection already linearized: cancel loses, honestly
            // audited, and the in-flight result decides the outcome.
            audit?.invoke("confirm_approve_cancelled", detail(it),
                "TOO_LATE_ALREADY_INJECTING")
            return false
        }
        pending?.takeIf { it.id == id }?.let {
            pending = null
            audit?.invoke("confirm_reject", detail(it), "REJECTED")
            return true
        }
        approved?.takeIf { it.id == id }?.let {
            approved = null
            // Invalidate any claim the owner took but has not injected on
            // yet; its pre-inject re-validation will now fail. Ownership
            // itself stays with that cycle until it ends, so no other
            // thread can start executing in the meantime.
            if (injectionClaimedApprovedId == id) injectionClaimedApprovedId = null
            audit?.invoke("confirm_approve_cancelled", detail(it), "CANCELLED_BEFORE_EXECUTION")
            return true
        }
        audit?.invoke("confirm_reject", "id=$id", "NOT_FOUND")
        return false
    }

    /** Fence: target switch, emergency stop, interrupt, destroy. Audited, never silent. */
    @Synchronized fun clear(reason: String = "clear") {
        pending?.let { audit?.invoke("confirm_clear", detail(it), reason) }
        approved?.let { audit?.invoke("confirm_approve_clear", detail(it), reason) }
        injecting?.let {
            audit?.invoke("confirm_approve_clear", detail(it),
                "$reason TOO_LATE_ALREADY_INJECTING")
        }
        pending = null
        approved = null
        injectionClaimedApprovedId = null
    }

    companion object {
        const val APPROVED_TTL_MS = 60_000L
    }
}

/**
 * Runs one approved action's execution cycle with single ownership.
 * This is the exact entry point the accessibility service delegates to
 * from approve and from every accessibility event: the first caller
 * wins ownership for the whole retry cycle, every concurrent caller
 * returns false immediately without starting work, and ownership is
 * released only after the last retry. [attempt] returns true when the
 * outcome is terminal (injected, definitively failed, cancelled or
 * expired) and false while still armed and worth retrying.
 */
class ApprovedExecutionCoordinator(private val gate: ConfirmationGate) {
    /**
     * Take ownership before spawning any retry thread. Only the winner
     * may spawn; losers return false and must not start a thread.
     * The winner must call [runOwned] exactly once (it releases
     * ownership), or [abandon] if spawning itself fails.
     */
    fun tryStart(id: Long, nowMs: () -> Long): Boolean =
        gate.tryBeginApprovedExecution(id, nowMs())

    /** Release ownership taken by [tryStart] without running (spawn failed). */
    fun abandon(id: Long): Boolean = gate.endApprovedExecution(id)

    fun tryRun(
        id: Long,
        nowMs: () -> Long,
        maxAttempts: Int,
        sleeper: (Long) -> Unit = { Thread.sleep(it) },
        attempt: (PendingConfirmation) -> Boolean,
    ): Boolean {
        if (!tryStart(id, nowMs)) return false
        runOwned(id, nowMs, maxAttempts, sleeper, attempt)
        return true
    }

    /** Run the retry cycle for ownership already taken by [tryStart]. */
    fun runOwned(
        id: Long,
        nowMs: () -> Long,
        maxAttempts: Int,
        sleeper: (Long) -> Unit = { Thread.sleep(it) },
        attempt: (PendingConfirmation) -> Boolean,
    ) {
        try {
            repeat(maxAttempts.coerceAtLeast(1)) { index ->
                val armed = gate.approved(nowMs()) ?: return
                if (armed.id != id) return
                if (attempt(armed)) return
                if (gate.approved(nowMs())?.id != id) return
                if (index < maxAttempts - 1) sleeper(RETRY_DELAY_MS)
            }
            return
        } finally {
            gate.endApprovedExecution(id)
        }
    }

    companion object {
        const val RETRY_DELAY_MS = 400L
    }
}

/** How an approved fingerprint matches a fresh observation. */
enum class ApprovedMatch { NOT_PRESENT, UNIQUE, AMBIGUOUS }

object ConfirmationExecution {
    /**
     * Duplicate fingerprints are ambiguous and must be refused, never
     * first-matched (same rule as live-node execution).
     */
    fun classify(elements: List<NumberedElement>, fingerprint: String): ApprovedMatch =
        when (elements.count { it.identity.fingerprint() == fingerprint }) {
            0 -> ApprovedMatch.NOT_PRESENT
            1 -> ApprovedMatch.UNIQUE
            else -> ApprovedMatch.AMBIGUOUS
        }
}

data class ApprovedAttemptResult(val message: String, val terminal: Boolean)

/**
 * Service-level executor for one armed approved action (round 3,
 * P0-4): this is the exact code ScreenLegAccessibilityService runs
 * for every approved attempt, with only the Android-bound edges
 * injected -- observe, enqueue, dropQueued and inject (which is where
 * the service re-validates the live node and calls performAction).
 * Gate, queue, audit and clock are the real objects, so unit tests
 * drive the genuine claim/enqueue/begin/inject/finish protocol,
 * including its queue and audit side effects.
 *
 * Protocol, in order: observe+classify, queue-busy pre-check, atomic
 * injection claim, enqueue, atomic queue reservation (takeQueued for
 * exactly this request), beginApprovedInjection (the atomic
 * final-validation + terminal-consumption transition), inject,
 * finishApprovedInjection with the claim token (the single terminal
 * audit). The reservation is taken BEFORE the approval is consumed:
 * if an ordinary queue execution grabbed running after the pre-check,
 * takeQueued refuses, the queued request is dropped, the claim is
 * handed back and the approval stays armed for a safe retry -- it is
 * never consumed by a queue race it did not cause. Still-armed
 * outcomes (element not on this page, queue busy, transient enqueue
 * refusal, lost queue reservation) keep the approval alive until its TTL;
 * every definitive outcome disarms exactly once. An exception after
 * begin is an uncertain result: the queue request is completed as
 * UNKNOWN/frozen and the approval is finished, never replayed.
 */
class ApprovedInjectionExecutor(
    private val gate: ConfirmationGate,
    private val queue: () -> ScreenLegActionQueue?,
    private val audit: (action: String, detail: String, outcome: String) -> Unit,
    private val nowMs: () -> Long,
) {
    fun executeAttempt(
        pending: PendingConfirmation,
        fromApprove: Boolean,
        observe: () -> Observation?,
        enqueue: (Observation, NumberedElement) -> ClickRequest?,
        dropQueued: (ClickRequest) -> Unit,
        inject: (ClickRequest) -> ClickOutcome,
    ): ApprovedAttemptResult {
        var element: NumberedElement? = null
        var request: ClickRequest? = null
        var token: Long? = null
        try {
            val observation = observe()
            if (observation == null) {
                if (fromApprove) audit("confirm_approve_waiting",
                    "id=${pending.id} #${pending.elementNumber} label_len=${pending.label.length}",
                    "REJECTED_NOT_CONNECTED")
                return ApprovedAttemptResult(
                    "已批准 id=${pending.id}「${pending.label}」，但目标 App 不在前台或未连接；" +
                        "已武装 ${ConfirmationGate.APPROVED_TTL_MS / 1000} 秒，回到原页面自动执行",
                    terminal = gate.approved(nowMs())?.id != pending.id,
                )
            }
            when (ConfirmationExecution.classify(observation.elements, pending.fingerprint)) {
                ApprovedMatch.NOT_PRESENT -> {
                    if (fromApprove) audit("confirm_approve_waiting",
                        "id=${pending.id} #${pending.elementNumber} label_len=${pending.label.length}",
                        "ELEMENT_NOT_ON_CURRENT_PAGE")
                    return ApprovedAttemptResult(
                        "已批准 id=${pending.id}「${pending.label}」，原元素不在当前页（诊断页）；" +
                            "已武装 ${ConfirmationGate.APPROVED_TTL_MS / 1000} 秒，请返回原页面，出现后自动注入执行",
                        terminal = gate.approved(nowMs())?.id != pending.id,
                    )
                }
                ApprovedMatch.AMBIGUOUS -> {
                    gate.consumeApproved(pending.id)
                    audit("confirm_approve_click",
                        "id=${pending.id} #${pending.elementNumber} label_len=${pending.label.length}",
                        ClickOutcome.REJECTED_AMBIGUOUS.name)
                    return ApprovedAttemptResult(
                        "批准执行失败 id=${pending.id}「${pending.label}」：" +
                            "${ClickOutcome.REJECTED_AMBIGUOUS}（同指纹元素不止一个，拒绝猜测，未注入）",
                        terminal = true,
                    )
                }
                ApprovedMatch.UNIQUE -> Unit
            }
            element = observation.elements.first {
                it.identity.fingerprint() == pending.fingerprint
            }
            // Queue-busy pre-check before burning the claim: another
            // request running, stopped or frozen is transient, so the
            // approval stays armed for the next event instead of being
            // consumed by a refusal it did not cause.
            val q = queue()
            if (q == null || q.isStopped() || q.isFrozen() || q.hasRunning()) {
                if (fromApprove) audit("confirm_approve_waiting",
                    "id=${pending.id} #${element.number} label_len=${element.label.length}",
                    "QUEUE_BUSY_STOPPED_OR_FROZEN")
                return ApprovedAttemptResult(
                    "已批准 id=${pending.id}「${pending.label}」，执行队列忙/已停止/已冻结；" +
                        "仍在武装期内，回到原页面自动重试",
                    terminal = gate.approved(nowMs())?.id != pending.id,
                )
            }
            // Atomic claim: re-validates same approved id, unexpired and
            // owned by this cycle in the gate's synchronized boundary.
            // A cancel/expire/clear that landed during observe/classify
            // makes this fail and nothing is enqueued or injected.
            if (!gate.tryClaimApprovedInjection(pending.id, nowMs())) {
                audit("confirm_approve_click",
                    "id=${pending.id} #${element.number} label_len=${element.label.length}",
                    "ABORTED_CANCELLED_OR_EXPIRED_BEFORE_ENQUEUE")
                return ApprovedAttemptResult(
                    "批准未执行 id=${pending.id}「${pending.label}」：" +
                        "批准已取消、过期或被清除，未注入（详见审计）",
                    terminal = true,
                )
            }
            val req = enqueue(observation, element)
            if (req == null) {
                // Transient refusal: hand the claim back so this same
                // owner may retry while still armed.
                gate.releaseApprovedInjectionClaim(pending.id)
                if (fromApprove) audit("confirm_approve_waiting",
                    "id=${pending.id} #${element.number} label_len=${element.label.length}",
                    "ENQUEUE_REJECTED")
                return ApprovedAttemptResult(
                    "已批准 id=${pending.id}「${pending.label}」，入队被拒" +
                        "（观察已过期/窗口变化/队列满）；仍在武装期内，回到原页面自动重试",
                    terminal = gate.approved(nowMs())?.id != pending.id,
                )
            }
            request = req
            // Atomic queue reservation BEFORE consuming the approval.
            // The hasRunning pre-check above is not atomic with this:
            // an ordinary queue execution may have taken running in
            // between. If this exact request cannot become running,
            // nothing has injected and the approval must not be
            // consumed -- drop the queued request (so the ordinary
            // path can never execute it later), hand the claim back
            // and stay armed for the next retry.
            if (q.takeQueued(req.id) == null) {
                dropQueued(req)
                request = null
                gate.releaseApprovedInjectionClaim(pending.id)
                if (fromApprove) audit("confirm_approve_waiting",
                    "id=${pending.id} #${element.number} label_len=${element.label.length}",
                    "QUEUE_RESERVATION_LOST")
                return ApprovedAttemptResult(
                    "已批准 id=${pending.id}「${pending.label}」，执行队列已被其他动作占用；" +
                        "批准未消费、未注入，仍在武装期内，回到原页面自动重试",
                    terminal = gate.approved(nowMs())?.id != pending.id,
                )
            }
            // Linearization point: final validation and terminal
            // consumption are one synchronized gate transition. If
            // cancel/expire/clear landed after the claim, begin fails,
            // the queued request is dropped and nothing injects. If
            // begin wins, later cancel/expire/clear are audited
            // TOO_LATE_ALREADY_INJECTING and cannot stop or replay it.
            token = gate.beginApprovedInjection(pending.id, nowMs())
            if (token == null) {
                // Release the queue reservation taken above, then drop
                // the service-side identity for this request.
                q.abandonRunning(req.id)
                dropQueued(req)
                request = null
                audit("confirm_approve_click",
                    "id=${pending.id} #${element.number} label_len=${element.label.length}",
                    "ABORTED_CANCELLED_OR_EXPIRED_BEFORE_INJECT")
                return ApprovedAttemptResult(
                    "批准未执行 id=${pending.id}「${pending.label}」：" +
                        "注入前批准已取消、过期或被清除，未注入（详见审计）",
                    terminal = true,
                )
            }
            val outcome = inject(req)
            if (!gate.finishApprovedInjection(pending.id, token, outcome.name)) {
                audit("confirm_approve_finish_mismatch",
                    "id=${pending.id} #${element.number} label_len=${element.label.length}",
                    outcome.name)
            }
            return ApprovedAttemptResult(
                if (outcome == ClickOutcome.CLICKED) {
                    "批准已执行 id=${pending.id}「${element.label}」：$outcome（原动作已注入）"
                } else {
                    "批准执行失败 id=${pending.id}「${element.label}」：$outcome（未注入或未确认生效，详见审计）"
                },
                terminal = true,
            )
        } catch (e: Exception) {
            val activeToken = token
            if (activeToken != null) {
                // Uncertain whether injection happened: complete the
                // queue request as UNKNOWN/frozen (no-op if inject
                // already completed it), finish the approval with the
                // error, and never replay.
                request?.let { req ->
                    val state = queue()?.stateOf(req.id)
                    if (state == ActionState.RUNNING || state == ActionState.INJECTING) {
                        queue()?.complete(req.id, ClickOutcome.REJECTED_PERFORM_FAILED)
                    }
                }
                gate.finishApprovedInjection(pending.id, activeToken,
                    "ERROR ${e.javaClass.simpleName}")
            } else {
                request?.let { req ->
                    queue()?.abandonRunning(req.id)
                    dropQueued(req)
                }
                gate.consumeApproved(pending.id)
                audit("confirm_approve_click",
                    "id=${pending.id} #${pending.elementNumber} label_len=${pending.label.length}",
                    "ERROR ${e.javaClass.simpleName}")
            }
            return ApprovedAttemptResult(
                "批准执行异常 id=${pending.id}「${pending.label}」：${e.javaClass.simpleName}",
                terminal = true,
            )
        }
    }
}

data class ScreenAuditEntry(val tsMs: Long, val action: String, val detail: String, val outcome: String)

class ScreenAuditLog(private val max: Int = 200) {
    private val entries = ArrayDeque<ScreenAuditEntry>()
    @Synchronized fun add(action: String, detail: String, outcome: String, nowMs: Long = System.currentTimeMillis()) {
        entries.addLast(ScreenAuditEntry(nowMs, action, detail, outcome))
        while (entries.size > max) entries.removeFirst()
    }
    @Synchronized fun tail(n: Int = 20): List<ScreenAuditEntry> = entries.takeLast(n)
}

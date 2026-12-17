package wherevercode.agent.core.screenleg

import android.accessibilityservice.AccessibilityService
import android.graphics.Rect
import android.view.accessibility.AccessibilityEvent
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import java.io.File
import java.util.concurrent.atomic.AtomicLong

/**
 * Screen-leg eyes/hand, GPT review round 2 fixes:
 * - R2: password nodes contribute NO text/contentDescription anywhere
 *   (label, identity, fingerprint). Collection caps: depth, node count,
 *   wall time; invisible nodes skipped.
 * - R1/P0-6/7: one traversal binds number+identity+live node; execution
 *   re-checks observation version, window id, target package and the full
 *   identity including clickable/enabled/checked/selected; duplicate
 *   fingerprints are ambiguous and refused, never first-match.
 * - R3: performAction only after queue.tryEnterInjecting() wins the gate.
 * - P0-8: setTargetPackage fences: cancels queue, invalidates observations.
 * - P0-9: onInterrupt/onDestroy stop the queue; authorization state is
 *   exposed separately (connected vs target-authorized vs stopped).
 * - R5: journal in filesDir; crash mid-flight freezes on next start.
 * - Irreversible labels default-deny in executeNext.
 */
class ScreenLegAccessibilityService : AccessibilityService() {

    private val eventVersion = AtomicLong(0)
    private val pendingIdentities = mutableMapOf<Long, NodeIdentity>()
    val auditLog = ScreenAuditLog()
    // The gate audits approve/reject/expire/clear itself, at transition
    // time, so no confirmation can disappear without a record.
    val confirmationGate = ConfirmationGate { action, detail, outcome ->
        auditLog.add(action, detail, outcome)
    }
    private val handler = Handler(Looper.getMainLooper())
    private val approvedCoordinator = ApprovedExecutionCoordinator(confirmationGate)
    /** Full, untruncated result of the last approve/reject, shown on the
     *  diagnostics page via statusLine() (polls every 3s) and screen_status. */
    @Volatile var lastApproveResult: String? = null
        private set
    @Volatile private var confirmedFingerprint: String? = null
    @Volatile private var confirmedUntilMs: Long = 0
    lateinit var queue: ScreenLegActionQueue
        private set

    @Volatile
    var targetPackage: String? = null
        private set

    override fun onServiceConnected() {
        pendingIdentities.clear()
        queue = ScreenLegActionQueue(ScreenLegJournal(File(filesDir, "screen-leg-journal.log")))
        instance = this
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // Only target-package events invalidate observations; system noise
        // must not churn the version (round-1 bug).
        val target = targetPackage ?: return
        if (event?.packageName?.toString() == target) {
            eventVersion.incrementAndGet()
            // An approved action armed from the diagnostics page executes
            // as soon as the user is back on a page showing its element.
            maybeExecuteApprovedAsync()
        }
    }

    override fun onInterrupt() {
        if (::queue.isInitialized) queue.emergencyStop()
        confirmationGate.clear("interrupt")
        pendingIdentities.clear()
    }

    override fun onDestroy() {
        if (::queue.isInitialized) queue.emergencyStop()
        confirmationGate.clear("destroy")
        pendingIdentities.clear()
        targetPackage = null
        if (instance === this) instance = null
        super.onDestroy()
    }

    /** Authorization fence: switching target cancels queued work and voids observations. */
    fun setTargetPackage(pkg: String?) {
        if (pkg == targetPackage) return
        targetPackage = pkg
        eventVersion.incrementAndGet()
        if (::queue.isInitialized) queue.retarget()
        // A confirmation bound to the old target must not survive the switch.
        confirmationGate.clear("retarget")
        pendingIdentities.clear()
    }

    fun observe(): Observation? {
        val target = targetPackage ?: return null
        val root = rootInActiveWindow ?: return null
        val foreground = root.packageName?.toString().orEmpty()
        if (foreground != target) return null
        val elements = mutableListOf<NumberedElement>()
        collect(root, target, elements, depth = 0, deadline = SystemClock.elapsedRealtime() + COLLECT_BUDGET_MS, visited = intArrayOf(0))
        return Observation(target, foreground, root.windowId, eventVersion.get(), elements)
    }

    private fun identityOf(node: AccessibilityNodeInfo, bounds: Rect): NodeIdentity {
        val password = node.isPassword
        return NodeIdentity(
            packageName = node.packageName?.toString().orEmpty(),
            windowId = node.windowId,
            className = node.className?.toString().orEmpty(),
            // Password nodes: no text, no description, anywhere.
            text = if (password) "" else node.text?.toString().orEmpty(),
            contentDescription = if (password) "" else node.contentDescription?.toString().orEmpty(),
            viewIdResourceName = node.viewIdResourceName.orEmpty(),
            clickable = node.isClickable,
            enabled = node.isEnabled,
            checked = node.isChecked,
            selected = node.isSelected,
            bounds = "${bounds.left},${bounds.top},${bounds.right},${bounds.bottom}",
            password = password,
        )
    }

    private fun collect(
        node: AccessibilityNodeInfo,
        target: String,
        out: MutableList<NumberedElement>,
        depth: Int,
        deadline: Long,
        visited: IntArray,
    ) {
        if (++visited[0] > MAX_VISITED) return
        if (depth > MAX_DEPTH || out.size >= MAX_ELEMENTS) return
        if (SystemClock.elapsedRealtime() > deadline) return
        if (!node.isVisibleToUser) return
        val bounds = Rect().also { node.getBoundsInScreen(it) }
        val label = when {
            node.isPassword -> ""
            else -> node.text?.toString()?.takeIf { it.isNotBlank() }
                ?: node.contentDescription?.toString().orEmpty()
        }
        if (bounds.width() > 0 && bounds.height() > 0 && (label.isNotBlank() || node.isClickable)) {
            val identity = identityOf(node, bounds)
            if (identity.packageName == target) {
                out += NumberedElement(out.size + 1, identity, label, node.isPassword, node.isEditable, node.isScrollable)
            }
        }
        for (i in 0 until node.childCount) {
            if (visited[0] > MAX_VISITED) break
            node.getChild(i)?.let { collect(it, target, out, depth + 1, deadline, visited) }
        }
    }

    /**
     * Single traversal returning every live node whose FULL identity matches.
     * Caller refuses on zero (changed) or more than one (ambiguous).
     */
    private fun findLiveMatches(
        node: AccessibilityNodeInfo,
        expected: NodeIdentity,
        depth: Int,
        deadline: Long,
        out: MutableList<AccessibilityNodeInfo>,
        visited: IntArray,
    ) {
        if (++visited[0] > MAX_VISITED) return
        if (depth > MAX_DEPTH || SystemClock.elapsedRealtime() > deadline) return
        if (!node.isVisibleToUser) return
        val bounds = Rect().also { node.getBoundsInScreen(it) }
        if (identityOf(node, bounds) == expected) out += node
        for (i in 0 until node.childCount) {
            if (visited[0] > MAX_VISITED) break
            node.getChild(i)?.let { findLiveMatches(it, expected, depth + 1, deadline, out, visited) }
        }
    }

    /**
     * Observation-bound enqueue: identity, label, version, window and
     * package all come from the same Observation element, never from
     * caller-supplied pieces (GPT round 3).
     */
    fun enqueueFromObservation(observation: Observation, elementNumber: Int): ClickRequest? {
        if (!::queue.isInitialized) return null
        val element = observation.byNumber(elementNumber) ?: return null
        if (observation.targetPackage != targetPackage) return null
        if (observation.version != eventVersion.get()) return null
        if (observation.foregroundPackage != targetPackage) return null
        val root = rootInActiveWindow ?: return null
        if (root.windowId != observation.windowId) return null
        if (pendingIdentities.size >= ScreenLegActionQueue.MAX_QUEUE) return null
        return queue.enqueue(
            elementNumber = element.number,
            expectedFingerprint = element.identity.fingerprint(),
            observationVersion = observation.version,
            windowId = observation.windowId,
            targetPackage = observation.targetPackage,
            label = element.label,
        ).also { if (it != null) pendingIdentities[it.id] = element.identity }
    }


    fun executeNext(): ClickOutcome? {
        if (!::queue.isInitialized) return ClickOutcome.REJECTED_NOT_CONNECTED
        if (queue.isStopped()) return ClickOutcome.REJECTED_STOPPED
        if (queue.isFrozen()) return ClickOutcome.REJECTED_FROZEN
        val request = queue.takeNext() ?: return null
        val identity = pendingIdentities.remove(request.id)
        val outcome = if (identity == null) {
            ClickOutcome.REJECTED_IDENTITY_CHANGED
        } else {
            performClick(request, identity)
        }
        // Post-verify: performAction true only means the system accepted
        // the request. Re-observe; if the target window vanished or the
        // version never moved, the business result is unconfirmed.
        val versionBefore = request.observationVersion
        val verified = if (outcome == ClickOutcome.CLICKED) {
            // Postcondition: the target window must actually change.
            // performAction true alone is SUBMITTED, not DONE. No change
            // within the wait, or window gone, is UNKNOWN (freeze).
            var changed = false
            val deadline = SystemClock.elapsedRealtime() + POST_VERIFY_MS
            while (SystemClock.elapsedRealtime() < deadline) {
                if (eventVersion.get() != versionBefore) { changed = true; break }
                Thread.sleep(50)
            }
            if (changed && observe() != null) outcome else ClickOutcome.REJECTED_PERFORM_FAILED
        } else outcome
        queue.complete(request.id, verified)
        return verified
    }


    private fun performClick(request: ClickRequest, expected: NodeIdentity): ClickOutcome {
        val target = targetPackage ?: return ClickOutcome.REJECTED_NOT_CONNECTED
        if (request.targetPackage != target) return ClickOutcome.REJECTED_WRONG_PACKAGE
        // P0-6: observation version must still be current.
        if (request.observationVersion != eventVersion.get()) {
            return ClickOutcome.REJECTED_STALE_OBSERVATION
        }
        if (expected.fingerprint() != request.expectedFingerprint) {
            return ClickOutcome.REJECTED_IDENTITY_CHANGED
        }
        val humanConfirmed = confirmedFingerprint == request.expectedFingerprint &&
            System.currentTimeMillis() < confirmedUntilMs
        if (!humanConfirmed &&
            (request.label.isBlank() || IrreversibleClassifier.isIrreversible(request.label))) {
            return ClickOutcome.REJECTED_IRREVERSIBLE
        }
        val root = rootInActiveWindow ?: return ClickOutcome.REJECTED_NOT_CONNECTED
        if (root.packageName?.toString().orEmpty() != target) {
            return ClickOutcome.REJECTED_WRONG_PACKAGE
        }
        if (root.windowId != request.windowId) return ClickOutcome.REJECTED_STALE_OBSERVATION
        val matches = mutableListOf<AccessibilityNodeInfo>()
        findLiveMatches(root, expected, 0, SystemClock.elapsedRealtime() + COLLECT_BUDGET_MS, matches, intArrayOf(0))
        if (matches.isEmpty()) return ClickOutcome.REJECTED_IDENTITY_CHANGED
        if (matches.size > 1) return ClickOutcome.REJECTED_AMBIGUOUS
        val live = matches[0]
        if (!live.isClickable || !live.isEnabled) return ClickOutcome.REJECTED_NOT_CLICKABLE
        // R3 gate: stop either already won (refuse) or loses (submitted, UNKNOWN if unconfirmed).
        if (!queue.tryEnterInjecting(request.id)) return ClickOutcome.REJECTED_STOPPED
        val ok = live.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        return if (ok) ClickOutcome.CLICKED else ClickOutcome.REJECTED_PERFORM_FAILED
    }


    // -- host-facing API (via ScreenLegHost, sealed admin channel) -------

    fun statusLine(): String {
        val q = if (::queue.isInitialized) queue else null
        val now = System.currentTimeMillis()
        val pending = confirmationGate.current(now)
        val armed = confirmationGate.approved(now)
        return "connected=true target=${targetPackage ?: "none"} " +
            "stopped=${q?.isStopped()} frozen=${q?.isFrozen()} queued=${q?.queuedCount()} " +
            "pending_confirmation=${pending?.let { "${it.id}:${it.label}" } ?: "none"} " +
            "approved_armed=${armed?.let {
                "${it.id}:${it.label}（已批准，回到原页面自动执行，" +
                    "剩余${(confirmationGate.approvedExpiresAtMs() - now) / 1000}秒）"
            } ?: "none"}" +
            (lastApproveResult?.let { "\n批准结果：$it" } ?: "")
    }

    /** Audit expiry even if nobody polls status: check just past each TTL. */
    private fun scheduleConfirmationExpiryCheck(delayMs: Long) {
        handler.postDelayed({
            val now = System.currentTimeMillis()
            confirmationGate.current(now)
            confirmationGate.approved(now)
            // The gate has just audited any expiry; surface it in full on
            // the diagnostics page instead of leaving a stale "armed" text.
            auditLog.tail(50).lastOrNull {
                it.action == "confirm_approve_expire" && now - it.tsMs < 5_000
            }?.let {
                lastApproveResult = "已批准动作 ${it.detail} 在武装期内未回到原页面，" +
                    "已过期未执行（confirm_approve_expire 已落审计）"
            }
        }, delayMs)
    }

    /** Click by element number from a fresh observation. Irreversible or
     *  unlabelled elements create a one-time pending confirmation instead
     *  of injecting; Funk approves in the App diagnostics page. */
    fun clickElement(number: Int): Pair<ClickOutcome?, PendingConfirmation?> {
        val observation = observe() ?: return ClickOutcome.REJECTED_NOT_CONNECTED to null
        val element = observation.byNumber(number)
            ?: return ClickOutcome.REJECTED_IDENTITY_CHANGED to null
        val req = enqueueFromObservation(observation, number)
            ?: return ClickOutcome.REJECTED_STALE_OBSERVATION to null
        val outcome = executeNext()
        auditLog.add("click", "#$number ${element.label}", outcome?.name ?: "none")
        if (outcome == ClickOutcome.REJECTED_IRREVERSIBLE) {
            val pending = confirmationGate.request(element, observation, System.currentTimeMillis())
            auditLog.add("confirm_request", "#$number ${element.label}",
                pending?.let { "id=${it.id}" } ?: "busy")
            if (pending != null) scheduleConfirmationExpiryCheck(60_500)
            return outcome to pending
        }
        return outcome to null
    }

    /**
     * Human approval from the App diagnostics page. The gate audits
     * confirm_approve and arms the action; this then tries to inject it
     * immediately. The original element is usually NOT on the diagnostics
     * page, so "not present yet" is not a failure: the action stays armed
     * for [ConfirmationGate.APPROVED_TTL_MS] and executes automatically
     * when the user returns to the original page (accessibility event).
     * Every path -- approval, waiting, execution, failure, exception --
     * is audited and returned in full; nothing is truncated or silent.
     */
    fun approvePending(id: Long): String {
        val pending = try {
            confirmationGate.approve(id, System.currentTimeMillis())
        } catch (e: Exception) {
            val msg = "批准失败 id=$id：${e.stackTraceToString()}"
            auditLog.add("confirm_approve_click", "id=$id", "ERROR $e")
            lastApproveResult = msg
            return msg
        }
        if (pending == null) {
            val msg = "批准未生效 id=$id：待确认不存在、已过期或 id 不匹配" +
                "（confirm_approve 已落审计，未执行任何动作）"
            auditLog.add("confirm_approve_click", "id=$id", "REJECTED_NO_PENDING_OR_EXPIRED")
            lastApproveResult = msg
            return msg
        }
        scheduleConfirmationExpiryCheck(ConfirmationGate.APPROVED_TTL_MS + 500)
        var result = "已批准 id=${pending.id}「${pending.label}」正在执行中"
        val started = approvedCoordinator.tryRun(
            pending.id, System::currentTimeMillis, maxAttempts = 1,
        ) { armed ->
            val attempt = executeApprovedAttempt(armed, fromApprove = true)
            result = attempt.message
            attempt.terminal
        }
        if (!started) {
            auditLog.add("confirm_approve_waiting",
                "id=${pending.id} #${pending.elementNumber} ${pending.label}",
                "ALREADY_EXECUTING")
        }
        lastApproveResult = result
        return result
    }

    private fun maybeExecuteApprovedAsync() {
        val armed = confirmationGate.approved(System.currentTimeMillis()) ?: return
        // Ownership for the whole retry cycle is taken BEFORE spawning
        // the retry thread; concurrent accessibility events lose here
        // and return without spawning another thread at all.
        if (!approvedCoordinator.tryStart(armed.id, System::currentTimeMillis)) return
        try {
            Thread {
                approvedCoordinator.runOwned(
                    armed.id, System::currentTimeMillis, maxAttempts = 6,
                ) { current ->
                    // Navigation settles over a few events; retry briefly
                    // while still armed instead of giving up on the first
                    // stale frame. Still-armed outcomes return terminal=false.
                    val attempt = executeApprovedAttempt(current, fromApprove = false)
                    lastApproveResult = attempt.message
                    attempt.terminal
                }
            }.start()
        } catch (e: Exception) {
            // Spawn failed: release ownership so a later event can retry.
            approvedCoordinator.abandon(armed.id)
            auditLog.add("confirm_approve_waiting",
                "id=${armed.id} #${armed.elementNumber} ${armed.label}",
                "SPAWN_FAILED $e")
            lastApproveResult = "已批准 id=${armed.id}「${armed.label}」执行线程启动失败：" +
                "${e.stackTraceToString()}（仍在武装期内，回到原页面自动重试）"
        }
    }

    private data class ApprovedAttempt(val message: String, val terminal: Boolean)

    /**
     * One execution attempt for an armed approved action. The caller
     * (ApprovedExecutionCoordinator) holds single ownership of this
     * approved id for the whole retry cycle; no other thread can be in
     * here for the same approval. Still-armed outcomes (element not on
     * this page, target not foreground, transient enqueue refusal) keep
     * the approval alive until its TTL; definitive outcomes disarm
     * exactly once and audit confirm_approve_click with the real
     * outcome. The injection claim is taken atomically against the gate
     * immediately before enqueue and re-validated immediately before
     * executeNext, so cancel/expire/clear at any point before injection
     * stops this attempt instead of letting a stale pending inject.
     */
    private fun executeApprovedAttempt(
        pending: PendingConfirmation,
        fromApprove: Boolean,
    ): ApprovedAttempt {
        try {
            val observation = observe()
            if (observation == null) {
                if (fromApprove) auditLog.add("confirm_approve_waiting",
                    "id=${pending.id} #${pending.elementNumber} ${pending.label}",
                    "REJECTED_NOT_CONNECTED")
                return ApprovedAttempt(
                    "已批准 id=${pending.id}「${pending.label}」，但目标 App 不在前台或未连接；" +
                        "已武装 ${ConfirmationGate.APPROVED_TTL_MS / 1000} 秒，回到原页面自动执行",
                    terminal = confirmationGate.approved(System.currentTimeMillis())?.id != pending.id,
                )
            }
            when (ConfirmationExecution.classify(observation.elements, pending.fingerprint)) {
                ApprovedMatch.NOT_PRESENT -> {
                    if (fromApprove) auditLog.add("confirm_approve_waiting",
                        "id=${pending.id} #${pending.elementNumber} ${pending.label}",
                        "ELEMENT_NOT_ON_CURRENT_PAGE")
                    return ApprovedAttempt(
                        "已批准 id=${pending.id}「${pending.label}」，原元素不在当前页（诊断页）；" +
                            "已武装 ${ConfirmationGate.APPROVED_TTL_MS / 1000} 秒，请返回原页面，出现后自动注入执行",
                        terminal = confirmationGate.approved(System.currentTimeMillis())?.id != pending.id,
                    )
                }
                ApprovedMatch.AMBIGUOUS -> {
                    confirmationGate.consumeApproved(pending.id)
                    auditLog.add("confirm_approve_click",
                        "id=${pending.id} #${pending.elementNumber} ${pending.label}",
                        ClickOutcome.REJECTED_AMBIGUOUS.name)
                    return ApprovedAttempt(
                        "批准执行失败 id=${pending.id}「${pending.label}」：" +
                            "${ClickOutcome.REJECTED_AMBIGUOUS}（同指纹元素不止一个，拒绝猜测，未注入）",
                        terminal = true,
                    )
                }
                ApprovedMatch.UNIQUE -> Unit
            }
            val element = observation.elements.first {
                it.identity.fingerprint() == pending.fingerprint
            }
            // Atomic claim: re-validates same approved id, unexpired and
            // owned by this cycle in the gate's synchronized boundary.
            // A cancel/expire/clear that landed during observe/classify
            // makes this fail and nothing is enqueued or injected.
            if (!confirmationGate.tryClaimApprovedInjection(
                    pending.id, System.currentTimeMillis())) {
                auditLog.add("confirm_approve_click",
                    "id=${pending.id} #${element.number} ${element.label}",
                    "ABORTED_CANCELLED_OR_EXPIRED_BEFORE_ENQUEUE")
                return ApprovedAttempt(
                    "批准未执行 id=${pending.id}「${pending.label}」：" +
                        "批准已取消、过期或被清除，未注入（详见审计）",
                    terminal = true,
                )
            }
            confirmedFingerprint = pending.fingerprint
            confirmedUntilMs = System.currentTimeMillis() + 30_000
            val outcome = try {
                val req = enqueueFromObservation(observation, element.number)
                if (req == null) {
                    // Transient refusal: hand the claim back so this same
                    // owner may retry while still armed.
                    confirmationGate.releaseApprovedInjectionClaim(pending.id)
                    if (fromApprove) auditLog.add("confirm_approve_waiting",
                        "id=${pending.id} #${element.number} ${element.label}",
                        "ENQUEUE_REJECTED")
                    return ApprovedAttempt(
                        "已批准 id=${pending.id}「${pending.label}」，入队被拒" +
                            "（观察已过期/窗口变化/队列满）；仍在武装期内，回到原页面自动重试",
                        terminal = confirmationGate.approved(
                            System.currentTimeMillis())?.id != pending.id,
                    )
                }
                // Re-validate the claim immediately before injecting:
                // cancel/expire/clear after the claim invalidates it.
                if (!confirmationGate.isApprovedInjectionClaimCurrent(
                        pending.id, System.currentTimeMillis())) {
                    // Drop the just-enqueued request so no later
                    // executeNext can pick it up after cancellation.
                    if (::queue.isInitialized) queue.cancelQueued(req.id)
                    pendingIdentities.remove(req.id)
                    auditLog.add("confirm_approve_click",
                        "id=${pending.id} #${element.number} ${element.label}",
                        "ABORTED_CANCELLED_OR_EXPIRED_BEFORE_INJECT")
                    return ApprovedAttempt(
                        "批准未执行 id=${pending.id}「${pending.label}」：" +
                            "注入前批准已取消、过期或被清除，未注入（详见审计）",
                        terminal = true,
                    )
                }
                executeNext() ?: ClickOutcome.REJECTED_STALE_OBSERVATION
            } finally {
                // Never leave a confirmed fingerprint behind to bypass the
                // next confirmation (the old code leaked it on enqueue failure).
                confirmedFingerprint = null
                confirmedUntilMs = 0
            }
            confirmationGate.consumeApproved(pending.id)
            auditLog.add("confirm_approve_click",
                "id=${pending.id} #${element.number} ${element.label}", outcome.name)
            return ApprovedAttempt(
                if (outcome == ClickOutcome.CLICKED) {
                    "批准已执行 id=${pending.id}「${element.label}」：$outcome（原动作已注入）"
                } else {
                    "批准执行失败 id=${pending.id}「${element.label}」：$outcome（未注入或未确认生效，详见审计）"
                },
                terminal = true,
            )
        } catch (e: Exception) {
            // Unknown whether injection happened: disarm, never replay.
            confirmationGate.consumeApproved(pending.id)
            auditLog.add("confirm_approve_click",
                "id=${pending.id} #${pending.elementNumber} ${pending.label}", "ERROR $e")
            return ApprovedAttempt(
                "批准执行异常 id=${pending.id}「${pending.label}」：${e.stackTraceToString()}",
                terminal = true,
            )
        }
    }

    fun rejectPending(id: Long): Boolean {
        // The gate audits confirm_reject / confirm_approve_cancelled itself.
        val ok = confirmationGate.reject(id)
        lastApproveResult = if (ok) "已拒绝/取消 id=$id（未执行，confirm_reject 已落审计）"
            else "拒绝未生效 id=$id：待确认不存在或已过期（已落审计）"
        return ok
    }

    fun pendingConfirmation(): PendingConfirmation? =
        confirmationGate.current(System.currentTimeMillis())

    fun approvedConfirmation(): PendingConfirmation? =
        confirmationGate.approved(System.currentTimeMillis())

    private fun liveElement(number: Int): Pair<Observation, AccessibilityNodeInfo>? {
        val observation = observe() ?: return null
        val element = observation.byNumber(number) ?: return null
        val root = rootInActiveWindow ?: return null
        val matches = mutableListOf<AccessibilityNodeInfo>()
        findLiveMatches(root, element.identity, 0,
            SystemClock.elapsedRealtime() + COLLECT_BUDGET_MS, matches, intArrayOf(0))
        if (matches.size != 1) return null
        return observation to matches[0]
    }

    /** Swipe across an element's bounds (scroll lists/pages). Direction: up/down/left/right. */
    fun swipeElement(number: Int, direction: String): String {
        val (observation, node) = liveElement(number) ?: return "REJECTED_IDENTITY_CHANGED"
        val bounds = Rect().also { node.getBoundsInScreen(it) }
        val cx = bounds.centerX().toFloat(); val cy = bounds.centerY().toFloat()
        val dx = bounds.width() * 0.35f; val dy = bounds.height() * 0.35f
        val (x1, y1, x2, y2) = when (direction.lowercase()) {
            "up" -> listOf(cx, cy + dy, cx, cy - dy)
            "down" -> listOf(cx, cy - dy, cx, cy + dy)
            "left" -> listOf(cx + dx, cy, cx - dx, cy)
            "right" -> listOf(cx - dx, cy, cx + dx, cy)
            else -> return "REJECTED_BAD_DIRECTION"
        }
        val path = Path().apply { moveTo(x1, y1); lineTo(x2, y2) }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, 300)).build()
        val ok = dispatchGesture(gesture, null, null)
        auditLog.add("swipe", "#$number $direction", ok.toString())
        return if (ok) "DISPATCHED" else "REJECTED_PERFORM_FAILED"
    }

    /** Set text on an editable element. Password fields are refused. */
    fun inputText(number: Int, text: String): String {
        val observation = observe() ?: return "REJECTED_NOT_CONNECTED"
        val element = observation.byNumber(number) ?: return "REJECTED_IDENTITY_CHANGED"
        if (element.password) return "REJECTED_PASSWORD_FIELD"
        if (!element.editable) return "REJECTED_NOT_EDITABLE"
        val (_, node) = liveElement(number) ?: return "REJECTED_IDENTITY_CHANGED"
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        }
        val ok = node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
        auditLog.add("input", "#$number len=${text.length}", ok.toString())
        return if (ok) "INPUT_SET" else "REJECTED_PERFORM_FAILED"
    }

    fun globalAction(name: String): String {
        val action = when (name.lowercase()) {
            "back" -> GLOBAL_ACTION_BACK
            "home" -> GLOBAL_ACTION_HOME
            "recents" -> GLOBAL_ACTION_RECENTS
            else -> return "REJECTED_BAD_ACTION"
        }
        val ok = performGlobalAction(action)
        auditLog.add("global", name, ok.toString())
        return if (ok) "DONE" else "REJECTED_PERFORM_FAILED"
    }

    fun emergencyStopNow(): Int {
        confirmationGate.clear("emergency_stop")
        val cancelled = if (::queue.isInitialized) queue.emergencyStop() else 0
        auditLog.add("emergency_stop", "", cancelled.toString())
        return cancelled
    }

    fun resetByHumanNow(): Boolean {
        val ok = if (::queue.isInitialized) queue.resetByHuman() else false
        auditLog.add("reset_by_human", "", ok.toString())
        return ok
    }

    companion object {
        const val MAX_DEPTH = 40
        const val MAX_ELEMENTS = 500
        const val MAX_VISITED = 2000
        const val COLLECT_BUDGET_MS = 300L
        const val POST_VERIFY_MS = 1500L

        @Volatile
        var instance: ScreenLegAccessibilityService? = null
            private set

        fun isConnected(): Boolean = instance != null
    }
}

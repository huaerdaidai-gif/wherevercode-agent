package wherevercode.agent.core.screenleg

import android.accessibilityservice.AccessibilityService
import android.graphics.Rect
import android.view.accessibility.AccessibilityEvent
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.os.Bundle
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
    val confirmationGate = ConfirmationGate()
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
        }
    }

    override fun onInterrupt() {
        if (::queue.isInitialized) queue.emergencyStop()
        pendingIdentities.clear()
    }

    override fun onDestroy() {
        if (::queue.isInitialized) queue.emergencyStop()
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
        // Clickable containers bind their aggregated label into the identity,
        // so a child-text change between observe and click changes the
        // fingerprint and is refused instead of clicking under a stale label.
        val aggregated = if (!password && node.isClickable) labelOf(node) else null
        return NodeIdentity(
            packageName = node.packageName?.toString().orEmpty(),
            windowId = node.windowId,
            className = node.className?.toString().orEmpty(),
            // Password nodes: no text, no description, anywhere.
            text = aggregated ?: if (password) "" else node.text?.toString().orEmpty(),
            contentDescription = if (aggregated != null || password) ""
                else node.contentDescription?.toString().orEmpty(),
            viewIdResourceName = node.viewIdResourceName.orEmpty(),
            clickable = node.isClickable,
            enabled = node.isEnabled,
            checked = node.isChecked,
            selected = node.isSelected,
            bounds = "${bounds.left},${bounds.top},${bounds.right},${bounds.bottom}",
            password = password,
        )
    }


    /**
     * Element label: clickable containers aggregate descendant text and
     * content descriptions (bounded, password subtrees excluded) so the
     * confirmation gate judges the visible label, not a blank container.
     * Non-clickable nodes keep their own text/description only, so large
     * layout containers do not flood the element list with screen text.
     */
    private fun labelOf(node: AccessibilityNodeInfo): String {
        if (node.isPassword) return ""
        if (!node.isClickable) {
            return node.text?.toString()?.takeIf { it.isNotBlank() }
                ?: node.contentDescription?.toString().orEmpty()
        }
        val budget = intArrayOf(ScreenLegLabelAggregator.MAX_NODES)
        return ScreenLegLabelAggregator.aggregate(labelNodeOf(node, 0, budget))
    }

    private fun labelNodeOf(node: AccessibilityNodeInfo, depth: Int, budget: IntArray): LabelNode {
        val password = node.isPassword
        val children = if (password || depth >= ScreenLegLabelAggregator.MAX_DEPTH) {
            emptyList()
        } else {
            val out = mutableListOf<LabelNode>()
            for (i in 0 until node.childCount) {
                if (budget[0] <= 0) break
                budget[0]--
                val child = node.getChild(i) ?: continue
                if (!child.isVisibleToUser) continue
                out += labelNodeOf(child, depth + 1, budget)
            }
            out
        }
        return LabelNode(
            text = if (password) "" else node.text?.toString().orEmpty(),
            contentDescription = if (password) "" else node.contentDescription?.toString().orEmpty(),
            password = password,
            children = children,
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
        val label = labelOf(node)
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
        val root = rootInActiveWindow ?: return ClickOutcome.REJECTED_NOT_CONNECTED
        // Package tiering uses the measured foreground package from the
        // live root, never a caller-claimed package: a claimed own-App
        // target cannot unlock direct clicking in another App, and a
        // foreground/target mismatch is rejected, not downgraded.
        val measuredForeground = root.packageName?.toString().orEmpty()
        if (measuredForeground != target) {
            return ClickOutcome.REJECTED_WRONG_PACKAGE
        }
        if (expected.packageName != measuredForeground) {
            return ClickOutcome.REJECTED_WRONG_PACKAGE
        }
        val humanConfirmed = confirmedFingerprint == request.expectedFingerprint &&
            System.currentTimeMillis() < confirmedUntilMs
        if (!humanConfirmed && ScreenLegClickGate.requiresConfirmation(
                request.label, measuredForeground, request.targetPackage,
            )
        ) {
            return ClickOutcome.REJECTED_IRREVERSIBLE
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
        val pending = confirmationGate.current(System.currentTimeMillis())
        return "connected=true target=${targetPackage ?: "none"} " +
            "stopped=${q?.isStopped()} frozen=${q?.isFrozen()} queued=${q?.queuedCount()} " +
            "pending_confirmation=${pending?.let { "${it.id}:${it.label}" } ?: "none"}"
    }

    /** Click by element number from a fresh observation. In the own App
     *  (measured foreground == wherevercode.agent) every button clicks
     *  directly; in other Apps irreversible or unlabelled elements create
     *  a one-time pending confirmation instead of injecting, and Funk
     *  approves in the App diagnostics page. */
    fun clickElement(number: Int): Pair<ClickOutcome?, PendingConfirmation?> {
        val observation = observe() ?: return ClickOutcome.REJECTED_NOT_CONNECTED to null
        val element = observation.byNumber(number)
            ?: return ClickOutcome.REJECTED_IDENTITY_CHANGED to null
        val req = enqueueFromObservation(observation, number)
            ?: return ClickOutcome.REJECTED_STALE_OBSERVATION to null
        val outcome = executeNext()
        // Audit every click attempt: actor, element, label, measured and
        // claimed package, gate tier and outcome (own-App direct clicks
        // are audited exactly like confirmation-gated ones).
        val tier = if (ScreenLegClickGate.isOwnAppDirect(
                observation.foregroundPackage, observation.targetPackage,
            )
        ) "own-direct" else "confirmation-gated"
        auditLog.add(
            "click",
            "actor=screenleg #$number ${element.label} " +
                "target=${observation.targetPackage} " +
                "measured=${observation.foregroundPackage} tier=$tier",
            outcome?.name ?: "none",
        )
        if (outcome == ClickOutcome.REJECTED_IRREVERSIBLE) {
            val pending = confirmationGate.request(element, observation, System.currentTimeMillis())
            auditLog.add("confirm_request", "#$number ${element.label}", pending?.id?.toString() ?: "busy")
            return outcome to pending
        }
        return outcome to null
    }

    /** Human approval from the App UI: consumes confirmation once, then
     *  re-observes and clicks only if the same fingerprint still exists. */
    fun approvePending(id: Long): ClickOutcome {
        val pending = confirmationGate.approve(id, System.currentTimeMillis())
            ?: return ClickOutcome.REJECTED_STALE_OBSERVATION
        val observation = observe() ?: return ClickOutcome.REJECTED_NOT_CONNECTED
        val element = observation.elements.firstOrNull {
            it.identity.fingerprint() == pending.fingerprint
        } ?: return ClickOutcome.REJECTED_IDENTITY_CHANGED
        confirmedFingerprint = pending.fingerprint
        confirmedUntilMs = System.currentTimeMillis() + 30_000
        val req = enqueueFromObservation(observation, element.number)
            ?: return ClickOutcome.REJECTED_STALE_OBSERVATION
        val outcome = executeNext() ?: ClickOutcome.REJECTED_STALE_OBSERVATION
        confirmedFingerprint = null
        auditLog.add("confirm_approve_click", "#${element.number} ${element.label}", outcome.name)
        return outcome
    }

    fun rejectPending(id: Long): Boolean {
        val ok = confirmationGate.reject(id)
        auditLog.add("confirm_reject", id.toString(), ok.toString())
        return ok
    }

    fun pendingConfirmation(): PendingConfirmation? =
        confirmationGate.current(System.currentTimeMillis())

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
        // Password fields refuse input in every package, own App included.
        ScreenLegInputGate.rejection(element.password, element.editable)?.let {
            auditLog.add("input", "#$number", it)
            return it
        }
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
        confirmationGate.clear()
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

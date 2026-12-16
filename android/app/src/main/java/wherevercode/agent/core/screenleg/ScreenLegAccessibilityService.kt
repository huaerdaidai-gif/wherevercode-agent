package wherevercode.agent.core.screenleg

import android.accessibilityservice.AccessibilityService
import android.graphics.Rect
import android.view.accessibility.AccessibilityEvent
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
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
                out += NumberedElement(out.size + 1, identity, label, node.isPassword)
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
        if (!LowRiskAllowlist.isAllowed(request.label)) {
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

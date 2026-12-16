package wherevercode.agent.core.screenleg

import android.accessibilityservice.AccessibilityService
import android.graphics.Rect
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import java.util.concurrent.atomic.AtomicLong

/**
 * Screen-leg feasibility: eyes (numbered node tree of the target window) and
 * hand (click the element itself via ACTION_CLICK, never coordinates).
 *
 * R1 note: Android's accessibility API offers no atomic check-and-inject.
 * We narrow the race by re-observing and re-verifying identity immediately
 * before performAction on the fresh node instance, and refuse on any change.
 * The residual window is documented, not hidden.
 *
 * Collection-layer isolation (R2, partial): only the active window of the
 * target package is read; password node text is never collected.
 */
class ScreenLegAccessibilityService : AccessibilityService() {

    private val eventVersion = AtomicLong(0)
    val queue = ScreenLegActionQueue()

    @Volatile
    var targetPackage: String? = null

    override fun onServiceConnected() {
        instance = this
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        eventVersion.incrementAndGet()
    }

    override fun onInterrupt() {
        queue.emergencyStop()
    }

    override fun onDestroy() {
        queue.emergencyStop()
        if (instance === this) instance = null
        super.onDestroy()
    }

    /** Numbered elements of the target window, or null if not connected / wrong foreground. */
    fun observe(): Observation? {
        val target = targetPackage ?: return null
        val root = rootInActiveWindow ?: return null
        val foreground = root.packageName?.toString().orEmpty()
        if (foreground != target) return null
        val elements = mutableListOf<NumberedElement>()
        collect(root, target, elements)
        return Observation(
            targetPackage = target,
            foregroundPackage = foreground,
            windowId = root.windowId,
            version = eventVersion.get(),
            elements = elements,
        )
    }

    private fun collect(
        node: AccessibilityNodeInfo,
        target: String,
        out: MutableList<NumberedElement>,
    ) {
        val bounds = Rect().also { node.getBoundsInScreen(it) }
        val label = when {
            node.isPassword -> ""
            else -> (node.text?.toString()?.takeIf { it.isNotBlank() }
                ?: node.contentDescription?.toString().orEmpty())
        }
        if (bounds.width() > 0 && bounds.height() > 0 && (label.isNotBlank() || node.isClickable)) {
            val identity = NodeIdentity(
                packageName = node.packageName?.toString().orEmpty(),
                windowId = node.windowId,
                className = node.className?.toString().orEmpty(),
                text = if (node.isPassword) "" else node.text?.toString().orEmpty(),
                contentDescription = node.contentDescription?.toString().orEmpty(),
                viewIdResourceName = node.viewIdResourceName.orEmpty(),
                clickable = node.isClickable,
                enabled = node.isEnabled,
                checked = node.isChecked,
                selected = node.isSelected,
                bounds = "${bounds.left},${bounds.top},${bounds.right},${bounds.bottom}",
            )
            if (identity.packageName == target) {
                out += NumberedElement(
                    number = out.size + 1,
                    identity = identity,
                    label = label,
                    password = node.isPassword,
                )
            }
        }
        for (i in 0 until node.childCount) {
            node.getChild(i)?.let { collect(it, target, out) }
        }
    }

    /** Finds the live node matching [fingerprint] in a fresh traversal. */
    private fun findLiveNode(root: AccessibilityNodeInfo, target: String, fingerprint: String): AccessibilityNodeInfo? {
        val elements = mutableListOf<NumberedElement>()
        // Reuse the same numbering/identity rules, then walk again for the node.
        collect(root, target, elements)
        val match = elements.firstOrNull { it.identity.fingerprint() == fingerprint } ?: return null
        return findByIdentity(root, match.identity)
    }

    private fun findByIdentity(node: AccessibilityNodeInfo, identity: NodeIdentity): AccessibilityNodeInfo? {
        val bounds = Rect().also { node.getBoundsInScreen(it) }
        val boundsText = "${bounds.left},${bounds.top},${bounds.right},${bounds.bottom}"
        val same = node.packageName?.toString().orEmpty() == identity.packageName &&
            node.windowId == identity.windowId &&
            node.className?.toString().orEmpty() == identity.className &&
            (if (node.isPassword) "" else node.text?.toString().orEmpty()) == identity.text &&
            node.contentDescription?.toString().orEmpty() == identity.contentDescription &&
            node.viewIdResourceName.orEmpty() == identity.viewIdResourceName &&
            boundsText == identity.bounds
        if (same) return node
        for (i in 0 until node.childCount) {
            node.getChild(i)?.let { findByIdentity(it, identity)?.let { found -> return found } }
        }
        return null
    }

    /**
     * Executes one queued click with last-moment identity re-verification.
     * Refuses (never guesses coordinates) if the element changed.
     */
    fun executeNext(): ClickOutcome? {
        if (queue.isStopped()) return ClickOutcome.REJECTED_STOPPED
        if (queue.isFrozen()) return ClickOutcome.REJECTED_FROZEN
        val request = queue.takeNext() ?: return null
        val outcome = performClick(request)
        queue.complete(request.id, outcome)
        return outcome
    }

    private fun performClick(request: ClickRequest): ClickOutcome {
        val target = targetPackage ?: return ClickOutcome.REJECTED_NOT_CONNECTED
        val root = rootInActiveWindow ?: return ClickOutcome.REJECTED_NOT_CONNECTED
        if (root.packageName?.toString().orEmpty() != target) {
            return ClickOutcome.REJECTED_WRONG_PACKAGE
        }
        // Last-moment re-verification on a fresh traversal (R1 narrowing).
        val live = findLiveNode(root, target, request.expectedFingerprint)
            ?: return ClickOutcome.REJECTED_IDENTITY_CHANGED
        if (!live.isClickable || !live.isEnabled) return ClickOutcome.REJECTED_NOT_CLICKABLE
        val ok = live.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        return if (ok) ClickOutcome.CLICKED else ClickOutcome.REJECTED_PERFORM_FAILED
    }

    companion object {
        @Volatile
        var instance: ScreenLegAccessibilityService? = null
            private set

        fun isConnected(): Boolean = instance != null
    }
}

package wherevercode.agent.core.screenleg

import android.accessibilityservice.AccessibilityService
import android.app.ActivityManager
import android.app.NotificationManager
import android.app.usage.StorageStatsManager
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.Process
import android.os.storage.StorageManager
import android.bluetooth.BluetoothAdapter
import android.net.Uri
import android.net.wifi.WifiManager
import android.provider.Settings
import android.graphics.Rect
import android.view.View
import android.view.accessibility.AccessibilityEvent
import android.os.SystemClock
import android.content.Intent
import android.os.PowerManager
import android.media.AudioManager
import android.view.KeyEvent
import android.content.Context
import android.content.IntentFilter
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.net.ConnectivityManager
import android.nfc.NfcAdapter
import android.net.NetworkCapabilities
import android.os.BatteryManager
import android.os.Environment
import android.os.StatFs
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import org.json.JSONObject
import android.view.accessibility.AccessibilityNodeInfo
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import android.graphics.Bitmap
import androidx.annotation.RequiresApi
import android.os.Build
import android.view.Display
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions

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

    // Window epoch: structural invalidation only (click freshness gate).
    // Content revision: every target content event, diagnostics only.
    // Splitting them is the 2026-12-27 fix for click always stale under
    // WebView/live-feed content churn (GPT C-enhanced review).
    private val windowEpoch = AtomicLong(0)
    private val contentRevision = AtomicLong(0)
    private val pendingIdentities = mutableMapOf<Long, NodeIdentity>()
    val auditLog = ScreenAuditLog()
    // The gate audits approve/reject/expire/clear itself, at transition
    // time, so no confirmation can disappear without a record.
    val confirmationGate = ConfirmationGate { action, detail, outcome ->
        auditLog.add(action, detail, outcome)
    }
    private val handler = Handler(Looper.getMainLooper())
    private val approvedCoordinator = ApprovedExecutionCoordinator(confirmationGate)
    // The approved-action protocol itself (claim/enqueue/begin/inject/
    // finish) lives in ApprovedInjectionExecutor so it is unit-testable
    // against the real gate and queue; this service only supplies the
    // Android-bound edges (observe, enqueue, live-node injection).
    private val approvedExecutor = ApprovedInjectionExecutor(
        confirmationGate,
        { if (::queue.isInitialized) queue else null },
        { action, detail, outcome -> auditLog.add(action, detail, outcome) },
        System::currentTimeMillis,
    )
    /** Full, untruncated result of the last approve/reject, shown on the
     *  diagnostics page via statusLine() (polls every 3s) and screen_status. */
    @Volatile var lastApproveResult: String? = null
        private set
    @Volatile private var confirmedFingerprint: String? = null
    @Volatile private var confirmedUntilMs: Long = 0
    // Human-armed state for raw coordinate gestures / launch of other
    // Apps (review 43e05589). Armed only from the diagnostics page
    // always-on switch; the agent cannot arm it through the host
    // channel. In-memory only: process death / service reconnect
    // starts disarmed; switch OFF, emergency stop, interrupt,
    // destroy and reconnect all disarm. Arm and disarm transitions
    // audit through the state itself.
    private val rawControlArm = RawControlArmState { action, detail, outcome ->
        auditLog.add(action, detail, outcome)
    }

    // Sole service entry for human raw-control arming; the
    // MainActivity switch and onServiceConnected delegate through
    // it so the wiring is unit-tested at entry level.
    private val rawControlEntry = RawControlServiceEntry(rawControlArm)

    /** Diagnostics-page always-on switch ON (human only; element
     *  approval must never call this, review 2d762558): arms
     *  always-on with no TTL via armAlwaysOnByHuman. */
    fun armRawControlAlwaysOnByHuman() {
        rawControlEntry.armAlwaysOnByHuman()
    }

    /** Diagnostics-page always-on switch OFF: immediate clear via
     *  disarmByHumanSwitch, audited once; no emergency-stop route. */
    fun disarmRawControlAlwaysOnByHumanSwitch() {
        rawControlEntry.disarmByHumanSwitch()
    }

    /** Legacy finite human entry ONLY: 60s TTL window that
     *  auto-expires. Kept with its original semantics and NOT
     *  wired to the always-on switch (review round 3). */
    fun armRawControlByHuman() {
        rawControlEntry.armFiniteByHuman()
    }

    /** Legacy disarm companion: direct clear + audit once. */
    fun disarmRawControlByHuman() {
        rawControlEntry.disarmByHumanSwitch()
    }

    /** Current switch state for the diagnostics page ON/OFF UI. */
    fun rawControlAlwaysOn(): Boolean = rawControlEntry.isAlwaysOn()

    private fun rawControlArmed(): Boolean = rawControlEntry.isArmed()

    private fun measuredForegroundPackage(): String? =
        try { rootInActiveWindow?.packageName?.toString() } catch (e: Exception) { null }
    lateinit var queue: ScreenLegActionQueue
        private set

    @Volatile
    var targetPackage: String? = null
        private set

    /** Full reason/counters of the last observe(), success or failure. */
    @Volatile var lastObserveDiagnostics: String = "never observed"
        private set

    override fun onServiceConnected() {
        // Real lifecycle callback -> service entry -> lifecycle
        // clear: no arm residual across (re)connect, a human
        // must re-arm from the diagnostics page.
        rawControlEntry.onServiceConnected()
        pendingIdentities.clear()
        queue = ScreenLegActionQueue(ScreenLegJournal(File(filesDir, "screen-leg-journal.log")))
        instance = this
    }

    @Volatile private var lastKnownWindowId: Int = -1

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        val target = targetPackage ?: return
        val type = event?.eventType ?: return
        // WINDOWS_CHANGED is global: the covering/vanishing window is
        // usually NOT the target package, so package-filtering it (the
        // first epoch cut) missed occlusion and window loss. Verify the
        // live windows snapshot instead: target window gone, covered
        // (picker refusal) or a different windowId advances the epoch.
        if (type == ScreenLegEpochPolicy.TYPE_WINDOWS_CHANGED) {
            val root = rootForTarget(target)
            if (root == null || root.windowId != lastKnownWindowId) {
                windowEpoch.incrementAndGet()
                lastKnownWindowId = root?.windowId ?: -1
            }
            return
        }
        // Content refresh advances only contentRevision; structural
        // target window-state changes advance the epoch gate.
        if (event.packageName?.toString() == target) {
            contentRevision.incrementAndGet()
            if (ScreenLegEpochPolicy.isStructural(type)) {
                windowEpoch.incrementAndGet()
            }
            // An approved action armed from the diagnostics page executes
            // as soon as the user is back on a page showing its element.
            maybeExecuteApprovedAsync()
        }
    }

    override fun onInterrupt() {
        if (::queue.isInitialized) queue.emergencyStop()
        confirmationGate.clear("interrupt")
        RawControlLifecycle.onInterrupt(rawControlArm)
        pendingIdentities.clear()
    }

    override fun onDestroy() {
        if (::queue.isInitialized) queue.emergencyStop()
        confirmationGate.clear("destroy")
        RawControlLifecycle.onDestroy(rawControlArm)
        pendingIdentities.clear()
        targetPackage = null
        if (instance === this) instance = null
        super.onDestroy()
    }

    /** Authorization fence: switching target cancels queued work and voids observations. */
    fun setTargetPackage(pkg: String?) {
        if (pkg == targetPackage) return
        targetPackage = pkg
        windowEpoch.incrementAndGet()
        if (::queue.isInitialized) queue.retarget()
        // A confirmation bound to the old target must not survive the switch.
        confirmationGate.clear("retarget")
        pendingIdentities.clear()
    }

    /** Root of the target package's window, focus window or not. */
    private fun rootForTarget(target: String): AccessibilityNodeInfo? {
        val activeRoot = rootInActiveWindow
        // Single snapshot: root and candidate stay paired even if
        // windows appear/vanish between calls (IME/dialog churn).
        // Rootless windows still enter candidates (packageName="")
        // so their type/layer/bounds join the covered judgement.
        val snapshot = try {
            windows.map { win ->
                val root = win.root
                val b = Rect()
                if (root != null) root.getBoundsInScreen(b)
                else win.getBoundsInScreen(b)
                root to WindowCandidate(
                    packageName = root?.packageName?.toString().orEmpty(),
                    isActive = win.isActive,
                    isFocused = win.isFocused,
                    area = b.width().toLong() * b.height().toLong(),
                    type = win.type,
                    layer = win.layer,
                    left = b.left, top = b.top,
                    right = b.right, bottom = b.bottom,
                )
            }
        } catch (_: Exception) { emptyList() }
        val picked = ScreenLegWindowPicker.pick(
            snapshot.map { it.second }, target)
        if (picked >= 0) return snapshot[picked].first
        // Fallback only when window enumeration is unavailable;
        // a covered target (picker refusal) must stay refused.
        if (snapshot.isNotEmpty()) return null
        return activeRoot?.takeIf { it.packageName?.toString() == target }
    }

    fun observe(): Observation? {
        // Epoch first: root selection and traversal must belong to the
        // same structural generation as the stamped observation.
        val epochAtStart = windowEpoch.get()
        val target = targetPackage ?: run {
            lastObserveDiagnostics = "no target package set"; return null
        }
        // rootInActiveWindow is the focus window: an IME/system dialog
        // can hold it while the target App is visibly foreground (319:
        // connected=true, observe empty). Enumerate interactive
        // windows and pick the target package's window instead.
        val windowPkgs = try {
            windows.mapNotNull { it.root?.packageName?.toString() }
        } catch (_: Exception) { emptyList() }
        val root = rootForTarget(target) ?: run {
            lastObserveDiagnostics =
                "no window for target=$target; active=" +
                "${rootInActiveWindow?.packageName} windows=" +
                windowPkgs.joinToString(",")
            return null
        }
        val candidates = windowPkgs
        val foreground = root.packageName?.toString().orEmpty()
        if (foreground != target) {
            lastObserveDiagnostics =
                "picked window package=$foreground != target=$target"
            return null
        }
        val elements = mutableListOf<NumberedElement>()
        val counters = intArrayOf(0, 0, 0) // visited, invisible-skipped, package-skipped
        val started = SystemClock.elapsedRealtime()
        collect(root, target, elements, depth = 0,
            deadline = started + COLLECT_BUDGET_MS, visited = counters)
        if (windowEpoch.get() != epochAtStart ||
            rootForTarget(target)?.windowId != root.windowId) {
            // Window switched/vanished/was covered mid-traversal: mixed
            // snapshot, refuse it rather than binding numbers across
            // two windows.
            lastObserveDiagnostics = "window epoch/root changed during observe"
            return null
        }
        lastKnownWindowId = root.windowId
        val diag = "root_package=$foreground root_visible=${root.isVisibleToUser} " +
            "root_children=${root.childCount} visited=${counters[0]} " +
            "invisible_skipped=${counters[1]} package_skipped=${counters[2]} " +
            "elements=${elements.size} elapsed_ms=${SystemClock.elapsedRealtime() - started} " +
            "windows=${candidates.joinToString(",")}"
        lastObserveDiagnostics = diag
        return Observation(target, foreground, root.windowId,
            epochAtStart, elements, diag,
            contentRevision = contentRevision.get(),
            observedAtMs = SystemClock.elapsedRealtime())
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
        // Invisible ancestor must not prune the whole subtree (319:
        // root flagged invisible zeroed the observation while the App
        // was visibly foreground). Skip collecting this node, still
        // recurse; an element itself must be visible to be listed.
        val visible = node.isVisibleToUser
        if (!visible && visited.size > 1) visited[1]++
        if (visible) {
            val bounds = Rect().also { node.getBoundsInScreen(it) }
            val label = labelOf(node)
            if (bounds.width() > 0 && bounds.height() > 0 && (label.isNotBlank() || node.isClickable)) {
                val identity = identityOf(node, bounds)
                if (identity.packageName == target) {
                    out += NumberedElement(out.size + 1, identity, label, node.isPassword, node.isEditable, node.isScrollable)
                } else if (visited.size > 2) {
                    visited[2]++
                }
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
        val bounds = Rect().also { node.getBoundsInScreen(it) }
        if (node.isVisibleToUser && identityOf(node, bounds) == expected) out += node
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
        if (observation.version != windowEpoch.get()) return null
        if (!ScreenLegEpochPolicy.isFresh(
                observation.observedAtMs, SystemClock.elapsedRealtime())) return null
        if (observation.foregroundPackage != targetPackage) return null
        val root = rootForTarget(observation.targetPackage) ?: return null
        if (root.windowId != observation.windowId) return null
        if (pendingIdentities.size >= ScreenLegActionQueue.MAX_QUEUE) return null
        return queue.enqueue(
            elementNumber = element.number,
            expectedFingerprint = element.identity.fingerprint(),
            observationVersion = observation.version,
            windowId = observation.windowId,
            targetPackage = observation.targetPackage,
            label = element.label,
            nowElapsedMs = SystemClock.elapsedRealtime(),
            observedAtMs = observation.observedAtMs,
        ).also { if (it != null) pendingIdentities[it.id] = element.identity }
    }


    fun executeNext(): ClickOutcome? {
        if (!::queue.isInitialized) return ClickOutcome.REJECTED_NOT_CONNECTED
        if (queue.isStopped()) return ClickOutcome.REJECTED_STOPPED
        if (queue.isFrozen()) return ClickOutcome.REJECTED_FROZEN
        val request = queue.takeNext() ?: return null
        return executeTaken(request)
    }

    /**
     * Execute exactly the queued request [request] (the approved-action
     * path), never whatever happens to be at the head of the queue.
     * The approved executor already reserved running for this exact
     * request before consuming the approval, so takeQueued here is an
     * idempotent re-take of that reservation. Returns null only if
     * the request does not hold running (stopped/frozen above, or an
     * ordinary execution owns the queue); the caller maps that to a
     * refusal and no injection happens.
     */
    private fun executeQueued(request: ClickRequest): ClickOutcome? {
        if (!::queue.isInitialized) return ClickOutcome.REJECTED_NOT_CONNECTED
        if (queue.isStopped()) return ClickOutcome.REJECTED_STOPPED
        if (queue.isFrozen()) return ClickOutcome.REJECTED_FROZEN
        val taken = queue.takeQueued(request.id) ?: return null
        return executeTaken(taken)
    }

    private fun executeTaken(request: ClickRequest): ClickOutcome {
        val identity = pendingIdentities.remove(request.id)
        val outcome = if (identity == null) {
            ClickOutcome.REJECTED_IDENTITY_CHANGED
        } else {
            performClick(request, identity)
        }
        // Post-verify (2026-12-27, GPT round 2): a generic click has
        // no credible business post-state signal. Fingerprint gone,
        // epoch moved or a truncated re-observe can all be content
        // churn, so none of them confirms CLICKED. Accepted injection
        // is CLICKED_UNCONFIRMED -- injected, result unknown, frozen
        // until a human verifies and resets; never auto-retried.
        val verified = if (outcome == ClickOutcome.CLICKED) {
            auditLog.add("click_unconfirmed",
                "#${request.elementNumber} label_len=${request.label.length}",
                "已注入，结果未知：待人工核验后 screen_reset 恢复，未自动重试")
            ScreenLegEpochPolicy.postVerify(
                performAccepted = true, credibleEvidence = false)
        } else outcome
        queue.complete(request.id, verified)
        return verified
    }


    private fun performClick(request: ClickRequest, expected: NodeIdentity): ClickOutcome {
        val target = targetPackage ?: return ClickOutcome.REJECTED_NOT_CONNECTED
        if (request.targetPackage != target) return ClickOutcome.REJECTED_WRONG_PACKAGE
        // P0-6: window epoch must still be current (structural gate;
        // content churn no longer stales). Queue TTL bounds the rest.
        if (request.observationVersion != windowEpoch.get()) {
            return ClickOutcome.REJECTED_STALE_OBSERVATION
        }
        val nowElapsed = SystemClock.elapsedRealtime()
        if (!ScreenLegEpochPolicy.isFresh(request.observedAtMs, nowElapsed) ||
            !ScreenLegEpochPolicy.isFresh(request.enqueuedAtMs, nowElapsed)) {
            return ClickOutcome.REJECTED_STALE_OBSERVATION
        }
        if (expected.fingerprint() != request.expectedFingerprint) {
            return ClickOutcome.REJECTED_IDENTITY_CHANGED
        }
        val root = rootForTarget(target) ?: return ClickOutcome.REJECTED_NOT_CONNECTED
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
        // Final pre-inject recheck: epoch, target window existence/
        // occlusion (picker) and live node state may have moved since
        // the checks above; refuse rather than inject into a changed
        // surface. Nothing has been injected yet at this point.
        if (windowEpoch.get() != request.observationVersion ||
            rootForTarget(target)?.windowId != request.windowId ||
            !live.isVisibleToUser || !live.isClickable || !live.isEnabled) {
            return ClickOutcome.REJECTED_STALE_OBSERVATION
        }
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
            "last_observe=[$lastObserveDiagnostics] " +
            "stopped=${q?.isStopped()} frozen=${q?.isFrozen()} queued=${q?.queuedCount()} " +
            "raw_control_armed=${rawControlArmed()} " +
            "raw_control_always_on=${rawControlArm.isAlwaysOn()} " +
            (if (q?.isFrozen() == true)
                "冻结原因：已注入结果未知（或注入中崩溃），人工核验后 screen_reset 恢复；" +
                "未注入的拒绝不冻结。 " else "") +
            "pending_confirmation=${pending?.let { "${it.id}:${it.label}" } ?: "none"} " +
            "approved_armed=${armed?.let {
                "${it.id}:${it.label}（已批准，回到原页面自动执行，" +
                    "剩余${(confirmationGate.approvedExpiresAtMs() - now) / 1000}秒）"
            } ?: confirmationGate.injecting()?.let {
                "${it.id}:${it.label}（注入已开始，结果待审计）"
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
        // Audit every click attempt: actor, element, label length, measured and
        // claimed package, gate tier and outcome (own-App direct clicks
        // are audited exactly like confirmation-gated ones).
        val tier = if (ScreenLegClickGate.isOwnAppDirect(
                observation.foregroundPackage, observation.targetPackage,
            )
        ) "own-direct" else "confirmation-gated"
        auditLog.add(
            "click",
            "actor=screenleg #$number label_len=${element.label.length} " +
                "target=${observation.targetPackage} " +
                "measured=${observation.foregroundPackage} tier=$tier",
            outcome?.name ?: "none",
        )
        if (outcome == ClickOutcome.REJECTED_IRREVERSIBLE) {
            val pending = confirmationGate.request(element, observation, System.currentTimeMillis())
            auditLog.add("confirm_request",
                "#$number label_len=${element.label.length}",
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
            val msg = "批准失败 id=$id：${e.javaClass.simpleName}"
            auditLog.add("confirm_approve_click", "id=$id",
                "ERROR ${e.javaClass.simpleName}")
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
        rawControlArm.onElementApproved()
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
                "id=${pending.id} #${pending.elementNumber} " +
                    "label_len=${pending.label.length}",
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
                "id=${armed.id} #${armed.elementNumber} " +
                    "label_len=${armed.label.length}",
                "SPAWN_FAILED ${e.javaClass.simpleName}")
            lastApproveResult = "已批准 id=${armed.id}「${armed.label}」执行线程启动失败：" +
                "${e.javaClass.simpleName}（仍在武装期内，回到原页面自动重试）"
        }
    }

    /**
     * One execution attempt for an armed approved action, delegated to
     * [ApprovedInjectionExecutor] (the service-level protocol: atomic
     * claim, enqueue, atomic queue reservation for the exact request,
     * beginApprovedInjection linearization, injection, token finish;
     * a lost reservation keeps the approval armed instead of consuming
     * it). This service supplies only the Android edges:
     * observe, enqueue from that observation, dropping a queued
     * request, and injecting exactly that request with the human
     * confirmation fingerprint armed for performClick's gate.
     */
    private fun executeApprovedAttempt(
        pending: PendingConfirmation,
        fromApprove: Boolean,
    ): ApprovedAttemptResult = approvedExecutor.executeAttempt(
        pending, fromApprove,
        observe = { observe() },
        enqueue = { observation, element ->
            enqueueFromObservation(observation, element.number)
        },
        dropQueued = { req ->
            if (::queue.isInitialized) queue.cancelQueued(req.id)
            pendingIdentities.remove(req.id)
        },
        inject = { req ->
            confirmedFingerprint = pending.fingerprint
            confirmedUntilMs = System.currentTimeMillis() + 30_000
            try {
                executeQueued(req) ?: ClickOutcome.REJECTED_STALE_OBSERVATION
            } finally {
                // Never leave a confirmed fingerprint behind to bypass
                // the next confirmation.
                confirmedFingerprint = null
                confirmedUntilMs = 0
            }
        },
    )

    fun rejectPending(id: Long): Boolean {
        // The gate audits confirm_reject / confirm_approve_cancelled itself.
        val ok = confirmationGate.reject(id)
        lastApproveResult = when {
            ok -> "已拒绝/取消 id=$id（未执行，confirm_reject 已落审计）"
            confirmationGate.injecting()?.id == id ->
                "取消太晚 id=$id：注入已开始，无法撤回，结果以审计 confirm_approve_click 为准"
            else -> "拒绝未生效 id=$id：待确认不存在或已过期（已落审计）"
        }
        return ok
    }

    fun pendingConfirmation(): PendingConfirmation? =
        confirmationGate.current(System.currentTimeMillis())

    fun approvedConfirmation(): PendingConfirmation? =
        confirmationGate.approved(System.currentTimeMillis())

    private fun liveElement(number: Int): Pair<Observation, AccessibilityNodeInfo>? {
        val observation = observe() ?: return null
        val element = observation.byNumber(number) ?: return null
        val root = rootForTarget(observation.targetPackage) ?: return null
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

    /**
     * Raw gesture/key gate, same tiering as coordinate tap/swipe:
     * measured foreground must match the claimed target and any
     * non-own package needs the human raw-control arm (emergency
     * stop clears it). A live irreversible confirmation blocks raw
     * gestures/keys outright so they cannot tap/submit through it.
     * Returns the refusal outcome, or null when allowed.
     */
    private fun rawGestureBlock(auditAction: String, detail: String): String? {
        ScreenGestures.confirmationBlock(
            pendingConfirmation() != null,
            approvedConfirmation() != null)?.let {
            auditLog.add(auditAction, detail, it)
            return it
        }
        if (!RawGlobalActionGate.gestureAllowed(
                measuredForegroundPackage(), targetPackage, rawControlArmed())) {
            auditLog.add(auditAction, detail, "REJECTED_CONFIRMATION_REQUIRED")
            return "REJECTED_CONFIRMATION_REQUIRED"
        }
        return null
    }

    /** Dispatch 2-10 synchronized swipe paths as one multi-touch gesture. */
    fun multiSwipe(strokes: List<List<Float>>, durationMs: Long? = null): String {
        val dm = resources.displayMetrics
        if (!ScreenGestures.validMultiSwipe(
                strokes, dm.widthPixels, dm.heightPixels)) {
            return "REJECTED_BAD_COORDINATES"
        }
        rawGestureBlock("multi_swipe", "paths=${strokes.size}")?.let {
            return it
        }
        val duration = ScreenGestures.clampMultiDuration(durationMs)
        val gestureBuilder = GestureDescription.Builder()
        strokes.forEach { points ->
            val path = Path().apply {
                moveTo(points[0], points[1])
                lineTo(points[2], points[3])
            }
            gestureBuilder.addStroke(
                GestureDescription.StrokeDescription(path, 0, duration))
        }
        val ok = dispatchGesture(gestureBuilder.build(), null, null)
        auditLog.add("multi_swipe", "paths=${strokes.size}", ok.toString())
        return if (ok) "DISPATCHED" else "REJECTED_PERFORM_FAILED"
    }

    /**
     * screen_gesture: long_press/double_tap/drag/pinch raw
     * coordinate gestures (ScreenGestures.plan owns geometry and
     * duration clamping). Returns outcome to clamped duration.
     */
    fun screenGesture(
        req: ScreenGestures.GestureRequest,
    ): Pair<String, Long?> {
        val dm = resources.displayMetrics
        val plan = ScreenGestures.plan(req, dm.widthPixels, dm.heightPixels)
            ?: return "REJECTED_BAD_COORDINATES" to null
        val label = ScreenGestures.gestureOpName(req.op)
        rawGestureBlock("gesture", label)?.let { return it to plan.durationMs }
        if (!ScreenGestures.validStrokeChain(plan.strokes)) {
            return "REJECTED_BAD_COORDINATES" to null
        }
        val builder = GestureDescription.Builder()
        var previous: GestureDescription.StrokeDescription? = null
        for (stroke in plan.strokes) {
            val path = Path()
            stroke.points.forEachIndexed { index, point ->
                if (index == 0) path.moveTo(point.x, point.y)
                else path.lineTo(point.x, point.y)
            }
            // A continued stroke MUST be derived from the previous
            // StrokeDescription via continueStroke (same finger,
            // held down); a fresh StrokeDescription would lift the
            // finger and break drag hold-then-move.
            val description = if (stroke.continued) {
                val prev = previous
                    ?: return "REJECTED_BAD_COORDINATES" to null
                prev.continueStroke(path, stroke.startMs,
                    stroke.durationMs, stroke.willContinue)
            } else {
                GestureDescription.StrokeDescription(
                    path, stroke.startMs, stroke.durationMs,
                    stroke.willContinue)
            }
            builder.addStroke(description)
            previous = description
        }
        val ok = dispatchGesture(builder.build(), null, null)
        auditLog.add("gesture", "$label duration_ms=${plan.durationMs}",
            ok.toString())
        return (if (ok) "DISPATCHED" else "REJECTED_PERFORM_FAILED") to
            plan.durationMs
    }

    /**
     * screen_key: enter/backspace/tab/delete/space, cursor_left/
     * cursor_right/line_home/line_end/select_all, paste/copy/cut
     * and dpad_up/down/left/right/center on the focused field of
     * the target window, via accessibility actions only (no IME
     * injection, no KeyEvent synthesis -- hardware keys cannot be
     * forged without the signature INJECT_EVENTS permission).
     * Password fields refuse every key before their text is ever
     * read. Text keys rewrite the field through ACTION_SET_TEXT at
     * the live selection; cursor/line/select_all only move the
     * selection; paste/copy/cut are node actions (refused when the
     * node does not offer them); dpad rides the API 33+ global
     * actions; single-line enter uses ACTION_IME_ENTER (API 30+,
     * explicit refusal below or when the field does not offer it);
     * tab moves input focus to the next focusable node in target.
     * Audit carries the op name only, never field text.
     */
    fun screenKey(op: ScreenGestures.KeyOp): String {
        val label = ScreenGestures.keyOpName(op)
        rawGestureBlock("key", label)?.let { return it }
        if (ScreenGestures.isDpad(op)) {
            val name = ScreenGestures.dpadGlobalName(op)!!
            val outcome = ScreenGlobalApp.executeGlobal(
                name, allowed = true,
                object : ScreenGlobalApp.GlobalBackend {
                    override val sdkInt: Int = Build.VERSION.SDK_INT
                    override fun perform(actionConstant: Int): Boolean =
                        performGlobalAction(actionConstant)
                }).outcome
            auditLog.add("key", label, outcome)
            return outcome
        }
        val target = targetPackage ?: return "REJECTED_CONFIRMATION_REQUIRED"
        val root = rootForTarget(target)
            ?: return "REJECTED_IDENTITY_CHANGED"
        val focused = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
            ?: return "REJECTED_NO_FOCUSED_FIELD"
        if (focused.packageName?.toString() != target) {
            auditLog.add("key", label, "REJECTED_WRONG_PACKAGE")
            return "REJECTED_WRONG_PACKAGE"
        }
        ScreenGestures.keyRejection(
            op, focused.isPassword, focused.isEditable)?.let {
            auditLog.add("key", label, it)
            return it
        }
        val textOp = when (op) {
            ScreenGestures.KeyOp.PASTE ->
                ScreenInputSystem.TextAction.PASTE
            ScreenGestures.KeyOp.COPY ->
                ScreenInputSystem.TextAction.COPY
            ScreenGestures.KeyOp.CUT ->
                ScreenInputSystem.TextAction.CUT
            ScreenGestures.KeyOp.SELECT_ALL ->
                ScreenInputSystem.TextAction.SELECT_ALL
            else -> null
        }
        if (textOp != null) {
            val outcome = performTextAction(focused, textOp)
            auditLog.add("key", label, outcome)
            return outcome
        }
        val plan = if (op == ScreenGestures.KeyOp.TAB) {
            ScreenGestures.KeyPlan.FocusNext
        } else {
            ScreenGestures.planKey(
                op, focused.text?.toString().orEmpty(),
                focused.textSelectionStart, focused.textSelectionEnd,
                focused.isMultiLine)
        }
        val outcome = when (plan) {
            is ScreenGestures.KeyPlan.Reject -> plan.code
            ScreenGestures.KeyPlan.FocusNext -> {
                val next = focused.focusSearch(
                    View.FOCUS_FORWARD)
                when {
                    next == null -> "REJECTED_NO_NEXT_FOCUS"
                    next.packageName?.toString() != target ->
                        "REJECTED_WRONG_PACKAGE"
                    next.performAction(
                        AccessibilityNodeInfo.ACTION_FOCUS) -> "DONE"
                    else -> "REJECTED_PERFORM_FAILED"
                }
            }
            ScreenGestures.KeyPlan.ImeEnter -> when {
                Build.VERSION.SDK_INT < 30 -> "REJECTED_UNSUPPORTED_API"
                focused.actionList.none {
                    it.id == AccessibilityNodeInfo.AccessibilityAction
                        .ACTION_IME_ENTER.id
                } -> "REJECTED_IME_ENTER_UNAVAILABLE"
                focused.performAction(
                    AccessibilityNodeInfo.AccessibilityAction
                        .ACTION_IME_ENTER.id) -> "DONE"
                else -> "REJECTED_PERFORM_FAILED"
            }
            is ScreenGestures.KeyPlan.Selection -> {
                val selArgs = Bundle().apply {
                    putInt(AccessibilityNodeInfo
                        .ACTION_ARGUMENT_SELECTION_START_INT, plan.start)
                    putInt(AccessibilityNodeInfo
                        .ACTION_ARGUMENT_SELECTION_END_INT, plan.end)
                }
                if (focused.performAction(
                        AccessibilityNodeInfo.ACTION_SET_SELECTION,
                        selArgs)) "DONE"
                else "REJECTED_PERFORM_FAILED"
            }
            is ScreenGestures.KeyPlan.SetText -> {
                val setArgs = Bundle().apply {
                    putCharSequence(
                        AccessibilityNodeInfo
                            .ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,
                        plan.text)
                }
                if (!focused.performAction(
                        AccessibilityNodeInfo.ACTION_SET_TEXT, setArgs)) {
                    "REJECTED_PERFORM_FAILED"
                } else {
                    val selArgs = Bundle().apply {
                        putInt(AccessibilityNodeInfo
                            .ACTION_ARGUMENT_SELECTION_START_INT,
                            plan.cursor)
                        putInt(AccessibilityNodeInfo
                            .ACTION_ARGUMENT_SELECTION_END_INT,
                            plan.cursor)
                    }
                    if (focused.performAction(
                            AccessibilityNodeInfo.ACTION_SET_SELECTION,
                            selArgs)) "DONE"
                    else "DONE_SELECTION_UNCONFIRMED"
                }
            }
        }
        auditLog.add("key", label, outcome)
        return outcome
    }

    /**
     * screen_input: set/append/insert_at_cursor/clear on an editable
     * element (ScreenInputSystem.planInput). Password fields are
     * refused before their text is read; clear needs confirm=true
     * and an empty set is refused so it cannot bypass that gate.
     * Audit carries element/mode/length only, never the text.
     */
    fun inputText(
        number: Int,
        text: String,
        mode: ScreenInputSystem.InputMode =
            ScreenInputSystem.InputMode.SET,
        confirm: Boolean = false,
    ): String {
        val modeName = ScreenInputSystem.inputModeName(mode)
        val observation = observe() ?: return "REJECTED_NOT_CONNECTED"
        val element = observation.byNumber(number)
            ?: return "REJECTED_IDENTITY_CHANGED"
        ScreenLegInputGate.rejection(element.password, element.editable)?.let {
            auditLog.add("input", "#$number $modeName", it)
            return it
        }
        val (_, node) = liveElement(number)
            ?: return "REJECTED_IDENTITY_CHANGED"
        if (node.isPassword || !node.isEditable) {
            val code = if (node.isPassword) {
                "REJECTED_PASSWORD_FIELD"
            } else {
                "REJECTED_NOT_EDITABLE"
            }
            auditLog.add("input", "#$number $modeName", code)
            return code
        }
        val plan = ScreenInputSystem.planInput(
            mode, text, confirm,
            node.text?.toString().orEmpty(),
            node.textSelectionStart, node.textSelectionEnd)
        val outcome = when (plan) {
            is ScreenInputSystem.InputPlan.Reject -> plan.code
            is ScreenInputSystem.InputPlan.SetText -> {
                val args = Bundle().apply {
                    putCharSequence(
                        AccessibilityNodeInfo
                            .ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,
                        plan.text)
                }
                if (!node.performAction(
                        AccessibilityNodeInfo.ACTION_SET_TEXT, args)) {
                    "REJECTED_PERFORM_FAILED"
                } else {
                    val selArgs = Bundle().apply {
                        putInt(AccessibilityNodeInfo
                            .ACTION_ARGUMENT_SELECTION_START_INT,
                            plan.cursor)
                        putInt(AccessibilityNodeInfo
                            .ACTION_ARGUMENT_SELECTION_END_INT,
                            plan.cursor)
                    }
                    val selected = node.performAction(
                        AccessibilityNodeInfo.ACTION_SET_SELECTION,
                        selArgs)
                    val done = when (mode) {
                        ScreenInputSystem.InputMode.SET -> "INPUT_SET"
                        ScreenInputSystem.InputMode.APPEND ->
                            "INPUT_APPENDED"
                        ScreenInputSystem.InputMode.INSERT_AT_CURSOR ->
                            "INPUT_INSERTED"
                        ScreenInputSystem.InputMode.CLEAR ->
                            "INPUT_CLEARED"
                    }
                    if (selected) done else done + "_SELECTION_UNCONFIRMED"
                }
            }
        }
        auditLog.add(
            "input", "#$number $modeName len=${text.length}", outcome)
        return outcome
    }

    /** Node paste/copy/cut/select_all; caller applied the gates. */
    private fun performTextAction(
        focused: AccessibilityNodeInfo,
        op: ScreenInputSystem.TextAction,
    ): String {
        val textLength = focused.text?.length ?: 0
        ScreenInputSystem.selectionRejection(
            op, focused.textSelectionStart, focused.textSelectionEnd,
            textLength)?.let { return it }
        if (op == ScreenInputSystem.TextAction.SELECT_ALL) {
            if (textLength > ScreenInputSystem.MAX_FIELD_CHARS) {
                return "REJECTED_TEXT_TOO_LARGE"
            }
            val selArgs = Bundle().apply {
                putInt(AccessibilityNodeInfo
                    .ACTION_ARGUMENT_SELECTION_START_INT, 0)
                putInt(AccessibilityNodeInfo
                    .ACTION_ARGUMENT_SELECTION_END_INT, textLength)
            }
            return if (focused.performAction(
                    AccessibilityNodeInfo.ACTION_SET_SELECTION, selArgs)) {
                "DONE"
            } else {
                "REJECTED_PERFORM_FAILED"
            }
        }
        val constant = ScreenInputSystem.nodeActionConstant(op)
            ?: return "REJECTED_BAD_ACTION"
        // Never fake it: a node that does not offer the action
        // (no selection, empty clipboard handling, OEM field)
        // refuses explicitly.
        if (focused.actionList.none { it.id == constant }) {
            return "REJECTED_ACTION_UNAVAILABLE"
        }
        return if (focused.performAction(constant)) "DONE"
        else "REJECTED_PERFORM_FAILED"
    }

    /**
     * screen_text_action: paste/copy/cut/select_all on the focused
     * field, same raw gate as screen_key. Audit: op only.
     */
    fun textAction(op: ScreenInputSystem.TextAction): String {
        val label = ScreenInputSystem.textActionName(op)
        rawGestureBlock("text_action", label)?.let { return it }
        val target = targetPackage
            ?: return "REJECTED_CONFIRMATION_REQUIRED"
        val root = rootForTarget(target)
            ?: return "REJECTED_IDENTITY_CHANGED"
        val focused = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
            ?: return "REJECTED_NO_FOCUSED_FIELD"
        if (focused.packageName?.toString() != target) {
            auditLog.add("text_action", label, "REJECTED_WRONG_PACKAGE")
            return "REJECTED_WRONG_PACKAGE"
        }
        ScreenInputSystem.textActionRejection(
            op, focused.isPassword, focused.isEditable)?.let {
            auditLog.add("text_action", label, it)
            return it
        }
        val outcome = performTextAction(focused, op)
        auditLog.add("text_action", label, outcome)
        return outcome
    }

    /**
     * screen_ime: status/show/hide via the accessibility
     * SoftKeyboardController (API 24+). Status is read-only: show
     * mode, whether an input-method window is visible, and the
     * default IME package. Show restores SHOW_MODE_AUTO (the IME
     * may still need a focused editable field to appear); hide sets
     * SHOW_MODE_HIDDEN, which persists until show -- semantics say
     * so. Show/hide need the device-global tier (own App foreground
     * direct, else human arm). No text is ever read or logged.
     */
    fun imeControl(op: ScreenInputSystem.ImeOp): JSONObject {
        val label = ScreenInputSystem.imeOpName(op)
        val out = JSONObject().put("op", label)
        if (Build.VERSION.SDK_INT < ScreenInputSystem.IME_MIN_SDK) {
            auditLog.add("ime", label, "REJECTED_UNSUPPORTED_API")
            return out.put("outcome", "REJECTED_UNSUPPORTED_API")
        }
        if (!ScreenInputSystem.imeAllowed(
                op, measuredForegroundPackage(), packageName,
                rawControlArmed())) {
            auditLog.add("ime", label, "REJECTED_CONFIRMATION_REQUIRED")
            return out.put(
                "outcome", "REJECTED_CONFIRMATION_REQUIRED")
        }
        val controller = softKeyboardController
        val outcome = when (op) {
            ScreenInputSystem.ImeOp.STATUS -> "DONE"
            ScreenInputSystem.ImeOp.SHOW -> {
                controller.setShowMode(
                    ScreenInputSystem.IME_SHOW_MODE_AUTO)
                out.put("semantics",
                    ScreenInputSystem.IME_SHOW_SEMANTICS)
                if (controller.showMode ==
                    ScreenInputSystem.IME_SHOW_MODE_AUTO) {
                    "DONE"
                } else {
                    "REJECTED_PERFORM_FAILED"
                }
            }
            ScreenInputSystem.ImeOp.HIDE -> {
                controller.setShowMode(
                    ScreenInputSystem.IME_SHOW_MODE_HIDDEN)
                out.put("semantics",
                    ScreenInputSystem.IME_HIDE_SEMANTICS)
                if (controller.showMode ==
                    ScreenInputSystem.IME_SHOW_MODE_HIDDEN) {
                    "DONE"
                } else {
                    "REJECTED_PERFORM_FAILED"
                }
            }
        }
        val imeWindowVisible = try {
            windows.any { win ->
                win.type ==
                    android.view.accessibility.AccessibilityWindowInfo
                        .TYPE_INPUT_METHOD
            }
        } catch (_: Exception) {
            false
        }
        val defaultIme = try {
            Settings.Secure.getString(
                contentResolver, Settings.Secure.DEFAULT_INPUT_METHOD)
        } catch (_: Exception) {
            null
        }
        auditLog.add("ime", label, outcome)
        return out.put("outcome", outcome)
            .put("show_mode", ScreenInputSystem.imeShowModeName(
                controller.showMode))
            .put("ime_window_visible", imeWindowVisible)
            .put("default_ime_package",
                defaultIme?.substringBefore('/') ?: JSONObject.NULL)
    }

    fun wakeToFront(): String {
        return try {
            val pm = getSystemService(POWER_SERVICE) as PowerManager
            @Suppress("DEPRECATION")
            val wl = pm.newWakeLock(
                PowerManager.SCREEN_BRIGHT_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP,
                "wherevercode:screenleg-wake")
            wl.acquire(10_000)
            val intent = packageManager.getLaunchIntentForPackage(packageName)
                ?: return "REJECTED_NO_LAUNCH_INTENT"
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or
                Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            startActivity(intent)
            auditLog.add("wake_front", packageName, "started")
            "DONE"
        } catch (e: Exception) {
            auditLog.add("wake_front", packageName, e.message ?: "error")
            "REJECTED_PERFORM_FAILED"
        }
    }

    /** Launch any installed App to foreground and retarget the leg to it. */
    fun launchApp(pkg: String): String {
        return try {
            val pm = getSystemService(POWER_SERVICE) as PowerManager
            @Suppress("DEPRECATION")
            val wl = pm.newWakeLock(
                PowerManager.SCREEN_BRIGHT_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP,
                "wherevercode:screenleg-launch")
            wl.acquire(10_000)
            val intent = packageManager.getLaunchIntentForPackage(pkg)
                ?: return "REJECTED_NO_LAUNCH_INTENT"
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or
                Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            startActivity(intent)
            setTargetPackage(pkg)
            auditLog.add("launch_app", pkg, "started")
            "DONE"
        } catch (e: Exception) {
            auditLog.add("launch_app", pkg, e.message ?: "error")
            "REJECTED_PERFORM_FAILED"
        }
    }

    /**
     * Force the display rotation. Requires WRITE_SECURE_SETTINGS
     * (granted via adb pm grant on sideload installs): auto-rotate is
     * disabled first, then the fixed user rotation is written. Any
     * SecurityException is reported as an explicit rejection --
     * never faked as success. Gate (fail-closed, same tiering as raw
     * gestures) is enforced by the caller in globalAction.
     */
    fun rotateScreen(rotation: Int): String {
        return try {
            val okAuto = Settings.System.putInt(
                contentResolver, Settings.System.ACCELEROMETER_ROTATION, 0)
            val okUser = Settings.System.putInt(
                contentResolver, Settings.System.USER_ROTATION, rotation)
            if (!okAuto || !okUser) return "REJECTED_PERFORM_FAILED"
            auditLog.add("rotate", rotation.toString(), "DONE")
            "DONE"
        } catch (e: SecurityException) {
            auditLog.add("rotate", rotation.toString(),
                "REJECTED_NO_PERMISSION")
            "REJECTED_NO_PERMISSION"
        } catch (e: Exception) {
            auditLog.add("rotate", rotation.toString(),
                e.message ?: "error")
            "REJECTED_PERFORM_FAILED"
        }
    }

    /** Lock the screen via the accessibility global lock action. */
    fun lockScreen(): String {
        val ok = performGlobalAction(GLOBAL_ACTION_LOCK_SCREEN)
        auditLog.add("lock_screen", "", ok.toString())
        return if (ok) "DONE" else "REJECTED_PERFORM_FAILED"
    }

    /**
     * Wake the screen WITHOUT bringing the App forward and WITHOUT
     * bypassing a secure lockscreen: a short wake lock turns the
     * display on; if a PIN/password lock is present the system still
     * shows it and interaction stays gated (WAITING_USER_AUTH
     * upstream). Wake is the recovery direction, so no human arm.
     */
    fun wakeScreen(): String {
        if (!ScreenDisplayGate.wakeAllowed(instance != null)) {
            return "REJECTED_NOT_CONNECTED"
        }
        return try {
            val pm = getSystemService(POWER_SERVICE) as PowerManager
            @Suppress("DEPRECATION")
            val wl = pm.newWakeLock(
                PowerManager.SCREEN_BRIGHT_WAKE_LOCK or
                    PowerManager.ACQUIRE_CAUSES_WAKEUP,
                "wherevercode:screenleg-wake-screen")
            wl.acquire(10_000)
            auditLog.add("wake_screen", packageName, "DONE")
            "DONE"
        } catch (e: Exception) {
            auditLog.add("wake_screen", packageName, e.message ?: "error")
            "REJECTED_PERFORM_FAILED"
        }
    }

    /** Launcher apps (label to package), sorted, capped. Read-only.
     *  Android 11+ package visibility: AndroidManifest declares
     *  <queries> for exactly this MAIN/LAUNCHER intent (constants
     *  in AppManageGate, shared so declaration and query cannot
     *  drift); no QUERY_ALL_PACKAGES. */
    fun launcherApps(limit: Int = 200): List<Pair<String, String>> {
        val intent = Intent(AppManageGate.LAUNCHER_QUERY_ACTION)
            .addCategory(AppManageGate.LAUNCHER_QUERY_CATEGORY)
        @Suppress("DEPRECATION")
        val resolved = packageManager.queryIntentActivities(intent, 0)
        return resolved.mapNotNull { ri ->
            val pkg = ri.activityInfo?.packageName ?: return@mapNotNull null
            val label = ri.loadLabel(packageManager)?.toString()?.take(80) ?: pkg
            label to pkg
        }.distinctBy { it.second }
            .sortedBy { it.first.lowercase() }
            .take(limit.coerceIn(1, 500))
    }

    /**
     * Existence check that survives API 30+ package-visibility
     * filtering: getPackageInfo can throw for an installed
     * package outside the declared <queries> scope, so fall
     * back to the declared MAIN/LAUNCHER query scoped to the
     * target package. Either signal proves installed; neither
     * means not installed / not visible (never guessed).
     */
    private fun isInstalled(pkg: String): Boolean {
        val direct = try {
            @Suppress("DEPRECATION")
            packageManager.getPackageInfo(pkg, 0); true
        } catch (e: Exception) { false }
        if (direct) return true
        val launcherVisible = try {
            val intent = Intent(AppManageGate.LAUNCHER_QUERY_ACTION)
                .addCategory(AppManageGate.LAUNCHER_QUERY_CATEGORY)
                .setPackage(pkg)
            @Suppress("DEPRECATION")
            packageManager.queryIntentActivities(intent, 0).isNotEmpty()
        } catch (e: Exception) { false }
        return AppManageGate.packageVisible(direct, launcherVisible)
    }

    /**
     * Kill another app's BACKGROUND processes only
     * (screen_app_kill_background). Android gives a non-system
     * app no force-stop API, so this can never stop a foreground
     * app and must not be called app_stop / force-stop: the
     * Hand path app_force_stop (am force-stop) is the real
     * force-stop. Outcome DONE_BACKGROUND_KILLED says exactly
     * what happened. Own package refused; other packages need
     * a human arm (AppManageGate).
     */
    fun killBackgroundApp(pkg: String): String {
        if (!AppManageGate.validPackage(pkg)) return "REJECTED_BAD_ACTION"
        if (pkg == packageName) return "REJECTED_OWN_PACKAGE"
        if (!AppManageGate.appMutateAllowed(pkg, rawControlArmed())) {
            auditLog.add("app_kill_background", pkg,
                "REJECTED_CONFIRMATION_REQUIRED")
            return "REJECTED_CONFIRMATION_REQUIRED"
        }
        if (!isInstalled(pkg)) return "REJECTED_NOT_INSTALLED"
        return try {
            val am = getSystemService(ACTIVITY_SERVICE) as ActivityManager
            am.killBackgroundProcesses(pkg)
            auditLog.add("app_kill_background", pkg,
                AppManageGate.KILL_BACKGROUND_OUTCOME)
            AppManageGate.KILL_BACKGROUND_OUTCOME
        } catch (e: Exception) {
            auditLog.add("app_kill_background", pkg, e.message ?: "error")
            "REJECTED_PERFORM_FAILED"
        }
    }

    /**
     * Uninstall another app via the system uninstaller UI. The
     * user must confirm on screen; outcome is PENDING_USER_CONFIRM,
     * never DONE. Own package refused; human arm required.
     */
    fun uninstallApp(pkg: String): String {
        if (!AppManageGate.validPackage(pkg)) return "REJECTED_BAD_ACTION"
        if (pkg == packageName) return "REJECTED_OWN_PACKAGE"
        if (!AppManageGate.appMutateAllowed(pkg, rawControlArmed())) {
            auditLog.add("app_uninstall", pkg, "REJECTED_CONFIRMATION_REQUIRED")
            return "REJECTED_CONFIRMATION_REQUIRED"
        }
        if (!isInstalled(pkg)) return "REJECTED_NOT_INSTALLED"
        return try {
            val intent = Intent(Intent.ACTION_DELETE, Uri.parse("package:$pkg"))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            startActivity(intent)
            auditLog.add("app_uninstall", pkg, "PENDING_USER_CONFIRM")
            "PENDING_USER_CONFIRM"
        } catch (e: Exception) {
            auditLog.add("app_uninstall", pkg, e.message ?: "error")
            "REJECTED_PERFORM_FAILED"
        }
    }

    /**
     * Read-only package detail (screen_app_info): label, version,
     * install/update times, SDK levels, permission summary and --
     * only when the user granted usage access -- storage sizes.
     * No arm (read-only, own package allowed). Package-visibility
     * limits are explicit: a launcher-visible package whose full
     * PackageInfo is filtered out returns a partial record saying
     * so, never invented fields. Semantics/gates in ScreenGlobalApp.
     */
    fun appInfo(pkg: String): JSONObject {
        if (!AppManageGate.validPackage(pkg)) {
            return JSONObject().put("outcome", "REJECTED_BAD_ACTION")
                .put("package", pkg)
        }
        @Suppress("DEPRECATION")
        val info = try {
            packageManager.getPackageInfo(
                pkg, PackageManager.GET_PERMISSIONS)
        } catch (e: Exception) { null }
        if (info == null) {
            if (!isInstalled(pkg)) {
                auditLog.add("app_info", pkg, "REJECTED_NOT_INSTALLED")
                return JSONObject()
                    .put("outcome", "REJECTED_NOT_INSTALLED")
                    .put("package", pkg)
            }
            auditLog.add("app_info", pkg, "DONE_PARTIAL_VISIBILITY")
            return JSONObject().put("outcome", "DONE_PARTIAL_VISIBILITY")
                .put("package", pkg)
                .put("visibility_limited", true)
                .put("note", "包在启动器查询中可见，但完整 PackageInfo " +
                    "被 Android 11+ 包可见性过滤，版本/权限/存储不可得")
        }
        val appInfo = info.applicationInfo
        val requested = info.requestedPermissions?.toList() ?: emptyList()
        val flags = info.requestedPermissionsFlags
        val grantedFlags = requested.indices.map { i ->
            val f = flags?.getOrElse(i) { 0 } ?: 0
            f and android.content.pm.PackageInfo
                .REQUESTED_PERMISSION_GRANTED != 0
        }
        val perms = ScreenGlobalApp.summarizePermissions(
            requested, grantedFlags)
        val grantedArr = org.json.JSONArray()
        perms.granted.forEach { grantedArr.put(it) }
        val result = JSONObject()
            .put("outcome", "DONE")
            .put("package", pkg)
            .put("label", appInfo?.let {
                try { it.loadLabel(packageManager).toString() }
                catch (e: Exception) { null }
            } ?: JSONObject.NULL)
            .put("version_name", info.versionName ?: JSONObject.NULL)
            .put("version_code", versionCodeOf(info))
            .put("first_install_time_ms", info.firstInstallTime)
            .put("last_update_time_ms", info.lastUpdateTime)
            .put("target_sdk", appInfo?.targetSdkVersion ?: JSONObject.NULL)
            .put("min_sdk", appInfo?.minSdkVersion ?: JSONObject.NULL)
            .put("enabled", appInfo?.enabled ?: JSONObject.NULL)
            .put("system_app", appInfo?.let {
                it.flags and ApplicationInfo.FLAG_SYSTEM != 0
            } ?: JSONObject.NULL)
            .put("installer_package", installerPackage(pkg)
                ?: JSONObject.NULL)
            .put("permissions_requested_count", perms.requestedCount)
            .put("permissions_granted_count", perms.grantedCount)
            .put("permissions_granted", grantedArr)
            .put("permissions_granted_truncated", perms.grantedTruncated)
        // Storage sizes need user-granted usage access
        // (PACKAGE_USAGE_STATS appop); without it queryStats throws
        // SecurityException and storage stays explicitly unavailable.
        try {
            val statsManager = getSystemService(
                STORAGE_STATS_SERVICE) as StorageStatsManager
            val stats = statsManager.queryStatsForPackage(
                StorageManager.UUID_DEFAULT, pkg, Process.myUserHandle())
            result.put("storage", JSONObject()
                .put("app_bytes", stats.appBytes)
                .put("data_bytes", stats.dataBytes)
                .put("cache_bytes", stats.cacheBytes)
                .put("total_bytes",
                    stats.appBytes + stats.dataBytes + stats.cacheBytes))
        } catch (e: Exception) {
            result.put("storage", JSONObject.NULL)
                .put("storage_unavailable_reason",
                    "存储大小需用户在系统设置授予使用情况访问" +
                        "（PACKAGE_USAGE_STATS）：${e.message ?: e}")
        }
        auditLog.add("app_info", pkg, "DONE")
        return result
    }

    @Suppress("DEPRECATION")
    private fun versionCodeOf(
        info: android.content.pm.PackageInfo,
    ): Long =
        if (Build.VERSION.SDK_INT >= 28) info.longVersionCode
        else info.versionCode.toLong()

    private fun installerPackage(pkg: String): String? = try {
        if (Build.VERSION.SDK_INT >= 30) {
            packageManager.getInstallSourceInfo(pkg).installingPackageName
        } else {
            @Suppress("DEPRECATION")
            packageManager.getInstallerPackageName(pkg)
        }
    } catch (e: Exception) { null }

    private fun appSettingsBackend() =
        object : ScreenGlobalApp.AppSettingsBackend {
            override fun isInstalled(pkg: String): Boolean =
                this@ScreenLegAccessibilityService.isInstalled(pkg)
            override fun openAppDetailsSettings(pkg: String): Boolean =
                try {
                    startActivity(Intent(
                        ScreenGlobalApp.APP_DETAILS_SETTINGS_ACTION,
                        Uri.parse("package:$pkg"))
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                    true
                } catch (e: Exception) { false }
        }

    /**
     * screen_app_clear_cache: confirm + human arm, own package
     * refused. A non-system app cannot clear another app's cache/
     * data, so this only opens the system app-details page and
     * reports PENDING_USER_CONFIRM -- never a fake cleared DONE.
     */
    fun clearAppCache(pkg: String, mode: String, confirm: Boolean):
            ScreenGlobalApp.AppActionOutcome {
        val parsedMode = ScreenGlobalApp.parseClearMode(mode)
            ?: return ScreenGlobalApp.AppActionOutcome(
                "REJECTED_BAD_ACTION", pkg,
                ScreenGlobalApp.clearSemantics("cache"))
        val outcome = ScreenGlobalApp.executeClearCache(
            pkg, parsedMode, confirm, rawControlArmed(), packageName,
            appSettingsBackend())
        auditLog.add("app_clear_cache", "$pkg mode=$parsedMode",
            outcome.outcome)
        return outcome
    }

    /** screen_app_open_settings: system app-details page. */
    fun openAppSettings(pkg: String):
            ScreenGlobalApp.AppActionOutcome {
        val outcome = ScreenGlobalApp.executeOpenSettings(
            pkg, measuredForegroundPackage(), rawControlArmed(),
            packageName, appSettingsBackend())
        auditLog.add("app_open_settings", pkg, outcome.outcome)
        return outcome
    }

    fun wifiEnabled(): Boolean? = try {
        (applicationContext.getSystemService(WIFI_SERVICE) as WifiManager)
            .isWifiEnabled
    } catch (e: Exception) { null }

    fun bluetoothEnabled(): Boolean? = try {
        @Suppress("DEPRECATION")
        BluetoothAdapter.getDefaultAdapter()?.isEnabled
    } catch (e: Exception) { null }

    /**
     * WiFi toggle. setWifiEnabled is a no-op returning false for
     * non-system apps on Android 10+, so on refusal the system
     * WiFi panel is opened and the outcome is PENDING_USER_CONFIRM
     * -- never faked as DONE. A true return only means the request
     * was accepted: the real state is then polled
     * (RadioToggleVerifier) and DONE is reported only once
     * wifiEnabled() equals the target; timeout/unconfirmed state
     * reports PENDING_STATE_UNCONFIRMED. Human arm required
     * (device-global; turning WiFi off can drop the control
     * channel itself).
     */
    fun setWifi(on: Boolean): String {
        if (!AppManageGate.radioAllowed(rawControlArmed())) {
            auditLog.add("wifi", on.toString(), "REJECTED_CONFIRMATION_REQUIRED")
            return "REJECTED_CONFIRMATION_REQUIRED"
        }
        if (wifiEnabled() == on) return "DONE_ALREADY"
        return try {
            val wm = applicationContext.getSystemService(WIFI_SERVICE) as WifiManager
            @Suppress("DEPRECATION")
            if (wm.setWifiEnabled(on)) {
                val outcome = RadioToggleVerifier.awaitState(on,
                    readState = { wifiEnabled() })
                auditLog.add("wifi", on.toString(), outcome)
                outcome
            } else {
                startActivity(Intent(Settings.Panel.ACTION_WIFI)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                auditLog.add("wifi", on.toString(), "PENDING_USER_CONFIRM")
                "PENDING_USER_CONFIRM"
            }
        } catch (e: Exception) {
            auditLog.add("wifi", on.toString(), e.message ?: "error")
            "REJECTED_PERFORM_FAILED"
        }
    }

    /**
     * Bluetooth toggle. enable()/disable() are deprecated and
     * restricted on Android 13+; on refusal the system Bluetooth
     * settings are opened with PENDING_USER_CONFIRM. A true return
     * only means the request was accepted: the real state is then
     * polled (RadioToggleVerifier) and DONE is reported only once
     * bluetoothEnabled() equals the target; timeout/unconfirmed
     * state reports PENDING_STATE_UNCONFIRMED. Human arm required.
     */
    fun setBluetooth(on: Boolean): String {
        if (!AppManageGate.radioAllowed(rawControlArmed())) {
            auditLog.add("bluetooth", on.toString(),
                "REJECTED_CONFIRMATION_REQUIRED")
            return "REJECTED_CONFIRMATION_REQUIRED"
        }
        @Suppress("DEPRECATION")
        val adapter = BluetoothAdapter.getDefaultAdapter()
            ?: return "REJECTED_NO_ADAPTER"
        if (adapter.isEnabled == on) return "DONE_ALREADY"
        return try {
            @Suppress("DEPRECATION")
            val ok = if (on) adapter.enable() else adapter.disable()
            if (ok) {
                val outcome = RadioToggleVerifier.awaitState(on,
                    readState = { bluetoothEnabled() })
                auditLog.add("bluetooth", on.toString(), outcome)
                outcome
            } else {
                startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                auditLog.add("bluetooth", on.toString(), "PENDING_USER_CONFIRM")
                "PENDING_USER_CONFIRM"
            }
        } catch (e: SecurityException) {
            try {
                startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                auditLog.add("bluetooth", on.toString(), "PENDING_USER_CONFIRM")
                "PENDING_USER_CONFIRM"
            } catch (e2: Exception) {
                auditLog.add("bluetooth", on.toString(), e2.message ?: "error")
                "REJECTED_PERFORM_FAILED"
            }
        } catch (e: Exception) {
            auditLog.add("bluetooth", on.toString(), e.message ?: "error")
            "REJECTED_PERFORM_FAILED"
        }
    }

    /**
     * Airplane-mode toggle (screen_airplane_mode). Reading
     * Settings.Global.AIRPLANE_MODE_ON is free; writing it is
     * system-only, so the normal non-system path opens the
     * airplane-mode settings with PENDING_USER_CONFIRM (never a
     * fake DONE), mirroring the WiFi/Bluetooth fallback. Human
     * arm required: airplane mode drops the control channel
     * itself. Semantics in ScreenPhoneToggles (fake-tested).
     */
    fun airplaneControl(state: String): JSONObject {
        val req = ScreenPhoneToggles.parseToggle(state)
            ?: return JSONObject().put("outcome", "REJECTED_BAD_ARGS")
        val resolver = contentResolver
        val backend = object : ScreenPhoneToggles.AirplaneBackend {
            override fun read(): Boolean? = try {
                Settings.Global.getInt(
                    resolver, Settings.Global.AIRPLANE_MODE_ON, 0) != 0
            } catch (_: Exception) { null }
            override fun write(on: Boolean): Boolean =
                Settings.Global.putInt(
                    resolver, Settings.Global.AIRPLANE_MODE_ON,
                    if (on) 1 else 0)
            override fun launchSettings(): Boolean = try {
                startActivity(Intent(
                    ScreenPhoneToggles.AIRPLANE_SETTINGS_ACTION)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                true
            } catch (_: Exception) { false }
        }
        val out = ScreenPhoneToggles.executeAirplane(
            req, rawControlArmed(), backend)
        auditLog.add("airplane_mode", state.trim().lowercase(),
            out.outcome)
        val json = JSONObject()
            .put("outcome", out.outcome)
            .put("radio", "airplane_mode")
            .put("enabled_before",
                out.enabledBefore ?: JSONObject.NULL)
            .put("enabled", out.enabledAfter ?: JSONObject.NULL)
            .put("guidance_launched", out.guidanceLaunched)
        if (out.outcome == "PENDING_USER_CONFIRM") {
            json.put("settings_action",
                ScreenPhoneToggles.AIRPLANE_SETTINGS_ACTION)
                .put("message",
                    "系统限制：非系统应用不能直接切换飞行模式，" +
                    "已打开系统飞行模式设置，请手动切换后用 " +
                    "state=status 复核")
        }
        return json
    }

    /**
     * Do Not Disturb toggle (screen_dnd). Changing the
     * interruption filter needs user-granted notification-policy
     * access; without it the outcome is
     * REJECTED_PERMISSION_REQUIRED and the policy-access settings
     * guidance is launched, never a fake DONE. Human arm
     * required (device-global). Semantics in ScreenPhoneToggles.
     */
    fun dndControl(state: String, mode: String): JSONObject {
        val req = ScreenPhoneToggles.parseDnd(state, mode)
            ?: return JSONObject().put("outcome", "REJECTED_BAD_ARGS")
        val nm = getSystemService(Context.NOTIFICATION_SERVICE)
            as? android.app.NotificationManager
        val backend = object : ScreenPhoneToggles.DndBackend {
            override fun policyAccessGranted(): Boolean =
                nm?.isNotificationPolicyAccessGranted == true
            override fun filter(): Int =
                nm?.currentInterruptionFilter
                    ?: ScreenPhoneToggles.FILTER_UNKNOWN
            override fun setFilter(filter: Int) {
                val manager = nm
                    ?: throw IllegalStateException("no NotificationManager")
                manager.setInterruptionFilter(filter)
            }
            override fun launchPolicySettings(): Boolean = try {
                startActivity(Intent(
                    ScreenPhoneToggles.POLICY_ACCESS_SETTINGS_ACTION)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                true
            } catch (_: Exception) { false }
        }
        val out = ScreenPhoneToggles.executeDnd(
            req, rawControlArmed(), backend)
        auditLog.add("dnd",
            state.trim().lowercase() + ":" + mode.trim().lowercase(),
            out.outcome)
        val json = JSONObject()
            .put("outcome", out.outcome)
            .put("radio", "dnd")
            .put("enabled", ScreenPhoneToggles.dndEnabled(
                out.filterAfter) ?: JSONObject.NULL)
            .put("mode", ScreenPhoneToggles.dndModeName(
                out.filterAfter))
            .put("mode_before", ScreenPhoneToggles.dndModeName(
                out.filterBefore))
            .put("policy_access", out.policyAccess)
            .put("guidance_launched", out.guidanceLaunched)
        if (out.outcome == "REJECTED_PERMISSION_REQUIRED") {
            json.put("settings_action",
                ScreenPhoneToggles.POLICY_ACCESS_SETTINGS_ACTION)
                .put("message", if (out.guidanceLaunched)
                    "已打开系统设置引导：请授予 WhereverCode " +
                    "勿扰模式访问权限后重试"
                    else "需要用户在系统设置授予 WhereverCode " +
                    "勿扰模式访问权限")
        }
        return json
    }


    /**
     * Second-wave device toggles (ScreenDeviceToggles2):
     * location / hotspot / NFC / auto-rotate (state=on/off/status),
     * screen timeout and font scale (op=get/set, clamped).
     * Mutations need a human arm; turning location/hotspot ON
     * also needs confirm=true. System limits report explicitly
     * (PENDING_USER_CONFIRM settings jump, or
     * REJECTED_PERMISSION_REQUIRED for WRITE_SETTINGS), never a
     * fake DONE. Every call, including bad args, is audited.
     */
    private fun deviceToggleJson(
        out: ScreenDeviceToggles2.ToggleOutcome,
        radio: String,
        settingsAction: String,
        pendingMessage: String,
    ): JSONObject {
        val json = JSONObject()
            .put("outcome", out.outcome)
            .put("radio", radio)
            .put("enabled_before", out.enabledBefore ?: JSONObject.NULL)
            .put("enabled", out.enabledAfter ?: JSONObject.NULL)
            .put("guidance_launched", out.guidanceLaunched)
            .put("needs_confirmation", out.needsConfirmation)
        if (out.outcome == "PENDING_USER_CONFIRM") {
            json.put("settings_action", settingsAction)
                .put("message", pendingMessage)
        }
        if (out.outcome == "REJECTED_PERMISSION_REQUIRED") {
            json.put("settings_action",
                Settings.ACTION_MANAGE_WRITE_SETTINGS)
                .put("settings_package", packageName)
                .put("message", if (out.guidanceLaunched)
                    "已打开系统设置引导：请授予 WhereverCode 修改系统设置权限后重试"
                    else "需要用户在系统设置授予 WhereverCode 修改系统设置权限")
        }
        if (out.needsConfirmation) {
            json.put("message",
                "危险项：开启需核对后带 confirm=true 重发")
        }
        return json
    }

    private fun launchSettingsAction(action: String): Boolean = try {
        startActivity(Intent(action)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        true
    } catch (_: Exception) { false }

    private fun launchWriteSettingsGuidance(): Boolean = try {
        startActivity(Intent(
            Settings.ACTION_MANAGE_WRITE_SETTINGS,
            Uri.parse("package:$packageName"))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        true
    } catch (_: Exception) { false }

    fun locationControl(state: String, confirm: Boolean): JSONObject {
        val req = ScreenDeviceToggles2.parseToggle(state)
        if (req == null) {
            auditLog.add("location", state.trim().lowercase(),
                "REJECTED_BAD_ARGS")
            return JSONObject().put("outcome", "REJECTED_BAD_ARGS")
        }
        val resolver = contentResolver
        val backend = object : ScreenDeviceToggles2.ToggleBackend {
            override fun read(): Boolean? = try {
                @Suppress("DEPRECATION")
                Settings.Secure.getInt(resolver,
                    Settings.Secure.LOCATION_MODE,
                    Settings.Secure.LOCATION_MODE_OFF) !=
                    Settings.Secure.LOCATION_MODE_OFF
            } catch (_: Exception) { null }
            override fun write(on: Boolean): Boolean {
                // Needs WRITE_SECURE_SETTINGS granted out of band;
                // turning on selects high-accuracy mode.
                @Suppress("DEPRECATION")
                return Settings.Secure.putInt(resolver,
                    Settings.Secure.LOCATION_MODE,
                    if (on) Settings.Secure.LOCATION_MODE_HIGH_ACCURACY
                    else Settings.Secure.LOCATION_MODE_OFF)
            }
            override fun launchSettings(): Boolean =
                launchSettingsAction(
                    ScreenDeviceToggles2.LOCATION_SETTINGS_ACTION)
        }
        val out = ScreenDeviceToggles2.executeToggle(
            "screen_location", req, rawControlArmed(), confirm, backend)
        auditLog.add("location", state.trim().lowercase(), out.outcome)
        return deviceToggleJson(out, "location",
            ScreenDeviceToggles2.LOCATION_SETTINGS_ACTION,
            "系统限制：非系统应用不能直接切换定位（需带外授予 " +
            "WRITE_SECURE_SETTINGS），已打开系统定位设置，" +
            "请手动切换后用 state=status 复核")
    }

    fun hotspotControl(state: String, confirm: Boolean): JSONObject {
        val req = ScreenDeviceToggles2.parseToggle(state)
        if (req == null) {
            auditLog.add("hotspot", state.trim().lowercase(),
                "REJECTED_BAD_ARGS")
            return JSONObject().put("outcome", "REJECTED_BAD_ARGS")
        }
        val backend = object : ScreenDeviceToggles2.ToggleBackend {
            override fun read(): Boolean? = try {
                // No public API discloses tethering state; best
                // effort hidden read, null when refused. The
                // local-only hotspot API is a different network
                // and is never passed off as the user's hotspot.
                val wm = applicationContext
                    .getSystemService(WIFI_SERVICE) as WifiManager
                wm.javaClass.getMethod("isWifiApEnabled")
                    .invoke(wm) as? Boolean
            } catch (_: Exception) { null }
            // No public API toggles system WiFi tethering.
            override fun write(on: Boolean): Boolean = false
            override fun launchSettings(): Boolean =
                launchSettingsAction(
                    ScreenDeviceToggles2.TETHER_SETTINGS_ACTION)
        }
        val out = ScreenDeviceToggles2.executeToggle(
            "screen_hotspot", req, rawControlArmed(), confirm, backend)
        auditLog.add("hotspot", state.trim().lowercase(), out.outcome)
        return deviceToggleJson(out, "hotspot",
            ScreenDeviceToggles2.TETHER_SETTINGS_ACTION,
            "系统限制：无公开 API 切换系统 WiFi 热点，已打开" +
            "系统热点设置，请手动切换后用 state=status 复核" +
            "（状态可能为 null：系统不披露）")
    }

    fun nfcControl(state: String): JSONObject {
        val req = ScreenDeviceToggles2.parseToggle(state)
        if (req == null) {
            auditLog.add("nfc", state.trim().lowercase(),
                "REJECTED_BAD_ARGS")
            return JSONObject().put("outcome", "REJECTED_BAD_ARGS")
        }
        val adapter = try {
            NfcAdapter.getDefaultAdapter(this)
        } catch (_: Exception) { null }
        val backend = object : ScreenDeviceToggles2.ToggleBackend {
            override fun available(): Boolean = adapter != null
            override fun read(): Boolean? = try {
                adapter?.isEnabled
            } catch (_: Exception) { null }
            // NfcAdapter.enable()/disable() are system-only.
            override fun write(on: Boolean): Boolean = false
            override fun launchSettings(): Boolean =
                launchSettingsAction(
                    ScreenDeviceToggles2.NFC_SETTINGS_ACTION)
        }
        val out = ScreenDeviceToggles2.executeToggle(
            "screen_nfc", req, rawControlArmed(), false, backend)
        auditLog.add("nfc", state.trim().lowercase(), out.outcome)
        return deviceToggleJson(out, "nfc",
            ScreenDeviceToggles2.NFC_SETTINGS_ACTION,
            "系统限制：非系统应用不能直接切换 NFC，已打开" +
            "系统 NFC 设置，请手动切换后用 state=status 复核")
    }


    /**
     * screen_permission: real grant read-back for notification /
     * WRITE_SETTINGS / location / hotspot / NFC. op=request only
     * opens the system grant surface (PENDING_USER_CONFIRM); the
     * grant itself is the user's, re-read with op=status.
     * Hotspot has no public permission/state API: granted=null
     * (undisclosed), request opens tether settings. Location
     * here is the runtime permission, distinct from the
     * screen_location system toggle.
     */
    fun permissionControl(
        args: ScreenPermissions.Args,
    ): JSONObject {
        fun permGranted(perm: String): Boolean =
            checkSelfPermission(perm) ==
                PackageManager.PERMISSION_GRANTED
        fun launchAppDetails(): Boolean = try {
            startActivity(Intent(
                Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                Uri.parse("package:$packageName"))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            true
        } catch (_: Exception) { false }
        val settingsAction = when (args.name) {
            "notification" ->
                ScreenPermissions.NOTIFICATION_SETTINGS_ACTION
            "write_settings" ->
                ScreenPermissions.WRITE_SETTINGS_ACTION
            "hotspot" -> ScreenDeviceToggles2.TETHER_SETTINGS_ACTION
            "nfc" -> ScreenDeviceToggles2.NFC_SETTINGS_ACTION
            else -> ScreenPermissions.APP_DETAILS_SETTINGS_ACTION
        }
        val backend = object : ScreenPermissions.Backend {
            override fun available(): Boolean =
                if (args.name == "nfc") try {
                    NfcAdapter.getDefaultAdapter(
                        this@ScreenLegAccessibilityService) != null
                } catch (_: Exception) { false } else true
            override fun granted(): Boolean? = when (args.name) {
                "notification" -> {
                    val nm = getSystemService(
                        NOTIFICATION_SERVICE) as NotificationManager
                    nm.areNotificationsEnabled() &&
                        (Build.VERSION.SDK_INT < 33 ||
                            permGranted(
                                "android.permission.POST_NOTIFICATIONS"))
                }
                "write_settings" -> Settings.System.canWrite(
                    this@ScreenLegAccessibilityService)
                "location" -> permGranted(
                    "android.permission.ACCESS_FINE_LOCATION") ||
                    permGranted(
                        "android.permission.ACCESS_COARSE_LOCATION")
                // No public API discloses tethering grant/state.
                "hotspot" -> null
                "nfc" -> permGranted("android.permission.NFC") &&
                    (NfcAdapter.getDefaultAdapter(
                        this@ScreenLegAccessibilityService)
                        ?.isEnabled == true)
                else -> null
            }
            override fun launchGrantSettings(): Boolean =
                when (args.name) {
                    "notification" -> try {
                        startActivity(Intent(
                            Settings
                                .ACTION_APP_NOTIFICATION_SETTINGS)
                            .putExtra(
                                Settings.EXTRA_APP_PACKAGE,
                                packageName)
                            .addFlags(
                                Intent.FLAG_ACTIVITY_NEW_TASK))
                        true
                    } catch (_: Exception) { launchAppDetails() }
                    "write_settings" ->
                        launchWriteSettingsGuidance()
                    "location" -> launchAppDetails()
                    else -> launchSettingsAction(settingsAction)
                }
        }
        val out = ScreenPermissions.execute(
            args, rawControlArmed(), backend)
        auditLog.add("permission",
            args.name + ":" + args.op, out.outcome)
        val json = JSONObject()
            .put("outcome", out.outcome)
            .put("permission", args.name)
            .put("granted", out.granted ?: JSONObject.NULL)
            .put("guidance_launched", out.guidanceLaunched)
            .put("needs_confirmation", out.needsConfirmation)
        if (out.outcome == "PENDING_USER_CONFIRM" ||
            out.outcome == "REJECTED_PERMISSION_REQUIRED") {
            json.put("settings_action", settingsAction)
                .put("message",
                    "已打开系统设置引导：请用户授予后用 " +
                    "op=status 复核，授予前不算已授权")
        }
        if (out.needsConfirmation) {
            json.put("message",
                "危险项：请求授权需武装且带 confirm=true 重发")
        }
        return json
    }

    fun autoRotateControl(state: String): JSONObject {
        val req = ScreenDeviceToggles2.parseToggle(state)
        if (req == null) {
            auditLog.add("auto_rotate", state.trim().lowercase(),
                "REJECTED_BAD_ARGS")
            return JSONObject().put("outcome", "REJECTED_BAD_ARGS")
        }
        val resolver = contentResolver
        val backend =
            object : ScreenDeviceToggles2.WriteSettingsToggleBackend {
                override fun read(): Boolean? = try {
                    Settings.System.getInt(resolver,
                        Settings.System.ACCELEROMETER_ROTATION, 0) != 0
                } catch (_: Exception) { null }
                override fun write(on: Boolean): Boolean =
                    Settings.System.putInt(resolver,
                        Settings.System.ACCELEROMETER_ROTATION,
                        if (on) 1 else 0)
                override fun launchSettings(): Boolean =
                    launchWriteSettingsGuidance()
                override fun canWriteSettings(): Boolean =
                    Settings.System.canWrite(
                        this@ScreenLegAccessibilityService)
                override fun launchWriteSettingsGuidance(): Boolean =
                    this@ScreenLegAccessibilityService
                        .launchWriteSettingsGuidance()
            }
        val out = ScreenDeviceToggles2.executeWriteSettingsToggle(
            "screen_auto_rotate", req, rawControlArmed(), false, backend)
        auditLog.add("auto_rotate", state.trim().lowercase(),
            out.outcome)
        return deviceToggleJson(out, "auto_rotate",
            Settings.ACTION_MANAGE_WRITE_SETTINGS,
            "已打开系统设置引导：请授予 WhereverCode 修改系统设置权限后重试")
    }

    fun screenTimeoutControl(op: String, seconds: Int?): JSONObject {
        val req = ScreenDeviceToggles2.parseTimeout(op, seconds)
        if (req == null) {
            auditLog.add("screen_timeout", op.trim().lowercase(),
                "REJECTED_BAD_ARGS")
            return JSONObject().put("outcome", "REJECTED_BAD_ARGS")
        }
        val resolver = contentResolver
        val backend = object : ScreenDeviceToggles2.TimeoutBackend {
            override fun canWriteSettings(): Boolean =
                Settings.System.canWrite(
                    this@ScreenLegAccessibilityService)
            override fun readTimeoutMs(): Long? = try {
                Settings.System.getInt(resolver,
                    Settings.System.SCREEN_OFF_TIMEOUT).toLong()
            } catch (_: Exception) { null }
            override fun writeTimeoutMs(ms: Long): Boolean =
                Settings.System.putInt(resolver,
                    Settings.System.SCREEN_OFF_TIMEOUT, ms.toInt())
            override fun launchWriteSettingsGuidance(): Boolean =
                this@ScreenLegAccessibilityService
                    .launchWriteSettingsGuidance()
        }
        val out = ScreenDeviceToggles2.executeTimeout(
            req, rawControlArmed(), backend)
        auditLog.add("screen_timeout",
            op.trim().lowercase() + ":" + (seconds ?: ""), out.outcome)
        val json = JSONObject()
            .put("outcome", out.outcome)
            .put("seconds", out.currentSeconds ?: JSONObject.NULL)
            .put("requested_seconds",
                out.requestedSeconds ?: JSONObject.NULL)
            .put("applied_seconds",
                out.appliedSeconds ?: JSONObject.NULL)
            .put("clamp_min_seconds",
                ScreenDeviceToggles2.TIMEOUT_MIN_SECONDS)
            .put("clamp_max_seconds",
                ScreenDeviceToggles2.TIMEOUT_MAX_SECONDS)
            .put("can_write_settings", out.canWriteSettings)
            .put("guidance_launched", out.guidanceLaunched)
        if (out.outcome == "REJECTED_PERMISSION_REQUIRED") {
            json.put("settings_action",
                Settings.ACTION_MANAGE_WRITE_SETTINGS)
                .put("settings_package", packageName)
                .put("message", if (out.guidanceLaunched)
                    "已打开系统设置引导：请授予 WhereverCode 修改系统设置权限后重试"
                    else "需要用户在系统设置授予 WhereverCode 修改系统设置权限")
        }
        return json
    }

    fun fontScaleControl(op: String, scale: Double?): JSONObject {
        val req = ScreenDeviceToggles2.parseFontScale(op, scale)
        if (req == null) {
            auditLog.add("font_scale", op.trim().lowercase(),
                "REJECTED_BAD_ARGS")
            return JSONObject().put("outcome", "REJECTED_BAD_ARGS")
        }
        val resolver = contentResolver
        val backend = object : ScreenDeviceToggles2.FontScaleBackend {
            override fun canWriteSettings(): Boolean =
                Settings.System.canWrite(
                    this@ScreenLegAccessibilityService)
            override fun readScale(): Float? = try {
                Settings.System.getFloat(resolver,
                    Settings.System.FONT_SCALE)
            } catch (_: Exception) { null }
            override fun writeScale(scale: Float): Boolean =
                Settings.System.putFloat(resolver,
                    Settings.System.FONT_SCALE, scale)
            override fun launchWriteSettingsGuidance(): Boolean =
                this@ScreenLegAccessibilityService
                    .launchWriteSettingsGuidance()
        }
        val out = ScreenDeviceToggles2.executeFontScale(
            req, rawControlArmed(), backend)
        auditLog.add("font_scale",
            op.trim().lowercase() + ":" + (scale ?: ""), out.outcome)
        val json = JSONObject()
            .put("outcome", out.outcome)
            .put("scale", out.currentScale?.toDouble()
                ?: JSONObject.NULL)
            .put("requested_scale",
                out.requestedScale ?: JSONObject.NULL)
            .put("applied_scale", out.appliedScale?.toDouble()
                ?: JSONObject.NULL)
            .put("clamp_min", ScreenDeviceToggles2.FONT_SCALE_MIN
                .toDouble())
            .put("clamp_max", ScreenDeviceToggles2.FONT_SCALE_MAX
                .toDouble())
            .put("can_write_settings", out.canWriteSettings)
            .put("guidance_launched", out.guidanceLaunched)
        if (out.outcome == "REJECTED_PERMISSION_REQUIRED") {
            json.put("settings_action",
                Settings.ACTION_MANAGE_WRITE_SETTINGS)
                .put("settings_package", packageName)
                .put("message", if (out.guidanceLaunched)
                    "已打开系统设置引导：请授予 WhereverCode 修改系统设置权限后重试"
                    else "需要用户在系统设置授予 WhereverCode 修改系统设置权限")
        }
        return json
    }

    /**
     * Media control (screen_media). Status reads only
     * AudioManager.isMusicActive (no media-session permission,
     * no invented track info); control ops dispatch a media
     * KeyEvent DOWN+UP pair and DONE only means dispatched,
     * never that a player obeyed. Human arm required for
     * control ops. Semantics in ScreenMediaAwake (fake-tested).
     */
    fun mediaControl(op: String): JSONObject {
        val req = ScreenMediaAwake.parseMedia(op)
            ?: return JSONObject().put("outcome", "REJECTED_BAD_ARGS")
        val am = getSystemService(Context.AUDIO_SERVICE)
            as? AudioManager
        val backend = object : ScreenMediaAwake.MediaBackend {
            override fun isMusicActive(): Boolean? =
                am?.isMusicActive
            override fun dispatchKey(
                keyCode: Int, down: Boolean,
            ): Boolean {
                val manager = am ?: return false
                // dispatchMediaKeyEvent is a void API with no
                // delivery result: true only means the call
                // completed without throwing.
                manager.dispatchMediaKeyEvent(KeyEvent(
                    if (down) KeyEvent.ACTION_DOWN
                    else KeyEvent.ACTION_UP, keyCode))
                return true
            }
        }
        val out = ScreenMediaAwake.executeMedia(
            req, rawControlArmed(), backend)
        auditLog.add("media", out.op, out.outcome)
        return JSONObject()
            .put("outcome", out.outcome)
            .put("op", out.op)
            .put("key_code", out.keyCode ?: JSONObject.NULL)
            .put("music_active_before",
                out.musicActiveBefore ?: JSONObject.NULL)
            .put("music_active",
                out.musicActiveAfter ?: JSONObject.NULL)
            .put("semantics", ScreenMediaAwake.MEDIA_SEMANTICS)
    }

    // screen_keep_awake lock + deadline controller. The lock is
    // timeout-acquired (auto-release at deadline); screen_stop
    // emergency-releases it via emergencyStopNow.
    private var keepAwakeLock: PowerManager.WakeLock? = null
    private val keepAwakeController =
        ScreenMediaAwake.KeepAwakeController(
            object : ScreenMediaAwake.WakeBackend {
                override fun isHeld(): Boolean =
                    keepAwakeLock?.isHeld == true
                override fun acquire(timeoutMs: Long) {
                    val pm = getSystemService(Context.POWER_SERVICE)
                        as? PowerManager
                        ?: throw IllegalStateException(
                            "no PowerManager")
                    val lock = keepAwakeLock ?: pm.newWakeLock(
                        PowerManager.PARTIAL_WAKE_LOCK,
                        "wherevercode:screen-keep-awake").also {
                        it.setReferenceCounted(false)
                        keepAwakeLock = it
                    }
                    lock.acquire(timeoutMs)
                }
                override fun release() {
                    keepAwakeLock?.let {
                        if (it.isHeld) it.release()
                    }
                }
            },
            SystemClock::elapsedRealtime)

    /**
     * Keep-awake (screen_keep_awake): PARTIAL_WAKE_LOCK keeps
     * the CPU awake only, not the screen. Human arm required
     * for on/off; repeat on refreshes the deadline; off reads
     * back isHeld. Semantics in ScreenMediaAwake.
     */
    fun keepAwakeControl(op: String, minutes: Int?): JSONObject {
        val req = ScreenMediaAwake.parseKeepAwake(op, minutes)
            ?: return JSONObject().put("outcome", "REJECTED_BAD_ARGS")
        val out = keepAwakeController.execute(
            req, rawControlArmed())
        auditLog.add("keep_awake", out.op, out.outcome)
        return JSONObject()
            .put("outcome", out.outcome)
            .put("op", out.op)
            .put("held", out.held ?: JSONObject.NULL)
            .put("remaining_seconds",
                out.remainingSeconds ?: JSONObject.NULL)
            .put("minutes", out.minutes ?: JSONObject.NULL)
            .put("refreshed", out.refreshed)
            .put("semantics",
                ScreenMediaAwake.KEEP_AWAKE_SEMANTICS)
    }
    /**
     * Notification list (screen_notification_list). Read-only,
     * no human arm, but it needs the user-granted notification
     * access for ScreenNotificationListenerService: without it
     * the outcome is REJECTED_PERMISSION_REQUIRED and the
     * notification-access settings guidance is launched, never
     * an empty list pretending success. Title/text leave the
     * device truncated and redacted (ScreenNotifications).
     */
    fun notificationList(limit: Int?): JSONObject {
        val out = ScreenNotifications.executeList(
            limit, notificationAccessGranted(), notificationBackend())
        auditLog.add("notification_list",
            "limit=${limit ?: ScreenNotifications.DEFAULT_LIMIT}",
            out.outcome)
        val arr = org.json.JSONArray()
        out.entries.forEach { e ->
            arr.put(JSONObject()
                .put("key", e.key)
                .put("package", e.packageName)
                .put("title", e.title)
                .put("text", e.text)
                .put("post_time_ms", e.postTimeMs)
                .put("clearable", e.clearable)
                .put("has_click_action", e.hasClickAction))
        }
        val json = JSONObject()
            .put("outcome", out.outcome)
            .put("access_granted", out.accessGranted)
            .put("listener_connected",
                ScreenNotificationListenerService.instance != null)
            .put("guidance_launched", out.guidanceLaunched)
            .put("count", arr.length())
            .put("total", out.total)
            .put("notifications", arr)
        return notificationGuidance(json, out.outcome,
            out.guidanceLaunched)
    }

    /**
     * Notification click/dismiss/dismiss_all
     * (screen_notification_action). Mutations need the human
     * arm; click and dismiss_all additionally need
     * confirm=true. Semantics and refusals live in
     * ScreenNotifications (fake-tested); audit records
     * op + package + outcome, never notification content.
     */
    fun notificationAction(
        op: String, key: String, confirm: Boolean,
    ): JSONObject {
        val out = ScreenNotifications.executeAction(
            op, key, confirm, rawControlArmed(),
            notificationAccessGranted(), notificationBackend())
        auditLog.add("notification_action",
            op.trim().lowercase() + ":" +
                (out.packageName ?: "-"), out.outcome)
        val json = JSONObject()
            .put("outcome", out.outcome)
            .put("op", op.trim().lowercase())
            .put("key", out.key ?: JSONObject.NULL)
            .put("package", out.packageName ?: JSONObject.NULL)
            .put("affected", out.affected)
            .put("access_granted", out.accessGranted)
            .put("listener_connected",
                ScreenNotificationListenerService.instance != null)
            .put("guidance_launched", out.guidanceLaunched)
        return notificationGuidance(json, out.outcome,
            out.guidanceLaunched)
    }

    private fun notificationGuidance(
        json: JSONObject, outcome: String, launched: Boolean,
    ): JSONObject {
        when (outcome) {
            "REJECTED_PERMISSION_REQUIRED" -> json
                .put("settings_action",
                    ScreenNotifications.LISTENER_SETTINGS_ACTION)
                .put("message", if (launched)
                    "已打开系统设置引导：请授予 WhereverCode " +
                    "通知访问权限后重试"
                    else "需要用户在系统设置授予 WhereverCode " +
                    "通知访问权限")
            "REJECTED_NOT_CONNECTED" -> json.put("message",
                "通知访问已授予但监听服务尚未连接：" +
                "请在系统设置关闭再打开 WhereverCode 通知访问后重试")
        }
        return json
    }

    private fun notificationAccessGranted(): Boolean = try {
        ScreenNotifications.accessGranted(
            Settings.Secure.getString(
                contentResolver, "enabled_notification_listeners"),
            packageName,
            ScreenNotificationListenerService::class.java.name)
    } catch (_: Exception) { false }

    private fun notificationBackend():
        ScreenNotifications.Backend =
        object : ScreenNotifications.Backend {
            override fun entries():
                List<ScreenNotifications.RawEntry>? =
                ScreenNotificationListenerService.instance
                    ?.snapshot()
            override fun click(key: String): Boolean =
                ScreenNotificationListenerService.instance
                    ?.clickNotification(key) ?: false
            override fun dismiss(key: String): Boolean =
                ScreenNotificationListenerService.instance
                    ?.dismissNotification(key) ?: false
            override fun launchListenerSettings(): Boolean = try {
                startActivity(Intent(
                    ScreenNotifications.LISTENER_SETTINGS_ACTION)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                true
            } catch (_: Exception) { false }
        }

    data class DialogButton(
        val label: String,
        val role: ScreenSystemDialog.Role,
        val packageName: String,
        val bounds: String,
    )

    /** System-dialog buttons currently on screen (permission/installer/
     *  system windows only; app-internal dialogs stay on screen_observe).
     *  Read-only: never clicks. */
    fun dialogButtons(): List<DialogButton> =
        dialogCandidates().mapNotNull { (candidate, _) ->
            ScreenSystemDialog.eligibleRole(candidate)?.let { role ->
                DialogButton(candidate.label, role, candidate.packageName,
                    candidate.bounds)
            }
        }

    /** Every clickable labeled node in every window, unfiltered.
     *  System-window and label classification happen in
     *  [ScreenSystemDialog.eligibleRole]/[ScreenSystemDialog.plan] so
     *  the click decision is one pure, unit-tested path; overlays and
     *  third-party windows are collected but can never match. */
    private fun dialogCandidates():
        List<Pair<ScreenSystemDialog.Candidate, AccessibilityNodeInfo>> {
        val out = mutableListOf<
            Pair<ScreenSystemDialog.Candidate, AccessibilityNodeInfo>>()
        val wins = try { windows } catch (_: Exception) { emptyList() }
        for (win in wins) {
            val root = win.root ?: continue
            val pkg = root.packageName?.toString().orEmpty()
            collectDialogCandidates(root, pkg, win.type, 0,
                SystemClock.elapsedRealtime() + COLLECT_BUDGET_MS,
                intArrayOf(0), out)
        }
        return out.distinctBy {
            it.first.packageName + "|" + it.first.windowType + "|" +
                it.first.label + "|" + it.first.bounds
        }
    }

    private fun collectDialogCandidates(
        node: AccessibilityNodeInfo, pkg: String, windowType: Int,
        depth: Int, deadline: Long, visited: IntArray,
        out: MutableList<
            Pair<ScreenSystemDialog.Candidate, AccessibilityNodeInfo>>,
    ) {
        if (++visited[0] > MAX_VISITED || depth > MAX_DEPTH) return
        if (SystemClock.elapsedRealtime() > deadline) return
        if (node.isVisibleToUser && node.isClickable && node.isEnabled &&
            !node.isPassword) {
            val label = labelOf(node)
            if (label.isNotBlank()) {
                val b = Rect().also { node.getBoundsInScreen(it) }
                if (b.width() > 0 && b.height() > 0) {
                    out += ScreenSystemDialog.Candidate(label, pkg,
                        windowType,
                        "${b.left},${b.top},${b.right},${b.bottom}") to node
                }
            }
        }
        for (i in 0 until node.childCount) {
            if (visited[0] > MAX_VISITED) break
            node.getChild(i)?.let {
                collectDialogCandidates(it, pkg, windowType, depth + 1,
                    deadline, visited, out)
            }
        }
    }

    /** Click the unique system-dialog button for [role]. Fail-closed:
     *  needs the human raw-control arm, refuses on zero/ambiguous
     *  matches, never falls back to coordinates. */
    fun dialogAction(role: ScreenSystemDialog.Role): String {
        val candidates = dialogCandidates()
        return when (val plan = ScreenSystemDialog.plan(
            role, rawControlArmed(), candidates.map { it.first })) {
            is ScreenSystemDialog.Plan.Reject -> {
                val detail = if (plan.outcome == "REJECTED_AMBIGUOUS") {
                    "REJECTED_AMBIGUOUS:${plan.matchCount}"
                } else {
                    plan.outcome
                }
                auditLog.add("dialog", role.name, detail)
                plan.outcome
            }
            is ScreenSystemDialog.Plan.Click -> {
                val (info, node) = candidates[plan.index]
                val ok = node.performAction(
                    AccessibilityNodeInfo.ACTION_CLICK)
                auditLog.add("dialog",
                    "${role.name}:label_len=${info.label.length}" +
                        "@${info.packageName}",
                    ok.toString())
                if (ok) "DONE" else "REJECTED_PERFORM_FAILED"
            }
        }
    }

    fun globalAction(name: String): String {
        if (name.lowercase().startsWith("dialog:")) {
            val role = ScreenSystemDialog.parseOp(name.substringAfter(":"))
                ?: return "REJECTED_BAD_ACTION"
            return dialogAction(role)
        }
        if (name.lowercase() in setOf("wake", "front", "wake_front")) return wakeToFront()
        if (name.lowercase() == "wake_screen") return wakeScreen()
        if (name.lowercase() == "lock" || name.lowercase() == "lock_screen") {
            if (!ScreenDisplayGate.lockAllowed(
                    measuredForegroundPackage(), targetPackage, rawControlArmed())) {
                auditLog.add("lock_screen", name, "REJECTED_CONFIRMATION_REQUIRED")
                return "REJECTED_CONFIRMATION_REQUIRED"
            }
            return lockScreen()
        }
        if (name.lowercase().startsWith("rotate:")) {
            val rotation = ScreenDisplayGate.parseRotation(name.substringAfter(":"))
                ?: return "REJECTED_BAD_ACTION"
            if (!ScreenDisplayGate.rotateAllowed(
                    measuredForegroundPackage(), targetPackage, rawControlArmed())) {
                auditLog.add("rotate", rotation.toString(),
                    "REJECTED_CONFIRMATION_REQUIRED")
                return "REJECTED_CONFIRMATION_REQUIRED"
            }
            return rotateScreen(rotation)
        }
        if (name.lowercase().startsWith("launch:")) {
            val pkg = name.substringAfter(":").trim()
            if (pkg.isEmpty()) return "REJECTED_BAD_ACTION"
            if (!RawGlobalActionGate.launchAllowed(pkg, rawControlArmed())) {
                auditLog.add("launch_app", pkg, "REJECTED_CONFIRMATION_REQUIRED")
                return "REJECTED_CONFIRMATION_REQUIRED"
            }
            return launchApp(pkg)
        }
        if (name.lowercase().startsWith("tap:")) {
            val parts = CoordinateParser.parse(name.substringAfter(":"), 2)
            val dm = resources.displayMetrics
            if (parts == null || !CoordinateGate.validTap(parts, dm.widthPixels, dm.heightPixels)) return "REJECTED_BAD_COORDINATES"
            if (!RawGlobalActionGate.gestureAllowed(
                    measuredForegroundPackage(), targetPackage, rawControlArmed())) {
                auditLog.add("tap_coord", "coords_redacted",
                    "REJECTED_CONFIRMATION_REQUIRED")
                return "REJECTED_CONFIRMATION_REQUIRED"
            }
            val path = Path().apply { moveTo(parts[0], parts[1]) }
            val gesture = GestureDescription.Builder()
                .addStroke(GestureDescription.StrokeDescription(path, 0, 80)).build()
            val ok = dispatchGesture(gesture, null, null)
            auditLog.add("tap_coord", "coords_redacted", ok.toString())
            return if (ok) "DISPATCHED" else "REJECTED_PERFORM_FAILED"
        }
        if (name.lowercase().startsWith("swipe:")) {
            val parts = CoordinateParser.parse(name.substringAfter(":"), 4)
            val dm = resources.displayMetrics
            if (parts == null || !CoordinateGate.validSwipe(parts, dm.widthPixels, dm.heightPixels)) return "REJECTED_BAD_COORDINATES"
            if (!RawGlobalActionGate.gestureAllowed(
                    measuredForegroundPackage(), targetPackage, rawControlArmed())) {
                auditLog.add("swipe_coord", "coords_redacted",
                    "REJECTED_CONFIRMATION_REQUIRED")
                return "REJECTED_CONFIRMATION_REQUIRED"
            }
            val path = Path().apply { moveTo(parts[0], parts[1]); lineTo(parts[2], parts[3]) }
            val gesture = GestureDescription.Builder()
                .addStroke(GestureDescription.StrokeDescription(path, 0, 300)).build()
            val ok = dispatchGesture(gesture, null, null)
            auditLog.add("swipe_coord", "coords_redacted", ok.toString())
            return if (ok) "DISPATCHED" else "REJECTED_PERFORM_FAILED"
        }
        // back/home/recents/notifications/quick_settings/
        // dismiss_shade, power_menu/split_screen/take_screenshot,
        // the accessibility-button family, all_apps and dpad_*:
        // one device-global arm tier (human arm unless our own App
        // is measured in the foreground); system refusal / old API
        // are explicit rejections (ScreenGlobalApp). Wake stays
        // unarmed above as the recovery direction.
        val globalName = ScreenGlobalApp.parseGlobalName(name)
        if (globalName != null) {
            val outcome = ScreenGlobalApp.executeGlobal(
                globalName,
                ScreenGlobalApp.deviceGlobalAllowed(
                    measuredForegroundPackage(), packageName,
                    rawControlArmed()),
                object : ScreenGlobalApp.GlobalBackend {
                    override val sdkInt: Int = Build.VERSION.SDK_INT
                    override fun perform(actionConstant: Int): Boolean =
                        performGlobalAction(actionConstant)
                })
            auditLog.add("global", globalName, outcome.outcome)
            return outcome.outcome
        }
        auditLog.add("global", name.lowercase(), "REJECTED_BAD_ACTION")
        return "REJECTED_BAD_ACTION"
    }

    /**
     * Locate visible text and return its coordinates. Accessibility
     * labels first (exact, no screenshot, password text already
     * stripped by collection); on-device OCR over an accessibility
     * screenshot only when no label matches. Locate never clicks:
     * acting on the coordinates still needs the raw-control gate.
     */
    fun locateText(query: String, exact: Boolean): OcrLocateOutcome {
        if (query.isBlank()) {
            return OcrLocateOutcome("none", emptyList(),
                "screen_bad_args", "text 查询必填")
        }
        val labelBlocks = observe()?.elements.orEmpty().mapNotNull { e ->
            val b = ScreenOcrMatcher.parseBounds(e.identity.bounds)
                ?: return@mapNotNull null
            OcrTextBlock(e.label, b[0], b[1], b[2], b[3])
        }
        val labelHits = ScreenOcrMatcher.find(query, labelBlocks, exact)
        if (labelHits.isNotEmpty()) {
            auditLog.add("ocr_locate", "query_len=${query.length}",
                "accessibility:${labelHits.size}")
            return OcrLocateOutcome("accessibility", labelHits)
        }
        if (Build.VERSION.SDK_INT < 30) {
            return OcrLocateOutcome("accessibility", emptyList(),
                "screen_ocr_not_found",
                "无障碍标签未找到「$query」；OCR 截图需 Android 11+，当前 API ${Build.VERSION.SDK_INT}")
        }
        val bitmap = captureScreenshotBitmap() ?: return OcrLocateOutcome(
            "ocr", emptyList(), "screen_ocr_capture_failed",
            "无障碍截图失败（服务未授权截图或系统拒绝）")
        try {
            val blocks = recognizeText(bitmap) ?: return OcrLocateOutcome(
                "ocr", emptyList(), "screen_ocr_failed", "OCR 识别失败或超时")
            val hits = ScreenOcrMatcher.find(query, blocks, exact)
            auditLog.add("ocr_locate", "query_len=${query.length}",
            "ocr:${hits.size}")
            if (hits.isEmpty()) {
                return OcrLocateOutcome("ocr", emptyList(),
                    "screen_ocr_not_found",
                    "OCR 未找到「$query」（识别到 ${blocks.size} 个文本块）")
            }
            return OcrLocateOutcome("ocr", hits)
        } finally {
            bitmap.recycle()
        }
    }

    /** Accessibility screenshot (API 30+); null on any refusal. */
    @RequiresApi(30)
    private fun captureScreenshotBitmap(): Bitmap? {
        val latch = CountDownLatch(1)
        var result: Bitmap? = null
        val executor = Executors.newSingleThreadExecutor()
        try {
            takeScreenshot(Display.DEFAULT_DISPLAY, executor,
                object : TakeScreenshotCallback {
                    override fun onSuccess(screenshot: ScreenshotResult) {
                        try {
                            val buffer = screenshot.hardwareBuffer
                            val wrapped = Bitmap.wrapHardwareBuffer(
                                buffer, screenshot.colorSpace)
                            result = wrapped?.copy(Bitmap.Config.ARGB_8888, false)
                            wrapped?.recycle()
                            buffer.close()
                        } catch (_: Exception) {
                            result = null
                        } finally {
                            latch.countDown()
                        }
                    }

                    override fun onFailure(errorCode: Int) {
                        latch.countDown()
                    }
                })
            if (!latch.await(5, TimeUnit.SECONDS)) return null
            return result
        } catch (_: Exception) {
            return null
        } finally {
            executor.shutdown()
        }
    }

    /** On-device ML Kit Chinese text recognition; null on failure/timeout. */
    private fun recognizeText(bitmap: Bitmap): List<OcrTextBlock>? {
        val recognizer = TextRecognition.getClient(
            ChineseTextRecognizerOptions.Builder().build())
        val latch = CountDownLatch(1)
        var blocks: List<OcrTextBlock>? = null
        val executor = Executors.newSingleThreadExecutor()
        try {
            recognizer.process(InputImage.fromBitmap(bitmap, 0))
                .addOnSuccessListener(executor) { text ->
                    blocks = text.textBlocks.flatMap { block ->
                        block.lines.flatMap { line ->
                            line.elements.mapNotNull { element ->
                                val box = element.boundingBox
                                    ?: return@mapNotNull null
                                OcrTextBlock(element.text, box.left, box.top,
                                    box.right, box.bottom, element.confidence)
                            }
                        }
                    }
                    latch.countDown()
                }
                .addOnFailureListener(executor) { latch.countDown() }
            if (!latch.await(8, TimeUnit.SECONDS)) return null
            return blocks
        } catch (_: Exception) {
            return null
        } finally {
            executor.shutdown()
            recognizer.close()
        }
    }

    /** Volume tool: get/set percent/step/mute per stream. Execution
     *  semantics (incl. SecurityException -> REJECTED_PERMISSION_REQUIRED)
     *  live in ScreenDeviceControls.executeVolume, unit-tested with a
     *  fake backend; this only adapts AudioManager. Requires the
     *  MODIFY_AUDIO_SETTINGS manifest declaration. */
    fun volumeControl(op: String, stream: String, percent: Int?, steps: Int?): JSONObject {
        val req = ScreenDeviceControls.parseVolume(op, stream, percent, steps)
            ?: return JSONObject().put("outcome", "REJECTED_BAD_ARGS")
        val audio = getSystemService(AUDIO_SERVICE) as AudioManager
        fun streamType(name: String) = when (name) {
            "ring" -> AudioManager.STREAM_RING
            "notification" -> AudioManager.STREAM_NOTIFICATION
            "alarm" -> AudioManager.STREAM_ALARM
            "call" -> AudioManager.STREAM_VOICE_CALL
            else -> AudioManager.STREAM_MUSIC
        }
        val backend = object : ScreenDeviceControls.VolumeBackend {
            override fun maxIndex(stream: String) =
                audio.getStreamMaxVolume(streamType(stream))
            override fun index(stream: String) =
                audio.getStreamVolume(streamType(stream))
            override fun setIndex(stream: String, index: Int) =
                audio.setStreamVolume(streamType(stream), index, 0)
            override fun setMuted(stream: String, muted: Boolean) {
                audio.adjustStreamVolume(streamType(stream),
                    if (muted) AudioManager.ADJUST_MUTE
                    else AudioManager.ADJUST_UNMUTE, 0)
            }
            override fun isMuted(stream: String) =
                audio.isStreamMute(streamType(stream))
        }
        val out = ScreenDeviceControls.executeVolume(req, backend)
        auditLog.add("volume", "${req.stream} $op", out.outcome)
        return JSONObject()
            .put("outcome", out.outcome)
            .put("stream", out.stream)
            .put("index", out.index)
            .put("max_index", out.maxIndex)
            .put("percent", out.percent)
            .put("muted", out.muted)
    }

    /**
     * Brightness tool via Settings.System. Writing needs the
     * user-granted WRITE_SETTINGS special access (declared in the
     * manifest); without it the result is an explicit refusal and the
     * ACTION_MANAGE_WRITE_SETTINGS guidance screen for this package is
     * launched so the user can grant it, never a fake success.
     * Execution semantics live in
     * ScreenDeviceControls.executeBrightness (fake-backend tested).
     */
    fun brightnessControl(
        op: String, percent: Int?, deltaPercent: Int? = null,
    ): JSONObject {
        val req = ScreenDeviceControls.parseBrightness(op, percent, deltaPercent)
            ?: return JSONObject().put("outcome", "REJECTED_BAD_ARGS")
        val resolver = contentResolver
        val backend = object : ScreenDeviceControls.BrightnessBackend {
            override fun canWriteSettings() = Settings.System.canWrite(
                this@ScreenLegAccessibilityService)
            override fun brightnessValue() = try {
                Settings.System.getInt(resolver, Settings.System.SCREEN_BRIGHTNESS)
            } catch (_: Exception) { -1 }
            override fun autoMode() = try {
                Settings.System.getInt(
                    resolver, Settings.System.SCREEN_BRIGHTNESS_MODE) ==
                    Settings.System.SCREEN_BRIGHTNESS_MODE_AUTOMATIC
            } catch (_: Exception) { false }
            override fun putBrightness(value: Int) = Settings.System.putInt(
                resolver, Settings.System.SCREEN_BRIGHTNESS, value)
            override fun putAutoMode(auto: Boolean) = Settings.System.putInt(
                resolver, Settings.System.SCREEN_BRIGHTNESS_MODE,
                if (auto) Settings.System.SCREEN_BRIGHTNESS_MODE_AUTOMATIC
                else Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL)
            override fun launchWriteSettingsGuidance(): Boolean = try {
                startActivity(Intent(
                    Settings.ACTION_MANAGE_WRITE_SETTINGS,
                    Uri.parse("package:$packageName"))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                true
            } catch (_: Exception) { false }
        }
        val out = ScreenDeviceControls.executeBrightness(req, backend)
        auditLog.add("brightness", op, out.outcome)
        val json = JSONObject()
            .put("outcome", out.outcome)
            .put("value", out.value)
            .put("percent", out.percent ?: JSONObject.NULL)
            .put("auto", out.auto)
            .put("can_write_settings", out.canWriteSettings)
            .put("guidance_launched", out.guidanceLaunched)
        if (out.outcome == "REJECTED_PERMISSION_REQUIRED") {
            json.put("settings_action", Settings.ACTION_MANAGE_WRITE_SETTINGS)
                .put("settings_package", packageName)
                .put("message", if (out.guidanceLaunched)
                    "已打开系统设置引导：请授予 WhereverCode 修改系统设置权限后重试"
                    else "需要用户在系统设置授予 WhereverCode 修改系统设置权限")
        }
        return json
    }


    /** Torch via CameraManager.setTorchMode (no runtime permission;
     *  needs a flash unit). Failure is explicit, never fake DONE. */
    fun torchControl(state: String): JSONObject {
        val cm = getSystemService(Context.CAMERA_SERVICE) as? CameraManager
        val result = ScreenDeviceTools.executeTorch(
            state,
            { a, d, o -> auditLog.add(a, d, o) },
            {
                cm?.cameraIdList?.firstOrNull { id ->
                    cm.getCameraCharacteristics(id)
                        .get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
                }
            },
            { id, on -> cm!!.setTorchMode(id, on) },
        )
        val out = JSONObject().put("outcome", result.outcome)
        result.cameraId?.let {
            out.put("state", state.trim().lowercase()).put("camera_id", it)
        }
        return out
    }

    /** Vibrate once, bounded duration (VIBRATE normal permission). */
    fun vibrateControl(ms: Long?): JSONObject {
        val vibrator: Vibrator? =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                (getSystemService(Context.VIBRATOR_MANAGER_SERVICE)
                    as? VibratorManager)?.defaultVibrator
            } else {
                @Suppress("DEPRECATION")
                getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
            }
        val result = ScreenDeviceTools.executeVibrate(
            ms,
            { a, d, o -> auditLog.add(a, d, o) },
            { vibrator?.hasVibrator() == true },
            { duration ->
                vibrator!!.vibrate(VibrationEffect.createOneShot(
                    duration, VibrationEffect.DEFAULT_AMPLITUDE))
            },
        )
        val out = JSONObject().put("outcome", result.outcome)
        result.durationMs?.let { out.put("duration_ms", it) }
        return out
    }

    /** Read-only device status: battery / network / storage /
     *  brightness, each read independently so one failure never
     *  hides the rest; outcome is DONE only when all four read,
     *  DONE_PARTIAL when some fail, REJECTED_ALL_SECTIONS_FAILED
     *  when none read -- never fake DONE. */
    /** Read-only device-state aggregate (screen_device_status).
     *  Sections are strict (ScreenDeviceTools.parseStatusSections
     *  at the host/server); each section fails in isolation with a
     *  named error and the aggregate is DONE only when every
     *  requested section read. Desensitized by design: no WiFi
     *  SSID, IP, serial, IMEI, MAC or coordinates are ever read;
     *  the opt-in location section is permission-gated and fails
     *  explicitly without a runtime location grant. Installed
     *  apps are count-only here (the list itself is
     *  screen_app_list). iOS: NOT_IMPLEMENTED (no screen leg). */
    fun deviceStatus(
        sections: List<String> =
            ScreenDeviceTools.DEFAULT_STATUS_SECTIONS,
    ): JSONObject {
        val readers = mutableListOf<Pair<String, () -> Any>>()
        for (section in sections) {
            when (section) {
                "battery" -> readers += "battery" to {
                    // Null intent / invalid level/scale is an explicit
                    // battery-section failure (review 2ff02d8d), never a
                    // percent=null success counted toward DONE.
                    val intent = registerReceiver(null,
                        IntentFilter(Intent.ACTION_BATTERY_CHANGED))
                        ?: throw ScreenDeviceTools
                            .BatteryUnreadableException(
                                "battery_unreadable: no battery intent")
                    val level = intent.getIntExtra(
                        BatteryManager.EXTRA_LEVEL, -1)
                    val scale = intent.getIntExtra(
                        BatteryManager.EXTRA_SCALE, -1)
                    val percent = ScreenDeviceTools
                        .requireBatteryPercent(level, scale)
                    val battStatus = intent.getIntExtra(
                        BatteryManager.EXTRA_STATUS,
                        BatteryManager.BATTERY_STATUS_UNKNOWN)
                    val plugged = intent.getIntExtra(
                        BatteryManager.EXTRA_PLUGGED, 0)
                    JSONObject()
                        .put("percent", percent)
                        .put("charging", battStatus ==
                            BatteryManager.BATTERY_STATUS_CHARGING ||
                            battStatus ==
                            BatteryManager.BATTERY_STATUS_FULL)
                        .put("status", when (battStatus) {
                            BatteryManager.BATTERY_STATUS_CHARGING ->
                                "charging"
                            BatteryManager.BATTERY_STATUS_DISCHARGING ->
                                "discharging"
                            BatteryManager.BATTERY_STATUS_FULL -> "full"
                            BatteryManager
                                .BATTERY_STATUS_NOT_CHARGING ->
                                "not_charging"
                            else -> "unknown"
                        })
                        .put("plugged", when (plugged) {
                            BatteryManager.BATTERY_PLUGGED_AC -> "ac"
                            BatteryManager.BATTERY_PLUGGED_USB -> "usb"
                            BatteryManager.BATTERY_PLUGGED_WIRELESS ->
                                "wireless"
                            else -> "none"
                        })
                }
                "network" -> readers += "network" to {
                    val cm = getSystemService(
                        Context.CONNECTIVITY_SERVICE)
                        as? ConnectivityManager
                    val caps = cm?.getNetworkCapabilities(
                        cm.activeNetwork)
                    val transports = org.json.JSONArray()
                    if (caps != null) {
                        if (caps.hasTransport(
                                NetworkCapabilities.TRANSPORT_WIFI))
                            transports.put("wifi")
                        if (caps.hasTransport(
                                NetworkCapabilities
                                    .TRANSPORT_CELLULAR))
                            transports.put("cellular")
                        if (caps.hasTransport(
                                NetworkCapabilities
                                    .TRANSPORT_ETHERNET))
                            transports.put("ethernet")
                        if (caps.hasTransport(
                                NetworkCapabilities.TRANSPORT_VPN))
                            transports.put("vpn")
                    }
                    JSONObject().put("type", when {
                        caps == null -> "none"
                        caps.hasTransport(
                            NetworkCapabilities.TRANSPORT_WIFI) ->
                            "wifi"
                        caps.hasTransport(
                            NetworkCapabilities.TRANSPORT_CELLULAR) ->
                            "cellular"
                        caps.hasTransport(
                            NetworkCapabilities.TRANSPORT_ETHERNET) ->
                            "ethernet"
                        caps.hasTransport(
                            NetworkCapabilities.TRANSPORT_VPN) -> "vpn"
                        else -> "other"
                    })
                        .put("connected", caps != null)
                        .put("validated", caps?.hasCapability(
                            NetworkCapabilities
                                .NET_CAPABILITY_VALIDATED) == true)
                        .put("metered",
                            cm?.isActiveNetworkMetered == true)
                        .put("transports", transports)
                }
                "radios" -> readers += "radios" to {
                    val nm = getSystemService(
                        Context.NOTIFICATION_SERVICE)
                        as? android.app.NotificationManager
                    val filter = nm?.currentInterruptionFilter
                        ?: ScreenPhoneToggles.FILTER_UNKNOWN
                    @Suppress("DEPRECATION")
                    val locationOn = try {
                        Settings.Secure.getInt(contentResolver,
                            Settings.Secure.LOCATION_MODE,
                            Settings.Secure.LOCATION_MODE_OFF) !=
                            Settings.Secure.LOCATION_MODE_OFF
                    } catch (_: Exception) { null }
                    JSONObject()
                        .put("wifi_enabled",
                            wifiEnabled() ?: JSONObject.NULL)
                        .put("bluetooth_enabled",
                            bluetoothEnabled() ?: JSONObject.NULL)
                        .put("airplane_mode", try {
                            Settings.Global.getInt(contentResolver,
                                Settings.Global.AIRPLANE_MODE_ON,
                                0) != 0
                        } catch (_: Exception) { JSONObject.NULL })
                        .put("dnd_active", filter != 1 &&
                            ScreenDeviceTools.dndFilterName(filter) !=
                            "unknown")
                        .put("dnd_filter",
                            ScreenDeviceTools.dndFilterName(filter))
                        .put("dnd_policy_access",
                            nm?.isNotificationPolicyAccessGranted ==
                                true)
                        .put("location_enabled",
                            locationOn ?: JSONObject.NULL)
                        .put("nfc_enabled",
                            NfcAdapter.getDefaultAdapter(this)
                                ?.isEnabled ?: JSONObject.NULL)
                }
                "storage" -> readers += "storage" to {
                    val stat = StatFs(
                        Environment.getDataDirectory().path)
                    val available = stat.availableBytes
                    val total = stat.totalBytes
                    JSONObject().put("available_bytes", available)
                        .put("total_bytes", total)
                        .put("used_percent", ScreenDeviceTools
                            .usedPercent(total, available)
                            ?: JSONObject.NULL)
                        .put("available",
                            ScreenDeviceTools.formatBytes(available))
                        .put("total",
                            ScreenDeviceTools.formatBytes(total))
                }
                "memory" -> readers += "memory" to {
                    val am = getSystemService(
                        Context.ACTIVITY_SERVICE) as? ActivityManager
                        ?: throw IllegalStateException(
                            "memory_unreadable: no ActivityManager")
                    val info = ActivityManager.MemoryInfo()
                    am.getMemoryInfo(info)
                    if (info.totalMem <= 0) throw IllegalStateException(
                        "memory_unreadable: totalMem=${info.totalMem}")
                    JSONObject()
                        .put("total_bytes", info.totalMem)
                        .put("available_bytes", info.availMem)
                        .put("used_percent", ScreenDeviceTools
                            .usedPercent(info.totalMem, info.availMem)
                            ?: JSONObject.NULL)
                        .put("low_memory", info.lowMemory)
                        .put("threshold_bytes", info.threshold)
                        .put("total", ScreenDeviceTools
                            .formatBytes(info.totalMem))
                        .put("available", ScreenDeviceTools
                            .formatBytes(info.availMem))
                }
                "cpu" -> readers += "cpu" to {
                    JSONObject()
                        .put("cores",
                            Runtime.getRuntime().availableProcessors())
                        .put("arch", Build.SUPPORTED_ABIS
                            .firstOrNull() ?: JSONObject.NULL)
                        .put("sdk_int", Build.VERSION.SDK_INT)
                        .put("android_release",
                            Build.VERSION.RELEASE ?: JSONObject.NULL)
                        .put("uptime_ms",
                            SystemClock.elapsedRealtime())
                }
                "screen" -> readers += "screen" to {
                    val pm = getSystemService(Context.POWER_SERVICE)
                        as? PowerManager
                    val km = getSystemService(
                        Context.KEYGUARD_SERVICE)
                        as? android.app.KeyguardManager
                    val metrics = resources.displayMetrics
                    JSONObject()
                        .put("interactive", pm?.isInteractive
                            ?: JSONObject.NULL)
                        .put("keyguard_locked", km?.isKeyguardLocked
                            ?: JSONObject.NULL)
                        .put("orientation", ScreenDeviceTools
                            .orientationName(
                                resources.configuration.orientation))
                        .put("width_px", metrics.widthPixels)
                        .put("height_px", metrics.heightPixels)
                        .put("density_dpi", metrics.densityDpi)
                        .put("timeout_ms", try {
                            Settings.System.getInt(contentResolver,
                                Settings.System.SCREEN_OFF_TIMEOUT)
                        } catch (_: Exception) { JSONObject.NULL })
                        .put("auto_rotate", try {
                            Settings.System.getInt(contentResolver,
                                Settings.System
                                    .ACCELEROMETER_ROTATION, 0) != 0
                        } catch (_: Exception) { JSONObject.NULL })
                }
                "foreground" -> readers += "foreground" to {
                    val pkg = try {
                        rootInActiveWindow?.packageName?.toString()
                    } catch (_: Exception) { null }
                    JSONObject()
                        .put("package", pkg ?: JSONObject.NULL)
                        .put("target_package",
                            targetPackage ?: JSONObject.NULL)
                        .put("is_own_package", pkg == packageName)
                }
                "apps" -> readers += "apps" to {
                    val count = launcherApps(500).size
                    JSONObject()
                        .put("launcher_visible_count", count)
                        .put("count_capped", count >= 500)
                        .put("semantics",
                            "launcher-visible count only; the list " +
                                "itself is screen_app_list")
                }
                "brightness" -> readers += "brightness" to {
                    val value = Settings.System.getInt(contentResolver,
                        Settings.System.SCREEN_BRIGHTNESS)
                    val auto = Settings.System.getInt(contentResolver,
                        Settings.System.SCREEN_BRIGHTNESS_MODE) ==
                        Settings.System
                            .SCREEN_BRIGHTNESS_MODE_AUTOMATIC
                    JSONObject().put("value", value)
                        .put("percent", ScreenDeviceControls
                            .brightnessToPercent(value))
                        .put("auto", auto)
                }
                "location" -> readers += "location" to {
                    // Sensitive: explicit permission gate, and
                    // coordinates are redacted even with a grant
                    // (this surface reports state, not position).
                    val granted = checkSelfPermission(
                        android.Manifest.permission
                            .ACCESS_FINE_LOCATION) ==
                        PackageManager.PERMISSION_GRANTED ||
                        checkSelfPermission(
                            android.Manifest.permission
                                .ACCESS_COARSE_LOCATION) ==
                        PackageManager.PERMISSION_GRANTED
                    ScreenDeviceTools
                        .requireLocationPermission(granted)
                    @Suppress("DEPRECATION")
                    val enabled = Settings.Secure.getInt(
                        contentResolver,
                        Settings.Secure.LOCATION_MODE,
                        Settings.Secure.LOCATION_MODE_OFF) !=
                        Settings.Secure.LOCATION_MODE_OFF
                    JSONObject()
                        .put("enabled", enabled)
                        .put("coordinates", JSONObject.NULL)
                        .put("coordinates_redacted", true)
                }
                else -> readers += section to {
                    throw IllegalArgumentException(
                        "unknown_section: $section")
                }
            }
        }
        val status = ScreenDeviceTools.collectStatus(readers)
        val out = JSONObject().put("outcome", status.outcome)
            .put("sections_requested",
                org.json.JSONArray(sections))
        for ((name, section) in status.sections) {
            out.put(name, section.getOrElse {
                JSONObject().put("error",
                    ScreenDeviceTools.statusSectionError(it))
            })
        }
        auditLog.add("device_status", sections.joinToString(","),
            status.outcome)
        return out
    }

    fun emergencyStopNow(): Int {
        // screen_stop must also drop the keep-awake wake lock.
        if (keepAwakeController.emergencyRelease()) {
            auditLog.add("keep_awake", "emergency_stop", "released")
        }
        RawControlLifecycle.onEmergencyStop(rawControlArm)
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

        @Volatile
        var instance: ScreenLegAccessibilityService? = null
            private set

        fun isConnected(): Boolean = instance != null
    }
}

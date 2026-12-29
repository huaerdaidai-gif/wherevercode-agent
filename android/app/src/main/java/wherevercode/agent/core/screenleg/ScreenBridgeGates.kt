package wherevercode.agent.core.screenleg


/**
 * Generation gate for ScreenCommandBridge: stop() during a blocking
 * long-poll must invalidate the in-flight generation so its claim
 * result is never executed after stop/restart (review 86b2952c).
 */
internal class BridgeGenerationGate {
    // One lock serializes start/stop with tryBegin: the
    // check-generation-and-mark-started transition and stop's
    // invalidation cannot interleave, so a command either begins
    // strictly before stop (started: execute + REPORT) or sees the
    // stopped generation (not started: RELEASE). There is no window
    // where stop has returned yet a not-yet-started command starts.
    private val lock = Any()
    private var running = false
    private var generation = 0L
    private var startedGeneration = -1L

    /** Returns the new generation, or -1 if already running. */
    fun start(): Long = synchronized(lock) {
        if (running) return -1L
        running = true
        ++generation
    }

    fun stop() {
        synchronized(lock) {
            generation++
            running = false
        }
    }

    fun isCurrent(gen: Long): Boolean = synchronized(lock) {
        running && generation == gen
    }

    /**
     * Atomically check [gen] is still current and mark its command
     * as started. Returns true iff the caller won against stop():
     * the command is then considered started and must execute and
     * REPORT even if stop() lands during execution. False means
     * stop() won first: the command never started and must be
     * RELEASEd back to the queue.
     */
    fun tryBegin(gen: Long): Boolean = synchronized(lock) {
        if (!running || generation != gen) return false
        startedGeneration = gen
        true
    }
}

/**
 * What pollOnce must do with a claimed command. stop() semantics:
 * it prevents starting a not-yet-started command (RELEASE it back
 * to the queue); it does not interrupt an action already executing
 * in ScreenLegHost — that action completes and its result is still
 * reported (REPORT), so no executed command is silently dropped.
 * Emergency stop of an in-flight gesture is the screen leg's own
 * screen_stop, not bridge stop().
 */
internal object BridgeClaimDecision {
    enum class Action { EXECUTE, RELEASE, REPORT }
    fun afterClaim(generationCurrent: Boolean): Action =
        if (generationCurrent) Action.EXECUTE else Action.RELEASE
    fun afterExecute(): Action = Action.REPORT
}

/** Coordinate bounds: finite, non-negative, last valid pixel is (width-1, height-1). */
internal object CoordinateGate {
    fun validTap(parts: List<Float>, width: Int, height: Int): Boolean =
        parts.size == 2 && validPoint(parts[0], parts[1], width, height)

    fun validSwipe(parts: List<Float>, width: Int, height: Int): Boolean =
        parts.size == 4 &&
            validPoint(parts[0], parts[1], width, height) &&
            validPoint(parts[2], parts[3], width, height)

    /** Validates 2-10 simultaneous swipe paths, flattened as x1,y1,x2,y2 per path. */
    fun validMultiSwipe(parts: List<Float>, width: Int, height: Int): Boolean {
        val pathCount = parts.size / 4
        return parts.size % 4 == 0 && pathCount in 2..10 &&
            parts.chunked(4).all { validSwipe(it, width, height) }
    }

    private fun validPoint(x: Float, y: Float, width: Int, height: Int): Boolean =
        x.isFinite() && y.isFinite() && x >= 0f && y >= 0f &&
            width > 0 && height > 0 && x < width && y < height
}

/**
 * Strict coordinate field parsing: exact field count, every field
 * non-empty and parseable as a finite float. A malformed field is
 * rejected outright, never silently dropped (dropping could shrink
 * a bad input into a valid-looking 2/4 coordinates).
 */
internal object CoordinateParser {
    fun parse(raw: String, expectedFields: Int): List<Float>? {
        val fields = raw.split(",")
        if (fields.size != expectedFields) return null
        val values = ArrayList<Float>(expectedFields)
        for (field in fields) {
            val trimmed = field.trim()
            if (trimmed.isEmpty()) return null
            val value = trimmed.toFloatOrNull() ?: return null
            if (!value.isFinite()) return null
            values.add(value)
        }
        return values
    }
}

/**
 * Raw global-action gate (review 43e05589): coordinate tap/swipe and
 * launch:<package> bypass element identity, so they get the same
 * tiering as element clicks, fail-closed:
 * - measured foreground unknown/blank -> deny (never guess the target);
 * - own App measured in foreground -> direct (same tier as own clicks);
 * - any other App -> only while a human approval is armed
 *   (diagnostics-page approve), otherwise deny. The agent setting a
 *   target package is NOT authorization: measured foreground must also
 *   match the claimed target for gestures.
 */
internal object RawGlobalActionGate {
    const val OWN_PACKAGE = "wherevercode.agent"

    fun gestureAllowed(
        measuredForeground: String?,
        claimedTarget: String?,
        humanArmed: Boolean,
    ): Boolean {
        if (measuredForeground.isNullOrBlank()) return false
        if (claimedTarget.isNullOrBlank()) return false
        if (measuredForeground != claimedTarget) return false
        if (measuredForeground == OWN_PACKAGE) return true
        return humanArmed
    }

    fun launchAllowed(packageToLaunch: String, humanArmed: Boolean): Boolean {
        if (packageToLaunch.isBlank()) return false
        if (packageToLaunch == OWN_PACKAGE) return true
        return humanArmed
    }
}

/**
 * Human arm state for raw control. ONLY the dedicated diagnostics-page
 * human entry arms it; approving a single element confirmation must
 * never arm raw control (review 2d762558) -- there is deliberately no
 * arm call on the element-approval path.
 *
 * Two human modes: a finite TTL window (armByHuman, auto-disarms at
 * expiry) and the diagnostics-page always-on switch
 * (armAlwaysOnByHuman, still armed past 60s until the switch is
 * turned OFF (disarmByHumanSwitch) or emergency stop / interrupt /
 * destroy / service reconnect clears it). State is
 * in-memory only -- never persisted -- so process death or a fresh
 * service instance starts disarmed. Every arm/disarm transition is
 * audited exactly once through [audit]; element approval neither
 * arms, extends, clears, nor audits.
 */
internal class RawControlArmState(
    private val audit: (action: String, detail: String, outcome: String) -> Unit =
        { _, _, _ -> },
) {
    private val lock = Any()
    private var alwaysOn = false
    private var armedUntilMs: Long = 0

    fun armByHuman(nowMs: Long, ttlMs: Long) {
        synchronized(lock) {
            alwaysOn = false
            armedUntilMs = when {
                ttlMs <= 0 -> nowMs
                ttlMs > Long.MAX_VALUE - nowMs -> Long.MAX_VALUE
                else -> nowMs + ttlMs
            }
        }
        audit("raw_control_arm", "human", "armed_ttl_ms=$ttlMs")
    }

    /** Diagnostics-page always-on switch ON: no TTL expiry; the
     *  switch's OFF (disarmByHumanSwitch) or an explicit lifecycle
     *  clear (emergency stop / interrupt / destroy / reconnect)
     *  disarms. */
    fun armAlwaysOnByHuman(nowMs: Long) {
        synchronized(lock) {
            alwaysOn = true
            armedUntilMs = 0
        }
        audit("raw_control_arm", "human_always_on", "armed")
    }

    /** Diagnostics-page switch OFF: directly clears any arm and
     *  audits the transition once (reason human_switch_off); a
     *  no-op with no audit when already disarmed. */
    fun disarmByHumanSwitch() = clear("human_switch_off")

    /** Called by approvePending (element approval path): deliberately
     *  does NOT arm raw control. Regression-tested directly. */
    fun onElementApproved() { /* no-op by design, review 2d762558 */ }

    fun isArmed(nowMs: Long): Boolean {
        var expired = false
        val armed = synchronized(lock) {
            when {
                alwaysOn -> true
                armedUntilMs > 0 && nowMs >= armedUntilMs -> {
                    armedUntilMs = 0
                    expired = true
                    false
                }
                else -> nowMs < armedUntilMs
            }
        }
        // Finite window timed out: auto-disarm, audited once (the
        // state is already reset, so later polls cannot re-audit).
        if (expired) audit("raw_control_disarm", "expired", "disarmed")
        return armed
    }

    fun isAlwaysOn(): Boolean = synchronized(lock) { alwaysOn }

    fun clear(reason: String = "clear") {
        val wasArmed = synchronized(lock) {
            val was = alwaysOn || armedUntilMs > 0
            alwaysOn = false
            armedUntilMs = 0
            was
        }
        if (wasArmed) audit("raw_control_disarm", reason, "disarmed")
    }
}

/**
 * App-management + radio-toggle gate. Listing launcher apps and
 * reading WiFi/Bluetooth state are read-only. Mutating another app
 * (stop/uninstall) or flipping a radio is device-global, so it
 * follows the raw-control tiering: own package direct, any other
 * package / radio only while a human approval is armed. Own-package
 * stop/uninstall is refused outright (never kill the leg itself).
 */
internal object AppManageGate {
    // Android 11+ package visibility (review f321f6b2 round 3):
    // AndroidManifest declares <queries> for exactly this
    // MAIN/LAUNCHER intent (no QUERY_ALL_PACKAGES). The service
    // must query with these same constants so the declared scope
    // and the runtime query cannot drift apart.
    const val LAUNCHER_QUERY_ACTION = "android.intent.action.MAIN"
    const val LAUNCHER_QUERY_CATEGORY =
        "android.intent.category.LAUNCHER"

    // Stop semantics are split by name (review f321f6b2 round 3):
    // the screen leg can only killBackgroundProcesses, while the
    // Hand path runs am force-stop. Neither may borrow the
    // other's name or outcome.
    const val KILL_BACKGROUND_ACTION = "screen_app_kill_background"
    const val KILL_BACKGROUND_OUTCOME = "DONE_BACKGROUND_KILLED"
    const val KILL_BACKGROUND_SEMANTICS =
        "kill_background_only_not_force_stop"

    /**
     * Existence check under API 30+ package-visibility filtering:
     * getPackageInfo alone can throw for an installed package
     * outside the declared query scope, so a package that is
     * visible through the declared MAIN/LAUNCHER query also
     * counts as installed. Both signals false = not installed
     * (or not visible); never guessed true.
     */
    fun packageVisible(directInfoFound: Boolean,
                       launcherQueryFound: Boolean): Boolean =
        directInfoFound || launcherQueryFound

    private val PACKAGE_RE = Regex(
        "[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)+")

    fun validPackage(pkg: String): Boolean =
        pkg.length in 3..200 && PACKAGE_RE.matches(pkg)

    /** stop/uninstall: own package never, others need human arm. */
    fun appMutateAllowed(pkg: String, humanArmed: Boolean): Boolean {
        if (!validPackage(pkg)) return false
        if (pkg == RawGlobalActionGate.OWN_PACKAGE) return false
        return humanArmed
    }

    /** Radio toggles affect the whole device: human arm required. */
    fun radioAllowed(humanArmed: Boolean): Boolean = humanArmed

    /** Parse on/off tokens; null for anything else, never guessed. */
    fun parseToggle(raw: String): Boolean? = when (raw.trim().lowercase()) {
        "on", "enable", "enabled", "true", "1" -> true
        "off", "disable", "disabled", "false", "0" -> false
        else -> null
    }
}

/**
 * Radio toggle completion check (review f321f6b2 round 2):
 * WifiManager.setWifiEnabled / BluetoothAdapter.enable()/disable()
 * returning true only means the request was accepted, not that the
 * radio has actually switched. Poll the real state until it equals
 * the target; only then is the outcome DONE. On timeout, unreadable
 * state (null), or interruption the outcome is
 * PENDING_STATE_UNCONFIRMED -- never DONE -- because the switch may
 * still land later or may never land. Clock/sleep are injectable so
 * the unchanged / delayed / timeout cases are unit-testable without
 * real waiting.
 */
internal object RadioToggleVerifier {
    const val DONE = "DONE"
    const val PENDING = "PENDING_STATE_UNCONFIRMED"
    const val DEFAULT_TIMEOUT_MS = 10_000L
    const val DEFAULT_POLL_MS = 200L

    fun awaitState(
        target: Boolean,
        timeoutMs: Long = DEFAULT_TIMEOUT_MS,
        pollMs: Long = DEFAULT_POLL_MS,
        readState: () -> Boolean?,
        sleep: (Long) -> Unit = { Thread.sleep(it) },
        nowMs: () -> Long = System::currentTimeMillis,
    ): String {
        val timeout = timeoutMs.coerceAtLeast(0L)
        val poll = pollMs.coerceAtLeast(1L)
        val deadline = nowMs() + timeout
        while (true) {
            if (readState() == target) return DONE
            val remaining = deadline - nowMs()
            if (remaining <= 0L) return PENDING
            try {
                sleep(minOf(poll, remaining))
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                return PENDING
            }
        }
    }
}

internal object RawControlLifecycle {
    fun onInterrupt(arm: RawControlArmState) = arm.clear("interrupt")
    fun onDestroy(arm: RawControlArmState) = arm.clear("destroy")
    fun onEmergencyStop(arm: RawControlArmState) =
        arm.clear("emergency_stop")
    /** Service (re)connect -- including same-process reconnect after
     *  the accessibility service was toggled -- must not resurrect a
     *  previous arm; a human must re-arm from the diagnostics page. */
    fun onServiceConnected(arm: RawControlArmState) =
        arm.clear("service_connected")
}

/**
 * Service-entry controller for raw-control human arming (review
 * round 3): ScreenLegAccessibilityService owns exactly one entry
 * wrapping its RawControlArmState and delegates every human
 * arm/disarm and the onServiceConnected clear through it, so the
 * production wiring is MainActivity switch -> service explicit
 * always-on methods -> this entry -> RawControlArmState. No
 * Android types here, so that wiring (not just the state helper)
 * is unit-testable with a fake clock. Element approval has no
 * method on this entry and cannot arm, extend, or clear.
 */
internal class RawControlServiceEntry(
    private val arm: RawControlArmState,
    private val nowMs: () -> Long = System::currentTimeMillis,
) {
    companion object {
        /** Legacy finite human-arm window; NOT the always-on switch. */
        const val FINITE_ARM_TTL_MS = 60_000L
    }

    /** Diagnostics-page switch ON: always-on, no TTL expiry. */
    fun armAlwaysOnByHuman() = arm.armAlwaysOnByHuman(nowMs())

    /** Diagnostics-page switch OFF: immediate clear + audit once. */
    fun disarmByHumanSwitch() = arm.disarmByHumanSwitch()

    /** Legacy finite entry: arms for FINITE_ARM_TTL_MS only and
     *  auto-expires; it must never be wired to the ON switch. */
    fun armFiniteByHuman() = arm.armByHuman(nowMs(), FINITE_ARM_TTL_MS)

    /** Exact call the service onServiceConnected override makes:
     *  same-process reconnect clears any previous arm. */
    fun onServiceConnected() = RawControlLifecycle.onServiceConnected(arm)

    fun isAlwaysOn(): Boolean = arm.isAlwaysOn()

    fun isArmed(): Boolean = arm.isArmed(nowMs())
}

/**
 * Display-action gate for screen rotation, screen lock and wake.
 * Rotation and lock change device-global state (they bypass element
 * identity just like raw gestures), so they follow the same
 * fail-closed tiering as RawGlobalActionGate:
 * - measured foreground unknown/blank -> deny (never guess the target);
 * - own App measured in foreground -> direct (same tier as own clicks);
 * - any other App -> only while a human approval is armed
 *   (diagnostics-page approve), otherwise deny. The agent setting a
 *   target package is NOT authorization: measured foreground must
 *   also match the claimed target.
 * Wake (screen on) is the read-like recovery direction: it never
 * bypasses a PIN/password lockscreen (the system still shows the
 * secure lock), so it only needs the service connected -- the same
 * tier as wake_front today.
 */
internal object ScreenDisplayGate {
    /** Surface.ROTATION_* values: 0=portrait, 1=landscape, 2=reverse portrait, 3=reverse landscape. */
    const val ROTATION_PORTRAIT = 0
    const val ROTATION_LANDSCAPE = 1
    const val ROTATION_REVERSE_PORTRAIT = 2
    const val ROTATION_REVERSE_LANDSCAPE = 3

    /**
     * Parse a rotate direction token. Accepted: portrait/0, landscape/1,
     * reverse_portrait/2, reverse_landscape/3 (case-insensitive).
     * Returns null for anything else -- never silently guessed.
     */
    fun parseRotation(raw: String): Int? = when (raw.trim().lowercase()) {
        "portrait", "0" -> ROTATION_PORTRAIT
        "landscape", "1" -> ROTATION_LANDSCAPE
        "reverse_portrait", "reverse-portrait", "2" -> ROTATION_REVERSE_PORTRAIT
        "reverse_landscape", "reverse-landscape", "3" -> ROTATION_REVERSE_LANDSCAPE
        else -> null
    }

    fun rotateAllowed(
        measuredForeground: String?,
        claimedTarget: String?,
        humanArmed: Boolean,
    ): Boolean = RawGlobalActionGate.gestureAllowed(
        measuredForeground, claimedTarget, humanArmed)

    fun lockAllowed(
        measuredForeground: String?,
        claimedTarget: String?,
        humanArmed: Boolean,
    ): Boolean = RawGlobalActionGate.gestureAllowed(
        measuredForeground, claimedTarget, humanArmed)

    /** Wake only turns the screen on; a secure lockscreen still gates
     *  interaction afterwards, so no human arm is required. */
    fun wakeAllowed(serviceConnected: Boolean): Boolean = serviceConnected
}

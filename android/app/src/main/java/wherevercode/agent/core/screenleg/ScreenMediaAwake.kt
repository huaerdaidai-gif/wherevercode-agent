package wherevercode.agent.core.screenleg

/**
 * Pure logic for the media / keep-awake screen tools
 * (screen_media, screen_keep_awake). Android-free so unit tests
 * cover the argument contract and outcome semantics without a
 * device; the service adapts AudioManager / PowerManager to the
 * backends below.
 *
 * Semantics are reported, never faked:
 * - screen_media status only reads what AudioManager exposes
 *   (isMusicActive). There is no media-session permission, so no
 *   track title/artist/position is ever invented. Control ops
 *   dispatch a media KeyEvent (DOWN+UP pair) via
 *   AudioManager.dispatchMediaKeyEvent; DONE means the key was
 *   dispatched, NOT that a player obeyed it. The read-back
 *   isMusicActive is attached as observed state, never dressed
 *   up as confirmation.
 * - screen_keep_awake holds a PARTIAL_WAKE_LOCK: the CPU stays
 *   awake, the screen does NOT (screen timeout belongs to the
 *   device2 screen_screen_timeout tool). The lock is acquired
 *   with a timeout so it auto-releases at the deadline even if
 *   this process dies; screen_stop emergency-releases it.
 * - iOS has no screen leg for these actions: NOT_IMPLEMENTED
 *   there, stated in docs/phone-media-awake-20261229.md instead
 *   of pretending parity.
 *
 * Actions are broadcast in screen_status.media_awake_actions.
 * Mutations need a human arm (AppManageGate.radioAllowed, same
 * tier as the phone toggles); reading state needs no arm.
 * Audit records only op/outcome, never content.
 */
object ScreenMediaAwake {

    val ACTIONS = setOf("screen_media", "screen_keep_awake")

    const val MEDIA_SEMANTICS =
        "DONE only means the media key was dispatched via " +
            "AudioManager.dispatchMediaKeyEvent; it does not " +
            "guarantee any player responded. music_active is the " +
            "observed AudioManager.isMusicActive read-back."

    const val KEEP_AWAKE_SEMANTICS =
        "PARTIAL_WAKE_LOCK keeps the CPU awake only; it does " +
            "not keep the screen on (screen timeout is a " +
            "separate control)."

    // android.view.KeyEvent media key codes, mirrored
    // Android-free (KEYCODE_MEDIA_*).
    const val KEY_MEDIA_PLAY = 126
    const val KEY_MEDIA_PAUSE = 127
    const val KEY_MEDIA_PLAY_PAUSE = 85
    const val KEY_MEDIA_NEXT = 87
    const val KEY_MEDIA_PREVIOUS = 88
    const val KEY_MEDIA_STOP = 86
    const val KEY_MEDIA_FAST_FORWARD = 90
    const val KEY_MEDIA_REWIND = 89

    private val MEDIA_KEYS = mapOf(
        "play" to KEY_MEDIA_PLAY,
        "pause" to KEY_MEDIA_PAUSE,
        "play_pause" to KEY_MEDIA_PLAY_PAUSE,
        "next" to KEY_MEDIA_NEXT,
        "previous" to KEY_MEDIA_PREVIOUS,
        "stop" to KEY_MEDIA_STOP,
        "fast_forward" to KEY_MEDIA_FAST_FORWARD,
        "rewind" to KEY_MEDIA_REWIND,
    )

    val MEDIA_OPS: Set<String> = MEDIA_KEYS.keys + "status"

    sealed interface MediaRequest {
        data object Status : MediaRequest
        data class Control(val op: String, val keyCode: Int) :
            MediaRequest
    }

    /** op=status/play/pause/play_pause/next/previous/stop/
     *  fast_forward/rewind (empty = status); null = bad args. */
    fun parseMedia(op: String): MediaRequest? {
        val normalized = op.trim().lowercase()
        if (normalized.isEmpty() || normalized == "status") {
            return MediaRequest.Status
        }
        val keyCode = MEDIA_KEYS[normalized] ?: return null
        return MediaRequest.Control(normalized, keyCode)
    }

    interface MediaBackend {
        /** AudioManager.isMusicActive, or null when unreadable. */
        fun isMusicActive(): Boolean?
        /**
         * Dispatch one media KeyEvent (down=true is ACTION_DOWN,
         * false is ACTION_UP). Returns the platform dispatch
         * result (AudioManager.dispatchMediaKeyEvent): false
         * means the event was not dispatched. May also throw;
         * either way the caller reports the failure honestly
         * instead of a fake DONE.
         */
        fun dispatchKey(keyCode: Int, down: Boolean): Boolean
    }

    data class MediaOutcome(
        val outcome: String,
        val op: String,
        val keyCode: Int?,
        val musicActiveBefore: Boolean?,
        val musicActiveAfter: Boolean?,
    )

    fun executeMedia(
        req: MediaRequest,
        humanArmed: Boolean,
        backend: MediaBackend,
    ): MediaOutcome {
        fun read(): Boolean? = try { backend.isMusicActive() }
            catch (_: Exception) { null }
        val before = read()
        if (req is MediaRequest.Status) {
            return MediaOutcome("DONE", "status", null, before, before)
        }
        val control = req as MediaRequest.Control
        if (!AppManageGate.radioAllowed(humanArmed)) {
            // No key is dispatched without the human arm.
            return MediaOutcome(
                "REJECTED_CONFIRMATION_REQUIRED", control.op,
                control.keyCode, before, before)
        }
        // DONE only when both DOWN and UP report dispatched.
        // Any false/exception is a sticky failure; UP is still
        // attempted (and retried once) as best-effort cleanup so
        // a dispatched DOWN never leaves the key hanging, but a
        // successful cleanup retry does not erase the failure.
        var failed = false
        try {
            if (!backend.dispatchKey(control.keyCode, true)) {
                failed = true
            }
        } catch (_: Exception) {
            failed = true
        }
        var upDispatched = false
        var upAttempts = 0
        while (!upDispatched && upAttempts < 2) {
            upAttempts++
            try {
                if (backend.dispatchKey(control.keyCode, false)) {
                    upDispatched = true
                    break
                }
                failed = true
            } catch (_: Exception) {
                failed = true
            }
        }
        if (failed || !upDispatched) {
            return MediaOutcome(
                "REJECTED_PERFORM_FAILED", control.op,
                control.keyCode, before, read())
        }
        return MediaOutcome(
            "DONE", control.op, control.keyCode, before, read())
    }

    const val KEEP_AWAKE_DEFAULT_MINUTES = 30
    const val KEEP_AWAKE_MIN_MINUTES = 1
    const val KEEP_AWAKE_MAX_MINUTES = 240

    sealed interface KeepAwakeRequest {
        data object Status : KeepAwakeRequest
        data class On(val minutes: Int) : KeepAwakeRequest
        data object Off : KeepAwakeRequest
    }

    /**
     * op=status/on/off (empty = status). minutes is only valid
     * with op=on (default 30, range 1..240); out-of-range is
     * rejected, never clamped or guessed. Null = bad args.
     */
    fun parseKeepAwake(
        op: String,
        minutes: Int?,
    ): KeepAwakeRequest? =
        when (op.trim().lowercase()) {
            "", "status" ->
                if (minutes == null) KeepAwakeRequest.Status
                else null
            "on" -> {
                val value = minutes ?: KEEP_AWAKE_DEFAULT_MINUTES
                if (value in KEEP_AWAKE_MIN_MINUTES..
                    KEEP_AWAKE_MAX_MINUTES) {
                    KeepAwakeRequest.On(value)
                } else {
                    null
                }
            }
            "off" ->
                if (minutes == null) KeepAwakeRequest.Off else null
            else -> null
        }

    interface WakeBackend {
        fun isHeld(): Boolean
        /** Acquire (or extend) with an auto-release timeout. */
        fun acquire(timeoutMs: Long)
        fun release()
    }

    data class KeepAwakeOutcome(
        val outcome: String,
        val op: String,
        val held: Boolean?,
        val remainingSeconds: Long?,
        val minutes: Int? = null,
        val refreshed: Boolean = false,
    )

    /**
     * Stateful keep-awake holder: tracks the deadline so status
     * can report remaining time and a repeat `on` refreshes it.
     * The backend lock itself is timeout-acquired, so expiry
     * auto-releases even without this controller; refreshExpired
     * also releases explicitly when a later call observes the
     * deadline has passed (and keeps fake backends honest).
     */
    class KeepAwakeController(
        private val backend: WakeBackend,
        private val clockMs: () -> Long,
    ) {
        private var deadlineMs: Long? = null

        private fun heldOrNull(): Boolean? =
            try { backend.isHeld() } catch (_: Exception) { null }

        private fun refreshExpired(now: Long) {
            val deadline = deadlineMs ?: return
            if (now < deadline) return
            // Deadline passed: the timed lock auto-releases in
            // the system; release explicitly too so a still-held
            // lock never outlives its deadline.
            try {
                if (backend.isHeld()) backend.release()
            } catch (_: Exception) {
                // Read-back below reports the real held state.
            }
            deadlineMs = null
        }

        private fun remainingSeconds(
            held: Boolean?,
            now: Long,
        ): Long? = when {
            held == null -> null
            !held -> 0L
            else -> deadlineMs?.let {
                maxOf(0L, (it - now + 999L) / 1000L)
            }
        }

        @Synchronized
        fun execute(
            req: KeepAwakeRequest,
            humanArmed: Boolean,
        ): KeepAwakeOutcome {
            val now = clockMs()
            refreshExpired(now)
            val heldBefore = heldOrNull()
            return when (req) {
                is KeepAwakeRequest.Status -> KeepAwakeOutcome(
                    if (heldBefore == null) {
                        "REJECTED_PERFORM_FAILED"
                    } else {
                        "DONE"
                    },
                    "status", heldBefore,
                    remainingSeconds(heldBefore, now))
                is KeepAwakeRequest.On -> {
                    if (!AppManageGate.radioAllowed(humanArmed)) {
                        return KeepAwakeOutcome(
                            "REJECTED_CONFIRMATION_REQUIRED", "on",
                            heldBefore,
                            remainingSeconds(heldBefore, now),
                            req.minutes)
                    }
                    try {
                        backend.acquire(req.minutes * 60_000L)
                    } catch (_: Exception) {
                        val held = heldOrNull()
                        return KeepAwakeOutcome(
                            "REJECTED_PERFORM_FAILED", "on", held,
                            remainingSeconds(held, now), req.minutes)
                    }
                    val held = heldOrNull()
                    if (held != true) {
                        // Acquire returned but the lock is not
                        // held: never report DONE.
                        deadlineMs = null
                        return KeepAwakeOutcome(
                            "REJECTED_PERFORM_FAILED", "on", held,
                            remainingSeconds(held, now), req.minutes)
                    }
                    deadlineMs = now + req.minutes * 60_000L
                    KeepAwakeOutcome(
                        "DONE", "on", true,
                        remainingSeconds(true, now), req.minutes,
                        refreshed = heldBefore == true)
                }
                is KeepAwakeRequest.Off -> {
                    if (!AppManageGate.radioAllowed(humanArmed)) {
                        return KeepAwakeOutcome(
                            "REJECTED_CONFIRMATION_REQUIRED", "off",
                            heldBefore,
                            remainingSeconds(heldBefore, now))
                    }
                    if (heldBefore == false) {
                        deadlineMs = null
                        return KeepAwakeOutcome(
                            "DONE_ALREADY", "off", false, 0L)
                    }
                    try {
                        backend.release()
                    } catch (_: Exception) {
                        val held = heldOrNull()
                        if (held == false) deadlineMs = null
                        return KeepAwakeOutcome(
                            "REJECTED_PERFORM_FAILED", "off", held,
                            remainingSeconds(held, now))
                    }
                    val held = heldOrNull()
                    if (held == false) {
                        deadlineMs = null
                        KeepAwakeOutcome("DONE", "off", false, 0L)
                    } else {
                        KeepAwakeOutcome(
                            "REJECTED_PERFORM_FAILED", "off", held,
                            remainingSeconds(held, now))
                    }
                }
            }
        }

        /**
         * screen_stop emergency release. Returns true only when
         * a held lock was actually released (read back).
         */
        @Synchronized
        fun emergencyRelease(): Boolean {
            val wasHeld = heldOrNull() == true
            try {
                if (wasHeld) backend.release()
            } catch (_: Exception) {
                // Read-back decides the reported result.
            }
            deadlineMs = null
            return wasHeld && heldOrNull() == false
        }
    }
}

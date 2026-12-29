package wherevercode.agent.core.screenleg

/**
 * Pure logic for the phone-toggle screen tools that were still
 * missing after WiFi/Bluetooth: airplane mode
 * (screen_airplane_mode) and Do Not Disturb (screen_dnd).
 * Android-free so unit tests cover the argument contract and the
 * outcome semantics without a device; the service adapts
 * Settings.Global / NotificationManager to the backends below.
 *
 * System limits are reported, never faked:
 * - Airplane mode: Settings.Global.AIRPLANE_MODE_ON is writable
 *   only by system apps (or with WRITE_SECURE_SETTINGS granted
 *   out of band). A refused write opens the system airplane-mode
 *   settings and reports PENDING_USER_CONFIRM, exactly like the
 *   WiFi/Bluetooth panel fallback.
 * - DND: changing the interruption filter needs the user-granted
 *   notification-policy access. Without it the outcome is
 *   REJECTED_PERMISSION_REQUIRED and the policy-access settings
 *   guidance is launched; no fake DONE.
 * - iOS has no equivalent public API for any of the four toggles
 *   (WiFi/Bluetooth/airplane/DND); the screen leg is Android-only
 *   and this is stated in docs/phone-toggles-20261229.md instead
 *   of pretending parity.
 *
 * Actions are broadcast in screen_status.phone_toggle_actions.
 * Mutations are device-global (airplane mode drops the control
 * channel itself), so they follow the radio tiering: a human arm
 * is required (AppManageGate.radioAllowed). Reading state is
 * read-only and needs no arm.
 */
object ScreenPhoneToggles {

    val ACTIONS = setOf("screen_airplane_mode", "screen_dnd")

    // NotificationManager interruption-filter values, mirrored
    // Android-free (INTERRUPTION_FILTER_*).
    const val FILTER_UNKNOWN = 0
    const val FILTER_ALL = 1
    const val FILTER_PRIORITY = 2
    const val FILTER_NONE = 3
    const val FILTER_ALARMS = 4

    /** Settings.ACTION_AIRPLANE_MODE_SETTINGS, mirrored. */
    const val AIRPLANE_SETTINGS_ACTION =
        "android.settings.AIRPLANE_MODE_SETTINGS"

    /** Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS. */
    const val POLICY_ACCESS_SETTINGS_ACTION =
        "android.settings.NOTIFICATION_POLICY_ACCESS_SETTINGS"

    sealed interface ToggleRequest {
        data object Status : ToggleRequest
        data class Set(val on: Boolean) : ToggleRequest
    }

    /** state=on/off/status (empty = status); null = bad args. */
    fun parseToggle(state: String): ToggleRequest? =
        when (state.trim().lowercase()) {
            "", "status" -> ToggleRequest.Status
            else -> AppManageGate.parseToggle(state)
                ?.let { ToggleRequest.Set(it) }
        }

    /**
     * DND strength for state=on: priority (important
     * interruptions, the default), none (total silence) or
     * alarms (alarms only). Empty = priority; null = bad args.
     * A mode with state=off/status is rejected by the caller
     * contract (parseDnd), never silently ignored.
     */
    fun parseDndMode(mode: String): Int? =
        when (mode.trim().lowercase()) {
            "", "priority", "important" -> FILTER_PRIORITY
            "none", "total" -> FILTER_NONE
            "alarms", "alarm" -> FILTER_ALARMS
            else -> null
        }

    sealed interface DndRequest {
        data object Status : DndRequest
        data class Set(val filter: Int) : DndRequest
    }

    fun parseDnd(state: String, mode: String): DndRequest? {
        val toggle = parseToggle(state) ?: return null
        val hasMode = mode.isNotBlank()
        return when (toggle) {
            is ToggleRequest.Status ->
                if (hasMode) null else DndRequest.Status
            is ToggleRequest.Set -> if (toggle.on) {
                parseDndMode(mode)?.let { DndRequest.Set(it) }
            } else {
                if (hasMode) null else DndRequest.Set(FILTER_ALL)
            }
        }
    }

    /** DND is on whenever the filter is not ALL; UNKNOWN unreadable. */
    fun dndEnabled(filter: Int): Boolean? = when (filter) {
        FILTER_ALL -> false
        FILTER_PRIORITY, FILTER_NONE, FILTER_ALARMS -> true
        else -> null
    }

    fun dndModeName(filter: Int): String = when (filter) {
        FILTER_ALL -> "off"
        FILTER_PRIORITY -> "priority"
        FILTER_NONE -> "none"
        FILTER_ALARMS -> "alarms"
        else -> "unknown"
    }

    interface AirplaneBackend {
        /** Current state, or null when unreadable. */
        fun read(): Boolean?
        /**
         * Attempt the Settings.Global write. False (or a
         * SecurityException) when the system refuses, which is
         * the normal case for a non-system app.
         */
        fun write(on: Boolean): Boolean
        /** Open airplane-mode settings; true if launched. */
        fun launchSettings(): Boolean
    }

    data class AirplaneOutcome(
        val outcome: String,
        val enabledBefore: Boolean?,
        val enabledAfter: Boolean?,
        val guidanceLaunched: Boolean = false,
    )

    fun executeAirplane(
        req: ToggleRequest,
        humanArmed: Boolean,
        backend: AirplaneBackend,
        verifyTimeoutMs: Long = RadioToggleVerifier.DEFAULT_TIMEOUT_MS,
    ): AirplaneOutcome {
        val before = try { backend.read() } catch (_: Exception) { null }
        if (req is ToggleRequest.Status) {
            return AirplaneOutcome("DONE", before, before)
        }
        val on = (req as ToggleRequest.Set).on
        if (!AppManageGate.radioAllowed(humanArmed)) {
            return AirplaneOutcome(
                "REJECTED_CONFIRMATION_REQUIRED", before, before)
        }
        if (before == on) {
            return AirplaneOutcome("DONE_ALREADY", before, before)
        }
        val accepted = try {
            backend.write(on)
        } catch (_: SecurityException) {
            false
        } catch (_: Exception) {
            return AirplaneOutcome(
                "REJECTED_PERFORM_FAILED", before,
                try { backend.read() } catch (_: Exception) { null })
        }
        if (!accepted) {
            // Normal non-system path: the user flips it in the
            // system settings we open; never report DONE.
            val launched = try { backend.launchSettings() }
                catch (_: Exception) { false }
            return AirplaneOutcome(
                if (launched) "PENDING_USER_CONFIRM"
                else "REJECTED_PERFORM_FAILED",
                before,
                try { backend.read() } catch (_: Exception) { null },
                launched)
        }
        // Write accepted != switched: poll the real state, DONE
        // only once it equals the target (same rule as radios).
        val outcome = RadioToggleVerifier.awaitState(
            on, timeoutMs = verifyTimeoutMs,
            readState = { try { backend.read() }
                catch (_: Exception) { null } })
        return AirplaneOutcome(outcome, before,
            try { backend.read() } catch (_: Exception) { null })
    }

    interface DndBackend {
        fun policyAccessGranted(): Boolean
        /** Current interruption filter (FILTER_*). */
        fun filter(): Int
        /** May throw SecurityException without policy access. */
        fun setFilter(filter: Int)
        /** Open policy-access settings; true if launched. */
        fun launchPolicySettings(): Boolean
    }

    data class DndOutcome(
        val outcome: String,
        val filterBefore: Int,
        val filterAfter: Int,
        val policyAccess: Boolean,
        val guidanceLaunched: Boolean = false,
    )

    fun executeDnd(
        req: DndRequest,
        humanArmed: Boolean,
        backend: DndBackend,
        verifyTimeoutMs: Long = RadioToggleVerifier.DEFAULT_TIMEOUT_MS,
    ): DndOutcome {
        fun readFilter(): Int = try { backend.filter() }
            catch (_: Exception) { FILTER_UNKNOWN }
        fun access(): Boolean = try { backend.policyAccessGranted() }
            catch (_: Exception) { false }
        val before = readFilter()
        if (req is DndRequest.Status) {
            return DndOutcome("DONE", before, before, access())
        }
        val target = (req as DndRequest.Set).filter
        if (!AppManageGate.radioAllowed(humanArmed)) {
            return DndOutcome("REJECTED_CONFIRMATION_REQUIRED",
                before, before, access())
        }
        if (before == target) {
            return DndOutcome("DONE_ALREADY", before, before, access())
        }
        if (!access()) {
            val launched = try { backend.launchPolicySettings() }
                catch (_: Exception) { false }
            return DndOutcome("REJECTED_PERMISSION_REQUIRED",
                before, readFilter(), false, launched)
        }
        try {
            backend.setFilter(target)
        } catch (_: SecurityException) {
            val launched = try { backend.launchPolicySettings() }
                catch (_: Exception) { false }
            return DndOutcome("REJECTED_PERMISSION_REQUIRED",
                before, readFilter(), access(), launched)
        } catch (_: Exception) {
            return DndOutcome("REJECTED_PERFORM_FAILED",
                before, readFilter(), access())
        }
        // Read back: a silent no-op / system refusal must not
        // report DONE.
        val verified = RadioToggleVerifier.awaitState(
            true, timeoutMs = verifyTimeoutMs,
            readState = { readFilter() == target })
        return DndOutcome(
            if (verified == RadioToggleVerifier.DONE) "DONE"
            else RadioToggleVerifier.PENDING,
            before, readFilter(), access())
    }
}

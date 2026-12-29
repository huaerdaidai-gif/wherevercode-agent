package wherevercode.agent.core.screenleg

import kotlin.math.abs

/**
 * Pure logic for the second wave of device toggles
 * (phone-control completion, 2026-12-29):
 * screen_location / screen_hotspot / screen_nfc /
 * screen_auto_rotate (state=on/off/status),
 * screen_screen_timeout (op=get/set, seconds clamped) and
 * screen_font_scale (op=get/set, scale clamped; chosen over
 * display density because FONT_SCALE is writable with the
 * user-granted WRITE_SETTINGS access, while forced density
 * needs WRITE_SECURE_SETTINGS).
 *
 * Android-free so unit tests cover the argument contract and
 * outcome semantics without a device; the service adapts
 * Settings.Secure / Settings.System / NfcAdapter / WifiManager
 * to the backends below.
 *
 * System limits are reported, never faked:
 * - Location: Settings.Secure.LOCATION_MODE is writable only
 *   with WRITE_SECURE_SETTINGS granted out of band
 *   (adb pm grant on sideload installs). A refused write opens
 *   the system location settings and reports
 *   PENDING_USER_CONFIRM, like airplane mode.
 * - Hotspot: there is no public API to toggle system WiFi
 *   tethering (startTethering / setWifiApEnabled are system
 *   APIs; startLocalOnlyHotspot is a different, local-only
 *   network and is NOT passed off as the user's hotspot).
 *   Mutations open the system tether settings and report
 *   PENDING_USER_CONFIRM. Status is best-effort: the service
 *   tries the hidden isWifiApEnabled read and reports
 *   enabled=null when the system will not disclose it.
 * - NFC: NfcAdapter.enable()/disable() are system-only;
 *   mutations open NFC settings with PENDING_USER_CONFIRM.
 *   A device without NFC reports REJECTED_NO_ADAPTER.
 * - Auto-rotate / screen timeout / font scale write
 *   Settings.System and need the user-granted WRITE_SETTINGS
 *   special access; without it the outcome is
 *   REJECTED_PERMISSION_REQUIRED plus the manage-write-settings
 *   guidance, never a fake DONE (same as brightness).
 * - iOS: NOT_IMPLEMENTED. iOS has no public API for any of
 *   these switches and no screen leg; nothing pretends parity
 *   (docs/phone-device2-20261229.md).
 *
 * Gating matches the existing toggles: reading state needs no
 * arm; every mutation is device-global and needs a human arm
 * (AppManageGate.radioAllowed). Turning location or hotspot
 * ON additionally needs explicit confirm=true (privacy /
 * network exposure), mirroring the file share/delete
 * dangerous-operation gate. Actions are broadcast in
 * screen_status.device_toggle_actions and every call is
 * audited by the service.
 */
object ScreenDeviceToggles2 {

    val ACTIONS = setOf(
        "screen_location", "screen_hotspot", "screen_nfc",
        "screen_auto_rotate", "screen_screen_timeout",
        "screen_font_scale",
    )

    /** Settings.ACTION_LOCATION_SOURCE_SETTINGS, mirrored. */
    const val LOCATION_SETTINGS_ACTION =
        "android.settings.LOCATION_SOURCE_SETTINGS"

    /** Settings.ACTION_TETHER_SETTINGS, mirrored. */
    const val TETHER_SETTINGS_ACTION =
        "android.settings.TETHER_SETTINGS"

    /** Settings.ACTION_NFC_SETTINGS, mirrored. */
    const val NFC_SETTINGS_ACTION =
        "android.settings.NFC_SETTINGS"

    /** Turning these ON exposes privacy / network: confirm=true. */
    val CONFIRM_ON_ACTIONS = setOf("screen_location", "screen_hotspot")

    /**
     * Strict device-side JSON argument contract. The Host passes
     * the raw JSONObject values through as a map WITHOUT opt*
     * coercion (optInt/optDouble/optBoolean/optString silently
     * convert wrong types, e.g. seconds="60" or confirm="true"),
     * and this parser is the device entry's independent check:
     * unknown keys, nulls, string numbers, boolean-as-number,
     * string confirm and non-string state/op all reject (null)
     * before any service method runs. Semantic range checks
     * stay in parseToggle/parseTimeout/parseFontScale.
     */
    data class RawArgs(
        val state: String = "",
        val confirm: Boolean = false,
        val op: String = "get",
        val seconds: Int? = null,
        val scale: Double? = null,
    )

    private val ALLOWED_KEYS = mapOf(
        "screen_location" to setOf("state", "confirm"),
        "screen_hotspot" to setOf("state", "confirm"),
        "screen_nfc" to setOf("state"),
        "screen_auto_rotate" to setOf("state"),
        "screen_screen_timeout" to setOf("op", "seconds"),
        "screen_font_scale" to setOf("op", "scale"),
    )

    fun parseRawArgs(
        action: String,
        raw: Map<String, Any?>,
    ): RawArgs? {
        val allowed = ALLOWED_KEYS[action] ?: return null
        if (!raw.keys.all { it in allowed }) return null
        if (raw.values.any { it == null }) return null
        val state = raw["state"]?.let { it as? String ?: return null }
            ?: ""
        val op = raw["op"]?.let { it as? String ?: return null }
            ?: "get"
        val confirm = raw["confirm"]?.let {
            it as? Boolean ?: return null
        } ?: false
        val seconds = raw["seconds"]?.let { value ->
            when (value) {
                is Int -> value
                is Long -> if (value in Int.MIN_VALUE..Int.MAX_VALUE)
                    value.toInt() else return null
                else -> return null
            }
        }
        val scale = raw["scale"]?.let { value ->
            // Boolean is not a Number in Kotlin, so true/false
            // cannot masquerade as a scale here.
            val number = (value as? Number)?.toDouble()
                ?: return null
            if (!number.isFinite()) return null
            number
        }
        return RawArgs(state, confirm, op, seconds, scale)
    }

    /** state=on/off/status (empty = status); null = bad args. */
    fun parseToggle(state: String): ScreenPhoneToggles.ToggleRequest? =
        ScreenPhoneToggles.parseToggle(state)

    fun requiresConfirm(action: String, req: ScreenPhoneToggles.ToggleRequest): Boolean =
        action in CONFIRM_ON_ACTIONS &&
            req is ScreenPhoneToggles.ToggleRequest.Set && req.on

    interface ToggleBackend {
        /** False when the hardware/feature is absent (NFC). */
        fun available(): Boolean = true
        /** Current state, or null when the system won't say. */
        fun read(): Boolean?
        /**
         * Attempt the direct write. False (or a
         * SecurityException) when the system refuses, which is
         * the normal case for location/hotspot/NFC.
         */
        fun write(on: Boolean): Boolean
        /** Open the system settings page; true if launched. */
        fun launchSettings(): Boolean
    }

    data class ToggleOutcome(
        val outcome: String,
        val enabledBefore: Boolean?,
        val enabledAfter: Boolean?,
        val guidanceLaunched: Boolean = false,
        val needsConfirmation: Boolean = false,
    )

    fun executeToggle(
        action: String,
        req: ScreenPhoneToggles.ToggleRequest,
        humanArmed: Boolean,
        confirm: Boolean,
        backend: ToggleBackend,
        verifyTimeoutMs: Long = RadioToggleVerifier.DEFAULT_TIMEOUT_MS,
    ): ToggleOutcome {
        fun read(): Boolean? =
            try { backend.read() } catch (_: Exception) { null }
        val before = read()
        val available = try { backend.available() }
            catch (_: Exception) { false }
        if (!available) {
            return ToggleOutcome("REJECTED_NO_ADAPTER", before, before)
        }
        if (req is ScreenPhoneToggles.ToggleRequest.Status) {
            return ToggleOutcome("DONE", before, before)
        }
        val on = (req as ScreenPhoneToggles.ToggleRequest.Set).on
        if (!AppManageGate.radioAllowed(humanArmed)) {
            return ToggleOutcome(
                "REJECTED_CONFIRMATION_REQUIRED", before, before)
        }
        if (requiresConfirm(action, req) && !confirm) {
            return ToggleOutcome(
                "REJECTED_CONFIRMATION_REQUIRED", before, before,
                needsConfirmation = true)
        }
        if (before == on) {
            return ToggleOutcome("DONE_ALREADY", before, before)
        }
        fun pendingOrFailed(): ToggleOutcome {
            val launched = try { backend.launchSettings() }
                catch (_: Exception) { false }
            return ToggleOutcome(
                if (launched) "PENDING_USER_CONFIRM"
                else "REJECTED_PERFORM_FAILED",
                before, read(), launched)
        }
        val accepted = try {
            backend.write(on)
        } catch (_: SecurityException) {
            false
        } catch (_: Exception) {
            return ToggleOutcome("REJECTED_PERFORM_FAILED", before, read())
        }
        if (!accepted) return pendingOrFailed()
        // Write accepted != switched: poll the real state, DONE
        // only once it equals the target (same rule as radios).
        val outcome = RadioToggleVerifier.awaitState(
            on, timeoutMs = verifyTimeoutMs, readState = { read() })
        return ToggleOutcome(outcome, before, read())
    }

    /**
     * Auto-rotate writes Settings.System.ACCELEROMETER_ROTATION:
     * same toggle contract, but a missing WRITE_SETTINGS grant
     * is an explicit REJECTED_PERMISSION_REQUIRED with guidance
     * instead of a settings-jump PENDING (the write itself is
     * legitimate once granted, like brightness).
     */
    interface WriteSettingsToggleBackend : ToggleBackend {
        fun canWriteSettings(): Boolean
        fun launchWriteSettingsGuidance(): Boolean
    }

    fun executeWriteSettingsToggle(
        action: String,
        req: ScreenPhoneToggles.ToggleRequest,
        humanArmed: Boolean,
        confirm: Boolean,
        backend: WriteSettingsToggleBackend,
        verifyTimeoutMs: Long = RadioToggleVerifier.DEFAULT_TIMEOUT_MS,
    ): ToggleOutcome {
        if (req is ScreenPhoneToggles.ToggleRequest.Set &&
            AppManageGate.radioAllowed(humanArmed) &&
            !(requiresConfirm(action, req) && !confirm)
        ) {
            val canWrite = try { backend.canWriteSettings() }
                catch (_: Exception) { false }
            val before = try { backend.read() }
                catch (_: Exception) { null }
            if (!canWrite && before != req.on) {
                val launched =
                    try { backend.launchWriteSettingsGuidance() }
                    catch (_: Exception) { false }
                return ToggleOutcome(
                    "REJECTED_PERMISSION_REQUIRED", before, before,
                    guidanceLaunched = launched)
            }
        }
        return executeToggle(
            action, req, humanArmed, confirm, backend, verifyTimeoutMs)
    }

    // ---- screen_screen_timeout --------------------------------

    /** Clamp window for the screen-off timeout, in seconds. */
    const val TIMEOUT_MIN_SECONDS = 15
    const val TIMEOUT_MAX_SECONDS = 1800

    fun clampTimeoutSeconds(seconds: Int): Int =
        seconds.coerceIn(TIMEOUT_MIN_SECONDS, TIMEOUT_MAX_SECONDS)

    sealed interface TimeoutRequest {
        data object Get : TimeoutRequest
        data class Set(val requestedSeconds: Int) : TimeoutRequest {
            val appliedSeconds: Int
                get() = clampTimeoutSeconds(requestedSeconds)
        }
    }

    /** op=get/set; set needs seconds in 1..86400 (then clamped). */
    fun parseTimeout(op: String, seconds: Int?): TimeoutRequest? =
        when (op.trim().lowercase().ifBlank { "get" }) {
            "get" -> if (seconds == null) TimeoutRequest.Get else null
            "set" -> seconds?.takeIf { it in 1..86400 }
                ?.let { TimeoutRequest.Set(it) }
            else -> null
        }

    interface TimeoutBackend {
        fun canWriteSettings(): Boolean
        /** Current SCREEN_OFF_TIMEOUT in ms, or null unreadable. */
        fun readTimeoutMs(): Long?
        fun writeTimeoutMs(ms: Long): Boolean
        fun launchWriteSettingsGuidance(): Boolean
    }

    data class TimeoutOutcome(
        val outcome: String,
        val currentSeconds: Long?,
        val requestedSeconds: Int? = null,
        val appliedSeconds: Int? = null,
        val canWriteSettings: Boolean = false,
        val guidanceLaunched: Boolean = false,
    )

    fun executeTimeout(
        req: TimeoutRequest,
        humanArmed: Boolean,
        backend: TimeoutBackend,
    ): TimeoutOutcome {
        fun current(): Long? = try {
            backend.readTimeoutMs()?.let { it / 1000 }
        } catch (_: Exception) { null }
        fun canWrite(): Boolean = try { backend.canWriteSettings() }
            catch (_: Exception) { false }
        if (req is TimeoutRequest.Get) {
            val cur = current()
            return TimeoutOutcome(
                if (cur != null) "DONE" else "REJECTED_READ_FAILED",
                cur, canWriteSettings = canWrite())
        }
        val set = req as TimeoutRequest.Set
        val base = TimeoutOutcome(
            "", current(), set.requestedSeconds, set.appliedSeconds,
            canWrite())
        if (!AppManageGate.radioAllowed(humanArmed)) {
            return base.copy(
                outcome = "REJECTED_CONFIRMATION_REQUIRED")
        }
        if (!canWrite()) {
            val launched =
                try { backend.launchWriteSettingsGuidance() }
                catch (_: Exception) { false }
            return base.copy(
                outcome = "REJECTED_PERMISSION_REQUIRED",
                guidanceLaunched = launched)
        }
        val targetMs = set.appliedSeconds * 1000L
        val ok = try {
            backend.writeTimeoutMs(targetMs)
        } catch (_: SecurityException) {
            val launched =
                try { backend.launchWriteSettingsGuidance() }
                catch (_: Exception) { false }
            return base.copy(
                outcome = "REJECTED_PERMISSION_REQUIRED",
                currentSeconds = current(),
                guidanceLaunched = launched)
        } catch (_: Exception) {
            false
        }
        if (!ok) {
            return base.copy(
                outcome = "REJECTED_WRITE_FAILED",
                currentSeconds = current())
        }
        // Readback must match the clamped target; a silent
        // system clamp/refusal is not a success.
        val afterMs = try { backend.readTimeoutMs() }
            catch (_: Exception) { null }
        return base.copy(
            outcome = if (afterMs == targetMs) "DONE"
                else "REJECTED_WRITE_FAILED",
            currentSeconds = afterMs?.let { it / 1000 })
    }

    // ---- screen_font_scale ------------------------------------

    /** Accepted input window; applied value clamps inside it. */
    const val FONT_SCALE_INPUT_MIN = 0.5
    const val FONT_SCALE_INPUT_MAX = 2.0
    const val FONT_SCALE_MIN = 0.85f
    const val FONT_SCALE_MAX = 1.30f

    fun clampFontScale(scale: Double): Float =
        scale.toFloat().coerceIn(FONT_SCALE_MIN, FONT_SCALE_MAX)

    sealed interface FontScaleRequest {
        data object Get : FontScaleRequest
        data class Set(val requestedScale: Double) : FontScaleRequest {
            val appliedScale: Float
                get() = clampFontScale(requestedScale)
        }
    }

    /** op=get/set; set needs a finite scale in 0.5..2.0. */
    fun parseFontScale(op: String, scale: Double?): FontScaleRequest? =
        when (op.trim().lowercase().ifBlank { "get" }) {
            "get" -> if (scale == null) FontScaleRequest.Get else null
            "set" -> scale?.takeIf {
                it.isFinite() &&
                    it in FONT_SCALE_INPUT_MIN..FONT_SCALE_INPUT_MAX
            }?.let { FontScaleRequest.Set(it) }
            else -> null
        }

    interface FontScaleBackend {
        fun canWriteSettings(): Boolean
        /** Current FONT_SCALE, or null when unreadable. */
        fun readScale(): Float?
        fun writeScale(scale: Float): Boolean
        fun launchWriteSettingsGuidance(): Boolean
    }

    data class FontScaleOutcome(
        val outcome: String,
        val currentScale: Float?,
        val requestedScale: Double? = null,
        val appliedScale: Float? = null,
        val canWriteSettings: Boolean = false,
        val guidanceLaunched: Boolean = false,
    )

    fun executeFontScale(
        req: FontScaleRequest,
        humanArmed: Boolean,
        backend: FontScaleBackend,
    ): FontScaleOutcome {
        fun current(): Float? =
            try { backend.readScale() } catch (_: Exception) { null }
        fun canWrite(): Boolean = try { backend.canWriteSettings() }
            catch (_: Exception) { false }
        if (req is FontScaleRequest.Get) {
            val cur = current()
            return FontScaleOutcome(
                if (cur != null) "DONE" else "REJECTED_READ_FAILED",
                cur, canWriteSettings = canWrite())
        }
        val set = req as FontScaleRequest.Set
        val base = FontScaleOutcome(
            "", current(), set.requestedScale, set.appliedScale,
            canWrite())
        if (!AppManageGate.radioAllowed(humanArmed)) {
            return base.copy(
                outcome = "REJECTED_CONFIRMATION_REQUIRED")
        }
        if (!canWrite()) {
            val launched =
                try { backend.launchWriteSettingsGuidance() }
                catch (_: Exception) { false }
            return base.copy(
                outcome = "REJECTED_PERMISSION_REQUIRED",
                guidanceLaunched = launched)
        }
        val ok = try {
            backend.writeScale(set.appliedScale)
        } catch (_: SecurityException) {
            val launched =
                try { backend.launchWriteSettingsGuidance() }
                catch (_: Exception) { false }
            return base.copy(
                outcome = "REJECTED_PERMISSION_REQUIRED",
                currentScale = current(),
                guidanceLaunched = launched)
        } catch (_: Exception) {
            false
        }
        if (!ok) {
            return base.copy(
                outcome = "REJECTED_WRITE_FAILED",
                currentScale = current())
        }
        val after = current()
        val verified = after != null &&
            abs(after - set.appliedScale) < 0.001f
        return base.copy(
            outcome = if (verified) "DONE" else "REJECTED_WRITE_FAILED",
            currentScale = after)
    }
}

package wherevercode.agent.core.screenleg

/**
 * Pure logic for screen_permission (phone permissions, 2026-12-31):
 * notification / WRITE_SETTINGS / location / hotspot / NFC
 * permission surface. op=status reads the real grant state back;
 * op=request opens the system grant surface (settings page) and
 * reports PENDING_USER_CONFIRM -- it never claims the grant
 * happened; the caller re-reads with op=status. Denied or
 * unknown state is reported as-is (granted=false / null),
 * never faked as granted (fail-closed).
 *
 * Android-free so unit tests cover the contract; the service
 * adapts NotificationManager / Settings.System.canWrite /
 * runtime permission checks / NfcAdapter to the backend.
 * Requesting is device-global guidance, so it needs a human
 * arm plus explicit confirm=true, mirroring location/hotspot
 * ON. Status needs neither. iOS: NOT_IMPLEMENTED (no screen
 * leg, no public API for these grants).
 */
object ScreenPermissions {

    const val ACTION = "screen_permission"

    val NAMES = setOf(
        "notification", "write_settings", "location",
        "hotspot", "nfc",
    )

    /** Settings.ACTION_APP_NOTIFICATION_SETTINGS, mirrored. */
    const val NOTIFICATION_SETTINGS_ACTION =
        "android.settings.APP_NOTIFICATION_SETTINGS"

    /** Settings.ACTION_MANAGE_WRITE_SETTINGS, mirrored. */
    const val WRITE_SETTINGS_ACTION =
        "android.settings.action.MANAGE_WRITE_SETTINGS"

    /** Settings.ACTION_APPLICATION_DETAILS_SETTINGS, mirrored. */
    const val APP_DETAILS_SETTINGS_ACTION =
        "android.settings.APPLICATION_DETAILS_SETTINGS"

    data class Args(val name: String, val op: String,
                    val confirm: Boolean)

    sealed interface RawParse {
        data class Valid(val args: Args) : RawParse
        data class Invalid(val field: String) : RawParse
    }

    /** Strict raw-JSON parse: exact keys, no type coercion. */
    fun parseRawArgs(raw: Map<String, Any?>): RawParse {
        val allowed = setOf("name", "op", "confirm")
        for (key in raw.keys) {
            if (key !in allowed) return RawParse.Invalid(key)
        }
        val rawName = raw["name"] as? String
            ?: return RawParse.Invalid("name")
        val name = when (val n = rawName.trim().lowercase()
            .replace('-', '_')) {
            "notifications" -> "notification"
            else -> n
        }
        if (name !in NAMES) return RawParse.Invalid("name")
        val op = when (val v = raw["op"]) {
            null -> "status"
            is String -> v.trim().lowercase().ifEmpty { "status" }
            else -> return RawParse.Invalid("op")
        }
        if (op !in setOf("status", "request")) {
            return RawParse.Invalid("op")
        }
        val confirm = when (val v = raw["confirm"]) {
            null -> false
            is Boolean -> v
            else -> return RawParse.Invalid("confirm")
        }
        if (op == "status" && confirm) {
            return RawParse.Invalid("confirm")
        }
        return RawParse.Valid(Args(name, op, confirm))
    }

    interface Backend {
        /** False when the feature is absent (e.g. no NFC). */
        fun available(): Boolean = true
        /** Real grant state; null when system won't disclose. */
        fun granted(): Boolean?
        /** Open the system grant surface; true if launched. */
        fun launchGrantSettings(): Boolean
    }

    data class Outcome(
        val outcome: String,
        val granted: Boolean?,
        val guidanceLaunched: Boolean = false,
        val needsConfirmation: Boolean = false,
    )

    fun execute(
        args: Args,
        humanArmed: Boolean,
        backend: Backend,
    ): Outcome {
        fun granted(): Boolean? =
            try { backend.granted() } catch (_: Exception) { null }
        val available = try { backend.available() }
            catch (_: Exception) { false }
        if (!available) {
            return Outcome("REJECTED_NO_ADAPTER", granted())
        }
        if (args.op == "status") {
            return Outcome("DONE", granted())
        }
        // op=request: guidance only, never a fake grant.
        if (granted() == true) {
            return Outcome("DONE_ALREADY", true)
        }
        if (!AppManageGate.radioAllowed(humanArmed) ||
            !args.confirm) {
            return Outcome(
                "REJECTED_CONFIRMATION_REQUIRED", granted(),
                needsConfirmation = true)
        }
        val launched = try { backend.launchGrantSettings() }
            catch (_: Exception) { false }
        return if (launched) {
            Outcome("PENDING_USER_CONFIRM", granted(),
                guidanceLaunched = true)
        } else {
            Outcome("REJECTED_PERMISSION_REQUIRED", granted())
        }
    }
}

// Registry: server SCREEN_ACTIONS 57, iOS NOT_IMPLEMENTED.

// Registry: server SCREEN_ACTIONS 57, iOS NOT_IMPLEMENTED.

// Registry: server SCREEN_ACTIONS 57, iOS NOT_IMPLEMENTED.

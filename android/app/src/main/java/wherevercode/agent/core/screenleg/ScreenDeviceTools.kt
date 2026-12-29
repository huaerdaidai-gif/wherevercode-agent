package wherevercode.agent.core.screenleg

/**
 * Pure validation/conversion for torch / vibrate / device-status
 * screen tools (WorkBuddy dispatch-20/21 core logic, Compose UI and
 * assumed package dropped). Android-free so unit tests cover the
 * argument contract; execution lives in the accessibility service.
 * Bad input is rejected explicitly, never silently defaulted.
 */
object ScreenDeviceTools {

    const val MAX_VIBRATE_MS = 10_000L
    const val DEFAULT_VIBRATE_MS = 200L

    /** Read-only device-state sections (screen_device_status).
     *  Default is every non-sensitive section; "location" is
     *  opt-in only because coordinates are sensitive: without a
     *  runtime location grant the section fails explicitly with
     *  REJECTED_PERMISSION_REQUIRED and coordinates are never
     *  returned by this surface at all (redacted by design, like
     *  WiFi SSID / IP / serial / IMEI / MAC, which are never read).
     *  iOS has no screen leg: NOT_IMPLEMENTED there, never faked. */
    val STATUS_SECTIONS = listOf(
        "battery", "network", "radios", "storage", "memory",
        "cpu", "screen", "foreground", "apps", "brightness",
        "location")
    val DEFAULT_STATUS_SECTIONS =
        STATUS_SECTIONS.filter { it != "location" }

    /** Strict sections contract: null means default; an explicit
     *  list must be non-empty, string-only, duplicate-free and
     *  within STATUS_SECTIONS. Anything else is rejected (null
     *  result), never silently dropped or defaulted. Returned
     *  order is the canonical STATUS_SECTIONS order. */
    fun parseStatusSections(raw: List<Any?>?): List<String>? {
        if (raw == null) return DEFAULT_STATUS_SECTIONS
        if (raw.isEmpty()) return null
        val names = raw.map { (it as? String)?.trim()?.lowercase()
            ?: return null }
        if (names.any { it !in STATUS_SECTIONS }) return null
        if (names.distinct().size != names.size) return null
        return STATUS_SECTIONS.filter { it in names }
    }

    /** Used percent from total/available, null when unreadable. */
    fun usedPercent(total: Long, available: Long): Int? {
        if (total <= 0 || available < 0 || available > total) return null
        return ((total - available) * 100 / total).toInt()
            .coerceIn(0, 100)
    }

    class PermissionRequiredException(message: String) :
        IllegalStateException(message)

    /** Location gate: no runtime grant is an explicit section
     *  failure, never an empty/coordinate-null success. */
    fun requireLocationPermission(granted: Boolean) {
        if (!granted) throw PermissionRequiredException(
            "REJECTED_PERMISSION_REQUIRED: location coordinates " +
                "need a runtime ACCESS_FINE_LOCATION/" +
                "ACCESS_COARSE_LOCATION grant, which this app " +
                "does not hold; coordinates are not returned")
    }

    /** NotificationManager interruption-filter names (raw ints
     *  mirror the platform constants; unknown stays "unknown"). */
    fun dndFilterName(filter: Int): String = when (filter) {
        1 -> "all"
        2 -> "priority"
        3 -> "none"
        4 -> "alarms"
        else -> "unknown"
    }

    /** Configuration orientation names (1=portrait, 2=landscape). */
    fun orientationName(orientation: Int): String = when (orientation) {
        1 -> "portrait"
        2 -> "landscape"
        else -> "undefined"
    }

    /** Contract is state=on/off only; true/false/1/0 are rejected
     *  (review 1d3ef13c item 3). */
    fun parseTorch(state: String): Boolean? =
        when (state.trim().lowercase()) {
            "on" -> true
            "off" -> false
            else -> null
        }

    /** Duration in 1..MAX_VIBRATE_MS; null arg means default. */
    fun parseVibrateMs(ms: Long?): Long? =
        (ms ?: DEFAULT_VIBRATE_MS).takeIf { it in 1..MAX_VIBRATE_MS }

    /** Battery percent from level/scale, null when unreadable. */
    fun batteryPercent(level: Int, scale: Int): Int? {
        if (level < 0 || scale <= 0) return null
        return (level * 100 / scale).coerceIn(0, 100)
    }

    /** Battery unreadable is an explicit section failure, never a
     *  percent=null success (review 2ff02d8d): a null battery intent
     *  or invalid level/scale must fail the battery section so the
     *  aggregate is at most DONE_PARTIAL, with a named error. */
    class BatteryUnreadableException(message: String) :
        IllegalStateException(message)

    fun requireBatteryPercent(level: Int?, scale: Int?): Int {
        if (level == null || scale == null) {
            throw BatteryUnreadableException(
                "battery_unreadable: no battery intent")
        }
        return batteryPercent(level, scale)
            ?: throw BatteryUnreadableException(
                "battery_unreadable: level=$level scale=$scale")
    }

    /** Section error text carried in the status JSON error field. */
    fun statusSectionError(error: Throwable): String {
        val message = error.message?.takeIf { it.isNotBlank() }
        return if (message == null) error.javaClass.simpleName
            else "${error.javaClass.simpleName}: $message"
    }

    data class TorchResult(val outcome: String, val cameraId: String?)
    data class VibrateResult(val outcome: String, val durationMs: Long?)

    /** Every exit path audits exactly once, including bad args and
     *  unavailable hardware (review fc72df0c item 1). */
    fun executeTorch(
        state: String,
        audit: (String, String, String) -> Unit,
        findFlashCamera: () -> String?,
        setTorch: (String, Boolean) -> Unit,
    ): TorchResult {
        fun done(outcome: String, cameraId: String? = null): TorchResult {
            audit("torch", state, outcome); return TorchResult(outcome, cameraId)
        }
        val on = parseTorch(state) ?: return done("REJECTED_BAD_ARGS")
        val cameraId = try { findFlashCamera() } catch (_: Exception) { null }
            ?: return done("REJECTED_NO_FLASH_UNIT")
        return try {
            setTorch(cameraId, on); done("DONE", cameraId)
        } catch (e: Exception) {
            done("REJECTED_${e.javaClass.simpleName}", cameraId)
        }
    }

    fun executeVibrate(
        ms: Long?,
        audit: (String, String, String) -> Unit,
        hasVibrator: () -> Boolean,
        vibrate: (Long) -> Unit,
    ): VibrateResult {
        fun done(outcome: String, duration: Long?): VibrateResult {
            audit("vibrate", (duration ?: ms)?.toString() ?: "", outcome)
            return VibrateResult(outcome, duration)
        }
        val duration = parseVibrateMs(ms) ?: return done("REJECTED_BAD_ARGS", null)
        val present = try { hasVibrator() } catch (_: Exception) { false }
        if (!present) return done("REJECTED_NO_VIBRATOR", duration)
        return try {
            vibrate(duration); done("DONE", duration)
        } catch (e: Exception) {
            done("REJECTED_${e.javaClass.simpleName}", duration)
        }
    }

    /** One status section failing never hides the others. */
    fun <T> readSection(read: () -> T): Result<T> =
        try { Result.success(read()) } catch (e: Exception) { Result.failure(e) }

    data class StatusResult(
        val outcome: String,
        val sections: Map<String, Result<Any>>,
    )

    /** Aggregate outcome is honest (review 1d3ef13c item 1): all
     *  sections failed is REJECTED_ALL_SECTIONS_FAILED, never DONE;
     *  some failed is DONE_PARTIAL; only all-read is DONE. */
    fun collectStatus(
        readers: List<Pair<String, () -> Any>>,
    ): StatusResult {
        val sections = readers.associate { (name, read) ->
            name to readSection(read)
        }
        val ok = sections.values.count { it.isSuccess }
        val outcome = when {
            ok == 0 -> "REJECTED_ALL_SECTIONS_FAILED"
            ok < sections.size -> "DONE_PARTIAL"
            else -> "DONE"
        }
        return StatusResult(outcome, sections)
    }

    /** Human-readable byte size, one decimal for KB and above. */
    fun formatBytes(bytes: Long): String {
        if (bytes < 0) return "unknown"
        if (bytes < 1024) return "$bytes B"
        val units = arrayOf("KB", "MB", "GB", "TB")
        var value = bytes.toDouble()
        var unit = -1
        while (value >= 1024 && unit < units.lastIndex) {
            value /= 1024; unit++
        }
        return String.format(java.util.Locale.US, "%.1f %s", value, units[unit])
    }
}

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

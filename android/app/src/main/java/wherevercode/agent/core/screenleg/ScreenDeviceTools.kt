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

    /** state=on/off -> Boolean, null when invalid. */
    fun parseTorch(state: String): Boolean? =
        when (state.trim().lowercase()) {
            "on", "true", "1" -> true
            "off", "false", "0" -> false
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

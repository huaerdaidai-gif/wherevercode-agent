package wherevercode.agent.core.screenleg

/**
 * Pure validation/conversion for the device-control screen tools
 * (notification shade / quick settings live in globalAction;
 * volume / brightness here). Android-free so unit tests cover the
 * argument contract without a device. Every rejection is explicit:
 * bad input never silently becomes a default action.
 */
object ScreenDeviceControls { // device controls: shade/volume/brightness

    /** Streams the volume tool may address, by public name. */
    val VOLUME_STREAMS = setOf("music", "ring", "notification", "alarm", "call")

    sealed interface VolumeRequest {
        val stream: String
        data class Get(override val stream: String) : VolumeRequest
        data class SetPercent(override val stream: String, val percent: Int) : VolumeRequest
        data class Step(override val stream: String, val up: Boolean, val steps: Int) : VolumeRequest
        data class SetMuted(override val stream: String, val muted: Boolean) : VolumeRequest
    }

    sealed interface BrightnessRequest {
        data object Get : BrightnessRequest
        data class SetPercent(val percent: Int) : BrightnessRequest
        data class SetAuto(val auto: Boolean) : BrightnessRequest
    }

    /** Returns the request, or null when args are invalid. */
    fun parseVolume(op: String, stream: String, percent: Int?, steps: Int?): VolumeRequest? {
        val s = stream.trim().lowercase().ifBlank { "music" }
        if (s !in VOLUME_STREAMS) return null
        return when (op.trim().lowercase().ifBlank { "get" }) {
            "get" -> VolumeRequest.Get(s)
            "set" -> percent?.takeIf { it in 0..100 }
                ?.let { VolumeRequest.SetPercent(s, it) }
            "up" -> stepsOrDefault(steps)?.let { VolumeRequest.Step(s, true, it) }
            "down" -> stepsOrDefault(steps)?.let { VolumeRequest.Step(s, false, it) }
            "mute" -> VolumeRequest.SetMuted(s, true)
            "unmute" -> VolumeRequest.SetMuted(s, false)
            else -> null
        }
    }

    fun parseBrightness(op: String, percent: Int?): BrightnessRequest? =
        when (op.trim().lowercase().ifBlank { "get" }) {
            "get" -> BrightnessRequest.Get
            "set" -> percent?.takeIf { it in 0..100 }
                ?.let { BrightnessRequest.SetPercent(it) }
            "auto_on" -> BrightnessRequest.SetAuto(true)
            "auto_off" -> BrightnessRequest.SetAuto(false)
            else -> null
        }

    private fun stepsOrDefault(steps: Int?): Int? =
        (steps ?: 1).takeIf { it in 1..20 }

    /** Percent of [max] as an index, rounded, clamped to 0..max. */
    fun percentToIndex(percent: Int, max: Int): Int {
        if (max <= 0) return 0
        return ((percent.coerceIn(0, 100) * max + 50) / 100).coerceIn(0, max)
    }

    /** Index as a percent of [max], rounded; 0 when max is unknown. */
    fun indexToPercent(index: Int, max: Int): Int {
        if (max <= 0) return 0
        return ((index.coerceIn(0, max) * 100 + max / 2) / max).coerceIn(0, 100)
    }

    /** Settings.System brightness is 0..255; percent maps onto it. */
    fun percentToBrightness(percent: Int): Int = percentToIndex(percent, 255)

    fun brightnessToPercent(value: Int): Int = indexToPercent(value, 255)

    /** Global-action names for shade control, mapped in the service. */
    val SHADE_ACTIONS = setOf(
        "notifications", "notification_shade", "quick_settings",
        "dismiss_shade", "close_shade",
    )

    fun isShadeAction(name: String): Boolean =
        name.trim().lowercase() in SHADE_ACTIONS
}

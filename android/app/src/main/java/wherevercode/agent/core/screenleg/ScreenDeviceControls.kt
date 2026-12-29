package wherevercode.agent.core.screenleg

/**
 * Pure validation/conversion for the device-control screen tools
 * (notification shade / quick settings live in globalAction;
 * volume / brightness here). Android-free so unit tests cover the
 * argument contract without a device. Every rejection is explicit:
 * bad input never silently becomes a default action.
 */
object ScreenDeviceControls { // shade/volume/brightness (round-3 rework)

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
        /** Step by [deltaPercent] points; result clamped to 0..100. */
        data class Step(val up: Boolean, val deltaPercent: Int) : BrightnessRequest
        data class SetAuto(val auto: Boolean) : BrightnessRequest
    }

    /** Default brightness step, in percent points, for op=up/down. */
    const val DEFAULT_BRIGHTNESS_DELTA_PERCENT = 10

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

    fun parseBrightness(
        op: String, percent: Int?, deltaPercent: Int? = null,
    ): BrightnessRequest? =
        when (op.trim().lowercase().ifBlank { "get" }) {
            "get" -> BrightnessRequest.Get
            "set" -> percent?.takeIf { it in 0..100 }
                ?.let { BrightnessRequest.SetPercent(it) }
            "up" -> deltaOrDefault(deltaPercent)
                ?.let { BrightnessRequest.Step(true, it) }
            "down" -> deltaOrDefault(deltaPercent)
                ?.let { BrightnessRequest.Step(false, it) }
            "auto_on" -> BrightnessRequest.SetAuto(true)
            "auto_off" -> BrightnessRequest.SetAuto(false)
            else -> null
        }

    private fun deltaOrDefault(deltaPercent: Int?): Int? =
        (deltaPercent ?: DEFAULT_BRIGHTNESS_DELTA_PERCENT)
            .takeIf { it in 1..100 }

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

    /** Settings.ACTION_MANAGE_WRITE_SETTINGS, mirrored Android-free. */
    const val WRITE_SETTINGS_ACTION =
        "android.settings.action.MANAGE_WRITE_SETTINGS"

    /**
     * Execution layer, substitutable in unit tests. The service adapts
     * AudioManager / Settings.System to these interfaces; fakes prove
     * permission-denied, write-failure and readback behaviour without
     * a device. Implementations may throw [SecurityException].
     */
    interface VolumeBackend {
        fun maxIndex(stream: String): Int
        fun index(stream: String): Int
        fun setIndex(stream: String, index: Int)
        fun setMuted(stream: String, muted: Boolean)
        fun isMuted(stream: String): Boolean
    }

    data class VolumeOutcome(
        val outcome: String, val stream: String, val index: Int,
        val maxIndex: Int, val percent: Int, val muted: Boolean,
    )

    fun executeVolume(req: VolumeRequest, backend: VolumeBackend): VolumeOutcome {
        fun snapshot(outcome: String): VolumeOutcome {
            val max = try { backend.maxIndex(req.stream) } catch (_: Exception) { -1 }
            val index = try { backend.index(req.stream) } catch (_: Exception) { -1 }
            val muted = try { backend.isMuted(req.stream) } catch (_: Exception) { false }
            return VolumeOutcome(outcome, req.stream, index, max,
                if (index >= 0 && max > 0) indexToPercent(index, max) else -1, muted)
        }
        return try {
            // Write, then read back and compare with the target: a
            // silent no-op / system refusal must not report DONE.
            // A readback exception is a failed write, never folded
            // into a plausible-looking default state.
            val verified = try {
                when (req) {
                    is VolumeRequest.SetPercent -> {
                        val target = percentToIndex(
                            req.percent, backend.maxIndex(req.stream))
                        backend.setIndex(req.stream, target)
                        backend.index(req.stream) == target
                    }
                    is VolumeRequest.Step -> {
                        val max = backend.maxIndex(req.stream)
                        val delta = if (req.up) req.steps else -req.steps
                        val target = (backend.index(req.stream) + delta)
                            .coerceIn(0, max)
                        backend.setIndex(req.stream, target)
                        backend.index(req.stream) == target
                    }
                    is VolumeRequest.SetMuted -> {
                        backend.setMuted(req.stream, req.muted)
                        backend.isMuted(req.stream) == req.muted
                    }
                    is VolumeRequest.Get -> true
                }
            } catch (_: SecurityException) {
                throw SecurityException("volume write denied")
            } catch (_: Exception) {
                false
            }
            snapshot(if (verified) "DONE" else "REJECTED_WRITE_FAILED")
        } catch (_: SecurityException) {
            // Missing MODIFY_AUDIO_SETTINGS etc.: explicit refusal with
            // whatever state is still readable, never a fake DONE.
            snapshot("REJECTED_PERMISSION_REQUIRED")
        }
    }

    interface BrightnessBackend {
        fun canWriteSettings(): Boolean
        /** Current 0..255 value, or -1 when unreadable. */
        fun brightnessValue(): Int
        fun autoMode(): Boolean
        /** False when the system refused the write. */
        fun putBrightness(value: Int): Boolean
        fun putAutoMode(auto: Boolean): Boolean
        /** Open ACTION_MANAGE_WRITE_SETTINGS guidance; true if launched. */
        fun launchWriteSettingsGuidance(): Boolean
    }

    data class BrightnessOutcome(
        val outcome: String, val value: Int, val percent: Int?,
        val auto: Boolean, val canWriteSettings: Boolean,
        val guidanceLaunched: Boolean = false,
    )

    fun executeBrightness(
        req: BrightnessRequest, backend: BrightnessBackend,
    ): BrightnessOutcome {
        fun snapshot(outcome: String, guidance: Boolean = false): BrightnessOutcome {
            val value = try { backend.brightnessValue() } catch (_: Exception) { -1 }
            return BrightnessOutcome(
                outcome, value,
                if (value >= 0) brightnessToPercent(value) else null,
                try { backend.autoMode() } catch (_: Exception) { false },
                try { backend.canWriteSettings() } catch (_: Exception) { false },
                guidance)
        }
        if (req is BrightnessRequest.Get) return snapshot("DONE")
        val canWrite = try { backend.canWriteSettings() }
            catch (_: SecurityException) { false }
        if (!canWrite) {
            val guidance = try { backend.launchWriteSettingsGuidance() }
                catch (_: Exception) { false }
            return snapshot("REJECTED_PERMISSION_REQUIRED", guidance)
        }
        // Step target derives from the current readable value; an
        // unreadable current value is an explicit failure, never a
        // step from an invented default. The stepped percent is
        // clamped to 0..100 (value 0..255) at the boundaries.
        val stepTarget: Int? = if (req is BrightnessRequest.Step) {
            val current = try { backend.brightnessValue() }
                catch (_: Exception) { -1 }
            if (current < 0) return snapshot("REJECTED_WRITE_FAILED")
            val delta = if (req.up) req.deltaPercent else -req.deltaPercent
            percentToBrightness(
                (brightnessToPercent(current) + delta).coerceIn(0, 100))
        } else null
        return try {
            val ok = when (req) {
                is BrightnessRequest.SetPercent ->
                    backend.putAutoMode(false) &&
                        backend.putBrightness(percentToBrightness(req.percent))
                is BrightnessRequest.Step ->
                    backend.putAutoMode(false) &&
                        backend.putBrightness(stepTarget!!)
                is BrightnessRequest.SetAuto -> backend.putAutoMode(req.auto)
                is BrightnessRequest.Get -> true
            }
            if (!ok) return snapshot("REJECTED_WRITE_FAILED")
            // Readback must match the request; a system clamp/refusal
            // that silently kept the old value is not a success.
            val verified = when (req) {
                is BrightnessRequest.SetPercent ->
                    !backend.autoMode() &&
                        backend.brightnessValue() == percentToBrightness(req.percent)
                is BrightnessRequest.Step ->
                    !backend.autoMode() &&
                        backend.brightnessValue() == stepTarget
                is BrightnessRequest.SetAuto -> backend.autoMode() == req.auto
                is BrightnessRequest.Get -> true
            }
            snapshot(if (verified) "DONE" else "REJECTED_WRITE_FAILED")
        } catch (_: SecurityException) {
            val guidance = try { backend.launchWriteSettingsGuidance() }
                catch (_: Exception) { false }
            snapshot("REJECTED_PERMISSION_REQUIRED", guidance)
        }
    }
}


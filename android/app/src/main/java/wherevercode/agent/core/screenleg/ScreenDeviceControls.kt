1: package wherevercode.agent.core.screenleg
2: 
3: /**
4:  * Pure validation/conversion for the device-control screen tools
5:  * (notification shade / quick settings live in globalAction;
6:  * volume / brightness here). Android-free so unit tests cover the
7:  * argument contract without a device. Every rejection is explicit:
8:  * bad input never silently becomes a default action.
9:  */
10: object ScreenDeviceControls { // device controls: shade / volume / brightness
11: 
12:     /** Streams the volume tool may address, by public name. */
13:     val VOLUME_STREAMS = setOf("music", "ring", "notification", "alarm", "call")
14: 
15:     sealed interface VolumeRequest {
16:         val stream: String
17:         data class Get(override val stream: String) : VolumeRequest
18:         data class SetPercent(override val stream: String, val percent: Int) : VolumeRequest
19:         data class Step(override val stream: String, val up: Boolean, val steps: Int) : VolumeRequest
20:         data class SetMuted(override val stream: String, val muted: Boolean) : VolumeRequest
21:     }
22: 
23:     sealed interface BrightnessRequest {
24:         data object Get : BrightnessRequest
25:         data class SetPercent(val percent: Int) : BrightnessRequest
26:         data class SetAuto(val auto: Boolean) : BrightnessRequest
27:     }
28: 
29:     /** Returns the request, or null when args are invalid. */
30:     fun parseVolume(op: String, stream: String, percent: Int?, steps: Int?): VolumeRequest? {
31:         val s = stream.trim().lowercase().ifBlank { "music" }
32:         if (s !in VOLUME_STREAMS) return null
33:         return when (op.trim().lowercase().ifBlank { "get" }) {
34:             "get" -> VolumeRequest.Get(s)
35:             "set" -> percent?.takeIf { it in 0..100 }
36:                 ?.let { VolumeRequest.SetPercent(s, it) }
37:             "up" -> stepsOrDefault(steps)?.let { VolumeRequest.Step(s, true, it) }
38:             "down" -> stepsOrDefault(steps)?.let { VolumeRequest.Step(s, false, it) }
39:             "mute" -> VolumeRequest.SetMuted(s, true)
40:             "unmute" -> VolumeRequest.SetMuted(s, false)
41:             else -> null
42:         }
43:     }
44: 
45:     fun parseBrightness(op: String, percent: Int?): BrightnessRequest? =
46:         when (op.trim().lowercase().ifBlank { "get" }) {
47:             "get" -> BrightnessRequest.Get
48:             "set" -> percent?.takeIf { it in 0..100 }
49:                 ?.let { BrightnessRequest.SetPercent(it) }
50:             "auto_on" -> BrightnessRequest.SetAuto(true)
51:             "auto_off" -> BrightnessRequest.SetAuto(false)
52:             else -> null
53:         }
54: 
55:     private fun stepsOrDefault(steps: Int?): Int? =
56:         (steps ?: 1).takeIf { it in 1..20 }
57: 
58:     /** Percent of [max] as an index, rounded, clamped to 0..max. */
59:     fun percentToIndex(percent: Int, max: Int): Int {
60:         if (max <= 0) return 0
61:         return ((percent.coerceIn(0, 100) * max + 50) / 100).coerceIn(0, max)
62:     }
63: 
64:     /** Index as a percent of [max], rounded; 0 when max is unknown. */
65:     fun indexToPercent(index: Int, max: Int): Int {
66:         if (max <= 0) return 0
67:         return ((index.coerceIn(0, max) * 100 + max / 2) / max).coerceIn(0, 100)
68:     }
69: 
70:     /** Settings.System brightness is 0..255; percent maps onto it. */
71:     fun percentToBrightness(percent: Int): Int = percentToIndex(percent, 255)
72: 
73:     fun brightnessToPercent(value: Int): Int = indexToPercent(value, 255)
74: 
75:     /** Global-action names for shade control, mapped in the service. */
76:     val SHADE_ACTIONS = setOf(
77:         "notifications", "notification_shade", "quick_settings",
78:         "dismiss_shade", "close_shade",
79:     )
80: 
81:     fun isShadeAction(name: String): Boolean =
82:         name.trim().lowercase() in SHADE_ACTIONS
83: }
package wherevercode.agent.core.screenleg

/**
 * Pure logic for the raw-coordinate gesture and key screen tools:
 * screen_multi_swipe (host existed, server whitelist was missing),
 * screen_gesture (long_press/double_tap/drag/pinch) and screen_key
 * (enter/backspace/tab/delete/space, cursor_left/cursor_right/
 * line_home/line_end/select_all, paste/copy/cut and
 * dpad_up/down/left/right/center). Android-free so the argument
 * contract, duration clamping, geometry and text-key planning are
 * unit-testable without a device; ScreenLegAccessibilityService only
 * adapts GestureDescription / AccessibilityNodeInfo to these plans.
 *
 * Gate (same tiering as coordinate tap/swipe, fail-closed): a raw
 * gesture or key bypasses element identity, so it needs the measured
 * foreground to match the claimed target and, for any package other
 * than the own App, a human raw-control arm from the diagnostics
 * page (RawGlobalActionGate.gestureAllowed). Emergency stop clears
 * the arm (RawControlLifecycle), so a stopped leg cannot gesture.
 * While an irreversible-element confirmation is pending or approved
 * -armed, raw gestures/keys are refused outright: a coordinate
 * gesture must never be the thing that taps through a confirmation
 * the element path is still waiting on.
 *
 * iOS: NOT_IMPLEMENTED. iOS has no accessibility gesture injection
 * for other Apps and no screen leg; the server tool description
 * states Android-only instead of pretending parity.
 */
object ScreenGestures {

    val ACTIONS = setOf(
        "screen_multi_swipe", "screen_gesture", "screen_key")

    /** Server-side coordinate sanity bound; device revalidates
     *  against the real display (< width, < height). */
    const val MAX_COORDINATE = 10_000.0

    const val MULTI_MIN_STROKES = 2
    const val MULTI_MAX_STROKES = 10
    const val MULTI_DEFAULT_DURATION_MS = 300L
    const val MULTI_MIN_DURATION_MS = 50L
    const val MULTI_MAX_DURATION_MS = 3_000L

    enum class GestureOp { LONG_PRESS, DOUBLE_TAP, DRAG, PINCH }

    fun parseGestureOp(raw: String): GestureOp? =
        when (raw.trim().lowercase()) {
            "long_press" -> GestureOp.LONG_PRESS
            "double_tap" -> GestureOp.DOUBLE_TAP
            "drag" -> GestureOp.DRAG
            "pinch" -> GestureOp.PINCH
            else -> null
        }

    fun gestureOpName(op: GestureOp): String = op.name.lowercase()

    /**
     * One gesture request as parsed by the host. Coordinates are
     * display pixels: (x, y) is the point / drag start / pinch
     * centre; (x2, y2) is the drag end only. Pinch uses [scale]
     * (end span / start span, <1 pinch-in, >1 pinch-out) and
     * [spanPx] (initial finger separation). [durationMs] semantics
     * per op: long_press hold, double_tap interval between taps,
     * drag move duration (after a fixed hold), pinch duration.
     * Null duration = op default; provided values are clamped.
     */
    data class GestureRequest(
        val op: GestureOp,
        val x: Double,
        val y: Double,
        val x2: Double? = null,
        val y2: Double? = null,
        val durationMs: Long? = null,
        val scale: Double? = null,
        val spanPx: Double? = null,
    )

    data class PointSpec(val x: Float, val y: Float)

    /**
     * One GestureDescription stroke. [willContinue] strokes must be
     * followed by a [continued] stroke starting at the same point
     * (drag hold-then-move, API 26+ continueStroke).
     */
    data class StrokeSpec(
        val points: List<PointSpec>,
        val startMs: Long,
        val durationMs: Long,
        val willContinue: Boolean = false,
        val continued: Boolean = false,
    )

    data class GesturePlan(
        val op: GestureOp,
        val strokes: List<StrokeSpec>,
        /** Clamped duration actually used (op semantics above). */
        val durationMs: Long,
    )

    const val LONG_PRESS_DEFAULT_MS = 600L
    const val LONG_PRESS_MIN_MS = 400L
    const val LONG_PRESS_MAX_MS = 3_000L
    const val DOUBLE_TAP_DEFAULT_INTERVAL_MS = 120L
    const val DOUBLE_TAP_MIN_INTERVAL_MS = 50L
    const val DOUBLE_TAP_MAX_INTERVAL_MS = 500L
    const val TAP_STROKE_MS = 60L
    const val DRAG_HOLD_MS = 350L
    const val DRAG_DEFAULT_MS = 600L
    const val DRAG_MIN_MS = 100L
    const val DRAG_MAX_MS = 5_000L
    const val PINCH_DEFAULT_MS = 500L
    const val PINCH_MIN_MS = 100L
    const val PINCH_MAX_MS = 3_000L
    const val PINCH_DEFAULT_SPAN_PX = 200.0
    const val PINCH_MIN_SPAN_PX = 40.0
    const val PINCH_MAX_SPAN_PX = 4_000.0
    const val PINCH_MIN_SCALE = 0.1
    const val PINCH_MAX_SCALE = 10.0

    /** Exact device-side argument keys per action/op; unknown
     *  keys fail closed (server rejects them too, but the device
     *  bridge must not trust upstream). Null op = multi/key. */
    fun allowedArgKeys(action: String, op: GestureOp?): Set<String>? =
        when (action) {
            "screen_multi_swipe" -> setOf("strokes", "duration_ms")
            "screen_key" -> setOf("op")
            "screen_gesture" -> when (op) {
                GestureOp.LONG_PRESS, GestureOp.DOUBLE_TAP ->
                    setOf("op", "x", "y", "duration_ms")
                GestureOp.DRAG ->
                    setOf("op", "x", "y", "x2", "y2", "duration_ms")
                GestureOp.PINCH -> setOf(
                    "op", "x", "y", "scale", "span_px", "duration_ms")
                null -> null
            }
            else -> null
        }

    fun argKeysValid(
        action: String, op: GestureOp?, keys: Set<String>,
    ): Boolean {
        val allowed = allowedArgKeys(action, op) ?: return false
        return keys.all { it in allowed }
    }

    /** A continued stroke is only valid directly after a
     *  willContinue stroke, and every willContinue stroke must be
     *  followed by its continuation (drag hold-then-move chain). */
    fun validStrokeChain(strokes: List<StrokeSpec>): Boolean {
        if (strokes.isEmpty()) return false
        strokes.forEachIndexed { i, stroke ->
            if (stroke.continued &&
                (i == 0 || !strokes[i - 1].willContinue)) return false
            if (stroke.willContinue &&
                (i == strokes.lastIndex ||
                    !strokes[i + 1].continued)) return false
        }
        return true
    }

    fun clampDuration(op: GestureOp, durationMs: Long?): Long =
        when (op) {
            GestureOp.LONG_PRESS -> (durationMs ?: LONG_PRESS_DEFAULT_MS)
                .coerceIn(LONG_PRESS_MIN_MS, LONG_PRESS_MAX_MS)
            GestureOp.DOUBLE_TAP ->
                (durationMs ?: DOUBLE_TAP_DEFAULT_INTERVAL_MS)
                    .coerceIn(DOUBLE_TAP_MIN_INTERVAL_MS,
                        DOUBLE_TAP_MAX_INTERVAL_MS)
            GestureOp.DRAG -> (durationMs ?: DRAG_DEFAULT_MS)
                .coerceIn(DRAG_MIN_MS, DRAG_MAX_MS)
            GestureOp.PINCH -> (durationMs ?: PINCH_DEFAULT_MS)
                .coerceIn(PINCH_MIN_MS, PINCH_MAX_MS)
        }

    fun clampMultiDuration(durationMs: Long?): Long =
        (durationMs ?: MULTI_DEFAULT_DURATION_MS)
            .coerceIn(MULTI_MIN_DURATION_MS, MULTI_MAX_DURATION_MS)

    private fun validPoint(
        x: Double, y: Double, width: Int, height: Int,
    ): Boolean = x.isFinite() && y.isFinite() &&
        x >= 0.0 && y >= 0.0 && width > 0 && height > 0 &&
        x < width && y < height

    /** 2-10 strokes, each exactly x1,y1,x2,y2 finite and on-screen. */
    fun validMultiSwipe(
        strokes: List<List<Float>>, width: Int, height: Int,
    ): Boolean = strokes.size in MULTI_MIN_STROKES..MULTI_MAX_STROKES &&
        strokes.all { s ->
            s.size == 4 &&
                validPoint(s[0].toDouble(), s[1].toDouble(), width, height) &&
                validPoint(s[2].toDouble(), s[3].toDouble(), width, height)
        }

    /**
     * Build the stroke plan, or null for bad args (non-finite /
     * off-screen coordinates, drag without end point, pinch scale
     * missing/out of range/1.0 no-op, span out of range, derived
     * pinch fingers off-screen). Never guesses a missing value.
     */
    fun plan(
        req: GestureRequest, width: Int, height: Int,
    ): GesturePlan? {
        if (!validPoint(req.x, req.y, width, height)) return null
        val duration = clampDuration(req.op, req.durationMs)
        val x = req.x.toFloat(); val y = req.y.toFloat()
        return when (req.op) {
            GestureOp.LONG_PRESS -> GesturePlan(req.op, listOf(
                StrokeSpec(listOf(PointSpec(x, y)), 0, duration)),
                duration)
            GestureOp.DOUBLE_TAP -> GesturePlan(req.op, listOf(
                StrokeSpec(listOf(PointSpec(x, y)), 0, TAP_STROKE_MS),
                StrokeSpec(listOf(PointSpec(x, y)),
                    TAP_STROKE_MS + duration, TAP_STROKE_MS)),
                duration)
            GestureOp.DRAG -> {
                val x2 = req.x2 ?: return null
                val y2 = req.y2 ?: return null
                if (!validPoint(x2, y2, width, height)) return null
                if (x2 == req.x && y2 == req.y) return null
                GesturePlan(req.op, listOf(
                    StrokeSpec(listOf(PointSpec(x, y)), 0, DRAG_HOLD_MS,
                        willContinue = true),
                    StrokeSpec(
                        listOf(PointSpec(x, y),
                            PointSpec(x2.toFloat(), y2.toFloat())),
                        DRAG_HOLD_MS, duration, continued = true)),
                    duration)
            }
            GestureOp.PINCH -> {
                val scale = req.scale ?: return null
                if (!scale.isFinite() ||
                    scale < PINCH_MIN_SCALE || scale > PINCH_MAX_SCALE ||
                    scale == 1.0) return null
                val span = req.spanPx ?: PINCH_DEFAULT_SPAN_PX
                if (!span.isFinite() || span < PINCH_MIN_SPAN_PX ||
                    span > PINCH_MAX_SPAN_PX) return null
                // Horizontal two-finger pinch around the centre.
                val halfStart = span / 2.0
                val halfEnd = span * scale / 2.0
                val points = listOf(
                    req.x - halfStart to req.y,
                    req.x - halfEnd to req.y,
                    req.x + halfStart to req.y,
                    req.x + halfEnd to req.y)
                if (points.any { (px, py) ->
                        !validPoint(px, py, width, height) }) return null
                GesturePlan(req.op, listOf(
                    StrokeSpec(listOf(
                        PointSpec(points[0].first.toFloat(), y),
                        PointSpec(points[1].first.toFloat(), y)),
                        0, duration),
                    StrokeSpec(listOf(
                        PointSpec(points[2].first.toFloat(), y),
                        PointSpec(points[3].first.toFloat(), y)),
                        0, duration)),
                    duration)
            }
        }
    }

    /**
     * Raw gesture/key refusal while an irreversible confirmation is
     * live, or null when clear. Checked before the arm gate so the
     * outcome names the real blocker.
     */
    fun confirmationBlock(
        pendingLive: Boolean, approvedLive: Boolean,
    ): String? = if (pendingLive || approvedLive)
        "REJECTED_CONFIRMATION_PENDING" else null

    enum class KeyOp {
        ENTER, BACKSPACE, TAB, DELETE, SPACE,
        CURSOR_LEFT, CURSOR_RIGHT, LINE_HOME, LINE_END, SELECT_ALL,
        PASTE, COPY, CUT,
        DPAD_UP, DPAD_DOWN, DPAD_LEFT, DPAD_RIGHT, DPAD_CENTER,
    }

    fun parseKeyOp(raw: String): KeyOp? =
        when (raw.trim().lowercase()) {
            "enter" -> KeyOp.ENTER
            "backspace" -> KeyOp.BACKSPACE
            "tab" -> KeyOp.TAB
            "delete" -> KeyOp.DELETE
            "space" -> KeyOp.SPACE
            "cursor_left", "left" -> KeyOp.CURSOR_LEFT
            "cursor_right", "right" -> KeyOp.CURSOR_RIGHT
            "line_home", "home_key" -> KeyOp.LINE_HOME
            "line_end", "end_key" -> KeyOp.LINE_END
            "select_all" -> KeyOp.SELECT_ALL
            "paste" -> KeyOp.PASTE
            "copy" -> KeyOp.COPY
            "cut" -> KeyOp.CUT
            "dpad_up" -> KeyOp.DPAD_UP
            "dpad_down" -> KeyOp.DPAD_DOWN
            "dpad_left" -> KeyOp.DPAD_LEFT
            "dpad_right" -> KeyOp.DPAD_RIGHT
            "dpad_center" -> KeyOp.DPAD_CENTER
            else -> null
        }

    /** Dpad ops ride the system global actions (API 33+); there is
     *  no accessibility KeyEvent synthesis below that. */
    fun isDpad(op: KeyOp): Boolean = op.name.startsWith("DPAD_")

    fun dpadGlobalName(op: KeyOp): String? =
        if (isDpad(op)) op.name.lowercase() else null

    fun keyOpName(op: KeyOp): String = op.name.lowercase()

    /** Full-text rewrite is capped; longer fields refuse the key
     *  instead of round-tripping an unbounded string. */
    const val KEY_MAX_TEXT_CHARS = 20_000

    /**
     * Password fields refuse every key in every package, own App
     * included (same rule as screen_input). Tab may start from a
     * non-editable focused node (focus navigation); the text keys
     * and enter need an editable focused field.
     */
    fun keyRejection(
        op: KeyOp, password: Boolean, editable: Boolean,
    ): String? = when {
        password -> "REJECTED_PASSWORD_FIELD"
        // Focus navigation and read-only selection work without an
        // editable field; mutating keys still require one.
        op !in setOf(
            KeyOp.TAB, KeyOp.CURSOR_LEFT, KeyOp.CURSOR_RIGHT,
            KeyOp.LINE_HOME, KeyOp.LINE_END, KeyOp.SELECT_ALL,
            KeyOp.COPY, KeyOp.DPAD_UP, KeyOp.DPAD_DOWN,
            KeyOp.DPAD_LEFT, KeyOp.DPAD_RIGHT, KeyOp.DPAD_CENTER,
        ) && !editable -> "REJECTED_NOT_EDITABLE"
        else -> null
    }

    sealed interface KeyPlan {
        /** Replace field text and place the cursor at [cursor]. */
        data class SetText(val text: String, val cursor: Int) : KeyPlan
        /** Single-line enter: IME editor action (API 30+). */
        data object ImeEnter : KeyPlan
        /** Tab: move input focus to the next focusable node. */
        data object FocusNext : KeyPlan
        /** Move/extend selection only; text is never rewritten. */
        data class Selection(val start: Int, val end: Int) : KeyPlan
        data class Reject(val code: String) : KeyPlan
    }

    /**
     * Plan one key against the focused field's current text and
     * selection. The caller must have applied [keyRejection] first
     * (password text is never read, let alone planned on). A
     * missing/invalid selection refuses text keys instead of
     * guessing the cursor is at the end.
     */
    fun planKey(
        op: KeyOp,
        text: String,
        selectionStart: Int,
        selectionEnd: Int,
        multiline: Boolean,
    ): KeyPlan {
        if (op == KeyOp.TAB) return KeyPlan.FocusNext
        if (op == KeyOp.ENTER && !multiline) return KeyPlan.ImeEnter
        if (text.length > KEY_MAX_TEXT_CHARS) {
            return KeyPlan.Reject("REJECTED_TEXT_TOO_LARGE")
        }
        if (op == KeyOp.SELECT_ALL) {
            return KeyPlan.Selection(0, text.length)
        }
        val start = minOf(selectionStart, selectionEnd)
        val end = maxOf(selectionStart, selectionEnd)
        if (start < 0 || end < start || end > text.length) {
            return KeyPlan.Reject("REJECTED_NO_SELECTION")
        }
        return when (op) {
            // Cursor moves collapse a selection to its edge first,
            // like a real arrow key; code points are never split.
            KeyOp.CURSOR_LEFT -> {
                val to = when {
                    end > start -> start
                    start > 0 -> Character.offsetByCodePoints(
                        text, start, -1)
                    else -> return KeyPlan.Reject(
                        "REJECTED_CURSOR_AT_START")
                }
                KeyPlan.Selection(to, to)
            }
            KeyOp.CURSOR_RIGHT -> {
                val to = when {
                    end > start -> end
                    start < text.length -> Character.offsetByCodePoints(
                        text, start, 1)
                    else -> return KeyPlan.Reject(
                        "REJECTED_CURSOR_AT_END")
                }
                KeyPlan.Selection(to, to)
            }
            KeyOp.LINE_HOME -> {
                val to = text.lastIndexOf('\n', start - 1) + 1
                KeyPlan.Selection(to, to)
            }
            KeyOp.LINE_END -> {
                val nl = text.indexOf('\n', end)
                val to = if (nl < 0) text.length else nl
                KeyPlan.Selection(to, to)
            }
            KeyOp.SELECT_ALL -> KeyPlan.Selection(0, text.length)
            // Paste/copy/cut/dpad are node/global actions executed
            // by the service, never text rewrites planned here.
            KeyOp.PASTE, KeyOp.COPY, KeyOp.CUT,
            KeyOp.DPAD_UP, KeyOp.DPAD_DOWN, KeyOp.DPAD_LEFT,
            KeyOp.DPAD_RIGHT, KeyOp.DPAD_CENTER ->
                KeyPlan.Reject("REJECTED_BAD_ACTION")
            KeyOp.SPACE -> insert(text, start, end, " ")
            KeyOp.ENTER -> insert(text, start, end, "\n")
            KeyOp.BACKSPACE -> when {
                end > start -> KeyPlan.SetText(
                    text.removeRange(start, end), start)
                start > 0 -> {
                    // Delete a whole code point, never half a
                    // surrogate pair.
                    val from = Character.offsetByCodePoints(
                        text, start, -1)
                    KeyPlan.SetText(text.removeRange(from, start), from)
                }
                else -> KeyPlan.Reject("REJECTED_NOTHING_TO_DELETE")
            }
            KeyOp.DELETE -> when {
                end > start -> KeyPlan.SetText(
                    text.removeRange(start, end), start)
                start < text.length -> {
                    val to = Character.offsetByCodePoints(
                        text, start, 1)
                    KeyPlan.SetText(text.removeRange(start, to), start)
                }
                else -> KeyPlan.Reject("REJECTED_NOTHING_TO_DELETE")
            }
            KeyOp.TAB -> KeyPlan.FocusNext
        }
    }

    private fun insert(
        text: String, start: Int, end: Int, inserted: String,
    ): KeyPlan.SetText = KeyPlan.SetText(
        text.replaceRange(start, end, inserted), start + inserted.length)
}

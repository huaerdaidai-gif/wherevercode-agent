package wherevercode.agent.core.screenleg

/**
 * Pure logic for the phone input system completion:
 * screen_input modes, screen_text_action (paste/copy/cut/select_all),
 * cursor/line/dpad screen_key ops and screen_ime status/show/hide.
 *
 * Android-free so the argument contract, text planning and gates are
 * unit-testable without a device; the accessibility service only
 * adapts AccessibilityNodeInfo / SoftKeyboardController to these
 * plans. Audit records carry action/mode/op and lengths only, never
 * the text itself (callers must not log [InputPlan.text]).
 *
 * Password fields refuse every operation here, in every package,
 * before their text is ever read. Clearing a field (mode=clear, and
 * an empty set which would be a clear in disguise) needs an explicit
 * confirm=true on top of the element-identity path.
 *
 * Hardware keys cannot be synthesized: an accessibility service has
 * no INJECT_EVENTS (signature) permission and no public API to forge
 * volume/power/camera KeyEvents. Only the system global actions
 * (back/home/dpad on API 33+, see ScreenGlobalApp) and media-session
 * keys (ScreenMediaAwake) exist; anything else is reported, never
 * faked. iOS has no screen leg: NOT_IMPLEMENTED there.
 */
object ScreenInputSystem {

    val ACTIONS = setOf("screen_text_action", "screen_ime")

    const val MAX_INPUT_CHARS = 4_000
    const val MAX_FIELD_CHARS = 20_000

    enum class InputMode { SET, APPEND, INSERT_AT_CURSOR, CLEAR }

    fun parseInputMode(raw: String): InputMode? =
        when (raw.trim().lowercase()) {
            "", "set" -> InputMode.SET
            "append" -> InputMode.APPEND
            "insert_at_cursor", "insert" -> InputMode.INSERT_AT_CURSOR
            "clear" -> InputMode.CLEAR
            else -> null
        }

    fun inputModeName(mode: InputMode): String = mode.name.lowercase()

    /** Exact device-side keys for screen_input; unknown keys fail closed. */
    fun inputArgKeysValid(keys: Set<String>): Boolean =
        keys.all { it in setOf("element", "text", "mode", "confirm") }

    /**
     * Text sanity shared by server and device: bounded, no NUL or
     * C0 controls other than tab/newline/carriage-return. The text
     * itself is never logged.
     */
    fun inputTextValid(text: String): Boolean =
        text.length <= MAX_INPUT_CHARS && text.none {
            it.code < 0x20 && it != '\n' && it != '\r' && it != '\t'
        }

    sealed interface InputPlan {
        /** Replace field text and place the cursor at [cursor]. */
        data class SetText(val text: String, val cursor: Int) : InputPlan
        data class Reject(val code: String) : InputPlan
    }

    /**
     * Plan one screen_input against the live field. [current] and the
     * selection are read only after the password/editable gate passed.
     * append/insert need a valid selection for insert (append goes to
     * the end regardless); a missing selection refuses instead of
     * guessing. Result length is capped.
     */
    fun planInput(
        mode: InputMode,
        text: String,
        confirm: Boolean,
        current: String,
        selectionStart: Int,
        selectionEnd: Int,
    ): InputPlan {
        if (mode == InputMode.CLEAR) {
            if (text.isNotEmpty()) return InputPlan.Reject("REJECTED_BAD_ARGS")
            if (!confirm) {
                return InputPlan.Reject("REJECTED_CONFIRMATION_REQUIRED")
            }
            return InputPlan.SetText("", 0)
        }
        // An empty set/append/insert is either a no-op or a clear in
        // disguise; both refuse so clear keeps its confirm gate.
        if (text.isEmpty()) return InputPlan.Reject("REJECTED_BAD_ARGS")
        if (!inputTextValid(text)) return InputPlan.Reject("REJECTED_BAD_ARGS")
        if (current.length > MAX_FIELD_CHARS) {
            return InputPlan.Reject("REJECTED_TEXT_TOO_LARGE")
        }
        val planned = when (mode) {
            InputMode.SET -> InputPlan.SetText(text, text.length)
            InputMode.APPEND ->
                InputPlan.SetText(current + text, current.length + text.length)
            InputMode.INSERT_AT_CURSOR -> {
                val start = minOf(selectionStart, selectionEnd)
                val end = maxOf(selectionStart, selectionEnd)
                if (start < 0 || end < start || end > current.length) {
                    return InputPlan.Reject("REJECTED_NO_SELECTION")
                }
                InputPlan.SetText(
                    current.replaceRange(start, end, text),
                    start + text.length)
            }
            InputMode.CLEAR -> error("unreachable")
        }
        if (planned.text.length > MAX_FIELD_CHARS) {
            return InputPlan.Reject("REJECTED_TEXT_TOO_LARGE")
        }
        return planned
    }

    enum class TextAction { PASTE, COPY, CUT, SELECT_ALL }

    fun parseTextAction(raw: String): TextAction? =
        when (raw.trim().lowercase()) {
            "paste" -> TextAction.PASTE
            "copy" -> TextAction.COPY
            "cut" -> TextAction.CUT
            "select_all" -> TextAction.SELECT_ALL
            else -> null
        }

    fun textActionName(op: TextAction): String = op.name.lowercase()

    fun textActionArgKeysValid(keys: Set<String>): Boolean =
        keys.all { it == "op" }

    /**
     * Gate for paste/copy/cut/select_all on the focused node.
     * Password refuses all (copy would leak, paste would inject a
     * credential). Paste/cut mutate, so they need an editable field;
     * copy/select_all also work on selectable read-only text.
     * Copy/cut additionally need a non-empty selection; that check
     * needs live selection values, see [selectionRejection].
     */
    fun textActionRejection(
        op: TextAction, password: Boolean, editable: Boolean,
    ): String? = when {
        password -> "REJECTED_PASSWORD_FIELD"
        (op == TextAction.PASTE || op == TextAction.CUT) && !editable ->
            "REJECTED_NOT_EDITABLE"
        else -> null
    }

    fun selectionRejection(
        op: TextAction, selectionStart: Int, selectionEnd: Int,
        textLength: Int,
    ): String? {
        if (op != TextAction.COPY && op != TextAction.CUT) return null
        val start = minOf(selectionStart, selectionEnd)
        val end = maxOf(selectionStart, selectionEnd)
        return if (start < 0 || end <= start || end > textLength) {
            "REJECTED_NO_SELECTION"
        } else {
            null
        }
    }

    // AccessibilityNodeInfo.ACTION_* values, mirrored Android-free.
    const val ACTION_COPY = 16_384
    const val ACTION_PASTE = 32_768
    const val ACTION_CUT = 65_536

    /** Node action constant for paste/copy/cut; select_all uses
     *  ACTION_SET_SELECTION over the whole field instead. */
    fun nodeActionConstant(op: TextAction): Int? = when (op) {
        TextAction.COPY -> ACTION_COPY
        TextAction.PASTE -> ACTION_PASTE
        TextAction.CUT -> ACTION_CUT
        TextAction.SELECT_ALL -> null
    }

    enum class ImeOp { STATUS, SHOW, HIDE }

    fun parseImeOp(raw: String): ImeOp? =
        when (raw.trim().lowercase()) {
            "", "status" -> ImeOp.STATUS
            "show" -> ImeOp.SHOW
            "hide" -> ImeOp.HIDE
            else -> null
        }

    fun imeOpName(op: ImeOp): String = op.name.lowercase()

    fun imeArgKeysValid(keys: Set<String>): Boolean =
        keys.all { it == "op" }

    // AccessibilityService.SoftKeyboardController show modes,
    // mirrored Android-free (API 24+).
    const val IME_SHOW_MODE_AUTO = 0
    const val IME_SHOW_MODE_HIDDEN = 1
    const val IME_MIN_SDK = 24

    fun imeShowModeName(mode: Int): String = when (mode) {
        IME_SHOW_MODE_AUTO -> "auto"
        IME_SHOW_MODE_HIDDEN -> "hidden"
        else -> "unknown"
    }

    /**
     * IME gate: status is read-only (no arm). Show/hide change
     * device-global UI, so they follow the device-global tiering:
     * own App measured in the foreground is direct, anything else
     * needs a human arm. Hiding via the soft-keyboard controller
     * persists (SHOW_MODE_HIDDEN) until show restores AUTO; the
     * semantics string says so instead of pretending a one-shot hide.
     */
    fun imeAllowed(
        op: ImeOp,
        measuredForeground: String?,
        ownPackage: String,
        humanArmed: Boolean,
    ): Boolean = op == ImeOp.STATUS ||
        measuredForeground == ownPackage || humanArmed

    const val IME_SHOW_SEMANTICS =
        "soft_keyboard_show_mode_auto_restored_ime_may_still_need_focused_editable"
    const val IME_HIDE_SEMANTICS =
        "soft_keyboard_show_mode_hidden_persists_until_screen_ime_show"
}

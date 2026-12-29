package wherevercode.agent.core.screenleg

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ScreenInputSystemTest {

    private fun plan(
        mode: ScreenInputSystem.InputMode,
        text: String,
        confirm: Boolean = false,
        current: String = "hello",
        start: Int = 5,
        end: Int = 5,
    ) = ScreenInputSystem.planInput(
        mode, text, confirm, current, start, end)

    @Test fun inputModesPlan() {
        assertEquals(
            ScreenInputSystem.InputPlan.SetText("bye", 3),
            plan(ScreenInputSystem.InputMode.SET, "bye"))
        assertEquals(
            ScreenInputSystem.InputPlan.SetText("hello!", 6),
            plan(ScreenInputSystem.InputMode.APPEND, "!"))
        assertEquals(
            ScreenInputSystem.InputPlan.SetText("heXllo", 3),
            plan(ScreenInputSystem.InputMode.INSERT_AT_CURSOR, "X",
                start = 2, end = 2))
        // Insert replaces the live selection.
        assertEquals(
            ScreenInputSystem.InputPlan.SetText("hXo", 2),
            plan(ScreenInputSystem.InputMode.INSERT_AT_CURSOR, "X",
                start = 1, end = 4))
        assertEquals(
            ScreenInputSystem.InputPlan.SetText("", 0),
            plan(ScreenInputSystem.InputMode.CLEAR, "", confirm = true))
    }

    @Test fun clearNeedsConfirmAndEmptySetCannotBypass() {
        assertEquals(
            ScreenInputSystem.InputPlan.Reject(
                "REJECTED_CONFIRMATION_REQUIRED"),
            plan(ScreenInputSystem.InputMode.CLEAR, ""))
        assertEquals(
            ScreenInputSystem.InputPlan.Reject("REJECTED_BAD_ARGS"),
            plan(ScreenInputSystem.InputMode.CLEAR, "x",
                confirm = true))
        for (mode in listOf(
                ScreenInputSystem.InputMode.SET,
                ScreenInputSystem.InputMode.APPEND,
                ScreenInputSystem.InputMode.INSERT_AT_CURSOR)) {
            assertEquals(
                ScreenInputSystem.InputPlan.Reject("REJECTED_BAD_ARGS"),
                plan(mode, ""))
        }
    }

    @Test fun inputStrictTextAndSelection() {
        assertEquals(
            ScreenInputSystem.InputPlan.Reject("REJECTED_BAD_ARGS"),
            plan(ScreenInputSystem.InputMode.SET, "a\u0000b"))
        assertTrue(ScreenInputSystem.inputTextValid("a\nb\tc"))
        assertFalse(ScreenInputSystem.inputTextValid(
            "x".repeat(ScreenInputSystem.MAX_INPUT_CHARS + 1)))
        assertEquals(
            ScreenInputSystem.InputPlan.Reject("REJECTED_NO_SELECTION"),
            plan(ScreenInputSystem.InputMode.INSERT_AT_CURSOR, "X",
                start = -1, end = -1))
        assertEquals(
            ScreenInputSystem.InputMode.INSERT_AT_CURSOR,
            ScreenInputSystem.parseInputMode(" Insert "))
        assertNull(ScreenInputSystem.parseInputMode("replace"))
        assertTrue(ScreenInputSystem.inputArgKeysValid(
            setOf("element", "text", "mode", "confirm")))
        assertFalse(ScreenInputSystem.inputArgKeysValid(
            setOf("element", "text", "evil")))
    }

    @Test fun textActionGates() {
        for (op in ScreenInputSystem.TextAction.values()) {
            assertEquals("REJECTED_PASSWORD_FIELD",
                ScreenInputSystem.textActionRejection(
                    op, password = true, editable = true))
        }
        assertEquals("REJECTED_NOT_EDITABLE",
            ScreenInputSystem.textActionRejection(
                ScreenInputSystem.TextAction.PASTE,
                password = false, editable = false))
        assertEquals("REJECTED_NOT_EDITABLE",
            ScreenInputSystem.textActionRejection(
                ScreenInputSystem.TextAction.CUT,
                password = false, editable = false))
        assertNull(ScreenInputSystem.textActionRejection(
            ScreenInputSystem.TextAction.COPY,
            password = false, editable = false))
        assertNull(ScreenInputSystem.textActionRejection(
            ScreenInputSystem.TextAction.SELECT_ALL,
            password = false, editable = false))
        assertEquals("REJECTED_NO_SELECTION",
            ScreenInputSystem.selectionRejection(
                ScreenInputSystem.TextAction.COPY, 2, 2, 5))
        assertNull(ScreenInputSystem.selectionRejection(
            ScreenInputSystem.TextAction.CUT, 1, 3, 5))
        assertNull(ScreenInputSystem.selectionRejection(
            ScreenInputSystem.TextAction.PASTE, -1, -1, 5))
        assertEquals(16_384, ScreenInputSystem.nodeActionConstant(
            ScreenInputSystem.TextAction.COPY))
        assertEquals(32_768, ScreenInputSystem.nodeActionConstant(
            ScreenInputSystem.TextAction.PASTE))
        assertEquals(65_536, ScreenInputSystem.nodeActionConstant(
            ScreenInputSystem.TextAction.CUT))
        assertNull(ScreenInputSystem.nodeActionConstant(
            ScreenInputSystem.TextAction.SELECT_ALL))
    }

    @Test fun cursorLineSelectAllPlans() {
        fun key(
            op: ScreenGestures.KeyOp, text: String,
            start: Int, end: Int = start,
        ) = ScreenGestures.planKey(op, text, start, end, true)
        assertEquals(ScreenGestures.KeyPlan.Selection(1, 1),
            key(ScreenGestures.KeyOp.CURSOR_LEFT, "abc", 2))
        // Selection collapses to its edge, arrow-key style.
        assertEquals(ScreenGestures.KeyPlan.Selection(1, 1),
            key(ScreenGestures.KeyOp.CURSOR_LEFT, "abc", 1, 3))
        assertEquals(ScreenGestures.KeyPlan.Selection(3, 3),
            key(ScreenGestures.KeyOp.CURSOR_RIGHT, "abc", 1, 3))
        assertEquals(
            ScreenGestures.KeyPlan.Reject("REJECTED_CURSOR_AT_START"),
            key(ScreenGestures.KeyOp.CURSOR_LEFT, "abc", 0))
        assertEquals(
            ScreenGestures.KeyPlan.Reject("REJECTED_CURSOR_AT_END"),
            key(ScreenGestures.KeyOp.CURSOR_RIGHT, "abc", 3))
        // Surrogate pairs are never split.
        val emoji = "a\uD83D\uDE00b"
        assertEquals(ScreenGestures.KeyPlan.Selection(1, 1),
            key(ScreenGestures.KeyOp.CURSOR_LEFT, emoji, 3))
        assertEquals(ScreenGestures.KeyPlan.Selection(3, 3),
            key(ScreenGestures.KeyOp.CURSOR_RIGHT, emoji, 1))
        val multi = "one\ntwo three\nfour"
        assertEquals(ScreenGestures.KeyPlan.Selection(4, 4),
            key(ScreenGestures.KeyOp.LINE_HOME, multi, 8))
        assertEquals(ScreenGestures.KeyPlan.Selection(13, 13),
            key(ScreenGestures.KeyOp.LINE_END, multi, 8))
        assertEquals(ScreenGestures.KeyPlan.Selection(0, 0),
            key(ScreenGestures.KeyOp.LINE_HOME, multi, 2))
        assertEquals(ScreenGestures.KeyPlan.Selection(18, 18),
            key(ScreenGestures.KeyOp.LINE_END, multi, 15))
        assertEquals(ScreenGestures.KeyPlan.Selection(0, 5),
            key(ScreenGestures.KeyOp.SELECT_ALL, "hello", -1, -1))
        // Paste/copy/cut/dpad are not text-rewrite plans.
        for (op in listOf(
                ScreenGestures.KeyOp.PASTE, ScreenGestures.KeyOp.COPY,
                ScreenGestures.KeyOp.CUT,
                ScreenGestures.KeyOp.DPAD_UP)) {
            assertEquals(
                ScreenGestures.KeyPlan.Reject("REJECTED_BAD_ACTION"),
                key(op, "abc", 1))
        }
    }

    @Test fun keyOpParsingAndRejection() {
        assertEquals(ScreenGestures.KeyOp.CURSOR_LEFT,
            ScreenGestures.parseKeyOp(" cursor_left "))
        assertEquals(ScreenGestures.KeyOp.DPAD_CENTER,
            ScreenGestures.parseKeyOp("dpad_center"))
        assertNull(ScreenGestures.parseKeyOp("escape"))
        assertNull(ScreenGestures.parseKeyOp("volume_up"))
        assertTrue(ScreenGestures.isDpad(ScreenGestures.KeyOp.DPAD_LEFT))
        assertEquals("dpad_left",
            ScreenGestures.dpadGlobalName(ScreenGestures.KeyOp.DPAD_LEFT))
        // Password refuses cursor/dpad too; read-only allows them.
        assertEquals("REJECTED_PASSWORD_FIELD",
            ScreenGestures.keyRejection(
                ScreenGestures.KeyOp.DPAD_UP,
                password = true, editable = false))
        assertNull(ScreenGestures.keyRejection(
            ScreenGestures.KeyOp.CURSOR_LEFT,
            password = false, editable = false))
        assertEquals("REJECTED_NOT_EDITABLE",
            ScreenGestures.keyRejection(
                ScreenGestures.KeyOp.PASTE,
                password = false, editable = false))
    }

    @Test fun imeGateAndParsing() {
        val own = RawGlobalActionGate.OWN_PACKAGE
        assertEquals(ScreenInputSystem.ImeOp.STATUS,
            ScreenInputSystem.parseImeOp(""))
        assertEquals(ScreenInputSystem.ImeOp.SHOW,
            ScreenInputSystem.parseImeOp(" Show "))
        assertNull(ScreenInputSystem.parseImeOp("toggle"))
        // Status read-only; show/hide device-global tier.
        assertTrue(ScreenInputSystem.imeAllowed(
            ScreenInputSystem.ImeOp.STATUS, null, own, false))
        assertTrue(ScreenInputSystem.imeAllowed(
            ScreenInputSystem.ImeOp.HIDE, own, own, false))
        assertFalse(ScreenInputSystem.imeAllowed(
            ScreenInputSystem.ImeOp.HIDE, "com.termux", own, false))
        assertTrue(ScreenInputSystem.imeAllowed(
            ScreenInputSystem.ImeOp.SHOW, "com.termux", own, true))
        assertEquals("auto", ScreenInputSystem.imeShowModeName(0))
        assertEquals("hidden", ScreenInputSystem.imeShowModeName(1))
        assertFalse(ScreenInputSystem.imeArgKeysValid(
            setOf("op", "package")))
    }
}

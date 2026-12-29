package wherevercode.agent.core.screenleg

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ScreenGesturesTest {

    private val w = 1080
    private val h = 2400

    @Test fun parseOpsContract() {
        assertEquals(ScreenGestures.GestureOp.LONG_PRESS,
            ScreenGestures.parseGestureOp(" Long_Press "))
        assertEquals(ScreenGestures.GestureOp.DOUBLE_TAP,
            ScreenGestures.parseGestureOp("double_tap"))
        assertEquals(ScreenGestures.GestureOp.DRAG,
            ScreenGestures.parseGestureOp("drag"))
        assertEquals(ScreenGestures.GestureOp.PINCH,
            ScreenGestures.parseGestureOp("pinch"))
        assertNull(ScreenGestures.parseGestureOp("tap"))
        assertNull(ScreenGestures.parseGestureOp(""))
        assertEquals(ScreenGestures.KeyOp.ENTER,
            ScreenGestures.parseKeyOp("enter"))
        assertEquals(ScreenGestures.KeyOp.BACKSPACE,
            ScreenGestures.parseKeyOp("backspace"))
        assertEquals(ScreenGestures.KeyOp.TAB,
            ScreenGestures.parseKeyOp("tab"))
        assertEquals(ScreenGestures.KeyOp.DELETE,
            ScreenGestures.parseKeyOp("delete"))
        assertEquals(ScreenGestures.KeyOp.SPACE,
            ScreenGestures.parseKeyOp("space"))
        assertNull(ScreenGestures.parseKeyOp("escape"))
        assertNull(ScreenGestures.parseKeyOp("a"))
    }

    @Test fun multiSwipeValidation() {
        val ok = listOf(
            listOf(100f, 100f, 100f, 500f),
            listOf(300f, 100f, 300f, 500f))
        assertTrue(ScreenGestures.validMultiSwipe(ok, w, h))
        // 1 and 11 strokes are out of the 2-10 contract.
        assertFalse(ScreenGestures.validMultiSwipe(ok.take(1), w, h))
        assertFalse(ScreenGestures.validMultiSwipe(
            List(11) { ok[0] }, w, h))
        assertTrue(ScreenGestures.validMultiSwipe(
            List(10) { ok[0] }, w, h))
        // Non-finite, negative, off-screen and wrong arity refuse.
        assertFalse(ScreenGestures.validMultiSwipe(
            listOf(ok[0], listOf(Float.NaN, 0f, 1f, 1f)), w, h))
        assertFalse(ScreenGestures.validMultiSwipe(
            listOf(ok[0], listOf(-1f, 0f, 1f, 1f)), w, h))
        assertFalse(ScreenGestures.validMultiSwipe(
            listOf(ok[0], listOf(0f, 0f, w.toFloat(), 1f)), w, h))
        assertFalse(ScreenGestures.validMultiSwipe(
            listOf(ok[0], listOf(0f, 0f, 1f)), w, h))
        assertEquals(50L, ScreenGestures.clampMultiDuration(1))
        assertEquals(300L, ScreenGestures.clampMultiDuration(null))
        assertEquals(3000L, ScreenGestures.clampMultiDuration(99999))
    }

    @Test fun longPressAndDoubleTapPlansClampDuration() {
        val lp = ScreenGestures.plan(ScreenGestures.GestureRequest(
            ScreenGestures.GestureOp.LONG_PRESS, 100.0, 200.0,
            durationMs = 10), w, h)!!
        assertEquals(400L, lp.durationMs)
        assertEquals(1, lp.strokes.size)
        assertEquals(400L, lp.strokes[0].durationMs)
        val lp2 = ScreenGestures.plan(ScreenGestures.GestureRequest(
            ScreenGestures.GestureOp.LONG_PRESS, 100.0, 200.0,
            durationMs = 99999), w, h)!!
        assertEquals(3000L, lp2.durationMs)
        val dt = ScreenGestures.plan(ScreenGestures.GestureRequest(
            ScreenGestures.GestureOp.DOUBLE_TAP, 100.0, 200.0), w, h)!!
        assertEquals(120L, dt.durationMs)
        assertEquals(2, dt.strokes.size)
        assertEquals(0L, dt.strokes[0].startMs)
        assertEquals(180L, dt.strokes[1].startMs)
        assertNull(ScreenGestures.plan(ScreenGestures.GestureRequest(
            ScreenGestures.GestureOp.LONG_PRESS,
            Double.NaN, 200.0), w, h))
        assertNull(ScreenGestures.plan(ScreenGestures.GestureRequest(
            ScreenGestures.GestureOp.LONG_PRESS, -1.0, 200.0), w, h))
        assertNull(ScreenGestures.plan(ScreenGestures.GestureRequest(
            ScreenGestures.GestureOp.LONG_PRESS,
            w.toDouble(), 200.0), w, h))
    }

    @Test fun dragPlanHoldsThenMoves() {
        val drag = ScreenGestures.plan(ScreenGestures.GestureRequest(
            ScreenGestures.GestureOp.DRAG, 100.0, 200.0,
            x2 = 500.0, y2 = 900.0, durationMs = 99999), w, h)!!
        assertEquals(5000L, drag.durationMs)
        assertEquals(2, drag.strokes.size)
        assertTrue(drag.strokes[0].willContinue)
        assertTrue(drag.strokes[1].continued)
        assertEquals(ScreenGestures.DRAG_HOLD_MS,
            drag.strokes[1].startMs)
        assertEquals(drag.strokes[0].points.last(),
            drag.strokes[1].points.first())
        // Missing end, off-screen end and zero-length drag refuse.
        assertNull(ScreenGestures.plan(ScreenGestures.GestureRequest(
            ScreenGestures.GestureOp.DRAG, 100.0, 200.0), w, h))
        assertNull(ScreenGestures.plan(ScreenGestures.GestureRequest(
            ScreenGestures.GestureOp.DRAG, 100.0, 200.0,
            x2 = 100.0, y2 = 200.0), w, h))
        assertNull(ScreenGestures.plan(ScreenGestures.GestureRequest(
            ScreenGestures.GestureOp.DRAG, 100.0, 200.0,
            x2 = 100.0, y2 = h.toDouble()), w, h))
    }

    @Test fun pinchPlanGeometryAndRefusals() {
        val out = ScreenGestures.plan(ScreenGestures.GestureRequest(
            ScreenGestures.GestureOp.PINCH, 540.0, 1200.0,
            scale = 2.0, spanPx = 200.0), w, h)!!
        assertEquals(2, out.strokes.size)
        assertEquals(440f, out.strokes[0].points[0].x)
        assertEquals(340f, out.strokes[0].points[1].x)
        assertEquals(640f, out.strokes[1].points[0].x)
        assertEquals(740f, out.strokes[1].points[1].x)
        val into = ScreenGestures.plan(ScreenGestures.GestureRequest(
            ScreenGestures.GestureOp.PINCH, 540.0, 1200.0,
            scale = 0.5, spanPx = 200.0, durationMs = 1), w, h)!!
        assertEquals(100L, into.durationMs)
        assertEquals(490f, into.strokes[0].points[1].x)
        // No scale, no-op scale, out-of-range scale/span refuse.
        for (req in listOf(
            ScreenGestures.GestureRequest(
                ScreenGestures.GestureOp.PINCH, 540.0, 1200.0),
            ScreenGestures.GestureRequest(
                ScreenGestures.GestureOp.PINCH, 540.0, 1200.0,
                scale = 1.0),
            ScreenGestures.GestureRequest(
                ScreenGestures.GestureOp.PINCH, 540.0, 1200.0,
                scale = 0.05),
            ScreenGestures.GestureRequest(
                ScreenGestures.GestureOp.PINCH, 540.0, 1200.0,
                scale = 2.0, spanPx = 10.0),
            // Derived fingers would leave the display.
            ScreenGestures.GestureRequest(
                ScreenGestures.GestureOp.PINCH, 100.0, 1200.0,
                scale = 2.0, spanPx = 200.0))) {
            assertNull(req.toString(), ScreenGestures.plan(req, w, h))
        }
    }

    @Test fun confirmationBlockRefusesRawGestures() {
        assertNull(ScreenGestures.confirmationBlock(false, false))
        assertEquals("REJECTED_CONFIRMATION_PENDING",
            ScreenGestures.confirmationBlock(true, false))
        assertEquals("REJECTED_CONFIRMATION_PENDING",
            ScreenGestures.confirmationBlock(false, true))
    }

    @Test fun keyGatePasswordAndEditable() {
        for (op in ScreenGestures.KeyOp.values()) {
            assertEquals("REJECTED_PASSWORD_FIELD",
                ScreenGestures.keyRejection(op, password = true,
                    editable = true))
        }
        assertEquals("REJECTED_NOT_EDITABLE",
            ScreenGestures.keyRejection(ScreenGestures.KeyOp.SPACE,
                password = false, editable = false))
        // Tab is focus navigation: non-editable focus is fine.
        assertNull(ScreenGestures.keyRejection(
            ScreenGestures.KeyOp.TAB, password = false,
            editable = false))
        assertNull(ScreenGestures.keyRejection(
            ScreenGestures.KeyOp.ENTER, password = false,
            editable = true))
    }

    @Test fun keyPlansEditAtSelection() {
        assertEquals(
            ScreenGestures.KeyPlan.SetText("ab cd", 3),
            ScreenGestures.planKey(ScreenGestures.KeyOp.SPACE,
                "abcd", 2, 2, multiline = false))
        // Selection is replaced, not appended to.
        assertEquals(
            ScreenGestures.KeyPlan.SetText("a d", 2),
            ScreenGestures.planKey(ScreenGestures.KeyOp.SPACE,
                "abcd", 1, 3, multiline = false))
        assertEquals(
            ScreenGestures.KeyPlan.SetText("acd", 1),
            ScreenGestures.planKey(ScreenGestures.KeyOp.BACKSPACE,
                "abcd", 2, 2, multiline = false))
        assertEquals(
            ScreenGestures.KeyPlan.SetText("abd", 2),
            ScreenGestures.planKey(ScreenGestures.KeyOp.DELETE,
                "abcd", 2, 2, multiline = false))
        assertEquals(
            ScreenGestures.KeyPlan.Reject("REJECTED_NOTHING_TO_DELETE"),
            ScreenGestures.planKey(ScreenGestures.KeyOp.BACKSPACE,
                "abcd", 0, 0, multiline = false))
        assertEquals(
            ScreenGestures.KeyPlan.Reject("REJECTED_NOTHING_TO_DELETE"),
            ScreenGestures.planKey(ScreenGestures.KeyOp.DELETE,
                "abcd", 4, 4, multiline = false))
        // Backspace removes a whole surrogate pair.
        val emoji = "a\uD83D\uDE00b"
        assertEquals(
            ScreenGestures.KeyPlan.SetText("ab", 1),
            ScreenGestures.planKey(ScreenGestures.KeyOp.BACKSPACE,
                emoji, 3, 3, multiline = false))
    }

    @Test fun keyPlansEnterTabAndBadSelection() {
        assertEquals(ScreenGestures.KeyPlan.ImeEnter,
            ScreenGestures.planKey(ScreenGestures.KeyOp.ENTER,
                "query", 5, 5, multiline = false))
        assertEquals(
            ScreenGestures.KeyPlan.SetText("a\nb", 2),
            ScreenGestures.planKey(ScreenGestures.KeyOp.ENTER,
                "ab", 1, 1, multiline = true))
        assertEquals(ScreenGestures.KeyPlan.FocusNext,
            ScreenGestures.planKey(ScreenGestures.KeyOp.TAB,
                "", -1, -1, multiline = false))
        assertEquals(
            ScreenGestures.KeyPlan.Reject("REJECTED_NO_SELECTION"),
            ScreenGestures.planKey(ScreenGestures.KeyOp.SPACE,
                "abcd", -1, -1, multiline = false))
        assertEquals(
            ScreenGestures.KeyPlan.Reject("REJECTED_NO_SELECTION"),
            ScreenGestures.planKey(ScreenGestures.KeyOp.SPACE,
                "abcd", 0, 99, multiline = false))
        assertEquals(
            ScreenGestures.KeyPlan.Reject("REJECTED_TEXT_TOO_LARGE"),
            ScreenGestures.planKey(ScreenGestures.KeyOp.SPACE,
                "x".repeat(ScreenGestures.KEY_MAX_TEXT_CHARS + 1),
                0, 0, multiline = false))
    }

    @Test fun dragPlanIsValidContinuationChain() {
        val plan = ScreenGestures.plan(
            ScreenGestures.GestureRequest(
                ScreenGestures.GestureOp.DRAG, 100.0, 100.0,
                x2 = 300.0, y2 = 400.0), 1080, 2400)!!
        assertTrue(ScreenGestures.validStrokeChain(plan.strokes))
        assertTrue(plan.strokes[0].willContinue)
        assertTrue(plan.strokes[1].continued)
        // Continued without a willContinue predecessor is invalid,
        // as is a dangling willContinue with no continuation.
        assertTrue(!ScreenGestures.validStrokeChain(listOf(
            ScreenGestures.StrokeSpec(
                listOf(ScreenGestures.PointSpec(1f, 1f)),
                0, 100, continued = true))))
        assertTrue(!ScreenGestures.validStrokeChain(listOf(
            ScreenGestures.StrokeSpec(
                listOf(ScreenGestures.PointSpec(1f, 1f)),
                0, 100, willContinue = true))))
        assertTrue(!ScreenGestures.validStrokeChain(emptyList()))
    }

    @Test fun deviceArgKeysRejectExtraFields() {
        assertTrue(ScreenGestures.argKeysValid(
            "screen_key", null, setOf("op")))
        assertTrue(!ScreenGestures.argKeysValid(
            "screen_key", null, setOf("op", "evil")))
        assertTrue(ScreenGestures.argKeysValid(
            "screen_multi_swipe", null,
            setOf("strokes", "duration_ms")))
        assertTrue(!ScreenGestures.argKeysValid(
            "screen_multi_swipe", null, setOf("strokes", "evil")))
        assertTrue(ScreenGestures.argKeysValid(
            "screen_gesture", ScreenGestures.GestureOp.DRAG,
            setOf("op", "x", "y", "x2", "y2", "duration_ms")))
        assertTrue(!ScreenGestures.argKeysValid(
            "screen_gesture", ScreenGestures.GestureOp.DRAG,
            setOf("op", "x", "y", "x2", "y2", "scale")))
        assertTrue(!ScreenGestures.argKeysValid(
            "screen_gesture", ScreenGestures.GestureOp.LONG_PRESS,
            setOf("op", "x", "y", "x2")))
        assertTrue(ScreenGestures.argKeysValid(
            "screen_gesture", ScreenGestures.GestureOp.PINCH,
            setOf("op", "x", "y", "scale", "span_px")))
        assertTrue(!ScreenGestures.argKeysValid(
            "screen_gesture", null, setOf("op")))
    }
}

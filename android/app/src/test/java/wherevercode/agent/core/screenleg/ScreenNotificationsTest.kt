package wherevercode.agent.core.screenleg

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ScreenNotificationsTest {

    private fun raw(
        key: String,
        pkg: String = "com.example.app",
        title: String? = "Title",
        text: String? = "Body",
        postTime: Long = 1000L,
        clearable: Boolean = true,
        intent: Boolean = true,
    ) = ScreenNotifications.RawEntry(
        key, pkg, title, text, postTime, clearable, intent)

    private class FakeBackend(
        var entries: MutableList<ScreenNotifications.RawEntry>? =
            mutableListOf(),
    ) : ScreenNotifications.Backend {
        var clicks = mutableListOf<String>()
        var dismissals = mutableListOf<String>()
        var launches = 0
        var clickResult = true
        var dismissRemoves = true
        override fun entries() = entries?.toList()
        override fun click(key: String): Boolean {
            clicks += key
            return clickResult
        }
        override fun dismiss(key: String): Boolean {
            dismissals += key
            if (dismissRemoves) entries?.removeAll { it.key == key }
            return true
        }
        override fun launchListenerSettings(): Boolean {
            launches++
            return true
        }
    }

    @Test fun parseOpAndKeyContract() {
        assertEquals(ScreenNotifications.Op.CLICK,
            ScreenNotifications.parseOp(" Click "))
        assertEquals(ScreenNotifications.Op.DISMISS,
            ScreenNotifications.parseOp("dismiss"))
        assertEquals(ScreenNotifications.Op.DISMISS_ALL,
            ScreenNotifications.parseOp("dismiss_all"))
        assertNull(ScreenNotifications.parseOp("clear"))
        assertNull(ScreenNotifications.parseOp(""))
        assertTrue(ScreenNotifications.validKey("0|com.a|1|null|1000"))
        assertFalse(ScreenNotifications.validKey(""))
        assertFalse(ScreenNotifications.validKey("  "))
        assertFalse(ScreenNotifications.validKey("a\nb"))
        assertFalse(ScreenNotifications.validKey("x".repeat(513)))
    }

    @Test fun sanitizeRedactsAndTruncates() {
        // OTP / digit runs never leave the device.
        assertEquals("验证码 ••••，5 分钟内有效",
            ScreenNotifications.sanitize(
                "验证码 123456，5 分钟内有效", 200))
        assertEquals("code ••••",
            ScreenNotifications.sanitize("code 1 2 3 4", 200))
        assertEquals("mail •••@••• now",
            ScreenNotifications.sanitize(
                "mail someone@example.com now", 200))
        assertEquals("link ••• end",
            ScreenNotifications.sanitize(
                "link abcdefghijklmnopqrstuvwxyz0123456789 end", 200))
        // Whitespace collapses; null/blank stay empty.
        assertEquals("a b c",
            ScreenNotifications.sanitize("a\n  b\tc", 200))
        assertEquals("", ScreenNotifications.sanitize(null, 200))
        assertEquals("", ScreenNotifications.sanitize("  ", 200))
        // Truncation is visible, never silent.
        val long = ScreenNotifications.sanitize("字".repeat(300), 200)
        assertEquals(200, long.length)
        assertTrue(long.endsWith("…"))
    }

    @Test fun presentSortsNewestFirstAndCaps() {
        val entries = ScreenNotifications.present(
            listOf(raw("old", postTime = 1), raw("new", postTime = 9),
                raw("mid", postTime = 5)), limit = 2)
        assertEquals(listOf("new", "mid"), entries.map { it.key })
        assertEquals("Title", entries[0].title)
        assertTrue(entries[0].clearable)
        assertTrue(entries[0].hasClickAction)
    }

    @Test fun accessGrantedParsing() {
        val cls =
            "wherevercode.agent.core.screenleg." +
                "ScreenNotificationListenerService"
        assertTrue(ScreenNotifications.accessGranted(
            "wherevercode.agent/$cls",
            "wherevercode.agent", cls))
        assertTrue(ScreenNotifications.accessGranted(
            "com.other/.Listener:wherevercode.agent/" +
                ".core.screenleg.ScreenNotificationListenerService",
            "wherevercode.agent", cls))
        assertFalse(ScreenNotifications.accessGranted(
            "com.other/.Listener", "wherevercode.agent", cls))
        assertFalse(ScreenNotifications.accessGranted(
            "wherevercode.agent/.OtherService",
            "wherevercode.agent", cls))
        assertFalse(ScreenNotifications.accessGranted(
            null, "wherevercode.agent", cls))
        assertFalse(ScreenNotifications.accessGranted(
            "", "wherevercode.agent", cls))
    }

    @Test fun listWithoutGrantIsExplicitAndLaunchesGuidance() {
        val fake = FakeBackend(entries = null)
        val out = ScreenNotifications.executeList(null, false, fake)
        assertEquals("REJECTED_PERMISSION_REQUIRED", out.outcome)
        assertEquals(1, fake.launches)
        assertTrue(out.guidanceLaunched)
        assertTrue(out.entries.isEmpty())
    }

    @Test fun listGrantedButNotBoundIsNotPermissionError() {
        val fake = FakeBackend(entries = null)
        val out = ScreenNotifications.executeList(null, true, fake)
        assertEquals("REJECTED_NOT_CONNECTED", out.outcome)
        assertEquals(0, fake.launches)
    }

    @Test fun listDoneSanitizesAndReportsTotal() {
        val fake = FakeBackend(mutableListOf(
            raw("k1", text = "验证码 998877", postTime = 2),
            raw("k2", postTime = 1)))
        val out = ScreenNotifications.executeList(1, true, fake)
        assertEquals("DONE", out.outcome)
        assertEquals(2, out.total)
        assertEquals(1, out.entries.size)
        assertEquals("验证码 ••••", out.entries[0].text)
        assertEquals("REJECTED_BAD_ARGS",
            ScreenNotifications.executeList(0, true, fake).outcome)
        assertEquals("REJECTED_BAD_ARGS",
            ScreenNotifications.executeList(101, true, fake).outcome)
    }

    @Test fun clickNeedsConfirmAndArm() {
        val fake = FakeBackend(mutableListOf(raw("k1")))
        assertEquals("REJECTED_CONFIRM_REQUIRED",
            ScreenNotifications.executeAction(
                "click", "k1", confirm = false, humanArmed = true,
                accessGranted = true, backend = fake).outcome)
        assertEquals("REJECTED_CONFIRMATION_REQUIRED",
            ScreenNotifications.executeAction(
                "click", "k1", confirm = true, humanArmed = false,
                accessGranted = true, backend = fake).outcome)
        assertTrue(fake.clicks.isEmpty())
        val done = ScreenNotifications.executeAction(
            "click", "k1", confirm = true, humanArmed = true,
            accessGranted = true, backend = fake)
        assertEquals("DONE", done.outcome)
        assertEquals(1, done.affected)
        assertEquals("com.example.app", done.packageName)
        assertEquals(listOf("k1"), fake.clicks)
    }

    @Test fun clickRefusals() {
        val fake = FakeBackend(mutableListOf(
            raw("k1", intent = false)))
        assertEquals("REJECTED_NOT_FOUND",
            ScreenNotifications.executeAction(
                "click", "missing", true, true, true, fake).outcome)
        assertEquals("REJECTED_NO_CLICK_ACTION",
            ScreenNotifications.executeAction(
                "click", "k1", true, true, true, fake).outcome)
        assertTrue(fake.clicks.isEmpty())
        val failing = FakeBackend(mutableListOf(raw("k2")))
        failing.clickResult = false
        assertEquals("REJECTED_PERFORM_FAILED",
            ScreenNotifications.executeAction(
                "click", "k2", true, true, true, failing).outcome)
    }

    @Test fun dismissNeedsArmButNotConfirm() {
        val fake = FakeBackend(mutableListOf(raw("k1")))
        assertEquals("REJECTED_CONFIRMATION_REQUIRED",
            ScreenNotifications.executeAction(
                "dismiss", "k1", confirm = false, humanArmed = false,
                accessGranted = true, backend = fake).outcome)
        val done = ScreenNotifications.executeAction(
            "dismiss", "k1", confirm = false, humanArmed = true,
            accessGranted = true, backend = fake,
            verifyTimeoutMs = 0)
        assertEquals("DONE", done.outcome)
        assertEquals(1, done.affected)
        assertTrue(fake.entries!!.isEmpty())
    }

    @Test fun dismissNotClearableAndUnverified() {
        val sticky = FakeBackend(mutableListOf(
            raw("k1", clearable = false)))
        assertEquals("REJECTED_NOT_CLEARABLE",
            ScreenNotifications.executeAction(
                "dismiss", "k1", false, true, true, sticky).outcome)
        assertTrue(sticky.dismissals.isEmpty())
        // Accepted by the system but still present after the
        // verify window: never report DONE.
        val lagging = FakeBackend(mutableListOf(raw("k2")))
        lagging.dismissRemoves = false
        assertEquals("PENDING_STATE_UNCONFIRMED",
            ScreenNotifications.executeAction(
                "dismiss", "k2", false, true, true, lagging,
                verifyTimeoutMs = 0).outcome)
    }

    @Test fun dismissAllContract() {
        val fake = FakeBackend(mutableListOf(
            raw("k1"), raw("k2", clearable = false), raw("k3")))
        // A key with dismiss_all is rejected, never ignored.
        assertEquals("REJECTED_BAD_ARGS",
            ScreenNotifications.executeAction(
                "dismiss_all", "k1", true, true, true, fake).outcome)
        assertEquals("REJECTED_CONFIRM_REQUIRED",
            ScreenNotifications.executeAction(
                "dismiss_all", "", false, true, true, fake).outcome)
        assertEquals("REJECTED_CONFIRMATION_REQUIRED",
            ScreenNotifications.executeAction(
                "dismiss_all", "", true, false, true, fake).outcome)
        assertTrue(fake.dismissals.isEmpty())
        val done = ScreenNotifications.executeAction(
            "dismiss_all", "", true, true, true, fake,
            verifyTimeoutMs = 0)
        assertEquals("DONE", done.outcome)
        // Only the two clearable ones count; the sticky
        // foreground-service notification remains, honestly.
        assertEquals(2, done.affected)
        // Only clearable keys were cancelled, one by one; the
        // non-clearable k2 was never passed to a cancel API.
        assertEquals(listOf("k1", "k3"), fake.dismissals)
        assertEquals(listOf("k2"), fake.entries!!.map { it.key })
        // Nothing clearable left: DONE_ALREADY, no second call.
        val again = ScreenNotifications.executeAction(
            "dismiss_all", "", true, true, true, fake,
            verifyTimeoutMs = 0)
        assertEquals("DONE_ALREADY", again.outcome)
        assertEquals(listOf("k1", "k3"), fake.dismissals)
        // Mixed set where cancellation does not take effect:
        // only clearable keys are attempted and the result is
        // never reported DONE.
        val lagging = FakeBackend(mutableListOf(
            raw("a1"), raw("a2", clearable = false), raw("a3")))
        lagging.dismissRemoves = false
        val pending = ScreenNotifications.executeAction(
            "dismiss_all", "", true, true, true, lagging,
            verifyTimeoutMs = 0)
        assertEquals("PENDING_STATE_UNCONFIRMED", pending.outcome)
        assertEquals(0, pending.affected)
        assertEquals(listOf("a1", "a3"), lagging.dismissals)
    }

    @Test fun revokedGrantRefusesBeforeTouchingBackend() {
        // Stale listener: entries non-empty and operable, but
        // the user grant is gone -- nothing may leak or run.
        val fake = FakeBackend(mutableListOf(raw("k1")))
        val list = ScreenNotifications.executeList(
            null, accessGranted = false, backend = fake)
        assertEquals("REJECTED_PERMISSION_REQUIRED", list.outcome)
        assertTrue(list.entries.isEmpty())
        assertEquals(0, list.total)
        val act = ScreenNotifications.executeAction(
            "dismiss_all", "", true, true,
            accessGranted = false, backend = fake)
        assertEquals("REJECTED_PERMISSION_REQUIRED", act.outcome)
        assertTrue(fake.clicks.isEmpty())
        assertTrue(fake.dismissals.isEmpty())
        assertEquals(2, fake.launches)
        assertEquals(listOf("k1"), fake.entries!!.map { it.key })
    }

    @Test fun actionWithoutGrantLaunchesGuidance() {
        val fake = FakeBackend(entries = null)
        val out = ScreenNotifications.executeAction(
            "dismiss", "k1", false, true,
            accessGranted = false, backend = fake)
        assertEquals("REJECTED_PERMISSION_REQUIRED", out.outcome)
        assertEquals(1, fake.launches)
        assertTrue(fake.dismissals.isEmpty())
    }

    @Test fun actionBadArgs() {
        val fake = FakeBackend(mutableListOf(raw("k1")))
        assertEquals("REJECTED_BAD_ARGS",
            ScreenNotifications.executeAction(
                "clear", "k1", true, true, true, fake).outcome)
        assertEquals("REJECTED_BAD_ARGS",
            ScreenNotifications.executeAction(
                "click", "", true, true, true, fake).outcome)
        assertEquals("REJECTED_BAD_ARGS",
            ScreenNotifications.executeAction(
                "dismiss", "a\nb", false, true, true, fake).outcome)
    }

    @Test fun parseLimitArgRejectsLongOverflow() {
        // Absent defaults; Int-range integers pass through.
        assertEquals(true to null,
            ScreenNotifications.parseLimitArg(null))
        assertEquals(true to 50,
            ScreenNotifications.parseLimitArg(50))
        assertEquals(true to 50,
            ScreenNotifications.parseLimitArg(50L))
        assertEquals(true to Int.MAX_VALUE,
            ScreenNotifications.parseLimitArg(
                Int.MAX_VALUE.toLong()))
        assertEquals(true to Int.MIN_VALUE,
            ScreenNotifications.parseLimitArg(
                Int.MIN_VALUE.toLong()))
        // Present but out of Int range: invalid, never the
        // default. This is the 2147483648 regression.
        assertEquals(false to null,
            ScreenNotifications.parseLimitArg(2147483648L))
        assertEquals(false to null,
            ScreenNotifications.parseLimitArg(
                Int.MAX_VALUE.toLong() + 1))
        assertEquals(false to null,
            ScreenNotifications.parseLimitArg(
                Int.MIN_VALUE.toLong() - 1))
        // Wrong JSON types are invalid too.
        assertEquals(false to null,
            ScreenNotifications.parseLimitArg("50"))
        assertEquals(false to null,
            ScreenNotifications.parseLimitArg(50.0))
        assertEquals(false to null,
            ScreenNotifications.parseLimitArg(true))
    }

    @Test fun deviceArgKeysRejectExtraFields() {
        assertTrue(ScreenNotifications.argKeysValid(
            ScreenNotifications.LIST_ACTION, setOf("limit")))
        assertTrue(!ScreenNotifications.argKeysValid(
            ScreenNotifications.LIST_ACTION, setOf("limit", "evil")))
        assertTrue(ScreenNotifications.argKeysValid(
            ScreenNotifications.ACTION_ACTION,
            setOf("op", "key", "confirm")))
        assertTrue(!ScreenNotifications.argKeysValid(
            ScreenNotifications.ACTION_ACTION, setOf("op", "evil")))
    }
}

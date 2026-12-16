package wherevercode.agent.core.screenleg

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class ScreenLegQueueTest {

    private fun identity(text: String) = NodeIdentity(
        packageName = "com.example.target",
        windowId = 7,
        className = "android.widget.Button",
        text = text,
        contentDescription = "",
        viewIdResourceName = "com.example.target:id/ok",
        clickable = true,
        enabled = true,
        checked = false,
        selected = false,
        bounds = "0,0,100,50",
    )

    private fun ScreenLegActionQueue.enq(n: Int, label: String = "确定") =
        enqueue(n, "fp$n", 1, 7, "com.example.target", label)

    @Test
    fun `fingerprint is full sha256 and changes with text`() {
        assertEquals(64, identity("确定").fingerprint().length)
        assertNotEquals(identity("确定").fingerprint(), identity("付款").fingerprint())
    }

    @Test
    fun `emergency stop cancels queued and freezes running`() {
        val q = ScreenLegActionQueue()
        val a = q.enq(1)!!
        val b = q.enq(2)!!
        q.takeNext()
        assertEquals(1, q.emergencyStop())
        assertEquals(ActionState.UNKNOWN, q.stateOf(a.id))
        assertEquals(ActionState.CANCELLED, q.stateOf(b.id))
        assertTrue(q.isFrozen())
        assertNull(q.takeNext())
    }

    @Test
    fun `inject gate refuses after stop, stop after gate keeps unknown`() {
        val q = ScreenLegActionQueue()
        val a = q.enq(1)!!
        q.takeNext()
        q.emergencyStop()
        assertFalse(q.tryEnterInjecting(a.id))

        val q2 = ScreenLegActionQueue()
        val b = q2.enq(1)!!
        q2.takeNext()
        assertTrue(q2.tryEnterInjecting(b.id))
        q2.emergencyStop()
        assertEquals(ActionState.UNKNOWN, q2.stateOf(b.id))
        // Reset refused while injecting: old executor cannot overlap new task.
        assertFalse(q2.resetByHuman())
        q2.complete(b.id, ClickOutcome.CLICKED)
        assertTrue(q2.resetByHuman())
    }

    @Test
    fun `complete from non-running id cannot pollute state`() {
        val q = ScreenLegActionQueue()
        val a = q.enq(1)!!
        val b = q.enq(2)!!
        q.takeNext()
        q.complete(b.id, ClickOutcome.REJECTED_PERFORM_FAILED)
        assertEquals(ActionState.QUEUED, q.stateOf(b.id))
        assertFalse(q.isFrozen())
        q.complete(a.id, ClickOutcome.CLICKED)
        assertEquals(ActionState.DONE, q.stateOf(a.id))
    }

    @Test
    fun `retarget cancels queued and freezes running`() {
        val q = ScreenLegActionQueue()
        val a = q.enq(1)!!
        val b = q.enq(2)!!
        q.takeNext()
        assertEquals(1, q.retarget())
        assertEquals(ActionState.CANCELLED, q.stateOf(b.id))
        assertEquals(ActionState.UNKNOWN, q.stateOf(a.id))
    }

    @Test
    fun `crash journal freezes next queue and never replays`() {
        val dir = Files.createTempDirectory("screenleg").toFile()
        val journalFile = File(dir, "journal.log")
        val q1 = ScreenLegActionQueue(ScreenLegJournal(journalFile))
        val a = q1.enq(1)!!
        q1.takeNext()
        assertTrue(q1.tryEnterInjecting(a.id))
        // Simulate process death: new queue over same journal.
        val q2 = ScreenLegActionQueue(ScreenLegJournal(journalFile))
        assertTrue(q2.isFrozen())
        assertEquals(ActionState.UNKNOWN, q2.stateOf(a.id))
        assertNull(q2.enq(2))
        assertTrue(q2.resetByHuman())
        assertTrue(q2.enq(2) != null)
    }

    @Test
    fun `default deny allowlist`() {
        assertTrue(LowRiskAllowlist.isAllowed("确定"))
        assertTrue(LowRiskAllowlist.isAllowed(" OK "))
        assertFalse(LowRiskAllowlist.isAllowed(""))
        assertFalse(LowRiskAllowlist.isAllowed("立即付款"))
        assertFalse(LowRiskAllowlist.isAllowed("删除"))
    }

    @Test
    fun `rejected outcome is not done`() {
        val q = ScreenLegActionQueue()
        val a = q.enq(1)!!
        q.takeNext()
        q.complete(a.id, ClickOutcome.REJECTED_STALE_OBSERVATION)
        assertEquals(ActionState.REJECTED, q.stateOf(a.id))
    }

    @Test
    fun `irreversible labels classified`() {
        assertTrue(IrreversibleClassifier.isIrreversible("立即付款"))
        assertTrue(IrreversibleClassifier.isIrreversible("删除账号"))
        assertTrue(IrreversibleClassifier.isIrreversible("Place Order"))
        assertFalse(IrreversibleClassifier.isIrreversible("确定"))
        assertFalse(IrreversibleClassifier.isIrreversible("返回"))
    }
}

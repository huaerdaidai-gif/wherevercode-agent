package wherevercode.agent.core.screenleg

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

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

    @Test
    fun `identity fingerprint changes when text changes`() {
        assertNotEquals(identity("确定").fingerprint(), identity("付款").fingerprint())
        assertEquals(identity("确定").fingerprint(), identity("确定").fingerprint())
    }

    @Test
    fun `emergency stop cancels queued actions for real`() {
        val q = ScreenLegActionQueue()
        val a = q.enqueue(1, "fp1", 1)!!
        val b = q.enqueue(2, "fp2", 1)!!
        assertEquals(2, q.emergencyStop())
        assertEquals(ActionState.CANCELLED, q.stateOf(a.id))
        assertEquals(ActionState.CANCELLED, q.stateOf(b.id))
        assertNull(q.takeNext())
        assertNull(q.enqueue(3, "fp3", 1))
    }

    @Test
    fun `emergency stop during running freezes queue`() {
        val q = ScreenLegActionQueue()
        val a = q.enqueue(1, "fp1", 1)!!
        q.enqueue(2, "fp2", 1)
        assertEquals(a.id, q.takeNext()!!.id)
        assertEquals(1, q.emergencyStop())
        assertEquals(ActionState.UNKNOWN, q.stateOf(a.id))
        assertTrue(q.isFrozen())
        assertNull(q.takeNext())
    }

    @Test
    fun `unknown result freezes and never auto retries`() {
        val q = ScreenLegActionQueue()
        val a = q.enqueue(1, "fp1", 1)!!
        q.enqueue(2, "fp2", 1)
        q.takeNext()
        q.complete(a.id, ClickOutcome.REJECTED_PERFORM_FAILED)
        assertEquals(ActionState.UNKNOWN, q.stateOf(a.id))
        assertTrue(q.isFrozen())
        assertNull(q.takeNext())
        assertNull(q.enqueue(3, "fp3", 2))
    }

    @Test
    fun `human reset clears stop but never resumes cancelled actions`() {
        val q = ScreenLegActionQueue()
        q.enqueue(1, "fp1", 1)
        q.emergencyStop()
        q.resetByHuman()
        assertEquals(0, q.queuedCount())
        assertNull(q.takeNext())
        assertTrue(q.enqueue(1, "fp1", 2) != null)
    }
}

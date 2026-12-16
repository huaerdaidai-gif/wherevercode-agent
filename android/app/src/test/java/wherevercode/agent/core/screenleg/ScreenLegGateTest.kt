package wherevercode.agent.core.screenleg

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ScreenLegGateTest {

    private fun element(label: String) = NumberedElement(
        number = 3,
        identity = NodeIdentity(
            packageName = "com.example.target", windowId = 7,
            className = "android.widget.Button", text = label,
            contentDescription = "", viewIdResourceName = "id/pay",
            clickable = true, enabled = true, checked = false,
            selected = false, bounds = "0,0,100,50",
        ),
        label = label, password = false,
    )

    private fun observation() = Observation(
        targetPackage = "com.example.target",
        foregroundPackage = "com.example.target",
        windowId = 7, version = 42, elements = listOf(element("付款")),
    )

    @Test
    fun `confirmation is one-time and expires`() {
        val gate = ConfirmationGate()
        val pending = gate.request(element("付款"), observation(), nowMs = 1000)
        assertNotNull(pending)
        // second request while one is pending is refused
        assertNull(gate.request(element("付款"), observation(), nowMs = 2000))
        assertNotNull(gate.approve(pending!!.id, nowMs = 3000))
        // consumed: cannot approve twice
        assertNull(gate.approve(pending.id, nowMs = 4000))

        val gate2 = ConfirmationGate()
        val p2 = gate2.request(element("删除"), observation(), nowMs = 0, ttlMs = 1000)!!
        assertNull(gate2.approve(p2.id, nowMs = 2000))
        assertNull(gate2.current(nowMs = 2000))
    }

    @Test
    fun `reject clears pending and blocks approve`() {
        val gate = ConfirmationGate()
        val pending = gate.request(element("发送"), observation(), nowMs = 0)!!
        assertTrue(gate.reject(pending.id))
        assertNull(gate.approve(pending.id, nowMs = 1))
        assertFalse(gate.reject(pending.id))
    }

    @Test
    fun `irreversible classifier covers send delete pay`() {
        assertTrue(IrreversibleClassifier.isIrreversible("发送"))
        assertTrue(IrreversibleClassifier.isIrreversible("删除账号"))
        assertTrue(IrreversibleClassifier.isIrreversible("确认付款"))
        assertFalse(IrreversibleClassifier.isIrreversible("设置"))
        assertFalse(IrreversibleClassifier.isIrreversible("模型"))
    }

    @Test
    fun `audit log is bounded and ordered`() {
        val log = ScreenAuditLog(max = 3)
        repeat(5) { log.add("click", "#$it", "CLICKED", nowMs = it.toLong()) }
        val tail = log.tail(10)
        assertEquals(3, tail.size)
        assertEquals("#2", tail.first().detail)
        assertEquals("#4", tail.last().detail)
    }
}

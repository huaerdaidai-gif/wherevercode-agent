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

    private fun auditedGate(events: MutableList<Triple<String, String, String>>) =
        ConfirmationGate { action, detail, outcome -> events += Triple(action, detail, outcome) }

    @Test
    fun `approve audits and arms execution exactly once`() {
        val events = mutableListOf<Triple<String, String, String>>()
        val gate = auditedGate(events)
        val pending = gate.request(element("新对话"), observation(), nowMs = 0)!!
        // Approval is recorded before any execution attempt, and arms the
        // action instead of consuming it into the void (diagnostics page
        // is not the page holding the element).
        assertNotNull(gate.approve(pending.id, nowMs = 1000))
        assertEquals(listOf("confirm_approve"), events.map { it.first })
        assertEquals("APPROVED_ARMED", events[0].third)
        assertNull(gate.current(nowMs = 1000))
        assertEquals(pending.id, gate.approved(nowMs = 1000)?.id)
        // Cannot approve twice; the failed attempt is audited too.
        assertNull(gate.approve(pending.id, nowMs = 2000))
        assertEquals("REJECTED_NO_PENDING_OR_EXPIRED", events.last().third)
        // A new request is refused while an approved action is still armed.
        assertNull(gate.request(element("付款"), observation(), nowMs = 2000))
        // Execution consumes the armed approval exactly once.
        assertTrue(gate.consumeApproved(pending.id))
        assertFalse(gate.consumeApproved(pending.id))
        assertNull(gate.approved(nowMs = 2000))
    }

    @Test
    fun `armed approval expires with audit if user never returns`() {
        val events = mutableListOf<Triple<String, String, String>>()
        val gate = auditedGate(events)
        val pending = gate.request(element("删除"), observation(), nowMs = 0)!!
        gate.approve(pending.id, nowMs = 0)
        assertNotNull(gate.approved(nowMs = ConfirmationGate.APPROVED_TTL_MS - 1))
        assertNull(gate.approved(nowMs = ConfirmationGate.APPROVED_TTL_MS + 1))
        assertEquals("confirm_approve_expire", events.last().first)
        assertEquals("EXPIRED_NOT_EXECUTED", events.last().third)
        // Expiry is audited once, not on every later poll.
        val count = events.size
        assertNull(gate.approved(nowMs = ConfirmationGate.APPROVED_TTL_MS + 2000))
        assertEquals(count, events.size)
    }

    @Test
    fun `pending expiry and expired approve are audited`() {
        val events = mutableListOf<Triple<String, String, String>>()
        val gate = auditedGate(events)
        val pending = gate.request(element("发送"), observation(), nowMs = 0, ttlMs = 1000)!!
        assertNull(gate.approve(pending.id, nowMs = 2000))
        assertEquals(listOf("confirm_expire", "confirm_approve"), events.map { it.first })
        assertNull(gate.approved(nowMs = 2000))
        // After expiry a fresh request succeeds and gets a new id.
        val next = gate.request(element("发送"), observation(), nowMs = 3000)!!
        assertTrue(next.id > pending.id)
    }

    @Test
    fun `reject audits pending armed and unknown`() {
        val events = mutableListOf<Triple<String, String, String>>()
        val gate = auditedGate(events)
        val pending = gate.request(element("付款"), observation(), nowMs = 0)!!
        assertTrue(gate.reject(pending.id))
        assertEquals("confirm_reject", events.last().first)
        assertFalse(gate.reject(pending.id))
        assertEquals("NOT_FOUND", events.last().third)

        val p2 = gate.request(element("付款"), observation(), nowMs = 0)!!
        gate.approve(p2.id, nowMs = 0)
        assertTrue(gate.reject(p2.id))
        assertEquals("confirm_approve_cancelled", events.last().first)
        assertNull(gate.approved(nowMs = 0))
    }

    @Test
    fun `clear audits pending and armed`() {
        val events = mutableListOf<Triple<String, String, String>>()
        val gate = auditedGate(events)
        gate.request(element("删除"), observation(), nowMs = 0)
        gate.clear("retarget")
        assertEquals(listOf("confirm_clear"), events.map { it.first })
        assertEquals("retarget", events.last().third)
        assertNull(gate.current(nowMs = 0))

        val p2 = gate.request(element("删除"), observation(), nowMs = 0)!!
        gate.approve(p2.id, nowMs = 0)
        gate.clear("emergency_stop")
        assertEquals("confirm_approve_clear", events.last().first)
        assertNull(gate.approved(nowMs = 0))
    }

    @Test
    fun `approved match classification refuses duplicates`() {
        val el = element("新对话")
        val fp = el.identity.fingerprint()
        assertEquals(ApprovedMatch.NOT_PRESENT,
            ConfirmationExecution.classify(listOf(element("设置")), fp))
        assertEquals(ApprovedMatch.UNIQUE,
            ConfirmationExecution.classify(listOf(element("设置"), el), fp))
        assertEquals(ApprovedMatch.AMBIGUOUS,
            ConfirmationExecution.classify(listOf(el, el.copy(number = 4)), fp))
    }
}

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

    @Test
    fun `clickable container aggregates child text as label`() {
        // K70 drawer case: clickable container has no label, child TextView
        // holds "新对话"; aggregated label must let navigation click directly.
        val container = LabelNode(children = listOf(LabelNode(text = "新对话")))
        val label = ScreenLegLabelAggregator.aggregate(container)
        assertEquals("新对话", label)
        assertFalse(ScreenLegClickGate.requiresConfirmation(label))
        for (nav in listOf("新对话", "对话", "项目", "频道", "控制", "菜单", "返回")) {
            val navLabel = ScreenLegLabelAggregator.aggregate(
                LabelNode(children = listOf(LabelNode(text = nav))),
            )
            assertFalse(nav, ScreenLegClickGate.requiresConfirmation(navLabel))
        }
        // Nested child and content description are aggregated too.
        val nested = LabelNode(children = listOf(
            LabelNode(children = listOf(LabelNode(contentDescription = "菜单"))),
        ))
        assertEquals("菜单", ScreenLegLabelAggregator.aggregate(nested))
    }

    @Test
    fun `dangerous child text still requires confirmation`() {
        for (danger in listOf("发送", "删除", "付款", "支付", "凭证", "密码")) {
            val label = ScreenLegLabelAggregator.aggregate(
                LabelNode(children = listOf(LabelNode(text = "新对话"), LabelNode(text = danger))),
            )
            assertTrue(danger, ScreenLegClickGate.requiresConfirmation(label))
        }
        // Dangerous word only in a description, next to a safe text.
        val descLabel = ScreenLegLabelAggregator.aggregate(
            LabelNode(text = "新对话", contentDescription = "删除"),
        )
        assertTrue(ScreenLegClickGate.requiresConfirmation(descLabel))
        // No text anywhere: still confirmation.
        val blank = ScreenLegLabelAggregator.aggregate(
            LabelNode(children = listOf(LabelNode(), LabelNode(text = "  "))),
        )
        assertEquals("", blank)
        assertTrue(ScreenLegClickGate.requiresConfirmation(blank))
    }

    @Test
    fun `password text is never aggregated`() {
        val label = ScreenLegLabelAggregator.aggregate(
            LabelNode(children = listOf(
                LabelNode(text = "hunter2", contentDescription = "hunter2", password = true),
            )),
        )
        assertEquals("", label)
        assertTrue(ScreenLegClickGate.requiresConfirmation(label))
        // Password subtree is not entered, safe sibling still aggregates.
        val mixed = ScreenLegLabelAggregator.aggregate(
            LabelNode(children = listOf(
                LabelNode(text = "新对话"),
                LabelNode(password = true, children = listOf(LabelNode(text = "hunter2"))),
            )),
        )
        assertEquals("新对话", mixed)
        // A password root aggregates nothing.
        assertEquals("", ScreenLegLabelAggregator.aggregate(
            LabelNode(text = "hunter2", password = true),
        ))
    }

    @Test
    fun `aggregation depth and length are bounded and danger survives cap`() {
        var deep = LabelNode(text = "太深了")
        repeat(ScreenLegLabelAggregator.MAX_DEPTH + 2) { deep = LabelNode(children = listOf(deep)) }
        assertEquals("", ScreenLegLabelAggregator.aggregate(deep))

        val filler = (1..20).map { LabelNode(text = "普通条目编号$it-填充填充填充") }
        val label = ScreenLegLabelAggregator.aggregate(
            LabelNode(children = filler + LabelNode(text = "删除")),
        )
        assertTrue(label.length <= ScreenLegLabelAggregator.MAX_LABEL_CHARS)
        assertTrue(label.contains("删除"))
        assertTrue(ScreenLegClickGate.requiresConfirmation(label))
    }

    @Test
    fun `own app blank and dangerous buttons click directly`() {
        val own = ScreenLegClickGate.OWN_PACKAGE
        assertEquals("wherevercode.agent", own)
        for (label in listOf("", "  ", "发送", "删除", "付款", "支付", "凭证", "密码", "···", "设置")) {
            assertFalse(label, ScreenLegClickGate.requiresConfirmation(label, own, own))
        }
        assertTrue(ScreenLegClickGate.isOwnAppDirect(own, own))
    }

    @Test
    fun `other app blank and dangerous buttons still require confirmation`() {
        val other = "com.example.target"
        for (label in listOf("", "  ", "发送", "删除", "付款", "支付", "凭证", "密码")) {
            assertTrue(label, ScreenLegClickGate.requiresConfirmation(label, other, other))
        }
        // Ordinary navigation in other Apps still clicks directly.
        assertFalse(ScreenLegClickGate.requiresConfirmation("设置", other, other))
        assertFalse(ScreenLegClickGate.isOwnAppDirect(other, other))
    }

    @Test
    fun `package mismatch is never direct`() {
        val own = ScreenLegClickGate.OWN_PACKAGE
        val other = "com.example.target"
        // Claimed own App but measured foreground is another App: the
        // self-reported package must not unlock direct clicking.
        for (label in listOf("", "发送", "删除", "设置")) {
            assertTrue(label, ScreenLegClickGate.requiresConfirmation(label, other, own))
            assertTrue(label, ScreenLegClickGate.requiresConfirmation(label, own, other))
        }
        assertFalse(ScreenLegClickGate.isOwnAppDirect(other, own))
        assertFalse(ScreenLegClickGate.isOwnAppDirect(own, other))
        // Missing measured/claimed package falls back to the label gate.
        assertTrue(ScreenLegClickGate.requiresConfirmation("", null, own))
        assertTrue(ScreenLegClickGate.requiresConfirmation("删除", own, null))
        assertFalse(ScreenLegClickGate.requiresConfirmation("设置", null, null))
    }

    @Test
    fun `password input is refused in every package including own app`() {
        // ScreenLegInputGate takes no package argument by design, so no
        // package tier (own App included) can exempt a password field.
        assertEquals(
            "REJECTED_PASSWORD_FIELD",
            ScreenLegInputGate.rejection(password = true, editable = true),
        )
        assertEquals(
            "REJECTED_PASSWORD_FIELD",
            ScreenLegInputGate.rejection(password = true, editable = false),
        )
        assertEquals(
            "REJECTED_NOT_EDITABLE",
            ScreenLegInputGate.rejection(password = false, editable = false),
        )
        assertNull(ScreenLegInputGate.rejection(password = false, editable = true))
        // Password text is not aggregated even beside own-App labels.
        val label = ScreenLegLabelAggregator.aggregate(
            LabelNode(children = listOf(
                LabelNode(text = "发送"),
                LabelNode(text = "hunter2", password = true),
            )),
        )
        assertEquals("发送", label)
    }
}

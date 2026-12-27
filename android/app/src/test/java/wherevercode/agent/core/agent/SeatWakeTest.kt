package wherevercode.agent.core.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import wherevercode.agent.brain.BrainKind

// SeatWake URL host exact-match regression (round2, dual CI).
class SeatWakeTest {
    private class FakeClient : WebhookHttpClient {
        var url = ""; var headers: Map<String, String> = emptyMap(); var body = ""; var calls = 0
        override fun postJson(url: String, headers: Map<String, String>, bodyJson: String): Pair<Int, String> {
            calls++; this.url = url; this.headers = headers; this.body = bodyJson; return 200 to "ok"
        }
    }

    private fun record(method: SeatWakeMethod) = AgentRecord(
        agentId = "seat1", displayName = "Seat", kind = AgentKind.CLOUD,
        access = if (method == SeatWakeMethod.API) AgentAccess.API else AgentAccess.WEBHOOK,
        brainKind = BrainKind.PLATFORM_AGENT, adapterId = "platform-agent",
        platformAgentId = "seat1", platformHost = "example.invalid",
        webhookUrl = "https://example.com/hook",
        wakeMethod = method,
        wakeApiUrl = "https://example.com/wake",
        wakeApiKeyRef = "platform-agent:seat1:wake-api-key",
    )

    @Test fun apiWakeSendsBearerAndClaimPayloadWithoutKeyInBody() {
        val fake = FakeClient()
        val r = SeatWakeDispatcher.dispatch(record(SeatWakeMethod.API), "task-1", "标题\"x", null, "secret-key", fake)
        assertTrue(r is WebhookTestResult.Ok)
        assertEquals("https://example.com/wake", fake.url)
        assertEquals("Bearer secret-key", fake.headers["Authorization"])
        assertTrue(fake.body.contains("\"task_id\":\"task-1\""))
        assertTrue(fake.body.contains("claim_via_connector"))
        assertTrue(fake.body.contains("supervision_panel"))
        assertFalse(fake.body.contains("secret-key"))
    }

    @Test fun apiWakeWithoutKeyDoesNotSend() {
        val fake = FakeClient()
        val r = SeatWakeDispatcher.dispatch(record(SeatWakeMethod.API), "t", "x", null, null, fake)
        assertTrue(r is WebhookTestResult.NetworkError)
        assertEquals("", fake.url)
    }

    @Test fun webhookWakeSignsAndApiUrlRules() {
        val fake = FakeClient()
        SeatWakeDispatcher.dispatch(record(SeatWakeMethod.WEBHOOK), "t", "x", "sign-secret", null, fake)
        assertTrue(fake.headers["X-WhereverCode-Signature"]!!.startsWith("sha256="))
        assertFalse(fake.body.contains("sign-secret"))
        assertTrue(SeatWakeDispatcher.isAllowedApiUrl("https://a.example/wake"))
        assertTrue(SeatWakeDispatcher.isAllowedApiUrl("http://127.0.0.1:8080/wake"))
        assertTrue(SeatWakeDispatcher.isAllowedApiUrl("http://localhost:8080/wake"))
        assertFalse(SeatWakeDispatcher.isAllowedApiUrl("http://a.example/wake"))
        assertFalse(SeatWakeDispatcher.isAllowedApiUrl("http://localhost.attacker.example/wake"))
        assertFalse(SeatWakeDispatcher.isAllowedApiUrl("http://127.0.0.1.attacker.example/wake"))
        assertFalse(SeatWakeDispatcher.isAllowedApiUrl("http://localhost.evil/wake"))
        assertFalse(SeatWakeDispatcher.isAllowedApiUrl("https:///wake"))
        assertFalse(SeatWakeDispatcher.isAllowedApiUrl("https://user@a.example/wake"))
        assertFalse(SeatWakeDispatcher.isAllowedApiUrl("http://user@localhost:8080/wake"))
    }

    @Test fun assignedOkGateWakesOnceAndFailureWakesZero() {
        val fake = FakeClient()
        val failed = SeatWakeDispatcher.dispatchIfAssigned(false, record(SeatWakeMethod.API), "t", "x", null, "k", fake)
        assertEquals(null, failed)
        assertEquals(0, fake.calls)
        val ok = SeatWakeDispatcher.dispatchIfAssigned(true, record(SeatWakeMethod.API), "t", "x", null, "k", fake)
        assertTrue(ok is WebhookTestResult.Ok)
        assertEquals(1, fake.calls)
    }

    @Test fun apiRecordValidationRequiresUrlAndKeyRef() {
        val bad = record(SeatWakeMethod.API).copy(wakeApiUrl = "http://a.example", wakeApiKeyRef = null)
        val errors = bad.validate()
        assertTrue(errors.any { it.contains("API 唤醒地址") })
        assertTrue(errors.any { it.contains("API key") })
        assertTrue(record(SeatWakeMethod.API).validate().isEmpty())
        assertTrue(record(SeatWakeMethod.WEBHOOK).validate().isEmpty())
    }
}

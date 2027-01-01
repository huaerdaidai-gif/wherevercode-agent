package wherevercode.agent.rustcore

import com.wherevercode.bindings.GatewayParsedNode
import com.wherevercode.bindings.GatewayParseError
import com.wherevercode.bindings.GatewayRouteDecision
import com.wherevercode.bindings.GatewayRuleImport
import com.wherevercode.bindings.GatewaySelectionDecision
import com.wherevercode.bindings.GatewaySelectionNode
import com.wherevercode.bindings.GatewaySubscriptionParse
import com.wherevercode.bindings.GatewayTlsProbePlan
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import wherevercode.agent.core.gateway.GatewayNodeLatency
import wherevercode.agent.core.gateway.GatewayNodeSelector
import wherevercode.agent.core.gateway.GatewaySubscriptionParser

class RustGatewaySubscriptionTest {
    private fun fake(parse: GatewaySubscriptionParse? = null,
                     selection: GatewaySelectionDecision? = null) = object : RustGatewayWholeJudge {
        override fun parseSubscription(input: String) = parse
        override fun judgeSelection(nodes: List<GatewaySelectionNode>, manualId: String?, currentId: String?, failedCurrent: Boolean) = selection
        override fun judgeRoute(host: String, settings: wherevercode.agent.core.gateway.GatewayRuleSettings) = GatewayRouteDecision("NODE", "final:NODE")
        override fun parseRuleImport(input: String) = GatewayRuleImport(emptyList(), emptyList())
        override fun tlsProbePlan(server: String, sni: String, tlsVerify: Boolean) = GatewayTlsProbePlan(null, "HTTPS", server)
        override fun isPublicAddress(ip: String) = ip == "8.8.8.8"
    }
    @Test fun rustParseMapsAndBadSubscriptionErrors() {
        RustGatewaySubscription.judgeOverride = fake(GatewaySubscriptionParse(
            listOf(GatewayParsedNode("JP", "ANYTLS", "a.example.com", 443u, "a.example.com", "pw", "", "", "", "", true)),
            listOf(GatewayParseError(2u, "bad"))))
        try {
            val r = GatewaySubscriptionParser.parse("ignored-by-fake")
            assertEquals(1, r.nodes.size); assertEquals(1, r.errors.size)
        } finally { RustGatewaySubscription.judgeOverride = null }
    }
    @Test fun coreUnavailableFallsBackLegacyAndEmpty() {
        RustGatewaySubscription.judgeOverride = fake(null)
        try {
            assertTrue(GatewaySubscriptionParser.parse(" ").nodes.isEmpty())
            assertEquals(1, GatewaySubscriptionParser.parse("anytls://pw@a.example.com#JP").nodes.size)
        } finally { RustGatewaySubscription.judgeOverride = null }
    }
    @Test fun healthFailureSelectionAndFallback() {
        val entries = GatewaySubscriptionParser.parseLegacy(
            "anytls://pw@a.example.com#A\nanytls://pw@b.example.com#B").nodes
        RustGatewaySubscription.judgeOverride = fake(selection = GatewaySelectionDecision(
            entries[1].id, "FAILOVER", entries.map { it.id }, listOf(entries[1].id), false))
        try {
            val selector = GatewayNodeSelector(entries, manualId = entries[0].id, currentId = entries[0].id)
            val now = System.currentTimeMillis()
            val chosen = selector.applyLatencies(listOf(
                GatewayNodeLatency(entries[0].id, null, "down", now),
                GatewayNodeLatency(entries[1].id, 10, null, now)))
            assertEquals(entries[1].id, chosen?.id)
        } finally { RustGatewaySubscription.judgeOverride = null }
        assertNull(RustGatewaySubscription.parse("x"))
    }
}

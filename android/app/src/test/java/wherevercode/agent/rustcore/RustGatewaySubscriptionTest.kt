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
import wherevercode.agent.core.gateway.GatewayRuleSettings
import wherevercode.agent.core.gateway.GatewayRules
import wherevercode.agent.core.gateway.GatewaySubscriptionParser

class RustGatewaySubscriptionTest {
    private fun fake(parse: GatewaySubscriptionParse? = null,
                     selection: GatewaySelectionDecision? = null,
                     route: GatewayRouteDecision? = GatewayRouteDecision("NODE", "final:NODE"),
                     ruleImport: GatewayRuleImport? = GatewayRuleImport(emptyList(), emptyList()),
                     tls: GatewayTlsProbePlan? = null,
                     boom: Boolean = false) = object : RustGatewayWholeJudge {
        override fun parseSubscription(input: String): GatewaySubscriptionParse? {
            if (boom) throw LinkageError("core unavailable"); return parse
        }
        override fun judgeSelection(nodes: List<GatewaySelectionNode>, manualId: String?, currentId: String?, failedCurrent: Boolean): GatewaySelectionDecision? {
            if (boom) throw LinkageError("core unavailable"); return selection
        }
        override fun judgeRoute(host: String, settings: GatewayRuleSettings): GatewayRouteDecision? {
            if (boom) throw LinkageError("core unavailable"); return route
        }
        override fun parseRuleImport(input: String): GatewayRuleImport? {
            if (boom) throw LinkageError("core unavailable"); return ruleImport
        }
        override fun tlsProbePlan(server: String, sni: String, tlsVerify: Boolean): GatewayTlsProbePlan? {
            if (boom) throw LinkageError("core unavailable"); return tls
        }
        override fun isPublicAddress(ip: String): Boolean? {
            if (boom) throw LinkageError("core unavailable"); return ip == "8.8.8.8"
        }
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
    @Test fun linkageErrorAndIllegalEnumFallBackWholeBatch() {
        val uri = "anytls://pw@a.example.com#A\nanytls://pw@b.example.com#B"
        RustGatewaySubscription.judgeOverride = fake(boom = true)
        try {
            assertEquals(2, GatewaySubscriptionParser.parse(uri).nodes.size)
            assertNull(RustGatewaySubscription.route("x.example", GatewayRuleSettings()))
            assertNull(RustGatewaySubscription.tlsProbePlan("a.example.com", "a.example.com", true))
            assertNull(RustGatewaySubscription.isPublicAddress("8.8.8.8"))
        } finally { RustGatewaySubscription.judgeOverride = null }
        // Illegal node type in one Rust node: whole batch legacy, no partial swallow.
        RustGatewaySubscription.judgeOverride = fake(GatewaySubscriptionParse(listOf(
            GatewayParsedNode("A", "ANYTLS", "a.example.com", 443u, "a.example.com", "pw", "", "", "", "", true),
            GatewayParsedNode("B", "BOGUS", "b.example.com", 443u, "b.example.com", "pw", "", "", "", "", true)),
            emptyList()))
        try {
            assertEquals(GatewaySubscriptionParser.parseLegacy(uri).nodes.map { it.id },
                GatewaySubscriptionParser.parse(uri).nodes.map { it.id })
        } finally { RustGatewaySubscription.judgeOverride = null }
        // Illegal route/rule enums fall back (null), legacy import still works.
        RustGatewaySubscription.judgeOverride = fake(
            route = GatewayRouteDecision("BOGUS", "x"),
            ruleImport = GatewayRuleImport(listOf(
                com.wherevercode.bindings.GatewayCustomRule("BOGUS", "x.example", "DIRECT")), emptyList()))
        try {
            assertNull(RustGatewaySubscription.route("x.example", GatewayRuleSettings()))
            assertTrue(GatewayRules.parseImport("DOMAIN,x.example,DIRECT").rules.isNotEmpty())
        } finally { RustGatewaySubscription.judgeOverride = null }
    }
    @Test fun incompleteSelectionFallsBackAndRecordHealthPartial() {
        val entries = GatewaySubscriptionParser.parseLegacy(
            "anytls://pw@a.example.com#A\nanytls://pw@b.example.com#B").nodes
        val now = System.currentTimeMillis()
        // Incomplete rankedIds: rejected whole, legacy picks fastest B.
        RustGatewaySubscription.judgeOverride = fake(selection = GatewaySelectionDecision(
            entries[0].id, "AUTO_FASTEST", listOf(entries[0].id), listOf(entries[0].id), false))
        try {
            val s = GatewayNodeSelector(entries, currentId = entries[0].id)
            assertEquals(entries[1].id, s.applyLatencies(listOf(
                GatewayNodeLatency(entries[0].id, 100, null, now),
                GatewayNodeLatency(entries[1].id, 10, null, now)))?.id)
        } finally { RustGatewaySubscription.judgeOverride = null }
        // Partial/empty/repeat: unprobed B never increments; probed failure does.
        RustGatewaySubscription.judgeOverride = fake(null)
        try {
            val s = GatewayNodeSelector(entries, currentId = entries[0].id)
            s.applyLatencies(listOf(GatewayNodeLatency(entries[0].id, null, "down", now)))
            s.applyLatencies(emptyList())
            s.applyLatencies(listOf(GatewayNodeLatency(entries[0].id, null, "down", now)))
            assertEquals(2, s.healthFailureCounts[entries[0].id])
            assertNull(s.healthFailureCounts[entries[1].id])
        } finally { RustGatewaySubscription.judgeOverride = null }
    }
    @Test fun legacyClashDifferentialSamples() {
        // Same samples as Rust clash_boundaries: legacy keeps both nodes.
        val y = "proxies:\n  - name: JP\n    type: anytls\n    server: a.example.com\n    port: 443\n    password: pw\n"
        assertEquals(1, GatewaySubscriptionParser.parseLegacy(y).nodes.size)
        assertTrue(GatewaySubscriptionParser.parseLegacy("proxies: []").nodes.isEmpty())
        assertTrue(GatewaySubscriptionParser.parseLegacy("not a subscription").nodes.isEmpty())
    }
}

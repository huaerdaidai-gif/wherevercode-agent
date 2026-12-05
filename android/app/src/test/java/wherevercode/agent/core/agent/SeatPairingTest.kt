package wherevercode.agent.core.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 云端席（MCP）一键预设 + 扫码/粘贴配对 URI 解析与安全拦截单测（608150d2）。
 */
class SeatPairingTest {

    @Test
    fun cloudSeatPresetsBuildValidConnectorRecords() {
        assertEquals(5, CloudSeatPreset.ALL.size)
        for (preset in CloudSeatPreset.ALL) {
            val agentId = "${preset.defaultAgentIdPrefix}-1"
            val keyRef = CloudAgentCredentialStore.keyRefFor(agentId)
            val result = preset.buildRecord(agentId = agentId, keyRef = keyRef)
            assertTrue("preset ${preset.id} should build cleanly", result is CloudAgentForm.Result.Ok)
            val record = (result as CloudAgentForm.Result.Ok).record
            assertEquals(AgentKind.CLOUD, record.kind)
            assertEquals(AgentAccess.CONNECTOR, record.access)
            assertEquals(CloudAgent.ADAPTER_ID, record.adapterId)
            assertEquals(keyRef, record.authRef)
            assertTrue(record.cloudRoles.isNotEmpty())
        }
    }

    @Test
    fun handDevicePairUriRoundTripAndValidation() {
        val uri = SeatPairingParser.formatHandPairingUri(
            host = "192.168.1.50",
            port = 18743,
            displayName = "Mac Mini",
            pairCode = "482910",
            fingerprintPrefix = "a1b2c3d4",
            publicHost = "hand.example.com",
        )
        val parsed = SeatPairingParser.parse(uri)
        assertTrue(parsed is PairingParseResult.Ok)
        val payload = (parsed as PairingParseResult.Ok).payload as PairingQrPayload.HandDevicePair
        assertEquals("Mac Mini", payload.displayName)
        assertEquals("192.168.1.50", payload.host)
        assertEquals(18743, payload.port)
        assertEquals("482910", payload.pairCode)
        assertEquals("a1b2c3d4", payload.fingerprintPrefix)
        assertEquals("hand.example.com", payload.publicHost)
    }

    @Test
    fun handDevicePairRejectsInvalidCodeAndPort() {
        val badCode = SeatPairingParser.parse("wherevercode://pair?host=10.0.0.2&port=18743&code=12345")
        assertTrue(badCode is PairingParseResult.Rejected)

        val badPort = SeatPairingParser.parse("wherevercode://pair?host=10.0.0.2&port=99999&code=123456")
        assertTrue(badPort is PairingParseResult.Rejected)

        val missingHost = SeatPairingParser.parse("wherevercode://pair?port=18743&code=123456")
        assertTrue(missingHost is PairingParseResult.Rejected)
    }

    @Test
    fun cloudMcpSeatUriAndJsonParsing() {
        val uriResult = SeatPairingParser.parse(
            "wherevercode://seat?kind=cloud_mcp&name=Grok+Cloud&roles=dev,review&dispatch=true&endpoint=https%3A%2F%2Fmcp.example.com%2Fapi%2Fopen%2Fv1%2Fmcp",
        )
        assertTrue(uriResult is PairingParseResult.Ok)
        val seat = (uriResult as PairingParseResult.Ok).payload as PairingQrPayload.CloudMcpSeat
        assertEquals("Grok Cloud", seat.displayName)
        assertEquals(listOf("dev", "review"), seat.roles)
        assertTrue(seat.canDispatch)
        assertEquals("https://mcp.example.com/api/open/v1/mcp", seat.endpointUrl)

        val jsonResult = SeatPairingParser.parse(
            """{"type":"cloud_mcp","name":"Manus Seat","roles":["dev","deliver"],"dispatch":false}""",
        )
        assertTrue(jsonResult is PairingParseResult.Ok)
        val jsonSeat = (jsonResult as PairingParseResult.Ok).payload as PairingQrPayload.CloudMcpSeat
        assertEquals("Manus Seat", jsonSeat.displayName)
        assertEquals(listOf("dev", "deliver"), jsonSeat.roles)
        assertFalse(jsonSeat.canDispatch)
        assertNull(jsonSeat.endpointUrl)
    }

    @Test
    fun cloudMcpSeatRejectsHttpAndLoopbackEndpoints() {
        val httpRes = SeatPairingParser.parse(
            "wherevercode://seat?kind=cloud_mcp&name=Bad&endpoint=http://mcp.example.com/mcp",
        )
        assertTrue(httpRes is PairingParseResult.Rejected)

        val loopbackRes = SeatPairingParser.parse(
            "wherevercode://seat?kind=cloud_mcp&name=Bad&endpoint=https://127.0.0.1/mcp",
        )
        assertTrue(loopbackRes is PairingParseResult.Rejected)
    }

    @Test
    fun parserStrictlyRejectsCredentialsInUriOrJson() {
        val secretUri = SeatPairingParser.parse(
            "wherevercode://seat?kind=cloud_mcp&name=Leak&token=wco_secret_123",
        )
        assertTrue(secretUri is PairingParseResult.Rejected)

        val secretJson = SeatPairingParser.parse(
            """{"type":"hand_pair","host":"10.0.0.2","password":"oops"}""",
        )
        assertTrue(secretJson is PairingParseResult.Rejected)
    }
}

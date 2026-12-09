package wherevercode.agent.core.transport

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class HandPairingPayloadTest {

    private val fp = "a1b2c3d4".repeat(8)

    @Test
    fun parse_validDeepLink_extractsAllFields() {
        val raw = "wherevercode://pair-hand?h=192.168.1.50&p=18743&fp=${fp.uppercase()}&c=654321&n=Mac%20Studio&d=dev-mac-1&ph=203.0.113.9"
        val parsed = HandPairingPayload.parse(raw)
        assertNotNull(parsed)
        assertEquals("192.168.1.50", parsed!!.host)
        assertEquals(18743, parsed.port)
        assertEquals(fp, parsed.fingerprintSha256)
        assertEquals("654321", parsed.code)
        assertEquals("Mac Studio", parsed.displayName)
        assertEquals("dev-mac-1", parsed.deviceId)
        assertEquals("203.0.113.9", parsed.publicHost)
    }

    @Test
    fun parse_defaultPortWhenOmitted() {
        val raw = "wherevercode://pair-hand?h=100.64.0.2&fp=$fp&c=123456"
        val parsed = HandPairingPayload.parse(raw)
        assertNotNull(parsed)
        assertEquals(DirectTransport.HAND_PORT, parsed!!.port)
        assertEquals("", parsed.displayName)
        assertEquals("", parsed.deviceId)
    }

    @Test
    fun parse_jsonFormat_parses() {
        val json = """
            {
              "type": "wherevercode_hand_pair",
              "host": "10.0.0.8",
              "port": 18744,
              "fingerprint": "$fp",
              "code": "001122",
              "name": "Dev Box",
              "device_id": "dev-box-1"
            }
        """.trimIndent()
        val parsed = HandPairingPayload.parse(json)
        assertNotNull(parsed)
        assertEquals("10.0.0.8", parsed!!.host)
        assertEquals(18744, parsed.port)
        assertEquals("001122", parsed.code)
        assertEquals("Dev Box", parsed.displayName)
        assertEquals("dev-box-1", parsed.deviceId)
    }

    @Test
    fun parse_rejectsInvalidInputsAndPlatformLinks() {
        // Platform pairing link must not be treated as Hand link
        assertNull(HandPairingPayload.parse("wherevercode://pair?u=aHR0cHM6Ly9leGFtcGxlLmNvbQ&c=v5pair_abc"))
        // Bad fingerprint
        assertNull(HandPairingPayload.parse("wherevercode://pair-hand?h=192.168.1.2&fp=1234&c=123456"))
        // Bad code (not 6 digits)
        assertNull(HandPairingPayload.parse("wherevercode://pair-hand?h=192.168.1.2&fp=$fp&c=12345"))
        assertNull(HandPairingPayload.parse("wherevercode://pair-hand?h=192.168.1.2&fp=$fp&c=abcdef"))
        // Bad port
        assertNull(HandPairingPayload.parse("wherevercode://pair-hand?h=192.168.1.2&p=99999&fp=$fp&c=123456"))
        // Missing host
        assertNull(HandPairingPayload.parse("wherevercode://pair-hand?fp=$fp&c=123456"))
        // Disallowed agy device name
        assertNull(HandPairingPayload.parse("wherevercode://pair-hand?h=192.168.1.2&fp=$fp&c=123456&n=agy"))
        // Blank input
        assertNull(HandPairingPayload.parse("   "))
    }
}

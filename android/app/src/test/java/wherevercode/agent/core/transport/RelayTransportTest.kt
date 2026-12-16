package wherevercode.agent.core.transport

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import wherevercode.agent.core.hand.RelayClient

class RelayTransportTest {
    @Test fun `frame cap is exactly 4 MiB`() {
        assertEquals(4_194_304, RelayTransport.MAX_FRAME)
    }
    @Test fun `frame exactly at cap accepted send and receive`() {
        // Length field (kind + body) == 4_194_304 exactly: accepted.
        // One byte more (4_194_305) is rejected by the oversize tests.
        val body = ByteArray(RelayTransport.MAX_FRAME - 1) { (it % 251).toByte() }
        val out = ByteArrayOutputStream()
        RelayTransport.writeRelayFrame(out, 3, body)
        assertEquals(RelayTransport.MAX_FRAME + 4, out.size())
        val f = RelayTransport.readRelayFrame(ByteArrayInputStream(out.toByteArray()))
        assertEquals(3, f.first)
        assertArrayEquals(body, f.second)
    }
    @Test fun `frame round trip`() {
        val out = ByteArrayOutputStream()
        RelayTransport.writeRelayFrame(out, 3, "hello".toByteArray())
        val f = RelayTransport.readRelayFrame(ByteArrayInputStream(out.toByteArray()))
        assertEquals(3, f.first)
        assertArrayEquals("hello".toByteArray(), f.second)
    }
    @Test fun `decodeLength boundary exactly cap and cap plus one`() {
        fun header(len: Int) = byteArrayOf(
            (len ushr 24).toByte(), (len ushr 16).toByte(),
            (len ushr 8).toByte(), len.toByte())
        assertEquals(4_194_304, RelayClient.decodeLength(header(4_194_304)))
        try {
            RelayClient.decodeLength(header(4_194_305))
            fail("should reject")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains("bad frame length"))
        }
    }
    @Test fun `oversize send rejected`() {
        try {
            RelayTransport.writeRelayFrame(ByteArrayOutputStream(), 3,
                ByteArray(RelayTransport.MAX_FRAME))
            fail("should reject")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains("超限"))
        }
    }
    @Test fun `oversize receive rejected`() {
        val len = RelayTransport.MAX_FRAME + 1
        val header = byteArrayOf((len ushr 24).toByte(), (len ushr 16).toByte(),
            (len ushr 8).toByte(), len.toByte())
        try {
            RelayTransport.readRelayFrame(ByteArrayInputStream(header))
            fail("should reject")
        } catch (e: Exception) {
            assertTrue(e.message!!.contains("异常"))
        }
    }
    @Test fun `proof binds identity`() {
        val nonce = ByteArray(32) { it.toByte() }
        val a = RelayTransport.proofFor("secret", nonce, "control", "phone", "localhost")
        val b = RelayTransport.proofFor("secret", nonce, "control", "phone", "other")
        assertEquals(64, a.length)
        assertTrue(a != b)
    }
    @Test fun `auth exception is io`() {
        assertTrue(RelayTransport.RelayAuthException("x") is java.io.IOException)
    }
}

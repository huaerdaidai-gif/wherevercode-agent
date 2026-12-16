package wherevercode.agent.core.hand

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class RelayClientTest {

    @Test
    fun `frame encode decode round-trip`() {
        val body = "hello relay".toByteArray(Charsets.UTF_8)
        val encoded = RelayClient.encodeFrame(RelayClient.KIND_DATA, body)
        assertEquals(4 + 1 + body.size, encoded.size)
        val frame = RelayClient.decodeFrame(encoded)
        assertEquals(RelayClient.KIND_DATA, frame.kind)
        assertArrayEquals(body, frame.body)
    }

    @Test
    fun `illegal kind and oversized register are rejected`() {
        assertThrows(IllegalArgumentException::class.java) {
            RelayClient.encodeFrame(99, ByteArray(0))
        }
        assertThrows(IllegalArgumentException::class.java) {
            RelayClient.encodeFrame(RelayClient.KIND_REGISTER, ByteArray(4097))
        }
        assertThrows(IllegalArgumentException::class.java) {
            RelayClient.decodeLength(byteArrayOf(0, 0, 0, 0))
        }
    }

    @Test
    fun `frame reader handles split and coalesced chunks`() {
        val first = RelayClient.encodeFrame(RelayClient.KIND_PING, ByteArray(0))
        val second = RelayClient.encodeFrame(RelayClient.KIND_DATA, byteArrayOf(1, 2, 3))
        val reader = RelayClient.FrameReader()
        assertTrue(reader.feed(first.copyOfRange(0, 3)).isEmpty())
        val frames = reader.feed(first.copyOfRange(3, first.size) + second)
        assertEquals(2, frames.size)
        assertEquals(RelayClient.KIND_PING, frames[0].kind)
        assertEquals(RelayClient.KIND_DATA, frames[1].kind)
        assertArrayEquals(byteArrayOf(1, 2, 3), frames[1].body)
        assertEquals(0, reader.pendingBytes())
    }

    @Test
    fun `proof verifies and rejects wrong target`() {
        val secret = ByteArray(32) { it.toByte() }
        val nonce = ByteArray(32) { (it * 7).toByte() }
        val proof = RelayClient.proof(secret, nonce, "control", "device-a", "device-b")
        assertEquals(64, proof.length)
        assertTrue(RelayClient.verifyProof(secret, nonce, "control", "device-a", "device-b", proof))
        assertFalse(RelayClient.verifyProof(secret, nonce, "control", "device-a", "device-c", proof))
    }

    @Test
    fun `heartbeat timeout and backoff sequence`() {
        assertFalse(RelayClient.heartbeatTimedOut(1000, 1074))
        assertTrue(RelayClient.heartbeatTimedOut(1000, 1075))
        val backoff = RelayClient.Backoff()
        val delays = (1..8).map { backoff.nextDelaySeconds() }
        assertEquals(listOf(1L, 2L, 4L, 8L, 16L, 30L, 30L, 30L), delays)
        backoff.reset()
        assertEquals(1L, backoff.nextDelaySeconds())
    }
}

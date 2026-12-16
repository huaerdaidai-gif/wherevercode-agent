package wherevercode.agent.core.hand

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import wherevercode.agent.core.security.DeviceKeys

class SealedCodecTest {

    private val control = DeviceKeys.generateKeyPair()
    private val hand = DeviceKeys.generateKeyPair()
    private val sessionKey = DeviceKeys.deriveSessionKey(control.privateKey, hand.publicKey)
    private val sessionId = SealedCodec.sessionIdFor(control.publicKey, hand.publicKey)

    private fun controlCodec(
        maxBytes: Long = SealedCodec.DEFAULT_MAX_BYTES,
        maxCalls: Long = SealedCodec.DEFAULT_MAX_CALLS,
    ) = SealedCodec(
        sessionKey, sessionId, "control-1", "control-1", "c2h", "h2c", maxBytes, maxCalls,
    )

    private fun handCodec() = SealedCodec(sessionKey, sessionId, "control-1", "control-1", "h2c", "c2h")

    @Test
    fun `session id is symmetric`() {
        assertArrayEquals(sessionId, SealedCodec.sessionIdFor(hand.publicKey, control.publicKey))
        assertEquals(8, sessionId.size)
    }

    @Test
    fun `v2 frame round-trip both directions`() {
        val c = controlCodec()
        val h = handCodec()
        val request = c.seal("request".toByteArray(Charsets.UTF_8), seq = 1)
        // 无帧头：nonce(12) + ct + tag(16)，与服务端 seal_v2 同字节口径。
        assertEquals(12 + "request".length + 16, request.size)
        val openedRequest = h.open(request, 1)
        assertEquals(1L, openedRequest.seq)
        assertArrayEquals("request".toByteArray(Charsets.UTF_8), openedRequest.plaintext)

        val reply = h.seal("reply".toByteArray(Charsets.UTF_8), seq = 2)
        val openedReply = c.open(reply, 2)
        assertEquals(2L, openedReply.seq)
        assertArrayEquals("reply".toByteArray(Charsets.UTF_8), openedReply.plaintext)
    }

    @Test
    fun `wrong expected seq fails authentication`() {
        val c = controlCodec()
        val h = handCodec()
        val frame = c.seal("request".toByteArray(Charsets.UTF_8), seq = 1)
        assertThrows(IllegalArgumentException::class.java) { h.open(frame, 2) }
        val tampered = frame.copyOf()
        tampered[12] = (tampered[12].toInt() xor 0x01).toByte()
        assertThrows(IllegalArgumentException::class.java) { h.open(tampered, 1) }
    }

    @Test
    fun `v1 frame is rejected without fallback`() {
        val h = handCodec()
        val v1 = DeviceKeys.seal(sessionKey, "legacy".toByteArray(Charsets.UTF_8))
        assertThrows(IllegalArgumentException::class.java) { h.open(v1, 1) }
    }

    @Test
    fun `replay duplicate and rollback are rejected, window allows reorder`() {
        val c = controlCodec()
        val h = handCodec()
        val f1 = c.seal("one".toByteArray(Charsets.UTF_8), seq = 1)
        val f2 = c.seal("two".toByteArray(Charsets.UTF_8), seq = 2)
        val f3 = c.seal("three".toByteArray(Charsets.UTF_8), seq = 3)
        h.open(f2, 2)
        h.open(f1, 1)
        assertThrows(IllegalArgumentException::class.java) { h.open(f1, 1) }
        h.open(f3, 3)
        assertThrows(IllegalArgumentException::class.java) { h.open(f2, 2) }
    }

    @Test
    fun `seq jump over 1024 is rejected`() {
        val c = controlCodec()
        val h = handCodec()
        h.open(c.seal("one".toByteArray(Charsets.UTF_8), seq = 1), 1)
        assertThrows(IllegalArgumentException::class.java) {
            h.open(c.seal("far".toByteArray(Charsets.UTF_8), seq = 2000), 2000)
        }
    }

    @Test
    fun `gcm quota fails closed`() {
        val c = controlCodec(maxBytes = 4, maxCalls = 10)
        c.seal("1234".toByteArray(Charsets.UTF_8), seq = 1)
        assertThrows(IllegalStateException::class.java) {
            c.seal("x".toByteArray(Charsets.UTF_8), seq = 2)
        }
    }
}

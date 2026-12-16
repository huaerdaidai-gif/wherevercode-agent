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
    private val transcript = SealedCodec.transcript(
        "hand-1", "control-1", hand.publicKey, control.publicKey,
        sessionId, 1, "hand", ByteArray(32) { 7 },
    )

    private fun controlCodec(
        maxBytes: Long = SealedCodec.DEFAULT_MAX_BYTES,
        maxCalls: Long = SealedCodec.DEFAULT_MAX_CALLS,
    ) = SealedCodec(
        sessionKey, sessionId, transcript, "control-1", "hand-1", "c2h", "h2c", maxBytes, maxCalls,
    )

    private fun handCodec() = SealedCodec(sessionKey, sessionId, transcript, "hand-1", "control-1", "h2c", "c2h")

    @Test
    fun `session id is symmetric`() {
        assertArrayEquals(sessionId, SealedCodec.sessionIdFor(hand.publicKey, control.publicKey))
        assertEquals(16, sessionId.size)
    }

    @Test
    fun `v2 frame round-trip both directions`() {
        val c = controlCodec()
        val h = handCodec()
        val request = c.seal("request".toByteArray(Charsets.UTF_8), seq = 1)
        // 9B 帧头 [version=2][seq BE] + nonce(12) + ct + tag(16)。
        assertEquals(2, request[0].toInt())
        assertEquals(9 + 12 + "request".length + 16, request.size)
        val openedRequest = h.open(request)
        assertEquals(1L, openedRequest.seq)
        assertArrayEquals("request".toByteArray(Charsets.UTF_8), openedRequest.plaintext)

        val reply = h.seal("reply".toByteArray(Charsets.UTF_8), seq = 2)
        val openedReply = c.open(reply)
        assertEquals(2L, openedReply.seq)
        assertArrayEquals("reply".toByteArray(Charsets.UTF_8), openedReply.plaintext)
    }

    @Test
    fun `tampered header seq fails authentication`() {
        val c = controlCodec()
        val h = handCodec()
        val frame = c.seal("request".toByteArray(Charsets.UTF_8), seq = 1)
        val tampered = frame.copyOf()
        tampered[8] = (tampered[8].toInt() xor 0x01).toByte()
        assertThrows(IllegalArgumentException::class.java) { h.open(tampered) }
    }

    @Test
    fun `v1 frame is rejected without fallback`() {
        val h = handCodec()
        val v1 = DeviceKeys.seal(sessionKey, "legacy".toByteArray(Charsets.UTF_8))
        assertThrows(IllegalArgumentException::class.java) { h.open(v1) }
    }

    @Test
    fun `replay duplicate rollback and reorder are rejected`() {
        val c = controlCodec()
        val h = handCodec()
        val f1 = c.seal("one".toByteArray(Charsets.UTF_8), seq = 1)
        val f2 = c.seal("two".toByteArray(Charsets.UTF_8), seq = 2)
        val f3 = c.seal("three".toByteArray(Charsets.UTF_8), seq = 3)
        h.open(f2)
        assertThrows(IllegalArgumentException::class.java) { h.open(f1) }
        assertThrows(IllegalArgumentException::class.java) { h.open(f2) }
        h.open(f3)
        assertThrows(IllegalArgumentException::class.java) { h.open(f2) }
    }

    @Test
    fun `seq jump over 1024 is rejected`() {
        val c = controlCodec()
        val h = handCodec()
        h.open(c.seal("one".toByteArray(Charsets.UTF_8), seq = 1))
        assertThrows(IllegalArgumentException::class.java) {
            h.open(c.seal("far".toByteArray(Charsets.UTF_8), seq = 2000))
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

package wherevercode.agent.core.hand

import java.security.MessageDigest
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * RelayClient: relay frame codec, HMAC proof and heartbeat policy.
 * Owner muse1. Spec: docs/native-hand/SPEC.md (frame & relay section).
 *
 * Frame = 4-byte big-endian length (including the kind byte) + kind + body.
 * Length must be in 1..MAX_FRAME; REGISTER bodies are capped at 4096 bytes.
 * An illegal length is a protocol error: the caller must disconnect.
 */
object RelayClient {
    const val MAX_FRAME = 4 * 1024 * 1024
    const val MAX_REGISTER_BODY = 4096

    const val KIND_REGISTER = 1
    const val KIND_REGISTERED = 2
    const val KIND_DATA = 3
    const val KIND_PING = 4
    const val KIND_PONG = 5
    const val KIND_ERROR = 6
    const val KIND_CHALLENGE = 7
    const val KIND_PROOF = 8

    /**
     * Session id prefix the relay tags onto DATA bodies toward Hand
     * (and Hand must echo on replies). Must match SESSION_ID_BYTES
     * in server/relay_server.py — it is 8, not the 16-byte sealed
     * session id. Slicing 16 here ate the first 8 payload bytes and
     * silently killed every relay session (314 real-device).
     */
    const val SESSION_ID_BYTES = 8

    const val HEARTBEAT_INTERVAL_SECONDS = 25L
    const val HEARTBEAT_TIMEOUT_SECONDS = 75L

    data class Frame(val kind: Int, val body: ByteArray) {
        override fun equals(other: Any?): Boolean =
            other is Frame && kind == other.kind && body.contentEquals(other.body)

        override fun hashCode(): Int = 31 * kind + body.contentHashCode()
    }

    fun encodeFrame(kind: Int, body: ByteArray): ByteArray {
        require(kind in KIND_REGISTER..KIND_PROOF) { "bad frame kind" }
        if (kind == KIND_REGISTER) {
            require(body.size <= MAX_REGISTER_BODY) { "register frame too large（超限）" }
        }
        val len = 1 + body.size
        require(len <= MAX_FRAME) { "frame too large（超限）" }
        val out = ByteArray(4 + len)
        out[0] = (len ushr 24).toByte()
        out[1] = (len ushr 16).toByte()
        out[2] = (len ushr 8).toByte()
        out[3] = len.toByte()
        out[4] = kind.toByte()
        body.copyInto(out, 5)
        return out
    }

    fun decodeLength(header: ByteArray): Int {
        require(header.size == 4) { "bad header" }
        val len = ((header[0].toInt() and 0xff) shl 24) or
            ((header[1].toInt() and 0xff) shl 16) or
            ((header[2].toInt() and 0xff) shl 8) or
            (header[3].toInt() and 0xff)
        require(len in 1..MAX_FRAME) { "bad frame length" }
        return len
    }

    /** Decode exactly one complete frame; trailing bytes are an error. */
    fun decodeFrame(bytes: ByteArray): Frame {
        require(bytes.size >= 5) { "frame too short" }
        val len = decodeLength(bytes.copyOfRange(0, 4))
        require(bytes.size == 4 + len) { "frame length mismatch" }
        val kind = bytes[4].toInt() and 0xff
        require(kind in KIND_REGISTER..KIND_PROOF) { "bad frame kind" }
        return Frame(kind, bytes.copyOfRange(5, bytes.size))
    }

    /**
     * Incremental frame reader for stream transports. Feed arbitrary chunks;
     * complete frames are returned in order. Illegal length/kind throws
     * IllegalArgumentException and the connection must be dropped.
     */
    class FrameReader {
        private var buffer = ByteArray(0)

        fun feed(chunk: ByteArray): List<Frame> {
            if (chunk.isNotEmpty()) buffer += chunk
            val frames = mutableListOf<Frame>()
            while (buffer.size >= 4) {
                val len = decodeLength(buffer.copyOfRange(0, 4))
                if (buffer.size < 4 + len) break
                frames += decodeFrame(buffer.copyOfRange(0, 4 + len))
                buffer = buffer.copyOfRange(4 + len, buffer.size)
            }
            return frames
        }

        /** Bytes buffered for an incomplete frame (0 when frame-aligned). */
        fun pendingBytes(): Int = buffer.size
    }

    /**
     * Registration proof: hex(HMAC-SHA256(secret, nonce|role|device|target)).
     * The nonce is 32 random bytes, single-connection, single-use; the
     * caller owns nonce generation and must never reuse one.
     */
    fun proof(secret: ByteArray, nonce: ByteArray, role: String, device: String, target: String): String {
        require(nonce.size == 32) { "bad nonce" }
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(secret, "HmacSHA256"))
        mac.update(nonce)
        mac.update("|$role|$device|$target".toByteArray(Charsets.UTF_8))
        return mac.doFinal().joinToString("") { "%02x".format(it) }
    }

    /** Constant-time proof verification. */
    fun verifyProof(
        secret: ByteArray,
        nonce: ByteArray,
        role: String,
        device: String,
        target: String,
        presentedHex: String,
    ): Boolean {
        val expected = proof(secret, nonce, role, device, target)
        return MessageDigest.isEqual(
            expected.toByteArray(Charsets.UTF_8),
            presentedHex.lowercase().toByteArray(Charsets.UTF_8),
        )
    }

    /** True when no PONG has arrived within the heartbeat timeout. */
    fun heartbeatTimedOut(lastPongEpochSeconds: Long, nowEpochSeconds: Long): Boolean =
        nowEpochSeconds - lastPongEpochSeconds >= HEARTBEAT_TIMEOUT_SECONDS

    /**
     * Reconnect backoff: 1/2/4/8/16/30 seconds, capped at 30.
     * Call [reset] after a successful registration.
     */
    class Backoff {
        private var step = 0

        fun nextDelaySeconds(): Long {
            val delays = longArrayOf(1, 2, 4, 8, 16, 30)
            val delay = delays[minOf(step, delays.size - 1)]
            if (step < delays.size - 1) step++
            return delay
        }

        fun reset() {
            step = 0
        }
    }
}

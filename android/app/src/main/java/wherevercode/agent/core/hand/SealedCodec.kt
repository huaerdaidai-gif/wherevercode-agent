package wherevercode.agent.core.hand

import java.security.MessageDigest
import wherevercode.agent.core.security.DeviceKeys

/**
 * SealedCodec: v2 sealed frames for the Hand channel. Owner muse1.
 * Spec: docs/native-hand/SPEC.md (sealing & keys section).
 *
 * Wire format: [version=2][seq: 8-byte big-endian][nonce+AES-256-GCM ct+tag].
 * The seq travels in cleartext in the header because the receiver cannot
 * know it before opening the frame; it is bound into the GCM AAD together
 * with session id, sender device id, direction and version, so tampering
 * with the header fails authentication. There is no v1 fallback: a frame
 * whose version byte is not 2 is rejected outright.
 *
 * Direction keys and AAD come from [DeviceKeys.sealV2]/[DeviceKeys.openV2]
 * (c2h = control -> hand, h2c = hand -> control). AAD device id is always
 * the *sender's* device id.
 *
 * Session id: both sides derive it deterministically from the two public
 * keys (see [sessionIdFor]) so no extra negotiation round is needed; the
 * server side must compute the identical value from the hello public key
 * and its own public key.
 *
 * Replay: per channel, inbound seqs are checked and advanced atomically
 * under one lock before the plaintext is handed to the caller. Maximum
 * forward jump 1024, out-of-order window 64, duplicates and rollbacks
 * are rejected.
 *
 * GCM quota: outbound plaintext bytes/calls are reserved atomically
 * before encryption, per channel (i.e. per direction key); exceeding the
 * quota fails closed and the session key must be rotated.
 */
class SealedCodec(
    private val sessionKey: ByteArray,
    private val sessionId: ByteArray,
    private val outboundDeviceId: String,
    private val inboundDeviceId: String,
    private val outboundDirection: String,
    private val inboundDirection: String,
    private val maxOutboundBytes: Long = DEFAULT_MAX_BYTES,
    private val maxOutboundCalls: Long = DEFAULT_MAX_CALLS,
) {
    private val lock = Any()
    private var outboundBytes = 0L
    private var outboundCalls = 0L
    private var highestInboundSeq = 0L
    private var inboundWindowBits = 0L

    /** Replay/window rejection: frame is authentic but its seq is not new. */
    class ReplayException(message: String) : IllegalArgumentException(message)

    data class Opened(val seq: Long, val plaintext: ByteArray) {
        override fun equals(other: Any?): Boolean =
            other is Opened && seq == other.seq && plaintext.contentEquals(other.plaintext)

        override fun hashCode(): Int = 31 * seq.hashCode() + plaintext.contentHashCode()
    }

    init {
        require(sessionKey.size == 32) { "bad session key" }
        require(sessionId.size == SESSION_ID_BYTES) { "bad session id" }
        require(outboundDirection == "c2h" || outboundDirection == "h2c") { "bad direction" }
        require(inboundDirection == "c2h" || inboundDirection == "h2c") { "bad direction" }
        require(outboundDirection != inboundDirection) { "directions must differ" }
    }

    /** Seal one outbound frame. [seq] is the envelope seq, must be >= 1. */
    fun seal(plaintext: ByteArray, seq: Long): ByteArray {
        require(seq >= 1) { "bad seq" }
        synchronized(lock) {
            check(outboundCalls + 1 <= maxOutboundCalls) { "gcm quota exceeded, rotate key" }
            check(outboundBytes + plaintext.size <= maxOutboundBytes) {
                "gcm quota exceeded, rotate key"
            }
            outboundCalls += 1
            outboundBytes += plaintext.size
        }
        val aad = DeviceKeys.buildAad(sessionId, outboundDeviceId, outboundDirection, VERSION, seq)
        val sealed = DeviceKeys.sealV2(sessionKey, plaintext, aad, outboundDirection)
        val out = ByteArray(HEADER_BYTES + sealed.size)
        out[0] = VERSION.toByte()
        for (i in 0 until 8) {
            out[1 + i] = (seq ushr (56 - 8 * i)).toByte()
        }
        sealed.copyInto(out, HEADER_BYTES)
        return out
    }

    /**
     * Open one inbound frame. Authentication failure, wrong version and
     * replay all throw IllegalArgumentException; the caller must treat
     * the frame as rejected and must not fall back to v1 opening.
     */
    fun open(frame: ByteArray): Opened {
        require(frame.size > HEADER_BYTES) { "sealed frame too short" }
        require(frame[0].toInt() == VERSION) { "unsupported seal version" }
        var seq = 0L
        for (i in 0 until 8) {
            seq = (seq shl 8) or (frame[1 + i].toLong() and 0xFF)
        }
        require(seq >= 1) { "bad seq" }
        val aad = DeviceKeys.buildAad(sessionId, inboundDeviceId, inboundDirection, VERSION, seq)
        val plaintext = try {
            DeviceKeys.openV2(
                sessionKey,
                frame.copyOfRange(HEADER_BYTES, frame.size),
                aad,
                inboundDirection,
            )
        } catch (e: Exception) {
            throw IllegalArgumentException("sealed frame authentication failed", e)
        }
        synchronized(lock) {
            checkAndAdvanceInbound(seq)
        }
        return Opened(seq, plaintext)
    }

    private fun checkAndAdvanceInbound(seq: Long) {
        if (seq > highestInboundSeq) {
            val jump = seq - highestInboundSeq
            if (jump > MAX_SEQ_JUMP) throw ReplayException("seq jump too large")
            inboundWindowBits = if (jump >= WINDOW_BITS) {
                1L
            } else {
                (inboundWindowBits shl jump.toInt()) or 1L
            }
            highestInboundSeq = seq
            return
        }
        val diff = highestInboundSeq - seq
        if (diff >= WINDOW_BITS) throw ReplayException("seq outside replay window")
        val bit = 1L shl diff.toInt()
        if (inboundWindowBits and bit != 0L) throw ReplayException("replayed seq")
        inboundWindowBits = inboundWindowBits or bit
    }

    companion object {
        const val VERSION = 2
        const val SESSION_ID_BYTES = 8
        const val HEADER_BYTES = 9
        const val MAX_SEQ_JUMP = 1024L
        const val WINDOW_BITS = 64L
        const val DEFAULT_MAX_BYTES = 1L shl 36
        const val DEFAULT_MAX_CALLS = 1L shl 32

        /**
         * Deterministic 8-byte session id: first 8 bytes of
         * SHA-256 over the two public keys sorted bytewise. Both sides
         * compute the same value from the same key pair.
         */
        fun sessionIdFor(publicKeyA: ByteArray, publicKeyB: ByteArray): ByteArray {
            require(publicKeyA.size == 32 && publicKeyB.size == 32) { "bad public key" }
            val (first, second) = if (compareBytes(publicKeyA, publicKeyB) <= 0) {
                publicKeyA to publicKeyB
            } else {
                publicKeyB to publicKeyA
            }
            return MessageDigest.getInstance("SHA-256")
                .digest(first + second)
                .copyOfRange(0, SESSION_ID_BYTES)
        }

        private fun compareBytes(a: ByteArray, b: ByteArray): Int {
            for (i in a.indices) {
                val diff = (a[i].toInt() and 0xFF) - (b[i].toInt() and 0xFF)
                if (diff != 0) return diff
            }
            return 0
        }
    }
}

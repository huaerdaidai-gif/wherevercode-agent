package wherevercode.agent.core.hand

import java.security.MessageDigest
import wherevercode.agent.core.security.DeviceKeys

/**
 * SealedCodec: v2 sealed frames for the Hand channel. Owner muse1.
 * Spec: docs/native-hand/SPEC.md, corrected seal v2 section
 * (2026-12-16, the single agreed convention).
 *
 * Wire format: [version=2][seq: 8-byte big-endian][12-byte nonce]
 * [AES-256-GCM ct+tag]. Version and seq are bound into the GCM AAD
 * together with session id, sender device id and direction, so
 * tampering with the header fails authentication. There is no v1
 * fallback: a frame whose version byte is not 2 is rejected outright.
 *
 * AAD device id is always the *sender's* device id (c2h = app,
 * h2c = hand). Keys: connection key = HKDF(session key,
 * salt=SHA256(session_id | transcript), info=.../v2); direction keys
 * derive from the connection key, so every connection (new server
 * session + transcript) gets fresh direction keys.
 *
 * Session id: 16 random bytes issued by the server in the hello reply
 * (session_id_b64). [sessionIdFor] remains only as the legacy
 * derivation for transports without hello negotiation.
 *
 * Replay: per channel, inbound seqs are checked and advanced atomically
 * under one lock before the plaintext is handed to the caller. Maximum
 * forward jump 1024, out-of-order window 64, duplicates and rollbacks
 * are rejected.
 *
 * GCM quota: outbound plaintext bytes/calls are reserved atomically
 * before encryption, per channel (i.e. per direction key); exceeding
 * the quota fails closed and the session key must be rotated.
 */
class SealedCodec(
    sessionKey: ByteArray,
    private val sessionId: ByteArray,
    transcript: ByteArray,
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

    private val outboundKey: ByteArray
    private val inboundKey: ByteArray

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
        require(transcript.isNotEmpty()) { "bad transcript" }
        require(outboundDirection == "c2h" || outboundDirection == "h2c") { "bad direction" }
        require(inboundDirection == "c2h" || inboundDirection == "h2c") { "bad direction" }
        require(outboundDirection != inboundDirection) { "directions must differ" }
        val connectionKey = DeviceKeys.deriveConnectionKey(sessionKey, sessionId, transcript)
        outboundKey = DeviceKeys.deriveHandDirectionKey(connectionKey, outboundDirection)
        inboundKey = DeviceKeys.deriveHandDirectionKey(connectionKey, inboundDirection)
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
        val sealed = DeviceKeys.sealWithDirectionKey(outboundKey, plaintext, aad)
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
            DeviceKeys.openWithDirectionKey(
                inboundKey,
                frame.copyOfRange(HEADER_BYTES, frame.size),
                aad,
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
        const val SESSION_ID_BYTES = 16
        const val HEADER_BYTES = 9
        const val MAX_SEQ_JUMP = 1024L
        const val WINDOW_BITS = 64L
        const val DEFAULT_MAX_BYTES = 1L shl 36
        const val DEFAULT_MAX_CALLS = 1L shl 32

        /**
         * Hello transcript bytes, identical to the server
         * build_transcript: length-prefixed (2-byte BE) parts
         * handDeviceId, clientDeviceId, sha256(handPub),
         * sha256(clientPub), sessionId, version, role, challenge.
         */
        fun transcript(
            handDeviceId: String,
            clientDeviceId: String,
            handPublicKey: ByteArray,
            clientPublicKey: ByteArray,
            sessionId: ByteArray,
            version: Int,
            role: String,
            challenge: ByteArray,
        ): ByteArray {
            val md = MessageDigest.getInstance("SHA-256")
            val parts = listOf(
                handDeviceId.toByteArray(Charsets.UTF_8),
                clientDeviceId.toByteArray(Charsets.UTF_8),
                md.digest(handPublicKey),
                md.digest(clientPublicKey),
                sessionId,
                version.toString().toByteArray(Charsets.UTF_8),
                role.toByteArray(Charsets.UTF_8),
                challenge,
            )
            val joined = java.io.ByteArrayOutputStream()
            for (part in parts) {
                joined.write(part.size ushr 8)
                joined.write(part.size)
                joined.write(part)
            }
            return joined.toByteArray()
        }

        /** SHA-256 hex of [transcript], as sent in the hello reply. */
        fun transcriptHash(
            handDeviceId: String,
            clientDeviceId: String,
            handPublicKey: ByteArray,
            clientPublicKey: ByteArray,
            sessionId: ByteArray,
            version: Int,
            role: String,
            challenge: ByteArray,
        ): String = MessageDigest.getInstance("SHA-256")
            .digest(
                transcript(
                    handDeviceId, clientDeviceId, handPublicKey,
                    clientPublicKey, sessionId, version, role, challenge,
                ),
            )
            .joinToString("") { "%02x".format(it) }

        /**
         * Legacy deterministic 16-byte session id for transports
         * without hello negotiation: first 16 bytes of SHA-256 over
         * the two public keys sorted bytewise.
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

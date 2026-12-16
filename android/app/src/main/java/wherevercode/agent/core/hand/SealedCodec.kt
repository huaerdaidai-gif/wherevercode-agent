package wherevercode.agent.core.hand

import wherevercode.agent.core.security.DeviceKeys

/** SealedCodec: direction keys + AAD + replay. Owner muse1. Thread: caller thread, no shared state. */
object SealedCodec {
    fun seal(sessionKey: ByteArray, plaintext: ByteArray, sessionId: ByteArray, deviceId: String, seq: Long): ByteArray =
        DeviceKeys.sealV2(sessionKey, plaintext, DeviceKeys.buildAad(sessionId, deviceId, "c2h", 2, seq), "c2h")

    fun open(sessionKey: ByteArray, sealed: ByteArray, sessionId: ByteArray, deviceId: String, seq: Long): ByteArray =
        DeviceKeys.openV2(sessionKey, sealed, DeviceKeys.buildAad(sessionId, deviceId, "h2c", 2, seq), "h2c")
}

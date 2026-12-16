package wherevercode.agent.core.hand

/** RelayClient: frame codec. Owner muse1. Frame = 4B BE length incl kind + kind + body. */
object RelayClient {
    const val MAX_FRAME = 4 * 1024 * 1024 + 1024
    fun encodeFrame(kind: Int, body: ByteArray): ByteArray {
        val len = 1 + body.size
        require(len <= MAX_FRAME) { "frame too large" }
        return byteArrayOf((len shr 24).toByte(), (len shr 16).toByte(), (len shr 8).toByte(), len.toByte(), kind.toByte()) + body
    }
    fun decodeLength(header: ByteArray): Int {
        require(header.size == 4) { "bad header" }
        val len = ((header[0].toInt() and 0xff) shl 24) or ((header[1].toInt() and 0xff) shl 16) or ((header[2].toInt() and 0xff) shl 8) or (header[3].toInt() and 0xff)
        require(len in 1..MAX_FRAME) { "bad frame length" }
        return len
    }
}

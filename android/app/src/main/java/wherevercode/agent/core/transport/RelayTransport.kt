package wherevercode.agent.core.transport

import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.net.InetSocketAddress
import java.net.Socket
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import org.json.JSONObject

/**
 * TCP 出站中继客户端（协议见 server/RELAY_PROTOCOL.md）。
 * 控制端连中继、挑战应答注册（令牌不上网）、DATA 帧透传密封负载；
 * 对上层暴露与直连相同的字节流（4 字节大端长度 + 负载）。
 */
object RelayTransport {
    private const val KIND_REGISTER = 1
    private const val KIND_REGISTERED = 2
    private const val KIND_DATA = 3
    private const val KIND_PING = 4
    private const val KIND_PONG = 5
    private const val KIND_ERROR = 6
    private const val KIND_CHALLENGE = 7
    private const val KIND_PROOF = 8
    private const val MAX_FRAME = 4 * 1024 * 1024 + 1024
    class RelayAuthException(message: String) : IOException(message)

    class RelayStream(
        val input: InputStream,
        val output: OutputStream,
        private val socket: Socket,
        private val pipes: List<java.io.Closeable> = emptyList(),
    ) {
        @Volatile var closed = false
        fun close() {
            closed = true
            try { socket.close() } catch (_: Exception) { }
            pipes.forEach { try { it.close() } catch (_: Exception) { } }
        }
    }

    fun connect(
        relayAddress: String,
        secret: String,
        ownDeviceId: String,
        targetDeviceId: String,
        readTimeoutMs: Int,
    ): RelayStream {
        val hp = HostPort.parse(relayAddress)
            ?: throw IOException("中继地址不合法（$relayAddress）：应为 host:port")
        val socket = Socket()
        try {
            socket.connect(hp, 10_000)
            socket.soTimeout = readTimeoutMs
            val rawIn = socket.inputStream
            val rawOut = socket.outputStream
            val reg = JSONObject()
                .put("role", "control")
                .put("device_id", ownDeviceId)
                .put("target_device_id", targetDeviceId)
            writeRelayFrame(rawOut, KIND_REGISTER, reg.toString().toByteArray())
            var frame = readRelayFrame(rawIn)
            if (frame.first == KIND_CHALLENGE) {
                val proof = proofFor(secret, frame.second, "control", ownDeviceId, targetDeviceId)
                writeRelayFrame(rawOut, KIND_PROOF, proof.toByteArray())
                frame = readRelayFrame(rawIn)
            }
            if (frame.first == KIND_ERROR) {
                throw RelayAuthException("中继拒绝注册（鉴权/身份错误，不回落）：${String(frame.second)}")
            }
            if (frame.first != KIND_REGISTERED) {
                throw IOException("中继注册回包异常 kind=${frame.first}")
            }
            val registered = JSONObject(String(frame.second))
            if (!registered.optBoolean("target_present", false)) {
                throw RelayAuthException("目标设备未在中继注册（Hand 未出站连接）")
            }
            // 上层字节流 <-> DATA 帧桥
            val toApp = PipedOutputStream()
            val appInput = PipedInputStream(toApp, 256 * 1024)
            val fromApp = PipedInputStream(256 * 1024)
            val appOutput = PipedOutputStream(fromApp)
            val sendLock = Any()
            val lastPong = java.util.concurrent.atomic.AtomicLong(System.currentTimeMillis())
            lateinit var streamRef: RelayStream
            Thread {
                try {
                    while (true) {
                        val payload = readFrame(fromApp) ?: break
                        synchronized(sendLock) { writeRelayFrame(rawOut, KIND_DATA, payload) }
                    }
                } catch (_: Exception) {
                    if (::streamRef.isInitialized) streamRef.close()
                }
            }.apply { isDaemon = true; name = "relay-send"; start() }
            Thread {
                try {
                    while (true) {
                        val f = readRelayFrame(rawIn)
                        when (f.first) {
                            KIND_DATA -> { writeFrame(toApp, f.second); toApp.flush() }
                            KIND_PING -> synchronized(sendLock) { writeRelayFrame(rawOut, KIND_PONG, ByteArray(0)) }
                            KIND_PONG -> lastPong.set(System.currentTimeMillis())
                            KIND_ERROR -> break
                        }
                    }
                } catch (_: Exception) { }
                if (::streamRef.isInitialized) streamRef.close()
                try { toApp.close() } catch (_: Exception) { }
            }.apply { isDaemon = true; name = "relay-recv"; start() }
            val stream = RelayStream(appInput, appOutput, socket,
                listOf(toApp, appInput, fromApp, appOutput))
            streamRef = stream
            Thread {
                while (!stream.closed) {
                    Thread.sleep(25_000)
                    if (stream.closed) break
                    if (System.currentTimeMillis() - lastPong.get() > 75_000) {
                        stream.close(); break
                    }
                    try {
                        synchronized(sendLock) { writeRelayFrame(rawOut, KIND_PING, ByteArray(0)) }
                    } catch (_: Exception) { stream.close(); break }
                }
            }.apply { isDaemon = true; name = "relay-heartbeat"; start() }
            return stream
        } catch (e: Exception) {
            try { socket.close() } catch (_: Exception) { }
            if (e is IOException) throw e
            throw IOException("中继连接失败：${e.message}", e)
        }
    }

    private fun proofFor(secret: String, nonce: ByteArray, role: String,
                         deviceId: String, target: String): String {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(secret.toByteArray(), "HmacSHA256"))
        mac.update(nonce)
        mac.update("|$role|$deviceId|$target".toByteArray())
        return mac.doFinal().joinToString("") { "%02x".format(it) }
    }

    private fun writeRelayFrame(out: OutputStream, kind: Int, body: ByteArray) {
        val len = body.size + 1
        require(len <= MAX_FRAME) { "中继发送帧超限 $len" }
        out.write(byteArrayOf(
            (len ushr 24).toByte(), (len ushr 16).toByte(),
            (len ushr 8).toByte(), len.toByte(), kind.toByte()))
        out.write(body)
        out.flush()
    }

    private fun readRelayFrame(input: InputStream): Pair<Int, ByteArray> {
        val header = readExact(input, 4)
        val len = ((header[0].toInt() and 0xff) shl 24) or
            ((header[1].toInt() and 0xff) shl 16) or
            ((header[2].toInt() and 0xff) shl 8) or (header[3].toInt() and 0xff)
        if (len < 1 || len > MAX_FRAME) throw IOException("中继帧长异常 $len")
        val body = readExact(input, len)
        return body[0].toInt() to body.copyOfRange(1, body.size)
    }

    private fun readExact(input: InputStream, n: Int): ByteArray {
        val buf = ByteArray(n)
        var got = 0
        while (got < n) {
            val r = input.read(buf, got, n - got)
            if (r < 0) throw IOException("中继连接关闭")
            got += r
        }
        return buf
    }
}

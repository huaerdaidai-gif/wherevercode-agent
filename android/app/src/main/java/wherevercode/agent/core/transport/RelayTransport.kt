package wherevercode.agent.core.transport

import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.net.InetSocketAddress
import java.net.Socket
import org.json.JSONObject
import wherevercode.agent.core.hand.RelayClient

/**
 * TCP 出站中继客户端（协议见 server/RELAY_PROTOCOL.md）。
 * 控制端连中继、挑战应答注册（令牌不上网）、DATA 帧透传密封负载；
 * 对上层暴露与直连相同的字节流（4 字节大端长度 + 负载）。
 */
object RelayTransport {
    // Frame kinds, codec, proof and heartbeat policy live in RelayClient
    // (core/hand, muse1); this transport only owns the socket and threads.
    private const val KIND_REGISTER = RelayClient.KIND_REGISTER
    private const val KIND_REGISTERED = RelayClient.KIND_REGISTERED
    private const val KIND_DATA = RelayClient.KIND_DATA
    private const val KIND_PING = RelayClient.KIND_PING
    private const val KIND_PONG = RelayClient.KIND_PONG
    private const val KIND_ERROR = RelayClient.KIND_ERROR
    private const val KIND_CHALLENGE = RelayClient.KIND_CHALLENGE
    private const val KIND_PROOF = RelayClient.KIND_PROOF
    internal const val MAX_FRAME = RelayClient.MAX_FRAME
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
            val stream = RelayStream(appInput, appOutput, socket,
                listOf(toApp, appInput, fromApp, appOutput))
            Thread {
                try {
                    while (true) {
                        val payload = readFrame(fromApp) ?: break
                        synchronized(sendLock) { writeRelayFrame(rawOut, KIND_DATA, payload) }
                    }
                } catch (_: Exception) { } finally { stream.close() }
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
                } catch (_: Exception) { } finally { stream.close() }
            }.apply { isDaemon = true; name = "relay-recv"; start() }
            Thread {
                while (!stream.closed) {
                    Thread.sleep(RelayClient.HEARTBEAT_INTERVAL_SECONDS * 1000)
                    if (stream.closed) break
                    if (RelayClient.heartbeatTimedOut(lastPong.get() / 1000, System.currentTimeMillis() / 1000)) {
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

    internal fun proofFor(secret: String, nonce: ByteArray, role: String,
                         deviceId: String, target: String): String =
        RelayClient.proof(secret.toByteArray(Charsets.UTF_8), nonce, role, deviceId, target)

    internal fun writeRelayFrame(out: OutputStream, kind: Int, body: ByteArray) {
        out.write(RelayClient.encodeFrame(kind, body))
        out.flush()
    }

    internal fun readRelayFrame(input: InputStream): Pair<Int, ByteArray> {
        val header = readExact(input, 4)
        val len = try {
            RelayClient.decodeLength(header)
        } catch (e: IllegalArgumentException) {
            throw IOException("中继帧长异常", e)
        }
        val frame = try {
            RelayClient.decodeFrame(header + readExact(input, len))
        } catch (e: IllegalArgumentException) {
            throw IOException("中继帧异常", e)
        }
        return frame.kind to frame.body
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

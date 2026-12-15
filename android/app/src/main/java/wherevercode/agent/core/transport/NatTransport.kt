package wherevercode.agent.core.transport

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.SocketTimeoutException
import java.security.SecureRandom
import java.util.TreeMap
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlin.concurrent.withLock
import org.json.JSONArray
import org.json.JSONObject

/**
 * Hand NAT 打洞（WCN1）安卓端实现，线协议见 server/HAND_NAT_PROTOCOL.md。
 *
 * 连接顺序（[DirectTransport] 执行）：TCP 直连 → UDP 打洞直连
 * （中继信令交换候选 + PROBE/PROBE_ACK）→ 中继转发兜底。
 * UDP 层只做可靠字节流：流内容与 TCP 完全一致（4 字节大端长度 +
 * 帧负载，hello 在前），密封信封不变，中继只能看到 hello 与密封帧。
 *
 * 本文件纯 JVM（无 android.* 依赖），plain JVM 单测可直接跑回环 UDP。
 *
 * 固定头 26 字节：magic4+version1+type1+flags2+session8+seq4+ack4
 * +payload_len2（与服务端 struct 实测一致）。
 */

/** hello 回包 `nat` 字段：Hand 自报的 UDP 打洞信息。旧服务端缺失时全空。 */
data class NatHelloInfo(
    /** Hand 的 UDP 监听端口；0 = 未知/未开。 */
    val udpPort: Int = 0,
    /** Hand 经 STUN 测得的反射候选 `ip:port`；"" = 未知。 */
    val reflexive: String = "",
    /** Hand 的候选地址清单（`ip:port`）；空 = 未知。 */
    val candidates: List<String> = emptyList(),
    /** Hand 配置的中继地址 `host:port`；"" = 未配置/未知。 */
    val relay: String = "",
) {
    val isEmpty: Boolean
        get() = udpPort == 0 && reflexive.isBlank() && candidates.isEmpty() && relay.isBlank()

    companion object {
        /**
         * 宽容解析 hello 的 `nat` 对象：字段缺失/类型不对一律按空处理，
         * 绝不让可选的 nat 信息把整个 hello 打失败（与 repos 同口径）。
         */
        fun parse(obj: JSONObject?): NatHelloInfo {
            if (obj == null) return NatHelloInfo()
            return try {
                val candidates = mutableListOf<String>()
                val array = obj.optJSONArray("candidates")
                if (array != null) {
                    for (i in 0 until array.length()) {
                        val candidate = array.optString(i, "").trim()
                        if (candidate.isNotEmpty()) candidates += candidate
                    }
                }
                NatHelloInfo(
                    udpPort = obj.optInt("udp_port", 0).takeIf { it in 1..65535 } ?: 0,
                    reflexive = obj.optString("reflexive", "").trim(),
                    candidates = candidates,
                    relay = obj.optString("relay", "").trim(),
                )
            } catch (_: Exception) {
                NatHelloInfo()
            }
        }
    }
}

/** WCN1 包类型（协议文档 type 字段）。 */
object Wcn1 {
    const val TYPE_DATA = 1
    const val TYPE_ACK = 2
    const val TYPE_FIN = 3
    const val TYPE_PING = 4
    const val TYPE_PONG = 5
    const val TYPE_PROBE = 6
    const val TYPE_PROBE_ACK = 7

    /** 头长 26 字节（字段清单求和，与服务端 struct 一致）。 */
    const val HEADER_SIZE = 26
    const val VERSION = 1

    /** DATA payload 上限（协议定值，避开常见路径 MTU 分片）。 */
    const val MAX_DATA_PAYLOAD = 1100

    private val MAGIC = byteArrayOf('W'.code.toByte(), 'C'.code.toByte(), 'N'.code.toByte(), '1'.code.toByte())

    fun encode(
        type: Int,
        sessionId: Long,
        seq: Long,
        ack: Long,
        payload: ByteArray = ByteArray(0),
    ): ByteArray {
        require(type in TYPE_DATA..TYPE_PROBE_ACK) { "WCN1 包类型非法：$type" }
        if (type == TYPE_DATA) {
            require(payload.size <= MAX_DATA_PAYLOAD) {
                "WCN1 DATA payload 过大（${payload.size} 字节，上限 $MAX_DATA_PAYLOAD）"
            }
        }
        require(payload.size <= 0xFFFF) { "WCN1 payload 过大（${payload.size} 字节）" }
        val out = ByteArray(HEADER_SIZE + payload.size)
        MAGIC.copyInto(out, 0)
        out[4] = VERSION.toByte()
        out[5] = type.toByte()
        // flags 2B 保留 0（out[6..7] 已是 0）。
        putLong(out, 8, sessionId)
        putInt(out, 16, seq)
        putInt(out, 20, ack)
        out[24] = (payload.size ushr 8).toByte()
        out[25] = payload.size.toByte()
        payload.copyInto(out, HEADER_SIZE)
        return out
    }

    /** 解码；magic/version/长度任一不合规返回 null（调用方丢弃，不抛错）。 */
    fun decode(bytes: ByteArray, length: Int = bytes.size): Packet? {
        if (length < HEADER_SIZE || length > bytes.size) return null
        for (i in MAGIC.indices) if (bytes[i] != MAGIC[i]) return null
        if (bytes[4].toInt() != VERSION) return null
        val type = bytes[5].toInt() and 0xFF
        if (type !in TYPE_DATA..TYPE_PROBE_ACK) return null
        val payloadLen = ((bytes[24].toInt() and 0xFF) shl 8) or (bytes[25].toInt() and 0xFF)
        if (HEADER_SIZE + payloadLen > length) return null
        if (type == TYPE_DATA && payloadLen > MAX_DATA_PAYLOAD) return null
        return Packet(
            type = type,
            sessionId = getLong(bytes, 8),
            seq = getInt(bytes, 16),
            ack = getInt(bytes, 20),
            payload = bytes.copyOfRange(HEADER_SIZE, HEADER_SIZE + payloadLen),
        )
    }

    fun isWcn1(bytes: ByteArray, length: Int): Boolean {
        if (length < MAGIC.size) return false
        for (i in MAGIC.indices) if (bytes[i] != MAGIC[i]) return false
        return true
    }

    private fun putLong(out: ByteArray, offset: Int, value: Long) {
        for (i in 0 until 8) out[offset + i] = (value ushr (56 - 8 * i)).toByte()
    }

    private fun putInt(out: ByteArray, offset: Int, value: Long) {
        for (i in 0 until 4) out[offset + i] = (value ushr (24 - 8 * i)).toByte()
    }

    private fun getLong(bytes: ByteArray, offset: Int): Long {
        var value = 0L
        for (i in 0 until 8) value = (value shl 8) or (bytes[offset + i].toLong() and 0xFF)
        return value
    }

    /** 32 位无符号读成 Long（seq/ack 是字节流偏移，不取负）。 */
    private fun getInt(bytes: ByteArray, offset: Int): Long {
        var value = 0L
        for (i in 0 until 4) value = (value shl 8) or (bytes[offset + i].toLong() and 0xFF)
        return value
    }

    data class Packet(
        val type: Int,
        val sessionId: Long,
        /** DATA 首字节在流中的偏移；PROBE 时 0。 */
        val seq: Long,
        /** 累计确认：发送方已连续收到的字节数。 */
        val ack: Long,
        val payload: ByteArray,
    ) {
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is Packet) return false
            return type == other.type && sessionId == other.sessionId &&
                seq == other.seq && ack == other.ack && payload.contentEquals(other.payload)
        }

        override fun hashCode(): Int {
            var result = type
            result = 31 * result + sessionId.hashCode()
            result = 31 * result + seq.hashCode()
            result = 31 * result + ack.hashCode()
            result = 31 * result + payload.contentHashCode()
            return result
        }
    }
}

/** `host:port` / `[ipv6]:port` 解析与格式化（候选、中继、STUN 地址共用）。 */
object HostPort {
    fun parse(value: String): InetSocketAddress? {
        val text = value.trim()
        if (text.isEmpty() || text.any { it.isWhitespace() }) return null
        val host: String
        val portText: String
        if (text.startsWith("[")) {
            val close = text.indexOf(']')
            if (close < 0 || close + 1 >= text.length || text[close + 1] != ':') return null
            host = text.substring(1, close)
            portText = text.substring(close + 2)
        } else {
            val colon = text.lastIndexOf(':')
            if (colon <= 0) return null
            host = text.substring(0, colon)
            portText = text.substring(colon + 1)
        }
        val port = portText.toIntOrNull() ?: return null
        if (port !in 1..65535 || host.isEmpty()) return null
        return InetSocketAddress(host, port)
    }

    fun format(address: InetSocketAddress): String {
        val host = address.address?.hostAddress ?: address.hostString
        return if (host.contains(':')) "[$host]:${address.port}" else "$host:${address.port}"
    }

    fun isValid(value: String): Boolean = parse(value) != null
}

/**
 * STUN Binding 客户端（RFC 5389）：在打洞将用的同一个 UDP socket 上发
 * 请求，解析 XOR-MAPPED-ADDRESS（优先）/ MAPPED-ADDRESS 得反射候选。
 * 必须同 socket——NAT 映射按源端口建，换 socket 测得的映射对打洞无用。
 */
object StunClient {
    private const val MAGIC_COOKIE = 0x2112A442L
    private const val TYPE_BINDING_REQUEST = 0x0001
    private const val TYPE_BINDING_SUCCESS = 0x0101
    private const val ATTR_MAPPED_ADDRESS = 0x0001
    private const val ATTR_XOR_MAPPED_ADDRESS = 0x0020

    /** 内置公共 STUN 清单（可失败跳过；只泄露本机公网映射，不含身份与密钥）。 */
    val DEFAULT_SERVERS: List<String> = listOf(
        "stun.l.google.com:19302",
        "stun1.l.google.com:19302",
        "stun.cloudflare.com:3478",
    )

    fun buildBindingRequest(transactionId: ByteArray): ByteArray {
        require(transactionId.size == 12) { "STUN transaction id 必须是 12 字节" }
        val out = ByteArray(20)
        out[0] = (TYPE_BINDING_REQUEST ushr 8).toByte()
        out[1] = TYPE_BINDING_REQUEST.toByte()
        // length 2B = 0（无属性）。
        out[4] = (MAGIC_COOKIE ushr 24).toByte()
        out[5] = (MAGIC_COOKIE ushr 16).toByte()
        out[6] = (MAGIC_COOKIE ushr 8).toByte()
        out[7] = MAGIC_COOKIE.toByte()
        transactionId.copyInto(out, 8)
        return out
    }

    fun isStun(bytes: ByteArray, length: Int): Boolean {
        if (length < 20) return false
        if (bytes[0].toInt() and 0xC0 != 0) return false
        val cookie = ((bytes[4].toLong() and 0xFF) shl 24) or
            ((bytes[5].toLong() and 0xFF) shl 16) or
            ((bytes[6].toLong() and 0xFF) shl 8) or
            (bytes[7].toLong() and 0xFF)
        return cookie == MAGIC_COOKIE
    }

    /**
     * 解析 Binding Success Response，返回反射候选 `ip:port`。
     * 类型/cookie/transaction id 任一不符返回 null；XOR-MAPPED 优先。
     */
    fun parseBindingResponse(
        bytes: ByteArray,
        length: Int,
        transactionId: ByteArray,
    ): String? {
        if (length < 20 || !isStun(bytes, length)) return null
        val type = ((bytes[0].toInt() and 0xFF) shl 8) or (bytes[1].toInt() and 0xFF)
        if (type != TYPE_BINDING_SUCCESS) return null
        for (i in 0 until 12) if (bytes[8 + i] != transactionId[i]) return null
        val messageLength = ((bytes[2].toInt() and 0xFF) shl 8) or (bytes[3].toInt() and 0xFF)
        val end = minOf(length, 20 + messageLength)
        var mapped: String? = null
        var offset = 20
        while (offset + 4 <= end) {
            val attrType = ((bytes[offset].toInt() and 0xFF) shl 8) or (bytes[offset + 1].toInt() and 0xFF)
            val attrLength = ((bytes[offset + 2].toInt() and 0xFF) shl 8) or (bytes[offset + 3].toInt() and 0xFF)
            val valueStart = offset + 4
            if (valueStart + attrLength > end) break
            when (attrType) {
                ATTR_XOR_MAPPED_ADDRESS -> {
                    parseAddress(bytes, valueStart, attrLength, transactionId, xor = true)
                        ?.let { return it }
                }
                ATTR_MAPPED_ADDRESS -> {
                    if (mapped == null) {
                        mapped = parseAddress(bytes, valueStart, attrLength, transactionId, xor = false)
                    }
                }
            }
            // 属性按 4 字节对齐填充。
            offset = valueStart + ((attrLength + 3) / 4) * 4
        }
        return mapped
    }

    private fun parseAddress(
        bytes: ByteArray,
        start: Int,
        length: Int,
        transactionId: ByteArray,
        xor: Boolean,
    ): String? {
        if (length < 4) return null
        val family = bytes[start + 1].toInt() and 0xFF
        var port = ((bytes[start + 2].toInt() and 0xFF) shl 8) or (bytes[start + 3].toInt() and 0xFF)
        if (xor) port = port xor (MAGIC_COOKIE ushr 16).toInt()
        return when (family) {
            0x01 -> {
                if (length < 8) return null
                val addr = ByteArray(4)
                for (i in 0 until 4) {
                    var b = bytes[start + 4 + i].toInt() and 0xFF
                    if (xor) b = b xor ((MAGIC_COOKIE ushr (24 - 8 * i)).toInt() and 0xFF)
                    addr[i] = b.toByte()
                }
                "${InetAddress.getByAddress(addr).hostAddress}:$port"
            }
            0x02 -> {
                if (length < 20) return null
                val addr = ByteArray(16)
                // IPv6 XOR 掩码 = magic cookie + transaction id。
                val mask = ByteArray(16)
                for (i in 0 until 4) mask[i] = (MAGIC_COOKIE ushr (24 - 8 * i)).toByte()
                transactionId.copyInto(mask, 4)
                for (i in 0 until 16) {
                    var b = bytes[start + 4 + i].toInt() and 0xFF
                    if (xor) b = b xor (mask[i].toInt() and 0xFF)
                    addr[i] = b.toByte()
                }
                "[${InetAddress.getByAddress(addr).hostAddress}]:$port"
            }
            else -> null
        }
    }
}

/**
 * WCN1 可靠字节流（协议语义）：发送窗口 64 包、RTO 初始 300ms
 * 超时重传全部未确认包、退避上限 2s；接收乱序缓存上限 256 包、
 * 累计 ACK、每收 DATA 回 ACK；FIN 后读完缓存 EOF；PING/PONG 保活 15s。
 * DATA payload ≤ [Wcn1.MAX_DATA_PAYLOAD]，seq = 首字节流偏移。
 *
 * 通道抽象：[sendRaw] 发一个完整 WCN1 包；[receiveRaw] 阻塞至多
 * timeoutMs 收一个包，超时返回 null，通道关闭抛 [IOException]。
 * 直连与中继转发共用本流，区别只在通道如何寻址/包装。
 *
 * 线程：构造即起接收线程（兼重传/保活定时）；[write] 可阻塞等窗口；
 * [inputStream] 阻塞读。本地 [close] 后读返回 EOF（与 TCP close 同义，
 * 上层 incoming 流正常结束），不抛错。
 */
class Wcn1Stream(
    /** 本端会话 id（客户端随机生成）；[adoptSession] 时改为收到的首包 id。 */
    sessionId: Long,
    private val sendRaw: (ByteArray) -> Unit,
    private val receiveRaw: (timeoutMs: Int) -> ByteArray?,
    /** 预期 punch_id：收到匹配的 PROBE 回 PROBE_ACK（打洞后对端可能仍在探）。 */
    private val expectedPunchId: ByteArray? = null,
    /** 服务端模式：采纳首个 DATA/FIN 包的 session_id（Hand 侧/单测对端用）。 */
    private val adoptSession: Boolean = false,
    private val flushTimeoutMs: Long = DEFAULT_FLUSH_TIMEOUT_MS,
) {
    companion object {
        const val WINDOW_PACKETS = 64
        const val REORDER_MAX_PACKETS = 256
        const val INITIAL_RTO_MS = 300L
        const val MAX_RTO_MS = 2_000L
        const val PING_INTERVAL_MS = 15_000L
        const val DEFAULT_FLUSH_TIMEOUT_MS = 10_000L
    }

    @Volatile
    var sessionId: Long = sessionId
        private set

    private val lock = ReentrantLock()
    private val stateChanged = lock.newCondition()

    // 发送状态（lock 保护）。
    private var nextSeq = 0L
    private var ackedUpTo = 0L
    private val unacked = TreeMap<Long, SentPacket>()
    private var rtoMs = INITIAL_RTO_MS
    private var lastSentAnyMs = System.currentTimeMillis()
    private var finSent = false

    // 接收状态（lock 保护）。
    private var recvNext = 0L
    private val reorder = TreeMap<Long, ByteArray>()
    private val readyChunks = ArrayDeque<ByteArray>()
    private var readyOffset = 0
    private var readyBytes = 0L
    private var finSeq: Long? = null

    @Volatile
    private var closed = false
    private var streamError: IOException? = null
    private var lastDataMs = System.currentTimeMillis()

    /** 读空闲超时（ms）；0 = 不限。与 TCP soTimeout 同义。 */
    @Volatile
    var readTimeoutMs: Int = 0

    private class SentPacket(val bytes: ByteArray, var lastSentMs: Long)

    private val receiverThread = Thread({ receiveLoop() }, "wcn1-receiver").apply {
        isDaemon = true
        start()
    }

    // ------------------------------------------------------------ 发送

    /** 写全部字节（切 ≤1100B 的 DATA 包）；窗口满时阻塞等 ACK 推进。 */
    fun write(bytes: ByteArray, offset: Int = 0, length: Int = bytes.size - offset) {
        var pos = offset
        val end = offset + length
        while (pos < end) {
            val chunkLen = minOf(Wcn1.MAX_DATA_PAYLOAD, end - pos)
            val chunk = bytes.copyOfRange(pos, pos + chunkLen)
            lock.withLock {
                while (unacked.size >= WINDOW_PACKETS && !closed && streamError == null) {
                    stateChanged.await(100, TimeUnit.MILLISECONDS)
                }
                checkOpenLocked()
                val seq = nextSeq
                nextSeq += chunkLen
                val packet = Wcn1.encode(Wcn1.TYPE_DATA, sessionId, seq, recvNext, chunk)
                unacked[seq] = SentPacket(packet, System.currentTimeMillis())
                sendPacketLocked(packet)
            }
            pos += chunkLen
        }
    }

    /** 等全部已写字节被累计 ACK；超时/出错抛 [IOException]（不假装送达）。 */
    fun flush() {
        val deadline = System.currentTimeMillis() + flushTimeoutMs
        lock.withLock {
            while (ackedUpTo < nextSeq) {
                checkOpenLocked()
                val remaining = deadline - System.currentTimeMillis()
                if (remaining <= 0) {
                    throw IOException(
                        "UDP 通道 ${flushTimeoutMs}ms 内未确认送达" +
                            "（已确认 $ackedUpTo/$nextSeq 字节）：对端可能不在线或 NAT 已失效",
                    )
                }
                stateChanged.await(minOf(remaining, 100), TimeUnit.MILLISECONDS)
            }
        }
    }

    /** 发 FIN 表示本端流结束（先 flush 保证 DATA 已确认，再连发两遍防丢）。 */
    fun closeWrite() {
        try {
            flush()
        } catch (_: IOException) {
            // 已断的通道上 FIN 发不发无区别；close() 负责收尾报错口径。
        }
        lock.withLock {
            if (finSent || closed) return
            finSent = true
            val fin = Wcn1.encode(Wcn1.TYPE_FIN, sessionId, nextSeq, recvNext)
            sendPacketLocked(fin)
            sendPacketLocked(fin)
        }
    }

    fun close() {
        val first = lock.withLock {
            if (closed) {
                false
            } else {
                closed = true
                if (!finSent) {
                    finSent = true
                    runCatching {
                        sendPacketLocked(Wcn1.encode(Wcn1.TYPE_FIN, sessionId, nextSeq, recvNext))
                    }
                }
                stateChanged.signalAll()
                true
            }
        }
        if (first) receiverThread.interrupt()
    }

    val isClosed: Boolean get() = closed

    private fun checkOpenLocked() {
        streamError?.let { throw it }
        if (closed) throw IOException("UDP 通道已关闭")
    }

    /** 调用方须持 lock；发送失败记为流错误并唤醒全部等待者。 */
    private fun sendPacketLocked(packet: ByteArray) {
        try {
            sendRaw(packet)
            lastSentAnyMs = System.currentTimeMillis()
        } catch (e: IOException) {
            if (streamError == null) streamError = e
            stateChanged.signalAll()
            throw e
        }
    }

    // ------------------------------------------------------------ 接收

    private fun receiveLoop() {
        while (!closed) {
            val raw = try {
                receiveRaw(50)
            } catch (e: IOException) {
                lock.withLock {
                    if (!closed && streamError == null) streamError = e
                    stateChanged.signalAll()
                }
                return
            } catch (_: InterruptedException) {
                return
            }
            if (raw != null) {
                Wcn1.decode(raw)?.let { handlePacket(it) }
            }
            tickTimers()
        }
    }

    private fun handlePacket(packet: Wcn1.Packet) {
        // PROBE/PROBE_ACK 在会话建立前后都可能到：punch_id 对上就回 ACK，
        // 不受 session 过滤（PROBE 的 session 字段协议未定，发送方填自己的）。
        if (packet.type == Wcn1.TYPE_PROBE) {
            val expected = expectedPunchId
            if (expected != null && packet.payload.contentEquals(expected)) {
                lock.withLock {
                    runCatching {
                        sendPacketLocked(
                            Wcn1.encode(Wcn1.TYPE_PROBE_ACK, sessionId, 0, recvNext, packet.payload),
                        )
                    }
                }
            }
            return
        }
        if (packet.type == Wcn1.TYPE_PROBE_ACK) return
        lock.withLock {
            if (adoptSession && packet.sessionId != sessionId &&
                (packet.type == Wcn1.TYPE_DATA || packet.type == Wcn1.TYPE_FIN)
            ) {
                sessionId = packet.sessionId
            }
            if (packet.sessionId != sessionId) return
            // 任何包的 ack 字段都是累计确认（捎带确认同样有效）。
            if (packet.ack > ackedUpTo) {
                ackedUpTo = minOf(packet.ack, nextSeq)
                val iterator = unacked.entries.iterator()
                while (iterator.hasNext()) {
                    val entry = iterator.next()
                    if (entry.key + dataPayloadLength(entry.value.bytes) <= ackedUpTo) {
                        iterator.remove()
                    } else {
                        break
                    }
                }
                rtoMs = INITIAL_RTO_MS
                stateChanged.signalAll()
            }
            when (packet.type) {
                Wcn1.TYPE_DATA -> {
                    acceptDataLocked(packet.seq, packet.payload)
                    runCatching {
                        sendPacketLocked(Wcn1.encode(Wcn1.TYPE_ACK, sessionId, nextSeq, recvNext))
                    }
                }
                Wcn1.TYPE_FIN -> {
                    if (finSeq == null) finSeq = packet.seq
                    runCatching {
                        sendPacketLocked(Wcn1.encode(Wcn1.TYPE_ACK, sessionId, nextSeq, recvNext))
                    }
                    stateChanged.signalAll()
                }
                Wcn1.TYPE_PING -> runCatching {
                    sendPacketLocked(Wcn1.encode(Wcn1.TYPE_PONG, sessionId, nextSeq, recvNext))
                }
                else -> Unit // ACK/PONG 已在上面处理 ack 字段。
            }
        }
    }

    private fun dataPayloadLength(encoded: ByteArray): Int =
        ((encoded[24].toInt() and 0xFF) shl 8) or (encoded[25].toInt() and 0xFF)

    /** 调用方须持 lock。乱序缓存、去重叠、连续段入就绪队列。 */
    private fun acceptDataLocked(seq: Long, payload: ByteArray) {
        if (payload.isEmpty()) return
        var start = seq
        var data = payload
        if (start + data.size <= recvNext) return // 全重复。
        if (start < recvNext) {
            val trim = (recvNext - start).toInt()
            data = data.copyOfRange(trim, data.size)
            start = recvNext
        }
        if (start == recvNext) {
            appendReadyLocked(data)
            recvNext += data.size
            drainReorderLocked()
        } else if (reorder.size < REORDER_MAX_PACKETS) {
            val existing = reorder[start]
            if (existing == null || data.size > existing.size) {
                reorder[start] = data
            }
        }
        // 超出乱序缓存上限的包直接丢：累计 ACK 不推进，发送方会重传。
    }

    private fun drainReorderLocked() {
        while (true) {
            val first = reorder.entries.firstOrNull() ?: return
            if (first.key > recvNext) return
            reorder.remove(first.key)
            var data = first.value
            if (first.key + data.size <= recvNext) continue
            if (first.key < recvNext) {
                data = data.copyOfRange((recvNext - first.key).toInt(), data.size)
            }
            appendReadyLocked(data)
            recvNext += data.size
        }
    }

    private fun appendReadyLocked(data: ByteArray) {
        readyChunks.addLast(data)
        readyBytes += data.size
        lastDataMs = System.currentTimeMillis()
        stateChanged.signalAll()
    }

    /** 重传与保活定时（接收线程每轮调用）。 */
    private fun tickTimers() {
        lock.withLock {
            if (closed || streamError != null) return
            val now = System.currentTimeMillis()
            val oldest = unacked.values.firstOrNull()
            if (oldest != null && now - oldest.lastSentMs >= rtoMs) {
                // 超时重传全部未确认包，RTO 退避（上限 2s）。
                for (sent in unacked.values) {
                    runCatching { sendPacketLocked(sent.bytes) }
                    sent.lastSentMs = now
                }
                rtoMs = minOf(rtoMs * 2, MAX_RTO_MS)
            } else if (now - lastSentAnyMs >= PING_INTERVAL_MS) {
                runCatching {
                    sendPacketLocked(Wcn1.encode(Wcn1.TYPE_PING, sessionId, nextSeq, recvNext))
                }
            }
        }
    }

    // ------------------------------------------------------------ 流适配

    fun inputStream(): InputStream = object : InputStream() {
        override fun read(): Int {
            val single = ByteArray(1)
            val n = read(single, 0, 1)
            return if (n == -1) -1 else single[0].toInt() and 0xFF
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            if (length == 0) return 0
            val waitStartMs = System.currentTimeMillis()
            lock.withLock {
                while (readyBytes == 0L) {
                    if (closed) return -1
                    streamError?.let { throw it }
                    val fin = finSeq
                    if (fin != null && recvNext >= fin) return -1
                    val timeout = readTimeoutMs
                    if (timeout > 0 && System.currentTimeMillis() - maxOf(lastDataMs, waitStartMs) >= timeout) {
                        throw SocketTimeoutException("UDP 通道读超时（${timeout}ms 无数据）")
                    }
                    stateChanged.await(100, TimeUnit.MILLISECONDS)
                }
                var copied = 0
                while (copied < length && readyChunks.isNotEmpty()) {
                    val chunk = readyChunks.first()
                    val available = chunk.size - readyOffset
                    val take = minOf(available, length - copied)
                    chunk.copyInto(buffer, offset + copied, readyOffset, readyOffset + take)
                    copied += take
                    readyOffset += take
                    readyBytes -= take
                    if (readyOffset >= chunk.size) {
                        readyChunks.removeFirst()
                        readyOffset = 0
                    }
                }
                return copied
            }
        }

        override fun available(): Int = lock.withLock {
            minOf(readyBytes, Int.MAX_VALUE.toLong()).toInt()
        }

        override fun close() = this@Wcn1Stream.close()
    }

    fun outputStream(): OutputStream = object : OutputStream() {
        override fun write(b: Int) = this@Wcn1Stream.write(byteArrayOf(b.toByte()))

        override fun write(buffer: ByteArray, offset: Int, length: Int) =
            this@Wcn1Stream.write(buffer, offset, length)

        override fun flush() = this@Wcn1Stream.flush()

        override fun close() = this@Wcn1Stream.closeWrite()
    }
}

/** 中继信令的 HMAC 证明与 hex 编解码（协议：proof = HMAC-SHA256(令牌, nonce字节+device_id)）。 */
object RelayAuth {
    fun proofHex(sharedSecret: String, nonceHex: String, deviceId: String): String {
        val nonce = hexToBytes(nonceHex)
            ?: throw IOException("中继 challenge 的 nonce 不是合法 hex")
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(sharedSecret.toByteArray(Charsets.UTF_8), "HmacSHA256"))
        mac.update(nonce)
        val digest = mac.doFinal(deviceId.toByteArray(Charsets.UTF_8))
        return bytesToHex(digest)
    }

    fun bytesToHex(bytes: ByteArray): String =
        bytes.joinToString("") { "%02x".format(it) }

    fun hexToBytes(hex: String): ByteArray? {
        val text = hex.trim()
        if (text.length % 2 != 0) return null
        val out = ByteArray(text.length / 2)
        for (i in out.indices) {
            val value = text.substring(i * 2, i * 2 + 2).toIntOrNull(16) ?: return null
            out[i] = value.toByte()
        }
        return out
    }
}

/**
 * 打洞全程共用一个 UDP socket 的分发器：同一源端口先后承担 STUN、
 * 中继信令、PROBE、WCN1 数据——NAT 映射只认源端口，换 socket 等于
 * 换映射，打洞必失败。接收线程按包形分流到三条队列：
 * WCN1（含中继 forward 解包后）/ 中继信令 JSON / STUN 响应。
 */
class NatUdpSocket(
    val socket: DatagramSocket = DatagramSocket(),
) {
    /** 一包到达的 WCN1：[viaRelay] = 经中继 forward 解包（源地址是中继）。 */
    class Incoming(
        val raw: ByteArray,
        val packet: Wcn1.Packet,
        val from: InetSocketAddress,
        val viaRelay: Boolean,
    )

    val wcn1Queue = LinkedBlockingQueue<Incoming>()
    val signalingQueue = LinkedBlockingQueue<JSONObject>()
    val stunQueue = LinkedBlockingQueue<ByteArray>()

    @Volatile
    private var closed = false

    private val receiverThread = Thread({ receiveLoop() }, "nat-udp-receiver").apply {
        isDaemon = true
        start()
    }

    val localPort: Int get() = socket.localPort
    val isClosed: Boolean get() = closed

    fun send(bytes: ByteArray, target: InetSocketAddress) {
        socket.send(DatagramPacket(bytes, bytes.size, target))
    }

    fun sendJson(obj: JSONObject, target: InetSocketAddress) {
        send(obj.toString().toByteArray(Charsets.UTF_8), target)
    }

    fun close() {
        closed = true
        try { socket.close() } catch (_: Exception) { }
        receiverThread.interrupt()
    }

    private fun receiveLoop() {
        val buffer = ByteArray(4096)
        while (!closed) {
            val datagram = DatagramPacket(buffer, buffer.size)
            try {
                socket.receive(datagram)
            } catch (_: IOException) {
                return // socket 已关（close）或不可恢复错误：分发器结束。
            }
            val length = datagram.length
            if (length <= 0) continue
            val bytes = buffer.copyOf(length)
            val from = InetSocketAddress(datagram.address, datagram.port)
            when {
                Wcn1.isWcn1(bytes, length) -> {
                    Wcn1.decode(bytes, length)?.let { packet ->
                        wcn1Queue.offer(Incoming(bytes, packet, from, viaRelay = false))
                    }
                }
                bytes[0] == '{'.code.toByte() -> handleJsonDatagram(bytes, from)
                StunClient.isStun(bytes, length) -> stunQueue.offer(bytes)
                else -> Unit // 不认识的包直接丢，不回任何东西。
            }
        }
    }

    private fun handleJsonDatagram(bytes: ByteArray, from: InetSocketAddress) {
        val newline = bytes.indexOf('\n'.code.toByte())
        if (newline > 0) {
            // 转发包：一行 JSON 头 + '\n' + 原始 WCN1 包。
            val header = runCatching {
                JSONObject(String(bytes, 0, newline, Charsets.UTF_8))
            }.getOrNull()
            if (header?.optString("type") == "forward") {
                val raw = bytes.copyOfRange(newline + 1, bytes.size)
                Wcn1.decode(raw)?.let { packet ->
                    wcn1Queue.offer(Incoming(raw, packet, from, viaRelay = true))
                }
                return
            }
        }
        runCatching { JSONObject(String(bytes, Charsets.UTF_8)) }
            .getOrNull()
            ?.let { signalingQueue.offer(it) }
    }
}

/** 一次 NAT 建连的结果：可靠流 + 实际走线（"UDP打洞直连"/"中继转发"）。 */
class NatConnection(
    val stream: Wcn1Stream,
    val routeLabel: String,
    private val udp: NatUdpSocket,
    private val keepaliveThread: Thread?,
) {
    fun close() {
        keepaliveThread?.interrupt()
        try { stream.close() } catch (_: Exception) { }
        udp.close()
    }
}

/**
 * NAT 建连编排：STUN 测反射候选 → 中继注册（challenge HMAC）→
 * punch_request/accept 交换候选 → PROBE/PROBE_ACK 打洞（5s 窗口）→
 * 失败走中继 forward 转发。每级失败经 [log] 如实记录，不静默。
 *
 * 前置条件（调用方保证）：peer 带中继地址与共享令牌、本机 device id 已知。
 * 中继令牌只用于 HMAC 证明，本身不发上网。
 */
class NatConnector(
    private val log: (String) -> Unit = {},
    private val stunServers: List<String> = StunClient.DEFAULT_SERVERS,
    private val punchWindowMs: Long = PUNCH_WINDOW_MS,
    private val random: SecureRandom = SecureRandom(),
) {
    companion object {
        const val PUNCH_WINDOW_MS = 5_000L
        const val REGISTER_TIMEOUT_MS = 3_000L
        const val STUN_TIMEOUT_MS = 700L
        const val RELAY_KEEPALIVE_MS = 15_000L
        /** punch_id 统一定义（三端一致）：16 字节，信令 hex 32 字符，PROBE payload 原始 16 字节。 */
        const val PUNCH_ID_BYTES = 16
    }

    fun connect(peer: DiscoveredPeer, ownDeviceId: String): NatConnection {
        val relayAddress = HostPort.parse(peer.natRelayAddress)
            ?: throw IOException("中继地址不合法（${peer.natRelayAddress}）：应为 host:port")
        val sharedSecret = peer.natRelayToken
        if (sharedSecret.isBlank()) throw IOException("未配置中继共享令牌，无法向中继注册")
        val udp = NatUdpSocket()
        try {
            val candidates = LinkedHashSet<String>()
            candidates += localCandidates(udp.localPort)
            queryStun(udp)?.let { reflexive ->
                candidates += reflexive
                log("STUN 反射候选 $reflexive")
            } ?: log("STUN 未测得反射候选（公共 STUN 不可达或被拦），继续用本地/中继观测候选打洞")
            val observed = register(udp, relayAddress, ownDeviceId, sharedSecret)
            if (observed.isNotBlank()) candidates += observed
            log("已向中继注册（观测地址 ${observed.ifBlank { "未知" }}），开始打洞 ${peer.displayName}")

            val punchId = ByteArray(PUNCH_ID_BYTES).also { random.nextBytes(it) }
            val winner = punch(
                udp = udp,
                relayAddress = relayAddress,
                ownDeviceId = ownDeviceId,
                peer = peer,
                punchId = punchId,
                ownCandidates = candidates.toList(),
            )
            val sessionId = random.nextLong()
            return if (winner != null) {
                log("UDP 打洞成功，直连 ${HostPort.format(winner)}")
                NatConnection(
                    stream = Wcn1Stream(
                        sessionId = sessionId,
                        sendRaw = { packet -> udp.send(packet, winner) },
                        receiveRaw = { timeoutMs -> pollStreamPacket(udp, timeoutMs) { incoming ->
                            !incoming.viaRelay && incoming.from == winner
                        } },
                        expectedPunchId = punchId,
                    ),
                    routeLabel = "UDP打洞直连",
                    udp = udp,
                    keepaliveThread = null,
                )
            } else {
                log("UDP 打洞 ${punchWindowMs}ms 内未通，回落中继转发（帧仍密封，中继打不开）")
                val forwardHeader = JSONObject()
                    .put("type", "forward")
                    .put("from", ownDeviceId)
                    .put("to", peer.deviceId)
                    .toString()
                    .toByteArray(Charsets.UTF_8)
                NatConnection(
                    stream = Wcn1Stream(
                        sessionId = sessionId,
                        sendRaw = { packet ->
                            val framed = ByteArrayOutputStream(forwardHeader.size + 1 + packet.size)
                            framed.write(forwardHeader)
                            framed.write('\n'.code)
                            framed.write(packet)
                            udp.send(framed.toByteArray(), relayAddress)
                        },
                        receiveRaw = { timeoutMs -> pollStreamPacket(udp, timeoutMs) { it.viaRelay } },
                        expectedPunchId = punchId,
                    ),
                    routeLabel = "中继转发",
                    udp = udp,
                    // 注册 30s 过期：转发全程每 15s 重注册保活，否则回包被中继丢弃。
                    keepaliveThread = startRelayKeepalive(udp, relayAddress, ownDeviceId, sharedSecret),
                )
            }
        } catch (e: Exception) {
            udp.close()
            if (e is IOException) throw e
            throw IOException("NAT 建连失败：${e.message}", e)
        }
    }

    /** 本机局域网候选（同网段直连/端口映射场景有用；无网卡信息时为空）。 */
    private fun localCandidates(localPort: Int): List<String> {
        val out = mutableListOf<String>()
        try {
            val interfaces = NetworkInterface.getNetworkInterfaces() ?: return out
            for (iface in interfaces) {
                if (!iface.isUp || iface.isLoopback) continue
                for (address in iface.inetAddresses) {
                    if (address is java.net.Inet4Address && !address.isLoopbackAddress) {
                        out += "${address.hostAddress}:$localPort"
                    }
                }
            }
        } catch (_: Exception) {
            // 拿不到网卡清单不致命：还有 STUN/中继观测候选。
        }
        return out
    }

    /** 依次试 STUN 服务器，首个成功即返回反射候选；全失败返回 null。 */
    private fun queryStun(udp: NatUdpSocket): String? {
        for (server in stunServers) {
            val address = HostPort.parse(server) ?: continue
            val transactionId = ByteArray(12).also { random.nextBytes(it) }
            try {
                udp.send(StunClient.buildBindingRequest(transactionId), address)
            } catch (_: IOException) {
                continue
            }
            val deadline = System.currentTimeMillis() + STUN_TIMEOUT_MS
            while (true) {
                val remaining = deadline - System.currentTimeMillis()
                if (remaining <= 0) break
                val response = udp.stunQueue.poll(remaining, TimeUnit.MILLISECONDS) ?: break
                StunClient.parseBindingResponse(response, response.size, transactionId)
                    ?.let { return it }
            }
        }
        return null
    }

    /**
     * 中继注册：register → challenge → register_auth(HMAC) → registered。
     * 返回中继观测到的本机源地址（候选之一）；失败抛 [IOException]。
     */
    private fun register(
        udp: NatUdpSocket,
        relayAddress: InetSocketAddress,
        ownDeviceId: String,
        sharedSecret: String,
    ): String {
        val deadline = System.currentTimeMillis() + REGISTER_TIMEOUT_MS
        udp.sendJson(
            JSONObject().put("type", "register").put("device_id", ownDeviceId).put("role", "app"),
            relayAddress,
        )
        val challenge = awaitSignaling(udp, deadline) { it.optString("type") == "challenge" }
            ?: throw IOException("中继 ${HostPort.format(relayAddress)} 未回 challenge：中继不在线或地址不对")
        val nonce = challenge.optString("nonce", "")
        if (nonce.isBlank()) throw IOException("中继 challenge 缺少 nonce")
        udp.sendJson(
            JSONObject()
                .put("type", "register_auth")
                .put("device_id", ownDeviceId)
                .put("role", "app")
                .put("proof", RelayAuth.proofHex(sharedSecret, nonce, ownDeviceId)),
            relayAddress,
        )
        val registered = awaitSignaling(udp, deadline) { it.optString("type") == "registered" }
            ?: throw IOException("中继未确认注册：共享令牌可能与 Hand/中继不一致")
        return registered.optString("observed", "").trim()
    }

    private fun startRelayKeepalive(
        udp: NatUdpSocket,
        relayAddress: InetSocketAddress,
        ownDeviceId: String,
        sharedSecret: String,
    ): Thread = Thread({
        while (!udp.isClosed) {
            try {
                Thread.sleep(RELAY_KEEPALIVE_MS)
                if (!udp.isClosed) register(udp, relayAddress, ownDeviceId, sharedSecret)
            } catch (_: InterruptedException) {
                return@Thread
            } catch (e: Exception) {
                log("中继保活重注册失败（${e.message}），转发回包可能被中继丢弃")
            }
        }
    }, "nat-relay-keepalive").apply { isDaemon = true; start() }

    /** 等一条符合条件的信令；不符的先攒下、等完放回队列（punch_accept 可能先到）。 */
    private fun awaitSignaling(
        udp: NatUdpSocket,
        deadlineMs: Long,
        matches: (JSONObject) -> Boolean,
    ): JSONObject? {
        val held = mutableListOf<JSONObject>()
        try {
            while (true) {
                val remaining = deadlineMs - System.currentTimeMillis()
                if (remaining <= 0) return null
                val message = udp.signalingQueue.poll(remaining, TimeUnit.MILLISECONDS)
                    ?: return null
                if (matches(message)) return message
                held += message
            }
        } finally {
            held.forEach { udp.signalingQueue.offer(it) }
        }
    }

    /**
     * 打洞：发 punch_request（窗口内每秒重发，防 Hand 注册稍晚/丢包），
     * 收到 punch_accept 后向对方全部候选发 PROBE；hello 已知候选在
     * accept 到达前也先探（Hand 若已收到 request 就认 punch_id）。
     * 收到匹配 PROBE_ACK 的候选即胜出；只收到 PROBE（对方探得到我们、
     * 我们的 PROBE 没得到 ACK）时窗口末以该源地址兜底——对方的 PROBE
     * 已证明其→我路径通，我们回的 PROBE_ACK 已打开我方 NAT。
     * 全程无果返回 null（调用方走中继转发）。
     */
    private fun punch(
        udp: NatUdpSocket,
        relayAddress: InetSocketAddress,
        ownDeviceId: String,
        peer: DiscoveredPeer,
        punchId: ByteArray,
        ownCandidates: List<String>,
    ): InetSocketAddress? {
        val punchIdHex = RelayAuth.bytesToHex(punchId)
        val targets = LinkedHashSet<InetSocketAddress>()
        peer.natCandidates.mapNotNull { HostPort.parse(it) }.forEach { targets += it }
        if (peer.natUdpPort in 1..65535) {
            HostPort.parse("${peer.host}:${peer.natUdpPort}")?.let { targets += it }
            peer.fallbackHost?.let { fallback ->
                HostPort.parse("$fallback:${peer.natUdpPort}")?.let { targets += it }
            }
        }
        val deadline = System.currentTimeMillis() + punchWindowMs
        var nextRequestMs = 0L
        var nextProbeMs = 0L
        var probeSource: InetSocketAddress? = null
        var acceptSeen = false
        while (System.currentTimeMillis() < deadline) {
            val now = System.currentTimeMillis()
            if (now >= nextRequestMs) {
                val candidatesJson = JSONArray()
                ownCandidates.forEach { candidatesJson.put(it) }
                runCatching {
                    udp.sendJson(
                        JSONObject()
                            .put("type", "punch_request")
                            .put("from", ownDeviceId)
                            .put("to", peer.deviceId)
                            .put("punch_id", punchIdHex)
                            .put("candidates", candidatesJson),
                        relayAddress,
                    )
                }
                nextRequestMs = now + 1_000
            }
            // 非阻塞收 punch_accept（可能多条/迟到，取匹配 punch_id 的）。
            while (true) {
                val message = udp.signalingQueue.poll() ?: break
                if (message.optString("type") == "punch_accept" &&
                    message.optString("punch_id") == punchIdHex
                ) {
                    acceptSeen = true
                    val array = message.optJSONArray("candidates")
                    if (array != null) {
                        for (i in 0 until array.length()) {
                            HostPort.parse(array.optString(i, ""))?.let { targets += it }
                        }
                    }
                    HostPort.parse(message.optString("observed", ""))?.let { targets += it }
                }
                // 其它信令（迟到 challenge 等）丢弃：注册阶段已结束。
            }
            if (now >= nextProbeMs && targets.isNotEmpty()) {
                val probe = Wcn1.encode(Wcn1.TYPE_PROBE, 0, 0, 0, punchId)
                for (target in targets) {
                    runCatching { udp.send(probe, target) }
                }
                nextProbeMs = now + 200
            }
            val incoming = udp.wcn1Queue.poll(50, TimeUnit.MILLISECONDS) ?: continue
            if (incoming.viaRelay) continue
            when (incoming.packet.type) {
                Wcn1.TYPE_PROBE_ACK -> {
                    if (incoming.packet.payload.contentEquals(punchId)) return incoming.from
                }
                Wcn1.TYPE_PROBE -> {
                    if (incoming.packet.payload.contentEquals(punchId)) {
                        probeSource = incoming.from
                        runCatching {
                            udp.send(
                                Wcn1.encode(Wcn1.TYPE_PROBE_ACK, 0, 0, 0, punchId),
                                incoming.from,
                            )
                        }
                    }
                }
                else -> Unit // 打洞期的数据包不处理（会话未建）。
            }
        }
        if (!acceptSeen) {
            log("未收到 ${peer.displayName} 的 punch_accept（Hand 可能未注册中继或不在线）")
        }
        return probeSource
    }

    /** 流通道收包：只认本路线（直连源地址/中继转发）的包，其余丢弃继续等。 */
    private fun pollStreamPacket(
        udp: NatUdpSocket,
        timeoutMs: Int,
        accept: (NatUdpSocket.Incoming) -> Boolean,
    ): ByteArray? {
        if (udp.isClosed) throw IOException("UDP socket 已关闭")
        val deadline = System.currentTimeMillis() + timeoutMs
        while (true) {
            val remaining = deadline - System.currentTimeMillis()
            if (remaining <= 0) return null
            val incoming = udp.wcn1Queue.poll(remaining, TimeUnit.MILLISECONDS)
                ?: return null
            if (accept(incoming)) return incoming.raw
            // 非本路线的包（如迟到的 PROBE_ACK、旧会话残包）丢弃。
            if (udp.isClosed) throw IOException("UDP socket 已关闭")
        }
    }
}

// WhereverCode Agent — Android
//
// 网关一包 C round2（2026-12-24）：纯 Kotlin 用户态 TUN 转发器
// （tun2socks 等价实现，无 native 组件）。把 VpnService TUN 读到
// 的 IP 包终止在本进程：TCP 流重组后按分流决策出站——NODE 经
// 本地内核 SOCKS5、DIRECT/BYPASS/豆包直连经 protect() 后的直连
// socket、REJECT 回 RST 阻断；UDP 经 SOCKS5 UDP ASSOCIATE 或
// 直连 DatagramSocket；DNS(53/UDP) 走 fake-IP 应答，使豆包等
// 域名规则在 TUN 层可命中（fake IP -> 域名反查后按域名分流，
// NODE 以域名透传 SOCKS5、直连以域名解析）。任一出站失败一律
// RST/丢弃 fail-closed，绝不把 NODE 流量改直连兜底。
//
// round3（GPT 终审返修）：protect() 返回值必查（false 即关
// socket fail-closed，防直连回环）；TCP 下行最小重传队列
// （未确认段保留、ACK 回收、RTO 重传最老段、3 dup-ACK 快重传、
// 超重试上限 RST 收敛、未确认字节上限反压上游读）。
// 边界如实：重传为最小实现（无 SACK/拥塞控制/窗口缩放，
// 通告 64K）、IPv6 扩展头/
// 分片丢弃、ICMP 丢弃计数、DoH 绕过 fake-IP 时按公网 IP 一律
// NODE。真机授权/捕获/出口验证 NOT_RUN（见 docs）。

package wherevercode.agent.core.gateway

import java.io.IOException
import java.io.InputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/** fake-IP 池：198.18.0.0/15 基准测试网段，域名 <-> fake IP。 */
class GatewayFakeIpPool(private val capacity: Int = 4096) {
    private val lock = Any()
    private val byDomain = LinkedHashMap<String, String>()
    private val byIp = HashMap<String, String>()
    private var next = 1

    fun allocate(domain: String): String {
        val d = domain.lowercase().trimEnd('.')
        synchronized(lock) {
            byDomain[d]?.let { return it }
            if (byDomain.size >= capacity) {
                val eldest = byDomain.entries.first()
                byDomain.remove(eldest.key)
                byIp.remove(eldest.value)
            }
            val n = next++
            val ip = "198.18.${(n shr 8) and 0xff}.${n and 0xff}"
            byDomain[d] = ip
            byIp[ip] = d
            return ip
        }
    }

    fun domainFor(ip: String): String? = synchronized(lock) { byIp[ip] }

    fun size(): Int = synchronized(lock) { byDomain.size }
}

/** TUN IP 包解析/构造（纯逻辑，校验和含伪首部）。 */
object GatewayTunIp {
    const val PROTO_TCP = 6
    const val PROTO_UDP = 17
    const val TCP_FIN = 0x01
    const val TCP_SYN = 0x02
    const val TCP_RST = 0x04
    const val TCP_PSH = 0x08
    const val TCP_ACK = 0x10

    class Packet(
        val version: Int,
        val protocol: Int,
        val src: ByteArray,
        val dst: ByteArray,
        val srcHost: String,
        val dstHost: String,
        val srcPort: Int,
        val dstPort: Int,
        val tcpSeq: Long,
        val tcpAck: Long,
        val tcpFlags: Int,
        val payload: ByteArray,
    )

    fun parse(bytes: ByteArray, length: Int): Packet? {
        if (length < 1 || length > bytes.size) return null
        return when ((bytes[0].toInt() shr 4) and 0x0f) {
            4 -> parseV4(bytes, length)
            6 -> parseV6(bytes, length)
            else -> null
        }
    }

    private fun parseV4(b: ByteArray, length: Int): Packet? {
        val ihl = (b[0].toInt() and 0x0f) * 4
        if (ihl < 20 || length < ihl) return null
        val total = u16(b, 2)
        if (total < ihl || total > length) return null
        val frag = u16(b, 6)
        if (frag and 0x3fff != 0) return null // 分片丢弃
        val proto = b[9].toInt() and 0xff
        val src = b.copyOfRange(12, 16)
        val dst = b.copyOfRange(16, 20)
        return transport(4, proto, src, dst, b, ihl, total)
    }

    private fun parseV6(b: ByteArray, length: Int): Packet? {
        if (length < 40) return null
        val payloadLen = u16(b, 4)
        val total = 40 + payloadLen
        if (total > length) return null
        val proto = b[6].toInt() and 0xff
        if (proto != PROTO_TCP && proto != PROTO_UDP) return null
        val src = b.copyOfRange(8, 24)
        val dst = b.copyOfRange(24, 40)
        return transport(6, proto, src, dst, b, 40, total)
    }

    private fun transport(
        version: Int, proto: Int, src: ByteArray, dst: ByteArray,
        b: ByteArray, off: Int, total: Int,
    ): Packet? {
        if (proto != PROTO_TCP && proto != PROTO_UDP) return null
        if (total < off + 8) return null
        val srcPort = u16(b, off)
        val dstPort = u16(b, off + 2)
        var seq = 0L
        var ack = 0L
        var flags = 0
        val payloadOff: Int
        if (proto == PROTO_TCP) {
            if (total < off + 20) return null
            seq = u32(b, off + 4)
            ack = u32(b, off + 8)
            val dataOff = ((b[off + 12].toInt() shr 4) and 0x0f) * 4
            if (dataOff < 20 || off + dataOff > total) return null
            flags = b[off + 13].toInt() and 0x3f
            payloadOff = off + dataOff
        } else {
            val udpLen = u16(b, off + 4)
            if (udpLen < 8 || off + udpLen > total) return null
            payloadOff = off + 8
            val end = off + udpLen
            return Packet(
                version, proto, src, dst, hostOf(src), hostOf(dst),
                srcPort, dstPort, 0, 0, 0, b.copyOfRange(payloadOff, end),
            )
        }
        return Packet(
            version, proto, src, dst, hostOf(src), hostOf(dst),
            srcPort, dstPort, seq, ack, flags,
            b.copyOfRange(payloadOff, total),
        )
    }

    fun hostOf(addr: ByteArray): String =
        InetAddress.getByAddress(addr).hostAddress ?: ""

    fun addrBytes(host: String): ByteArray? =
        runCatching { InetAddress.getByName(host).address }.getOrNull()

    private val ipId = AtomicInteger(1)

    /** 构造 IP 包（v4 带首部校验和；TCP/UDP 校验和在段构造时算）。 */
    fun build(
        version: Int, proto: Int, src: ByteArray, dst: ByteArray,
        segment: ByteArray,
    ): ByteArray {
        return if (version == 4) {
            val total = 20 + segment.size
            val out = ByteArray(total)
            out[0] = 0x45
            put16(out, 2, total)
            put16(out, 4, ipId.getAndIncrement() and 0xffff)
            put16(out, 6, 0x4000) // DF
            out[8] = 64
            out[9] = proto.toByte()
            src.copyInto(out, 12)
            dst.copyInto(out, 16)
            put16(out, 10, checksum(out, 0, 20))
            segment.copyInto(out, 20)
            out
        } else {
            val out = ByteArray(40 + segment.size)
            out[0] = 0x60
            put16(out, 4, segment.size)
            out[6] = proto.toByte()
            out[7] = 64
            src.copyInto(out, 8)
            dst.copyInto(out, 24)
            segment.copyInto(out, 40)
            out
        }
    }

    fun tcpSegment(
        version: Int, src: ByteArray, dst: ByteArray,
        srcPort: Int, dstPort: Int, seq: Long, ack: Long, flags: Int,
        payload: ByteArray, mss: Int? = null,
    ): ByteArray {
        val optLen = if (mss != null) 4 else 0
        val headLen = 20 + optLen
        val seg = ByteArray(headLen + payload.size)
        put16(seg, 0, srcPort)
        put16(seg, 2, dstPort)
        put32(seg, 4, seq)
        put32(seg, 8, ack)
        seg[12] = ((headLen / 4) shl 4).toByte()
        seg[13] = flags.toByte()
        put16(seg, 14, 65535)
        if (mss != null) {
            seg[20] = 2
            seg[21] = 4
            put16(seg, 22, mss)
        }
        payload.copyInto(seg, headLen)
        put16(seg, 16, transportChecksum(version, PROTO_TCP, src, dst, seg))
        return seg
    }

    fun udpSegment(
        version: Int, src: ByteArray, dst: ByteArray,
        srcPort: Int, dstPort: Int, payload: ByteArray,
    ): ByteArray {
        val seg = ByteArray(8 + payload.size)
        put16(seg, 0, srcPort)
        put16(seg, 2, dstPort)
        put16(seg, 4, seg.size)
        payload.copyInto(seg, 8)
        var sum = transportChecksum(version, PROTO_UDP, src, dst, seg)
        if (sum == 0) sum = 0xffff
        put16(seg, 6, sum)
        return seg
    }

    fun transportChecksum(
        version: Int, proto: Int, src: ByteArray, dst: ByteArray,
        segment: ByteArray,
    ): Int {
        var sum = 0L
        sum += words(src)
        sum += words(dst)
        sum += if (version == 4) {
            (proto.toLong() shl 0) + segment.size
        } else {
            segment.size.toLong() + proto
        }
        sum += words(segment)
        while (sum shr 16 != 0L) sum = (sum and 0xffff) + (sum shr 16)
        return (sum.inv() and 0xffff).toInt()
    }

    fun checksum(b: ByteArray, off: Int, len: Int): Int {
        var sum = words(b.copyOfRange(off, off + len))
        while (sum shr 16 != 0L) sum = (sum and 0xffff) + (sum shr 16)
        return (sum.inv() and 0xffff).toInt()
    }

    private fun words(b: ByteArray): Long {
        var sum = 0L
        var i = 0
        while (i + 1 < b.size) {
            sum += ((b[i].toInt() and 0xff) shl 8) or (b[i + 1].toInt() and 0xff)
            i += 2
        }
        if (i < b.size) sum += (b[i].toInt() and 0xff) shl 8
        return sum
    }

    fun u16(b: ByteArray, off: Int): Int =
        ((b[off].toInt() and 0xff) shl 8) or (b[off + 1].toInt() and 0xff)

    fun u32(b: ByteArray, off: Int): Long =
        ((b[off].toLong() and 0xff) shl 24) or
            ((b[off + 1].toLong() and 0xff) shl 16) or
            ((b[off + 2].toLong() and 0xff) shl 8) or
            (b[off + 3].toLong() and 0xff)

    fun put16(b: ByteArray, off: Int, v: Int) {
        b[off] = (v shr 8).toByte()
        b[off + 1] = v.toByte()
    }

    fun put32(b: ByteArray, off: Int, v: Long) {
        b[off] = (v shr 24).toByte()
        b[off + 1] = (v shr 16).toByte()
        b[off + 2] = (v shr 8).toByte()
        b[off + 3] = v.toByte()
    }
}

/** DNS fake-IP 应答构造（单 question；A 给 fake IP，AAAA 空应答促 v4）。 */
object GatewayFakeIpDns {
    class Query(val domain: String, val qtype: Int, val questionEnd: Int)

    fun parseQuery(data: ByteArray): Query? {
        if (data.size < 12) return null
        val qd = GatewayTunIp.u16(data, 4)
        if (qd < 1) return null
        var off = 12
        val labels = mutableListOf<String>()
        while (true) {
            if (off >= data.size) return null
            val len = data[off].toInt() and 0xff
            if (len == 0) {
                off++
                break
            }
            if (len and 0xc0 != 0 || off + 1 + len > data.size) return null
            labels.add(String(data, off + 1, len, Charsets.UTF_8))
            off += 1 + len
        }
        if (off + 4 > data.size) return null
        val qtype = GatewayTunIp.u16(data, off)
        return Query(labels.joinToString("."), qtype, off + 4)
    }

    fun buildResponse(query: ByteArray, q: Query, fakeIp: String?): ByteArray {
        val answer = if (q.qtype == 1 && fakeIp != null) 16 else 0
        val out = ByteArray(q.questionEnd + answer)
        query.copyInto(out, 0, 0, q.questionEnd)
        // flags: QR=1 RD/RA=1 RCODE=0；qd=1 an=answer?1:0 ns/ar=0
        out[2] = 0x81.toByte()
        out[3] = 0x80.toByte()
        GatewayTunIp.put16(out, 4, 1)
        GatewayTunIp.put16(out, 6, if (answer > 0) 1 else 0)
        GatewayTunIp.put16(out, 8, 0)
        GatewayTunIp.put16(out, 10, 0)
        if (answer > 0 && fakeIp != null) {
            var off = q.questionEnd
            out[off] = 0xc0.toByte()
            out[off + 1] = 0x0c
            GatewayTunIp.put16(out, off + 2, 1) // A
            GatewayTunIp.put16(out, off + 4, 1) // IN
            GatewayTunIp.put32(out, off + 6, 60) // TTL
            GatewayTunIp.put16(out, off + 10, 4)
            val ip = GatewayTunIp.addrBytes(fakeIp) ?: ByteArray(4)
            ip.copyInto(out, off + 12)
            off += 16
        }
        return out
    }
}

/** UDP 出站传输（直连或 SOCKS5 UDP ASSOCIATE），receive 阻塞。 */
interface GatewayUdpTransport {
    fun send(payload: ByteArray)
    fun receive(): ByteArray?
    fun close()
}

/**
 * 用户态 TUN 转发器。writePacket 写回 TUN；dialTcp/dialUdp 按
 * 路由出站（测试可注入假实现）；routeDecide 默认走分流策略。
 */
class GatewayTunForwarder(
    private val writePacket: (ByteArray) -> Unit,
    private val dialTcp: (GatewayRoute, String, Int) -> Socket,
    private val dialUdp: (GatewayRoute, String, Int) -> GatewayUdpTransport,
    private val routeDecide: (String) -> GatewayRoute =
        { GatewayTunPolicy.tunRoute(it) },
    val fakeIpPool: GatewayFakeIpPool = GatewayFakeIpPool(),
    private val retransmitRtoMs: Long = 1_000,
    private val maxRetransmits: Int = 8,
) {
    val tcpOpened = AtomicLong(0)
    val tcpRejected = AtomicLong(0)
    val tcpDialFailed = AtomicLong(0)
    val udpOpened = AtomicLong(0)
    val dnsQueries = AtomicLong(0)
    val dropped = AtomicLong(0)
    val bytesToUpstream = AtomicLong(0)
    val bytesToTun = AtomicLong(0)
    val tcpRetransmits = AtomicLong(0)
    val tcpRetransmitTimeouts = AtomicLong(0)

    private val running = AtomicBoolean(true)
    private val writeLock = Any()
    private val pool = Executors.newCachedThreadPool { r ->
        Thread(r, "gateway-tun-fwd").apply { isDaemon = true }
    }
    private val tcpFlows = ConcurrentHashMap<String, TcpFlow>()
    private val tcpPending = ConcurrentHashMap.newKeySet<String>()
    private val udpFlows = ConcurrentHashMap<String, UdpFlow>()
    private val isnCounter = AtomicInteger(0x10000000)
    private val retransmitScheduler =
        Executors.newSingleThreadScheduledExecutor { r ->
            Thread(r, "gateway-tun-retransmit").apply { isDaemon = true }
        }

    init {
        val interval = (retransmitRtoMs / 2).coerceIn(20, 250)
        retransmitScheduler.scheduleWithFixedDelay(
            { runCatching { retransmitScan() } },
            interval, interval, TimeUnit.MILLISECONDS,
        )
    }

    private class TcpFlow(
        val key: String,
        val pkt: GatewayTunIp.Packet,
        val socket: Socket,
        val clientIsn: Long,
        val serverIsn: Long,
    ) {
        @Volatile var clientNext: Long = clientIsn + 1
        @Volatile var serverNext: Long = serverIsn + 1
        @Volatile var clientFin = false
        @Volatile var serverFin = false
        val lock = Any()
        // 下行未确认段（flow.lock 内访问）：ACK 回收、RTO 重传。
        val unacked = ArrayDeque<UnackedSegment>()
        @Volatile var unackedBytes: Long = 0
        var lastClientAck: Long = serverIsn + 1
        var dupAckCount: Int = 0
    }

    private class UnackedSegment(
        var seq: Long,
        var payload: ByteArray,
        val fin: Boolean,
    ) {
        var lastSentMs: Long = System.currentTimeMillis()
        var retries: Int = 0
        val endSeq: Long
            get() = seq + payload.size + if (fin) 1 else 0
    }

    private class UdpFlow(
        val key: String,
        val pkt: GatewayTunIp.Packet,
        val transport: GatewayUdpTransport,
    )

    fun handle(bytes: ByteArray, length: Int) {
        if (!running.get()) return
        val pkt = GatewayTunIp.parse(bytes, length)
        if (pkt == null) {
            dropped.incrementAndGet()
            return
        }
        when (pkt.protocol) {
            GatewayTunIp.PROTO_TCP -> handleTcp(pkt)
            GatewayTunIp.PROTO_UDP -> handleUdp(pkt)
            else -> dropped.incrementAndGet()
        }
    }

    private fun keyOf(p: GatewayTunIp.Packet): String =
        "${p.srcHost}:${p.srcPort}->${p.dstHost}:${p.dstPort}"

    private fun effectiveHost(p: GatewayTunIp.Packet): String =
        fakeIpPool.domainFor(p.dstHost) ?: p.dstHost

    // ---- TCP ----

    private fun handleTcp(p: GatewayTunIp.Packet) {
        val key = keyOf(p)
        val flow = tcpFlows[key]
        if (flow == null) {
            if (p.tcpFlags and GatewayTunIp.TCP_SYN != 0 &&
                p.tcpFlags and GatewayTunIp.TCP_ACK == 0
            ) {
                if (!tcpPending.add(key)) return // SYN 重传，拨号中
                pool.execute { openTcp(key, p) }
            } else {
                sendRst(p)
            }
            return
        }
        if (p.tcpFlags and GatewayTunIp.TCP_RST != 0) {
            closeTcp(flow)
            return
        }
        if (p.tcpFlags and GatewayTunIp.TCP_SYN != 0 &&
            p.tcpSeq == flow.clientIsn
        ) {
            sendTcp(flow, GatewayTunIp.TCP_SYN or GatewayTunIp.TCP_ACK,
                flow.serverIsn, flow.clientNext, ByteArray(0), mss = 1280)
            return
        }
        synchronized(flow.lock) {
            if (p.tcpFlags and GatewayTunIp.TCP_ACK != 0) {
                processClientAck(flow, p.tcpAck)
            }
            var seq = p.tcpSeq
            var payload = p.payload
            if (payload.isNotEmpty()) {
                val expected = flow.clientNext
                when {
                    seq + payload.size <= expected -> {
                        // 全重传：只回 ACK
                    }
                    seq < expected -> {
                        val trim = (expected - seq).toInt()
                        payload = payload.copyOfRange(trim, payload.size)
                        seq = expected
                        writeUpstream(flow, payload)
                    }
                    seq == expected -> writeUpstream(flow, payload)
                    else -> {
                        // 乱序缺口：丢弃并 dup-ACK 期望序号促重传
                        dropped.incrementAndGet()
                    }
                }
            }
            val finSeq = p.tcpSeq + p.payload.size
            if (p.tcpFlags and GatewayTunIp.TCP_FIN != 0 &&
                finSeq == flow.clientNext && !flow.clientFin
            ) {
                flow.clientFin = true
                flow.clientNext += 1
                runCatching { flow.socket.shutdownOutput() }
            }
            sendTcp(flow, GatewayTunIp.TCP_ACK, flow.serverNext,
                flow.clientNext, ByteArray(0))
            if (flow.clientFin && flow.serverFin &&
                flow.unacked.isEmpty()
            ) {
                closeTcp(flow)
            }
        }
    }

    /** 客户端 ACK 回收未确认段；3 dup-ACK 快重传最老段。须持 flow.lock。 */
    private fun processClientAck(flow: TcpFlow, ack: Long) {
        if (ack > flow.serverNext) return // 未来 ACK 不可信，忽略
        if (ack <= flow.lastClientAck) {
            if (ack == flow.lastClientAck && flow.unacked.isNotEmpty()) {
                flow.dupAckCount++
                if (flow.dupAckCount >= 3) {
                    flow.dupAckCount = 0
                    retransmitSegment(flow, flow.unacked.first())
                }
            }
            return
        }
        flow.lastClientAck = ack
        flow.dupAckCount = 0
        while (flow.unacked.isNotEmpty()) {
            val seg = flow.unacked.first()
            when {
                seg.endSeq <= ack -> {
                    flow.unacked.removeFirst()
                    flow.unackedBytes -= seg.payload.size
                }
                ack > seg.seq -> {
                    // 部分确认：裁掉已确认前缀，余段保留待重传。
                    val trim = (ack - seg.seq).toInt()
                        .coerceAtMost(seg.payload.size)
                    seg.payload = seg.payload.copyOfRange(
                        trim, seg.payload.size,
                    )
                    seg.seq = ack
                    flow.unackedBytes -= trim
                    break
                }
                else -> break
            }
        }
        if (flow.clientFin && flow.serverFin && flow.unacked.isEmpty()) {
            closeTcp(flow)
        }
    }

    /** 重传一段未确认数据/FIN。须持 flow.lock。 */
    private fun retransmitSegment(flow: TcpFlow, seg: UnackedSegment) {
        seg.retries++
        seg.lastSentMs = System.currentTimeMillis()
        tcpRetransmits.incrementAndGet()
        var flags = GatewayTunIp.TCP_ACK
        if (seg.payload.isNotEmpty()) flags = flags or GatewayTunIp.TCP_PSH
        if (seg.fin) flags = flags or GatewayTunIp.TCP_FIN
        sendTcp(flow, flags, seg.seq, flow.clientNext, seg.payload)
    }

    /** RTO 扫描：最老未确认段超时重传，超上限 RST 收敛关流。 */
    private fun retransmitScan() {
        if (!running.get()) return
        val now = System.currentTimeMillis()
        for (flow in tcpFlows.values) {
            var timedOut = false
            synchronized(flow.lock) {
                val seg = flow.unacked.firstOrNull()
                if (seg != null &&
                    now - seg.lastSentMs >= retransmitRtoMs
                ) {
                    if (seg.retries >= maxRetransmits) {
                        timedOut = true
                    } else {
                        retransmitSegment(flow, seg)
                    }
                }
            }
            if (timedOut) {
                tcpRetransmitTimeouts.incrementAndGet()
                synchronized(flow.lock) {
                    sendTcp(flow,
                        GatewayTunIp.TCP_RST or GatewayTunIp.TCP_ACK,
                        flow.serverNext, flow.clientNext, ByteArray(0))
                }
                closeTcp(flow)
            }
        }
    }

    private fun writeUpstream(flow: TcpFlow, payload: ByteArray) {
        try {
            flow.socket.getOutputStream().write(payload)
            flow.socket.getOutputStream().flush()
            flow.clientNext += payload.size
            bytesToUpstream.addAndGet(payload.size.toLong())
        } catch (_: Exception) {
            closeTcp(flow)
        }
    }

    private fun openTcp(key: String, p: GatewayTunIp.Packet) {
        try {
            val host = effectiveHost(p)
            val route = routeDecide(host)
            if (route == GatewayRoute.REJECT) {
                tcpRejected.incrementAndGet()
                sendRst(p)
                return
            }
            val socket = try {
                dialTcp(route, host, p.dstPort)
            } catch (_: Exception) {
                tcpDialFailed.incrementAndGet()
                sendRst(p) // fail-closed：NODE 失败不改直连
                return
            }
            if (!running.get()) {
                runCatching { socket.close() }
                return
            }
            val flow = TcpFlow(
                key, p, socket, p.tcpSeq,
                isnCounter.getAndAdd(0x10000).toLong() and 0xffffffffL,
            )
            tcpFlows[key] = flow
            tcpOpened.incrementAndGet()
            sendTcp(flow, GatewayTunIp.TCP_SYN or GatewayTunIp.TCP_ACK,
                flow.serverIsn, flow.clientNext, ByteArray(0), mss = 1280)
            pool.execute { tcpUpstreamLoop(flow) }
        } finally {
            tcpPending.remove(key)
        }
    }

    private fun tcpUpstreamLoop(flow: TcpFlow) {
        val input: InputStream = try {
            flow.socket.getInputStream()
        } catch (_: Exception) {
            closeTcp(flow)
            return
        }
        val buf = ByteArray(1200)
        try {
            while (running.get()) {
                // 未确认字节达上限先反压：停读上游，等 ACK 回收。
                if (flow.unackedBytes > MAX_UNACKED_BYTES) {
                    Thread.sleep(20)
                    continue
                }
                val n = input.read(buf)
                if (n < 0) break
                if (n == 0) continue
                val data = buf.copyOf(n)
                synchronized(flow.lock) {
                    flow.unacked.addLast(
                        UnackedSegment(flow.serverNext, data, fin = false),
                    )
                    flow.unackedBytes += n
                    sendTcp(flow,
                        GatewayTunIp.TCP_PSH or GatewayTunIp.TCP_ACK,
                        flow.serverNext, flow.clientNext, data)
                    flow.serverNext += n
                    bytesToTun.addAndGet(n.toLong())
                }
            }
        } catch (_: Exception) {
            // 上游断开走 FIN/RST 收尾
        }
        synchronized(flow.lock) {
            if (!flow.serverFin && tcpFlows.containsKey(flow.key)) {
                flow.serverFin = true
                flow.unacked.addLast(
                    UnackedSegment(flow.serverNext, ByteArray(0), fin = true),
                )
                sendTcp(flow, GatewayTunIp.TCP_FIN or GatewayTunIp.TCP_ACK,
                    flow.serverNext, flow.clientNext, ByteArray(0))
                flow.serverNext += 1
            }
            if (flow.clientFin && flow.unacked.isEmpty()) closeTcp(flow)
        }
    }

    private fun closeTcp(flow: TcpFlow) {
        tcpFlows.remove(flow.key)
        runCatching { flow.socket.close() }
    }

    private fun sendTcp(
        flow: TcpFlow, flags: Int, seq: Long, ack: Long,
        payload: ByteArray, mss: Int? = null,
    ) {
        val p = flow.pkt
        val seg = GatewayTunIp.tcpSegment(
            p.version, p.dst, p.src, p.dstPort, p.srcPort,
            seq and 0xffffffffL, ack and 0xffffffffL, flags, payload, mss,
        )
        write(GatewayTunIp.build(p.version, GatewayTunIp.PROTO_TCP,
            p.dst, p.src, seg))
    }

    private fun sendRst(p: GatewayTunIp.Packet) {
        val ack = p.tcpSeq + p.payload.size +
            if (p.tcpFlags and (GatewayTunIp.TCP_SYN or GatewayTunIp.TCP_FIN) != 0) 1 else 0
        val seg = GatewayTunIp.tcpSegment(
            p.version, p.dst, p.src, p.dstPort, p.srcPort,
            if (p.tcpFlags and GatewayTunIp.TCP_ACK != 0) p.tcpAck else 0,
            ack and 0xffffffffL,
            GatewayTunIp.TCP_RST or GatewayTunIp.TCP_ACK, ByteArray(0),
        )
        write(GatewayTunIp.build(p.version, GatewayTunIp.PROTO_TCP,
            p.dst, p.src, seg))
    }

    // ---- UDP / DNS ----

    private fun handleUdp(p: GatewayTunIp.Packet) {
        if (p.dstPort == 53) {
            handleDns(p)
            return
        }
        if (p.dstPort == 5353 || p.dstHost.endsWith(".255")) {
            dropped.incrementAndGet() // mDNS/广播不转发
            return
        }
        val key = keyOf(p)
        var flow = udpFlows[key]
        if (flow == null) {
            if (udpFlows.size >= 256) {
                dropped.incrementAndGet()
                return
            }
            val host = effectiveHost(p)
            val route = routeDecide(host)
            if (route == GatewayRoute.REJECT) {
                tcpRejected.incrementAndGet()
                dropped.incrementAndGet()
                return
            }
            val transport = try {
                dialUdp(route, host, p.dstPort)
            } catch (_: Exception) {
                tcpDialFailed.incrementAndGet()
                dropped.incrementAndGet() // fail-closed 不直连兜底
                return
            }
            flow = UdpFlow(key, p, transport)
            udpFlows[key] = flow
            udpOpened.incrementAndGet()
            val f = flow
            pool.execute { udpLoop(f) }
        }
        try {
            flow.transport.send(p.payload)
            bytesToUpstream.addAndGet(p.payload.size.toLong())
        } catch (_: Exception) {
            udpFlows.remove(key)
            runCatching { flow.transport.close() }
        }
    }

    private fun udpLoop(flow: UdpFlow) {
        try {
            while (running.get()) {
                val data = flow.transport.receive() ?: break
                val p = flow.pkt
                val seg = GatewayTunIp.udpSegment(
                    p.version, p.dst, p.src, p.dstPort, p.srcPort, data,
                )
                write(GatewayTunIp.build(p.version, GatewayTunIp.PROTO_UDP,
                    p.dst, p.src, seg))
                bytesToTun.addAndGet(data.size.toLong())
            }
        } catch (_: Exception) {
            // 传输关闭即结束
        } finally {
            udpFlows.remove(flow.key)
            runCatching { flow.transport.close() }
        }
    }

    private fun handleDns(p: GatewayTunIp.Packet) {
        val q = GatewayFakeIpDns.parseQuery(p.payload)
        if (q == null) {
            dropped.incrementAndGet()
            return
        }
        dnsQueries.incrementAndGet()
        val route = routeDecide(q.domain)
        val fakeIp = if (q.qtype == 1 && route != GatewayRoute.REJECT) {
            fakeIpPool.allocate(q.domain)
        } else {
            null
        }
        val resp = GatewayFakeIpDns.buildResponse(p.payload, q, fakeIp)
        val seg = GatewayTunIp.udpSegment(
            p.version, p.dst, p.src, p.dstPort, p.srcPort, resp,
        )
        write(GatewayTunIp.build(p.version, GatewayTunIp.PROTO_UDP,
            p.dst, p.src, seg))
    }

    private fun write(packet: ByteArray) {
        synchronized(writeLock) {
            runCatching { writePacket(packet) }
        }
    }

    fun diagnosticsLines(): List<String> = listOf(
        "转发器（用户态 tun2socks 等价）：TCP 开=${tcpOpened.get()} " +
            "UDP 开=${udpOpened.get()} REJECT=${tcpRejected.get()} " +
            "拨号失败=${tcpDialFailed.get()} 丢弃=${dropped.get()}",
        "fake-IP DNS：查询=${dnsQueries.get()} 池=${fakeIpPool.size()}；" +
            "上行字节=${bytesToUpstream.get()} 下行字节=${bytesToTun.get()}",
        "活动流：TCP=${tcpFlows.size} UDP=${udpFlows.size}；" +
            "TCP 重传=${tcpRetransmits.get()} " +
            "重传超时关流=${tcpRetransmitTimeouts.get()}",
    )

    fun close() {
        running.set(false)
        tcpFlows.values.forEach { runCatching { it.socket.close() } }
        tcpFlows.clear()
        udpFlows.values.forEach { runCatching { it.transport.close() } }
        udpFlows.clear()
        retransmitScheduler.shutdownNow()
        pool.shutdownNow()
    }

    private companion object {
        const val MAX_UNACKED_BYTES: Long = 256L * 1024
    }
}

/**
 * SOCKS5 UDP 回包校验（RFC 1928 §7）：RSV 两字节必须为 0，
 * FRAG 必须为 0（不支持分片重组，非 0 一律丢弃），封装来源
 * 端口必须等于目标端口；来源主机可判定时（域名对域名、IP
 * 字面对 IP）必须相等。目标为域名而 relay 回已解析 IP 时
 * 无法核对主机，只核端口——外层 relay 来源端点另行校验。
 * 任一不合返回 null（调用方丢弃并继续等下一包）。
 */
object GatewaySocksUdpReply {
    fun parse(data: ByteArray, expectedHost: String, expectedPort: Int): ByteArray? {
        if (data.size < 4) return null
        if (data[0].toInt() != 0 || data[1].toInt() != 0) return null // RSV
        if (data[2].toInt() != 0) return null // FRAG：不重组，丢弃
        var off = 3
        val srcHost: String
        when (data[off].toInt() and 0xff) {
            0x01 -> {
                if (data.size < off + 1 + 4 + 2) return null
                srcHost = InetAddress.getByAddress(
                    data.copyOfRange(off + 1, off + 5),
                ).hostAddress ?: return null
                off += 1 + 4
            }
            0x03 -> {
                if (data.size < off + 2) return null
                val len = data[off + 1].toInt() and 0xff
                if (len == 0 || data.size < off + 2 + len + 2) return null
                srcHost = String(
                    data.copyOfRange(off + 2, off + 2 + len),
                    Charsets.UTF_8,
                )
                off += 2 + len
            }
            0x04 -> {
                if (data.size < off + 1 + 16 + 2) return null
                srcHost = InetAddress.getByAddress(
                    data.copyOfRange(off + 1, off + 17),
                ).hostAddress ?: return null
                off += 1 + 16
            }
            else -> return null
        }
        val srcPort = GatewayTunIp.u16(data, off)
        off += 2
        if (srcPort != expectedPort) return null
        if (!hostMatches(srcHost, expectedHost)) return null
        return data.copyOfRange(off, data.size)
    }

    /** 只认 IP 字面，不做 DNS 解析（校验路径禁止出网查询）。 */
    private fun ipLiteralBytes(host: String): ByteArray? {
        if (host.contains(':')) {
            return runCatching {
                InetAddress.getByName(host).address
            }.getOrNull()?.takeIf { it.size == 16 }
        }
        val parts = host.split('.')
        if (parts.size != 4) return null
        val out = ByteArray(4)
        for (i in 0 until 4) {
            val v = parts[i].toIntOrNull() ?: return null
            if (v !in 0..255 || parts[i].isEmpty()) return null
            out[i] = v.toByte()
        }
        return out
    }

    private fun hostMatches(src: String, expected: String): Boolean {
        if (src.equals(expected, ignoreCase = true)) return true
        val srcIp = ipLiteralBytes(src)
        val expIp = ipLiteralBytes(expected)
        // 两边都是 IP 字面：字节相等才算同源；目标域名+回包 IP
        // 无法核对（relay 已解析），放行靠端口+relay 来源校验。
        if (srcIp != null && expIp != null) return srcIp.contentEquals(expIp)
        if (srcIp == null && expIp == null) return false // 域名对域名已比过
        return expIp == null
    }
}

/** 默认出站拨号：NODE 经内核 SOCKS5，其余直连（先 protect 防环）。 */
object GatewayTunDialers {
    fun tcp(
        corePortProvider: () -> Int?,
        protect: (Socket) -> Boolean,
    ): (GatewayRoute, String, Int) -> Socket = { route, host, port ->
        if (route == GatewayRoute.NODE) {
            val corePort = corePortProvider()
                ?: throw IOException("内核 SOCKS 未就绪，NODE fail-closed")
            val socket = Socket()
            try {
                socket.connect(InetSocketAddress("127.0.0.1", corePort), 10_000)
                socks5Connect(socket, host, port)
                socket
            } catch (e: Exception) {
                runCatching { socket.close() }
                throw e
            }
        } else {
            val socket = Socket()
            try {
                // protect 返回 false 仍直连会回环进 TUN：关 socket
                // 抛错 fail-closed，绝不 connect 未保护 socket。
                if (!protect(socket)) {
                    throw IOException(
                        "protect(socket) 返回 false，直连防环失败 fail-closed",
                    )
                }
                socket.connect(InetSocketAddress(host, port), 10_000)
                socket
            } catch (e: Exception) {
                runCatching { socket.close() }
                throw e
            }
        }
    }

    fun udp(
        corePortProvider: () -> Int?,
        protectDatagram: (DatagramSocket) -> Boolean,
    ): (GatewayRoute, String, Int) -> GatewayUdpTransport =
        { route, host, port ->
            if (route == GatewayRoute.NODE) {
                val corePort = corePortProvider()
                    ?: throw IOException("内核 SOCKS 未就绪，NODE UDP fail-closed")
                SocksUdpTransport(corePort, host, port, protectDatagram)
            } else {
                DirectUdpTransport(host, port, protectDatagram)
            }
        }

    private fun socks5Greeting(socket: Socket) {
        val out = socket.getOutputStream()
        out.write(byteArrayOf(0x05, 0x01, 0x00))
        out.flush()
        val greet = readExactly(socket.getInputStream(), 2)
        check(greet[0] == 0x05.toByte() && greet[1] == 0x00.toByte()) {
            "SOCKS5 握手被拒"
        }
    }

    private fun addressBlock(host: String, port: Int): ByteArray {
        val ip = GatewayTunIp.addrBytes(host)
        val isIpLiteral = host.all { it.isDigit() || it == '.' } ||
            host.contains(':')
        return if (isIpLiteral && ip != null) {
            val atyp = if (ip.size == 4) 0x01 else 0x04
            byteArrayOf(atyp.toByte()) + ip +
                byteArrayOf((port shr 8).toByte(), port.toByte())
        } else {
            val hb = host.toByteArray(Charsets.UTF_8)
            require(hb.size in 1..255) { "域名过长" }
            byteArrayOf(0x03, hb.size.toByte()) + hb +
                byteArrayOf((port shr 8).toByte(), port.toByte())
        }
    }

    private fun socks5Connect(socket: Socket, host: String, port: Int) {
        socks5Greeting(socket)
        val out = socket.getOutputStream()
        out.write(byteArrayOf(0x05, 0x01, 0x00) + addressBlock(host, port))
        out.flush()
        readSocksReply(socket.getInputStream())
    }

    /** 读 SOCKS5 回复头+绑定地址，返回 (host, port)。 */
    private fun readSocksReply(input: InputStream): Pair<String, Int> {
        val head = readExactly(input, 4)
        check(head[0] == 0x05.toByte() && head[1] == 0x00.toByte()) {
            "SOCKS5 请求失败 rep=${head[1].toInt() and 0xff}"
        }
        val host = when (head[3].toInt() and 0xff) {
            0x01 -> GatewayTunIp.hostOf(readExactly(input, 4))
            0x03 -> {
                val len = readExactly(input, 1)[0].toInt() and 0xff
                String(readExactly(input, len), Charsets.UTF_8)
            }
            0x04 -> GatewayTunIp.hostOf(readExactly(input, 16))
            else -> error("SOCKS5 回复 ATYP 未知")
        }
        val portBytes = readExactly(input, 2)
        return host to GatewayTunIp.u16(portBytes, 0)
    }

    private fun readExactly(input: InputStream, n: Int): ByteArray {
        val buf = ByteArray(n)
        var off = 0
        while (off < n) {
            val r = input.read(buf, off, n - off)
            if (r < 0) throw IOException("SOCKS5 上游提前关闭")
            off += r
        }
        return buf
    }

    private class DirectUdpTransport(
        host: String, port: Int,
        protectDatagram: (DatagramSocket) -> Boolean,
    ) : GatewayUdpTransport {
        private val socket = DatagramSocket()
        private val address = InetSocketAddress(host, port)

        init {
            try {
                if (!protectDatagram(socket)) {
                    throw IOException(
                        "protect(DatagramSocket) 返回 false，" +
                            "直连防环失败 fail-closed",
                    )
                }
                socket.soTimeout = 120_000
            } catch (e: Exception) {
                runCatching { socket.close() }
                throw e
            }
        }

        override fun send(payload: ByteArray) {
            socket.send(DatagramPacket(payload, payload.size, address))
        }

        override fun receive(): ByteArray? {
            // 来源端点必须等于目标端点；伪造/串话包丢弃继续等，
            // 不结束流。address 未解析时先解析再比 IP+端口。
            val expected = InetSocketAddress(
                InetAddress.getByName(address.hostString), address.port,
            )
            while (true) {
                val buf = ByteArray(65_535)
                val packet = DatagramPacket(buf, buf.size)
                socket.receive(packet)
                if (packet.port == expected.port &&
                    packet.address == expected.address
                ) {
                    return buf.copyOf(packet.length)
                }
            }
        }

        override fun close() {
            runCatching { socket.close() }
        }
    }

    private class SocksUdpTransport(
        corePort: Int,
        private val host: String,
        private val port: Int,
        protectDatagram: (DatagramSocket) -> Boolean,
    ) : GatewayUdpTransport {
        private val control = Socket()
        private val socket = DatagramSocket()
        // 初始化任一步失败（protect=false/握手/ASSOCIATE 异常回复）
        // 都关 control + DatagramSocket 再抛，防资源泄漏与未保护发送。
        private val relay: InetSocketAddress = try {
            if (!protectDatagram(socket)) {
                throw IOException(
                    "protect(DatagramSocket) 返回 false，" +
                        "UDP 防环失败 fail-closed",
                )
            }
            socket.soTimeout = 120_000
            control.connect(InetSocketAddress("127.0.0.1", corePort), 10_000)
            socks5Greeting(control)
            val out = control.getOutputStream()
            out.write(byteArrayOf(0x05, 0x03, 0x00) +
                addressBlock("0.0.0.0", 0))
            out.flush()
            val (relayHost, relayPort) = readSocksReply(control.getInputStream())
            val effective = if (relayHost == "0.0.0.0" || relayHost == "::") {
                "127.0.0.1"
            } else {
                relayHost
            }
            InetSocketAddress(effective, relayPort)
        } catch (e: Exception) {
            runCatching { socket.close() }
            runCatching { control.close() }
            throw e
        }

        override fun send(payload: ByteArray) {
            val data = byteArrayOf(0, 0, 0) + addressBlock(host, port) + payload
            socket.send(DatagramPacket(data, data.size, relay))
        }

        override fun receive(): ByteArray? {
            // 外层来源必须是 ASSOCIATE 给的 relay 端点；内层
            // RSV/FRAG/来源端点经 GatewaySocksUdpReply 校验。
            // 不合包一律丢弃继续等，不结束流、不回 TUN。
            val expectedRelay = InetSocketAddress(
                InetAddress.getByName(relay.hostString), relay.port,
            )
            while (true) {
                val buf = ByteArray(65_535)
                val packet = DatagramPacket(buf, buf.size)
                socket.receive(packet)
                if (packet.port != expectedRelay.port ||
                    packet.address != expectedRelay.address
                ) {
                    continue
                }
                val data = buf.copyOf(packet.length)
                val payload = GatewaySocksUdpReply.parse(data, host, port)
                if (payload != null) return payload
            }
        }

        override fun close() {
            runCatching { socket.close() }
            runCatching { control.close() }
        }
    }
}

// WhereverCode Agent — Android tests
//
// 网关一包 C round2 用户态 TUN 转发器：TCP SYN/SYN-ACK/数据/
// FIN 全流程（假 TUN sink + 本地回环上游）、NODE 经 SOCKS5
// （假 SOCKS 服务器验域名透传）、REJECT 回 RST、NODE 拨号
// 失败 RST 不直连、UDP 直连回包、fake-IP DNS 应答与豆包域名
// 反查分流、校验和。假数据无密钥；真机 NOT_RUN。

package wherevercode.agent.core.gateway

import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class GatewayTunForwarderTest {

    private fun ip(s: String): ByteArray =
        InetAddress.getByName(s).address

    private fun tcpPacket(
        src: String, srcPort: Int, dst: String, dstPort: Int,
        seq: Long, ack: Long, flags: Int,
        payload: ByteArray = ByteArray(0),
    ): ByteArray {
        val seg = GatewayTunIp.tcpSegment(
            4, ip(src), ip(dst), srcPort, dstPort, seq, ack, flags, payload,
        )
        return GatewayTunIp.build(4, GatewayTunIp.PROTO_TCP, ip(src), ip(dst), seg)
    }

    private fun udpPacket(
        src: String, srcPort: Int, dst: String, dstPort: Int,
        payload: ByteArray,
    ): ByteArray {
        val seg = GatewayTunIp.udpSegment(
            4, ip(src), ip(dst), srcPort, dstPort, payload,
        )
        return GatewayTunIp.build(4, GatewayTunIp.PROTO_UDP, ip(src), ip(dst), seg)
    }

    private fun awaitPacket(
        sink: CopyOnWriteArrayList<ByteArray>,
        pred: (GatewayTunIp.Packet) -> Boolean,
    ): GatewayTunIp.Packet {
        val deadline = System.currentTimeMillis() + 5_000
        while (System.currentTimeMillis() < deadline) {
            for (raw in sink) {
                val p = GatewayTunIp.parse(raw, raw.size) ?: continue
                if (pred(p)) return p
            }
            Thread.sleep(20)
        }
        fail("超时未收到期望 TUN 回包，已收 ${sink.size} 包")
        throw AssertionError()
    }

    @Test
    fun tcpDirectFlowSynDataFin() {
        val server = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        val received = LinkedBlockingQueue<ByteArray>()
        Thread {
            val client = server.accept()
            val buf = ByteArray(64)
            val n = client.getInputStream().read(buf)
            received.put(buf.copyOf(n))
            client.getOutputStream().write("pong".toByteArray())
            client.getOutputStream().flush()
            Thread.sleep(200)
            client.close()
        }.apply { isDaemon = true; start() }

        val sink = CopyOnWriteArrayList<ByteArray>()
        val fwd = GatewayTunForwarder(
            writePacket = { sink.add(it) },
            dialTcp = { _, _, _ ->
                Socket("127.0.0.1", server.localPort)
            },
            dialUdp = { _, _, _ -> throw IOException("unused") },
            routeDecide = { GatewayRoute.DIRECT },
        )
        try {
            val syn = tcpPacket("172.19.0.2", 40000, "203.0.113.10", 443,
                seq = 1000, ack = 0, flags = GatewayTunIp.TCP_SYN)
            fwd.handle(syn, syn.size)
            val synAck = awaitPacket(sink) {
                it.tcpFlags and GatewayTunIp.TCP_SYN != 0 &&
                    it.tcpFlags and GatewayTunIp.TCP_ACK != 0
            }
            assertEquals(1001L, synAck.tcpAck)
            assertEquals("203.0.113.10", synAck.srcHost)
            assertEquals(443, synAck.srcPort)
            val serverIsn = synAck.tcpSeq

            val data = tcpPacket("172.19.0.2", 40000, "203.0.113.10", 443,
                seq = 1001, ack = serverIsn + 1,
                flags = GatewayTunIp.TCP_PSH or GatewayTunIp.TCP_ACK,
                payload = "ping".toByteArray())
            fwd.handle(data, data.size)
            val got = received.poll(5, TimeUnit.SECONDS)
            assertNotNull(got)
            assertEquals("ping", String(got!!, Charsets.UTF_8))

            val pong = awaitPacket(sink) {
                String(it.payload, Charsets.UTF_8) == "pong"
            }
            assertEquals(serverIsn + 1, pong.tcpSeq)
            assertEquals(1005L, pong.tcpAck)
            assertEquals(1L, fwd.tcpOpened.get())
        } finally {
            fwd.close()
            server.close()
        }
    }

    @Test
    fun tcpNodeViaSocks5DomainPassthrough() {
        // 假 SOCKS5 服务器：记录 CONNECT 域名，回 200 后回显一字节。
        val socks = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        val seenDomain = LinkedBlockingQueue<String>()
        Thread {
            val client = socks.accept()
            val input = client.getInputStream()
            val out = client.getOutputStream()
            val greet = ByteArray(3)
            var off = 0
            while (off < 3) off += input.read(greet, off, 3 - off)
            out.write(byteArrayOf(0x05, 0x00)); out.flush()
            val head = ByteArray(4)
            off = 0
            while (off < 4) off += input.read(head, off, 4 - off)
            assertEquals(0x03, head[3].toInt() and 0xff) // ATYP domain
            val len = input.read()
            val domain = ByteArray(len)
            off = 0
            while (off < len) off += input.read(domain, off, len - off)
            val portBytes = ByteArray(2)
            off = 0
            while (off < 2) off += input.read(portBytes, off, 2 - off)
            seenDomain.put(String(domain, Charsets.UTF_8))
            out.write(byteArrayOf(0x05, 0x00, 0x00, 0x01, 0, 0, 0, 0, 0, 0))
            out.flush()
            Thread.sleep(300)
            client.close()
        }.apply { isDaemon = true; start() }

        val sink = CopyOnWriteArrayList<ByteArray>()
        val fwd = GatewayTunForwarder(
            writePacket = { sink.add(it) },
            dialTcp = GatewayTunDialers.tcp(
                corePortProvider = { socks.localPort },
                protect = { true },
            ),
            dialUdp = { _, _, _ -> throw IOException("unused") },
            routeDecide = { GatewayRoute.NODE },
        )
        try {
            // 先 fake-IP DNS 拿到 example.com 的 fake IP，再连它，
            // 转发器应反查域名并以域名透传 SOCKS5。
            val query = dnsQuery("example.com", 1)
            val dnsPkt = udpPacket("172.19.0.2", 53000, "172.19.0.2", 53, query)
            fwd.handle(dnsPkt, dnsPkt.size)
            val dnsResp = awaitPacket(sink) { it.srcPort == 53 }
            val fakeIp = fakeIpFromResponse(dnsResp.payload)
            assertTrue(fakeIp.startsWith("198.18."))

            val syn = tcpPacket("172.19.0.2", 40001, fakeIp, 443,
                seq = 2000, ack = 0, flags = GatewayTunIp.TCP_SYN)
            fwd.handle(syn, syn.size)
            awaitPacket(sink) {
                it.tcpFlags and GatewayTunIp.TCP_SYN != 0
            }
            assertEquals("example.com",
                seenDomain.poll(5, TimeUnit.SECONDS))
        } finally {
            fwd.close()
            socks.close()
        }
    }

    @Test
    fun tcpRejectAndNodeDialFailureReturnRstNoDirectFallback() {
        val sink = CopyOnWriteArrayList<ByteArray>()
        var directDialed = false
        val fwd = GatewayTunForwarder(
            writePacket = { sink.add(it) },
            dialTcp = { route, _, _ ->
                if (route != GatewayRoute.NODE) directDialed = true
                throw IOException("上游失败（假）")
            },
            dialUdp = { _, _, _ -> throw IOException("unused") },
            routeDecide = { host ->
                if (host == "203.0.113.99") GatewayRoute.REJECT
                else GatewayRoute.NODE
            },
        )
        try {
            val synReject = tcpPacket("172.19.0.2", 40002, "203.0.113.99", 443,
                seq = 3000, ack = 0, flags = GatewayTunIp.TCP_SYN)
            fwd.handle(synReject, synReject.size)
            val rst1 = awaitPacket(sink) {
                it.tcpFlags and GatewayTunIp.TCP_RST != 0 &&
                    it.srcHost == "203.0.113.99"
            }
            assertEquals(3001L, rst1.tcpAck)

            val synNode = tcpPacket("172.19.0.2", 40003, "203.0.113.10", 443,
                seq = 4000, ack = 0, flags = GatewayTunIp.TCP_SYN)
            fwd.handle(synNode, synNode.size)
            awaitPacket(sink) {
                it.tcpFlags and GatewayTunIp.TCP_RST != 0 &&
                    it.srcHost == "203.0.113.10"
            }
            assertEquals(1L, fwd.tcpRejected.get())
            assertEquals(1L, fwd.tcpDialFailed.get())
            assertTrue("NODE 失败不得改直连", !directDialed)
        } finally {
            fwd.close()
        }
    }

    @Test
    fun udpDirectEchoAndFakeIpDoubaoRoute() {
        val sink = CopyOnWriteArrayList<ByteArray>()
        val sent = LinkedBlockingQueue<ByteArray>()
        val replies = LinkedBlockingQueue<ByteArray>()
        val routes = CopyOnWriteArrayList<Pair<GatewayRoute, String>>()
        val fwd = GatewayTunForwarder(
            writePacket = { sink.add(it) },
            dialTcp = { _, _, _ -> throw IOException("unused") },
            dialUdp = { route, host, _ ->
                routes.add(route to host)
                object : GatewayUdpTransport {
                    override fun send(payload: ByteArray) {
                        sent.put(payload)
                        replies.put("echo".toByteArray())
                    }
                    override fun receive(): ByteArray? =
                        replies.poll(5, TimeUnit.SECONDS)
                    override fun close() {}
                }
            },
            routeDecide = { GatewayTunPolicy.tunRoute(it) },
        )
        try {
            // 豆包域名 fake-IP 后 UDP 应按域名判 DOUBAO_DIRECT。
            val query = dnsQuery("www.doubao.com", 1)
            val dnsPkt = udpPacket("172.19.0.2", 53001, "172.19.0.2", 53, query)
            fwd.handle(dnsPkt, dnsPkt.size)
            val dnsResp = awaitPacket(sink) { it.srcPort == 53 }
            val fakeIp = fakeIpFromResponse(dnsResp.payload)

            val pkt = udpPacket("172.19.0.2", 40004, fakeIp, 443,
                "hello".toByteArray())
            fwd.handle(pkt, pkt.size)
            val echo = awaitPacket(sink) {
                it.protocol == GatewayTunIp.PROTO_UDP && it.srcPort == 443
            }
            assertEquals("echo", String(echo.payload, Charsets.UTF_8))
            assertEquals("hello",
                String(sent.poll(5, TimeUnit.SECONDS)!!, Charsets.UTF_8))
            assertEquals(1, routes.size)
            assertEquals(GatewayRoute.DOUBAO_DIRECT, routes[0].first)
            assertEquals("www.doubao.com", routes[0].second)
        } finally {
            fwd.close()
        }
    }

    @Test
    fun packetChecksumsValidAndGarbageDropped() {
        val pkt = tcpPacket("172.19.0.2", 40005, "203.0.113.10", 80,
            seq = 1, ack = 0, flags = GatewayTunIp.TCP_SYN)
        // IP 首部校验和 + TCP 校验和（含伪首部）应自洽为 0。
        assertEquals(0, GatewayTunIp.checksum(pkt, 0, 20))
        val seg = pkt.copyOfRange(20, pkt.size)
        assertEquals(
            0,
            GatewayTunIp.transportChecksum(
                4, GatewayTunIp.PROTO_TCP,
                ip("172.19.0.2"), ip("203.0.113.10"), seg,
            ),
        )
        val sink = CopyOnWriteArrayList<ByteArray>()
        val fwd = GatewayTunForwarder(
            writePacket = { sink.add(it) },
            dialTcp = { _, _, _ -> throw IOException("unused") },
            dialUdp = { _, _, _ -> throw IOException("unused") },
        )
        try {
            fwd.handle(byteArrayOf(0x00, 0x01), 2)
            assertEquals(1L, fwd.dropped.get())
            assertTrue(sink.isEmpty())
        } finally {
            fwd.close()
        }
    }

    @Test
    fun coverageLinesStateBoundariesAndTailscaleConflict() {
        val lines = GatewayTunPolicy.coverageLines().joinToString("\n")
        assertTrue(lines.contains("不覆盖：本 App 非 WebView"))
        assertTrue(lines.contains("Tailscale"))
        assertTrue(lines.contains("fake-IP"))
        assertTrue(GatewayTunPolicy.FORWARDER_AVAILABLE)
        assertEquals(
            GatewayTunAction.VIA_CORE_SOCKS,
            GatewayTunPolicy.tunAction(GatewayRoute.NODE),
        )
        assertEquals(
            GatewayTunAction.DROP_FAIL_CLOSED,
            GatewayTunPolicy.tunAction(GatewayRoute.REJECT),
        )
        assertEquals(
            GatewayRoute.BYPASS,
            GatewayTunPolicy.tunRoute("fd00:7763:0:0:0:0:0:1"),
        )
    }

    private fun dnsQuery(domain: String, qtype: Int): ByteArray {
        val labels = domain.split(".")
        var size = 12 + 4 + 1
        for (label in labels) size += 1 + label.length
        val out = ByteArray(size)
        out[0] = 0x12
        out[1] = 0x34
        out[2] = 0x01 // RD
        GatewayTunIp.put16(out, 4, 1)
        var off = 12
        for (label in labels) {
            out[off] = label.length.toByte()
            label.toByteArray(Charsets.UTF_8).copyInto(out, off + 1)
            off += 1 + label.length
        }
        out[off] = 0
        GatewayTunIp.put16(out, off + 1, qtype)
        GatewayTunIp.put16(out, off + 3, 1)
        return out
    }

    private fun fakeIpFromResponse(resp: ByteArray): String {
        // answer 在末尾 16 字节，RDATA 为最后 4 字节。
        val rdata = resp.copyOfRange(resp.size - 4, resp.size)
        return InetAddress.getByAddress(rdata).hostAddress!!
    }
}

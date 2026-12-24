// WhereverCode Agent — Android tests
//
// 网关一包 C round2 用户态 TUN 转发器：TCP SYN/SYN-ACK/数据/
// FIN 全流程（假 TUN sink + 本地回环上游）、NODE 经 SOCKS5
// （假 SOCKS 服务器验域名透传）、REJECT 回 RST、NODE 拨号
// 失败 RST 不直连、UDP 直连回包、fake-IP DNS 应答与豆包域名
// 反查分流、校验和。假数据无密钥；真机 NOT_RUN。

package wherevercode.agent.core.gateway

import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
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
        assertTrue(lines.contains("实验预览"))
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

    @Test
    fun protectFalseTcpDirectFailsClosedWithoutConnect() {
        val server = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        val accepted = LinkedBlockingQueue<Socket>()
        Thread {
            runCatching { accepted.put(server.accept()) }
        }.apply { isDaemon = true; start() }
        var captured: Socket? = null
        try {
            GatewayTunDialers.tcp(
                corePortProvider = { null },
                protect = { captured = it; false },
            )(GatewayRoute.DIRECT, "127.0.0.1", server.localPort)
            fail("protect=false 必须抛错 fail-closed")
        } catch (e: IOException) {
            assertTrue(e.message!!.contains("protect"))
        } finally {
            assertNotNull(captured)
            assertTrue("protect=false 后 socket 必须已关", captured!!.isClosed)
            assertTrue(
                "不得 connect 未保护 socket",
                accepted.poll(300, TimeUnit.MILLISECONDS) == null,
            )
            server.close()
        }
    }

    @Test
    fun protectFalseUdpDirectAndSocksFailClosedSocketsClosed() {
        var directCaptured: DatagramSocket? = null
        try {
            GatewayTunDialers.udp(
                corePortProvider = { null },
                protectDatagram = { directCaptured = it; false },
            )(GatewayRoute.DIRECT, "127.0.0.1", 443)
            fail("UDP 直连 protect=false 必须抛错")
        } catch (e: IOException) {
            assertTrue(e.message!!.contains("protect"))
        }
        assertTrue(directCaptured!!.isClosed)

        var socksCaptured: DatagramSocket? = null
        try {
            GatewayTunDialers.udp(
                corePortProvider = { 9 },
                protectDatagram = { socksCaptured = it; false },
            )(GatewayRoute.NODE, "example.com", 443)
            fail("UDP SOCKS protect=false 必须抛错")
        } catch (e: IOException) {
            assertTrue(e.message!!.contains("protect"))
        }
        assertTrue(socksCaptured!!.isClosed)
    }

    /** 假 SOCKS5 UDP relay：记录封装包并回封装 echo。返回 (control 端口, 记录队列)。 */
    private fun fakeSocksUdpRelay(
        associateReplyRep: Int = 0x00,
        prefixReplies: List<ByteArray> = emptyList(),
        spoofFromOtherSocket: Boolean = false,
    ): Triple<Int, LinkedBlockingQueue<ByteArray>, LinkedBlockingQueue<Int>> {
        val relay = DatagramSocket(0, InetAddress.getByName("127.0.0.1"))
        val recorded = LinkedBlockingQueue<ByteArray>()
        Thread {
            val buf = ByteArray(2048)
            val pkt = DatagramPacket(buf, buf.size)
            relay.receive(pkt)
            recorded.put(buf.copyOf(pkt.length))
            for (bad in prefixReplies) {
                relay.send(DatagramPacket(bad, bad.size, pkt.socketAddress))
            }
            if (spoofFromOtherSocket) {
                // 非 relay 端点伪造合法封装包，必须被丢弃。
                val spoof = DatagramSocket(
                    0, InetAddress.getByName("127.0.0.1"),
                )
                val d = "example.com".toByteArray(Charsets.UTF_8)
                val fake = byteArrayOf(0, 0, 0, 0x03, d.size.toByte()) +
                    d + byteArrayOf(0x01, 0xbb.toByte()) +
                    "spoofed".toByteArray(Charsets.UTF_8)
                spoof.send(DatagramPacket(fake, fake.size, pkt.socketAddress))
                spoof.close()
            }
            val domain = "example.com".toByteArray(Charsets.UTF_8)
            val reply = byteArrayOf(0, 0, 0, 0x03, domain.size.toByte()) +
                domain + byteArrayOf(0x01, 0xbb.toByte()) +
                "echo-udp".toByteArray(Charsets.UTF_8)
            relay.send(DatagramPacket(reply, reply.size, pkt.socketAddress))
            Thread.sleep(300)
            relay.close()
        }.apply { isDaemon = true; start() }

        val socks = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        val controlEof = LinkedBlockingQueue<Int>()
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
            assertEquals(0x03, head[1].toInt() and 0xff) // UDP ASSOCIATE
            // 请求地址块：ATYP 1 + IPv4 + port（0.0.0.0:0）
            val rest = ByteArray(6)
            off = 0
            while (off < 6) off += input.read(rest, off, 6 - off)
            val relayPort = relay.localPort
            out.write(
                byteArrayOf(
                    0x05, associateReplyRep.toByte(), 0x00, 0x01,
                    127, 0, 0, 1,
                    (relayPort shr 8).toByte(), relayPort.toByte(),
                ),
            )
            out.flush()
            controlEof.put(input.read()) // control 关闭后读到 -1
            client.close()
            socks.close()
        }.apply { isDaemon = true; start() }
        return Triple(socks.localPort, recorded, controlEof)
    }

    @Test
    fun udpNodeSocks5AssociateRelayEncapsulationAndDomainReply() {
        val (corePort, recorded, _) = fakeSocksUdpRelay()
        val transport = GatewayTunDialers.udp(
            corePortProvider = { corePort },
            protectDatagram = { true },
        )(GatewayRoute.NODE, "example.com", 443)
        try {
            transport.send("hello-udp".toByteArray(Charsets.UTF_8))
            val reply = transport.receive()
            assertEquals("echo-udp", String(reply!!, Charsets.UTF_8))
            val sent = recorded.poll(5, TimeUnit.SECONDS)
            assertNotNull(sent)
            // RSV(2)+FRAG(1)=0，ATYP=3 域名，域名+端口+载荷
            assertEquals(0, sent!![0].toInt())
            assertEquals(0, sent[1].toInt())
            assertEquals(0, sent[2].toInt())
            assertEquals(0x03, sent[3].toInt() and 0xff)
            val len = sent[4].toInt() and 0xff
            assertEquals(
                "example.com",
                String(sent.copyOfRange(5, 5 + len), Charsets.UTF_8),
            )
            assertEquals(
                443,
                GatewayTunIp.u16(sent, 5 + len),
            )
            assertEquals(
                "hello-udp",
                String(
                    sent.copyOfRange(5 + len + 2, sent.size),
                    Charsets.UTF_8,
                ),
            )
        } finally {
            transport.close()
        }
    }

    @Test
    fun socksUdpReplyRejectsRsvFragAndWrongSource() {
        fun enc(
            rsv0: Int = 0, rsv1: Int = 0, frag: Int = 0,
            host: String = "example.com", port: Int = 443,
            payload: String = "ok",
        ): ByteArray {
            val d = host.toByteArray(Charsets.UTF_8)
            return byteArrayOf(
                rsv0.toByte(), rsv1.toByte(), frag.toByte(),
                0x03, d.size.toByte(),
            ) + d + byteArrayOf(
                (port shr 8).toByte(), port.toByte(),
            ) + payload.toByteArray(Charsets.UTF_8)
        }
        assertEquals(
            "ok",
            String(
                GatewaySocksUdpReply.parse(enc(), "example.com", 443)!!,
                Charsets.UTF_8,
            ),
        )
        // RSV 非 0、FRAG 非 0、来源域名/端口不符、截断：全丢。
        assertEquals(null, GatewaySocksUdpReply.parse(
            enc(rsv0 = 1), "example.com", 443))
        assertEquals(null, GatewaySocksUdpReply.parse(
            enc(rsv1 = 1), "example.com", 443))
        assertEquals(null, GatewaySocksUdpReply.parse(
            enc(frag = 1), "example.com", 443))
        assertEquals(null, GatewaySocksUdpReply.parse(
            enc(host = "evil.example"), "example.com", 443))
        assertEquals(null, GatewaySocksUdpReply.parse(
            enc(port = 53), "example.com", 443))
        assertEquals(null, GatewaySocksUdpReply.parse(
            enc().copyOf(6), "example.com", 443))
        assertEquals(null, GatewaySocksUdpReply.parse(
            byteArrayOf(0, 0, 0, 0x03), "example.com", 443))
        // IPv4 来源：目标 IP 字面须相等；目标域名回 IP 只核端口。
        val v4 = byteArrayOf(0, 0, 0, 0x01, 203.toByte(), 0, 113, 9) +
            byteArrayOf(0x01, 0xbb.toByte()) +
            "ok".toByteArray(Charsets.UTF_8)
        assertEquals(null, GatewaySocksUdpReply.parse(
            v4, "203.0.113.10", 443))
        assertEquals(
            "ok",
            String(
                GatewaySocksUdpReply.parse(v4, "203.0.113.9", 443)!!,
                Charsets.UTF_8,
            ),
        )
        assertEquals(
            "ok",
            String(
                GatewaySocksUdpReply.parse(v4, "example.com", 443)!!,
                Charsets.UTF_8,
            ),
        )
    }

    @Test
    fun udpNodeSocks5DropsBadRepliesThenAcceptsGood() {
        val d = "example.com".toByteArray(Charsets.UTF_8)
        fun enc(rsv: Int, frag: Int, port: Int, payload: String) =
            byteArrayOf(rsv.toByte(), 0, frag.toByte(), 0x03,
                d.size.toByte()) + d +
                byteArrayOf((port shr 8).toByte(), port.toByte()) +
                payload.toByteArray(Charsets.UTF_8)
        val (corePort, _, _) = fakeSocksUdpRelay(
            prefixReplies = listOf(
                enc(1, 0, 443, "bad-rsv"),
                enc(0, 1, 443, "bad-frag"),
                enc(0, 0, 53, "bad-port"),
            ),
            spoofFromOtherSocket = true,
        )
        val transport = GatewayTunDialers.udp(
            corePortProvider = { corePort },
            protectDatagram = { true },
        )(GatewayRoute.NODE, "example.com", 443)
        try {
            transport.send("hello-udp".toByteArray(Charsets.UTF_8))
            assertEquals(
                "echo-udp",
                String(transport.receive()!!, Charsets.UTF_8),
            )
        } finally {
            transport.close()
        }
    }

    @Test
    fun udpDirectDropsWrongSourceThenAcceptsGood() {
        val server = DatagramSocket(0, InetAddress.getByName("127.0.0.1"))
        val transport = GatewayTunDialers.udp(
            corePortProvider = { null },
            protectDatagram = { true },
        )(GatewayRoute.DIRECT, "127.0.0.1", server.localPort)
        try {
            transport.send("ping".toByteArray(Charsets.UTF_8))
            val buf = ByteArray(2048)
            val pkt = DatagramPacket(buf, buf.size)
            server.soTimeout = 5_000
            server.receive(pkt)
            val spoof = DatagramSocket(0, InetAddress.getByName("127.0.0.1"))
            val fake = "spoofed".toByteArray(Charsets.UTF_8)
            spoof.send(DatagramPacket(fake, fake.size, pkt.socketAddress))
            spoof.close()
            val good = "pong".toByteArray(Charsets.UTF_8)
            server.send(DatagramPacket(good, good.size, pkt.socketAddress))
            assertEquals(
                "pong",
                String(transport.receive()!!, Charsets.UTF_8),
            )
        } finally {
            transport.close()
            server.close()
        }
    }

    @Test
    fun udpNodeSocks5InitFailureClosesControlAndDatagram() {
        val (corePort, _, controlEof) =
            fakeSocksUdpRelay(associateReplyRep = 0x05)
        var captured: DatagramSocket? = null
        try {
            GatewayTunDialers.udp(
                corePortProvider = { corePort },
                protectDatagram = { captured = it; true },
            )(GatewayRoute.NODE, "example.com", 443)
            fail("ASSOCIATE 异常回复必须抛错，NODE UDP 不得直连回退")
        } catch (e: Exception) {
            assertTrue(e.message!!.contains("SOCKS5"))
        }
        assertNotNull(captured)
        assertTrue("初始化失败 DatagramSocket 必须已关", captured!!.isClosed)
        assertEquals(
            "初始化失败 control Socket 必须已关（服务端读到 EOF）",
            -1, controlEof.poll(5, TimeUnit.SECONDS),
        )
    }

    @Test
    fun tcpRetransmitsUnackedDataUntilAcked() {
        val server = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        Thread {
            val client = server.accept()
            client.getOutputStream().write("pong".toByteArray())
            client.getOutputStream().flush()
            Thread.sleep(3_000)
            client.close()
        }.apply { isDaemon = true; start() }
        val sink = CopyOnWriteArrayList<ByteArray>()
        val fwd = GatewayTunForwarder(
            writePacket = { sink.add(it) },
            dialTcp = { _, _, _ -> Socket("127.0.0.1", server.localPort) },
            dialUdp = { _, _, _ -> throw IOException("unused") },
            routeDecide = { GatewayRoute.DIRECT },
            retransmitRtoMs = 100,
            maxRetransmits = 20,
        )
        fun pongCount(): Int = sink.count { raw ->
            val p = GatewayTunIp.parse(raw, raw.size)
            p != null && String(p.payload, Charsets.UTF_8) == "pong"
        }
        try {
            val syn = tcpPacket("172.19.0.2", 40010, "203.0.113.10", 443,
                seq = 1000, ack = 0, flags = GatewayTunIp.TCP_SYN)
            fwd.handle(syn, syn.size)
            val synAck = awaitPacket(sink) {
                it.tcpFlags and GatewayTunIp.TCP_SYN != 0
            }
            val serverIsn = synAck.tcpSeq
            // 客户端不 ACK 数据：同一 seq 的 pong 应被 RTO 重传。
            val deadline = System.currentTimeMillis() + 5_000
            while (pongCount() < 2 &&
                System.currentTimeMillis() < deadline
            ) {
                Thread.sleep(20)
            }
            assertTrue("未确认 pong 必须重传，实际 ${pongCount()} 次",
                pongCount() >= 2)
            assertTrue(fwd.tcpRetransmits.get() >= 1)
            val seqs = sink.mapNotNull { raw ->
                val p = GatewayTunIp.parse(raw, raw.size)
                if (p != null &&
                    String(p.payload, Charsets.UTF_8) == "pong"
                ) p.tcpSeq else null
            }.toSet()
            assertEquals(setOf(serverIsn + 1), seqs)
            // ACK 确认后停止重传。
            val ackPkt = tcpPacket("172.19.0.2", 40010, "203.0.113.10", 443,
                seq = 1001, ack = serverIsn + 5, flags = GatewayTunIp.TCP_ACK)
            fwd.handle(ackPkt, ackPkt.size)
            Thread.sleep(250)
            val settled = pongCount()
            Thread.sleep(450)
            assertEquals("ACK 后不得再重传", settled, pongCount())
        } finally {
            fwd.close()
            server.close()
        }
    }

    @Test
    fun tcpRetransmitTimeoutSendsRstAndClosesFlow() {
        val server = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        Thread {
            val client = server.accept()
            client.getOutputStream().write("pong".toByteArray())
            client.getOutputStream().flush()
            Thread.sleep(3_000)
            client.close()
        }.apply { isDaemon = true; start() }
        val sink = CopyOnWriteArrayList<ByteArray>()
        val fwd = GatewayTunForwarder(
            writePacket = { sink.add(it) },
            dialTcp = { _, _, _ -> Socket("127.0.0.1", server.localPort) },
            dialUdp = { _, _, _ -> throw IOException("unused") },
            routeDecide = { GatewayRoute.DIRECT },
            retransmitRtoMs = 50,
            maxRetransmits = 2,
        )
        try {
            val syn = tcpPacket("172.19.0.2", 40011, "203.0.113.10", 443,
                seq = 1000, ack = 0, flags = GatewayTunIp.TCP_SYN)
            fwd.handle(syn, syn.size)
            awaitPacket(sink) { it.tcpFlags and GatewayTunIp.TCP_SYN != 0 }
            // 永不 ACK：重试耗尽后 RST 收敛关流，不无限重传。
            awaitPacket(sink) { it.tcpFlags and GatewayTunIp.TCP_RST != 0 }
            assertEquals(1L, fwd.tcpRetransmitTimeouts.get())
            assertTrue(fwd.tcpRetransmits.get() in 1..2)
        } finally {
            fwd.close()
            server.close()
        }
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

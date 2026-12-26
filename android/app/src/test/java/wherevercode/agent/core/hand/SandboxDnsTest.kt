package wherevercode.agent.core.hand

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.file.Files
import kotlin.concurrent.thread

class SandboxDnsTest {

    @Test
    fun pickUpstreamsSystemFirstFallback() {
        assertEquals(
            listOf("192.168.1.1", "223.5.5.5"),
            SandboxDns.pickUpstreams(
                listOf("192.168.1.1", "223.5.5.5", "192.168.1.1", "bad host")),
        )
        assertEquals(
            SandboxDns.FALLBACK_SERVERS,
            SandboxDns.pickUpstreams(emptyList()),
        )
        assertEquals(
            SandboxDns.FALLBACK_SERVERS,
            SandboxDns.pickUpstreams(listOf("", "not-an-ip")),
        )
    }

    @Test
    fun resolvConfWrittenUnderState() {
        val dir = Files.createTempDirectory("sandbox-dns").toFile()
        try {
            val file = SandboxDns.writeResolvConf(
                dir, listOf("192.168.1.1"))
            assertEquals(
                File(dir, "p3/etc/resolv.conf").absolutePath,
                file.absolutePath,
            )
            val text = file.readText()
            assertTrue(text.contains("nameserver 192.168.1.1"))
            assertTrue(text.contains("options timeout:3"))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun forwarderRelaysQueryAndResponse() {
        // 假上游：收到查询后回同 ID 响应（尾部加标记字节）。
        val upstream = DatagramSocket(0, InetAddress.getByName("127.0.0.1"))
        val upstreamThread = thread(isDaemon = true) {
            val buf = ByteArray(4096)
            val packet = DatagramPacket(buf, buf.size)
            upstream.receive(packet)
            val resp = packet.data.copyOf(packet.length) + byteArrayOf(0x2a)
            upstream.send(DatagramPacket(
                resp, resp.size, packet.address, packet.port))
        }
        val forwarder = DnsForwarder(
            listOf(InetSocketAddress("127.0.0.1", upstream.localPort)),
            listenPort = 0, timeoutMs = 3000,
        )
        try {
            val port = forwarder.start()
            assertTrue(port > 0)
            DatagramSocket().use { client ->
                client.soTimeout = 3000
                val query = byteArrayOf(0x12, 0x34, 0x01, 0x00, 0, 1, 0, 0)
                client.send(DatagramPacket(
                    query, query.size,
                    InetAddress.getByName("127.0.0.1"), port))
                val buf = ByteArray(4096)
                val resp = DatagramPacket(buf, buf.size)
                client.receive(resp)
                assertEquals(query.size + 1, resp.length)
                assertEquals(0x12.toByte(), resp.data[0])
                assertEquals(0x34.toByte(), resp.data[1])
                assertEquals(0x2a.toByte(), resp.data[resp.length - 1])
            }
            assertEquals(1, forwarder.forwardedCount.get())
        } finally {
            forwarder.stop()
            upstream.close()
            upstreamThread.join(1000)
        }
    }

    @Test
    fun ensureDegradesToFallbackPortWhenPrimaryBindFails() {
        // 53 is privileged for an unprivileged App (EACCES on
        // device); simulate by occupying the primary port.
        val dir = Files.createTempDirectory("sandbox-dns-fallback").toFile()
        val blocker = DatagramSocket(0, InetAddress.getByName("127.0.0.1"))
        try {
            val line = SandboxDns.ensureWithUpstreams(
                dir, listOf("192.168.1.1"),
                primaryPort = blocker.localPort, fallbackPort = 0)
            assertTrue(line, line.contains("sandbox_dns degraded"))
            assertTrue(SandboxDns.isRunning())
            assertTrue(SandboxDns.isDegraded())
            assertTrue(SandboxDns.listenPort() > 0)
            assertTrue(SandboxDns.listenPort() != blocker.localPort)
            assertTrue(File(dir, "p3/etc/resolv.conf").isFile)
            val diag = File(dir, "p3/diag.log").readText()
            assertTrue(diag.contains("event=sandbox_dns"))
            assertTrue(diag.contains("degraded=true"))
        } finally {
            SandboxDns.stop()
            blocker.close()
            dir.deleteRecursively()
        }
    }
}

package wherevercode.agent.core.hand

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
            // No waiting: the count must already be updated when
            // the response is visible to the client. Polling here
            // would mask a regression to increment-after-send.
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
            assertEquals(
                "127.0.0.1:${SandboxDns.listenPort()}",
                SandboxDns.endpointFile(dir).readText().trim())
            val diag = File(dir, "p3/diag.log").readText()
            assertTrue(diag.contains("event=sandbox_dns"))
            assertTrue(diag.contains("degraded=true"))
        } finally {
            SandboxDns.stop()
            blocker.close()
            dir.deleteRecursively()
        }
    }

    @Test
    fun degradedHighPortForwardsUdpQueryAndResponse() {
        // End to end on the degraded path: primary port occupied
        // (simulating EACCES on 53), query sent to the actual
        // high-port endpoint must reach the upstream and the
        // response must come back with the query ID intact.
        val dir = Files.createTempDirectory("sandbox-dns-e2e").toFile()
        val blocker = DatagramSocket(0, InetAddress.getByName("127.0.0.1"))
        val upstream = DatagramSocket(0, InetAddress.getByName("127.0.0.1"))
        val upstreamThread = thread(isDaemon = true) {
            val buf = ByteArray(4096)
            val packet = DatagramPacket(buf, buf.size)
            upstream.receive(packet)
            val resp = packet.data.copyOf(packet.length) + byteArrayOf(0x2a)
            upstream.send(DatagramPacket(
                resp, resp.size, packet.address, packet.port))
        }
        try {
            val line = SandboxDns.ensureWithUpstreams(
                dir, listOf("127.0.0.1"),
                primaryPort = blocker.localPort, fallbackPort = 0,
                upstreamPort = upstream.localPort)
            assertTrue(line, line.contains("sandbox_dns degraded"))
            assertTrue(line, line.contains("shim_redirect=127.0.0.1:53->"))
            val port = SandboxDns.listenPort()
            assertTrue(port > 0 && port != blocker.localPort)
            DatagramSocket().use { client ->
                client.soTimeout = 3000
                val query = byteArrayOf(0x42, 0x43, 0x01, 0x00, 0, 1, 0, 0)
                client.send(DatagramPacket(
                    query, query.size,
                    InetAddress.getByName("127.0.0.1"), port))
                val buf = ByteArray(4096)
                val resp = DatagramPacket(buf, buf.size)
                client.receive(resp)
                assertEquals(query.size + 1, resp.length)
                assertEquals(0x42.toByte(), resp.data[0])
                assertEquals(0x43.toByte(), resp.data[1])
                assertEquals(0x2a.toByte(), resp.data[resp.length - 1])
                assertEquals(port, resp.port)
            }
        } finally {
            SandboxDns.stop()
            blocker.close()
            upstream.close()
            upstreamThread.join(1000)
            dir.deleteRecursively()
        }
    }

    @Test
    fun endpointRefreshedWhenAlreadyRunningAndDeletedOnStop() {
        val dir = Files.createTempDirectory("sandbox-dns-endpoint").toFile()
        val blocker = DatagramSocket(0, InetAddress.getByName("127.0.0.1"))
        try {
            SandboxDns.ensureWithUpstreams(
                dir, listOf("192.168.1.1"),
                primaryPort = blocker.localPort, fallbackPort = 0)
            val port = SandboxDns.listenPort()
            SandboxDns.endpointFile(dir).writeText("127.0.0.1:1\n")
            val line = SandboxDns.ensureWithUpstreams(
                dir, listOf("192.168.1.1"),
                primaryPort = blocker.localPort, fallbackPort = 0)
            assertTrue(line, line.contains("already_running"))
            assertEquals(
                "127.0.0.1:$port",
                SandboxDns.endpointFile(dir).readText().trim())
            SandboxDns.stop()
            assertFalse(SandboxDns.endpointFile(dir).exists())
        } finally {
            SandboxDns.stop()
            blocker.close()
            dir.deleteRecursively()
        }
    }

    @Test
    fun upstreamChangeRestartsForwarderOnNewServers() {
        val dir = Files.createTempDirectory("sandbox-dns-upstream").toFile()
        val blocker = DatagramSocket(0, InetAddress.getByName("127.0.0.1"))
        try {
            SandboxDns.ensureWithUpstreams(
                dir, listOf("192.168.1.1"),
                primaryPort = blocker.localPort, fallbackPort = 0)
            val firstPort = SandboxDns.listenPort()
            assertTrue(firstPort > 0)
            // Same upstreams: no restart.
            val same = SandboxDns.ensureWithUpstreams(
                dir, listOf("192.168.1.1"),
                primaryPort = blocker.localPort, fallbackPort = 0)
            assertTrue(same, same.contains("already_running"))
            assertEquals(firstPort, SandboxDns.listenPort())
            // Network switch: new upstream must restart the
            // forwarder instead of forwarding to stale servers.
            val changed = SandboxDns.ensureWithUpstreams(
                dir, listOf("10.0.0.1"),
                primaryPort = blocker.localPort, fallbackPort = 0)
            assertFalse(changed, changed.contains("already_running"))
            assertTrue(SandboxDns.isRunning())
            assertTrue(SandboxDns.isDegraded())
            assertTrue(changed, changed.contains("10.0.0.1"))
            assertEquals(
                "127.0.0.1:${SandboxDns.listenPort()}",
                SandboxDns.endpointFile(dir).readText().trim())
            val diag = File(dir, "p3/diag.log").readText()
            assertTrue(diag.contains("upstream_changed"))
        } finally {
            SandboxDns.stop()
            blocker.close()
            dir.deleteRecursively()
        }
    }
}

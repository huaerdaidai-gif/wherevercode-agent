package wherevercode.agent.core.agent

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.util.concurrent.atomic.AtomicBoolean

class PlatformDiscoveryTest {

    private fun announcementJson(
        type: String = "wherevercode-platform",
        version: Int = 1,
        name: String = "WhereverCode-Platform",
        baseUrl: String = "http://192.168.1.7:8765",
        requiresPairing: Boolean? = true,
    ): ByteArray {
        val json = JSONObject().apply {
            put("type", type)
            put("version", version)
            put("name", name)
            put("base_url", baseUrl)
            if (requiresPairing != null) put("requires_pairing", requiresPairing)
        }
        return json.toString().toByteArray(Charsets.UTF_8)
    }

    @Test
    fun `parses valid announcement`() {
        val p = PlatformDiscovery.parseResponse(announcementJson())
        assertEquals("WhereverCode-Platform", p?.name)
        assertEquals("http://192.168.1.7:8765", p?.baseUrl)
        assertEquals(true, p?.requiresPairing)
        assertEquals("192.168.1.7:8765", p?.host)
    }

    @Test
    fun `rejects invalid announcements`() {
        assertNull(PlatformDiscovery.parseResponse("not json".toByteArray(Charsets.UTF_8)))
        assertNull(PlatformDiscovery.parseResponse(announcementJson(type = "other")))
        assertNull(PlatformDiscovery.parseResponse(announcementJson(version = 2)))
        assertNull(PlatformDiscovery.parseResponse(announcementJson(name = "  ")))
        assertNull(PlatformDiscovery.parseResponse(announcementJson(baseUrl = "ftp://example.com")))
        assertNull(PlatformDiscovery.parseResponse(announcementJson(baseUrl = "")))
    }

    @Test
    fun `requires pairing defaults to true`() {
        val p = PlatformDiscovery.parseResponse(announcementJson(requiresPairing = null))
        assertEquals(true, p?.requiresPairing)
    }

    @Test
    fun `discovers loopback responder`() {
        val socket = DatagramSocket(0, InetAddress.getByName("127.0.0.1"))
        val port = socket.localPort
        val running = AtomicBoolean(true)
        val answer = JSONObject().apply {
            put("type", "wherevercode-platform")
            put("version", 1)
            put("name", "WhereverCode-Platform")
            put("base_url", "http://127.0.0.1:8765")
            put("requires_pairing", true)
        }.toString().toByteArray(Charsets.UTF_8)
        val thread = Thread {
            val buf = ByteArray(4096)
            socket.soTimeout = 200
            while (running.get()) {
                val packet = DatagramPacket(buf, buf.size)
                try {
                    socket.receive(packet)
                } catch (_: Exception) {
                    continue
                }
                runCatching {
                    socket.send(DatagramPacket(answer, answer.size, packet.address, packet.port))
                }
            }
        }
        thread.isDaemon = true
        thread.start()
        try {
            val found = PlatformDiscovery.discover(
                timeoutMs = 1500,
                targets = listOf(InetAddress.getByName("127.0.0.1")),
                port = port,
            )
            assertEquals(1, found.size)
            assertEquals("WhereverCode-Platform", found[0].name)
            assertEquals("http://127.0.0.1:8765", found[0].baseUrl)
            assertTrue(found[0].requiresPairing)
        } finally {
            running.set(false)
            socket.close()
        }
    }
}

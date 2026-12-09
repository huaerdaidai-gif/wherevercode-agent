package wherevercode.agent.core.transport

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress

class HandDiscoveryTest {

    private val fp = "de".repeat(32)

    @Test
    fun parseResponse_validAnnouncement_parses() {
        val raw = JSONObject().apply {
            put("type", "wherevercode-hand")
            put("version", 1)
            put("device_id", "mac-studio")
            put("display_name", "Mac Studio")
            put("host", "192.168.1.88")
            put("port", 18743)
            put("fingerprint", fp.uppercase())
            put("capabilities", listOf("hand"))
        }.toString().toByteArray(Charsets.UTF_8)

        val peer = HandDiscovery.parseResponse(raw)
        assertNotNull(peer)
        assertEquals("mac-studio", peer!!.deviceId)
        assertEquals("Mac Studio", peer.displayName)
        assertEquals("192.168.1.88", peer.host)
        assertEquals(18743, peer.port)
        assertEquals(fp, peer.fingerprintSha256)
        assertEquals(listOf("hand"), peer.capabilities)
    }

    @Test
    fun parseResponse_rejectsPlatformAnnouncementOrBadFingerprint() {
        val platformAnn = """{"type":"wherevercode-platform","version":1,"name":"P","base_url":"http://192.168.1.2:8765"}"""
        assertNull(HandDiscovery.parseResponse(platformAnn.toByteArray(Charsets.UTF_8)))

        val badFp = """{"type":"wherevercode-hand","version":1,"device_id":"d1","host":"192.168.1.2","port":18743,"fingerprint":"short"}"""
        assertNull(HandDiscovery.parseResponse(badFp.toByteArray(Charsets.UTF_8)))
    }

    @Test
    fun mergePeers_dedupesByDeviceIdPreferringPrimary() {
        val udpPeer = DiscoveredPeer("d1", "UDP Mac", "192.168.1.10", 18743, fp, listOf("hand"))
        val mdnsPeerDup = DiscoveredPeer("d1", "mDNS Mac", "192.168.1.11", 18743, fp, listOf("hand"))
        val mdnsPeerNew = DiscoveredPeer("d2", "mDNS Linux", "192.168.1.12", 18743, fp, listOf("hand"))
        val merged = HandDiscovery.mergePeers(listOf(udpPeer), listOf(mdnsPeerDup, mdnsPeerNew))
        assertEquals(2, merged.size)
        assertEquals("UDP Mac", merged[0].displayName)
        assertEquals("d2", merged[1].deviceId)
    }

    @Test
    fun discover_roundTripsAgainstLocalUdpResponder() {
        val responder = DatagramSocket(0, InetAddress.getByName("127.0.0.1"))
        responder.soTimeout = 3000
        val port = responder.localPort
        val serverThread = Thread {
            try {
                val buf = ByteArray(1024)
                val req = DatagramPacket(buf, buf.size)
                responder.receive(req)
                val probe = String(req.data, 0, req.length, Charsets.UTF_8)
                if (probe == HandDiscovery.PROBE) {
                    val reply = JSONObject().apply {
                        put("type", "wherevercode-hand")
                        put("version", 1)
                        put("device_id", "local-hand-1")
                        put("display_name", "Local Hand")
                        put("host", "127.0.0.1")
                        put("port", 18743)
                        put("fingerprint", fp)
                        put("capabilities", listOf("hand"))
                    }.toString().toByteArray(Charsets.UTF_8)
                    responder.send(DatagramPacket(reply, reply.size, req.address, req.port))
                }
            } catch (_: Exception) {
            } finally {
                responder.close()
            }
        }.apply { start() }

        val peers = HandDiscovery.discover(
            timeoutMs = 800,
            targets = listOf(InetAddress.getByName("127.0.0.1")),
            port = port,
        )
        serverThread.join(2000)
        assertEquals(1, peers.size)
        assertEquals("local-hand-1", peers[0].deviceId)
        assertEquals("Local Hand", peers[0].displayName)
        assertEquals("127.0.0.1", peers[0].host)
    }

    @Test
    fun subnetBroadcast_computesIpv4BroadcastForPrefixLength() {
        val ip24 = InetAddress.getByName("192.168.1.42").address
        assertEquals("192.168.1.255", HandDiscovery.subnetBroadcast(ip24, 24)?.hostAddress)

        val ip20 = InetAddress.getByName("10.0.18.7").address
        assertEquals("10.0.31.255", HandDiscovery.subnetBroadcast(ip20, 20)?.hostAddress)

        val ip16 = InetAddress.getByName("172.16.5.9").address
        assertEquals("172.16.255.255", HandDiscovery.subnetBroadcast(ip16, 16)?.hostAddress)

        assertNull(HandDiscovery.subnetBroadcast(ip24, -1))
        assertNull(HandDiscovery.subnetBroadcast(ip24, 33))
    }
}

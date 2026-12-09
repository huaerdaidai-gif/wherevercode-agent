package wherevercode.agent.core.transport

import org.json.JSONObject
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.NetworkInterface

/**
 * Hand 局域网 UDP 发现（零依赖、不依赖路由器 mDNS / zeroconf）。
 *
 * 契约（与 server/hand_server.py HandDiscoveryResponder、iOS HandDiscovery 同版）：
 * - 端口：UDP 48766
 * - 探针：`WHEREVERCODE-HAND-DISCOVER/1`
 * - 回告 JSON：
 *   `{"type":"wherevercode-hand","version":1,"device_id":...,"display_name":...,
 *     "host":...,"port":18743,"fingerprint":...,"capabilities":["hand"]}`
 *
 * 探测与回告不含任何私钥或配对码。
 */
object HandDiscovery {

    const val DISCOVERY_PORT: Int = 48766
    const val PROBE: String = "WHEREVERCODE-HAND-DISCOVER/1"

    fun parseResponse(bytes: ByteArray, fallbackHost: String? = null): DiscoveredPeer? {
        val json = runCatching { JSONObject(String(bytes, Charsets.UTF_8)) }.getOrNull() ?: return null
        if (json.optString("type") != "wherevercode-hand") return null
        if (json.optInt("version", -1) != 1) return null
        val deviceId = json.optString("device_id").trim()
        if (deviceId.isEmpty()) return null
        val displayName = json.optString("display_name").trim().ifEmpty { deviceId }
        val host = json.optString("host").trim().ifEmpty { fallbackHost?.trim().orEmpty() }
        if (host.isEmpty()) return null
        val port = json.optInt("port", DirectTransport.HAND_PORT)
        if (port !in 1..65535) return null
        val fp = json.optString("fingerprint").trim()
        if (!Discovery.isValidFingerprintSha256(fp)) return null
        val caps = mutableListOf<String>()
        val capsArr = json.optJSONArray("capabilities")
        if (capsArr != null) {
            for (i in 0 until capsArr.length()) {
                val c = capsArr.optString(i, "").trim()
                if (c.isNotEmpty()) caps += c
            }
        }
        return DiscoveredPeer(
            deviceId = deviceId,
            displayName = displayName,
            host = host,
            port = port,
            fingerprintSha256 = fp.lowercase(),
            capabilities = if (caps.isEmpty()) listOf("hand") else caps,
        )
    }

    fun broadcastAddresses(): List<InetAddress> {
        val out = linkedSetOf<InetAddress>()
        runCatching {
            val ifaces = NetworkInterface.getNetworkInterfaces()
            while (ifaces != null && ifaces.hasMoreElements()) {
                val iface = ifaces.nextElement()
                if (!iface.isUp || iface.isLoopback) continue
                for (addr in iface.interfaceAddresses) {
                    addr.broadcast?.let { out += it }
                    val ip = addr.address?.address
                    if (ip != null && ip.size == 4) {
                        subnetBroadcast(ip, addr.networkPrefixLength)?.let { out += it }
                    }
                }
            }
        }
        runCatching { out += InetAddress.getByName("255.255.255.255") }
        return out.toList()
    }

    internal fun subnetBroadcast(ip: ByteArray, prefixLength: Short): InetAddress? {
        if (prefixLength < 0 || prefixLength > 32) return null
        val mask = ByteArray(4)
        var remaining = prefixLength.toInt()
        for (i in 0 until 4) {
            mask[i] = when {
                remaining >= 8 -> 0xff.toByte()
                remaining <= 0 -> 0
                else -> (0xff shl (8 - remaining)).toByte()
            }
            remaining = (remaining - 8).coerceAtLeast(0)
        }
        val broadcast = ByteArray(4) { i -> (ip[i].toInt() or (mask[i].toInt().inv() and 0xff)).toByte() }
        return runCatching { InetAddress.getByAddress(broadcast) }.getOrNull()
    }

    /** 合并 UDP 与 mDNS 发现结果，按 deviceId 去重（前者优先）。 */
    fun mergePeers(primary: List<DiscoveredPeer>, secondary: List<DiscoveredPeer>): List<DiscoveredPeer> {
        val seen = linkedMapOf<String, DiscoveredPeer>()
        for (peer in primary) {
            seen.putIfAbsent(peer.deviceId, peer)
        }
        for (peer in secondary) {
            seen.putIfAbsent(peer.deviceId, peer)
        }
        return seen.values.toList()
    }

    /** 广播探测并在 timeoutMs 内收集回告；调用方须在后台线程执行。 */
    fun discover(
        timeoutMs: Long = 2000,
        targets: List<InetAddress> = broadcastAddresses(),
        port: Int = DISCOVERY_PORT,
    ): List<DiscoveredPeer> {
        val found = linkedMapOf<String, DiscoveredPeer>()
        var socket: DatagramSocket? = null
        try {
            socket = DatagramSocket().apply {
                broadcast = true
                soTimeout = 200
            }
            val probe = PROBE.toByteArray(Charsets.UTF_8)
            for (target in targets) {
                runCatching {
                    socket.send(DatagramPacket(probe, probe.size, target, port))
                }
            }
            val buf = ByteArray(4096)
            val deadline = System.currentTimeMillis() + timeoutMs
            while (System.currentTimeMillis() < deadline) {
                val packet = DatagramPacket(buf, buf.size)
                try {
                    socket.receive(packet)
                } catch (_: java.net.SocketTimeoutException) {
                    continue
                }
                val senderIp = packet.address?.hostAddress
                val peer = parseResponse(packet.data.copyOf(packet.length), fallbackHost = senderIp) ?: continue
                found.putIfAbsent(peer.deviceId, peer)
            }
        } catch (_: Exception) {
            // 发现失败只返回已收集到的设备，不抛给调用方。
        } finally {
            socket?.close()
        }
        return found.values.toList()
    }
}

package wherevercode.agent.core.agent

import org.json.JSONObject
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.NetworkInterface

/**
 * 局域网发现：App 在同一 Wi-Fi 下广播探测，平台回告自己的名字与地址，
 * 用户点一下就能连，不用手动输入地址。探测与回告不含任何凭证；
 * 连接仍需一次性配对码（见 PairingRedeemClient）。
 *
 * 契约（与平台 DiscoveryResponder 同版）：UDP 48765，探测
 * "WHEREVERCODE-DISCOVER/1"，回告 JSON
 * {"type":"wherevercode-platform","version":1,"name":...,
 *  "base_url":"http://<lan-ip>:<port>","requires_pairing":true}。
 */
data class DiscoveredPlatform(
    val name: String,
    val baseUrl: String,
    val requiresPairing: Boolean,
) {
    /** 规范化后的 host-only 平台地址（存 PlatformConnectionStore 用）。 */
    val host: String get() = PlatformConnectionStore.hostFromAddress(baseUrl) ?: baseUrl
}

object PlatformDiscovery {
    const val DISCOVERY_PORT: Int = 48765
    const val PROBE: String = "WHEREVERCODE-DISCOVER/1"

    fun parseResponse(bytes: ByteArray): DiscoveredPlatform? {
        val json = runCatching { JSONObject(String(bytes, Charsets.UTF_8)) }.getOrNull() ?: return null
        if (json.optString("type") != "wherevercode-platform") return null
        if (json.optInt("version", -1) != 1) return null
        val name = json.optString("name").trim()
        if (name.isEmpty()) return null
        val base = json.optString("base_url").trim()
        if (PlatformConnectionStore.hostFromAddress(base) == null) return null
        return DiscoveredPlatform(
            name = name,
            baseUrl = base,
            requiresPairing = json.optBoolean("requires_pairing", true),
        )
    }

    fun broadcastAddresses(): List<InetAddress> {
        val out = mutableListOf<InetAddress>()
        runCatching {
            for (iface in NetworkInterface.getNetworkInterfaces()) {
                if (!iface.isUp || iface.isLoopback) continue
                for (addr in iface.interfaceAddresses) {
                    addr.broadcast?.let { out += it }
                }
            }
        }
        if (out.isEmpty()) {
            runCatching { out += InetAddress.getByName("255.255.255.255") }
        }
        return out
    }

    /** 广播探测并在 timeout 内收集回告；调用方须在后台线程执行。 */
    fun discover(
        timeoutMs: Long = 2000,
        targets: List<InetAddress> = broadcastAddresses(),
        port: Int = DISCOVERY_PORT,
    ): List<DiscoveredPlatform> {
        val found = linkedMapOf<String, DiscoveredPlatform>()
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
                val platform = parseResponse(packet.data.copyOf(packet.length)) ?: continue
                found.putIfAbsent(platform.baseUrl, platform)
            }
        } catch (_: Exception) {
            // 发现失败只返回已收集到的平台，不抛给调用方。
        } finally {
            socket?.close()
        }
        return found.values.toList()
    }
}

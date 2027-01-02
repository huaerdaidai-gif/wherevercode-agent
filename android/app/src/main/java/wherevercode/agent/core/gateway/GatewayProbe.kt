// WhereverCode Agent — Android
//
// 网关阶段 A 探针（2026-12-23）：最小 loopback 代理，验证
// App 内本地代理能否接管一条网页腿的流量。借系统出口转发，
// 不做全量网关，不碰四腿 SeatScripts / 共享引擎。
//
// 口径：默认关；开关打开且本地代理启动成功才允许探针加载；
// 启动失败 = fail-closed，拒绝直连加载并明说原因。
// WebView 代理走 androidx.webkit ProxyController（已加 webkit 依赖，
// 设备 WebView 不支持 PROXY_OVERRIDE 时明说并拒绝加载，绝不静默直连）；
// 网络库探针（手写 CONNECT 隧道 + TLS / 原生 WebSocket 握手）
// 显式经 127.0.0.1:port 代理，无直连回退路径。

package wherevercode.agent.core.gateway

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ServerSocket
import java.net.Socket
import java.net.URL
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import wherevercode.agent.rustcore.RustGatewaySubscription

/** 探针开关与加载决策（纯逻辑，可单测）。 */
object GatewayProbePolicy {
    /** 默认关：不打开开关，探针页不启动代理、不加载任何页面。 */
    const val DEFAULT_ENABLED = false

    sealed interface Decision {
        /** 开关关：不加载（不是直连加载）。 */
        data object Disabled : Decision

        /** 开关开且代理已监听：只许经 127.0.0.1:port 加载。 */
        data class ViaProxy(val port: Int) : Decision

        /** 开关开但代理没起来：拒绝加载，绝不静默直连。 */
        data class FailClosed(val reason: String) : Decision
    }

    fun decision(enabled: Boolean, proxyPort: Int?): Decision {
        if (!enabled) return Decision.Disabled
        if (proxyPort == null || proxyPort <= 0) {
            return Decision.FailClosed("本地代理未启动，拒绝直连加载（fail-closed）")
        }
        return Decision.ViaProxy(proxyPort)
    }
}

/**
 * 随机串：探针 URL 带它，echo 服务回显它，代理日志记 CONNECT
 * 目标与时刻，三者对上才算流量真走本地网关的证据。
 */
object GatewayProbeToken {
    fun make(): String =
        UUID.randomUUID().toString().replace("-", "").take(16).lowercase()

    fun echoUrl(token: String): String = "https://httpbin.org/get?gwprobe=$token"

    fun delayUrl(token: String): String = "https://httpbin.org/delay/3?gwprobe=$token"
}

/** HTTP CONNECT 请求头解析（纯逻辑，可单测）。 */
data class GatewayConnectRequest(val host: String, val port: Int) {
    companion object {
        /** 只认 `CONNECT host:port HTTP/1.x`；其余返回 null。 */
        fun parse(headerText: String): GatewayConnectRequest? {
            val firstLine = headerText.split("\r\n").firstOrNull() ?: return null
            val parts = firstLine.split(" ")
            if (parts.size != 3 || parts[0] != "CONNECT" ||
                !parts[2].startsWith("HTTP/")
            ) return null
            return parseAuthority(parts[1])
        }

        fun parseAuthority(authority: String): GatewayConnectRequest? {
            val host: String
            val portText: String
            if (authority.startsWith("[")) {
                val close = authority.indexOf(']')
                if (close < 0 || close + 1 >= authority.length ||
                    authority[close + 1] != ':'
                ) return null
                host = authority.substring(1, close)
                portText = authority.substring(close + 2)
            } else {
                val colon = authority.lastIndexOf(':')
                if (colon < 0) return null
                host = authority.substring(0, colon)
                portText = authority.substring(colon + 1)
            }
            val port = portText.toIntOrNull() ?: return null
            if (host.isEmpty() || port !in 1..65535) return null
            return GatewayConnectRequest(host, port)
        }
    }
}

/** 明文 HTTP 绝对 URI 改写成 origin-form（纯逻辑，可单测）。 */
object GatewayHttpRewrite {
    data class Rewritten(val host: String, val port: Int, val path: String, val head: String)

    fun rewriteAbsoluteHttp(headerText: String): Rewritten? {
        val lines = headerText.split("\r\n")
        val first = lines.firstOrNull() ?: return null
        val parts = first.split(" ")
        if (parts.size != 3 || !parts[2].startsWith("HTTP/")) return null
        val url = runCatching { URL(parts[1]) }.getOrNull() ?: return null
        if (url.protocol != "http" || url.host.isNullOrEmpty()) return null
        val port = if (url.port > 0) url.port else 80
        var path = url.path.ifEmpty { "/" }
        if (!url.query.isNullOrEmpty()) path += "?${url.query}"
        val out = mutableListOf("${parts[0]} $path ${parts[2]}")
        for (line in lines.drop(1)) {
            val lower = line.lowercase()
            if (lower.startsWith("proxy-connection:") ||
                lower.startsWith("proxy-authorization:")
            ) continue
            out.add(line)
        }
        return Rewritten(url.host, port, path, out.joinToString("\r\n") + "\r\n\r\n")
    }
}


/**
 * 目的地最小 allowlist（返工阻断 1）：loopback 监听不构成调用者
 * 认证，本机进程可扫描临时端口。探针只许精确 hostname+port：
 * CONNECT httpbin.org:443 / ws.postman-echo.com:443，明文 HTTP
 * 只许 httpbin.org:80；其余任意公网域名、IP 字面量、非允许
 * 端口一律拒绝。DNS 解析后逐个校验，只从公网/VPN fake-ip 里选一个
 * 钉死直连，私网条目永不连接（防 rebinding），不二次解析。
 */
object GatewayDestinationPolicy {
    private val allowedConnect = setOf("httpbin.org" to 443, "ws.postman-echo.com" to 443)
    private val allowedPlainHttp = setOf("httpbin.org" to 80)

    fun normalizeHost(host: String): String =
        host.trim().lowercase().removeSuffix(".")

    fun isAllowed(host: String, port: Int, plainHttp: Boolean): Boolean {
        val normalized = normalizeHost(host)
        if (normalized.isEmpty() || normalized.contains('@') ||
            normalized.contains('/') || normalized.contains(':')
        ) return false
        return (normalized to port) in
            if (plainHttp) allowedPlainHttp else allowedConnect
    }

    /** 一次解析的全部结果与选中地址（日志证据用）。 */
    data class Resolution(
        val selected: InetSocketAddress?,
        val all: List<InetAddress>,
    )

    fun resolve(host: String, port: Int): Resolution {
        val addresses = runCatching {
            InetAddress.getAllByName(normalizeHost(host)).toList()
        }.getOrDefault(emptyList())
        return Resolution(
            validatedAddress(addresses)?.let { InetSocketAddress(it, port) },
            addresses,
        )
    }

    /** 解析并校验；返回可直连的已校验地址。 */
    fun resolvePublic(host: String): InetAddress? =
        resolve(host, 443).selected?.address

    fun validatedAddress(addresses: List<InetAddress>): InetAddress? {
        // 只从可用地址（公网或 VPN fake-ip）里选一个并钉死直连，
        // 其余结果永不连接——DNS 混入私网/ULA/0.0.0.0 等条目
        // 不构成 rebinding 通道（连接目标是选中 IP、TLS 仍按
        // 原 hostname 验名），整单拒绝只会误杀：366 真机 VPN
        // fake-ip 下 A=198.18/15 与 AAAA=fdfe:dcba:9876::/48
        // 并存，旧「任一非公网整单拒绝」恒 403。无可用地址才拒。
        // 选中顺序：IPv4 fake-ip（VPN 域名映射的 intended 路径）
        // > IPv4 公网 > IPv6 fake-ip > IPv6 公网，避免 TUN 无
        // IPv6 路由时先撞 ULA fake-ip。
        fun rank(a: InetAddress): Int {
            val v4 = a.address.size == 4 ||
                (a.address.size == 16 && (0..9).all { a.address[it].toInt() == 0 } &&
                    (a.address[10].toInt() and 0xFF) == 0xFF &&
                    (a.address[11].toInt() and 0xFF) == 0xFF)
            return when {
                isVpnFakeIp(a) && v4 -> 0
                isPublicAddress(a) && v4 -> 1
                isVpnFakeIp(a) -> 2
                isPublicAddress(a) -> 3
                else -> 4
            }
        }
        return addresses.filter { rank(it) < 4 }.minByOrNull { rank(it) }
    }

    /**
     * VPN fake-ip 段：198.18.0.0/15（Clash/sing-box/mihomo）、
     * fc00::/18（sing-box 默认 inet6）、fdfe:dcba:9876::/48
     * （mihomo/Clash.Meta 默认 fake-ip-range6），含 IPv4-mapped
     * 形式。仅 allowlist 主机能走到校验，fake-ip 不扩大目的地。
     */
    fun isVpnFakeIp(address: InetAddress): Boolean {
        val b = address.address
        val u = { i: Int -> b[i].toInt() and 0xFF }
        return when (b.size) {
            4 -> u(0) == 198 && u(1) in 18..19
            16 -> when {
                // ::ffff:198.18/19.x.x
                (0..9).all { u(it) == 0 } && u(10) == 0xFF && u(11) == 0xFF ->
                    u(12) == 198 && u(13) in 18..19
                u(0) == 0xFC && u(1) and 0xC0 == 0 -> true
                u(0) == 0xFD && u(1) == 0xFE && u(2) == 0xDC &&
                    u(3) == 0xBA && u(4) == 0x98 && u(5) == 0x76 -> true
                else -> false
            }
            else -> false
        }
    }

    fun isPublicAddress(address: InetAddress): Boolean {
        RustGatewaySubscription.isPublicAddress(address.hostAddress ?: "")?.let { return it }
        val bytes = address.address
        return when (bytes.size) {
            4 -> isPublicIpv4(bytes)
            16 -> isPublicIpv6(bytes)
            else -> false
        }
    }

    // IANA special-purpose table, identical to Rust judge.rs
    // NON_GLOBAL_IPV4 / is_public_address (fail-closed: the whole
    // 192.0.0.0/24 and 2001::/23 are denied incl. their global
    // anycast exceptions; 2002::/16 6to4 embedded IPv4 untrusted).
    private fun isPublicIpv4(b: ByteArray): Boolean {
        val a = b[0].toInt() and 0xFF
        val c = b[1].toInt() and 0xFF
        val d = b[2].toInt() and 0xFF
        return when {
            a == 0 || a == 10 || a == 127 -> false
            a == 100 && c in 64..127 -> false // CGNAT 100.64/10
            a == 169 && c == 254 -> false // link-local
            a == 172 && c in 16..31 -> false
            a == 192 && c == 0 && d == 0 -> false // 192.0.0.0/24 IETF assignments
            a == 192 && c == 0 && d == 2 -> false // TEST-NET-1
            a == 192 && c == 88 && d == 99 -> false // deprecated 6to4 relay
            a == 192 && c == 168 -> false
            a == 198 && c in 18..19 -> false // benchmarking
            a == 198 && c == 51 && d == 100 -> false // TEST-NET-2
            a == 203 && c == 0 && d == 113 -> false // TEST-NET-3
            a >= 224 -> false // multicast 224/4 + reserved 240/4
            else -> true
        }
    }

    private fun isPublicIpv6(b: ByteArray): Boolean {
        val u = { i: Int -> b[i].toInt() and 0xFF }
        // IPv4-mapped ::ffff:a.b.c.d 按内嵌 IPv4 判
        if ((0..9).all { u(it) == 0 } && u(10) == 0xFF && u(11) == 0xFF) {
            return isPublicIpv4(b.copyOfRange(12, 16))
        }
        val s0 = (u(0) shl 8) or u(1)
        val s1 = (u(2) shl 8) or u(3)
        // Only 2000::/3 global unicast can be public; loopback,
        // ULA, link-local, multicast, NAT64, discard, SRv6 etc.
        // all fall outside it.
        if (s0 and 0xE000 != 0x2000) return false
        return when {
            s0 == 0x2001 && s1 <= 0x01FF -> false // 2001::/23 IETF assignments
            s0 == 0x2001 && s1 == 0x0DB8 -> false // documentation
            s0 == 0x2002 -> false // 6to4
            s0 == 0x3FFF && s1 < 0x1000 -> false // 3fff::/20 documentation
            else -> true
        }
    }
}

/**
 * loopback 调用方凭证（返工阻断：调用方认证）：每次启动生成
 * 32 字节不可猜测随机密码，只在进程内存传递给本 App 的探针
 * 客户端，不写日志/不落盘。入口转发前验证
 * Proxy-Authorization，缺失/错误一律 407 fail-closed，不连
 * 目标。本机其他进程扫到临时端口也用不了。
 */
data class GatewayCallerCredential(val username: String, val password: String) {
    val headerValue: String
        get() = "Basic " + Base64.getEncoder()
            .encodeToString("$username:$password".toByteArray(Charsets.UTF_8))

    /** 只认恰好一条 Proxy-Authorization: Basic <base64>，常量时间比较。 */
    fun isAuthorized(headerText: String): Boolean {
        val values = headerText.split("\r\n").drop(1)
            .filter { it.lowercase().startsWith("proxy-authorization:") }
            .map { it.substringAfter(':').trim() }
        if (values.size != 1) return false
        val parts = values[0].split(" ", limit = 2)
        if (parts.size != 2 || !parts[0].equals("Basic", ignoreCase = true)) {
            return false
        }
        val decoded = runCatching {
            String(Base64.getDecoder().decode(parts[1]), Charsets.UTF_8)
        }.getOrNull() ?: return false
        return MessageDigest.isEqual(
            decoded.toByteArray(Charsets.UTF_8),
            "$username:$password".toByteArray(Charsets.UTF_8),
        )
    }

    companion object {
        fun make(): GatewayCallerCredential {
            val bytes = ByteArray(32).also { SecureRandom().nextBytes(it) }
            val password = bytes.joinToString("") { "%02x".format(it) }
            return GatewayCallerCredential("gwprobe", password)
        }
    }
}

/**
 * 最简 loopback 转发代理：只听 127.0.0.1 临时端口，
 * CONNECT 隧道（HTTPS / WSS / 长连接）与绝对 URI 的
 * 明文 HTTP 都转发到系统出口，并把每条连接记进事件流。
 */
class GatewayLoopbackProxy(
    private val onEvent: (String) -> Unit = {},
    // 测试接缝：生产默认走 allowlist 后的 DNS 公网校验解析；
    // 单测注入 loopback 目标验证 stop 关闭已建立隧道。
    private val resolveTarget: (String, Int) -> GatewayDestinationPolicy.Resolution =
        { host, port -> GatewayDestinationPolicy.resolve(host, port) },
) {
    data class Snapshot(
        val connectCount: Int = 0,
        val httpCount: Int = 0,
        val bytesFromClient: Long = 0,
        val bytesFromTarget: Long = 0,
        val lastTarget: String? = null,
    )

    private val connectCount = AtomicInteger(0)
    private val httpCount = AtomicInteger(0)
    private val bytesFromClient = AtomicLong(0)
    private val bytesFromTarget = AtomicLong(0)

    @Volatile
    private var lastTarget: String? = null

    @Volatile
    private var server: ServerSocket? = null

    @Volatile
    var port: Int? = null
        private set

    /** 本次启动的调用方凭证；stop 后清空，下次启动重新生成。 */
    @Volatile
    var credential: GatewayCallerCredential? = null
        private set

    private val running = AtomicBoolean(false)
    // 活动 client/target 连接登记（返工阻断 3）：stop 统一关闭。
    // 登记/注销/快照同锁：ConcurrentHashMap keySet 弱一致迭代器
    // 并发删除时 toList() 会抛 NoSuchElementException（CI 实证），
    // 且 stop 后迟到登记的连接必须拒绝并关闭，不许漏关。
    private val activeSockets: MutableSet<Socket> = ConcurrentHashMap.newKeySet()
    private val activeLock = Any()

    private fun registerActive(socket: Socket): Boolean =
        synchronized(activeLock) {
            if (!running.get()) {
                false
            } else {
                activeSockets.add(socket)
                true
            }
        }

    private fun unregisterActive(socket: Socket) {
        synchronized(activeLock) { activeSockets.remove(socket) }
    }
    private val pool = Executors.newCachedThreadPool { r ->
        Thread(r, "gateway-probe").apply { isDaemon = true }
    }

    fun snapshot(): Snapshot = Snapshot(
        connectCount.get(), httpCount.get(),
        bytesFromClient.get(), bytesFromTarget.get(), lastTarget,
    )

    /** 启动并返回实际端口；失败抛错，调用方必须 fail-closed。 */
    fun start(): Int {
        port?.let { return it }
        credential = GatewayCallerCredential.make()
        val socket = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        server = socket
        port = socket.localPort
        running.set(true)
        pool.execute {
            while (running.get()) {
                val client = try {
                    socket.accept()
                } catch (_: Exception) {
                    break
                }
                if (!running.get()) { runCatching { client.close() }; break }
                pool.execute { handle(client) }
            }
        }
        onEvent("loopback 代理已监听 127.0.0.1:${socket.localPort}")
        return socket.localPort
    }

    fun stop() {
        // 原子禁止新连接并关闭全部活动连接（返工阻断 3）：
        // 已建立的 CONNECT/HTTP 隧道随 socket 关闭立即中断。
        running.set(false)
        runCatching { server?.close() }
        server = null
        port = null
        credential = null
        val active = synchronized(activeLock) {
            val copy = activeSockets.toList()
            activeSockets.clear()
            copy
        }
        active.forEach { runCatching { it.close() } }
        onEvent("loopback 代理已停止（活动连接已全部关闭）")
    }

    private fun reject(
        client: Socket, status: String, reason: String,
        extraHeaders: String = "",
    ) {
        onEvent("代理拒绝 $status：$reason")
        runCatching {
            client.getOutputStream().write(
                ("HTTP/1.1 $status\r\n$extraHeaders" +
                    "Content-Length: 0\r\n" +
                    "Connection: close\r\n\r\n").toByteArray(),
            )
            client.getOutputStream().flush()
        }
    }

    /** allowlist + DNS 私网校验后只连已校验 IP；拒绝返回 null。 */
    private fun connectAllowed(
        client: Socket,
        host: String,
        port: Int,
        plainHttp: Boolean,
    ): Socket? {
        if (!GatewayDestinationPolicy.isAllowed(host, port, plainHttp)) {
            reject(client, "403 Forbidden", "目的地不在探针 allowlist：$host:$port")
            return null
        }
        val resolution = resolveTarget(host, port)
        val selected = resolution.selected
        val allText = resolution.all.joinToString(",") { it.hostAddress ?: "?" }
        if (selected == null) {
            reject(
                client, "403 Forbidden",
                "目的地无可用公网/fake-ip 地址：$host 解析=[$allText]",
            )
            return null
        }
        onEvent("目的地解析 $host=[$allText] 选用 ${selected.address?.hostAddress}")
        val address = selected
        if (!running.get()) return null
        val target = Socket()
        if (!registerActive(target)) {
            runCatching { target.close() }
            return null
        }
        try {
            target.connect(address, 15_000)
        } catch (e: Exception) {
            unregisterActive(target)
            runCatching { target.close() }
            throw e
        }
        if (!running.get()) {
            unregisterActive(target)
            runCatching { target.close() }
            return null
        }
        return target
    }

    private fun handle(client: Socket) {
        if (!registerActive(client)) {
            runCatching { client.close() }
            return
        }
        var target: Socket? = null
        try {
            if (!running.get()) return
            client.soTimeout = 30_000
            val input = BufferedInputStream(client.getInputStream())
            val header = readHeader(input) ?: return
            // 调用方认证在任何转发/解析目标之前：缺失/错误凭证
            // 407 fail-closed，不连目标、不计数、凭证不进日志。
            val caller = credential
            if (caller == null || !caller.isAuthorized(header.text)) {
                reject(
                    client, "407 Proxy Authentication Required",
                    "调用方凭证缺失或错误，拒绝转发（fail-closed）",
                    "Proxy-Authenticate: Basic realm=\"gateway-probe\"\r\n",
                )
                return
            }
            val connect = GatewayConnectRequest.parse(header.text)
            if (connect != null) {
                target = connectAllowed(client, connect.host, connect.port, false)
                    ?: return
                connectCount.incrementAndGet()
                lastTarget = "${connect.host}:${connect.port}"
                onEvent("CONNECT ${connect.host}:${connect.port}")
                val out = client.getOutputStream()
                out.write("HTTP/1.1 200 Connection Established\r\n\r\n".toByteArray())
                out.flush()
                if (header.leftover.isNotEmpty()) {
                    bytesFromClient.addAndGet(header.leftover.size.toLong())
                    target.getOutputStream().write(header.leftover)
                    target.getOutputStream().flush()
                }
                relayBoth(client, input, target)
                return
            }
            val rewritten = GatewayHttpRewrite.rewriteAbsoluteHttp(header.text)
            if (rewritten == null) {
                reject(
                    client, "405 Method Not Allowed",
                    "只支持 CONNECT 与绝对 URI HTTP",
                )
                return
            }
            target = connectAllowed(client, rewritten.host, rewritten.port, true)
                ?: return
            httpCount.incrementAndGet()
            lastTarget = "${rewritten.host}:${rewritten.port}"
            onEvent("HTTP ${rewritten.host}:${rewritten.port} ${rewritten.path}")
            val payload = rewritten.head.toByteArray() + header.leftover
            bytesFromClient.addAndGet(payload.size.toLong())
            target.getOutputStream().write(payload)
            target.getOutputStream().flush()
            relayBoth(client, input, target)
        } catch (e: Exception) {
            if (running.get()) {
                onEvent("代理连接失败（不改直连）：${e.message}")
            }
        } finally {
            target?.let {
                unregisterActive(it)
                runCatching { it.close() }
            }
            unregisterActive(client)
            runCatching { client.close() }
        }
    }

    private class Header(val text: String, val leftover: ByteArray)

    private fun readHeader(input: InputStream): Header? {
        val buffer = ByteArrayOutputStream()
        val terminator = "\r\n\r\n".toByteArray()
        while (buffer.size() <= 16_384) {
            val b = input.read()
            if (b < 0) return null
            buffer.write(b)
            val bytes = buffer.toByteArray()
            if (bytes.size >= 4 &&
                bytes.copyOfRange(bytes.size - 4, bytes.size).contentEquals(terminator)
            ) {
                // 头后多读的字节由 BufferedInputStream 保留在流里，
                // 这里逐字节读不会越过头尾，leftover 为空。
                return Header(String(bytes.copyOf(bytes.size - 4)), ByteArray(0))
            }
        }
        return null
    }

    private fun relayBoth(client: Socket, clientIn: InputStream, target: Socket) {
        target.soTimeout = 120_000
        val up = Thread {
            pump(clientIn, target.getOutputStream(), bytesFromClient)
            runCatching { target.shutdownOutput() }
        }.apply { isDaemon = true }
        up.start()
        pump(BufferedInputStream(target.getInputStream()), client.getOutputStream(), bytesFromTarget)
        runCatching { client.close() }
        runCatching { target.close() }
    }

    private fun pump(input: InputStream, output: OutputStream, counter: AtomicLong) {
        val buf = ByteArray(65_536)
        try {
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                counter.addAndGet(n.toLong())
                output.write(buf, 0, n)
                output.flush()
            }
        } catch (_: Exception) {
            // 对端关闭即结束转发；失败已在事件流可见，不静默直连。
        }
    }
}

/**
 * 网络库探针：全部显式经 127.0.0.1:port，无直连回退。
 * HTTPS / 长连接与 WebSocket 都走手写 CONNECT 隧道（显式带
 * Proxy-Authorization）+ TLS；WebSocket 再加最小 RFC6455
 * 握手/文本帧。
 */
object GatewayProbeClient {
    fun javaProxy(port: Int): Proxy =
        Proxy(Proxy.Type.HTTP, InetSocketAddress("127.0.0.1", port))

    /**
     * 对 loopback 代理发带调用方凭证的 CONNECT 并返回已建立
     * 隧道。365 真机教训：HttpURLConnection.setRequestProperty
     * ("Proxy-Authorization") 不会带进 CONNECT 请求，代理恒
     * 407；必须手动 CONNECT 显式带头（与 WebSocket 探针同路）。
     */
    fun connectTunnel(
        host: String, port: Int, credential: GatewayCallerCredential,
    ): Socket {
        val raw = Socket()
        try {
            raw.connect(InetSocketAddress("127.0.0.1", port), 15_000)
            raw.soTimeout = 30_000
            val out = raw.getOutputStream()
            // 逐字节读响应头（不缓冲）：缓冲读可能把隧道首字节
            // 吞进 BufferedInputStream，返回裸 socket 后即丢失。
            val input = raw.getInputStream()
            out.write(
                ("CONNECT $host:443 HTTP/1.1\r\nHost: $host:443\r\n" +
                    "Proxy-Authorization: ${credential.headerValue}\r\n" +
                    "Proxy-Connection: keep-alive\r\n\r\n").toByteArray(),
            )
            out.flush()
            val statusLine = readLine(input)
            val status = statusLine.split(" ").getOrNull(1)?.toIntOrNull()
            check(status == 200) { "CONNECT 被代理拒绝：$statusLine" }
            while (true) {
                val line = readLine(input)
                if (line.isEmpty()) break
            }
            return raw
        } catch (e: Exception) {
            runCatching { raw.close() }
            throw e
        }
    }

    /**
     * 隧道上起 TLS：显式 SNI + HTTPS 主机名校验。手写 CONNECT
     * 替代 HttpURLConnection 后若只 createSocket，证书链虽验、
     * 主机名不验，等于降级；两条探针（HTTPS/WebSocket）共用。
     */
    fun tlsSocket(raw: Socket, host: String): SSLSocket {
        val tls = (SSLSocketFactory.getDefault() as SSLSocketFactory)
            .createSocket(raw, host, 443, true) as SSLSocket
        tls.soTimeout = 30_000
        val params = tls.sslParameters
        params.serverNames = listOf(SNIHostName(host))
        params.endpointIdentificationAlgorithm = "HTTPS"
        tls.sslParameters = params
        return tls
    }

    /** 返回 (status, body)。失败抛错，调用方明说，不改直连。 */
    fun httpsGetViaProxy(
        url: String, port: Int, credential: GatewayCallerCredential,
    ): Pair<Int, String> {
        val parsed = URL(url)
        require(parsed.protocol == "https") { "探针只支持 https：$url" }
        val host = parsed.host
        val path = (parsed.path.ifEmpty { "/" }) +
            if (parsed.query.isNullOrEmpty()) "" else "?${parsed.query}"
        connectTunnel(host, port, credential).use { raw ->
            val tls = tlsSocket(raw, host)
            val out = BufferedOutputStream(tls.getOutputStream())
            val input = BufferedInputStream(tls.getInputStream())
            out.write(
                ("GET $path HTTP/1.1\r\nHost: $host\r\n" +
                    "Accept: */*\r\nConnection: close\r\n\r\n").toByteArray(),
            )
            out.flush()
            val statusLine = readLine(input)
            val status = statusLine.split(" ").getOrNull(1)?.toIntOrNull()
                ?: error("探针响应状态行异常：$statusLine")
            var chunked = false
            var contentLength = -1L
            while (true) {
                val line = readLine(input)
                if (line.isEmpty()) break
                val lower = line.lowercase()
                if (lower.startsWith("transfer-encoding:") &&
                    lower.contains("chunked")) chunked = true
                if (lower.startsWith("content-length:")) {
                    contentLength = line.substringAfter(':').trim()
                        .toLongOrNull() ?: -1L
                }
            }
            val body = when {
                chunked -> readChunked(input)
                contentLength >= 0 -> readExactly(input, contentLength)
                else -> input.readBytes()
            }
            return status to String(body, Charsets.UTF_8)
        }
    }

    private fun readExactly(input: InputStream, length: Long): ByteArray {
        check(length in 0..10_000_000) { "探针响应过大：$length" }
        val payload = ByteArray(length.toInt())
        var offset = 0
        while (offset < payload.size) {
            val n = input.read(payload, offset, payload.size - offset)
            check(n > 0) { "探针响应截断" }
            offset += n
        }
        return payload
    }

    private fun readChunked(input: InputStream): ByteArray {
        val out = ByteArrayOutputStream()
        while (true) {
            val size = readLine(input).trim().substringBefore(';')
                .toIntOrNull(16) ?: error("探针 chunk 大小异常")
            if (size == 0) {
                while (readLine(input).isNotEmpty()) { /* trailers */ }
                break
            }
            out.write(readExactly(input, size.toLong()))
            check(readLine(input).isEmpty()) { "探针 chunk 尾异常" }
            check(out.size() <= 10_000_000) { "探针响应过大" }
        }
        return out.toByteArray()
    }

    /**
     * WSS echo 探针：先对 loopback 代理发 CONNECT，再在隧道上
     * 做 TLS 与 WebSocket 握手，发送随机串并读回一帧。
     * 任一步失败抛错（看代理日志有无 CONNECT 判覆盖）。
     */
    fun webSocketEchoViaProxy(
        host: String, path: String, token: String, port: Int,
        credential: GatewayCallerCredential,
    ): String {
        connectTunnel(host, port, credential).use { raw ->
            val tls = tlsSocket(raw, host)
            val out = BufferedOutputStream(tls.getOutputStream())
            val input = BufferedInputStream(tls.getInputStream())
            val key = Base64.getEncoder()
                .encodeToString(ByteArray(16).also { SecureRandom().nextBytes(it) })
            out.write(
                ("GET $path HTTP/1.1\r\nHost: $host\r\nUpgrade: websocket\r\n" +
                    "Connection: Upgrade\r\nSec-WebSocket-Key: $key\r\n" +
                    "Sec-WebSocket-Version: 13\r\n\r\n").toByteArray(),
            )
            out.flush()
            val handshake = readLine(input)
            check(handshake.contains(" 101")) { "WebSocket 握手失败：$handshake" }
            while (true) {
                val line = readLine(input)
                if (line.isEmpty()) break
            }
            out.write(maskedTextFrame(token))
            out.flush()
            return readTextFrame(input)
        }
    }

    private fun readLine(input: InputStream): String {
        val buffer = ByteArrayOutputStream()
        while (true) {
            val b = input.read()
            check(b >= 0) { "连接提前关闭" }
            if (b == '\n'.code) break
            if (b != '\r'.code) buffer.write(b)
        }
        return buffer.toString(Charsets.UTF_8.name())
    }

    private fun maskedTextFrame(text: String): ByteArray {
        val payload = text.toByteArray()
        val mask = ByteArray(4).also { SecureRandom().nextBytes(it) }
        val out = ByteArrayOutputStream()
        out.write(0x81)
        when {
            payload.size < 126 -> out.write(0x80 or payload.size)
            payload.size <= 0xFFFF -> {
                out.write(0x80 or 126)
                out.write(payload.size shr 8)
                out.write(payload.size and 0xFF)
            }
            else -> error("探针帧过大")
        }
        out.write(mask)
        payload.forEachIndexed { i, byte ->
            out.write(byte.toInt() xor mask[i % 4].toInt())
        }
        return out.toByteArray()
    }

    private fun readTextFrame(input: InputStream): String {
        val first = input.read()
        check(first >= 0) { "WebSocket 无回帧" }
        val second = input.read()
        check(second >= 0) { "WebSocket 回帧截断" }
        var length = (second and 0x7F).toLong()
        when (length) {
            126L -> length = ((input.read() shl 8) or input.read()).toLong()
            127L -> {
                length = 0
                repeat(8) { length = (length shl 8) or input.read().toLong() }
            }
        }
        check(length in 0..1_000_000) { "WebSocket 回帧长度异常：$length" }
        val masked = second and 0x80 != 0
        val mask = if (masked) ByteArray(4) { input.read().toByte() } else null
        val payload = ByteArray(length.toInt())
        var offset = 0
        while (offset < payload.size) {
            val n = input.read(payload, offset, payload.size - offset)
            check(n > 0) { "WebSocket 回帧截断" }
            offset += n
        }
        if (mask != null) {
            for (i in payload.indices) {
                payload[i] = (payload[i].toInt() xor mask[i % 4].toInt()).toByte()
            }
        }
        return String(payload, Charsets.UTF_8)
    }
}

/**
 * WebView 代理接入（androidx.webkit ProxyController）。
 *
 * 注意：ProxyController 是进程级覆盖，故探针 Activity 在
 * AndroidManifest 声明独立进程 :gatewayprobe，该进程只创建
 * 探针 WebView，设置/清除不影响主进程四腿 WebView。探针打开时设置、
 * 关闭/离开页面时清除；设置失败或无此依赖时返回失败原因，
 * 调用方必须拒绝加载 WebView（fail-closed），不静默直连。
 * 探针 WebView 必须在设置成功之后才创建并 load。
 */
/**
 * WebView 代理设置的一次性结算门（纯逻辑，可单测）。
 *
 * 366/分支真机根因：旧 apply() 在按钮 onClick 主线程里
 * CountDownLatch.await 等 ProxyController 回调，回调投递被
 * 主线程自己堵死，5 秒超时 + ANR，WebView 根本没创建。
 * 现改为全异步：主线程只发起、立刻返回，回调/超时都在
 * 主线程 Looper 结算；本门保证每次设置只结算一次：
 * - 回调先到：交付成功，调用方这时才可创建 WebView；
 * - 超时先到：交付失败（fail-closed），迟到回调必须清掉
 *   可能已生效的覆盖，不许超时后悄悄变成已设置；
 * - 设置中被 clear（关开关/离开页）：迟到回调只清覆盖、
 *   不交付成功；已被更新一次设置取代时不许清新覆盖。
 */
internal class GatewayWebViewApplyGate {
    enum class CallbackAction { DELIVER_SUCCESS, CLEAR_LATE, IGNORE }
    enum class TimeoutAction { DELIVER_TIMEOUT, CLEAR_CANCELLED, IGNORE }

    private var latest = 0
    private val settled = mutableSetOf<Int>()
    private val cancelled = mutableSetOf<Int>()

    @Synchronized
    fun begin(): Int = ++latest

    @Synchronized
    fun onCallback(generation: Int): CallbackAction {
        if (generation in settled || generation in cancelled) {
            settled.add(generation)
            return if (generation == latest) {
                CallbackAction.CLEAR_LATE
            } else {
                CallbackAction.IGNORE
            }
        }
        settled.add(generation)
        return CallbackAction.DELIVER_SUCCESS
    }

    @Synchronized
    fun onTimeout(generation: Int): TimeoutAction {
        if (generation in settled) return TimeoutAction.IGNORE
        settled.add(generation)
        return when {
            generation in cancelled && generation == latest ->
                TimeoutAction.CLEAR_CANCELLED
            generation in cancelled -> TimeoutAction.IGNORE
            else -> TimeoutAction.DELIVER_TIMEOUT
        }
    }

    /** 同步失败（不支持/抛错）结算；已结算返回 false 不重复交付。 */
    @Synchronized
    fun onSyncFailure(generation: Int): Boolean {
        if (generation in settled || generation in cancelled) return false
        settled.add(generation)
        return true
    }

    /** clear() 时把最新一次未结算设置标记取消，迟到回调只清不交付。 */
    @Synchronized
    fun cancelLatestPending() {
        if (latest > 0 && latest !in settled) cancelled.add(latest)
    }
}

object GatewayWebViewProxy {
    private val gate = GatewayWebViewApplyGate()
    private val mainHandler =
        android.os.Handler(android.os.Looper.getMainLooper())
    private val mainExecutor =
        java.util.concurrent.Executor { command -> mainHandler.post(command) }

    /**
     * 异步设置代理覆盖，绝不在主线程等待。
     * onResult 在主线程回调：null=设置成功（这时才可创建
     * WebView 并 load）；非 null=失败原因，调用方必须拒绝
     * 加载（fail-closed）。凭证经探针页
     * WebViewClient.onReceivedHttpAuthRequest 应答（只应答
     * 127.0.0.1 代理的 407），规则本身不嵌凭证。
     */
    fun applyAsync(port: Int, onResult: (String?) -> Unit) {
        val generation = gate.begin()
        val timeout = Runnable {
            when (gate.onTimeout(generation)) {
                GatewayWebViewApplyGate.TimeoutAction.DELIVER_TIMEOUT ->
                    onResult(
                        "WebView 代理设置失败（ProxyController 设置超时），" +
                            "拒绝直连加载 WebView（fail-closed）",
                    )
                GatewayWebViewApplyGate.TimeoutAction.CLEAR_CANCELLED ->
                    clearOverride()
                GatewayWebViewApplyGate.TimeoutAction.IGNORE -> Unit
            }
        }
        try {
            check(
                androidx.webkit.WebViewFeature.isFeatureSupported(
                    androidx.webkit.WebViewFeature.PROXY_OVERRIDE,
                ),
            ) { "设备 WebView 不支持 PROXY_OVERRIDE" }
            val config = androidx.webkit.ProxyConfig.Builder()
                .addProxyRule("127.0.0.1:$port")
                .build()
            mainHandler.postDelayed(timeout, 5_000)
            androidx.webkit.ProxyController.getInstance().setProxyOverride(
                config,
                mainExecutor,
                Runnable {
                    mainHandler.removeCallbacks(timeout)
                    when (gate.onCallback(generation)) {
                        GatewayWebViewApplyGate.CallbackAction
                            .DELIVER_SUCCESS -> onResult(null)
                        GatewayWebViewApplyGate.CallbackAction
                            .CLEAR_LATE -> clearOverride()
                        GatewayWebViewApplyGate.CallbackAction
                            .IGNORE -> Unit
                    }
                },
            )
        } catch (e: Exception) {
            mainHandler.removeCallbacks(timeout)
            if (gate.onSyncFailure(generation)) {
                // 统一异步交付，避免在点击处理中重入改 UI 状态。
                mainHandler.post {
                    onResult(
                        "WebView 代理设置失败（${e.message}），" +
                            "拒绝直连加载 WebView（fail-closed）",
                    )
                }
            }
        }
    }

    fun clear() {
        // 设置在途时先标记取消：迟到回调只清覆盖、不交付成功，
        // 不许关开关后覆盖又悄悄生效。
        gate.cancelLatestPending()
        clearOverride()
    }

    private fun clearOverride() {
        runCatching {
            androidx.webkit.ProxyController.getInstance().clearProxyOverride(
                mainExecutor,
                Runnable {},
            )
        }
    }
}
// 证据口径：随机串回显 + CONNECT 计数增加 + 上下行字节，三者齐才判覆盖。

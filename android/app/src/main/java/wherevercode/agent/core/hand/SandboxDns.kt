package wherevercode.agent.core.hand

import android.content.Context
import android.net.ConnectivityManager
import java.io.File
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * App 沙盒 DNS 修复（2026-12-24 Funk 令一块修）。
 *
 * 根因：沙盒 opencode 是 musl/Bun 二进制，解析走 /etc/resolv.conf；
 * Android App 沙盒没有该文件，musl/c-ares 无配置时默认 nameserver
 * 是 127.0.0.1:53，而本机没人听 53，于是 getaddrinfo EAI_AGAIN，
 * 直连国内模型也连不上（代理侧解析只能绕、不能修直连）。
 *
 * 修法：App 自己在 127.0.0.1:53 起 UDP DNS 转发器，上游取系统
 * 当前网络的 dnsServers（ConnectivityManager LinkProperties），
 * 取不到退 223.5.5.5 / 1.1.1.1；同时把同一份上游写进
 * <state>/p3/etc/resolv.conf 供认该文件的工具/后续垫片重定向用。
 * 绑 53 失败（被占/系统不许）只记 diag 不崩、不假装已修；
 * 转发只回环监听，不对外提供 DNS 服务。真机 NOT_RUN 如实标注，
 * 以 diag.log 的 sandbox_dns 行与沙盒真实回复为准。
 * round2: execshim 重定向见 ensureWithUpstreams 注释。
 */
object SandboxDns {
    const val LISTEN_PORT = 53
    /** Unprivileged fallback when binding 53 is denied (EACCES). */
    const val FALLBACK_PORT = 15353
    val FALLBACK_SERVERS = listOf("223.5.5.5", "1.1.1.1")

    @Volatile
    private var forwarder: DnsForwarder? = null

    @Volatile
    private var degraded: Boolean = false

    @Volatile
    private var lastStateDir: File? = null

    @Volatile
    private var currentUpstreams: List<String> = emptyList()

    @Volatile
    private var currentUpstreamPort: Int = 53

    /** 系统 DNS 优先、去重、只留 IP 字面；空则退 fallback。 */
    fun pickUpstreams(systemServers: List<String>): List<String> {
        val cleaned = systemServers.map { it.trim() }
            .filter { it.isNotEmpty() && isIpLiteral(it) }
            .distinct()
        return cleaned.ifEmpty { FALLBACK_SERVERS }
    }

    fun isIpLiteral(host: String): Boolean {
        if (host.contains(':')) {
            return host.all { it in '0'..'9' || it in 'a'..'f' ||
                it in 'A'..'F' || it == ':' || it == '.' }
        }
        val parts = host.split('.')
        return parts.size == 4 && parts.all {
            it.isNotEmpty() && it.all { c -> c.isDigit() } &&
                (it.toIntOrNull() ?: -1) in 0..255
        }
    }

    fun resolvConfContent(servers: List<String>): String =
        pickUpstreams(servers).joinToString("\n", postfix = "\n") {
            "nameserver $it"
        } + "options timeout:3 attempts:2\n"

    fun resolvConfFile(stateDir: File): File =
        File(stateDir, "p3/etc/resolv.conf")

    fun writeResolvConf(stateDir: File, servers: List<String>): File {
        val file = resolvConfFile(stateDir)
        file.parentFile?.mkdirs()
        file.writeText(resolvConfContent(servers))
        return file
    }

    /** Actual forwarder endpoint, read by the opencode wrapper at
     * launch to export P3_SANDBOX_DNS for the execshim DNS redirect
     * (musl/c-ares default 127.0.0.1:53 UDP -> this endpoint). */
    fun endpointFile(stateDir: File): File =
        File(stateDir, "p3/etc/sandbox-dns.endpoint")

    fun writeEndpoint(stateDir: File, port: Int): File {
        val file = endpointFile(stateDir)
        file.parentFile?.mkdirs()
        file.writeText("127.0.0.1:$port\n")
        return file
    }

    fun systemDnsServers(context: Context): List<String> = try {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE)
            as ConnectivityManager
        val network = cm.activeNetwork
        val props = network?.let { cm.getLinkProperties(it) }
        props?.dnsServers?.mapNotNull { it.hostAddress } ?: emptyList()
    } catch (_: Exception) {
        emptyList()
    }

    /**
     * 起转发器（幂等）+ 写 resolv.conf。返回状态行；失败不抛，
     * diag.log 记 sandbox_dns 事件，调用方不被 DNS 拖死。
     *
     * 权限降级：53 是特权端口，普通 App 绑必 EACCES（378 真机
     * diag 即此），旧实现绑失败只记日志、resolv.conf 写在
     * p3/etc 下 musl 也不读，等于无降级。现在 53 失败自动降到
     * [FALLBACK_PORT]（再失败用临时端口）继续转发，状态行与
     * diag 明确标 degraded。musl/c-ares 不读 p3/etc/resolv.conf、
     * 也不认 P3_SANDBOX_DNS，默认只发 127.0.0.1:53；端到端消费
     * 靠 execshim（已 LD_PRELOAD 进 musl opencode 进程）把
     * 127.0.0.1:53 UDP 改到本转发器高端口、回包源端口改回 53，
     * 端点经 sandboxEnv 的 P3_SANDBOX_DNS 与 endpoint 文件
     * （wrapper 启动注入）出口。真机解析仍须验，不假装已通。
     */
    @Synchronized
    fun ensure(context: Context, stateDir: File): String =
        ensureWithUpstreams(stateDir, systemDnsServers(context))

    @Synchronized
    fun ensureWithUpstreams(
        stateDir: File,
        systemServers: List<String>,
        primaryPort: Int = LISTEN_PORT,
        fallbackPort: Int = FALLBACK_PORT,
        upstreamPort: Int = 53,
    ): String {
        val upstreams = pickUpstreams(systemServers)
        val conf = runCatching { writeResolvConf(stateDir, upstreams) }
            .getOrNull()
        lastStateDir = stateDir
        val existing = forwarder
        if (existing != null && existing.isRunning()) {
            if (upstreams == currentUpstreams &&
                upstreamPort == currentUpstreamPort) {
                runCatching { writeEndpoint(stateDir, existing.port) }
                return "sandbox_dns already_running " +
                    "port=${existing.port} degraded=$degraded " +
                    "upstreams=${upstreams.joinToString(",")}"
            }
            // Network changed: the running forwarder still points at
            // the old network's DNS servers. Restart it on the new
            // upstreams instead of silently forwarding to stale
            // servers (root cause of EAI_AGAIN after a network
            // switch); the bind below re-degrades 53 -> fallback.
            existing.stop()
            forwarder = null
            P3Native.appendDiag(stateDir, "sandbox_dns", mapOf(
                "enabled" to true, "event" to "upstream_changed",
                "from" to currentUpstreams.joinToString(","),
                "to" to upstreams.joinToString(",")))
        }
        val candidates = listOf(
            primaryPort to false, fallbackPort to true, 0 to true,
        ).distinctBy { it.first }
        var primaryError: Exception? = null
        var lastError: Exception? = null
        for ((port, isFallback) in candidates) {
            try {
                val started = DnsForwarder(
                    upstreams.map { InetSocketAddress(it, upstreamPort) }, port)
                val bound = started.start()
                forwarder = started
                degraded = isFallback
                currentUpstreams = upstreams
                currentUpstreamPort = upstreamPort
                runCatching { writeEndpoint(stateDir, bound) }
                val line = if (!isFallback) {
                    "sandbox_dns listening 127.0.0.1:$bound " +
                        "upstreams=${upstreams.joinToString(",")} " +
                        "resolv_conf=" +
                        (conf?.absolutePath ?: "write_failed")
                } else {
                    "sandbox_dns degraded fallback_port=127.0.0.1:$bound " +
                        "shim_redirect=127.0.0.1:53->127.0.0.1:$bound " +
                        "primary_bind_failed=${primaryError?.message} " +
                        "upstreams=${upstreams.joinToString(",")} " +
                        "resolv_conf=" +
                        (conf?.absolutePath ?: "write_failed")
                }
                P3Native.appendDiag(stateDir, "sandbox_dns", mapOf(
                    "enabled" to true, "degraded" to isFallback,
                    "port" to bound,
                    "error" to (primaryError?.message ?: ""),
                    "upstreams" to upstreams.joinToString(",")))
                return line
            } catch (e: Exception) {
                lastError = e
                if (!isFallback) primaryError = e
            }
        }
        forwarder = null
        degraded = false
        currentUpstreams = emptyList()
        runCatching { endpointFile(stateDir).delete() }
        P3Native.appendDiag(stateDir, "sandbox_dns", mapOf(
            "enabled" to false, "degraded" to false,
            "error" to "primary=${primaryError?.message} " +
                "fallback=${lastError?.message}",
            "upstreams" to upstreams.joinToString(",")))
        return "sandbox_dns bind_failed: ${primaryError?.message}; " +
            "fallback_failed: ${lastError?.message} " +
            "(resolv_conf=${conf?.absolutePath ?: "write_failed"})"
    }

    @Synchronized
    fun stop() {
        forwarder?.stop()
        forwarder = null
        degraded = false
        currentUpstreams = emptyList()
        lastStateDir?.let { runCatching { endpointFile(it).delete() } }
    }

    fun isRunning(): Boolean = forwarder?.isRunning() == true

    /** True when running on the fallback port, not 53. */
    fun isDegraded(): Boolean = degraded && isRunning()

    /** Actual listen port, or -1 when the forwarder is down. */
    fun listenPort(): Int = if (isRunning()) forwarder!!.port else -1
}

/**
 * 最小 UDP DNS 转发器：查询报文原样转上游、响应原样回客户端，
 * 不解析问题段（不改写 ID/域名），上游逐个试、单上游超时
 * [timeoutMs]。只绑回环。
 */
class DnsForwarder(
    private val upstreams: List<InetSocketAddress>,
    private val listenPort: Int = SandboxDns.LISTEN_PORT,
    private val timeoutMs: Int = 2500,
) {
    private val running = AtomicBoolean(false)
    private var socket: DatagramSocket? = null
    @Volatile var port: Int = -1
        private set
    val forwardedCount = AtomicInteger(0)
    val failedCount = AtomicInteger(0)

    fun isRunning(): Boolean = running.get() && socket?.isClosed == false

    fun start(): Int {
        port.takeIf { it > 0 && isRunning() }?.let { return it }
        val bound = DatagramSocket(
            listenPort, InetAddress.getByName("127.0.0.1"))
        socket = bound
        port = bound.localPort
        running.set(true)
        Thread({
            val buf = ByteArray(4096)
            while (running.get()) {
                val packet = DatagramPacket(buf, buf.size)
                try {
                    bound.receive(packet)
                } catch (_: Exception) {
                    break
                }
                val query = packet.data.copyOf(packet.length)
                val client = InetSocketAddress(packet.address, packet.port)
                Thread({ forward(bound, query, client) },
                    "sandbox-dns-fwd").apply { isDaemon = true; start() }
            }
        }, "sandbox-dns").apply { isDaemon = true; start() }
        return port
    }

    private fun forward(
        listen: DatagramSocket, query: ByteArray,
        client: InetSocketAddress,
    ) {
        for (upstream in upstreams) {
            try {
                DatagramSocket().use { out ->
                    out.soTimeout = timeoutMs
                    out.connect(upstream)
                    out.send(DatagramPacket(query, query.size, upstream))
                    val buf = ByteArray(4096)
                    val resp = DatagramPacket(buf, buf.size)
                    out.receive(resp)
                    // 响应 ID 必须与查询一致，防串话/伪造回包。
                    if (resp.length >= 2 && query.size >= 2 &&
                        resp.data[0] == query[0] && resp.data[1] == query[1]
                    ) {
                        // Count before replying: a client that has
                        // received the response must already observe
                        // this forward in forwardedCount (incrementing
                        // after send raced the receiver).
                        forwardedCount.incrementAndGet()
                        try {
                            listen.send(DatagramPacket(
                                resp.data, resp.length, client))
                        } catch (e: Exception) {
                            forwardedCount.decrementAndGet()
                            throw e
                        }
                        return
                    }
                }
            } catch (_: Exception) {
                // 试下一个上游；全失败不回包，客户端自行超时重试。
            }
        }
        failedCount.incrementAndGet()
    }

    fun stop() {
        running.set(false)
        runCatching { socket?.close() }
        socket = null
        port = -1
    }
}

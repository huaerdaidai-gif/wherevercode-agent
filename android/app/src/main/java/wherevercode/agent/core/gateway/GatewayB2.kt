// WhereverCode Agent — Android
//
// 网关阶段 B2 安卓最小交付（2026-12-24）：正式版进四腿主进程。
// 开关默认关；手填一个节点（VLESS+REALITY 或 AnyTLS，Funk
// 2026-12-24 批准加 AnyTLS 用其现有机场节点；不内置节点/订阅/密钥，
// 节点参数 Keystore 加密存、不进日志）；豆包直连、其余（Gemini 等）
// 走节点，绝不直连兜底。本地 loopback CONNECT 代理做路由：
// bypass/doubao-direct 直连，node 经本地内核 SOCKS5 上游
// （域名 ATYP=domain 透传、远端解析）；内核/节点不可用 502
// fail-closed。WebView 代理经 ProxyController 设置成功前不许 load；
// onReceivedHttpAuthRequest 只应答 127.0.0.1 代理 407（最小钩子，
// 不碰脚本/确认逻辑）。内核宿主为现有 specialUse 前台服务进程
// （AgentService 同进程）+ partial WakeLock/WifiLock（开关开时持有）。
// 切网回调断旧上游连接、保留本地端口、按需重连；关开关清除
// 代理覆盖并重建 WebView，不自动降级直连。真实节点/出口/真机
// NOT_RUN 如实标注，诊断出口 IP 未实测时明说未实测。
// CI 口径：实质 job 须在提交头实跑，skipped 不计通过。

package wherevercode.agent.core.gateway

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkRequest
import android.net.wifi.WifiManager
import android.os.PowerManager
import android.os.Process as AndroidProcess
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.io.BufferedInputStream
import java.io.File
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.KeyStore
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import org.json.JSONObject

/** 节点协议类型：旧存量 JSON 无 type 字段时按 VLESS+REALITY 兼容。 */
enum class GatewayNodeType { VLESS_REALITY, ANYTLS }

/** 手填节点参数（无默认值、无内置节点；密钥字段不进日志/toString）。 */
data class GatewayNodeConfig(
    val server: String,
    val port: Int,
    val uuid: String = "",
    val realityPublicKey: String = "",
    val shortId: String = "",
    val sni: String,
    val flow: String = "xtls-rprx-vision",
    /**
     * 旧版手填本地 SOCKS 端口，仅保留 JSON 兼容；round2 起不再作为
     * 内核就绪依据，内核由 [GatewayB2CoreLifecycle] 主进程托管启动。
     */
    val coreSocksPort: Int = 0,
    val type: GatewayNodeType = GatewayNodeType.VLESS_REALITY,
    /** AnyTLS 密码认证（仅 type=ANYTLS 用；不进日志/toString）。 */
    val password: String = "",
    /**
     * AnyTLS 外层 TLS 证书校验（shoes tls verify，默认 true）。
     * 机场自签证书节点须由用户显式关（skip-cert-verify），不默认放行。
     */
    val tlsVerify: Boolean = true,
) {
    override fun toString(): String =
        "GatewayNodeConfig(type=$type, server=$server, port=$port, sni=$sni, " +
            "flow=$flow, tlsVerify=$tlsVerify, coreSocksPort=$coreSocksPort, " +
            "uuid=<redacted>, realityPublicKey=<redacted>, shortId=<redacted>, " +
            "password=<redacted>)"

    fun validate(): String? {
        if (server.isBlank() || server.contains(' ') || server.contains('/')) {
            return "节点 server 无效"
        }
        if (port !in 1..65535) return "节点 port 无效"
        if (sni.isBlank() || sni.contains(' ') || sni.contains('/')) {
            return if (type == GatewayNodeType.ANYTLS) "AnyTLS SNI 无效"
            else "REALITY SNI 无效"
        }
        if (coreSocksPort !in 0..65535) return "本地内核 SOCKS 端口无效"
        return when (type) {
            GatewayNodeType.VLESS_REALITY -> {
                if (runCatching { UUID.fromString(uuid) }.isFailure) {
                    return "节点 UUID 无效"
                }
                if (realityPublicKey.isBlank()) return "REALITY public key 为空"
                if (shortId.isBlank() || shortId.length % 2 != 0 ||
                    !shortId.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }
                ) return "REALITY short id 无效（须偶数位 hex）"
                if (flow.isNotBlank() && flow != "xtls-rprx-vision") {
                    return "flow 只支持 xtls-rprx-vision 或空"
                }
                null
            }
            GatewayNodeType.ANYTLS -> {
                if (password.isBlank()) return "AnyTLS 密码为空"
                if (password.any { it.isISOControl() }) return "AnyTLS 密码含控制字符"
                null
            }
        }
    }

    fun toJson(): String = JSONObject()
        .put("server", server).put("port", port).put("uuid", uuid)
        .put("realityPublicKey", realityPublicKey).put("shortId", shortId)
        .put("sni", sni).put("flow", flow).put("coreSocksPort", coreSocksPort)
        .put("type", type.name).put("password", password)
        .put("tlsVerify", tlsVerify)
        .toString()

    companion object {
        fun fromJson(text: String): GatewayNodeConfig? = runCatching {
            val o = JSONObject(text)
            GatewayNodeConfig(
                server = o.getString("server"),
                port = o.getInt("port"),
                uuid = o.optString("uuid", ""),
                realityPublicKey = o.optString("realityPublicKey", ""),
                shortId = o.optString("shortId", ""),
                sni = o.getString("sni"),
                flow = o.optString("flow", "xtls-rprx-vision"),
                coreSocksPort = o.optInt("coreSocksPort", 0),
                // 旧存量 JSON 无 type：按 VLESS+REALITY 兼容；
                // 未知 type 抛错被 runCatching 吞为 null（fail-closed）。
                type = GatewayNodeType.valueOf(
                    o.optString("type", GatewayNodeType.VLESS_REALITY.name),
                ),
                password = o.optString("password", ""),
                tlsVerify = o.optBoolean("tlsVerify", true),
            )
        }.getOrNull()
    }
}

enum class GatewayRoute { BYPASS, DOUBAO_DIRECT, NODE }

/** B2 路由（与 B1 RoutePolicy 同口径，纯逻辑可单测）。 */
object GatewayB2RoutePolicy {
    fun decide(host: String): GatewayRoute {
        val h = GatewayDestinationPolicy.normalizeHost(host)
        if (h.isEmpty()) return GatewayRoute.NODE
        if (h == "localhost" || h.endsWith(".local") || h.endsWith(".ts.net") ||
            h == "cococolo.xyz" || h.endsWith(".cococolo.xyz")
        ) return GatewayRoute.BYPASS
        parseIpv4(h)?.let { b ->
            val a = b[0].toInt() and 0xff
            val c = b[1].toInt() and 0xff
            if (a == 127 || a == 10 || (a == 172 && c in 16..31) ||
                (a == 192 && c == 168) || (a == 100 && c in 64..127) ||
                a == 0 || (a == 169 && c == 254)
            ) return GatewayRoute.BYPASS
            return GatewayRoute.NODE
        }
        if (h.contains(':')) return GatewayRoute.NODE // IPv6 字面量走节点，不直连兜底
        if (h == "doubao.com" || h.endsWith(".doubao.com") ||
            h == "doubao.cn" || h.endsWith(".doubao.cn")
        ) return GatewayRoute.DOUBAO_DIRECT
        return GatewayRoute.NODE
    }

    private fun parseIpv4(h: String): ByteArray? {
        val parts = h.split('.')
        if (parts.size != 4) return null
        val out = ByteArray(4)
        for ((i, p) in parts.withIndex()) {
            val v = p.toIntOrNull() ?: return null
            if (v !in 0..255 || (p.length > 1 && p.startsWith("0"))) return null
            out[i] = v.toByte()
        }
        return out
    }
}

/** 加载门：开关关=正常直连四腿；开关开=代理设置成功前不许 load。 */
object GatewayB2LoadGate {
    sealed interface Decision {
        data object DirectAllowed : Decision
        data class ViaProxy(val port: Int) : Decision
        data class FailClosed(val reason: String) : Decision
    }

    fun decision(enabled: Boolean, proxyPort: Int?, proxyApplied: Boolean): Decision {
        if (!enabled) return Decision.DirectAllowed
        if (proxyPort == null || proxyPort <= 0) {
            return Decision.FailClosed("网关开关开但本地代理未启动，拒绝直连加载（fail-closed）")
        }
        if (!proxyApplied) {
            return Decision.FailClosed("网关代理覆盖未设置成功，拒绝加载（fail-closed）")
        }
        return Decision.ViaProxy(proxyPort)
    }

    /** 所有 loadUrl/reload 入口统一经此门：FailClosed 时绝不执行加载动作。 */
    fun guard(decision: Decision, load: () -> Unit): Boolean {
        if (decision is Decision.FailClosed) return false
        load()
        return true
    }

    fun allows(decision: Decision): Boolean = decision !is Decision.FailClosed
}

/**
 * shoes 客户端配置渲染（SOCKS5 入站 -> 节点出站）。
 * VLESS+REALITY：reality(public_key/short_id/sni_hostname/vision)
 * 套 vless(user_id)，与上游 examples/reality_vision_client.yaml 同形。
 * AnyTLS：tls(sni_hostname/verify) 套 anytls(password/udp_enabled)，
 * 与钉版 v0.3.8 上游 examples/anytls.yaml 客户端段同形；字段出处
 * src/config/types/client.rs ClientProxyConfig::Anytls（password 必填、
 * udp_enabled 默认 true）与 TlsClientRecord（verify 默认 true）。
 */
object GatewayB2CoreConfig {
    private fun q(v: String): String =
        "\"" + v.replace("\\", "\\\\").replace("\"", "\\\"")
            .replace("\n", "\\n").replace("\r", "\\r")
            .replace("\t", "\\t") + "\""

    fun render(node: GatewayNodeConfig, socksPort: Int): String {
        require(socksPort in 1..65535) { "内核 SOCKS 端口无效" }
        val head = listOf(
            "- address: " + q("127.0.0.1:$socksPort"),
            "  protocol:",
            "    type: socks",
            "  rules:",
            "    - masks: " + q("0.0.0.0/0"),
            "      action: allow",
            "      client_chain:",
            "        address: " + q("${node.server}:${node.port}"),
            "        protocol:",
        )
        val outbound = when (node.type) {
            GatewayNodeType.VLESS_REALITY -> listOf(
                "          type: reality",
                "          public_key: " + q(node.realityPublicKey),
                "          short_id: " + q(node.shortId),
                "          sni_hostname: " + q(node.sni),
                "          vision: ${node.flow == "xtls-rprx-vision"}",
                "          protocol:",
                "            type: vless",
                "            user_id: " + q(node.uuid),
            )
            GatewayNodeType.ANYTLS -> listOf(
                "          type: tls",
                "          verify: ${node.tlsVerify}",
                "          sni_hostname: " + q(node.sni),
                "          protocol:",
                "            type: anytls",
                "            password:" + " " + q(node.password),
                "            udp_enabled: true",
            )
        }
        return (head + outbound + "").joinToString("\n")
    }
}

/**
 * 内核生命周期（round2）：由 AgentService 所在主进程托管启动
 * nativeLibraryDir/libshoes.so（jniLibs 打包，exec 模式同 libnode.so），
 * 配置落私有目录 0600，就绪以 SOCKS 端口探针为准；二进制缺失/
 * 启动失败/探针超时一律 Failed，node 路由 502 fail-closed，
 * 绝不以手填外部端口冒充已集成。切网 restart，关开关 stop 并删配置。
 * 同进程验证：记录宿主 pid（Process.myPid）与子进程 pid。
 */
class GatewayB2CoreLifecycle(
    private val binaryProvider: () -> File?,
    private val configDirProvider: () -> File,
    private val launcher: (File, File) -> Process = { bin, cfg ->
        ProcessBuilder(bin.absolutePath, cfg.absolutePath)
            .redirectErrorStream(true)
            .start()
    },
    private val probe: (Int) -> Boolean = { port ->
        runCatching {
            Socket().use { it.connect(InetSocketAddress("127.0.0.1", port), 500) }
            true
        }.getOrDefault(false)
    },
    private val hostPid: () -> Int = { AndroidProcess.myPid() },
    private val childPidProvider: (Process) -> Long = { proc ->
        // Android stub 无 Process.pid()，反射读 UnixProcess.pid 字段；
        // 读不到记 -1（诊断如实），不影响 Ready 判定。
        runCatching {
            val f = proc.javaClass.getDeclaredField("pid")
            f.isAccessible = true
            (f.get(proc) as Number).toLong()
        }.getOrDefault(-1L)
    },
    private val onEvent: (String) -> Unit = {},
) {
    sealed interface State {
        data object Stopped : State
        data class Ready(val socksPort: Int, val childPid: Long, val hostPid: Int) : State
        data class Failed(val reason: String) : State
    }

    @Volatile var state: State = State.Stopped
        private set
    private var process: Process? = null
    private var configFile: File? = null

    val readyPort: Int? get() = (state as? State.Ready)?.socksPort

    @Synchronized
    fun start(node: GatewayNodeConfig?): State {
        (state as? State.Ready)?.let { return it }
        // 注意：validate() 合法时返回 null，不能用 ?: 兜底未配置，
        // 否则合法节点也被判未配置、内核永远起不来（Ready 测试实证）。
        val validNode = node ?: return fail("内核未启动：节点未配置（fail-closed）")
        val invalid = validNode.validate()
        if (invalid != null) {
            return fail("内核未启动：$invalid（fail-closed）")
        }
        val binary = binaryProvider()
        if (binary == null || !binary.isFile) {
            return fail("内核二进制缺失（jniLibs libshoes.so 未 provision），" +
                "node 路由 fail-closed，不以外部端口冒充集成")
        }
        return try {
            val socksPort = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
                .use { it.localPort }
            val dir = configDirProvider().apply { mkdirs() }
            val cfg = File(dir, "gateway-b2-core.yaml")
            cfg.writeText(GatewayB2CoreConfig.render(validNode, socksPort))
            runCatching {
                java.nio.file.Files.setPosixFilePermissions(
                    cfg.toPath(),
                    java.nio.file.attribute.PosixFilePermissions.fromString("rw-------"),
                )
            }
            configFile = cfg
            val proc = launcher(binary, cfg)
            process = proc
            // 排空子进程输出：redirectErrorStream 合并后无人读会堵满管道
            // 把内核挂死。守护线程只排空不落日志（配置含节点参数）。
            Thread {
                runCatching { proc.inputStream.bufferedReader().forEachLine { } }
            }.apply { isDaemon = true; name = "gateway-b2-core-drain"; start() }
            val deadline = System.currentTimeMillis() + 10_000
            var ready = false
            while (System.currentTimeMillis() < deadline) {
                if (!proc.isAlive) break
                if (probe(socksPort)) { ready = true; break }
                Thread.sleep(100)
            }
            if (!ready) {
                stopLocked()
                return fail("内核启动后 SOCKS 入站未就绪（fail-closed）")
            }
            val childPid = childPidProvider(proc)
            state = State.Ready(socksPort, childPid, hostPid())
            onEvent("内核已启动（主进程托管 hostPid=${hostPid()} childPid=$childPid socks=127.0.0.1:$socksPort）")
            state
        } catch (e: Exception) {
            stopLocked()
            fail("内核启动失败：${e.message}（fail-closed）")
        }
    }

    @Synchronized
    fun restart(node: GatewayNodeConfig?): State {
        val wasActive = state !is State.Stopped
        stopLocked()
        if (state is State.Failed) state = State.Stopped
        return if (wasActive) start(node) else state
    }

    @Synchronized
    fun stop() {
        stopLocked()
        state = State.Stopped
    }

    private fun stopLocked() {
        runCatching { process?.destroy() }
        process = null
        runCatching { configFile?.delete() }
        configFile = null
        if (state !is State.Failed) state = State.Stopped
    }

    private fun fail(reason: String): State {
        state = State.Failed(reason)
        onEvent(reason)
        return state
    }
}


/**
 * Termux/沙箱本地代理固定端口（20261224 Funk 令：网关至少打通
 * Termux）。网关开时在 127.0.0.1 暴露 HTTP [HTTP_PORT] 与
 * SOCKS5 [SOCKS_PORT]，关网关即关闭监听。本地端口无调用方凭证
 * （Termux 是另一 App、拿不到进程内凭证），仅回环可达；同机
 * 其他 App 在网关开时亦可达此端口，诊断页明说。分流与 WebView
 * 入口同一 [GatewayB2RoutePolicy]：豆包直连、其余 node、
 * 内核/节点不可用 fail-closed，绝不直连兜底。
 */
object GatewayLocalProxy {
    const val HTTP_PORT = 18080
    const val SOCKS_PORT = 18081
    const val PROBE_SOURCE = "gateway-b2-local-proxy"

    /** 沙箱 proxy-probe.json 内容（P3Native 只读 enabled/proxy_url，其余字段供人核对）。 */
    fun probeJson(
        enabled: Boolean,
        httpPort: Int = HTTP_PORT,
        socksPort: Int = SOCKS_PORT,
    ): String = JSONObject()
        .put("enabled", enabled)
        .put("proxy_url", "http://127.0.0.1:$httpPort")
        .put("socks_url", "socks5://127.0.0.1:$socksPort")
        .put("http_port", httpPort)
        .put("socks_port", socksPort)
        .put("source", PROBE_SOURCE)
        .toString()

    /** 写 <state>/p3/proxy-probe.json（沙箱 HOME=state，P3Native.applyProxyProbe 读取）。 */
    fun writeProbeFile(
        stateDir: File,
        enabled: Boolean,
        httpPort: Int = HTTP_PORT,
        socksPort: Int = SOCKS_PORT,
    ): File {
        val file = File(stateDir, "p3/proxy-probe.json")
        file.parentFile?.mkdirs()
        file.writeText(probeJson(enabled, httpPort, socksPort))
        return file
    }
}

/** 诊断快照：出口 IP 未实测时明说，不编造。 */
data class GatewayB2Diagnostics(
    val enabled: Boolean = false,
    val proxyPort: Int? = null,
    val proxyApplied: Boolean = false,
    val nodeConfigured: Boolean = false,
    val nodeType: String? = null,
    val coreReady: Boolean = false,
    val coreState: String = "未启动",
    val lastHost: String? = null,
    val lastRoute: GatewayRoute? = null,
    val lastError: String? = null,
    val connectCount: Int = 0,
    val nodeCount: Int = 0,
    val directCount: Int = 0,
    val exitIp: String? = null,
    val localHttpPort: Int? = null,
    val localSocksPort: Int? = null,
    val localProxyError: String? = null,
) {
    fun lines(): List<String> = listOf(
        "网关开关：${if (enabled) "开" else "关（默认）"}",
        "本地代理：${proxyPort?.let { "127.0.0.1:$it" } ?: "未启动"}，覆盖已设置=$proxyApplied",
            "节点：${if (nodeConfigured) "已手填 ${nodeType ?: ""}（Keystore 加密存）" else "未配置"}；本地内核：$coreState",
        "最近域名走向：${lastHost ?: "-"} -> ${lastRoute?.name ?: "-"}",
        "计数 CONNECT=$connectCount node=$nodeCount direct=$directCount",
        if (localHttpPort != null && localSocksPort != null) {
            "Termux/沙箱本地代理：HTTP 127.0.0.1:$localHttpPort / " +
                "SOCKS5 127.0.0.1:$localSocksPort（仅回环、无凭证，" +
                "同机其他 App 亦可达；关网关即关闭）" +
                (localProxyError?.let { "；$it" } ?: "")
        } else {
            "Termux/沙箱本地代理：未启动（固定端口 HTTP " +
                "${GatewayLocalProxy.HTTP_PORT} / SOCKS5 " +
                "${GatewayLocalProxy.SOCKS_PORT}，网关开后监听）" +
                (localProxyError?.let { "；$it" } ?: "")
        },
        "出口 IP：${exitIp ?: "未实测（NOT_RUN，真实节点未验）"}",
        "最近错误：${lastError ?: "-"}",
    )
}

/**
 * B2 loopback CONNECT 代理。调用方 407 认证在转发前；
 * node 路由经本地内核 SOCKS5（域名透传），内核缺失/失败
 * 502 fail-closed，永不改直连。切网时 [dropUpstreams]
 * 断全部活动连接但保留监听端口。
 */
class GatewayB2Proxy(
    private val nodeProvider: () -> GatewayNodeConfig?,
    private val corePortProvider: () -> Int? = { nodeProvider()?.coreSocksPort?.takeIf { it > 0 } },
    private val onEvent: (String) -> Unit = {},
    private val resolveDirect: (String, Int) -> GatewayDestinationPolicy.Resolution =
        { host, port -> GatewayDestinationPolicy.resolve(host, port) },
) {
    private val running = AtomicBoolean(false)
    private var server: ServerSocket? = null
    @Volatile var port: Int? = null
        private set
    private var localHttpServer: ServerSocket? = null
    private var localSocksServer: ServerSocket? = null
    @Volatile var localHttpPort: Int? = null
        private set
    @Volatile var localSocksPort: Int? = null
        private set
    @Volatile var localError: String? = null
        private set
    @Volatile var credential: GatewayCallerCredential? = null
        private set
    private val activeSockets: MutableSet<Socket> = ConcurrentHashMap.newKeySet()
    private val activeLock = Any()
    private val pool = Executors.newCachedThreadPool { r ->
        Thread(r, "gateway-b2").apply { isDaemon = true }
    }
    val connectCount = AtomicInteger(0)
    val nodeCount = AtomicInteger(0)
    val directCount = AtomicInteger(0)
    @Volatile var lastHost: String? = null
        private set
    @Volatile var lastRoute: GatewayRoute? = null
        private set
    @Volatile var lastError: String? = null
        private set

    fun start(preferredPort: Int = 0): Int {
        port?.let { return it }
        credential = GatewayCallerCredential.make()
        val socket = ServerSocket(preferredPort, 50, InetAddress.getByName("127.0.0.1"))
        server = socket
        port = socket.localPort
        running.set(true)
        acceptLoop(socket) { handle(it, requireAuth = true) }
        onEvent("B2 loopback 代理已监听 127.0.0.1:${socket.localPort}")
        return socket.localPort
    }

    private fun acceptLoop(socket: ServerSocket, handler: (Socket) -> Unit) {
        pool.execute {
            while (running.get()) {
                val client = try { socket.accept() } catch (_: Exception) { break }
                if (!running.get()) { runCatching { client.close() }; break }
                pool.execute { handler(client) }
            }
        }
    }

    /**
     * 开 Termux/沙箱固定端口：HTTP（CONNECT/绝对 URI，无凭证）+
     * SOCKS5（无认证 CONNECT）。两端口任一绑定失败即全关并抛错，
     * 不留半开监听；调用方记诊断，不静默换随机端口冒充固定端口。
     */
    @Synchronized
    fun startLocal(
        httpPort: Int = GatewayLocalProxy.HTTP_PORT,
        socksPort: Int = GatewayLocalProxy.SOCKS_PORT,
    ): Pair<Int, Int> {
        val existingHttp = localHttpPort
        val existingSocks = localSocksPort
        if (existingHttp != null && existingSocks != null) {
            return existingHttp to existingSocks
        }
        check(running.get() && port != null) { "本地代理须在网关代理启动后开启" }
        var http: ServerSocket? = null
        try {
            http = ServerSocket(httpPort, 50, InetAddress.getByName("127.0.0.1"))
            val socks = ServerSocket(socksPort, 50, InetAddress.getByName("127.0.0.1"))
            localHttpServer = http
            localSocksServer = socks
            localHttpPort = http.localPort
            localSocksPort = socks.localPort
            localError = null
            acceptLoop(http) { handle(it, requireAuth = false) }
            acceptLoop(socks) { handleSocks(it) }
            onEvent(
                "Termux/沙箱本地代理已监听 HTTP 127.0.0.1:${http.localPort} " +
                    "SOCKS5 127.0.0.1:${socks.localPort}（仅回环、无凭证）",
            )
            return http.localPort to socks.localPort
        } catch (e: Exception) {
            runCatching { http?.close() }
            localHttpServer = null
            localSocksServer = null
            localHttpPort = null
            localSocksPort = null
            localError = "本地固定端口启动失败（HTTP $httpPort/SOCKS5 $socksPort）：" +
                "${e.message}（端口可能被占用，未换随机端口）"
            throw e
        }
    }

    @Synchronized
    fun stopLocal() {
        runCatching { localHttpServer?.close() }
        runCatching { localSocksServer?.close() }
        localHttpServer = null
        localSocksServer = null
        localHttpPort = null
        localSocksPort = null
    }

    fun stop() {
        running.set(false)
        stopLocal()
        runCatching { server?.close() }
        server = null
        port = null
        credential = null
        dropUpstreams()
        onEvent("B2 loopback 代理已停止（本地固定端口已关闭）")
    }

    /** 切网：断旧上游/活动隧道，保留本地监听端口，按需重连。 */
    fun dropUpstreams() {
        val active = synchronized(activeLock) {
            val copy = activeSockets.toList(); activeSockets.clear(); copy
        }
        active.forEach { runCatching { it.close() } }
        if (active.isNotEmpty()) onEvent("切网/停止：已断 ${active.size} 条活动连接，本地端口保留=${port ?: "-"}")
    }

    private fun register(socket: Socket): Boolean = synchronized(activeLock) {
        if (!running.get()) false else { activeSockets.add(socket); true }
    }

    private fun unregister(socket: Socket) {
        synchronized(activeLock) { activeSockets.remove(socket) }
    }

    private fun reject(client: Socket, status: String, reason: String, extra: String = "") {
        lastError = reason
        onEvent("B2 代理拒绝 $status：$reason")
        runCatching {
            client.getOutputStream().write(
                ("HTTP/1.1 $status\r\n$extra" +
                    "Content-Length: 0\r\nConnection: close\r\n\r\n").toByteArray(),
            )
            client.getOutputStream().flush()
        }
    }

    private fun handle(client: Socket, requireAuth: Boolean = true) {
        if (!register(client)) { runCatching { client.close() }; return }
        var target: Socket? = null
        try {
            client.soTimeout = 30_000
            val input = BufferedInputStream(client.getInputStream())
            val header = readHeader(input) ?: return
            val caller = credential
            if (requireAuth && (caller == null || !caller.isAuthorized(header))) {
                reject(client, "407 Proxy Authentication Required",
                    "调用方凭证缺失或错误，拒绝转发（fail-closed）",
                    "Proxy-Authenticate: Basic realm=\"gateway-b2\"\r\n")
                return
            }
            val connect = GatewayConnectRequest.parse(header)
            val rewritten = if (connect == null) GatewayHttpRewrite.rewriteAbsoluteHttp(header) else null
            val host: String
            val destPort: Int
            val plainHead: ByteArray?
            when {
                connect != null -> { host = connect.host; destPort = connect.port; plainHead = null }
                rewritten != null -> {
                    host = rewritten.host; destPort = rewritten.port
                    plainHead = rewritten.head.toByteArray()
                }
                else -> {
                    reject(client, "405 Method Not Allowed", "只支持 CONNECT 与绝对 URI HTTP")
                    return
                }
            }
            val route = GatewayB2RoutePolicy.decide(host)
            lastHost = host; lastRoute = route
            target = dialRouted(client, host, destPort, route) { status, reason ->
                reject(client, status, reason)
            } ?: return
            connectCount.incrementAndGet()
            if (route == GatewayRoute.NODE) nodeCount.incrementAndGet() else directCount.incrementAndGet()
            onEvent("B2 ${route.name} $host:$destPort")
            val out = client.getOutputStream()
            if (plainHead == null) {
                out.write("HTTP/1.1 200 Connection Established\r\n\r\n".toByteArray())
                out.flush()
            } else {
                target.getOutputStream().write(plainHead)
                target.getOutputStream().flush()
            }
            relayBoth(client, input, target)
        } catch (e: Exception) {
            if (running.get()) {
                lastError = e.message
                onEvent("B2 代理连接失败（不改直连）：${e.message}")
            }
        } finally {
            target?.let { unregister(it); runCatching { it.close() } }
            unregister(client)
            runCatching { client.close() }
        }
    }

    /** HTTP/SOCKS 两入口共用分流拨号；拒绝响应格式由入口决定。 */
    private fun dialRouted(
        client: Socket,
        host: String,
        destPort: Int,
        route: GatewayRoute,
        onReject: (String, String) -> Unit,
    ): Socket? = when (route) {
        GatewayRoute.BYPASS, GatewayRoute.DOUBAO_DIRECT ->
            dialDirect(client, host, destPort, onReject)
        GatewayRoute.NODE -> dialNode(client, host, destPort, onReject)
    }

    /**
     * SOCKS5 入站（Termux ALL_PROXY=socks5://127.0.0.1:18081）：
     * 只收无认证 CONNECT（UDP ASSOCIATE/BIND 明拒 rep=7），
     * ATYP 支持域名/IPv4/IPv6，分流与 HTTP 入口同一策略。
     */
    private fun handleSocks(client: Socket) {
        if (!register(client)) { runCatching { client.close() }; return }
        var target: Socket? = null
        try {
            client.soTimeout = 30_000
            val input = BufferedInputStream(client.getInputStream())
            val greetHead = readExactly(input, 2)
            if (greetHead[0] != 0x05.toByte()) return
            val methods = readExactly(input, greetHead[1].toInt() and 0xff)
            if (methods.none { it == 0x00.toByte() }) {
                client.getOutputStream().write(byteArrayOf(0x05, 0xff.toByte()))
                client.getOutputStream().flush()
                return
            }
            client.getOutputStream().write(byteArrayOf(0x05, 0x00))
            client.getOutputStream().flush()
            val head = readExactly(input, 4)
            if (head[0] != 0x05.toByte()) return
            if (head[1] != 0x01.toByte()) {
                socksReply(client, 0x07, "SOCKS5 只支持 CONNECT，cmd=${head[1].toInt() and 0xff} 明拒")
                return
            }
            val host = when (head[3].toInt() and 0xff) {
                0x01 -> readExactly(input, 4).joinToString(".") { (it.toInt() and 0xff).toString() }
                0x03 -> {
                    val len = readExactly(input, 1)[0].toInt() and 0xff
                    if (len == 0) { socksReply(client, 0x01, "SOCKS5 域名为空"); return }
                    String(readExactly(input, len), Charsets.UTF_8)
                }
                0x04 -> InetAddress.getByAddress(readExactly(input, 16)).hostAddress ?: ""
                else -> {
                    socksReply(client, 0x08, "SOCKS5 ATYP 不支持：${head[3].toInt() and 0xff}")
                    return
                }
            }
            val portBytes = readExactly(input, 2)
            val destPort = ((portBytes[0].toInt() and 0xff) shl 8) or
                (portBytes[1].toInt() and 0xff)
            if (host.isBlank() || destPort !in 1..65535) {
                socksReply(client, 0x01, "SOCKS5 目的地无效：$host:$destPort")
                return
            }
            val route = GatewayB2RoutePolicy.decide(host)
            lastHost = host; lastRoute = route
            target = dialRouted(client, host, destPort, route) { _, reason ->
                socksReply(client, 0x05, reason)
            } ?: return
            connectCount.incrementAndGet()
            if (route == GatewayRoute.NODE) nodeCount.incrementAndGet()
            else directCount.incrementAndGet()
            onEvent("B2 SOCKS5 ${route.name} $host:$destPort")
            val bound = localSocksPort ?: 0
            client.getOutputStream().write(
                byteArrayOf(
                    0x05, 0x00, 0x00, 0x01, 127, 0, 0, 1,
                    (bound shr 8).toByte(), bound.toByte(),
                ),
            )
            client.getOutputStream().flush()
            relayBoth(client, input, target)
        } catch (e: Exception) {
            if (running.get()) {
                lastError = e.message
                onEvent("B2 SOCKS5 连接失败（不改直连）：${e.message}")
            }
        } finally {
            target?.let { unregister(it); runCatching { it.close() } }
            unregister(client)
            runCatching { client.close() }
        }
    }

    private fun socksReply(client: Socket, rep: Int, reason: String) {
        lastError = reason
        onEvent("B2 SOCKS5 拒绝 rep=$rep：$reason")
        runCatching {
            client.getOutputStream().write(
                byteArrayOf(0x05, rep.toByte(), 0x00, 0x01, 127, 0, 0, 1, 0, 0),
            )
            client.getOutputStream().flush()
        }
    }

    private fun dialDirect(
        client: Socket,
        host: String,
        destPort: Int,
        onReject: (String, String) -> Unit,
    ): Socket? {
        // bypass 私网/回环允许解析私网；豆包直连只连校验后公网/fake-ip。
        val resolution = resolveDirect(host, destPort)
        val selected = resolution.selected
            ?: run {
                // 回环/私网 bypass：resolve() 只选公网，此处对字面私网 IP 直连。
                val literal = runCatching { InetAddress.getByName(host) }.getOrNull()
                if (literal != null && (literal.isLoopbackAddress || literal.isSiteLocalAddress)) {
                    InetSocketAddress(literal, destPort)
                } else {
                    onReject("502 Bad Gateway",
                        "直连目的地无可用地址：$host（不改走节点/不兜底）")
                    return null
                }
            }
        val socket = Socket()
        if (!register(socket)) { runCatching { socket.close() }; return null }
        try {
            socket.connect(selected, 15_000)
        } catch (e: Exception) {
            unregister(socket); runCatching { socket.close() }
            onReject("502 Bad Gateway", "直连失败 $host:$destPort：${e.message}")
            return null
        }
        return socket
    }

    private fun dialNode(
        client: Socket,
        host: String,
        destPort: Int,
        onReject: (String, String) -> Unit,
    ): Socket? {
        val node = nodeProvider()
        if (node == null || node.validate() != null) {
            onReject("502 Bad Gateway",
                "node 路由但节点未配置/无效，拒绝直连兜底（fail-closed）")
            return null
        }
        val corePort = corePortProvider()
        if (corePort == null || corePort <= 0) {
            onReject("502 Bad Gateway",
                "node 路由但主进程内核未就绪，拒绝直连兜底（fail-closed）")
            return null
        }
        val socket = Socket()
        if (!register(socket)) { runCatching { socket.close() }; return null }
        try {
            socket.connect(InetSocketAddress("127.0.0.1", corePort), 10_000)
            socks5Connect(socket, host, destPort)
        } catch (e: Exception) {
            unregister(socket); runCatching { socket.close() }
            onReject("502 Bad Gateway",
                "本地内核上游失败 $host:$destPort：${e.message}（不直连兜底）")
            return null
        }
        return socket
    }

    /** SOCKS5 无认证 CONNECT，ATYP=domain 透传（远端解析）。 */
    private fun socks5Connect(socket: Socket, host: String, destPort: Int) {
        val out = socket.getOutputStream()
        val input = socket.getInputStream()
        out.write(byteArrayOf(0x05, 0x01, 0x00)); out.flush()
        val greet = readExactly(input, 2)
        check(greet[0] == 0x05.toByte() && greet[1] == 0x00.toByte()) { "SOCKS5 握手被拒" }
        val hostBytes = host.toByteArray(Charsets.UTF_8)
        require(hostBytes.size in 1..255) { "域名过长" }
        out.write(byteArrayOf(0x05, 0x01, 0x00, 0x03, hostBytes.size.toByte()))
        out.write(hostBytes)
        out.write(byteArrayOf((destPort shr 8).toByte(), destPort.toByte()))
        out.flush()
        val head = readExactly(input, 4)
        check(head[0] == 0x05.toByte() && head[1] == 0x00.toByte()) {
            "SOCKS5 CONNECT 失败 rep=${head[1].toInt() and 0xff}"
        }
        when (head[3].toInt() and 0xff) {
            0x01 -> readExactly(input, 6)
            0x03 -> { val len = readExactly(input, 1)[0].toInt() and 0xff; readExactly(input, len + 2) }
            0x04 -> readExactly(input, 18)
            else -> error("SOCKS5 响应 ATYP 未知")
        }
    }

    private fun readExactly(input: InputStream, n: Int): ByteArray {
        val buf = ByteArray(n)
        var off = 0
        while (off < n) {
            val r = input.read(buf, off, n - off)
            if (r < 0) error("上游提前关闭")
            off += r
        }
        return buf
    }

    private fun readHeader(input: InputStream): String? {
        val buffer = ByteArrayOutputStream()
        while (buffer.size() <= 16_384) {
            val b = input.read()
            if (b < 0) return null
            buffer.write(b)
            val bytes = buffer.toByteArray()
            if (bytes.size >= 4 &&
                bytes.copyOfRange(bytes.size - 4, bytes.size)
                    .contentEquals("\r\n\r\n".toByteArray())
            ) return String(bytes.copyOf(bytes.size - 4))
        }
        return null
    }

    private fun relayBoth(client: Socket, clientIn: InputStream, target: Socket) {
        target.soTimeout = 120_000
        val up = Thread {
            pump(clientIn, target.getOutputStream())
            runCatching { target.shutdownOutput() }
        }.apply { isDaemon = true }
        up.start()
        pump(BufferedInputStream(target.getInputStream()), client.getOutputStream())
        runCatching { client.close() }
        runCatching { target.close() }
    }

    private fun pump(input: InputStream, output: OutputStream) {
        val buf = ByteArray(65_536)
        try {
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                output.write(buf, 0, n); output.flush()
            }
        } catch (_: Exception) {
            // 对端关闭即结束；失败已记诊断，不静默直连。
        }
    }
}

/** 节点参数存储：开关默认关；节点 JSON 经 AndroidKeyStore AES-GCM 加密落盘。 */
object GatewayB2Store {
    private const val PREFS = "gateway_b2"
    private const val KEY_ENABLED = "enabled"
    private const val KEY_NODE = "node_enc"
    private const val KEY_ALIAS = "wherevercode-gateway-b2"

    fun isEnabled(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getBoolean(KEY_ENABLED, false)

    fun setEnabled(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_ENABLED, enabled).apply()
    }

    fun saveNode(context: Context, node: GatewayNodeConfig) {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key())
        val iv = cipher.iv
        val ct = cipher.doFinal(node.toJson().toByteArray(Charsets.UTF_8))
        val packed = Base64.encodeToString(iv + ct, Base64.NO_WRAP)
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString(KEY_NODE, packed).apply()
    }

    fun loadNode(context: Context): GatewayNodeConfig? {
        val packed = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_NODE, null) ?: return null
        return runCatching {
            val raw = Base64.decode(packed, Base64.NO_WRAP)
            val iv = raw.copyOfRange(0, 12)
            val ct = raw.copyOfRange(12, raw.size)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, iv))
            GatewayNodeConfig.fromJson(String(cipher.doFinal(ct), Charsets.UTF_8))
        }.getOrNull()
    }

    fun clearNode(context: Context) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().remove(KEY_NODE).apply()
    }

    private fun key(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getEntry(KEY_ALIAS, null) as? KeyStore.SecretKeyEntry)?.let { return it.secretKey }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        gen.init(
            KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build(),
        )
        return gen.generateKey()
    }
}

/**
 * B2 主进程运行时：由 AgentService（specialUse FGS）同进程托管。
 * 开关开才启动代理+锁+切网监听并设置 ProxyController 覆盖；
 * 设置成功前 [loadDecision] fail-closed。关开关清覆盖、停代理、
 * 释放锁，并通知 WebView 重建（不自动降级）。
 */
object GatewayB2Runtime {
    @Volatile private var appContext: Context? = null
    @Volatile private var proxy: GatewayB2Proxy? = null
    @Volatile var proxyApplied: Boolean = false
        private set
    @Volatile private var lastError: String? = null
    @Volatile private var localProxyError: String? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    private val core = GatewayB2CoreLifecycle(
        binaryProvider = {
            appContext?.applicationInfo?.nativeLibraryDir
                ?.let { File(it, "libshoes.so") }
        },
        configDirProvider = {
            File(appContext?.filesDir ?: File("/nonexistent"), "gateway-b2")
        },
        onEvent = { log(it) },
    )
    private val coreExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "gateway-b2-core").apply { isDaemon = true }
    }
    /** 关开关/切网后 WebView 重建回调（WebSeatEngine 注册）。 */
    @Volatile var onRebuildWebViews: (() -> Unit)? = null
    private val events = mutableListOf<String>()

    fun events(): List<String> = synchronized(events) { events.toList() }

    private fun log(text: String) {
        synchronized(events) {
            events.add(text)
            while (events.size > 200) events.removeAt(0)
        }
    }

    fun isEnabled(): Boolean =
        appContext?.let { GatewayB2Store.isEnabled(it) } ?: false

    fun credential(): GatewayCallerCredential? = proxy?.credential

    fun loadDecision(): GatewayB2LoadGate.Decision =
        GatewayB2LoadGate.decision(isEnabled(), proxy?.port, proxyApplied)

    fun diagnostics(): GatewayB2Diagnostics {
        val ctx = appContext
        val node = ctx?.let { GatewayB2Store.loadNode(it) }
        val p = proxy
        return GatewayB2Diagnostics(
            enabled = isEnabled(),
            proxyPort = p?.port,
            proxyApplied = proxyApplied,
            nodeConfigured = node != null && node.validate() == null,
            nodeType = node?.type?.name,
            coreReady = core.readyPort != null,
            coreState = when (val st = core.state) {
                is GatewayB2CoreLifecycle.State.Ready ->
                    "主进程托管就绪 socks=127.0.0.1:${st.socksPort} hostPid=${st.hostPid} childPid=${st.childPid}"
                is GatewayB2CoreLifecycle.State.Failed -> st.reason
                GatewayB2CoreLifecycle.State.Stopped -> "未启动（node 路由 fail-closed）"
            },
            lastHost = p?.lastHost,
            lastRoute = p?.lastRoute,
            lastError = lastError ?: p?.lastError,
            connectCount = p?.connectCount?.get() ?: 0,
            nodeCount = p?.nodeCount?.get() ?: 0,
            directCount = p?.directCount?.get() ?: 0,
            exitIp = null,
            localHttpPort = p?.localHttpPort,
            localSocksPort = p?.localSocksPort,
            localProxyError = localProxyError ?: p?.localError,
        )
    }

    /** AgentService onCreate 调用：恢复开关状态（默认关则什么都不启动）。 */
    @Synchronized
    fun init(context: Context) {
        appContext = context.applicationContext
        if (isEnabled()) {
            startLocked()
        } else {
            // 崩溃后残留的本网关探针文件指向已关闭端口：只清自己写的，
            // 不动用户手写的 proxy-probe 配置。
            runCatching {
                val stateDir = File(context.filesDir, "hand-host")
                val probe = File(stateDir, "p3/proxy-probe.json")
                if (probe.isFile &&
                    probe.readText().contains(GatewayLocalProxy.PROBE_SOURCE)
                ) {
                    GatewayLocalProxy.writeProbeFile(stateDir, enabled = false)
                }
            }
        }
    }

    /**
     * 开本地固定端口并把端口写进沙箱 proxy-probe.json；绑定失败
     * （端口被占用）记诊断并把探针写 enabled=false，绝不让沙箱
     * 指向占用该端口的未知监听。WebView 入口不受影响、仍按
     * 原策略 fail-closed。
     */
    private fun ensureLocalProxy(started: GatewayB2Proxy, ctx: Context) {
        val stateDir = File(ctx.filesDir, "hand-host")
        try {
            val (httpPort, socksPort) = started.startLocal()
            localProxyError = null
            runCatching {
                GatewayLocalProxy.writeProbeFile(stateDir, true, httpPort, socksPort)
            }.onFailure {
                localProxyError = "proxy-probe.json 写入失败：${it.message}" +
                    "（Termux 仍可手动用 127.0.0.1:$httpPort/$socksPort）"
                log(localProxyError!!)
            }
            log(
                "Termux/沙箱本地代理就绪 HTTP 127.0.0.1:$httpPort " +
                    "SOCKS5 127.0.0.1:$socksPort，proxy-probe.json 已同步",
            )
        } catch (e: Exception) {
            localProxyError = started.localError
                ?: "本地固定端口启动失败：${e.message}"
            runCatching { GatewayLocalProxy.writeProbeFile(stateDir, enabled = false) }
            log("$localProxyError；proxy-probe.json 已写 enabled=false")
        }
    }

    @Synchronized
    fun setEnabled(context: Context, enabled: Boolean, onResult: (String?) -> Unit) {
        appContext = context.applicationContext
        GatewayB2Store.setEnabled(context, enabled)
        if (!enabled) {
            stopLocked()
            onRebuildWebViews?.invoke()
            onResult(null)
            return
        }
        val error = startLocked()
        if (error != null) {
            // 启动失败保持开关开但 fail-closed，不降级直连。
            lastError = error
            onResult(error)
            return
        }
        applyProxyOverride(onResult)
    }

    /** 代理覆盖未设置时补设置（WebView 首次 load 前调用）。 */
    fun ensureApplied(onResult: (String?) -> Unit) {
        if (!isEnabled()) { onResult(null); return }
        if (proxyApplied) { onResult(null); return }
        synchronized(this) {
            if (proxy == null) {
                val error = startLocked()
                if (error != null) { onResult(error); return }
            }
        }
        applyProxyOverride(onResult)
    }

    private fun applyProxyOverride(onResult: (String?) -> Unit) {
        val port = proxy?.port
        if (port == null) {
            onResult("本地代理未启动，拒绝直连加载（fail-closed）")
            return
        }
        GatewayWebViewProxy.applyAsync(port) { error ->
            proxyApplied = error == null
            lastError = error
            if (error == null) log("WebView 代理覆盖已设置 127.0.0.1:$port")
            onResult(error)
        }
    }

    /** 返回错误原因或 null。调用方须持锁。 */
    private fun startLocked(): String? {
        val ctx = appContext ?: return "运行时未初始化"
        proxy?.takeIf { it.port != null }?.let { existing ->
            // 已在跑：补开本地固定端口（上次绑定失败可重试）。
            if (existing.localHttpPort == null) ensureLocalProxy(existing, ctx)
            return null
        }
        return try {
            val started = GatewayB2Proxy(
                nodeProvider = { GatewayB2Store.loadNode(ctx) },
                corePortProvider = { core.readyPort },
                onEvent = { log(it) },
            )
            started.start()
            proxy = started
            ensureLocalProxy(started, ctx)
            coreExecutor.execute { core.start(GatewayB2Store.loadNode(ctx)) }
            acquireLocks(ctx)
            registerNetworkCallback(ctx)
            log("B2 已启动（主进程/specialUse FGS 宿主）")
            null
        } catch (e: Exception) {
            proxy = null
            "B2 本地代理启动失败：${e.message}（fail-closed，不直连）"
        }
    }

    @Synchronized
    fun stop() = stopLocked()

    private fun stopLocked() {
        GatewayWebViewProxy.clear()
        proxyApplied = false
        core.stop()
        proxy?.stop()
        proxy = null
        localProxyError = null
        // 关网关即关本地端口（proxy.stop 已关监听），探针同步
        // enabled=false，沙箱不再注入指向已关闭端口的代理 env。
        appContext?.let { ctx ->
            runCatching {
                GatewayLocalProxy.writeProbeFile(
                    File(ctx.filesDir, "hand-host"), enabled = false,
                )
            }.onFailure { log("proxy-probe.json 关闭写入失败：${it.message}") }
        }
        unregisterNetworkCallback()
        releaseLocks()
        log("B2 已关：代理覆盖已清除，代理停止，锁已释放")
    }

    private fun acquireLocks(ctx: Context) {
        runCatching {
            val pm = ctx.getSystemService(Context.POWER_SERVICE) as PowerManager
            wakeLock = pm.newWakeLock(
                PowerManager.PARTIAL_WAKE_LOCK, "wherevercode:gateway-b2",
            ).apply { setReferenceCounted(false); acquire() }
        }
        runCatching {
            val wm = ctx.applicationContext
                .getSystemService(Context.WIFI_SERVICE) as WifiManager
            @Suppress("DEPRECATION")
            wifiLock = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "wherevercode:gateway-b2")
                .apply { setReferenceCounted(false); acquire() }
        }
    }

    private fun releaseLocks() {
        runCatching { wakeLock?.takeIf { it.isHeld }?.release() }
        wakeLock = null
        runCatching { wifiLock?.takeIf { it.isHeld }?.release() }
        wifiLock = null
    }

    private fun registerNetworkCallback(ctx: Context) {
        if (networkCallback != null) return
        runCatching {
            val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            val callback = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    // 切网：断旧上游、保留本地端口、按需重连，绝不直连兜底。
                    proxy?.dropUpstreams()
                    coreExecutor.execute {
                        appContext?.let { core.restart(GatewayB2Store.loadNode(it)) }
                    }
                    log("切网 onAvailable：旧上游已断，本地端口保留，内核重启")
                }

                override fun onLost(network: Network) {
                    proxy?.dropUpstreams()
                    coreExecutor.execute {
                        appContext?.let { core.restart(GatewayB2Store.loadNode(it)) }
                    }
                    log("切网 onLost：旧上游已断，本地端口保留，内核重启")
                }
            }
            cm.registerNetworkCallback(NetworkRequest.Builder().build(), callback)
            networkCallback = callback
        }
    }

    private fun unregisterNetworkCallback() {
        val callback = networkCallback ?: return
        networkCallback = null
        runCatching {
            val ctx = appContext ?: return
            val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            cm.unregisterNetworkCallback(callback)
        }
    }
}

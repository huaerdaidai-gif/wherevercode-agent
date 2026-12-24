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

enum class GatewayRoute { BYPASS, DOUBAO_DIRECT, DIRECT, NODE, REJECT }

/** B2 路由（纯逻辑可单测）：私网/回环 bypass 先行不被自定义劫持，
 * 其余经规则引擎（自定义最高、字节系直连、规则集开关、final NODE）。 */
object GatewayB2RoutePolicy {
    fun decide(host: String): GatewayRoute =
        decideWithHit(host, GatewayRuleSettings()).first

    fun decide(host: String, settings: GatewayRuleSettings): GatewayRoute =
        decideWithHit(host, settings).first

    /** 返回路由 + 命中规则说明（诊断显示；bypass 时为 builtin:bypass）。 */
    fun decideWithHit(
        host: String,
        settings: GatewayRuleSettings,
    ): Pair<GatewayRoute, String> {
        val h = GatewayDestinationPolicy.normalizeHost(host)
        if (h.isEmpty()) return GatewayRoute.NODE to "final:NODE(empty-host)"
        if (h == "localhost" || h.endsWith(".local") || h.endsWith(".ts.net") ||
            h == "cococolo.xyz" || h.endsWith(".cococolo.xyz")
        ) return GatewayRoute.BYPASS to "builtin:bypass:$h"
        parseIpv4(h)?.let { b ->
            val a = b[0].toInt() and 0xff
            val c = b[1].toInt() and 0xff
            if (a == 127 || a == 10 || (a == 172 && c in 16..31) ||
                (a == 192 && c == 168) || (a == 100 && c in 64..127) ||
                a == 0 || (a == 169 && c == 254)
            ) return GatewayRoute.BYPASS to "builtin:bypass:$h"
            // 公网 IP 字面量：自定义 IP-CIDR 可命中，否则 final NODE。
            val hit = GatewayRules.decide(h, settings)
            return routeOf(hit) to hit.rule
        }
        if (h.contains(':')) {
            // IPv6 私网/回环 bypass 先行（::1、fc00::/7 ULA、
            // fe80::/10 link-local、v4-mapped 私网），自定义
            // 规则不可劫持；公网/非法 IPv6 不跑域名规则
            // （IP-CIDR 仅 IPv4 字面语义），final NODE。
            return if (GatewayRules.isPrivateOrLoopbackIpv6(h)) {
                GatewayRoute.BYPASS to "builtin:bypass:$h"
            } else {
                GatewayRoute.NODE to "final:NODE(ipv6)"
            }
        }
        val hit = GatewayRules.decide(h, settings)
        return routeOf(hit) to hit.rule
    }

    private fun routeOf(hit: GatewayRuleHit): GatewayRoute = when (hit.action) {
        GatewayRuleAction.DIRECT ->
            if (hit.rule.startsWith("builtin:bytedance-direct")) {
                GatewayRoute.DOUBAO_DIRECT
            } else {
                GatewayRoute.DIRECT
            }
        GatewayRuleAction.NODE -> GatewayRoute.NODE
        GatewayRuleAction.REJECT -> GatewayRoute.REJECT
    }

    private fun parseIpv4(h: String): ByteArray? = GatewayRules.parseIpv4(h)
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
    val lastRule: String? = null,
    val rejectCount: Int = 0,
    val ruleSummary: String? = null,
) {
    fun lines(): List<String> = listOf(
        "网关开关：${if (enabled) "开" else "关（默认）"}",
        "本地代理：${proxyPort?.let { "127.0.0.1:$it" } ?: "未启动"}，覆盖已设置=$proxyApplied",
            "节点：${if (nodeConfigured) "已手填 ${nodeType ?: ""}（Keystore 加密存）" else "未配置"}；本地内核：$coreState",
        "最近域名走向：${lastHost ?: "-"} -> ${lastRoute?.name ?: "-"}",
        "命中规则：${lastRule ?: "-"}",
        "规则集：${ruleSummary ?: "-"}",
        "计数 CONNECT=$connectCount node=$nodeCount direct=$directCount reject=$rejectCount",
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
    private val onNodeFailure: (String) -> Unit = {},
    private val resolveDirect: (String, Int) -> GatewayDestinationPolicy.Resolution =
        { host, port -> GatewayDestinationPolicy.resolve(host, port) },
    private val ruleSettingsProvider: () -> GatewayRuleSettings =
        { GatewayRuleSettings() },
    // 非 CONNECT 绝对 URI HTTP 的上游读超时（可注入，测试短值）；
    // CONNECT 隧道不设空闲超时。连续超时升级阈值同可注入。
    private val httpReadTimeoutMs: Int = 60_000,
    private val httpTimeoutEscalateCount: Int = 3,
) {
    private val consecutiveHttpTimeouts = AtomicInteger(0)
    private val running = AtomicBoolean(false)
    private var server: ServerSocket? = null
    @Volatile var port: Int? = null
        private set
    @Volatile var credential: GatewayCallerCredential? = null
        private set
    private val activeSockets: MutableSet<Socket> = ConcurrentHashMap.newKeySet()
    // 本地主动关闭(dropUpstreams/stop)先标记再关 socket，relay 的
    // "Socket closed" 不得误记为上游故障；nodeEpoch 绑定故障事件
    // 所属的节点时代，切换后过期事件丢弃，防 A<->B 反复切换。
    private val locallyClosed: MutableSet<Socket> = ConcurrentHashMap.newKeySet()
    private val nodeEpoch = java.util.concurrent.atomic.AtomicLong(0)
    private val activeLock = Any()
    private val pool = Executors.newCachedThreadPool { r ->
        Thread(r, "gateway-b2").apply { isDaemon = true }
    }
    val connectCount = AtomicInteger(0)
    val nodeCount = AtomicInteger(0)
    val directCount = AtomicInteger(0)
    val rejectCount = AtomicInteger(0)
    @Volatile var lastHost: String? = null
        private set
    @Volatile var lastRoute: GatewayRoute? = null
        private set
    @Volatile var lastRule: String? = null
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
        pool.execute {
            while (running.get()) {
                val client = try { socket.accept() } catch (_: Exception) { break }
                if (!running.get()) { runCatching { client.close() }; break }
                pool.execute { handle(client) }
            }
        }
        onEvent("B2 loopback 代理已监听 127.0.0.1:${socket.localPort}")
        return socket.localPort
    }

    fun stop() {
        running.set(false)
        runCatching { server?.close() }
        server = null
        port = null
        credential = null
        dropUpstreams()
        onEvent("B2 loopback 代理已停止")
    }

    /** 切网：断旧上游/活动隧道，保留本地监听端口，按需重连。 */
    fun dropUpstreams() {
        nodeEpoch.incrementAndGet()
        val active = synchronized(activeLock) {
            val copy = activeSockets.toList(); activeSockets.clear(); copy
        }
        // 先标记本地关闭、后关 socket：顺序反了 relay 线程会先
        // 读到 Socket closed 并误报上游故障。
        locallyClosed.addAll(active)
        active.forEach { runCatching { it.close() } }
        if (active.isNotEmpty()) onEvent("切网/停止：已断 ${active.size} 条活动连接，本地端口保留=${port ?: "-"}")
    }

    private fun register(socket: Socket): Boolean = synchronized(activeLock) {
        if (!running.get()) false else { activeSockets.add(socket); true }
    }

    private fun unregister(socket: Socket) {
        synchronized(activeLock) { activeSockets.remove(socket) }
        locallyClosed.remove(socket)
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

    private fun handle(client: Socket) {
        if (!register(client)) { runCatching { client.close() }; return }
        var target: Socket? = null
        try {
            client.soTimeout = 30_000
            val input = BufferedInputStream(client.getInputStream())
            val header = readHeader(input) ?: return
            val caller = credential
            if (caller == null || !caller.isAuthorized(header)) {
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
            val (route, rule) = GatewayB2RoutePolicy.decideWithHit(
                host, ruleSettingsProvider(),
            )
            lastHost = host; lastRoute = route; lastRule = rule
            if (route == GatewayRoute.REJECT) {
                rejectCount.incrementAndGet()
                reject(client, "403 Forbidden", "规则拒绝 $host（$rule）")
                return
            }
            target = when (route) {
                GatewayRoute.BYPASS, GatewayRoute.DOUBAO_DIRECT,
                GatewayRoute.DIRECT ->
                    dialDirect(client, host, destPort)
                GatewayRoute.NODE -> dialNode(client, host, destPort)
                GatewayRoute.REJECT -> null
            } ?: return
            connectCount.incrementAndGet()
            if (route == GatewayRoute.NODE) nodeCount.incrementAndGet() else directCount.incrementAndGet()
            onEvent("B2 ${route.name} $host:$destPort rule=$rule")
            val out = client.getOutputStream()
            if (plainHead == null) {
                out.write("HTTP/1.1 200 Connection Established\r\n\r\n".toByteArray())
                out.flush()
            } else {
                target.getOutputStream().write(plainHead)
                target.getOutputStream().flush()
            }
            relayBoth(client, input, target, route, plainHttp = plainHead != null)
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

    private fun dialDirect(client: Socket, host: String, destPort: Int): Socket? {
        // bypass 私网/回环允许解析私网；豆包直连只连校验后公网/fake-ip。
        val resolution = resolveDirect(host, destPort)
        val selected = resolution.selected
            ?: run {
                // 回环/私网 bypass：resolve() 只选公网，此处对字面私网 IP 直连。
                val literal = runCatching { InetAddress.getByName(host) }.getOrNull()
                if (literal != null && (literal.isLoopbackAddress || literal.isSiteLocalAddress)) {
                    InetSocketAddress(literal, destPort)
                } else {
                    reject(client, "502 Bad Gateway",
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
            reject(client, "502 Bad Gateway", "直连失败 $host:$destPort：${e.message}")
            return null
        }
        return socket
    }

    private fun dialNode(client: Socket, host: String, destPort: Int): Socket? {
        val node = nodeProvider()
        if (node == null || node.validate() != null) {
            reject(client, "502 Bad Gateway",
                "node 路由但节点未配置/无效，拒绝直连兜底（fail-closed）")
            return null
        }
        val corePort = corePortProvider()
        if (corePort == null || corePort <= 0) {
            reject(client, "502 Bad Gateway",
                "node 路由但主进程内核未就绪，拒绝直连兜底（fail-closed）")
            return null
        }
        val socket = Socket()
        if (!register(socket)) { runCatching { socket.close() }; return null }
        try {
            socket.connect(InetSocketAddress("127.0.0.1", corePort), 10_000)
            socks5Connect(socket, host, destPort)
        } catch (e: Exception) {
            val locallyDropped =
                socket in locallyClosed || client in locallyClosed
            unregister(socket); runCatching { socket.close() }
            reject(client, "502 Bad Gateway",
                "本地内核上游失败 $host:$destPort：${e.message}（不直连兜底）")
            if (!locallyDropped) {
                onNodeFailure(e.message ?: "上游失败")
            }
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

    /**
     * 双向转发。已建立隧道异常中断（上游读 reset/超时、写上游
     * broken pipe 等，非正常 EOF、非本端主动关闭/切网/停止）且路由
     * 为 NODE 时，经 [onNodeFailure] 触发节点 failover；正常 EOF 与
     * 客户端主动断开不触发，避免每次正常关隧道都误切换。失败后
     * 隧道直接关闭，绝不改直连兜底（fail-closed）。
     */
    private fun relayBoth(
        client: Socket,
        clientIn: InputStream,
        target: Socket,
        route: GatewayRoute,
        plainHttp: Boolean = false,
    ) {
        // 分路口径（审查 round2）：CONNECT 隧道静默长连接
        // (WebSocket/SSE)可长期无数据，空闲不是隧道中断，
        // 不设读超时、不判节点故障；真死靠 RST/写失败识别。
        // 注：target 是到本机内核的 loopback，SO_KEEPALIVE
        // 只能探本地内核存活、探不到远端节点，不作探活依据。
        // 非 CONNECT 绝对 URI HTTP 是 request/response 语义：
        // 保留可注入读超时，超时只关本连接、不调
        // onNodeFailure，连续 N 次才升级节点故障，防黑洞
        // 节点永久占 relay 线程/socket。
        target.soTimeout = if (plainHttp) httpReadTimeoutMs else 0
        client.soTimeout = 0
        runCatching { target.keepAlive = true }
            .onFailure { onEvent("B2 keepAlive 设置失败：${it.message}") }
        runCatching { client.keepAlive = true }
            .onFailure { onEvent("B2 keepAlive 设置失败：${it.message}") }
        val epochAtStart = nodeEpoch.get()
        val closing = AtomicBoolean(false)
        val upstreamFailure = java.util.concurrent.atomic.AtomicReference<String?>(null)
        fun noteUpstreamFailure(e: Exception) {
            if (e is java.net.SocketTimeoutException) {
                // HTTP 读超时：只关本连接；连续达阈值才升级。
                if (route == GatewayRoute.NODE &&
                    consecutiveHttpTimeouts.incrementAndGet() >=
                    httpTimeoutEscalateCount) {
                    consecutiveHttpTimeouts.set(0)
                    if (running.get() && !closing.get() &&
                        epochAtStart == nodeEpoch.get() &&
                        target !in locallyClosed &&
                        client !in locallyClosed) {
                        upstreamFailure.compareAndSet(
                            null, "HTTP 上游连续读超时升级节点故障")
                    }
                }
                return
            }
            consecutiveHttpTimeouts.set(0)
            if (route == GatewayRoute.NODE && running.get() && !closing.get() &&
                epochAtStart == nodeEpoch.get() &&
                target !in locallyClosed && client !in locallyClosed) {
                upstreamFailure.compareAndSet(
                    null, e.message ?: e.javaClass.simpleName,
                )
            }
        }
        val up = Thread {
            // 客户端 -> 上游：写上游失败 = 隧道中断；读客户端失败
            // 多为客户端主动断开，不算节点故障。
            pump(
                clientIn, target.getOutputStream(),
                onWriteFailure = { noteUpstreamFailure(it) },
            )
            runCatching { target.shutdownOutput() }
        }.apply { isDaemon = true }
        up.start()
        // 上游 -> 客户端：读上游失败 = 隧道中断；写客户端失败 =
        // 客户端已走，不算节点故障。
        pump(
            BufferedInputStream(target.getInputStream()),
            client.getOutputStream(),
            onReadFailure = { noteUpstreamFailure(it) },
            onReadSuccess = { consecutiveHttpTimeouts.set(0) },
        )
        closing.set(true)
        runCatching { client.close() }
        runCatching { target.close() }
        up.join(1_000)
        upstreamFailure.get()?.takeIf { epochAtStart == nodeEpoch.get() }
            ?.let { reason ->
            lastError = "已建立隧道中断：$reason"
            onEvent("B2 已建立隧道中断，触发节点 failover（不直连）：$reason")
            onNodeFailure(reason)
        }
    }

    private fun pump(
        input: InputStream,
        output: OutputStream,
        onReadFailure: (Exception) -> Unit = {},
        onWriteFailure: (Exception) -> Unit = {},
        onReadSuccess: () -> Unit = {},
    ) {
        val buf = ByteArray(65_536)
        while (true) {
            val n = try {
                input.read(buf)
            } catch (e: Exception) {
                onReadFailure(e)
                break
            }
            if (n < 0) break
            onReadSuccess()
            try {
                output.write(buf, 0, n); output.flush()
            } catch (e: Exception) {
                onWriteFailure(e)
                break
            }
        }
    }
}

/** 节点参数存储：开关默认关；节点 JSON 经 AndroidKeyStore AES-GCM 加密落盘。 */
object GatewayB2Store {
    private const val PREFS = "gateway_b2"
    private const val KEY_ENABLED = "enabled"
    private const val KEY_NODE = "node_enc"
    private const val KEY_RULES = "rule_settings"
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

    fun loadRuleSettings(context: Context): GatewayRuleSettings =
        GatewayRuleSettings.decode(
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getString(KEY_RULES, null),
        )

    fun saveRuleSettings(context: Context, settings: GatewayRuleSettings) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString(KEY_RULES, settings.encode()).apply()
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
 * WebView 重建回调注册表（纯逻辑可单测）：每席位 session 持一个
 * 稳定回调实例注册，生命周期结束注销。重复注册/注销幂等；
 * 通知走快照，回调内注销自身（destroyWebView）不影响本轮其余
 * 回调；注销后不再被通知、不再持有 session 引用，防注册泄漏。
 */
class GatewayRebuildCallbackRegistry {
    private val callbacks = mutableSetOf<() -> Unit>()

    /** @return true=新注册；同一实例重复注册 false（幂等，不重复通知）。 */
    fun register(callback: () -> Unit): Boolean =
        synchronized(callbacks) { callbacks.add(callback) }

    /** @return true=已移除；未注册/重复注销 false（幂等）。 */
    fun unregister(callback: () -> Unit): Boolean =
        synchronized(callbacks) { callbacks.remove(callback) }

    fun size(): Int = synchronized(callbacks) { callbacks.size }

    /** 快照通知：单个回调抛错不阻断其余回调。 */
    fun notifyAllCallbacks() {
        val snapshot = synchronized(callbacks) { callbacks.toList() }
        snapshot.forEach { runCatching { it() } }
    }
}

/**
 * B2 主进程运行时：由 AgentService（specialUse FGS）同进程托管。
 * 开关开才启动代理+锁+切网监听并设置 ProxyController 覆盖；
 * 设置成功前 [loadDecision] fail-closed。关开关清覆盖、停代理、
 * 释放锁，并通知 WebView 重建（不自动降级）。
 */

/**
 * 可注入依赖的 failover 运行时核心：生产 GatewayB2Runtime 与单测
 * 共用同一接线（协调器构建/刷新、故障入口、切换后双持久化+
 * dropUpstreams+内核重启）。Android 存储/内核经 lambda 注入。
 */
class GatewayFailoverRuntimeCore(
    private val loadState: () -> GatewaySubscriptionState?,
    private val saveState: (GatewaySubscriptionState) -> Unit,
    private val saveNodeSlot: (GatewayNodeConfig) -> Unit,
    private val fallbackNode: () -> GatewayNodeConfig?,
    private val prober: GatewayLatencyProber,
    private val dropUpstreams: () -> Unit,
    private val restartCore: (GatewayNodeConfig) -> Unit,
    private val log: (String) -> Unit = {},
    private val executor: java.util.concurrent.Executor =
        java.util.concurrent.Executor { it.run() },
) {
    @Volatile private var coordinator: GatewayNodeFailoverCoordinator? = null
    private val lock = Any()

    fun currentId(): String? = coordinator?.currentId()
    fun manualId(): String? = coordinator?.manualId()

    fun currentNodeConfig(): GatewayNodeConfig? {
        val state = loadState()
        if (state == null || state.nodes.isEmpty()) {
            synchronized(lock) { coordinator = null }
            return fallbackNode()
        }
        val coord = synchronized(lock) {
            val existing = coordinator
            if (existing == null) {
                GatewayNodeFailoverCoordinator(
                    entries = state.nodes,
                    manualId = state.manualId,
                    currentId = state.currentId,
                    prober = prober,
                    onApplyNode = { entry, manual, current ->
                        applyFailoverNode(state, entry, manual, current)
                    },
                    onEvent = log,
                ).also { coordinator = it }
            } else {
                existing.refresh(state.nodes, state.manualId, state.currentId)
                existing
            }
        }
        return coord.current()?.config ?: fallbackNode()
    }

    private fun applyFailoverNode(
        stateAtBuild: GatewaySubscriptionState,
        entry: GatewayNodeEntry,
        manualId: String?,
        currentId: String?,
    ) {
        runCatching {
            val latest = loadState() ?: stateAtBuild
            saveState(latest.copy(manualId = manualId, currentId = currentId))
            saveNodeSlot(entry.config)
        }.onFailure { log("failover 持久化失败（运行时已切换）：${it.message}") }
        dropUpstreams()
        restartCore(entry.config)
        log("failover 内核重启走新节点 ${entry.id}（手动偏好=${manualId ?: "-"} 保留）")
    }

    fun handleNodeFailure(reason: String) {
        val failedId = coordinator?.currentId() ?: run {
            currentNodeConfig(); coordinator?.currentId()
        }
        executor.execute {
            val coord = synchronized(lock) {
                currentNodeConfig(); coordinator
            }
            if (coord == null) {
                log("节点故障但无订阅备选节点，保持当前 fail-closed 不直连：$reason")
                return@execute
            }
            coord.handleNodeFailure(reason, failedId)
        }
    }
}

object GatewayB2Runtime {
    @Volatile private var appContext: Context? = null
    @Volatile private var proxy: GatewayB2Proxy? = null
    @Volatile var proxyApplied: Boolean = false
        private set
    @Volatile private var lastError: String? = null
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
    /** 关开关/切网后 WebView 重建回调注册表（每席位 session 注册一个
     *  稳定实例，destroyWebView 时注销，防 session 泄漏/重复通知）。 */
    private val rebuildCallbacks = GatewayRebuildCallbackRegistry()

    /** 注册重建回调：同一实例重复注册幂等。 */
    fun registerRebuildCallback(callback: () -> Unit) {
        rebuildCallbacks.register(callback)
    }

    /** 注销重建回调：未注册/重复注销幂等，注销后不再通知。 */
    fun unregisterRebuildCallback(callback: () -> Unit) {
        rebuildCallbacks.unregister(callback)
    }

    private fun rebuildAllWebViews() = rebuildCallbacks.notifyAllCallbacks()
    /** failover 单线程串行处理，避免多 relay 并发故障重复切换。 */
    private val failoverExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "gateway-failover").apply { isDaemon = true }
    }
    private val failoverCore = GatewayFailoverRuntimeCore(
        loadState = { appContext?.let { GatewaySubscriptionStore.load(it) } },
        saveState = { st -> appContext?.let { GatewaySubscriptionStore.save(it, st) } },
        saveNodeSlot = { cfg -> appContext?.let { GatewayB2Store.saveNode(it, cfg) } },
        fallbackNode = { appContext?.let { GatewayB2Store.loadNode(it) } },
        prober = GatewayTcpTlsLatencyProber(),
        dropUpstreams = { proxy?.dropUpstreams() },
        restartCore = { cfg -> coreExecutor.execute { core.restart(cfg) } },
        log = { log(it) },
        executor = failoverExecutor,
    )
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

    /** 规则设置保存即生效（代理每次连接读 provider），无需重启。 */
    fun updateRuleSettings(context: Context, settings: GatewayRuleSettings) {
        appContext = context.applicationContext
        GatewayB2Store.saveRuleSettings(context, settings)
        log("规则设置已更新：${settings.summary()}")
    }

    fun loadDecision(): GatewayB2LoadGate.Decision =
        GatewayB2LoadGate.decision(isEnabled(), proxy?.port, proxyApplied)

    fun diagnostics(): GatewayB2Diagnostics {
        val ctx = appContext
        val node = ctx?.let { currentNodeConfig(it) }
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
            lastRule = p?.lastRule,
            rejectCount = p?.rejectCount?.get() ?: 0,
            ruleSummary = ctx?.let { GatewayB2Store.loadRuleSettings(it).summary() },
        )
    }

    /** 当前生效节点经可注入运行时核心（与单测同一接线）。 */
    private fun currentNodeConfig(ctx: Context): GatewayNodeConfig? =
        failoverCore.currentNodeConfig()

    /** 代理 NODE 故障入口经运行时核心串行处理。 */
    private fun handleNodeFailure(reason: String) =
        failoverCore.handleNodeFailure(reason)

    /** AgentService onCreate 调用：恢复开关状态（默认关则什么都不启动）。 */
    @Synchronized
    fun init(context: Context) {
        appContext = context.applicationContext
        if (isEnabled()) startLocked()
    }

    @Synchronized
    fun setEnabled(context: Context, enabled: Boolean, onResult: (String?) -> Unit) {
        appContext = context.applicationContext
        GatewayB2Store.setEnabled(context, enabled)
        if (!enabled) {
            stopLocked()
            rebuildAllWebViews()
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
        if (proxy?.port != null) return null
        return try {
            val started = GatewayB2Proxy(
                nodeProvider = { currentNodeConfig(ctx) },
                corePortProvider = { core.readyPort },
                onEvent = { log(it) },
                ruleSettingsProvider = { GatewayB2Store.loadRuleSettings(ctx) },
                onNodeFailure = { reason -> handleNodeFailure(reason) },
            )
            started.start()
            proxy = started
            coreExecutor.execute { core.start(currentNodeConfig(ctx)) }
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
                        appContext?.let { core.restart(currentNodeConfig(it)) }
                    }
                    log("切网 onAvailable：旧上游已断，本地端口保留，内核重启")
                }

                override fun onLost(network: Network) {
                    proxy?.dropUpstreams()
                    coreExecutor.execute {
                        appContext?.let { core.restart(currentNodeConfig(it)) }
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

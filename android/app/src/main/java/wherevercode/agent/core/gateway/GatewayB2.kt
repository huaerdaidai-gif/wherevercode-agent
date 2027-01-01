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
import wherevercode.agent.rustcore.RustGatewaySubscription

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
        RustGatewaySubscription.route(host, settings)?.let { return it }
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

    /**
     * 内核最近输出（脱敏后，封顶 20 行）：诊断透出真实错误用，
     * 不落日志文件、不含节点密钥（已知密钥值先抹掉）。
     */
    @Volatile var lastCoreOutput: List<String> = emptyList()
        private set
    // 输出代次：每次 start 清空并递增，旧进程排空线程的迟到行按代次
    // 丢弃，上一轮错误不冒充本轮新错误。读写均在本对象锁内。
    private var coreOutputGeneration: Long = 0
    private var process: Process? = null
    private var configFile: File? = null

    val readyPort: Int? get() = (state as? State.Ready)?.socksPort

    @Synchronized
    fun start(node: GatewayNodeConfig?): State {
        (state as? State.Ready)?.let { return it }
        // 新一轮启动先清空上一轮内核输出（restart 经此入口同样清空），
        // 诊断/失败尾行只反映本轮，不张冠李戴旧错误。
        coreOutputGeneration++
        lastCoreOutput = emptyList()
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
            // 把内核挂死。守护线程排空并保留脱敏尾行供诊断透出真实
            // 错误（证书校验失败等），不落日志文件、密钥值先抹掉。
            val secrets = listOf(
                validNode.password, validNode.uuid,
                validNode.realityPublicKey, validNode.shortId,
            )
            val outputGeneration = coreOutputGeneration
            Thread {
                runCatching {
                    proc.inputStream.bufferedReader().forEachLine { line ->
                        val clean = GatewayCoreError.sanitize(line, secrets)
                        if (clean != "-") {
                            synchronized(this@GatewayB2CoreLifecycle) {
                                if (outputGeneration == coreOutputGeneration) {
                                    lastCoreOutput =
                                        (lastCoreOutput + clean).takeLast(20)
                                }
                            }
                        }
                    }
                }
            }.apply { isDaemon = true; name = "gateway-b2-core-drain"; start() }
            val deadline = System.currentTimeMillis() + 10_000
            var ready = false
            while (System.currentTimeMillis() < deadline) {
                if (!proc.isAlive) break
                if (probe(socksPort)) { ready = true; break }
                Thread.sleep(100)
            }
            if (!ready) {
                val exited = !proc.isAlive
                // 给排空线程一点时间收尾行，真实错误进诊断不只写上游失败。
                Thread.sleep(200)
                val tail = lastCoreOutput.lastOrNull()
                stopLocked()
                return fail(
                    (if (exited) "内核进程已退出" else "内核启动后 SOCKS 入站未就绪") +
                        (tail?.let { "：${GatewayCoreError.display(it)}" } ?: "") +
                        "（fail-closed）",
                )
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
    val lastRule: String? = null,
    val rejectCount: Int = 0,
    val ruleSummary: String? = null,
    val localHttpPort: Int? = null,
    val localSocksPort: Int? = null,
    val localProxyError: String? = null,
    /** 内核最近输出尾行（已脱敏），诊断透出真实错误。 */
    val coreOutput: List<String> = emptyList(),
    /** 当前节点存在但校验不过的原因；非空时不得误报「未配置」。 */
    val nodeValidationError: String? = null,
    /** 订阅链接是否已设置（只报有无，链接含令牌永不展示）。 */
    val subscriptionConfigured: Boolean = false,
    val subscriptionNodeCount: Int = 0,
    val subscriptionUpdatedAtMs: Long = 0,
    val subscriptionError: String? = null,
    val tunMode: String = "OFF",
    val tunState: String = "STOPPED",
    val tunError: String? = null,
    val currentNodeId: String? = null,
    val manualNodeId: String? = null,
    val measuredNodeCount: Int = 0,
) {
    fun lines(): List<String> {
        val readiness = when {
            !enabled && (proxyPort != null || proxyApplied) ->
                "状态不一致：开关关但代理/覆盖仍在（残留），不得报已关净"
            !enabled -> "网关关：不经网关（诊断仅试算）"
            proxyPort == null -> "未就绪 fail-closed：开关开但本地代理未启动"
            !proxyApplied -> "未就绪 fail-closed：代理覆盖未设置成功"
            nodeValidationError != null ->
                "未就绪 fail-closed：节点已存但无效（$nodeValidationError），节点路由拒绝"
            !nodeConfigured -> "未就绪 fail-closed：无可用节点，节点路由拒绝"
            !coreReady -> "未就绪 fail-closed：本地内核未就绪，节点路由拒绝"
            else -> "形态一就绪（代理+覆盖+节点+内核）；出口未实测"
        }
        val subscription = when {
            !subscriptionConfigured && subscriptionNodeCount == 0 ->
                "订阅：未设置（无订阅节点）"
            !subscriptionConfigured ->
                "订阅：链接未设置，已存节点 $subscriptionNodeCount 个"
            subscriptionNodeCount == 0 ->
                "订阅：已设置，未导入到节点（更新=" +
                    "${if (subscriptionUpdatedAtMs > 0) subscriptionUpdatedAtMs.toString() else "从未"}）"
            else ->
                "订阅：已设置，节点 $subscriptionNodeCount 个，更新=" +
                    "${if (subscriptionUpdatedAtMs > 0) subscriptionUpdatedAtMs.toString() else "从未"}"
        } + (subscriptionError?.let { "；订阅最近错误：$it" } ?: "")
        val localProxy = when {
            localHttpPort != null && localSocksPort != null ->
                "Termux/沙箱本地代理：HTTP 127.0.0.1:$localHttpPort / " +
                    "SOCKS5 127.0.0.1:$localSocksPort（仅回环、无凭证，" +
                    "同机其他 App 亦可达；关网关即关闭）" +
                    (localProxyError?.let { "；$it" } ?: "")
            localHttpPort != null || localSocksPort != null ->
                "Termux/沙箱本地代理：半开不一致 HTTP=" +
                    "${localHttpPort?.let { "127.0.0.1:$it" } ?: "未启动"} " +
                    "SOCKS5=${localSocksPort?.let { "127.0.0.1:$it" } ?: "未启动"}" +
                    (localProxyError?.let { "；$it" } ?: "")
            else ->
                "Termux/沙箱本地代理：未启动（固定端口 HTTP " +
                    "${GatewayLocalProxy.HTTP_PORT} / SOCKS5 " +
                    "${GatewayLocalProxy.SOCKS_PORT}，网关开后监听）" +
                    (localProxyError?.let { "；$it" } ?: "")
        }
        return listOf(
        "网关开关：${if (enabled) "开" else "关（默认）"}",
        "就绪判定：$readiness",
        subscription,
        "当前节点 id=${currentNodeId ?: "-"} 手动=${manualNodeId ?: "-"} " +
            "已测速节点=$measuredNodeCount",
        "TUN：mode=$tunMode state=$tunState" +
            (tunError?.let { " 最近错误：$it" } ?: ""),
        "本地代理：${proxyPort?.let { "127.0.0.1:$it" } ?: "未启动"}，覆盖已设置=$proxyApplied",
            "节点：${when {
                nodeValidationError != null -> "已存但无效：$nodeValidationError"
                nodeConfigured -> "已配置 ${nodeType ?: ""}（加密存）"
                else -> "未配置"
            }}；本地内核：$coreState",
        "最近域名走向：${lastHost ?: "-"} -> ${lastRoute?.name ?: "-"}",
        "命中规则：${lastRule ?: "-"}",
        "规则集：${ruleSummary ?: "-"}",
        "计数 CONNECT=$connectCount node=$nodeCount direct=$directCount reject=$rejectCount",
        localProxy,
        "出口 IP：${exitIp ?: "未实测（NOT_RUN，真实节点未验）"}",
        "最近错误：${GatewayCoreError.display(lastError)}",
        "内核最近输出（最近 ${coreOutput.takeLast(5).size} 行）：" +
            (coreOutput.takeLast(5).joinToString(" | ").ifEmpty { "-" }),
        )
    }
}

/** 故障事件：建连开始时捕获的原节点 id + generation，过期事件由协调器拒绝。 */
data class GatewayNodeFailureEvent(
    val reason: String,
    val nodeId: String?,
    val generation: Long,
)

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
    private val onNodeFailure: (GatewayNodeFailureEvent) -> Unit = {},
    private val resolveDirect: (String, Int) -> GatewayDestinationPolicy.Resolution =
        { host, port -> GatewayDestinationPolicy.resolve(host, port) },
    private val ruleSettingsProvider: () -> GatewayRuleSettings =
        { GatewayRuleSettings() },
    // 非 CONNECT 绝对 URI HTTP 的上游读超时（可注入，测试短值）；
    // CONNECT 隧道不设空闲超时。普通 HTTP 超时只关当前连接，
    // 永不累计、永不作为节点故障证据触发 failover。
    private val httpReadTimeoutMs: Int = 60_000,
    // 建连开始时捕获当前节点 id，与 generation 一同绑定故障事件。
    private val nodeIdProvider: () -> String? = { null },
    // 测试钩子：故障上报进临界区前暂停，确定性复现 drop 竞态。
    private val failureReportHookForTest: (String) -> Unit = {},
) {
    // drop 推进 generation/标记本地关闭与故障上报共用同一临界区：
    // 上报在锁内复验 generation 与本地关闭标记，drop 先发生则旧事件
    // 必被拒绝，消除 check-then-callback 的 TOCTOU 窗口。
    private val failureGate = Any()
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

    /** 当前节点 generation（drop/切换推进），协调器校验故障事件新鲜度。 */
    fun currentGeneration(): Long = nodeEpoch.get()

    /**
     * 故障上报唯一入口：钩子暂停后进 [failureGate] 临界区复验
     * generation 未被 drop 推进、socket 未被本地关闭，才回调。
     * 返回是否真正上报。
     */
    private fun reportNodeFailure(
        path: String,
        event: GatewayNodeFailureEvent,
        client: Socket,
        target: Socket? = null,
    ): Boolean {
        failureReportHookForTest(path)
        return synchronized(failureGate) {
            if (!running.get() || event.generation != nodeEpoch.get() ||
                client in locallyClosed ||
                (target != null && target in locallyClosed)
            ) {
                false
            } else {
                onNodeFailure(event); true
            }
        }
    }

    /** 切网：断旧上游/活动隧道，保留本地监听端口，按需重连。 */
    fun dropUpstreams() {
        val active = synchronized(failureGate) {
            nodeEpoch.incrementAndGet()
            val copy = synchronized(activeLock) {
                val list = activeSockets.toList(); activeSockets.clear(); list
            }
            // 先标记本地关闭、后关 socket：顺序反了 relay 线程会先
            // 读到 Socket closed 并误报上游故障。
            locallyClosed.addAll(copy)
            copy
        }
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
            val (route, rule) = GatewayB2RoutePolicy.decideWithHit(
                host, ruleSettingsProvider(),
            )
            lastHost = host; lastRoute = route; lastRule = rule
            // 一包 C 诊断：ProxyController 覆盖的 CONNECT 按内嵌
            // WebView 来源计数（网页腿与通用内嵌在 CONNECT 层不可分）。
            GatewayTrafficDiag.counters.record(
                GatewayTrafficSource.EMBEDDED_WEBVIEW,
                GatewayCoverage.VIA_EMBEDDED_PROXY,
            )
            if (route == GatewayRoute.REJECT) {
                rejectCount.incrementAndGet()
                reject(client, "403 Forbidden", "规则拒绝 $host（$rule）")
                return
            }
            val nodeIdAtStart = if (route == GatewayRoute.NODE) nodeIdProvider() else null
            val generationAtStart = nodeEpoch.get()
            target = dialRouted(client, host, destPort, route,
                nodeIdAtStart, generationAtStart) { status, reason ->
                reject(client, status, reason)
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
            relayBoth(client, input, target, route, plainHttp = plainHead != null,
                nodeId = nodeIdAtStart, generation = generationAtStart)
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
        nodeId: String?,
        generation: Long,
        onReject: (String, String) -> Unit,
    ): Socket? = when (route) {
        GatewayRoute.BYPASS, GatewayRoute.DOUBAO_DIRECT,
        GatewayRoute.DIRECT ->
            dialDirect(client, host, destPort, onReject)
        GatewayRoute.NODE -> dialNode(client, host, destPort, nodeId, generation, onReject)
        GatewayRoute.REJECT -> {
            onReject("403 Forbidden", "规则拒绝 $host")
            null
        }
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
            val (route, rule) = GatewayB2RoutePolicy.decideWithHit(
                host, ruleSettingsProvider(),
            )
            lastHost = host; lastRoute = route; lastRule = rule
            if (route == GatewayRoute.REJECT) {
                rejectCount.incrementAndGet()
                socksReply(client, 0x02, "规则拒绝 $host（$rule）")
                return
            }
            val nodeIdAtStart = if (route == GatewayRoute.NODE) nodeIdProvider() else null
            val generationAtStart = nodeEpoch.get()
            target = dialRouted(client, host, destPort, route,
                nodeIdAtStart, generationAtStart) { _, reason ->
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
            relayBoth(client, input, target, route,
                nodeId = nodeIdAtStart, generation = generationAtStart)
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
        nodeId: String?,
        generation: Long,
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
            onReject("502 Bad Gateway",
                "本地内核上游失败 $host:$destPort：${e.message}（不直连兜底）")
            reportNodeFailure(
                "dial",
                GatewayNodeFailureEvent(e.message ?: "上游失败", nodeId, generation),
                client, socket,
            )
            unregister(socket); runCatching { socket.close() }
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
        nodeId: String? = null,
        generation: Long = nodeEpoch.get(),
    ) {
        // 分路口径（审查 round2）：CONNECT 隧道静默长连接
        // (WebSocket/SSE)可长期无数据，空闲不是隧道中断，
        // 不设读超时、不判节点故障；真死靠 RST/写失败识别。
        // 注：target 是到本机内核的 loopback，SO_KEEPALIVE
        // 只能探本地内核存活、探不到远端节点，不作探活依据。
        // 非 CONNECT 绝对 URI HTTP 是 request/response 语义：
        // 保留可注入读超时防黑洞连接永久占 relay 线程/socket；
        // 超时只关本连接、不调 onNodeFailure，且不同连接的
        // 超时绝不累计升级（同 generation 多请求空闲超时
        // 不得凑数误触发节点切换）。
        target.soTimeout = if (plainHttp) httpReadTimeoutMs else 0
        client.soTimeout = 0
        runCatching { target.keepAlive = true }
            .onFailure { onEvent("B2 keepAlive 设置失败：${it.message}") }
        runCatching { client.keepAlive = true }
            .onFailure { onEvent("B2 keepAlive 设置失败：${it.message}") }
        val epochAtStart = generation
        val closing = AtomicBoolean(false)
        val upstreamFailure = java.util.concurrent.atomic.AtomicReference<String?>(null)
        fun noteUpstreamFailure(e: Exception) {
            if (e is java.net.SocketTimeoutException) {
                // 普通 HTTP 读超时：只关当前连接（pump 退出后
                // relay 关闭双端），不记节点故障、不累计、
                // 不触发 failover。CONNECT 隧道 soTimeout=0，
                // 静默长连接不会走到这里。
                return
            }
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
        )
        closing.set(true)
        runCatching { client.close() }
        runCatching { target.close() }
        up.join(1_000)
        upstreamFailure.get()?.let { reason ->
            // 临界区内复验 generation：epoch 检查与回调间并发 drop
            // 推进 generation 后，旧事件在此被拒绝。
            val reported = reportNodeFailure(
                "relay",
                GatewayNodeFailureEvent(reason, nodeId, epochAtStart),
                client, target,
            )
            if (reported) {
                lastError = "已建立隧道中断：$reason"
                onEvent("B2 已建立隧道中断，触发节点 failover（不直连）：$reason")
            }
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
    // 代理当前 generation 来源；null=无来源（单测直调）不校验代次。
    private val generationProvider: () -> Long? = { null },
) {
    @Volatile private var coordinator: GatewayNodeFailoverCoordinator? = null
    private val lock = Any()

    fun currentId(): String? = coordinator?.currentId()
    fun manualId(): String? = coordinator?.manualId()
    fun latencies(): List<GatewayNodeLatency> =
        coordinator?.latencies().orEmpty()

    /** 后台测速并选节点；完成回调只带有效结果数，不带凭据。 */
    fun speedTest(onDone: (Int) -> Unit = {}) {
        executor.execute {
            synchronized(lock) {
                currentNodeConfig()
                val coord = coordinator
                if (coord == null) {
                    log("测速无订阅节点，保持当前 fail-closed 不直连")
                    onDone(0)
                } else {
                    onDone(coord.speedTestAndSelect().size)
                }
            }
        }
    }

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

    fun handleNodeFailure(reason: String) = handleNodeFailure(
        GatewayNodeFailureEvent(
            reason, coordinator?.currentId(),
            generationProvider() ?: Long.MIN_VALUE,
        ),
    )

    /**
     * 故障事件入口：generation 与当前节点身份在同一状态锁临界区内
     * 验证后才切换（协调器内部再以其锁复验 failedId=当前）。
     * drop 已推进 generation 的旧事件直接拒绝，不误切新节点。
     */
    fun handleNodeFailure(event: GatewayNodeFailureEvent) {
        executor.execute {
            synchronized(lock) {
                val currentGeneration = generationProvider()
                if (currentGeneration != null &&
                    event.generation != currentGeneration
                ) {
                    log("failover 忽略过期故障事件 generation=" +
                        "${event.generation} current=$currentGeneration " +
                        "node=${event.nodeId ?: "-"}")
                    return@execute
                }
                currentNodeConfig()
                val coord = coordinator
                if (coord == null) {
                    log("节点故障但无订阅备选节点，保持当前 fail-closed " +
                        "不直连：${event.reason}")
                    return@execute
                }
                coord.handleNodeFailure(event.reason, event.nodeId)
            }
        }
    }
}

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
        generationProvider = { proxy?.currentGeneration() },
    )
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

    /** 一包 C TUN 用：本地代理/内核 SOCKS 端口与事件日志入口。 */
    fun proxyPort(): Int? = proxy?.port

    fun coreSocksPort(): Int? = core.readyPort

    fun logTunEvent(text: String) = log(text)

    fun loadDecision(): GatewayB2LoadGate.Decision =
        GatewayB2LoadGate.decision(isEnabled(), proxy?.port, proxyApplied)

    fun diagnostics(): GatewayB2Diagnostics {
        val ctx = appContext
        val node = ctx?.let { currentNodeConfig(it) }
        val subscription = ctx?.let { GatewaySubscriptionStore.load(it) }
        val subscriptionUi = ctx?.let { GatewaySubUiStore.load(it).subscription }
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
            localHttpPort = p?.localHttpPort,
            localSocksPort = p?.localSocksPort,
            localProxyError = localProxyError ?: p?.localError,
            coreOutput = core.lastCoreOutput,
            nodeValidationError = node?.validate(),
            subscriptionConfigured =
                !subscription?.url.isNullOrBlank() ||
                    !subscriptionUi?.url.isNullOrBlank(),
            subscriptionNodeCount = subscription?.nodes?.size ?: 0,
            subscriptionUpdatedAtMs = maxOf(
                subscription?.updatedAtMs ?: 0,
                subscriptionUi?.lastUpdatedAtMs ?: 0,
            ),
            subscriptionError =
                subscription?.lastError ?: subscriptionUi?.lastError,
            tunMode = GatewayTunRuntime.mode.name,
            tunState = GatewayTunRuntime.state.name,
            tunError = GatewayTunRuntime.lastError,
            currentNodeId = failoverCore.currentId()
                ?: subscription?.currentId,
            manualNodeId = failoverCore.manualId()
                ?: subscription?.manualId,
            measuredNodeCount = failoverCore.latencies().size,
        )
    }

    /** 当前生效节点经可注入运行时核心（与单测同一接线）。 */
    private fun currentNodeConfig(ctx: Context): GatewayNodeConfig? =
        failoverCore.currentNodeConfig()

    /** 代理 NODE 故障入口经运行时核心串行处理。 */
    private fun handleNodeFailure(event: GatewayNodeFailureEvent) =
        failoverCore.handleNodeFailure(event)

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
            // 一包 C：全关先停 TUN（回 OFF），不留无上游 TUN 黑洞。
            GatewayTunRuntime.stop(context, returnToEmbedded = false)
            stopLocked()
            rebuildAllWebViews()
            onResult(null)
            return
        }
        GatewayTunRuntime.syncEmbedded(true)
        val error = startLocked()
        if (error != null) {
            // 启动失败保持开关开但 fail-closed，不降级直连。
            lastError = error
            onResult(error)
            return
        }
        applyProxyOverride(onResult)
    }

    /**
     * 保存后自动重启内核生效（D 模块）：网关开着才重启，
     * 关着返回 false 由开启流程按新配置启动。不降级直连。
     */
    fun restartCoreIfEnabled(reason: String): Boolean {
        if (!isEnabled()) return false
        coreExecutor.execute {
            val ctx = appContext ?: return@execute
            val node = currentNodeConfig(ctx)
            val state = if (core.state is GatewayB2CoreLifecycle.State.Stopped) {
                core.start(node)
            } else {
                core.restart(node)
            }
            log("保存自动重启内核（$reason）：$state")
            if (state is GatewayB2CoreLifecycle.State.Failed) {
                lastError = state.reason
            }
        }
        return true
    }

    /**
     * 订阅导入/手动选择后刷新 failover 协调器：重读 A 状态
     * （coordinator.refresh 在 currentNodeConfig 内），网关开着
     * 时按当前节点重启内核生效；关着只更新状态待开启流程。
     * 保留 A 的 onNodeFailure runtime 接线不变。
     */
    fun nodeLatencies(): List<GatewayNodeLatency> = failoverCore.latencies()

    /** 设置页测速入口：后台测速/自动选最快/故障切换，回调有效数。 */
    fun speedTestNodes(onDone: (Int) -> Unit = {}) =
        failoverCore.speedTest(onDone)

    fun refreshSubscriptionNodes() {
        val ctx = appContext ?: return
        val node = currentNodeConfig(ctx)
        log("订阅节点已刷新：当前=${node?.server ?: "无"}:${node?.port ?: 0}")
        if (isEnabled()) restartCoreIfEnabled("订阅更新")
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
                nodeProvider = { currentNodeConfig(ctx) },
                corePortProvider = { core.readyPort },
                onEvent = { log(it) },
                ruleSettingsProvider = { GatewayB2Store.loadRuleSettings(ctx) },
                onNodeFailure = { event -> handleNodeFailure(event) },
                nodeIdProvider = { failoverCore.currentId() },
            )
            started.start()
            proxy = started
            ensureLocalProxy(started, ctx)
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

// WhereverCode Agent — Android
//
// 网关节点池纯逻辑：测速（TCP / AnyTLS TLS 握手计时）、最快节点选择、
// 故障切换、手动/自动解析、切换记录、豆包直连域名判定。
// 不依赖 Android 网络栈，JVM 可单测：测速只用 java.net Socket/SSLSocket，
// 且连接函数可注入，单测注入假函数不真连网。
// 安全口径：测速结果与错误信息绝不携带节点密钥/密码/uuid/server 原文；
// error 只给脱敏分类（异常类名或固定码）。无可用节点一律返回 null
// （fail-closed），本模块不提供任何直连兜底。

package wherevercode.agent.core.gateway

import java.net.InetSocketAddress
import java.net.Socket
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.ArrayDeque
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.net.ssl.SNIHostName
import javax.net.ssl.SNIServerName
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLParameters
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager

/**
 * 单个节点的测速结果。
 * [latencyMs] 为 null 表示测速失败，此时 [error] 为脱敏错误分类；
 * 成功时 [error] 为 null。
 */
data class GatewayNodeLatency(
    val nodeName: String,
    val latencyMs: Long?,
    val error: String?,
) {
    val ok: Boolean get() = latencyMs != null
}

/**
 * 节点测速。
 *
 * 连接函数可注入便于单测：`connect(host, port, timeoutMs)` 返回耗时毫秒，
 * 失败抛异常。注入时 VLESS/AnyTLS 都走注入函数（单测假数据）；
 * 未注入（null）时走内置实现：
 * - VLESS_REALITY：只做 TCP connect 计时（REALITY 握手需要完整协议栈，
 *   测速不做，也不拿真实密钥去探）。
 * - ANYTLS：TCP connect + TLS 握手计时（AnyTLS 外层就是 TLS，
 *   握手耗时才接近真实可用性）；[GatewayNodeConfig.tlsVerify] 为 false
 *   时信任所有证书——仅测速计时用，不传任何业务数据、不发密码。
 */
object GatewayNodeSpeedTest {

    const val DEFAULT_TIMEOUT_MS: Int = 5000
    const val DEFAULT_PARALLELISM: Int = 8

    /** 按节点名 + 配置测速，结果带节点名，可直接进选择逻辑。 */
    fun measure(
        nodeName: String,
        config: GatewayNodeConfig,
        timeoutMs: Int = DEFAULT_TIMEOUT_MS,
        connect: ((String, Int, Int) -> Long)? = null,
    ): GatewayNodeLatency {
        if (timeoutMs <= 0) {
            return GatewayNodeLatency(nodeName, null, "invalid_timeout")
        }
        if (config.server.isBlank() || config.port !in 1..65535) {
            return GatewayNodeLatency(nodeName, null, "invalid_config")
        }
        return try {
            val latencyMs = if (connect != null) {
                connect(config.server, config.port, timeoutMs)
            } else {
                defaultConnect(config, timeoutMs)
            }
            if (latencyMs < 0) {
                GatewayNodeLatency(nodeName, null, "invalid_latency")
            } else {
                GatewayNodeLatency(nodeName, latencyMs, null)
            }
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            GatewayNodeLatency(nodeName, null, "interrupted")
        } catch (e: Exception) {
            // 脱敏：只报异常类名，不带 message（message 可能含 server/地址）。
            GatewayNodeLatency(nodeName, null, e.javaClass.simpleName.ifBlank { "connect_failed" })
        }
    }

    /** 订阅节点测速（节点名取 [GatewaySubscriptionNode.name]）。 */
    fun measure(
        node: GatewaySubscriptionNode,
        timeoutMs: Int = DEFAULT_TIMEOUT_MS,
        connect: ((String, Int, Int) -> Long)? = null,
    ): GatewayNodeLatency = measure(node.name, node.config, timeoutMs, connect)

    /**
     * 只给配置测速：结果 [GatewayNodeLatency.nodeName] 为空串，
     * 只看 latencyMs/error；要进选择逻辑请用带节点名的重载。
     */
    fun measure(
        config: GatewayNodeConfig,
        timeoutMs: Int = DEFAULT_TIMEOUT_MS,
        connect: ((String, Int, Int) -> Long)? = null,
    ): GatewayNodeLatency = measure("", config, timeoutMs, connect)

    /**
     * 并发批量测速，返回排序结果：成功节点按延迟升序（同延迟按节点名
     * 升序，保证确定性），失败节点在后（按节点名升序）。
     * [parallelism] 小于 1 按 1 处理，大于节点数按节点数处理。
     * 单个节点失败不影响其余节点；空列表返回空列表。
     */
    fun measureAll(
        nodes: List<GatewaySubscriptionNode>,
        timeoutMs: Int = DEFAULT_TIMEOUT_MS,
        connect: ((String, Int, Int) -> Long)? = null,
        parallelism: Int = DEFAULT_PARALLELISM,
    ): List<GatewayNodeLatency> {
        if (nodes.isEmpty()) return emptyList()
        val threads = parallelism.coerceIn(1, nodes.size)
        val pool = Executors.newFixedThreadPool(threads)
        try {
            val futures = nodes.map { node ->
                pool.submit(Callable { measure(node, timeoutMs, connect) })
            }
            val results = futures.map { future ->
                try {
                    future.get()
                } catch (e: InterruptedException) {
                    Thread.currentThread().interrupt()
                    GatewayNodeLatency("", null, "interrupted")
                } catch (e: Exception) {
                    // measure 本身已吞异常，这里只是兜底，同样脱敏。
                    GatewayNodeLatency("", null, "measure_failed")
                }
            }
            return sortResults(results)
        } finally {
            pool.shutdown()
            // 任务都已 get 完或已中断；给一个短窗口收尾，不无限等。
            runCatching { pool.awaitTermination(1, TimeUnit.SECONDS) }
            pool.shutdownNow()
        }
    }

    /** 排序口径与 [measureAll] 一致，供调用方对已有结果重排。 */
    fun sortResults(results: List<GatewayNodeLatency>): List<GatewayNodeLatency> {
        val (ok, failed) = results.partition { it.latencyMs != null }
        return ok.sortedWith(compareBy({ it.latencyMs }, { it.nodeName })) +
            failed.sortedBy { it.nodeName }
    }

    // ---- 内置连接实现（未注入 connect 时） ----

    private fun defaultConnect(config: GatewayNodeConfig, timeoutMs: Int): Long =
        when (config.type) {
            GatewayNodeType.VLESS_REALITY -> tcpConnect(config.server, config.port, timeoutMs)
            GatewayNodeType.ANYTLS -> tlsConnect(config, timeoutMs)
        }

    /** TCP connect 计时（毫秒）。 */
    private fun tcpConnect(host: String, port: Int, timeoutMs: Int): Long {
        val startNs = System.nanoTime()
        Socket().use { socket ->
            socket.connect(InetSocketAddress(host, port), timeoutMs)
        }
        return elapsedMs(startNs)
    }

    /**
     * AnyTLS 外层 TLS 握手计时（TCP + TLS，毫秒）。
     * tlsVerify=true：系统默认证书链校验 + HTTPS 主机名校验（SNI 取
     * config.sni，空则取 server）。tlsVerify=false：信任所有证书，
     * 仅测速计时，不发送任何应用数据。
     */
    private fun tlsConnect(config: GatewayNodeConfig, timeoutMs: Int): Long {
        val factory: SSLSocketFactory = if (config.tlsVerify) {
            SSLSocketFactory.getDefault() as SSLSocketFactory
        } else {
            trustAllSocketFactory()
        }
        val startNs = System.nanoTime()
        (factory.createSocket() as SSLSocket).use { socket ->
            socket.connect(InetSocketAddress(config.server, config.port), timeoutMs)
            socket.soTimeout = timeoutMs
            val sni = config.sni.trim().ifBlank { config.server.trim() }
            socket.sslParameters = sniParameters(sni, config.tlsVerify)
            socket.startHandshake()
        }
        return elapsedMs(startNs)
    }

    /**
     * SNI 参数：SSLParameters.setServerNames 收 List<SNIServerName>，
     * Kotlin MutableList<SNIHostName> 因不变性不兼容，须显式声明
     * 元素类型为 SNIServerName（SNIHostName 是其子类，运行时无强转）。
     */
    internal fun sniParameters(sni: String, tlsVerify: Boolean): SSLParameters =
        SSLParameters().apply {
            if (sni.isNotBlank()) {
                serverNames = listOf<SNIServerName>(SNIHostName(sni))
            }
            if (tlsVerify) {
                endpointIdentificationAlgorithm = "HTTPS"
            }
        }

    private fun elapsedMs(startNs: Long): Long =
        ((System.nanoTime() - startNs) / 1_000_000L).coerceAtLeast(0L)

    /**
     * 信任所有证书的工厂。只供 tlsVerify=false 的节点测速计时，
     * 绝不用于传业务数据（业务连接由内核按节点配置校验）。
     */
    private fun trustAllSocketFactory(): SSLSocketFactory {
        val trustAll = arrayOf<TrustManager>(object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
            override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
        })
        return SSLContext.getInstance("TLS").apply {
            init(null, trustAll, SecureRandom())
        }.socketFactory
    }
}

/**
 * 节点选择纯逻辑。全部 fail-closed：没有可用成功节点返回 null，
 * 调用方据此报错/停用，绝不直连兜底。
 */
object GatewayNodeSelection {

    /** 最低延迟的成功节点名；无成功节点（或名字为空）返回 null。 */
    fun pickFastest(latencies: List<GatewayNodeLatency>): String? =
        latencies
            .filter { it.latencyMs != null && it.nodeName.isNotBlank() }
            .minWithOrNull(compareBy({ it.latencyMs }, { it.nodeName }))
            ?.nodeName

    /**
     * 故障切换：排除当前节点与 [failedNames] 中已失败节点，
     * 在剩余成功节点里选最快；无可用返回 null（fail-closed，不直连）。
     * [currentName] 为 null 时等价于在未失败节点里选最快。
     */
    fun nextAfterFailure(
        currentName: String?,
        latencies: List<GatewayNodeLatency>,
        failedNames: Set<String>,
    ): String? {
        val excluded = failedNames + listOfNotNull(currentName)
        return pickFastest(latencies.filter { it.nodeName !in excluded })
    }

    /**
     * 解析最终使用节点：手动指定优先；手动名为空或不在 [availableNames]
     * 中则用自动名；自动名也不存在返回 null。名字先 trim 再匹配，
     * 返回 trim 后的名字。
     */
    fun resolve(
        manualName: String?,
        autoName: String?,
        availableNames: Set<String>,
    ): String? {
        val manual = manualName?.trim().orEmpty()
        if (manual.isNotEmpty() && manual in availableNames) return manual
        val auto = autoName?.trim().orEmpty()
        if (auto.isNotEmpty() && auto in availableNames) return auto
        return null
    }
}

/** 一次节点切换记录。[reason] 只写脱敏原因（如 "manual"/"auto_fastest"/"failover"）。 */
data class GatewaySwitchRecord(
    val atMs: Long,
    val fromName: String?,
    val toName: String?,
    val reason: String,
)

/**
 * 切换记录环形日志，线程安全，只保留最近 [capacity] 条（默认 50）。
 * [capacity] 小于 1 按 1 处理。
 */
class GatewaySwitchLog(capacity: Int = 50) {

    private val capacity: Int = capacity.coerceAtLeast(1)
    private val lock = Any()
    private val records = ArrayDeque<GatewaySwitchRecord>()

    fun record(record: GatewaySwitchRecord) {
        synchronized(lock) {
            records.addLast(record)
            while (records.size > capacity) records.removeFirst()
        }
    }

    fun record(atMs: Long, fromName: String?, toName: String?, reason: String) {
        record(GatewaySwitchRecord(atMs, fromName, toName, reason))
    }

    /** 当前保留的记录快照（旧 → 新）。 */
    fun snapshot(): List<GatewaySwitchRecord> = synchronized(lock) { records.toList() }

    fun size(): Int = synchronized(lock) { records.size }

    fun clear() {
        synchronized(lock) { records.clear() }
    }

    /**
     * 逐行文本（旧 → 新），格式：`<atMs> <from|-> -> <to|-> : <reason>`。
     * 名字/原因里的换行压成空格，保证一条记录一行。
     */
    fun lines(): List<String> = snapshot().map { r ->
        "${r.atMs} ${oneLine(r.fromName) ?: "-"} -> ${oneLine(r.toName) ?: "-"} : ${oneLine(r.reason).orEmpty()}"
    }

    private fun oneLine(value: String?): String? =
        value?.replace('\n', ' ')?.replace('\r', ' ')?.trim()?.ifBlank { null }
}

/**
 * 豆包及字节系域名直连判定：命中域名及其子域直连，其余走节点。
 * 严格后缀匹配（等于域名或以 ".域名" 结尾），防 evilbyteimg.com、
 * byteimg.com.evil.com、notdoubao.com 这类仿冒误伤/误放。
 * host 归一化：trim、小写、去尾点、去 :port 后缀。
 */
object GatewayDoubaoDirectPolicy {

    val directDomains: Set<String> = setOf(
        "doubao.com",
        "doubao.cn",
        "byteimg.com",
        "zijieapi.com",
        "bytedance.com",
    )

    fun isDirect(host: String): Boolean {
        val normalized = normalize(host)
        if (normalized.isEmpty()) return false
        return directDomains.any { domain ->
            normalized == domain || normalized.endsWith(".$domain")
        }
    }

    private fun normalize(host: String): String {
        var h = host.trim().lowercase()
        // 去 :port 后缀（IPv6 字面量含多个冒号，不在此处理，直接不命中）。
        val colon = h.lastIndexOf(':')
        if (colon > 0 && h.indexOf(':') == colon) {
            val portPart = h.substring(colon + 1)
            if (portPart.isNotEmpty() && portPart.all { it.isDigit() }) {
                h = h.substring(0, colon)
            }
        }
        return h.trimEnd('.')
    }
}

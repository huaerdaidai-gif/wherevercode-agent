// WhereverCode Agent — Android
//
// 网关一包模块 A 安卓侧：订阅状态 Keystore 加密存储、HTTPS 订阅
// 拉取、TCP/TLS 握手测速。订阅 URL 与节点凭据只存加密形态，
// 不进日志/toString/频道。测速只做 TCP 连接 + TLS 握手计时，
// 不发送任何节点凭据；AnyTLS 节点显式关证书校验时测速握手同样
// 不校验（与节点自身 tlsVerify 口径一致），其余默认校验证书。
// 真机/真实订阅 NOT_RUN。

package wherevercode.agent.core.gateway

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URL
import java.security.KeyStore
import java.security.cert.X509Certificate
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SNIHostName
import javax.net.ssl.SNIServerName
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLParameters
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager

/** 订阅状态存储：整包 JSON 经 AndroidKeyStore AES-GCM 加密落盘。 */
object GatewaySubscriptionStore {
    private const val PREFS = "gateway_subscription"
    private const val KEY_STATE = "state_enc"
    private const val KEY_ALIAS = "wherevercode-gateway-subscription"

    fun save(context: Context, state: GatewaySubscriptionState) {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key())
        val iv = cipher.iv
        val ct = cipher.doFinal(
            GatewaySubscriptionCodec.encode(state).toByteArray(Charsets.UTF_8),
        )
        val packed = Base64.encodeToString(iv + ct, Base64.NO_WRAP)
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString(KEY_STATE, packed).apply()
    }

    fun load(context: Context): GatewaySubscriptionState? {
        val packed = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_STATE, null) ?: return null
        return runCatching {
            val raw = Base64.decode(packed, Base64.NO_WRAP)
            if (raw.size <= 12) return null
            val iv = raw.copyOfRange(0, 12)
            val ct = raw.copyOfRange(12, raw.size)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, iv))
            GatewaySubscriptionCodec.decode(
                String(cipher.doFinal(ct), Charsets.UTF_8),
            )
        }.getOrNull()
    }

    fun clear(context: Context) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().remove(KEY_STATE).apply()
    }

    private fun key(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getEntry(KEY_ALIAS, null) as? KeyStore.SecretKeyEntry)
            ?.let { return it.secretKey }
        val gen = KeyGenerator.getInstance(
            KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore",
        )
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
 * HTTPS 订阅拉取：只许 https（订阅 URL 含 token，不走明文），
 * 重定向最多 3 跳且每跳仍须 https，响应上限 2MB。
 * 抛错信息不带 URL。
 */
object GatewaySubscriptionFetcher {
    private const val MAX_BYTES = 2_000_000

    fun fetch(urlText: String): String {
        var url = parseHttps(urlText)
        repeat(4) {
            val conn = url.openConnection() as HttpsURLConnection
            conn.connectTimeout = 10_000
            conn.readTimeout = 15_000
            conn.instanceFollowRedirects = false
            conn.setRequestProperty("User-Agent", "WhereverCode-Agent")
            try {
                when (val code = conn.responseCode) {
                    in 200..299 -> return readLimited(conn)
                    in 300..399 -> {
                        val location = conn.getHeaderField("Location")
                            ?: throw IOException("订阅重定向缺少 Location")
                        url = parseHttps(URL(url, location).toString())
                    }
                    else -> throw IOException("订阅拉取 HTTP $code")
                }
            } finally {
                conn.disconnect()
            }
        }
        throw IOException("订阅重定向次数过多")
    }

    private fun parseHttps(text: String): URL {
        val url = try {
            URL(text)
        } catch (_: Exception) {
            throw IOException("订阅链接格式无效")
        }
        if (!url.protocol.equals("https", ignoreCase = true)) {
            throw IOException("订阅链接只支持 https")
        }
        return url
    }

    private fun readLimited(conn: HttpsURLConnection): String =
        // 按实际读取字节累计限流（非字符数）：多字节 UTF-8
        // 内容超过 MAX_BYTES 字节立即中止。
        conn.inputStream.use { input ->
            GatewayLimitedUtf8Reader.read(input, MAX_BYTES)
        }
}

/**
 * TCP + TLS 握手延迟测速。只连节点 server:port 并完成 TLS
 * 握手计时，不发送节点凭据、不走节点转发。
 */
class GatewayTcpTlsLatencyProber(
    private val clock: () -> Long = System::currentTimeMillis,
    // 可注入 SSL 工厂（单测本地假证书握手用）；生产默认按节点
    // tlsVerify 口径选工厂，见 sslFactory。
    private val socketFactory: (GatewayNodeConfig) -> SSLSocketFactory =
        { node -> sslFactory(node) },
) : GatewayLatencyProber {

    override fun probe(
        entry: GatewayNodeEntry,
        timeoutMs: Int,
    ): GatewayNodeLatency {
        val node = entry.config
        val started = System.nanoTime()
        return try {
            Socket().use { socket ->
                socket.connect(
                    InetSocketAddress(node.server, node.port), timeoutMs,
                )
                socket.soTimeout = timeoutMs
<<<<<<< HEAD
                // TCP 连 node.server；TLS peerHost 用计划值
                // （有效 DNS SNI 优先，IP/空回退 server），JSSE
                // HTTPS 身份校验按 peerHost 而非 serverNames。
                val factory = socketFactory(node)
=======
                val factory = sslFactory(node)
                // TCP 已连 node.server:node.port；分层 SSLSocket
                // 的 peerHost 取验证主机（见 peerHostFor），使
                // HTTPS endpoint identification 校验证书域名，
                // 而非底层连接的 IP/主机。
>>>>>>> c7db34b6 (fix(gateway): SSLSocket peerHost 取验证主机而非连接 server)
                val tls = factory.createSocket(
                    socket, peerHostFor(node), node.port, true,
                ) as SSLSocket
                tls.use { ssl ->
                    ssl.soTimeout = timeoutMs
                    ssl.sslParameters =
                        sslParametersFor(node, ssl.sslParameters)
                    ssl.startHandshake()
                }
            }
            val ms = (System.nanoTime() - started) / 1_000_000
            GatewayNodeLatency(entry.id, ms, null, clock())
        } catch (e: Exception) {
            GatewayNodeLatency(
                entry.id, null, errorKind(e), clock(),
            )
        }
    }

    /**
     * 分层 SSLSocket 的 peerHost = 证书验证主机，与底层 TCP
<<<<<<< HEAD
     * 连接目标 node.server 分离（见 GatewayTlsProbeParameters
     * .plan 的选择口径）。
     */
    internal fun peerHostFor(node: GatewayNodeConfig): String =
        GatewayTlsProbeParameters.plan(
            node.server, node.sni, effectiveTlsVerify(node),
        ).peerHost

    /**
     * 测速握手 TLS 参数：验证主机为有效域名时以 SNIHostName
     * 写入 serverNames，为 IP/非法时显式清空不发送 SNI；
     * 证书校验开启时（与 sslFactory 口径一致：仅 AnyTLS
     * 显式关校验除外）设 HTTPS endpoint identification，
     * 关校验时不设，但 peerHost/SNI 选择不变。
=======
     * 连接目标 node.server 分离：JSSE 的 HTTPS endpoint
     * identification 校验 peerHost 而非单独设置的 SNIHostName，
     * 故 server 为 IP、sni 为证书域名时 peerHost 必须取 sni，
     * 否则会按 IP SAN 误校验合法证书。与 [sslParametersFor]
     * 共用 [tlsTargetFor]，保证发送的 SNI 与验证主机一致。
     */
    internal fun peerHostFor(node: GatewayNodeConfig): String =
        tlsTargetFor(node).peerHost

    /**
     * 测速握手 TLS 参数：验证主机为有效域名时以 SNIHostName
     * 写入 serverNames（List<SNIServerName>，避免 Kotlin
     * 不变性编译错误），为 IP/非法时显式清空 serverNames
     * 不发送 SNI；证书校验开启时（与 sslFactory 口径一致：
     * 仅 AnyTLS 显式关校验除外）设 HTTPS endpoint
     * identification 对 peerHost 做主机名校验，关校验时
     * 不设、与 skip-cert-verify 口径一致，但 peerHost/SNI
     * 选择不变，不冒充校验通过。
>>>>>>> c7db34b6 (fix(gateway): SSLSocket peerHost 取验证主机而非连接 server)
     */
    internal fun sslParametersFor(
        node: GatewayNodeConfig,
        base: SSLParameters,
    ): SSLParameters = base.apply {
<<<<<<< HEAD
        val plan = GatewayTlsProbeParameters.plan(
            node.server, node.sni, effectiveTlsVerify(node),
        )
        serverNames = plan.sniHostName?.let { host ->
            listOf<SNIServerName>(SNIHostName(host))
        } ?: emptyList<SNIServerName>()
=======
        val sni = tlsTargetFor(node).sniHostName
        serverNames = if (sni != null) {
            listOf<SNIServerName>(SNIHostName(sni))
        } else {
            emptyList<SNIServerName>()
        }
>>>>>>> c7db34b6 (fix(gateway): SSLSocket peerHost 取验证主机而非连接 server)
        endpointIdentificationAlgorithm =
            plan.endpointIdentificationAlgorithm
    }

<<<<<<< HEAD
    /** 与 sslFactory 一致：仅 AnyTLS 显式关校验才不校验。 */
    private fun effectiveTlsVerify(node: GatewayNodeConfig): Boolean =
        node.type != GatewayNodeType.ANYTLS || node.tlsVerify

    companion object {
=======
    private data class TlsTarget(
        val peerHost: String,
        val sniHostName: String?,
    )

    /**
     * 验证主机/SNI 选择（明确口径）：
     * - sni 为有效域名：peerHost=sni，发送 SNIHostName(sni)；
     * - sni 为 IP 字面量（v4/v6，v6 方括号去除）：peerHost
     *   为该 IP 按 IP SAN 校验，不发送 SNI（SNI 不承载 IP）；
     * - sni 为空/非法：回退 node.server 为验证主机，server
     *   为有效域名时发送该域名 SNI、为 IP 时不发送；
     * - server 亦非法：peerHost 原样、不猜 SNI，握手与
     *   endpoint identification 自然失败（fail-closed），
     *   不直连兜底、不冒充校验通过。
     */
    private fun tlsTargetFor(node: GatewayNodeConfig): TlsTarget {
        validDomainOrNull(node.sni)?.let { return TlsTarget(it, it) }
        ipLiteralOrNull(node.sni)?.let { return TlsTarget(it, null) }
        validDomainOrNull(node.server)?.let { return TlsTarget(it, it) }
        ipLiteralOrNull(node.server)?.let { return TlsTarget(it, null) }
        return TlsTarget(node.server.trim(), null)
    }

    /** 有效域名（LDH 标签、去首尾空白与单个尾随点）；非法返回 null。 */
    private fun validDomainOrNull(raw: String): String? {
        val host = raw.trim().removeSuffix(".")
        if (host.isEmpty() || host.length > 253) return null
        // 全数字/点串是 IP 形态（合法与否由 ipLiteralOrNull
        // 判定），不当域名发送 SNI。
        if (host.all { it in '0'..'9' || it == '.' }) return null
        val valid = host.split('.').all { label ->
            label.length in 1..63 &&
                !label.startsWith('-') && !label.endsWith('-') &&
                label.all {
                    it in 'a'..'z' || it in 'A'..'Z' ||
                        it in '0'..'9' || it == '-'
                }
        }
        return if (valid) host else null
    }

    /**
     * IP 字面量（v4 四段 0..255 / v6 严格语法）；非法返回
     * null，非法 SNI 由 [tlsTargetFor] 回退 node.server。
     * v6 手写解析不触发 DNS：`::` 压缩至多一次，压缩时
     * 显式组数 <8、无压缩恰 8 组，每组 1..4 位 hex，末组
     * 可为内嵌 v4（严格四段、计 2 组）；`:::`、`2001:::1`、
     * 首尾单冒号、超组/超长组均非法。
     */
    private fun ipLiteralOrNull(raw: String): String? {
        val host = raw.trim().removeSurrounding("[", "]")
        if (host.contains(':')) {
            return if (isValidIpv6Literal(host)) host else null
        }
        return if (isValidIpv4Literal(host)) host else null
    }

    private fun isValidIpv4Literal(host: String): Boolean {
        val parts = host.split('.')
        if (parts.size != 4) return false
        return parts.all { part ->
            part.length in 1..3 &&
                part.all { it in '0'..'9' } &&
                (part.toIntOrNull() ?: -1) in 0..255
        }
    }

    private fun isValidIpv6Literal(host: String): Boolean {
        if (host.isEmpty()) return false
        val compression = host.indexOf("::")
        if (compression >= 0 &&
            host.indexOf("::", compression + 2) >= 0
        ) {
            return false
        }
        val sides = if (compression >= 0) {
            listOf(
                host.substring(0, compression),
                host.substring(compression + 2),
            )
        } else {
            listOf(host)
        }
        var groupCount = 0
        for ((sideIndex, side) in sides.withIndex()) {
            if (side.isEmpty()) continue
            if (side.startsWith(':') || side.endsWith(':')) {
                return false
            }
            val parts = side.split(':')
            for ((partIndex, part) in parts.withIndex()) {
                val isLast = sideIndex == sides.lastIndex &&
                    partIndex == parts.lastIndex
                if (part.contains('.')) {
                    if (!isLast || !isValidIpv4Literal(part)) {
                        return false
                    }
                    groupCount += 2
                } else {
                    val validGroup = part.length in 1..4 &&
                        part.all {
                            it in '0'..'9' || it in 'a'..'f' ||
                                it in 'A'..'F'
                        }
                    if (!validGroup) return false
                    groupCount += 1
                }
            }
        }
        return if (compression >= 0) {
            groupCount < 8
        } else {
            groupCount == 8
        }
    }

>>>>>>> c7db34b6 (fix(gateway): SSLSocket peerHost 取验证主机而非连接 server)
    private fun sslFactory(node: GatewayNodeConfig): SSLSocketFactory {
        // 仅 AnyTLS 节点被用户显式关校验（skip-cert-verify）时
        // 测速握手不校验证书，与节点自身口径一致；其余默认校验。
        if (node.type != GatewayNodeType.ANYTLS || node.tlsVerify) {
            return SSLSocketFactory.getDefault() as SSLSocketFactory
        }
        val trustAll = arrayOf<TrustManager>(object : X509TrustManager {
            override fun checkClientTrusted(
                chain: Array<X509Certificate>, authType: String,
            ) = Unit

            override fun checkServerTrusted(
                chain: Array<X509Certificate>, authType: String,
            ) = Unit

            override fun getAcceptedIssuers(): Array<X509Certificate> =
                emptyArray()
        })
        return SSLContext.getInstance("TLS")
            .apply { init(null, trustAll, null) }.socketFactory
    }

<<<<<<< HEAD
    }

=======
>>>>>>> c7db34b6 (fix(gateway): SSLSocket peerHost 取验证主机而非连接 server)
    private fun errorKind(e: Exception): String = when (e) {
        is java.net.SocketTimeoutException -> "连接超时"
        is java.net.UnknownHostException -> "域名解析失败"
        is java.net.ConnectException -> "连接被拒绝"
        is javax.net.ssl.SSLException -> "TLS 握手失败"
        else -> "测速失败"
    }
}

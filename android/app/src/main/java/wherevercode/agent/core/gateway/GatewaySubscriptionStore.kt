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

    private fun readLimited(conn: HttpsURLConnection): String {
        val out = StringBuilder()
        conn.inputStream.bufferedReader(Charsets.UTF_8).use { reader ->
            val buf = CharArray(8192)
            while (true) {
                val n = reader.read(buf)
                if (n < 0) break
                out.append(buf, 0, n)
                if (out.length > MAX_BYTES) {
                    throw IOException("订阅内容过大，已拒绝")
                }
            }
        }
        return out.toString()
    }
}

/**
 * TCP + TLS 握手延迟测速。只连节点 server:port 并完成 TLS
 * 握手计时，不发送节点凭据、不走节点转发。
 */
class GatewayTcpTlsLatencyProber(
    private val clock: () -> Long = System::currentTimeMillis,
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
                val factory = sslFactory(node)
                val tls = factory.createSocket(
                    socket, node.server, node.port, true,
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
     * 测速握手 TLS 参数：非 IP 的 SNI 以 SNIHostName 写入
     * serverNames（List<SNIServerName>，避免 Kotlin 不变性编译
     * 错误）；证书校验开启时（与 sslFactory 口径一致：仅 AnyTLS
     * 显式关校验除外）设 HTTPS endpoint identification 做主机名
     * 校验，关校验时不设、与 skip-cert-verify 口径一致。
     */
    internal fun sslParametersFor(
        node: GatewayNodeConfig,
        base: SSLParameters,
    ): SSLParameters = base.apply {
        if (!isIpLiteral(node.sni)) {
            serverNames = listOf<SNIServerName>(SNIHostName(node.sni))
        }
        endpointIdentificationAlgorithm =
            if (node.type == GatewayNodeType.ANYTLS && !node.tlsVerify) {
                null
            } else {
                "HTTPS"
            }
    }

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

    private fun isIpLiteral(host: String): Boolean =
        host.contains(':') || host.all { it.isDigit() || it == '.' }

    private fun errorKind(e: Exception): String = when (e) {
        is java.net.SocketTimeoutException -> "连接超时"
        is java.net.UnknownHostException -> "域名解析失败"
        is java.net.ConnectException -> "连接被拒绝"
        is javax.net.ssl.SSLException -> "TLS 握手失败"
        else -> "测速失败"
    }
}

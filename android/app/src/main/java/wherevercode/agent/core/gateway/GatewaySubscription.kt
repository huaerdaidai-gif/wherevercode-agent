// WhereverCode Agent — Android
//
// 网关一包模块 A（2026-12-24，安卓先行）：订阅解析 / 节点数据层 /
// 测速排序 / 自动选最快与故障切换 / 订阅自动更新的纯逻辑。
// 支持 base64 订阅、anytls://、vless://（仅 REALITY，与现有内核
// 能力一致）、Clash YAML proxies 常见字段；逐条报错不整批丢，
// 错误只带行号与原因类别，绝不回显原文（原文含凭据）。
// 不内置节点/订阅/密钥；凭据只经 GatewaySubscriptionStore 的
// AndroidKeyStore AES-GCM 加密落盘，不进日志/toString。
// iOS 无 B2 网关、TUN 需付费 NE，本模块安卓专属，如实标注。
// 真机/真实订阅 NOT_RUN；单测全假数据。

package wherevercode.agent.core.gateway

import java.io.IOException
import java.io.InputStream
import java.net.URI
import java.net.URLDecoder
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import org.json.JSONArray
import org.json.JSONObject
import wherevercode.agent.rustcore.RustGatewaySubscription

/** 订阅导入的一个节点：名称 + 现有内核节点配置。id 不含凭据。 */
data class GatewayNodeEntry(
    val id: String,
    val name: String,
    val config: GatewayNodeConfig,
) {
    override fun toString(): String =
        "GatewayNodeEntry(id=$id, name=$name, type=${config.type}, " +
            "server=${config.server}, port=${config.port})"

    companion object {
        /**
         * 基础 id 只由非凭据字段派生：绝不把 password/UUID 等
         * 凭据（哪怕哈希）编进会出现在日志/切换记录里的 id，
         * 避免弱凭据被离线猜测。同名同端点不同凭据的基础 id
         * 会碰撞，靠 [disambiguate] 后缀消歧，并经编解码持久化
         * 与订阅更新时按完整 config 复用旧 id 保持跨更新稳定。
         */
        fun of(name: String, config: GatewayNodeConfig): GatewayNodeEntry {
            val raw = "${config.type}|${config.server.lowercase()}|${config.port}|" +
                "${config.sni.lowercase()}|$name"
            val digest = MessageDigest.getInstance("SHA-256")
                .digest(raw.toByteArray(Charsets.UTF_8))
            val id = digest.take(8).joinToString("") { "%02x".format(it) }
            return GatewayNodeEntry(id, name.ifBlank { config.server }, config)
        }

        /**
         * 保证同一节点集内 id 唯一：首个保留基础 id，后续碰撞者
         * 依次加 -2/-3 后缀（跳过已被占用的候选）。顺序只决定
         * 首次导入的后缀分配；落盘后 id 随状态持久化，订阅更新
         * 时按完整 config 复用旧 id，重排不换 id。
         */
        fun disambiguate(
            entries: List<GatewayNodeEntry>,
        ): List<GatewayNodeEntry> {
            val used = mutableSetOf<String>()
            return entries.map { entry ->
                var candidate = entry.id
                var suffix = 2
                while (candidate in used) {
                    candidate = "${entry.id}-${suffix++}"
                }
                used += candidate
                if (candidate == entry.id) entry
                else entry.copy(id = candidate)
            }
        }
    }
}

/** 逐条解析错误：只记位置与原因，不回显含凭据的原文。 */
data class GatewayParseError(val line: Int, val reason: String)

data class GatewayParseResult(
    val nodes: List<GatewayNodeEntry>,
    val errors: List<GatewayParseError>,
)

object GatewaySubscriptionParser {
    const val MAX_INPUT_CHARS = 2_000_000
    const val MAX_NODES = 500

    fun parse(input: String): GatewayParseResult =
        RustGatewaySubscription.parse(input) ?: parseLegacy(input)

    internal fun parseLegacy(input: String): GatewayParseResult {
        if (input.length > MAX_INPUT_CHARS) {
            return GatewayParseResult(
                emptyList(),
                listOf(GatewayParseError(0, "订阅内容过大，已拒绝")),
            )
        }
        val text = input.trim().trim('\uFEFF')
        if (text.isEmpty()) {
            return GatewayParseResult(
                emptyList(),
                listOf(GatewayParseError(0, "订阅内容为空")),
            )
        }
        if (looksLikeClashYaml(text)) return parseClashYaml(text)
        if (containsSchemeLine(text)) return parseUriLines(text)
        // base64 订阅：整段（可含空白/缺 padding/urlsafe）解码后逐行解析。
        val decoded = decodeBase64(text)
            ?: return GatewayParseResult(
                emptyList(),
                listOf(GatewayParseError(0, "无法识别的订阅格式（非链接列表/Clash YAML/base64）")),
            )
        if (looksLikeClashYaml(decoded)) return parseClashYaml(decoded)
        if (!containsSchemeLine(decoded)) {
            return GatewayParseResult(
                emptyList(),
                listOf(GatewayParseError(0, "base64 解码后无可识别节点链接")),
            )
        }
        return parseUriLines(decoded)
    }

    private fun containsSchemeLine(text: String): Boolean =
        text.lineSequence().any { it.trim().contains("://") }

    private fun looksLikeClashYaml(text: String): Boolean =
        text.lineSequence().any { it.trimStart().startsWith("proxies:") }

    private fun decodeBase64(text: String): String? {
        val compact = text.filterNot { it.isWhitespace() }
        if (compact.length < 8 || !compact.all {
                it.isLetterOrDigit() || it in "+/=_-"
            }
        ) return null
        val normalized = compact.replace('-', '+').replace('_', '/')
        val padded = normalized + "=".repeat((4 - normalized.length % 4) % 4)
        return runCatching {
            String(Base64.getDecoder().decode(padded), Charsets.UTF_8)
        }.getOrNull()?.takeIf { it.isNotBlank() }
    }

    // ---- anytls:// / vless:// 链接列表 ----

    private fun parseUriLines(text: String): GatewayParseResult {
        val nodes = mutableListOf<GatewayNodeEntry>()
        val errors = mutableListOf<GatewayParseError>()
        val seen = mutableSetOf<GatewayNodeConfig>()
        text.lines().forEachIndexed { index, rawLine ->
            val line = rawLine.trim()
            if (line.isEmpty() || line.startsWith("#")) return@forEachIndexed
            if (nodes.size >= MAX_NODES) {
                errors += GatewayParseError(index + 1, "节点数超过上限 $MAX_NODES，已截断")
                return@forEachIndexed
            }
            val parsed = runCatching { parseUri(line) }
            val entry = parsed.getOrNull()
            when {
                entry == null -> errors += GatewayParseError(
                    index + 1,
                    parsed.exceptionOrNull()?.message ?: "解析失败",
                )
                !seen.add(entry.config) ->
                    errors += GatewayParseError(index + 1, "重复节点，已跳过")
                else -> nodes += entry
            }
        }
        return GatewayParseResult(
            GatewayNodeEntry.disambiguate(nodes), errors,
        )
    }

    private fun parseUri(line: String): GatewayNodeEntry {
        val uri = try {
            URI(line)
        } catch (_: Exception) {
            throw IllegalArgumentException("链接格式无效")
        }
        val scheme = uri.scheme?.lowercase()
            ?: throw IllegalArgumentException("链接缺少协议")
        val host = uri.host ?: throw IllegalArgumentException("链接缺少 server")
        val port = if (uri.port > 0) uri.port else 443
        val params = parseQuery(uri.rawQuery)
        val name = uri.rawFragment?.let { percentDecode(it) }?.ifBlank { null }
            ?: host
        val config = when (scheme) {
            "anytls" -> {
                val password = uri.rawUserInfo?.let { percentDecode(it) }
                    ?.takeIf { it.isNotEmpty() }
                    ?: throw IllegalArgumentException("AnyTLS 链接缺少密码")
                GatewayNodeConfig(
                    server = host,
                    port = port,
                    sni = params["sni"] ?: params["peer"] ?: host,
                    type = GatewayNodeType.ANYTLS,
                    password = password,
                    tlsVerify = !truthy(
                        params["insecure"] ?: params["skip-cert-verify"]
                            ?: params["allowInsecure"],
                    ),
                )
            }
            "vless" -> {
                val uuid = uri.rawUserInfo?.let { percentDecode(it) }
                    ?.takeIf { it.isNotEmpty() }
                    ?: throw IllegalArgumentException("VLESS 链接缺少 UUID")
                val security = params["security"]?.lowercase()
                if (security != "reality") {
                    throw IllegalArgumentException(
                        "VLESS 仅支持 REALITY（security=reality），其余如实拒绝",
                    )
                }
                val pbk = params["pbk"]?.takeIf { it.isNotEmpty() }
                    ?: throw IllegalArgumentException("VLESS REALITY 链接缺少 pbk")
                val sid = params["sid"]?.takeIf { it.isNotEmpty() }
                    ?: throw IllegalArgumentException("VLESS REALITY 链接缺少 sid")
                GatewayNodeConfig(
                    server = host,
                    port = port,
                    uuid = uuid,
                    realityPublicKey = pbk,
                    shortId = sid,
                    sni = params["sni"] ?: host,
                    flow = params["flow"] ?: "",
                    type = GatewayNodeType.VLESS_REALITY,
                )
            }
            else -> throw IllegalArgumentException("不支持的协议：$scheme")
        }
        config.validate()?.let { throw IllegalArgumentException(it) }
        return GatewayNodeEntry.of(name, config)
    }

    private fun parseQuery(raw: String?): Map<String, String> {
        if (raw.isNullOrEmpty()) return emptyMap()
        val out = mutableMapOf<String, String>()
        for (pair in raw.split('&')) {
            val i = pair.indexOf('=')
            if (i <= 0) continue
            val key = percentDecode(pair.substring(0, i)).lowercase()
            // 重复参数不得后值覆盖身份/安全字段（如 security/insecure）：
            // 整条节点拒绝，避免订阅用重复键翻转校验口径。
            if (key in out) {
                throw IllegalArgumentException("链接参数重复：$key")
            }
            out[key] = percentDecode(pair.substring(i + 1))
        }
        return out
    }

    private fun percentDecode(value: String): String =
        runCatching {
            URLDecoder.decode(value.replace("+", "%2B"), Charsets.UTF_8.name())
        }.getOrDefault(value)

    private fun truthy(value: String?): Boolean =
        value?.lowercase() in setOf("1", "true", "yes")

    // ---- Clash YAML（proxies 常见字段子集，无第三方 YAML 依赖） ----

    private fun parseClashYaml(text: String): GatewayParseResult {
        val lines = text.lines()
        val proxiesIndex = lines.indexOfFirst {
            it.trimStart().startsWith("proxies:")
        }
        if (proxiesIndex < 0) {
            return GatewayParseResult(
                emptyList(),
                listOf(GatewayParseError(0, "Clash YAML 缺少 proxies 段")),
            )
        }
        val proxiesIndent = lines[proxiesIndex].takeWhile { it == ' ' }.length
        val inline = lines[proxiesIndex].substringAfter("proxies:").trim()
        if (inline == "[]") {
            return GatewayParseResult(
                emptyList(),
                listOf(GatewayParseError(proxiesIndex + 1, "Clash proxies 为空")),
            )
        }
        // 切分条目：proxies 段内以 "- " 开头的行是新条目；
        // 缩进回到 proxies 层级且非条目行时段结束。
        val entries = mutableListOf<Pair<Int, MutableList<String>>>()
        var current: MutableList<String>? = null
        for (i in proxiesIndex + 1 until lines.size) {
            val raw = lines[i]
            val trimmed = raw.trim()
            if (trimmed.isEmpty() || trimmed.startsWith("#")) continue
            val indent = raw.takeWhile { it == ' ' }.length
            val isItem = trimmed == "-" || trimmed.startsWith("- ")
            if (!isItem && indent <= proxiesIndent) break
            if (isItem && (current == null || indent <= proxiesIndent + 4)) {
                current = mutableListOf()
                entries += (i + 1) to current
                val rest = trimmed.removePrefix("-").trim()
                if (rest.isNotEmpty()) current += rest
            } else {
                current?.add(raw.trim())
            }
        }
        if (entries.isEmpty()) {
            return GatewayParseResult(
                emptyList(),
                listOf(GatewayParseError(proxiesIndex + 1, "Clash proxies 无条目")),
            )
        }
        val nodes = mutableListOf<GatewayNodeEntry>()
        val errors = mutableListOf<GatewayParseError>()
        val seen = mutableSetOf<GatewayNodeConfig>()
        for ((lineNo, body) in entries) {
            if (nodes.size >= MAX_NODES) {
                errors += GatewayParseError(lineNo, "节点数超过上限 $MAX_NODES，已截断")
                continue
            }
            val parsed = runCatching { parseClashEntry(body) }
            val entry = parsed.getOrNull()
            when {
                entry == null -> errors += GatewayParseError(
                    lineNo,
                    parsed.exceptionOrNull()?.message ?: "解析失败",
                )
                !seen.add(entry.config) ->
                    errors += GatewayParseError(lineNo, "重复节点，已跳过")
                else -> nodes += entry
            }
        }
        return GatewayParseResult(
            GatewayNodeEntry.disambiguate(nodes), errors,
        )
    }

    private fun parseClashEntry(body: List<String>): GatewayNodeEntry {
        val fields = flattenYamlFields(body)
        val type = fields["type"]?.lowercase()
            ?: throw IllegalArgumentException("Clash 条目缺少 type")
        val server = fields["server"]?.takeIf { it.isNotEmpty() }
            ?: throw IllegalArgumentException("Clash 条目缺少 server")
        val port = fields["port"]?.toIntOrNull()
            ?: throw IllegalArgumentException("Clash 条目 port 无效")
        val name = fields["name"]?.ifBlank { null } ?: server
        val sni = fields["sni"] ?: fields["servername"] ?: server
        val config = when (type) {
            "anytls" -> GatewayNodeConfig(
                server = server,
                port = port,
                sni = sni,
                type = GatewayNodeType.ANYTLS,
                password = fields["password"]?.takeIf { it.isNotEmpty() }
                    ?: throw IllegalArgumentException("Clash AnyTLS 条目缺少 password"),
                tlsVerify = !truthy(fields["skip-cert-verify"]),
            )
            "vless" -> {
                val pbk = fields["reality-opts.public-key"]
                    ?: throw IllegalArgumentException(
                        "Clash VLESS 仅支持 REALITY，缺少 reality-opts.public-key",
                    )
                val sid = fields["reality-opts.short-id"]
                    ?: throw IllegalArgumentException(
                        "Clash VLESS REALITY 缺少 reality-opts.short-id",
                    )
                GatewayNodeConfig(
                    server = server,
                    port = port,
                    uuid = fields["uuid"]?.takeIf { it.isNotEmpty() }
                        ?: throw IllegalArgumentException("Clash VLESS 条目缺少 uuid"),
                    realityPublicKey = pbk,
                    shortId = sid,
                    sni = sni,
                    flow = fields["flow"] ?: "",
                    type = GatewayNodeType.VLESS_REALITY,
                )
            }
            else -> throw IllegalArgumentException("不支持的 Clash 节点类型：$type")
        }
        config.validate()?.let { throw IllegalArgumentException(it) }
        return GatewayNodeEntry.of(name, config)
    }

    /**
     * 把条目行拍平为 key->value：支持 `key: value`、嵌套段
     * （reality-opts: 下一行缩进字段记为 reality-opts.xxx）、
     * 单行 flow map `{name: x, reality-opts: {public-key: y}}`。
     * 只认常见字段形态，不做通用 YAML。
     */
    private fun flattenYamlFields(body: List<String>): Map<String, String> {
        val out = mutableMapOf<String, String>()
        var prefix: String? = null
        for (raw in body) {
            val line = raw.trim()
            if (line.startsWith("{") && line.endsWith("}")) {
                flattenFlowMap(line, "", out)
                prefix = null
                continue
            }
            val colon = line.indexOf(':')
            if (colon <= 0) continue
            val key = unquote(line.substring(0, colon).trim())
            val value = line.substring(colon + 1).trim()
            when {
                value.isEmpty() -> prefix = key
                value.startsWith("{") && value.endsWith("}") -> {
                    flattenFlowMap(value, "$key.", out)
                    prefix = null
                }
                else -> {
                    val fullKey = if (prefix != null && key in NESTED_KEYS) {
                        "$prefix.$key"
                    } else {
                        key
                    }
                    if (fullKey in out) {
                        throw IllegalArgumentException(
                            "Clash 条目字段重复：$fullKey",
                        )
                    }
                    out[fullKey] = unquote(stripYamlComment(value))
                    if (key in TOP_LEVEL_KEYS) prefix = null
                }
            }
        }
        return out
    }

    private fun flattenFlowMap(
        text: String,
        prefix: String,
        out: MutableMap<String, String>,
    ) {
        val inner = text.trim().removePrefix("{").removeSuffix("}")
        for (part in splitTopLevel(inner)) {
            val colon = part.indexOf(':')
            if (colon <= 0) continue
            val key = unquote(part.substring(0, colon).trim())
            val value = part.substring(colon + 1).trim()
            if (value.startsWith("{") && value.endsWith("}")) {
                flattenFlowMap(value, "$prefix$key.", out)
            } else {
                if (prefix + key in out) {
                    throw IllegalArgumentException(
                        "Clash 条目字段重复：${prefix + key}",
                    )
                }
                out[prefix + key] = unquote(value)
            }
        }
    }

    private fun splitTopLevel(text: String): List<String> {
        val parts = mutableListOf<String>()
        var depth = 0
        var quote: Char? = null
        var start = 0
        for (i in text.indices) {
            val c = text[i]
            when {
                quote != null -> if (c == quote) quote = null
                c == '"' || c == '\'' -> quote = c
                c == '{' -> depth++
                c == '}' -> depth--
                c == ',' && depth == 0 -> {
                    parts += text.substring(start, i)
                    start = i + 1
                }
            }
        }
        parts += text.substring(start)
        return parts.map { it.trim() }.filter { it.isNotEmpty() }
    }

    private fun stripYamlComment(value: String): String {
        if (value.startsWith("\"") || value.startsWith("'")) return value
        val i = value.indexOf(" #")
        return if (i >= 0) value.substring(0, i).trim() else value
    }

    private fun unquote(value: String): String {
        val v = value.trim()
        return when {
            v.length >= 2 && v.startsWith("\"") && v.endsWith("\"") ->
                v.substring(1, v.length - 1)
                    .replace("\\\"", "\"").replace("\\\\", "\\")
            v.length >= 2 && v.startsWith("'") && v.endsWith("'") ->
                v.substring(1, v.length - 1).replace("''", "'")
            else -> v
        }
    }

    private val NESTED_KEYS = setOf("public-key", "short-id")
    private val TOP_LEVEL_KEYS = setOf(
        "name", "type", "server", "port", "password", "uuid",
        "sni", "servername", "flow", "skip-cert-verify", "udp", "tls",
    )
}

/**
 * 按字节数限流读取 UTF-8 文本：先在 InputStream 层累计实际
 * 读取字节，超过 [maxBytes] 立即中止（多字节字符不按字符数
 * 放行），再整体按 UTF-8 解码。纯逻辑可单测。
 */
object GatewayLimitedUtf8Reader {
    fun read(input: InputStream, maxBytes: Int): String {
        val out = java.io.ByteArrayOutputStream()
        val buf = ByteArray(8192)
        var total = 0
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            total += n
            if (total > maxBytes) {
                throw IOException("订阅内容过大，已拒绝")
            }
            out.write(buf, 0, n)
        }
        return String(out.toByteArray(), Charsets.UTF_8)
    }
}

/**
 * 测速 TLS 握手计划（纯数据可单测，Store 侧转 SSLParameters）：
 * 非 IP 的 SNI 写入 serverNames；tlsVerify=true 时启用 HTTPS
 * 主机名验证（endpointIdentificationAlgorithm），证书链可信
 * 但主机名不匹配的端点会被 JSSE 拒绝；显式 skip-cert-verify
 * （tlsVerify=false）保持明确例外，不设主机名验证。
 */
data class GatewayTlsProbePlan(
    val sniHostName: String?,
    val endpointIdentificationAlgorithm: String?,
    /** SSLSocket peerHost：HTTPS 身份校验目标（非 TCP 连接目标）。 */
    val peerHost: String,
)

object GatewayTlsProbeParameters {
    /**
     * TCP 仍连接 server；TLS peerHost/HTTPS 身份校验采用验证
     * 主机（与发送 SNI 共用同一选择）：sni 为有效域名时取 sni
     * 并发送 SNIHostName；sni 为 IP 字面量（v4/v6 严格语法，
     * v6 方括号去除）时 peerHost 为该 IP 按 IP SAN 校验、不
     * 发送 SNI；sni 为空/非法时回退 server（域名则发送其
     * SNI，IP 则不发送）；server 亦非法时 peerHost 原样、不
     * 猜 SNI，握手自然失败（fail-closed）。JSSE 的 HTTPS
     * 主机名校验使用 peerHost 而非 serverNames，故
     * createSocket 必须传 peerHost，不能传 server。
     */
    fun plan(
        server: String,
        sni: String,
        tlsVerify: Boolean,
    ): GatewayTlsProbePlan {
        RustGatewaySubscription.tlsProbePlan(server, sni, tlsVerify)?.let { return it }
        val (peerHost, sniHostName) =
            validDomainOrNull(sni)?.let { it to it }
                ?: ipLiteralOrNull(sni)?.let { it to null }
                ?: validDomainOrNull(server)?.let { it to it }
                ?: ipLiteralOrNull(server)?.let { it to null }
                ?: (server.trim() to null)
        return GatewayTlsProbePlan(
            sniHostName = sniHostName,
            endpointIdentificationAlgorithm =
                if (tlsVerify) "HTTPS" else null,
            peerHost = peerHost,
        )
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
     * null，非法 SNI 由 [plan] 回退 server。v6 手写解析不
     * 触发 DNS：`::` 压缩至多一次，压缩时显式组数 <8、无
     * 压缩恰 8 组，每组 1..4 位 hex，末组可为内嵌 v4（严格
     * 四段、计 2 组）；`:::`、`2001:::1`、首尾单冒号、超组/
     * 超长组均非法。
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
}

// ---- 测速 ----

/** 单节点测速结果：latencyMs 为 null 表示不可达，error 只记类别。 */
data class GatewayNodeLatency(
    val entryId: String,
    val latencyMs: Long?,
    val error: String?,
    val measuredAtMs: Long,
)

fun interface GatewayLatencyProber {
    fun probe(entry: GatewayNodeEntry, timeoutMs: Int): GatewayNodeLatency
}

object GatewayLatency {
    /**
     * 有效测速：延迟须非负；同一节点重复结果视为歧义整条作废，
     * 不许后值覆盖先值把不可达翻成最快。未知节点结果忽略。
     */
    fun validById(
        results: List<GatewayNodeLatency>,
    ): Map<String, GatewayNodeLatency> {
        val grouped = results.groupBy { it.entryId }
        return grouped.entries.mapNotNull { (id, list) ->
            val only = list.singleOrNull() ?: return@mapNotNull null
            if ((only.latencyMs ?: -1L) < 0L) null else id to only
        }.toMap()
    }

    /** 可达按延迟升序在前，不可达垫后；同延迟按名称稳定排序。 */
    fun sort(
        entries: List<GatewayNodeEntry>,
        results: List<GatewayNodeLatency>,
    ): List<Pair<GatewayNodeEntry, GatewayNodeLatency?>> {
        val byId = validById(results)
        RustGatewaySubscription.selection(entries, results, emptyMap(), null, null, false)?.let { d ->
            val order = d.rankedIds.withIndex().associate { it.value to it.index }
            return entries.map { it to byId[it.id] }.sortedBy { order[it.first.id] ?: Int.MAX_VALUE }
        }
        return entries.map { it to byId[it.id] }.sortedWith(
            compareBy<Pair<GatewayNodeEntry, GatewayNodeLatency?>> {
                it.second?.latencyMs ?: Long.MAX_VALUE
            }.thenBy { it.first.name },
        )
    }

    /** 并发测速（上限 8 线程），单个失败不影响其余。 */
    fun measureAll(
        entries: List<GatewayNodeEntry>,
        prober: GatewayLatencyProber,
        timeoutMs: Int = 5_000,
        parallelism: Int = 8,
    ): List<GatewayNodeLatency> {
        if (entries.isEmpty()) return emptyList()
        val pool = Executors.newFixedThreadPool(
            parallelism.coerceIn(1, 8),
        ) { r -> Thread(r, "gateway-latency").apply { isDaemon = true } }
        return try {
            entries.map { entry ->
                pool.submit(Callable {
                    runCatching {
                        val result = prober.probe(entry, timeoutMs)
                        // prober 返回错节点/负延迟不得冒充本节点可达。
                        if (result.entryId != entry.id ||
                            (result.latencyMs ?: -1L) < 0L
                        ) {
                            GatewayNodeLatency(
                                entry.id, null, "测速结果无效",
                                System.currentTimeMillis(),
                            )
                        } else {
                            result
                        }
                    }.getOrElse {
                            GatewayNodeLatency(
                                entry.id, null, "测速异常", System.currentTimeMillis(),
                            )
                        }
                })
            }.map { it.get() }
        } finally {
            pool.shutdown()
        }
    }
}

// ---- 选择 / 故障切换 ----

enum class GatewaySwitchReason {
    MANUAL, AUTO_FASTEST, FAILOVER, MANUAL_RECOVERY,
}

data class GatewaySwitchRecord(
    val atMs: Long,
    val fromId: String?,
    val toId: String,
    val reason: GatewaySwitchReason,
)

/**
 * 节点选择状态机：手动优先（手动节点可达时不被更快节点抢走，
 * 不可达时故障切换、恢复后切回）；无手动时自动选最快，
 * 迟滞避免抖动切换。无可达节点时保持当前（上游 fail-closed，
 * 绝不直连兜底）。切换全程留记录（不含凭据）。
 */
class GatewayNodeSelector(
    entries: List<GatewayNodeEntry>,
    manualId: String? = null,
    currentId: String? = null,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    var entries: List<GatewayNodeEntry> = entries
        private set
    var manualId: String? = manualId?.takeIf { id -> entries.any { it.id == id } }
        private set
    var currentId: String? = currentId?.takeIf { id -> entries.any { it.id == id } }
        ?: this.manualId
        private set
    var lastError: String? = null
        private set
    private val log = mutableListOf<GatewaySwitchRecord>()
    val switchLog: List<GatewaySwitchRecord> get() = log.toList()
    private val diagnostics = mutableListOf<String>()
    private val failureCounts = mutableMapOf<String, Int>()
    /** Test/diagnostic snapshot of consecutive probe failures. */
    val healthFailureCounts: Map<String, Int> get() = failureCounts.toMap()
    private fun recordHealth(results: List<GatewayNodeLatency>) {
        // Only a single explicit result counts as probed: latency>=0
        // resets, latency==null is a real probe failure. Missing,
        // duplicate or negative results mean not probed/invalid and
        // must not increment (partial batches stay neutral).
        val probed = results.groupBy { it.entryId }
            .mapNotNull { (id, list) -> list.singleOrNull()?.let { id to it } }.toMap()
        entries.forEach { e ->
            val r = probed[e.id] ?: return@forEach
            when {
                r.latencyMs == null -> failureCounts[e.id] = (failureCounts[e.id] ?: 0) + 1
                r.latencyMs >= 0 -> failureCounts[e.id] = 0
            }
        }
    }

    /** 切换/拒绝诊断行（只带节点 id 与脱敏原因，不含凭据）。 */
    val diagnosticLog: List<String> get() = diagnostics.toList()

    private fun diagnose(line: String) {
        diagnostics += "${clock()} $line"
        while (diagnostics.size > 100) diagnostics.removeAt(0)
    }

    fun current(): GatewayNodeEntry? = entries.firstOrNull { it.id == currentId }

    /** 订阅更新后换节点集：手动/当前不在新集里则清掉对应偏好。 */
    fun replaceEntries(newEntries: List<GatewayNodeEntry>) {
        entries = newEntries
        if (manualId != null && newEntries.none { it.id == manualId }) manualId = null
        if (currentId != null && newEntries.none { it.id == currentId }) {
            currentId = manualId
        }
    }

    fun selectManual(id: String): Boolean {
        if (entries.none { it.id == id }) {
            lastError = "手动选择的节点不存在"
            return false
        }
        manualId = id
        switchTo(id, GatewaySwitchReason.MANUAL)
        lastError = null
        return true
    }

    fun clearManual() {
        manualId = null
    }

    /** 喂一轮测速结果，返回当前节点（可能不变）。 */
    fun applyLatencies(results: List<GatewayNodeLatency>): GatewayNodeEntry? {
        recordHealth(results)
        RustGatewaySubscription.selection(entries, results, failureCounts, manualId, currentId, false)?.let { d ->
            if (d.allUnreachable) {
                lastError = "全部节点不可达，保持当前节点（fail-closed，不直连）"
                return current()
            }
            lastError = null
            val target = d.selectedId
            if (target != null && target != currentId) {
                switchTo(target, when (d.reason) {
                    "FAILOVER" -> GatewaySwitchReason.FAILOVER
                    "MANUAL_RECOVERY" -> GatewaySwitchReason.MANUAL_RECOVERY
                    "MANUAL" -> GatewaySwitchReason.MANUAL
                    else -> GatewaySwitchReason.AUTO_FASTEST
                })
            }
            return current()
        }
        val byId = GatewayLatency.validById(results)
        fun reachable(id: String?): Long? =
            id?.takeIf { (failureCounts[it] ?: 0) < 3 }?.let { byId[it]?.latencyMs }
        val fastest = entries
            .mapNotNull { e -> reachable(e.id)?.let { e to it } }
            .minByOrNull { it.second }
        if (fastest == null) {
            lastError = "全部节点不可达，保持当前节点（fail-closed，不直连）"
            return current()
        }
        lastError = null
        val manual = manualId
        if (manual != null) {
            if (reachable(manual) != null) {
                if (currentId != manual) {
                    switchTo(manual, GatewaySwitchReason.MANUAL_RECOVERY)
                }
                return current()
            }
            // 手动节点不可达：故障切换到最快可达，保留手动偏好待恢复。
            if (currentId != fastest.first.id) {
                switchTo(fastest.first.id, GatewaySwitchReason.FAILOVER)
            }
            return current()
        }
        val currentLatency = reachable(currentId)
        when {
            currentId == null || currentLatency == null ->
                switchTo(
                    fastest.first.id,
                    if (currentId == null) GatewaySwitchReason.AUTO_FASTEST
                    else GatewaySwitchReason.FAILOVER,
                )
            fastest.first.id != currentId &&
                fastest.second < currentLatency - hysteresisMs(currentLatency) ->
                switchTo(fastest.first.id, GatewaySwitchReason.AUTO_FASTEST)
        }
        return current()
    }

    /** 当前节点被上游判定故障时，立刻切到其余最快可达节点。 */
    fun onCurrentFailure(results: List<GatewayNodeLatency>): GatewayNodeEntry? =
        failover(results, "当前节点故障")

    /**
     * 已建立隧道/上游连接中断（代理 relay 异常结束，非正常 EOF）时
     * 触发 failover：切到其余最快可达节点，手动偏好保留待恢复
     * （手动优先规则不变）；全部失败时保持当前并拒绝直连兜底
     * （fail-closed）。中断、切换与拒绝都进诊断记录。
     */
    fun onTunnelInterrupted(
        results: List<GatewayNodeLatency>,
        detail: String = "隧道中断",
    ): GatewayNodeEntry? {
        diagnose("隧道中断触发 failover：当前=${currentId ?: "-"} 原因=$detail")
        return failover(results, detail)
    }

    private fun failover(
        results: List<GatewayNodeLatency>,
        detail: String,
    ): GatewayNodeEntry? {
        recordHealth(results)
        RustGatewaySubscription.selection(entries, results, failureCounts, manualId, currentId, true)?.let { d ->
            val failedId = currentId
            if (d.allUnreachable || d.selectedId == null || d.selectedId == failedId) {
                lastError = "当前节点故障且无可达备选，保持当前（fail-closed，不直连）"
                diagnose("failover 拒绝：${failedId ?: "-"} 无可达备选，保持当前 fail-closed 不直连（$detail）")
                return current()
            }
            lastError = null
            switchTo(d.selectedId!!, GatewaySwitchReason.FAILOVER)
            diagnose("failover 切换：${failedId ?: "-"} -> ${d.selectedId}（$detail；手动偏好=${manualId ?: "-"} 保留）")
            return current()
        }
        val failed = currentId
        val next = entries
            .filter { it.id != failed }
            .mapNotNull { e ->
                GatewayLatency.validById(results)[e.id]
                    ?.latencyMs?.let { e to it }
            }
            .minByOrNull { it.second }
        if (next == null) {
            lastError = "当前节点故障且无可达备选，保持当前（fail-closed，不直连）"
            diagnose(
                "failover 拒绝：${failed ?: "-"} 无可达备选，" +
                    "保持当前 fail-closed 不直连（$detail）",
            )
            return current()
        }
        lastError = null
        switchTo(next.first.id, GatewaySwitchReason.FAILOVER)
        diagnose(
            "failover 切换：${failed ?: "-"} -> ${next.first.id}" +
                "（$detail；手动偏好=${manualId ?: "-"} 保留）",
        )
        return current()
    }

    private fun hysteresisMs(currentLatency: Long): Long =
        maxOf(30L, currentLatency / 5)

    /** 运行时刷新节点集时同步手动/当前偏好（仍在集内才保留）。 */
    fun syncPreferences(manual: String?, current: String?) {
        manualId = manual?.takeIf { id -> entries.any { it.id == id } }
        currentId = current?.takeIf { id -> entries.any { it.id == id } }
            ?: manualId ?: currentId?.takeIf { id -> entries.any { it.id == id } }
    }

    private fun switchTo(id: String, reason: GatewaySwitchReason) {
        if (currentId == id) return
        log += GatewaySwitchRecord(clock(), currentId, id, reason)
        while (log.size > 100) log.removeAt(0)
        currentId = id
    }
}


/**
 * 生产运行时 failover 协调器：把代理 onNodeFailure 事件接通到
 * [GatewayNodeSelector]。故障时测速其余节点、强制故障节点不可达，
 * 切换成功经 [onApplyNode] 持久化并重启内核/更新上游；全部失败
 * 保持当前 fail-closed，绝不 DIRECT。手动偏好由 selector 保留。
 * 并发/排队重复故障：同一故障节点只处理一次，切换后到达的过期
 * 事件（failedId != 当前）直接忽略，避免误切新节点。
 */
class GatewayNodeFailoverCoordinator(
    entries: List<GatewayNodeEntry>,
    manualId: String? = null,
    currentId: String? = null,
    private val prober: GatewayLatencyProber,
    private val onApplyNode: (GatewayNodeEntry, String?, String?) -> Unit = { _, _, _ -> },
    private val onEvent: (String) -> Unit = {},
    clock: () -> Long = System::currentTimeMillis,
) {
    val selector = GatewayNodeSelector(entries, manualId, currentId, clock)
    @Volatile private var lastLatencies: List<GatewayNodeLatency> = emptyList()

    /** 最近一轮有效测速（展示读回；无凭据）。 */
    fun latencies(): List<GatewayNodeLatency> = lastLatencies
    // 串行化故障处理与状态读取：切换与 onApplyNode 应用在同一临界区
    // 内完成，外部读到新 currentId 时应用回调必已完成，不出现
    // current 已切但持久化/重启尚未应用的中间态。重入锁允许
    // onApplyNode 回调内读 currentId/manualId。
    private val lock = java.util.concurrent.locks.ReentrantLock()

    fun current(): GatewayNodeEntry? =
        lock.let { it.lock(); try { selector.current() } finally { it.unlock() } }
    fun currentId(): String? =
        lock.let { it.lock(); try { selector.currentId } finally { it.unlock() } }
    fun manualId(): String? =
        lock.let { it.lock(); try { selector.manualId } finally { it.unlock() } }

    fun refresh(
        entries: List<GatewayNodeEntry>,
        manualId: String?,
        currentId: String?,
    ) {
        lock.lock()
        try {
        // 完整 Entry 内容比较（id/name/config 全字段）：订阅仅轮换
        // password/UUID/REALITY/flow/tlsVerify 等凭据配置、id 不变时
        // 也必须更新 selector，否则运行时继续用旧配置。replaceEntries
        // 保留仍在新集内的 manualId/currentId 偏好。
        if (entries != selector.entries) {
            selector.replaceEntries(entries)
        }
        // 协调器已切换但持久化尚未回读时，不用旧 current 覆盖新 current：
        // 仅当传入 current 与手动偏好一致或协调器无当前时同步。
        if (selector.currentId == null || currentId == selector.currentId) {
            selector.syncPreferences(manualId, currentId)
        } else if (manualId != selector.manualId) {
            selector.syncPreferences(manualId, selector.currentId)
        }
        } finally { lock.unlock() }
    }

    /**
     * 处理一次 NODE 隧道/上游故障。[failedId] 为故障发生时捕获的
     * 当前节点 id；与当前不一致视为过期重复事件，忽略。
     * 返回处理后的当前节点（未切换时为原当前）。
     */
    fun handleNodeFailure(reason: String, failedId: String? = null): GatewayNodeEntry? {
        lock.lock()
        try {
        val before = selector.currentId
        val failed = failedId ?: before
        if (failed != null && before != null && failed != before) {
            onEvent("failover 忽略过期故障事件 failed=$failed current=$before")
            return selector.current()
        }
            if (selector.currentId != before) return selector.current()
            val others = selector.entries.filter { it.id != before }
            val measured = if (others.isEmpty()) emptyList()
                else GatewayLatency.measureAll(others, prober)
            val results = measured + listOfNotNull(
                before?.let {
                    GatewayNodeLatency(it, null, "隧道中断", System.currentTimeMillis())
                },
            )
            lastLatencies = GatewayLatency.validById(results).values.toList()
            val next = selector.onTunnelInterrupted(results, detail = reason.take(160))
            selector.diagnosticLog.takeLast(2).forEach { onEvent(it) }
            if (next != null && next.id != before) {
                onApplyNode(next, selector.manualId, selector.currentId)
                onEvent(
                    "failover 已应用新节点 ${before ?: "-"} -> ${next.id}" +
                        "（手动偏好=${selector.manualId ?: "-"} 保留，后续连接走新节点）",
                )
            } else {
                onEvent("failover 无可达备选，保持当前 fail-closed 不直连")
            }
            return selector.current()
        } finally {
            lock.unlock()
        }
    }

    /**
     * 主动测速全部订阅节点并按手动优先/自动最快/故障切换裁定；
     * 切换成功经 onApplyNode 应用。全部不可达保持当前 fail-closed。
     * 同步阻塞，调用方须在后台线程执行。
     */
    fun speedTestAndSelect(): List<GatewayNodeLatency> {
        lock.lock()
        try {
            val before = selector.currentId
            val measured = GatewayLatency.measureAll(selector.entries, prober)
            val valid = GatewayLatency.validById(measured).values.toList()
            lastLatencies = valid
            val next = selector.applyLatencies(measured)
            if (next != null && next.id != before) {
                onApplyNode(next, selector.manualId, selector.currentId)
                onEvent(
                    "测速选节点 ${before ?: "-"} -> ${next.id}" +
                        "（手动偏好=${selector.manualId ?: "-"}）",
                )
            } else if (valid.isEmpty() && selector.entries.isNotEmpty()) {
                onEvent("测速全部不可达，保持当前 fail-closed 不直连")
            }
            return valid
        } finally {
            lock.unlock()
        }
    }
}

// ---- 订阅状态 / 自动更新 ----

/**
 * 订阅状态。url 含订阅 token，只许经加密存储落盘，
 * toString 脱敏、绝不进日志/频道。
 */
data class GatewaySubscriptionState(
    val url: String,
    val nodes: List<GatewayNodeEntry> = emptyList(),
    val intervalHours: Int = 24,
    val updatedAtMs: Long = 0,
    val lastError: String? = null,
    val manualId: String? = null,
    val currentId: String? = null,
) {
    override fun toString(): String =
        "GatewaySubscriptionState(url=<redacted>, nodes=${nodes.size}, " +
            "intervalHours=$intervalHours, updatedAtMs=$updatedAtMs, " +
            "lastError=$lastError)"

    fun intervalValid(): Boolean = intervalHours == 0 || intervalHours in 1..720
}

object GatewaySubscriptionCodec {
    /** 编码为 JSON（调用方必须加密后落盘，内含订阅 URL 与节点凭据）。 */
    fun encode(state: GatewaySubscriptionState): String {
        val nodes = JSONArray()
        for (entry in state.nodes) {
            nodes.put(
                JSONObject()
                    .put("id", entry.id)
                    .put("name", entry.name)
                    .put("config", JSONObject(entry.config.toJson())),
            )
        }
        return JSONObject()
            .put("url", state.url)
            .put("intervalHours", state.intervalHours)
            .put("updatedAtMs", state.updatedAtMs)
            .put("lastError", state.lastError ?: JSONObject.NULL)
            .put("manualId", state.manualId ?: JSONObject.NULL)
            .put("currentId", state.currentId ?: JSONObject.NULL)
            .put("nodes", nodes)
            .toString()
    }

    /** 解码；损坏/节点校验不过一律 null（fail-closed，不猜）。 */
    fun decode(text: String): GatewaySubscriptionState? = runCatching {
        val o = JSONObject(text)
        val nodesJson = o.optJSONArray("nodes") ?: JSONArray()
        val nodes = mutableListOf<GatewayNodeEntry>()
        for (i in 0 until nodesJson.length()) {
            val item = nodesJson.getJSONObject(i)
            val config = GatewayNodeConfig.fromJson(
                item.getJSONObject("config").toString(),
            ) ?: return null
            if (config.validate() != null) return null
            val base = GatewayNodeEntry.of(item.optString("name", ""), config)
            // id 随状态持久化（加密落盘）：消歧后缀跨重启稳定；
            // 旧状态无 id 时用基础 id，再统一消歧防碰撞。
            val storedId = item.optString("id", "").ifBlank { null }
            nodes += if (storedId == null) base else base.copy(id = storedId)
        }
        GatewaySubscriptionState(
            url = o.getString("url"),
            nodes = GatewayNodeEntry.disambiguate(nodes),
            intervalHours = o.optInt("intervalHours", 24),
            updatedAtMs = o.optLong("updatedAtMs", 0),
            lastError = o.optNullableString("lastError"),
            manualId = o.optNullableString("manualId"),
            currentId = o.optNullableString("currentId"),
        )
    }.getOrNull()
}

private fun JSONObject.optNullableString(key: String): String? =
    if (isNull(key)) null else optString(key, "").ifEmpty { null }

class GatewaySubscriptionUpdater(
    private val fetcher: (String) -> String,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    sealed interface Result {
        data class Updated(
            val state: GatewaySubscriptionState,
            val parseErrors: List<GatewayParseError>,
        ) : Result

        /** 更新失败：旧节点与 updatedAt 原样保留，只记错误供 UI 显示。 */
        data class Failed(val state: GatewaySubscriptionState) : Result
    }

    fun isDue(state: GatewaySubscriptionState, nowMs: Long = clock()): Boolean {
        if (!state.intervalValid() || state.intervalHours == 0) return false
        if (state.updatedAtMs <= 0) return true
        val intervalMs = state.intervalHours * 3_600_000L
        return nowMs - state.updatedAtMs >= intervalMs
    }

    fun update(state: GatewaySubscriptionState): Result {
        val body = try {
            fetcher(state.url)
        } catch (e: Exception) {
            return Result.Failed(
                state.copy(lastError = sanitize(e, state.url)),
            )
        }
        val parsed = GatewaySubscriptionParser.parse(body)
        if (parsed.nodes.isEmpty()) {
            val reason = parsed.errors.firstOrNull()?.reason ?: "订阅无可用节点"
            return Result.Failed(
                state.copy(lastError = "订阅更新失败，保留旧节点：$reason"),
            )
        }
        // 跨更新稳定 id：新节点与旧节点完整 config 相同则复用
        // 旧 id（订阅重排/改名不换 id，手动/当前偏好不混淆同
        // 端点不同凭据节点）；其余保留解析 id，冲突再消歧。
        val oldIdsByConfig = state.nodes.groupBy({ it.config }, { it.id })
            .mapValues { ArrayDeque(it.value) }
        val reconciled = GatewayNodeEntry.disambiguate(
            parsed.nodes.map { entry ->
                val reused = oldIdsByConfig[entry.config]
                    ?.removeFirstOrNull()
                if (reused == null) entry else entry.copy(id = reused)
            },
        )
        val ids = reconciled.map { it.id }.toSet()
        return Result.Updated(
            state.copy(
                nodes = reconciled,
                updatedAtMs = clock(),
                lastError = null,
                manualId = state.manualId?.takeIf { it in ids },
                currentId = state.currentId?.takeIf { it in ids },
            ),
            parsed.errors,
        )
    }

    /** 错误信息脱敏：绝不带订阅 URL/token。 */
    private fun sanitize(e: Exception, url: String): String {
        val raw = e.message?.takeIf { it.isNotBlank() }
            ?: e.javaClass.simpleName
        val cleaned = if (url.isNotEmpty()) raw.replace(url, "<redacted>") else raw
        return "订阅更新失败，保留旧节点：${cleaned.take(200)}"
    }
}

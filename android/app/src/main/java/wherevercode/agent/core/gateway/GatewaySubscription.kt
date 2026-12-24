package wherevercode.agent.core.gateway

import java.io.ByteArrayOutputStream
import java.util.Base64
import java.util.Locale

/**
 * 网关订阅解析（纯逻辑，不依赖 Android）。
 *
 * 支持三种输入：
 * 1. base64 订阅全文（标准 / urlsafe，缺 padding 容错），解码后逐行链接；
 * 2. 原文链接列表：anytls:// 与 vless://（仅 reality）；
 * 3. Clash YAML 的 proxies 段（手写轻量解析，只取标量字段，不引第三方库）。
 *
 * 解析失败逐条记入 errors（脱敏：不回显密码 / uuid / public-key 原文），
 * 不整批丢弃；重名、或同 server:port+type 的节点去重，保留首个。
 */
data class GatewaySubscriptionNode(
    val name: String,
    val config: GatewayNodeConfig,
)

data class GatewaySubscriptionParseResult(
    val nodes: List<GatewaySubscriptionNode>,
    val errors: List<String>,
)

object GatewaySubscriptionParser {

    fun parse(text: String): GatewaySubscriptionParseResult {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) {
            return GatewaySubscriptionParseResult(emptyList(), listOf("订阅内容为空"))
        }
        if (isClashYaml(trimmed)) return parseClash(trimmed)

        val lines = contentLines(trimmed)
        if (lines.any { it.contains("://") }) return parseLinkLines(lines)

        val decoded = decodeBase64(trimmed)
            ?: return GatewaySubscriptionParseResult(
                emptyList(),
                listOf("无法识别订阅格式：既不是节点链接列表、Clash YAML，也不是有效的 base64 订阅"),
            )
        val decodedTrimmed = decoded.trim()
        if (decodedTrimmed.isEmpty()) {
            return GatewaySubscriptionParseResult(emptyList(), listOf("base64 订阅解码后内容为空"))
        }
        if (isClashYaml(decodedTrimmed)) return parseClash(decodedTrimmed)
        val decodedLines = contentLines(decodedTrimmed)
        if (decodedLines.any { it.contains("://") }) return parseLinkLines(decodedLines)
        return GatewaySubscriptionParseResult(
            emptyList(),
            listOf("base64 订阅解码后不是节点链接列表或 Clash YAML"),
        )
    }

    /** 从节点名识别地区，返回中文地区名；识别不了返回「其他」。 */
    fun regionOf(name: String): String {
        val trimmed = name.trim()
        if (trimmed.isEmpty()) return REGION_OTHER

        for ((flag, region) in FLAG_REGIONS) {
            if (trimmed.contains(flag)) return region
        }
        val lower = trimmed.lowercase(Locale.ROOT)
        for (rule in REGION_RULES) {
            if (rule.keywords.any { lower.contains(it) }) return rule.region
        }
        for (rule in REGION_RULES) {
            if (rule.codes.any { codeMatches(trimmed, it) }) return rule.region
        }
        return REGION_OTHER
    }

    // ---------------------------------------------------------------- 链接列表

    private fun contentLines(text: String): List<String> =
        text.lines().map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("#") }

    private fun parseLinkLines(lines: List<String>): GatewaySubscriptionParseResult {
        val collector = Collector()
        lines.forEachIndexed { index, line ->
            try {
                collector.add(parseLink(line, index + 1))
            } catch (e: NodeParseException) {
                collector.errors += e.message ?: "第${index + 1}行：解析失败，已跳过"
            }
        }
        return collector.result()
    }

    private fun parseLink(line: String, lineNo: Int): GatewaySubscriptionNode {
        val schemeEnd = line.indexOf("://")
        if (schemeEnd <= 0) {
            throw NodeParseException("第${lineNo}行：无法识别的节点链接（缺少协议），已跳过")
        }
        val scheme = line.substring(0, schemeEnd).lowercase(Locale.ROOT)
        if (scheme != "anytls" && scheme != "vless") {
            val shown = if (scheme.matches(Regex("[a-z0-9+.-]+"))) scheme else "未知"
            throw NodeParseException("第${lineNo}行：不支持的协议 $shown，已跳过")
        }

        val rest = line.substring(schemeEnd + 3)
        val fragmentStart = rest.indexOf('#')
        val main = if (fragmentStart >= 0) rest.substring(0, fragmentStart) else rest
        val rawName = if (fragmentStart >= 0) rest.substring(fragmentStart + 1) else ""

        val queryStart = main.indexOf('?')
        val authority = if (queryStart >= 0) main.substring(0, queryStart) else main
        val query = parseQuery(if (queryStart >= 0) main.substring(queryStart + 1) else "")

        val at = authority.lastIndexOf('@')
        if (at < 0) {
            throw NodeParseException("第${lineNo}行：$scheme 链接缺少凭据部分，已跳过")
        }
        val userInfo = percentDecode(authority.substring(0, at))
        val hostPort = authority.substring(at + 1).substringBefore('/')
        val (server, port) = parseHostPort(hostPort, lineNo)
        val name = percentDecode(rawName).trim().ifEmpty { "$server:$port" }
        val tlsVerify = !insecureRequested(query)

        val config = when (scheme) {
            "anytls" -> {
                if (userInfo.isBlank()) {
                    throw NodeParseException("第${lineNo}行：anytls 链接缺少 password，已跳过")
                }
                GatewayNodeConfig(
                    server = server,
                    port = port,
                    sni = firstNonBlank(query["sni"], query["servername"]) ?: server,
                    type = GatewayNodeType.ANYTLS,
                    password = userInfo,
                    tlsVerify = tlsVerify,
                )
            }
            else -> { // vless，只接受 reality
                val security = query["security"]?.lowercase(Locale.ROOT)
                if (security != "reality") {
                    throw NodeParseException("第${lineNo}行：vless 非 reality 节点，已跳过")
                }
                if (userInfo.isBlank()) {
                    throw NodeParseException("第${lineNo}行：vless 链接缺少 uuid，已跳过")
                }
                val publicKey = firstNonBlank(query["pbk"], query["public-key"], query["publickey"])
                    ?: throw NodeParseException("第${lineNo}行：vless reality 链接缺少 pbk，已跳过")
                GatewayNodeConfig(
                    server = server,
                    port = port,
                    uuid = userInfo,
                    realityPublicKey = publicKey,
                    shortId = firstNonBlank(query["sid"], query["short-id"], query["shortid"]) ?: "",
                    sni = firstNonBlank(query["sni"], query["servername"]) ?: server,
                    flow = firstNonBlank(query["flow"]) ?: DEFAULT_FLOW,
                    type = GatewayNodeType.VLESS_REALITY,
                    tlsVerify = tlsVerify,
                )
            }
        }
        validateOrThrow(config, "第${lineNo}行")
        return GatewaySubscriptionNode(name, config)
    }

    private fun parseHostPort(hostPort: String, lineNo: Int): Pair<String, Int> {
        val server: String
        val portText: String
        if (hostPort.startsWith("[")) {
            val close = hostPort.indexOf(']')
            if (close < 0) throw NodeParseException("第${lineNo}行：服务器地址格式无效，已跳过")
            server = hostPort.substring(1, close)
            val remainder = hostPort.substring(close + 1)
            if (!remainder.startsWith(":")) {
                throw NodeParseException("第${lineNo}行：链接缺少端口，已跳过")
            }
            portText = remainder.substring(1)
        } else {
            val colon = hostPort.lastIndexOf(':')
            if (colon < 0) throw NodeParseException("第${lineNo}行：链接缺少端口，已跳过")
            server = percentDecode(hostPort.substring(0, colon))
            portText = hostPort.substring(colon + 1)
        }
        if (server.isBlank() || server.any { it.isWhitespace() }) {
            throw NodeParseException("第${lineNo}行：服务器地址无效，已跳过")
        }
        val port = portText.trim().toIntOrNull()
            ?: throw NodeParseException("第${lineNo}行：端口无效，已跳过")
        if (port !in 1..65535) {
            throw NodeParseException("第${lineNo}行：端口超出范围，已跳过")
        }
        return server to port
    }

    private fun parseQuery(queryText: String): Map<String, String> {
        if (queryText.isBlank()) return emptyMap()
        val result = LinkedHashMap<String, String>()
        for (part in queryText.split('&')) {
            if (part.isEmpty()) continue
            val eq = part.indexOf('=')
            val key = (if (eq >= 0) part.substring(0, eq) else part)
                .trim().lowercase(Locale.ROOT)
            val value = if (eq >= 0) percentDecode(part.substring(eq + 1)) else ""
            if (key.isNotEmpty()) result[key] = value
        }
        return result
    }

    private fun insecureRequested(values: Map<String, String>): Boolean {
        val keys = listOf(
            "insecure", "allowinsecure", "allow-insecure",
            "skip-cert-verify", "skip_cert_verify", "skipcertverify",
        )
        return keys.any { isTruthy(values[it]) }
    }

    // ---------------------------------------------------------------- Clash YAML

    private val proxiesLineRegex = Regex("""^(\s*)proxies\s*:\s*(.*)$""")

    private fun isClashYaml(text: String): Boolean =
        text.lines().any { proxiesLineRegex.matches(it) }

    private fun parseClash(text: String): GatewaySubscriptionParseResult {
        val lines = text.lines()
        val proxiesIndex = lines.indexOfFirst { proxiesLineRegex.matches(it) }
        if (proxiesIndex < 0) {
            return GatewaySubscriptionParseResult(emptyList(), listOf("Clash YAML 缺少 proxies 段"))
        }
        val match = proxiesLineRegex.matchEntire(lines[proxiesIndex])
        val proxiesIndent = indentOf(match?.groupValues?.getOrNull(1) ?: "")
        val inlineValue = match?.groupValues?.getOrNull(2)?.trim().orEmpty()

        val items: List<Map<String, String>> = when {
            inlineValue == "[]" -> emptyList()
            inlineValue.startsWith("[") -> parseFlowList(inlineValue)
            else -> parseClashBlockItems(lines, proxiesIndex + 1, proxiesIndent)
        }

        val collector = Collector()
        if (items.isEmpty()) {
            collector.errors += "Clash proxies 段为空或无法解析"
        }
        items.forEachIndexed { index, fields ->
            try {
                collector.add(clashNode(fields, index + 1))
            } catch (e: NodeParseException) {
                collector.errors += e.message ?: "Clash 第${index + 1}个节点：解析失败，已跳过"
            }
        }
        return collector.result()
    }

    /**
     * 只解析 proxies 列表项的标量字段。嵌套段只认 reality-opts 的子字段，
     * 其余嵌套段（如 ws-opts）整段忽略，不污染顶层字段。
     */
    private fun parseClashBlockItems(
        lines: List<String>,
        startIndex: Int,
        proxiesIndent: Int,
    ): List<Map<String, String>> {
        val items = mutableListOf<LinkedHashMap<String, String>>()
        var current: LinkedHashMap<String, String>? = null
        var itemIndent: Int? = null
        var fieldIndent: Int? = null
        var nestedKey: String? = null
        var nestedIndent = 0

        fun putField(fields: LinkedHashMap<String, String>, content: String, indent: Int) {
            val colon = content.indexOf(':')
            if (colon <= 0) return
            val key = content.substring(0, colon).trim().lowercase(Locale.ROOT)
            if (!key.matches(Regex("[a-z0-9_-]+"))) return
            val value = content.substring(colon + 1).trim()
            when {
                value.isEmpty() -> {
                    nestedKey = key
                    nestedIndent = indent
                }
                value.startsWith("{") -> {
                    nestedKey = null
                    for ((subKey, subValue) in parseFlowMap(value)) {
                        fields["$key.$subKey"] = subValue
                    }
                }
                else -> {
                    nestedKey = null
                    fields[key] = parseScalar(value)
                }
            }
        }

        for (i in startIndex until lines.size) {
            val raw = lines[i]
            val content = raw.trim()
            if (content.isEmpty() || content.startsWith("#")) continue
            val indent = indentOf(raw)
            val isDash = content == "-" || content.startsWith("- ")

            val knownItemIndent = itemIndent
            if (isDash && (knownItemIndent == null || indent <= knownItemIndent)) {
                if (knownItemIndent == null && indent < proxiesIndent) break
                itemIndent = indent
                val fields = LinkedHashMap<String, String>()
                items += fields
                current = fields
                nestedKey = null
                val remainder = content.removePrefix("-").trim()
                if (remainder.isNotEmpty()) {
                    if (remainder.startsWith("{")) {
                        fields.putAll(parseFlowMap(remainder))
                    } else {
                        putField(fields, remainder, indent + 2)
                    }
                }
                continue
            }

            val fields = current ?: continue
            if (!isDash && indent <= proxiesIndent &&
                indent < (fieldIndent ?: (itemIndent ?: 0) + 1)
            ) {
                break // proxies 段结束（下一顶层键，如 proxy-groups:）
            }
            if (!isDash && nestedKey == null) {
                val knownFieldIndent = fieldIndent
                if (knownFieldIndent == null || indent < knownFieldIndent) {
                    fieldIndent = indent
                }
            }
            if (isDash) continue // 嵌套列表（如 alpn），忽略

            val activeNested = nestedKey
            if (activeNested != null && indent > nestedIndent) {
                val colon = content.indexOf(':')
                if (colon > 0) {
                    val subKey = content.substring(0, colon).trim().lowercase(Locale.ROOT)
                    val subValue = content.substring(colon + 1).trim()
                    if (activeNested == "reality-opts" && subValue.isNotEmpty() &&
                        !subValue.startsWith("{") && !subValue.startsWith("[")
                    ) {
                        fields["reality-opts.$subKey"] = parseScalar(subValue)
                    }
                }
                continue
            }
            nestedKey = null
            putField(fields, content, indent)
        }
        return items
    }

    private fun clashNode(fields: Map<String, String>, index: Int): GatewaySubscriptionNode {
        val prefix = "Clash 第${index}个节点"
        val typeRaw = fields["type"]?.trim()?.lowercase(Locale.ROOT)
            ?: throw NodeParseException("$prefix：缺少 type，已跳过")
        if (typeRaw != "anytls" && typeRaw != "vless") {
            val shown = if (typeRaw.matches(Regex("[a-z0-9+.-]+"))) typeRaw else "未知"
            val label = fields["name"]?.trim()?.takeIf { it.isNotEmpty() }
            val who = if (label != null) "「$label」" else ""
            throw NodeParseException("$prefix$who：不支持的类型 $shown，已跳过")
        }
        val server = fields["server"]?.trim().orEmpty()
        if (server.isBlank() || server.any { it.isWhitespace() }) {
            throw NodeParseException("$prefix：缺少或无效的 server，已跳过")
        }
        val port = fields["port"]?.trim()?.toIntOrNull()
            ?: throw NodeParseException("$prefix：缺少或无效的 port，已跳过")
        if (port !in 1..65535) {
            throw NodeParseException("$prefix：port 超出范围，已跳过")
        }
        val name = fields["name"]?.trim()?.ifEmpty { null } ?: "$server:$port"
        val sni = firstNonBlank(fields["sni"], fields["servername"]) ?: server
        val skipVerify = isTruthy(fields["skip-cert-verify"]) ||
            isTruthy(fields["insecure"]) || isTruthy(fields["allow-insecure"])

        val config = when (typeRaw) {
            "anytls" -> {
                val secret = fields["password"].orEmpty()
                if (secret.isBlank()) {
                    throw NodeParseException("$prefix「$name」：anytls 缺少 password，已跳过")
                }
                GatewayNodeConfig(
                    server = server,
                    port = port,
                    sni = sni,
                    type = GatewayNodeType.ANYTLS,
                    password = secret,
                    tlsVerify = !skipVerify,
                )
            }
            else -> { // vless，只接受带 reality-opts 的节点
                val uuid = fields["uuid"]?.trim().orEmpty()
                if (uuid.isBlank()) {
                    throw NodeParseException("$prefix「$name」：vless 缺少 uuid，已跳过")
                }
                val publicKey = firstNonBlank(
                    fields["reality-opts.public-key"],
                    fields["public-key"],
                    fields["pbk"],
                ) ?: throw NodeParseException(
                    "$prefix「$name」：vless 缺少 reality-opts.public-key，非 reality 节点已跳过",
                )
                GatewayNodeConfig(
                    server = server,
                    port = port,
                    uuid = uuid,
                    realityPublicKey = publicKey,
                    shortId = firstNonBlank(
                        fields["reality-opts.short-id"],
                        fields["short-id"],
                        fields["sid"],
                    ) ?: "",
                    sni = sni,
                    flow = firstNonBlank(fields["flow"]) ?: DEFAULT_FLOW,
                    type = GatewayNodeType.VLESS_REALITY,
                    tlsVerify = !skipVerify,
                )
            }
        }
        validateOrThrow(config, "$prefix「$name」")
        return GatewaySubscriptionNode(name, config)
    }

    /** 解析 {name: x, type: anytls, ...} 形式的 flow map，值只取标量。 */
    private fun parseFlowMap(text: String): Map<String, String> {
        val inner = text.trim().removePrefix("{").removeSuffix("}").trim()
        if (inner.isEmpty()) return emptyMap()
        val result = LinkedHashMap<String, String>()
        for (part in splitTopLevel(inner, ',')) {
            val colon = indexOfTopLevelColon(part)
            if (colon <= 0) continue
            val key = parseScalar(part.substring(0, colon).trim()).lowercase(Locale.ROOT)
            val value = part.substring(colon + 1).trim()
            when {
                value.startsWith("{") -> {
                    for ((subKey, subValue) in parseFlowMap(value)) {
                        result["$key.$subKey"] = subValue
                    }
                }
                value.startsWith("[") -> Unit // 列表值忽略
                else -> result[key] = parseScalar(value)
            }
        }
        return result
    }

    /** 解析 proxies: [{...}, {...}] 形式的单行 flow 列表。 */
    private fun parseFlowList(text: String): List<Map<String, String>> {
        val items = mutableListOf<Map<String, String>>()
        var depth = 0
        var start = -1
        var quote: Char? = null
        for (i in text.indices) {
            val c = text[i]
            when {
                quote != null -> if (c == quote) quote = null
                c == '"' || c == '\'' -> quote = c
                c == '{' -> {
                    if (depth == 0) start = i
                    depth++
                }
                c == '}' -> {
                    depth--
                    if (depth == 0 && start >= 0) {
                        items += parseFlowMap(text.substring(start, i + 1))
                        start = -1
                    }
                }
            }
        }
        return items
    }

    private fun splitTopLevel(text: String, delimiter: Char): List<String> {
        val parts = mutableListOf<String>()
        var depth = 0
        var quote: Char? = null
        var start = 0
        for (i in text.indices) {
            val c = text[i]
            when {
                quote != null -> if (c == quote) quote = null
                c == '"' || c == '\'' -> quote = c
                c == '{' || c == '[' -> depth++
                c == '}' || c == ']' -> depth--
                c == delimiter && depth == 0 -> {
                    parts += text.substring(start, i)
                    start = i + 1
                }
            }
        }
        parts += text.substring(start)
        return parts
    }

    private fun indexOfTopLevelColon(text: String): Int {
        var depth = 0
        var quote: Char? = null
        for (i in text.indices) {
            val c = text[i]
            when {
                quote != null -> if (c == quote) quote = null
                c == '"' || c == '\'' -> quote = c
                c == '{' || c == '[' -> depth++
                c == '}' || c == ']' -> depth--
                c == ':' && depth == 0 -> return i
            }
        }
        return -1
    }

    private fun parseScalar(raw: String): String {
        val value = raw.trim()
        if (value.length >= 2 && value.first() == '"' && value.last() == '"') {
            return value.substring(1, value.length - 1)
                .replace("\\\"", "\"")
                .replace("\\n", "\n")
                .replace("\\\\", "\\")
        }
        if (value.length >= 2 && value.first() == '\'' && value.last() == '\'') {
            return value.substring(1, value.length - 1).replace("''", "'")
        }
        val comment = value.indexOf(" #")
        return (if (comment >= 0) value.substring(0, comment) else value).trim()
    }

    private fun indentOf(line: String): Int {
        var indent = 0
        for (c in line) {
            when (c) {
                ' ' -> indent++
                '\t' -> indent += 2
                else -> return indent
            }
        }
        return indent
    }

    // ---------------------------------------------------------------- 通用

    private class NodeParseException(message: String) : Exception(message)

    private class Collector {
        val nodes = mutableListOf<GatewaySubscriptionNode>()
        val errors = mutableListOf<String>()
        private val seenNames = mutableSetOf<String>()
        private val seenEndpoints = mutableSetOf<String>()

        fun add(node: GatewaySubscriptionNode) {
            val nameKey = node.name.trim().lowercase(Locale.ROOT)
            val endpointKey = node.config.server.lowercase(Locale.ROOT) +
                ":" + node.config.port + ":" + node.config.type.name
            if (nameKey in seenNames || endpointKey in seenEndpoints) return
            seenNames += nameKey
            seenEndpoints += endpointKey
            nodes += node
        }

        fun result(): GatewaySubscriptionParseResult =
            GatewaySubscriptionParseResult(nodes.toList(), errors.toList())
    }

    private fun validateOrThrow(config: GatewayNodeConfig, prefix: String) {
        val problem = config.validate() ?: return
        throw NodeParseException("$prefix：节点配置无效：${sanitize(problem, config)}，已跳过")
    }

    /** 错误信息脱敏：绝不回显密码 / uuid / public-key 原文。 */
    private fun sanitize(message: String, config: GatewayNodeConfig): String {
        var result = message
        for (secret in listOf(config.password, config.uuid, config.realityPublicKey)) {
            if (secret.isNotEmpty()) result = result.replace(secret, "***")
        }
        return result
    }

    private fun firstNonBlank(vararg values: String?): String? =
        values.firstOrNull { !it.isNullOrBlank() }?.trim()

    private fun isTruthy(value: String?): Boolean =
        value?.trim()?.lowercase(Locale.ROOT) in setOf("true", "1", "yes", "on")

    /** 百分号解码（UTF-8）；不把 '+' 当空格，避免改坏密码原文。 */
    private fun percentDecode(text: String): String {
        if (!text.contains('%')) return text
        val bytes = ByteArrayOutputStream()
        var i = 0
        while (i < text.length) {
            val c = text[i]
            if (c == '%' && i + 2 < text.length) {
                val hi = Character.digit(text[i + 1], 16)
                val lo = Character.digit(text[i + 2], 16)
                if (hi >= 0 && lo >= 0) {
                    bytes.write(hi * 16 + lo)
                    i += 3
                    continue
                }
            }
            bytes.write(c.toString().toByteArray(Charsets.UTF_8))
            i++
        }
        return String(bytes.toByteArray(), Charsets.UTF_8)
    }

    /** base64 全文解码：标准 / urlsafe 混排、缺 padding 均容错。 */
    private fun decodeBase64(text: String): String? {
        val compact = text.filterNot { it.isWhitespace() }
        if (compact.isEmpty()) return null
        if (!compact.all { it.isLetterOrDigit() || it in "+/-_=" }) return null
        val normalized = compact.trimEnd('=').replace('+', '-').replace('/', '_')
        if (normalized.length % 4 == 1) return null
        val padded = normalized + "=".repeat((4 - normalized.length % 4) % 4)
        return try {
            String(Base64.getUrlDecoder().decode(padded), Charsets.UTF_8)
        } catch (e: IllegalArgumentException) {
            null
        }
    }

    private fun codeMatches(name: String, code: String): Boolean {
        // 大写代码以非字母为界，如 JP-01、[HK]、SG 2；避免 BUSINESS 里的 US。
        if (Regex("(?<![A-Za-z])$code(?![A-Za-z])").containsMatchIn(name)) return true
        // 小写代码只认带分隔/数字的形态，如 sg-01、jp_2，避免英文单词误报。
        val lower = code.lowercase(Locale.ROOT)
        return Regex("(?<![A-Za-z])$lower(?=[-_ ]?\\d|[-_]|$)").containsMatchIn(name)
    }

    private const val DEFAULT_FLOW = "xtls-rprx-vision"
    private const val REGION_OTHER = "其他"

    private data class RegionRule(
        val region: String,
        val keywords: List<String>,
        val codes: List<String>,
    )

    private val FLAG_REGIONS: List<Pair<String, String>> = listOf(
        "🇯🇵" to "日本", "🇭🇰" to "香港", "🇸🇬" to "新加坡", "🇺🇸" to "美国",
        "🇰🇷" to "韩国", "🇹🇼" to "台湾", "🇩🇪" to "德国", "🇬🇧" to "英国",
        "🇫🇷" to "法国", "🇳🇱" to "荷兰", "🇨🇦" to "加拿大", "🇦🇺" to "澳大利亚",
        "🇨🇳" to "中国", "🇮🇳" to "印度", "🇹🇭" to "泰国", "🇻🇳" to "越南",
        "🇲🇾" to "马来西亚", "🇮🇩" to "印度尼西亚", "🇵🇭" to "菲律宾",
        "🇨🇭" to "瑞士", "🇸🇪" to "瑞典", "🇪🇸" to "西班牙", "🇮🇹" to "意大利",
        "🇷🇺" to "俄罗斯", "🇹🇷" to "土耳其", "🇧🇷" to "巴西", "🇳🇿" to "新西兰",
        "🇮🇪" to "爱尔兰", "🇵🇱" to "波兰", "🇫🇮" to "芬兰", "🇦🇹" to "奥地利",
        "🇦🇪" to "阿联酋", "🇿🇦" to "南非",
    )

    // 关键词先于代码匹配；顺序上具体的城市/地区在前（如香港先于中国）。
    private val REGION_RULES: List<RegionRule> = listOf(
        RegionRule("日本", listOf("日本", "东京", "大阪", "名古屋", "福冈", "japan", "tokyo", "osaka", "nagoya", "fukuoka"), listOf("JP")),
        RegionRule("香港", listOf("香港", "hong kong", "hongkong"), listOf("HK")),
        RegionRule("新加坡", listOf("新加坡", "狮城", "singapore"), listOf("SG")),
        RegionRule("台湾", listOf("台湾", "台北", "高雄", "taiwan", "taipei", "kaohsiung"), listOf("TW")),
        RegionRule("韩国", listOf("韩国", "首尔", "南韩", "korea", "seoul"), listOf("KR")),
        RegionRule(
            "美国",
            listOf(
                "美国", "洛杉矶", "纽约", "硅谷", "西雅图", "芝加哥", "达拉斯", "圣何塞",
                "凤凰城", "拉斯维加斯", "迈阿密", "波士顿", "休斯顿", "亚特兰大", "丹佛",
                "united states", "los angeles", "new york", "silicon valley", "seattle",
                "chicago", "dallas", "san jose", "phoenix", "las vegas", "miami",
                "boston", "houston", "atlanta", "denver", "austin", "indianapolis",
            ),
            listOf("US", "USA"),
        ),
        RegionRule("德国", listOf("德国", "法兰克福", "柏林", "慕尼黑", "germany", "frankfurt", "berlin", "munich"), listOf("DE")),
        RegionRule("英国", listOf("英国", "伦敦", "united kingdom", "london"), listOf("GB", "UK")),
        RegionRule("法国", listOf("法国", "巴黎", "france", "paris"), listOf("FR")),
        RegionRule("荷兰", listOf("荷兰", "阿姆斯特丹", "netherlands", "amsterdam"), listOf("NL")),
        RegionRule("加拿大", listOf("加拿大", "多伦多", "温哥华", "canada", "toronto", "vancouver"), listOf("CA")),
        RegionRule("澳大利亚", listOf("澳大利亚", "澳洲", "悉尼", "墨尔本", "australia", "sydney", "melbourne"), listOf("AU")),
        RegionRule("印度", listOf("印度", "孟买", "india", "mumbai"), listOf("IN")),
        RegionRule("泰国", listOf("泰国", "曼谷", "thailand", "bangkok"), listOf("TH")),
        RegionRule("越南", listOf("越南", "胡志明", "vietnam"), listOf("VN")),
        RegionRule("马来西亚", listOf("马来西亚", "吉隆坡", "malaysia", "kuala lumpur"), listOf("MY")),
        RegionRule("印度尼西亚", listOf("印度尼西亚", "印尼", "雅加达", "indonesia", "jakarta"), listOf("ID")),
        RegionRule("菲律宾", listOf("菲律宾", "马尼拉", "philippines", "manila"), listOf("PH")),
        RegionRule("瑞士", listOf("瑞士", "苏黎世", "switzerland", "zurich"), listOf("CH")),
        RegionRule("瑞典", listOf("瑞典", "斯德哥尔摩", "sweden", "stockholm"), listOf("SE")),
        RegionRule("西班牙", listOf("西班牙", "马德里", "spain", "madrid"), listOf("ES")),
        RegionRule("意大利", listOf("意大利", "米兰", "italy", "milan"), listOf("IT")),
        RegionRule("俄罗斯", listOf("俄罗斯", "莫斯科", "russia", "moscow"), listOf("RU")),
        RegionRule("土耳其", listOf("土耳其", "伊斯坦布尔", "turkey", "istanbul"), listOf("TR")),
        RegionRule("巴西", listOf("巴西", "圣保罗", "brazil", "sao paulo"), listOf("BR")),
        RegionRule("墨西哥", listOf("墨西哥", "mexico"), listOf("MX")),
        RegionRule("新西兰", listOf("新西兰", "奥克兰", "new zealand", "auckland"), listOf("NZ")),
        RegionRule("爱尔兰", listOf("爱尔兰", "都柏林", "ireland", "dublin"), listOf("IE")),
        RegionRule("波兰", listOf("波兰", "华沙", "poland", "warsaw"), listOf("PL")),
        RegionRule("芬兰", listOf("芬兰", "赫尔辛基", "finland", "helsinki"), listOf("FI")),
        RegionRule("挪威", listOf("挪威", "奥斯陆", "norway", "oslo"), listOf("NO")),
        RegionRule("丹麦", listOf("丹麦", "哥本哈根", "denmark", "copenhagen"), listOf("DK")),
        RegionRule("奥地利", listOf("奥地利", "维也纳", "austria", "vienna"), listOf("AT")),
        RegionRule("比利时", listOf("比利时", "布鲁塞尔", "belgium", "brussels"), listOf("BE")),
        RegionRule("葡萄牙", listOf("葡萄牙", "里斯本", "portugal", "lisbon"), listOf("PT")),
        RegionRule("希腊", listOf("希腊", "雅典", "greece", "athens"), listOf("GR")),
        RegionRule("捷克", listOf("捷克", "布拉格", "czech", "prague"), listOf("CZ")),
        RegionRule("匈牙利", listOf("匈牙利", "布达佩斯", "hungary", "budapest"), listOf("HU")),
        RegionRule("罗马尼亚", listOf("罗马尼亚", "布加勒斯特", "romania", "bucharest"), listOf("RO")),
        RegionRule("保加利亚", listOf("保加利亚", "索非亚", "bulgaria", "sofia"), listOf("BG")),
        RegionRule("乌克兰", listOf("乌克兰", "基辅", "ukraine", "kyiv", "kiev"), listOf("UA")),
        RegionRule("以色列", listOf("以色列", "特拉维夫", "israel", "tel aviv"), listOf("IL")),
        RegionRule("阿联酋", listOf("阿联酋", "迪拜", "dubai"), listOf("AE")),
        RegionRule("南非", listOf("南非", "约翰内斯堡", "south africa", "johannesburg"), listOf("ZA")),
        RegionRule("阿根廷", listOf("阿根廷", "布宜诺斯艾利斯", "argentina", "buenos aires"), listOf("AR")),
        RegionRule("智利", listOf("智利", "圣地亚哥", "chile", "santiago"), listOf("CL")),
        RegionRule("哥伦比亚", listOf("哥伦比亚", "波哥大", "colombia", "bogota"), listOf("CO")),
        RegionRule("秘鲁", listOf("秘鲁", "利马", "peru", "lima"), listOf("PE")),
        RegionRule("中国", listOf("中国", "北京", "上海", "广州", "深圳", "china", "beijing", "shanghai", "guangzhou", "shenzhen"), listOf("CN")),
    )
}

/** 从节点名识别地区，返回中文地区名；识别不了返回「其他」。 */
fun regionOf(name: String): String = GatewaySubscriptionParser.regionOf(name)

/** 订阅自动更新判定（纯逻辑）。 */
object GatewaySubscriptionSchedule {

    /**
     * 是否到期该更新。
     * intervalHours <= 0 表示不自动更新，恒为 false；
     * lastUpdatedAtMs <= 0 表示从未更新过，到期为 true；
     * 时钟回拨（nowMs < lastUpdatedAtMs）时未到期。
     */
    fun isDue(lastUpdatedAtMs: Long, intervalHours: Int, nowMs: Long): Boolean {
        if (intervalHours <= 0) return false
        if (lastUpdatedAtMs <= 0L) return true
        val intervalMs = intervalHours.toLong() * 60L * 60L * 1000L
        return nowMs - lastUpdatedAtMs >= intervalMs
    }
}

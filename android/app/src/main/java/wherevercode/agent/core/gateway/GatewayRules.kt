// WhereverCode Agent — Android
//
// 网关一包模块 B（2026-12-24）：规则引擎 + 自定义规则。
// 主流规则集（国内直连 / 国外走节点 / 广告拦截）可开关；
// 自定义规则 DOMAIN / DOMAIN-SUFFIX / DOMAIN-KEYWORD / IP-CIDR，
// 动作 DIRECT（直连）/ NODE（走节点，Clash 的 PROXY 别名）/
// REJECT（拒绝，Clash 的 REJECT/DROP 别名），粘贴导入 Clash /
// sing-box 常见写法逐条报错，自定义优先级最高；诊断显示命中
// 规则。豆包字节系域名直连补全 + 负例防误伤；未知域名默认
// NODE fail-closed，绝不直连兜底。
//
// 内置规则数据：广告拦截含离线开源数据集子集（v2fly/
// domain-list-community，MIT，来源/版本/抽取/体积见
// GatewayRuleData 清单）；国内直连/国外节点为项目种子表 +
// .cn 后缀规则。全量 geosite 未内嵌（包体积待 Funk 裁定），
// 覆盖不到的国内域名走 NODE（安全侧），用户可用自定义规则补。
// iOS 无 B2 网关（TUN 需付费 NE），本模块仅安卓，如实标注。

package wherevercode.agent.core.gateway

import wherevercode.agent.rustcore.RustGatewayRules
import wherevercode.agent.rustcore.RustRuntimeRules
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener

enum class GatewayRuleAction { DIRECT, NODE, REJECT }

enum class GatewayRuleType { DOMAIN, DOMAIN_SUFFIX, DOMAIN_KEYWORD, IP_CIDR }

data class GatewayCustomRule(
    val type: GatewayRuleType,
    /** 归一化后的值：域名小写去尾点；IP-CIDR 为 "a.b.c.d/n"。 */
    val value: String,
    val action: GatewayRuleAction,
) {
    /** Clash 风格 canonical 文本（存储/诊断/回显用）。 */
    fun canonical(): String =
        "${type.name.replace('_', '-')},$value,${action.name}"

    fun matches(host: String): Boolean {
        val h = GatewayRules.normalizeHost(host)
        if (h.isEmpty()) return false
        // matcher 与导入 parser 同口径：直构的未归一化值也按同一
        // 规则归一化/判非法，非法值永不命中（不留死规则/误命中）。
        return when (type) {
            GatewayRuleType.DOMAIN ->
                h == GatewayRules.normalizeHost(value).removePrefix(".")
            GatewayRuleType.DOMAIN_SUFFIX -> {
                val v = GatewayRules.normalizeSuffix(value)
                GatewayRules.isValidDomain(v) &&
                    (h == v || h.endsWith(".$v"))
            }
            // KEYWORD 只匹配域名：纯数字 keyword（如 "113"）不得
            // 子串命中 IP 字面量 203.0.113.9；含 */空白// 的非法
            // keyword 与导入口径一致，永不命中。
            GatewayRuleType.DOMAIN_KEYWORD -> {
                val k = value.trim().lowercase()
                k.isNotEmpty() &&
                    k.none { it.isWhitespace() || it == ',' || it == '/' || it == '*' } &&
                    GatewayRules.parseIpv4(h) == null &&
                    h.contains(k)
            }
            GatewayRuleType.IP_CIDR -> GatewayRules.ipInCidr(h, value)
        }
    }
}

/** 规则集开关 + 自定义规则（自定义按列表顺序首命中）。 */
data class GatewayRuleSettings(
    val cnDirect: Boolean = true,
    val foreignNode: Boolean = true,
    val adBlock: Boolean = false,
    val customRules: List<GatewayCustomRule> = emptyList(),
) {
    fun summary(): String =
        "国内直连=${if (cnDirect) "开" else "关"} " +
            "国外节点=${if (foreignNode) "开" else "关"} " +
            "广告拦截=${if (adBlock) "开" else "关"} " +
            "自定义=${customRules.size}条"

    /** 纯文本编码落盘：首行开关，其后每行一条 canonical 规则。 */
    fun encode(): String = buildString {
        append("cnDirect=").append(if (cnDirect) "1" else "0")
        append(" foreignNode=").append(if (foreignNode) "1" else "0")
        append(" adBlock=").append(if (adBlock) "1" else "0")
        customRules.forEach { append('\n').append(it.canonical()) }
    }

    companion object {
        /** 解码失败行跳过不崩（存储损坏时退回默认开关 + 可用规则）。 */
        fun decode(text: String?): GatewayRuleSettings {
            if (text.isNullOrBlank()) return GatewayRuleSettings()
            val lines = text.lines()
            var cn = true
            var foreign = true
            var ad = false
            var ruleLines = lines
            val head = lines.firstOrNull().orEmpty()
            if (head.startsWith("cnDirect=")) {
                val kv = head.split(' ').mapNotNull {
                    val p = it.split('=', limit = 2)
                    if (p.size == 2) p[0] to p[1] else null
                }.toMap()
                cn = kv["cnDirect"] != "0"
                foreign = kv["foreignNode"] != "0"
                ad = kv["adBlock"] == "1"
                ruleLines = lines.drop(1)
            }
            val parsed = GatewayRules.parseImport(ruleLines.joinToString("\n"))
            return GatewayRuleSettings(cn, foreign, ad, parsed.rules)
        }
    }
}

/** 一次路由判定：动作 + 命中的规则说明（诊断显示）。 */
data class GatewayRuleHit(
    val action: GatewayRuleAction,
    /** 如 custom:DOMAIN-SUFFIX,example.com,DIRECT / builtin:cn-direct:baidu.com / final:NODE */
    val rule: String,
)

object GatewayRules {

    fun normalizeHost(host: String): String =
        host.trim().lowercase()
            .removePrefix("[").removeSuffix("]")
            .removeSuffix(".")

    /**
     * DOMAIN-SUFFIX 值归一化口径（导入与 matcher 共用）：Clash/
     * sing-box 常见的 "*.example.com" 与 ".example.com" 一律
     * 规范化为 "example.com"（后缀语义相同，不留永不命中的死
     * 规则）；"*example.com"、空后缀、残留 "*" 不规范化，
     * 由 isValidDomain 判非法并逐条报错。
     */
    fun normalizeSuffix(raw: String): String =
        normalizeHost(raw).removePrefix("*.").removePrefix(".")

    // ---- 内置后缀表（自维护精选，离线数 KB；后缀匹配精确或点界） ----

    /** 豆包/字节系直连（模块 B item5 补全）。 */
    val byteDanceDirectSuffixes = listOf(
        "doubao.com", "doubao.cn",
        "byteimg.com", "zijieapi.com", "bytedance.com",
        "bytedance.net", "bytecdn.cn", "pstatp.com",
        "snssdk.com", "volces.com", "volcengine.com",
        "toutiao.com", "douyin.com", "iesdouyin.com",
    )

    /** 国内直连种子表（项目维护，另含 .cn 后缀规则；全量
     *  geosite:cn 未内嵌，见 GatewayRuleData 清单）。 */
    val cnDirectSuffixes = listOf(
        "baidu.com", "bdstatic.com", "qq.com", "tencent.com",
        "weixin.qq.com", "taobao.com", "tmall.com", "alipay.com",
        "aliyun.com", "alicdn.com", "jd.com", "163.com",
        "126.com", "bilibili.com", "bilivideo.com", "zhihu.com",
        "weibo.com", "sina.com", "sohu.com", "csdn.net",
        "gitee.com", "kuaishou.com", "xiaohongshu.com",
        "meituan.com", "dianping.com", "didichuxing.com",
        "12306.cn", "gov.cn", "edu.cn", "mi.com", "huawei.com",
        "oppo.com", "vivo.com", "netease.com", "youdao.com",
        "amap.com", "map.baidu.com", "sogou.com", "360.cn",
        "pinduoduo.com", "yangkeduo.com", "ctrip.com",
        "qunar.com", "lagou.com", "zhipin.com",
    )

    /** 国外走节点种子表（四腿常用 + 主流；全量
     *  geosite:geolocation-!cn 未内嵌，见 GatewayRuleData）。 */
    val foreignNodeSuffixes = listOf(
        "google.com", "googleapis.com", "gstatic.com",
        "youtube.com", "ytimg.com", "github.com",
        "githubusercontent.com", "openai.com", "chatgpt.com",
        "anthropic.com", "claude.ai", "x.com", "twitter.com",
        "facebook.com", "instagram.com", "telegram.org",
        "wikipedia.org", "wikimedia.org", "cloudflare.com",
        "microsoft.com", "live.com", "apple.com", "icloud.com",
        "amazon.com", "netflix.com", "spotify.com",
        "reddit.com", "discord.com", "twitch.tv",
        "stackoverflow.com", "docker.com", "npmjs.com",
        "pypi.org", "huggingface.co", "gemini.google.com",
        "generativelanguage.googleapis.com",
    )

    /** 广告/追踪拦截：项目种子表 + 离线开源数据集子集
     *  （GatewayRuleData，v2fly/domain-list-community MIT），
     *  合并去重；开关默认关，用户显式开。 */
    val adBlockSuffixes: List<String> = (
        listOf(
            "doubleclick.net", "googlesyndication.com",
            "googleadservices.com", "google-analytics.com",
            "googletagmanager.com", "adservice.google.com",
            "ads.yahoo.com", "advertising.com", "adnxs.com",
            "criteo.com", "taboola.com", "outbrain.com",
            "scorecardresearch.com", "quantserve.com",
            "amazon-adsystem.com", "adsrvr.org", "moatads.com",
        ) + GatewayRuleData.adBlockSuffixes
        ).distinct()

    private fun suffixHit(host: String, suffixes: List<String>): String? =
        suffixes.firstOrNull { host == it || host.endsWith(".$it") }

    /**
     * 路由判定顺序（自定义最高）：
     * 1 自定义（列表序首命中） 2 字节系直连 3 广告拦截（开时）
     * 4 国内直连（开时；关时国内域名走 NODE）
     * 5 国外节点（开时 NODE；关时已知国外域名按用户显式选择直连，
     *   未知域名仍 final NODE fail-closed，不直连兜底）
     * 6 final NODE。
     * 私网/回环 bypass 由调用方（GatewayB2RoutePolicy）在本判定
     * 之前处理，自定义规则不劫持本机/私网目的地。
     */
    fun decide(host: String, settings: GatewayRuleSettings): GatewayRuleHit {
        val hit = decideLegacy(host, settings)
        // Shadow comparison through the persistent Rust gateway
        // (config + user suffix rules persisted, then decide);
        // the legacy hit above stays authoritative and is never
        // replaced by the shadow verdict. Suffix rules are passed
        // reversed: Kotlin custom rules are first-match, Rust user
        // rules are last-match.
        RustRuntimeRules.gatewayDecide(
            normalizeHost(host),
            settings.cnDirect,
            settings.foreignNode,
            settings.adBlock,
            settings.customRules
                .filter { it.type == GatewayRuleType.DOMAIN_SUFFIX }
                .asReversed()
                .map { it.value to it.action.name },
        )
        return hit
    }

    private fun decideLegacy(host: String, settings: GatewayRuleSettings): GatewayRuleHit {
        val h = normalizeHost(host)
        if (h.isEmpty()) return GatewayRuleHit(GatewayRuleAction.NODE, "final:NODE(empty-host)")
        // Rust wc-gateway decide consumes the user suffix-rule
        // verdict when the contract can express the custom rules;
        // no verdict (other rule types, no hit, core unavailable)
        // falls through to the legacy logic below unchanged.
        RustGatewayRules.userRuleHit(h, settings)?.let { return it }
        settings.customRules.firstOrNull { it.matches(h) }?.let {
            return GatewayRuleHit(it.action, "custom:${it.canonical()}")
        }
        suffixHit(h, byteDanceDirectSuffixes)?.let {
            return GatewayRuleHit(GatewayRuleAction.DIRECT, "builtin:bytedance-direct:$it")
        }
        if (settings.adBlock) {
            suffixHit(h, adBlockSuffixes)?.let {
                return GatewayRuleHit(GatewayRuleAction.REJECT, "builtin:ad-block:$it")
            }
        }
        val cnHit = suffixHit(h, cnDirectSuffixes)
            ?: if (h.endsWith(".cn")) ".cn" else null
        if (cnHit != null) {
            return if (settings.cnDirect) {
                GatewayRuleHit(GatewayRuleAction.DIRECT, "builtin:cn-direct:$cnHit")
            } else {
                GatewayRuleHit(GatewayRuleAction.NODE, "builtin:cn-direct-off:$cnHit")
            }
        }
        suffixHit(h, foreignNodeSuffixes)?.let {
            return if (settings.foreignNode) {
                GatewayRuleHit(GatewayRuleAction.NODE, "builtin:foreign-node:$it")
            } else {
                GatewayRuleHit(GatewayRuleAction.DIRECT, "builtin:foreign-node-off:$it")
            }
        }
        return GatewayRuleHit(GatewayRuleAction.NODE, "final:NODE")
    }

    // ---- 粘贴导入解析（Clash / sing-box 常见写法，逐条报错） ----

    data class ImportResult(
        val rules: List<GatewayCustomRule>,
        /** 逐条错误："第N行: 原因（原文截断）"。 */
        val errors: List<String>,
    )

    /**
     * 支持写法（每行一条，# 注释与空行跳过）：
     * - Clash: DOMAIN,example.com,DIRECT / DOMAIN-SUFFIX,example.com,PROXY
     *   DOMAIN-KEYWORD,ads,REJECT / IP-CIDR,1.2.3.0/24,DIRECT[,no-resolve]
     *   动作别名 PROXY->NODE、DROP->REJECT；策略组名不认识逐条报错。
     * - sing-box JSON 片段行：{"domain_suffix":["example.com"],"outbound":"direct"}
     *   domain/domain_suffix/domain_keyword/ip_cidr 数组 + outbound
     *   direct/proxy(node)/block(reject)；一行可展开多条。
     * - 裸域名行 example.com,DIRECT 或 example.com（默认 DOMAIN-SUFFIX,DIRECT？
     *   不猜：裸域名无动作逐条报错，要求写明动作）。
     * MATCH/FINAL/GEOIP/GEOSITE/RULE-SET 等不支持类型逐条报错不静默吞。
     * 口径：DOMAIN-SUFFIX 的 "*.example.com" 规范化为 example.com；
     * "*example.com"/空后缀报错。DOMAIN-KEYWORD 只匹配域名，
     * 不命中 IP 字面量。IP-CIDR 值带尾点（如 203.0.113.0/24.）
     * 为非法：导入逐条报错且 matcher 不命中，parser/matcher 同口径。
     * IP-CIDR 语义边界（明确非完整 Clash 语义）：仅对代理收到
     * 的 IPv4 字面 host 命中，域名目标不先解析再匹配（等价
     * no-resolve，尾随 no-resolve 选项接受但不改变语义）；
     * IP-CIDR6 暂不支持，导入逐条报错不静默降级。
     */
    fun parseImport(text: String): ImportResult {
        val rules = mutableListOf<GatewayCustomRule>()
        val errors = mutableListOf<String>()
        text.lines().forEachIndexed { idx, raw ->
            val lineNo = idx + 1
            val line = raw.trim().removePrefix("- ").trim()
            if (line.isEmpty() || line.startsWith("#") || line.startsWith("//")) {
                return@forEachIndexed
            }
            fun err(reason: String) {
                errors += "第${lineNo}行: $reason（${line.take(60)}）"
            }
            if (line.startsWith("{")) {
                parseSingBoxLine(line, rules) { err(it) }
                return@forEachIndexed
            }
            val parts = line.split(',').map { it.trim() }
            if (parts.size < 2) {
                err("格式应为 类型,值,动作")
                return@forEachIndexed
            }
            val typeName = parts[0].uppercase().replace('_', '-')
            val type = when (typeName) {
                "DOMAIN" -> GatewayRuleType.DOMAIN
                "DOMAIN-SUFFIX" -> GatewayRuleType.DOMAIN_SUFFIX
                "DOMAIN-KEYWORD" -> GatewayRuleType.DOMAIN_KEYWORD
                "IP-CIDR" -> GatewayRuleType.IP_CIDR
                "IP-CIDR6" -> {
                    err(
                        "IP-CIDR6 暂不支持（IP-CIDR 仅 IPv4 字面 host " +
                            "匹配，域名不解析后匹配）",
                    )
                    return@forEachIndexed
                }
                else -> {
                    err("不支持的规则类型 ${parts[0]}（仅 DOMAIN/DOMAIN-SUFFIX/DOMAIN-KEYWORD/IP-CIDR）")
                    return@forEachIndexed
                }
            }
            if (parts.size < 3) {
                err("缺动作（DIRECT/NODE/REJECT）")
                return@forEachIndexed
            }
            val action = parseAction(parts[2])
            if (action == null) {
                err("不认识的动作/策略组 ${parts[2]}（用 DIRECT/NODE/REJECT，PROXY=NODE）")
                return@forEachIndexed
            }
            // Clash 尾随选项 no-resolve 等忽略；其余多余段报错防误读。
            val extra = parts.drop(3).filter { it.isNotEmpty() }
            if (extra.any { it.lowercase() !in setOf("no-resolve") }) {
                err("多余字段 ${extra.joinToString(",")}")
                return@forEachIndexed
            }
            val rule = makeRule(type, parts[1], action)
            if (rule == null) {
                err("值无效 ${parts[1]}")
            } else {
                rules += rule
            }
        }
        return ImportResult(rules, errors)
    }

    private fun parseAction(raw: String): GatewayRuleAction? =
        when (raw.trim().uppercase()) {
            "DIRECT" -> GatewayRuleAction.DIRECT
            "NODE", "PROXY" -> GatewayRuleAction.NODE
            "REJECT", "DROP", "BLOCK" -> GatewayRuleAction.REJECT
            else -> null
        }

    private fun makeRule(
        type: GatewayRuleType,
        rawValue: String,
        action: GatewayRuleAction,
    ): GatewayCustomRule? {
        val v = rawValue.trim()
        return when (type) {
            GatewayRuleType.DOMAIN -> {
                // DOMAIN 精确匹配不接受通配：*.example.com 报错，
                // 不静默降级为后缀（语义不同）。
                val d = normalizeHost(v).removePrefix(".")
                if (isValidDomain(d)) GatewayCustomRule(type, d, action) else null
            }
            GatewayRuleType.DOMAIN_SUFFIX -> {
                val d = normalizeSuffix(v)
                if (isValidDomain(d)) GatewayCustomRule(type, d, action) else null
            }
            GatewayRuleType.DOMAIN_KEYWORD -> {
                val k = v.lowercase()
                if (k.isNotEmpty() &&
                    k.none { it.isWhitespace() || it == ',' || it == '/' || it == '*' }
                ) {
                    GatewayCustomRule(type, k, action)
                } else {
                    null
                }
            }
            GatewayRuleType.IP_CIDR -> {
                val cidr = normalizeCidr(v)
                if (cidr != null) GatewayCustomRule(type, cidr, action) else null
            }
        }
    }

    fun isValidDomain(d: String): Boolean {
        if (d.isEmpty() || d.length > 253) return false
        if (d.contains("..") || d.startsWith("-") || d.endsWith("-")) return false
        if (!d.all { it in 'a'..'z' || it in '0'..'9' || it == '-' || it == '.' }) {
            return false
        }
        val labels = d.split('.')
        return labels.size >= 2 && labels.all {
            it.isNotEmpty() && it.length <= 63 &&
                !it.startsWith("-") && !it.endsWith("-")
        }
    }

    /** 校验并归一化 IPv4 CIDR（主机位清零）；IPv6 CIDR 暂不支持返回 null。 */
    fun normalizeCidr(raw: String): String? {
        val parts = raw.trim().split('/')
        if (parts.size != 2) return null
        val ip = parseIpv4(parts[0]) ?: return null
        if (parts[1].isEmpty() || !parts[1].all { it.isDigit() }) return null
        val prefix = parts[1].toIntOrNull() ?: return null
        if (prefix !in 0..32) return null
        val masked = maskIpv4(ip, prefix)
        return "${masked.joinToString(".") { (it.toInt() and 0xff).toString() }}/$prefix"
    }

    fun ipInCidr(host: String, cidr: String): Boolean {
        val ip = parseIpv4(normalizeHost(host)) ?: return false
        val parts = cidr.split('/')
        if (parts.size != 2) return false
        val net = parseIpv4(parts[0]) ?: return false
        // 与 normalizeCidr 同口径：尾点/符号等非法前缀永不命中。
        if (parts[1].isEmpty() || !parts[1].all { it.isDigit() }) return false
        val prefix = parts[1].toIntOrNull() ?: return false
        if (prefix !in 0..32) return false
        return maskIpv4(ip, prefix).contentEquals(maskIpv4(net, prefix))
    }

    private fun maskIpv4(ip: ByteArray, prefix: Int): ByteArray {
        val out = ByteArray(4)
        for (i in 0..3) {
            val bits = (prefix - i * 8).coerceIn(0, 8)
            val mask = if (bits == 0) 0 else (0xff shl (8 - bits)) and 0xff
            out[i] = ((ip[i].toInt() and 0xff) and mask).toByte()
        }
        return out
    }

    fun parseIpv4(h: String): ByteArray? {
        val parts = h.split('.')
        if (parts.size != 4) return null
        val out = ByteArray(4)
        for ((i, p) in parts.withIndex()) {
            if (p.isEmpty() || !p.all { it.isDigit() }) return null
            val v = p.toIntOrNull() ?: return null
            if (v !in 0..255 || (p.length > 1 && p.startsWith("0"))) return null
            out[i] = v.toByte()
        }
        return out
    }


    /**
     * 纯逻辑 IPv6 字面解析（8 组 16-bit）：支持 :: 压缩、zone
     * 后缀（%eth0 剥离）、方括号、尾部内嵌 IPv4
     * （::ffff:192.168.0.1）。非法返回 null，不做 DNS 解析。
     */
    fun parseIpv6(host: String): IntArray? {
        var h = normalizeHost(host).substringBefore('%')
        if (!h.contains(':')) return null
        if (h.contains('.')) {
            val idx = h.lastIndexOf(':')
            if (idx < 0) return null
            val v4 = parseIpv4(h.substring(idx + 1)) ?: return null
            val hi = ((v4[0].toInt() and 0xff) shl 8) or
                (v4[1].toInt() and 0xff)
            val lo = ((v4[2].toInt() and 0xff) shl 8) or
                (v4[3].toInt() and 0xff)
            h = h.substring(0, idx + 1) +
                hi.toString(16) + ":" + lo.toString(16)
        }
        val dc = h.indexOf("::")
        val groups: List<String> = if (dc >= 0) {
            if (h.indexOf("::", dc + 2) >= 0) return null
            val left = h.substring(0, dc)
            val right = h.substring(dc + 2)
            val l = if (left.isEmpty()) emptyList() else left.split(':')
            val r = if (right.isEmpty()) emptyList() else right.split(':')
            if (l.size + r.size > 7) return null
            l + List(8 - l.size - r.size) { "0" } + r
        } else {
            val parts = h.split(':')
            if (parts.size != 8) return null
            parts
        }
        val out = IntArray(8)
        for ((i, g) in groups.withIndex()) {
            if (g.isEmpty() || g.length > 4 ||
                !g.all { it in '0'..'9' || it in 'a'..'f' }
            ) {
                return null
            }
            out[i] = g.toInt(16)
        }
        return out
    }

    /**
     * IPv6 私网/回环判定（bypass 用，自定义规则不可劫持）：
     * :: 未指定、::1 回环、fc00::/7 ULA、fe80::/10 link-local，
     * 及 v4-mapped ::ffff:a.b.c.d 中私网/回环段（与 IPv4
     * bypass 同口径）。公网 IPv6 与非法字面返回 false。
     */
    fun isPrivateOrLoopbackIpv6(host: String): Boolean {
        val g = parseIpv6(host) ?: return false
        if (g.all { it == 0 }) return true
        if (g.dropLast(1).all { it == 0 } && g[7] == 1) return true
        if (g[0] in 0xfc00..0xfdff) return true
        if (g[0] in 0xfe80..0xfebf) return true
        if (g[0] == 0 && g[1] == 0 && g[2] == 0 && g[3] == 0 &&
            g[4] == 0 && g[5] == 0xffff
        ) {
            val a = g[6] shr 8
            val c = g[6] and 0xff
            if (a == 127 || a == 10 || (a == 172 && c in 16..31) ||
                (a == 192 && c == 168) || (a == 100 && c in 64..127) ||
                a == 0 || (a == 169 && c == 254)
            ) {
                return true
            }
        }
        return false
    }

    /**
     * sing-box 规则 JSON 行（严格 JSON 解析）：
     * {"domain_suffix":["a.com","b.com"],"outbound":"direct"}
     * 键 domain/domain_suffix/domain_keyword/ip_cidr，值字符串或
     * 字符串数组；outbound direct/proxy/node/block/reject。
     * 严格口径（审查阻断修复）：用 org.json JSONObject +
     * JSONTokener 验证整行是完整 JSON object 且根对象后无尾随
     * 内容；重复键由 parser 的 putOnce 拒绝；再枚举全部键，
     * 未知键（process_name/port/network 等）整行报错不导入，
     * 绝不静默忽略扩大规则范围；多匹配键在 sing-box 是 AND
     * 条件，本引擎只有 OR 列表语义，拆开会扩大命中，整行报错。
     * 值按已验证类型读取（不再 Regex 二次解析）：outbound 须
     * 字符串，匹配值须字符串或非空字符串数组，类型错误/值
     * 无效整行不导入（原子性，不部分接受）。
     * org.json 本身宽松接受的非标准写法（单引号、未加引号的
     * 字面量、注释、尾随逗号、分号分隔、非法转义）由
     * hasNonStrictJsonToken 只拒绝不接受地堵住，接受仍须
     * org.json 完整解析通过。
     */
    private fun parseSingBoxLine(
        line: String,
        rules: MutableList<GatewayCustomRule>,
        err: (String) -> Unit,
    ) {
        val keyTypes = mapOf(
            "domain" to GatewayRuleType.DOMAIN,
            "domain_suffix" to GatewayRuleType.DOMAIN_SUFFIX,
            "domain_keyword" to GatewayRuleType.DOMAIN_KEYWORD,
            "ip_cidr" to GatewayRuleType.IP_CIDR,
        )
        if (hasNonStrictJsonToken(line)) {
            err("sing-box 规则不是严格 JSON（单引号/未加引号/注释/尾随逗号等），整行未导入")
            return
        }
        val obj: JSONObject = try {
            val tokener = JSONTokener(line)
            val parsed = JSONObject(tokener)
            // 根对象之后只许空白：尾随垃圾/第二个对象整行拒绝。
            if (tokener.nextClean().code != 0) {
                err("sing-box 规则 JSON 根对象后有尾随内容，整行未导入")
                return
            }
            parsed
        } catch (e: Exception) {
            // 含重复键（putOnce）、缺逗号/冒号、畸形数组/成员。
            err("sing-box 规则 JSON 无效（${e.message?.take(80)}），整行未导入")
            return
        }
        val topKeys = obj.keys().asSequence().toList()
        val unknown = topKeys.filter { it !in keyTypes && it != "outbound" }
        if (unknown.isNotEmpty()) {
            err(
                "sing-box 未知字段 ${unknown.distinct().joinToString(",")}" +
                    "（仅 domain/domain_suffix/domain_keyword/ip_cidr/outbound，" +
                    "未知条件不静默忽略）",
            )
            return
        }
        val matchKeys = topKeys.filter { it in keyTypes }
        if (matchKeys.size > 1) {
            err(
                "sing-box 多匹配字段 ${matchKeys.joinToString("+")} 是 AND 条件，" +
                    "本引擎不支持组合匹配，整行未导入（拆行会扩大命中）",
            )
            return
        }
        if (matchKeys.isEmpty()) {
            err("sing-box 规则无 domain/domain_suffix/domain_keyword/ip_cidr")
            return
        }
        if (!obj.has("outbound")) {
            err("sing-box 规则缺 outbound")
            return
        }
        val outbound = obj.get("outbound") as? String
        if (outbound == null) {
            err("sing-box outbound 须是字符串，整行未导入")
            return
        }
        val action = parseAction(outbound)
        if (action == null) {
            err("sing-box outbound 不认识 $outbound（direct/proxy/block）")
            return
        }
        val key = matchKeys.single()
        val type = keyTypes.getValue(key)
        val rawValues: List<String> = when (val v = obj.get(key)) {
            is String -> listOf(v)
            is JSONArray -> {
                if (v.length() == 0) {
                    err("sing-box $key 数组为空，整行未导入")
                    return
                }
                val out = mutableListOf<String>()
                for (i in 0 until v.length()) {
                    val item = v.get(i) as? String
                    if (item == null) {
                        err("sing-box $key 数组元素须是字符串，整行未导入")
                        return
                    }
                    out += item
                }
                out
            }
            else -> {
                err("sing-box $key 须是字符串或字符串数组，整行未导入")
                return
            }
        }
        // 原子性：任一值无效整行不导入，不部分接受。
        val parsedRules = mutableListOf<GatewayCustomRule>()
        for (v in rawValues) {
            val rule = makeRule(type, v, action)
            if (rule == null) {
                err("sing-box $key 值无效 $v，整行未导入")
                return
            }
            parsedRules += rule
        }
        rules += parsedRules
    }

    /**
     * 只拒绝不接受的严格 JSON 守卫：堵 org.json 宽松接受的
     * 非标准写法——单引号字符串、未加引号字面量（true/false/
     * null 与数字除外，其类型随后被字段校验拒绝）、注释、
     * 尾随逗号、分号分隔、字符串内非法转义/控制字符。
     * 本函数不做语法接受判定，接受仍须 org.json 完整解析。
     */
    private fun hasNonStrictJsonToken(line: String): Boolean {
        var i = 0
        while (i < line.length) {
            val c = line[i]
            when {
                c == '"' -> {
                    i++
                    var closed = false
                    while (i < line.length) {
                        val ch = line[i]
                        if (ch == '"') { closed = true; i++; break }
                        if (ch < ' ') return true
                        if (ch == '\\') {
                            if (i + 1 >= line.length) return true
                            val esc = line[i + 1]
                            if (esc == 'u') {
                                if (i + 5 >= line.length) return true
                                val hex = line.substring(i + 2, i + 6)
                                if (!hex.all {
                                        it in '0'..'9' || it in 'a'..'f' ||
                                            it in 'A'..'F'
                                    }
                                ) return true
                                i += 6
                            } else if (esc in "\"\\/bfnrt") {
                                i += 2
                            } else {
                                return true
                            }
                            continue
                        }
                        i++
                    }
                    if (!closed) return true
                }
                c.isWhitespace() || c in "{}[]:," -> {
                    if (c == ',') {
                        var j = i + 1
                        while (j < line.length && line[j].isWhitespace()) j++
                        if (j < line.length && (line[j] == '}' || line[j] == ']')) {
                            return true
                        }
                    }
                    i++
                }
                c.isLetter() -> {
                    var j = i
                    while (j < line.length && line[j].isLetter()) j++
                    if (line.substring(i, j) !in setOf("true", "false", "null")) {
                        return true
                    }
                    i = j
                }
                c.isDigit() || c in "-+.eE" -> i++
                else -> return true
            }
        }
        return false
    }
}

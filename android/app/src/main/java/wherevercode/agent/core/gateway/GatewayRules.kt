package wherevercode.agent.core.gateway

/**
 * Pure-logic gateway routing rules (no Android dependencies).
 *
 * Routing vocabulary shared with the rest of the gateway:
 *  - [GatewayRuleAction.DIRECT] corresponds to the existing BYPASS /
 *    DOUBAO_DIRECT outcomes (traffic leaves the device directly);
 *  - [GatewayRuleAction.NODE] corresponds to the existing NODE outcome
 *    (traffic goes through the selected proxy node);
 *  - [GatewayRuleAction.REJECT] drops the connection (ad blocking).
 *
 * Private / loopback / platform-domain bypass is decided by the caller
 * before this engine is consulted, so it is intentionally not modelled here.
 */
enum class GatewayRuleAction {
    DIRECT,
    NODE,
    REJECT,
}

enum class GatewayRuleKind {
    DOMAIN,
    DOMAIN_SUFFIX,
    DOMAIN_KEYWORD,
    IP_CIDR,
}

/**
 * One routing rule.
 *
 * @param value meaning depends on [kind]:
 *  - DOMAIN: exact host, e.g. "www.example.com"
 *  - DOMAIN_SUFFIX: domain suffix, e.g. "example.com" (also matches the
 *    bare domain itself) or a single label such as "cn"
 *  - DOMAIN_KEYWORD: substring, e.g. "ads"
 *  - IP_CIDR: IPv4 network, e.g. "203.0.113.0/24"
 * @param source where the rule came from: "user", "builtin" or "ad".
 */
data class GatewayRule(
    val kind: GatewayRuleKind,
    val value: String,
    val action: GatewayRuleAction,
    val source: String = "user",
)

/** Normalises a host or rule value for comparison: trim, lowercase, drop trailing dots. */
private fun normalizeHost(raw: String): String =
    raw.trim().lowercase().trimEnd('.')

/**
 * Parses a strict dotted-quad IPv4 literal into its 32-bit value, or null
 * when [raw] is not a valid IPv4 literal (hostnames, IPv6, out-of-range
 * octets, empty labels, non-digit characters, ...).
 */
private fun parseIpv4(raw: String): Long? {
    val parts = raw.split('.')
    if (parts.size != 4) return null
    var result = 0L
    for (part in parts) {
        if (part.isEmpty() || part.length > 3) return null
        if (!part.all { it.isDigit() }) return null
        // Reject ambiguous leading-zero forms such as "010.0.0.1".
        if (part.length > 1 && part[0] == '0') return null
        val octet = part.toInt()
        if (octet > 255) return null
        result = (result shl 8) or octet.toLong()
    }
    return result
}

/** True when [cidr] is a syntactically valid IPv4 CIDR with a /0-/32 prefix. */
internal fun isValidIpv4Cidr(cidr: String): Boolean {
    val slash = cidr.indexOf('/')
    if (slash <= 0 || slash != cidr.lastIndexOf('/')) return false
    if (parseIpv4(cidr.substring(0, slash)) == null) return false
    val prefixText = cidr.substring(slash + 1)
    if (prefixText.isEmpty() || prefixText.length > 2) return false
    if (!prefixText.all { it.isDigit() }) return false
    if (prefixText.length > 1 && prefixText[0] == '0') return false
    return prefixText.toInt() in 0..32
}

private fun matchesIpCidr(host: String, cidr: String): Boolean {
    val ip = parseIpv4(host) ?: return false
    val slash = cidr.indexOf('/')
    if (slash <= 0 || slash != cidr.lastIndexOf('/')) return false
    val network = parseIpv4(cidr.substring(0, slash)) ?: return false
    val prefixText = cidr.substring(slash + 1)
    if (prefixText.isEmpty() || prefixText.length > 2) return false
    if (!prefixText.all { it.isDigit() }) return false
    if (prefixText.length > 1 && prefixText[0] == '0') return false
    val prefix = prefixText.toInt()
    if (prefix !in 0..32) return false
    if (prefix == 0) return true
    val mask = (0xFFFFFFFFL shl (32 - prefix)) and 0xFFFFFFFFL
    return (ip and mask) == (network and mask)
}

/**
 * Whether this rule matches [host].
 *
 * The host is normalised first (lowercase, trailing dot removed), as is the
 * rule value, so matching is case-insensitive. An empty host or empty rule
 * value never matches.
 *
 *  - DOMAIN: exact equality only.
 *  - DOMAIN_SUFFIX: the domain itself or any subdomain, anchored on a label
 *    boundary. Suffix "byteimg.com" matches "byteimg.com" and
 *    "p1.byteimg.com", but not "evilbyteimg.com" and not
 *    "byteimg.com.evil.com". A single-label suffix such as "cn" matches any
 *    host ending in ".cn" (and the bare label "cn").
 *  - DOMAIN_KEYWORD: plain substring.
 *  - IP_CIDR: only when [host] is an IPv4 literal inside the network.
 *    Hostnames never match, and a malformed CIDR never matches.
 */
fun GatewayRule.matches(host: String): Boolean {
    val normalizedHost = normalizeHost(host)
    val normalizedValue = normalizeHost(value)
    if (normalizedHost.isEmpty() || normalizedValue.isEmpty()) return false
    return when (kind) {
        GatewayRuleKind.DOMAIN -> normalizedHost == normalizedValue
        GatewayRuleKind.DOMAIN_SUFFIX ->
            normalizedHost == normalizedValue ||
                normalizedHost.endsWith(".$normalizedValue")
        GatewayRuleKind.DOMAIN_KEYWORD -> normalizedHost.contains(normalizedValue)
        GatewayRuleKind.IP_CIDR -> matchesIpCidr(normalizedHost, normalizedValue)
    }
}

/** The rule that decided a host, together with the action it prescribes. */
data class GatewayRuleHit(
    val rule: GatewayRule,
    val action: GatewayRuleAction,
)

/**
 * Built-in rule sets.
 *
 * [chinaDirectSuffixes] and [adSuffixes] are hand-picked selections of
 * mainstream services, NOT a complete geosite:cn / adblock dataset. A full
 * dataset would need an offline-bundled open-source rule database; package
 * size wins for now, and the lists below can be swapped for such a database
 * later without changing the engine. Foreign services (google.com,
 * youtube.com, chatgpt.com, ...) are deliberately absent from the direct
 * lists so they keep going through the node.
 */
object GatewayBuiltinRules {

    /** Doubao / ByteDance services that must always go direct. */
    val doubaoDirect: List<GatewayRule> = listOf(
        "doubao.com",
        "doubao.cn",
        "byteimg.com",
        "zijieapi.com",
        "bytedance.com",
    ).map { suffix ->
        GatewayRule(
            kind = GatewayRuleKind.DOMAIN_SUFFIX,
            value = suffix,
            action = GatewayRuleAction.DIRECT,
            source = "builtin",
        )
    }

    /**
     * Curated mainstream mainland-China domain suffixes for direct routing.
     * "cn" is a single-label suffix covering every .cn host (including
     * gov.cn / edu.cn / 12306.cn, listed explicitly as well for clarity).
     */
    val chinaDirectSuffixes: List<String> = listOf(
        // Country-code suffix: all .cn hosts.
        "cn",
        "gov.cn",
        "edu.cn",
        "12306.cn",
        // Tencent / WeChat / QQ.
        "qq.com",
        "weixin.qq.com",
        "tencent.com",
        "tencentcloud.com",
        "qcloud.com",
        "myqcloud.com",
        // Alibaba / Taobao / Alipay / cloud.
        "taobao.com",
        "tmall.com",
        "alibaba.com",
        "alipay.com",
        "aliyun.com",
        "aliyuncs.com",
        "fliggy.com",
        "youku.com",
        "amap.com",
        "dingtalk.com",
        "ele.me",
        "cainiao.com",
        // ByteDance consumer services (doubao group lives in doubaoDirect).
        "douyin.com",
        "toutiao.com",
        "ixigua.com",
        "feishu.cn",
        "volcengine.com",
        "volces.com",
        "snssdk.com",
        "pstatp.com",
        // Baidu.
        "baidu.com",
        "baidubce.com",
        "bcebos.com",
        "iqiyi.com",
        // NetEase / mail.
        "163.com",
        "126.com",
        "netease.com",
        "icourse163.org",
        // E-commerce / retail.
        "jd.com",
        "pinduoduo.com",
        "vip.com",
        "suning.com",
        "dangdang.com",
        "xiaohongshu.com",
        "xiaomi.com",
        "mi.com",
        "huawei.com",
        "honor.com",
        "oppo.com",
        "vivo.com",
        // Social / community / content.
        "bilibili.com",
        "zhihu.com",
        "weibo.com",
        "douban.com",
        "kuaishou.com",
        "huya.com",
        "douyu.com",
        "hupu.com",
        "csdn.net",
        "gitee.com",
        "oschina.net",
        "cnblogs.com",
        "juejin.cn",
        "segmentfault.com",
        "36kr.com",
        "huxiu.com",
        // Video / music / audio.
        "mgtv.com",
        "kugou.com",
        "kuwo.cn",
        "ximalaya.com",
        // News / portals.
        "sina.com",
        "sohu.com",
        "ifeng.com",
        "xinhuanet.com",
        "thepaper.cn",
        "caixin.com",
        "yicai.com",
        // Local life / travel / transport.
        "meituan.com",
        "dianping.com",
        "didi.com",
        "didiglobal.com",
        "didichuxing.com",
        "ctrip.com",
        "qunar.com",
        "tuniu.com",
        "mafengwo.cn",
        "csair.com",
        "ceair.com",
        "hnair.com",
        "autohome.com.cn",
        "dongchedi.com",
        "bitauto.com",
        // Telecom.
        "10010.com",
        // Cloud / CDN / developer services.
        "qiniu.com",
        "qiniucdn.com",
        "upyun.com",
        "ucloud.cn",
        // Office / productivity.
        "wps.cn",
        "kdocs.cn",
        "shimo.im",
        "yuque.com",
        // Finance.
        "eastmoney.com",
        "xueqiu.com",
        "unionpay.com",
        // Education.
        "xueersi.com",
        "yuanfudao.com",
        "zuoyebang.com",
        // Health.
        "haodf.com",
        "dxy.cn",
        "guahao.com",
        // Housing / jobs.
        "lianjia.com",
        "ke.com",
        "anjuke.com",
        "fang.com",
        "zhaopin.com",
        "51job.com",
        "liepin.com",
        "bosszhipin.com",
        "lagou.com",
    ).distinct()

    /**
     * Curated common advertising / tracking domain suffixes for REJECT.
     * Entries are ad-specific hosts or networks; mainstream service domains
     * themselves are never listed, so blocking cannot take a whole service
     * down with it.
     */
    val adSuffixes: List<String> = listOf(
        // Google ads / analytics.
        "doubleclick.net",
        "googlesyndication.com",
        "pagead2.googlesyndication.com",
        "googleadservices.com",
        "adservice.google.com",
        "googletagservices.com",
        "google-analytics.com",
        "analytics.google.com",
        "2mdn.net",
        // Major ad networks / exchanges.
        "amazon-adsystem.com",
        "ads.yahoo.com",
        "adnxs.com",
        "adsrvr.org",
        "rubiconproject.com",
        "pubmatic.com",
        "openx.net",
        "casalemedia.com",
        "smartadserver.com",
        "criteo.com",
        "criteo.net",
        "taboola.com",
        "outbrain.com",
        "revcontent.com",
        "mgid.com",
        "adform.net",
        "adroll.com",
        "bidswitch.net",
        "indexww.com",
        "sharethrough.com",
        "triplelift.com",
        "teads.tv",
        "spotxchange.com",
        "springserve.com",
        "innovid.com",
        "serving-sys.com",
        "flashtalking.com",
        "sizmek.com",
        "mediamath.com",
        "everesttech.net",
        "moatads.com",
        "adsafeprotected.com",
        // Social / platform ads and pixels.
        "connect.facebook.net",
        "ads.facebook.com",
        "analytics.twitter.com",
        "ads.twitter.com",
        "syndication.twitter.com",
        "ads.linkedin.com",
        "snap.licdn.com",
        "ads.pinterest.com",
        "ads.tiktok.com",
        "analytics.tiktok.com",
        "bat.bing.com",
        // Tracking / analytics / session recording.
        "scorecardresearch.com",
        "quantserve.com",
        "quantcast.com",
        "chartbeat.com",
        "hotjar.com",
        "mixpanel.com",
        "segment.io",
        "amplitude.com",
        "fullstory.com",
        "mouseflow.com",
        "clarity.ms",
        "bluekai.com",
        "demdex.net",
        "omtrdc.net",
        // Mobile ad networks.
        "adcolony.com",
        "applovin.com",
        "unityads.unity3d.com",
        "vungle.com",
        "chartboost.com",
        "inmobi.com",
        "smaato.net",
        "mobfox.com",
        "startapp.com",
        // Pop / push ad networks.
        "popads.net",
        "popcash.net",
        "propellerads.com",
        "exoclick.com",
        "juicyads.com",
        "trafficjunky.com",
        "adsterra.com",
        "hilltopads.com",
        "clickadu.com",
        // Mainland ad endpoints (specific hosts only, never the service).
        "pos.baidu.com",
        "union.baidu.com",
        "ad.qq.com",
        "e.qq.com",
        "pangolin-sdk-toutiao.com",
        "pangle.io",
    ).distinct()

    /** Built-in mainland-China direct rules, in list order. */
    fun chinaDirectRules(): List<GatewayRule> = chinaDirectSuffixes.map { suffix ->
        GatewayRule(
            kind = GatewayRuleKind.DOMAIN_SUFFIX,
            value = suffix,
            action = GatewayRuleAction.DIRECT,
            source = "builtin",
        )
    }

    /** Built-in ad-blocking rules, in list order. */
    fun adRules(): List<GatewayRule> = adSuffixes.map { suffix ->
        GatewayRule(
            kind = GatewayRuleKind.DOMAIN_SUFFIX,
            value = suffix,
            action = GatewayRuleAction.REJECT,
            source = "ad",
        )
    }
}

/**
 * Decides the route for a host.
 *
 * Priority, highest first:
 *  1. user rules, in list order (first match wins);
 *  2. ad blocking, when [adBlockEnabled] is on;
 *  3. built-in Doubao / ByteDance direct rules;
 *  4. built-in mainland-China direct rules;
 *  5. null — no rule matched; the caller applies its default (NODE).
 *
 * Private / loopback / platform-domain bypass is the caller's job and must
 * run before this engine.
 */
object GatewayRuleEngine {

    private val adRules: List<GatewayRule> by lazy { GatewayBuiltinRules.adRules() }
    private val chinaDirectRules: List<GatewayRule> by lazy {
        GatewayBuiltinRules.chinaDirectRules()
    }

    fun decide(
        host: String,
        userRules: List<GatewayRule>,
        adBlockEnabled: Boolean,
    ): GatewayRuleHit? {
        for (rule in userRules) {
            if (rule.matches(host)) return GatewayRuleHit(rule, rule.action)
        }
        if (adBlockEnabled) {
            for (rule in adRules) {
                if (rule.matches(host)) return GatewayRuleHit(rule, rule.action)
            }
        }
        for (rule in GatewayBuiltinRules.doubaoDirect) {
            if (rule.matches(host)) return GatewayRuleHit(rule, rule.action)
        }
        for (rule in chinaDirectRules) {
            if (rule.matches(host)) return GatewayRuleHit(rule, rule.action)
        }
        return null
    }
}

/**
 * Clash-style rule text import, one rule per line:
 *
 * ```
 * DOMAIN,example.com,DIRECT
 * DOMAIN-SUFFIX,example.com,PROXY
 * DOMAIN-KEYWORD,ads,REJECT
 * IP-CIDR,203.0.113.0/24,DIRECT
 * ```
 *
 * Actions: DIRECT -> DIRECT, PROXY -> NODE, REJECT -> REJECT (NODE is also
 * accepted as an alias for PROXY). Type and action are case-insensitive.
 * Blank lines and lines starting with '#' are skipped. Extra trailing
 * Clash options after the action (e.g. ",no-resolve") are ignored.
 * Unsupported types/actions and malformed lines are reported one by one in
 * [Result.errors]; valid lines in the same batch still import.
 */
object GatewayRuleTextParser {

    data class Result(
        val rules: List<GatewayRule>,
        val errors: List<String>,
    )

    fun parse(text: String): Result {
        val rules = mutableListOf<GatewayRule>()
        val errors = mutableListOf<String>()
        text.lines().forEachIndexed { index, rawLine ->
            val line = rawLine.trim()
            if (line.isEmpty() || line.startsWith("#")) return@forEachIndexed
            val lineNumber = index + 1
            val fields = line.split(',').map { it.trim() }
            if (fields.size < 3) {
                errors += "line $lineNumber: expected TYPE,value,ACTION: $line"
                return@forEachIndexed
            }
            val kind = when (fields[0].uppercase().replace('_', '-')) {
                "DOMAIN" -> GatewayRuleKind.DOMAIN
                "DOMAIN-SUFFIX" -> GatewayRuleKind.DOMAIN_SUFFIX
                "DOMAIN-KEYWORD" -> GatewayRuleKind.DOMAIN_KEYWORD
                "IP-CIDR" -> GatewayRuleKind.IP_CIDR
                else -> {
                    errors += "line $lineNumber: unsupported rule type '${fields[0]}': $line"
                    return@forEachIndexed
                }
            }
            val action = when (fields[2].uppercase()) {
                "DIRECT" -> GatewayRuleAction.DIRECT
                "PROXY", "NODE" -> GatewayRuleAction.NODE
                "REJECT" -> GatewayRuleAction.REJECT
                else -> {
                    errors += "line $lineNumber: unsupported action '${fields[2]}': $line"
                    return@forEachIndexed
                }
            }
            val value = fields[1]
            val valueError = validateValue(kind, value)
            if (valueError != null) {
                errors += "line $lineNumber: $valueError: $line"
                return@forEachIndexed
            }
            rules += GatewayRule(
                kind = kind,
                value = if (kind == GatewayRuleKind.IP_CIDR) {
                    value
                } else {
                    normalizeHost(value)
                },
                action = action,
                source = "user",
            )
        }
        return Result(rules = rules, errors = errors)
    }

    private fun validateValue(kind: GatewayRuleKind, value: String): String? {
        if (value.isEmpty()) return "empty value"
        return when (kind) {
            GatewayRuleKind.IP_CIDR ->
                if (isValidIpv4Cidr(value)) null else "invalid IPv4 CIDR '$value'"
            GatewayRuleKind.DOMAIN,
            GatewayRuleKind.DOMAIN_SUFFIX,
            GatewayRuleKind.DOMAIN_KEYWORD -> when {
                value.any { it.isWhitespace() } -> "value contains whitespace '$value'"
                value.contains("://") -> "value must be a host, not a URL '$value'"
                value.contains('/') -> "value must not contain '/' '$value'"
                normalizeHost(value).isEmpty() -> "empty value"
                else -> null
            }
        }
    }
}

/**
 * Serialises this rule back to one Clash-style line, e.g.
 * "DOMAIN-SUFFIX,example.com,PROXY". NODE is written as PROXY, so
 * [GatewayRuleTextParser.parse] of the output round-trips to an equal rule
 * (for user rules; source is not encoded in the text form).
 */
fun GatewayRule.toLine(): String {
    val type = when (kind) {
        GatewayRuleKind.DOMAIN -> "DOMAIN"
        GatewayRuleKind.DOMAIN_SUFFIX -> "DOMAIN-SUFFIX"
        GatewayRuleKind.DOMAIN_KEYWORD -> "DOMAIN-KEYWORD"
        GatewayRuleKind.IP_CIDR -> "IP-CIDR"
    }
    val actionText = when (action) {
        GatewayRuleAction.DIRECT -> "DIRECT"
        GatewayRuleAction.NODE -> "PROXY"
        GatewayRuleAction.REJECT -> "REJECT"
    }
    val valueText = if (kind == GatewayRuleKind.IP_CIDR) value else normalizeHost(value)
    return "$type,$valueText,$actionText"
}

// WhereverCode Agent — Android
//
// 网关一包 D（2026-12-24）：UI 整合 + 诊断体验的纯逻辑与设置存储。
// 分区（总览/订阅/节点/规则/TUN/诊断）避免长滚动堆叠；订阅解析
// （A）、规则引擎（B）、TUN 宿主（C）由整合线接线，本文件只提供
// 设置状态、选择/导入校验/命中解释/错误透出等可单测逻辑与接线钩子，
// 不编造节点、不冒充已拉取订阅或已全局 TUN。订阅 URL 可能含令牌，
// 与自定义规则/选择状态一起 Keystore 加密存，不进日志/toString。

package wherevercode.agent.core.gateway

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import org.json.JSONArray
import org.json.JSONObject

/** 设置页分区：一次只显示一个分区，不堆长滚动。 */
enum class GatewayUiSection(val label: String) {
    OVERVIEW("总览"),
    SUBSCRIPTION("订阅"),
    NODES("节点"),
    RULES("规则"),
    TUN("TUN"),
    DIAGNOSTICS("诊断"),
}

enum class GatewaySelectionMode { AUTO, MANUAL }

/** 节点列表展示项（不含密钥；真实节点参数由 A/B2 存储持有）。 */
data class GatewayUiNodeEntry(
    val id: String,
    val name: String,
    val typeLabel: String,
    val server: String,
    val port: Int,
    val latencyMs: Int? = null,
    val source: String = "手动",
) {
    fun latencyLabel(): String = latencyMs?.let { "${it}ms" } ?: "未测速"
    fun displayLine(): String =
        "$name · $typeLabel · $server:$port · ${latencyLabel()} · $source"
}

object GatewayNodeSelection {
    /** 测速排序：有延迟的升序在前，未测速在后（保持原序）。 */
    fun sortedByLatency(entries: List<GatewayUiNodeEntry>): List<GatewayUiNodeEntry> =
        entries.sortedWith(
            compareBy<GatewayUiNodeEntry> { it.latencyMs == null }
                .thenBy { it.latencyMs ?: Int.MAX_VALUE },
        )

    /** 自动选最快：只在已测速节点里选；全未测速返回 null 不编造。 */
    fun pickAuto(entries: List<GatewayUiNodeEntry>): GatewayUiNodeEntry? =
        entries.filter { it.latencyMs != null }.minByOrNull { it.latencyMs!! }

    data class Result(val entry: GatewayUiNodeEntry?, val reason: String)

    /** 手动优先：手动模式且手动节点存在时绝不被自动覆盖。 */
    fun resolve(
        entries: List<GatewayUiNodeEntry>,
        mode: GatewaySelectionMode,
        manualNodeId: String?,
    ): Result {
        if (mode == GatewaySelectionMode.MANUAL) {
            val manual = entries.firstOrNull { it.id == manualNodeId }
            if (manual != null) return Result(manual, "手动选择（优先于自动）")
            return Result(
                pickAuto(entries),
                "手动节点已不存在，暂回退自动最快，请重新手动选择",
            )
        }
        val auto = pickAuto(entries)
        return if (auto != null) {
            Result(auto, "自动选最快（${auto.latencyLabel()}）")
        } else {
            Result(null, "尚无测速结果，自动选择未定（不编造最快节点）")
        }
    }
}

/** 订阅设置。URL 可能含令牌：toString/展示一律脱敏。 */
data class GatewaySubscriptionSettings(
    val url: String = "",
    val autoUpdate: Boolean = true,
    val intervalHours: Int = 24,
    val lastUpdatedAtMs: Long = 0L,
    val lastError: String? = null,
) {
    override fun toString(): String =
        "GatewaySubscriptionSettings(url=${maskedUrl()}, autoUpdate=$autoUpdate, " +
            "intervalHours=$intervalHours, lastUpdatedAtMs=$lastUpdatedAtMs)"

    fun validate(): String? {
        if (url.isBlank()) return "订阅链接为空"
        if (url.any { it.isWhitespace() || it.isISOControl() }) return "订阅链接含空白/控制字符"
        // 订阅链接常带令牌：https-only，明文 http 会让加密落盘失效。
        // 用 URI 解析校验 authority：字符串截取会把 user-info 当主机，
        // 既误判合法性，也会让脱敏展示泄露 user/secret。
        val uri = runCatching { java.net.URI(url) }.getOrNull()
        if (uri == null || uri.scheme != "https") {
            return "订阅链接须以 https:// 开头（明文 http 会泄露链接中的令牌）"
        }
        val host = uri.host
        if (host.isNullOrBlank() || !host.contains('.')) return "订阅链接主机无效"
        if (uri.port != -1 && uri.port !in 1..65535) return "订阅链接端口无效"
        // 间隔只在自动更新开启时校验：关着时留空/旧值不挡 URL 保存。
        if (autoUpdate && intervalHours !in 1..24 * 30) {
            return "自动更新间隔须在 1 小时到 30 天之间"
        }
        return null
    }

    /**
     * 只露协议+主机（+端口），user-info/路径/查询/片段（常含令牌）不展示。
     * URI 解析失败或无主机时只报已设置，绝不回显原文任何片段。
     */
    fun maskedUrl(): String {
        if (url.isBlank()) return "未设置"
        val uri = runCatching { java.net.URI(url) }.getOrNull()
        val scheme = uri?.scheme
        val host = uri?.host
        if (scheme.isNullOrEmpty() || host.isNullOrEmpty()) return "<已设置·已脱敏>"
        val hostText = if (host.contains(':')) "[$host]" else host
        val portText = if (uri.port != -1) ":${uri.port}" else ""
        return "$scheme://$hostText$portText/<已脱敏>"
    }

    fun isDue(nowMs: Long): Boolean {
        if (!autoUpdate || url.isBlank()) return false
        if (lastUpdatedAtMs <= 0L) return true
        return nowMs - lastUpdatedAtMs >= intervalHours.toLong() * 3_600_000L
    }
}

enum class GatewayUiRuleAction { DIRECT, NODE, REJECT }
enum class GatewayUiCustomRuleKind { DOMAIN, DOMAIN_SUFFIX, DOMAIN_KEYWORD, IP_CIDR }

data class GatewayUiCustomRule(
    val kind: GatewayUiCustomRuleKind,
    val value: String,
    val action: GatewayUiRuleAction,
) {
    fun toClashLine(): String {
        val kindText = when (kind) {
            GatewayUiCustomRuleKind.DOMAIN -> "DOMAIN"
            GatewayUiCustomRuleKind.DOMAIN_SUFFIX -> "DOMAIN-SUFFIX"
            GatewayUiCustomRuleKind.DOMAIN_KEYWORD -> "DOMAIN-KEYWORD"
            GatewayUiCustomRuleKind.IP_CIDR -> "IP-CIDR"
        }
        val actionText = when (action) {
            GatewayUiRuleAction.DIRECT -> "DIRECT"
            GatewayUiRuleAction.NODE -> "PROXY"
            GatewayUiRuleAction.REJECT -> "REJECT"
        }
        // 导出规范化：DOMAIN-SUFFIX 不带前导点（Clash 标准口径），
        // 已落盘的带点旧规则导出时同样去掉。
        val exportValue = if (kind == GatewayUiCustomRuleKind.DOMAIN_SUFFIX) {
            value.removePrefix(".")
        } else {
            value
        }
        return "$kindText,$exportValue,$actionText"
    }
}

data class GatewayUiRuleParseResult(
    val rules: List<GatewayUiCustomRule>,
    val errors: List<String>,
)

object GatewayUiCustomRules {
    /**
     * 解析 Clash 文本规则（每行一条，可带 "- " 前缀与 # 注释）：
     * DOMAIN/DOMAIN-SUFFIX/DOMAIN-KEYWORD/IP-CIDR,值,DIRECT|PROXY|REJECT。
     * PROXY 映射为走节点。坏行逐行报错，不静默吞、不整单丢弃好行。
     */
    fun parse(text: String): GatewayUiRuleParseResult {
        val rules = mutableListOf<GatewayUiCustomRule>()
        val errors = mutableListOf<String>()
        text.lines().forEachIndexed { index, rawLine ->
            val lineNo = index + 1
            var line = rawLine.trim()
            if (line.isEmpty() || line.startsWith("#") || line.startsWith("//")) {
                return@forEachIndexed
            }
            if (line.startsWith("- ")) line = line.removePrefix("- ").trim()
            val parts = line.split(',').map { it.trim() }
            if (parts.size != 3) {
                errors += "第${lineNo}行：须为 类型,值,动作 三段"
                return@forEachIndexed
            }
            if (parts[0].uppercase() == "IP-CIDR6") {
                errors += "第${lineNo}行：IP-CIDR6 暂不支持（只支持 IPv4 的 IP-CIDR）"
                return@forEachIndexed
            }
            val kind = when (parts[0].uppercase()) {
                "DOMAIN" -> GatewayUiCustomRuleKind.DOMAIN
                "DOMAIN-SUFFIX", "SUFFIX" -> GatewayUiCustomRuleKind.DOMAIN_SUFFIX
                "DOMAIN-KEYWORD", "KEYWORD" -> GatewayUiCustomRuleKind.DOMAIN_KEYWORD
                "IP-CIDR" -> GatewayUiCustomRuleKind.IP_CIDR
                else -> {
                    errors += "第${lineNo}行：未知规则类型 ${parts[0]}"
                    return@forEachIndexed
                }
            }
            // DOMAIN-SUFFIX 前导点规范化去掉，存储/导出均为标准口径。
            val value = parts[1].lowercase().let {
                if (kind == GatewayUiCustomRuleKind.DOMAIN_SUFFIX) {
                    it.removePrefix(".")
                } else {
                    it
                }
            }
            val valueError = validateValue(kind, value)
            if (valueError != null) {
                errors += "第${lineNo}行：$valueError"
                return@forEachIndexed
            }
            val action = when (parts[2].uppercase()) {
                "DIRECT" -> GatewayUiRuleAction.DIRECT
                "PROXY", "NODE" -> GatewayUiRuleAction.NODE
                "REJECT" -> GatewayUiRuleAction.REJECT
                else -> {
                    errors += "第${lineNo}行：未知动作 ${parts[2]}（DIRECT/PROXY/REJECT）"
                    return@forEachIndexed
                }
            }
            rules += GatewayUiCustomRule(kind, value, action)
        }
        return GatewayUiRuleParseResult(rules, errors)
    }

    private fun validateValue(kind: GatewayUiCustomRuleKind, value: String): String? {
        if (value.isBlank() || value.any { it.isWhitespace() || it.isISOControl() }) {
            return "规则值为空或含空白"
        }
        return when (kind) {
            GatewayUiCustomRuleKind.DOMAIN, GatewayUiCustomRuleKind.DOMAIN_SUFFIX -> {
                val v = value.removePrefix(".")
                if (!v.contains('.') || v.startsWith(".") || v.endsWith(".") ||
                    v.contains('/') || v.contains('*')
                ) "域名无效" else null
            }
            GatewayUiCustomRuleKind.DOMAIN_KEYWORD ->
                if (value.contains('/')) "关键词不能含 /" else null
            GatewayUiCustomRuleKind.IP_CIDR -> {
                val seg = value.split('/')
                if (seg.size != 2) return "IP-CIDR 须为 地址/前缀长度"
                val prefix = seg[1].toIntOrNull() ?: return "IP-CIDR 前缀长度无效"
                val ip = parseIpv4(seg[0]) ?: return "IP-CIDR 只支持 IPv4 地址"
                if (prefix !in 0..32) "IP-CIDR 前缀长度须在 0..32" else null
            }
        }
    }

    fun export(rules: List<GatewayUiCustomRule>): String =
        rules.joinToString("\n") { it.toClashLine() }

    /** 自定义规则优先级最高：按列表顺序首个命中即生效。 */
    fun match(hostOrIp: String, rules: List<GatewayUiCustomRule>): GatewayUiCustomRule? {
        val host = hostOrIp.trim().lowercase().removeSuffix(".")
        if (host.isEmpty()) return null
        return rules.firstOrNull { rule ->
            when (rule.kind) {
                GatewayUiCustomRuleKind.DOMAIN -> host == rule.value
                GatewayUiCustomRuleKind.DOMAIN_SUFFIX -> {
                    val suffix = rule.value.removePrefix(".")
                    host == suffix || host.endsWith(".$suffix")
                }
                GatewayUiCustomRuleKind.DOMAIN_KEYWORD -> host.contains(rule.value)
                GatewayUiCustomRuleKind.IP_CIDR -> ipv4InCidr(host, rule.value)
            }
        }
    }

    internal fun parseIpv4(text: String): IntArray? {
        val parts = text.split('.')
        if (parts.size != 4) return null
        val out = IntArray(4)
        for ((i, p) in parts.withIndex()) {
            val v = p.toIntOrNull() ?: return null
            if (v !in 0..255 || (p.length > 1 && p.startsWith("0"))) return null
            out[i] = v
        }
        return out
    }

    private fun ipv4InCidr(ipText: String, cidr: String): Boolean {
        val ip = parseIpv4(ipText) ?: return false
        val seg = cidr.split('/')
        if (seg.size != 2) return false
        val base = parseIpv4(seg[0]) ?: return false
        val prefix = seg[1].toIntOrNull() ?: return false
        if (prefix !in 0..32) return false
        fun toLong(a: IntArray): Long =
            (a[0].toLong() shl 24) or (a[1].toLong() shl 16) or
                (a[2].toLong() shl 8) or a[3].toLong()
        if (prefix == 0) return true
        val mask = (0xFFFFFFFFL shl (32 - prefix)) and 0xFFFFFFFFL
        return (toLong(ip) and mask) == (toLong(base) and mask)
    }
}

/** 内置规则集开关（规则引擎本体由 B 模块整合；豆包直连锁定开）。 */
data class GatewayRuleToggles(
    val cnDirect: Boolean = true,
    val foreignNode: Boolean = true,
    val adBlock: Boolean = false,
    val doubaoDirect: Boolean = true,
)

data class GatewayUiMatchedRule(
    val host: String,
    val action: GatewayUiRuleAction,
    val source: String,
    val ruleText: String,
) {
    fun line(): String = "$host -> ${action.name}（$source：$ruleText）"
}

object GatewayRouteExplain {
    /**
     * 命中解释（诊断用）：与运行时同一判定
     * [GatewayB2RoutePolicy.decideWithHit]，含已保存规则开关
     * （国内/国外/广告）与 bypass 先行；诊断不得另算一套假命中。
     */
    fun explain(
        host: String,
        settings: GatewayRuleSettings,
    ): GatewayUiMatchedRule {
        val h = GatewayRules.normalizeHost(host)
        val (route, hit) = GatewayB2RoutePolicy.decideWithHit(h, settings)
        val action = when (route) {
            GatewayRoute.BYPASS, GatewayRoute.DOUBAO_DIRECT,
            GatewayRoute.DIRECT -> GatewayUiRuleAction.DIRECT
            GatewayRoute.NODE -> GatewayUiRuleAction.NODE
            GatewayRoute.REJECT -> GatewayUiRuleAction.REJECT
        }
        val source = when {
            hit.startsWith("custom:") -> "自定义规则（最高优先）"
            hit.startsWith("builtin:bypass") -> "内置绕过"
            hit.startsWith("builtin:bytedance-direct") -> "内置直连"
            hit.startsWith("builtin:ad-block") -> "广告拦截"
            hit.startsWith("builtin:cn-direct") -> "国内直连规则"
            hit.startsWith("builtin:foreign-node") -> "国外节点规则"
            else -> "内置默认"
        }
        return GatewayUiMatchedRule(h, action, source, hit)
    }

    /** 兼容旧调用：UI 规则转运行时规则后同口径判定（默认开关）。 */
    fun explain(
        host: String,
        customRules: List<GatewayUiCustomRule>,
    ): GatewayUiMatchedRule = explain(
        host,
        GatewayRuleSettings(
            customRules = customRules.map { rule ->
                GatewayCustomRule(
                    type = GatewayRuleType.valueOf(rule.kind.name),
                    value = rule.value,
                    action = GatewayRuleAction.valueOf(rule.action.name),
                )
            },
        ),
    )
}

/** 节点切换记录（自动/手动/故障切换/保存重启都留痕，封顶防无限增长）。 */
data class GatewayUiSwitchRecord(
    val atMs: Long,
    val fromLabel: String,
    val toLabel: String,
    val reason: String,
) {
    fun line(): String = "$fromLabel -> $toLabel（$reason）"
}

object GatewaySwitchHistory {
    const val CAP = 50
    fun append(
        history: List<GatewayUiSwitchRecord>,
        record: GatewayUiSwitchRecord,
    ): List<GatewayUiSwitchRecord> = (history + record).takeLast(CAP)
}

/** 保存合并：空密钥字段保留已存值（同类型才保留，换类型不串用）。 */
object GatewaySaveMerge {
    data class Result(val node: GatewayNodeConfig, val preservedFields: List<String>)

    fun mergeSecrets(
        existing: GatewayNodeConfig?,
        edited: GatewayNodeConfig,
    ): Result {
        if (existing == null || existing.type != edited.type) {
            return Result(edited, emptyList())
        }
        val preserved = mutableListOf<String>()
        fun keep(name: String, new: String, old: String): String =
            if (new.isBlank() && old.isNotBlank()) {
                preserved += name
                old
            } else {
                new
            }
        val merged = edited.copy(
            password = keep("AnyTLS 密码", edited.password, existing.password),
            uuid = keep("UUID", edited.uuid, existing.uuid),
            realityPublicKey = keep(
                "REALITY public key", edited.realityPublicKey, existing.realityPublicKey,
            ),
            shortId = keep("REALITY short id", edited.shortId, existing.shortId),
        )
        return Result(merged, preserved)
    }

    /** 空订阅链接保留已存链接（与空密码保留同口径）。 */
    fun mergeSubscriptionUrl(existingUrl: String, editedUrl: String): String =
        if (editedUrl.isBlank()) existingUrl else editedUrl.trim()
}

/** 保存后生效计划：网关开着就自动重启内核，关着则开启时生效。 */
object GatewaySavePlan {
    data class Plan(val restartCore: Boolean, val message: String)

    fun plan(enabled: Boolean): Plan = if (enabled) {
        Plan(true, "已保存，正在自动重启内核生效（无需手动开关）")
    } else {
        Plan(false, "已保存，网关当前关闭，开启时按新配置生效")
    }
}

/** 内核真实错误透出：分类 + 保留原文（脱敏后），不只写「上游失败」。 */
object GatewayCoreError {
    enum class Category(val label: String) {
        CERT_VERIFY("证书校验失败"),
        AUTH("认证失败"),
        DNS("DNS 解析失败"),
        TIMEOUT("连接超时"),
        REFUSED("连接被拒绝"),
        SOCKS("本地内核 SOCKS 失败"),
        UNKNOWN("内核/上游错误"),
    }

    fun classify(raw: String?): Category {
        val text = (raw ?: "").lowercase()
        return when {
            text.contains("certificate") || text.contains("x509") ||
                text.contains("tls verify") || text.contains("verify failed") ||
                text.contains("self-signed") || text.contains("self signed") ->
                Category.CERT_VERIFY
            text.contains("auth") || text.contains("password") ||
                text.contains("unauthorized") || text.contains("407") ->
                Category.AUTH
            text.contains("unknownhost") || text.contains("no such host") ||
                text.contains("dns") || text.contains("name resolution") ->
                Category.DNS
            text.contains("timeout") || text.contains("timed out") ->
                Category.TIMEOUT
            text.contains("connection refused") || text.contains("econnrefused") ->
                Category.REFUSED
            text.contains("socks") -> Category.SOCKS
            else -> Category.UNKNOWN
        }
    }

    /** 脱敏：已知密钥值与 password=/token= 形态一律抹掉，原文其余保留。 */
    fun sanitize(raw: String?, secrets: Collection<String> = emptyList()): String {
        var text = (raw ?: "").trim()
        if (text.isEmpty()) return "-"
        for (secret in secrets) {
            when {
                secret.length >= 4 -> text = text.replace(secret, "<redacted>")
                secret.isNotEmpty() -> {
                    // 短密钥（短 short id/短密码）按整词打码，避免裸值
                    // 进诊断；整词边界防止误伤含该子串的普通词。
                    text = Regex(
                        "(?<![A-Za-z0-9_-])" + Regex.escape(secret) +
                            "(?![A-Za-z0-9_-])",
                    ).replace(text, "<redacted>")
                }
            }
        }
        text = Regex(
            "(?i)(password|token|uuid|public_key|short[-_ ]?id)\\s*[:=]\\s*\\S+",
        ).replace(text) { "${it.groupValues[1]}=<redacted>" }
        return text.take(500)
    }

    fun display(raw: String?, secrets: Collection<String> = emptyList()): String {
        if (raw.isNullOrBlank()) return "-"
        return "${classify(raw).label}：${sanitize(raw, secrets)}"
    }
}

object GatewayUiCopy {
    const val SKIP_CERT_VERIFY_RISK =
        "跳过 TLS 证书校验有风险：连接可能被中间人冒充、流量可被窃听或篡改。" +
            "仅当机场节点使用自签证书且你确认来源可信时才开；能校验就保持校验。"
    const val TUN_NOTE =
        "TUN 全局模式需系统 VPN 权限（VpnService），开启后全部 App 流量经网关。" +
            "TUN 宿主由 C 模块整合接线；未接线前此处只保存设置，不冒充已全局生效。"
    const val SUBSCRIPTION_NOTE =
        "订阅链接可能含令牌，加密保存且不回显。节点解析/拉取由 A 模块整合接线；" +
            "更新失败保留旧节点，不清空。"
    const val IOS_NOTE =
        "iOS 无 B2 网关、TUN 需付费 Network Extension，本页为安卓形态；" +
            "iOS App 内网关见 E 模块。"
}

/**
 * 整合接线钩子：A（订阅拉取/节点列表）、C（TUN 宿主）整合时注册。
 * 未注册时 UI 如实显示待接线，绝不伪造成功。
 */
object GatewaySubIntegration {
    /** 入参订阅 URL，返回错误文案或 null（成功）。 */
    @Volatile var subscriptionImporter: ((String) -> String?)? = null
    /** A 提供的订阅节点列表（不含密钥的展示项）。 */
    @Volatile var nodeEntriesProvider: (() -> List<GatewayUiNodeEntry>)? = null
    /** 入参 TUN 开关，返回错误文案或 null（成功）。 */
    @Volatile var tunApplier: ((Boolean) -> String?)? = null
}

/**
 * TUN 开关切换裁定（纯逻辑，UI 只执行裁定）：
 * - 宿主未接线（applierPresent=false）：只保存设置，不冒充已生效；
 * - 宿主应用成功：保存新状态；
 * - 宿主应用失败/抛错：回滚到切换前状态，绝不让界面/存储冒充已开，
 *   切换记录记为失败而非成功切换。
 */
object GatewayTunToggle {
    data class Outcome(
        /** 裁定后应保存/显示的 tunEnabled。 */
        val tunEnabled: Boolean,
        val status: String,
        /** 切换记录原因；失败时为失败原因（不记成功切换）。 */
        val recordReason: String,
        val applied: Boolean,
    )

    fun resolve(
        previous: Boolean,
        requested: Boolean,
        applierPresent: Boolean,
        applierError: String?,
    ): Outcome = when {
        !applierPresent -> Outcome(
            tunEnabled = requested,
            status = "TUN 设置已保存；宿主待 C 模块整合接线，当前不冒充已全局生效",
            recordReason = "用户切换 TUN（宿主未接线，仅保存设置）",
            applied = false,
        )
        applierError != null -> Outcome(
            tunEnabled = previous,
            status = "TUN ${if (requested) "开启" else "关闭"}失败：$applierError" +
                "（已回滚为${if (previous) "开" else "关"}）",
            recordReason = "TUN ${if (requested) "开启" else "关闭"}失败：$applierError，已回滚",
            applied = false,
        )
        else -> Outcome(
            tunEnabled = requested,
            status = "TUN 已${if (requested) "开启" else "关闭"}",
            recordReason = "用户切换 TUN",
            applied = true,
        )
    }
}

/** D 模块全部设置状态（加密落盘；toString 不露订阅 URL）。 */
data class GatewaySubUiState(
    val selectionMode: GatewaySelectionMode = GatewaySelectionMode.AUTO,
    val manualNodeId: String? = null,
    val subscription: GatewaySubscriptionSettings = GatewaySubscriptionSettings(),
    val customRulesText: String = "",
    val ruleToggles: GatewayRuleToggles = GatewayRuleToggles(),
    val tunEnabled: Boolean = false,
    val switchHistory: List<GatewayUiSwitchRecord> = emptyList(),
) {
    override fun toString(): String =
        "GatewaySubUiState(mode=$selectionMode, manualNodeId=$manualNodeId, " +
            "subscription=$subscription, tunEnabled=$tunEnabled, " +
            "history=${switchHistory.size})"

    fun toJson(): String {
        val history = JSONArray()
        switchHistory.forEach {
            history.put(
                JSONObject().put("atMs", it.atMs).put("from", it.fromLabel)
                    .put("to", it.toLabel).put("reason", it.reason),
            )
        }
        return JSONObject()
            .put("selectionMode", selectionMode.name)
            .put("manualNodeId", manualNodeId ?: JSONObject.NULL)
            .put(
                "subscription",
                JSONObject().put("url", subscription.url)
                    .put("autoUpdate", subscription.autoUpdate)
                    .put("intervalHours", subscription.intervalHours)
                    .put("lastUpdatedAtMs", subscription.lastUpdatedAtMs)
                    .put("lastError", subscription.lastError ?: JSONObject.NULL),
            )
            .put("customRulesText", customRulesText)
            .put(
                "ruleToggles",
                JSONObject().put("cnDirect", ruleToggles.cnDirect)
                    .put("foreignNode", ruleToggles.foreignNode)
                    .put("adBlock", ruleToggles.adBlock)
                    .put("doubaoDirect", ruleToggles.doubaoDirect),
            )
            .put("tunEnabled", tunEnabled)
            .put("switchHistory", history)
            .toString()
    }

    companion object {
        fun fromJson(text: String): GatewaySubUiState? = runCatching {
            val o = JSONObject(text)
            val sub = o.optJSONObject("subscription") ?: JSONObject()
            val toggles = o.optJSONObject("ruleToggles") ?: JSONObject()
            val historyArray = o.optJSONArray("switchHistory") ?: JSONArray()
            val history = (0 until historyArray.length()).map { i ->
                val h = historyArray.getJSONObject(i)
                GatewayUiSwitchRecord(
                    atMs = h.optLong("atMs"),
                    fromLabel = h.optString("from"),
                    toLabel = h.optString("to"),
                    reason = h.optString("reason"),
                )
            }
            GatewaySubUiState(
                selectionMode = runCatching {
                    GatewaySelectionMode.valueOf(o.optString("selectionMode", "AUTO"))
                }.getOrDefault(GatewaySelectionMode.AUTO),
                // AOSP org.json 对 JSONObject.NULL 的 optString 返回字符串
                // "null" 而非 ""，必须先 isNull 判断（仓库惯例），否则手动
                // 选择重启后丢失、订阅区挂假错误。
                manualNodeId = if (o.isNull("manualNodeId")) null
                else o.optString("manualNodeId").ifBlank { null },
                subscription = GatewaySubscriptionSettings(
                    url = sub.optString("url"),
                    autoUpdate = sub.optBoolean("autoUpdate", true),
                    intervalHours = sub.optInt("intervalHours", 24),
                    lastUpdatedAtMs = sub.optLong("lastUpdatedAtMs"),
                    lastError = if (sub.isNull("lastError")) null
                    else sub.optString("lastError").ifBlank { null },
                ),
                customRulesText = o.optString("customRulesText"),
                ruleToggles = GatewayRuleToggles(
                    cnDirect = toggles.optBoolean("cnDirect", true),
                    foreignNode = toggles.optBoolean("foreignNode", true),
                    adBlock = toggles.optBoolean("adBlock", false),
                    doubaoDirect = toggles.optBoolean("doubaoDirect", true),
                ),
                tunEnabled = o.optBoolean("tunEnabled", false),
                switchHistory = history,
            )
        }.getOrNull()
    }
}

/** 设置存储：整体 JSON 经 AndroidKeyStore AES-GCM 加密（订阅 URL 含令牌）。 */
object GatewaySubUiStore {
    private const val PREFS = "gateway_sub_ui"
    private const val KEY_STATE = "state_enc"
    private const val KEY_ALIAS = "wherevercode-gateway-sub-ui"

    fun load(context: Context): GatewaySubUiState {
        val packed = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_STATE, null) ?: return GatewaySubUiState()
        return runCatching {
            val raw = Base64.decode(packed, Base64.NO_WRAP)
            val iv = raw.copyOfRange(0, 12)
            val ct = raw.copyOfRange(12, raw.size)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, iv))
            GatewaySubUiState.fromJson(String(cipher.doFinal(ct), Charsets.UTF_8))
        }.getOrNull() ?: GatewaySubUiState()
    }

    fun save(context: Context, state: GatewaySubUiState) {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key())
        val packed = Base64.encodeToString(
            cipher.iv + cipher.doFinal(state.toJson().toByteArray(Charsets.UTF_8)),
            Base64.NO_WRAP,
        )
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString(KEY_STATE, packed).apply()
    }

    private fun key(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getEntry(KEY_ALIAS, null) as? KeyStore.SecretKeyEntry)?.let {
            return it.secretKey
        }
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

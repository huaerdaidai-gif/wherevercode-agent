package wherevercode.agent.core.gateway

/**
 * 网关形态二（安卓 TUN 全局模式）shoes 配置渲染，纯逻辑、无 Android 依赖。
 *
 * 与形态一（[GatewayB2CoreConfig]，SOCKS 入站 -> 节点出站）的关系：
 * 同一钉版内核 cfal/shoes v0.3.8、同一节点出站形态（AnyTLS = tls 套
 * anytls；VLESS+REALITY = reality 套 vless），只是入站换成 TUN 设备
 * fd，全手机流量经 VpnService 进内核按同一套规则分流。
 *
 * 查证结论（2026-12-24，只读公开文档/release notes，详见交付报告）：
 * - 现行上游文档（shoes-rs.github.io/config/tun/）明确有 TUN 入站：
 *   `device_fd`（Android VpnService / iOS NEPacketTunnelProvider）、
 *   `mtu`、`tcp_enabled`/`udp_enabled`/`icmp_enabled`、`dns_hijack`、
 *   `packet_information`（Android 默认 false）、`resource_limits`、
 *   `rules`；rules 文档明确 `sniff: true` 可加在 TUN 配置上，用 TLS
 *   SNI / HTTP Host 命中域名规则；`conditions` 类型化谓词
 *   （domain/domain_suffix/domain_keyword/ip_cidr/any_destination）
 *   与 `action: allow|block`、`client_chain`（含 `type: direct`）均为
 *   现行文档形态。v0.3.8 release notes 亦多次提及 TUN
 *   （resource_limits.tcp_buffer_size 默认值、TUN UDP 队列），
 *   `conditions` 在其上一版 release notes 中已加入。
 * - 未证实：钉版 v0.3.8 的静态 musl CLI 二进制（现以 libshoes.so
 *   形式 exec 的那份）是否编入 TUN 入站、且 `device_fd` 在 exec
 *   子进程形态下可用。上游移动端正路是 JNI 嵌入
 *   （aarch64-linux-android `--lib` + com.shoesproxy.ShoesNative
 *   protect 回调），与现 exec 二进制形态不同。本渲染按现行文档
 *   形态写，真机验证点：先用钉版二进制对渲染结果跑
 *   `libshoes.so check <config.yaml>`（上游 CLI 有 check 子命令），
 *   再验 fd 继承与真实流量；未验通前不得宣称 TUN 已通。
 *
 * 分流顺序（shoes rules 首命中，与 [GatewayRuleEngine] 同口径）：
 *  1. 私网/环回/链路本地/CGNAT 字面 IP 直连（局域网、tailnet 网段
 *     不送节点；形态一 BYPASS 的 TUN 对应物）；
 *  2. 用户规则（[userRules]，按列表顺序，DIRECT/NODE/REJECT）；
 *  3. 广告 REJECT（[adBlock] 开时，[GatewayBuiltinRules.adSuffixes]）；
 *  4. 豆包/字节系直连（[GatewayBuiltinRules.doubaoDirect]）；
 *  5. 国内主流域名直连（[GatewayBuiltinRules.chinaDirectSuffixes]，
 *     含单标签 `cn`）；
 *  6. 其余全部（any_destination）走节点 client_chain。
 * 没有直连兜底规则：节点不可用时连接在内核内失败（fail-closed），
 * 绝不降级直连。域名规则在 TUN 下靠 `sniff: true` 的 SNI/Host
 * 命中（目标是 IP 字面量时）；嗅探失败/无 SNI（如 ECH、纯 IP
 * 连接）则域名规则不命中、落到第 6 条走节点——豆包流量在该情形
 * 会误走节点（慢/可能被节点侧拒），不会误直连境外，方向安全。
 * UDP/QUIC 无 SNI 嗅探（上游明示 sniff 只管 TCP），QUIC 流量按
 * IP 规则落第 6 条走节点 UDP；豆包 QUIC 因此走节点而非直连，
 * 真机须验豆包 App 体验，必要时对豆包 IP 段补 IP_CIDR 直连规则
 * 或在规则层对 UDP 443 做处置（本渲染不擅自 REJECT QUIC）。
 */
object GatewayTunConfig {

    /** TUN 接口 MTU，与 GatewayTunService Builder.setMtu 保持一致。 */
    const val MTU = 1500

    /**
     * 私网等字面 IP 直连网段。含 100.64.0.0/10（CGNAT/tailnet）：
     * TUN 开启时系统同时只能有一个 VPN，Tailscale 已被顶掉，
     * tailnet 本就不可达；直连规则只是保证这类目标不被送去节点。
     */
    private val privateCidrs = listOf(
        "127.0.0.0/8",
        "10.0.0.0/8",
        "172.16.0.0/12",
        "192.168.0.0/16",
        "169.254.0.0/16",
        "100.64.0.0/10",
        "224.0.0.0/4",
        "::1/128",
        "fe80::/10",
        "fc00::/7",
    )

    /**
     * 渲染 TUN 入站配置（YAML 数组，单条 TUN 入站）。
     *
     * @param node 已选节点；[GatewayNodeConfig.validate] 不通过直接抛
     *   [IllegalArgumentException]（fail-closed，绝不渲染直连兜底）。
     * @param deviceFd VpnService.Builder.establish() 得到的 TUN fd
     *   编号；子进程须以同一编号继承到该 fd（见 GatewayTunService
     *   关于 CLOEXEC/继承的未证实说明）。
     * @param userRules 用户规则，顺序即优先级；非法规则值抛异常，
     *   不静默跳过（跳过一条 REJECT/DIRECT 会悄悄改变分流语义）。
     * @param adBlock 是否启用内置广告 REJECT。
     */
    fun renderTunConfig(
        node: GatewayNodeConfig,
        deviceFd: Int,
        userRules: List<GatewayCustomRule>,
        adBlock: Boolean,
    ): String {
        require(deviceFd >= 0) { "TUN device_fd 无效: $deviceFd" }
        node.validate()?.let { throw IllegalArgumentException("节点配置无效: $it") }

        val lines = mutableListOf<String>()
        lines += "# WhereverCode gateway TUN (form 2). Generated; contains node secrets, keep 0600."
        lines += "- device_fd: $deviceFd"
        lines += "  mtu: $MTU"
        lines += "  tcp_enabled: true"
        lines += "  udp_enabled: true"
        lines += "  icmp_enabled: true"
        // 拦截 TCP/UDP 53，独立于 fake-IP；DNS 不经系统解析器直连泄漏。
        // 未证实点：exec musl 二进制在安卓上劫持后用何上游解析
        // （无 /etc/resolv.conf、不用 bionic resolver），真机须验。
        lines += "  dns_hijack: true"
        // 域名规则靠 SNI/Host 嗅探命中（TUN 目标为 IP 字面量）。
        lines += "  sniff: true"
        // Android VpnService fd 无 4 字节 packet-information 头；
        // 上游默认即 false，显式写明防跨平台默认值漂移。
        lines += "  packet_information: false"
        // 移动端内存上界：v0.3.8 默认 tcp_buffer_size 128KiB，
        // 每条 TCP 流四缓冲共 512KiB；压到 32KiB 并给总预算/连接数
        // 上限，防全手机流量把 App 进程内存打爆被系统杀。
        lines += "  resource_limits:"
        lines += "    tcp_buffer_size: 32768"
        lines += "    tcp_memory_bytes: 33554432"
        lines += "    max_tcp_connections: 256"
        lines += "    max_udp_sessions: 1024"
        lines += "  rules:"

        // 1. 私网字面 IP 直连。
        lines += ruleLines(
            predicate = "ip_cidr",
            values = privateCidrs,
            action = GatewayRuleAction.DIRECT,
            node = node,
        )
        // 2. 用户规则（顺序即优先级）。
        for (rule in userRules) {
            lines += userRuleLines(rule, node)
        }
        // 3. 广告 REJECT。
        if (adBlock) {
            lines += ruleLines(
                predicate = "domain_suffix",
                values = GatewayBuiltinRules.adSuffixes,
                action = GatewayRuleAction.REJECT,
                node = node,
            )
        }
        // 4. 豆包/字节系直连。
        lines += ruleLines(
            predicate = "domain_suffix",
            values = GatewayBuiltinRules.doubaoDirect.map { it.value },
            action = GatewayRuleAction.DIRECT,
            node = node,
        )
        // 5. 国内主流域名直连。
        lines += ruleLines(
            predicate = "domain_suffix",
            values = GatewayBuiltinRules.chinaDirectSuffixes,
            action = GatewayRuleAction.DIRECT,
            node = node,
        )
        // 6. 其余全部走节点。无直连兜底：节点挂 = 连接失败。
        lines += "    - conditions: {any_destination: true}"
        lines += "      action: allow"
        lines += nodeChainLines(node, indent = "      ")

        return lines.joinToString("\n") + "\n"
    }

    /** 一条 conditions 谓词规则（values 为 OR 备选）。 */
    private fun ruleLines(
        predicate: String,
        values: List<String>,
        action: GatewayRuleAction,
        node: GatewayNodeConfig,
    ): List<String> {
        require(values.isNotEmpty()) { "规则谓词 $predicate 值为空" }
        val lines = mutableListOf<String>()
        lines += "    - conditions:"
        // 长列表分行写 flow sequence，避免单行过长难排查。
        val quoted = values.map { q(it) }
        lines += "        $predicate: ["
        quoted.chunked(6).forEachIndexed { i, chunk ->
            val suffix = if (i == quoted.chunked(6).lastIndex) "" else ","
            lines += "          " + chunk.joinToString(", ") + suffix
        }
        lines += "        ]"
        lines += actionLines(action, node)
        return lines
    }

    /** 用户规则 -> shoes conditions 谓词，kind 一一对应。 */
    private fun userRuleLines(
        rule: GatewayCustomRule,
        node: GatewayNodeConfig,
    ): List<String> {
        val value = rule.value.trim().lowercase().trimEnd('.')
        require(value.isNotEmpty()) { "用户规则值为空: $rule" }
        require(value.none { it.isWhitespace() || it.isISOControl() }) {
            "用户规则值含空白/控制字符: $rule"
        }
        val predicate = when (rule.type) {
            GatewayRuleType.DOMAIN -> "domain"
            GatewayRuleType.DOMAIN_SUFFIX -> "domain_suffix"
            GatewayRuleType.DOMAIN_KEYWORD -> "domain_keyword"
            GatewayRuleType.IP_CIDR -> {
                require(isIpv4Cidr(value) || isIpv6Cidr(value)) {
                    "用户 IP_CIDR 规则无效: $rule"
                }
                "ip_cidr"
            }
        }
        return ruleLines(predicate, listOf(value), rule.action, node)
    }

    /** action 行 + 出站链（REJECT 无链；DIRECT 直连链；NODE 节点链）。 */
    private fun actionLines(
        action: GatewayRuleAction,
        node: GatewayNodeConfig,
    ): List<String> = when (action) {
        GatewayRuleAction.REJECT -> listOf("      action: block")
        GatewayRuleAction.DIRECT -> listOf(
            "      action: allow",
            "      client_chain:",
            "        protocol:",
            "          type: direct",
        )
        GatewayRuleAction.NODE -> listOf("      action: allow") +
            nodeChainLines(node, indent = "      ")
    }

    /**
     * 节点 client_chain，与形态一 [GatewayB2CoreConfig] 出站段同形，
     * 两处须同步维护（形态一改字段时此处同改，反之亦然）。
     */
    private fun nodeChainLines(
        node: GatewayNodeConfig,
        indent: String,
    ): List<String> {
        val head = listOf(
            indent + "client_chain:",
            indent + "  address: " + q("${node.server}:${node.port}"),
            indent + "  protocol:",
        )
        val outbound = when (node.type) {
            GatewayNodeType.VLESS_REALITY -> listOf(
                indent + "    type: reality",
                indent + "    public_key: " + q(node.realityPublicKey),
                indent + "    short_id: " + q(node.shortId),
                indent + "    sni_hostname: " + q(node.sni),
                indent + "    vision: ${node.flow == "xtls-rprx-vision"}",
                indent + "    protocol:",
                indent + "      type: vless",
                indent + "      user_id: " + q(node.uuid),
            )
            GatewayNodeType.ANYTLS -> listOf(
                indent + "    type: tls",
                indent + "    verify: ${node.tlsVerify}",
                indent + "    sni_hostname: " + q(node.sni),
                indent + "    protocol:",
                indent + "      type: anytls",
                // 与 GatewayB2CoreConfig 同写法，避免写入工具脱敏误伤。
                indent + "      password:" + " " + q(node.password),
                indent + "      udp_enabled: true",
            )
        }
        return head + outbound
    }

    private fun isIpv4Cidr(value: String): Boolean {
        val slash = value.indexOf('/')
        if (slash <= 0 || slash != value.lastIndexOf('/')) return false
        val prefix = value.substring(slash + 1).toIntOrNull() ?: return false
        if (prefix !in 0..32) return false
        val octets = value.substring(0, slash).split('.')
        return octets.size == 4 && octets.all { part ->
            part.isNotEmpty() && part.length <= 3 && part.all { it.isDigit() } &&
                !(part.length > 1 && part.startsWith("0")) &&
                part.toInt() in 0..255
        }
    }

    /** 粗验 IPv6 CIDR（完整校验交内核 check；此处只挡明显垃圾）。 */
    private fun isIpv6Cidr(value: String): Boolean {
        val slash = value.indexOf('/')
        if (slash <= 0 || slash != value.lastIndexOf('/')) return false
        val prefix = value.substring(slash + 1).toIntOrNull() ?: return false
        if (prefix !in 0..128) return false
        val addr = value.substring(0, slash)
        return addr.contains(':') &&
            addr.all { it in '0'..'9' || it in 'a'..'f' || it == ':' || it == '.' }
    }

    /** YAML 双引号字符串转义，与 GatewayB2CoreConfig.q 同口径。 */
    private fun q(v: String): String =
        "\"" + v.replace("\\", "\\\\").replace("\"", "\\\"")
            .replace("\n", "\\n").replace("\r", "\\r")
            .replace("\t", "\\t") + "\""
}

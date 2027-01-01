// WhereverCode Agent — iOS
//
// 网关形态一（App 内网关，不做 TUN、不交费）：与安卓 B2 同功能面
// 的纯逻辑层 —— 节点模型 / 订阅解析 / 地区识别 / 规则引擎 /
// 节点选择 / 订阅状态 / 路由判定 / 加载门 / 内核接口。
//
// 真阻塞（如实标注，不假装通）：iOS 仓内无 libshoes 内核打包
// （无 xcframework / SPM 依赖），AnyTLS / VLESS+REALITY 出站
// 内核缺失。因此「走节点」路由一律 fail-closed：
// GatewayB2RoutePolicy.resolve 在 kernelAvailable=false 时返回
// failClosedReason，GatewayB2MissingKernel.start 直接抛错，
// 绝不静默改直连。直连类路由（豆包字节系 / 国内精选 /
// 本机与平台域 bypass）与广告 REJECT 不依赖内核，可正常判定。
// 内核集成点是 GatewayB2OutboundKernel 协议：将来 shoes Rust
// static lib 打 xcframework 后实现该协议即可，纯逻辑与 UI 不动。
//
// 整块判定 Rust 优先：各生产判定入口先经 RustGateway
// （wc-gateway/wc-bindings/XCFramework），绑定失败回退本文件
// 旧 Swift 判定；SPM 纯逻辑构建无绑定恒走旧路径。
//
// 本文件只依赖 Foundation + Security，可进 SPM 纯逻辑 target
// （macOS swift test）与 Xcode App target 双端编译；不碰四腿
// WebSeat 共享引擎。密钥字段不进 description / 错误信息。

import Foundation
import Security

// MARK: - 节点模型（字段与安卓 GatewayNodeConfig 同名同义）

/// 节点协议类型。rawValue 与安卓 JSON 的 type 名一致，
/// 旧存量 JSON 无 type 字段时按 VLESS+REALITY 兼容。
public enum GatewayB2NodeType: String, Codable, Equatable, Sendable {
    case vlessReality = "VLESS_REALITY"
    case anyTLS = "ANYTLS"
}

/// 手填 / 订阅节点参数（无内置节点、无默认密钥）。
/// uuid / realityPublicKey / shortId / 密码不进 description。
public struct GatewayB2NodeConfig: Codable, Equatable, Sendable,
    CustomStringConvertible {
    public var server: String
    public var port: Int
    public var uuid: String
    public var realityPublicKey: String
    public var shortId: String
    public var sni: String
    public var flow: String
    /// 旧版手填本地 SOCKS 端口，仅保留 JSON 兼容，不作内核就绪依据。
    public var coreSocksPort: Int
    public var type: GatewayB2NodeType
    /// AnyTLS 密码认证（仅 type == .anyTLS 用；不进日志）。
    public var password: String
    /// AnyTLS 外层 TLS 证书校验，默认 true；自签节点须用户显式关。
    public var tlsVerify: Bool

    public init(
        server: String,
        port: Int,
        uuid: String = "",
        realityPublicKey: String = "",
        shortId: String = "",
        sni: String,
        flow: String = "xtls-rprx-vision",
        coreSocksPort: Int = 0,
        type: GatewayB2NodeType = .vlessReality,
        password: String = "",
        tlsVerify: Bool = true
    ) {
        self.server = server
        self.port = port
        self.uuid = uuid
        self.realityPublicKey = realityPublicKey
        self.shortId = shortId
        self.sni = sni
        self.flow = flow
        self.coreSocksPort = coreSocksPort
        self.type = type
        self.password = password
        self.tlsVerify = tlsVerify
    }

    private enum CodingKeys: String, CodingKey {
        case server, port, uuid, realityPublicKey, shortId, sni, flow
        case coreSocksPort, type, password, tlsVerify
    }

    public init(from decoder: Decoder) throws {
        let box = try decoder.container(keyedBy: CodingKeys.self)
        server = try box.decode(String.self, forKey: .server)
        port = try box.decode(Int.self, forKey: .port)
        uuid = try box.decodeIfPresent(String.self, forKey: .uuid) ?? ""
        realityPublicKey = try box.decodeIfPresent(
            String.self, forKey: .realityPublicKey) ?? ""
        shortId = try box.decodeIfPresent(String.self, forKey: .shortId) ?? ""
        sni = try box.decode(String.self, forKey: .sni)
        flow = try box.decodeIfPresent(String.self, forKey: .flow)
            ?? "xtls-rprx-vision"
        coreSocksPort = try box.decodeIfPresent(
            Int.self, forKey: .coreSocksPort) ?? 0
        // 未知 type 抛错（fail-closed），不猜协议。
        type = try box.decodeIfPresent(GatewayB2NodeType.self, forKey: .type)
            ?? .vlessReality
        password = try box.decodeIfPresent(String.self, forKey: .password) ?? ""
        tlsVerify = try box.decodeIfPresent(Bool.self, forKey: .tlsVerify) ?? true
    }

    public var description: String {
        "GatewayB2NodeConfig(type=\(type.rawValue), server=\(server), "
            + "port=\(port), sni=\(sni), flow=\(flow), "
            + "tlsVerify=\(tlsVerify), coreSocksPort=\(coreSocksPort), "
            + "uuid=<redacted>, realityPublicKey=<redacted>, "
            + "shortId=<redacted>, password=<redacted>)"
    }

    /// 校验失败返回中文原因（不含密钥原文），通过返回 nil。
    public func validate() -> String? {
        if let rust = RustGateway.validateNode(self) { return rust }
        if server.isEmpty || server.contains(" ") || server.contains("/") {
            return "节点 server 无效"
        }
        if !(1...65535).contains(port) { return "节点 port 无效" }
        if sni.isEmpty || sni.contains(" ") || sni.contains("/") {
            return type == .anyTLS ? "AnyTLS SNI 无效" : "REALITY SNI 无效"
        }
        if !(0...65535).contains(coreSocksPort) {
            return "本地内核 SOCKS 端口无效"
        }
        switch type {
        case .vlessReality:
            if UUID(uuidString: uuid) == nil { return "节点 UUID 无效" }
            if realityPublicKey.isEmpty { return "REALITY public key 为空" }
            let hexOK = !shortId.isEmpty && shortId.count % 2 == 0
                && shortId.allSatisfy { $0.isHexDigit }
            if !hexOK { return "REALITY short id 无效（须偶数位 hex）" }
            if !flow.isEmpty && flow != "xtls-rprx-vision" {
                return "flow 只支持 xtls-rprx-vision 或空"
            }
            return nil
        case .anyTLS:
            if password.isEmpty { return "AnyTLS 密码为空" }
            if password.unicodeScalars.contains(where: {
                CharacterSet.controlCharacters.contains($0)
            }) {
                return "AnyTLS 密码含控制字符"
            }
            return nil
        }
    }
}

/// 订阅里的一个节点：显示名 + 配置。地区由名字识别。
public struct GatewayB2SubscriptionNode: Codable, Equatable, Sendable {
    public var name: String
    public var config: GatewayB2NodeConfig

    public init(name: String, config: GatewayB2NodeConfig) {
        self.name = name
        self.config = config
    }

    public var region: String { GatewayB2Region.region(of: name) }
}

// MARK: - 地区识别

public enum GatewayB2Region {
    public static let other = "其他"

    /// 从节点名识别地区（国旗 > 关键词 > 大写/带分隔代码），
    /// 识别不了返回「其他」。代码匹配带字母边界，避免
    /// BUSINESS 里的 US 这类误报。
    public static func region(of name: String) -> String {
        if let rust = RustGateway.region(of: name) { return rust }
        let trimmed = name.trimmingCharacters(in: .whitespaces)
        if trimmed.isEmpty { return other }
        for (flag, region) in flagRegions where trimmed.contains(flag) {
            return region
        }
        let lower = trimmed.lowercased()
        for rule in rules
        where rule.keywords.contains(where: { lower.contains($0) }) {
            return rule.region
        }
        for rule in rules
        where rule.codes.contains(where: { codeMatches(trimmed, code: $0) }) {
            return rule.region
        }
        return other
    }

    private static func codeMatches(_ name: String, code: String) -> Bool {
        // 大写代码以非字母为界：JP-01、[HK]、SG 2。
        if name.range(
            of: "(?<![A-Za-z])\(code)(?![A-Za-z])",
            options: .regularExpression) != nil {
            return true
        }
        // 小写代码只认带分隔/数字形态：sg-01、jp_2。
        let lower = code.lowercased()
        return name.range(
            of: "(?<![A-Za-z])\(lower)(?=[-_ ]?[0-9]|[-_]|$)",
            options: .regularExpression) != nil
    }

    private struct Rule {
        let region: String
        let keywords: [String]
        let codes: [String]
    }

    private static let flagRegions: [(String, String)] = [
        ("🇯🇵", "日本"), ("🇭🇰", "香港"), ("🇸🇬", "新加坡"),
        ("🇺🇸", "美国"), ("🇰🇷", "韩国"), ("🇹🇼", "台湾"),
        ("🇩🇪", "德国"), ("🇬🇧", "英国"), ("🇫🇷", "法国"),
        ("🇳🇱", "荷兰"), ("🇨🇦", "加拿大"), ("🇦🇺", "澳大利亚"),
        ("🇨🇳", "中国"), ("🇮🇳", "印度"), ("🇹🇭", "泰国"),
        ("🇻🇳", "越南"), ("🇲🇾", "马来西亚"), ("🇮🇩", "印度尼西亚"),
        ("🇵🇭", "菲律宾"), ("🇨🇭", "瑞士"), ("🇸🇪", "瑞典"),
        ("🇪🇸", "西班牙"), ("🇮🇹", "意大利"), ("🇷🇺", "俄罗斯"),
        ("🇹🇷", "土耳其"), ("🇧🇷", "巴西"), ("🇳🇿", "新西兰"),
        ("🇮🇪", "爱尔兰"), ("🇵🇱", "波兰"), ("🇫🇮", "芬兰"),
        ("🇦🇹", "奥地利"), ("🇦🇪", "阿联酋"), ("🇿🇦", "南非"),
    ]

    // 关键词先于代码；具体城市/地区在前（香港先于中国）。
    private static let rules: [Rule] = [
        Rule(region: "日本", keywords: ["日本", "东京", "大阪", "名古屋", "福冈", "japan", "tokyo", "osaka", "nagoya", "fukuoka"], codes: ["JP"]),
        Rule(region: "香港", keywords: ["香港", "hong kong", "hongkong"], codes: ["HK"]),
        Rule(region: "新加坡", keywords: ["新加坡", "狮城", "singapore"], codes: ["SG"]),
        Rule(region: "台湾", keywords: ["台湾", "台北", "高雄", "taiwan", "taipei", "kaohsiung"], codes: ["TW"]),
        Rule(region: "韩国", keywords: ["韩国", "首尔", "南韩", "korea", "seoul"], codes: ["KR"]),
        Rule(region: "美国", keywords: ["美国", "洛杉矶", "纽约", "硅谷", "西雅图", "芝加哥", "达拉斯", "圣何塞", "凤凰城", "拉斯维加斯", "迈阿密", "波士顿", "休斯顿", "亚特兰大", "丹佛", "united states", "los angeles", "new york", "silicon valley", "seattle", "chicago", "dallas", "san jose", "phoenix", "las vegas", "miami", "boston", "houston", "atlanta", "denver", "austin", "indianapolis"], codes: ["US", "USA"]),
        Rule(region: "德国", keywords: ["德国", "法兰克福", "柏林", "慕尼黑", "germany", "frankfurt", "berlin", "munich"], codes: ["DE"]),
        Rule(region: "英国", keywords: ["英国", "伦敦", "united kingdom", "london"], codes: ["GB", "UK"]),
        Rule(region: "法国", keywords: ["法国", "巴黎", "france", "paris"], codes: ["FR"]),
        Rule(region: "荷兰", keywords: ["荷兰", "阿姆斯特丹", "netherlands", "amsterdam"], codes: ["NL"]),
        Rule(region: "加拿大", keywords: ["加拿大", "多伦多", "温哥华", "canada", "toronto", "vancouver"], codes: ["CA"]),
        Rule(region: "澳大利亚", keywords: ["澳大利亚", "澳洲", "悉尼", "墨尔本", "australia", "sydney", "melbourne"], codes: ["AU"]),
        Rule(region: "印度", keywords: ["印度", "孟买", "india", "mumbai"], codes: ["IN"]),
        Rule(region: "泰国", keywords: ["泰国", "曼谷", "thailand", "bangkok"], codes: ["TH"]),
        Rule(region: "越南", keywords: ["越南", "胡志明", "vietnam"], codes: ["VN"]),
        Rule(region: "马来西亚", keywords: ["马来西亚", "吉隆坡", "malaysia", "kuala lumpur"], codes: ["MY"]),
        Rule(region: "印度尼西亚", keywords: ["印度尼西亚", "印尼", "雅加达", "indonesia", "jakarta"], codes: ["ID"]),
        Rule(region: "菲律宾", keywords: ["菲律宾", "马尼拉", "philippines", "manila"], codes: ["PH"]),
        Rule(region: "瑞士", keywords: ["瑞士", "苏黎世", "switzerland", "zurich"], codes: ["CH"]),
        Rule(region: "瑞典", keywords: ["瑞典", "斯德哥尔摩", "sweden", "stockholm"], codes: ["SE"]),
        Rule(region: "西班牙", keywords: ["西班牙", "马德里", "spain", "madrid"], codes: ["ES"]),
        Rule(region: "意大利", keywords: ["意大利", "米兰", "italy", "milan"], codes: ["IT"]),
        Rule(region: "俄罗斯", keywords: ["俄罗斯", "莫斯科", "russia", "moscow"], codes: ["RU"]),
        Rule(region: "土耳其", keywords: ["土耳其", "伊斯坦布尔", "turkey", "istanbul"], codes: ["TR"]),
        Rule(region: "巴西", keywords: ["巴西", "圣保罗", "brazil", "sao paulo"], codes: ["BR"]),
        Rule(region: "墨西哥", keywords: ["墨西哥", "mexico"], codes: ["MX"]),
        Rule(region: "新西兰", keywords: ["新西兰", "奥克兰", "new zealand", "auckland"], codes: ["NZ"]),
        Rule(region: "爱尔兰", keywords: ["爱尔兰", "都柏林", "ireland", "dublin"], codes: ["IE"]),
        Rule(region: "波兰", keywords: ["波兰", "华沙", "poland", "warsaw"], codes: ["PL"]),
        Rule(region: "芬兰", keywords: ["芬兰", "赫尔辛基", "finland", "helsinki"], codes: ["FI"]),
        Rule(region: "挪威", keywords: ["挪威", "奥斯陆", "norway", "oslo"], codes: ["NO"]),
        Rule(region: "丹麦", keywords: ["丹麦", "哥本哈根", "denmark", "copenhagen"], codes: ["DK"]),
        Rule(region: "奥地利", keywords: ["奥地利", "维也纳", "austria", "vienna"], codes: ["AT"]),
        Rule(region: "比利时", keywords: ["比利时", "布鲁塞尔", "belgium", "brussels"], codes: ["BE"]),
        Rule(region: "葡萄牙", keywords: ["葡萄牙", "里斯本", "portugal", "lisbon"], codes: ["PT"]),
        Rule(region: "希腊", keywords: ["希腊", "雅典", "greece", "athens"], codes: ["GR"]),
        Rule(region: "捷克", keywords: ["捷克", "布拉格", "czech", "prague"], codes: ["CZ"]),
        Rule(region: "匈牙利", keywords: ["匈牙利", "布达佩斯", "hungary", "budapest"], codes: ["HU"]),
        Rule(region: "罗马尼亚", keywords: ["罗马尼亚", "布加勒斯特", "romania", "bucharest"], codes: ["RO"]),
        Rule(region: "保加利亚", keywords: ["保加利亚", "索非亚", "bulgaria", "sofia"], codes: ["BG"]),
        Rule(region: "乌克兰", keywords: ["乌克兰", "基辅", "ukraine", "kyiv", "kiev"], codes: ["UA"]),
        Rule(region: "以色列", keywords: ["以色列", "特拉维夫", "israel", "tel aviv"], codes: ["IL"]),
        Rule(region: "阿联酋", keywords: ["阿联酋", "迪拜", "dubai"], codes: ["AE"]),
        Rule(region: "南非", keywords: ["南非", "约翰内斯堡", "south africa", "johannesburg"], codes: ["ZA"]),
        Rule(region: "阿根廷", keywords: ["阿根廷", "布宜诺斯艾利斯", "argentina", "buenos aires"], codes: ["AR"]),
        Rule(region: "智利", keywords: ["智利", "圣地亚哥", "chile", "santiago"], codes: ["CL"]),
        Rule(region: "哥伦比亚", keywords: ["哥伦比亚", "波哥大", "colombia", "bogota"], codes: ["CO"]),
        Rule(region: "秘鲁", keywords: ["秘鲁", "利马", "peru", "lima"], codes: ["PE"]),
        Rule(region: "中国", keywords: ["中国", "北京", "上海", "广州", "深圳", "china", "beijing", "shanghai", "guangzhou", "shenzhen"], codes: ["CN"]),
    ]
}

// MARK: - 订阅解析（base64 / anytls:// / vless:// reality / Clash YAML）

public struct GatewayB2SubscriptionParseResult: Equatable, Sendable {
    public var nodes: [GatewayB2SubscriptionNode]
    /// 逐条错误（脱敏：不回显密码 / uuid / public-key 原文）。
    public var errors: [String]
    public init(nodes: [GatewayB2SubscriptionNode], errors: [String]) {
        self.nodes = nodes
        self.errors = errors
    }
}

/// 纯逻辑订阅解析，与安卓 GatewaySubscriptionParser 同口径：
/// base64 全文（标准/urlsafe、缺 padding 容错）、原文链接列表、
/// Clash YAML proxies 段（手写轻量解析，只取标量字段）。
/// 失败逐条记 errors 不整批丢；重名或同 server:port+type 去重留首个。
public enum GatewayB2SubscriptionParser {
    private static let defaultFlow = "xtls-rprx-vision"

    private struct ParseFailure: Error { let message: String }

    public static func parse(_ text: String) -> GatewayB2SubscriptionParseResult {
        if let rust = RustGateway.parseSubscription(text) { return rust }
        let trimmed = text.trimmingCharacters(in: .whitespacesAndNewlines)
        if trimmed.isEmpty {
            return .init(nodes: [], errors: ["订阅内容为空"])
        }
        if isClashYaml(trimmed) { return parseClash(trimmed) }
        let lines = contentLines(trimmed)
        if lines.contains(where: { $0.contains("://") }) {
            return parseLinkLines(lines)
        }
        guard let decoded = decodeBase64(trimmed) else {
            return .init(nodes: [], errors: [
                "无法识别订阅格式：既不是节点链接列表、Clash YAML，也不是有效的 base64 订阅",
            ])
        }
        let decodedTrimmed = decoded.trimmingCharacters(
            in: .whitespacesAndNewlines)
        if decodedTrimmed.isEmpty {
            return .init(nodes: [], errors: ["base64 订阅解码后内容为空"])
        }
        if isClashYaml(decodedTrimmed) { return parseClash(decodedTrimmed) }
        let decodedLines = contentLines(decodedTrimmed)
        if decodedLines.contains(where: { $0.contains("://") }) {
            return parseLinkLines(decodedLines)
        }
        return .init(nodes: [], errors: [
            "base64 订阅解码后不是节点链接列表或 Clash YAML",
        ])
    }

    // MARK: 链接列表

    private static func contentLines(_ text: String) -> [String] {
        text.components(separatedBy: .newlines)
            .map { $0.trimmingCharacters(in: .whitespaces) }
            .filter { !$0.isEmpty && !$0.hasPrefix("#") }
    }

    private final class Collector {
        var nodes: [GatewayB2SubscriptionNode] = []
        var errors: [String] = []
        private var seenNames: Set<String> = []
        private var seenEndpoints: Set<String> = []

        func add(_ node: GatewayB2SubscriptionNode) {
            let nameKey = node.name.trimmingCharacters(
                in: .whitespaces).lowercased()
            let endpointKey = node.config.server.lowercased()
                + ":\(node.config.port):\(node.config.type.rawValue)"
            if seenNames.contains(nameKey)
                || seenEndpoints.contains(endpointKey) {
                return
            }
            seenNames.insert(nameKey)
            seenEndpoints.insert(endpointKey)
            nodes.append(node)
        }

        var result: GatewayB2SubscriptionParseResult {
            .init(nodes: nodes, errors: errors)
        }
    }

    private static func parseLinkLines(
        _ lines: [String]
    ) -> GatewayB2SubscriptionParseResult {
        let collector = Collector()
        for (index, line) in lines.enumerated() {
            do {
                collector.add(try parseLink(line, lineNo: index + 1))
            } catch let failure as ParseFailure {
                collector.errors.append(failure.message)
            } catch {
                collector.errors.append("第\(index + 1)行：解析失败，已跳过")
            }
        }
        return collector.result
    }

    private static func parseLink(
        _ line: String, lineNo: Int
    ) throws -> GatewayB2SubscriptionNode {
        guard let schemeRange = line.range(of: "://"),
              schemeRange.lowerBound > line.startIndex else {
            throw ParseFailure(
                message: "第\(lineNo)行：无法识别的节点链接（缺少协议），已跳过")
        }
        let scheme = line[..<schemeRange.lowerBound].lowercased()
        guard scheme == "anytls" || scheme == "vless" else {
            let shown = scheme.range(
                of: "^[a-z0-9+.-]+$", options: .regularExpression) != nil
                ? scheme : "未知"
            throw ParseFailure(
                message: "第\(lineNo)行：不支持的协议 \(shown)，已跳过")
        }
        let rest = String(line[schemeRange.upperBound...])
        let fragmentParts = rest.split(
            separator: "#", maxSplits: 1, omittingEmptySubsequences: false)
        let main = fragmentParts.first.map(String.init) ?? ""
        let rawName = fragmentParts.count > 1 ? String(fragmentParts[1]) : ""
        let queryParts = main.split(
            separator: "?", maxSplits: 1, omittingEmptySubsequences: false)
        let authority = queryParts.first.map(String.init) ?? ""
        let query: [String: String]
        do {
            query = try parseQuery(
                queryParts.count > 1 ? String(queryParts[1]) : "")
        } catch {
            throw ParseFailure(
                message: "第\(lineNo)行：链接参数重复，已跳过")
        }
        guard let at = authority.lastIndex(of: "@") else {
            throw ParseFailure(
                message: "第\(lineNo)行：\(scheme) 链接缺少凭据部分，已跳过")
        }
        let userInfo = percentDecode(String(authority[..<at]))
        let hostPort = String(authority[authority.index(after: at)...])
            .split(separator: "/", maxSplits: 1).first.map(String.init) ?? ""
        let (server, port) = try parseHostPort(hostPort, lineNo: lineNo)
        let decodedName = percentDecode(rawName)
            .trimmingCharacters(in: .whitespaces)
        let name = decodedName.isEmpty ? "\(server):\(port)" : decodedName
        let tlsVerify = !insecureRequested(query)

        let config: GatewayB2NodeConfig
        if scheme == "anytls" {
            if userInfo.trimmingCharacters(in: .whitespaces).isEmpty {
                throw ParseFailure(
                    message: "第\(lineNo)行：anytls 链接缺少 password，已跳过")
            }
            config = GatewayB2NodeConfig(
                server: server, port: port,
                sni: firstNonBlank(query["sni"], query["servername"]) ?? server,
                type: .anyTLS, password: userInfo, tlsVerify: tlsVerify)
        } else {
            // vless 只接受 reality，其余安全层一律跳过并明说。
            guard query["security"]?.lowercased() == "reality" else {
                throw ParseFailure(
                    message: "第\(lineNo)行：vless 非 reality 节点，已跳过")
            }
            if userInfo.trimmingCharacters(in: .whitespaces).isEmpty {
                throw ParseFailure(
                    message: "第\(lineNo)行：vless 链接缺少 uuid，已跳过")
            }
            guard let publicKey = firstNonBlank(
                query["pbk"], query["public-key"], query["publickey"]) else {
                throw ParseFailure(
                    message: "第\(lineNo)行：vless reality 链接缺少 pbk，已跳过")
            }
            config = GatewayB2NodeConfig(
                server: server, port: port, uuid: userInfo,
                realityPublicKey: publicKey,
                shortId: firstNonBlank(
                    query["sid"], query["short-id"], query["shortid"]) ?? "",
                sni: firstNonBlank(query["sni"], query["servername"]) ?? server,
                flow: firstNonBlank(query["flow"]) ?? defaultFlow,
                type: .vlessReality, tlsVerify: tlsVerify)
        }
        try validateOrThrow(config, prefix: "第\(lineNo)行")
        return GatewayB2SubscriptionNode(name: name, config: config)
    }

    private static func parseHostPort(
        _ hostPort: String, lineNo: Int
    ) throws -> (String, Int) {
        let server: String
        let portText: String
        if hostPort.hasPrefix("[") {
            guard let close = hostPort.firstIndex(of: "]") else {
                throw ParseFailure(
                    message: "第\(lineNo)行：服务器地址格式无效，已跳过")
            }
            server = String(hostPort[hostPort.index(after: hostPort.startIndex)..<close])
            let remainder = String(hostPort[hostPort.index(after: close)...])
            guard remainder.hasPrefix(":") else {
                throw ParseFailure(
                    message: "第\(lineNo)行：链接缺少端口，已跳过")
            }
            portText = String(remainder.dropFirst())
        } else {
            guard let colon = hostPort.lastIndex(of: ":") else {
                throw ParseFailure(
                    message: "第\(lineNo)行：链接缺少端口，已跳过")
            }
            server = percentDecode(String(hostPort[..<colon]))
            portText = String(hostPort[hostPort.index(after: colon)...])
        }
        if server.isEmpty || server.contains(where: { $0.isWhitespace }) {
            throw ParseFailure(
                message: "第\(lineNo)行：服务器地址无效，已跳过")
        }
        guard let port = Int(portText.trimmingCharacters(in: .whitespaces))
        else {
            throw ParseFailure(message: "第\(lineNo)行：端口无效，已跳过")
        }
        guard (1...65535).contains(port) else {
            throw ParseFailure(message: "第\(lineNo)行：端口超出范围，已跳过")
        }
        return (server, port)
    }

    private static func parseQuery(
        _ queryText: String
    ) throws -> [String: String] {
        var result: [String: String] = [:]
        for part in queryText.split(separator: "&") where !part.isEmpty {
            let pair = part.split(
                separator: "=", maxSplits: 1, omittingEmptySubsequences: false)
            let key = String(pair[0]).trimmingCharacters(
                in: .whitespaces).lowercased()
            let value = pair.count > 1 ? percentDecode(String(pair[1])) : ""
            if key.isEmpty { continue }
            // 重复参数不得后值覆盖 security/insecure 等安全字段。
            if result[key] != nil { throw ParseFailure(message: key) }
            result[key] = value
        }
        return result
    }

    private static func insecureRequested(_ values: [String: String]) -> Bool {
        let keys = ["insecure", "allowinsecure", "allow-insecure",
                    "skip-cert-verify", "skip_cert_verify", "skipcertverify"]
        return keys.contains { isTruthy(values[$0]) }
    }

    // MARK: Clash YAML（只取 proxies 标量字段，不引第三方库）

    private static func isClashYaml(_ text: String) -> Bool {
        text.components(separatedBy: .newlines).contains {
            proxiesLine($0) != nil
        }
    }

    /// 匹配 `proxies:` 行，返回 (缩进, 行内值)。
    private static func proxiesLine(_ line: String) -> (Int, String)? {
        let trimmed = line.trimmingCharacters(in: .whitespaces)
        guard trimmed.hasPrefix("proxies") else { return nil }
        let after = trimmed.dropFirst("proxies".count)
            .trimmingCharacters(in: .whitespaces)
        guard after.hasPrefix(":") else { return nil }
        let indent = line.prefix(while: { $0 == " " || $0 == "\t" })
            .reduce(0) { $0 + ($1 == "\t" ? 2 : 1) }
        return (indent, String(after.dropFirst())
            .trimmingCharacters(in: .whitespaces))
    }

    private static func parseClash(
        _ text: String
    ) -> GatewayB2SubscriptionParseResult {
        let lines = text.components(separatedBy: .newlines)
        guard let proxiesIndex = lines.firstIndex(where: {
            proxiesLine($0) != nil
        }), let (proxiesIndent, inlineValue) = proxiesLine(lines[proxiesIndex])
        else {
            return .init(nodes: [], errors: ["Clash YAML 缺少 proxies 段"])
        }
        let items: [[String: String]]
        if inlineValue == "[]" {
            items = []
        } else if inlineValue.hasPrefix("[") {
            items = parseFlowList(inlineValue)
        } else {
            items = parseClashBlockItems(
                lines: lines, startIndex: proxiesIndex + 1,
                proxiesIndent: proxiesIndent)
        }
        let collector = Collector()
        if items.isEmpty {
            collector.errors.append("Clash proxies 段为空或无法解析")
        }
        for (index, fields) in items.enumerated() {
            do {
                collector.add(try clashNode(fields, index: index + 1))
            } catch let failure as ParseFailure {
                collector.errors.append(failure.message)
            } catch {
                collector.errors.append(
                    "Clash 第\(index + 1)个节点：解析失败，已跳过")
            }
        }
        return collector.result
    }

    /// 只解析 proxies 列表项标量字段；嵌套段只认 reality-opts
    /// 子字段，其余嵌套段（如 ws-opts）整段忽略，不污染顶层。
    private static func parseClashBlockItems(
        lines: [String], startIndex: Int, proxiesIndent: Int
    ) -> [[String: String]] {
        var items: [[String: String]] = []
        var itemIndent: Int?
        var fieldIndent: Int?
        var nestedKey: String?
        var nestedIndent = 0

        func indentOf(_ line: String) -> Int {
            var indent = 0
            for ch in line {
                if ch == " " { indent += 1 }
                else if ch == "\t" { indent += 2 }
                else { break }
            }
            return indent
        }

        // 闭包捕获 items 下标写入，避免引用语义问题。
        func putField(_ itemIndex: Int, _ content: String, _ indent: Int) {
            guard let colon = content.firstIndex(of: ":"),
                  colon > content.startIndex else { return }
            let key = String(content[..<colon]).trimmingCharacters(
                in: .whitespaces).lowercased()
            guard key.range(
                of: "^[a-z0-9_-]+$", options: .regularExpression) != nil
            else { return }
            let value = String(content[content.index(after: colon)...])
                .trimmingCharacters(in: .whitespaces)
            if value.isEmpty {
                nestedKey = key
                nestedIndent = indent
            } else if value.hasPrefix("{") {
                nestedKey = nil
                for (subKey, subValue) in parseFlowMap(value) {
                    items[itemIndex]["\(key).\(subKey)"] = subValue
                }
            } else {
                nestedKey = nil
                items[itemIndex][key] = parseScalar(value)
            }
        }

        var index = startIndex
        while index < lines.count {
            let raw = lines[index]
            index += 1
            let content = raw.trimmingCharacters(in: .whitespaces)
            if content.isEmpty || content.hasPrefix("#") { continue }
            let indent = indentOf(raw)
            let isDash = content == "-" || content.hasPrefix("- ")
            if isDash && (itemIndent == nil || indent <= (itemIndent ?? 0)) {
                if itemIndent == nil && indent < proxiesIndent { break }
                itemIndent = indent
                items.append([:])
                nestedKey = nil
                let remainder = String(content.dropFirst())
                    .trimmingCharacters(in: .whitespaces)
                if !remainder.isEmpty {
                    if remainder.hasPrefix("{") {
                        for (k, v) in parseFlowMap(remainder) {
                            items[items.count - 1][k] = v
                        }
                    } else {
                        putField(items.count - 1, remainder, indent + 2)
                    }
                }
                continue
            }
            guard !items.isEmpty else { continue }
            if !isDash && indent <= proxiesIndent
                && indent < (fieldIndent ?? ((itemIndent ?? 0) + 1)) {
                break // proxies 段结束（下一顶层键，如 proxy-groups:）
            }
            if !isDash && nestedKey == nil {
                if fieldIndent == nil || indent < (fieldIndent ?? 0) {
                    fieldIndent = indent
                }
            }
            if isDash { continue } // 嵌套列表（如 alpn），忽略
            if let activeNested = nestedKey, indent > nestedIndent {
                if let colon = content.firstIndex(of: ":"),
                   colon > content.startIndex {
                    let subKey = String(content[..<colon])
                        .trimmingCharacters(in: .whitespaces).lowercased()
                    let subValue = String(
                        content[content.index(after: colon)...])
                        .trimmingCharacters(in: .whitespaces)
                    if activeNested == "reality-opts", !subValue.isEmpty,
                       !subValue.hasPrefix("{"), !subValue.hasPrefix("[") {
                        items[items.count - 1]["reality-opts.\(subKey)"] =
                            parseScalar(subValue)
                    }
                }
                continue
            }
            nestedKey = nil
            putField(items.count - 1, content, indent)
        }
        return items
    }

    private static func clashNode(
        _ fields: [String: String], index: Int
    ) throws -> GatewayB2SubscriptionNode {
        let prefix = "Clash 第\(index)个节点"
        guard let typeRaw = fields["type"]?
            .trimmingCharacters(in: .whitespaces).lowercased(),
            !typeRaw.isEmpty else {
            throw ParseFailure(message: "\(prefix)：缺少 type，已跳过")
        }
        guard typeRaw == "anytls" || typeRaw == "vless" else {
            let shown = typeRaw.range(
                of: "^[a-z0-9+.-]+$", options: .regularExpression) != nil
                ? typeRaw : "未知"
            let label = fields["name"]?.trimmingCharacters(in: .whitespaces)
            let who = (label?.isEmpty == false) ? "「\(label ?? "")」" : ""
            throw ParseFailure(
                message: "\(prefix)\(who)：不支持的类型 \(shown)，已跳过")
        }
        let server = fields["server"]?.trimmingCharacters(
            in: .whitespaces) ?? ""
        if server.isEmpty || server.contains(where: { $0.isWhitespace }) {
            throw ParseFailure(
                message: "\(prefix)：缺少或无效的 server，已跳过")
        }
        guard let portText = fields["port"]?.trimmingCharacters(
            in: .whitespaces), let port = Int(portText),
            (1...65535).contains(port) else {
            throw ParseFailure(
                message: "\(prefix)：缺少或无效的 port，已跳过")
        }
        let rawName = fields["name"]?.trimmingCharacters(in: .whitespaces) ?? ""
        let name = rawName.isEmpty ? "\(server):\(port)" : rawName
        let sni = firstNonBlank(fields["sni"], fields["servername"]) ?? server
        let skipVerify = isTruthy(fields["skip-cert-verify"])
            || isTruthy(fields["insecure"])
            || isTruthy(fields["allow-insecure"])

        let config: GatewayB2NodeConfig
        if typeRaw == "anytls" {
            let secret = fields["password"] ?? ""
            if secret.trimmingCharacters(in: .whitespaces).isEmpty {
                throw ParseFailure(
                    message: "\(prefix)「\(name)」：anytls 缺少 password，已跳过")
            }
            config = GatewayB2NodeConfig(
                server: server, port: port, sni: sni, type: .anyTLS,
                password: secret, tlsVerify: !skipVerify)
        } else {
            let uuid = fields["uuid"]?.trimmingCharacters(
                in: .whitespaces) ?? ""
            if uuid.isEmpty {
                throw ParseFailure(
                    message: "\(prefix)「\(name)」：vless 缺少 uuid，已跳过")
            }
            guard let publicKey = firstNonBlank(
                fields["reality-opts.public-key"], fields["public-key"],
                fields["pbk"]) else {
                throw ParseFailure(message:
                    "\(prefix)「\(name)」：vless 缺少 reality-opts.public-key，非 reality 节点已跳过")
            }
            config = GatewayB2NodeConfig(
                server: server, port: port, uuid: uuid,
                realityPublicKey: publicKey,
                shortId: firstNonBlank(
                    fields["reality-opts.short-id"], fields["short-id"],
                    fields["sid"]) ?? "",
                sni: sni,
                flow: firstNonBlank(fields["flow"]) ?? defaultFlow,
                type: .vlessReality, tlsVerify: !skipVerify)
        }
        try validateOrThrow(config, prefix: "\(prefix)「\(name)」")
        return GatewayB2SubscriptionNode(name: name, config: config)
    }

    // MARK: flow map / scalar

    private static func parseFlowMap(_ text: String) -> [String: String] {
        var inner = text.trimmingCharacters(in: .whitespaces)
        if inner.hasPrefix("{") { inner = String(inner.dropFirst()) }
        if inner.hasSuffix("}") { inner = String(inner.dropLast()) }
        inner = inner.trimmingCharacters(in: .whitespaces)
        if inner.isEmpty { return [:] }
        var result: [String: String] = [:]
        for part in splitTopLevel(inner, delimiter: ",") {
            guard let colon = indexOfTopLevelColon(part),
                  colon > part.startIndex else { continue }
            let key = parseScalar(String(part[..<colon])
                .trimmingCharacters(in: .whitespaces)).lowercased()
            let value = String(part[part.index(after: colon)...])
                .trimmingCharacters(in: .whitespaces)
            if value.hasPrefix("{") {
                for (subKey, subValue) in parseFlowMap(value) {
                    result["\(key).\(subKey)"] = subValue
                }
            } else if value.hasPrefix("[") {
                continue // 列表值忽略
            } else {
                result[key] = parseScalar(value)
            }
        }
        return result
    }

    private static func parseFlowList(_ text: String) -> [[String: String]] {
        var items: [[String: String]] = []
        var depth = 0
        var start: String.Index?
        var quote: Character?
        var idx = text.startIndex
        while idx < text.endIndex {
            let ch = text[idx]
            if let activeQuote = quote {
                if ch == activeQuote { quote = nil }
            } else if ch == "\"" || ch == "'" {
                quote = ch
            } else if ch == "{" {
                if depth == 0 { start = idx }
                depth += 1
            } else if ch == "}" {
                depth -= 1
                if depth == 0, let begin = start {
                    items.append(parseFlowMap(
                        String(text[begin...idx])))
                    start = nil
                }
            }
            idx = text.index(after: idx)
        }
        return items
    }

    private static func splitTopLevel(
        _ text: String, delimiter: Character
    ) -> [String] {
        var parts: [String] = []
        var depth = 0
        var quote: Character?
        var start = text.startIndex
        var idx = text.startIndex
        while idx < text.endIndex {
            let ch = text[idx]
            if let activeQuote = quote {
                if ch == activeQuote { quote = nil }
            } else if ch == "\"" || ch == "'" {
                quote = ch
            } else if ch == "{" || ch == "[" {
                depth += 1
            } else if ch == "}" || ch == "]" {
                depth -= 1
            } else if ch == delimiter && depth == 0 {
                parts.append(String(text[start..<idx]))
                start = text.index(after: idx)
            }
            idx = text.index(after: idx)
        }
        parts.append(String(text[start...]))
        return parts
    }

    private static func indexOfTopLevelColon(
        _ text: String
    ) -> String.Index? {
        var depth = 0
        var quote: Character?
        var idx = text.startIndex
        while idx < text.endIndex {
            let ch = text[idx]
            if let activeQuote = quote {
                if ch == activeQuote { quote = nil }
            } else if ch == "\"" || ch == "'" {
                quote = ch
            } else if ch == "{" || ch == "[" {
                depth += 1
            } else if ch == "}" || ch == "]" {
                depth -= 1
            } else if ch == ":" && depth == 0 {
                return idx
            }
            idx = text.index(after: idx)
        }
        return nil
    }

    private static func parseScalar(_ raw: String) -> String {
        let value = raw.trimmingCharacters(in: .whitespaces)
        if value.count >= 2, value.hasPrefix("\""), value.hasSuffix("\"") {
            return String(value.dropFirst().dropLast())
                .replacingOccurrences(of: "\\\"", with: "\"")
                .replacingOccurrences(of: "\\n", with: "\n")
                .replacingOccurrences(of: "\\\\", with: "\\")
        }
        if value.count >= 2, value.hasPrefix("'"), value.hasSuffix("'") {
            return String(value.dropFirst().dropLast())
                .replacingOccurrences(of: "''", with: "'")
        }
        if let comment = value.range(of: " #") {
            return String(value[..<comment.lowerBound])
                .trimmingCharacters(in: .whitespaces)
        }
        return value
    }

    // MARK: 通用

    private static func validateOrThrow(
        _ config: GatewayB2NodeConfig, prefix: String
    ) throws {
        guard let problem = config.validate() else { return }
        var sanitized = problem
        for secret in [config.password, config.uuid, config.realityPublicKey]
        where !secret.isEmpty {
            sanitized = sanitized.replacingOccurrences(
                of: secret, with: "***")
        }
        throw ParseFailure(
            message: "\(prefix)：节点配置无效：\(sanitized)，已跳过")
    }

    private static func firstNonBlank(_ values: String?...) -> String? {
        for value in values {
            if let value {
                let trimmed = value.trimmingCharacters(in: .whitespaces)
                if !trimmed.isEmpty { return trimmed }
            }
        }
        return nil
    }

    private static func isTruthy(_ value: String?) -> Bool {
        guard let value else { return false }
        return ["true", "1", "yes", "on"].contains(
            value.trimmingCharacters(in: .whitespaces).lowercased())
    }

    /// 百分号解码（UTF-8）；不把 '+' 当空格，避免改坏密码原文。
    private static func percentDecode(_ text: String) -> String {
        if !text.contains("%") { return text }
        var bytes: [UInt8] = []
        let chars = Array(text)
        var i = 0
        while i < chars.count {
            if chars[i] == "%", i + 2 < chars.count,
               let hi = chars[i + 1].hexDigitValue,
               let lo = chars[i + 2].hexDigitValue {
                bytes.append(UInt8(hi * 16 + lo))
                i += 3
            } else {
                bytes.append(contentsOf: Array(String(chars[i]).utf8))
                i += 1
            }
        }
        return String(decoding: bytes, as: UTF8.self)
    }

    /// base64 全文解码：标准 / urlsafe 混排、缺 padding 均容错。
    private static func decodeBase64(_ text: String) -> String? {
        let compact = text.filter { !$0.isWhitespace }
        if compact.isEmpty { return nil }
        let allowed = CharacterSet.alphanumerics
            .union(CharacterSet(charactersIn: "+/-_="))
        if compact.unicodeScalars.contains(where: { !allowed.contains($0) }) {
            return nil
        }
        var normalized = compact
        while normalized.hasSuffix("=") { normalized.removeLast() }
        normalized = normalized
            .replacingOccurrences(of: "-", with: "+")
            .replacingOccurrences(of: "_", with: "/")
        if normalized.count % 4 == 1 { return nil }
        let padding = (4 - normalized.count % 4) % 4
        normalized += String(repeating: "=", count: padding)
        guard let data = Data(base64Encoded: normalized) else { return nil }
        return String(data: data, encoding: .utf8)
    }
}

// MARK: - 规则引擎（用户 > 广告 > 豆包字节系 > 国内精选直连 > 默认节点）

public enum GatewayB2RuleAction: String, Codable, Equatable, Sendable {
    case direct = "DIRECT"
    case node = "NODE"
    case reject = "REJECT"
}

public enum GatewayB2RuleKind: String, Codable, Equatable, Sendable {
    case domain = "DOMAIN"
    case domainSuffix = "DOMAIN_SUFFIX"
    case domainKeyword = "DOMAIN_KEYWORD"
    case ipCIDR = "IP_CIDR"
}

/// 一条路由规则。source: "user" / "builtin" / "ad"。
public struct GatewayB2Rule: Codable, Equatable, Sendable {
    public var kind: GatewayB2RuleKind
    public var value: String
    public var action: GatewayB2RuleAction
    public var source: String

    public init(
        kind: GatewayB2RuleKind, value: String,
        action: GatewayB2RuleAction, source: String = "user"
    ) {
        self.kind = kind
        self.value = value
        self.action = action
        self.source = source
    }

    private enum CodingKeys: String, CodingKey {
        case kind, value, action, source
    }

    public init(from decoder: Decoder) throws {
        let box = try decoder.container(keyedBy: CodingKeys.self)
        kind = try box.decode(GatewayB2RuleKind.self, forKey: .kind)
        value = try box.decode(String.self, forKey: .value)
        action = try box.decode(GatewayB2RuleAction.self, forKey: .action)
        source = try box.decodeIfPresent(String.self, forKey: .source) ?? "user"
    }

    /// 是否命中 host（归一化后比较，大小写不敏感）。
    /// DOMAIN 精确；DOMAIN_SUFFIX 标签边界后缀（byteimg.com 命中
    /// p1.byteimg.com，不命中 evilbyteimg.com / byteimg.com.evil.com）；
    /// DOMAIN_KEYWORD 子串；IP_CIDR 仅 IP 字面量（v4/v6）命中，
    /// 主机名与畸形 CIDR 永不命中。
    public func matches(host: String) -> Bool {
        let normalizedHost = GatewayB2Host.normalize(host)
        let normalizedValue = GatewayB2Host.normalize(value)
        if normalizedHost.isEmpty || normalizedValue.isEmpty { return false }
        switch kind {
        case .domain:
            return normalizedHost == normalizedValue
        case .domainSuffix:
            return normalizedHost == normalizedValue
                || normalizedHost.hasSuffix("." + normalizedValue)
        case .domainKeyword:
            return normalizedHost.contains(normalizedValue)
        case .ipCIDR:
            return GatewayB2IP.matchesCIDR(
                host: normalizedHost, cidr: normalizedValue)
        }
    }

    /// Clash 文本行，如 "DOMAIN-SUFFIX,example.com,PROXY"。
    /// NODE 写 PROXY，解析回来与原规则相等（source 不编码）。
    public var clashLine: String {
        if let rust = RustGateway.ruleClashLine(self) { return rust }
        let typeText: String
        switch kind {
        case .domain: typeText = "DOMAIN"
        case .domainSuffix: typeText = "DOMAIN-SUFFIX"
        case .domainKeyword: typeText = "DOMAIN-KEYWORD"
        case .ipCIDR: typeText = "IP-CIDR"
        }
        let actionText: String
        switch action {
        case .direct: actionText = "DIRECT"
        case .node: actionText = "PROXY"
        case .reject: actionText = "REJECT"
        }
        let valueText = kind == .ipCIDR
            ? value : GatewayB2Host.normalize(value)
        return "\(typeText),\(valueText),\(actionText)"
    }
}

public struct GatewayB2RuleHit: Equatable, Sendable {
    public var rule: GatewayB2Rule
    public var action: GatewayB2RuleAction
    public init(rule: GatewayB2Rule, action: GatewayB2RuleAction) {
        self.rule = rule
        self.action = action
    }
}

public enum GatewayB2Host {
    /// trim、小写、去尾点。
    public static func normalize(_ raw: String) -> String {
        var host = raw.trimmingCharacters(in: .whitespaces).lowercased()
        while host.hasSuffix(".") { host.removeLast() }
        return host
    }

    /// 豆包判定用归一化：另去单个 :port 后缀（IPv6 不处理）。
    public static func normalizeStrippingPort(_ raw: String) -> String {
        var host = raw.trimmingCharacters(in: .whitespaces).lowercased()
        if let colon = host.lastIndex(of: ":"),
           host.firstIndex(of: ":") == colon, colon > host.startIndex {
            let portPart = host[host.index(after: colon)...]
            if !portPart.isEmpty, portPart.allSatisfy({ $0.isNumber }) {
                host = String(host[..<colon])
            }
        }
        while host.hasSuffix(".") { host.removeLast() }
        return host
    }
}

/// IP 字面量解析与 CIDR 匹配（纯逻辑，严格拒绝前导零等歧义形式）。
public enum GatewayB2IP {
    /// 严格点分四段 IPv4 → 32 位值；非法返回 nil。
    public static func parseIPv4(_ raw: String) -> UInt32? {
        let parts = raw.split(separator: ".", omittingEmptySubsequences: false)
        guard parts.count == 4 else { return nil }
        var result: UInt32 = 0
        for part in parts {
            if part.isEmpty || part.count > 3 { return nil }
            if !part.allSatisfy({ $0.isNumber && $0.isASCII }) { return nil }
            if part.count > 1 && part.hasPrefix("0") { return nil }
            guard let octet = UInt32(part), octet <= 255 else { return nil }
            result = (result << 8) | octet
        }
        return result
    }

    /// IPv6 字面量 → 16 字节（含 :: 压缩与尾部 IPv4 形式）；非法 nil。
    public static func parseIPv6(_ raw: String) -> [UInt8]? {
        var text = raw
        if text.hasPrefix("[") && text.hasSuffix("]") {
            text = String(text.dropFirst().dropLast())
        }
        if text.isEmpty || !text.contains(":") { return nil }
        // 尾部 IPv4：::ffff:1.2.3.4 → 先换成两组 hex。
        if text.contains(".") {
            guard let lastColon = text.lastIndex(of: ":"),
                  let v4 = parseIPv4(String(text[text.index(after: lastColon)...]))
            else { return nil }
            let hi = String((v4 >> 16) & 0xFFFF, radix: 16)
            let lo = String(v4 & 0xFFFF, radix: 16)
            text = String(text[...lastColon]) + hi + ":" + lo
        }
        let halves = text.components(separatedBy: "::")
        guard halves.count <= 2 else { return nil }
        func groups(_ part: String) -> [UInt16]? {
            if part.isEmpty { return [] }
            var out: [UInt16] = []
            for piece in part.split(separator: ":", omittingEmptySubsequences: false) {
                if piece.isEmpty || piece.count > 4 { return nil }
                guard piece.allSatisfy({ $0.isHexDigit }),
                      let value = UInt16(piece, radix: 16) else { return nil }
                out.append(value)
            }
            return out
        }
        let head = groups(halves[0])
        let tail = halves.count == 2 ? groups(halves[1]) : []
        guard let headGroups = head, let tailGroups = tail else { return nil }
        let total: [UInt16]
        if halves.count == 2 {
            let missing = 8 - headGroups.count - tailGroups.count
            guard missing >= 1 else { return nil }
            total = headGroups
                + Array(repeating: UInt16(0), count: missing) + tailGroups
        } else {
            guard headGroups.count == 8 else { return nil }
            total = headGroups
        }
        var bytes: [UInt8] = []
        for group in total {
            bytes.append(UInt8(group >> 8))
            bytes.append(UInt8(group & 0xFF))
        }
        return bytes
    }

    public static func isValidCIDR(_ cidr: String) -> Bool {
        parseCIDR(cidr) != nil
    }

    /// 返回 (地址字节, 前缀长)；v4 为 4 字节，v6 为 16 字节。
    public static func parseCIDR(_ cidr: String) -> ([UInt8], Int)? {
        let parts = cidr.split(separator: "/", omittingEmptySubsequences: false)
        guard parts.count == 2 else { return nil }
        let prefixText = String(parts[1])
        if prefixText.isEmpty || prefixText.count > 3 { return nil }
        if !prefixText.allSatisfy({ $0.isNumber && $0.isASCII }) { return nil }
        if prefixText.count > 1 && prefixText.hasPrefix("0") { return nil }
        guard let prefix = Int(prefixText) else { return nil }
        let addressText = String(parts[0])
        if let v4 = parseIPv4(addressText) {
            guard (0...32).contains(prefix) else { return nil }
            return ([
                UInt8((v4 >> 24) & 0xFF), UInt8((v4 >> 16) & 0xFF),
                UInt8((v4 >> 8) & 0xFF), UInt8(v4 & 0xFF),
            ], prefix)
        }
        if let v6 = parseIPv6(addressText) {
            guard (0...128).contains(prefix) else { return nil }
            return (v6, prefix)
        }
        return nil
    }

    public static func matchesCIDR(host: String, cidr: String) -> Bool {
        guard let (network, prefix) = parseCIDR(cidr) else { return false }
        let address: [UInt8]?
        if network.count == 4 {
            if let v4 = parseIPv4(host) {
                address = [
                    UInt8((v4 >> 24) & 0xFF), UInt8((v4 >> 16) & 0xFF),
                    UInt8((v4 >> 8) & 0xFF), UInt8(v4 & 0xFF),
                ]
            } else {
                address = nil
            }
        } else {
            address = parseIPv6(host)
        }
        guard let bytes = address, bytes.count == network.count else {
            return false
        }
        var remaining = prefix
        for i in 0..<bytes.count {
            if remaining <= 0 { break }
            if remaining >= 8 {
                if bytes[i] != network[i] { return false }
                remaining -= 8
            } else {
                let mask = UInt8((0xFF << (8 - remaining)) & 0xFF)
                if (bytes[i] & mask) != (network[i] & mask) { return false }
                remaining = 0
            }
        }
        return true
    }
}

/// 内置规则集。chinaDirectSuffixes / adSuffixes 是主流服务精选，
/// 不是完整 geosite:cn / 广告库（包体积取舍，与安卓同清单）；
/// 国外服务（google/youtube/chatgpt 等）故意不在直连清单里。
public enum GatewayB2BuiltinRules {
    /// 豆包及字节系：永远直连。
    public static let doubaoDirectDomains: [String] = [
        "doubao.com", "doubao.cn", "byteimg.com",
        "zijieapi.com", "bytedance.com",
    ]

    public static let doubaoDirect: [GatewayB2Rule] =
        doubaoDirectDomains.map {
            GatewayB2Rule(
                kind: .domainSuffix, value: $0,
                action: .direct, source: "builtin")
        }

    public static let chinaDirectSuffixes: [String] = [
        "doubao.com", "doubao.cn", "byteimg.com", "zijieapi.com",
        "bytedance.com", "cn", "gov.cn",
        "edu.cn", "12306.cn", "qq.com", "weixin.qq.com",
        "tencent.com", "tencentcloud.com", "qcloud.com", "myqcloud.com",
        "taobao.com", "tmall.com", "alibaba.com", "alipay.com",
        "aliyun.com", "aliyuncs.com", "fliggy.com", "youku.com",
        "amap.com", "dingtalk.com", "ele.me", "cainiao.com",
        "douyin.com", "toutiao.com", "ixigua.com", "feishu.cn",
        "volcengine.com", "volces.com", "snssdk.com", "pstatp.com",
        "baidu.com", "baidubce.com", "bcebos.com", "iqiyi.com",
        "163.com", "126.com", "netease.com", "icourse163.org",
        "jd.com", "pinduoduo.com", "vip.com", "suning.com",
        "dangdang.com", "xiaohongshu.com", "xiaomi.com", "mi.com",
        "huawei.com", "honor.com", "oppo.com", "vivo.com",
        "bilibili.com", "zhihu.com", "weibo.com", "douban.com",
        "kuaishou.com", "huya.com", "douyu.com", "hupu.com",
        "csdn.net", "gitee.com", "oschina.net", "cnblogs.com",
        "juejin.cn", "segmentfault.com", "36kr.com", "huxiu.com",
        "mgtv.com", "kugou.com", "kuwo.cn", "ximalaya.com",
        "sina.com", "sohu.com", "ifeng.com", "xinhuanet.com",
        "thepaper.cn", "caixin.com", "yicai.com", "meituan.com",
        "dianping.com", "didi.com", "didiglobal.com", "didichuxing.com",
        "ctrip.com", "qunar.com", "tuniu.com", "mafengwo.cn",
        "csair.com", "ceair.com", "hnair.com", "autohome.com.cn",
        "dongchedi.com", "bitauto.com", "10010.com", "qiniu.com",
        "qiniucdn.com", "upyun.com", "ucloud.cn", "wps.cn",
        "kdocs.cn", "shimo.im", "yuque.com", "eastmoney.com",
        "xueqiu.com", "unionpay.com", "xueersi.com", "yuanfudao.com",
        "zuoyebang.com", "haodf.com", "dxy.cn", "guahao.com",
        "lianjia.com", "ke.com", "anjuke.com", "fang.com",
        "zhaopin.com", "51job.com", "liepin.com", "bosszhipin.com",
        "lagou.com",
    ]

    public static let adSuffixes: [String] = [
        "doubleclick.net", "googlesyndication.com", "pagead2.googlesyndication.com",
        "googleadservices.com", "adservice.google.com", "googletagservices.com",
        "google-analytics.com", "analytics.google.com", "2mdn.net",
        "amazon-adsystem.com", "ads.yahoo.com", "adnxs.com",
        "adsrvr.org", "rubiconproject.com", "pubmatic.com",
        "openx.net", "casalemedia.com", "smartadserver.com",
        "criteo.com", "criteo.net", "taboola.com",
        "outbrain.com", "revcontent.com", "mgid.com",
        "adform.net", "adroll.com", "bidswitch.net",
        "indexww.com", "sharethrough.com", "triplelift.com",
        "teads.tv", "spotxchange.com", "springserve.com",
        "innovid.com", "serving-sys.com", "flashtalking.com",
        "sizmek.com", "mediamath.com", "everesttech.net",
        "moatads.com", "adsafeprotected.com", "connect.facebook.net",
        "ads.facebook.com", "analytics.twitter.com", "ads.twitter.com",
        "syndication.twitter.com", "ads.linkedin.com", "snap.licdn.com",
        "ads.pinterest.com", "ads.tiktok.com", "analytics.tiktok.com",
        "bat.bing.com", "scorecardresearch.com", "quantserve.com",
        "quantcast.com", "chartbeat.com", "hotjar.com",
        "mixpanel.com", "segment.io", "amplitude.com",
        "fullstory.com", "mouseflow.com", "clarity.ms",
        "bluekai.com", "demdex.net", "omtrdc.net",
        "adcolony.com", "applovin.com", "unityads.unity3d.com",
        "vungle.com", "chartboost.com", "inmobi.com",
        "smaato.net", "mobfox.com", "startapp.com",
        "popads.net", "popcash.net", "propellerads.com",
        "exoclick.com", "juicyads.com", "trafficjunky.com",
        "adsterra.com", "hilltopads.com", "clickadu.com",
        "pos.baidu.com", "union.baidu.com", "ad.qq.com",
        "e.qq.com", "pangolin-sdk-toutiao.com", "pangle.io",
    ]

    public static func chinaDirectRules() -> [GatewayB2Rule] {
        chinaDirectSuffixes.map {
            GatewayB2Rule(
                kind: .domainSuffix, value: $0,
                action: .direct, source: "builtin")
        }
    }

    public static func adRules() -> [GatewayB2Rule] {
        adSuffixes.map {
            GatewayB2Rule(
                kind: .domainSuffix, value: $0,
                action: .reject, source: "ad")
        }
    }
}

/// 豆包及字节系直连判定（严格后缀，防仿冒域名误放）。
public enum GatewayB2DoubaoDirectPolicy {
    public static func isDirect(host: String) -> Bool {
        let normalized = GatewayB2Host.normalizeStrippingPort(host)
        if normalized.isEmpty { return false }
        return GatewayB2BuiltinRules.doubaoDirectDomains.contains {
            normalized == $0 || normalized.hasSuffix("." + $0)
        }
    }
}

/// 规则判定。优先级：1 用户（首命中）2 广告（开关开时）
/// 3 豆包字节系直连 4 国内精选直连 5 nil（调用方默认走节点）。
/// 私网/loopback/平台域 bypass 由调用方先行判定。
public enum GatewayB2RuleEngine {
    private static let cachedAdRules = GatewayB2BuiltinRules.adRules()
    private static let cachedChinaRules =
        GatewayB2BuiltinRules.chinaDirectRules()

    public static func decide(
        host: String, userRules: [GatewayB2Rule], adBlockEnabled: Bool
    ) -> GatewayB2RuleHit? {
        for rule in userRules where rule.matches(host: host) {
            return GatewayB2RuleHit(rule: rule, action: rule.action)
        }
        if adBlockEnabled {
            for rule in cachedAdRules where rule.matches(host: host) {
                return GatewayB2RuleHit(rule: rule, action: rule.action)
            }
        }
        for rule in GatewayB2BuiltinRules.doubaoDirect
        where rule.matches(host: host) {
            return GatewayB2RuleHit(rule: rule, action: rule.action)
        }
        for rule in cachedChinaRules where rule.matches(host: host) {
            return GatewayB2RuleHit(rule: rule, action: rule.action)
        }
        return nil
    }
}

/// Clash 风格规则文本导入，一行一条：
/// DOMAIN,example.com,DIRECT / DOMAIN-SUFFIX,example.com,PROXY /
/// DOMAIN-KEYWORD,ads,REJECT / IP-CIDR,203.0.113.0/24,DIRECT
/// 动作 DIRECT/PROXY（NODE 别名）/REJECT，大小写不敏感；
/// 空行与 # 注释跳过，动作后多余选项（如 ,no-resolve）忽略；
/// 不支持/畸形行逐条记 errors，同批合法行照常导入。
public enum GatewayB2RuleTextParser {
    public struct Result: Equatable, Sendable {
        public var rules: [GatewayB2Rule]
        public var errors: [String]
        public init(rules: [GatewayB2Rule], errors: [String]) {
            self.rules = rules
            self.errors = errors
        }
    }

    public static func parse(_ text: String) -> Result {
        if let rust = RustGateway.parseRuleText(text) { return rust }
        var rules: [GatewayB2Rule] = []
        var errors: [String] = []
        let lines = text.components(separatedBy: .newlines)
        for (index, rawLine) in lines.enumerated() {
            let line = rawLine.trimmingCharacters(in: .whitespaces)
            if line.isEmpty || line.hasPrefix("#") { continue }
            let lineNumber = index + 1
            let fields = line.split(
                separator: ",", omittingEmptySubsequences: false
            ).map { $0.trimmingCharacters(in: .whitespaces) }
            guard fields.count >= 3 else {
                errors.append(
                    "line \(lineNumber): expected TYPE,value,ACTION: \(line)")
                continue
            }
            let kind: GatewayB2RuleKind
            switch fields[0].uppercased().replacingOccurrences(
                of: "_", with: "-") {
            case "DOMAIN": kind = .domain
            case "DOMAIN-SUFFIX": kind = .domainSuffix
            case "DOMAIN-KEYWORD": kind = .domainKeyword
            case "IP-CIDR": kind = .ipCIDR
            default:
                errors.append(
                    "line \(lineNumber): unsupported rule type '\(fields[0])': \(line)")
                continue
            }
            let action: GatewayB2RuleAction
            switch fields[2].uppercased() {
            case "DIRECT": action = .direct
            case "PROXY", "NODE": action = .node
            case "REJECT": action = .reject
            default:
                errors.append(
                    "line \(lineNumber): unsupported action '\(fields[2])': \(line)")
                continue
            }
            let value = fields[1]
            if let valueError = validateValue(kind: kind, value: value) {
                errors.append("line \(lineNumber): \(valueError): \(line)")
                continue
            }
            rules.append(GatewayB2Rule(
                kind: kind,
                value: kind == .ipCIDR
                    ? value : GatewayB2Host.normalize(value),
                action: action, source: "user"))
        }
        return Result(rules: rules, errors: errors)
    }

    private static func validateValue(
        kind: GatewayB2RuleKind, value: String
    ) -> String? {
        if value.isEmpty { return "empty value" }
        switch kind {
        case .ipCIDR:
            return GatewayB2IP.isValidCIDR(value)
                ? nil : "invalid IP CIDR '\(value)'"
        case .domain, .domainSuffix, .domainKeyword:
            if value.contains(where: { $0.isWhitespace }) {
                return "value contains whitespace '\(value)'"
            }
            if value.contains("://") {
                return "value must be a host, not a URL '\(value)'"
            }
            if value.contains("/") {
                return "value must not contain '/' '\(value)'"
            }
            if GatewayB2Host.normalize(value).isEmpty { return "empty value" }
            return nil
        }
    }
}

// MARK: - 节点测速结果 / 选择 / 故障切换 / 切换记录

/// 单节点测速结果。latencyMs 为 nil 表示失败，error 为脱敏分类
/// （绝不携带节点密钥/密码/uuid/server 原文）。
public struct GatewayB2NodeLatency: Codable, Equatable, Sendable {
    public var nodeName: String
    public var latencyMs: Int64?
    public var error: String?
    public var ok: Bool { (latencyMs ?? -1) >= 0 }
    public init(nodeName: String, latencyMs: Int64?, error: String?) {
        self.nodeName = nodeName
        self.latencyMs = latencyMs
        self.error = error
    }
}

/// 测速连接函数注入点：返回耗时毫秒，失败抛错。
/// 真机实现（TCP connect 计时；AnyTLS 可加 TLS 握手计时）在
/// 调用方注入，纯逻辑层不发真连接、单测注入假函数。
/// 注意：测速只连节点 server:port 计时，不发密码/uuid，
/// 不等于节点出站可用（内核缺失时测速通也走不了节点流量）。
public enum GatewayB2NodeSpeedTest {
    public static let defaultTimeoutMs = 5000

    public static func measure(
        nodeName: String,
        config: GatewayB2NodeConfig,
        timeoutMs: Int = defaultTimeoutMs,
        connect: (String, Int, Int) throws -> Int64
    ) -> GatewayB2NodeLatency {
        if let precheck = RustGateway.speedTestPrecheck(
            server: config.server, port: config.port,
            timeoutMs: timeoutMs) {
            if let category = precheck {
                return .init(nodeName: nodeName, latencyMs: nil,
                             error: category)
            }
        } else {
            if timeoutMs <= 0 {
                return .init(nodeName: nodeName, latencyMs: nil,
                             error: "invalid_timeout")
            }
            if config.server.isEmpty || !(1...65535).contains(config.port) {
                return .init(nodeName: nodeName, latencyMs: nil,
                             error: "invalid_config")
            }
        }
        do {
            let latency = try connect(config.server, config.port, timeoutMs)
            if let rust = RustGateway.speedTestResult(
                nodeName: nodeName, latencyMs: latency, error: nil) {
                return rust
            }
            if latency < 0 {
                return .init(nodeName: nodeName, latencyMs: nil,
                             error: "invalid_latency")
            }
            return .init(nodeName: nodeName, latencyMs: latency, error: nil)
        } catch {
            // 脱敏：只报错误类型名，不带 message（可能含 server）。
            return .init(nodeName: nodeName, latencyMs: nil,
                         error: String(describing: type(of: error)))
        }
    }

    /// 排序：成功按延迟升序（同延迟按名升序），失败在后按名升序。
    public static func sortResults(
        _ results: [GatewayB2NodeLatency]
    ) -> [GatewayB2NodeLatency] {
        if let rust = RustGateway.sortLatencies(results) { return rust }
        let ok = results.filter { $0.ok }.sorted {
            let left = $0.latencyMs ?? Int64.max
            let right = $1.latencyMs ?? Int64.max
            if left != right { return left < right }
            return $0.nodeName < $1.nodeName
        }
        let failed = results.filter { !$0.ok }.sorted {
            $0.nodeName < $1.nodeName
        }
        return ok + failed
    }
}

/// 节点选择纯逻辑，全部 fail-closed：无可用成功节点返回 nil，
/// 调用方据此报错/停用，绝不直连兜底。
public enum GatewayB2NodeSelection {
    /// 最低延迟成功节点名；无成功节点（或名字为空）返回 nil。
    public static func pickFastest(
        _ latencies: [GatewayB2NodeLatency]
    ) -> String? {
        // Core subscription-group selector/health first: failed
        // probes are marked unhealthy (core treats an unprobed
        // node as available, so health is the exclusion), then
        // lowest-latency selection runs in Rust.
        if let core = coreGroupSelect(
            latencies: latencies, excludedNames: [],
            currentName: nil) { return core }
        if let rust = RustGateway.pickFastest(latencies) { return rust }
        return latencies
            .filter {
                $0.ok
                    && !$0.nodeName.trimmingCharacters(
                        in: .whitespaces).isEmpty
            }
            .min {
                let left = $0.latencyMs ?? Int64.max
                let right = $1.latencyMs ?? Int64.max
                if left != right { return left < right }
                return $0.nodeName < $1.nodeName
            }?
            .nodeName
    }

    /// 故障切换：排除当前与已失败节点，剩余成功里选最快；
    /// 无可用返回 nil（fail-closed，不直连）。
    public static func nextAfterFailure(
        currentName: String?,
        latencies: [GatewayB2NodeLatency],
        failedNames: Set<String>
    ) -> String? {
        // Core group failover: current + failed nodes are marked
        // unhealthy and excluded by the Rust health gate.
        var excluded = failedNames
        if let currentName { excluded.insert(currentName) }
        if let core = coreGroupSelect(
            latencies: latencies, excludedNames: excluded,
            currentName: currentName) { return core }
        if let rust = RustGateway.nextAfterFailure(
            currentName: currentName, latencies: latencies,
            failedNames: Array(failedNames)) { return rust }
        return pickFastest(
            latencies.filter { !excluded.contains($0.nodeName) })
    }

    /// Rust core subscription-group selection (selector + health
    /// gate). Returns the selected name, or `nil` when Rust is
    /// unavailable / the group is structurally invalid, so the
    /// caller falls through to the ios_app judgment and then the
    /// legacy Swift selection. A core verdict of "no available
    /// node" is also `nil` here: the legacy path reaches the same
    /// fail-closed `nil`, never a direct-connect fallback.
    /// Candidates are sorted by name descending so the core
    /// lowest-latency tie-break (last minimum wins) matches the
    /// legacy name-ascending tie-break.
    private static func coreGroupSelect(
        latencies: [GatewayB2NodeLatency],
        excludedNames: Set<String>,
        currentName: String?
    ) -> String? {
        let candidates = latencies
            .filter {
                !$0.nodeName.trimmingCharacters(
                    in: .whitespaces).isEmpty
            }
            .sorted { $0.nodeName > $1.nodeName }
        guard !candidates.isEmpty else { return nil }
        let nodes = candidates.map { latency in
            RustGatewayCoreNode(
                name: latency.nodeName,
                latencyMs: latency.ok
                    ? UInt32(min(
                        latency.latencyMs ?? 0,
                        Int64(UInt32.max)))
                    : nil)
        }
        let health = candidates.map { latency in
            let unhealthy = !latency.ok
                || excludedNames.contains(latency.nodeName)
            return RustGatewayCoreHealth(
                consecutiveFailures: unhealthy ? 3 : 0,
                failureThreshold: 3)
        }
        let currentIndex = currentName.flatMap { name in
            candidates.firstIndex { $0.nodeName == name }
        }.map { UInt32($0) }
        guard let result = RustGateway.coreGroupApply(
            groupName: "ios-subscription",
            nodes: nodes,
            strategy: .lowestLatency,
            maxLatencyMs: UInt32.max,
            health: health,
            rrCursor: 0,
            lastSelected: currentIndex,
            operation: currentIndex == nil ? .select : .failover,
            operationIndex: nil),
            result.validationError == nil,
            let selected = result.selectedIndex,
            candidates.indices.contains(Int(selected))
        else { return nil }
        return candidates[Int(selected)].nodeName
    }

    /// 最终使用节点：手动指定优先；手动名空/不存在用自动名；
    /// 自动名也不存在返回 nil。名字先 trim 再匹配。
    public static func resolve(
        manualName: String?, autoName: String?,
        availableNames: Set<String>
    ) -> String? {
        if let rust = RustGateway.activeNodeName(
            currentName: nil, manualName: manualName, autoName: autoName,
            availableNames: Array(availableNames)) { return rust }
        let manual = manualName?.trimmingCharacters(
            in: .whitespaces) ?? ""
        if !manual.isEmpty && availableNames.contains(manual) { return manual }
        let auto = autoName?.trimmingCharacters(in: .whitespaces) ?? ""
        if !auto.isEmpty && availableNames.contains(auto) { return auto }
        return nil
    }
}

/// 运行时故障切换触发门（纯逻辑，可测）：节点路由 SOCKS
/// 握手/CONNECT 失败或已建立隧道被上游中断计一次故障，
/// 窗口内累计达阈值才触发切换（单目标不可达不误切）；
/// 节点路由成功清零；触发后冷却期内不重复触发，避免
/// 并发连接批量失败时连环切换。时间由调用方注入毫秒。
public struct GatewayB2FailoverGate: Equatable, Sendable {
    public var threshold: Int
    public var windowMs: Int64
    public var cooldownMs: Int64
    var failureTimesMs: [Int64] = []
    var lastTriggeredMs: Int64?

    public init(
        threshold: Int = 3, windowMs: Int64 = 60_000,
        cooldownMs: Int64 = 30_000
    ) {
        self.threshold = max(1, threshold)
        self.windowMs = max(1, windowMs)
        self.cooldownMs = max(0, cooldownMs)
    }

    /// 记一次节点故障；返回 true 表示应立即故障切换。
    public mutating func recordFailure(nowMs: Int64) -> Bool {
        if let outcome = RustGateway.failoverRecordFailure(
            gate: RustGatewayFailoverState(
                threshold: threshold, windowMs: windowMs,
                cooldownMs: cooldownMs, failureTimesMs: failureTimesMs,
                lastTriggeredMs: lastTriggeredMs),
            nowMs: nowMs) {
            failureTimesMs = outcome.gate.failureTimesMs
            lastTriggeredMs = outcome.gate.lastTriggeredMs
            return outcome.shouldFailover
        }
        if let lastTriggeredMs, nowMs - lastTriggeredMs < cooldownMs {
            return false
        }
        failureTimesMs = failureTimesMs.filter {
            nowMs - $0 < windowMs && $0 <= nowMs
        }
        failureTimesMs.append(nowMs)
        guard failureTimesMs.count >= threshold else { return false }
        failureTimesMs.removeAll()
        lastTriggeredMs = nowMs
        return true
    }

    /// 节点路由成功：清累计故障（冷却不清除）。
    public mutating func recordSuccess() {
        if let gate = RustGateway.failoverRecordSuccess(
            gate: RustGatewayFailoverState(
                threshold: threshold, windowMs: windowMs,
                cooldownMs: cooldownMs, failureTimesMs: failureTimesMs,
                lastTriggeredMs: lastTriggeredMs)) {
            failureTimesMs = gate.failureTimesMs
            lastTriggeredMs = gate.lastTriggeredMs
            return
        }
        failureTimesMs.removeAll()
    }
}

/// 一次节点切换记录。reason 只写脱敏原因
/// （manual / auto_fastest / failover / subscription_update）。
public struct GatewayB2SwitchRecord: Codable, Equatable, Sendable {
    public var atMs: Int64
    public var fromName: String?
    public var toName: String?
    public var reason: String
    public init(
        atMs: Int64, fromName: String?, toName: String?, reason: String
    ) {
        self.atMs = atMs
        self.fromName = fromName
        self.toName = toName
        self.reason = reason
    }
}

/// 切换记录环形日志，线程安全，只保留最近 capacity 条（默认 50）。
public final class GatewayB2SwitchLog: @unchecked Sendable {
    private let capacity: Int
    private let lock = NSLock()
    private var records: [GatewayB2SwitchRecord] = []

    public init(capacity: Int = 50) {
        self.capacity = max(1, capacity)
    }

    public func record(_ record: GatewayB2SwitchRecord) {
        lock.lock()
        defer { lock.unlock() }
        if let rust = RustGateway.switchLogAppend(
            records: records, record: record, capacity: capacity) {
            records = rust
            return
        }
        records.append(record)
        if records.count > capacity {
            records.removeFirst(records.count - capacity)
        }
    }

    public func record(
        atMs: Int64, fromName: String?, toName: String?, reason: String
    ) {
        record(GatewayB2SwitchRecord(
            atMs: atMs, fromName: fromName, toName: toName, reason: reason))
    }

    public func snapshot() -> [GatewayB2SwitchRecord] {
        lock.lock()
        defer { lock.unlock() }
        return records
    }

    public func clear() {
        lock.lock()
        defer { lock.unlock() }
        records.removeAll()
    }

    /// 逐行文本（旧 → 新）：`<atMs> <from|-> -> <to|-> : <reason>`。
    public func lines() -> [String] {
        if let rust = RustGateway.switchLogLines(records: snapshot()) {
            return rust
        }
        return snapshot().map { record in
            "\(record.atMs) \(oneLine(record.fromName) ?? "-") -> "
                + "\(oneLine(record.toName) ?? "-") : "
                + "\(oneLine(record.reason) ?? "")"
        }
    }

    private func oneLine(_ value: String?) -> String? {
        guard let value else { return nil }
        let flattened = value
            .replacingOccurrences(of: "\n", with: " ")
            .replacingOccurrences(of: "\r", with: " ")
            .trimmingCharacters(in: .whitespaces)
        return flattened.isEmpty ? nil : flattened
    }
}

// MARK: - 路由判定（bypass / 直连 / 节点 / 拒绝 + 内核 fail-closed）

public enum GatewayB2Route: String, Codable, Equatable, Sendable {
    /// 本机/私网/平台域：不经网关规则，直接放行本机流量。
    case bypass = "BYPASS"
    /// 豆包字节系 / 国内精选 / 用户 DIRECT：直连出口。
    case direct = "DIRECT"
    /// 走选中节点（依赖出站内核，缺失时 fail-closed）。
    case node = "NODE"
    /// 广告或用户 REJECT：拒绝连接。
    case reject = "REJECT"
}

/// 一次路由判定结果（诊断可见命中规则与 fail-closed 原因）。
public struct GatewayB2RouteDecision: Equatable, Sendable {
    public var route: GatewayB2Route
    public var hitRule: GatewayB2Rule?
    /// 非 nil 表示该路由当前不可执行（如节点路由但内核缺失），
    /// 调用方必须拒绝连接并明说，绝不改直连。
    public var failClosedReason: String?
    public var executable: Bool { failClosedReason == nil }

    public init(
        route: GatewayB2Route, hitRule: GatewayB2Rule?,
        failClosedReason: String?
    ) {
        self.route = route
        self.hitRule = hitRule
        self.failClosedReason = failClosedReason
    }
}

public enum GatewayB2RoutePolicy {
    /// 内核缺失时节点路由的统一明说（UI / 诊断 / 错误共用一句）。
    public static let kernelMissingReason =
        "iOS 出站内核缺失（无 libshoes 打包），节点路由 fail-closed，拒绝直连兜底"

    /// 不带规则的基础判定（与安卓 decide 同口径）。
    public static func decide(host: String) -> GatewayB2Route {
        let normalized = GatewayB2Host.normalize(host)
        if normalized.isEmpty { return .node }
        if normalized == "localhost" || normalized.hasSuffix(".local")
            || normalized.hasSuffix(".ts.net")
            || normalized == "cococolo.xyz"
            || normalized.hasSuffix(".cococolo.xyz") {
            return .bypass
        }
        if let v4 = GatewayB2IP.parseIPv4(normalized) {
            let a = (v4 >> 24) & 0xFF
            let b = (v4 >> 16) & 0xFF
            if a == 127 || a == 10 || (a == 172 && (16...31).contains(b))
                || (a == 192 && b == 168)
                || (a == 100 && (64...127).contains(b))
                || a == 0 || (a == 169 && b == 254) {
                return .bypass
            }
            return .node
        }
        if normalized.contains(":") { return .node } // IPv6 字面量走节点
        if GatewayB2DoubaoDirectPolicy.isDirect(host: normalized) {
            return .direct
        }
        return .node
    }

    /// 带规则判定：bypass 先行（不被用户/广告规则改道），
    /// 其余按规则引擎，用户规则可把国内域名改走节点等。
    public static func decideWithRules(
        host: String, userRules: [GatewayB2Rule], adBlockEnabled: Bool
    ) -> (route: GatewayB2Route, hitRule: GatewayB2Rule?) {
        let base = decide(host: host)
        if base == .bypass { return (base, nil) }
        guard let hit = GatewayB2RuleEngine.decide(
            host: host, userRules: userRules,
            adBlockEnabled: adBlockEnabled) else {
            return (base, nil)
        }
        switch hit.action {
        case .direct: return (.direct, hit.rule)
        case .node: return (.node, hit.rule)
        case .reject: return (.reject, hit.rule)
        }
    }

    /// 完整判定：节点路由在内核不可用 / 无选中节点时 fail-closed。
    /// 直连 / bypass / reject 不依赖内核，照常可执行。
    public static func resolve(
        host: String,
        userRules: [GatewayB2Rule],
        adBlockEnabled: Bool,
        kernelAvailable: Bool,
        selectedNodeName: String?
    ) -> GatewayB2RouteDecision {
        if let rust = RustGateway.routeResolve(
            host: host, userRules: userRules,
            adBlockEnabled: adBlockEnabled,
            kernelAvailable: kernelAvailable,
            selectedNodeName: selectedNodeName) { return rust }
        let (route, hitRule) = decideWithRules(
            host: host, userRules: userRules,
            adBlockEnabled: adBlockEnabled)
        guard route == .node else {
            return GatewayB2RouteDecision(
                route: route, hitRule: hitRule, failClosedReason: nil)
        }
        if !kernelAvailable {
            return GatewayB2RouteDecision(
                route: route, hitRule: hitRule,
                failClosedReason: kernelMissingReason)
        }
        let selected = selectedNodeName?.trimmingCharacters(
            in: .whitespaces) ?? ""
        if selected.isEmpty {
            return GatewayB2RouteDecision(
                route: route, hitRule: hitRule,
                failClosedReason: "未选中可用节点，节点路由 fail-closed，拒绝直连兜底")
        }
        return GatewayB2RouteDecision(
            route: route, hitRule: hitRule, failClosedReason: nil)
    }
}


/// 真诊断报告（纯逻辑）：路由试算必须连同开关/代理/内核/订阅
/// 真实状态一起报；关网关或代理未应用时不得报「可执行」假绿。
public enum GatewayB2DiagnosticReport {
    public static func lines(
        host: String,
        state: GatewayB2State,
        snapshot: GatewayB2Runtime.Snapshot,
        kernelAvailable: Bool,
        kernelUnavailableReason: String
    ) -> [String] {
        let trimmed = host.trimmingCharacters(in: .whitespaces)
        let decision = GatewayB2RoutePolicy.resolve(
            host: trimmed, userRules: state.userRules,
            adBlockEnabled: state.adBlockEnabled,
            kernelAvailable: kernelAvailable,
            selectedNodeName: state.subscription.activeNode()?.name)
        var lines: [String] = []
        lines.append("host=\(trimmed.isEmpty ? "(空)" : trimmed)")
        lines.append("网关开关=\(state.enabled ? "开" : "关（默认）")")
        let sub = state.subscription
        if sub.url.trimmingCharacters(in: .whitespaces).isEmpty
            && sub.nodes.isEmpty {
            lines.append("订阅=未设置（无订阅节点）")
        } else {
            lines.append(
                "订阅=\(sub.url.isEmpty ? "链接未设置" : "已设置")"
                    + "，节点=\(sub.nodes.count)"
                    + "，更新=\(sub.lastUpdatedAtMs > 0 ? String(sub.lastUpdatedAtMs) : "从未")")
        }
        if let error = sub.lastError, !error.isEmpty {
            lines.append("订阅最近错误=\(error)")
        }
        lines.append(
            "本地代理=\(snapshot.proxyPort.map { "127.0.0.1:\($0)" } ?? "未启动")"
                + "，proxyConfigurations 已应用=\(snapshot.proxyApplied)")
        lines.append(
            "内核可用=\(kernelAvailable ? "是" : "否")"
                + "，内核 SOCKS=\(snapshot.kernelSocksPort.map(String.init) ?? "未就绪")")
        if !kernelAvailable {
            lines.append("内核状态=\(kernelUnavailableReason)")
        }
        let activeNode = state.subscription.activeNode()
        if let activeNode, let nodeError = activeNode.config.validate() {
            lines.append(
                "当前节点=\(activeNode.name)（已存但无效：\(nodeError)）")
        } else {
            lines.append("当前节点=\(activeNode?.name ?? "未选")")
        }
        lines.append("路由=\(decision.route.rawValue)")
        if let hit = decision.hitRule {
            lines.append("命中规则=\(hit.clashLine)（source=\(hit.source)）")
        } else {
            lines.append("命中规则=无（走默认判定）")
        }
        if snapshot.enabled != state.enabled {
            // 双向失配先于开/关分支：界面关但运行时仍开（停机竞态）
            // 不得报不经网关；界面开但运行时未启用同样 fail-closed。
            lines.append(state.enabled
                ? "判定=状态不一致：开关开但运行时未启用，fail-closed"
                : "判定=状态不一致：开关关但运行时仍启用，fail-closed")
        } else if !state.enabled
            && (snapshot.proxyPort != nil || snapshot.proxyApplied) {
            lines.append(
                "判定=状态不一致：开关关但代理/覆盖仍在（残留），fail-closed")
        } else if !state.enabled {
            lines.append("判定=网关关，不经网关（以上仅路由试算）")
        } else {
            switch GatewayB2LoadGate.decision(
                enabled: state.enabled,
                proxyPort: snapshot.proxyPort,
                proxyApplied: snapshot.proxyApplied,
                route: decision.route,
                kernelAvailable: kernelAvailable,
                selectedNodeName: state.subscription.activeNode()?.name) {
            case .directAllowed:
                // 本分支在 state.enabled 时到达：direct/bypass 按规则
                // 直连，不得误报网关关；关网关已在上方单独判定。
                lines.append(state.enabled
                    ? "判定=网关开，该目标按规则直连/绕过（不经节点）"
                    : "判定=网关关，不经网关（以上仅路由试算）")
            case .failClosed(let reason):
                lines.append("判定=fail-closed：\(reason)")
            case .viaProxy(let port):
                if decision.route == .node && activeNode == nil {
                    lines.append(
                        "判定=fail-closed：未选中可用节点，"
                            + "节点路由拒绝（不直连兜底）")
                } else if decision.route == .node,
                    let nodeError = activeNode?.config.validate() {
                    // 选中节点已存但配置无效：与安卓
                    // nodeValidationError 同口径 fail-closed，
                    // 不得报经本地代理执行假绿。DIRECT/BYPASS/
                    // REJECT 不经此分支，不被坏节点阻断。
                    lines.append(
                        "判定=fail-closed：节点已存但无效（\(nodeError)），"
                            + "节点路由拒绝（不直连兜底）")
                } else if decision.route == .node
                    && snapshot.kernelSocksPort == nil {
                    lines.append(
                        "判定=fail-closed：内核 SOCKS 未就绪，"
                            + "节点路由拒绝（不直连兜底）")
                } else if let reason = decision.failClosedReason {
                    lines.append("判定=fail-closed：\(reason)")
                } else {
                    lines.append(
                        "判定=经本地代理 127.0.0.1:\(port) 执行"
                            + "（出口未实测）")
                }
            }
        }
        if let error = snapshot.lastError, !error.isEmpty {
            lines.append("运行时最近错误=\(error)")
        }
        lines.append("出口 IP=未实测（NOT_RUN，真实节点未验）")
        lines.append("TUN=iOS 无 TUN（形态一 App 内网关）")
        return lines
    }
}

// MARK: - 出站内核接口（集成点；当前实现 = 缺失，fail-closed）

public enum GatewayB2KernelError: Error, Equatable, Sendable {
    case kernelMissing(reason: String)
    case startFailed(reason: String)
}

/// 出站内核集成点。将来 shoes Rust static lib 打成 xcframework
/// 后实现本协议：start 起本地 SOCKS5 入站并返回端口，
/// loopback CONNECT 代理把节点路由转发到该 SOCKS 上游
/// （域名透传、远端解析，与安卓同形）。在此之前只有
/// GatewayB2MissingKernel，节点路由一律拒绝并明说。
public protocol GatewayB2OutboundKernel: Sendable {
    var isAvailable: Bool { get }
    var unavailableReason: String { get }
    func start(node: GatewayB2NodeConfig) async throws -> UInt16
    func stop()
}

/// 当前 iOS 的内核实现：没有。isAvailable 恒 false，
/// start 恒抛 kernelMissing，绝不假装已通。
public struct GatewayB2MissingKernel: GatewayB2OutboundKernel {
    public init() {}
    public var isAvailable: Bool { false }
    public var unavailableReason: String {
        GatewayB2RoutePolicy.kernelMissingReason
    }
    public func start(node: GatewayB2NodeConfig) async throws -> UInt16 {
        throw GatewayB2KernelError.kernelMissing(reason: unavailableReason)
    }
    public func stop() {}
}

/// 加载门：开关关 = 正常直连四腿；开关开 = 本地代理就绪且
/// proxyConfigurations 设置成功前不许 load；节点路由还要内核
/// 可用且有选中节点。任一不满足 fail-closed，不改直连。
public enum GatewayB2LoadGate {
    public enum Decision: Equatable, Sendable {
        case directAllowed
        case viaProxy(port: UInt16)
        case failClosed(reason: String)
    }

    public static func decision(
        enabled: Bool,
        proxyPort: UInt16?,
        proxyApplied: Bool,
        route: GatewayB2Route,
        kernelAvailable: Bool,
        selectedNodeName: String?
    ) -> Decision {
        if let rust = RustGateway.loadGateDecision(
            enabled: enabled, proxyPort: proxyPort,
            proxyApplied: proxyApplied, route: route,
            kernelAvailable: kernelAvailable,
            selectedNodeName: selectedNodeName) { return rust }
        guard enabled else { return .directAllowed }
        guard let proxyPort, proxyPort > 0 else {
            return .failClosed(
                reason: "网关开关开但本地代理未启动，拒绝直连加载（fail-closed）")
        }
        guard proxyApplied else {
            return .failClosed(
                reason: "网关代理配置未设置成功，拒绝加载（fail-closed）")
        }
        if route == .node {
            if !kernelAvailable {
                return .failClosed(
                    reason: GatewayB2RoutePolicy.kernelMissingReason)
            }
            let selected = selectedNodeName?.trimmingCharacters(
                in: .whitespaces) ?? ""
            if selected.isEmpty {
                return .failClosed(
                    reason: "未选中可用节点，拒绝直连加载（fail-closed）")
            }
        }
        if route == .reject {
            return .failClosed(reason: "命中 REJECT 规则，拒绝连接")
        }
        return .viaProxy(port: proxyPort)
    }

    /// 数据仓应用结果判定（GPT 阻断）：代理已应用但确认
    /// 过期/失败时整体失败，调用方必须返回 false 且不 load，
    /// 加载门保持 fail-closed。无需确认（清配置）只看 applied。
    public static func storeApplySucceeded(
        applied: Bool, needsConfirm: Bool, confirmed: Bool
    ) -> Bool {
        if let rust = RustGateway.storeApplySucceeded(
            applied: applied, needsConfirm: needsConfirm,
            confirmed: confirmed) { return rust }
        return applied && (!needsConfirm || confirmed)
    }

    /// 所有 load 入口统一经此门：failClosed 时绝不执行加载动作。
    @discardableResult
    public static func guardLoad(
        _ decision: Decision, load: () -> Void
    ) -> Bool {
        if case .failClosed = decision { return false }
        load()
        return true
    }
}

/// App 内 WKWebView 入口覆盖注册表（E round3 返工）。
/// 全仓实查（import WebKit / WKWebViewConfiguration /
/// SFSafariViewController / ASWebAuthenticationSession）：
/// 生产代码只有两个 WKWebView 创建点——网页腿席位与网关
/// 探针页；无通用内嵌浏览器、无打开链接 WebView、无
/// SafariServices。WebSeatViews 只包装席位已有 WebView，
/// 不新建。附件 URL 预览改 App 内浏览器
/// (GatewayAttachmentPreview，统一 WKWebView 创建入口，
/// 同接线+加载门)，不再 UIApplication.shared.open 交
/// 系统浏览器绕过网关。
/// 新增 WKWebView 创建点必须先登记到这里并接入同一
/// GatewayB2WebViewWiring + GatewayB2LoadGate，否则
/// testWebViewCoverageRegistry 失败提醒补登记。
public enum GatewayWebViewCoverage {
    public enum Surface: String, CaseIterable, Equatable, Sendable {
        /// 网页腿席位（WebSeatSession，含登录浏览器与隐藏宿主，
        /// 同一个 WebView 实例两种呈现）。
        case webSeat
        /// 网关阶段 A 探针页（开发者选项，独立 nonPersistent
        /// 数据仓 + 自有 loopback 代理）。
        case gatewayProbe
        /// 附件 URL 预览：App 内浏览器（统一创建入口）。
        case attachmentPreview
    }

    public struct Entry: Equatable, Sendable {
        public let surface: Surface
        /// 创建点（文件:符号），审查可逐一核对。
        public let creationSite: String
        /// 是否为 App 内 WKWebView。
        public let isInAppWebView: Bool
        /// 是否经 GatewayB2WebViewWiring 应用 proxyConfigurations。
        public let usesGatewayWiring: Bool
        /// 是否经 GatewayB2LoadGate 加载门（fail-closed）。
        public let usesLoadGate: Bool
        public init(
            surface: Surface, creationSite: String,
            isInAppWebView: Bool, usesGatewayWiring: Bool,
            usesLoadGate: Bool
        ) {
            self.surface = surface
            self.creationSite = creationSite
            self.isInAppWebView = isInAppWebView
            self.usesGatewayWiring = usesGatewayWiring
            self.usesLoadGate = usesLoadGate
        }
        /// App 内入口必须接线+加载门齐全才算覆盖；
        /// 非 App 内入口永不算覆盖（明说不冒充）。
        public var covered: Bool {
            isInAppWebView && usesGatewayWiring && usesLoadGate
        }
    }

    public static let entries: [Entry] = [
        Entry(
            surface: .webSeat,
            creationSite: "WebSeat.swift:WebSeatSession.init/applyGatewayProxyOnMain",
            isInAppWebView: true,
            usesGatewayWiring: true, usesLoadGate: true),
        Entry(
            surface: .gatewayProbe,
            creationSite: "GatewayProbeView.swift:GatewayProbeModel.runWebViewProbe",
            isInAppWebView: true,
            usesGatewayWiring: true, usesLoadGate: true),
        Entry(
            surface: .attachmentPreview,
            creationSite: "GatewayAttachmentPreview.swift:GatewayAttachmentPreviewViewController",
            isInAppWebView: true,
            usesGatewayWiring: true, usesLoadGate: true),
    ]

    /// 未覆盖的 App 内入口（应恒为空；非空即覆盖缺口）。
    public static var uncoveredInAppSurfaces: [Surface] {
        entries.filter { $0.isInAppWebView && !$0.covered }
            .map(\.surface)
    }
}

// MARK: - 订阅状态 / 网关状态（Codable，Keychain 存储）

/// 订阅状态（字段与安卓 GatewaySubscriptionState 同名）。
/// url 与节点凭据只进 Keychain，不进日志 / description。
public struct GatewayB2SubscriptionState: Codable, Equatable, Sendable,
    CustomStringConvertible {
    public var url: String
    public var nodes: [GatewayB2SubscriptionNode]
    public var manualName: String?
    public var autoName: String?
    /// 运行时当前节点：故障切换后指向备选，manualName 保留待恢复
    /// （与安卓 currentId/manualId 分离同口径）；nil 时按手动/自动解析。
    public var currentName: String?
    public var intervalHours: Int
    public var lastUpdatedAtMs: Int64
    public var lastError: String?
    public var latenciesMs: [String: Int64]

    public init(
        url: String = "",
        nodes: [GatewayB2SubscriptionNode] = [],
        manualName: String? = nil,
        autoName: String? = nil,
        currentName: String? = nil,
        intervalHours: Int = 24,
        lastUpdatedAtMs: Int64 = 0,
        lastError: String? = nil,
        latenciesMs: [String: Int64] = [:]
    ) {
        self.url = url
        self.nodes = nodes
        self.manualName = manualName
        self.autoName = autoName
        self.currentName = currentName
        self.intervalHours = intervalHours
        self.lastUpdatedAtMs = lastUpdatedAtMs
        self.lastError = lastError
        self.latenciesMs = latenciesMs
    }

    private enum CodingKeys: String, CodingKey {
        case url, nodes, manualName, autoName, currentName, intervalHours
        case lastUpdatedAtMs, lastError, latenciesMs
    }

    public init(from decoder: Decoder) throws {
        let box = try decoder.container(keyedBy: CodingKeys.self)
        url = try box.decodeIfPresent(String.self, forKey: .url) ?? ""
        nodes = try box.decodeIfPresent(
            [GatewayB2SubscriptionNode].self, forKey: .nodes) ?? []
        manualName = try box.decodeIfPresent(String.self, forKey: .manualName)
        autoName = try box.decodeIfPresent(String.self, forKey: .autoName)
        // 旧存量无 currentName：nil 按手动/自动解析，兼容读回。
        currentName = try box.decodeIfPresent(
            String.self, forKey: .currentName)
        intervalHours = try box.decodeIfPresent(
            Int.self, forKey: .intervalHours) ?? 24
        lastUpdatedAtMs = try box.decodeIfPresent(
            Int64.self, forKey: .lastUpdatedAtMs) ?? 0
        lastError = try box.decodeIfPresent(String.self, forKey: .lastError)
        latenciesMs = try box.decodeIfPresent(
            [String: Int64].self, forKey: .latenciesMs) ?? [:]
    }

    public var description: String {
        "GatewayB2SubscriptionState(nodes=\(nodes.count), "
            + "manual=\(manualName ?? "-"), auto=\(autoName ?? "-"), "
            + "intervalHours=\(intervalHours), url=<redacted>)"
    }

    /// 当前生效节点：运行时 currentName（故障切换结果）优先，
    /// 其次手动，再自动最快；currentName 指向已删节点时回退
    /// 手动/自动，不指向幽灵节点。都没有返回 nil。
    public func activeNode() -> GatewayB2SubscriptionNode? {
        if let rust = RustGateway.activeNodeName(
            currentName: currentName, manualName: manualName,
            autoName: autoName,
            availableNames: nodes.map { $0.name }) {
            guard let name = rust else { return nil }
            return nodes.first { $0.name == name }
        }
        let names = Set(nodes.map { $0.name })
        if let currentName, names.contains(currentName) {
            return nodes.first { $0.name == currentName }
        }
        guard let name = GatewayB2NodeSelection.resolve(
            manualName: manualName, autoName: autoName,
            availableNames: names) else {
            return nil
        }
        return nodes.first { $0.name == name }
    }

    /// 订阅自动更新是否到期（纯逻辑）。
    public func isUpdateDue(nowMs: Int64) -> Bool {
        GatewayB2SubscriptionSchedule.isDue(
            lastUpdatedAtMs: lastUpdatedAtMs,
            intervalHours: intervalHours, nowMs: nowMs)
    }
}

public enum GatewayB2SubscriptionSchedule {
    /// intervalHours <= 0 不自动更新恒 false；从未更新到期 true；
    /// 时钟回拨（nowMs < lastUpdatedAtMs）未到期。
    public static func isDue(
        lastUpdatedAtMs: Int64, intervalHours: Int, nowMs: Int64
    ) -> Bool {
        if let rust = RustGateway.subscriptionIsDue(
            lastUpdatedAtMs: lastUpdatedAtMs,
            intervalHours: intervalHours, nowMs: nowMs) { return rust }
        if intervalHours <= 0 { return false }
        if lastUpdatedAtMs <= 0 { return true }
        let intervalMs = Int64(intervalHours) * 60 * 60 * 1000
        return nowMs - lastUpdatedAtMs >= intervalMs
    }
}

/// 订阅自动更新接线判定（E 单）：有已存订阅链接且到期才自动拉取；
/// 无链接 / 间隔关 / 未到期一律不拉。拉取失败保留旧节点由
/// 调用方 importFromURL 的既有失败路径保证，本判定不清空状态。
public enum GatewayB2SubscriptionAutoUpdate {
    public static func shouldUpdate(
        subscription: GatewayB2SubscriptionState, nowMs: Int64
    ) -> Bool {
        if let rust = RustGateway.subscriptionShouldUpdate(
            url: subscription.url,
            lastUpdatedAtMs: subscription.lastUpdatedAtMs,
            intervalHours: subscription.intervalHours,
            nowMs: nowMs) { return rust }
        let url = subscription.url.trimmingCharacters(
            in: .whitespacesAndNewlines)
        guard !url.isEmpty else { return false }
        return subscription.isUpdateDue(nowMs: nowMs)
    }

    /// 间隔输入解析：空/非法/负数保留旧值，不静默改 24；
    /// 0 = 关自动更新（合法）；上限 720 小时防溢出。
    public static func clampIntervalHours(
        text: String, fallback: Int
    ) -> Int {
        if let rust = RustGateway.clampIntervalHours(
            text: text, fallback: fallback) { return rust }
        let trimmed = text.trimmingCharacters(
            in: .whitespacesAndNewlines)
        guard let value = Int(trimmed), value >= 0 else {
            return fallback
        }
        return min(value, 720)
    }
}

/// 网关总状态：开关默认关、广告拦截默认关（与安卓同口径）。
public struct GatewayB2State: Codable, Equatable, Sendable {
    public var enabled: Bool
    public var subscription: GatewayB2SubscriptionState
    public var userRules: [GatewayB2Rule]
    public var adBlockEnabled: Bool

    public init(
        enabled: Bool = false,
        subscription: GatewayB2SubscriptionState = .init(),
        userRules: [GatewayB2Rule] = [],
        adBlockEnabled: Bool = false
    ) {
        self.enabled = enabled
        self.subscription = subscription
        self.userRules = userRules
        self.adBlockEnabled = adBlockEnabled
    }

    private enum CodingKeys: String, CodingKey {
        case enabled, subscription, userRules, adBlockEnabled
    }

    public init(from decoder: Decoder) throws {
        let box = try decoder.container(keyedBy: CodingKeys.self)
        enabled = try box.decodeIfPresent(Bool.self, forKey: .enabled) ?? false
        subscription = try box.decodeIfPresent(
            GatewayB2SubscriptionState.self, forKey: .subscription) ?? .init()
        userRules = try box.decodeIfPresent(
            [GatewayB2Rule].self, forKey: .userRules) ?? []
        adBlockEnabled = try box.decodeIfPresent(
            Bool.self, forKey: .adBlockEnabled) ?? false
    }
}


/// User-rule table production entry (rule import / single add):
/// domain-suffix user rules are deduped and validated by the Rust
/// core user-rule table (`gateway_dedup_user_rules` /
/// `gateway_validate_user_rules`), later occurrence wins, and the
/// surviving rules keep their original relative order so first-hit
/// priority against other rule kinds is unchanged. Non-suffix
/// rules (domain / keyword / CIDR) are not core suffix rules and
/// pass through untouched. Binding failure falls back to the
/// legacy Swift dedup/validation below. A validation error
/// rejects the whole apply and leaves the existing rules intact.
public enum GatewayB2UserRuleTable {
    /// Normalized dedup key: trim, strip leading dots, lowercase,
    /// strip trailing dots (same key the core table uses).
    static func normalizedSuffix(_ raw: String) -> String {
        var value = raw.trimmingCharacters(in: .whitespaces)
            .lowercased()
        while value.hasPrefix(".") { value.removeFirst() }
        while value.hasSuffix(".") { value.removeLast() }
        return value
    }

    private static func isSuffixUserRule(_ rule: GatewayB2Rule) -> Bool {
        rule.kind == .domainSuffix && rule.source == "user"
    }

    /// Apply incoming user rules onto the existing list.
    /// Returns the new list, or an error string with the existing
    /// list unchanged.
    public static func applying(
        _ incoming: [GatewayB2Rule],
        to existing: [GatewayB2Rule]
    ) -> (rules: [GatewayB2Rule], error: String?) {
        let combined = existing + incoming
        let suffixRules = combined.filter(isSuffixUserRule)
        let tuples = suffixRules.map {
            (suffix: $0.value, action: $0.action)
        }
        // Dedup first (later wins), then validate the survivors:
        // core validation rejects duplicate suffixes, which dedup
        // has already resolved.
        let deduped: [(suffix: String, action: GatewayB2RuleAction)]
        if let rust = RustGateway.dedupUserRules(tuples) {
            deduped = rust
        } else {
            var byKey: [String: (suffix: String,
                                 action: GatewayB2RuleAction)] = [:]
            for tuple in tuples {
                let key = normalizedSuffix(tuple.suffix)
                byKey[key] = (suffix: key, action: tuple.action)
            }
            deduped = byKey.values.sorted { $0.suffix < $1.suffix }
        }
        if let verdict = RustGateway.validateUserRules(deduped) {
            if let error = verdict {
                return (existing, "用户规则校验失败：\(error)")
            }
        } else {
            // Legacy Swift validation (binding unavailable).
            for tuple in deduped {
                let key = normalizedSuffix(tuple.suffix)
                if key.isEmpty
                    || key.contains(where: { $0.isWhitespace })
                    || key.contains("/") || key.contains("://") {
                    return (existing,
                            "用户规则校验失败：后缀无效 '\(tuple.suffix)'")
                }
            }
        }
        let surviving = Dictionary(
            deduped.map {
                (normalizedSuffix($0.suffix), $0)
            },
            uniquingKeysWith: { _, later in later })
        var lastIndexByKey: [String: Int] = [:]
        for (index, rule) in combined.enumerated()
        where isSuffixUserRule(rule) {
            lastIndexByKey[normalizedSuffix(rule.value)] = index
        }
        var result: [GatewayB2Rule] = []
        for (index, rule) in combined.enumerated() {
            guard isSuffixUserRule(rule) else {
                result.append(rule)
                continue
            }
            let key = normalizedSuffix(rule.value)
            guard lastIndexByKey[key] == index,
                  let kept = surviving[key] else { continue }
            result.append(GatewayB2Rule(
                kind: .domainSuffix,
                value: normalizedSuffix(kept.suffix),
                action: kept.action, source: "user"))
        }
        return (result, nil)
    }
}

extension GatewayB2State {
    /// Production user-rule apply used by rule import and single
    /// add in the gateway view. Mutates only on success; returns
    /// an error string (rules unchanged) on validation failure.
    @discardableResult
    public mutating func applyUserRules(
        _ incoming: [GatewayB2Rule]
    ) -> String? {
        let outcome = GatewayB2UserRuleTable.applying(
            incoming, to: userRules)
        if let error = outcome.error { return error }
        userRules = outcome.rules
        return nil
    }
}

/// Subscription-import cleanup production entry: manual/auto/
/// current names and stored latencies that point at nodes absent
/// from the freshly imported list are dropped, Rust first with
/// legacy Swift fallback. Used by the gateway view import path.
public enum GatewayB2SubscriptionImportCleanup {
    public static func apply(
        to subscription: inout GatewayB2SubscriptionState,
        availableNames: Set<String>
    ) {
        if let cleanup = RustGateway.subscriptionCleanup(
            manualName: subscription.manualName,
            autoName: subscription.autoName,
            currentName: subscription.currentName,
            latencyNames: Array(subscription.latenciesMs.keys),
            availableNames: Array(availableNames)) {
            subscription.manualName = cleanup.manualName
            subscription.autoName = cleanup.autoName
            subscription.currentName = cleanup.currentName
            let keep = Set(cleanup.latencyNames)
            subscription.latenciesMs = subscription.latenciesMs.filter {
                keep.contains($0.key)
            }
            return
        }
        if let manual = subscription.manualName,
           !availableNames.contains(manual) {
            subscription.manualName = nil
        }
        if let auto = subscription.autoName,
           !availableNames.contains(auto) {
            subscription.autoName = nil
        }
        if let current = subscription.currentName,
           !availableNames.contains(current) {
            subscription.currentName = nil
        }
        subscription.latenciesMs = subscription.latenciesMs.filter {
            availableNames.contains($0.key)
        }
    }
}

/// Speed-test selection production entry: manual node reachable
/// again restores manual, otherwise current follows the fastest
/// auto pick; Rust first with legacy Swift fallback. Used by the
/// gateway view speed-test path.
public enum GatewayB2SpeedTestSelection {
    public static func apply(
        to subscription: inout GatewayB2SubscriptionState,
        results: [GatewayB2NodeLatency]
    ) {
        if let selection = RustGateway.speedSelection(
            manualName: subscription.manualName,
            currentName: subscription.currentName,
            latencies: results) {
            subscription.autoName = selection.autoName
            subscription.currentName = selection.currentName
            return
        }
        subscription.autoName =
            GatewayB2NodeSelection.pickFastest(results)
        let reachable = Set(
            results.filter { $0.ok }.map { $0.nodeName })
        if let manual = subscription.manualName,
           reachable.contains(manual) {
            subscription.currentName = manual
        } else if subscription.manualName == nil {
            subscription.currentName = subscription.autoName
        }
    }
}

public enum GatewayB2KeychainError: Error, Equatable, Sendable {
    case operationFailed(status: Int32)
    case encodingFailed
}

/// Keychain 存储：订阅链接与节点凭据只进 Keychain
/// （generic password，afterFirstUnlockThisDeviceOnly，
/// 不进 iCloud 同步、不进日志）。纯逻辑测试不碰真 Keychain，
/// 只测 Codable 往返；本类型供 App 运行时调用。
public enum GatewayB2KeychainStore {
    public static let service = "wherevercode.gateway-b2"
    public static let stateAccount = "gateway-b2-state"

    public static func saveState(_ state: GatewayB2State) throws {
        let encoder = JSONEncoder()
        encoder.outputFormatting = [.sortedKeys]
        guard let data = try? encoder.encode(state) else {
            throw GatewayB2KeychainError.encodingFailed
        }
        try save(data: data, account: stateAccount)
    }

    /// 无存量返回 nil；存量损坏抛错（fail-closed，不猜默认节点）。
    public static func loadState() throws -> GatewayB2State? {
        guard let data = try load(account: stateAccount) else { return nil }
        return try JSONDecoder().decode(GatewayB2State.self, from: data)
    }

    public static func deleteState() throws {
        try delete(account: stateAccount)
    }

    /// 可注入的 Keychain 后端（测试更新失败时旧数据可读）。
    public struct Backend: Sendable {
        public var update: @Sendable (Data, String) -> Int32
        public var add: @Sendable (Data, String) -> Int32
        public init(
            update: @escaping @Sendable (Data, String) -> Int32,
            add: @escaping @Sendable (Data, String) -> Int32
        ) {
            self.update = update
            self.add = add
        }
    }

    public static let systemBackend = Backend(
        update: { data, account in
            let query: [String: Any] = [
                kSecClass as String: kSecClassGenericPassword,
                kSecAttrService as String: service,
                kSecAttrAccount as String: account,
            ]
            let attributes: [String: Any] = [
                kSecValueData as String: data,
                kSecAttrAccessible as String:
                    kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly,
            ]
            return SecItemUpdate(
                query as CFDictionary, attributes as CFDictionary)
        },
        add: { data, account in
            let attributes: [String: Any] = [
                kSecClass as String: kSecClassGenericPassword,
                kSecAttrService as String: service,
                kSecAttrAccount as String: account,
                kSecValueData as String: data,
                kSecAttrAccessible as String:
                    kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly,
            ]
            return SecItemAdd(attributes as CFDictionary, nil)
        })

    /// 先 SecItemUpdate、不存在再 Add：更新失败时旧数据
    /// 原样可读，绝不先删后加把旧凭据删没（GPT 阻断）。
    public static func save(
        data: Data, account: String, backend: Backend = systemBackend
    ) throws {
        let updateStatus = backend.update(data, account)
        if updateStatus == errSecSuccess { return }
        guard updateStatus == errSecItemNotFound else {
            throw GatewayB2KeychainError.operationFailed(
                status: updateStatus)
        }
        let addStatus = backend.add(data, account)
        guard addStatus == errSecSuccess else {
            throw GatewayB2KeychainError.operationFailed(status: addStatus)
        }
    }

    public static func load(account: String) throws -> Data? {
        let query: [String: Any] = [
            kSecClass as String: kSecClassGenericPassword,
            kSecAttrService as String: service,
            kSecAttrAccount as String: account,
            kSecReturnData as String: true,
            kSecMatchLimit as String: kSecMatchLimitOne,
        ]
        var item: CFTypeRef?
        let status = SecItemCopyMatching(query as CFDictionary, &item)
        if status == errSecItemNotFound { return nil }
        guard status == errSecSuccess else {
            throw GatewayB2KeychainError.operationFailed(status: status)
        }
        return item as? Data
    }

    public static func delete(account: String) throws {
        let query: [String: Any] = [
            kSecClass as String: kSecClassGenericPassword,
            kSecAttrService as String: service,
            kSecAttrAccount as String: account,
        ]
        let status = SecItemDelete(query as CFDictionary)
        guard status == errSecSuccess || status == errSecItemNotFound else {
            throw GatewayB2KeychainError.operationFailed(status: status)
        }
    }
}
// MARK: - 运行时接线（loopback 代理 + 加载门 + WebView 配置应用）

/// 已启动代理的句柄（测试可注入假 starter，不起真监听）。
public struct GatewayB2ProxyHandle: Sendable {
    public var port: UInt16
    public var credential: GatewayCallerCredential
    /// 本地固定代理端口（nil = 启动失败，见 localProxyError；
    /// 与安卓同口径：本地失败不拖垮 WebView 入口）。
    public var localHttpPort: UInt16?
    public var localSocksPort: UInt16?
    public var localProxyError: String?
    public var stop: @Sendable () -> Void
    public init(
        port: UInt16, credential: GatewayCallerCredential,
        localHttpPort: UInt16? = nil, localSocksPort: UInt16? = nil,
        localProxyError: String? = nil,
        stop: @escaping @Sendable () -> Void
    ) {
        self.port = port
        self.credential = credential
        self.localHttpPort = localHttpPort
        self.localSocksPort = localSocksPort
        self.localProxyError = localProxyError
        self.stop = stop
    }
}

/// 网关运行时（形态一接线核心，D 返修）：
/// - 开关开：启动 loopback CONNECT 代理（路由按 GatewayB2RoutePolicy
///   实时判定：bypass 私网直连、直连类校验公网、REJECT 拒绝、
///   节点路由内核缺失 502 明确拒绝），通知已注册的 WebView
///   数据仓应用 proxyConfigurations；
/// - proxyApplied 只在全部已注册数据仓确认应用后为 true；
///   加载门按数据仓粒度判定，某个数据仓应用失败时只有它
///   fail-closed，不被其它数据仓的成功放行；
/// - 关开关/停止：停代理、通知数据仓清除配置（applier 收到 nil
///   并重建 WebView）、generation 递增；
/// - 配置变更经 configure 实时生效于路由判定，不重启代理。
/// WebKit 侧应用在 WebSeat.swift 的 GatewayB2WebViewWiring，
/// 本类不依赖 WebKit，可 SPM 单测。
public final class GatewayB2Runtime: @unchecked Sendable {
    public static let shared = GatewayB2Runtime()

    public struct Snapshot: Equatable, Sendable {
        public var enabled = false
        public var proxyPort: UInt16?
        public var proxyApplied = false
        /// 已确认应用当前代理配置的数据仓 id 集合（按 WebView 粒度）。
        public var appliedStoreIds: Set<String> = []
        public var lastError: String?
        /// 每次启停递增：WebView 重建与诊断对账用。
        public var generation = 0
        /// shoes 内核本地 SOCKS 入站端口（nil = 内核未就绪，
        /// 节点路由 fail-closed）。
        public var kernelSocksPort: UInt16?
        /// 本地固定代理（18080/18081）实际监听端口与失败原因。
        public var localHttpPort: UInt16?
        public var localSocksPort: UInt16?
        public var localProxyError: String?
    }

    /// 数据仓应用回调：port/credential 非 nil = 设置
    /// proxyConfigurations，nil = 清除并重建 WebView。
    /// 返回是否应用成功（旧系统不支持返回 false）。
    /// generation 与 port 一起标识当次代理配置：stop/re-enable
    /// 后旧回调的迟到确认不得按新配置放行（GPT 打回）。
    public typealias StoreApplier =
        @Sendable (UInt16?, GatewayCallerCredential?, Int) -> Bool

    private let lock = NSLock()
    private var config = GatewayB2State()
    private var kernel: GatewayB2OutboundKernel = GatewayShoesKernel()
    /// 注入内核启动后的本地 SOCKS 端口；nil = 未启动/缺失，
    /// 节点路由 502 fail-closed，不报节点可用。
    private var kernelSocksPort: UInt16?
    /// 每次 enable 开始与每次 stop 递增：锁外 await（内核/代理
    /// 启动）恢复后校验代次，失效的旧启动不得发布端口、不得
    /// 再起 proxy，且须停掉刚启动的内核（GPT P1 竞态）。
    private var enableGeneration = 0
    /// 内核刷新代次：refreshKernel/stop/setEnabled 递增，锁外
    /// await 后校验，旧刷新不得覆盖新状态或复活已停内核。
    private var kernelGeneration = 0
    private var failoverGate = GatewayB2FailoverGate()
    /// 故障切换处理器（模型层注册）：门触发时以脱敏原因回调，
    /// 模型测速备选、改 currentName 并 refreshKernel。
    private var nodeFailureHandler: (@Sendable (String) -> Void)?
    private var handle: GatewayB2ProxyHandle?
    /// 一次注册的身份：同 id 新旧 Session 交替时，旧 token 的
    /// 注销/迟到确认不得动新注册（GPT P2 竞态）。
    private struct Registration {
        let token: UUID
        let applier: StoreApplier
    }
    private var appliers: [String: Registration] = [:]
    /// 已确认应用：注册 token + 当次代理端口/generation，
    /// 三者与当前运行时一致才算已应用。
    private struct AppliedStore {
        let token: UUID
        let port: UInt16
        let generation: Int
    }
    private var appliedStores: [String: AppliedStore] = [:]
    private var current = Snapshot()
    // 默认值使 init 内闭包可弱捕获 self（故障上报回调运行时）。
    private var starter:
        @Sendable (@escaping @Sendable (String, UInt16, Bool)
            -> GatewayProxyRouteDecision) async throws
            -> GatewayB2ProxyHandle = { _ in
            throw GatewayProbeError.noPort
        }

    public init(
        starter: (@Sendable (@escaping @Sendable (String, UInt16, Bool)
            -> GatewayProxyRouteDecision) async throws
            -> GatewayB2ProxyHandle)? = nil
    ) {
        self.starter = starter ?? { [weak self] routeHandler in
            let proxy = GatewayLoopbackProxy(
                routeHandler: routeHandler,
                onNodeFailure: { reason in
                    self?.noteNodeFailure(reason: reason)
                },
                onNodeSuccess: { self?.noteNodeSuccess() })
            let port = try await proxy.start()
            guard let credential = proxy.credential else {
                proxy.stop()
                throw GatewayProbeError.noPort
            }
            // 本地固定端口与安卓同口径：占用 fail-closed 全关并
            // 记诊断，WebView 入口不受影响、仍按原策略判定。
            var localHttp: UInt16?
            var localSocks: UInt16?
            var localError: String?
            do {
                let local = try await proxy.startLocal()
                localHttp = local.httpPort
                localSocks = local.socksPort
            } catch {
                localError = proxy.localError
                    ?? GatewayLocalProxy.failureReason(
                        httpPort: GatewayLocalProxy.httpPort,
                        socksPort: GatewayLocalProxy.socksPort,
                        error: error)
            }
            return GatewayB2ProxyHandle(
                port: port, credential: credential,
                localHttpPort: localHttp, localSocksPort: localSocks,
                localProxyError: localError,
                stop: { proxy.stop() })
        }
    }

    public var snapshot: Snapshot {
        lock.lock(); defer { lock.unlock() }
        return current
    }

    public var credential: GatewayCallerCredential? {
        lock.lock(); defer { lock.unlock() }
        return handle?.credential
    }

    /// 配置实时更新（开关状态以 setEnabled 为准，此处只换路由配置）。
    /// kernel 为 nil 时保留已注入内核：setEnabled/configure 的
    /// 默认路径不得用 MissingKernel 覆盖真实注入（GPT 阻断）。
    public func configure(
        state: GatewayB2State,
        kernel: GatewayB2OutboundKernel? = nil
    ) {
        lock.lock()
        config = state
        if let kernel { self.kernel = kernel }
        lock.unlock()
    }

    /// 注入真实出站内核（arm64 内核接线点）；注入后 enable
    /// 时启动并把节点路由转发到其 SOCKS 端口。
    public func injectKernel(_ kernel: GatewayB2OutboundKernel) {
        lock.lock()
        self.kernel = kernel
        lock.unlock()
    }

    public var kernelAvailable: Bool {
        lock.lock(); defer { lock.unlock() }
        return kernel.isAvailable
    }

    /// 注册运行时故障切换处理器（nil 注销）。
    public func setNodeFailureHandler(
        _ handler: (@Sendable (String) -> Void)?
    ) {
        lock.lock()
        nodeFailureHandler = handler
        lock.unlock()
    }

    /// 代理上报一次节点路由故障（SOCKS 握手/CONNECT 失败或
    /// 已建立隧道上游中断）：过触发门才回调处理器；开关关
    /// 或无处理器时只计数不动作，绝不直连兜底。
    public func noteNodeFailure(
        reason: String,
        nowMs: Int64 = Int64(Date().timeIntervalSince1970 * 1000)
    ) {
        lock.lock()
        let shouldFailover = current.enabled
            && failoverGate.recordFailure(nowMs: nowMs)
        let handler = nodeFailureHandler
        if shouldFailover {
            current.lastError = "节点路由故障触发切换判定：\(reason)"
        }
        lock.unlock()
        if shouldFailover { handler?(reason) }
    }

    /// 节点路由成功：清故障累计。
    public func noteNodeSuccess() {
        lock.lock()
        failoverGate.recordSuccess()
        lock.unlock()
    }

    /// 已启用时按最新状态重启内核（保存/导入/选节点/故障
    /// 切换后调用）：先停旧内核再以当前节点启动，代理与
    /// proxyConfigurations 不动，路由判定实时读新 SOCKS 端口。
    /// 未启用只更新配置返回 nil；无节点/内核不可用停内核后
    /// 节点路由保持 502 fail-closed 并返回原因。
    @discardableResult
    public func refreshKernel(state: GatewayB2State) async -> String? {
        configure(state: state)
        lock.lock()
        guard current.enabled, handle != nil else {
            lock.unlock()
            return nil
        }
        kernelGeneration += 1
        let generation = kernelGeneration
        let kernelToRestart = kernel
        let selectedNode = state.subscription.activeNode()?.config
        kernelSocksPort = nil
        current.kernelSocksPort = nil
        lock.unlock()
        kernelToRestart.stop()
        guard kernelToRestart.isAvailable, let selectedNode else {
            let reason = selectedNode == nil
                ? "未选中可用节点，内核已停，节点路由 fail-closed"
                : kernelToRestart.unavailableReason
            lock.lock()
            if current.enabled, kernelGeneration == generation {
                current.lastError = reason
            }
            lock.unlock()
            return reason
        }
        do {
            let socksPort = try await kernelToRestart.start(
                node: selectedNode)
            lock.lock()
            guard current.enabled,
                  kernelGeneration == generation else {
                let superseded = current.enabled
                lock.unlock()
                if !superseded { kernelToRestart.stop() }
                return nil
            }
            kernelSocksPort = socksPort
            current.kernelSocksPort = socksPort
            current.lastError = nil
            lock.unlock()
            return nil
        } catch {
            let reason =
                "出站内核重启失败：\(error)（节点路由 502 fail-closed）"
            lock.lock()
            if current.enabled, kernelGeneration == generation {
                kernelSocksPort = nil
                current.kernelSocksPort = nil
                current.lastError = reason
            }
            lock.unlock()
            return reason
        }
    }

    /// 调用方须持 lock。全局 proxyApplied = 有注册且全部应用成功。
    private func isAppliedLocked(id: String, token: UUID) -> Bool {
        guard current.enabled, let port = handle?.port,
              let applied = appliedStores[id] else { return false }
        return applied.token == token && applied.port == port
            && applied.generation == current.generation
    }

    private func refreshProxyAppliedLocked() {
        current.appliedStoreIds = Set(appliers.keys.filter {
            isAppliedLocked(id: $0, token: appliers[$0]!.token)
        })
        current.proxyApplied = !appliers.isEmpty
            && appliers.allSatisfy {
                isAppliedLocked(id: $0.key, token: $0.value.token)
            }
    }

    /// 注册 WebView 数据仓 applier；若代理已在跑立刻应用当前配置。
    /// token 标识本次注册：调用方可预生成（applier 回调里要用它
    /// 先确认应用再 load），缺省生成并返回。
    @discardableResult
    public func registerStoreApplier(
        id: String, token: UUID = UUID(),
        applier: @escaping StoreApplier
    ) -> UUID {
        lock.lock()
        appliers[id] = Registration(token: token, applier: applier)
        // 新注册尚未确认应用，旧确认不继承。
        appliedStores.removeValue(forKey: id)
        refreshProxyAppliedLocked()
        let port = current.enabled ? handle?.port : nil
        let credential = current.enabled ? handle?.credential : nil
        let generation = current.generation
        lock.unlock()
        let applied = applier(port, credential, generation)
        lock.lock()
        // 迟到回调：注册被替换、或 stop/re-enable 已换代时，
        // 不得污染新状态。
        if appliers[id]?.token == token,
           generation == current.generation {
            if let port, applied, handle?.port == port {
                appliedStores[id] = AppliedStore(
                    token: token, port: port, generation: generation)
            } else if port == nil || handle?.port == port {
                appliedStores.removeValue(forKey: id)
            }
            refreshProxyAppliedLocked()
        }
        lock.unlock()
        return token
    }

    /// 数据仓代理应用成功后、触发 load 前同步确认（GPT P1
    /// 时序）：确认落账后加载门才放行，不再先 load 后登记。
    /// token 与当前注册不一致（旧 Session 迟到回调）拒绝确认。
    @discardableResult
    public func confirmStoreApplied(
        id: String, token: UUID, port: UInt16, generation: Int
    ) -> Bool {
        lock.lock(); defer { lock.unlock() }
        // 校验预期代理配置：旧代理 A 的迟到回调在运行时已
        // 切到 B（端口/generation 变了）时拒绝确认。
        guard current.enabled, handle?.port == port,
              current.generation == generation,
              appliers[id]?.token == token else { return false }
        appliedStores[id] = AppliedStore(
            token: token, port: port, generation: generation)
        refreshProxyAppliedLocked()
        return true
    }

    /// 只注销 token 对应的那次注册：旧 Session 延迟 deinit
    /// 不得注销同 id 的新 Session（GPT P2 竞态）。
    public func unregisterStoreApplier(id: String, token: UUID) {
        lock.lock()
        if appliers[id]?.token == token {
            appliers.removeValue(forKey: id)
            appliedStores.removeValue(forKey: id)
            refreshProxyAppliedLocked()
        }
        lock.unlock()
    }

    /// 路由判定（代理每条连接实时调用）：节点路由内核缺失
    /// 明确 502 拒绝，绝不改直连。
    public static func proxyRoute(
        host: String, state: GatewayB2State, kernelAvailable: Bool,
        kernelSocksPort: UInt16? = nil
    ) -> GatewayProxyRouteDecision {
        let decision = GatewayB2RoutePolicy.resolve(
            host: host, userRules: state.userRules,
            adBlockEnabled: state.adBlockEnabled,
            kernelAvailable: kernelAvailable,
            selectedNodeName: state.subscription.activeNode()?.name)
        switch decision.route {
        case .bypass:
            return .directBypass
        case .direct:
            return .directValidated
        case .reject:
            return .reject(
                status: "403 Forbidden",
                reason: "命中 REJECT 规则，拒绝连接：\(host)")
        case .node:
            if kernelAvailable, let kernelSocksPort, kernelSocksPort > 0 {
                return .viaKernelSocks(port: kernelSocksPort)
            }
            return .reject(
                status: "502 Bad Gateway",
                reason: decision.failClosedReason
                    ?? "shoes 内核未启动（无 SOCKS 入站端口），节点路由 fail-closed，拒绝直连兜底")
        }
    }

    /// 加载门：所有 WebView load 入口统一经此判定。
    public func loadDecision(
        host: String, storeId: String? = nil
    ) -> GatewayB2LoadGate.Decision {
        lock.lock()
        var snap = current
        if let storeId {
            snap.proxyApplied = appliers[storeId].map {
                isAppliedLocked(id: storeId, token: $0.token)
            } ?? false
        }
        let state = config
        let kernelAvailable = kernel.isAvailable && kernelSocksPort != nil
        lock.unlock()
        let route = GatewayB2RoutePolicy.decideWithRules(
            host: host, userRules: state.userRules,
            adBlockEnabled: state.adBlockEnabled).route
        return GatewayB2LoadGate.decision(
            enabled: snap.enabled, proxyPort: snap.proxyPort,
            proxyApplied: snap.proxyApplied, route: route,
            kernelAvailable: kernelAvailable,
            selectedNodeName: state.subscription.activeNode()?.name)
    }

    /// 开关启停。开：起代理并通知数据仓应用配置，应用确认前
    /// proxyApplied=false 加载门 fail-closed。关：停代理、清配置。
    /// 返回错误文案或 nil。
    @discardableResult
    public func setEnabled(
        _ on: Bool, state: GatewayB2State
    ) async -> String? {
        configure(state: state)
        if !on {
            stopLocked(reason: nil)
            return nil
        }
        lock.lock()
        if current.enabled, handle != nil {
            lock.unlock()
            // 已启用时再次 apply（保存/导入/选节点）：按最新
            // 状态重启内核，不再静默沿用旧节点配置。
            return await refreshKernel(state: state)
        }
        current.enabled = true
        enableGeneration += 1
        kernelGeneration += 1
        let startGeneration = enableGeneration
        appliedStores.removeAll()
        refreshProxyAppliedLocked()
        current.lastError = nil
        let kernelToStart = kernel
        let selectedNode = state.subscription.activeNode()?.config
        lock.unlock()
        // 注入内核可用且有选中节点时先起内核 SOCKS 入站；
        // 缺失/无节点不启动，节点路由保持 502 fail-closed。
        if kernelToStart.isAvailable, let selectedNode {
            do {
                let socksPort = try await kernelToStart.start(
                    node: selectedNode)
                lock.lock()
                // await 期间被 disable（或新一轮 enable 取代）：
                // 不发布 SOCKS 端口、不再起 proxy；未被新一轮
                // 接管时停掉刚启动的内核，不留 SOCKS 残留。
                guard current.enabled,
                      enableGeneration == startGeneration else {
                    let superseded = current.enabled
                    lock.unlock()
                    if !superseded { kernelToStart.stop() }
                    return nil
                }
                kernelSocksPort = socksPort
                current.kernelSocksPort = socksPort
                lock.unlock()
            } catch {
                lock.lock()
                guard current.enabled,
                      enableGeneration == startGeneration else {
                    lock.unlock()
                    return nil
                }
                kernelSocksPort = nil
                current.kernelSocksPort = nil
                current.lastError =
                    "出站内核启动失败：\(error)（节点路由 502 fail-closed）"
                lock.unlock()
            }
        }
        // 起 proxy 前再校验：disable 已发生则 starter 根本不调用。
        lock.lock()
        guard current.enabled,
              enableGeneration == startGeneration else {
            lock.unlock()
            return nil
        }
        lock.unlock()
        do {
            let started = try await starter { [weak self] host, _, _ in
                guard let self else {
                    return .reject(
                        status: "502 Bad Gateway",
                        reason: "网关运行时已释放，拒绝直连兜底")
                }
                self.lock.lock()
                let state = self.config
                let kernelAvailable = self.kernel.isAvailable
                let kernelSocksPort = self.kernelSocksPort
                self.lock.unlock()
                return Self.proxyRoute(
                    host: host, state: state,
                    kernelAvailable: kernelAvailable,
                    kernelSocksPort: kernelSocksPort)
            }
            lock.lock()
            // 启动期间被关掉/被新一轮取代：立刻停掉刚起的代理，
            // 不留幽灵监听；未被新一轮接管时内核一并停掉。
            guard current.enabled,
                  enableGeneration == startGeneration else {
                let superseded = current.enabled
                lock.unlock()
                started.stop()
                if !superseded { kernelToStart.stop() }
                return nil
            }
            handle = started
            current.proxyPort = started.port
            current.localHttpPort = started.localHttpPort
            current.localSocksPort = started.localSocksPort
            current.localProxyError = started.localProxyError
            current.generation += 1
            let generation = current.generation
            let registered = appliers
            lock.unlock()
            var appliedIds: [String: UUID] = [:]
            for (id, registration) in registered {
                if registration.applier(
                    started.port, started.credential, generation) {
                    appliedIds[id] = registration.token
                }
            }
            lock.lock()
            // 逐项合并、不整体覆盖：应用期间并发新 Session 已
            // 确认的状态不得被清掉（GPT P2）；只记 token 仍是
            // 当前注册且未换代的数据仓。
            if current.enabled, handle?.port == started.port,
               current.generation == generation {
                for (id, token) in appliedIds
                where appliers[id]?.token == token {
                    appliedStores[id] = AppliedStore(
                        token: token, port: started.port,
                        generation: generation)
                }
            }
            refreshProxyAppliedLocked()
            lock.unlock()
            return nil
        } catch {
            let reason = "loopback 代理启动失败：\(error)（fail-closed，拒绝直连加载）"
            lock.lock()
            // 失效的旧启动失败不得覆盖新一轮状态。
            guard current.enabled,
                  enableGeneration == startGeneration else {
                lock.unlock()
                return nil
            }
            current.proxyPort = nil
            current.localHttpPort = nil
            current.localSocksPort = nil
            appliedStores.removeAll()
            refreshProxyAppliedLocked()
            current.lastError = reason
            lock.unlock()
            return reason
        }
    }

    /// 停止（关开关/退出）：清 proxyConfigurations 并重建 WebView
    /// 由 applier 收到 nil 后执行。
    public func stop() {
        stopLocked(reason: nil)
    }

    private func stopLocked(reason: String?) {
        lock.lock()
        let kernelToStop = kernel
        kernelSocksPort = nil
        current.kernelSocksPort = nil
        let old = handle
        handle = nil
        current.enabled = false
        enableGeneration += 1
        kernelGeneration += 1
        failoverGate = GatewayB2FailoverGate()
        current.proxyPort = nil
        current.localHttpPort = nil
        current.localSocksPort = nil
        current.localProxyError = nil
        appliedStores.removeAll()
        refreshProxyAppliedLocked()
        current.lastError = reason
        current.generation += 1
        let registered = appliers.values.map(\.applier)
        let generation = current.generation
        lock.unlock()
        old?.stop()
        kernelToStop.stop()
        for applier in registered {
            _ = applier(nil, nil, generation)
        }
    }
}

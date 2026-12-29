// WhereverCode Agent — iOS
//
// 网关阶段 A 探针（2026-12-23）：最小 loopback 代理，验证
// App 内本地代理能否接管一条网页腿的流量。借系统出口转发，
// 不做全量网关，不碰四腿 SeatScripts / WebSeat 共享引擎。
//
// 口径：默认关；开关打开且本地代理启动成功才允许探针加载；
// 启动失败 = fail-closed，拒绝直连加载并明说原因。
// ProxyConfiguration.allowFailover 一律 false，代理不可用时
// 系统也不许悄悄改走直连。

import Foundation
import Network
import Security

/// 探针开关与加载决策（纯逻辑，可单测）。
public enum GatewayProbePolicy {
    /// 默认关：不打开开关，探针页不启动代理、不加载任何页面。
    public static let defaultEnabled = false

    public enum Decision: Equatable {
        /// 开关关：不加载（不是直连加载）。
        case disabled
        /// 开关开且代理已监听：只许经 127.0.0.1:port 加载。
        case viaProxy(port: UInt16)
        /// 开关开但代理没起来：拒绝加载，绝不静默直连。
        case failClosed(reason: String)
    }

    public static func decision(enabled: Bool, proxyPort: UInt16?) -> Decision {
        guard enabled else { return .disabled }
        guard let proxyPort, proxyPort > 0 else {
            return .failClosed(reason: "本地代理未启动，拒绝直连加载（fail-closed）")
        }
        return .viaProxy(port: proxyPort)
    }
}


/// 本地固定代理端口（与安卓 GatewayLocalProxy 对齐，2026-12-29
/// parity 审计）：网关开时在 127.0.0.1 暴露 HTTP 18080 与
/// SOCKS5 18081，关网关即关闭。无调用方凭证、仅回环可达；
/// 同机其他 App 在网关开时亦可达，诊断明说。任一端口被占用
/// 即双监听全关 fail-closed，绝不换随机端口冒充固定端口。
public enum GatewayLocalProxy {
    public static let httpPort: UInt16 = 18080
    public static let socksPort: UInt16 = 18081
    public static let probeSource = "gateway-b2-local-proxy"

    public static func failureReason(
        httpPort: UInt16, socksPort: UInt16, error: Error
    ) -> String {
        "本地固定端口启动失败（HTTP \(httpPort)/SOCKS5 \(socksPort)）："
            + "\(error)（端口可能被占用，未换随机端口）"
    }
}

/// SOCKS5 服务端编解码（纯逻辑，可单测）：只认无认证 CONNECT，
/// 与安卓本地 SOCKS5 入站同口径；其余方法/命令拒绝。
public enum GatewaySocks5Server {
    public enum ParseResult: Equatable {
        case needMore
        case invalid
        case request(host: String, port: UInt16, consumed: Int)
    }

    public static let greetingReply = Data([0x05, 0x00])
    public static let noAcceptableMethods = Data([0x05, 0xFF])
    public static let successReply = Data(
        [0x05, 0x00, 0x00, 0x01, 127, 0, 0, 1, 0, 0])
    public static let failureReply = Data(
        [0x05, 0x05, 0x00, 0x01, 0, 0, 0, 0, 0, 0])

    /// 返回 (是否接受无认证, 已消费字节)；数据不足 nil。
    public static func parseGreeting(
        _ data: Data
    ) -> (accepted: Bool, consumed: Int)? {
        let b = [UInt8](data)
        guard b.count >= 2 else { return nil }
        guard b[0] == 0x05 else { return (false, 0) }
        let methods = Int(b[1])
        guard methods > 0 else { return (false, 0) }
        guard b.count >= 2 + methods else { return nil }
        return (b[2..<(2 + methods)].contains(0x00), 2 + methods)
    }

    public static func parseRequest(_ data: Data) -> ParseResult {
        let b = [UInt8](data)
        guard b.count >= 4 else { return .needMore }
        guard b[0] == 0x05, b[1] == 0x01, b[2] == 0x00 else {
            return .invalid
        }
        let host: String
        let addrEnd: Int
        switch b[3] {
        case 0x01:
            guard b.count >= 10 else { return .needMore }
            host = b[4..<8].map(String.init).joined(separator: ".")
            addrEnd = 8
        case 0x03:
            guard b.count >= 5 else { return .needMore }
            let len = Int(b[4])
            guard len > 0 else { return .invalid }
            guard b.count >= 5 + len + 2 else { return .needMore }
            host = String(decoding: b[5..<(5 + len)], as: UTF8.self)
            addrEnd = 5 + len
        case 0x04:
            guard b.count >= 22 else { return .needMore }
            var groups: [String] = []
            for i in stride(from: 4, to: 20, by: 2) {
                groups.append(String(
                    format: "%x", (UInt16(b[i]) << 8) | UInt16(b[i + 1])))
            }
            host = groups.joined(separator: ":")
            addrEnd = 20
        default:
            return .invalid
        }
        guard b.count >= addrEnd + 2 else { return .needMore }
        let port = (UInt16(b[addrEnd]) << 8) | UInt16(b[addrEnd + 1])
        guard !host.isEmpty, port > 0 else { return .invalid }
        return .request(host: host, port: port, consumed: addrEnd + 2)
    }
}

/// 随机串：探针 URL 带它，echo 服务回显它，代理日志记 CONNECT
/// 目标与时刻，三者对上才算流量真走本地网关的证据。
public enum GatewayProbeToken {
    public static func make() -> String {
        String(UUID().uuidString.replacingOccurrences(of: "-", with: "")
            .prefix(16)).lowercased()
    }

    public static func echoURL(token: String) -> URL {
        var components = URLComponents()
        components.scheme = "https"
        components.host = "httpbin.org"
        components.path = "/get"
        components.queryItems = [URLQueryItem(name: "gwprobe", value: token)]
        return components.url!
    }
}

/// HTTP CONNECT 请求头解析（纯逻辑，可单测）。
public struct GatewayConnectRequest: Equatable {
    public let host: String
    public let port: UInt16

    /// 只认 `CONNECT host:port HTTP/1.x`；其余返回 nil。
    public static func parse(headerText: String) -> GatewayConnectRequest? {
        guard let firstLine = headerText
            .components(separatedBy: "\r\n").first else { return nil }
        let parts = firstLine.split(separator: " ")
        guard parts.count == 3, parts[0] == "CONNECT",
              parts[2].hasPrefix("HTTP/") else { return nil }
        return parseAuthority(String(parts[1]))
    }

    public static func parseAuthority(_ authority: String) -> GatewayConnectRequest? {
        let host: String
        let portText: Substring
        if authority.hasPrefix("[") {
            // IPv6 字面量 [::1]:443
            guard let close = authority.firstIndex(of: "]"),
                  authority.index(after: close) < authority.endIndex,
                  authority[authority.index(after: close)] == ":"
            else { return nil }
            host = String(authority[authority.index(after: authority.startIndex)..<close])
            portText = authority[authority.index(close, offsetBy: 2)...]
        } else {
            guard let colon = authority.lastIndex(of: ":") else { return nil }
            host = String(authority[..<colon])
            portText = authority[authority.index(after: colon)...]
        }
        guard !host.isEmpty, let port = UInt16(portText), port > 0 else { return nil }
        return GatewayConnectRequest(host: host, port: port)
    }
}


/// 目的地最小 allowlist（返工阻断 1）：loopback 监听不构成调用者
/// 认证，本机进程可扫描临时端口。探针只许精确 hostname+port：
/// CONNECT httpbin.org:443 / ws.postman-echo.com:443，明文 HTTP
/// 只许 httpbin.org:80；其余任意公网域名、IP 字面量、非允许
/// 端口一律拒绝。DNS 解析后逐个校验，只从公网/VPN fake-ip 里选一个
/// 钉死直连，私网条目永不连接（防 rebinding），不二次解析。
public enum GatewayDestinationPolicy {
    private static let allowedConnect: Set<String> = [
        "httpbin.org:443", "ws.postman-echo.com:443",
    ]
    private static let allowedPlainHTTP: Set<String> = ["httpbin.org:80"]

    public static func normalizeHost(_ host: String) -> String {
        var normalized = host.trimmingCharacters(in: .whitespaces).lowercased()
        if normalized.hasSuffix(".") { normalized.removeLast() }
        return normalized
    }

    public static func isAllowed(host: String, port: UInt16,
                                 plainHTTP: Bool) -> Bool {
        let normalized = normalizeHost(host)
        guard !normalized.isEmpty, !normalized.contains("@"),
              !normalized.contains("/"), !normalized.contains(":")
        else { return false }
        let key = "\(normalized):\(port)"
        return plainHTTP ? allowedPlainHTTP.contains(key)
            : allowedConnect.contains(key)
    }

    /// 解析并校验；返回可直连的已校验 IP 与全部结果（日志证据）。
    public static func resolveAddress(host: String)
        -> (selected: String?, all: [String]) {
        var hints = addrinfo()
        hints.ai_family = AF_UNSPEC
        hints.ai_socktype = SOCK_STREAM
        var result: UnsafeMutablePointer<addrinfo>?
        guard getaddrinfo(normalizeHost(host), nil, &hints, &result) == 0,
              let first = result else { return (nil, []) }
        defer { freeaddrinfo(first) }
        var addresses: [String] = []
        var cursor: UnsafeMutablePointer<addrinfo>? = first
        while let current = cursor {
            var buffer = [CChar](repeating: 0, count: Int(NI_MAXHOST))
            let rc = getnameinfo(
                current.pointee.ai_addr, current.pointee.ai_addrlen,
                &buffer, socklen_t(buffer.count), nil, 0, NI_NUMERICHOST)
            if rc == 0 {
                let text = String(cString: buffer)
                if !addresses.contains(text) { addresses.append(text) }
            }
            cursor = current.pointee.ai_next
        }
        return (validatedAddress(addresses), addresses)
    }

    public static func resolvePublicAddress(host: String) -> String? {
        resolveAddress(host: host).selected
    }

    public static func validatedAddress(_ addresses: [String]) -> String? {
        // 只从可用地址（公网或 VPN fake-ip）里选一个并钉死直连，
        // 其余结果永不连接；整单拒绝会误杀 A/AAAA fake-ip 并存
        // （366 真机），与安卓同口径。顺序：IPv4 fake-ip >
        // IPv4 公网 > IPv6 fake-ip > IPv6 公网。
        func rank(_ text: String) -> Int {
            let v4 = !text.contains(":") ||
                text.lowercased().hasPrefix("::ffff:")
            switch (isVpnFakeIP(text), isPublicAddress(text), v4) {
            case (true, _, true): return 0
            case (_, true, true): return 1
            case (true, _, false): return 2
            case (_, true, false): return 3
            default: return 4
            }
        }
        return addresses.filter { rank($0) < 4 }.min { rank($0) < rank($1) }
    }

    /// VPN fake-ip 段：198.18.0.0/15、fc00::/18（sing-box）、
    /// fdfe:dcba:9876::/48（mihomo 默认 fake-ip-range6），
    /// 含 IPv4-mapped 形式。
    public static func isVpnFakeIP(_ text: String) -> Bool {
        var v4 = in_addr()
        if inet_pton(AF_INET, text, &v4) == 1 {
            let b = withUnsafeBytes(of: v4.s_addr) { Array($0) }
            return b.count == 4 && b[0] == 198 && (18...19).contains(b[1])
        }
        var v6 = in6_addr()
        if inet_pton(AF_INET6, text, &v6) == 1 {
            let b = withUnsafeBytes(of: v6) { Array($0) }
            guard b.count == 16 else { return false }
            if b[0..<10].allSatisfy({ $0 == 0 }) && b[10] == 0xFF && b[11] == 0xFF {
                return b[12] == 198 && (18...19).contains(b[13])
            }
            if b[0] == 0xFC && b[1] & 0xC0 == 0 { return true }
            return Array(b[0..<6]) == [0xFD, 0xFE, 0xDC, 0xBA, 0x98, 0x76]
        }
        return false
    }

    public static func isPublicAddress(_ text: String) -> Bool {
        var v4 = in_addr()
        if inet_pton(AF_INET, text, &v4) == 1 {
            return isPublicIPv4(withUnsafeBytes(of: v4.s_addr) { Array($0) })
        }
        var v6 = in6_addr()
        if inet_pton(AF_INET6, text, &v6) == 1 {
            return isPublicIPv6(withUnsafeBytes(of: v6) { Array($0) })
        }
        return false
    }

    private static func isPublicIPv4(_ b: [UInt8]) -> Bool {
        guard b.count == 4 else { return false }
        let (a, c, d) = (b[0], b[1], b[2])
        switch true {
        case a == 0 || a == 10 || a == 127: return false
        case a == 100 && (64...127).contains(c): return false
        case a == 169 && c == 254: return false
        case a == 172 && (16...31).contains(c): return false
        case a == 192 && c == 0 && (d == 0 || d == 2): return false
        case a == 192 && c == 88 && d == 99: return false
        case a == 192 && c == 168: return false
        case a == 198 && (18...19).contains(c): return false
        case a == 198 && c == 51 && d == 100: return false
        case a == 203 && c == 0 && d == 113: return false
        case a >= 224: return false
        default: return true
        }
    }

    private static func isPublicIPv6(_ b: [UInt8]) -> Bool {
        guard b.count == 16 else { return false }
        if b[0..<10].allSatisfy({ $0 == 0 }) && b[10] == 0xFF && b[11] == 0xFF {
            return isPublicIPv4(Array(b[12..<16]))
        }
        switch true {
        case b.allSatisfy { $0 == 0 }: return false
        case b[0..<15].allSatisfy({ $0 == 0 }) && b[15] == 1: return false
        case b[0] == 0x64 && b[1] == 0xFF && b[2] == 0x9B: return false
        case b[0] == 0x01 && b[1] == 0x00 && b[2..<8].allSatisfy({ $0 == 0 }):
            return false
        case b[0] == 0x20 && b[1] == 0x01 && b[2] == 0x0D && b[3] == 0xB8:
            return false
        case b[0] & 0xFE == 0xFC: return false
        case b[0] == 0xFE && b[1] & 0xC0 == 0x80: return false
        case b[0] == 0xFF: return false
        default: return true
        }
    }
}

/// loopback 调用方凭证（返工阻断：调用方认证）：每次启动生成
/// 32 字节不可猜测随机密码，只在进程内存传递给本 App 的探针
/// 客户端（ProxyConfiguration.applyCredential），不写日志/不落盘。
/// 入口转发前验证 Proxy-Authorization，缺失/错误一律 407
/// fail-closed，不连目标。本机其他进程扫到临时端口也用不了。
public struct GatewayCallerCredential: Equatable, Sendable {
    public let username: String
    public let password: String

    public init(username: String, password: String) {
        self.username = username
        self.password = password
    }

    public static func make() -> GatewayCallerCredential {
        var bytes = [UInt8](repeating: 0, count: 32)
        let status = SecRandomCopyBytes(kSecRandomDefault, bytes.count, &bytes)
        precondition(status == errSecSuccess, "secure random unavailable")
        let password = bytes.map { String(format: "%02x", $0) }.joined()
        return GatewayCallerCredential(username: "gwprobe", password: password)
    }

    public var headerValue: String {
        "Basic " + Data("\(username):\(password)".utf8).base64EncodedString()
    }

    /// 只认恰好一条 Proxy-Authorization: Basic <base64(user:pass)>，
    /// 常量时间比较；缺失/重复/格式错/凭证错全部拒绝。
    public func isAuthorized(headerText: String) -> Bool {
        let values = headerText.components(separatedBy: "\r\n").dropFirst()
            .filter { $0.lowercased().hasPrefix("proxy-authorization:") }
            .map { String($0.dropFirst("proxy-authorization:".count))
                .trimmingCharacters(in: .whitespaces) }
        guard values.count == 1 else { return false }
        let parts = values[0].split(separator: " ", maxSplits: 1)
        guard parts.count == 2, parts[0].lowercased() == "basic",
              let decoded = Data(base64Encoded: String(parts[1])),
              let text = String(data: decoded, encoding: .utf8)
        else { return false }
        let expected = Array("\(username):\(password)".utf8)
        let actual = Array(text.utf8)
        var diff = expected.count ^ actual.count
        for i in 0..<max(expected.count, actual.count) {
            let a = i < expected.count ? expected[i] : 0
            let b = i < actual.count ? actual[i] : 0
            diff |= Int(a ^ b)
        }
        return diff == 0
    }
}

/// 给 URLSession / WKWebsiteDataStore 共用的代理配置。
/// allowFailover=false 是 fail-closed 的系统侧一半。
@available(macOS 14.0, iOS 17.0, *)
public enum GatewayProbeConfiguration {
    public static func proxyConfiguration(
        port: UInt16, credential: GatewayCallerCredential
    ) -> ProxyConfiguration {
        let endpoint = NWEndpoint.hostPort(
            host: NWEndpoint.Host("127.0.0.1"),
            port: NWEndpoint.Port(rawValue: port)!)
        var proxy = ProxyConfiguration(httpCONNECTProxy: endpoint, tlsOptions: nil)
        proxy.allowFailover = false
        proxy.applyCredential(username: credential.username,
                              password: credential.password)
        return proxy
    }

    /// URLSession 同步配置：与 WebView 用同一个 loopback 端口。
    public static func urlSessionConfiguration(
        port: UInt16, credential: GatewayCallerCredential
    ) -> URLSessionConfiguration {
        let configuration = URLSessionConfiguration.ephemeral
        configuration.proxyConfigurations = [
            proxyConfiguration(port: port, credential: credential)]
        configuration.timeoutIntervalForRequest = 20
        configuration.timeoutIntervalForResource = 30
        return configuration
    }

    public static func urlSession(
        port: UInt16, credential: GatewayCallerCredential
    ) -> URLSession {
        URLSession(configuration: urlSessionConfiguration(
            port: port, credential: credential))
    }
}

/// B2 网关路由注入决策：探针默认 allowlist；注入 handler 后
/// 按网关规则判定（直连校验公网 / bypass 私网 / 明确拒绝）。
public enum GatewayProxyRouteDecision: Equatable, Sendable {
    /// 直连但目的地须解析校验为公网/fake-ip（防 rebinding）。
    case directValidated
    /// bypass（本机/私网/平台域）：允许私网直连。
    case directBypass
    /// 明确拒绝（REJECT 规则 / 节点路由内核缺失等），不改直连。
    case reject(status: String, reason: String)
    /// 节点路由经注入内核的本地 SOCKS5 入站转发（域名透传）。
    case viaKernelSocks(port: UInt16)
}

/// SOCKS5 客户端编解码（纯逻辑，可单测）：与本地 shoes 内核
/// 入站握手。域名用 ATYP=3 透传给内核远端解析，不在本机
/// 解析节点目标（防 DNS 泄漏 / rebinding 口径与安卓同形）。
public enum GatewaySocks5Client {
    public static let greeting = Data([0x05, 0x01, 0x00])

    public static func isGreetingReply(_ data: Data) -> Bool {
        data.count >= 2 && data[data.startIndex] == 0x05
            && data[data.startIndex + 1] == 0x00
    }

    /// CONNECT 请求；host 为 IPv4 字面量用 ATYP=1，其余域名
    /// ATYP=3（IPv6 字面量亦按域名透传，内核解析）。
    public static func connectRequest(host: String, port: UInt16) -> Data? {
        var out = Data([0x05, 0x01, 0x00])
        let v4 = host.split(separator: ".").map { UInt8($0) }
        if v4.count == 4, v4.allSatisfy({ $0 != nil }) {
            out.append(0x01)
            out.append(contentsOf: v4.compactMap { $0 })
        } else {
            let bytes = Array(host.utf8)
            guard !bytes.isEmpty, bytes.count <= 255 else { return nil }
            out.append(0x03)
            out.append(UInt8(bytes.count))
            out.append(contentsOf: bytes)
        }
        out.append(UInt8(port >> 8))
        out.append(UInt8(port & 0xFF))
        return out
    }

    /// 解析 CONNECT 应答：返回 (成功, 已消费字节数)；数据不足
    /// 返回 nil 待更多字节。REP != 0 即失败（消费 0）。
    public static func parseReply(
        _ data: Data
    ) -> (ok: Bool, consumed: Int)? {
        let b = [UInt8](data)
        guard b.count >= 4 else { return nil }
        guard b[0] == 0x05 else { return (false, 0) }
        guard b[1] == 0x00 else { return (false, 0) }
        let addrLen: Int
        switch b[3] {
        case 0x01: addrLen = 4
        case 0x04: addrLen = 16
        case 0x03:
            guard b.count >= 5 else { return nil }
            addrLen = 1 + Int(b[4])
        default: return (false, 0)
        }
        let total = 4 + addrLen + 2
        guard b.count >= total else { return nil }
        return (true, total)
    }
}

/// 最简 loopback 转发代理：只听 127.0.0.1 临时端口，
/// CONNECT 隧道（HTTPS / WSS / 长连接）与绝对 URI 的
/// 明文 HTTP 都转发到系统出口，并把每条连接记进事件流。
public final class GatewayLoopbackProxy: @unchecked Sendable {
    public struct Snapshot: Equatable {
        public var connectCount = 0
        public var httpCount = 0
        public var bytesFromClient = 0
        public var bytesFromTarget = 0
        public var lastTarget: String?
    }

    private let queue = DispatchQueue(label: "wherevercode.gateway-probe")
    private let lock = NSLock()
    private var listener: NWListener?
    private var localHttpListener: NWListener?
    private var localSocksListener: NWListener?
    private var localStarting = false
    public private(set) var localHttpPort: UInt16?
    public private(set) var localSocksPort: UInt16?
    public private(set) var localError: String?
    private var connections: [ObjectIdentifier: GatewayProxyConnection] = [:]
    private var snapshot = Snapshot()
    private var startContinuation: CheckedContinuation<UInt16, Error>?
    public private(set) var port: UInt16?
    /// 本次启动的调用方凭证；stop 后清空，下次启动重新生成。
    public private(set) var credential: GatewayCallerCredential?

    /// 事件回调（任意队列）：CONNECT 目标、字节数、失败原因。
    public var onEvent: (@Sendable (String) -> Void)?

    /// 网关路由判定注入（nil = 探针 allowlist 口径不变）。
    private let routeHandler:
        (@Sendable (String, UInt16, Bool) -> GatewayProxyRouteDecision)?
    /// 节点路由故障/成功上报（运行时故障切换接线）：SOCKS
    /// 握手/CONNECT 失败、已建立节点隧道上游中断报故障；
    /// SOCKS CONNECT 成功报成功。直连/bypass 不上报。
    private let onNodeFailure: (@Sendable (String) -> Void)?
    private let onNodeSuccess: (@Sendable () -> Void)?

    public init(
        routeHandler: (@Sendable (String, UInt16, Bool)
            -> GatewayProxyRouteDecision)? = nil,
        onNodeFailure: (@Sendable (String) -> Void)? = nil,
        onNodeSuccess: (@Sendable () -> Void)? = nil
    ) {
        self.routeHandler = routeHandler
        self.onNodeFailure = onNodeFailure
        self.onNodeSuccess = onNodeSuccess
    }

    public func currentSnapshot() -> Snapshot {
        lock.lock(); defer { lock.unlock() }
        return snapshot
    }

    /// 启动并返回实际端口；失败抛错，调用方必须 fail-closed。
    public func start() async throws -> UInt16 {
        if let port { return port }
        credential = GatewayCallerCredential.make()
        let parameters = NWParameters.tcp
        parameters.requiredLocalEndpoint = NWEndpoint.hostPort(
            host: NWEndpoint.Host("127.0.0.1"), port: NWEndpoint.Port.any)
        parameters.allowLocalEndpointReuse = true
        let listener = try NWListener(using: parameters)
        self.listener = listener
        listener.newConnectionHandler = { [weak self] connection in
            self?.accept(connection)
        }
        return try await withCheckedThrowingContinuation { continuation in
            lock.lock(); startContinuation = continuation; lock.unlock()
            listener.stateUpdateHandler = { [weak self] state in
                guard let self else { return }
                switch state {
                case .ready:
                    let readyPort = listener.port?.rawValue ?? 0
                    self.lock.lock()
                    self.port = readyPort
                    let pending = self.startContinuation
                    self.startContinuation = nil
                    self.lock.unlock()
                    if readyPort > 0 {
                        self.emit("loopback 代理已监听 127.0.0.1:\(readyPort)")
                        pending?.resume(returning: readyPort)
                    } else {
                        pending?.resume(throwing: GatewayProbeError.noPort)
                    }
                case .failed(let error):
                    self.lock.lock()
                    let pending = self.startContinuation
                    self.startContinuation = nil
                    self.lock.unlock()
                    self.emit("loopback 代理启动失败：\(error)")
                    pending?.resume(throwing: error)
                default:
                    break
                }
            }
            listener.start(queue: queue)
        }
    }


    /// 开本地固定端口（与安卓 startLocal 同口径）：HTTP
    /// （CONNECT/绝对 URI，无凭证）+ SOCKS5（无认证 CONNECT），
    /// 同一 routeHandler 判定、fail-closed。两端口任一绑定失败
    /// 即全关并抛错，不留半开、不换随机端口。须主代理先启动。
    public func startLocal(
        httpPort: UInt16 = GatewayLocalProxy.httpPort,
        socksPort: UInt16 = GatewayLocalProxy.socksPort
    ) async throws -> (httpPort: UInt16, socksPort: UInt16) {
        lock.lock()
        if let localHttpPort, let localSocksPort {
            lock.unlock()
            return (localHttpPort, localSocksPort)
        }
        guard port != nil, credential != nil, !localStarting else {
            lock.unlock()
            throw GatewayProbeError.localNotStarted
        }
        localStarting = true
        lock.unlock()
        var http: NWListener?
        do {
            http = try await Self.startListener(
                port: httpPort, queue: queue
            ) { [weak self] connection in
                self?.accept(connection, mode: .http(requireAuth: false))
            }
            let socks = try await Self.startListener(
                port: socksPort, queue: queue
            ) { [weak self] connection in
                self?.accept(connection, mode: .socks)
            }
            lock.lock()
            localHttpListener = http
            localSocksListener = socks
            localHttpPort = http?.port?.rawValue ?? httpPort
            localSocksPort = socks.port?.rawValue ?? socksPort
            localError = nil
            localStarting = false
            let result = (localHttpPort!, localSocksPort!)
            lock.unlock()
            emit("本地固定代理已监听 HTTP 127.0.0.1:\(result.0) "
                + "SOCKS5 127.0.0.1:\(result.1)（仅回环、无凭证）")
            return result
        } catch {
            http?.cancel()
            lock.lock()
            localHttpListener = nil
            localSocksListener = nil
            localHttpPort = nil
            localSocksPort = nil
            localStarting = false
            localError = GatewayLocalProxy.failureReason(
                httpPort: httpPort, socksPort: socksPort, error: error)
            let reason = localError!
            lock.unlock()
            emit(reason)
            throw error
        }
    }

    public func stopLocal() {
        lock.lock()
        let http = localHttpListener
        let socks = localSocksListener
        localHttpListener = nil
        localSocksListener = nil
        localHttpPort = nil
        localSocksPort = nil
        lock.unlock()
        http?.cancel()
        socks?.cancel()
    }

    /// 在 127.0.0.1:port 起监听并等 ready；占用/失败抛错。
    /// allowLocalEndpointReuse=false：端口被占必须失败，
    /// 不与未知监听共享固定端口。
    private static func startListener(
        port: UInt16, queue: DispatchQueue,
        handler: @escaping (NWConnection) -> Void
    ) async throws -> NWListener {
        // port=0 仅供单测临时端口（与安卓 startLocal(0,0) 同）；
        // 生产固定端口非零，占用必失败。
        let nwPort = port == 0
            ? NWEndpoint.Port.any : NWEndpoint.Port(rawValue: port)
        guard let nwPort else { throw GatewayProbeError.noPort }
        let parameters = NWParameters.tcp
        parameters.requiredLocalEndpoint = NWEndpoint.hostPort(
            host: NWEndpoint.Host("127.0.0.1"), port: nwPort)
        parameters.allowLocalEndpointReuse = false
        let listener = try NWListener(using: parameters)
        listener.newConnectionHandler = handler
        return try await withCheckedThrowingContinuation { continuation in
            let gate = NSLock()
            var resumed = false
            func resume(_ result: Result<NWListener, Error>) {
                gate.lock()
                if resumed { gate.unlock(); return }
                resumed = true
                gate.unlock()
                continuation.resume(with: result)
            }
            listener.stateUpdateHandler = { state in
                switch state {
                case .ready:
                    resume(.success(listener))
                case .failed(let error):
                    resume(.failure(error))
                case .cancelled:
                    resume(.failure(GatewayProbeError.noPort))
                default:
                    break
                }
            }
            listener.start(queue: queue)
        }
    }

    public func stop() {
        stopLocal()
        listener?.cancel()
        listener = nil
        lock.lock()
        let active = Array(connections.values)
        connections.removeAll()
        port = nil
        credential = nil
        lock.unlock()
        active.forEach { $0.cancel() }
        emit("loopback 代理已停止")
    }

    private func accept(
        _ connection: NWConnection,
        mode: GatewayProxyConnectionMode = .http(requireAuth: true)
    ) {
        guard let credential else { connection.cancel(); return }
        let handler = GatewayProxyConnection(
            client: connection, queue: queue, credential: credential,
            mode: mode,
            routeHandler: routeHandler,
            onNodeFailure: onNodeFailure,
            onNodeSuccess: onNodeSuccess,
            onEvent: { [weak self] event in self?.record(event) },
            onFinish: { [weak self] finished in
                guard let self else { return }
                self.lock.lock()
                self.connections.removeValue(forKey: ObjectIdentifier(finished))
                self.lock.unlock()
            })
        lock.lock()
        connections[ObjectIdentifier(handler)] = handler
        lock.unlock()
        handler.start()
    }

    private func record(_ event: GatewayProxyEvent) {
        lock.lock()
        switch event {
        case .connect(let target):
            snapshot.connectCount += 1
            snapshot.lastTarget = target
        case .http(let target):
            snapshot.httpCount += 1
            snapshot.lastTarget = target
        case .bytesFromClient(let count):
            snapshot.bytesFromClient += count
        case .bytesFromTarget(let count):
            snapshot.bytesFromTarget += count
        case .message:
            break
        }
        lock.unlock()
        emit(event.description)
    }

    private func emit(_ text: String) {
        onEvent?(text)
    }
}

public enum GatewayProbeError: Error {
    case noPort
    case localNotStarted
}

enum GatewayProxyEvent {
    case connect(target: String)
    case http(target: String)
    case bytesFromClient(Int)
    case bytesFromTarget(Int)
    case message(String)

    var description: String {
        switch self {
        case .connect(let target): return "CONNECT \(target)"
        case .http(let target): return "HTTP \(target)"
        case .bytesFromClient, .bytesFromTarget: return ""
        case .message(let text): return text
        }
    }
}

/// 连接入口形态：主代理 HTTP 需凭证；本地固定 HTTP 无凭证；
/// 本地固定 SOCKS5 无认证。路由判定三者同一 fail-closed。
enum GatewayProxyConnectionMode: Equatable {
    case http(requireAuth: Bool)
    case socks
}

/// 一条客户端连接：读请求头 → 连目标 → 双向转发。
final class GatewayProxyConnection: @unchecked Sendable {
    private let client: NWConnection
    private let queue: DispatchQueue
    private let credential: GatewayCallerCredential
    private let mode: GatewayProxyConnectionMode
    private let routeHandler:
        (@Sendable (String, UInt16, Bool) -> GatewayProxyRouteDecision)?
    private let onNodeFailure: (@Sendable (String) -> Void)?
    private let onNodeSuccess: (@Sendable () -> Void)?
    /// 本连接是否走节点路由（已建立隧道中断上报判定）。
    private var isNodeRoute = false
    private let onEvent: (GatewayProxyEvent) -> Void
    private let onFinish: (GatewayProxyConnection) -> Void
    private var target: NWConnection?
    private var headerBuffer = Data()
    private var finished = false
    private let lock = NSLock()

    init(client: NWConnection, queue: DispatchQueue,
         credential: GatewayCallerCredential,
         mode: GatewayProxyConnectionMode = .http(requireAuth: true),
         routeHandler: (@Sendable (String, UInt16, Bool)
             -> GatewayProxyRouteDecision)? = nil,
         onNodeFailure: (@Sendable (String) -> Void)? = nil,
         onNodeSuccess: (@Sendable () -> Void)? = nil,
         onEvent: @escaping (GatewayProxyEvent) -> Void,
         onFinish: @escaping (GatewayProxyConnection) -> Void) {
        self.client = client
        self.queue = queue
        self.credential = credential
        self.mode = mode
        self.routeHandler = routeHandler
        self.onNodeFailure = onNodeFailure
        self.onNodeSuccess = onNodeSuccess
        self.onEvent = onEvent
        self.onFinish = onFinish
    }

    /// 路由判定：注入 handler 时按网关规则，否则探针 allowlist。
    /// 返回 nil 表示已拒绝（fail 已发送）。
    private func routeDecision(
        host: String, port: UInt16, plainHTTP: Bool
    ) -> GatewayProxyRouteDecision? {
        if let routeHandler {
            let decision = routeHandler(host, port, plainHTTP)
            if case .reject(let status, let reason) = decision {
                fail(status, reason: reason)
                return nil
            }
            return decision
        }
        guard GatewayDestinationPolicy.isAllowed(
            host: host, port: port, plainHTTP: plainHTTP)
        else {
            fail("403 Forbidden",
                 reason: "目的地不在探针 allowlist：\(host):\(port)")
            return nil
        }
        return .directValidated
    }

    func start() {
        client.start(queue: queue)
        if mode == .socks {
            readSocksGreeting()
        } else {
            readHeader()
        }
    }
    private func readSocksGreeting() {
        client.receive(minimumIncompleteLength: 1, maximumLength: 512) {
            [weak self] data, _, isComplete, error in
            guard let self else { return }
            if let data, !data.isEmpty { self.headerBuffer.append(data) }
            if let parsed = GatewaySocks5Server.parseGreeting(
                self.headerBuffer) {
                guard parsed.accepted else {
                    self.client.send(
                        content: GatewaySocks5Server.noAcceptableMethods,
                        completion: .contentProcessed { [weak self] _ in
                            self?.cancel()
                        })
                    return
                }
                let leftover = Data(
                    self.headerBuffer.dropFirst(parsed.consumed))
                self.headerBuffer = leftover
                self.client.send(
                    content: GatewaySocks5Server.greetingReply,
                    completion: .contentProcessed { [weak self] sendError in
                        guard let self, sendError == nil else {
                            self?.cancel(); return
                        }
                        self.readSocksRequest()
                    })
                return
            }
            if isComplete || error != nil
                || self.headerBuffer.count > 512 {
                self.cancel(); return
            }
            self.readSocksGreeting()
        }
    }

    private func readSocksRequest() {
        switch GatewaySocks5Server.parseRequest(headerBuffer) {
        case .needMore:
            break
        case .invalid:
            fail("502 Bad Gateway", reason: "SOCKS5 请求非法，拒绝转发")
            return
        case .request(let host, let port, let consumed):
            let leftover = Data(headerBuffer.dropFirst(consumed))
            headerBuffer = Data()
            guard let decision = routeDecision(
                host: host, port: port, plainHTTP: false)
            else { return }
            onEvent(.connect(target: "\(host):\(port)"))
            openTarget(host: host, port: port, decision: decision) {
                [weak self] target, excess in
                guard let self else { return }
                var reply = GatewaySocks5Server.successReply
                if !excess.isEmpty {
                    self.onEvent(.bytesFromTarget(excess.count))
                    reply.append(excess)
                }
                self.client.send(
                    content: reply,
                    completion: .contentProcessed { [weak self] error in
                        guard let self, error == nil else {
                            self?.cancel(); return
                        }
                        if !leftover.isEmpty {
                            self.onEvent(.bytesFromClient(leftover.count))
                            target.send(
                                content: leftover,
                                completion: .contentProcessed { _ in })
                        }
                        self.relay(
                            from: self.client, to: target, fromClient: true)
                        self.relay(
                            from: target, to: self.client, fromClient: false)
                    })
            }
            return
        }
        client.receive(minimumIncompleteLength: 1, maximumLength: 512) {
            [weak self] data, _, isComplete, error in
            guard let self else { return }
            if let data, !data.isEmpty { self.headerBuffer.append(data) }
            if isComplete || error != nil
                || self.headerBuffer.count > 512 {
                // 已收字节仍不足以解析且连接结束/超限：拒绝。
                if case .needMore = GatewaySocks5Server.parseRequest(
                    self.headerBuffer) {
                    self.cancel(); return
                }
            }
            self.readSocksRequest()
        }
    }


    func cancel() {
        client.cancel()
        target?.cancel()
        finish()
    }

    private func finish() {
        lock.lock()
        if finished { lock.unlock(); return }
        finished = true
        lock.unlock()
        onFinish(self)
    }

    private func fail(_ status: String, reason: String,
                      extraHeaders: String = "") {
        onEvent(.message("代理拒绝/失败 \(status)：\(reason)"))
        if mode == .socks {
            client.send(
                content: GatewaySocks5Server.failureReply,
                completion: .contentProcessed { [weak self] _ in
                    self?.cancel()
                })
            return
        }
        let response = "HTTP/1.1 \(status)\r\n\(extraHeaders)"
            + "Content-Length: 0\r\nConnection: close\r\n\r\n"
        client.send(content: Data(response.utf8),
                    completion: .contentProcessed { [weak self] _ in
                        self?.cancel()
                    })
    }

    private func readHeader() {
        client.receive(minimumIncompleteLength: 1, maximumLength: 16_384) {
            [weak self] data, _, isComplete, error in
            guard let self else { return }
            if let data, !data.isEmpty { self.headerBuffer.append(data) }
            if let range = self.headerBuffer.range(of: Data("\r\n\r\n".utf8)) {
                let headerData = self.headerBuffer[..<range.lowerBound]
                let leftover = Data(self.headerBuffer[range.upperBound...])
                self.headerBuffer = Data()
                self.handle(headerText: String(decoding: headerData, as: UTF8.self),
                            leftover: leftover)
                return
            }
            if self.headerBuffer.count > 16_384 {
                self.fail("431 Request Header Fields Too Large", reason: "请求头超限")
                return
            }
            if isComplete || error != nil {
                self.cancel()
                return
            }
            self.readHeader()
        }
    }

    private func handle(headerText: String, leftover: Data) {
        // 调用方认证在任何转发/解析目标之前：缺失/错误凭证
        // 407 fail-closed，不连目标、不计数、凭证不进日志。
        if mode == .http(requireAuth: true),
           !credential.isAuthorized(headerText: headerText) {
            fail("407 Proxy Authentication Required",
                 reason: "调用方凭证缺失或错误，拒绝转发（fail-closed）",
                 extraHeaders: "Proxy-Authenticate: Basic realm=\"gateway-probe\"\r\n")
            return
        }
        if let connect = GatewayConnectRequest.parse(headerText: headerText) {
            guard let decision = routeDecision(
                host: connect.host, port: connect.port, plainHTTP: false)
            else { return }
            onEvent(.connect(target: "\(connect.host):\(connect.port)"))
            openTarget(
                host: connect.host, port: connect.port,
                decision: decision
            ) { [weak self] target, excess in
                guard let self else { return }
                let ok = "HTTP/1.1 200 Connection Established\r\n\r\n"
                self.client.send(content: Data(ok.utf8),
                                 completion: .contentProcessed { [weak self] error in
                                     guard let self, error == nil else {
                                         self?.cancel(); return
                                     }
                                     if !excess.isEmpty {
                                         self.onEvent(.bytesFromTarget(excess.count))
                                         self.client.send(content: excess,
                                             completion: .contentProcessed { _ in })
                                     }
                                     if !leftover.isEmpty {
                                         self.onEvent(.bytesFromClient(leftover.count))
                                         target.send(content: leftover,
                                                     completion: .contentProcessed { _ in })
                                     }
                                     self.relay(from: self.client, to: target, fromClient: true)
                                     self.relay(from: target, to: self.client, fromClient: false)
                                 })
            }
            return
        }
        // 明文 HTTP 绝对 URI：改写成 origin-form 再转发。
        guard let firstLine = headerText.components(separatedBy: "\r\n").first,
              let rewritten = Self.rewriteAbsoluteHTTP(headerText: headerText)
        else {
            fail("405 Method Not Allowed",
                 reason: "只支持 CONNECT 与绝对 URI HTTP")
            return
        }
        _ = firstLine
        guard let decision = routeDecision(
            host: rewritten.host, port: rewritten.port, plainHTTP: true)
        else { return }
        onEvent(.http(target: "\(rewritten.host):\(rewritten.port) \(rewritten.path)"))
        openTarget(
            host: rewritten.host, port: rewritten.port,
            decision: decision
        ) { [weak self] target, excess in
            guard let self else { return }
            if !excess.isEmpty {
                self.onEvent(.bytesFromTarget(excess.count))
                self.client.send(content: excess,
                                 completion: .contentProcessed { _ in })
            }
            var payload = Data(rewritten.head.utf8)
            payload.append(leftover)
            self.onEvent(.bytesFromClient(payload.count))
            target.send(content: payload, completion: .contentProcessed { _ in })
            self.relay(from: self.client, to: target, fromClient: true)
            self.relay(from: target, to: self.client, fromClient: false)
        }
    }

    struct RewrittenHTTP {
        let host: String
        let port: UInt16
        let path: String
        let head: String
    }

    static func rewriteAbsoluteHTTP(headerText: String) -> RewrittenHTTP? {
        let lines = headerText.components(separatedBy: "\r\n")
        guard let first = lines.first else { return nil }
        let parts = first.split(separator: " ")
        guard parts.count == 3, parts[2].hasPrefix("HTTP/"),
              let url = URL(string: String(parts[1])),
              url.scheme == "http", url.user == nil, url.password == nil,
              let host = url.host else { return nil }
        // 非 failable 转换会对超范围端口 trap（返工阻断 4）：
        // 显式验证 1...65535 并用 UInt16(exactly:) 拒绝非法端口。
        let rawPort = url.port ?? 80
        guard (1...65535).contains(rawPort),
              let port = UInt16(exactly: rawPort) else { return nil }
        var path = url.path.isEmpty ? "/" : url.path
        if let query = url.query { path += "?\(query)" }
        var out = ["\(parts[0]) \(path) \(parts[2])"]
        for line in lines.dropFirst() {
            let lower = line.lowercased()
            if lower.hasPrefix("proxy-connection:") ||
                lower.hasPrefix("proxy-authorization:") { continue }
            out.append(line)
        }
        return RewrittenHTTP(host: host, port: port, path: path,
                             head: out.joined(separator: "\r\n") + "\r\n\r\n")
    }

    private func openTarget(
        host: String, port: UInt16,
        decision: GatewayProxyRouteDecision = .directValidated,
        ready: @escaping (NWConnection, Data) -> Void
    ) {
        if case .viaKernelSocks(let socksPort) = decision {
            isNodeRoute = true
            openSocksTarget(host: host, port: port,
                            socksPort: socksPort, ready: ready)
            return
        }
        guard let nwPort = NWEndpoint.Port(rawValue: port) else {
            fail("502 Bad Gateway", reason: "端口非法 \(port)")
            return
        }
        if decision == .directBypass {
            // bypass：本机/私网/平台域直连，不走公网校验。
            connectTarget(address: host, host: host, port: port,
                          nwPort: nwPort) { target in
                ready(target, Data())
            }
            return
        }
        // DNS 解析后校验私网并只连已校验 IP（防 rebinding/TOCTOU）。
        DispatchQueue.global(qos: .userInitiated).async { [weak self] in
            let resolution = GatewayDestinationPolicy.resolveAddress(host: host)
            self?.queue.async { [weak self] in
                guard let self else { return }
                guard let address = resolution.selected else {
                    self.fail("403 Forbidden",
                              reason: "目的地无可用公网/fake-ip 地址：\(host) 解析=[\(resolution.all.joined(separator: ","))]")
                    return
                }
                // 成功也打印全部解析结果+选用地址，与安卓同口径，
                // fake-ip 路径真机日志可直接对账。
                self.onEvent(.message(
                    "目的地解析 \(host)=[\(resolution.all.joined(separator: ","))] 选用 \(address)"))
                self.connectTarget(address: address, host: host,
                                   port: port, nwPort: nwPort) { target in
                    ready(target, Data())
                }
            }
        }
    }

    private func connectTarget(address: String, host: String, port: UInt16,
                               nwPort: NWEndpoint.Port,
                               ready: @escaping (NWConnection) -> Void) {
        let target = NWConnection(host: NWEndpoint.Host(address), port: nwPort, using: .tcp)
        self.target = target
        var settled = false
        target.stateUpdateHandler = { [weak self] state in
            guard let self, !settled else { return }
            switch state {
            case .ready:
                settled = true
                ready(target)
            case .failed(let error):
                settled = true
                self.fail("502 Bad Gateway", reason: "连目标 \(host):\(port) 失败：\(error)")
            case .cancelled:
                settled = true
                self.finish()
            default:
                break
            }
        }
        target.start(queue: queue)
    }

    /// 经本地 shoes SOCKS5 入站连目标：握手或 CONNECT 任一
    /// 失败即 502 fail-closed，绝不改直连。应答后多余字节
    /// （隧道数据同包到达）经 excess 交调用方先发客户端。
    private func openSocksTarget(
        host: String, port: UInt16, socksPort: UInt16,
        ready: @escaping (NWConnection, Data) -> Void
    ) {
        guard let nwPort = NWEndpoint.Port(rawValue: socksPort),
              let request = GatewaySocks5Client.connectRequest(
                host: host, port: port)
        else {
            fail("502 Bad Gateway",
                 reason: "节点路由 SOCKS 上游参数无效，拒绝直连兜底")
            return
        }
        let target = NWConnection(
            host: NWEndpoint.Host("127.0.0.1"), port: nwPort, using: .tcp)
        self.target = target
        var settled = false
        var buffer = Data()
        var greeted = false
        func failOnce(_ reason: String) {
            guard !settled else { return }
            settled = true
            target.cancel()
            // 节点出站失败证据上报运行时故障切换门（脱敏原因，
            // 不含目标域名/节点凭据）。
            onNodeFailure?("shoes SOCKS 出站失败")
            fail("502 Bad Gateway", reason: reason)
        }
        func receive() {
            target.receive(minimumIncompleteLength: 1,
                           maximumLength: 65_536) { [weak self] data, _, isComplete, error in
                guard let self, !settled else { return }
                if let data, !data.isEmpty { buffer.append(data) }
                if !greeted {
                    guard buffer.count >= 2 else {
                        if isComplete || error != nil {
                            failOnce("shoes 内核 SOCKS 握手失败，节点路由拒绝直连兜底")
                        } else { receive() }
                        return
                    }
                    guard GatewaySocks5Client.isGreetingReply(buffer) else {
                        failOnce("shoes 内核 SOCKS 握手被拒，节点路由拒绝直连兜底")
                        return
                    }
                    greeted = true
                    buffer = Data(buffer.dropFirst(2))
                    target.send(content: request,
                                completion: .contentProcessed { [weak self] sendError in
                                    guard self != nil, !settled else { return }
                                    if sendError != nil {
                                        failOnce("shoes 内核 SOCKS CONNECT 发送失败，拒绝直连兜底")
                                    }
                                })
                    if buffer.isEmpty { receive(); return }
                }
                if let reply = GatewaySocks5Client.parseReply(buffer) {
                    guard reply.ok else {
                        failOnce("shoes 内核 SOCKS CONNECT 被拒（节点出站失败），拒绝直连兜底")
                        return
                    }
                    settled = true
                    onNodeSuccess?()
                    ready(target, Data(buffer.dropFirst(reply.consumed)))
                    return
                }
                if isComplete || error != nil {
                    failOnce("shoes 内核 SOCKS 连接中断，节点路由拒绝直连兜底")
                    return
                }
                receive()
            }
        }
        target.stateUpdateHandler = { [weak self] state in
            guard let self, !settled else { return }
            switch state {
            case .ready:
                target.send(content: GatewaySocks5Client.greeting,
                            completion: .contentProcessed { _ in })
                receive()
            case .failed(let error):
                failOnce("连 shoes 内核 SOCKS 127.0.0.1:\(socksPort) 失败：\(error)，拒绝直连兜底")
            case .cancelled:
                if !settled { settled = true; self.finish() }
            default:
                break
            }
        }
        target.start(queue: queue)
    }

    private func relay(from source: NWConnection, to destination: NWConnection,
                       fromClient: Bool) {
        source.receive(minimumIncompleteLength: 1, maximumLength: 65_536) {
            [weak self] data, _, isComplete, error in
            guard let self else { return }
            if let data, !data.isEmpty {
                self.onEvent(fromClient ? .bytesFromClient(data.count)
                                        : .bytesFromTarget(data.count))
                destination.send(content: data,
                                 completion: .contentProcessed { [weak self] sendError in
                                     guard let self else { return }
                                     if sendError != nil {
                                         // 向节点上游发送失败（fromClient
                                         // 方向目的地为 target）才算中断。
                                         if fromClient, self.isNodeRoute {
                                             self.onNodeFailure?(
                                                 "已建立节点隧道上游中断")
                                         }
                                         self.cancel()
                                     } else if !isComplete {
                                         self.relay(from: source, to: destination,
                                                    fromClient: fromClient)
                                     }
                                 })
                return
            }
            if isComplete || error != nil {
                // 正常 EOF（isComplete 无 error）不算节点故障；
                // 上游 receive error 才是隧道中断证据。
                if error != nil, !fromClient, isNodeRoute {
                    onNodeFailure?("已建立节点隧道上游中断")
                }
                self.cancel()
                return
            }
            self.relay(from: source, to: destination, fromClient: fromClient)
        }
    }
}
// 证据口径：随机串回显 + CONNECT 计数增加 + 上下行字节，三者齐才判覆盖。

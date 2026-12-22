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

/// 给 URLSession / WKWebsiteDataStore 共用的代理配置。
/// allowFailover=false 是 fail-closed 的系统侧一半。
public enum GatewayProbeConfiguration {
    public static func proxyConfiguration(port: UInt16) -> ProxyConfiguration {
        let endpoint = NWEndpoint.hostPort(
            host: NWEndpoint.Host("127.0.0.1"),
            port: NWEndpoint.Port(rawValue: port)!)
        var proxy = ProxyConfiguration(httpCONNECTProxy: endpoint, tlsOptions: nil)
        proxy.allowFailover = false
        return proxy
    }

    /// URLSession 同步配置：与 WebView 用同一个 loopback 端口。
    public static func urlSessionConfiguration(port: UInt16) -> URLSessionConfiguration {
        let configuration = URLSessionConfiguration.ephemeral
        configuration.proxyConfigurations = [proxyConfiguration(port: port)]
        configuration.timeoutIntervalForRequest = 20
        configuration.timeoutIntervalForResource = 30
        return configuration
    }

    public static func urlSession(port: UInt16) -> URLSession {
        URLSession(configuration: urlSessionConfiguration(port: port))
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
    private var connections: [ObjectIdentifier: GatewayProxyConnection] = [:]
    private var snapshot = Snapshot()
    private var startContinuation: CheckedContinuation<UInt16, Error>?
    public private(set) var port: UInt16?

    /// 事件回调（任意队列）：CONNECT 目标、字节数、失败原因。
    public var onEvent: (@Sendable (String) -> Void)?

    public init() {}

    public func currentSnapshot() -> Snapshot {
        lock.lock(); defer { lock.unlock() }
        return snapshot
    }

    /// 启动并返回实际端口；失败抛错，调用方必须 fail-closed。
    public func start() async throws -> UInt16 {
        if let port { return port }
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

    public func stop() {
        listener?.cancel()
        listener = nil
        lock.lock()
        let active = Array(connections.values)
        connections.removeAll()
        port = nil
        lock.unlock()
        active.forEach { $0.cancel() }
        emit("loopback 代理已停止")
    }

    private func accept(_ connection: NWConnection) {
        let handler = GatewayProxyConnection(
            client: connection, queue: queue,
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

/// 一条客户端连接：读请求头 → 连目标 → 双向转发。
final class GatewayProxyConnection: @unchecked Sendable {
    private let client: NWConnection
    private let queue: DispatchQueue
    private let onEvent: (GatewayProxyEvent) -> Void
    private let onFinish: (GatewayProxyConnection) -> Void
    private var target: NWConnection?
    private var headerBuffer = Data()
    private var finished = false
    private let lock = NSLock()

    init(client: NWConnection, queue: DispatchQueue,
         onEvent: @escaping (GatewayProxyEvent) -> Void,
         onFinish: @escaping (GatewayProxyConnection) -> Void) {
        self.client = client
        self.queue = queue
        self.onEvent = onEvent
        self.onFinish = onFinish
    }

    func start() {
        client.start(queue: queue)
        readHeader()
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

    private func fail(_ status: String, reason: String) {
        onEvent(.message("代理拒绝/失败 \(status)：\(reason)"))
        let response = "HTTP/1.1 \(status)\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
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
        if let connect = GatewayConnectRequest.parse(headerText: headerText) {
            onEvent(.connect(target: "\(connect.host):\(connect.port)"))
            openTarget(host: connect.host, port: connect.port) { [weak self] target in
                guard let self else { return }
                let ok = "HTTP/1.1 200 Connection Established\r\n\r\n"
                self.client.send(content: Data(ok.utf8),
                                 completion: .contentProcessed { [weak self] error in
                                     guard let self, error == nil else {
                                         self?.cancel(); return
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
                 reason: "只支持 CONNECT 与绝对 URI HTTP：\(headerText.prefix(80))")
            return
        }
        _ = firstLine
        onEvent(.http(target: "\(rewritten.host):\(rewritten.port) \(rewritten.path)"))
        openTarget(host: rewritten.host, port: rewritten.port) { [weak self] target in
            guard let self else { return }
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
              url.scheme == "http", let host = url.host else { return nil }
        let port = UInt16(url.port ?? 80)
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

    private func openTarget(host: String, port: UInt16,
                            ready: @escaping (NWConnection) -> Void) {
        guard let nwPort = NWEndpoint.Port(rawValue: port) else {
            fail("502 Bad Gateway", reason: "端口非法 \(port)")
            return
        }
        let target = NWConnection(host: NWEndpoint.Host(host), port: nwPort, using: .tcp)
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
                                         self.cancel()
                                     } else if !isComplete {
                                         self.relay(from: source, to: destination,
                                                    fromClient: fromClient)
                                     }
                                 })
                return
            }
            if isComplete || error != nil {
                self.cancel()
                return
            }
            self.relay(from: source, to: destination, fromClient: fromClient)
        }
    }
}
// 证据口径：随机串回显 + CONNECT 计数增加 + 上下行字节，三者齐才判覆盖。

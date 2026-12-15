import Foundation
import CryptoKit
#if canImport(Darwin)
import Darwin
#endif

// MARK: - Hand NAT 打洞传输（WCN1）
//
// 线协议见 server/HAND_NAT_PROTOCOL.md：UDP 可靠字节流 + STUN 反射候选 +
// 中继信令打洞 / 中继转发兜底。字节流内容与 TCP 完全一致（4 字节大端
// 长度 + 帧负载，hello 在前，之后仍是 X25519/AES-256-GCM 密封信封），
// 本文件不新增任何明文秘密；中继只能看到 hello 与密封帧。
//
// 注意：协议文档写「固定头 24 字节」，但所列字段
// magic4+version1+type1+flags2+session8+seq4+ack4+payload_len2 相加为
// 26 字节。此处按字段清单实现 26 字节头（headerSize），与服务端对齐时
// 以字段布局为准；若服务端按 24 字节实现，双方必须先统一再联调。

/// 与 PosixTcpSocket 相同的帧级接口：连接顺序编排只认这个协议。
public protocol HandFrameTransport: AnyObject {
    func writeFrame(_ payload: Data) throws
    func readFrame() throws -> Data
    /// 设置后续 readFrame 的空闲超时（hello 阶段与正文阶段可不同）。
    func setReadTimeout(_ seconds: Double)
    func close()
}

// MARK: - 端点

public struct HandNatEndpoint: Equatable, Hashable, Sendable, CustomStringConvertible {
    public let host: String
    public let port: Int

    public init(host: String, port: Int) {
        self.host = host
        self.port = port
    }

    public var description: String { "\(host):\(port)" }

    /// 解析 "ip:port" / "host:port"（IPv4 与主机名；IPv6 候选暂不支持，
    /// 与现有 TCP 路径的 AF_INET 口径一致）。
    public static func parse(_ raw: String) -> HandNatEndpoint? {
        let s = raw.trimmingCharacters(in: .whitespacesAndNewlines)
        guard let idx = s.lastIndex(of: ":") else { return nil }
        let host = String(s[s.startIndex..<idx]).trimmingCharacters(in: .whitespaces)
        let portStr = String(s[s.index(after: idx)...]).trimmingCharacters(in: .whitespaces)
        guard !host.isEmpty, host.rangeOfCharacter(from: .whitespacesAndNewlines) == nil,
              !host.contains(":"), let port = Int(portStr), (1...65535).contains(port) else {
            return nil
        }
        return HandNatEndpoint(host: host, port: port)
    }
}

// MARK: - WCN1 包编解码

public enum Wcn1PacketType: UInt8, Sendable {
    case data = 1
    case ack = 2
    case fin = 3
    case ping = 4
    case pong = 5
    case probe = 6
    case probeAck = 7
}

public struct Wcn1Packet: Equatable, Sendable {
    public static let magic: [UInt8] = [0x57, 0x43, 0x4E, 0x31] // "WCN1"
    public static let version: UInt8 = 1
    /// 字段清单相加为 26（见文件头注释与协议文档 24 字节的出入）。
    public static let headerSize = 26
    public static let maxPayload = 1100
    public static let windowPackets = 64
    public static let maxOutOfOrderPackets = 256
    /// punch_id 统一定义（三端一致）：16 字节随机数，信令 hex 32 字符，
    /// PROBE/PROBE_ACK payload 为 16 字节原始值（与 Python NAT_PUNCH_ID_BYTES、
    /// Android NatConnector.PUNCH_ID_BYTES 同值）。
    public static let punchIdBytes = 16

    public var type: Wcn1PacketType
    public var sessionId: UInt64
    /// DATA：该包首字节在流中的偏移；FIN：发送端流总长；PROBE：0。
    public var seq: UInt32
    /// 累计确认：已连续收到的字节数。
    public var ack: UInt32
    public var payload: Data

    public init(type: Wcn1PacketType, sessionId: UInt64, seq: UInt32 = 0, ack: UInt32 = 0, payload: Data = Data()) {
        self.type = type
        self.sessionId = sessionId
        self.seq = seq
        self.ack = ack
        self.payload = payload
    }

    public func encoded() -> Data {
        var out = Data(capacity: Self.headerSize + payload.count)
        out.append(contentsOf: Self.magic)
        out.append(Self.version)
        out.append(type.rawValue)
        out.appendBE(UInt16(0)) // flags 保留
        out.appendBE(sessionId)
        out.appendBE(seq)
        out.appendBE(ack)
        out.appendBE(UInt16(min(payload.count, Int(UInt16.max))))
        out.append(payload)
        return out
    }

    public static func decode(_ data: Data) -> Wcn1Packet? {
        let bytes = [UInt8](data)
        guard bytes.count >= headerSize else { return nil }
        guard Array(bytes[0..<4]) == magic, bytes[4] == version,
              let type = Wcn1PacketType(rawValue: bytes[5]) else { return nil }
        let sessionId = bytes.readBE(UInt64.self, at: 8)
        let seq = bytes.readBE(UInt32.self, at: 16)
        let ack = bytes.readBE(UInt32.self, at: 20)
        let payloadLen = Int(bytes.readBE(UInt16.self, at: 24))
        guard bytes.count >= headerSize + payloadLen else { return nil }
        let payload = Data(bytes[headerSize..<(headerSize + payloadLen)])
        return Wcn1Packet(type: type, sessionId: sessionId, seq: seq, ack: ack, payload: payload)
    }

    public static func isWcn1(_ data: Data) -> Bool {
        data.count >= 4 && Array([UInt8](data.prefix(4))) == magic
    }

    /// 把帧字节（4 字节长度头 + 负载）切成 ≤1100 字节的 DATA 负载。
    public static func chunkedPayloads(_ streamBytes: Data) -> [Data] {
        guard !streamBytes.isEmpty else { return [] }
        var chunks: [Data] = []
        var offset = streamBytes.startIndex
        while offset < streamBytes.endIndex {
            let end = streamBytes.index(offset, offsetBy: maxPayload, limitedBy: streamBytes.endIndex) ?? streamBytes.endIndex
            chunks.append(Data(streamBytes[offset..<end]))
            offset = end
        }
        return chunks
    }
}

extension Data {
    mutating func appendBE<T: FixedWidthInteger>(_ value: T) {
        var be = value.bigEndian
        Swift.withUnsafeBytes(of: &be) { append(contentsOf: $0) }
    }
}

extension Array where Element == UInt8 {
    func readBE<T: FixedWidthInteger>(_ type: T.Type, at offset: Int) -> T {
        var value: T = 0
        for i in 0..<MemoryLayout<T>.size {
            value = (value << 8) | T(self[offset + i])
        }
        return value
    }
}

// MARK: - 接收端重组（乱序缓存 + 累计 ACK + FIN）

struct Wcn1Receiver {
    /// 已连续收到的字节数（累计 ACK 值）。
    private(set) var contiguous: UInt32 = 0
    private var outOfOrder: [UInt32: Data] = [:]
    /// 已重组、待上层按帧取走的字节流。
    private(set) var streamBuffer = Data()
    private(set) var finReceived = false
    private var finTotal: UInt32 = 0

    var isEOF: Bool {
        finReceived && outOfOrder.isEmpty && contiguous >= finTotal
    }

    /// 喂入一个 DATA/FIN 包，返回应回的累计 ACK。
    mutating func ingest(_ packet: Wcn1Packet) -> UInt32 {
        switch packet.type {
        case .data:
            var seq = packet.seq
            var payload = packet.payload
            if seq < contiguous {
                let overlap = Int(contiguous - seq)
                if overlap >= payload.count {
                    return contiguous // 整包重复
                }
                payload = Data(payload.dropFirst(overlap))
                seq = contiguous
            }
            if seq == contiguous {
                streamBuffer.append(payload)
                contiguous += UInt32(payload.count)
                drainOutOfOrder()
            } else if outOfOrder.count < Wcn1Packet.maxOutOfOrderPackets, outOfOrder[seq] == nil {
                outOfOrder[seq] = payload
            }
            return contiguous
        case .fin:
            finReceived = true
            finTotal = packet.seq > 0 ? packet.seq : contiguous
            return contiguous
        default:
            return contiguous
        }
    }

    private mutating func drainOutOfOrder() {
        while let next = outOfOrder.removeValue(forKey: contiguous) {
            streamBuffer.append(next)
            contiguous += UInt32(next.count)
        }
        // 丢弃已被连续区覆盖的旧乱序包。
        outOfOrder = outOfOrder.filter { $0.key >= contiguous }
    }

    mutating func takeBytes(_ count: Int) -> Data {
        let out = Data(streamBuffer.prefix(count))
        streamBuffer.removeFirst(count)
        return out
    }
}

// MARK: - STUN（RFC 5389 Binding）

public enum HandStun {
    public static let magicCookie: UInt32 = 0x2112A442
    /// 内置公共 STUN 清单（可失败跳过；只泄露本机公网映射地址）。
    public static let defaultServers: [HandNatEndpoint] = [
        HandNatEndpoint(host: "stun.l.google.com", port: 19302),
        HandNatEndpoint(host: "stun.cloudflare.com", port: 3478),
        HandNatEndpoint(host: "stun1.l.google.com", port: 19302),
    ]

    public static func bindingRequest(transactionId: Data) -> Data {
        var out = Data(capacity: 20)
        out.appendBE(UInt16(0x0001)) // Binding Request
        out.appendBE(UInt16(0)) // 长度
        out.appendBE(magicCookie)
        out.append(transactionId.prefix(12))
        if transactionId.count < 12 {
            out.append(Data(count: 12 - transactionId.count))
        }
        return out
    }

    /// 解析 Binding Success Response，优先 XOR-MAPPED-ADDRESS，
    /// 其次 MAPPED-ADDRESS。仅 IPv4（family 0x01）。
    public static func parseBindingResponse(_ data: Data, transactionId: Data? = nil) -> HandNatEndpoint? {
        let bytes = [UInt8](data)
        guard bytes.count >= 20 else { return nil }
        guard bytes.readBE(UInt16.self, at: 0) == 0x0101 else { return nil }
        let length = Int(bytes.readBE(UInt16.self, at: 2))
        guard bytes.readBE(UInt32.self, at: 4) == magicCookie else { return nil }
        if let transactionId {
            guard Data(bytes[8..<20]) == transactionId.prefix(12) else { return nil }
        }
        var xorMapped: HandNatEndpoint?
        var mapped: HandNatEndpoint?
        var offset = 20
        let end = min(bytes.count, 20 + length)
        while offset + 4 <= end {
            let attrType = bytes.readBE(UInt16.self, at: offset)
            let attrLen = Int(bytes.readBE(UInt16.self, at: offset + 2))
            let valueStart = offset + 4
            guard valueStart + attrLen <= bytes.count else { break }
            if attrType == 0x0020 || attrType == 0x0001 {
                if attrLen >= 8, bytes[valueStart + 1] == 0x01 {
                    var port = bytes.readBE(UInt16.self, at: valueStart + 2)
                    var addr = bytes.readBE(UInt32.self, at: valueStart + 4)
                    if attrType == 0x0020 {
                        port ^= UInt16(magicCookie >> 16)
                        addr ^= magicCookie
                    }
                    let ip = "\((addr >> 24) & 0xff).\((addr >> 16) & 0xff).\((addr >> 8) & 0xff).\(addr & 0xff)"
                    let endpoint = HandNatEndpoint(host: ip, port: Int(port))
                    if attrType == 0x0020 { xorMapped = endpoint } else { mapped = endpoint }
                }
            }
            offset = valueStart + ((attrLen + 3) / 4) * 4
        }
        return xorMapped ?? mapped
    }
}

// MARK: - hello 的 nat 字段与中继配置持久化

/// Hand 在 hello 回包中自报的 NAT 信息：{udp_port, reflexive, candidates, relay}。
/// relay 字段形态协议未钉死（可能是 "host:port"、对象或布尔），此处宽容解析：
/// 只有能解析出地址时才保存地址，不编造。
public struct HandNatInfo: Equatable, Sendable {
    public var udpPort: Int?
    public var reflexive: String?
    public var candidates: [String]
    public var relayEndpoint: HandNatEndpoint?
    public var relayDeclared: Bool

    public init(
        udpPort: Int? = nil,
        reflexive: String? = nil,
        candidates: [String] = [],
        relayEndpoint: HandNatEndpoint? = nil,
        relayDeclared: Bool = false
    ) {
        self.udpPort = udpPort
        self.reflexive = reflexive
        self.candidates = candidates
        self.relayEndpoint = relayEndpoint
        self.relayDeclared = relayDeclared
    }

    public static func parse(_ raw: Any?) -> HandNatInfo? {
        guard let dict = raw as? [String: Any] else { return nil }
        var info = HandNatInfo()
        if let port = dict["udp_port"] as? Int, (1...65535).contains(port) {
            info.udpPort = port
        }
        if let reflexive = (dict["reflexive"] as? String)?.trimmingCharacters(in: .whitespaces),
           HandNatEndpoint.parse(reflexive) != nil {
            info.reflexive = reflexive
        }
        if let candidates = dict["candidates"] as? [String] {
            info.candidates = candidates.filter { HandNatEndpoint.parse($0) != nil }
        }
        if let relay = dict["relay"] {
            info.relayDeclared = true
            if let relayStr = relay as? String {
                info.relayEndpoint = HandNatEndpoint.parse(relayStr)
                if relayStr.isEmpty { info.relayDeclared = false }
            } else if let relayDict = relay as? [String: Any] {
                if let address = relayDict["address"] as? String {
                    info.relayEndpoint = HandNatEndpoint.parse(address)
                } else if let host = relayDict["host"] as? String,
                          let port = relayDict["port"] as? Int, (1...65535).contains(port) {
                    info.relayEndpoint = HandNatEndpoint(host: host, port: port)
                }
            } else if let flag = relay as? Bool {
                info.relayDeclared = flag
            }
        }
        if info.udpPort == nil, info.reflexive == nil, info.candidates.isEmpty, !info.relayDeclared {
            return nil
        }
        return info
    }

    /// 可直连尝试的候选端点：candidates + reflexive + hostHint:udp_port，去重。
    public func directCandidates(hostHint: String?) -> [HandNatEndpoint] {
        var seen = Set<String>()
        var out: [HandNatEndpoint] = []
        var rawList = candidates
        if let reflexive { rawList.append(reflexive) }
        if let hostHint, !hostHint.isEmpty, let udpPort {
            rawList.append("\(hostHint):\(udpPort)")
        }
        for raw in rawList {
            guard let endpoint = HandNatEndpoint.parse(raw), seen.insert(endpoint.description).inserted else { continue }
            out.append(endpoint)
        }
        return out
    }
}

/// 按 deviceId 保存最近一次 hello 的 nat 信息（非秘密，UserDefaults）。
public enum HandNatInfoStore {
    private static let key = "hand.nat.infoByDevice.v1"

    public static func save(_ info: HandNatInfo, deviceId: String) {
        guard !deviceId.isEmpty else { return }
        var all = loadAll()
        var entry: [String: Any] = ["candidates": info.candidates, "relay_declared": info.relayDeclared]
        if let udpPort = info.udpPort { entry["udp_port"] = udpPort }
        if let reflexive = info.reflexive { entry["reflexive"] = reflexive }
        if let relay = info.relayEndpoint { entry["relay"] = relay.description }
        all[deviceId] = entry
        UserDefaults.standard.set(all, forKey: key)
    }

    public static func load(deviceId: String) -> HandNatInfo? {
        guard let entry = loadAll()[deviceId] else { return nil }
        return HandNatInfo.parse(entry)
    }

    private static func loadAll() -> [String: [String: Any]] {
        (UserDefaults.standard.dictionary(forKey: key) as? [String: [String: Any]]) ?? [:]
    }
}

/// 中继配置：地址存 UserDefaults，共享令牌存 Keychain（绝不进 UserDefaults/日志）。
/// 当前 App 尚无填写中继地址/令牌的 UI 入口（UI 缺口，见回报）；
/// 地址可由 hello 的 nat.relay 自报自动保存，但令牌只能经
/// HandNatRelayConfigStore.save 由未来 UI 或配对流程写入。
public struct HandNatRelayConfig: Equatable, Sendable {
    public let endpoint: HandNatEndpoint
    public let sharedSecret: String

    public init(endpoint: HandNatEndpoint, sharedSecret: String) {
        self.endpoint = endpoint
        self.sharedSecret = sharedSecret
    }
}

public enum HandNatRelayConfigStore {
    private static let hostKey = "hand.nat.relay.host"
    private static let portKey = "hand.nat.relay.port"
    private static let secretAccount = "hand.nat.relay.shared_secret"

    public static func loadEndpoint() -> HandNatEndpoint? {
        guard let host = UserDefaults.standard.string(forKey: hostKey), !host.isEmpty else { return nil }
        let port = UserDefaults.standard.integer(forKey: portKey)
        guard (1...65535).contains(port) else { return nil }
        return HandNatEndpoint(host: host, port: port)
    }

    public static func load() -> HandNatRelayConfig? {
        guard let endpoint = loadEndpoint() else { return nil }
        let store = KeychainStore(service: "wherevercode.agent", account: secretAccount)
        guard let secret = try? store.loadToken(), !secret.isEmpty else { return nil }
        return HandNatRelayConfig(endpoint: endpoint, sharedSecret: secret)
    }

    public static func save(endpoint: HandNatEndpoint, sharedSecret: String) throws {
        UserDefaults.standard.set(endpoint.host, forKey: hostKey)
        UserDefaults.standard.set(endpoint.port, forKey: portKey)
        let store = KeychainStore(service: "wherevercode.agent", account: secretAccount)
        try store.saveToken(sharedSecret)
    }

    /// hello 自报中继地址时补存地址（已有配置不覆盖；不写令牌）。
    public static func saveEndpointIfAbsent(_ endpoint: HandNatEndpoint) {
        guard loadEndpoint() == nil else { return }
        UserDefaults.standard.set(endpoint.host, forKey: hostKey)
        UserDefaults.standard.set(endpoint.port, forKey: portKey)
    }

    public static func clear() {
        UserDefaults.standard.removeObject(forKey: hostKey)
        UserDefaults.standard.removeObject(forKey: portKey)
        let store = KeychainStore(service: "wherevercode.agent", account: secretAccount)
        try? store.deleteToken()
    }
}

// MARK: - 中继信令原语

public enum HandNatRelaySignal {
    /// proof = HMAC-SHA256(共享令牌, nonce_bytes + device_id_utf8)，hex 编码。
    public static func registerProof(sharedSecret: String, nonceHex: String, deviceId: String) -> String? {
        guard let nonce = Data(hexString: nonceHex) else { return nil }
        var message = nonce
        message.append(Data(deviceId.utf8))
        let key = SymmetricKey(data: Data(sharedSecret.utf8))
        let mac = HMAC<SHA256>.authenticationCode(for: message, using: key)
        return Data(mac).map { String(format: "%02x", $0) }.joined()
    }

    public static func jsonDatagram(_ object: [String: Any]) -> Data? {
        try? JSONSerialization.data(withJSONObject: object)
    }

    public static func parseJsonDatagram(_ data: Data) -> [String: Any]? {
        guard let first = data.first, first == UInt8(ascii: "{") else { return nil }
        return (try? JSONSerialization.jsonObject(with: data)) as? [String: Any]
    }

    /// 转发封装：一行 JSON 头 + "\n" + 原始 WCN1 包。
    public static func wrapForward(from: String, to: String, raw: Data) -> Data? {
        guard let header = jsonDatagram(["type": "forward", "from": from, "to": to]) else { return nil }
        var out = header
        out.append(UInt8(ascii: "\n"))
        out.append(raw)
        return out
    }

    public static func unwrapForward(_ data: Data) -> (from: String, to: String, raw: Data)? {
        guard let newline = data.firstIndex(of: UInt8(ascii: "\n")) else { return nil }
        let headerData = Data(data[data.startIndex..<newline])
        guard let header = parseJsonDatagram(headerData),
              header["type"] as? String == "forward" else { return nil }
        let raw = Data(data[data.index(after: newline)...])
        guard Wcn1Packet.isWcn1(raw) else { return nil }
        return (header["from"] as? String ?? "", header["to"] as? String ?? "", raw)
    }
}

extension Data {
    init?(hexString: String) {
        let clean = hexString.trimmingCharacters(in: .whitespacesAndNewlines)
        guard clean.count % 2 == 0 else { return nil }
        var bytes: [UInt8] = []
        bytes.reserveCapacity(clean.count / 2)
        var index = clean.startIndex
        while index < clean.endIndex {
            let next = clean.index(index, offsetBy: 2)
            guard let byte = UInt8(clean[index..<next], radix: 16) else { return nil }
            bytes.append(byte)
            index = next
        }
        self = Data(bytes)
    }

    var hexString: String {
        map { String(format: "%02x", $0) }.joined()
    }

    static func randomBytes(_ count: Int) -> Data {
        var bytes = [UInt8](repeating: 0, count: count)
        for i in 0..<count {
            bytes[i] = UInt8.random(in: UInt8.min...UInt8.max)
        }
        return Data(bytes)
    }
}

// MARK: - POSIX UDP 套接字（与 HandDiscovery/PosixTcpSocket 同口径，AF_INET）

final class HandUdpSocket {
    private(set) var fd: Int32 = -1
    private var resolvedCache: [String: sockaddr_in] = [:]

    init() throws {
        #if canImport(Darwin)
        let socketFd = Darwin.socket(AF_INET, SOCK_DGRAM, IPPROTO_UDP)
        guard socketFd >= 0 else {
            throw HandClientError.connectionFailed("无法创建 UDP socket: errno \(errno)")
        }
        fd = socketFd
        var reuse: Int32 = 1
        setsockopt(fd, SOL_SOCKET, SO_REUSEADDR, &reuse, socklen_t(MemoryLayout<Int32>.size))
        var bindAddr = sockaddr_in()
        bindAddr.sin_len = UInt8(MemoryLayout<sockaddr_in>.size)
        bindAddr.sin_family = sa_family_t(AF_INET)
        bindAddr.sin_port = 0
        bindAddr.sin_addr = in_addr(s_addr: INADDR_ANY)
        let bindResult = withUnsafePointer(to: &bindAddr) { ptr in
            ptr.withMemoryRebound(to: sockaddr.self, capacity: 1) {
                bind(fd, $0, socklen_t(MemoryLayout<sockaddr_in>.size))
            }
        }
        guard bindResult == 0 else {
            let err = errno
            Darwin.close(fd)
            fd = -1
            throw HandClientError.connectionFailed("UDP bind 失败: errno \(err)")
        }
        #else
        throw HandClientError.connectionFailed("当前平台不支持 Darwin 套接字")
        #endif
    }

    /// 测试/既有 fd 注入（不 bind）。
    init(existingFd: Int32) {
        fd = existingFd
    }

    deinit { closeSocket() }

    func closeSocket() {
        #if canImport(Darwin)
        if fd >= 0 {
            Darwin.close(fd)
            fd = -1
        }
        #endif
    }

    private func resolve(_ endpoint: HandNatEndpoint) -> sockaddr_in? {
        if let cached = resolvedCache[endpoint.description] { return cached }
        #if canImport(Darwin)
        var hints = addrinfo()
        hints.ai_family = AF_INET
        hints.ai_socktype = SOCK_DGRAM
        var res: UnsafeMutablePointer<addrinfo>?
        guard getaddrinfo(endpoint.host, String(endpoint.port), &hints, &res) == 0, let list = res else {
            return nil
        }
        defer { freeaddrinfo(list) }
        guard let addr = list.pointee.ai_addr else { return nil }
        let resolved = addr.withMemoryRebound(to: sockaddr_in.self, capacity: 1) { $0.pointee }
        resolvedCache[endpoint.description] = resolved
        return resolved
        #else
        return nil
        #endif
    }

    @discardableResult
    func send(_ data: Data, to endpoint: HandNatEndpoint) -> Bool {
        #if canImport(Darwin)
        guard fd >= 0, var addr = resolve(endpoint) else { return false }
        let sent = data.withUnsafeBytes { buf in
            withUnsafePointer(to: &addr) { ptr in
                ptr.withMemoryRebound(to: sockaddr.self, capacity: 1) {
                    sendto(fd, buf.baseAddress, data.count, 0, $0, socklen_t(MemoryLayout<sockaddr_in>.size))
                }
            }
        }
        return sent == data.count
        #else
        return false
        #endif
    }

    /// 等待一个数据报，最多 timeout 秒；超时返回 nil。
    func receive(timeout: TimeInterval) -> (data: Data, from: HandNatEndpoint)? {
        #if canImport(Darwin)
        guard fd >= 0 else { return nil }
        var pfd = pollfd(fd: fd, events: Int16(POLLIN), revents: 0)
        let millis = Int32(max(0, timeout * 1000))
        let ready = poll(&pfd, 1, millis)
        guard ready > 0, (pfd.revents & Int16(POLLIN)) != 0 else { return nil }
        var buffer = [UInt8](repeating: 0, count: 65536)
        var srcAddr = sockaddr_in()
        var srcLen = socklen_t(MemoryLayout<sockaddr_in>.size)
        let n = withUnsafeMutablePointer(to: &srcAddr) { ptr in
            ptr.withMemoryRebound(to: sockaddr.self, capacity: 1) {
                recvfrom(fd, &buffer, buffer.count, 0, $0, &srcLen)
            }
        }
        guard n > 0 else { return nil }
        var ipBuf = [CChar](repeating: 0, count: Int(INET_ADDRSTRLEN))
        var addrCopy = srcAddr.sin_addr
        let ip = inet_ntop(AF_INET, &addrCopy, &ipBuf, socklen_t(INET_ADDRSTRLEN))
            .map { String(cString: $0) } ?? ""
        let port = Int(UInt16(bigEndian: srcAddr.sin_port))
        return (Data(buffer[0..<n]), HandNatEndpoint(host: ip, port: port))
        #else
        return nil
        #endif
    }
}

// MARK: - WCN1 可靠流（帧接口与 TCP 一致）

/// 单线程泵式可靠流：writeFrame 等全部字节被累计 ACK 才返回，
/// 期间照常接收/重组对端 DATA 并回 ACK，不会与对端回包死锁。
/// 发送窗口 64 包，RTO 初始 300ms、退避上限 2s；PING 保活 15s；
/// 中继模式下每 15s 重注册保活（注册 30s 过期）。
public final class HandNatStream: HandFrameTransport {
    public enum Mode: Equatable {
        case direct(peer: HandNatEndpoint)
        case relay(relay: HandNatEndpoint, from: String, to: String)
    }

    private let socket: HandUdpSocket
    private(set) var mode: Mode
    public let sessionId: UInt64
    private let punchId: Data?
    private let relayAuth: (deviceId: String, sharedSecret: String)?
    /// false 时 close() 只发 FIN 不关 fd（套接字归 HandNatAttempt 所有，
    /// 打洞失败后同一套接字还要复用给中继转发，保 NAT 映射不变）。
    private let ownsSocket: Bool

    private var readTimeoutSeconds: Double = 10
    public var writeTimeoutSeconds: Double = 15
    private var closed = false
    private(set) var receivedAnyPacket = false

    // 发送状态
    private var nextSeq: UInt32 = 0
    private var ackedByPeer: UInt32 = 0
    private var pending: [(seq: UInt32, payload: Data)] = []
    private var unacked: [UInt32: (payload: Data, lastSent: Date)] = [:]
    private var rto: TimeInterval = 0.3

    // 接收状态
    private var receiver = Wcn1Receiver()
    private var lastDataActivity = Date()
    private var lastPingSent = Date()
    private var lastRegisterSent = Date.distantPast

    init(
        socket: HandUdpSocket,
        mode: Mode,
        sessionId: UInt64,
        punchId: Data? = nil,
        relayAuth: (deviceId: String, sharedSecret: String)? = nil,
        ownsSocket: Bool = false
    ) {
        self.socket = socket
        self.mode = mode
        self.sessionId = sessionId
        self.punchId = punchId
        self.relayAuth = relayAuth
        self.ownsSocket = ownsSocket
    }

    deinit {
        if ownsSocket { socket.closeSocket() }
    }

    public func setReadTimeout(_ seconds: Double) {
        readTimeoutSeconds = seconds
    }

    // MARK: 发送

    private func sendPacket(_ packet: Wcn1Packet) {
        let raw = packet.encoded()
        switch mode {
        case .direct(let peer):
            socket.send(raw, to: peer)
        case .relay(let relay, let from, let to):
            if packet.type == .probe || packet.type == .probeAck {
                return // PROBE 只走直连候选，不经中继
            }
            if let wrapped = HandNatRelaySignal.wrapForward(from: from, to: to, raw: raw) {
                socket.send(wrapped, to: relay)
            }
        }
    }

    private func sendControl(_ type: Wcn1PacketType) {
        sendPacket(Wcn1Packet(type: type, sessionId: sessionId, seq: 0, ack: receiver.contiguous))
    }

    public func writeFrame(_ payload: Data) throws {
        guard !closed else { throw HandClientError.connectionFailed("NAT 流已关闭") }
        guard payload.count <= 4 * 1024 * 1024 else {
            throw HandClientError.frameTooLarge(payload.count)
        }
        var frame = Data()
        frame.appendBE(UInt32(payload.count))
        frame.append(payload)
        for chunk in Wcn1Packet.chunkedPayloads(frame) {
            pending.append((seq: nextSeq, payload: chunk))
            nextSeq += UInt32(chunk.count)
        }
        let target = nextSeq
        let deadline = Date().addingTimeInterval(writeTimeoutSeconds)
        while ackedByPeer < target {
            fillWindow()
            if ackedByPeer >= target { break }
            if Date() > deadline {
                throw HandClientError.timeout
            }
            pumpOnce(slice: 0.05)
            retransmitExpired()
        }
    }

    private func fillWindow() {
        while unacked.count < Wcn1Packet.windowPackets, !pending.isEmpty {
            let item = pending.removeFirst()
            unacked[item.seq] = (payload: item.payload, lastSent: Date())
            sendPacket(Wcn1Packet(
                type: .data, sessionId: sessionId, seq: item.seq,
                ack: receiver.contiguous, payload: item.payload
            ))
        }
    }

    private func retransmitExpired() {
        let now = Date()
        var retransmitted = false
        for (seq, entry) in unacked where now.timeIntervalSince(entry.lastSent) >= rto {
            unacked[seq] = (payload: entry.payload, lastSent: now)
            sendPacket(Wcn1Packet(
                type: .data, sessionId: sessionId, seq: seq,
                ack: receiver.contiguous, payload: entry.payload
            ))
            retransmitted = true
        }
        if retransmitted {
            rto = min(rto * 2, 2.0)
        }
    }

    // MARK: 接收

    public func readFrame() throws -> Data {
        guard !closed else { throw HandClientError.connectionFailed("NAT 流已关闭") }
        lastDataActivity = Date()
        while true {
            if receiver.streamBuffer.count >= 4 {
                let header = [UInt8](receiver.streamBuffer.prefix(4))
                let payloadLen = Int(header.readBE(UInt32.self, at: 0))
                guard payloadLen > 0, payloadLen <= 4 * 1024 * 1024 else {
                    throw HandClientError.frameTooLarge(payloadLen)
                }
                if receiver.streamBuffer.count >= 4 + payloadLen {
                    _ = receiver.takeBytes(4)
                    return receiver.takeBytes(payloadLen)
                }
            }
            if receiver.isEOF {
                throw HandClientError.connectionFailed("远端已关闭 NAT 流（FIN）")
            }
            if Date().timeIntervalSince(lastDataActivity) > readTimeoutSeconds {
                throw HandClientError.timeout
            }
            pumpOnce(slice: 0.05)
            retransmitExpired()
            fillWindow()
        }
    }

    /// 泵一轮：收一个数据报并处理，顺带做 PING/重注册保活。
    private func pumpOnce(slice: TimeInterval) {
        keepAliveIfNeeded()
        guard let (datagram, sender) = socket.receive(timeout: slice) else { return }
        handleDatagram(datagram, sender: sender)
    }

    private func keepAliveIfNeeded() {
        let now = Date()
        if now.timeIntervalSince(lastPingSent) >= 15 {
            lastPingSent = now
            sendControl(.ping)
        }
        if case .relay(let relay, _, _) = mode, let relayAuth,
           now.timeIntervalSince(lastRegisterSent) >= 15 {
            lastRegisterSent = now
            if let datagram = HandNatRelaySignal.jsonDatagram([
                "type": "register", "device_id": relayAuth.deviceId, "role": "app",
            ]) {
                socket.send(datagram, to: relay)
            }
        }
    }

    private func handleDatagram(_ datagram: Data, sender: HandNatEndpoint) {
        if Wcn1Packet.isWcn1(datagram) {
            if let packet = Wcn1Packet.decode(datagram) {
                handlePacket(packet, sender: sender, viaRelay: false)
            }
            return
        }
        if let forward = HandNatRelaySignal.unwrapForward(datagram) {
            if case .relay(_, _, let to) = mode, !forward.from.isEmpty, forward.from != to {
                return // 不是目标 Hand 的转发包
            }
            if let packet = Wcn1Packet.decode(forward.raw) {
                handlePacket(packet, sender: sender, viaRelay: true)
            }
            return
        }
        // 中继信令（challenge/registered/punch_*）：流阶段只处理重注册挑战。
        guard let json = HandNatRelaySignal.parseJsonDatagram(datagram),
              json["type"] as? String == "challenge",
              let nonce = json["nonce"] as? String,
              case .relay(let relay, _, _) = mode,
              let relayAuth,
              let proof = HandNatRelaySignal.registerProof(
                sharedSecret: relayAuth.sharedSecret, nonceHex: nonce, deviceId: relayAuth.deviceId
              ),
              let datagramOut = HandNatRelaySignal.jsonDatagram([
                "type": "register_auth", "device_id": relayAuth.deviceId,
                "role": "app", "proof": proof,
              ]) else {
            return
        }
        socket.send(datagramOut, to: relay)
    }

    private func handlePacket(_ packet: Wcn1Packet, sender: HandNatEndpoint, viaRelay: Bool) {
        // PROBE/PROBE_ACK 以 punch_id 为准（对端 session 可能未回显）。
        if packet.type == .probe || packet.type == .probeAck {
            guard let punchId, packet.payload == punchId else { return }
            receivedAnyPacket = true
            if packet.type == .probe {
                let ackPacket = Wcn1Packet(
                    type: .probeAck, sessionId: sessionId, seq: 0,
                    ack: receiver.contiguous, payload: punchId
                )
                socket.send(ackPacket.encoded(), to: sender)
            } else if !viaRelay {
                // 迟到的 PROBE_ACK 证明直连可达：切到直连通道。
                mode = .direct(peer: sender)
            }
            return
        }
        guard packet.sessionId == sessionId else { return }
        receivedAnyPacket = true
        if !viaRelay, case .direct(let peer) = mode, peer != sender {
            mode = .direct(peer: sender) // NAT 映射漂移时跟随对端源地址
        }
        if packet.ack > ackedByPeer {
            ackedByPeer = packet.ack
            unacked = unacked.filter { $0.key + UInt32($0.value.payload.count) > ackedByPeer }
            rto = 0.3
        }
        switch packet.type {
        case .data, .fin:
            lastDataActivity = Date()
            _ = receiver.ingest(packet)
            sendControl(.ack)
        case .ping:
            sendControl(.pong)
        case .ack, .pong, .probe, .probeAck:
            break
        }
    }

    public func close() {
        guard !closed else { return }
        closed = true
        if receivedAnyPacket {
            sendPacket(Wcn1Packet(
                type: .fin, sessionId: sessionId, seq: nextSeq, ack: receiver.contiguous
            ))
            // 等对端确认 FIN 覆盖的字节，短等即可，失败不阻塞关闭。
            let deadline = Date().addingTimeInterval(0.3)
            while ackedByPeer < nextSeq, Date() < deadline {
                pumpOnce(slice: 0.05)
            }
        }
        if ownsSocket {
            socket.closeSocket()
        }
    }
}

// MARK: - NAT 连接尝试（同一 UDP 套接字贯穿 STUN/注册/打洞/转发）

/// 一次连接尝试的 NAT 侧状态。STUN、注册、PROBE 与后续 DATA 必须共用
/// 同一本地端口，否则 NAT 映射对不上、打洞候选失效。
/// 套接字归本对象所有；HandNatStream 只借用，cancel() 才真正关闭。
public final class HandNatAttempt {
    public let ownDeviceId: String
    public let targetDeviceId: String
    private let relayConfig: HandNatRelayConfig?
    private let knownNat: HandNatInfo?
    private let hostHint: String?
    private let stunServers: [HandNatEndpoint]

    private var socket: HandUdpSocket?
    /// PROBE 与打洞直连流共用的 session；其余每条新流换新 session，
    /// 避免上一级 hello 已送达时 seq 从 0 重启被对端当重复包丢弃。
    private let sessionId: UInt64
    private var punchId: Data?
    private var registeredObserved: HandNatEndpoint?
    private var reflexive: HandNatEndpoint?
    private var didStun = false
    private var didRegister = false
    /// 每级失败如实记录，不静默（连接编排会把日志带回上层）。
    public private(set) var log: [String] = []

    public init(
        ownDeviceId: String,
        targetDeviceId: String,
        relayConfig: HandNatRelayConfig?,
        knownNat: HandNatInfo?,
        hostHint: String?,
        stunServers: [HandNatEndpoint] = HandStun.defaultServers
    ) {
        self.ownDeviceId = ownDeviceId
        self.targetDeviceId = targetDeviceId
        self.relayConfig = relayConfig
        self.knownNat = knownNat
        self.hostHint = hostHint
        self.stunServers = stunServers
        var raw: UInt64 = 0
        for byte in Data.randomBytes(8) {
            raw = (raw << 8) | UInt64(byte)
        }
        sessionId = raw == 0 ? 1 : raw
    }

    private func newSessionId() -> UInt64 {
        var raw: UInt64 = 0
        for byte in Data.randomBytes(8) {
            raw = (raw << 8) | UInt64(byte)
        }
        return raw == 0 ? 1 : raw
    }

    public func cancel() {
        socket?.closeSocket()
        socket = nil
    }

    private func ensureSocket() throws -> HandUdpSocket {
        if let socket { return socket }
        let created = try HandUdpSocket()
        socket = created
        return created
    }

    private var relayAuth: (deviceId: String, sharedSecret: String)? {
        guard let relayConfig else { return nil }
        return (deviceId: ownDeviceId, sharedSecret: relayConfig.sharedSecret)
    }

    // MARK: STUN

    private func discoverReflexive(socket: HandUdpSocket) -> HandNatEndpoint? {
        if didStun { return reflexive }
        didStun = true
        for server in stunServers.prefix(3) {
            let transactionId = Data.randomBytes(12)
            socket.send(HandStun.bindingRequest(transactionId: transactionId), to: server)
            let deadline = Date().addingTimeInterval(0.8)
            while Date() < deadline {
                guard let (datagram, _) = socket.receive(timeout: 0.2) else { continue }
                if let endpoint = HandStun.parseBindingResponse(datagram, transactionId: transactionId) {
                    reflexive = endpoint
                    log.append("STUN 反射候选 \(endpoint)")
                    return endpoint
                }
            }
            log.append("STUN \(server) 无应答，跳过")
        }
        return nil
    }

    // MARK: 中继注册（challenge HMAC）

    private func register(socket: HandUdpSocket, relay: HandNatEndpoint, sharedSecret: String) throws {
        var lastError = "中继注册无应答"
        for _ in 0..<2 {
            guard let registerDatagram = HandNatRelaySignal.jsonDatagram([
                "type": "register", "device_id": ownDeviceId, "role": "app",
            ]) else {
                throw HandClientError.connectionFailed("中继注册报文序列化失败")
            }
            socket.send(registerDatagram, to: relay)
            let deadline = Date().addingTimeInterval(3)
            var sentAuth = false
            while Date() < deadline {
                guard let (datagram, _) = socket.receive(timeout: 0.25) else { continue }
                guard let json = HandNatRelaySignal.parseJsonDatagram(datagram),
                      let type = json["type"] as? String else { continue }
                if type == "challenge", let nonce = json["nonce"] as? String {
                    guard let proof = HandNatRelaySignal.registerProof(
                        sharedSecret: sharedSecret, nonceHex: nonce, deviceId: ownDeviceId
                    ), let authDatagram = HandNatRelaySignal.jsonDatagram([
                        "type": "register_auth", "device_id": ownDeviceId,
                        "role": "app", "proof": proof,
                    ]) else {
                        throw HandClientError.connectionFailed("中继 challenge nonce 非法")
                    }
                    socket.send(authDatagram, to: relay)
                    sentAuth = true
                } else if type == "registered" {
                    if let observed = json["observed"] as? String {
                        registeredObserved = HandNatEndpoint.parse(observed)
                    }
                    didRegister = true
                    log.append("中继注册成功，observed=\(registeredObserved?.description ?? "未知")")
                    return
                } else if type == "error" || type == "rejected" {
                    lastError = "中继拒绝注册：\(json["message"] as? String ?? type)"
                    break
                }
            }
            if sentAuth {
                lastError = "中继注册鉴权后无 registered 应答（令牌可能不符）"
            }
        }
        throw HandClientError.connectionFailed(lastError)
    }

    private func ensureRegistered(socket: HandUdpSocket) throws -> HandNatRelayConfig {
        guard let relayConfig else {
            throw HandClientError.connectionFailed("未配置中继地址/令牌")
        }
        if !didRegister {
            try register(socket: socket, relay: relayConfig.endpoint, sharedSecret: relayConfig.sharedSecret)
        }
        return relayConfig
    }

    // MARK: UDP 打洞（中继信令交换候选 + PROBE/PROBE_ACK）

    public func tryPunch() throws -> HandNatStream {
        let socket = try ensureSocket()
        let config = try ensureRegistered(socket: socket)
        _ = discoverReflexive(socket: socket)

        var ownCandidates: [String] = []
        if let registeredObserved { ownCandidates.append(registeredObserved.description) }
        if let reflexive, !ownCandidates.contains(reflexive.description) {
            ownCandidates.append(reflexive.description)
        }
        let punch = Data.randomBytes(Wcn1Packet.punchIdBytes) // punch_id 16 字节 / hex32
        punchId = punch
        guard let request = HandNatRelaySignal.jsonDatagram([
            "type": "punch_request",
            "from": ownDeviceId,
            "to": targetDeviceId,
            "punch_id": punch.hexString,
            "candidates": ownCandidates,
        ]) else {
            throw HandClientError.connectionFailed("punch_request 序列化失败")
        }
        socket.send(request, to: config.endpoint)
        log.append("已发 punch_request（本端候选 \(ownCandidates.joined(separator: ","))）")

        // 等 punch_accept（Hand 候选 + 中继附的 observed）。
        var peerCandidates: [HandNatEndpoint] = []
        let acceptDeadline = Date().addingTimeInterval(5)
        while Date() < acceptDeadline, peerCandidates.isEmpty {
            guard let (datagram, sender) = socket.receive(timeout: 0.25) else { continue }
            // Hand 可能先 PROBE 到我们：回 PROBE_ACK 帮它开洞。
            if Wcn1Packet.isWcn1(datagram),
               let packet = Wcn1Packet.decode(datagram),
               packet.type == .probe, packet.payload == punch {
                let ackPacket = Wcn1Packet(
                    type: .probeAck, sessionId: sessionId, seq: 0, ack: 0, payload: punch
                ).encoded()
                socket.send(ackPacket, to: sender)
                continue
            }
            guard let json = HandNatRelaySignal.parseJsonDatagram(datagram),
                  json["type"] as? String == "punch_accept",
                  json["punch_id"] as? String == punch.hexString else {
                continue
            }
            var rawCandidates = (json["candidates"] as? [String]) ?? []
            if let observed = json["observed"] as? String {
                rawCandidates.append(observed)
            }
            var seen = Set<String>()
            for raw in rawCandidates {
                if let endpoint = HandNatEndpoint.parse(raw), seen.insert(endpoint.description).inserted {
                    peerCandidates.append(endpoint)
                }
            }
        }
        guard !peerCandidates.isEmpty else {
            throw HandClientError.connectionFailed("5s 内未收到 punch_accept（Hand 未在中继注册或未应答）")
        }
        log.append("收到 punch_accept，对端候选 \(peerCandidates.map(\.description).joined(separator: ","))")

        // 打洞窗口 5s：向每个候选发 PROBE，收到 PROBE_ACK 的候选即直连通道；
        // 收到对端 PROBE 回 PROBE_ACK。
        let probePacket = Wcn1Packet(
            type: .probe, sessionId: sessionId, seq: 0, ack: 0, payload: punch
        ).encoded()
        let probeDeadline = Date().addingTimeInterval(5)
        var nextProbe = Date.distantPast
        while Date() < probeDeadline {
            if Date() >= nextProbe {
                nextProbe = Date().addingTimeInterval(0.25)
                for candidate in peerCandidates {
                    socket.send(probePacket, to: candidate)
                }
            }
            guard let (datagram, sender) = socket.receive(timeout: 0.1) else { continue }
            guard Wcn1Packet.isWcn1(datagram),
                  let packet = Wcn1Packet.decode(datagram),
                  packet.payload == punch else {
                continue
            }
            if packet.type == .probeAck {
                log.append("打洞成功，直连候选 \(sender)")
                return HandNatStream(
                    socket: socket, mode: .direct(peer: sender),
                    sessionId: sessionId, punchId: punch, relayAuth: relayAuth
                )
            }
            if packet.type == .probe {
                let ackPacket = Wcn1Packet(
                    type: .probeAck, sessionId: sessionId, seq: 0, ack: 0, payload: punch
                ).encoded()
                socket.send(ackPacket, to: sender)
            }
        }
        throw HandClientError.connectionFailed("打洞窗口 5s 内无 PROBE_ACK（对称 NAT 或 UDP 被拦）")
    }

    // MARK: 已知候选直连（无中继信令时：局域网/已映射端口）

    public func directCandidateStreams() throws -> [HandNatStream] {
        guard let knownNat else {
            throw HandClientError.connectionFailed("无已知 NAT 候选（尚未从 hello 学到 nat 字段）")
        }
        let candidates = Array(knownNat.directCandidates(hostHint: hostHint).prefix(4))
        guard !candidates.isEmpty else {
            throw HandClientError.connectionFailed("hello nat 字段无可用直连候选")
        }
        let socket = try ensureSocket()
        log.append("尝试已知候选直连：\(candidates.map(\.description).joined(separator: ","))")
        return candidates.map { candidate in
            HandNatStream(
                socket: socket, mode: .direct(peer: candidate),
                sessionId: newSessionId(), punchId: punchId, relayAuth: relayAuth
            )
        }
    }

    // MARK: 中继转发兜底

    public func relayStream() throws -> HandNatStream {
        let socket = try ensureSocket()
        let config = try ensureRegistered(socket: socket)
        log.append("走中继转发 \(config.endpoint) → \(targetDeviceId)")
        return HandNatStream(
            socket: socket,
            mode: .relay(relay: config.endpoint, from: ownDeviceId, to: targetDeviceId),
            sessionId: newSessionId(), punchId: punchId, relayAuth: relayAuth
        )
    }
}

import Foundation
import CryptoKit
import Security
#if canImport(Darwin)
import Darwin
#endif
#if canImport(Network)
import Network
#endif

// MARK: - Hand 协议数据模型

public struct RemoteRepoCheckout: Codable, Equatable, Sendable {
    public let path: String
    public let branch: String?
    public let commit: String?

    public init(path: String, branch: String? = nil, commit: String? = nil) {
        self.path = path
        self.branch = branch
        self.commit = commit
    }
}

/** ACP Agent 的一个可选模型（Hand 从 session/new 模型状态透传）。 */
public struct AcpModelOption: Codable, Equatable, Identifiable, Sendable {
    public var id: String { modelId }
    public let modelId: String
    public let name: String
    public init(modelId: String, name: String) {
        self.modelId = modelId
        self.name = name.isEmpty ? modelId : name
    }
}

public struct RemoteAgentInfo: Codable, Equatable, Identifiable, Sendable {
    public var id: String { agentId }
    public let agentId: String
    public let displayName: String
    public let kind: String
    public let capabilities: [String]
    public let folder: String
    public let available: Bool
    public let repos: [RemoteRepoCheckout]
    /** ACP 模型清单（hello acp_models）；非 ACP/未探到为空。 */
    public let acpModels: [AcpModelOption]
    /** ACP 当前/已选模型（hello selected_model）。 */
    public let selectedModel: String?

    public init(
        agentId: String,
        displayName: String,
        kind: String = "agent",
        capabilities: [String] = ["dev"],
        folder: String = "",
        available: Bool = true,
        repos: [RemoteRepoCheckout] = [],
        acpModels: [AcpModelOption] = [],
        selectedModel: String? = nil
    ) {
        self.agentId = agentId
        self.displayName = displayName
        self.kind = kind
        self.capabilities = capabilities
        self.folder = folder
        self.available = available
        self.repos = repos
        self.acpModels = acpModels
        self.selectedModel = selectedModel
    }

    enum CodingKeys: String, CodingKey {
        case agentId, displayName, kind, capabilities, folder, available
        case repos, acpModels, selectedModel
    }

    public init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        agentId = try c.decode(String.self, forKey: .agentId)
        displayName = try c.decode(String.self, forKey: .displayName)
        kind = try c.decodeIfPresent(String.self, forKey: .kind) ?? "agent"
        capabilities = try c.decodeIfPresent([String].self, forKey: .capabilities) ?? []
        folder = try c.decodeIfPresent(String.self, forKey: .folder) ?? ""
        available = try c.decodeIfPresent(Bool.self, forKey: .available) ?? true
        repos = try c.decodeIfPresent([RemoteRepoCheckout].self, forKey: .repos) ?? []
        acpModels = try c.decodeIfPresent([AcpModelOption].self, forKey: .acpModels) ?? []
        selectedModel = try c.decodeIfPresent(String.self, forKey: .selectedModel)
    }

    /** hello 条目解析 ACP 模型清单：acp_models 富清单优先，models 兜底。 */
    public static func parseAcpModels(_ ag: [String: Any]) -> [AcpModelOption] {
        var out: [AcpModelOption] = []
        if let rich = ag["acp_models"] as? [[String: Any]] {
            for item in rich {
                let mid = (item["modelId"] as? String ?? "")
                    .trimmingCharacters(in: .whitespaces)
                if mid.isEmpty || out.contains(where: { $0.modelId == mid }) { continue }
                out.append(AcpModelOption(
                    modelId: mid,
                    name: (item["name"] as? String ?? mid)
                        .trimmingCharacters(in: .whitespaces)))
            }
        }
        if out.isEmpty, let ids = ag["models"] as? [String] {
            for raw in ids {
                let mid = raw.trimmingCharacters(in: .whitespaces)
                if !mid.isEmpty && !out.contains(where: { $0.modelId == mid }) {
                    out.append(AcpModelOption(modelId: mid, name: mid))
                }
            }
        }
        return out
    }

    /** 解析 Hand 结果 args 的 acp_models_json；坏数据回空，不编造。 */
    public static func parseAcpModelsJson(_ json: String?) -> [AcpModelOption] {
        guard let json, !json.isEmpty,
              let data = json.data(using: .utf8),
              let arr = try? JSONSerialization.jsonObject(with: data) as? [[String: Any]]
        else { return [] }
        var out: [AcpModelOption] = []
        for item in arr {
            let mid = (item["modelId"] as? String ?? "")
                .trimmingCharacters(in: .whitespaces)
            if mid.isEmpty || out.contains(where: { $0.modelId == mid }) { continue }
            out.append(AcpModelOption(
                modelId: mid,
                name: (item["name"] as? String ?? mid)
                    .trimmingCharacters(in: .whitespaces)))
        }
        return out
    }
}

public struct RemoteHello: Equatable, Sendable {
    public let deviceId: String
    public let displayName: String
    public let publicKey: Data
    public let agents: [RemoteAgentInfo]
    public let clientStatus: String
    public let handVersion: String
    /// hello 回包自报的 NAT 信息（旧 Hand 无此字段时为 nil）。
    public let nat: HandNatInfo?

    public var fingerprintSha256: String {
        SHA256.hash(data: publicKey).map { String(format: "%02x", $0) }.joined()
    }

    public init(
        deviceId: String,
        displayName: String,
        publicKey: Data,
        agents: [RemoteAgentInfo] = [],
        clientStatus: String = "",
        handVersion: String = "",
        nat: HandNatInfo? = nil
    ) {
        self.deviceId = deviceId
        self.displayName = displayName
        self.publicKey = publicKey
        self.agents = agents
        self.clientStatus = clientStatus
        self.handVersion = handVersion
        self.nat = nat
    }
}

public struct RemoteFileEntry: Codable, Equatable, Identifiable, Sendable {
    public var id: String { name }
    public let name: String
    public let isDir: Bool

    enum CodingKeys: String, CodingKey {
        case name
        case isDir = "is_dir"
    }

    public init(name: String, isDir: Bool) {
        self.name = name
        self.isDir = isDir
    }
}

public enum PairConfirmResult: Equatable, Sendable {
    case approved
    case codeExpired(reason: String)
    case codeConsumed(reason: String)
    case codeWrong(reason: String)
    case clientLocked(reason: String)
    case revoked(reason: String)
    case rejected(code: String, reason: String)
    case failed(reason: String)
}

public struct DiscoveredPeer: Equatable, Identifiable, Sendable {
    public var id: String { deviceId }
    public let deviceId: String
    public let displayName: String
    public let host: String
    public let port: Int
    public let fingerprintSha256: String
    public let agents: [RemoteAgentInfo]
    public let clientStatus: String

    public init(
        deviceId: String,
        displayName: String,
        host: String,
        port: Int,
        fingerprintSha256: String,
        agents: [RemoteAgentInfo] = [],
        clientStatus: String = ""
    ) {
        self.deviceId = deviceId
        self.displayName = displayName
        self.host = host
        self.port = port
        self.fingerprintSha256 = fingerprintSha256
        self.agents = agents
        self.clientStatus = clientStatus
    }
}

/// Hand 零摩擦配对负载（二维码 / 配对链接 / JSON）。
/// 契约（与 server/hand_server.py、Android HandPairingPayload 同版）：
/// `wherevercode://pair-hand?h=<host>&p=<port>&fp=<sha256_hex>&c=<6_digits>&n=<name>&d=<device_id>&ph=<public_host>`
public struct HandPairingPayload: Equatable, Sendable {
    public let host: String
    public let port: Int
    public let fingerprintSha256: String
    public let code: String
    public let displayName: String
    public let deviceId: String
    public let publicHost: String

    public init(
        host: String,
        port: Int = 18743,
        fingerprintSha256: String,
        code: String,
        displayName: String = "",
        deviceId: String = "",
        publicHost: String = ""
    ) {
        self.host = host
        self.port = port
        self.fingerprintSha256 = fingerprintSha256.lowercased()
        self.code = code
        self.displayName = displayName
        self.deviceId = deviceId
        self.publicHost = publicHost
    }

    public static func isValidFingerprint(_ fp: String) -> Bool {
        let s = fp.trimmingCharacters(in: .whitespacesAndNewlines)
        guard s.count == 64 else { return false }
        return s.allSatisfy { ch in
            ("0"..."9").contains(ch) || ("a"..."f").contains(ch) || ("A"..."F").contains(ch)
        }
    }

    public static func parse(_ raw: String) -> HandPairingPayload? {
        let trimmed = raw.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty else { return nil }
        if trimmed.hasPrefix("{") {
            guard let data = trimmed.data(using: .utf8),
                  let obj = try? JSONSerialization.jsonObject(with: data) as? [String: Any] else {
                return nil
            }
            if let t = obj["type"] as? String, !t.isEmpty, t != "wherevercode_hand_pair" {
                return nil
            }
            let host = (obj["host"] as? String ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
            let port = (obj["port"] as? Int) ?? 18743
            let fp = ((obj["fingerprint"] as? String) ?? (obj["fp"] as? String) ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
            let code = ((obj["code"] as? String) ?? (obj["c"] as? String) ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
            let name = ((obj["name"] as? String) ?? (obj["display_name"] as? String) ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
            let deviceId = ((obj["device_id"] as? String) ?? (obj["d"] as? String) ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
            let publicHost = ((obj["public_host"] as? String) ?? (obj["ph"] as? String) ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
            return validated(host: host, port: port, fp: fp, code: code, name: name, deviceId: deviceId, publicHost: publicHost)
        }

        guard let comps = URLComponents(string: trimmed),
              comps.scheme?.lowercased() == "wherevercode",
              comps.host?.lowercased() == "pair-hand",
              let items = comps.queryItems else {
            return nil
        }
        var params: [String: String] = [:]
        for item in items {
            if let v = item.value {
                params[item.name] = v
            }
        }
        let host = (params["h"] ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
        let port: Int
        if let pRaw = params["p"]?.trimmingCharacters(in: .whitespacesAndNewlines), !pRaw.isEmpty {
            guard let parsedPort = Int(pRaw) else { return nil }
            port = parsedPort
        } else {
            port = 18743
        }
        let fp = (params["fp"] ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
        let code = (params["c"] ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
        let name = (params["n"] ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
        let deviceId = (params["d"] ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
        let publicHost = (params["ph"] ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
        return validated(host: host, port: port, fp: fp, code: code, name: name, deviceId: deviceId, publicHost: publicHost)
    }

    private static func validated(
        host: String,
        port: Int,
        fp: String,
        code: String,
        name: String,
        deviceId: String,
        publicHost: String
    ) -> HandPairingPayload? {
        guard !host.isEmpty, host.rangeOfCharacter(from: .whitespacesAndNewlines) == nil else { return nil }
        guard (1...65535).contains(port) else { return nil }
        guard isValidFingerprint(fp) else { return nil }
        guard code.count == 6, code.allSatisfy({ $0.isNumber }) else { return nil }
        guard name.lowercased() != "agy" else { return nil }
        let cleanPub = (publicHost.isEmpty || publicHost == host || publicHost.rangeOfCharacter(from: .whitespacesAndNewlines) != nil) ? "" : publicHost
        return HandPairingPayload(
            host: host,
            port: port,
            fingerprintSha256: fp.lowercased(),
            code: code,
            displayName: name,
            deviceId: deviceId,
            publicHost: cleanPub
        )
    }
}

/// Hand 局域网 UDP 发现（UDP 48766，探针 `WHEREVERCODE-HAND-DISCOVER/1`）。
public struct HandDiscovery: Sendable {
    public static let discoveryPort: UInt16 = 48766
    public static let probe = "WHEREVERCODE-HAND-DISCOVER/1"

    public init() {}

    public static func parseResponse(_ data: Data, fallbackHost: String? = nil) -> DiscoveredPeer? {
        guard let obj = try? JSONSerialization.jsonObject(with: data) as? [String: Any],
              obj["type"] as? String == "wherevercode-hand",
              obj["version"] as? Int == 1,
              let deviceId = (obj["device_id"] as? String)?.trimmingCharacters(in: .whitespacesAndNewlines),
              !deviceId.isEmpty else {
            return nil
        }
        let rawName = (obj["display_name"] as? String)?.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
        let displayName = rawName.isEmpty ? deviceId : rawName
        let rawHost = (obj["host"] as? String)?.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
        let host = rawHost.isEmpty ? (fallbackHost?.trimmingCharacters(in: .whitespacesAndNewlines) ?? "") : rawHost
        guard !host.isEmpty else { return nil }
        let port = (obj["port"] as? Int) ?? 18743
        guard (1...65535).contains(port) else { return nil }
        let fp = (obj["fingerprint"] as? String)?.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
        guard HandPairingPayload.isValidFingerprint(fp) else { return nil }
        return DiscoveredPeer(
            deviceId: deviceId,
            displayName: displayName,
            host: host,
            port: port,
            fingerprintSha256: fp.lowercased(),
            agents: [],
            clientStatus: ""
        )
    }

    public static func broadcastHosts() -> [String] {
        var hosts: [String] = []
        #if canImport(Darwin)
        var ifaddr: UnsafeMutablePointer<ifaddrs>?
        if getifaddrs(&ifaddr) == 0, let first = ifaddr {
            defer { freeifaddrs(first) }
            var ptr: UnsafeMutablePointer<ifaddrs>? = first
            while let current = ptr {
                let flags = Int32(current.pointee.ifa_flags)
                let isUp = (flags & IFF_UP) != 0
                let isLoopback = (flags & IFF_LOOPBACK) != 0
                let hasBroadcast = (flags & IFF_BROADCAST) != 0
                guard isUp && !isLoopback && hasBroadcast,
                      let addr = current.pointee.ifa_addr,
                      addr.pointee.sa_family == UInt8(AF_INET) else {
                    ptr = current.pointee.ifa_next
                    continue
                }
                var broadcastAddr: in_addr?
                if let bcast = current.pointee.ifa_dstaddr,
                   bcast.pointee.sa_family == UInt8(AF_INET) {
                    broadcastAddr = bcast.withMemoryRebound(to: sockaddr_in.self, capacity: 1) { $0.pointee.sin_addr }
                } else if let mask = current.pointee.ifa_netmask,
                          mask.pointee.sa_family == UInt8(AF_INET),
                          let local = current.pointee.ifa_addr,
                          local.pointee.sa_family == UInt8(AF_INET) {
                    let localAddr = local.withMemoryRebound(to: sockaddr_in.self, capacity: 1) { $0.pointee.sin_addr }
                    let maskAddr = mask.withMemoryRebound(to: sockaddr_in.self, capacity: 1) { $0.pointee.sin_addr }
                    broadcastAddr = Self.subnetBroadcast(local: localAddr, mask: maskAddr)
                }
                if var broadcast = broadcastAddr {
                    var buf = [CChar](repeating: 0, count: Int(INET_ADDRSTRLEN))
                    if inet_ntop(AF_INET, &broadcast, &buf, socklen_t(INET_ADDRSTRLEN)) != nil {
                        let ip = String(cString: buf)
                        if !ip.isEmpty && !hosts.contains(ip) {
                            hosts.append(ip)
                        }
                    }
                }
                ptr = current.pointee.ifa_next
            }
        }
        #endif
        if !hosts.contains("255.255.255.255") {
            hosts.append("255.255.255.255")
        }
        return hosts
    }

    internal static func subnetBroadcast(local: in_addr, mask: in_addr) -> in_addr {
        var localBytes = [UInt8](repeating: 0, count: 4)
        var maskBytes = [UInt8](repeating: 0, count: 4)
        withUnsafeBytes(of: local.s_addr) { localBuffer in
            localBytes = Array(localBuffer.prefix(4))
        }
        withUnsafeBytes(of: mask.s_addr) { maskBuffer in
            maskBytes = Array(maskBuffer.prefix(4))
        }
        let broadcastBytes = (0..<4).map { localBytes[$0] | (~maskBytes[$0] & 0xff) }
        let dotted = broadcastBytes.map(String.init).joined(separator: ".")
        return in_addr(s_addr: inet_addr(dotted))
    }

    public func discover(
        timeout: TimeInterval = 2.0,
        hosts: [String]? = nil,
        port: UInt16 = Self.discoveryPort
    ) async -> [DiscoveredPeer] {
        let targetHosts = hosts ?? Self.broadcastHosts()
        return await Task.detached(priority: .userInitiated) {
            Self.discoverSync(timeout: timeout, hosts: targetHosts, port: port)
        }.value
    }

    static func discoverSync(timeout: TimeInterval, hosts: [String], port: UInt16) -> [DiscoveredPeer] {
        #if canImport(Darwin)
        let fd = socket(AF_INET, SOCK_DGRAM, IPPROTO_UDP)
        guard fd >= 0 else { return [] }
        defer { close(fd) }
        var broadcast: Int32 = 1
        setsockopt(fd, SOL_SOCKET, SO_BROADCAST, &broadcast, socklen_t(MemoryLayout<Int32>.size))
        var reuseAddr: Int32 = 1
        setsockopt(fd, SOL_SOCKET, SO_REUSEADDR, &reuseAddr, socklen_t(MemoryLayout<Int32>.size))
        var tv = timeval(tv_sec: 0, tv_usec: 200_000)
        setsockopt(fd, SOL_SOCKET, SO_RCVTIMEO, &tv, socklen_t(MemoryLayout<timeval>.size))

        var bindAddr = sockaddr_in()
        bindAddr.sin_len = UInt8(MemoryLayout<sockaddr_in>.size)
        bindAddr.sin_family = sa_family_t(AF_INET)
        bindAddr.sin_port = 0
        bindAddr.sin_addr = in_addr(s_addr: INADDR_ANY)
        withUnsafePointer(to: &bindAddr) { ptr in
            _ = ptr.withMemoryRebound(to: sockaddr.self, capacity: 1) {
                bind(fd, $0, socklen_t(MemoryLayout<sockaddr_in>.size))
            }
        }

        let probeData = Data(Self.probe.utf8)
        for host in hosts {
            var addr = sockaddr_in()
            addr.sin_len = UInt8(MemoryLayout<sockaddr_in>.size)
            addr.sin_family = sa_family_t(AF_INET)
            addr.sin_port = port.bigEndian
            addr.sin_addr = in_addr(s_addr: inet_addr(host))
            probeData.withUnsafeBytes { buf in
                withUnsafePointer(to: &addr) { ptr in
                    _ = ptr.withMemoryRebound(to: sockaddr.self, capacity: 1) {
                        sendto(fd, buf.baseAddress, probeData.count, 0, $0, socklen_t(MemoryLayout<sockaddr_in>.size))
                    }
                }
            }
        }

        var found: [DiscoveredPeer] = []
        let deadline = Date().addingTimeInterval(timeout)
        var buffer = [UInt8](repeating: 0, count: 4096)
        while Date() < deadline {
            var srcAddr = sockaddr_in()
            var srcLen = socklen_t(MemoryLayout<sockaddr_in>.size)
            let n = withUnsafeMutablePointer(to: &srcAddr) { ptr in
                ptr.withMemoryRebound(to: sockaddr.self, capacity: 1) {
                    recvfrom(fd, &buffer, buffer.count, 0, $0, &srcLen)
                }
            }
            if n <= 0 {
                continue
            }
            var ipBuf = [CChar](repeating: 0, count: Int(INET_ADDRSTRLEN))
            var addrCopy = srcAddr.sin_addr
            let senderIp = inet_ntop(AF_INET, &addrCopy, &ipBuf, socklen_t(INET_ADDRSTRLEN)).map { String(cString: $0) }
            if let peer = parseResponse(Data(buffer[0..<n]), fallbackHost: senderIp),
               !found.contains(where: { $0.deviceId == peer.deviceId }) {
                found.append(peer)
            }
        }
        return found
        #else
        return []
        #endif
    }
}

public enum HandClientError: LocalizedError, Equatable {
    case connectionFailed(String)
    case timeout
    case frameTooLarge(Int)
    case invalidHandshake(String)
    case invalidSealedBlob
    case cryptoError(String)
    case serverRejected(code: String, message: String)
    case credentialError(String)

    public var errorDescription: String? {
        switch self {
        case .connectionFailed(let msg): return "连接失败：\(msg)"
        case .timeout: return "网络连接或响应超时"
        case .frameTooLarge(let sz): return "网络帧超过 4MB 上限（\(sz) 字节）"
        case .invalidHandshake(let msg): return "Hand 握手失败：\(msg)"
        case .invalidSealedBlob: return "密封信封格式损坏或验签失败"
        case .cryptoError(let msg): return "密码学协商失败：\(msg)"
        case .serverRejected(let code, let msg): return "远端拒绝（\(code)）：\(msg)"
        case .credentialError(let msg): return "任务凭证错误：\(msg)"
        }
    }
}

// MARK: - Hand 客户端密码学与任务凭证 (DeviceKeys)

public struct HandCrypto {
    public static let hkdfInfo = "wherevercode-cross-device/v1"
    public static let signingInfo = "wherevercode-credential-signing/v1"

    /// X25519 + HKDF-SHA256 会话密钥协商
    public static func deriveSessionKey(
        ownPrivate: Curve25519.KeyAgreement.PrivateKey,
        peerPublic: Curve25519.KeyAgreement.PublicKey
    ) throws -> SymmetricKey {
        let sharedSecret = try ownPrivate.sharedSecretFromKeyAgreement(with: peerPublic)
        let ownPubBytes = ownPrivate.publicKey.rawRepresentation
        let peerPubBytes = peerPublic.rawRepresentation

        // 双方按字节序排序拼接作为 salt
        let (first, second): (Data, Data)
        if ownPubBytes.lexicographicallyPrecedes(peerPubBytes) {
            first = ownPubBytes
            second = peerPubBytes
        } else {
            first = peerPubBytes
            second = ownPubBytes
        }
        let salt = Data(SHA256.hash(data: first + second))
        return sharedSecret.hkdfDerivedSymmetricKey(
            using: SHA256.self,
            salt: salt,
            sharedInfo: Data(hkdfInfo.utf8),
            outputByteCount: 32
        )
    }

    /// 由会话密钥派生凭据签名密钥
    public static func deriveSigningKey(sessionKey: SymmetricKey) -> SymmetricKey {
        let signSalt = Data(SHA256.hash(data: Data(signingInfo.utf8)))
        return HKDF<SHA256>.deriveKey(
            inputKeyMaterial: sessionKey,
            salt: signSalt,
            info: Data(signingInfo.utf8),
            outputByteCount: 32
        )
    }

    /// AES-256-GCM 密封：12 字节 nonce 在前，密文，16 字节 tag 在后
    public static func seal(sessionKey: SymmetricKey, plaintext: Data) throws -> Data {
        let nonce = AES.GCM.Nonce()
        let sealedBox = try AES.GCM.seal(plaintext, using: sessionKey, nonce: nonce)
        guard let combined = sealedBox.combined else {
            throw HandClientError.cryptoError("AES-GCM sealed box export failed")
        }
        return combined
    }

    /// AES-256-GCM 解密封
    public static func open(sessionKey: SymmetricKey, sealedData: Data) throws -> Data {
        guard sealedData.count >= 12 + 16 else {
            throw HandClientError.invalidSealedBlob
        }
        let sealedBox = try AES.GCM.SealedBox(combined: sealedData)
        return try AES.GCM.open(sealedBox, using: sessionKey)
    }

    /// corrected v2 连接密钥 info（docs/native-hand/SPEC.md 更正定版）。
    public static let connectionInfo = "wherevercode-hand-connection/v2"

    /// 每连接 32B CSPRNG challenge（不缓存复用），hello 以
    /// challenge_b64 声明，绑定进 transcript。
    public static func randomChallenge() -> Data {
        SymmetricKey(size: .bits256).withUnsafeBytes { Data($0) }
    }

    /// 连接密钥：HKDF(ikm=会话密钥, salt=SHA256(session_id|transcript),
    /// info=wherevercode-hand-connection/v2)。session_id 与 transcript
    /// 必须参与派生，同设备重连必换密钥，旧连接帧在新连接下必然失败。
    public static func deriveConnectionKey(sessionKey: SymmetricKey, sessionId: Data, transcript: Data) -> SymmetricKey {
        let salt = Data(SHA256.hash(data: sessionId + transcript))
        return HKDF<SHA256>.deriveKey(
            inputKeyMaterial: sessionKey, salt: salt,
            info: Data(connectionInfo.utf8), outputByteCount: 32
        )
    }

    /// 方向密钥：HKDF(ikm=连接密钥,
    /// info=wherevercode-hand-connection/v2/c2h|h2c, salt=SHA256(info))。
    public static func deriveDirectionKey(connectionKey: SymmetricKey, direction: String) -> SymmetricKey {
        let info = connectionInfo + "/" + direction
        let salt = Data(SHA256.hash(data: Data(info.utf8)))
        return HKDF<SHA256>.deriveKey(inputKeyMaterial: connectionKey, salt: salt, info: Data(info.utf8), outputByteCount: 32)
    }

    /// corrected v2 密封帧：9B 明文帧头 [version=2][seq 8B 大端] +
    /// 12B 随机 nonce + 密文 + 16B tag；AAD 绑定
    /// session|sender|direction|"2"|seq（device 一律发送方）。
    public static func sealV2(
        connectionKey: SymmetricKey, plaintext: Data,
        sessionId: Data, senderDeviceId: String, direction: String, seq: UInt64
    ) throws -> Data {
        try sealV2(
            connectionKey: connectionKey, plaintext: plaintext,
            sessionId: sessionId, senderDeviceId: senderDeviceId,
            direction: direction, seq: seq, nonceData: nil
        )
    }

    /// nonceData 仅供 golden 向量单测固定 nonce；生产路径恒为 nil 随机。
    static func sealV2(
        connectionKey: SymmetricKey, plaintext: Data,
        sessionId: Data, senderDeviceId: String, direction: String, seq: UInt64,
        nonceData: Data?
    ) throws -> Data {
        guard seq <= UInt64(Int.max) else {
            throw HandClientError.cryptoError("sealV2 seq out of range")
        }
        let nonce = try nonceData.map { try AES.GCM.Nonce(data: $0) } ?? AES.GCM.Nonce()
        let aad = buildAad(sessionId: sessionId, deviceId: senderDeviceId, direction: direction, version: 2, seq: Int(seq))
        let box = try AES.GCM.seal(
            plaintext,
            using: deriveDirectionKey(connectionKey: connectionKey, direction: direction),
            nonce: nonce, authenticating: aad
        )
        guard let combined = box.combined else { throw HandClientError.cryptoError("sealV2 export failed") }
        var frame = Data([2])
        frame.append(contentsOf: withUnsafeBytes(of: seq.bigEndian) { Array($0) })
        frame.append(combined)
        return frame
    }

    /// corrected v2 解封：帧头 version 必须为 2、seq 必须等于期望值，
    /// 任一不符拒绝且不回退 v1；AAD 以发送方 device 复算。
    public static func openV2(
        connectionKey: SymmetricKey, sealedData: Data,
        sessionId: Data, senderDeviceId: String, direction: String, expectedSeq: UInt64
    ) throws -> Data {
        guard expectedSeq <= UInt64(Int.max),
              sealedData.count >= 9 + 12 + 16, sealedData[sealedData.startIndex] == 2 else {
            throw HandClientError.invalidSealedBlob
        }
        let headerSeq = sealedData.dropFirst().prefix(8).reduce(UInt64(0)) { ($0 << 8) | UInt64($1) }
        guard headerSeq == expectedSeq else {
            throw HandClientError.invalidSealedBlob
        }
        let aad = buildAad(sessionId: sessionId, deviceId: senderDeviceId, direction: direction, version: 2, seq: Int(expectedSeq))
        let box = try AES.GCM.SealedBox(combined: sealedData.dropFirst(9))
        return try AES.GCM.open(
            box,
            using: deriveDirectionKey(connectionKey: connectionKey, direction: direction),
            authenticating: aad
        )
    }

    /// 长度前缀编码（2 字节大端 + 内容），与服务端 build_aad/build_transcript 同款。
    public static func lengthPrefixed(_ parts: [Data]) -> Data {
        var out = Data()
        for part in parts {
            out.append(UInt8((part.count >> 8) & 0xff))
            out.append(UInt8(part.count & 0xff))
            out.append(part)
        }
        return out
    }

    /// v2 AAD：session|device|direction|version|seq 长度前缀（服务端 build_aad）。
    public static func buildAad(sessionId: Data, deviceId: String, direction: String, version: Int, seq: Int) -> Data {
        lengthPrefixed([
            sessionId,
            Data(deviceId.utf8),
            Data(direction.utf8),
            Data(String(version).utf8),
            Data(String(seq).utf8),
        ])
    }

    /// 握手 transcript（corrected v2）：LP(hand_id)|LP(client_id)|
    /// LP(SHA256(hand_pub))|LP(SHA256(client_pub))|LP(session_id 16B)|
    /// LP("1")|LP("hand")|LP(challenge 32B)。session/challenge 不得为空。
    public static func buildTranscript(
        deviceA: String, deviceB: String,
        publicKeyA: Data, publicKeyB: Data,
        sessionId: Data, version: Int, role: String, challenge: Data
    ) -> Data {
        lengthPrefixed([
            Data(deviceA.utf8),
            Data(deviceB.utf8),
            Data(SHA256.hash(data: publicKeyA)),
            Data(SHA256.hash(data: publicKeyB)),
            sessionId,
            Data(String(version).utf8),
            Data(role.utf8),
            challenge,
        ])
    }

    public static func transcriptHashHex(
        deviceA: String, deviceB: String,
        publicKeyA: Data, publicKeyB: Data,
        sessionId: Data, version: Int = 1, role: String = "hand", challenge: Data
    ) -> String {
        let transcript = buildTranscript(
            deviceA: deviceA, deviceB: deviceB,
            publicKeyA: publicKeyA, publicKeyB: publicKeyB,
            sessionId: sessionId, version: version, role: role, challenge: challenge
        )
        return SHA256.hash(data: transcript).map { String(format: "%02x", $0) }.joined()
    }

    /// 校验服务端 hello 的 transcript_hash 与本地复算一致（大小写不敏感）。
    public static func verifyTranscriptHash(
        _ expectedHex: String,
        deviceA: String, deviceB: String,
        publicKeyA: Data, publicKeyB: Data,
        sessionId: Data, version: Int = 1, role: String = "hand", challenge: Data
    ) -> Bool {
        let actual = transcriptHashHex(
            deviceA: deviceA, deviceB: deviceB,
            publicKeyA: publicKeyA, publicKeyB: publicKeyB,
            sessionId: sessionId, version: version, role: role, challenge: challenge
        )
        return actual == expectedHex.lowercased()
    }

    /// 签发 v2 规范任务凭据 (HMAC-SHA256 + Base64URL)
    public static func issueV2Credential(
        userId: String = "",
        taskId: String,
        attempt: String = "1",
        sourceDeviceId: String,
        targetDeviceId: String,
        agentId: String,
        folder: String,
        signingKey: SymmetricKey,
        ttlSeconds: Int64 = 900,
        epoch: Int64 = 1,
        goalVersion: Int64 = 1,
        nowEpochSeconds: Int64 = Int64(Date().timeIntervalSince1970)
    ) -> String {
        let jti = UUID().uuidString
        let iat = nowEpochSeconds
        let exp = nowEpochSeconds + ttlSeconds

        let canonicalFields: [String] = [
            userId,
            taskId,
            attempt,
            sourceDeviceId,
            targetDeviceId,
            agentId,
            folder,
            String(iat),
            String(exp),
            jti,
            agentId,
            folder,
            String(epoch),
            String(goalVersion)
        ]
        let canonicalPayload = canonicalFields.joined(separator: "|")
        let canonicalData = Data(canonicalPayload.utf8)

        let signingKeyData = signingKey.withUnsafeBytes { Data($0) }
        let macKey = SymmetricKey(data: SHA256.hash(data: signingKeyData))
        let sig = HMAC<SHA256>.authenticationCode(for: canonicalData, using: macKey)
        let sigB64 = Data(sig).base64EncodedString()

        let obj: [String: Any] = [
            "v": 2,
            "user_id": userId,
            "task_id": taskId,
            "attempt": attempt,
            "source_device_id": sourceDeviceId,
            "target_device_id": targetDeviceId,
            "agent_id": agentId,
            "folder": folder,
            "iat": iat,
            "exp": exp,
            "jti": jti,
            "scope": [
                "agent_id": agentId,
                "folder": folder
            ],
            "epoch": epoch,
            "goal_version": goalVersion,
            "sig_b64": sigB64
        ]
        guard let jsonData = try? JSONSerialization.data(withJSONObject: obj, options: []) else {
            return ""
        }
        var b64url = jsonData.base64EncodedString()
            .replacingOccurrences(of: "+", with: "-")
            .replacingOccurrences(of: "/", with: "_")
        while b64url.hasSuffix("=") {
            b64url.removeLast()
        }
        return b64url
    }
}

// MARK: - 本机设备身份管理（Keychain 隔离安全存储）

public struct HandIdentityManager: Sendable {
    private static let service = "wherevercode.agent"
    private static let privateKeyAccount = "device.identity.private_key"
    private static let deviceIdAccount = "device.identity.device_id"

    // 内存兜底（防止单测或命令行无 GUI Keychain 交互权限时报错）
    private static let lock = NSLock()
    private static var memoryIdentity: (deviceId: String, privateKey: Curve25519.KeyAgreement.PrivateKey)?
    private static var memoryPeerKeys: [String: Data] = [:]

    public static func getOrCreateDeviceIdentity() throws -> (deviceId: String, privateKey: Curve25519.KeyAgreement.PrivateKey) {
        lock.lock()
        defer { lock.unlock() }

        if let mem = memoryIdentity {
            return mem
        }

        let keyStore = KeychainStore(service: service, account: privateKeyAccount)
        let idStore = KeychainStore(service: service, account: deviceIdAccount)

        if let privB64 = try? keyStore.loadToken(),
           let privData = Data(base64Encoded: privB64),
           let priv = try? Curve25519.KeyAgreement.PrivateKey(rawRepresentation: privData),
           let devId = try? idStore.loadToken() {
            memoryIdentity = (devId, priv)
            return (devId, priv)
        }

        // 新建并尝试写入 Keychain (WhenUnlockedThisDeviceOnly)
        let newPriv = Curve25519.KeyAgreement.PrivateKey()
        let newId = "iphone-" + UUID().uuidString.prefix(8).lowercased()

        let privB64 = newPriv.rawRepresentation.base64EncodedString()
        do {
            try keyStore.saveToken(privB64)
            try idStore.saveToken(newId)
        } catch {
            // Keychain 不可用时（如 headless SSH 单测环境），走安全内存实例
        }

        memoryIdentity = (newId, newPriv)
        return (newId, newPriv)
    }

    public static func savePeerPublicKey(deviceId: String, publicKey: Data) throws {
        lock.lock()
        defer { lock.unlock() }
        memoryPeerKeys[deviceId] = publicKey
        let store = KeychainStore(service: service, account: "device:\(deviceId):public_key")
        try? store.saveToken(publicKey.base64EncodedString())
    }

    public static func getPeerPublicKey(deviceId: String) -> Data? {
        lock.lock()
        defer { lock.unlock() }
        if let mem = memoryPeerKeys[deviceId] {
            return mem
        }
        let store = KeychainStore(service: service, account: "device:\(deviceId):public_key")
        guard let b64 = try? store.loadToken() else { return nil }
        return Data(base64Encoded: b64)
    }

    public static func deleteDeviceCredentials(deviceId: String) {
        lock.lock()
        defer { lock.unlock() }
        memoryPeerKeys.removeValue(forKey: deviceId)
        let store = KeychainStore(service: service, account: "device:\(deviceId):public_key")
        try? store.deleteToken()
    }
}

// MARK: - POSIX TCP Socket 帧传输引擎

public final class PosixTcpSocket: HandFrameTransport {
    private var fd: Int32 = -1

    public init() {}

    deinit {
        close()
    }

    public func connect(host: String, port: Int, timeoutSeconds: Double = 5.0) throws {
        #if canImport(Darwin)
        let socketFd = Darwin.socket(AF_INET, SOCK_STREAM, 0)
        guard socketFd >= 0 else {
            throw HandClientError.connectionFailed("无法创建 socket: errno \(errno)")
        }
        self.fd = socketFd

        var tv = timeval(tv_sec: __darwin_time_t(timeoutSeconds), tv_usec: 0)
        setsockopt(socketFd, SOL_SOCKET, SO_RCVTIMEO, &tv, socklen_t(MemoryLayout<timeval>.size))
        setsockopt(socketFd, SOL_SOCKET, SO_SNDTIMEO, &tv, socklen_t(MemoryLayout<timeval>.size))

        var hints = addrinfo()
        hints.ai_family = AF_INET
        hints.ai_socktype = SOCK_STREAM

        var res: UnsafeMutablePointer<addrinfo>?
        let portStr = String(port)
        let gaiErr = getaddrinfo(host, portStr, &hints, &res)
        guard gaiErr == 0, let addrList = res else {
            Darwin.close(socketFd)
            self.fd = -1
            throw HandClientError.connectionFailed("域名或地址解析失败：\(host)")
        }
        defer { freeaddrinfo(addrList) }

        let connRes = Darwin.connect(socketFd, addrList.pointee.ai_addr, addrList.pointee.ai_addrlen)
        guard connRes == 0 else {
            let err = errno
            Darwin.close(socketFd)
            self.fd = -1
            throw HandClientError.connectionFailed("连接 \(host):\(port) 失败：errno \(err)")
        }
        #else
        throw HandClientError.connectionFailed("当前平台不支持 Darwin 套接字")
        #endif
    }

    public func writeFrame(_ payload: Data) throws {
        #if canImport(Darwin)
        guard fd >= 0 else { throw HandClientError.connectionFailed("Socket 未连接") }
        guard payload.count <= 4 * 1024 * 1024 else {
            throw HandClientError.frameTooLarge(payload.count)
        }
        var lengthBig = UInt32(payload.count).bigEndian
        var frame = Data(bytes: &lengthBig, count: 4)
        frame.append(payload)

        var totalSent = 0
        try frame.withUnsafeBytes { rawBuf in
            guard let ptr = rawBuf.baseAddress?.assumingMemoryBound(to: UInt8.self) else { return }
            while totalSent < frame.count {
                let sent = Darwin.send(fd, ptr + totalSent, frame.count - totalSent, 0)
                guard sent > 0 else {
                    throw HandClientError.connectionFailed("写入数据失败：errno \(errno)")
                }
                totalSent += sent
            }
        }
        #endif
    }

    public func readFrame() throws -> Data {
        #if canImport(Darwin)
        guard fd >= 0 else { throw HandClientError.connectionFailed("Socket 未连接") }
        var header = Data(count: 4)
        var totalHeader = 0
        try header.withUnsafeMutableBytes { rawBuf in
            guard let ptr = rawBuf.baseAddress?.assumingMemoryBound(to: UInt8.self) else { return }
            while totalHeader < 4 {
                let n = Darwin.recv(fd, ptr + totalHeader, 4 - totalHeader, 0)
                if n == 0 { throw HandClientError.connectionFailed("远端过早关闭连接") }
                if n < 0 { throw HandClientError.timeout }
                totalHeader += n
            }
        }
        let payloadLen = Int(header.withUnsafeBytes { $0.load(as: UInt32.self).bigEndian })
        guard payloadLen > 0, payloadLen <= 4 * 1024 * 1024 else {
            throw HandClientError.frameTooLarge(payloadLen)
        }

        var payload = Data(count: payloadLen)
        var totalPayload = 0
        try payload.withUnsafeMutableBytes { rawBuf in
            guard let ptr = rawBuf.baseAddress?.assumingMemoryBound(to: UInt8.self) else { return }
            while totalPayload < payloadLen {
                let n = Darwin.recv(fd, ptr + totalPayload, payloadLen - totalPayload, 0)
                if n == 0 { throw HandClientError.connectionFailed("数据未读完对端已关闭") }
                if n < 0 { throw HandClientError.timeout }
                totalPayload += n
            }
        }
        return payload
        #else
        throw HandClientError.connectionFailed("不支持的平台")
        #endif
    }

    public func setReadTimeout(_ seconds: Double) {
        #if canImport(Darwin)
        guard fd >= 0 else { return }
        var tv = timeval(tv_sec: __darwin_time_t(seconds), tv_usec: __darwin_suseconds_t((seconds - Double(Int(seconds))) * 1_000_000))
        setsockopt(fd, SOL_SOCKET, SO_RCVTIMEO, &tv, socklen_t(MemoryLayout<timeval>.size))
        #endif
    }

    public func close() {
        #if canImport(Darwin)
        if fd >= 0 {
            Darwin.close(fd)
            fd = -1
        }
        #endif
    }
}

// MARK: - 连接编排（TCP 直连 → UDP 打洞 → 中继转发）

/// 线程安全的连接尝试日志盒：每级失败如实记录，不静默。
final class HandAttemptLogBox: @unchecked Sendable {
    private let lock = NSLock()
    private var storage: [String] = []
    var entries: [String] {
        lock.lock(); defer { lock.unlock() }
        return storage
    }
    func append(_ entry: String) {
        lock.lock(); storage.append(entry); lock.unlock()
        NSLog("[HandConnect] %@", entry)
    }
}

/// 已完成 hello 交换的会话；close 先发 FIN/关帧通道，再释放 NAT 套接字。
struct HandSession {
    let transport: HandFrameTransport
    let helloJson: [String: Any]
    let natAttempt: HandNatAttempt?
    /// 本连接 hello 声明的 32B challenge（仅 seal_version=2 时非空），
    /// 供 transcript 复算；每连接新生成，不跨连接复用。
    var challenge: Data? = nil
    func close() {
        transport.close()
        natAttempt?.cancel()
    }
}

/// hello 帧已收到但内容非法：对端已应答，不回落下一级
/// （回落会掩盖配对/鉴权错误，与协议口径一致）。
struct HandHelloFatalError: Error {
    let underlying: Error
}

// MARK: - HandClient 服务主实现

public actor HandClient {
    public static let shared = HandClient()
    private init() {}

    /// 最近一次连接的逐级尝试记录（成功/失败原因），供 UI 或诊断如实呈现。
    public private(set) var lastConnectionAttempts: [String] = []

    private func tracked<T>(_ body: @escaping @Sendable (HandAttemptLogBox) throws -> T) async throws -> T {
        let box = HandAttemptLogBox()
        do {
            let value = try await Task.detached { try body(box) }.value
            lastConnectionAttempts = box.entries
            return value
        } catch {
            lastConnectionAttempts = box.entries
            throw error
        }
    }

    /// 配置中继（地址 + 共享令牌）。当前尚无 UI 入口调用此方法，
    /// 地址可由 hello 的 nat.relay 自动保存，令牌只能由此写入 Keychain。
    public func configureNatRelay(host: String, port: Int, sharedSecret: String) throws {
        try HandNatRelayConfigStore.save(
            endpoint: HandNatEndpoint(host: host, port: port),
            sharedSecret: sharedSecret
        )
    }

    /// 配置 TCP 出站中继（地址 host:port + 共享令牌，令牌进 Keychain）。
    nonisolated public func configureTcpRelay(address: String, sharedSecret: String) throws {
        try HandTcpRelayConfigStore.save(address: address, secret: sharedSecret)
    }

    /// 中继配置摘要（不回显令牌）：nil 表示未配置地址。
    public func natRelaySummary() -> String? {
        guard let endpoint = HandNatRelayConfigStore.loadEndpoint() else { return nil }
        let hasSecret = HandNatRelayConfigStore.load() != nil
        return hasSecret ? "\(endpoint)（令牌已存）" : "\(endpoint)（缺令牌，无法注册）"
    }

    /// 连接顺序：TCP 直连 → UDP 打洞直连（中继信令）→ 已知候选直连 → 中继转发。
    /// 每级做完整 hello 交换才算成功；hello 帧已收到但非法则立即失败不回落；
    /// 无应答/连接失败才进下一级。targetDeviceId 未知时只能 TCP
    /// （打洞/转发都必须知道 Hand 的 device_id）。
    nonisolated static func openHandSession(
        host: String,
        port: Int,
        targetDeviceId: String?,
        timeoutSeconds: Double,
        logBox: HandAttemptLogBox,
        sealVersion: Int? = nil
    ) throws -> HandSession {
        let (ownId, ownPriv) = try HandIdentityManager.getOrCreateDeviceIdentity()
        let knownNat = targetDeviceId.flatMap { HandNatInfoStore.load(deviceId: $0) }
        let relayConfig = HandNatRelayConfigStore.load()
        let hasDirectCandidates = !(knownNat?.directCandidates(hostHint: host).isEmpty ?? true)
        let natAvailable = targetDeviceId != nil && (relayConfig != nil || hasDirectCandidates)

        func helloExchange(_ transport: HandFrameTransport, helloTimeout: Double) throws -> (json: [String: Any], challenge: Data?) {
            transport.setReadTimeout(helloTimeout)
            if let natStream = transport as? HandNatStream {
                natStream.writeTimeoutSeconds = max(helloTimeout, 5)
            }
            var helloObj: [String: Any] = [
                "type": "wherevercode_hello",
                "version": 1,
                "device_id": ownId,
                "public_key_b64": ownPriv.publicKey.rawRepresentation.base64EncodedString()
            ]
            // 仅调用方明确要 v2 收发时才在 hello 协商 seal_version；
            // 其余链路仍 v1，不让服务端误判整条连接已切 v2。
            // corrected v2：每连接新生成 32B challenge 并以
            // challenge_b64 声明，缺失时服务端拒绝且不降级 v1。
            var challenge: Data?
            if let sealVersion {
                helloObj["seal_version"] = sealVersion
                if sealVersion == 2 {
                    let fresh = HandCrypto.randomChallenge()
                    challenge = fresh
                    helloObj["challenge_b64"] = fresh.base64EncodedString()
                }
            }
            try transport.writeFrame(try JSONSerialization.data(withJSONObject: helloObj))
            let replyData = try transport.readFrame()
            guard let replyJson = try? JSONSerialization.jsonObject(with: replyData) as? [String: Any],
                  replyJson["type"] as? String == "wherevercode_hello",
                  let helloDeviceId = replyJson["device_id"] as? String, !helloDeviceId.isEmpty,
                  replyJson["public_key_b64"] as? String != nil else {
                throw HandHelloFatalError(
                    underlying: HandClientError.invalidHandshake("回包不是合法的 wherevercode_hello")
                )
            }
            if let nat = HandNatInfo.parse(replyJson["nat"]) {
                HandNatInfoStore.save(nat, deviceId: helloDeviceId)
                if let relay = nat.relayEndpoint {
                    HandNatRelayConfigStore.saveEndpointIfAbsent(relay)
                }
            }
            transport.setReadTimeout(timeoutSeconds)
            if let natStream = transport as? HandNatStream {
                natStream.writeTimeoutSeconds = max(timeoutSeconds, 15)
            }
            return (replyJson, challenge)
        }

        var failures: [String] = []
        func recordFailure(_ entry: String) {
            failures.append(entry)
            logBox.append(entry)
        }

        // 1) TCP 直连（有 NAT 后备时收紧等待，避免黑洞地址拖满超时）
        let tcpTimeout = natAvailable ? min(timeoutSeconds, 5) : timeoutSeconds
        let tcpSocket = PosixTcpSocket()
        do {
            try tcpSocket.connect(host: host, port: port, timeoutSeconds: tcpTimeout)
            let hello = try helloExchange(tcpSocket, helloTimeout: tcpTimeout)
            logBox.append("TCP 直连成功 \(host):\(port)")
            return HandSession(transport: tcpSocket, helloJson: hello.json, natAttempt: nil, challenge: hello.challenge)
        } catch let fatal as HandHelloFatalError {
            tcpSocket.close()
            throw fatal.underlying
        } catch {
            tcpSocket.close()
            if targetDeviceId == nil {
                throw error // 不知目标 device_id，无 NAT 路径，保持原错误
            }
            recordFailure("TCP 直连失败：\(error.localizedDescription)")
        }

        guard let targetDeviceId else {
            throw HandClientError.connectionFailed(failures.joined(separator: "；"))
        }
        // 1.5) TCP 出站中继（主流保底路线，代理 VPN 下 Hand 出站可达）
        if let tcpRelay = HandTcpRelayConfigStore.load() {
            var channel: HandRelayTransport.Channel?
            do {
                channel = try HandRelayTransport.connect(
                    relayAddress: tcpRelay.address, secret: tcpRelay.secret,
                    ownDeviceId: ownId, targetDeviceId: targetDeviceId)
                let hello = try helloExchange(channel!, helloTimeout: min(timeoutSeconds, 10))
                logBox.append("TCP 中继成功 \(tcpRelay.address)")
                return HandSession(transport: channel!, helloJson: hello.json, natAttempt: nil, challenge: hello.challenge)
            } catch let fatal as HandHelloFatalError {
                channel?.close()
                throw fatal.underlying
            } catch let relayError as HandRelayTransport.RelayError where relayError.isAuth {
                channel?.close()
                throw HandClientError.connectionFailed(
                    failures.joined(separator: "；") + "；" + relayError.description)
            } catch {
                channel?.close()
                recordFailure("TCP 中继失败：\(error.localizedDescription)")
            }
        }
        if relayConfig == nil && !hasDirectCandidates {
            recordFailure("NAT 不可用：未配置中继地址/令牌，且无已知直连候选（需先在局域网连通一次学到 hello 的 nat 字段，或配置中继）")
            throw HandClientError.connectionFailed("全部连接方式失败：" + failures.joined(separator: "；"))
        }

        let attempt = HandNatAttempt(
            ownDeviceId: ownId,
            targetDeviceId: targetDeviceId,
            relayConfig: relayConfig,
            knownNat: knownNat,
            hostHint: host
        )
        var attemptLogSeen = 0
        func drainAttemptLog() {
            while attemptLogSeen < attempt.log.count {
                logBox.append(attempt.log[attemptLogSeen])
                attemptLogSeen += 1
            }
        }

        // 2) UDP 打洞直连（中继信令交换候选）
        if relayConfig != nil {
            var stream: HandNatStream?
            do {
                stream = try attempt.tryPunch()
                drainAttemptLog()
                let hello = try helloExchange(stream!, helloTimeout: 4)
                logBox.append("UDP 打洞直连成功")
                return HandSession(transport: stream!, helloJson: hello.json, natAttempt: attempt, challenge: hello.challenge)
            } catch let fatal as HandHelloFatalError {
                drainAttemptLog()
                stream?.close()
                attempt.cancel()
                throw fatal.underlying
            } catch {
                drainAttemptLog()
                stream?.close()
                recordFailure("UDP 打洞失败：\(error.localizedDescription)")
            }
        }

        // 2b) 已知候选直连（局域网/已映射端口，无信令）
        if hasDirectCandidates {
            do {
                let streams = try attempt.directCandidateStreams()
                drainAttemptLog()
                for stream in streams {
                    do {
                        let hello = try helloExchange(stream, helloTimeout: 2.5)
                        logBox.append("已知候选 UDP 直连成功")
                        return HandSession(transport: stream, helloJson: hello.json, natAttempt: attempt, challenge: hello.challenge)
                    } catch let fatal as HandHelloFatalError {
                        stream.close()
                        attempt.cancel()
                        throw fatal.underlying
                    } catch {
                        stream.close()
                        recordFailure("候选直连失败：\(error.localizedDescription)")
                    }
                }
            } catch let fatal as HandHelloFatalError {
                throw fatal.underlying
            } catch {
                drainAttemptLog()
                recordFailure("已知候选直连失败：\(error.localizedDescription)")
            }
        }

        // 3) 中继转发兜底
        if relayConfig != nil {
            var stream: HandNatStream?
            do {
                stream = try attempt.relayStream()
                drainAttemptLog()
                let hello = try helloExchange(stream!, helloTimeout: 5)
                logBox.append("中继转发连接成功")
                return HandSession(transport: stream!, helloJson: hello.json, natAttempt: attempt, challenge: hello.challenge)
            } catch let fatal as HandHelloFatalError {
                drainAttemptLog()
                stream?.close()
                attempt.cancel()
                throw fatal.underlying
            } catch {
                drainAttemptLog()
                stream?.close()
                recordFailure("中继转发失败：\(error.localizedDescription)")
            }
        }

        attempt.cancel()
        throw HandClientError.connectionFailed("全部连接方式失败：" + failures.joined(separator: "；"))
    }

    /// 探测远端 Hand 服务端状态并交换 Hello。
    /// targetDeviceId 已知时连接顺序为 TCP→UDP 打洞→中继转发；
    /// 未知时只能 TCP（打洞/转发必须知道 Hand 的 device_id）。
    public func probeHello(host: String, port: Int = 18743, timeoutSeconds: Double = 15.0, targetDeviceId: String? = nil) async throws -> RemoteHello {
        return try await tracked { logBox in
            let session = try Self.openHandSession(
                host: host, port: port, targetDeviceId: targetDeviceId,
                timeoutSeconds: timeoutSeconds, logBox: logBox
            )
            defer { session.close() }
            let replyJson = session.helloJson
            guard let serverDeviceId = replyJson["device_id"] as? String,
                  let serverDisplayName = replyJson["display_name"] as? String ?? replyJson["device_id"] as? String,
                  let serverPubB64 = replyJson["public_key_b64"] as? String,
                  let serverPubKey = Data(base64Encoded: serverPubB64) else {
                throw HandClientError.invalidHandshake("回包不是合法的 wherevercode_hello")
            }

            var agentInfos: [RemoteAgentInfo] = []
            if let agentsArr = replyJson["agents"] as? [[String: Any]] {
                for ag in agentsArr {
                    let aid = ag["agent_id"] as? String ?? ""
                    let dname = ag["display_name"] as? String ?? aid
                    let kind = ag["kind"] as? String ?? "agent"
                    let caps = ag["capabilities"] as? [String] ?? []
                    let fld = ag["folder"] as? String ?? ""
                    let avail = ag["available"] as? Bool ?? true
                    var repos: [RemoteRepoCheckout] = []
                    if let repoArr = ag["repos"] as? [[String: Any]] {
                        for r in repoArr {
                            let p = r["path"] as? String ?? ""
                            let b = r["branch"] as? String
                            let c = r["commit"] as? String
                            repos.append(RemoteRepoCheckout(path: p, branch: b, commit: c))
                        }
                    }
                    agentInfos.append(RemoteAgentInfo(
                        agentId: aid,
                        displayName: dname,
                        kind: kind,
                        capabilities: caps,
                        folder: fld,
                        available: avail,
                        repos: repos,
                        acpModels: RemoteAgentInfo.parseAcpModels(ag),
                        selectedModel: {
                            let t = (ag["selected_model"] as? String)?
                                .trimmingCharacters(in: .whitespaces)
                            return (t?.isEmpty == false) ? t : nil
                        }()
                    ))
                }
            }

            let status = replyJson["client_status"] as? String ?? ""
            let version = replyJson["version"] as? String ?? ""
            return RemoteHello(
                deviceId: serverDeviceId,
                displayName: serverDisplayName,
                publicKey: serverPubKey,
                agents: agentInfos,
                clientStatus: status,
                handVersion: version,
                nat: HandNatInfo.parse(replyJson["nat"])
            )
        }
    }

    /// 发起配对确认（提交 6 位数字配对码并验证服务端公钥指纹）
    public func sendPairConfirm(
        host: String,
        port: Int = 18743,
        hello: RemoteHello,
        code: String
    ) async throws -> PairConfirmResult {
        let cleanCode = code.trimmingCharacters(in: .whitespacesAndNewlines)
        if hello.clientStatus != "APPROVED" {
            guard cleanCode.count == 6, cleanCode.allSatisfy({ $0.isNumber }) else {
                return .failed(reason: "配对码必须是 6 位数字。")
            }
        }

        return try await tracked { logBox in
            let (ownId, ownPriv) = try HandIdentityManager.getOrCreateDeviceIdentity()
            // 1. 连接 + Hello 交换（TCP→UDP 打洞→中继转发）；hello 协商 seal_version=2
            let session = try Self.openHandSession(
                host: host, port: port, targetDeviceId: hello.deviceId,
                timeoutSeconds: 6.0, logBox: logBox, sealVersion: 2
            )
            defer { session.close() }
            return try Self.performPairConfirm(
                serverHelloJson: session.helloJson,
                clientChallenge: session.challenge,
                helloPublicKey: hello.publicKey,
                targetDeviceId: hello.deviceId,
                ownId: ownId,
                ownPriv: ownPriv,
                cleanCode: cleanCode,
                writeFrame: { try session.transport.writeFrame($0) },
                readFrame: { try session.transport.readFrame() },
                savePeerPublicKey: { try HandIdentityManager.savePeerPublicKey(deviceId: $0, publicKey: $1) }
            )
        }
    }

    /// sendPairConfirm 的 seal 版本协商结论。
    enum PairSealNegotiation: Equatable {
        /// seal_version 字段缺失：旧服务端 v1 兼容窗口。
        case v1
        /// seal_version 为整数 2：v2 收发 + transcript 校验。
        case v2
        /// 字段存在但类型错误/非整数/不是 2：拒绝且不发配对帧。
        case rejected
    }

    /// 严格解析服务端 hello 的 seal_version：仅字段真正缺失时
    /// 允许 v1；存在时必须是整数且恰好 2。Bool/浮点经 NSNumber
    /// 桥接时 `as? Int` 也会成功，必须按 objCType 排除，不能把
    /// 字段缺失与类型错误混为一谈，更不能把未知版本当 v2。
    nonisolated static func pairSealNegotiation(serverHelloJson: [String: Any]) -> PairSealNegotiation {
        guard let raw = serverHelloJson["seal_version"] else { return .v1 }
        guard let number = raw as? NSNumber else { return .rejected }
        let objCType = String(cString: number.objCType)
        guard !["c", "B", "f", "d"].contains(objCType) else { return .rejected }
        return (number.int64Value == 2 && number.stringValue == "2") ? .v2 : .rejected
    }

    /// sendPairConfirm 在 hello 交换之后的协商与收发核心，帧
    /// 读写与公钥保存经闭包注入，便于单测断言非法协商不发帧。
    nonisolated static func performPairConfirm(
        serverHelloJson: [String: Any],
        clientChallenge: Data?,
        helloPublicKey: Data,
        targetDeviceId: String,
        ownId: String,
        ownPriv: Curve25519.KeyAgreement.PrivateKey,
        cleanCode: String,
        writeFrame: (Data) throws -> Void,
        readFrame: () throws -> Data,
        savePeerPublicKey: (String, Data) throws -> Void
    ) throws -> PairConfirmResult {
        guard let sPubB64 = serverHelloJson["public_key_b64"] as? String,
              let sPubKey = Data(base64Encoded: sPubB64) else {
            return .failed(reason: "目标设备 Hello 应答无效。")
        }
        guard sPubKey == helloPublicKey else {
            return .failed(reason: "目标设备公钥与已核对的指纹不匹配，可能存在中间人或密钥已被重置。")
        }

        // v2 协商（严格版本协商，不降级）：seal_version 字段真正
        // 缺失时才允许旧服务端 v1 窗口；字段存在时必须是整数且
        // 恰好 2，类型错误/浮点/布尔/未知版本（如 3）一律拒绝，
        // 且在发送 pair_confirm 帧之前拒绝。
        // corrected v2：本连接 challenge 必须为 32B，服务端回包
        // 必须带 16B session_id_b64 与 transcript_hash，且按
        // LP(hand_id)|LP(client_id)|LP(SHA256(hand_pub))|
        // LP(SHA256(client_pub))|LP(session_id)|LP("1")|LP("hand")|
        // LP(challenge) 复算一致；任一不符发帧前拒绝，不降级 v1。
        let negotiation = pairSealNegotiation(serverHelloJson: serverHelloJson)
        guard negotiation != .rejected else {
            return .failed(reason: "目标设备握手 seal_version 非法（存在时必须是整数 2），已拒绝且未发送配对帧。")
        }
        let useV2 = negotiation == .v2
        let serverDeviceId = (serverHelloJson["device_id"] as? String) ?? targetDeviceId
        var v2SessionId: Data?
        var v2Transcript: Data?
        if useV2 {
            guard let challenge = clientChallenge, challenge.count == 32,
                  let sessionIdB64 = serverHelloJson["session_id_b64"] as? String,
                  let sessionId = Data(base64Encoded: sessionIdB64),
                  sessionId.count == 16 else {
                return .failed(reason: "目标设备握手 corrected v2 参数非法（challenge 须 32B、session_id 须 16B），已拒绝且未发送配对帧。")
            }
            let transcript = HandCrypto.buildTranscript(
                deviceA: serverDeviceId, deviceB: ownId,
                publicKeyA: sPubKey,
                publicKeyB: ownPriv.publicKey.rawRepresentation,
                sessionId: sessionId, version: 1, role: "hand", challenge: challenge
            )
            guard let transcriptHash = serverHelloJson["transcript_hash"] as? String,
                  HandCrypto.verifyTranscriptHash(
                      transcriptHash,
                      deviceA: serverDeviceId, deviceB: ownId,
                      publicKeyA: sPubKey,
                      publicKeyB: ownPriv.publicKey.rawRepresentation,
                      sessionId: sessionId, challenge: challenge
                  ) else {
                return .failed(reason: "目标设备握手 transcript_hash 校验失败，可能存在中间人或对端协议不一致。")
            }
            v2SessionId = sessionId
            v2Transcript = transcript
        }

        // 幂等直通：若目标机在 Hello 中已将当前设备标记为 APPROVED
        // 直接保存公钥并返回成功，免去多余的配对确认，彻底避免连接被远端过早关闭
        if let clientStatus = serverHelloJson["client_status"] as? String, clientStatus == "APPROVED" {
            try savePeerPublicKey(targetDeviceId, sPubKey)
            return .approved
        }

        // 2. 派生会话密钥并封装密封帧
        let peerCurvePub = try Curve25519.KeyAgreement.PublicKey(rawRepresentation: sPubKey)
        let sessionKey = try HandCrypto.deriveSessionKey(ownPrivate: ownPriv, peerPublic: peerCurvePub)

        var envObj: [String: Any] = [
            "type": "cross_device_pair_confirm",
            "version": 1,
            "code": cleanCode
        ]
        if useV2 {
            // 信封 seal_version/seq/source/target 与帧头/AAD 一致；
            // 服务端以 h2c corrected v2 回包（seq=2，sender=服务端）。
            envObj["seal_version"] = 2
            envObj["seq"] = 1
            envObj["source_device_id"] = ownId
            envObj["target_device_id"] = targetDeviceId
        }
        let envPlain = try JSONSerialization.data(withJSONObject: envObj)
        // corrected v2 收发：connection_key 由 session+transcript
        // 派生，方向密钥再由 connection_key 派生；帧带 9B 头
        // [version=2][seq]，AAD device 为发送方。c2h 首帧 seq=1，
        // h2c 回包 seq=请求 seq+1=2、sender=服务端 device_id。
        var connectionKey: SymmetricKey?
        let sealed: Data
        if useV2 {
            guard let v2SessionId, let v2Transcript else {
                return .failed(reason: "corrected v2 会话上下文缺失，已拒绝且未发送配对帧。")
            }
            let derived = HandCrypto.deriveConnectionKey(
                sessionKey: sessionKey, sessionId: v2SessionId, transcript: v2Transcript
            )
            connectionKey = derived
            sealed = try HandCrypto.sealV2(
                connectionKey: derived, plaintext: envPlain,
                sessionId: v2SessionId, senderDeviceId: ownId,
                direction: "c2h", seq: 1
              )
        } else {
            sealed = try HandCrypto.seal(sessionKey: sessionKey, plaintext: envPlain)
        }
        try writeFrame(sealed)

        // 3. 读取密封回执
        let replySealed: Data
        do {
            replySealed = try readFrame()
        } catch let error as HandClientError {
            switch error {
            case .connectionFailed(let msg):
                return .failed(reason: "远端过早关闭连接：\(msg)（请核对目标机配对服务状态）")
            default:
                return .failed(reason: error.localizedDescription)
            }
        } catch {
            return .failed(reason: "读取回执失败：\(error.localizedDescription)")
        }

        let replyPlain: Data
        if useV2 {
            guard let connectionKey, let v2SessionId else {
                return .failed(reason: "corrected v2 会话上下文缺失，已拒绝回执。")
            }
            // 帧头 version/seq 与 AAD sender 在 openV2 内严格校验，
            // 认证失败直接抛错，绝不回退 v1 尝试。
            replyPlain = try HandCrypto.openV2(
                connectionKey: connectionKey, sealedData: replySealed,
                sessionId: v2SessionId, senderDeviceId: serverDeviceId,
                direction: "h2c", expectedSeq: 2
              )
        } else {
            replyPlain = try HandCrypto.open(sessionKey: sessionKey, sealedData: replySealed)
        }
        guard let replyJson = try? JSONSerialization.jsonObject(with: replyPlain) as? [String: Any] else {
            return .failed(reason: "回执信封无法解析为 JSON。")
        }
        // v2 信封 seq（若携带）必须与帧头 seq=2 一致。
        if useV2, let rawSeq = replyJson["seq"] {
            let seqNumber = rawSeq as? NSNumber
            let seqType = seqNumber.map { String(cString: $0.objCType) } ?? ""
            guard let seqNumber, !["c", "B", "f", "d"].contains(seqType),
                  seqNumber.int64Value == 2, seqNumber.stringValue == "2" else {
                return .failed(reason: "回执信封 seq 与帧头不一致，已拒绝。")
            }
        }

        let type = replyJson["type"] as? String ?? ""
        if type == "cross_device_pair_approved" {
            // 保存公钥到 Keychain
            try savePeerPublicKey(targetDeviceId, sPubKey)
            return .approved
        } else if type == "cross_device_error" {
            let args = replyJson["args"] as? [String: Any]
            let code = args?["code"] as? String ?? ""
            let message = args?["message"] as? String ?? "配对被远端拒绝。"
            switch code {
            case "pair_code_expired":
                return .codeExpired(reason: message)
            case "pair_code_consumed":
                return .codeConsumed(reason: message)
            case "pair_code_wrong":
                return .codeWrong(reason: message)
            case "pair_code_locked":
                return .clientLocked(reason: message)
            case "device_revoked":
                return .revoked(reason: message)
            default:
                return .rejected(code: code, reason: message)
            }
        } else {
            return .failed(reason: "未知回执类型：\(type)")
        }
    }

    /// 请求已认证设备远程刷新配对码（必须持有已配对设备的私钥及对端公钥）
    public func remoteRotatePairCode(
        host: String,
        port: Int = 18743,
        targetDeviceId: String
    ) async throws -> (code: String, expiresIn: Int) {
        return try await tracked { logBox in
            let (_, ownPriv) = try HandIdentityManager.getOrCreateDeviceIdentity()
            guard let peerPubData = HandIdentityManager.getPeerPublicKey(deviceId: targetDeviceId) else {
                throw HandClientError.credentialError("本地未持有设备「\(targetDeviceId)」的配对公钥，无法发起授权刷新，请在目标机上直接运行 pair-code 命令。")
            }
            let peerCurvePub = try Curve25519.KeyAgreement.PublicKey(rawRepresentation: peerPubData)

            // 1. 连接 + Hello（TCP→UDP 打洞→中继转发）
            let session = try Self.openHandSession(
                host: host, port: port, targetDeviceId: targetDeviceId,
                timeoutSeconds: 6.0, logBox: logBox
            )
            defer { session.close() }
            let hJson = session.helloJson
            guard let status = hJson["client_status"] as? String, status == "APPROVED" else {
                throw HandClientError.serverRejected(code: "not_approved", message: "本设备尚未在目标机获得配对授权，无法远程刷新。")
            }

            // 2. 派生会话密钥
            let sessionKey = try HandCrypto.deriveSessionKey(ownPrivate: ownPriv, peerPublic: peerCurvePub)

            // 3. 发送管理动作
            let adminEnv: [String: Any] = [
                "type": "wherevercode_device_admin",
                "version": 1,
                "seq": 1,
                "action": "rotate_pair_code",
                "confirmed": true
            ]
            let sealed = try HandCrypto.seal(sessionKey: sessionKey, plaintext: try JSONSerialization.data(withJSONObject: adminEnv))
            try session.transport.writeFrame(sealed)

            // 4. 读取应答
            let replySealed = try session.transport.readFrame()
            let replyPlain = try HandCrypto.open(sessionKey: sessionKey, sealedData: replySealed)
            guard let replyJson = try? JSONSerialization.jsonObject(with: replyPlain) as? [String: Any],
                  let type = replyJson["type"] as? String, type == "wherevercode_device_admin_reply",
                  let args = replyJson["args"] as? [String: Any],
                  let newCode = args["pair_code"] as? String else {
                throw HandClientError.serverRejected(code: "rotate_failed", message: "远程刷新配对码应答无效。")
            }
            let ttl = args["expires_in"] as? Int ?? 300
            return (newCode, ttl)
        }
    }

    /// 通用 Hand 设备管理调用（与安卓 HandClient.requestHandAdmin 同款）：
    /// 密封信封 type=wherevercode_device_admin、confirmed=true，动作如
    /// screen_capture / screen_click（args 带 x/y）/ device_status。
    /// 回包 args 统一转 [String: String]；服务端拒绝（cross_device_error）
    /// 原样抛 serverRejected，让 UI 显示服务端原话，不假成功。
    public func requestHandAdmin(
        host: String,
        port: Int = 18743,
        targetDeviceId: String,
        action: String,
        args: [String: String] = [:]
    ) async throws -> [String: String] {
        return try await Task.detached {
            let (ownId, ownPriv) = try HandIdentityManager.getOrCreateDeviceIdentity()
            guard let peerPubData = HandIdentityManager.getPeerPublicKey(deviceId: targetDeviceId) else {
                throw HandClientError.credentialError("本地未持有设备「\(targetDeviceId)」的配对公钥，无法发起设备控制，请重新配对。")
            }
            let peerCurvePub = try Curve25519.KeyAgreement.PublicKey(rawRepresentation: peerPubData)

            let sock = PosixTcpSocket()
            try sock.connect(host: host, port: port, timeoutSeconds: 10.0)
            defer { sock.close() }

            // 1. Hello（须已 APPROVED，与 remoteRotatePairCode 同口径）
            let helloObj: [String: Any] = [
                "type": "wherevercode_hello",
                "version": 1,
                "device_id": ownId,
                "public_key_b64": ownPriv.publicKey.rawRepresentation.base64EncodedString()
            ]
            try sock.writeFrame(try JSONSerialization.data(withJSONObject: helloObj))
            let hData = try sock.readFrame()
            guard let hJson = try? JSONSerialization.jsonObject(with: hData) as? [String: Any],
                  let status = hJson["client_status"] as? String, status == "APPROVED" else {
                throw HandClientError.serverRejected(code: "not_approved", message: "本设备尚未在目标机获得配对授权，无法发起设备控制。")
            }

            // 2. 派生会话密钥并发密封管理动作
            let sessionKey = try HandCrypto.deriveSessionKey(ownPrivate: ownPriv, peerPublic: peerCurvePub)
            let adminEnv: [String: Any] = [
                "type": "wherevercode_device_admin",
                "version": 1,
                "seq": 1,
                "task_id": "",
                "agent_id": "",
                "source_device_id": ownId,
                "target_device_id": targetDeviceId,
                "folder": "",
                "action": action,
                "args": args,
                "confirmed": true
            ]
            let sealed = try HandCrypto.seal(sessionKey: sessionKey, plaintext: try JSONSerialization.data(withJSONObject: adminEnv))
            try sock.writeFrame(sealed)

            // 3. 读取应答（截图回包可达数 MB，帧上限 4MB 由 readFrame 执法）
            let replySealed = try sock.readFrame()
            let replyPlain = try HandCrypto.open(sessionKey: sessionKey, sealedData: replySealed)
            return try HandClient.parseHandAdminReply(replyPlain)
        }.value
    }

    /// 解析 device_admin 回包明文：device_admin_reply → args 字符串表；
    /// cross_device_error → 抛 serverRejected（code/message 原文）；
    /// 其余一律抛 invalidHandshake，不把坏回包当成功。
    public static func parseHandAdminReply(_ data: Data) throws -> [String: String] {
        guard let json = try? JSONSerialization.jsonObject(with: data) as? [String: Any],
              let type = json["type"] as? String,
              let version = json["version"] as? Int, version == 1 else {
            throw HandClientError.invalidHandshake("回包不是有效的设备管理回包：对方 Hand 版本可能不一致，请检查目标设备 App 版本")
        }
        let args = json["args"] as? [String: Any] ?? [:]
        if type == "cross_device_error" {
            let code = args["code"] as? String ?? ""
            let message = args["message"] as? String ?? ""
            throw HandClientError.serverRejected(
                code: code.isEmpty ? "command_not_allowed" : code,
                message: message.isEmpty ? "服务端拒绝了该操作" : message
            )
        }
        guard type == "wherevercode_device_admin_reply", json["args"] is [String: Any] else {
            throw HandClientError.invalidHandshake("回包不是有效的设备管理回包：对方 Hand 版本可能不一致，请检查目标设备 App 版本")
        }
        var result: [String: String] = [:]
        for (key, value) in args {
            result[key] = stringifyAdminArg(value)
        }
        return result
    }

    /// args 值字符串化（与安卓 optString 同口径）：字符串原样，数字/布尔
    /// 转字面量，嵌套对象/数组转 JSON 文本，null 转空串。
    static func stringifyAdminArg(_ value: Any) -> String {
        if let s = value as? String { return s }
        if value is NSNull { return "" }
        if let n = value as? NSNumber {
            // JSONSerialization 的布尔也是 NSNumber：用 objCType 区分。
            if String(cString: n.objCType) == "c" {
                return n.boolValue ? "true" : "false"
            }
            return n.stringValue
        }
        if JSONSerialization.isValidJSONObject(value),
           let data = try? JSONSerialization.data(withJSONObject: value),
           let text = String(data: data, encoding: .utf8) {
            return text
        }
        return "\(value)"
    }

    /// 发起密封工具调用（list, read, write, authorize_project_folder, run）
    private func executeCall(
        host: String,
        port: Int,
        targetDeviceId: String,
        folder: String,
        agentId: String,
        action: String,
        args: [String: String],
        onProgress: ((String, String) -> Void)? = nil
    ) async throws -> [String: Any] {
        return try await tracked { logBox in
            let (ownId, ownPriv) = try HandIdentityManager.getOrCreateDeviceIdentity()
            guard let peerPubData = HandIdentityManager.getPeerPublicKey(deviceId: targetDeviceId) else {
                throw HandClientError.credentialError("本地 Keychain 中未找到设备「\(targetDeviceId)」的配对公钥，请重新配对。")
            }
            let peerCurvePub = try Curve25519.KeyAgreement.PublicKey(rawRepresentation: peerPubData)

            // 1. 连接 + Hello（TCP→UDP 打洞→中继转发）
            let session = try Self.openHandSession(
                host: host, port: port, targetDeviceId: targetDeviceId,
                timeoutSeconds: 10.0, logBox: logBox
            )
            defer { session.close() }
            let hJson = session.helloJson
            guard let status = hJson["client_status"] as? String, status == "APPROVED" else {
                throw HandClientError.serverRejected(code: "not_approved", message: "本设备尚未在目标机上被批准配对。")
            }

            // 2. 派生密钥
            let sessionKey = try HandCrypto.deriveSessionKey(ownPrivate: ownPriv, peerPublic: peerCurvePub)
            let signingKey = HandCrypto.deriveSigningKey(sessionKey: sessionKey)

            // 3. 签发任务凭证
            let taskId = "task-" + UUID().uuidString.prefix(8).lowercased()
            let wireCred = HandCrypto.issueV2Credential(
                taskId: taskId,
                attempt: "1",
                sourceDeviceId: ownId,
                targetDeviceId: targetDeviceId,
                agentId: agentId,
                folder: folder,
                signingKey: signingKey
            )

            var callArgs = args
            callArgs["credential"] = wireCred

            let callEnv: [String: Any] = [
                "type": "cross_device_tool_call",
                "version": 1,
                "seq": 1,
                "task_id": taskId,
                "agent_id": agentId,
                "source_device_id": ownId,
                "target_device_id": targetDeviceId,
                "folder": folder,
                "action": action,
                "args": callArgs
            ]

            let plainCall = try JSONSerialization.data(withJSONObject: callEnv)
            let sealedCall = try HandCrypto.seal(sessionKey: sessionKey, plaintext: plainCall)
            try session.transport.writeFrame(sealedCall)

            // 4. 读取回包循环
            while true {
                let rSealed = try session.transport.readFrame()
                let rPlain = try HandCrypto.open(sessionKey: sessionKey, sealedData: rSealed)
                guard let resJson = try? JSONSerialization.jsonObject(with: rPlain) as? [String: Any] else {
                    throw HandClientError.invalidSealedBlob
                }
                let type = resJson["type"] as? String ?? ""
                if type == "cross_device_progress" {
                    if let pArgs = resJson["args"] as? [String: Any] {
                        let msg = (pArgs["message"] as? String) ?? ""
                        let formatted = msg.isEmpty
                            ? Self.formatAcpEvent(pArgs["acp_event"] as? String)
                            : msg
                        // Thought folds into the process line, never
                        // the body; old Hand without kind but with a
                        // thought acp_event summary folds too.
                        let kind = (pArgs["kind"] as? String)
                            ?? ((msg.isEmpty &&
                                 ((pArgs["acp_event"] as? String)?
                                    .contains("agent_thought_chunk") ?? false))
                                ? "thought" : "message")
                        if !formatted.isEmpty { onProgress?(formatted, kind) }
                    }
                    continue
                } else if type == "cross_device_result" {
                    return resJson
                } else if type == "cross_device_error" {
                    let errArgs = resJson["args"] as? [String: Any]
                    let code = errArgs?["code"] as? String ?? "unknown"
                    let msg = errArgs?["message"] as? String ?? "操作被远端拒绝"
                    throw HandClientError.serverRejected(code: code, message: msg)
                } else {
                    throw HandClientError.serverRejected(code: "bad_type", message: "未知响应帧：\(type)")
                }
            }
        }
    }

    /// ACP structured update (plan/tool/commands/mode/config/thought) -> one line.
    static func formatAcpEvent(_ raw: String?) -> String {
        guard let raw, !raw.isEmpty,
              let data = raw.data(using: .utf8),
              let e = (try? JSONSerialization.jsonObject(with: data)) as? [String: Any]
        else { return "" }
        switch e["kind"] as? String ?? "" {
        case "agent_thought_chunk":
            return "思考：" + String((e["text"] as? String ?? "").prefix(200))
        case "plan", "plan_update":
            let entries = e["entries"] as? [[String: Any]] ?? []
            let done = entries.filter { ($0["status"] as? String) == "completed" }.count
            return "计划：\(done)/\(entries.count) 已完成"
        case "tool_call", "tool_call_update":
            let title = (e["title"] as? String).flatMap { $0.isEmpty ? nil : $0 }
                ?? (e["toolCallId"] as? String ?? "")
            return "工具：\(title)（\(e["status"] as? String ?? "")）"
        case "available_commands_update":
            let cmds = e["availableCommands"] as? [[String: Any]] ?? []
            return "可用命令：" + cmds.map { "/" + ($0["name"] as? String ?? "") }
                .joined(separator: " ")
        case "current_mode_update":
            return "模式：" + (e["currentModeId"] as? String ?? "")
        case "config_option_update":
            return "配置已更新"
        case "session_info_update":
            return "会话信息已更新"
        case "usage_update":
            return "用量已更新"
        default:
            return ""
        }
    }

    /// 列出远程项目目录中的文件
    public func listDirectory(
        host: String,
        port: Int = 18743,
        targetDeviceId: String,
        folder: String,
        agentId: String = "codex",
        path: String = ""
    ) async throws -> [RemoteFileEntry] {
        let res = try await executeCall(
            host: host,
            port: port,
            targetDeviceId: targetDeviceId,
            folder: folder,
            agentId: agentId,
            action: "list",
            args: ["path": path]
        )
        guard let args = res["args"] as? [String: Any],
              let outputStr = args["output"] as? String,
              let data = outputStr.data(using: .utf8),
              let list = try? JSONDecoder().decode([RemoteFileEntry].self, from: data) else {
            return []
        }
        return list
    }

    /// 读取远程文件内容
    public func readFile(
        host: String,
        port: Int = 18743,
        targetDeviceId: String,
        folder: String,
        agentId: String = "codex",
        path: String
    ) async throws -> String {
        let res = try await executeCall(
            host: host,
            port: port,
            targetDeviceId: targetDeviceId,
            folder: folder,
            agentId: agentId,
            action: "read",
            args: ["path": path]
        )
        guard let args = res["args"] as? [String: Any],
              let output = args["output"] as? String else {
            return ""
        }
        return output
    }

    /// 写入远程文件
    public func writeFile(
        host: String,
        port: Int = 18743,
        targetDeviceId: String,
        folder: String,
        agentId: String = "codex",
        path: String,
        content: String,
        encoding: String = "utf-8"
    ) async throws -> String {
        var callArgs: [String: String] = ["path": path, "content": content]
        if encoding != "utf-8" {
            callArgs["encoding"] = encoding
        }
        let res = try await executeCall(
            host: host,
            port: port,
            targetDeviceId: targetDeviceId,
            folder: folder,
            agentId: agentId,
            action: "write",
            args: callArgs
        )
        guard let args = res["args"] as? [String: Any],
              let output = args["output"] as? String else {
            return "写入成功"
        }
        return output
    }

    public static func normalizePath(_ path: String) -> String {
        var clean = path.trimmingCharacters(in: .whitespacesAndNewlines)
        if clean.isEmpty { return clean }
        while clean.contains("//") {
            clean = clean.replacingOccurrences(of: "//", with: "/")
        }
        if clean.count > 1 && clean.hasSuffix("/") {
            clean.removeLast()
        }
        return clean
    }

    /// 授权远程项目路径
    public func authorizeProjectFolder(
        host: String,
        port: Int = 18743,
        targetDeviceId: String,
        agentId: String = "codex",
        baseFolder: String = "",
        folder: String
    ) async throws -> Bool {
        let cleanFolder = Self.normalizePath(folder)
        var resolvedBase = Self.normalizePath(baseFolder)
        if resolvedBase.isEmpty {
            if let hello = try? await probeHello(host: host, port: port, targetDeviceId: targetDeviceId),
               let ag = hello.agents.first(where: { $0.agentId == agentId }) {
                resolvedBase = Self.normalizePath(ag.folder)
            } else {
                resolvedBase = cleanFolder
            }
        }
        let res = try await executeCall(
            host: host,
            port: port,
            targetDeviceId: targetDeviceId,
            folder: resolvedBase,
            agentId: agentId,
            action: "authorize_project_folder",
            args: ["folder": cleanFolder]
        )
        guard let args = res["args"] as? [String: Any],
              let output = args["output"] as? String,
              let data = output.data(using: .utf8),
              let json = try? JSONSerialization.jsonObject(with: data) as? [String: Any] else {
            return false
        }
        return json["authorized"] as? Bool ?? false
    }

    /// 发送控制指令（暂停、继续、停止）
    public func sendControl(
        host: String,
        port: Int = 18743,
        targetDeviceId: String,
        folder: String,
        agentId: String = "codex",
        action: String,
        operationId: String = UUID().uuidString
    ) async throws -> (confirmed: Bool, message: String) {
        let argv = ["__control__", action, operationId]
        guard let argvData = try? JSONSerialization.data(withJSONObject: argv),
              let argvStr = String(data: argvData, encoding: .utf8) else {
            return (false, "参数序列化失败")
        }
        let res = try await executeCall(
            host: host,
            port: port,
            targetDeviceId: targetDeviceId,
            folder: folder,
            agentId: agentId,
            action: "run",
            args: ["argv": argvStr]
        )
        guard let args = res["args"] as? [String: Any],
              let output = args["output"] as? String,
              let data = output.data(using: .utf8),
              let json = try? JSONSerialization.jsonObject(with: data) as? [String: Any] else {
            return (false, "无法解析控制回执")
        }
        let confirmed = json["confirmed"] as? Bool ?? false
        let msg = json["message"] as? String ?? ""
        return (confirmed, msg)
    }

    public struct HandRunResult: Sendable {
        public let output: String
        /// ACP thought/reasoning, separate from the output conclusion.
        public let thought: String
    }

    /// 执行远程 Agent 任务并流式获取日志
    public func runAgent(
        host: String,
        port: Int = 18743,
        targetDeviceId: String,
        folder: String,
        agentId: String,
        prompt: String,
        timeoutSeconds: Double = 30.0,
        conversationId: String? = nil,
        conversationContinuity: String = "independent",
        modelId: String? = nil,
        onModelState: (([AcpModelOption], String?) -> Void)? = nil,
        onProgress: @escaping (String) -> Void
    ) async throws -> String {
        try await runAgentWithThought(
            host: host, port: port, targetDeviceId: targetDeviceId,
            folder: folder, agentId: agentId, prompt: prompt,
            timeoutSeconds: timeoutSeconds, conversationId: conversationId,
            conversationContinuity: conversationContinuity,
            modelId: modelId,
            onModelState: onModelState,
            onProgress: { message, _ in onProgress(message) }
        ).output
    }

    public func runAgentWithThought(
        host: String,
        port: Int = 18743,
        targetDeviceId: String,
        folder: String,
        agentId: String,
        prompt: String,
        timeoutSeconds: Double = 30.0,
        conversationId: String? = nil,
        conversationContinuity: String = "independent",
        modelId: String? = nil,
        onModelState: (([AcpModelOption], String?) -> Void)? = nil,
        onProgress: @escaping (String, String) -> Void
    ) async throws -> HandRunResult {
        let argv = ["agent", agentId, prompt]
        guard let argvData = try? JSONSerialization.data(withJSONObject: argv),
              let argvStr = String(data: argvData, encoding: .utf8) else {
            return HandRunResult(output: "", thought: "")
        }
        let res = try await executeCall(
            host: host,
            port: port,
            targetDeviceId: targetDeviceId,
            folder: folder,
            agentId: agentId,
            action: "run",
            args: {
                var a = ["argv": argvStr, "timeout": String(Int(timeoutSeconds))]
                if let conversationId, !conversationId.isEmpty {
                    a["conversation_id"] = conversationId
                }
                a["conversation_continuity"] = conversationContinuity
                // 通用模型切换：Hand 在 ACP prompt 前透传
                // session/set_model；未选模型不下发（用 Agent 默认）。
                if let modelId, !modelId.isEmpty {
                    a["model_id"] = modelId
                }
                return a
            }(),
            onProgress: onProgress
        )
        let args = res["args"] as? [String: Any]
        if let onModelState {
            let models = RemoteAgentInfo.parseAcpModelsJson(
                args?["acp_models_json"] as? String)
            let trimmedCurrent = (args?["acp_current_model"] as? String)?
                .trimmingCharacters(in: .whitespaces)
            let current = (trimmedCurrent?.isEmpty == false) ? trimmedCurrent : nil
            if !models.isEmpty || current != nil {
                onModelState(models, current)
            }
        }
        return HandRunResult(
            output: args?["output"] as? String ?? "执行完成",
            thought: args?["thought"] as? String ?? "")
    }

    /// 判断已登记设备记录与发现的对端是否为同一物理设备（严格基于稳定 deviceId、已验证公钥引用或已配对公钥指纹，严禁按设备名称、IP 或端口猜测合并）
    public static func isSameDevice(record: AgentRecord, peer: DiscoveredPeer) -> Bool {
        if let dId = record.deviceId, !dId.isEmpty, dId == peer.deviceId {
            return true
        }
        if record.agentId == peer.deviceId {
            return true
        }
        if let authRef = record.authRef, authRef == "device:\(peer.deviceId):public_key" {
            return true
        }
        // 指纹兜底（2026-12-15 双卡修复，与 Android 同口径）：记录的
        // deviceId 与发现 id 不一致时（手动添加/旧记录），已配对公钥
        // 的 SHA-256 指纹与发现指纹相同仍是同一台，不得再以未配对
        // 身份重复出现在附近列表。
        let peerFingerprint = peer.fingerprintSha256.trimmingCharacters(in: .whitespaces).lowercased()
        if !peerFingerprint.isEmpty {
            for keyId in [record.deviceId, record.agentId].compactMap({ $0 }).filter({ !$0.isEmpty }) {
                if let pub = HandIdentityManager.getPeerPublicKey(deviceId: keyId) {
                    let stored = SHA256.hash(data: pub).map { String(format: "%02x", $0) }.joined()
                    if stored == peerFingerprint {
                        return true
                    }
                }
            }
        }
        return false
    }

    /// 附近发现去重：已登记设备不重复出现，发现结果内部同
    /// deviceId/同指纹只留第一条（多地址广播同一台 Hand）。
    public static func unregisteredDiscoveredPeers(
        _ peers: [DiscoveredPeer],
        registered: [AgentRecord]
    ) -> [DiscoveredPeer] {
        var seenIds = Set<String>()
        var seenFingerprints = Set<String>()
        return peers.filter { peer in
            if registered.contains(where: { isSameDevice(record: $0, peer: peer) }) {
                return false
            }
            if !seenIds.insert(peer.deviceId).inserted {
                return false
            }
            let fingerprint = peer.fingerprintSha256.trimmingCharacters(in: .whitespaces).lowercased()
            if !fingerprint.isEmpty && !seenFingerprints.insert(fingerprint).inserted {
                return false
            }
            return true
        }
    }

    /// 向远端 Hand 请求取消本设备的配对授权并使凭据失效
    public func unpairDevice(
        host: String,
        port: Int = 18743,
        targetDeviceId: String
    ) async throws -> Bool {
        return try await tracked { logBox in
            let (_, ownPriv) = try HandIdentityManager.getOrCreateDeviceIdentity()
            guard let peerPubData = HandIdentityManager.getPeerPublicKey(deviceId: targetDeviceId) else {
                return true // 本地未存对端公钥，直接返回成功
            }
            let peerCurvePub = try Curve25519.KeyAgreement.PublicKey(rawRepresentation: peerPubData)

            // 1. 连接 + Hello（TCP→UDP 打洞→中继转发）
            let session = try Self.openHandSession(
                host: host, port: port, targetDeviceId: targetDeviceId,
                timeoutSeconds: 3.0, logBox: logBox
            )
            defer { session.close() }
            let hJson = session.helloJson
            guard let status = hJson["client_status"] as? String, status == "APPROVED" else {
                return true
            }

            // 2. 派生会话密钥
            let sessionKey = try HandCrypto.deriveSessionKey(ownPrivate: ownPriv, peerPublic: peerCurvePub)

            // 3. 发送取消配对管理指令
            let adminEnv: [String: Any] = [
                "type": "wherevercode_device_admin",
                "version": 1,
                "seq": 1,
                "action": "unpair",
                "confirmed": true
            ]
            let sealed = try HandCrypto.seal(sessionKey: sessionKey, plaintext: try JSONSerialization.data(withJSONObject: adminEnv))
            try session.transport.writeFrame(sealed)

            let replySealed = try session.transport.readFrame()
            let replyPlain = try HandCrypto.open(sessionKey: sessionKey, sealedData: replySealed)
            guard let replyJson = try? JSONSerialization.jsonObject(with: replyPlain) as? [String: Any],
                  let type = replyJson["type"] as? String, type == "wherevercode_device_admin_reply",
                  let args = replyJson["args"] as? [String: Any],
                  args["unpaired"] as? Bool == true else {
                return false
            }
            return true
        }
    }

    /// 零摩擦自动配对（扫码 / 粘贴配对链接 / 深链共用）：
    /// 1. 探测目标机 Hello（若有公网直连地址先探公网再回落内网）；
    /// 2. 严格校验服务端公钥 SHA-256 指纹与二维码/链接一致（防中间人）及可选 deviceId 一致；
    /// 3. 自动提交一次性配对码完成双向确认。
    public func autoPair(
        payload: HandPairingPayload
    ) async throws -> (hello: RemoteHello, host: String, port: Int, result: PairConfirmResult) {
        let candidates = payload.publicHost.isEmpty ? [payload.host] : [payload.publicHost, payload.host]
        var connectedHost = payload.host
        var probedHello: RemoteHello?
        var lastError: Error?
        for candidate in candidates {
            do {
                let h = try await probeHello(host: candidate, port: payload.port, timeoutSeconds: 5.0, targetDeviceId: payload.deviceId.isEmpty ? nil : payload.deviceId)
                probedHello = h
                connectedHost = candidate
                break
            } catch {
                lastError = error
            }
        }
        guard let hello = probedHello else {
            throw lastError ?? HandClientError.connectionFailed("无法连接 \(payload.host):\(payload.port)")
        }
        if hello.displayName.lowercased() == "agy" {
            return (hello, connectedHost, payload.port, .failed(reason: "agy 是 Agent，不得登记为设备。请在 Agent 页面添加。"))
        }
        if hello.fingerprintSha256.lowercased() != payload.fingerprintSha256.lowercased() {
            return (hello, connectedHost, payload.port, .failed(reason: "安全校验失败：远端设备公钥指纹与配对二维码不符，已拒绝连接。"))
        }
        if !payload.deviceId.isEmpty && hello.deviceId != payload.deviceId {
            return (hello, connectedHost, payload.port, .failed(reason: "安全校验失败：远端设备 ID（\(hello.deviceId)）与配对链接（\(payload.deviceId)）不一致。"))
        }
        let confirmResult = try await sendPairConfirm(
            host: connectedHost,
            port: payload.port,
            hello: hello,
            code: payload.code
        )
        return (hello, connectedHost, payload.port, confirmResult)
    }

    /// 局域网快速发现（UDP 广播发现 + 并发探测已知地址，严格去重与地址更新）
    public func discoverLanDevices(knownHosts: [String] = ["127.0.0.1"]) async -> [DiscoveredPeer] {
        let udpPeers = await HandDiscovery().discover(timeout: 2.0)

        var targets: [(host: String, port: Int)] = []
        var seenEndpoints: Set<String> = []
        for p in udpPeers {
            let key = "\(p.host):\(p.port)"
            if seenEndpoints.insert(key).inserted {
                targets.append((p.host, p.port))
            }
        }
        for h in knownHosts {
            let clean = h.trimmingCharacters(in: .whitespacesAndNewlines)
            if clean.isEmpty { continue }
            let key = "\(clean):18743"
            if seenEndpoints.insert(key).inserted {
                targets.append((clean, 18743))
            }
        }

        var results: [DiscoveredPeer] = []
        await withTaskGroup(of: DiscoveredPeer?.self) { group in
            for target in targets {
                group.addTask {
                    guard let hello = try? await self.probeHello(host: target.host, port: target.port, timeoutSeconds: 2.0) else {
                        return nil
                    }
                    return DiscoveredPeer(
                        deviceId: hello.deviceId,
                        displayName: hello.displayName,
                        host: target.host,
                        port: target.port,
                        fingerprintSha256: hello.fingerprintSha256,
                        agents: hello.agents,
                        clientStatus: hello.clientStatus
                    )
                }
            }
            for await item in group {
                if let peer = item {
                    if let existingIdx = results.firstIndex(where: { $0.deviceId == peer.deviceId }) {
                        // 同一设备多个 IP 响应时，优先保留 APPROVED 或非 loopback 地址
                        if results[existingIdx].clientStatus != "APPROVED" && peer.clientStatus == "APPROVED" {
                            results[existingIdx] = peer
                        } else if results[existingIdx].host == "127.0.0.1" && peer.host != "127.0.0.1" {
                            results[existingIdx] = peer
                        }
                    } else {
                        results.append(peer)
                    }
                }
            }
        }
        // UDP 广播已发现但 TCP 探测超时的设备也保留展示，不丢失
        for udpPeer in udpPeers {
            if !results.contains(where: { $0.deviceId == udpPeer.deviceId }) {
                results.append(udpPeer)
            }
        }
        return results
    }
}

// MARK: - 真实跨设备工具调用引擎 (HandCrossDeviceToolRegistry)

public final class HandCrossDeviceToolRegistry: ToolRegistry, @unchecked Sendable {
    public let host: String
    public let port: Int
    public let targetDeviceId: String
    public let agentId: String
    public let defaultFolder: String

    public init(
        host: String,
        port: Int = 18743,
        targetDeviceId: String,
        agentId: String = "",
        defaultFolder: String = ""
    ) {
        self.host = host
        self.port = port
        self.targetDeviceId = targetDeviceId
        self.agentId = agentId
        self.defaultFolder = defaultFolder
    }

    public var workspaceRoot: String? { defaultFolder }

    public func toolsForCapabilities(_ capabilities: BrainCapabilities?, authorizedTools: Set<String>) -> [ToolDef] {
        return [
            ToolDef(name: "list_files", description: "列出远程工作区指定目录下的文件和子目录", inputSchema: [
                "path": .string("相对工作区的子目录路径，传空表示工作区根目录")
            ]),
            ToolDef(name: "read_file", description: "读取远程工作区指定文件的纯文本内容", inputSchema: [
                "path": .string("相对工作区的文件路径")
            ]),
            ToolDef(name: "write_file", description: "向远程工作区指定文件写入内容", inputSchema: [
                "path": .string("相对工作区的文件路径"),
                "content": .string("待写入的文本内容")
            ]),
            ToolDef(name: "run_command", description: "在远程设备的工作区中执行命令", inputSchema: [
                "command": .string("待执行的命令字符串")
            ])
        ]
    }

    public func gitHostToolsFor(project: Project?, location: ProjectLocation?) -> [ToolDef] { [] }

    public func allToolNames() -> Set<String> {
        ["list_files", "read_file", "write_file", "run_command", "list", "read", "write", "run"]
    }

    public func validateOnly(_ action: BrainAction, _ context: ToolContext) -> ToolOutcome? {
        guard allToolNames().contains(action.tool) else {
            return ToolOutcome(ok: false, summary: "未知工具 \(action.tool)", errorCode: "unknown_tool")
        }
        return nil
    }

    public func execute(_ action: BrainAction, _ context: ToolContext, stopped: @escaping () -> Bool) async throws -> ToolOutcome {
        if stopped() {
            return ToolOutcome(ok: false, summary: "操作已被用户终止", errorCode: "stopped")
        }
        let folder = defaultFolder

        func normalizeRelativePath(_ p: String) -> String {
            var path = p.trimmingCharacters(in: .whitespacesAndNewlines)
            if path == "." || path == "./" { return "" }
            if path.hasPrefix(folder) {
                path = String(path.dropFirst(folder.count))
                while path.hasPrefix("/") { path.removeFirst() }
            }
            if path.hasPrefix("./") {
                path = String(path.dropFirst(2))
            }
            return path
        }

        do {
            switch action.tool {
            case "list_files", "list":
                let rawRelPath = action.args["path"]?.stringValue ?? ""
                let relPath = normalizeRelativePath(rawRelPath)
                let entries = try await HandClient.shared.listDirectory(host: host, port: port, targetDeviceId: targetDeviceId, folder: folder, agentId: agentId, path: relPath)
                let names = entries.map { "\($0.isDir ? "[DIR] " : "")\($0.name)" }.joined(separator: "\n")
                return ToolOutcome(ok: true, summary: "获取到 \(entries.count) 个条目", data: names)

            case "read_file", "read":
                guard let rawRelPath = action.args["path"]?.stringValue, !rawRelPath.isEmpty else {
                    return ToolOutcome(ok: false, summary: "缺少文件路径", errorCode: "missing_path")
                }
                let relPath = normalizeRelativePath(rawRelPath)
                let content = try await HandClient.shared.readFile(host: host, port: port, targetDeviceId: targetDeviceId, folder: folder, agentId: agentId, path: relPath)
                return ToolOutcome(ok: true, summary: "成功读取 \(relPath) (\(content.count) 字符)", data: content)

            case "write_file", "write":
                guard let rawRelPath = action.args["path"]?.stringValue, !rawRelPath.isEmpty else {
                    return ToolOutcome(ok: false, summary: "缺少写入路径", errorCode: "missing_path")
                }
                let relPath = normalizeRelativePath(rawRelPath)
                let content = action.args["content"]?.stringValue ?? ""
                let resultMsg = try await HandClient.shared.writeFile(host: host, port: port, targetDeviceId: targetDeviceId, folder: folder, agentId: agentId, path: relPath, content: content)
                return ToolOutcome(ok: true, summary: "已写入 \(relPath): \(resultMsg)", data: resultMsg)

            case "run_command", "run":
                let prompt = action.args["command"]?.stringValue ?? action.args["prompt"]?.stringValue ?? ""
                let output = try await HandClient.shared.runAgent(host: host, port: port, targetDeviceId: targetDeviceId, folder: folder, agentId: agentId, prompt: prompt, timeoutSeconds: 60.0) { _ in }
                return ToolOutcome(ok: true, summary: "命令执行完成", data: output)

            default:
                return ToolOutcome(ok: false, summary: "不支持的跨设备工具: \(action.tool)", errorCode: "unsupported_tool")
            }
        } catch {
            return ToolOutcome(ok: false, summary: "跨设备工具执行失败: \(error.localizedDescription)", errorCode: "tool_execution_failed")
        }
    }

    public func isReadOnlyExtensionTool(_ name: String) -> Bool {
        name == "list_files" || name == "read_file" || name == "list" || name == "read"
    }
}

// MARK: - 设备控制纯逻辑（截图 / 点击 / 状态，与安卓 DeviceControlLogic 同口径）

/// 数据来自 Hand device_admin 动作（screen_capture / screen_click /
/// device_status）的回包 args（[String: String]）。只做可单测的换算与
/// 摘要，不触网、不碰 View；失败由调用方原样显示服务端错误。
public enum DeviceControlLogic {

    /// scaledToFit 显示时图片在容器内的实际矩形（letterbox 后）。
    /// 任一尺寸非正返回 nil。
    public static func displayedImageRect(
        viewWidth: Double,
        viewHeight: Double,
        imageWidth: Int,
        imageHeight: Int
    ) -> (left: Double, top: Double, width: Double, height: Double)? {
        guard viewWidth > 0, viewHeight > 0, imageWidth > 0, imageHeight > 0 else {
            return nil
        }
        let scale = min(viewWidth / Double(imageWidth), viewHeight / Double(imageHeight))
        let width = Double(imageWidth) * scale
        let height = Double(imageHeight) * scale
        return ((viewWidth - width) / 2.0, (viewHeight - height) / 2.0, width, height)
    }

    /// 用户点在显示图上的位置 → 原图坐标（screen_click 的 x/y）。
    /// 点在 letterbox 空白处、或尺寸无效时返回 nil（不发点击）；
    /// 贴边点钳到 [0, imageWidth-1] × [0, imageHeight-1]。
    public static func mapTapToImageCoords(
        tapX: Double,
        tapY: Double,
        viewWidth: Double,
        viewHeight: Double,
        imageWidth: Int,
        imageHeight: Int
    ) -> (x: Int, y: Int)? {
        guard let rect = displayedImageRect(
            viewWidth: viewWidth,
            viewHeight: viewHeight,
            imageWidth: imageWidth,
            imageHeight: imageHeight
        ) else {
            return nil
        }
        guard tapX >= rect.left, tapX <= rect.left + rect.width,
              tapY >= rect.top, tapY <= rect.top + rect.height else {
            return nil
        }
        let x = min(max(Int(((tapX - rect.left) / rect.width * Double(imageWidth)).rounded(.down)), 0), imageWidth - 1)
        let y = min(max(Int(((tapY - rect.top) / rect.height * Double(imageHeight)).rounded(.down)), 0), imageHeight - 1)
        return (x, y)
    }

    /// screen_capture 回包里的 PNG base64。format 存在且不是 png、
    /// 或 image_b64 缺失/为空时返回 nil（调用方如实报错，不假装有图）。
    public static func screenshotBase64(args: [String: String]) -> String? {
        let format = args["format"]?.trimmingCharacters(in: .whitespaces).lowercased() ?? ""
        if !format.isEmpty && format != "png" { return nil }
        let b64 = args["image_b64"]?.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
        return b64.isEmpty ? nil : b64
    }

    /// device_status 回包摘要：只列已知字段，缺哪个就不写哪个。
    public static func deviceStatusSummary(args: [String: String]) -> String {
        var lines: [String] = []
        if let v = args["display_name"], !v.isEmpty { lines.append("设备：\(v)") }
        if let v = args["platform"], !v.isEmpty { lines.append("平台：\(v)") }
        if let v = args["hand_version"], !v.isEmpty { lines.append("Hand 版本：\(v)") }
        if let v = args["uptime_seconds"], let seconds = Double(v) {
            lines.append("运行时长：\(formatUptime(seconds: seconds))")
        }
        if let v = args["agents_count"], !v.isEmpty { lines.append("Agent 数：\(v)") }
        switch args["gui_available"]?.trimmingCharacters(in: .whitespaces).lowercased() {
        case "true": lines.append("屏幕控制：可用")
        case "false": lines.append("屏幕控制：不可用（该设备无 GUI 后端）")
        default: break
        }
        if let v = args["events_pending"], !v.isEmpty { lines.append("待处理事件：\(v)") }
        return lines.isEmpty ? "服务端未返回状态字段。" : lines.joined(separator: "\n")
    }

    /// 秒 → 「1 小时 2 分 3 秒」式短文案；负数按 0 处理。
    public static func formatUptime(seconds: Double) -> String {
        let total = max(Int64(seconds), 0)
        let hours = total / 3600
        let minutes = (total % 3600) / 60
        let secs = total % 60
        if hours > 0 { return "\(hours) 小时 \(minutes) 分 \(secs) 秒" }
        if minutes > 0 { return "\(minutes) 分 \(secs) 秒" }
        return "\(secs) 秒"
    }
}

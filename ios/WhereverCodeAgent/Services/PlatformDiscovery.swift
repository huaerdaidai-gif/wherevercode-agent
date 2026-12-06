// WhereverCode Agent — iOS
// LAN discovery: find WhereverCode platforms on the same Wi-Fi by UDP
// broadcast, so the user taps a platform instead of typing an address.
// The probe and the answer carry no secret; connecting still needs a
// one-time pairing code redeemed at /api/open/v1/pairing/redeem.
// Contract (platform DiscoveryResponder, same version): UDP 48765,
// probe "WHEREVERCODE-DISCOVER/1", answer JSON
// {"type":"wherevercode-platform","version":1,"name":...,
//  "base_url":"http://<lan-ip>:<port>","requires_pairing":true}.
import Foundation

public struct DiscoveredPlatform: Identifiable, Equatable {
    public let name: String
    public let baseURLString: String
    public let requiresPairing: Bool
    public var id: String { baseURLString }
    public init(name: String, baseURLString: String, requiresPairing: Bool) {
        self.name = name
        self.baseURLString = baseURLString
        self.requiresPairing = requiresPairing
    }
}

public struct PlatformDiscovery {
    public static let discoveryPort: UInt16 = 48765
    public static let probe = "WHEREVERCODE-DISCOVER/1"

    public init() {}

    /// Validate one discovery answer. The address must pass the same
    /// validation as a typed address (http only for LAN, https otherwise).
    public static func parseResponse(_ data: Data) -> DiscoveredPlatform? {
        guard let obj = try? JSONSerialization.jsonObject(with: data) as? [String: Any],
              obj["type"] as? String == "wherevercode-platform",
              obj["version"] as? Int == 1,
              let name = obj["name"] as? String, !name.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty,
              let base = obj["base_url"] as? String,
              AppSettings(platformBaseURLString: base).validatedBaseURL != nil else { return nil }
        return DiscoveredPlatform(name: name, baseURLString: base,
                                  requiresPairing: (obj["requires_pairing"] as? Bool) ?? true)
    }

    /// Broadcast the probe and collect answers until `timeout` passes.
    /// `hosts` defaults to the LAN broadcast address; tests pass 127.0.0.1.
    public func discover(timeout: TimeInterval = 2.0, hosts: [String] = ["255.255.255.255"], port: UInt16 = Self.discoveryPort) async -> [DiscoveredPlatform] {
        await Task.detached(priority: .userInitiated) {
            Self.discoverSync(timeout: timeout, hosts: hosts, port: port)
        }.value
    }

    static func discoverSync(timeout: TimeInterval, hosts: [String], port: UInt16) -> [DiscoveredPlatform] {
        let fd = socket(AF_INET, SOCK_DGRAM, IPPROTO_UDP)
        guard fd >= 0 else { return [] }
        defer { close(fd) }
        var broadcast: Int32 = 1
        setsockopt(fd, SOL_SOCKET, SO_BROADCAST, &broadcast, socklen_t(MemoryLayout<Int32>.size))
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
        var found: [DiscoveredPlatform] = []
        let deadline = Date().addingTimeInterval(timeout)
        var buffer = [UInt8](repeating: 0, count: 4096)
        while Date() < deadline {
            let n = recvfrom(fd, &buffer, buffer.count, 0, nil, nil)
            if n > 0, let platform = parseResponse(Data(buffer[0..<n])) {
                if !found.contains(platform) { found.append(platform) }
            }
        }
        return found
    }
}

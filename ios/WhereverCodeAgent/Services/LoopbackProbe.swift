import Foundation
import Network

/// iOS screen-leg external-loopback spike probe (Funk approved 2026-12-27).
/// Step 1 only: verify TCP reachability of the loopback address that the
/// external proxy tunnel reflects back to this device (10.7.0.1).
/// Pairing / screenshot / HID come after reachability is proven on device.
/// No pairing material is created or stored here.
public enum LoopbackProbe {
    public static let loopbackHost = "10.7.0.1"
    /// lockdown (62078) is the classic usbmux/lockdown port; RSD uses a
    /// dynamic port announced over Bonjour, probed in a later step.
    public static let candidatePorts: [UInt16] = [62078]

    public static func probe(host: String = loopbackHost,
                             ports: [UInt16] = candidatePorts,
                             timeout: TimeInterval = 5) async -> [String] {
        var results: [String] = []
        for port in ports {
            let ok = await tcpConnect(host: host, port: port, timeout: timeout)
            results.append("\(host):\(port) \(ok ? "reachable" : "unreachable")")
        }
        return results
    }

    static func tcpConnect(host: String, port: UInt16, timeout: TimeInterval) async -> Bool {
        await withCheckedContinuation { continuation in
            let connection = NWConnection(
                host: NWEndpoint.Host(host),
                port: NWEndpoint.Port(rawValue: port)!,
                using: .tcp)
            var finished = false
            let finish: (Bool) -> Void = { value in
                if finished { return }
                finished = true
                connection.cancel()
                continuation.resume(returning: value)
            }
            connection.stateUpdateHandler = { state in
                switch state {
                case .ready: finish(true)
                case .failed, .cancelled: finish(false)
                default: break
                }
            }
            connection.start(queue: .global(qos: .userInitiated))
            DispatchQueue.global().asyncAfter(deadline: .now() + timeout) {
                finish(false)
            }
        }
    }
}

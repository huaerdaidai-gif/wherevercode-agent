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
            let ok = await probeOne(host: host, port: port, timeout: timeout)
            results.append("\(host):\(port) \(ok ? "reachable" : "unreachable")")
        }
        return results
    }

    /// Production TCP entry for the Rust runtime block: when the
    /// wiring registered `tcpProbe`, the Rust TCP transport does
    /// a connect-only reachability check — no application payload
    /// is injected into the probed service. `.rust(true)` is
    /// reachable; `.failed` records the fallback and the legacy
    /// NWConnection path below decides; `.unavailable`/no hook
    /// runs the legacy path directly (Rust not started).
    static func probeOne(host: String, port: UInt16,
                         timeout: TimeInterval) async -> Bool {
        if let tcpProbe = RustRuntimeBridge.hooks.tcpProbe {
            switch tcpProbe("\(host):\(port)") {
            case .rust(true):
                return true
            case .rust(false):
                return false
            case .failed(let code):
                RustRuntimeBridge.recordFallback(code: code)
            case .unavailable:
                break
            }
        }
        return await tcpConnect(host: host, port: port, timeout: timeout)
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

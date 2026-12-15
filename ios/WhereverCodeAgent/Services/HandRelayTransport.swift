import Foundation
import CryptoKit

/// TCP 出站中继客户端（协议见 server/RELAY_PROTOCOL.md，与安卓 RelayTransport 同版）。
/// 控制端连中继、挑战应答注册（令牌不上网）、DATA 帧透传密封负载。
public enum HandRelayTransport {
    public struct RelayError: Error, CustomStringConvertible {
        public let description: String
        public var isAuth: Bool = false
    }

    private static let kindRegister: UInt8 = 1
    private static let kindRegistered: UInt8 = 2
    private static let kindData: UInt8 = 3
    private static let kindError: UInt8 = 6
    private static let kindChallenge: UInt8 = 7
    private static let kindProof: UInt8 = 8

    /// 一条经中继的帧通道：send 发一帧负载，receive 收一帧负载。
    public final class Channel: HandFrameTransport {
        private let input: InputStream
        private let output: OutputStream
        private let lock = NSLock()
        private var closedFlag = false
        private var readTimeoutSeconds: Double = 180
        private var heartbeat: DispatchSourceTimer?
        init(input: InputStream, output: OutputStream) {
            self.input = input; self.output = output
        }
        public func writeFrame(_ payload: Data) throws {
            lock.lock(); defer { lock.unlock() }
            try HandRelayTransport.writeFrame(output, kind: HandRelayTransport.kindData, body: payload)
        }
        public func readFrame() throws -> Data {
            while true {
                let (kind, body) = try HandRelayTransport.readFrame(input, timeoutSeconds: readTimeoutSeconds)
                if kind == HandRelayTransport.kindData { return body }
                if kind == 5 { continue } // PONG 心跳回包
                if kind == HandRelayTransport.kindError {
                    throw RelayError(description: "中继错误：\(String(data: body, encoding: .utf8) ?? "")")
                }
            }
        }
        public func setReadTimeout(_ seconds: Double) { readTimeoutSeconds = seconds }
        public func close() {
            lock.lock(); let already = closedFlag; closedFlag = true; lock.unlock()
            heartbeat?.cancel(); heartbeat = nil
            if !already { input.close(); output.close() }
        }
        func startHeartbeat() {
            let timer = DispatchSource.makeTimerSource(queue: .global(qos: .utility))
            timer.schedule(deadline: .now() + 25, repeating: 25)
            timer.setEventHandler { [weak self] in
                guard let self else { return }
                self.lock.lock(); defer { self.lock.unlock() }
                if self.closedFlag { return }
                try? HandRelayTransport.writeFrame(self.output, kind: 4, body: Data())
            }
            timer.resume()
            heartbeat = timer
        }
    }

    public static func connect(relayAddress: String, secret: String,
                               ownDeviceId: String, targetDeviceId: String) throws -> Channel {
        let parts = relayAddress.split(separator: ":", maxSplits: 1)
        guard parts.count == 2, let port = Int(parts[1]), (1...65535).contains(port) else {
            throw RelayError(description: "中继地址不合法（\(relayAddress)）：应为 host:port")
        }
        var input: InputStream?
        var output: OutputStream?
        Stream.getStreamsToHost(withName: String(parts[0]), port: port,
                                inputStream: &input, outputStream: &output)
        guard let input, let output else {
            throw RelayError(description: "中继连接失败 \(relayAddress)")
        }
        input.open(); output.open()
        let reg: [String: Any] = ["role": "control", "device_id": ownDeviceId,
                                  "target_device_id": targetDeviceId]
        let regData = try JSONSerialization.data(withJSONObject: reg)
        try writeFrame(output, kind: kindRegister, body: regData)
        var frame = try readFrame(input)
        if frame.0 == kindChallenge {
            var msg = frame.1
            msg.append(Data("|control|\(ownDeviceId)|\(targetDeviceId)".utf8))
            let key = SymmetricKey(data: Data(secret.utf8))
            let mac = HMAC<SHA256>.authenticationCode(for: msg, using: key)
            let proof = mac.map { String(format: "%02x", $0) }.joined()
            try writeFrame(output, kind: kindProof, body: Data(proof.utf8))
            frame = try readFrame(input)
        }
        if frame.0 == kindError {
            throw RelayError(description: "中继拒绝注册（鉴权/身份错误，不回落）：\(String(data: frame.1, encoding: .utf8) ?? "")", isAuth: true)
        }
        guard frame.0 == kindRegistered else {
            throw RelayError(description: "中继注册回包异常 kind=\(frame.0)")
        }
        if let obj = try? JSONSerialization.jsonObject(with: frame.1) as? [String: Any],
           (obj["target_present"] as? Bool) != true {
            throw RelayError(description: "目标设备未在中继注册（Hand 未出站连接）", isAuth: true)
        }
        let channel = Channel(input: input, output: output)
        channel.startHeartbeat()
        return channel
    }

    private static func writeFrame(_ output: OutputStream, kind: UInt8, body: Data) throws {
        let len = body.count + 1
        guard len <= 4 * 1024 * 1024 + 1024 else {
            throw RelayError(description: "中继发送帧超限 \(len)")
        }
        var frame = Data([UInt8((len >> 24) & 0xff), UInt8((len >> 16) & 0xff),
                          UInt8((len >> 8) & 0xff), UInt8(len & 0xff), kind])
        frame.append(body)
        var sent = 0
        while sent < frame.count {
            let written = frame.withUnsafeBytes {
                output.write($0.baseAddress!.advanced(by: sent), maxLength: frame.count - sent)
            }
            guard written > 0 else { throw RelayError(description: "中继写入失败") }
            sent += written
        }
    }

    private static func readFrame(_ input: InputStream,
                                  timeoutSeconds: Double = 15) throws -> (UInt8, Data) {
        let deadline = Date().addingTimeInterval(timeoutSeconds)
        let header = try readExact(input, 4, deadline: deadline)
        let len = (Int(header[0]) << 24) | (Int(header[1]) << 16) | (Int(header[2]) << 8) | Int(header[3])
        guard len >= 1, len <= 4 * 1024 * 1024 + 1024 else {
            throw RelayError(description: "中继帧长异常 \(len)")
        }
        let body = try readExact(input, len, deadline: deadline)
        return (body[0], body.subdata(in: 1..<body.count))
    }

    private static func readExact(_ input: InputStream, _ n: Int,
                                  deadline: Date) throws -> Data {
        var buf = Data(count: n)
        var got = 0
        while got < n {
            while !input.hasBytesAvailable {
                if Date() >= deadline {
                    throw RelayError(description: "中继读取超时")
                }
                Thread.sleep(forTimeInterval: 0.05)
            }
            let r = buf.withUnsafeMutableBytes {
                input.read($0.baseAddress!.advanced(by: got), maxLength: n - got)
            }
            guard r > 0 else { throw RelayError(description: "中继连接关闭") }
            got += r
        }
        return buf
    }
}


/// TCP 中继配置：地址存 UserDefaults，令牌存 Keychain（与 NAT 中继同级）。
public enum HandTcpRelayConfigStore {
    private static let addressKey = "hand.tcp.relay.address"
    private static let secretAccount = "hand.tcp.relay.shared_secret"
    public static func load() -> (address: String, secret: String)? {
        guard let address = UserDefaults.standard.string(forKey: addressKey),
              !address.isEmpty else { return nil }
        let store = KeychainStore(service: "wherevercode.agent", account: secretAccount)
        guard let secret = try? store.loadToken(), !secret.isEmpty else { return nil }
        return (address, secret)
    }
    public static func save(address: String, secret: String) throws {
        UserDefaults.standard.set(address, forKey: addressKey)
        let store = KeychainStore(service: "wherevercode.agent", account: secretAccount)
        try store.saveToken(secret)
    }
}

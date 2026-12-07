// WhereverCode Agent — iOS
// Pairing: parse pairing payloads and redeem a one-time pairing code.
import Foundation

public struct PairingPayload: Equatable {
    public let baseURLString: String
    public let code: String
    public init(baseURLString: String, code: String) {
        self.baseURLString = baseURLString
        self.code = code
    }

    public static func parse(_ raw: String) -> PairingPayload? {
        let trimmed = raw.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty else { return nil }
        if trimmed.hasPrefix("{") {
            guard let data = trimmed.data(using: .utf8),
                  let obj = try? JSONSerialization.jsonObject(with: data) as? [String: Any],
                  let base = obj["base_url"] as? String,
                  let code = obj["code"] as? String else { return nil }
            return validated(base: base, code: code)
        }
        guard let comps = URLComponents(string: trimmed),
              comps.scheme == "wherevercode", comps.host == "pair",
              let items = comps.queryItems else { return nil }
        var u: String?; var c: String?
        for item in items {
            if item.name == "u" { u = item.value }
            if item.name == "c" { c = item.value }
        }
        guard let encoded = u, let code = c,
              let decodedData = base64URLDecode(encoded),
              let base = String(data: decodedData, encoding: .utf8) else { return nil }
        return validated(base: base, code: code)
    }

    private static func validated(base: String, code: String) -> PairingPayload? {
        let b = base.trimmingCharacters(in: .whitespacesAndNewlines)
        let c = code.trimmingCharacters(in: .whitespacesAndNewlines)
        guard c.hasPrefix("v5pair_") else { return nil }
        guard AppSettings(platformBaseURLString: b).validatedBaseURL != nil else { return nil }
        return PairingPayload(baseURLString: b, code: c)
    }

    public static func base64URLDecode(_ s: String) -> Data? {
        var str = s.replacingOccurrences(of: "-", with: "+").replacingOccurrences(of: "_", with: "/")
        let rem = str.count % 4
        if rem > 0 { str += String(repeating: "=", count: 4 - rem) }
        return Data(base64Encoded: str)
    }
}

/// Pairing-code input validation (typed code, not scanned/pasted link).
/// Returns a plain-language error, or nil when the code looks usable.
public enum PairingCodeInput {
    public static func validate(_ code: String) -> String? {
        let c = code.trimmingCharacters(in: .whitespacesAndNewlines)
        if c.isEmpty { return "请先输入配对码。" }
        if !c.hasPrefix("v5pair_") { return "配对码格式不对：应以 v5pair_ 开头，请向管理员确认。" }
        return nil
    }
}

public struct PairingError: Error, Equatable {
    public let message: String
    public init(message: String) { self.message = message }
}

public struct PairingRedeemClient {
    private let session: URLSession
    public init(session: URLSession = .shared) { self.session = session }

    public func redeem(baseURLString: String, code: String) async -> Result<(token: String, agentId: String), PairingError> {
        guard let base = AppSettings(platformBaseURLString: baseURLString).validatedBaseURL else {
            return .failure(PairingError(message: "平台地址无效，请检查配对链接后重试。"))
        }
        let url = base.appendingPathComponent("api/open/v1/pairing/redeem")
        var request = URLRequest(url: url)
        request.httpMethod = "POST"
        request.setValue("application/json", forHTTPHeaderField: "Content-Type")
        request.setValue("application/json", forHTTPHeaderField: "Accept")
        request.setValue(McpClient.userAgent, forHTTPHeaderField: "User-Agent")
        request.timeoutInterval = 30
        request.httpBody = try? JSONSerialization.data(withJSONObject: ["code": code])
        let data: Data; let response: URLResponse
        do {
            (data, response) = try await session.data(for: request)
        } catch {
            return .failure(PairingError(message: "连接平台失败，请检查网络后重试。"))
        }
        let status = (response as? HTTPURLResponse)?.statusCode ?? 0
        let json = (try? JSONSerialization.jsonObject(with: data)) as? [String: Any]
        if status == 200, let json, (json["ok"] as? Bool) == true,
           let tok = json["token"] as? String, !tok.isEmpty {
            let agentId = (json["agent_id"] as? String) ?? ""
            return .success((token: tok, agentId: agentId))
        }
        if let msg = json?["message"] as? String, !msg.isEmpty {
            return .failure(PairingError(message: msg))
        }
        switch status {
        case 404:
            return .failure(PairingError(message: "配对码无效或已被使用，去找管理员要一个新的。"))
        case 410:
            return .failure(PairingError(message: "配对码已过期，请让管理员重新生成。"))
        default:
            return .failure(PairingError(message: "连接平台失败，请检查网络后重试。"))
        }
    }
}

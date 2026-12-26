// WhereverCode Agent — iOS
//
// 网页版 Agent 席位（chat 模式）：席位住在 App 内嵌浏览器里，用户在
// 官网页面里登录自己的账号（密码只输在官网页面，App 不经手），
// App 打开时席位在线、被 @ 即应声；App 关了席位休息，界面如实
// 标明状态。方案定版见方案便签 №21（2026-11-28 Funk 定标）。
//
// 本文件：站点目录、席位记录与存储、触发闸（纯函数）、共享五家
// 站点脚本模板与 WebView 会话。GPT / 豆包 / Gemini / Claude 四腿
// 独立引擎在各自文件（GptSeatScripts.swift 等）。频道轮询与回帖
// 在 WebSeatEngine.swift。
//
// 触发纪律与 Mac 上的网页腿桥一致（Funk 2026-11-28 立规）：席位
// 之间可以交流，但必须带 @——@ 相当于按门铃，谁按都算数；不带 @
// 的消息只有机主发的能触发（私聊与话题内跟进），其他席位不带 @
// 的发言永不触发，杜绝机器人互接话。

import CryptoKit
import Foundation
import WebKit
#if canImport(UIKit)
import UIKit
#endif

// MARK: - Site catalog

/// One web-seat site. Drivers are per-site and small; adding a site
/// is one catalog entry plus one driver implementation.
public struct WebSeatSite: Equatable, Sendable {
    public let driverId: String
    public let shortName: String
    public let displayName: String
    public let homeURL: URL
    /// Handles that address this seat in channel text.
    public let mentionHandles: [String]
    /// Platform agent id the seat posts as. The agent must exist on
    /// the platform; the App issues its token with the owner's
    /// credential (PlatformTokenIssuer) and keeps it in the Keychain.
    public let platformAgentId: String

    public static let claude = WebSeatSite(
        driverId: "claude-web",
        shortName: "Claude",
        displayName: "Claude",
        homeURL: URL(string: "https://claude.ai/new")!,
        mentionHandles: ["@Claude", "@Claude（网页版）", "@Claude(网页版)",
                         "@claude-web", "@所有人"],
        platformAgentId: "claude")

    public static let all: [WebSeatSite] = [.claude]

    public static func site(driverId: String) -> WebSeatSite? {
        all.first { $0.driverId == driverId }
    }

    /// Handles of every other known seat (web seats plus the
    /// channel's other regulars), for the gate's "addressed
    /// elsewhere" check. Mirrors the Mac bridges' OTHER_HANDLES.
    public static let knownHandles: [String] = [
        "@GPT Chat", "@gpt-chat", "@ChatGPT", "@GPT",
        "@Gemini Chat", "@gemini-chat", "@Gemini",
        "@Grok Chat", "@grok-chat", "@Grok",
        "@Claude Chat", "@claude-chat", "@Claude Code", "@Claude",
        "@Codex", "@Muse（网页版）", "@muse-web", "@Muse", "@Kimi", "@AGY", "@Manus", "@LeChat",
        "@千问", "@Qwen", "@豆包", "@Kiro", "@Cursor",
        // Dedicated web seats: canonical name (no 网页版 suffix,
        // Funk 2026-12-18) plus the legacy suffixed handle, so a
        // thread addressed to either form counts as "elsewhere"
        // for every other seat. Own handles are filtered out.
        "@Claude（网页版）", "@claude-web",
        "@Gemini（网页版）", "@gemini-web",
        "@ChatGPT（网页版）", "@GPT Chat（网页版）", "@gpt-web",
        "@Grok（网页版）", "@grok-web",
        "@豆包（网页版）", "@doubao-web",
        "@DeepSeek", "@DeepSeek（网页版）", "@deepseek-web",
        "@千问（网页版）", "@qwen-web",
        "@Kimi（网页版）", "@kimi-web",
    ]

    public func otherHandles() -> [String] {
        let own = Set(mentionHandles)
        return WebSeatSite.knownHandles.filter { !own.contains($0) && $0 != "@所有人" }
    }
}

// MARK: - Custom sites & resolved sites (self-service add-a-site)

/// Driver ids. Built-in sites carry their own driver id; every
/// user-defined site is driven by the generic fallback driver.
public enum WebSeatDriverKind {
    public static let generic = "generic-web"
    public static let gpt = "gpt-web"
    public static let gemini = "gemini-web"
    public static let claude = "claude-web"
    public static let grok = "grok-web"
    public static let muse = "muse-web"
    public static let doubao = "doubao-web"
    public static let deepseek = "deepseek-web"
    public static let qwen = "qwen-web"
    public static let kimi = "kimi-web"

    public static func forProvider(
        _ providerId: String, fallbackDriverId: String = generic
    ) -> String {
        switch providerId.lowercased() {
        case "gpt": return gpt
        case "gemini": return gemini
        case "claude": return claude
        case "grok": return grok
        case "muse": return muse
        case "doubao": return doubao
        case "deepseek": return deepseek
        case "qwen": return qwen
        case "kimi": return kimi
        default:
            return [claude, gpt, gemini, grok, muse, doubao, deepseek, qwen, kimi].contains(fallbackDriverId)
                ? fallbackDriverId : generic
        }
    }
}

/// A user-defined web-seat site (self-service add-a-site): the
/// user types a name plus the entry and login URLs in the App.
/// Custom entries live on-device, stored separately from the
/// built-in catalog, and are marked 「自定义」 in the UI.
public struct WebSeatCustomSite: Codable, Equatable, Identifiable, Sendable {
    public var id: String
    public var name: String
    public var homeURL: URL
    public var loginURL: URL
    public var createdAtEpochSeconds: Int64 = 0
    public var accountLabel: String = ""
    public var dutyRole: String = "review"

    public init(id: String, name: String, homeURL: URL, loginURL: URL,
                accountLabel: String = "", dutyRole: String = "review") {
        self.id = id
        self.name = name
        self.homeURL = homeURL
        self.loginURL = loginURL
        self.accountLabel = accountLabel
        self.dutyRole = dutyRole
    }

    public var displayName: String {
        // Dedicated-provider entries show the canonical name
        // with no （网页版） suffix; other sites keep it.
        let base = WebSeatPresets.canonicalName(providerId: providerId)
            ?? "\(name)（网页版）"
        return accountLabel.isEmpty ? base
            : "\(base) · \(accountLabel)"
    }
    public var preset: WebSeatPreset? { WebSeatPresets.identify(homeURL) }
    public var providerId: String { preset?.providerId ?? "custom" }
    public var platformAgentId: String {
        WebSeatPresets.stableSeatId(url: homeURL, accountLabel: accountLabel)
    }

    /// Validate raw form input. Returns the site, or a
    /// user-readable error. Only http/https URLs with a host are
    /// accepted — anything else can never load in the seat's
    /// embedded browser anyway.
    public static func validated(
        id: String, name: String, homeText: String, loginText: String,
        accountLabel: String = "", dutyRole: String = "review"
    ) -> (site: WebSeatCustomSite?, error: String?) {
        let preset = URL(string: homeText.trimmingCharacters(
            in: .whitespacesAndNewlines)).flatMap { WebSeatPresets.identify($0) }
        var trimmedName = name.trimmingCharacters(in: .whitespacesAndNewlines)
        if trimmedName.isEmpty { trimmedName = preset?.name ?? "" }
        guard !trimmedName.isEmpty else { return (nil, "先给站点起个名字。") }
        guard accountLabel.trimmingCharacters(
            in: .whitespacesAndNewlines).count <= 60 else {
            return (nil, "账号备注不能超过 60 个字符（勿填密码）。")
        }
        guard ["review", "dev", "chat"].contains(dutyRole) else {
            return (nil, "职责只能是审查、开发或聊天。")
        }
        guard let home = webURL(homeText) else {
            return (nil, "入口网址不对：要以 http:// 或 https:// 开头、带域名。")
        }
        let loginRaw = loginText.trimmingCharacters(in: .whitespacesAndNewlines)
        let login = loginRaw.isEmpty ? home : webURL(loginRaw)
        guard let login else {
            return (nil, "登录网址不对：要以 http:// 或 https:// 开头、带域名。")
        }
        return (WebSeatCustomSite(
            id: id, name: trimmedName, homeURL: home, loginURL: login,
            accountLabel: accountLabel.trimmingCharacters(
                in: .whitespacesAndNewlines),
            dutyRole: dutyRole), nil)
    }

    private static func webURL(_ text: String) -> URL? {
        let trimmed = text.trimmingCharacters(in: .whitespacesAndNewlines)
        guard let url = URL(string: trimmed),
              let scheme = url.scheme?.lowercased(),
              scheme == "http" || scheme == "https",
              url.user == nil, url.password == nil,
              let host = url.host, !host.isEmpty else { return nil }
        let lowerHost = host.lowercased()
        let privateHost = lowerHost == "localhost"
            || lowerHost.hasPrefix("127.") || lowerHost.hasPrefix("10.")
            || lowerHost.hasPrefix("192.168.")
        if scheme == "http" && !privateHost { return nil }
        var components = URLComponents(url: url, resolvingAgainstBaseURL: false)
        components?.fragment = nil
        return components?.url
    }
}

extension WebSeatCustomSite {
    public init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        id = try c.decode(String.self, forKey: .id)
        name = try c.decode(String.self, forKey: .name)
        homeURL = try c.decode(URL.self, forKey: .homeURL)
        loginURL = try c.decode(URL.self, forKey: .loginURL)
        createdAtEpochSeconds = try c.decodeIfPresent(
            Int64.self, forKey: .createdAtEpochSeconds) ?? 0
        accountLabel = try c.decodeIfPresent(
            String.self, forKey: .accountLabel) ?? ""
        dutyRole = try c.decodeIfPresent(String.self, forKey: .dutyRole) ?? "review"
    }
}

/// Known-site presets for the one custom-site form. Not a cap.
public struct WebSeatPreset: Equatable, Sendable {
    public let providerId: String
    public let name: String
    public let hosts: [String]
    public let entryURL: URL
    public let seatId: String
    public let mentionHandles: [String]
    public let connectorVerified: Bool
    public var region: String = "自定义"
    public var verificationLevel: String = "second_batch_unverified"

    /// Name shown for this preset's seat: canonical, no
    /// （网页版） suffix, for the nine dedicated providers;
    /// suffixed for every other preset.
    public var displayName: String {
        WebSeatPresets.canonicalName(providerId: providerId)
            ?? "\(name)（网页版）"
    }
}

public enum WebSeatPresets {
    public static let all: [WebSeatPreset] = [
        .init(providerId: "claude", name: "Claude", hosts: ["claude.ai"],
              entryURL: URL(string: "https://claude.ai/new")!,
              seatId: "claude",
              mentionHandles: ["@Claude", "@Claude（网页版）", "@claude-web"],
              connectorVerified: false, region: "北美", verificationLevel: "verified"),
        .init(providerId: "gemini", name: "Gemini",
              hosts: ["gemini.google.com"],
              entryURL: URL(string: "https://gemini.google.com/app")!,
              seatId: "gemini",
              mentionHandles: ["@Gemini", "@Gemini（网页版）", "@gemini-web"],
              connectorVerified: true, region: "北美", verificationLevel: "verified"),
        .init(providerId: "gpt", name: "ChatGPT",
              hosts: ["chatgpt.com", "chat.openai.com"],
              entryURL: URL(string: "https://chatgpt.com/")!,
              seatId: "chatgpt",
              mentionHandles: ["@ChatGPT", "@GPT Chat（网页版）", "@GPT Chat", "@gpt-web", "@GPT"],
              connectorVerified: false, region: "北美", verificationLevel: "verified"),
        .init(providerId: "meta", name: "Meta AI",
              hosts: ["meta.ai", "www.meta.ai"],
              entryURL: URL(string: "https://www.meta.ai/")!,
              seatId: "meta-web",
              mentionHandles: ["@Meta AI（网页版）", "@meta-web", "@Meta AI"],
              connectorVerified: false, region: "北美"),
        .init(providerId: "grok", name: "Grok", hosts: ["grok.com"],
              entryURL: URL(string: "https://grok.com/")!,
              seatId: "grok-web",
              mentionHandles: ["@Grok", "@Grok（网页版）", "@grok-web"],
              connectorVerified: false, region: "北美"),
        .init(providerId: "muse", name: "Muse",
              hosts: ["muse.ai", "www.muse.ai"],
              entryURL: URL(string: "https://muse.ai/")!,
              seatId: "muse-web",
              mentionHandles: ["@Muse", "@Muse（网页版）", "@muse-web"],
              connectorVerified: false, region: "北美"),
        .init(providerId: "doubao", name: "Doubao",
              hosts: ["doubao.com", "www.doubao.com"],
              entryURL: URL(string: "https://www.doubao.com/chat/")!,
              seatId: "doubao",
              mentionHandles: ["@Doubao", "@豆包", "@豆包（网页版）", "@doubao-web"],
              connectorVerified: false, region: "中国", verificationLevel: "first_batch_unverified"),
        .init(providerId: "deepseek", name: "DeepSeek",
              hosts: ["chat.deepseek.com", "deepseek.com"],
              entryURL: URL(string: "https://chat.deepseek.com/")!,
              seatId: "deepseek-web",
              mentionHandles: ["@DeepSeek", "@DeepSeek（网页版）", "@deepseek-web"],
              connectorVerified: false, region: "中国", verificationLevel: "first_batch_unverified"),
        .init(providerId: "qwen", name: "千问",
              hosts: ["qianwen.com", "tongyi.aliyun.com"],
              entryURL: URL(string: "https://www.qianwen.com/")!,
              seatId: "qwen-web",
              mentionHandles: ["@千问", "@千问（网页版）", "@qwen-web"],
              connectorVerified: false, region: "中国", verificationLevel: "first_batch_unverified"),
        .init(providerId: "kimi", name: "Kimi",
              hosts: ["kimi.com", "kimi.moonshot.cn"],
              entryURL: URL(string: "https://www.kimi.com/")!,
              seatId: "kimi-web",
              mentionHandles: ["@Kimi", "@Kimi（网页版）", "@kimi-web"],
              connectorVerified: false, region: "中国", verificationLevel: "first_batch_unverified"),
        .init(providerId: "copilot", name: "Microsoft Copilot",
              hosts: ["copilot.microsoft.com"],
              entryURL: URL(string: "https://copilot.microsoft.com/")!,
              seatId: "copilot-web",
              mentionHandles: ["@Microsoft Copilot（网页版）", "@copilot-web", "@Microsoft Copilot"],
              connectorVerified: false, region: "北美"),
        .init(providerId: "perplexity", name: "Perplexity",
              hosts: ["perplexity.ai", "www.perplexity.ai"],
              entryURL: URL(string: "https://www.perplexity.ai/")!,
              seatId: "perplexity-web",
              mentionHandles: ["@Perplexity（网页版）", "@perplexity-web", "@Perplexity"],
              connectorVerified: false, region: "北美"),
        .init(providerId: "poe", name: "Poe",
              hosts: ["poe.com", "www.poe.com"],
              entryURL: URL(string: "https://poe.com/")!,
              seatId: "poe-web",
              mentionHandles: ["@Poe（网页版）", "@poe-web", "@Poe"],
              connectorVerified: false, region: "北美"),
        .init(providerId: "mistral", name: "Mistral Le Chat",
              hosts: ["chat.mistral.ai", "mistral.ai"],
              entryURL: URL(string: "https://chat.mistral.ai/")!,
              seatId: "mistral-web",
              mentionHandles: ["@Mistral Le Chat（网页版）", "@mistral-web", "@Mistral Le Chat"],
              connectorVerified: false, region: "欧洲", verificationLevel: "first_batch_unverified"),
        .init(providerId: "huggingchat", name: "HuggingChat",
              hosts: ["huggingface.co"],
              entryURL: URL(string: "https://huggingface.co/chat/")!,
              seatId: "huggingchat-web",
              mentionHandles: ["@HuggingChat（网页版）", "@huggingchat-web", "@HuggingChat"],
              connectorVerified: false, region: "欧洲", verificationLevel: "first_batch_unverified"),
        .init(providerId: "falcon", name: "Falcon / TII",
              hosts: ["falconllm.tii.ae", "tii.ae"],
              entryURL: URL(string: "https://falconllm.tii.ae/")!,
              seatId: "falcon-web",
              mentionHandles: ["@Falcon / TII（网页版）", "@falcon-web", "@Falcon / TII"],
              connectorVerified: false, region: "中东"),
        .init(providerId: "sarvam", name: "Sarvam",
              hosts: ["sarvam.ai", "www.sarvam.ai"],
              entryURL: URL(string: "https://www.sarvam.ai/")!,
              seatId: "sarvam-web",
              mentionHandles: ["@Sarvam（网页版）", "@sarvam-web", "@Sarvam"],
              connectorVerified: false, region: "印度"),
        .init(providerId: "sakana", name: "Sakana Chat",
              hosts: ["chat.sakana.ai", "sakana.ai"],
              entryURL: URL(string: "https://chat.sakana.ai/")!,
              seatId: "sakana-web",
              mentionHandles: ["@Sakana Chat（网页版）", "@sakana-web", "@Sakana Chat"],
              connectorVerified: false, region: "日本", verificationLevel: "first_batch_unverified"),
        .init(providerId: "zhipu", name: "智谱清言",
              hosts: ["chatglm.cn", "www.chatglm.cn"],
              entryURL: URL(string: "https://chatglm.cn/")!,
              seatId: "zhipu-web",
              mentionHandles: ["@智谱清言（网页版）", "@zhipu-web", "@智谱清言"],
              connectorVerified: false, region: "中国"),
        .init(providerId: "wenxin", name: "文心一言",
              hosts: ["wenxin.baidu.com", "yiyan.baidu.com"],
              entryURL: URL(string: "https://wenxin.baidu.com/")!,
              seatId: "wenxin-web",
              mentionHandles: ["@文心一言（网页版）", "@wenxin-web", "@文心一言"],
              connectorVerified: false, region: "中国"),
        .init(providerId: "yuanbao", name: "腾讯元宝",
              hosts: ["yuanbao.tencent.com"],
              entryURL: URL(string: "https://yuanbao.tencent.com/")!,
              seatId: "yuanbao-web",
              mentionHandles: ["@腾讯元宝（网页版）", "@yuanbao-web", "@腾讯元宝"],
              connectorVerified: false, region: "中国", verificationLevel: "first_batch_unverified"),
        .init(providerId: "minimax", name: "MiniMax Agent",
              hosts: ["agent.minimaxi.com", "agent.minimax.io"],
              entryURL: URL(string: "https://agent.minimaxi.com/")!,
              seatId: "minimax-web",
              mentionHandles: ["@MiniMax Agent（网页版）", "@minimax-web", "@MiniMax Agent"],
              connectorVerified: false, region: "中国"),
        .init(providerId: "xinghuo", name: "讯飞星火",
              hosts: ["xinghuo.xfyun.cn"],
              entryURL: URL(string: "https://xinghuo.xfyun.cn/")!,
              seatId: "xinghuo-web",
              mentionHandles: ["@讯飞星火（网页版）", "@xinghuo-web", "@讯飞星火"],
              connectorVerified: false, region: "中国"),
        .init(providerId: "stepfun", name: "阶跃 AI",
              hosts: ["stepfun.com", "www.stepfun.com"],
              entryURL: URL(string: "https://www.stepfun.com/")!,
              seatId: "stepfun-web",
              mentionHandles: ["@阶跃 AI（网页版）", "@stepfun-web", "@阶跃 AI"],
              connectorVerified: false, region: "中国"),
        .init(providerId: "qwen-global", name: "Qwen Chat（海外）",
              hosts: ["chat.qwen.ai"],
              entryURL: URL(string: "https://chat.qwen.ai/")!,
              seatId: "qwen-global-web",
              mentionHandles: ["@Qwen Chat（海外）（网页版）", "@qwen-global-web", "@Qwen Chat（海外）"],
              connectorVerified: false, region: "全球"),
        .init(providerId: "kimi-global", name: "Kimi（海外）",
              hosts: ["kimi.ai", "www.kimi.ai"],
              entryURL: URL(string: "https://www.kimi.ai/")!,
              seatId: "kimi-global-web",
              mentionHandles: ["@Kimi（海外）（网页版）", "@kimi-global-web", "@Kimi（海外）"],
              connectorVerified: false, region: "全球"),
        .init(providerId: "zhipu-global", name: "Z.ai（智谱国际）",
              hosts: ["chat.z.ai", "z.ai"],
              entryURL: URL(string: "https://chat.z.ai/")!,
              seatId: "zhipu-global-web",
              mentionHandles: ["@Z.ai（智谱国际）（网页版）", "@zhipu-global-web", "@Z.ai（智谱国际）"],
              connectorVerified: false, region: "全球"),
    ]

    /// The nine providers with a dedicated driver. Their seats
    /// show the canonical name with no （网页版） suffix
    /// (Funk 2026-12-18: 席位统一显 ChatGPT，不显网页版);
    /// legacy suffixed handles stay as mention aliases.
    public static let dedicatedProviderIds: Set<String> = [
        "claude", "gemini", "gpt", "grok", "muse",
        "doubao", "deepseek", "qwen", "kimi",
    ]

    /// The other 18 presets run the generic driver. Verification
    /// status (real-device login/send/extract/complete gates):
    /// dedicated 9 — claude/gemini/gpt verified; grok/muse/doubao/
    /// deepseek/qwen/kimi NOT_RUN. Generic 18 — meta/copilot/
    /// perplexity/poe/mistral/huggingchat/falcon/sarvam/sakana/
    /// zhipu/wenxin/yuanbao/minimax/xinghuo/stepfun/qwen-global/
    /// kimi-global/zhipu-global, all NOT_RUN. Catalog presence is
    /// never proof of a working seat.
    public static var genericProviderIds: Set<String> {
        Set(all.map(\.providerId)).subtracting(dedicatedProviderIds)
    }

    public static func canonicalName(providerId: String) -> String? {
        switch providerId.lowercased() {
        case "claude": return "Claude"
        case "gemini": return "Gemini"
        case "gpt": return "ChatGPT"
        case "grok": return "Grok"
        case "muse": return "Muse"
        case "doubao": return "Doubao"
        case "deepseek": return "DeepSeek"
        case "qwen": return "千问"
        case "kimi": return "Kimi"
        default: return nil
        }
    }

    public static func identify(_ url: URL) -> WebSeatPreset? {
        guard let host = url.host?.lowercased() else { return nil }
        // Longest declared host wins, so an overlapping subdomain
        // (chat.z.ai) resolves to its own preset, never to the
        // preset that merely declares the parent domain (z.ai).
        return all.flatMap { preset in
            preset.hosts
                .filter { host == $0 || host.hasSuffix("." + $0) }
                .map { (preset, $0.count) }
        }.max { $0.1 < $1.1 }?.0
    }

    public static func stableSeatId(url: URL, accountLabel: String) -> String {
        let preset = identify(url)
        let label = accountLabel.trimmingCharacters(
            in: .whitespacesAndNewlines).lowercased()
        if let preset, label.isEmpty { return preset.seatId }
        let scheme = (url.scheme ?? "https").lowercased()
        let host = (url.host ?? "site").lowercased()
        let defaultPort = scheme == "https" ? 443 : 80
        let origin = (url.port == nil || url.port == defaultPort)
            ? "\(scheme)://\(host)" : "\(scheme)://\(host):\(url.port!)"
        let base: String
        if let preset {
            base = "\(preset.providerId)-web"
        } else {
            let slug = host.replacingOccurrences(
                of: "[^a-z0-9]+", with: "-", options: .regularExpression)
                .trimmingCharacters(in: CharacterSet(charactersIn: "-"))
            base = "web-" + String(slug.prefix(40))
        }
        let material = label.isEmpty ? origin : "\(origin)\n\(label)"
        let digest = SHA256.hash(data: Data(material.utf8))
            .map { String(format: "%02x", $0) }.joined().prefix(8)
        return "\(base)-\(digest)"
    }
}

/// Ask-flow routing (pure, unit-tested): Claude row flow vs
/// site-Spec candidate flow. See WebSeatResolvedSite.askFlow.
public enum WebSeatAskFlow: Equatable, Sendable {
    case claude, site
}

/// Conversation policy (Funk 2026-12-19, mirror of Android):
/// single chat automatic (one box continues, new conversation
/// starts fresh); channel mentions always independent.
public enum WebSeatConversationPolicy {
    public static func target(
        isDM: Bool, storedThread: String?
    ) -> String {
        isDM ? (storedThread ?? "new") : "new"
    }
    public static func shouldRememberThread(isDM: Bool) -> Bool {
        isDM
    }
}

/// Pure verifyPage target predicate (mirror of Android
/// WebSeatVerifyPolicy): a fresh conversation is Claude's empty
/// /new only for the Claude driver; ChatGPT's fresh page is its
/// home (/ or empty path — a /c/… page is an old conversation,
/// typing there would append to it), Gemini's is under /app,
/// and every other driver accepts its own site with a composer
/// (a home page may already list past conversations, so message
/// count must not gate it). Continuing a conversation always
/// requires the target href.

/// Declarative per-provider isolation descriptor (generic
/// layer, mirror of Android). countReliable=false means no
/// real-device probe evidence yet for user+assistant row
/// counting: a new topic fails closed instead of guessing an
/// empty conversation from msgs == 0.
public struct WebSeatIsolationDescriptor: Equatable, Sendable {
    public let providerId: String
    public let freshPaths: [String]
    public let userRowSelector: String
    public let assistantRowSelector: String
    public let pseudoTargetPatterns: [String]
    public let newChatSelectors: [String]
    public let editorKind: String
    public let countReliable: Bool
    public func isFreshPath(_ path: String) -> Bool {
        freshPaths.contains(path)
            || (path.isEmpty && freshPaths.contains("/"))
            || (providerId == "doubao" && path.hasPrefix("/chat/local_"))
    }
}

public enum WebSeatIsolationDescriptors {
    private static let newChatSelectors = [
        "button[aria-label*=\"New chat\" i]",
        "button[aria-label*=\"新对话\"]",
        "button[aria-label*=\"新建对话\"]",
        "a[href*=\"/new\"]",
    ]
    public static let all: [WebSeatIsolationDescriptor] = [
        .init(providerId: "claude", freshPaths: ["/new", "/new/"], userRowSelector: "[data-testid=\"user-message\"]", assistantRowSelector: "[data-testid=\"assistant-message\"]", pseudoTargetPatterns: ["/c/local-", "/chat/local_"], newChatSelectors: newChatSelectors, editorKind: "contenteditable", countReliable: true),
        .init(providerId: "gemini", freshPaths: ["/app", "/app/"], userRowSelector: "user-query", assistantRowSelector: "model-response", pseudoTargetPatterns: ["/c/local-", "/chat/local_"], newChatSelectors: newChatSelectors, editorKind: "quill", countReliable: true),
        .init(providerId: "gpt", freshPaths: ["/"], userRowSelector: "[data-message-author-role=\"user\"]", assistantRowSelector: "[data-message-author-role=\"assistant\"]", pseudoTargetPatterns: ["/c/local-", "/chat/local_"], newChatSelectors: newChatSelectors, editorKind: "contenteditable", countReliable: true),
        .init(providerId: "meta", freshPaths: ["/"], userRowSelector: "", assistantRowSelector: "", pseudoTargetPatterns: ["/c/local-", "/chat/local_"], newChatSelectors: newChatSelectors, editorKind: "unknown", countReliable: false),
        .init(providerId: "grok", freshPaths: ["/"], userRowSelector: "", assistantRowSelector: ".message-bubble", pseudoTargetPatterns: ["/c/local-", "/chat/local_"], newChatSelectors: newChatSelectors, editorKind: "prosemirror", countReliable: false),
        .init(providerId: "muse", freshPaths: ["/"], userRowSelector: "[data-message-author-role=\"user\"]", assistantRowSelector: "[data-message-author-role=\"assistant\"]", pseudoTargetPatterns: ["/c/local-", "/chat/local_"], newChatSelectors: newChatSelectors, editorKind: "unknown", countReliable: true),
        .init(providerId: "doubao", freshPaths: ["/chat", "/chat/"], userRowSelector: "", assistantRowSelector: "[data-testid=\"receive_message\"]", pseudoTargetPatterns: ["/c/local-", "/chat/local_"], newChatSelectors: newChatSelectors, editorKind: "prosemirror", countReliable: true),
        .init(providerId: "deepseek", freshPaths: ["/"], userRowSelector: "", assistantRowSelector: ".ds-markdown", pseudoTargetPatterns: ["/c/local-", "/chat/local_"], newChatSelectors: newChatSelectors, editorKind: "textarea", countReliable: false),
        .init(providerId: "qwen", freshPaths: ["/"], userRowSelector: "", assistantRowSelector: "[data-role=\"assistant\"]", pseudoTargetPatterns: ["/c/local-", "/chat/local_"], newChatSelectors: newChatSelectors, editorKind: "unknown", countReliable: false),
        .init(providerId: "kimi", freshPaths: ["/"], userRowSelector: "", assistantRowSelector: ".segment-content-box", pseudoTargetPatterns: ["/c/local-", "/chat/local_"], newChatSelectors: newChatSelectors, editorKind: "contenteditable", countReliable: false),
        .init(providerId: "copilot", freshPaths: ["/"], userRowSelector: "", assistantRowSelector: "", pseudoTargetPatterns: ["/c/local-", "/chat/local_"], newChatSelectors: newChatSelectors, editorKind: "unknown", countReliable: false),
        .init(providerId: "perplexity", freshPaths: ["/"], userRowSelector: "", assistantRowSelector: "", pseudoTargetPatterns: ["/c/local-", "/chat/local_"], newChatSelectors: newChatSelectors, editorKind: "unknown", countReliable: false),
        .init(providerId: "poe", freshPaths: ["/"], userRowSelector: "", assistantRowSelector: "", pseudoTargetPatterns: ["/c/local-", "/chat/local_"], newChatSelectors: newChatSelectors, editorKind: "unknown", countReliable: false),
        .init(providerId: "mistral", freshPaths: ["/"], userRowSelector: "", assistantRowSelector: "", pseudoTargetPatterns: ["/c/local-", "/chat/local_"], newChatSelectors: newChatSelectors, editorKind: "unknown", countReliable: false),
        .init(providerId: "huggingchat", freshPaths: ["/chat", "/chat/"], userRowSelector: "", assistantRowSelector: "", pseudoTargetPatterns: ["/c/local-", "/chat/local_"], newChatSelectors: newChatSelectors, editorKind: "unknown", countReliable: false),
        .init(providerId: "falcon", freshPaths: ["/"], userRowSelector: "", assistantRowSelector: "", pseudoTargetPatterns: ["/c/local-", "/chat/local_"], newChatSelectors: newChatSelectors, editorKind: "unknown", countReliable: false),
        .init(providerId: "sarvam", freshPaths: ["/"], userRowSelector: "", assistantRowSelector: "", pseudoTargetPatterns: ["/c/local-", "/chat/local_"], newChatSelectors: newChatSelectors, editorKind: "unknown", countReliable: false),
        .init(providerId: "sakana", freshPaths: ["/"], userRowSelector: "", assistantRowSelector: "", pseudoTargetPatterns: ["/c/local-", "/chat/local_"], newChatSelectors: newChatSelectors, editorKind: "unknown", countReliable: false),
        .init(providerId: "zhipu", freshPaths: ["/"], userRowSelector: "", assistantRowSelector: "", pseudoTargetPatterns: ["/c/local-", "/chat/local_"], newChatSelectors: newChatSelectors, editorKind: "unknown", countReliable: false),
        .init(providerId: "wenxin", freshPaths: ["/"], userRowSelector: "", assistantRowSelector: "", pseudoTargetPatterns: ["/c/local-", "/chat/local_"], newChatSelectors: newChatSelectors, editorKind: "unknown", countReliable: false),
        .init(providerId: "yuanbao", freshPaths: ["/"], userRowSelector: "", assistantRowSelector: "", pseudoTargetPatterns: ["/c/local-", "/chat/local_"], newChatSelectors: newChatSelectors, editorKind: "unknown", countReliable: false),
        .init(providerId: "minimax", freshPaths: ["/"], userRowSelector: "", assistantRowSelector: "", pseudoTargetPatterns: ["/c/local-", "/chat/local_"], newChatSelectors: newChatSelectors, editorKind: "unknown", countReliable: false),
        .init(providerId: "xinghuo", freshPaths: ["/"], userRowSelector: "", assistantRowSelector: "", pseudoTargetPatterns: ["/c/local-", "/chat/local_"], newChatSelectors: newChatSelectors, editorKind: "unknown", countReliable: false),
        .init(providerId: "stepfun", freshPaths: ["/"], userRowSelector: "", assistantRowSelector: "", pseudoTargetPatterns: ["/c/local-", "/chat/local_"], newChatSelectors: newChatSelectors, editorKind: "unknown", countReliable: false),
        .init(providerId: "qwen-global", freshPaths: ["/"], userRowSelector: "", assistantRowSelector: "", pseudoTargetPatterns: ["/c/local-", "/chat/local_"], newChatSelectors: newChatSelectors, editorKind: "unknown", countReliable: false),
        .init(providerId: "kimi-global", freshPaths: ["/"], userRowSelector: "", assistantRowSelector: "", pseudoTargetPatterns: ["/c/local-", "/chat/local_"], newChatSelectors: newChatSelectors, editorKind: "unknown", countReliable: false),
        .init(providerId: "zhipu-global", freshPaths: ["/"], userRowSelector: "", assistantRowSelector: "", pseudoTargetPatterns: ["/c/local-", "/chat/local_"], newChatSelectors: newChatSelectors, editorKind: "unknown", countReliable: false),
    ]
    /// The 23 non-dedicated-leg providers: 5 site-Spec drivers
    /// (grok/muse/deepseek/qwen/kimi) + 18 generic presets.
    public static var genericLayerProviderIds: Set<String> {
        Set(all.map(\.providerId))
            .subtracting(["claude", "gemini", "gpt", "doubao"])
    }
    public static func forProvider(
        _ providerId: String
    ) -> WebSeatIsolationDescriptor? {
        all.first { $0.providerId == providerId.lowercased() }
    }
    public static func forDriver(
        _ driverId: String
    ) -> WebSeatIsolationDescriptor? {
        var id = driverId.lowercased()
        if id.hasSuffix("-web") { id = String(id.dropLast(4)) }
        return forProvider(id)
    }
}

public enum WebSeatVerifyPolicy {
    /// ChatGPT mints a local pseudo-conversation URL
    /// (/c/local-chatgpt:<uuid>) for an unsent draft; loading it
    /// lands on the fresh home page (/), so it must verify as a
    /// new conversation, never as a continuation href (333:
    /// stored pseudo target + path=/ refused all 30+30 polls).
    /// Mirror of Android WebSeatVerifyPolicy.
    public static func isLocalPseudoTarget(_ target: String) -> Bool {
        let decoded = target.removingPercentEncoding ?? target
        return decoded.contains("/c/local-") || decoded.contains("/chat/local_")
    }

    public static func effectiveTarget(_ target: String) -> String {
        isLocalPseudoTarget(target) ? "new" : target
    }

    /// Alias used by the placeholder-thread fix tests.
    public static func normalizedTarget(_ target: String) -> String {
        effectiveTarget(target)
    }

    public static func targetOk(
        driverId: String = "",
        usesClaudeDriver: Bool, target: String, path: String,
        messageCount: Int, sameSite: Bool, composer: Bool,
        href: String, providerId: String = "",
        messagesKnown: Bool = true
    ) -> Bool {
        if target == "new" || isLocalPseudoTarget(target) {
            // Generic layer: every provider goes through its
            // descriptor. No descriptor, an unreliable row
            // count, a non-fresh path, or any existing row
            // fails closed (23 generic providers included).
            let descriptor = WebSeatIsolationDescriptors
                .forProvider(providerId)
                ?? WebSeatIsolationDescriptors.forDriver(driverId)
                ?? (usesClaudeDriver
                    ? WebSeatIsolationDescriptors.forProvider("claude")
                    : nil)
            guard let descriptor else { return false }
            return descriptor.countReliable && messagesKnown
                && sameSite && composer && messageCount == 0
                && descriptor.isFreshPath(path)
        }
        return href.hasPrefix(target)
    }

    /// Already sitting on the fresh target page: navigation must
    /// be skipped entirely. Planting the nav token and loading
    /// the same home URL does not swap the document, so
    /// verifyPage would reject every poll on tok == stamp (332
    /// GPT regression: 30 + 30 polls all refused). Skipping keeps
    /// verifyPage's other gates: targetOk twice in a row plus a
    /// real focus probe, against a stamp that was never planted.
    public static func canSkipNavigation(
        target: String, targetOk: Bool,
        messageCount: Int, visibleComposer: Bool
    ) -> Bool {
        (target == "new" || isLocalPseudoTarget(target)) && targetOk
            && messageCount == 0 && visibleComposer
    }

    /// Verify-retry navigation choice: when the current URL is
    /// already the wanted one, load(same) may keep the same
    /// document (and its planted nav token) alive forever, so
    /// the retry must reload() to force a fresh document.
    /// Trailing slashes are ignored (home URL vs location.href).
    public static func shouldReloadInsteadOfLoad(
        currentURL: String?, want: String
    ) -> Bool {
        guard let currentURL, !currentURL.isEmpty else { return false }
        func norm(_ u: String) -> String {
            var s = u
            while s.hasSuffix("/") { s.removeLast() }
            return s
        }
        return norm(currentURL) == norm(want)
    }
}

/// What a seat actually points at — built-in or custom. The
/// engine and the WebView session consume only this shape.
public struct WebSeatResolvedSite: Equatable, Sendable {
    public let driverId: String
    public let displayName: String
    public let homeURL: URL
    public let loginURL: URL
    public let mentionHandles: [String]
    public let platformAgentId: String
    public let isCustom: Bool

    public var usesGenericDriver: Bool { driverId == WebSeatDriverKind.generic }
    /// Preset provider for descriptor lookup; generic-driver
    /// presets keep their own providerId.
    public var providerId: String {
        if let preset = WebSeatPresets.identify(homeURL) {
            return preset.providerId
        }
        var id = driverId.lowercased()
        if id.hasSuffix("-web") { id = String(id.dropLast(4)) }
        return id
    }
    /// Only Claude keeps the claude.ai-specific health/login
    /// criteria; every other dedicated driver (GPT/Gemini/…)
    /// and generic use the same-site generic criteria.
    public var usesClaudeDriver: Bool { driverId == WebSeatDriverKind.claude }

    /// Which ask flow this seat runs. Only Claude runs the
    /// claude.ai row flow (userCount / confirm.users /
    /// extract.text); every other driver — the eight dedicated
    /// site drivers and generic — runs the candidate flow whose
    /// confirm/extract formats match its own site Spec
    /// (confirm.blocks / extract.candidates). Routing a dedicated
    /// seat into the Claude flow was the 321 channel-@ silence:
    /// verify demanded Claude's /new + 0 messages, confirm read
    /// a `users` field the site script never emits, and extract
    /// read `text`/`count` the site script never emits.
    public var askFlow: WebSeatAskFlow {
        usesClaudeDriver ? .claude : .site
    }

    public init(builtin site: WebSeatSite) {
        self.driverId = site.driverId
        self.displayName = site.displayName
        self.homeURL = site.homeURL
        self.loginURL = site.homeURL
        self.mentionHandles = site.mentionHandles
        self.platformAgentId = site.platformAgentId
        self.isCustom = false
    }

    public init(driverId: String, displayName: String, homeURL: URL,
                loginURL: URL, mentionHandles: [String],
                platformAgentId: String, isCustom: Bool) {
        self.driverId = driverId
        self.displayName = displayName
        self.homeURL = homeURL
        self.loginURL = loginURL
        self.mentionHandles = mentionHandles
        self.platformAgentId = platformAgentId
        self.isCustom = isCustom
    }

    public init(custom site: WebSeatCustomSite, platformAgentId: String) {
        // GPT/Gemini/Claude run provider-specific drivers selected
        // by providerId; unknown sites use generic. GPT/Gemini still
        // need live gates for channel answering.
        self.driverId = WebSeatDriverKind.forProvider(
            site.preset?.providerId ?? "custom")
        self.displayName = site.displayName
        self.homeURL = site.homeURL
        self.loginURL = site.loginURL
        var handles = ["@\(site.displayName)", "@\(platformAgentId)", "@所有人"]
            + (site.preset?.mentionHandles ?? [])
        var seen = Set<String>()
        handles = handles.filter { seen.insert($0).inserted }
        self.mentionHandles = handles
        self.platformAgentId = platformAgentId
        self.isCustom = true
    }

    public func otherHandles() -> [String] {
        let own = Set(mentionHandles)
        return WebSeatSite.knownHandles.filter { !own.contains($0) && $0 != "@所有人" }
    }
}

// MARK: - Seat record & store

public struct WebSeatRecord: Codable, Equatable, Identifiable, Sendable {
    public var id: String { seatId }
    public var seatId: String
    public var driverId: String
    public var displayName: String
    public var platformAgentId: String
    /// WKWebsiteDataStore identifier (UUID string): the seat's
    /// private, persistent browser profile — its login lives here
    /// and nowhere else.
    public var dataStoreId: String
    public var channelIds: [String] = []
    public var enabled: Bool = true
    public var createdAtEpochSeconds: Int64 = 0
    /// Set when this seat belongs to a user-defined site; the
    /// entry itself lives in the store's separate custom list.
    public var customSiteId: String? = nil
    /// Live-verification gates for generic-driver seats. A custom
    /// seat is born with all three false (observe-only) and is
    /// promoted only by a real in-App test round — never by
    /// editing the record. Built-in drivers are verified by
    /// construction and ignore these flags.
    public var verifiedSend: Bool = false
    public var verifiedExtract: Bool = false
    public var verifiedCompletion: Bool = false
    public var verifiedLogin: Bool = false
    public var accountLabel: String = ""
    public var dutyRole: String = "review"
    public var providerId: String = "custom"
    public var pendingDutySelf: Bool = false
    /// When pendingDutySelf was set by the user's latest choice;
    /// freshness is judged from this, never seat creation time.
    public var pendingDutyAtEpochSeconds: Int64 = 0
    /// Last duty-set failure, persisted across restart, shown in UI.
    public var dutyError: String = ""
    public var dutyErrorAtEpochSeconds: Int64 = 0
    /// App conversation thread root -> provider conversation URL.
    /// Persisted so reopening an App conversation continues the
    /// same provider thread; a new App conversation starts fresh.
    public var providerThreads: [String: String] = [:]
    /// Exact failed-ask draft ownership, persisted so startup
    /// can clear the residual after an App restart (333).
    /// Empty = no owned draft. Mirror of Android record field.
    public var failedAskDraft: String = ""

    public init(seatId: String, site: WebSeatSite, dataStoreId: String) {
        self.seatId = seatId
        self.driverId = site.driverId
        self.displayName = site.displayName
        self.platformAgentId = site.platformAgentId
        self.dataStoreId = dataStoreId
    }

    public init(seatId: String, customSite: WebSeatCustomSite, platformAgentId: String, dataStoreId: String) {
        self.seatId = seatId
        self.driverId = WebSeatDriverKind.forProvider(customSite.providerId)
        self.displayName = customSite.displayName
        self.platformAgentId = platformAgentId
        self.dataStoreId = dataStoreId
        self.customSiteId = customSite.id
        self.accountLabel = customSite.accountLabel
        self.dutyRole = customSite.dutyRole
        self.providerId = customSite.providerId
    }

    public var site: WebSeatSite? { WebSeatSite.site(driverId: driverId) }

    /// Legacy seats persisted providerId=custom (and a web-custom-*
    /// platform id) even for GPT/Gemini/Claude: infer the provider
    /// from the stored driver id or display name so the dedicated
    /// driver, unified seat identity and preset home URL apply.
    /// Mirrors Android WebSeatRecord.effectiveProviderId.
    public var effectiveProviderId: String {
        let stored = providerId.lowercased()
        if stored != "custom" && !stored.isEmpty { return stored }
        switch driverId.lowercased() {
        case "gpt-web": return "gpt"
        case "gemini-web": return "gemini"
        case "claude-web": return "claude"
        case "grok-web": return "grok"
        case "muse-web": return "muse"
        case "doubao-web": return "doubao"
        case "deepseek-web": return "deepseek"
        case "qwen-web": return "qwen"
        case "kimi-web": return "kimi"
        default: break
        }
        let name = displayName.lowercased()
        if name.contains("gpt") || name.contains("chatgpt") { return "gpt" }
        if name.contains("gemini") { return "gemini" }
        if name.contains("claude") { return "claude" }
        if name.contains("grok") { return "grok" }
        if name.contains("muse") { return "muse" }
        if name.contains("豆包") || name.contains("doubao") { return "doubao" }
        if name.contains("deepseek") { return "deepseek" }
        if name.contains("千问") || name.contains("qwen") { return "qwen" }
        if name.contains("kimi") { return "kimi" }
        return providerId
    }

    /// Provider identity wins over a stale stored driver id (seats
    /// created before GPT/Gemini dedicated drivers carry generic).
    public var effectiveDriverId: String {
        WebSeatDriverKind.forProvider(effectiveProviderId, fallbackDriverId: driverId)
    }
    public var isGenericDriver: Bool { effectiveDriverId == WebSeatDriverKind.generic }

    /// Unified identity (Funk 2026-12-22): the four connector
    /// providers' embedded leg binds to the connector seat itself
    /// (chatgpt/gemini/claude/doubao) -- one seat, two paths.
    /// Driver ids stay *-web; only the platform identity merges.
    /// Other dedicated providers keep their preset seat id, never
    /// a legacy web-custom-* id the platform does not know.
    public var effectivePlatformAgentId: String {
        switch effectiveProviderId.lowercased() {
        case "gpt": return "chatgpt"
        case "gemini": return "gemini"
        case "claude": return "claude"
        case "grok": return "grok-web"
        case "muse": return "muse-web"
        case "doubao": return "doubao"
        case "deepseek": return "deepseek-web"
        case "qwen": return "qwen-web"
        case "kimi": return "kimi-web"
        default: return platformAgentId
        }
    }

    /// Platform seat identity for wire purposes (diagnostic
    /// seat_id, logical request target): always the effective
    /// platform agent id, never the local instance seatId --
    /// a legacy web-custom-* instance id is unknown to the
    /// platform and its events/replies get rejected or keyed
    /// to a seat that does not exist.
    public var diagnosticSeatId: String { effectivePlatformAgentId }

    /// Logical request id for one trigger message, keyed to the
    /// effective platform identity (see diagnosticSeatId).
    public func logicalRequestID(channelId: String,
                                 messageId: String) -> String {
        "\(channelId):\(messageId):\(effectivePlatformAgentId)"
    }

    /// Preset entry URL for the effective provider; legacy seats
    /// whose custom entry is gone must open the provider home,
    /// not about:blank. Nil for truly custom sites.
    public var effectiveHomeURL: URL? {
        WebSeatPresets.all.first {
            $0.providerId == effectiveProviderId.lowercased()
        }?.entryURL
    }

    /// Display name in force: the nine dedicated providers show
    /// their canonical name with no （网页版） suffix (ChatGPT, not
    /// GPT Chat（网页版）; Funk 2026-12-18), even for records
    /// persisted under the legacy name. The account label, when
    /// present, stays as a " · label" suffix so same-provider
    /// accounts remain distinguishable. Truly custom seats keep
    /// their stored name unchanged. Mirrors Android.
    public var effectiveDisplayName: String {
        guard let canonical = WebSeatPresets.canonicalName(
            providerId: effectiveProviderId) else {
            return displayName
        }
        var label = accountLabel.trimmingCharacters(
            in: .whitespacesAndNewlines)
        if label.isEmpty,
           let range = displayName.range(of: "（网页版） · ") {
            // Legacy records may carry the label only inside the
            // stored display name: "X（网页版） · label".
            label = String(displayName[range.upperBound...])
                .trimmingCharacters(in: .whitespacesAndNewlines)
        }
        return label.isEmpty ? canonical : "\(canonical) · \(label)"
    }

    /// Verification state is independent of driver kind: a dedicated
    /// driver (Grok/Muse) whose preset is not yet verified must pass
    /// the same live gates as a generic seat before it may accept.
    /// Only presets marked verified (Claude/Gemini/GPT) are exempt.
    /// 与 Android WebSeatRecord.requiresLiveVerification 同一口径。
    public var requiresLiveVerification: Bool {
        WebSeatPresets.all.first {
            $0.providerId == effectiveProviderId.lowercased()
        }?.verificationLevel != "verified"
    }

    /// 已验证预设免实测；其余（通用或未验证专用）须四门全过，
    /// 全过前只观察、不自动应答。
    /// 与 Android WebSeatRecord.verificationReady 同一口径。
    public var verificationReady: Bool {
        !requiresLiveVerification || (verifiedLogin && verifiedSend
            && verifiedExtract && verifiedCompletion)
    }
}

extension WebSeatRecord {
    /// Tolerant decoding: records written by older App versions
    /// lack the self-service fields (customSiteId, verified*) —
    /// they must decode with defaults instead of wiping the
    /// seat list on upgrade. Encoding stays synthesized.
    public init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        seatId = try c.decode(String.self, forKey: .seatId)
        driverId = try c.decode(String.self, forKey: .driverId)
        displayName = try c.decode(String.self, forKey: .displayName)
        platformAgentId = try c.decode(String.self, forKey: .platformAgentId)
        dataStoreId = try c.decode(String.self, forKey: .dataStoreId)
        channelIds = try c.decodeIfPresent([String].self, forKey: .channelIds) ?? []
        enabled = try c.decodeIfPresent(Bool.self, forKey: .enabled) ?? true
        createdAtEpochSeconds = try c.decodeIfPresent(Int64.self, forKey: .createdAtEpochSeconds) ?? 0
        customSiteId = try c.decodeIfPresent(String.self, forKey: .customSiteId)
        verifiedSend = try c.decodeIfPresent(Bool.self, forKey: .verifiedSend) ?? false
        verifiedExtract = try c.decodeIfPresent(Bool.self, forKey: .verifiedExtract) ?? false
        verifiedCompletion = try c.decodeIfPresent(Bool.self, forKey: .verifiedCompletion) ?? false
        verifiedLogin = try c.decodeIfPresent(Bool.self, forKey: .verifiedLogin) ?? false
        accountLabel = try c.decodeIfPresent(String.self, forKey: .accountLabel) ?? ""
        dutyRole = try c.decodeIfPresent(String.self, forKey: .dutyRole) ?? "review"
        providerId = try c.decodeIfPresent(String.self, forKey: .providerId) ?? "custom"
        pendingDutySelf = try c.decodeIfPresent(Bool.self, forKey: .pendingDutySelf) ?? false
        pendingDutyAtEpochSeconds = try c.decodeIfPresent(
            Int64.self, forKey: .pendingDutyAtEpochSeconds) ?? 0
        dutyError = try c.decodeIfPresent(String.self, forKey: .dutyError) ?? ""
        dutyErrorAtEpochSeconds = try c.decodeIfPresent(
            Int64.self, forKey: .dutyErrorAtEpochSeconds) ?? 0
        providerThreads = try c.decodeIfPresent([String: String].self, forKey: .providerThreads) ?? [:]
        failedAskDraft = try c.decodeIfPresent(String.self, forKey: .failedAskDraft) ?? ""
    }
}

/// Seat persistence: records as one JSON list in the kv table
/// (same shape as AgentRegistryStore); tokens ONLY in the Keychain,
/// one item per seat.
public final class WebSeatStore {
    private let kv: KeyValueStore
    private let storageKey = "webseats.records.v1"

    public init(kv: KeyValueStore) {
        self.kv = kv
    }

    public func listSeats() throws -> [WebSeatRecord] {
        try kv.getJSON(storageKey, as: [WebSeatRecord].self) ?? []
    }

    public func saveSeat(_ record: WebSeatRecord) throws {
        var record = record
        if record.createdAtEpochSeconds == 0 {
            record.createdAtEpochSeconds = Int64(Date().timeIntervalSince1970)
        }
        var seats = try listSeats()
        if let index = seats.firstIndex(where: { $0.seatId == record.seatId }) {
            seats[index] = record
        } else {
            seats.append(record)
        }
        try kv.setJSON(storageKey, seats)
    }

    public func deleteSeat(seatId: String) throws {
        var seats = try listSeats()
        seats.removeAll { $0.seatId == seatId }
        try kv.setJSON(storageKey, seats)
        try? tokenStore(seatId: seatId).deleteToken()
    }

    // MARK: Custom sites (separate storage from built-in catalog)

    private let customSitesKey = "webseats.custom-sites.v1"

    public func listCustomSites() throws -> [WebSeatCustomSite] {
        try kv.getJSON(customSitesKey, as: [WebSeatCustomSite].self) ?? []
    }

    public func saveCustomSite(_ site: WebSeatCustomSite) throws {
        var site = site
        if site.createdAtEpochSeconds == 0 {
            site.createdAtEpochSeconds = Int64(Date().timeIntervalSince1970)
        }
        var sites = try listCustomSites()
        if let index = sites.firstIndex(where: { $0.id == site.id }) {
            sites[index] = site
        } else {
            sites.append(site)
        }
        try kv.setJSON(customSitesKey, sites)
    }

    /// Remove only the catalog entry. Seats bound to it are the
    /// engine's concern (it deletes them first); built-in seats
    /// and other custom entries are never touched here.
    public func customSite(id: String?) -> WebSeatCustomSite? {
        guard let id else { return nil }
        return (try? listCustomSites())?.first { $0.id == id }
    }

    public func deleteCustomSite(id: String) throws {
        var sites = try listCustomSites()
        sites.removeAll { $0.id == id }
        try kv.setJSON(customSitesKey, sites)
    }

    /// Resolve a seat record to the final session site. Priority:
    /// an inferred dedicated provider (GPT/Gemini/Claude) wins
    /// over a legacy custom entry — driver, script set (keyed by
    /// driverId), home/login URL and platform identity all come
    /// from the preset, even when customSiteId still points at a
    /// live old entry. A custom entry that already points at that
    /// same provider keeps its own URLs. Truly custom sites keep
    /// the old behaviour; nil only when a truly custom target is
    /// gone. Mirrors Android ResolvedWebSeatSite.forRecord.
    public func resolvedSite(for record: WebSeatRecord) -> WebSeatResolvedSite? {
        let custom = record.customSiteId.flatMap { customId in
            (try? listCustomSites())?.first(where: { $0.id == customId })
        }
        let provider = record.effectiveProviderId.lowercased()
        if ["gpt", "gemini", "claude", "grok", "muse", "doubao", "deepseek", "qwen", "kimi"].contains(provider),
           let preset = WebSeatPresets.all.first(where: { $0.providerId == provider }) {
            let matching = custom?.preset?.providerId == provider ? custom : nil
            let home = matching?.homeURL ?? preset.entryURL
            var handles = ["@\(record.effectiveDisplayName)",
                           "@\(record.effectivePlatformAgentId)", "@所有人"]
                + preset.mentionHandles
            var seen = Set<String>()
            handles = handles.filter { seen.insert($0).inserted }
            return WebSeatResolvedSite(
                driverId: record.effectiveDriverId,
                displayName: record.effectiveDisplayName,
                homeURL: home,
                loginURL: matching?.loginURL ?? home,
                mentionHandles: handles,
                platformAgentId: record.effectivePlatformAgentId,
                isCustom: record.customSiteId != nil)
        }
        if record.customSiteId != nil {
            guard let custom else { return nil }
            return WebSeatResolvedSite(custom: custom, platformAgentId: record.effectivePlatformAgentId)
        }
        guard let site = WebSeatSite.site(driverId: record.driverId) else { return nil }
        return WebSeatResolvedSite(builtin: site)
    }

    // MARK: Driver script package (refreshable drivers, phase 1 minimal)

    private let driverPackageKey = "webseats.driver-package.v1"

    /// The installed override package, if any — re-verified on
    /// every read, so a corrupted store can never activate bad
    /// scripts.
    public func activeDriverPackage() -> WebSeatScriptPackage? {
        guard let package = try? kv.getJSON(driverPackageKey, as: WebSeatScriptPackage.self),
              WebSeatScriptPackageVerifier.isValid(package) else { return nil }
        return package
    }

    /// Install a fetched package. Only a checksum-valid package
    /// strictly newer than the active one (and than the built-in
    /// version) takes effect; anything else is rejected and the
    /// current scripts stay.
    @discardableResult
    public func installDriverPackage(_ package: WebSeatScriptPackage) -> Bool {
        guard WebSeatScriptPackageVerifier.isValid(package) else { return false }
        let current = activeDriverPackage()?.version ?? WebSeatScriptLibrary.builtinVersion
        guard package.version > current else { return false }
        do {
            try kv.setJSON(driverPackageKey, package)
            return true
        } catch {
            return false
        }
    }

    /// The script set a driver runs with: built-in defaults with
    /// the installed package's overrides merged over them.
    public func scriptSet(driverId: String) -> WebSeatScriptSet {
        var set = WebSeatScriptLibrary.builtinSet(driverId: driverId)
        if let package = activeDriverPackage(), let overrides = package.drivers[driverId] {
            set = overrides.applied(to: set)
        }
        return set
    }

    // MARK: Token (Keychain only)

    private func tokenStore(seatId: String) -> KeychainStore {
        KeychainStore(service: "wherevercode.agent", account: "webseat-token-\(seatId)")
    }

    public func saveToken(_ token: String, seatId: String) throws {
        try tokenStore(seatId: seatId).saveToken(token)
    }

    public func loadToken(seatId: String) -> String? {
        try? tokenStore(seatId: seatId).loadToken()
    }

    public func hasToken(seatId: String) -> Bool {
        tokenStore(seatId: seatId).hasToken
    }
}


/// Owner identity: server canonicalises machine owner to "app";
/// registry-derived "local-app"/blank are the same owner.
public enum OwnerIdentity {
    public static func normalize(_ id: String) -> String {
        let t = id.trimmingCharacters(in: .whitespaces)
        return (t.isEmpty || t == "local-app") ? "app" : t
    }
    public static func isOwner(senderId: String, ownerAgentId: String) -> Bool {
        normalize(senderId) == normalize(ownerAgentId)
    }
}

/// Initial cursor: owner DMs replay up to 1800s, channels 120s.
public enum WebSeatCursorPolicy {
    public static func windowSeconds(isDM: Bool) -> Double { isDM ? 1800 : 120 }
    public static func initialCursor(
        messages: [(id: String, createdAtSeconds: Double)],
        nowSeconds: Double, isDM: Bool
    ) -> String? {
        let cutoff = nowSeconds - windowSeconds(isDM: isDM)
        return messages.last { $0.createdAtSeconds <= cutoff }?.id
    }
}

/// SOFT health is transient: retry without consuming; bounded
/// rounds then explicit notice / probe-only claim. Never silent.
public enum SoftRetryPolicy {
    public static let maxRounds = 4
    public enum Decision: Equatable { case retry, terminalNotice }
    public static func decide(roundsSoFar: Int) -> Decision {
        roundsSoFar < maxRounds ? .retry : .terminalNotice
    }
}

/// Direct single-chat budget: every retry is inline and bounded so
/// the reply or the explicit failure notice lands well inside the
/// 180 s single-chat window. The old flow retried across 15 s poll
/// cycles (soft x4, ask x3 at up to ~165 s each), so the notice
/// arrived after the user had already timed out.
/// Poll rate-limit policy (349, mirror Android).
public enum WebSeatPollPolicy {
    public static let discoverEveryCycles = 20
    public static let maxBackoffMs: UInt64 = 60_000
    public static let maxRetryAfterMs: UInt64 = 120_000
    public static func delayMs(consecutiveFailures: Int, retryAfterMs: UInt64? = nil) -> UInt64 {
        let backoff: UInt64
        switch consecutiveFailures {
        case ...0: backoff = DirectDmPolicy.pollIntervalMs
        case 1: backoff = 5_000
        case 2: backoff = 10_000
        case 3: backoff = 20_000
        case 4: backoff = 40_000
        default: backoff = maxBackoffMs
        }
        return max(backoff, min(retryAfterMs ?? 0, maxRetryAfterMs))
    }

    /// A failed discover retries next cycle (after backoff), not
    /// 20 cycles later; success returns to the 20-cycle cadence.
    public static func discoverDue(cycle: Int, discoverPending: Bool) -> Bool {
        discoverPending || (cycle - 1) % discoverEveryCycles == 0
    }

    /// Resolve one poll cycle. Any failure this cycle (discover
    /// or any channel) keeps the failure streak and the largest
    /// Retry-After seen this cycle: a successful poll of another
    /// channel in the same cycle must not clear them (Claude
    /// review blocker, 349). Only a fully clean cycle resets.
    public static func resolveCycle(
        previousFailures: Int,
        failuresThisCycle: Int,
        maxRetryAfterMs: UInt64?
    ) -> (failures: Int, delayMs: UInt64) {
        if failuresThisCycle <= 0 {
            return (0, delayMs(consecutiveFailures: 0))
        }
        // One streak step per cycle however many channels failed.
        let failures = previousFailures + 1
        return (failures, delayMs(consecutiveFailures: failures,
                                   retryAfterMs: maxRetryAfterMs))
    }
}

public enum DirectDmPolicy {
    public static let softRechecks = 2
    public static let softRecheckMs: UInt64 = 800
    public static let maxAskAttempts = 2
    public static let retryBudgetSeconds: Double = 25
    public static let pollIntervalMs: UInt64 = 3_000
    /// Whole-round hard budget inside the bridge's 180 s window
    /// (budget table, mirror of Android DirectDmPolicy):
    ///   health gate (incl. soft rechecks)  <= 10 s cumulative:
    ///     first probe + recheck delays/probes share one deadline
    ///   ask NAV/READY/TYPE/SEND/CONFIRM/EXTRACT <= 135 s
    ///     (phase loop caps inside, deadline cancels the rest)
    ///   reply / failure-notice chunk post  <= 15 s
    ///   margin                             =   5 s
    ///   total                              = 165 s < 180 s
    /// Timeout posts an explicit failure notice (pending +
    /// effectKey dedupe); a submitted request is never re-sent. Phase caps inside ask (NAV/READY/
    /// TYPE/SEND/CONFIRM/EXTRACT loop counts) are additionally
    /// bounded by the ask deadline, so e.g. Claude EXTRACT
    /// 80x3 s and verifyPage 30 probes stop at the deadline
    /// instead of overrunning the window. Mirror of Android.
    public static let windowSeconds: UInt64 = 180
    public static let healthBudgetMs: UInt64 = 10_000
    public static let askBudgetMs: UInt64 = 135_000
    public static let postBudgetMs: UInt64 = 15_000
    public static let marginMs: UInt64 = 5_000
    public static var roundBudgetMs: UInt64 {
        healthBudgetMs + askBudgetMs + postBudgetMs + marginMs
    }
    /// Remaining ms until a deadline `offsetMs` after `started`,
    /// floored at 0.
    public static func remainingMs(
        started: Date, offsetMs: UInt64, now: Date = Date()
    ) -> UInt64 {
        let deadline = started.addingTimeInterval(Double(offsetMs) / 1000)
        let left = deadline.timeIntervalSince(now) * 1000
        return left > 0 ? UInt64(left) : 0
    }
    /// Only a pre-submit failure may be retried, and only while
    /// plenty of the window remains; CONFIRM/EXTRACT may already
    /// have submitted, retrying would double-ask the page.
    public static func shouldRetryAsk(elapsedSeconds: Double, submitted: Bool) -> Bool {
        !submitted && elapsedSeconds < retryBudgetSeconds
    }
    public static func isSubmittedPhase(_ phase: String) -> Bool {
        phase == "CONFIRM" || phase == "EXTRACT"
    }
    /// Heartbeat health is the login/page state, NOT the duty
    /// status: an unverified GPT/Gemini seat sits at needsVerify
    /// while perfectly logged in, and reporting healthy=false for
    /// it (the old status==online mapping) made the platform see
    /// healthy=0 forever. Accepting stays gated separately.
    public static func heartbeatHealthy(loggedIn: Bool) -> Bool { loggedIn }
    /// Direct-DM health decision (mirror Android). SOFT is
    /// transient (page still loading after serial-recycle
    /// rebuild, probe unanswered, zero viewport): the channel
    /// path survives it by retrying over poll cycles, but a
    /// direct DM has one 180 s window, so SOFT must not fail
    /// the round without asking the page. ask itself waits
    /// NAV/READY and proves send capability via focus +
    /// SEND/CONFIRM, failing unsubmitted if the page never
    /// becomes usable. Only hard states block: a proven
    /// login page or region block.
    public enum HealthDecision: Equatable, Sendable {
        case ask, failLogin, failUnavailable
    }
    public static func healthDecision(
        _ health: WebSeatSession.Health
    ) -> HealthDecision {
        switch health {
        case .ok, .soft: return .ask
        case .hardLogin: return .failLogin
        case .hardBlocked: return .failUnavailable
        }
    }
}

/// Pure health classification (mirror of Android): ok
/// requires same site, a composer in the DOM and a real
/// viewport, and no login/region bounce (same bar as the
/// Claude path). visibleComposer/sendPresent are diagnostics
/// only, never gates: ChatGPT's empty composer has no send
/// button in the DOM and its editor can report zero offset
/// size while logged in, so gating on either made every
/// channel @ skip forever while heartbeat said healthy
/// (322). Send capability is proven by ask's focus check
/// plus SEND/CONFIRM; healthy never means accepting.
public enum WebSeatHealthPolicy {
    public enum Health: Equatable, Sendable {
        case ok, soft, hardLogin, hardBlocked
    }
    public static func classify(
        href: String, sameSite: Bool, composer: Bool,
        visibleComposer: Bool, sendPresent: Bool?,
        innerWidth: Int, innerHeight: Int
    ) -> Health {
        let h = href.lowercased()
        if h.contains("/login") || h.contains("/signin")
            || h.contains("/auth") { return .hardLogin }
        if h.contains("app-unavailable-in-region") { return .hardBlocked }
        if h.isEmpty || h == "about:blank" || !sameSite { return .soft }
        if !composer { return .soft }
        // 353 mirror Android: zero viewport is a layout
        // state, not logout/blocking proof — soft retry
        // while geometry recovers; login/region stay hard.
        if innerWidth <= 0 || innerHeight <= 0 { return .soft }
        return .ok
    }
}

/// Pure geometry-recovery policy (353 B3, mirror Android):
/// the trigger is the page viewport (inner <= 0), never
/// native bounds alone — bounds are non-zero in the 352
/// failure shape while inner is 0x0. Recovery size comes
/// from the real host/screen bounds, never a fixed frame.
public enum WebSeatGeometryPolicy {
    public static func shouldRecover(
        innerWidth: Int, innerHeight: Int
    ) -> Bool { innerWidth <= 0 || innerHeight <= 0 }

    /// Prefer host bounds, then window, then screen; nil
    /// when no real size exists (caller stays soft).
    public static func resolveSize(
        hostWidth: Double, hostHeight: Double,
        windowWidth: Double, windowHeight: Double,
        screenWidth: Double, screenHeight: Double
    ) -> (width: Double, height: Double)? {
        if hostWidth > 0 && hostHeight > 0 {
            return (hostWidth, hostHeight)
        }
        if windowWidth > 0 && windowHeight > 0 {
            return (windowWidth, windowHeight)
        }
        if screenWidth > 0 && screenHeight > 0 {
            return (screenWidth, screenHeight)
        }
        return nil
    }

    /// Restore the original frame only when recovery did
    /// not heal the viewport and the original was usable;
    /// a zero original is never restored (that was the
    /// broken state), and a healed viewport keeps the
    /// recovered frame.
    public static func shouldRestore(
        originalWidth: Double, originalHeight: Double,
        innerWidth: Int, innerHeight: Int
    ) -> Bool {
        originalWidth > 0 && originalHeight > 0
            && shouldRecover(
                innerWidth: innerWidth,
                innerHeight: innerHeight)
    }

    /// GPT B1: a re-probe that returns nil (timeout / no
    /// answer) after recovery changed the frame is a
    /// failed recovery, not a healed one — restore a
    /// usable original frame exactly as for inner <= 0.
    /// A zero/negative/NaN original is never restored.
    public static func shouldRestoreOnReprobeFailure(
        originalWidth: Double, originalHeight: Double
    ) -> Bool {
        originalWidth > 0 && originalHeight > 0
            && originalWidth.isFinite
            && originalHeight.isFinite
    }

    /// Bounds-read failure guard for diagnostics: NaN or
    /// non-finite reads -1, negatives clamp to -1, huge
    /// values clamp instead of trapping Int(Double).
    /// A real 0 reads 0 (Claude B1): zero is the exact
    /// geometry signal the four-layer diag exists to
    /// report, and must not merge with unreadable (-1),
    /// matching Android geometryCounts.
    public static func diagCount(_ value: Double) -> Int {
        guard value.isFinite, value >= 0 else { return -1 }
        return Int(min(value, 100_000))
    }
}

/// Pure diagnostic classification (351, mirror Android):
/// counts and codes only, never the href/text itself.
/// hrefClass: -1 no probe, 0 other, 1 Claude site, 2 login,
/// 3 region-blocked, 4 blank.
public enum WebSeatDiagPolicy {
    public static func hrefClass(_ href: String?) -> Int {
        guard let href else { return -1 }
        if href.isEmpty || href == "about:blank" { return 4 }
        if href.contains("app-unavailable-in-region") { return 3 }
        if href.contains("/login") { return 2 }
        if WebSeatHostPolicy.isClaudeSite(href: href) { return 1 }
        return 0
    }

    /// Ms since the last probeLogin finished; -1 = never ran.
    /// Monotonic instants only: a wall-clock jump must not
    /// stretch or shrink the reported age. Clamped to the
    /// diag count ceiling.
    public static func msSinceProbeLogin(
        lastProbeLoginAt: ContinuousClock.Instant?,
        now: ContinuousClock.Instant
    ) -> Int {
        guard let lastProbeLoginAt else { return -1 }
        let elapsed = lastProbeLoginAt.duration(to: now)
        if elapsed <= .zero { return 0 }
        let ms = elapsed.components.seconds * 1000
            + elapsed.components.attoseconds / 1_000_000_000_000_000
        return Int(min(ms, 10_000_000))
    }

    /// Heartbeat diag rate limit: record only on state change
    /// (the age count changes every beat and is not state).
    public static func heartbeatShouldRecord(
        previous: String?, state: String
    ) -> Bool { previous != state }

    /// Last send/enter return as a count code: 0 null/other,
    /// 1 clicked, 2 no-send-btn, 3 no-composer, 4 enter.
    public static func sendResultCode(_ result: String?) -> Int {
        switch result {
        case "clicked": return 1
        case "no-send-btn": return 2
        case "no-composer": return 3
        case "enter": return 4
        default: return 0
        }
    }

    /// Parse a send/enter return: Gemini returns a JSON diag
    /// object ({r, quill_reachable_before/after,
    /// set_text_called, set_text_ok}); every other seat and
    /// older driver packages return the plain result string.
    /// 357 Gemini diag count keys (mirror Android).
    public static let geminiDiagCountKeys: [String] = [
        "btn_total", "role_btn_total", "btn_enabled",
        "btn_disabled", "btn_aria_disabled",
        "btn_send_label", "btn_mic_label", "btn_hidden",
        "btn_aria_hidden", "btn_inert",
        "btn_inline_hidden", "btn_computed_hidden",
        "btn_submit", "visibility_state", "doc_hidden",
        "doc_focus", "raf_count", "raf_pending", "raf_kicked",
        "raf_age_ms",
    ]

    public static func parseSendResult(
        _ raw: String?
    ) -> (result: String?, counts: [String: Int]) {
        guard let raw, !raw.isEmpty else { return (nil, [:]) }
        guard raw.hasPrefix("{"),
              let data = raw.data(using: .utf8),
              let obj = try? JSONSerialization.jsonObject(with: data),
              let dict = obj as? [String: Any] else {
            return (raw, [:])
        }
        func flag(_ key: String) -> Int {
            (dict[key] as? Bool) == true ? 1 : 0
        }
        var counts = [
            "quill_reachable_before": flag("quill_reachable_before"),
            "quill_reachable_after": flag("quill_reachable_after"),
            "set_text_called": flag("set_text_called"),
            "set_text_ok": flag("set_text_ok"),
        ]
        // 357 Gemini button inventory + visibility/rAF
        // (counts only; absent -> omitted, never zero).
        for key in geminiDiagCountKeys {
            if let value = dict[key] as? NSNumber {
                counts[key] = value.intValue
            }
        }
        let result = dict["r"] as? String
        return ((result?.isEmpty == false) ? result : nil, counts)
    }
}

/// Pending direct-DM outcomes keyed by message id. A generated
/// reply AND a failure notice are both stored before posting,
/// so a chunk post failing midway retries only the post (same
/// effectKeys, server dedupes) and never re-asks the page —
/// critical after CONFIRM/EXTRACT where the question may
/// already be submitted. Mirror of Android DirectDmPending.
public final class DirectDmPending {
    private var replies: [String: String] = [:]
    private var failures: [String: String] = [:]
    public init() {}
    public func reply(_ messageId: String) -> String? { replies[messageId] }
    public func failure(_ messageId: String) -> String? { failures[messageId] }
    public func putReply(_ messageId: String, _ text: String) {
        replies[messageId] = text
    }
    public func putFailure(_ messageId: String, _ text: String) {
        failures[messageId] = text
    }
    public func clear(_ messageId: String) {
        replies[messageId] = nil
        failures[messageId] = nil
    }
}

/// Post a stored failure notice inside the hard post budget.
/// Every first-notice path (health failure, ask failure) and the
/// pending retry go through here, so a hung postMessageEx can
/// never wait past `budgetMs`: on timeout/exception the pending
/// notice is retained and the next cycle re-posts the same
/// chunks/effectKeys only — the page is never re-asked. Pending
/// is cleared only after every chunk lands. Mirror of Android
/// postDirectDmFailureNotice.
public func postDirectDmFailureNotice(
    pending: DirectDmPending, messageId: String, chunks: [String],
    budgetMs: UInt64 = DirectDmPolicy.postBudgetMs,
    post: @escaping @Sendable (Int, String) async throws -> Void
) async -> Bool {
    guard pending.failure(messageId) != nil else { return false }
    let posted = try? await withDirectDmTimeout(
        ms: budgetMs
    ) { () async throws -> Bool in
        for (index, chunk) in chunks.enumerated() {
            try await post(index, chunk)
        }
        return true
    }
    guard let posted, posted == true else { return false }
    pending.clear(messageId)
    return true
}

/// Outcome of one direct-DM round (see runDirectDmRound).
public enum DirectDmRoundOutcome: Equatable, Sendable {
    case replyPosted, failureNoticePosted, retryLater
}

/// What the injected ask step decided: a generated answer, a
/// failure detail for the explicit notice, or cancellation.
/// The ask step owns the retry/submitted-phase discipline; the
/// coordinator owns the pending-first ordering.
public enum DirectDmAskOutcome: Equatable, Sendable {
    case answer(String)
    case failure(String)
    case cancelled
}

/// One direct-DM round as a testable coordinator (mirror of
/// Android runDirectDmRound). handleDirectDM injects the real
/// health gate, ask loop and transport posts; tests inject
/// spies. Ordering is the no-re-ask invariant:
///  1. a stored failure notice is re-posted first — health and
///     ask are not even consulted, so re-entering the same
///     message after a hung/failed first notice post can never
///     re-ask a possibly-submitted question;
///  2. a health failure stores its notice before posting it
///     inside the post hard budget;
///  3. a stored reply skips ask; an ask failure stores its
///     notice before posting; a generated answer is stored
///     before its reply post.
/// Pending is cleared only after every chunk lands; a timeout
/// or exception in any post returns .retryLater with the
/// pending outcome retained for a post-only retry.
/// `healthNotice` returns nil when healthy, else the notice.
@MainActor
public func runDirectDmRound(
    pending: DirectDmPending, messageId: String,
    chunk: (String) -> [String],
    postBudgetMs: UInt64 = DirectDmPolicy.postBudgetMs,
    healthNotice: @MainActor () async -> String?,
    ask: @MainActor () async -> DirectDmAskOutcome,
    postFailure: @escaping @Sendable (Int, String) async throws -> Void,
    postReply: @escaping @Sendable (Int, String) async throws -> Void
) async -> DirectDmRoundOutcome {
    func postNotice(_ notice: String) async -> DirectDmRoundOutcome {
        let posted = await postDirectDmFailureNotice(
            pending: pending, messageId: messageId,
            chunks: chunk(notice), budgetMs: postBudgetMs,
            post: postFailure)
        return posted ? .failureNoticePosted : .retryLater
    }
    if let notice = pending.failure(messageId) {
        return await postNotice(notice)
    }
    if let notice = await healthNotice() {
        pending.putFailure(messageId, notice)
        return await postNotice(notice)
    }
    let reply: String
    if let stored = pending.reply(messageId) {
        reply = stored
    } else {
        switch await ask() {
        case .answer(let text):
            pending.putReply(messageId, text)
            reply = text
        case .failure(let detail):
            let notice = "发送失败：\(detail)"
            pending.putFailure(messageId, notice)
            return await postNotice(notice)
        case .cancelled:
            return .retryLater
        }
    }
    // Reply post inside its budget; timeout/failure keeps the
    // pending reply for a post-only retry. Chunk outside the
    // escaping timeout closure (chunk is non-escaping).
    let replyChunks = chunk(reply)
    let posted = try? await withDirectDmTimeout(
        ms: postBudgetMs
    ) { () async throws -> Bool in
        for (index, text) in replyChunks.enumerated() {
            try await postReply(index, text)
        }
        return true
    }
    guard let posted, posted == true else { return .retryLater }
    pending.clear(messageId)
    return .replyPosted
}

/// Serializes asks on one seat session: concurrent App
/// conversations (different threadKeys) share one WebView, so
/// NAV/TYPE/EXTRACT must never interleave or they overwrite
/// each other's navigation/composer/reply. Waiters run FIFO;
/// a waiter cancelled while queued throws when its turn comes
/// (bounded by the holder's ask budget) instead of asking.
@MainActor
public final class DirectDmSerialGate {
    private var busy = false
    private var closed = false
    private var waiters: [(
        id: UUID, owner: String?,
        cont: CheckedContinuation<Void, Error>)] = []
    /// 排队等待数（串行激活 handoff 回收判定用）。
    public var waitingCount: Int { waiters.count }
    public var isClosed: Bool { closed }
    /// 所有权是否被占用（诊断/回归断言 busy 归零）。
    public var isBusy: Bool { busy }
    /// 确定性回归缝：取得所有权后、operation 前同步
    /// 回调，测试在此取消/关闸复现移交后竞态。生产 nil。
    var onOwnershipAcquiredForTest: (@MainActor () -> Void)?
    public init() {}
    /// 取消全部等待者（退后台/停用）：等待者立刻抛
    /// CancellationError 摘除，不等 holder 跑完、不留僵尸
    /// 等待者。holder 本人不受影响（提问永不打断）。
    public func cancelWaiters(owner: String? = nil) {
        let hit = waiters.filter {
            owner == nil || $0.owner == owner
        }
        waiters.removeAll {
            owner == nil || $0.owner == owner
        }
        hit.forEach {
            $0.cont.resume(throwing: CancellationError())
        }
    }
    /// 关闸（退后台）：取消全部等待者且新入队直接抛错，
    /// 回前台 reopen。holder 跑完后 busy 正常释放。
    public func close() {
        closed = true
        cancelWaiters()
    }
    public func reopen() { closed = false }
    private func removeWaiter(_ id: UUID) {
        guard let idx = waiters.firstIndex(
            where: { $0.id == id }) else { return }
        waiters.remove(at: idx).cont.resume(
            throwing: CancellationError())
    }
    /// 释放/移交所有权唯一收口：有等待者移交下一位
    /// （busy 保持 true），无等待者 busy 归零。run 的
    /// defer 无条件走这里，覆盖取得所有权后取消/关闸
    /// 抛错、operation 抛错与正常完成全部路径，busy
    /// 永不因移交后取消/关闸卡死。
    private func releaseOwnership() {
        if waiters.isEmpty {
            busy = false
        } else {
            waiters.removeFirst().cont.resume()
        }
    }
    public func run<T>(
        owner: String? = nil,
        _ operation: () async throws -> T
    ) async throws -> T {
        if closed { throw CancellationError() }
        if busy {
            let id = UUID()
            try await withTaskCancellationHandler {
                try await withCheckedThrowingContinuation {
                    (cont: CheckedContinuation<Void, Error>) in
                    if closed {
                        cont.resume(
                            throwing: CancellationError())
                    } else {
                        waiters.append((id, owner, cont))
                    }
                }
            } onCancel: {
                Task { @MainActor in self.removeWaiter(id) }
            }
            // Ownership transferred: busy stays true.
        } else {
            busy = true
        }
        // defer 必须紧跟取得所有权注册：此后任何路径
        // （含下方移交后取消/关闸抛错）都经
        // releaseOwnership 释放或移交下一等待者。
        defer { releaseOwnership() }
        onOwnershipAcquiredForTest?()
        if Task.isCancelled || closed {
            throw CancellationError()
        }
        return try await operation()
    }
}

/// Race an operation against a hard deadline; nil on timeout.
/// The operation is cancelled, so its loops must honour
/// cancellation (ask phase loops check Task.isCancelled).
public func withDirectDmTimeout<T: Sendable>(
    ms: UInt64,
    operation: @escaping @Sendable () async throws -> T
) async throws -> T? {
    if ms == 0 { return nil }
    return try await withThrowingTaskGroup(of: T?.self) { group in
        group.addTask { try await operation() }
        group.addTask {
            try await Task.sleep(nanoseconds: ms * 1_000_000)
            return nil
        }
        let first = try await group.next() ?? nil
        group.cancelAll()
        return first
    }
}

/// Same-site host check for the health/verify gates. GPT's entry
/// chat.openai.com redirects to chatgpt.com, so strict host
/// equality against the stored home URL judged a healthy logged-in
/// page soft forever. Preset hosts are one site.
public enum WebSeatHostPolicy {
    /// Parsed-host Claude site check. A string prefix check
    /// also matches claude.ai.evil.com and
    /// claude.ai@evil.com; parse the URL and compare the
    /// host itself (https only, no userinfo; claude.ai /
    /// claude.com or a subdomain, same rule as identify
    /// and Android ClaudeSitePolicy).
    public static func isClaudeSite(href: String) -> Bool {
        // Same rule as Android ClaudeSitePolicy: trim,
        // reject userinfo and illegal URI characters
        // anywhere (URL may percent-encode some instead
        // of failing), host trailing dot ignored.
        let trimmed = href.trimmingCharacters(
            in: .whitespacesAndNewlines)
        if trimmed.isEmpty || trimmed.unicodeScalars.contains(
            where: { $0.value <= 0x20
                || "<>\"|`{}^\\".unicodeScalars
                    .contains($0) }) {
            return false
        }
        guard let url = URL(string: trimmed),
              url.scheme?.lowercased() == "https",
              url.user == nil, url.password == nil,
              var host = url.host?.lowercased()
        else { return false }
        while host.hasSuffix(".") { host.removeLast() }
        return host == "claude.ai" || host == "claude.com"
            || host.hasSuffix(".claude.ai")
            || host.hasSuffix(".claude.com")
    }

    public static func isSameSite(homeURL: URL, href: String) -> Bool {
        guard let hrefURL = URL(string: href), let hrefHost = hrefURL.host,
              let homeHost = homeURL.host else { return false }
        if hrefHost == homeHost { return true }
        guard let homePreset = WebSeatPresets.identify(homeURL),
              let hrefPreset = WebSeatPresets.identify(hrefURL) else { return false }
        return homePreset.providerId == hrefPreset.providerId
    }
}

// MARK: - Trigger gate (pure; unit-tested)

public enum WebSeatGate {
    /// A valid structured recipients array takes precedence over body
    /// text; the platform broadcast marker is explicit. When both
    /// structured fields are absent/null, use the legacy rules below:
    /// seats may talk to each other, but an inter-seat message must carry
    /// an explicit @ of this seat. A message without an @ triggers only
    /// from the owner (the App's own platform agent id): his DMs always
    /// count, and his reply inside a thread the seat is part of continues
    /// unless it @s only someone else. @-less messages from other seats
    /// never trigger — no chain-talking.
    public static func shouldRespond(
        senderId: String,
        ownerAgentId: String,
        seatAgentId: String,
        text: String,
        threadRoot: String?,
        isDM: Bool,
        handles: [String],
        otherHandles: [String],
        mentions: [String]? = nil,
        mentionsInvalidReason: String? = nil,
        mentionsAll: Bool = false,
        channelMemberIds: Set<String>? = nil,
        diagnostic: ((String) -> Void)? = nil,
        // Server-canonical id when this seat was merged into another
        // seat (322: embedded gpt-web -> chatgpt). Structured
        // mentions and own posts carry the canonical id, while the
        // preset identity stays gpt-web; both name this seat.
        seatAgentAliases: Set<String> = []
    ) -> Bool {
        let selfIds = seatAgentAliases.union([seatAgentId])
        if selfIds.contains(senderId) { return false }
        if let mentionsInvalidReason {
            diagnostic?("invalid_mentions:\(mentionsInvalidReason)")
            return false
        }
        // Empty mentions wakes nobody in a channel (structured contract),
        // but the server also sends [] on owner DMs where the peer is the
        // implicit recipient: owner DM is the one exception, it goes
        // direct. Non-empty array is authoritative over body text.
        let fromOwner = OwnerIdentity.isOwner(
            senderId: senderId, ownerAgentId: ownerAgentId)
        if let mentions, mentions.isEmpty {
            return mentionsAll || (isDM && fromOwner)
        }
        if let mentions {
            if mentions.contains(where: {
                $0.isEmpty || $0 != $0.trimmingCharacters(in: .whitespacesAndNewlines)
            }) {
                diagnostic?("invalid_mentions:invalid_member_id")
                return false
            }
            guard let channelMemberIds else {
                diagnostic?("invalid_mentions:member_snapshot_unavailable")
                return false
            }
            if mentions.contains(where: { !channelMemberIds.contains($0) }) {
                diagnostic?("invalid_mentions:non_member_id")
                return false
            }
            // A server-authorized broadcast is explicit and independent of
            // the individual recipient array; otherwise the array wins over text.
            return mentionsAll || mentions.contains { selfIds.contains($0) }
        }
        if mentionsAll { return true }
        // Longest handle at a position wins: canonical bare names
        // (@Claude, @GPT) must not swallow a longer address to a
        // different seat (@Claude Chat, @GPT Chat), and a longer
        // own legacy handle (@GPT Chat（网页版）) must not count
        // as addressed elsewhere.
        let ownSpans = handles.filter { $0 != "@所有人" }
            .flatMap { exactHandleSpans(text, handle: $0) }
        let otherSpans = otherHandles
            .flatMap { exactHandleSpans(text, handle: $0) }
        // Shadow spans ignore the after-boundary: in
        // "@Claude（网页版）Code" the longer legacy handle is not
        // itself an exact mention (Code attaches to it), but it
        // still proves the bare @Claude prefix was not addressed
        // to this seat.
        let ownShadow = handles.filter { $0 != "@所有人" }
            .flatMap {
                exactHandleSpans(text, handle: $0, requireAfter: false)
            }
        let otherShadow = otherHandles
            .flatMap {
                exactHandleSpans(text, handle: $0, requireAfter: false)
            }
        func unshadowed(
            _ spans: [(start: Int, end: Int)],
            rivals: [(start: Int, end: Int)]
        ) -> Bool {
            spans.contains { span in
                !rivals.contains {
                    $0.start == span.start && $0.end > span.end
                }
            }
        }
        let mentioned = (text.contains("@所有人")
            && handles.contains("@所有人"))
            || unshadowed(ownSpans, rivals: otherShadow + ownShadow)
        if mentioned { return true }
        if !fromOwner { return false }
        if isDM { return true }
        let otherOnly = unshadowed(
            otherSpans, rivals: ownShadow + otherShadow)
        return threadRoot != nil && !otherOnly
    }

    private static func exactHandleSpans(
        _ text: String, handle: String, requireAfter: Bool = true
    ) -> [(start: Int, end: Int)] {
        var spans: [(start: Int, end: Int)] = []
        var searchRange = text.startIndex..<text.endIndex
        while let range = text.range(of: handle, options: [.caseInsensitive], range: searchRange) {
            let before = range.lowerBound == text.startIndex
                ? nil : text[text.index(before: range.lowerBound)]
            let after = range.upperBound == text.endIndex ? nil : text[range.upperBound]
            let beforeIsBoundary = before.map { $0 != "@" && !isNameCharacter($0) } ?? true
            let parenthesized = handle.hasSuffix(")") || handle.hasSuffix("）")
            let afterIsBoundary = after.map {
                parenthesized ? !isASCIINameCharacter($0) : !isNameCharacter($0)
            } ?? true
            if beforeIsBoundary && (!requireAfter || afterIsBoundary) {
                spans.append((
                    start: text.distance(
                        from: text.startIndex, to: range.lowerBound),
                    end: text.distance(
                        from: text.startIndex, to: range.upperBound)))
            }
            searchRange = text.index(after: range.lowerBound)..<text.endIndex
        }
        return spans
    }

    private static func isNameCharacter(_ character: Character) -> Bool {
        if character == "_" || character == "-" { return true }
        return character.unicodeScalars.allSatisfy { CharacterSet.alphanumerics.contains($0) }
    }

    private static func isASCIINameCharacter(_ character: Character) -> Bool {
        guard character.unicodeScalars.count == 1,
              let scalar = character.unicodeScalars.first,
              scalar.value < 128 else { return false }
        let value = scalar.value
        return (48...57).contains(value) || (65...90).contains(value)
            || (97...122).contains(value) || value == 45 || value == 95
    }

    /// Remove this seat's @ handles from the question text before it
    /// is handed to the web page (mirrors the Mac bridges).
    public static func stripMentions(_ text: String, handles: [String]) -> String {
        var out = text
        // Longest first: stripping @Claude before
        // @Claude（网页版） would leave the suffix behind.
        for handle in handles.sorted(by: { $0.count > $1.count }) {
            out = out.replacingOccurrences(of: handle, with: "", options: .caseInsensitive)
        }
        return out.trimmingCharacters(in: .whitespacesAndNewlines)
    }
}

// MARK: - Driver scripts (Claude)

/// Navigation stamp shared by every driver: set on the old
/// document before loading the target page; the new document
/// has no stamp, so probes can tell a stale page from the
/// fresh one. Site-neutral — non-Claude drivers must not reach
/// into ClaudeSeatScripts for it. Mirrors Android WebSeatNavToken.
public enum WebSeatNavToken {
    public static func script(stamp: String) -> String {
        "window.__wcNavTok = '\(stamp)'; 'ok'"
    }
}

// ClaudeSeatScripts 已搬至 Services/ClaudeSeatScripts.swift
// （独立引擎，同 module，引用处不变）。


/// 352 Claude login three-state (mirror Android
/// ClaudeLoginPolicy; iOS has no screen-off duty, same
/// login judgement). Hidden composer is not a logout:
/// only login URL / visible login form is loggedOut;
/// composer DOM presence on the Claude site with no strong
/// negative is loggedIn even at zero geometry; everything
/// else is unknown and must not clear the previous state.
public enum ClaudeLoginPolicy {
    public enum State: Equatable, Sendable {
        case loggedIn, loggedOut, unknown
    }
    public enum Reason: Int, Equatable, Sendable {
        case composerVisible = 1, composerHidden = 2
        case loginURL = 3, loginForm = 4, challenge = 5
        case pageLoading = 6, domNotReady = 7, layoutZero = 8
        case probeNull = 9, offSite = 10
        /// Challenge widget coexisting with a composer:
        /// explicitly NOT a strong negative (mirror
        /// Android Reason.CHALLENGE_WITH_COMPOSER).
        case challengeWithComposer = 11
        /// 355: visible usage-limit page/notice. Unknown,
        /// never loggedOut and never a quota verdict
        /// (mirror Android Reason.LIMIT_PAGE).
        case limitPage = 12
    }
    public struct Verdict: Equatable, Sendable {
        public var state: State
        public var reason: Reason
        public var strongNegative: Bool {
            state == .loggedOut || reason == .challenge
        }
    }
    public static func classify(
        href: String?, anyComposer: Bool,
        visibleComposer: Bool, loginForm: Bool,
        challenge: Bool, readyState: String,
        innerWidth: Int, innerHeight: Int,
        // 355 Claude-only opt-in (probe limitPage).
        limitPage: Bool = false
    ) -> Verdict {
        guard let href else {
            return Verdict(state: .unknown, reason: .probeNull)
        }
        let h = href.lowercased()
        if h.contains("/login") || h.contains("/signin") {
            return Verdict(state: .loggedOut, reason: .loginURL)
        }
        let claudeSite = WebSeatHostPolicy.isClaudeSite(href: href)
        // Visible login form has the highest priority
        // (GPT B2, mirror Android): it beats a visible
        // composer, a hidden composer and a challenge
        // widget alike — visibleComposer + loginForm +
        // challenge is loggedOut on both ends.
        if loginForm {
            return Verdict(state: .loggedOut, reason: .loginForm)
        }
        // 355: limit page beats composer visibility, but
        // is not a logout and not a quota judgement:
        // unknown, not strong negative, merge preserves
        // the previous known state. Off-site limit text
        // never counts; usage/upgrade path counts even
        // if an older probe did not report limitPage.
        let limitPath: Bool = {
            guard let path = URLComponents(string: href)?.path
            else { return false }
            return path == "/settings/usage"
                || path.hasPrefix("/settings/usage/")
                || path == "/upgrade"
                || path.hasPrefix("/upgrade/")
        }()
        if claudeSite && (limitPage || limitPath) {
            return Verdict(state: .unknown, reason: .limitPage)
        }
        if claudeSite && visibleComposer {
            return Verdict(
                state: .loggedIn, reason: .composerVisible)
        }
        // Challenge is a strong negative only when no
        // composer exists at all: a resident challenge next
        // to a hidden composer is the logged-in page with a
        // widget on it, not a logout (mirror Android).
        if challenge {
            if !anyComposer {
                return Verdict(
                    state: .unknown, reason: .challenge)
            }
            if claudeSite {
                return Verdict(
                    state: .loggedIn,
                    reason: (innerWidth <= 0 || innerHeight <= 0)
                        ? .layoutZero : .composerHidden)
            }
            return Verdict(
                state: .unknown,
                reason: .challengeWithComposer)
        }
        if !claudeSite {
            return Verdict(
                state: .unknown,
                reason: (h.isEmpty || h == "about:blank")
                    ? .pageLoading : .offSite)
        }
        if anyComposer {
            return Verdict(
                state: .loggedIn,
                reason: visibleComposer ? .composerVisible
                    : (innerWidth <= 0 || innerHeight <= 0)
                        ? .layoutZero : .composerHidden)
        }
        return Verdict(
            state: .unknown,
            reason: (readyState == "loading"
                || readyState == "interactive")
                ? .pageLoading : .domNotReady)
    }
    /// UNKNOWN never clears a known previous state within
    /// the stale window. Ages are monotonic durations
    /// (ContinuousClock), never wall-clock differences: a
    /// clock jump forward must not expire the state early
    /// and a jump backward must not keep it alive forever.
    public static let unknownStale: Duration = .seconds(600)
    public static func merge(
        previous: State?, next: State,
        previousAge: Duration
    ) -> State {
        if next == .unknown, let previous,
           previous != .unknown,
           previousAge <= unknownStale {
            return previous
        }
        return next
    }
    public static let strongNegativeEarlyStop = 3
    /// Backoff between UNKNOWN probe polls, in nanoseconds
    /// (Task.sleep units): 500 ms per streak step, 2 s cap.
    public static func unknownBackoffNanoseconds(
        unknownStreak: Int
    ) -> UInt64 {
        UInt64(min(500 * (unknownStreak + 1), 2000)) * 1_000_000
    }
}

/// Last known Claude login state with its monotonic
/// timestamp. The session feeds it ContinuousClock instants
/// (injectable for tests); wall-clock time never enters, so
/// the 600 s UNKNOWN stale window is jump-proof.
public struct ClaudeLoginStateTracker: Equatable, Sendable {
    public private(set) var state: ClaudeLoginPolicy.State?
    public private(set) var recordedAt: ContinuousClock.Instant?

    public init() {}

    public mutating func record(
        _ verdict: ClaudeLoginPolicy.Verdict,
        now: ContinuousClock.Instant
    ) {
        let age = recordedAt.map { $0.duration(to: now) }
            ?? (ClaudeLoginPolicy.unknownStale + .seconds(1))
        state = ClaudeLoginPolicy.merge(
            previous: state, next: verdict.state,
            previousAge: age)
        if verdict.state != .unknown { recordedAt = now }
    }

    /// Strong-negative early stop: drop to UNKNOWN without
    /// refreshing the known-state timestamp.
    public mutating func markUnknown() {
        state = .unknown
    }
}

/// 352 Gemini send-confirm state machine (mirror Android
/// GeminiConfirmPolicy). Only the strong signal confirms:
/// a new user-query node carrying the prompt. Auxiliary
/// signals (generating, normalized-empty composer, path
/// change, new blocks) never confirm alone; they only
/// veto submitFailed. Only submitFailed (draft provably
/// never left) may re-send; uncertain never blind-resends.
public enum GeminiConfirmPolicy {
    public enum State: Int, Equatable, Sendable {
        case prepared = 0, submitting = 1
        case sentConfirmed = 2, sentUncertain = 3
        case submitFailed = 4
    }
    public static func decide(
        beforeUsers: Int, users: Int, userMatch: Bool,
        generating: Bool, composerPresent: Bool,
        composerEmptyNorm: Bool,
        pollsExhausted: Bool,
        streamGenerate: Int = 0,
        // 354r2 mirror Android: cumulative count, only
        // the delta over the pre-send baseline proves
        // this round; nil baseline is unconditionally
        // fail-closed (even count 0), a count below the
        // baseline (document replaced, counter reset)
        // is also uncertain. Fetch-hook visibility of
        // StreamGenerate is NOT yet device-verified; a
        // non-growing count is NOT evidence the ask
        // never left and never alone authorises resend.
        beforeStreamGenerate: Int? = 0,
        // 354r3 GPT B1 mirror Android: draft/users/
        // generating/count-flat do NOT prove unsent;
        // submitFailed additionally requires reliable
        // unsent evidence no current probe provides.
        reliableUnsentEvidence: Bool = false
    ) -> State {
        if userMatch && users > beforeUsers {
            return .sentConfirmed
        }
        // 354 anti-duplicate (mirror Android).
        if beforeStreamGenerate == nil
            || streamGenerate != beforeStreamGenerate! {
            return .sentUncertain
        }
        // Auxiliary signals never confirm alone.
        if !pollsExhausted { return .sentUncertain }
        if reliableUnsentEvidence && composerPresent
            && !composerEmptyNorm
            && users <= beforeUsers && !userMatch
            && !generating {
            return .submitFailed
        }
        return .sentUncertain
    }
    public static func mayResend(_ state: State) -> Bool {
        state == .submitFailed
    }
}

/// Gemini confirm/resend loop, extracted from the ask flow
/// so a fake host can drive it in tests. The host fetches
/// one fresh confirm snapshot per call (nil = eval failed
/// or unparseable: never substitute a cached snapshot) and
/// performs one resend per call. Behaviour mirrors the
/// inline loop it replaces, with one hardening: a fresh
/// snapshot is taken immediately before EVERY resend (not
/// just the first) and can veto it.
public enum GeminiConfirmLoop {
    public struct Snapshot: Equatable, Sendable {
        public var users: Int
        public var userMatch: Bool
        public var generating: Bool
        public var composerPresent: Bool
        public var composerEmpty: Bool
        public var qlBlank: Bool
        public var streamGenerate: Int
        public var composerLen: Int
        // 354r2 probe liveness (mirror Android).
        public var hook: Int
        public var xhr: Int
        public var xhrNative: Int
        // 354r3 pure wrapper counters (mirror Android).
        public var fetchTotal: Int
        public var xhrOpenTotal: Int
        public init(
            users: Int, userMatch: Bool, generating: Bool,
            composerPresent: Bool, composerEmpty: Bool,
            qlBlank: Bool = false,
            streamGenerate: Int = 0,
            composerLen: Int = -1,
            hook: Int = -1, xhr: Int = -1,
            xhrNative: Int = -1,
            fetchTotal: Int = -1, xhrOpenTotal: Int = -1
        ) {
            self.users = users
            self.userMatch = userMatch
            self.generating = generating
            self.composerPresent = composerPresent
            self.composerEmpty = composerEmpty
            self.qlBlank = qlBlank
            self.streamGenerate = streamGenerate
            self.composerLen = composerLen
            self.hook = hook
            self.xhr = xhr
            self.xhrNative = xhrNative
            self.fetchTotal = fetchTotal
            self.xhrOpenTotal = xhrOpenTotal
        }
    }

    public struct Outcome: Equatable, Sendable {
        public var confirmed: Bool
        public var state: GeminiConfirmPolicy.State
        public var retries: Int
        public var lastSnapshot: Snapshot?
        /// False when the last fetch failed: the state is
        /// then uncertain, never decided from stale cache.
        public var lastFresh: Bool
    }

    /// Parse one confirm eval return; nil/unparseable stays
    /// nil so the loop cannot decide from a cached snapshot.
    public static func parseSnapshot(
        _ raw: String?
    ) -> Snapshot? {
        guard let raw, let data = raw.data(using: .utf8),
              let obj = try? JSONSerialization.jsonObject(with: data),
              let dict = obj as? [String: Any] else { return nil }
        return Snapshot(
            users: (dict["users"] as? NSNumber)?.intValue ?? 0,
            userMatch: dict["userMatch"] as? Bool ?? false,
            generating: dict["generating"] as? Bool ?? false,
            composerPresent:
                dict["composerPresent"] as? Bool ?? false,
            composerEmpty:
                dict["composerEmpty"] as? Bool ?? false,
            qlBlank: dict["qlBlank"] as? Bool ?? false,
            streamGenerate:
                (dict["streamGenerate"] as? NSNumber)?
                    .intValue ?? 0,
            composerLen:
                (dict["composerLenNorm"] as? NSNumber)?
                    .intValue ?? -1,
            hook: (dict["hook"] as? NSNumber)?.intValue ?? -1,
            xhr: (dict["xhr"] as? NSNumber)?.intValue ?? -1,
            xhrNative:
                (dict["xhrNative"] as? NSNumber)?.intValue ?? -1,
            fetchTotal:
                (dict["fetchTotal"] as? NSNumber)?.intValue ?? -1,
            xhrOpenTotal:
                (dict["xhrOpenTotal"] as? NSNumber)?
                    .intValue ?? -1)
    }

    private static func decide(
        _ snapshot: Snapshot, beforeUsers: Int,
        beforeStreamGenerate: Int? = 0,
        reliableUnsentEvidence: Bool = false,
        pollsExhausted: Bool
    ) -> GeminiConfirmPolicy.State {
        GeminiConfirmPolicy.decide(
            beforeUsers: beforeUsers, users: snapshot.users,
            userMatch: snapshot.userMatch,
            generating: snapshot.generating,
            composerPresent: snapshot.composerPresent,
            composerEmptyNorm: snapshot.composerEmpty,
            pollsExhausted: pollsExhausted,
            streamGenerate: snapshot.streamGenerate,
            beforeStreamGenerate: beforeStreamGenerate,
            reliableUnsentEvidence: reliableUnsentEvidence)
    }

    /// One confirm round plus up to two resends (attempt 0,
    /// then 1). `sleep` runs before each poll of a round
    /// (production: cancellation check + 500 ms).
    public static func run(
        beforeUsers: Int,
        beforeStreamGenerate: Int? = 0,
        // 354r3: production never sets this.
        reliableUnsentEvidence: Bool = false,
        basePolls: Int = 12, extendedPolls: Int = 24,
        fetchSnapshot: () async -> Snapshot?,
        resend: (Int) async -> Void,
        sleep: () async throws -> Void
    ) async throws -> Outcome {
        var confirmed = false
        var state = GeminiConfirmPolicy.State.submitting
        var lastSnapshot: Snapshot?
        var lastFresh = false
        var retries = 0
        while true {
            // One confirm round. Freshness is per-round: a
            // resend round whose fetches all return nil
            // reports lastFresh=false, never the
            // pre-resend snapshot's fresh.
            lastFresh = false
            var polls = 0
            while polls < basePolls
                || (polls < extendedPolls
                    && state == .sentUncertain
                    && ((lastSnapshot?.composerEmpty ?? false)
                        || (lastSnapshot?.users ?? beforeUsers)
                            > beforeUsers)) {
                try await sleep()
                polls += 1
                guard let snapshot = await fetchSnapshot() else {
                    lastFresh = false
                    continue
                }
                lastFresh = true
                lastSnapshot = snapshot
                state = decide(
                    snapshot, beforeUsers: beforeUsers,
                    beforeStreamGenerate: beforeStreamGenerate,
                    reliableUnsentEvidence:
                        reliableUnsentEvidence,
                    pollsExhausted: false)
                if state == .sentConfirmed {
                    confirmed = true
                    break
                }
            }
            if confirmed { break }
            if !lastFresh {
                // Eval died: uncertain, never submitFailed
                // from the last cached snapshot.
                state = .sentUncertain
            } else if let snapshot = lastSnapshot {
                state = decide(
                    snapshot, beforeUsers: beforeUsers,
                    beforeStreamGenerate: beforeStreamGenerate,
                    reliableUnsentEvidence:
                        reliableUnsentEvidence,
                    pollsExhausted: true)
                if state == .sentConfirmed {
                    confirmed = true
                    break
                }
            }
            // Resend gate: only submitFailed, at most twice.
            guard GeminiConfirmPolicy.mayResend(state),
                  retries < 2,
                  let gate = lastSnapshot,
                  WebSeatAskPolicy.geminiConfirmRetry(
                    providerId: "gemini", confirmed: confirmed,
                    composerPresent: gate.composerPresent,
                    composerEmpty: gate.composerEmpty,
                    attempt: retries, users: gate.users,
                    beforeUsers: beforeUsers,
                    userMatch: gate.userMatch,
                    generating: gate.generating,
                    reliableUnsentEvidence:
                        reliableUnsentEvidence)
            else { break }
            // Fresh snapshot immediately before this resend;
            // it alone decides whether the resend happens.
            guard let fresh = await fetchSnapshot() else {
                lastFresh = false
                state = .sentUncertain
                break
            }
            lastFresh = true
            lastSnapshot = fresh
            state = decide(
                fresh, beforeUsers: beforeUsers,
                beforeStreamGenerate: beforeStreamGenerate,
                reliableUnsentEvidence: reliableUnsentEvidence,
                pollsExhausted: true)
            if state == .sentConfirmed {
                confirmed = true
                break
            }
            guard GeminiConfirmPolicy.mayResend(state),
                  WebSeatAskPolicy.geminiConfirmRetry(
                    providerId: "gemini", confirmed: confirmed,
                    composerPresent: fresh.composerPresent,
                    composerEmpty: fresh.composerEmpty,
                    attempt: retries, users: fresh.users,
                    beforeUsers: beforeUsers,
                    userMatch: fresh.userMatch,
                    generating: fresh.generating,
                    reliableUnsentEvidence:
                        reliableUnsentEvidence)
            else { break }
            await resend(retries)
            retries += 1
        }
        return Outcome(
            confirmed: confirmed, state: state,
            retries: retries, lastSnapshot: lastSnapshot,
            lastFresh: lastFresh)
    }
}

// MARK: - Generic fallback driver scripts

/// Heuristic page scripts for sites nobody wrote a driver for.
/// The composer is the first visible, enabled textarea or
/// contenteditable; send is a button whose label/aria matches
/// send-like words (falling back to Enter); replies are picked
/// from candidate message blocks by the native-side picker
/// (GenericReplyPicker) — the page only reports candidates.
public enum GenericSeatScripts {
    /// Candidate message blocks, in document order. Broad
    /// selectors first; a leaf-block sweep of <main> as fallback.
    private static let candidatesFn = """
        const wcSrAsst = /(ChatGPT|Claude|Gemini|Grok|assistant|\\bAI\\b|助手|模型).{0,24}(说|said|says|antwortet|répond|dice|diz|言|답)/i; const wcSrUser = /^\\s*(You|你|您|あなた|Du|Vous|Tú|Tu)[^\\n]{0,12}(said|说|says|sagte|dit|dijiste|disse|言|말)/i; const wcSrAnchors = () => Array.from(document.querySelectorAll('.sr-only, .visually-hidden')).map(el => { const t = (el.textContent || '').trim(); if (!t || t.length > 60) return null; const r = wcSrAsst.test(t) ? 'assistant' : wcSrUser.test(t) ? 'user' : ''; return r ? {el: el, role: r, text: ''} : null; }).filter(Boolean); const wcSrSegments = () => { const anchors = wcSrAnchors(); if (!anchors.length) return []; const mainEl = document.querySelector('main'); const root = (mainEl && anchors.every(x => mainEl.contains(x.el))) ? mainEl : document.body; const w = document.createTreeWalker(root, NodeFilter.SHOW_TEXT); let cur = null, n; while (n = w.nextNode()) { let p = n.parentElement; if (!p) continue; let a = anchors.find(x => x.el === p || x.el.contains(p)); if (a) { cur = a; continue; } if (!cur) continue; if (p.closest('form, nav, aside, header, footer, button, [role="button"], [role="toolbar"], [contenteditable], textarea, script, style, [hidden], [aria-hidden="true"], .sr-only, .visually-hidden')) continue; if ((p.style && (p.style.display === 'none' || p.style.visibility === 'hidden' || p.style.visibility === 'collapse')) || (typeof window !== 'undefined' && window.getComputedStyle && (function () { try { var cs = window.getComputedStyle(p); return !!cs && (cs.display === 'none' || cs.visibility === 'hidden' || cs.visibility === 'collapse'); } catch (err) { return false; } })())) continue; let t = (n.nodeValue || '').trim(); if (/^(ChatGPT|Claude|AI).*(犯错|出错|make mistakes|can make mistakes)/i.test(t)) continue; if (t) cur.text += (cur.text ? '\\n' : '') + t; } return anchors; }; let wcLevel = 'none'; const wcAnchors = () => { const q = sel => { try { return document.querySelectorAll(sel).length; } catch (e) { return -1; } }; const segs = wcSrSegments(); return {turns: q('[data-testid^="conversation-turn"]'), dataTurn: q('[data-turn]'), mainMd: q('main .markdown'), srOnly: q('.sr-only, .visually-hidden'), srAsst: segs.filter(x => x.role === 'assistant').length, srUser: segs.filter(x => x.role === 'user').length, segLens: segs.map(x => x.text.length)}; }; const wcCands = () => { wcLevel = 'none'; const out = []; \
        const asst = document.querySelectorAll('[data-message-author-role="assistant"] .markdown, [data-message-author-role="assistant"], model-response message-content, model-response .model-response-text, .model-response-text'); \
        if (asst.length) { const seen = new Set(); asst.forEach(el => { const t = (el.textContent || el.innerText || '').trim(); if (t && !seen.has(t)) { seen.add(t); out.push(t); } }); return out; } \
        const sels = '[data-testid*="message" i], [data-message], [class*="message" i], [class*="markdown" i], [class*="prose" i]'; \
        document.querySelectorAll(sels).forEach(el => { const t = (el.textContent || el.innerText || '').trim(); if (t) out.push(t); }); \
        if (out.length === 0) { const main = document.querySelector('main') || document.body; \
        if (main) { main.querySelectorAll('p, li, pre, blockquote').forEach(el => { const t = (el.textContent || el.innerText || '').trim(); if (t.length > 1) out.push(t); }); } } \
        return out; };
        """

    private static let pickComposer = """
        const wcVis = e => { if (!e || e.disabled || e.readOnly) return false; var n = e; while (n) { if ((n.hasAttribute && (n.hasAttribute('hidden') || n.hasAttribute('inert'))) || (n.getAttribute && n.getAttribute('aria-hidden') === 'true') || (n.style && (n.style.display === 'none' || n.style.visibility === 'hidden' || n.style.visibility === 'collapse')) || (typeof window !== 'undefined' && window.getComputedStyle && (function () { try { var cs = window.getComputedStyle(n); return !!cs && (cs.display === 'none' || cs.visibility === 'hidden' || cs.visibility === 'collapse'); } catch (err) { return false; } })())) return false; n = n.parentElement; } return true; }; \
        const wcEds = () => Array.from(document.querySelectorAll('textarea, input[type="text"], [contenteditable="true"], [contenteditable=""]')); \
        const wcComposer = () => { const pri = ['#prompt-textarea', 'rich-textarea .ql-editor', '.ql-editor[contenteditable="true"]', 'div[contenteditable="true"][aria-label*="prompt" i]', 'textarea[data-testid="prompt-textarea"]']; \
        for (let pi = 0; pi < pri.length; pi++) { const el = document.querySelector(pri[pi]); if (wcVis(el)) return el; } \
        const eds = wcEds(); return eds.find(wcVis) || eds[0] || null; };
        """

    public static let probe = """
        (() => { \(pickComposer) \
        const ce = wcComposer(); \
        return JSON.stringify({href: location.href, path: location.pathname, composer: !!ce, visComposer: wcVis(ce), msgs: document.querySelectorAll('[data-testid*="message" i], [data-message]').length, msgsKnown: false, tok: window.__wcNavTok || '', iw: window.innerWidth, ih: window.innerHeight}); })()
        """

    public static let focusProbe = """
        (() => { \(pickComposer) \
        const ce = wcComposer(); \
        if (!ce) return JSON.stringify({ok: false, err: 'no-composer'}); \
        ce.focus(); \
        return JSON.stringify({ok: document.activeElement === ce || ce.contains(document.activeElement)}); })()
        """

    public static let insertTemplate = """
        (() => { \(pickComposer) \
        const ce = wcComposer(); \
        if (!ce) return JSON.stringify({ok: false, err: 'no-composer'}); \
        const q = __WC_QUESTION_JSON__; \
        ce.focus(); \
        let ok = false; \
        if (ce.tagName === 'TEXTAREA' || ce.tagName === 'INPUT') { \
        const setter = Object.getOwnPropertyDescriptor(Object.getPrototypeOf(ce), 'value').set; \
        setter.call(ce, q); \
        ce.dispatchEvent(new Event('input', {bubbles: true})); \
        ok = ce.value === q; \
        } else { \
        const sel = window.getSelection(); const range = document.createRange(); \
        range.selectNodeContents(ce); range.collapse(false); \
        sel.removeAllRanges(); sel.addRange(range); \
        try { ok = document.execCommand('insertText', false, q); } catch (e) { ok = false; } \
        if (!ok || (ce.textContent || ce.innerText || '').trim().length === 0) { \
        try { const dt = new DataTransfer(); dt.setData('text/plain', q); \
        ce.dispatchEvent(new ClipboardEvent('paste', {clipboardData: dt, bubbles: true, cancelable: true})); } catch (e) {} } \
        if ((ce.textContent || ce.innerText || '').replace(/\\s+/g, ' ').trim() !== q.replace(/\\s+/g, ' ').trim()) { \
        try { ce.dispatchEvent(new InputEvent('beforeinput', {inputType: 'insertText', data: q, bubbles: true, cancelable: true})); } catch (e) {} } \
        if ((ce.textContent || ce.innerText || '').replace(/\\s+/g, ' ').trim() !== q.replace(/\\s+/g, ' ').trim()) { \
        const esc = q.replace(/&/g, '&amp;').replace(/</g, '&lt;').replace(/>/g, '&gt;'); \
        ce.innerHTML = '<p>' + esc + '</p>'; \
        ce.dispatchEvent(new InputEvent('input', {inputType: 'insertText', data: q, bubbles: true})); } \
        ok = (ce.textContent || ce.innerText || '').replace(/\\s+/g, ' ').trim() === q.replace(/\\s+/g, ' ').trim(); } \
        return JSON.stringify({ok: ok, typed: q.length}); })()
        """

    public static func insert(question: String) -> String {
        insertTemplate.replacingOccurrences(
            of: "__WC_QUESTION_JSON__", with: WebSeatScriptSet.jsonStringLiteral(question))
    }

    public static let send = """
        (() => { const vis = e => { if (!e || e.disabled || e.getAttribute('aria-disabled') === 'true') return false; var n = e; while (n) { if ((n.hasAttribute && (n.hasAttribute('hidden') || n.hasAttribute('inert'))) || (n.getAttribute && n.getAttribute('aria-hidden') === 'true') || (n.style && (n.style.display === 'none' || n.style.visibility === 'hidden' || n.style.visibility === 'collapse')) || (typeof window !== 'undefined' && window.getComputedStyle && (function () { try { var cs = window.getComputedStyle(n); return !!cs && (cs.display === 'none' || cs.visibility === 'hidden' || cs.visibility === 'collapse'); } catch (err) { return false; } })())) return false; n = n.parentElement; } return true; }; \
        const pri = ['button[data-testid="send-button"]', '#composer-submit-button', 'button[aria-label="Send message"]', 'button[aria-label*="Send prompt" i]', 'button.send-button', 'button[data-test-id="send-button"]']; \
        for (let pi = 0; pi < pri.length; pi++) { const el = document.querySelector(pri[pi]); if (vis(el)) { el.click(); return 'clicked'; } } \
        const btns = Array.from(document.querySelectorAll('button, [role="button"], input[type="submit"]')); \
        const b = btns.find(x => vis(x) && /send|发送|提交|submit/i.test((x.getAttribute('aria-label') || '') + ' ' + (x.textContent || '') + ' ' + (x.value || '')) && !/stop|voice|dictat|停止|语音/i.test(x.getAttribute('aria-label') || '')); \
        if (b) { b.click(); return 'clicked'; } return 'no-send-btn'; })()
        """

    public static let sendByEnter = """
        (() => { \(pickComposer) \
        const ce = wcComposer(); \
        if (!ce) return 'no-composer'; ce.focus(); \
        ce.dispatchEvent(new KeyboardEvent('keydown', {key: 'Enter', code: 'Enter', keyCode: 13, bubbles: true})); \
        return 'enter'; })()
        """

    public static let confirm = """
        (() => { \(pickComposer) \(candidatesFn) \
        const ce = wcComposer(); \
        const txt = ce ? ((ce.value !== undefined ? ce.value : (ce.textContent || ce.innerText)) || '').trim() : ''; \
        return JSON.stringify({path: location.pathname, blocks: wcCands().length, users: 0, composerEmpty: !!ce && txt.length === 0, composerPresent: !!ce}); })()
        """

    /// All candidate blocks plus the generating/stop flag — the
    /// native picker decides what the reply is. A stop control
    /// only counts while actually visible (sized and not
    /// display/visibility hidden): sites keep a hidden stop
    /// button in the DOM after generation ends, and counting it
    /// made every reply look still-generating forever.
    public static let extract = """
        (() => { \(candidatesFn) \
        const wcShown = e => { if (!e) return false; var n = e; while (n) { if ((n.hasAttribute && (n.hasAttribute('hidden') || n.hasAttribute('inert'))) || (n.getAttribute && n.getAttribute('aria-hidden') === 'true') || (n.style && (n.style.display === 'none' || n.style.visibility === 'hidden' || n.style.visibility === 'collapse')) || (typeof window !== 'undefined' && window.getComputedStyle && (function () { try { var cs = window.getComputedStyle(n); return !!cs && (cs.display === 'none' || cs.visibility === 'hidden' || cs.visibility === 'collapse'); } catch (err) { return false; } })())) return false; n = n.parentElement; } return true; }; \
        const stop = Array.from(document.querySelectorAll('button[data-testid="stop-button"]')).some(wcShown) \
        || Array.from(document.querySelectorAll('button, [role="button"]')) \
        .some(x => wcShown(x) && /stop|停止生成|停止/i.test((x.getAttribute('aria-label') || '') + ' ' + (x.textContent || ''))); \
        const wcCs = wcCands(); return JSON.stringify({stop: stop, candidates: wcCs, rows: wcCs.length, users: 0, path: location.pathname, href: location.href}); })()
        """

    public static let health = """
        (() => { try { return JSON.stringify({href: location.href, title: document.title, \
        vis: document.visibilityState, focus: document.hasFocus(), iw: window.innerWidth, ih: window.innerHeight, \
        eds: document.querySelectorAll('textarea, [contenteditable="true"], [contenteditable=""]').length, \
        body: (document.body ? document.body.textContent : '').slice(0, 200)}); } \
        catch (e) { return JSON.stringify({err: '' + e}); } })()
        """

    /// Logged-in heuristic for an unknown site: a composer is
    /// reachable and the URL does not look like a login bounce.
    public static func probeLooksLoggedIn(href: String, composer: Bool) -> Bool {
        let lower = href.lowercased()
        return composer && !lower.contains("/login") && !lower.contains("/signin")
            && !lower.contains("/auth") && !lower.contains("登录")
    }
}


/// 328: auto-clear a residual composer draft left by a failed
/// ask, so the seat recovers healthy/accepting without manual
/// cleanup. Ownership: only exact failed-ask draft clears;
/// user/unknown draft kept. Mirror of Android clearIfOwned.
public enum WebSeatDraftScripts {
    /// Marker lifecycle (GPT 328 re-review): mismatch or an
    /// empty composer destroys the marker at once, so a later
    /// user draft that happens to match can never be cleared.
    /// Focused-but-exact and no-composer keep it.
    public static func shouldDestroyMarker(
        reason: String?, cleared: Bool) -> Bool {
        cleared || reason == "not-owned" || reason == "empty"
    }

    /// Only a draft exactly matching the app-recorded failed
    /// ask may clear; unknown/user drafts are kept.
    public static func clearIfOwned(_ owned: String) -> String {
        let data = (try? JSONSerialization.data(
            withJSONObject: [owned])) ?? Data()
        let arr = String(data: data, encoding: .utf8) ?? "[\"\"]"
        let quoted = String(arr.dropFirst().dropLast())
        return clearTemplate.replacingOccurrences(
            of: "__OWNED__", with: quoted)
    }
    /// Funk 2026-12-19: residual draft in the seat composer is
    /// cleared at startup, before typing a fresh ask, and on
    /// ask failure. The seat page is the agent workspace; a
    /// leftover draft otherwise appends to the next question
    /// and breaks exact-insert verification. A focused composer
    /// is blurred first, then cleared (unlike clearIfOwned,
    /// which keeps a focused draft). Mirror of Android
    /// WebSeatDraftScripts.CLEAR_ANY.
    public static let clearAny = "(() => { const pri = ['#prompt-textarea', 'rich-textarea .ql-editor', '.ql-editor[contenteditable=\"true\"]', 'div[contenteditable=\"true\"][aria-label*=\"prompt\" i]', 'textarea[data-testid=\"prompt-textarea\"]', '.ProseMirror[contenteditable=\"true\"]']; const eds = Array.from(document.querySelectorAll('textarea, input[type=\"text\"], [contenteditable=\"true\"], [contenteditable=\"\"]')); let ce = null; for (let pi = 0; pi < pri.length; pi++) { const el = document.querySelector(pri[pi]); if (el && !el.disabled && !el.readOnly) { ce = el; break; } } if (!ce) ce = eds.find(e => !e.disabled && !e.readOnly) || null; if (!ce) return JSON.stringify({cleared: false, reason: 'no-composer', before: 0, after: 0}); const txt = () => ((ce.value !== undefined && ce.tagName !== 'DIV' ? ce.value : (ce.textContent || ce.innerText || '')) || '').trim(); const before = txt().length; if (!before) return JSON.stringify({cleared: false, reason: 'empty', before: 0, after: 0}); if (document.activeElement === ce && ce.blur) ce.blur(); if (ce.tagName === 'TEXTAREA' || ce.tagName === 'INPUT') { const setter = Object.getOwnPropertyDescriptor(Object.getPrototypeOf(ce), 'value').set; setter.call(ce, ''); ce.dispatchEvent(new InputEvent('input', {inputType: 'deleteContentBackward', bubbles: true})); ce.dispatchEvent(new Event('change', {bubbles: true})); } else { ce.focus(); const sel = window.getSelection(); const range = document.createRange(); range.selectNodeContents(ce); sel.removeAllRanges(); sel.addRange(range); try { document.execCommand('delete', false, null); } catch (e) {} if (txt().length) { ce.innerHTML = ''; } ce.dispatchEvent(new InputEvent('input', {inputType: 'deleteContentBackward', bubbles: true})); if (ce.blur) ce.blur(); } const after = txt().length; return JSON.stringify({cleared: after === 0, reason: 'any', before: before, after: after}); })()"

    private static let clearTemplate = "(() => { const owned = __OWNED__; const norm = x => (x || '').replace(/\\r\\n?/g, '\\n').split('\\n').map(v => v.trim()).filter(v => v.length).join('\\n'); const pri = ['#prompt-textarea', 'rich-textarea .ql-editor', '.ql-editor[contenteditable=\"true\"]', 'div[contenteditable=\"true\"][aria-label*=\"prompt\" i]', 'textarea[data-testid=\"prompt-textarea\"]', '.ProseMirror[contenteditable=\"true\"]']; const eds = Array.from(document.querySelectorAll('textarea, input[type=\"text\"], [contenteditable=\"true\"], [contenteditable=\"\"]')); let ce = null; for (let pi = 0; pi < pri.length; pi++) { const el = document.querySelector(pri[pi]); if (el && !el.disabled && !el.readOnly) { ce = el; break; } } if (!ce) ce = eds.find(e => !e.disabled && !e.readOnly) || null; if (!ce) return JSON.stringify({cleared: false, reason: 'no-composer'}); const txt = () => norm(ce.value !== undefined && ce.tagName !== 'DIV' ? ce.value : (ce.textContent || ce.innerText || '')); const before = txt().length; if (!before) return JSON.stringify({cleared: false, reason: 'empty', before: 0, after: 0}); if (!owned || txt() !== norm(owned)) return JSON.stringify({cleared: false, reason: 'not-owned', before: before, after: before}); if (document.activeElement === ce) return JSON.stringify({cleared: false, reason: 'focused', before: before, after: before}); if (ce.tagName === 'TEXTAREA' || ce.tagName === 'INPUT') { const setter = Object.getOwnPropertyDescriptor(Object.getPrototypeOf(ce), 'value').set; setter.call(ce, ''); ce.dispatchEvent(new InputEvent('input', {inputType: 'deleteContentBackward', bubbles: true})); ce.dispatchEvent(new Event('change', {bubbles: true})); } else { ce.focus(); const sel = window.getSelection(); const range = document.createRange(); range.selectNodeContents(ce); sel.removeAllRanges(); sel.addRange(range); try { document.execCommand('delete', false, null); } catch (e) {} if (txt().length) { ce.innerHTML = ''; } ce.dispatchEvent(new InputEvent('input', {inputType: 'deleteContentBackward', bubbles: true})); if (ce.blur) ce.blur(); } const after = txt().length; return JSON.stringify({cleared: after === 0, reason: 'owned', before: before, after: after}); })()"
}

/// 共享站点脚本模板：只剩 grok / muse / deepseek / qwen /
/// kimi 五家共用。GPT / 豆包 / Gemini / Claude 四腿已各自
/// 独立引擎（GptSeatScripts / DoubaoSeatScripts /
/// GeminiSeatScripts / ClaudeSeatScripts），本对象的
/// scriptSet 对四家只作兼容分发，不再持有四家 spec；
/// 改四家判定去各自引擎，改这里只影响共享五家。
/// Insert succeeds only when the WHOLE normalized
/// composer text equals the question AND editor state agrees
/// (send enabled; Gemini Quill not blank / Quill text matching).
/// Compatibility dispatch only: the four independent legs are
/// served by their own engines; every other provider goes to
/// the shared template below. No judgement code lives here.
public enum SiteSeatScripts {
    public static func scriptSet(
        providerId: String,
        netProbeOverride: Bool? = nil
    ) -> WebSeatScriptSet {
        switch providerId {
        case "gpt":
            return GptSeatScripts.scriptSet(
                netProbeOverride: netProbeOverride)
        case "doubao":
            return DoubaoSeatScripts.scriptSet(
                netProbeOverride: netProbeOverride)
        case "gemini":
            return GeminiSeatScripts.scriptSet(
                netProbeOverride: netProbeOverride)
        case "claude":
            return ClaudeSeatScripts.scriptSet(
                netProbeOverride: netProbeOverride)
        default:
            return SharedSiteSeatScripts.scriptSet(
                providerId: providerId)
        }
    }
}

private enum SharedSiteSeatScripts {
    // Shared template for grok/muse/deepseek/qwen/kimi only.
    // The four independent legs own their judgement code in
    // their own files; no provider-specific field, branch or
    // helper for them lives here (source-asserted in tests).
    private struct Spec {
        let composer: [String]
        let send: [String]
        let stop: [String]
        let replies: String
        var users: String = ""
        var rows: String = ""
        var countReliable: Bool = false
    }

    private static func spec(_ providerId: String) -> Spec? {
        if providerId == "grok" {
            return Spec(
                composer: [".ProseMirror[contenteditable=\"true\"]", "div.ProseMirror", "textarea[aria-label=\"Ask Grok anything\"]", "textarea[placeholder*=\"Ask\" i]"],
                send: ["button[aria-label=\"Submit\"]", "button[aria-label*=\"Submit\" i]", "button[aria-label=\"Send\"]", "button[type=\"submit\"]"],
                stop: ["button[aria-label*=\"Stop\" i]"],
                replies: ".message-bubble .markdown, [class*=\"response\" i] .markdown, [data-testid*=\"message\" i] .markdown")
        }
        if providerId == "muse" {
            return Spec(
                composer: ["textarea[aria-label*=\"message\" i]", "div[contenteditable=\"true\"][aria-label*=\"message\" i]", "form textarea", "form div[contenteditable=\"true\"]"],
                send: ["button[aria-label*=\"Send\" i]", "button[data-testid*=\"send\" i]", "button[type=\"submit\"]"],
                stop: ["button[aria-label*=\"Stop\" i]"],
                replies: "[data-message-author-role=\"assistant\"] .markdown, [data-message-author-role=\"assistant\"], [class*=\"assistant\" i] .markdown, [class*=\"markdown\" i]",
                users: "[data-message-author-role=\"user\"]",
                rows: "[data-message-author-role=\"assistant\"]",
                countReliable: true)
        }
        if providerId == "deepseek" {
            return Spec(
                composer: ["#chat-input", "textarea[placeholder*=\"DeepSeek\" i]", "textarea[placeholder*=\"发送消息\"]", "textarea[placeholder*=\"给 DeepSeek\"]"],
                send: ["div[role=\"button\"][aria-label*=\"发送\"]", "div[role=\"button\"][aria-label*=\"Send\" i]", "button[aria-label*=\"发送\"]", "button[aria-label*=\"Send\" i]"],
                stop: ["[role=\"button\"][aria-label*=\"停止\"]", "button[aria-label*=\"停止\"]"],
                replies: ".ds-markdown.ds-markdown--block, .ds-markdown")
        }
        if providerId == "qwen" {
            return Spec(
                composer: ["textarea[placeholder*=\"千问\"]", "textarea[placeholder*=\"提问\"]", "div[contenteditable=\"true\"][aria-label*=\"千问\"]", "form textarea"],
                send: ["button[aria-label*=\"发送\"]", "button[data-testid*=\"send\" i]", "form button[type=\"submit\"]"],
                stop: ["button[aria-label*=\"停止\"]"],
                replies: "[data-role=\"assistant\"] [class*=\"markdown\" i], [class*=\"answer\" i] [class*=\"markdown\" i], .markdown-body")
        }
        if providerId == "kimi" {
            return Spec(
                composer: [".chat-input-editor[contenteditable=\"true\"]", "div[contenteditable=\"true\"][aria-label*=\"Kimi\" i]", "textarea[placeholder*=\"Kimi\" i]", "form div[contenteditable=\"true\"]"],
                send: ["button[aria-label*=\"发送\"]", ".send-button", "button[data-testid*=\"send\" i]"],
                stop: ["button[aria-label*=\"停止\"]"],
                replies: ".segment-content-box .markdown, [class*=\"segment-assistant\" i] .markdown, [class*=\"assistant\" i] .markdown")
        }
        // Unknown provider: never silently run another site's
        // selectors.
        return nil
    }

    private static func jsList(_ values: [String]) -> String {
        "[" + values.map {
            "\"" + $0.replacingOccurrences(of: "\\", with: "\\\\")
                .replacingOccurrences(of: "\"", with: "\\\"") + "\""
        }.joined(separator: ",") + "]"
    }

    static func scriptSet(
        providerId: String
    ) -> WebSeatScriptSet {
        guard let spec = spec(providerId) else {
            return WebSeatScriptLibrary.genericSet()
        }
        let sendBtnLine =
            "const wcSendBtn = () => wcPick(\(jsList(spec.send)));"
        let stopStrongLine = "const wcStopStrong = wcStop;"
        let pre = """
        const wcVis = e => { if (!e || e.disabled || e.readOnly) return false; var n = e; while (n) { if ((n.hasAttribute && (n.hasAttribute('hidden') || n.hasAttribute('inert'))) || (n.getAttribute && n.getAttribute('aria-hidden') === 'true') || (n.style && (n.style.display === 'none' || n.style.visibility === 'hidden' || n.style.visibility === 'collapse')) || (typeof window !== 'undefined' && window.getComputedStyle && (function () { try { var cs = window.getComputedStyle(n); return !!cs && (cs.display === 'none' || cs.visibility === 'hidden' || cs.visibility === 'collapse'); } catch (err) { return false; } })())) return false; n = n.parentElement; } return true; }; \
        const wcPick = sels => { for (let i = 0; i < sels.length; i++) { const els = document.querySelectorAll(sels[i]); for (let j = 0; j < els.length; j++) { if (wcVis(els[j])) return els[j]; } } return null; }; \
        const wcComposer = () => wcPick(\(jsList(spec.composer))); \
        const wcAnyComposer = () => { const sels = \(jsList(spec.composer)); for (let i = 0; i < sels.length; i++) { const el = document.querySelector(sels[i]); if (el && !el.disabled && !el.readOnly && wcVis(el)) return el; } return null; }; \
        \(sendBtnLine) \
        const wcNorm = s => (s || '').replace(/\\r\\n?/g, '\\n').split('\\n').map(x => x.trim()).filter(x => x.length).join('\\n'); \
        const wcText = ce => wcNorm(ce.value !== undefined && ce.tagName !== 'DIV' ? ce.value : (ce.textContent || ce.innerText || '')); \
        const wcUsersSel = \(jsList([spec.users]))[0]; \
        const wcRowsSel = \(jsList([spec.rows]))[0]; \
        const wcRowTextSel = \(jsList([".markdown, .prose"]))[0]; \
        const wcVisibleText = row => { const parts = []; const walk = (node, skip) => { var kids = node.childNodes || []; for (var i = 0; i < kids.length; i++) { var c = kids[i]; if (c.nodeType === 3) { var t = (c.nodeValue || '').trim(); if (!skip && t) parts.push(t); continue; } if (c.nodeType !== 1) continue; var tag = (c.tagName || '').toLowerCase(); var cls = (typeof c.className === 'string') ? c.className : ''; var dt = c.getAttribute ? (c.getAttribute('data-testid') || '') : ''; var s2 = skip || tag === 'button' || tag === 'model-thoughts' || tag === 'script' || tag === 'style' || (c.getAttribute && (c.getAttribute('role') === 'button' || c.getAttribute('role') === 'toolbar' || c.getAttribute('aria-hidden') === 'true')) || (c.hasAttribute && c.hasAttribute('hidden')) || cls.indexOf('sr-only') >= 0 || cls.indexOf('visually-hidden') >= 0 || cls.indexOf('thinking') >= 0 || cls.indexOf('thought') >= 0 || cls.indexOf('tool-use') >= 0 || cls.indexOf('tool_use') >= 0 || dt.indexOf('thinking') >= 0 || dt.indexOf('thought') >= 0 || dt.indexOf('tool') >= 0 || (c.style && (c.style.display === 'none' || c.style.visibility === 'hidden' || c.style.visibility === 'collapse')) || (typeof window !== 'undefined' && window.getComputedStyle && (function () { try { var cs = window.getComputedStyle(c); return !!cs && (cs.display === 'none' || cs.visibility === 'hidden' || cs.visibility === 'collapse'); } catch (err) { return false; } })()); walk(c, s2); } }; walk(row, false); return parts.join('\\n').trim(); }; \
        const wcRowText = row => { const md = wcRowTextSel ? row.querySelector(wcRowTextSel) : null; const mt = md ? (md.textContent || md.innerText || '').trim() : ''; if (mt) return mt; return wcVisibleText(row); }; \
        const wcDiag = () => { const q = sel => { if (!sel) return 0; try { return document.querySelectorAll(sel).length; } catch (e) { return -1; } }; const btn = wcSendBtn(); return {composer: q(\(jsList(spec.composer)).join(',')), send: q(\(jsList(spec.send)).join(',')), send_disabled: !btn || !!btn.disabled || btn.getAttribute('aria-disabled') === 'true', stop: q(\(jsList(spec.stop)).join(',')), users: q(wcUsersSel), rows: q(wcRowsSel), replies: q(wcRepliesSel), rowText: q(wcRowTextSel), strict: false, fallback: false, visibleLen: (() => { try { const r = wcRowsSel ? document.querySelector(wcRowsSel) : null; return r ? wcVisibleText(r).length : -1; } catch (e) { return -2; } })(), kids: (() => { try { const r = wcRowsSel ? document.querySelector(wcRowsSel) : null; return r && r.childNodes ? r.childNodes.length : -1; } catch (e) { return -2; } })(), rowTextLen: (() => { try { const r = wcRowsSel ? document.querySelector(wcRowsSel) : null; return r ? ((r.innerText || r.textContent || "").length) : -1; } catch (e) { return -2; } })(), role: (() => { try { const r = wcRowsSel ? document.querySelector(wcRowsSel) : null; return r ? wcRole(r) : ""; } catch (e) { return "err"; } })()}; }; \
        const wcRepliesSel = \(jsList([spec.replies]))[0]; \
        const wcUserMark = (wcRowsSel ? '[data-message-author-' + 'role="user"], ' : '') + '[data-turn="user"], [data-role="user"], [data-testid="user' + '-message"], [class*="user' + '-message" i]'; \
        const wcAsstMark = (wcRowsSel ? '[data-message-author-' + 'role="assistant"], ' : '') + '[data-turn="assistant"], [data-role="assistant"], [data-testid="assistant' + '-message"]'; \
        const wcRole = el => { try { let n = el; while (n && n !== document.body) { if (n.matches && n.matches(wcUserMark)) return 'user'; if (wcUsersSel && n.matches && n.matches(wcUsersSel)) return 'user'; if (n.matches && n.matches(wcAsstMark)) return 'assistant'; if (wcRowsSel && n.matches && n.matches(wcRowsSel)) return 'assistant'; n = n.parentElement; } const turn = el.closest ? el.closest('[data-testid^="conversation-turn"], [data-turn]') : null; if (turn) { if (turn.querySelector(wcUserMark)) return 'user'; if (wcUsersSel && turn.querySelector(wcUsersSel)) return 'user'; if (turn.querySelector(wcAsstMark)) return 'assistant'; const sr = turn.querySelector('.sr-only, .visually-hidden'); if (sr && /(Grok|assistant|\\bAI\\b|助手|模型).{0,24}(说|said|says|antwortet|répond|dice|diz|言|답)/i.test(sr.textContent || '')) return 'assistant'; } } catch (e) {} return ''; }; \
        const wcSrAsst = /(Grok|assistant|\\bAI\\b|助手|模型).{0,24}(说|said|says|antwortet|répond|dice|diz|言|답)/i; const wcSrUser = /^\\s*(You|你|您|あなた|Du|Vous|Tú|Tu)[^\\n]{0,12}(said|说|says|sagte|dit|dijiste|disse|言|말)/i; const wcSrAnchors = () => Array.from(document.querySelectorAll('.sr-only, .visually-hidden')).map(el => { const t = (el.textContent || '').trim(); if (!t || t.length > 60) return null; const r = wcSrAsst.test(t) ? 'assistant' : wcSrUser.test(t) ? 'user' : ''; return r ? {el: el, role: r, text: ''} : null; }).filter(Boolean); const wcSrSegments = () => { const anchors = wcSrAnchors(); if (!anchors.length) return []; const mainEl = document.querySelector('main'); const root = (mainEl && anchors.every(x => mainEl.contains(x.el))) ? mainEl : document.body; const w = document.createTreeWalker(root, NodeFilter.SHOW_TEXT); let cur = null, n; while (n = w.nextNode()) { let p = n.parentElement; if (!p) continue; let a = anchors.find(x => x.el === p || x.el.contains(p)); if (a) { cur = a; continue; } if (!cur) continue; if (p.closest('form, nav, aside, header, footer, button, [role="button"], [role="toolbar"], [contenteditable], textarea, script, style, [hidden], [aria-hidden="true"], .sr-only, .visually-hidden')) continue; if ((p.style && (p.style.display === 'none' || p.style.visibility === 'hidden' || p.style.visibility === 'collapse')) || (typeof window !== 'undefined' && window.getComputedStyle && (function () { try { var cs = window.getComputedStyle(p); return !!cs && (cs.display === 'none' || cs.visibility === 'hidden' || cs.visibility === 'collapse'); } catch (err) { return false; } })())) continue; let t = (n.nodeValue || '').trim(); if (/^(AI).*(犯错|出错|make mistakes|can make mistakes)/i.test(t)) continue; if (t) cur.text += (cur.text ? '\\n' : '') + t; } return anchors; }; let wcLevel = 'none'; const wcAnchors = () => { const q = sel => { try { return document.querySelectorAll(sel).length; } catch (e) { return -1; } }; const segs = wcSrSegments(); return {turns: q('[data-testid^="conversation-turn"]'), dataTurn: q('[data-turn]'), mainMd: q('main .markdown'), srOnly: q('.sr-only, .visually-hidden'), srAsst: segs.filter(x => x.role === 'assistant').length, srUser: segs.filter(x => x.role === 'user').length, segLens: segs.map(x => x.text.length)}; }; const wcCands = () => { wcLevel = 'none'; const out = []; const seen = new Set(); const push = t => { t = (t || '').trim(); if (t && !seen.has(t)) { seen.add(t); out.push(t); } }; const grab = (sel, needAsst) => { try { document.querySelectorAll(sel).forEach(el => { const r = wcRole(el); if (r === 'user') return; if (needAsst && r !== 'assistant') return; push(wcRowText(el)); }); } catch (e) {} }; if (wcRowsSel) { grab(wcRowsSel, true); if (out.length) { wcLevel = 'rows'; return out; } } grab(wcRepliesSel, !!wcRowsSel); if (out.length) { wcLevel = 'replies'; return out; } /* turn/main/sr levels stay reachable for no-rows providers, each still needs positive assistant evidence, zero candidates stays none. */ const turnSels = ['[data-turn="assistant"]', '[data-testid^="conversation-turn"]']; for (let ti = 0; ti < turnSels.length; ti++) { const sel = turnSels[ti]; try { document.querySelectorAll(sel).forEach(turn => { if (wcRole(turn) !== 'assistant') return; if (sel.indexOf('conversation-turn') >= 0 && !turn.querySelector('.markdown')) return; push(wcRowText(turn)); }); } catch (e) {} if (out.length) { wcLevel = 'turn'; return out; } } grab('main .markdown.prose, main .markdown', true); if (out.length) { wcLevel = 'main'; return out; } wcSrSegments().filter(x => x.role === 'assistant').forEach(x => push(x.text)); if (out.length) wcLevel = 'sr'; return out; }; \
        const wcUsers = () => { const n = wcUsersSel ? document.querySelectorAll(wcUsersSel).length : 0; if (n > 0) return n; const turns = new Set(); document.querySelectorAll('[data-turn="user"], [data-testid^="conversation-turn"]').forEach(t => { if (wcRole(t) === 'user') turns.add(t); }); if (turns.size > 0) return turns.size; return wcSrAnchors().filter(x => x.role === 'user').length; }; \
        const wcRows = () => { const n = wcRowsSel ? document.querySelectorAll(wcRowsSel).length : 0; if (n > 0) return n; const sr = wcSrAnchors().filter(x => x.role === 'assistant').length; return sr > 0 ? sr : wcCands().length; }; \
        const wcShown = e => { if (!e) return false; var n = e; while (n) { if ((n.hasAttribute && (n.hasAttribute('hidden') || n.hasAttribute('inert'))) || (n.getAttribute && n.getAttribute('aria-hidden') === 'true') || (n.style && (n.style.display === 'none' || n.style.visibility === 'hidden' || n.style.visibility === 'collapse')) || (typeof window !== 'undefined' && window.getComputedStyle && (function () { try { var cs = window.getComputedStyle(n); return !!cs && (cs.display === 'none' || cs.visibility === 'hidden' || cs.visibility === 'collapse'); } catch (err) { return false; } })())) return false; n = n.parentElement; } return true; }; \
        const wcStopBtn = () => \(jsList(spec.stop)).some(sel => Array.from(document.querySelectorAll(sel)).some(wcShown)); \
        const wcStop = () => wcStopBtn(); \
        \(stopStrongLine)
        """
        let editorStateJs =
            "const editorOk = true;"
        let confirmCe = "wcComposer()"
        let confirmEmptyJs = "!!ce && wcText(ce).length === 0"
        let confirmScript =
            "(() => { \(pre) const ce = \(confirmCe); return JSON.stringify(Object.assign({path: location.pathname, blocks: wcCands().length, users: wcUsers(), composerEmpty: \(confirmEmptyJs), composerPresent: !!ce, diag: wcDiag()})); })()"
        let sendScript =
            "(() => { \(pre) const b = wcSendBtn(); if (b && !b.disabled && b.getAttribute('aria-disabled') !== 'true') { b.click(); return 'clicked'; } return 'no-send-btn'; })()"
        let sendEnterScript =
            "(() => { \(pre) const ce = wcComposer(); if (!ce) return 'no-composer'; ce.focus(); ce.dispatchEvent(new KeyboardEvent('keydown', {key: 'Enter', code: 'Enter', keyCode: 13, bubbles: true})); return 'enter'; })()"
        return WebSeatScriptSet(
            probe: "(() => { \(pre) const ce = wcAnyComposer(); const sendPresent = \(jsList(spec.send)).some(sel => !!document.querySelector(sel)); return JSON.stringify({href: location.href, path: location.pathname, composer: !!ce, visComposer: wcVis(ce), sendPresent: sendPresent, msgs: wcCands().length, msgsKnown: \(spec.countReliable), tok: window.__wcNavTok || '', iw: window.innerWidth, ih: window.innerHeight}); })()",
            focusProbe: "(() => { \(pre) const ce = wcComposer(); if (!ce) return JSON.stringify({ok: false, err: 'no-composer'}); ce.focus(); return JSON.stringify({ok: document.activeElement === ce || ce.contains(document.activeElement)}); })()",
            insertTemplate: """
            (() => { \(pre) const ce = wcComposer(); \
            if (!ce) return JSON.stringify({ok: false, err: 'no-composer'}); \
            const q = __WC_QUESTION_JSON__; ce.focus(); \
            const wcFoldWs = t => wcNorm(t).replace(/\\s+/g, ''); \
            const exact = () => wcFoldWs(wcText(ce)) === wcFoldWs(q); \
            const selectAll = () => { const sel = window.getSelection(); const range = document.createRange(); range.selectNodeContents(ce); sel.removeAllRanges(); sel.addRange(range); }; \
            if (exact()) { } else if (ce.tagName === 'TEXTAREA' || ce.tagName === 'INPUT') { \
            const setter = Object.getOwnPropertyDescriptor(Object.getPrototypeOf(ce), 'value').set; \
            setter.call(ce, q); ce.dispatchEvent(new InputEvent('input', {inputType: 'insertText', data: q, bubbles: true})); \
            } else { selectAll(); \
            try { document.execCommand('insertText', false, q); } catch (e) {} \
            if (!exact()) { try { const dt = new DataTransfer(); dt.setData('text/plain', q); selectAll(); ce.dispatchEvent(new ClipboardEvent('paste', {clipboardData: dt, bubbles: true, cancelable: true})); } catch (e) {} } \
            if (!exact()) { try { selectAll(); ce.dispatchEvent(new InputEvent('beforeinput', {inputType: 'insertText', data: q, bubbles: true, cancelable: true})); } catch (e) {} } \
            if (!exact()) { ce.innerHTML = q.split('\\n').map(line => '<p>' + line.replace(/&/g, '&amp;').replace(/</g, '&lt;').replace(/>/g, '&gt;') + '</p>').join(''); ce.dispatchEvent(new InputEvent('input', {inputType: 'insertText', data: q, bubbles: true})); } } \
            \(editorStateJs) \
            const btn = wcSendBtn(); \
            const sendReady = !!btn && !btn.disabled && btn.getAttribute('aria-disabled') !== 'true'; \
            const ok = exact() && editorOk; \
            return JSON.stringify({ok: ok, exact: exact(), editorOk: editorOk, sendReady: sendReady, typed: q.length, composer_len: wcText(ce).length, send_disabled: !sendReady, quill_reachable: false, quill_len: -1, actual: wcText(ce).length, diag: wcDiag()}); })()
            """,
            send: sendScript,
            sendEnter: sendEnterScript,
            confirm: confirmScript,
            extract: "(() => { \(pre) const wcCs = wcCands(); return JSON.stringify({stop: wcStop(), stopStrong: wcStopStrong(), stopBtn: wcStopBtn(), generatingSr: false, emptyPolls: 20, stallPolls: 2147483647, candidates: wcCs, rows: wcRows(), users: wcUsers(), level: wcLevel, anchors: wcAnchors(), diag: wcDiag(), path: location.pathname, href: location.href}); })()",
            health: "(() => { try { \(pre) return JSON.stringify({href: location.href, title: document.title, vis: document.visibilityState, focus: document.hasFocus(), iw: window.innerWidth, ih: window.innerHeight, eds: wcComposer() ? 1 : 0, body: (document.body ? document.body.textContent : '').slice(0, 200)}); } catch (e) { return JSON.stringify({err: '' + e}); } })()")
    }
}

// MARK: - Generic reply picking (pure; unit-tested)

public enum GenericReplyPicker {
    /// The reply is the LAST candidate that is new relative to
    /// the pre-send snapshot (occurrence counts, so repeated
    /// blocks work). Scanning from the end, the first new block
    /// that is the question itself means "no reply yet" — the
    /// user's own message always precedes its reply in document
    /// order.
    public static func pickReply(
        before: [String], after: [String], question: String,
        beforeRows: Int = 0, afterRows: Int = 0
    ) -> String? {
        let own = question.trimmingCharacters(in: .whitespacesAndNewlines)
        // A new assistant row appeared: its last candidate is
        // the reply even when its text repeats an earlier short
        // answer verbatim — candidate lists dedupe identical
        // text, so occurrence counting alone can never see it.
        if afterRows > beforeRows {
            for candidate in after.reversed() {
                let trimmed = candidate.trimmingCharacters(
                    in: .whitespacesAndNewlines)
                if trimmed.isEmpty { continue }
                return trimmed == own ? nil : candidate
            }
            return nil
        }
        var beforeCounts: [String: Int] = [:]
        for c in before { beforeCounts[c, default: 0] += 1 }
        for i in stride(from: after.count - 1, through: 0, by: -1) {
            let candidate = after[i]
            if candidate.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty { continue }
            // Occurrences of candidate in after[0...i]:
            let total = after.prefix(i + 1).filter { $0 == candidate }.count
            if total > (beforeCounts[candidate] ?? 0) {
                return candidate == own ? nil : candidate
            }
        }
        return nil
    }

    /// Generation is complete when a stop control is absent and
    /// the picked reply is identical across two polls.
    public static func isSettled(previous: String?, current: String, stopVisible: Bool) -> Bool {
        !stopVisible && !current.isEmpty && previous == current
    }
}

/// Pure ask confirm/extract policy for the site-candidate flow
/// (mirror of Android WebSeatAskPolicy). Confirm: any one of
/// user rows grew / path moved to the new conversation /
/// composer cleared / candidate blocks grew proves the question
/// left. Extract: only a settled pick may be returned; a long
/// empty streak with no visible stop means the page structure
/// changed under the driver (explicit failure, never a silent
/// wait), and running out of polls is timeout-unknown — a
/// half-finished reply is never posted as the answer. The
/// caller counts stable (same non-empty pick, no stop, across
/// consecutive polls) and emptyStreak (nil pick, no stop).
public enum WebSeatAskPolicy {
    public static func confirmOk(
        beforeBlocks: Int, beforeUsers: Int,
        blocks: Int, users: Int,
        composerEmpty: Bool, pathChanged: Bool
    ) -> Bool {
        users > beforeUsers || pathChanged || composerEmpty
            || blocks > beforeBlocks
    }

    /// Gemini-only CONFIRM retry gate (mirror Android).
    /// 354 B5: draft present / users flat / not generating
    /// does NOT prove unsent; retry additionally requires
    /// reliableUnsentEvidence (production never sets it,
    /// default false = fail-closed, as GeminiConfirmPolicy).
    public static func geminiConfirmRetry(
        providerId: String, confirmed: Bool,
        composerPresent: Bool, composerEmpty: Bool,
        attempt: Int,
        // 352 pre-retry re-check evidence (defaults keep
        // legacy callers on the old gate).
        users: Int = 0, beforeUsers: Int = 0,
        userMatch: Bool = false, generating: Bool = false,
        reliableUnsentEvidence: Bool = false
    ) -> Bool {
        reliableUnsentEvidence
            && providerId == "gemini" && !confirmed
            && composerPresent && !composerEmpty && attempt < 2
            && users <= beforeUsers && !userMatch && !generating
    }

    /// 354 B3 mirror Android: existing-session asks start
    /// rows = beforeRows > 0; gate is rows <= beforeRows,
    /// not rows == 0, or DM reuse never accumulates.
    public static func noProgressPolls(
        pickEmpty: Bool, rows: Int, beforeRows: Int,
        signature: String, lastSignature: String,
        current: Int
    ) -> Int {
        pickEmpty && rows <= beforeRows
            && !signature.isEmpty && signature == lastSignature
            ? current + 1 : 0
    }

    /// 354r mirror Android: watchdog opt-in only.
    public static let stallDisabled = Int.max

    /// 354r no-progress signature: progress quantities
    /// only; vis is a diagnostic, never in
    /// the signature (GPT/Claude B1).
    public static func progressSignature(
        rows: Int, users: Int, anchors: String,
        candidateLengths: [Int],
        convBytes: Int, convHeaders: Int
    ) -> String {
        "\(rows)|\(users)|\(signatureAnchors(anchors))|"
            + "\(candidateLengths)|\(convBytes)|\(convHeaders)"
    }

    /// 354r2: anchors minus srOnly for the signature
    /// (unrelated sr-only UI must not reset watchdog);
    /// full anchors stay in diag. Mirror Android.
    public static func signatureAnchors(
        _ anchors: String
    ) -> String {
        guard !anchors.isEmpty,
              let data = anchors.data(using: .utf8),
              let obj = try? JSONSerialization.jsonObject(
                with: data),
              var dict = obj as? [String: Any]
        else { return anchors }
        dict.removeValue(forKey: "srOnly")
        return sortedJson(dict)
    }

    /// Sorted-key JSON: stable diagnostics, mirror
    /// Android WebSeatAskPolicy.sortedJson.
    public static func sortedJson(_ value: Any?) -> String {
        guard let value,
              JSONSerialization.isValidJSONObject(value),
              let data = try? JSONSerialization.data(
                withJSONObject: value,
                options: [.sortedKeys]),
              let text = String(data: data, encoding: .utf8)
        else { return "" }
        return text
    }

    /// 354r2 soft-refresh gate (mirror Android): one
    /// refresh of the first recognised same-conversation
    /// URL; changed/invalid URL, second stall or failed
    /// refresh navigation is terminal-unknown. Never
    /// authorises a re-send.
    public struct StallRefreshGate {
        public enum Action {
            case refreshOnce, terminalUnknown
        }
        public private(set) var refreshed = false
        private var conversationHref = ""
        private var navigationFailed = false
        public init() {}
        public mutating func observe(
            providerId: String, href: String
        ) {
            if conversationHref.isEmpty,
               stallRefreshAllowed(
                providerId: providerId, href: href) {
                conversationHref = href
            }
        }
        public mutating func onStalled(
            providerId: String, href: String
        ) -> Action {
            observe(providerId: providerId, href: href)
            if refreshed || navigationFailed
                || href != conversationHref
                || !stallRefreshAllowed(
                    providerId: providerId, href: href) {
                return .terminalUnknown
            }
            refreshed = true
            return .refreshOnce
        }
        public mutating func markNavigationFailed() {
            navigationFailed = true
        }
    }

    /// 354r3 GPT B2: soft-refresh navigation verdict.
    /// Succeeded only when the planted nav token is gone
    /// (new document), href is still the same
    /// conversation and loading finished. Timeout with
    /// the token still present = old document alive =
    /// failed; a settled wrong href is failed too.
    /// Failed/timeout is submitted_unknown, never resend.
    public enum StallRefreshNavigation: Equatable {
        case pending, succeeded, failed
    }
    public static func stallRefreshNavigation(
        tokenPresent: Bool, hrefMatches: Bool,
        loading: Bool, poll: Int, maxPolls: Int
    ) -> StallRefreshNavigation {
        if !tokenPresent && hrefMatches && !loading {
            return .succeeded
        }
        if poll >= maxPolls { return .failed }
        if !tokenPresent && !hrefMatches && !loading
            && poll >= 3 {
            return .failed
        }
        return .pending
    }

    /// 354r soft-refresh identity (mirror Android): only
    /// a recognised same-conversation URL may refresh
    /// once, never re-send; else identity-unknown.
    public static func stallRefreshAllowed(
        providerId: String, href: String
    ) -> Bool {
        guard let url = URL(string: href),
              url.scheme == "https", url.user == nil,
              let host = url.host else { return false }
        let path = url.path
        func matches(_ pattern: String) -> Bool {
            path.range(of: pattern,
                       options: .regularExpression) != nil
        }
        switch providerId {
        case "gpt":
            return (host == "chatgpt.com"
                || host == "chat.openai.com")
                && matches("^/c/[^/]+/?$")
        case "gemini":
            return host == "gemini.google.com"
                && matches("^/app/[^/]+/?$")
        default:
            return false
        }
    }

    public enum ExtractDecision: Equatable, Sendable {
        case wait, settled, structureChanged, stalledNoAssistant, timeoutUnknown
    }

    public static func decide(
        pickEmpty: Bool, stop: Bool, stableCount: Int,
        emptyStreak: Int, poll: Int, maxPolls: Int,
        // Provider opt-in only (GPT slow generation, 344).
        structureEmptyPolls: Int = 20,
        stopStrong: Bool? = nil,
        noProgressPolls: Int = 0,
        stallPolls: Int = Int.max
    ) -> ExtractDecision {
        if !pickEmpty && !stop && stableCount >= 2 { return .settled }
        if pickEmpty && noProgressPolls >= max(1, stallPolls) {
            return .stalledNoAssistant
        }
        if pickEmpty && !(stopStrong ?? stop)
            && emptyStreak >= max(1, structureEmptyPolls) {
            return .structureChanged
        }
        if poll >= maxPolls { return .timeoutUnknown }
        return .wait
    }

    /// 329 structured EXTRACT diagnostic (GPT report, mirror
    /// of Android extractDiag): counts/lengths/flags only,
    /// never reply text or drafts.
    public static func extractDiag(
        poll: Int, rows: Int, candidates: Int,
        lastCandidateLength: Int, picked: Bool,
        stopVisible: Bool, stable: Int, href: String,
        decision: ExtractDecision, level: String = "", anchors: String = ""
    ) -> String {
        let name: String
        switch decision {
        case .wait: name = "WAIT"
        case .settled: name = "SETTLED"
        case .structureChanged: name = "STRUCTURE_CHANGED"
        case .stalledNoAssistant: name = "STALLED_NO_ASSISTANT"
        case .timeoutUnknown: name = "TIMEOUT_UNKNOWN"
        }
        return "extractDiag poll=\(poll) rows=\(rows) "
            + "candidates=\(candidates) "
            + "lastCandidateLength=\(lastCandidateLength) "
            + "picked=\(picked) stopVisible=\(stopVisible) "
            + "stable=\(stable) level=\(level) anchors=\(anchors) href=\(href) "
            + "extractDecision=\(name)"
    }
}

// MARK: - Driver script sets & refreshable packages

/// One driver's page scripts as DATA. Sessions run a script
/// set, never hard-coded strings, so a fetched package can
/// override individual scripts without an App release.
public struct WebSeatScriptSet: Codable, Equatable, Sendable {
    public var probe: String
    public var focusProbe: String
    public var insertTemplate: String
    public var send: String
    public var sendEnter: String
    public var confirm: String
    public var extract: String
    public var health: String

    public func insert(question: String) -> String {
        insertTemplate.replacingOccurrences(
            of: "__WC_QUESTION_JSON__", with: Self.jsonStringLiteral(question))
    }

    /// 352: Gemini confirm carries the prompt placeholder
    /// for the user-node match; other seats unchanged.
    /// Placeholder guard: substitute the count first and
    /// the question last, so placeholder literals inside
    /// the question text itself are never rewritten by a
    /// later pass. A template without placeholders (other
    /// seats, package overrides) passes through unchanged
    /// and simply yields no userMatch evidence.
    public func confirmFor(
        question: String, beforeUsers: Int = 0
    ) -> String {
        confirm.replacingOccurrences(
            of: "__WC_BEFORE_USERS__",
            with: String(max(0, beforeUsers)))
            .replacingOccurrences(
                of: "__WC_QUESTION_JSON__",
                with: Self.jsonStringLiteral(question))
    }

    public static func jsonStringLiteral(_ value: String) -> String {
        let data = try! JSONSerialization.data(withJSONObject: [value], options: [])
        let text = String(data: data, encoding: .utf8) ?? "[\"\"]"
        return String(text.dropFirst().dropLast())
    }
}

/// Field-wise optional overrides for one driver in a package.
public struct WebSeatScriptOverrides: Codable, Equatable, Sendable {
    public var probe: String?
    public var insert: String?
    public var send: String?
    public var sendEnter: String?
    public var confirm: String?
    public var extract: String?
    public var focusProbe: String?
    public var health: String?

    public init(probe: String? = nil, insert: String? = nil, send: String? = nil,
                sendEnter: String? = nil, confirm: String? = nil, extract: String? = nil,
                focusProbe: String? = nil, health: String? = nil) {
        self.probe = probe
        self.insert = insert
        self.send = send
        self.sendEnter = sendEnter
        self.confirm = confirm
        self.extract = extract
        self.focusProbe = focusProbe
        self.health = health
    }

    public func applied(to base: WebSeatScriptSet) -> WebSeatScriptSet {
        var out = base
        if let probe { out.probe = probe }
        if let insert { out.insertTemplate = insert }
        if let send { out.send = send }
        if let sendEnter { out.sendEnter = sendEnter }
        if let confirm { out.confirm = confirm }
        if let extract { out.extract = extract }
        if let focusProbe { out.focusProbe = focusProbe }
        if let health { out.health = health }
        return out
    }
}

/// A downloadable driver script package: a version, per-driver
/// script overrides, and a SHA-256 checksum over the canonical
/// payload (see WebSeatScriptPackageVerifier). The checksum is
/// an integrity check against corruption/tampering in transit;
/// it is NOT a publisher signature (v1 boundary, documented in
/// docs/webseat-self-service-add-site.md).
public struct WebSeatScriptPackage: Codable, Equatable, Sendable {
    public var version: Int
    public var checksum: String
    public var drivers: [String: WebSeatScriptOverrides]
}

public enum WebSeatScriptPackageVerifier {
    /// Canonical payload, byte-identical on iOS and Android:
    /// "v=<version>\n", then per driver (sorted by id):
    /// "<driverId>\n" and the eight fields in fixed order as
    /// "<field>=<value>\n" (empty when the override is absent).
    public static func canonicalPayload(version: Int, drivers: [String: WebSeatScriptOverrides]) -> String {
        var out = "v=\(version)\n"
        for driverId in drivers.keys.sorted() {
            let o = drivers[driverId]!
            out += "\(driverId)\n"
            out += "probe=\(o.probe ?? "")\n"
            out += "insert=\(o.insert ?? "")\n"
            out += "send=\(o.send ?? "")\n"
            out += "sendEnter=\(o.sendEnter ?? "")\n"
            out += "confirm=\(o.confirm ?? "")\n"
            out += "extract=\(o.extract ?? "")\n"
            out += "focusProbe=\(o.focusProbe ?? "")\n"
            out += "health=\(o.health ?? "")\n"
        }
        return out
    }

    public static func checksum(version: Int, drivers: [String: WebSeatScriptOverrides]) -> String {
        let digest = SHA256.hash(data: Data(canonicalPayload(version: version, drivers: drivers).utf8))
        return digest.map { String(format: "%02x", $0) }.joined()
    }

    public static func isValid(_ package: WebSeatScriptPackage) -> Bool {
        package.checksum.lowercased() == checksum(version: package.version, drivers: package.drivers)
    }
}

/// The script sets that ship inside the App (package version 1).
public enum WebSeatScriptLibrary {
    public static let builtinVersion = 1

    public static func genericSet() -> WebSeatScriptSet {
        WebSeatScriptSet(
            probe: GenericSeatScripts.probe,
            focusProbe: GenericSeatScripts.focusProbe,
            insertTemplate: GenericSeatScripts.insertTemplate,
            send: GenericSeatScripts.send,
            sendEnter: GenericSeatScripts.sendByEnter,
            confirm: GenericSeatScripts.confirm,
            extract: GenericSeatScripts.extract,
            health: GenericSeatScripts.health)
    }

    public static func builtinSet(driverId: String) -> WebSeatScriptSet {
        switch driverId {
        case WebSeatDriverKind.gpt:
            return GptSeatScripts.scriptSet()
        case WebSeatDriverKind.gemini:
            return GeminiSeatScripts.scriptSet()
        case WebSeatDriverKind.grok:
            return SiteSeatScripts.scriptSet(providerId: "grok")
        case WebSeatDriverKind.muse:
            return SiteSeatScripts.scriptSet(providerId: "muse")
        case WebSeatDriverKind.doubao:
            return DoubaoSeatScripts.scriptSet()
        case WebSeatDriverKind.deepseek:
            return SiteSeatScripts.scriptSet(providerId: "deepseek")
        case WebSeatDriverKind.qwen:
            return SiteSeatScripts.scriptSet(providerId: "qwen")
        case WebSeatDriverKind.kimi:
            return SiteSeatScripts.scriptSet(providerId: "kimi")
        case "claude-web":
            return WebSeatScriptSet(
                probe: ClaudeSeatScripts.probe,
                focusProbe: ClaudeSeatScripts.focusProbe,
                insertTemplate: ClaudeSeatScripts.insertTemplate,
                send: ClaudeSeatScripts.send,
                sendEnter: ClaudeSeatScripts.sendByEnter,
                confirm: ClaudeSeatScripts.confirm,
                extract: ClaudeSeatScripts.extractLast,
                health: ClaudeSeatScripts.health)
        default:
            // Generic and any unknown driver id: generic scripts,
            // never another site's selectors.
            return genericSet()
        }
    }
}

public struct WebSeatProbe: Equatable {
    public var href: String
    public var composer: Bool
    public var messageCount: Int
    public var messagesKnown: Bool = false
    public var path: String = ""
    public var navTok: String = ""
    public var visibleComposer: Bool = false
    public var anyComposer: Bool = false
    /// Send control present (any state; disabled while the
    /// composer is empty is normal). nil = probe does not
    /// report it (generic driver), never judged missing.
    public var sendPresent: Bool? = nil
    public var innerWidth: Int = 0
    public var innerHeight: Int = 0
    /// 352 Claude login evidence (defaults elsewhere).
    public var composerEnabled: Bool = false
    public var loginForm: Bool = false
    public var challenge: Bool = false
    /// 355 Claude-only opt-in; defaults elsewhere.
    public var limitPage: Bool = false
    public var readyState: String = ""
    /// 357 Claude rejection counts (-1 elsewhere).
    public var edsCount: Int = -1
    public var usableCount: Int = -1
    public var rejAriaDisabled: Int = -1
    public var rejInert: Int = -1
    public var rejAriaHidden: Int = -1
    public var rejHidden: Int = -1
    public var rejInlineDisplay: Int = -1
    public var rejInlineVisibility: Int = -1
    public var rejComputedDisplay: Int = -1
    public var rejComputedVisibility: Int = -1
    /// 360 GPT wcCeDom rejection counts (-1 elsewhere).
    public var gptCeTotal: Int = -1
    public var gptCeDom: Int = -1
    public var gptRejDisabled: Int = -1
    public var gptRejReadOnly: Int = -1
    public var gptRejAriaDisabled: Int = -1
    public var gptRejExplicitHidden: Int = -1
    public var gptRejCssHidden: Int = -1

    /// 360 GPT HEALTH suffix: which wcCeDom filter
    /// item rejected the composer on device.
    public var gptRejDetail: String {
        " gpt_ce_total=\(gptCeTotal) gpt_ce_dom=\(gptCeDom)"
            + " gpt_rej_disabled=\(gptRejDisabled)"
            + " gpt_rej_readonly=\(gptRejReadOnly)"
            + " gpt_rej_aria_disabled=\(gptRejAriaDisabled)"
            + " gpt_rej_explicit_hidden=\(gptRejExplicitHidden)"
            + " gpt_rej_css_hidden=\(gptRejCssHidden)"
    }

    /// Compact HEALTH suffix (detail is local-only and
    /// capped at 500 chars; Android counts carry the
    /// full claude_rej_* keys for the same values).
    public var claudeRejDetail: String {
        "c_eds=\(edsCount) c_use=\(usableCount)"
            + " c_r_ad=\(rejAriaDisabled)"
            + " c_r_inert=\(rejInert)"
            + " c_r_ah=\(rejAriaHidden)"
            + " c_r_hid=\(rejHidden)"
            + " c_r_id=\(rejInlineDisplay)"
            + " c_r_iv=\(rejInlineVisibility)"
            + " c_r_cd=\(rejComputedDisplay)"
            + " c_r_cv=\(rejComputedVisibility)"
    }
}

public enum WebSeatError: Error, Equatable {
    case pageNotVerified
    case insertFailed(String)
    case timeoutNoReply
    case notLoggedIn
    /// A phased ask failure: which phase died, why, and the page
    /// health dump at that moment — the same triple Android posts
    /// in its failure notice, so a failure names its cause instead
    /// of the old generic "temporarily unavailable".
    case phaseFailed(phase: String, reason: String, health: String)

    public var message: String {
        switch self {
        case .pageNotVerified: return "页面未就绪（新对话校验未通过）。"
        case .insertFailed(let why): return "输入问题失败（\(why)）。"
        case .timeoutNoReply: return "等待回复超时。"
        case .notLoggedIn: return "尚未登录。"
        case .phaseFailed(let phase, let reason, let health):
            return "[\(phase)] \(reason)｜页面：\(health)"
        }
    }
}

// MARK: - WebView session (one seat, one browser profile)

/// Owns the seat's WKWebView. The view must live in the app's view
/// hierarchy while the seat works (the management UI attaches it,
/// hidden, for background operation and visible for login); the
/// session itself is pure logic over the page.
///
/// The ask flow mirrors the Mac bridge's verified v2.2 discipline:
/// navigate, then VERIFY the page is really the intended
/// conversation before typing (blank message list for a new
/// conversation, href match to continue one — two consecutive
/// probes), and accept the reply only from the NEW assistant row
/// that appears after sending.
/// Seat web view that must never raise the software keyboard
/// while hosted hidden behind the app UI: JS focus() into the
/// page composer otherwise makes the hidden WKWebView first
/// responder, popping the keyboard (with the system chevron +
/// checkmark accessory bar) over the chat. Only the visible
/// login browser may take the keyboard, and it keeps the normal
/// system accessory bar; hidden hosting forbids both.
public final class WebSeatWebView: WKWebView {
    public var keyboardAllowed = false {
        didSet { if !keyboardAllowed { resignFirstResponder() } }
    }
    #if os(iOS)
    public override var canBecomeFirstResponder: Bool { keyboardAllowed }
    public override var inputAccessoryView: UIView? {
        keyboardAllowed ? super.inputAccessoryView : nil
    }
    #endif
}

/// 内容进程终止隔离策略（与 Android onRenderProcessGone
/// 同口径，2026-12-24 闪退单）：WKWebView 内容进程终止
/// 本身不杀 App，reload 即在同一视图/同一数据仓重建内容
/// 进程（登录态与层级挂载不变、其他腿不受影响）。自动
/// reload 设上限防页面一加载就崩的循环：60 秒内最多 3 次，
/// 超限停自动 reload，等下一次显式 loadHome/提问导航
/// 重新武装，绝不无限崩溃循环烧电。
public enum WebContentProcessTerminationPolicy {
    public static let maxAutoReloads = 3
    public static let windowSeconds: TimeInterval = 60

    public static func shouldAutoReload(
        previousReloads: [Date], now: Date
    ) -> Bool {
        previousReloads.filter {
            now.timeIntervalSince($0) < windowSeconds
        }.count < maxAutoReloads
    }
}

/// 渲染内存守卫（与 Android WebSeatRendererMemoryPolicy
/// 同口径）：WKWebView 每视图独立内容进程，闲置超限把本腿
/// 页面卸到 about:blank 释放内容进程内存，数据仓/登录态
/// 不变，下次提问导航重载；正在提问永不回收。
public enum WebSeatRendererMemoryPolicy {
    public static let idleRecycleSeconds: TimeInterval = 5 * 60
    public static func shouldRecycleIdle(
        now: Date, lastUseAt: Date?, asking: Bool
    ) -> Bool {
        guard !asking, let lastUseAt else { return false }
        return now.timeIntervalSince(lastUseAt) >= idleRecycleSeconds
    }
    /// 已提交未知宽限：SEND 已确认但 EXTRACT 未知时页面
    /// 可能仍在生成，宽限内不串行交接回收；宽限外按
    /// 闲置回收。答完（成功提取）无宽限，有等待者交接
    /// 回收、无等待者闲置回收。
    public static let submittedUnknownGraceSeconds:
        TimeInterval = 60
    public static func inSubmittedUnknownGrace(
        now: Date, submittedUnknownAt: Date?
    ) -> Bool {
        guard let submittedUnknownAt else { return false }
        return now.timeIntervalSince(submittedUnknownAt)
            < submittedUnknownGraceSeconds
    }
    /// 硬回收理由：宽限不挡退后台/内存警告/停用删除；
    /// askingNow 守卫在调用方，提问中永不回收。
    public static func isHardRecycleReason(
        _ reason: String
    ) -> Bool {
        ["background", "memory_warning",
         "disabled", "deleted"].contains(reason)
    }
    /// 内容进程终止是否自动 reload：已内存回收卸页或
    /// UI_HIDDEN 的非提问非可见腿不复活（串行峰值保护），
    /// 只计数等真实需求恢复；提问中/可见页照常 reload。
    public static func shouldReloadAfterTermination(
        memoryRecycled: Bool, uiHidden: Bool,
        asking: Bool, browserVisible: Bool
    ) -> Bool {
        if asking || browserVisible { return true }
        return !memoryRecycled && !uiHidden
    }
}

/// WKNavigationDelegate 只接内容进程终止一件事；其余导航
/// 行为保持系统默认（不设 delegate 时的原行为不变）。
/// WebKit 在主线程回调 navigation delegate，故
/// assumeIsolated 同步处理，终止腿立即 reload 不等下一轮。
public final class WebContentProcessTerminationDelegate:
    NSObject, WKNavigationDelegate {
    private let onTerminated: @MainActor (WKWebView) -> Void

    public init(
        onTerminated: @escaping @MainActor (WKWebView) -> Void
    ) {
        self.onTerminated = onTerminated
        super.init()
    }

    public func webViewWebContentProcessDidTerminate(
        _ webView: WKWebView
    ) {
        MainActor.assumeIsolated { onTerminated(webView) }
    }
}

/// Page-side blur run after a confirmed send (both ends): the
/// composer must not keep DOM focus behind the host UI.
public let webSeatBlurScript =
    "(() => { const ae = document.activeElement; if (ae && ae.blur) ae.blur(); return document.activeElement === document.body ? 'blurred' : 'still-focused'; })()"

/// Exactly-once continuation box for the eval timeout race.
private final class EvalOnce: @unchecked Sendable {
    private let lock = NSLock()
    private var done = false
    private let continuation: CheckedContinuation<Any?, Never>
    init(_ continuation: CheckedContinuation<Any?, Never>) {
        self.continuation = continuation
    }
    func resume(_ value: Any?) {
        lock.lock()
        if done { lock.unlock(); return }
        done = true
        lock.unlock()
        continuation.resume(returning: value)
    }
}

/// 网关 WebView 接线（D 返修）：把 GatewayB2Runtime 的
/// loopback 代理应用到网页腿数据仓 proxyConfigurations
/// （allowFailover=false，代理不可用系统也不许改直连）；
/// port 为 nil 时清除配置。旧系统不支持返回 false，
/// 加载门据此 fail-closed。
@MainActor
public enum GatewayB2WebViewWiring {
    @discardableResult
    public static func apply(
        port: UInt16?, credential: GatewayCallerCredential?,
        to store: WKWebsiteDataStore
    ) -> Bool {
        if #available(macOS 14, iOS 17, *) {
            if let port, let credential {
                store.proxyConfigurations = [
                    GatewayProbeConfiguration.proxyConfiguration(
                        port: port, credential: credential)
                ]
            } else {
                store.proxyConfigurations = []
            }
            return true
        }
        return port == nil
    }

    /// 按运行时当前状态应用（WebView 创建前调用）。
    @discardableResult
    public static func applyCurrent(to store: WKWebsiteDataStore) -> Bool {
        let runtime = GatewayB2Runtime.shared
        let snap = runtime.snapshot
        guard snap.enabled, let port = snap.proxyPort,
              let credential = runtime.credential else {
            return apply(port: nil, credential: nil, to: store)
        }
        return apply(port: port, credential: credential, to: store)
    }
}

@MainActor
public final class WebSeatSession {
    /// One ask at a time per seat session (see gate docs).
    private let askGate = DirectDmSerialGate()
    /// 串行激活闸门（引擎共享）：同一时刻只一腿重型
    /// 加载/探测/提问。nil（测试/单席）不串行。
    private let activationGate: DirectDmSerialGate?
    /// 取得闸门后回调（引擎回收其他非提问腿，存活上限 1）。
    private let onActivate: (@MainActor () -> Void)?
    /// 328 ownership: exact failed-ask text; nil = unknown,
    /// never clear (user draft protection). Seeded from the
    /// persisted record field so a residual survives restart
    /// until startup clears it (333).
    private var failedAskDraft: String?
    /// Persist every marker change on the seat record; injected
    /// by the engine in session(for:). Nil in tests/headless.
    public let onFailedAskDraftChanged: (@MainActor (String?) -> Void)?
    /// Diagnostic sink injected by the engine (stage + poll
    /// events, sanitised/persisted/reported there). Nil in
    /// tests/headless: emitting is then a no-op.
    public var onDiagnostic: (@MainActor (WebSeatDiagnosticEvent) -> Void)?
    /// Channel/message this session is currently answering;
    /// set by the engine before ask so stage events correlate.
    public var diagnosticChannelId: String?
    public var diagnosticMessageId: String?

    func diag(phase: String, event: String, status: String,
              outcome: String? = nil,
              poll: Int? = nil, rows: Int? = nil,
              candidates: Int? = nil, stopVisible: Bool? = nil,
              stable: Int? = nil, submitted: Bool? = nil,
              elapsedMs: Int? = nil, detail: String? = nil) {
        guard let onDiagnostic else { return }
        onDiagnostic(WebSeatDiagnosticEvent(
            seatId: seat.diagnosticSeatId, instanceId: seat.seatId,
            providerId: seat.effectiveProviderId,
            driverId: seat.effectiveDriverId,
            channelId: diagnosticChannelId,
            messageId: diagnosticMessageId,
            phase: phase, event: event, status: status,
            outcome: outcome, detail: detail, poll: poll,
            rows: rows, candidates: candidates,
            stopVisible: stopVisible, stable: stable,
            submitted: submitted, elapsedMs: elapsedMs))
    }
    public let seat: WebSeatRecord
    /// 网关启停清/设 proxyConfigurations 后重建（D 返修），故 var。
    public private(set) var webView: WebSeatWebView
    private var gatewayDataStore: WKWebsiteDataStore?
    private var gatewayApplierArmed = false
    /// 本 Session 的网关注册 token：注销/确认都带它，旧
    /// Session 延迟 deinit 不注销新 Session（GPT P2）。
    private let gatewayRegistrationToken = UUID()
    /// 内容进程终止 delegate（WKWebView 弱引用 delegate，
    /// 须由 session 强持有，否则回调永不达）。
    private var terminationDelegate:
        WebContentProcessTerminationDelegate?
    /// 本腿内容进程终止次数（隔离证据/诊断计数）。
    public private(set) var contentProcessTerminationCount = 0
    /// 已执行的自动 reload 次数（超限后不再增长）。
    public private(set) var contentProcessReloadCount = 0
    /// 内存守卫：最近真实使用（提问；创建加载主页为基线，
    /// 与 Android webViewCreatedAtMs=lastUse 同口径，否则
    /// 从未提问的腿永不回收）与提问中标记、回收计数。
    /// 后台 probe/心跳不刷新 lastUseAt。
    public private(set) var lastUseAt: Date?
    public private(set) var askingNow = false
    public private(set) var memoryRecycleCount = 0
    /// 已被内存守卫卸到 about:blank：心跳不重建（beatOnce
    /// 只发平台心跳、不 probe/不导航），真实需求
    /// （healthGate/probeLogin/提问）才恢复原站点。
    public private(set) var memoryRecycled = false
    /// 用户正在看的登录/浏览器页：不被串行驱逐/闲置回收。
    public var browserVisible = false {
        didSet {
            // 可见页豁免期间停用：页面离开视野后
            // 立刻补卸，不留孤儿页。
            if !browserVisible { unloadSealedOffIfNeeded() }
        }
    }
    /// UI_HIDDEN（退后台）：终止回调不复活本腿、退后台
    /// 扫掠即时回收非提问非可见腿（与 Android 同口径）。
    public private(set) var uiHidden = false
    /// 已提交未知时刻（SEND 确认后 EXTRACT 失败/超时）：
    /// 宽限内不交接回收，防掐断仍在生成的回复页。
    public private(set) var submittedUnknownAt: Date?
    /// 停用/删除封死标记：holder 后续恢复/提问不得
    /// 复活孤儿页；重新启用/手动打开时清。
    public private(set) var sealedOff = false
    private var sealedOffReason: String?
    public func clearSealedOff() {
        sealedOff = false
        sealedOffReason = nil
    }
    /// 提问中停用/删除的退出回收（与 Android
    /// withActivation finally sealedOff 分支同口径）：
    /// 提问不中断，提问结束/页面离开视野后自动卸页；
    /// 已卸/可见页由 forceRecyclePage 守卫挡住。
    @discardableResult
    func unloadSealedOffIfNeeded() -> Bool {
        guard sealedOff, !askingNow else { return false }
        return forceRecyclePage(
            reason: sealedOffReason ?? "disabled")
    }
    public func setUiHidden(_ hidden: Bool) {
        uiHidden = hidden
    }
    /// 停用/删除本席：取消本席闸门等待者（ask+激活）并
    /// 卸页。提问中不卸（forceRecyclePage asking 守卫），
    /// 登录态在数据仓保留。
    @discardableResult
    public func disableAndUnload(reason: String) -> Bool {
        sealedOff = true
        sealedOffReason = reason
        askGate.cancelWaiters(owner: seat.seatId)
        activationGate?.cancelWaiters(owner: seat.seatId)
        return forceRecyclePage(reason: reason)
    }
    /// 当前串行闸门 holder（健康门→claim 窗口保护）。
    public private(set) var activationHolder = false
    /// 整轮租约标记：健康门→claim→提问同一租约，
    /// 内层入口凭标记跳过重复取闸，防非重入死锁。
    @TaskLocal public static var activationLeaseSeatId: String?

    /// 闲置回收本腿页面（about:blank 释放内容进程内存）；
    /// 登录态在数据仓不丢，下次真实需求恢复原站点。
    /// 正在提问永不回收。返回是否回收。
    @discardableResult
    public func recycleIdlePage(now: Date = Date()) -> Bool {
        guard !activationHolder, !browserVisible else {
            return false
        }
        guard WebSeatRendererMemoryPolicy.shouldRecycleIdle(
            now: now, lastUseAt: lastUseAt, asking: askingNow)
        else { return false }
        return forceRecyclePage(reason: "idle")
    }

    /// 强制卸页回收（串行激活存活上限/handoff）：非提问
    /// 腿卸到 about:blank 释放内容进程，登录态在数据仓
    /// 不丢，@ 唤醒时恢复原站点。正在提问永不回收。
    @discardableResult
    public func forceRecyclePage(reason: String) -> Bool {
        guard !askingNow, !memoryRecycled,
              !browserVisible else { return false }
        // 已提交未知宽限只挡串行交接/激活驱逐/闲置回收；
        // 退后台、内存警告、停用删除是硬回收不挡。
        if !WebSeatRendererMemoryPolicy
            .isHardRecycleReason(reason),
           WebSeatRendererMemoryPolicy
            .inSubmittedUnknownGrace(
                now: Date(),
                submittedUnknownAt: submittedUnknownAt) {
            return false
        }
        memoryRecycleCount += 1
        memoryRecycled = true
        NSLog("WebSeatEngine: renderer memory recycle "
            + "driverId=\(resolved.driverId) reason=\(reason) "
            + "host=\(resolved.homeURL.host ?? "") "
            + "count=\(memoryRecycleCount)")
        webView.stopLoading()
        webView.load(URLRequest(
            url: URL(string: "about:blank")!))
        lastUseAt = nil
        return true
    }

    /// 串行激活：重型入口统一过共享闸门排队；取得后先
    /// 回收其他非提问腿，延迟加载的空白页此时才加载
    /// 主页；结束时有下一腿排队则先卸本页再放行。
    private func withActivation<T>(
        _ op: String,
        _ body: () async throws -> T
    ) async throws -> T {
        if sealedOff { throw CancellationError() }
        guard let activationGate else {
            defer { unloadSealedOffIfNeeded() }
            return try await body()
        }
        if Self.activationLeaseSeatId == seat.seatId {
            return try await body()
        }
        return try await activationGate.run(owner: seat.seatId) {
            self.activationHolder = true
            defer { self.activationHolder = false }
            self.onActivate?()
            NSLog("WebSeatEngine: webseat activation acquire "
                + "driverId=\(self.resolved.driverId) op=\(op) "
                + "host=\(self.resolved.homeURL.host ?? "") "
                + "waiting=\(activationGate.waitingCount)")
            if !self.memoryRecycled,
               Self.needsInitialLoad(
                   url: self.webView.url?.absoluteString) {
                self.lastUseAt = Date()
                self.webView.load(URLRequest(
                    url: self.resolved.homeURL))
            }
            defer {
                if self.sealedOff {
                    self.unloadSealedOffIfNeeded()
                } else if activationGate.waitingCount > 0 {
                    self.forceRecyclePage(
                        reason: "serial_handoff")
                }
            }
            return try await Self.$activationLeaseSeatId
                .withValue(seat.seatId) {
                    try await body()
                }
        }
    }

    /// 整轮串行租约（健康门→claim→提问 / 单聊整轮）。
    public func withActivationRound<T>(
        _ body: () async throws -> T
    ) async throws -> T {
        try await withActivation("round", body)
    }

    /// 内存回收后真实需求恢复：确为内存回收卸页时加载
    /// 原站点主页（登录态在数据仓），并重置闲置计时防
    /// 恢复后被心跳立刻再回收。以 memoryRecycled 标记
    /// 为准、不看 webView.url——about:blank 导航提交前
    /// url 仍是旧站点，按 url 判定会漏恢复。非回收状态
    /// 绝不导航（不打断用户对话页；loadHome/提问/内容
    /// 进程终止 reload 都会清标记）。返回是否触发恢复
    /// 加载；页面就绪由调用方 probe 轮询判定。
    /// countsAsUse=false 为纯 probe/health 恢复：只导航
    /// 恢复不刷新闲置计时，恢复后仍按原闲置口径回收，
    /// 防周期 probe 让回收腿满驻留闲置期。真实提问
    /// 入口自带 lastUseAt 刷新，不靠恢复续命。
    @discardableResult
    public func restoreAfterMemoryRecycleIfNeeded(
        countsAsUse: Bool = false
    ) -> Bool {
        guard memoryRecycled, !sealedOff else { return false }
        memoryRecycled = false
        if countsAsUse { lastUseAt = Date() }
        NSLog("WebSeatEngine: renderer memory restore "
            + "driverId=\(resolved.driverId) "
            + "count=\(memoryRecycleCount)")
        webView.load(URLRequest(url: resolved.homeURL))
        return true
    }
    private var contentProcessReloads: [Date] = []
    /// The site this session points at (built-in or custom).
    public let resolved: WebSeatResolvedSite
    /// The page scripts this session runs (built-in defaults
    /// plus any installed driver package overrides).
    public let scripts: WebSeatScriptSet
    /// Monotonic clock for login-state TTL/diag ages.
    /// Injectable so tests can drive the stale window
    /// without wall-clock time; production is
    /// ContinuousClock (immune to clock jumps).
    public let monotonicNow: @Sendable () -> ContinuousClock.Instant

    public init(seat: WebSeatRecord, resolved: WebSeatResolvedSite? = nil, scripts: WebSeatScriptSet? = nil, onFailedAskDraftChanged: (@MainActor (String?) -> Void)? = nil, monotonicNow: @escaping @Sendable () -> ContinuousClock.Instant = { ContinuousClock().now }, activationGate: DirectDmSerialGate? = nil, onActivate: (@MainActor () -> Void)? = nil, deferInitialLoad: Bool = false) {
        self.activationGate = activationGate
        self.onActivate = onActivate
        self.monotonicNow = monotonicNow
        self.seat = seat
        self.failedAskDraft = seat.failedAskDraft.isEmpty
            ? nil : seat.failedAskDraft
        self.onFailedAskDraftChanged = onFailedAskDraftChanged
        self.resolved = resolved
            ?? (["gpt", "gemini", "claude", "grok", "muse", "doubao", "deepseek", "qwen", "kimi"].contains(seat.effectiveProviderId.lowercased())
                ? nil : seat.site.map { WebSeatResolvedSite(builtin: $0) })
            ?? WebSeatResolvedSite(
                custom: WebSeatCustomSite(
                    id: seat.customSiteId ?? "unresolved",
                    name: seat.displayName,
                    homeURL: seat.effectiveHomeURL ?? URL(string: "about:blank")!,
                    loginURL: seat.effectiveHomeURL ?? URL(string: "about:blank")!),
                platformAgentId: seat.effectivePlatformAgentId)
        self.scripts = scripts ?? WebSeatScriptLibrary.builtinSet(driverId: seat.effectiveDriverId)
        let config = WKWebViewConfiguration()
        // WKWebsiteDataStore(forIdentifier:) is macOS 14 / iOS 17+;
        // SPM package floor is macOS 13 (ea7d77a1 E), guard it and
        // fall back to the default store on older systems.
        if #available(macOS 14, iOS 17, *) {
            config.websiteDataStore = WKWebsiteDataStore(
                forIdentifier: UUID(uuidString: seat.dataStoreId) ?? UUID())
        }
        self.gatewayDataStore = config.websiteDataStore
        // 网关接线（D 返修）：创建 WebView 前先按运行时状态应用
        // proxyConfigurations，并注册 applier 供启停时清/设配置
        // + 重建 WebView。注册在 init 末尾（self 可用后）。
        GatewayB2WebViewWiring.applyCurrent(to: config.websiteDataStore)
        self.webView = WebSeatWebView(
            frame: CGRect(x: 0, y: 0, width: 390, height: 844), configuration: config)
        // 内容进程隔离：终止只 reload 本腿（同一视图/数据仓，
        // 登录态与隐藏宿主挂载不变），其他腿不受影响。
        let delegate = WebContentProcessTerminationDelegate {
            [weak self] terminated in
            self?.handleContentProcessTerminated(terminated)
        }
        terminationDelegate = delegate
        webView.navigationDelegate = delegate
        GatewayB2Runtime.shared.registerStoreApplier(
            id: seat.seatId, token: gatewayRegistrationToken) {
            [weak self] port, credential, generation in
            guard let self else { return false }
            return self.applyGatewayProxy(
                port: port, credential: credential,
                generation: generation)
        }
        // First-load lifecycle entry (GPT round-3 P1): load home
        // once at seat creation, separate from login probing;
        // init runs once per session, so no repeat navigation.
        // 引擎会话延迟加载：四腿 session 同建时不并发加载
        // 重型 SPA，串行激活取得闸门时才加载主页。网关加载
        // 门在 loadHome 内：开关开且代理/配置未就绪或节点
        // 路由内核缺失时 fail-closed 不 load，绝不静默直连；
        // loadHome 同时落内存守卫闲置基线 lastUseAt。
        if !deferInitialLoad,
           Self.needsInitialLoad(url: webView.url?.absoluteString) {
            loadHome()
        }
        gatewayApplierArmed = true
    }

    deinit {
        // 生命周期结束注销 applier，不留泄漏注册（GPT 阻断）。
        GatewayB2Runtime.shared.unregisterStoreApplier(
            id: seat.seatId, token: gatewayRegistrationToken)
    }

    /// 网关启停回调（任意队列调用，切主线程执行）：设置/清除
    /// 数据仓 proxyConfigurations 并重建 WebView 后按加载门
    /// 重新 load home。返回是否应用成功。
    private nonisolated func applyGatewayProxy(
        port: UInt16?, credential: GatewayCallerCredential?,
        generation: Int
    ) -> Bool {
        // WKWebsiteDataStore/WKWebView 须主线程操作；运行时
        // applier 在启停线程调用，这里同步切主线程确认结果。
        if Thread.isMainThread {
            return MainActor.assumeIsolated {
                applyGatewayProxyOnMain(
                    port: port, credential: credential,
                    generation: generation)
            }
        }
        var result = false
        DispatchQueue.main.sync {
            result = MainActor.assumeIsolated {
                applyGatewayProxyOnMain(
                    port: port, credential: credential,
                    generation: generation)
            }
        }
        return result
    }

    private func applyGatewayProxyOnMain(
        port: UInt16?, credential: GatewayCallerCredential?,
        generation: Int
    ) -> Bool {
        guard let store = gatewayDataStore else { return false }
        let applied = GatewayB2WebViewWiring.apply(
            port: port, credential: credential, to: store)
        // GPT P1 时序：先确认数据仓代理应用成功并落账，
        // 再重建/loadHome；应用失败或注册已过期（旧 Session
        // 迟到回调）一律不 load，fail-closed 不留空白页重试。
        let confirmed: Bool
        if let port {
            confirmed = applied && GatewayB2Runtime.shared
                .confirmStoreApplied(
                    id: seat.seatId, token: gatewayRegistrationToken,
                    port: port, generation: generation)
        } else {
            confirmed = true
        }
        // 确认失败（注册过期/换代）必须返回 false，不得报成功。
        guard GatewayB2LoadGate.storeApplySucceeded(
            applied: applied, needsConfirm: port != nil,
            confirmed: confirmed)
        else { return false }
        // init 注册时的首次应用只设配置不重建（WebView 刚建）。
        guard gatewayApplierArmed else { return applied }
        // 重建 WebView 使新代理配置对全部页面生效（关闭清配置
        // 同样重建，不留旧代理隧道）。
        let config = WKWebViewConfiguration()
        config.websiteDataStore = store
        let old = webView
        webView = WebSeatWebView(
            frame: old.frame, configuration: config)
        // 重建后重挂内容进程隔离 delegate，否则网关启停
        // 一次后本腿失去终止隔离（合并 main 闪退隔离）。
        if let terminationDelegate {
            webView.navigationDelegate = terminationDelegate
        }
        old.stopLoading()
        loadHome()
        return applied
    }

    /// 显式 loadHome 默认算真实使用（用户手动打开）；
    /// 纯 probe 路径传 countsAsUse=false 不刷新闲置计时。
    public func loadHome(countsAsUse: Bool = true) {
        // 停用/删除封死后不得复活孤儿页；重新启用/
        // 手动打开先 clearSealedOff（引擎入口）。
        guard !sealedOff else { return }
        // 显式导航重新武装自动 reload 上限。
        contentProcessReloads.removeAll()
        memoryRecycled = false
        if countsAsUse { lastUseAt = Date() }
        loadHomeGated()
    }

    /// 网关加载门（D 返修）：fail-closed 时绝不 load。
    /// 内容进程终止的自动恢复也走这里（不清除 reload
    /// 时间窗，否则自动 reload 上限被自己重新武装成
    /// 无限崩溃循环）。
    private func loadHomeGated() {
        let decision = GatewayB2Runtime.shared.loadDecision(
            host: resolved.homeURL.host ?? "", storeId: seat.seatId)
        GatewayB2LoadGate.guardLoad(decision) {
            webView.load(URLRequest(url: resolved.homeURL))
        }
    }

    /// 内容进程终止处理：只认本 session 当前 webView
    /// （迟到/他腿回调不误伤），在策略上限内 reload 本腿
    /// 当前页；无当前页（about:blank）则加载主页。超限
    /// 只计数不 reload，防崩溃循环，等显式 loadHome。
    func handleContentProcessTerminated(
        _ terminated: WKWebView, now: Date = Date()
    ) {
        guard terminated === webView else { return }
        contentProcessTerminationCount += 1
        // 停用/删除封死：终止回调不 reload 复活。
        guard !sealedOff else { return }
        // 已回收卸页/UI_HIDDEN 非提问非可见腿：只计数
        // 不 reload 复活，保串行存活上限，等真实需求恢复。
        guard WebSeatRendererMemoryPolicy
            .shouldReloadAfterTermination(
                memoryRecycled: memoryRecycled,
                uiHidden: uiHidden, asking: askingNow,
                browserVisible: browserVisible)
        else {
            NSLog("WebSeatEngine: content process terminated "
                + "driverId=\(resolved.driverId) "
                + "recycled=\(memoryRecycled) "
                + "uiHidden=\(uiHidden); no reload")
            return
        }
        guard WebContentProcessTerminationPolicy.shouldAutoReload(
            previousReloads: contentProcessReloads, now: now)
        else { return }
        contentProcessReloads = contentProcessReloads.filter {
            now.timeIntervalSince($0)
                < WebContentProcessTerminationPolicy.windowSeconds
        } + [now]
        contentProcessReloadCount += 1
        // 终止 reload 已把页面带回站点，清内存回收标记，
        // 防后续真实需求重复导航主页打断对话。
        memoryRecycled = false
        lastUseAt = Date()
        if let url = webView.url,
           url.absoluteString != "about:blank" {
            // 同一视图/数据仓 reload，proxyConfigurations
            // 配置不变，不改直连。
            webView.reload()
        } else {
            loadHomeGated()
        }
    }

    /// First-load lifecycle (GPT round-2 P1): a fresh seat or
    /// app restart may leave the WebView on about:blank; load
    /// home once then. Already on-site (incl. a conversation)
    /// never navigates. Probing stays separate from first load.
    /// Pure decision: only a blank page needs first load;
    /// on-site pages (incl. conversations) never navigate.
    public nonisolated static func needsInitialLoad(url: String?) -> Bool {
        let u = url ?? ""
        return u.isEmpty || u == "about:blank"
    }

    private func load(_ urlString: String) {
        guard let url = URL(string: urlString) else { return }
        let decision = GatewayB2Runtime.shared.loadDecision(
            host: url.host ?? "", storeId: seat.seatId)
        GatewayB2LoadGate.guardLoad(decision) {
            webView.load(URLRequest(url: url))
        }
    }

    /// JS eval with a hard cap: a frozen/background page must
    /// not hang the round (or the serial gate) past its
    /// deadline (Android evalString: 10 s). Completion-handler
    /// eval raced against a 10 s timer, resumed exactly once.
    private func evalRaw(_ js: String) async throws -> Any? {
        await withCheckedContinuation { continuation in
            let once = EvalOnce(continuation)
            DispatchQueue.main.asyncAfter(deadline: .now() + 10) {
                once.resume(nil)
            }
            webView.evaluateJavaScript(js) { value, _ in
                once.resume(value)
            }
        }
    }

    private func evalString(_ js: String) async -> String? {
        let value = try? await evalRaw(js)
        return value as? String
    }

    /// 发送确认后明确失焦（双端同口径）：页面输入框 blur +
    /// 原生 resignFirstResponder。失败不影响已确认的发送。
    private func blurAfterSend() async {
        _ = await evalString(webSeatBlurScript)
        webView.resignFirstResponder()
    }

    /// Last probe snapshot for health diagnostics (351).
    /// Cleared at healthGate start and whenever a probe
    /// returns nil/unparseable, so diagnostics never report
    /// a stale snapshot as the current one.
    /// 360: owning engine instance id, stamped by
    /// WebSeatEngine.session(for:); HEALTH geometry
    /// detail carries it (dual-engine proof).
    public var engineId: Int = -1
    public private(set) var lastProbe: WebSeatProbe?
    /// When the last probeLogin finished (monotonic
    /// instant, nil = never) and how many polls it took;
    /// heartbeat/health diagnostics report the age so a
    /// stale loggedIn snapshot is visible.
    public private(set) var lastProbeLoginAt:
        ContinuousClock.Instant?
    public private(set) var lastProbeLoginPolls: Int = 0
    /// Ms since the last probeLogin finished; -1 = never.
    public func msSinceProbeLogin() -> Int {
        WebSeatDiagPolicy.msSinceProbeLogin(
            lastProbeLoginAt: lastProbeLoginAt,
            now: monotonicNow())
    }
    /// 352 Claude three-state verdict + reason code;
    /// unknown merges over (never clears) a known state
    /// inside the monotonic stale window.
    private var loginStateTracker = ClaudeLoginStateTracker()
    public var lastLoginState: ClaudeLoginPolicy.State? {
        loginStateTracker.state
    }
    public private(set) var lastLoginReasonCode: Int = -1

    /// Parse one probe return; nil/unparseable stays nil
    /// (the caller stores it as lastProbe, clearing any
    /// stale snapshot instead of reporting it as current).
    nonisolated public static func parseProbe(_ raw: String?) -> WebSeatProbe? {
        guard let raw, !raw.isEmpty,
              let data = raw.data(using: .utf8),
              let obj = try? JSONSerialization.jsonObject(with: data),
              let dict = obj as? [String: Any] else { return nil }
        return WebSeatProbe(
            href: dict["href"] as? String ?? "",
            composer: dict["composer"] as? Bool ?? false,
            messageCount: (dict["msgs"] as? NSNumber)?.intValue ?? 0,
            messagesKnown: dict["msgsKnown"] as? Bool ?? false,
            path: dict["path"] as? String ?? "",
            navTok: dict["tok"] as? String ?? "",
            visibleComposer: dict["visComposer"] as? Bool ?? false,
            anyComposer: dict["anyComposer"] as? Bool ?? false,
            sendPresent: dict["sendPresent"] as? Bool,
            innerWidth: (dict["iw"] as? NSNumber)?.intValue ?? 0,
            innerHeight: (dict["ih"] as? NSNumber)?.intValue ?? 0,
            composerEnabled: dict["composerEnabled"] as? Bool ?? false,
            loginForm: dict["loginForm"] as? Bool ?? false,
            challenge: dict["challenge"] as? Bool ?? false,
            limitPage: dict["limitPage"] as? Bool ?? false,
            readyState: dict["readyState"] as? String ?? "",
            edsCount: (dict["edsCount"] as? NSNumber)?
                .intValue ?? -1,
            usableCount: (dict["usableCount"] as? NSNumber)?
                .intValue ?? -1,
            rejAriaDisabled:
                (dict["rejAriaDisabled"] as? NSNumber)?
                    .intValue ?? -1,
            rejInert: (dict["rejInert"] as? NSNumber)?
                .intValue ?? -1,
            rejAriaHidden:
                (dict["rejAriaHidden"] as? NSNumber)?
                    .intValue ?? -1,
            rejHidden: (dict["rejHidden"] as? NSNumber)?
                .intValue ?? -1,
            rejInlineDisplay:
                (dict["rejInlineDisplay"] as? NSNumber)?
                    .intValue ?? -1,
            rejInlineVisibility:
                (dict["rejInlineVisibility"] as? NSNumber)?
                    .intValue ?? -1,
            rejComputedDisplay:
                (dict["rejComputedDisplay"] as? NSNumber)?
                    .intValue ?? -1,
            rejComputedVisibility:
                (dict["rejComputedVisibility"] as? NSNumber)?
                    .intValue ?? -1,
            gptCeTotal: (dict["gptCeTotal"] as? NSNumber)?
                .intValue ?? -1,
            gptCeDom: (dict["gptCeDom"] as? NSNumber)?
                .intValue ?? -1,
            gptRejDisabled:
                (dict["gptRejDisabled"] as? NSNumber)?
                    .intValue ?? -1,
            gptRejReadOnly:
                (dict["gptRejReadOnly"] as? NSNumber)?
                    .intValue ?? -1,
            gptRejAriaDisabled:
                (dict["gptRejAriaDisabled"] as? NSNumber)?
                    .intValue ?? -1,
            gptRejExplicitHidden:
                (dict["gptRejExplicitHidden"] as? NSNumber)?
                    .intValue ?? -1,
            gptRejCssHidden:
                (dict["gptRejCssHidden"] as? NSNumber)?
                    .intValue ?? -1)
    }

    public func probe() async -> WebSeatProbe? {
        let parsed = Self.parseProbe(await evalString(scripts.probe))
        lastProbe = parsed
        return parsed
    }

    private func focusOK() async -> Bool {
        guard let raw = await evalString(scripts.focusProbe),
              let data = raw.data(using: .utf8),
              let obj = try? JSONSerialization.jsonObject(with: data),
              let dict = obj as? [String: Any] else { return false }
        return dict["ok"] as? Bool ?? false
    }

    private func userCountNow() async -> Int {
        let value = try? await evalRaw(ClaudeSeatScripts.userCount)
        return (value as? NSNumber)?.intValue ?? 0
    }

    /// One-line page health summary for failure messages.
    public func healthSummary() async -> String {
        guard let raw = await evalString(scripts.health) else { return "(页面无响应)" }
        return raw.replacingOccurrences(of: "\n", with: " ")
    }

    private func assistantCount() async -> Int {
        let value = try? await evalRaw(ClaudeSeatScripts.assistantCount)
        return (value as? NSNumber)?.intValue ?? 0
    }

    /// Body text of the last assistant row ("" when there is none).
    private func lastAssistantText() async -> String {
        guard let raw = await evalString(scripts.extract),
              let data = raw.data(using: .utf8),
              let obj = try? JSONSerialization.jsonObject(with: data),
              let dict = obj as? [String: Any] else { return "" }
        return dict["text"] as? String ?? ""
    }

    private func setFailedAskDraft(_ value: String?) {
        failedAskDraft = value
        onFailedAskDraftChanged?(value)
    }

    /// 328: clear only app-recorded failed-ask draft.
    public func clearResidualDraft() async {
        guard let owned = failedAskDraft else { return }
        guard let raw = await evalString(
            WebSeatDraftScripts.clearIfOwned(owned)),
            let data = raw.data(using: .utf8),
            let obj = try? JSONSerialization.jsonObject(with: data),
            let dict = obj as? [String: Any] else { return }
        if WebSeatDraftScripts.shouldDestroyMarker(
            reason: dict["reason"] as? String,
            cleared: (dict["cleared"] as? Bool) == true) {
            setFailedAskDraft(nil)
        }
    }

    /// Clear any residual composer draft (startup / pre-type /
    /// ask failure, Funk 2026-12-19) and drop the marker.
    /// Returns true when a composer was found and is now empty
    /// (cleared or already empty); false when there is no
    /// composer yet (page still loading) or clearing failed.
    @discardableResult
    public func clearAnyResidualDraft() async -> Bool {
        var done = false
        if let raw = await evalString(WebSeatDraftScripts.clearAny),
           let data = raw.data(using: .utf8),
           let obj = try? JSONSerialization.jsonObject(with: data),
           let dict = obj as? [String: Any] {
            let before = (dict["before"] as? NSNumber)?.intValue ?? 0
            let after = (dict["after"] as? NSNumber)?.intValue ?? 0
            let cleared = (dict["cleared"] as? Bool) == true
            if before > 0 {
                NSLog("WebSeatAsk: clearAnyResidualDraft: before=\(before) after=\(after) cleared=\(cleared)")
            }
            done = cleared || (dict["reason"] as? String) == "empty"
        }
        if failedAskDraft != nil { setFailedAskDraft(nil) }
        return done
    }

    /// Startup residual clear, once per seat per engine start:
    /// the home page may still be loading when the engine
    /// starts, so retry until a composer answers (bounded,
    /// ~10 s like probeLogin). Serialized on the ask gate so it
    /// can never eat a question a first ask just typed.
    public func clearResidualDraftAtStartup() async {
        try? await withActivation("clearDraft") {
            try? await self.askGate.run {
                for attempt in 0..<20 {
                    if attempt > 0 {
                        try? await Task.sleep(
                            nanoseconds: 500_000_000)
                        if Task.isCancelled { return }
                    }
                    if await self.clearAnyResidualDraft() {
                        return
                    }
                }
            }
        }
    }

    public func probeLogin() async -> Bool {
        (try? await withActivation("probeLogin") {
            await self.probeLoginLocked()
        }) ?? false
    }

    private func probeLoginLocked() async -> Bool {
        // 内存回收卸页后登录探测先恢复原站点（blank 页
        // 无对话可打断；本函数自带 20 轮 poll 等加载），
        // 否则回收过的腿恒报未登录。非回收状态不导航。
        restoreAfterMemoryRecycleIfNeeded()
        await clearResidualDraft()
        var polls = 0
        func finish(_ ok: Bool) -> Bool {
            lastProbeLoginPolls = polls
            lastProbeLoginAt = monotonicNow()
            return ok
        }
        // Probe the CURRENT page only: never navigate away
        // from the user's conversation to check login state
        // (GPT review P1).
        var strongNegatives = 0
        var unknownStreak = 0
        for _ in 0..<20 {
            try? await Task.sleep(nanoseconds:
                unknownStreak > 0
                    ? ClaudeLoginPolicy.unknownBackoffNanoseconds(
                        unknownStreak: unknownStreak)
                    : 500_000_000)
            polls += 1
            let st = await probe()
            if !resolved.usesClaudeDriver {
                if let st,
                   WebSeatHostPolicy.isSameSite(
                       homeURL: resolved.homeURL, href: st.href)
                    && GenericSeatScripts.probeLooksLoggedIn(
                        href: st.href, composer: st.composer) {
                    return finish(true)
                }
                continue
            }
            // 352 three-state (mirror Android).
            let verdict = ClaudeLoginPolicy.classify(
                href: st?.href,
                anyComposer: st?.anyComposer == true,
                visibleComposer: st?.visibleComposer == true,
                loginForm: st?.loginForm == true,
                challenge: st?.challenge == true,
                readyState: st?.readyState ?? "",
                innerWidth: st?.innerWidth ?? 0,
                innerHeight: st?.innerHeight ?? 0,
                limitPage: st?.limitPage == true)
            lastLoginReasonCode = verdict.reason.rawValue
            loginStateTracker.record(
                verdict, now: monotonicNow())
            switch verdict.state {
            case .loggedIn:
                return finish(true)
            case .loggedOut:
                unknownStreak = 0
                strongNegatives += 1
                if strongNegatives
                    >= ClaudeLoginPolicy.strongNegativeEarlyStop {
                    return finish(false)
                }
            case .unknown:
                if verdict.strongNegative {
                    strongNegatives += 1
                    if strongNegatives
                        >= ClaudeLoginPolicy
                            .strongNegativeEarlyStop {
                        loginStateTracker.markUnknown()
                        return finish(false)
                    }
                } else {
                    strongNegatives = 0
                }
                unknownStreak += 1
            }
        }
        return finish(lastLoginState == .loggedIn)
    }

    public enum Health: Equatable, Sendable {
        case ok, soft, hardLogin, hardBlocked
    }

    /// Health gate (pre-answer self-check; probes the current
    /// page, never navigates): an unhealthy seat must not grab a
    /// message and answer with a failure. ok = site reachable,
    /// logged in, viewport has a real size; soft = transient
    /// (page not loaded yet, probe unanswered) — the caller waits
    /// briefly and re-checks (zero viewport included, 353);
    /// hard* = login page / region-blocked page — yield.
    /// 353 B3: last geometry-recovery diagnostic (bounds
    /// and inner, counts only) for tests/diagnostics.
    public private(set) var lastGeometryDiag: String?

    /// Four-layer geometry diagnostic, same 7 keys as
    /// Android HEALTH_RESULT geometry counts (Claude B2):
    /// webview, container, attached, display — counts
    /// only, real zeros reported as 0. Every iOS HEALTH
    /// event detail carries this, not only recovery, so
    /// probe-nil and inner-nonzero-soft gates still show
    /// which layer is zero.
    public func geometryDiagDetail() -> String {
        #if os(iOS)
        let host: CGSize =
            webView.superview?.bounds.size ?? .zero
        let screen: CGSize = UIScreen.main.bounds.size
        #else
        let host: CGSize =
            webView.superview?.frame.size ?? .zero
        let screen: CGSize = .zero
        #endif
        let dc = WebSeatGeometryPolicy.diagCount
        let attached =
            (webView.superview != nil
                || webView.window != nil) ? 1 : 0
        return "webview_w=\(dc(webView.bounds.width)) "
            + "webview_h=\(dc(webView.bounds.height)) "
            + "container_w=\(dc(host.width)) "
            + "container_h=\(dc(host.height)) "
            + "attached=\(attached) "
            + "display_w=\(dc(screen.width)) "
            + "display_h=\(dc(screen.height)) "
            + "engine_id=\(engineId)"
    }

    /// 353 B3: recover geometry when the probe reports a
    /// (real-device screen-off NOT_RUN; no pass claimed)
    /// zero page viewport. Size from real host/window/
    /// screen bounds; returns the original frame so the
    /// caller can restore it if the re-probe still reads
    /// inner <= 0 (see WebSeatGeometryPolicy.shouldRestore).
    /// Nil when no real size exists — caller stays soft.
    @discardableResult
    public func recoverGeometry(
        innerWidth: Int, innerHeight: Int
    ) -> CGRect? {
        guard WebSeatGeometryPolicy.shouldRecover(
            innerWidth: innerWidth, innerHeight: innerHeight)
        else { return nil }
        #if os(iOS)
        let host: CGSize =
            webView.superview?.bounds.size ?? .zero
        let window: CGSize =
            webView.window?.bounds.size ?? .zero
        let screen: CGSize = UIScreen.main.bounds.size
        #else
        // SPM pure-logic build (macOS): no UIKit host;
        // frame-only recovery below, size from superview.
        let host: CGSize =
            webView.superview?.frame.size ?? .zero
        let window: CGSize = .zero
        let screen: CGSize = .zero
        #endif
        let boundsBefore = webView.bounds.size
        // Four-layer diagnostic, same keys as Android
        // HEALTH_RESULT geometry counts (353): webview,
        // container, attached, display — counts only.
        func layerDiag() -> String {
            geometryDiagDetail()
        }
        guard let size = WebSeatGeometryPolicy.resolveSize(
            hostWidth: host.width, hostHeight: host.height,
            windowWidth: window.width,
            windowHeight: window.height,
            screenWidth: screen.width,
            screenHeight: screen.height)
        else {
            let bw = WebSeatGeometryPolicy.diagCount(
                boundsBefore.width)
            let bh = WebSeatGeometryPolicy.diagCount(
                boundsBefore.height)
            lastGeometryDiag =
                "tag=geometry_recovery bounds=\(bw)x\(bh) "
                + "inner=\(innerWidth)x\(innerHeight) "
                + layerDiag()
                + " recovered=0 reason=no_real_size"
            diag(phase: "HEALTH",
                 event: "geometry_recovery",
                 status: "SOFT",
                 detail: lastGeometryDiag)
            return nil
        }
        let original = webView.frame
        webView.frame = CGRect(
            x: original.origin.x, y: original.origin.y,
            width: size.width, height: size.height)
        #if os(iOS)
        webView.setNeedsLayout()
        webView.layoutIfNeeded()
        #endif
        let bw = WebSeatGeometryPolicy.diagCount(
            boundsBefore.width)
        let bh = WebSeatGeometryPolicy.diagCount(
            boundsBefore.height)
        let fw = WebSeatGeometryPolicy.diagCount(size.width)
        let fh = WebSeatGeometryPolicy.diagCount(size.height)
        lastGeometryDiag =
            "tag=geometry_recovery bounds=\(bw)x\(bh) "
            + "inner=\(innerWidth)x\(innerHeight) "
            + layerDiag()
            + " recovered=1 frame=\(fw)x\(fh)"
        diag(phase: "HEALTH", event: "geometry_recovery",
             status: "SOFT", detail: lastGeometryDiag)
        return original
    }

    /// Restore after a failed recovery re-probe when the
    /// policy says the original frame was usable.
    public func restoreGeometryIfNeeded(
        original: CGRect?, innerWidth: Int, innerHeight: Int
    ) {
        guard let original,
              WebSeatGeometryPolicy.shouldRestore(
                originalWidth: original.width,
                originalHeight: original.height,
                innerWidth: innerWidth,
                innerHeight: innerHeight)
        else { return }
        applyRestoredFrame(original, reason: "still_zero")
    }

    /// GPT B1: re-probe nil/timeout after recovery must
    /// not leak the recovered frame — restore a usable
    /// original on both health-gate paths.
    public func restoreGeometryAfterReprobeFailure(
        original: CGRect?
    ) {
        guard let original,
              WebSeatGeometryPolicy
                .shouldRestoreOnReprobeFailure(
                    originalWidth: original.width,
                    originalHeight: original.height)
        else { return }
        applyRestoredFrame(original, reason: "reprobe_nil")
    }

    private func applyRestoredFrame(
        _ original: CGRect, reason: String
    ) {
        webView.frame = original
        #if os(iOS)
        webView.setNeedsLayout()
        webView.layoutIfNeeded()
        #endif
        lastGeometryDiag =
            "tag=geometry_recovery restored=1 "
            + "reason=\(reason) frame="
            + "\(WebSeatGeometryPolicy.diagCount(original.width))x"
            + "\(WebSeatGeometryPolicy.diagCount(original.height))"
        diag(phase: "HEALTH", event: "geometry_recovery",
             status: "SOFT", detail: lastGeometryDiag)
    }

    public func healthGate() async -> Health {
        (try? await withActivation("healthGate") {
            await self.healthGateLocked()
        }) ?? .soft
    }

    private func healthGateLocked() async -> Health {
        // B1: diagnostics after this gate must describe THIS
        // gate's probe, never an older snapshot.
        lastProbe = nil
        // 内存回收后真实需求恢复原站点：about:blank 上
        // probe 恒 soft、席位永不认领（Android 靠 probe
        // 懒重建 WebView 恢复，iOS 须显式导航）。恢复后
        // 有界等页面到站再判定，防 SPA 加载中误判 soft
        // 把消息让给别的席位；心跳路径不恢复，闲置仍卸页。
        if restoreAfterMemoryRecycleIfNeeded() {
            for _ in 0..<20 {
                try? await Task.sleep(nanoseconds: 500_000_000)
                if Task.isCancelled { break }
                if let st = await probe(),
                   WebSeatHostPolicy.isSameSite(
                       homeURL: resolved.homeURL, href: st.href) {
                    break
                }
            }
        }
        await clearResidualDraft()
        if !resolved.usesClaudeDriver { return await genericHealthGate() }
        guard var st = await probe() else { return .soft }
        // A zero viewport can be a transient state (just unfrozen,
        // split-view change, keyboard up): sample again after
        // 1.5 s before calling it a hard failure, so slow devices
        // are not falsely gated out (Claude review point).
        if WebSeatHostPolicy.isClaudeSite(href: st.href)
            && !st.href.contains("app-unavailable-in-region")
            && !st.href.contains("/login")
            && (st.innerWidth <= 0 || st.innerHeight <= 0) {
            // 353 B3: self-heal on inner <= 0, then re-probe;
            // restore the original frame if still zero.
            let original = recoverGeometry(
                innerWidth: st.innerWidth,
                innerHeight: st.innerHeight)
            try? await Task.sleep(nanoseconds: 600_000_000)
            guard let again = await probe() else {
                // GPT B1: probe nil/timeout is not healed;
                // restore the original frame before soft.
                restoreGeometryAfterReprobeFailure(
                    original: original)
                return .soft
            }
            st = again
            restoreGeometryIfNeeded(
                original: original,
                innerWidth: st.innerWidth,
                innerHeight: st.innerHeight)
        }
        let href = st.href
        if href.contains("app-unavailable-in-region") { return .hardBlocked }
        // 352 three-state (mirror Android): hidden composer
        // is ok, unknown is soft retry, only strong
        // negative evidence is hardLogin.
        let verdict = ClaudeLoginPolicy.classify(
            href: href, anyComposer: st.anyComposer,
            visibleComposer: st.visibleComposer,
            loginForm: st.loginForm, challenge: st.challenge,
            readyState: st.readyState,
            innerWidth: st.innerWidth,
            innerHeight: st.innerHeight,
            limitPage: st.limitPage)
        lastLoginReasonCode = verdict.reason.rawValue
        loginStateTracker.record(verdict, now: monotonicNow())
        switch verdict.state {
        case .loggedOut: return .hardLogin
        case .unknown: return .soft
        case .loggedIn:
            return (st.innerWidth <= 0 || st.innerHeight <= 0)
                ? .soft : .ok
        }
    }

    /// Health gate for a generic-driver seat: same host as the
    /// site's entry URL, a composer present, a real viewport, and
    /// no login bounce. Anything else is soft (page still
    /// loading / navigated away / zero viewport, 353) except
    /// the login bounce and region block, which are hard.
    private func genericHealthGate() async -> Health {
        guard var st = await probe() else { return .soft }
        if (st.innerWidth <= 0 || st.innerHeight <= 0) && !st.href.contains("/login") {
            // 353 B3: first soft round already self-heals.
            let original = recoverGeometry(
                innerWidth: st.innerWidth,
                innerHeight: st.innerHeight)
            try? await Task.sleep(nanoseconds: 600_000_000)
            guard let again = await probe() else {
                // GPT B1: probe nil/timeout is not healed;
                // restore the original frame before soft.
                restoreGeometryAfterReprobeFailure(
                    original: original)
                return .soft
            }
            st = again
            restoreGeometryIfNeeded(
                original: original,
                innerWidth: st.innerWidth,
                innerHeight: st.innerHeight)
        }
        // R4: invisible composer / blank / login bounce / no
        // send control are never ok; healthy still does not
        // prove send ability (SEND/CONFIRM do).
        switch WebSeatHealthPolicy.classify(
            href: st.href,
            sameSite: WebSeatHostPolicy.isSameSite(
                homeURL: resolved.homeURL, href: st.href),
            composer: st.composer,
            visibleComposer: st.visibleComposer,
            sendPresent: st.sendPresent,
            innerWidth: st.innerWidth, innerHeight: st.innerHeight) {
        case .ok: return .ok
        case .hardLogin: return .hardLogin
        case .hardBlocked: return .hardBlocked
        case .soft: return .soft
        }
    }

    private func targetOkFor(_ st: WebSeatProbe, target: String) -> Bool {
        WebSeatVerifyPolicy.targetOk(
            driverId: resolved.driverId,
            usesClaudeDriver: resolved.usesClaudeDriver,
            target: target, path: st.path,
            messageCount: st.messageCount,
            sameSite: WebSeatHostPolicy.isSameSite(
                homeURL: resolved.homeURL, href: st.href),
            composer: st.composer, href: st.href,
            providerId: resolved.providerId,
            messagesKnown: st.messagesKnown)
    }

    /// Probe before navigating: already on the fresh target page
    /// means skip the token + load entirely (see
    /// WebSeatVerifyPolicy.canSkipNavigation).
    private func alreadyOnFreshTarget(target: String) async -> Bool {
        guard WebSeatVerifyPolicy.effectiveTarget(target) == "new",
              let st = await probe() else { return false }
        return WebSeatVerifyPolicy.canSkipNavigation(
            target: target,
            targetOk: targetOkFor(st, target: target),
            messageCount: st.messageCount,
            visibleComposer: st.visibleComposer)
    }

    /// NAV step shared by the Claude and site flows. Returns the
    /// stamp verifyPage checks against: planted on the old
    /// document when we really navigate, or a never-planted unique
    /// stamp when already on the fresh target page (so the token
    /// gate passes while target/focus gates still run).
    private func navigateForAsk(target: String, want: String) async -> String {
        if await alreadyOnFreshTarget(target: target) {
            NSLog("WebSeatAsk: ask NAV: already on fresh target, "
                + "skip navigation driverId=\(resolved.driverId)")
            return "skip-\(UUID().uuidString)"
        }
        let stamp = "n\(Int(Date().timeIntervalSince1970 * 1000))-\(UUID().uuidString)"
        _ = await evalString(WebSeatNavToken.script(stamp: stamp))
        load(want)
        return stamp
    }

    /// READY retry: reload() when already on the wanted URL so
    /// the document (and any planted nav token) is really
    /// replaced; load(want) otherwise.
    private func reloadOrLoad(want: String) async {
        let probed = await probe()?.href
        let current = (probed?.isEmpty == false)
            ? probed : webView.url?.absoluteString
        if WebSeatVerifyPolicy.shouldReloadInsteadOfLoad(
            currentURL: current, want: want) {
            NSLog("WebSeatAsk: ask READY retry: reload same URL "
                + "driverId=\(resolved.driverId)")
            webView.reload()
        } else {
            load(want)
        }
    }

    /// Verify the page really is the intended conversation — same
    /// contract as Android: the navigation stamp must be gone (we
    /// are looking at the NEW document), identity must match twice
    /// in a row (empty /new, or the target href), and the composer
    /// must actually take focus. A 0-size viewport can never pass:
    /// fail fast after 3 such probes instead of grinding through
    /// the full loop (Android 246 ground for ~10 minutes).
    private func verifyPage(target: String, navStamp: String) async -> Bool {
        var streak = 0
        var zeroSizePolls = 0
        for attempt in 0..<30 {
            if Task.isCancelled { return false }
            if attempt > 0 { try? await Task.sleep(nanoseconds: 400_000_000) }
            guard let st = await probe(), st.composer else {
                if attempt % 5 == 4 {
                    NSLog("WebSeatAsk: verifyPage poll \(attempt): no probe/composer target=\(target) driverId=\(resolved.driverId)")
                }
                streak = 0; continue
            }
            if st.innerWidth == 0 || st.innerHeight == 0 {
                zeroSizePolls += 1
                if zeroSizePolls >= 3 {
                    NSLog("WebSeatAsk: verifyPage viewport is 0x0 — web view host has no real size")
                    return false
                }
                streak = 0
                continue
            }
            zeroSizePolls = 0
            if attempt % 5 == 4 {
                NSLog("WebSeatAsk: verifyPage poll \(attempt): path=\(st.path) msgs=\(st.messageCount) msgsKnown=\(st.messagesKnown) providerId=\(resolved.providerId) visComposer=\(st.visibleComposer) iw=\(st.innerWidth) ih=\(st.innerHeight) tokMatch=\(st.navTok == navStamp) target=\(target) driverId=\(resolved.driverId)")
            }
            if st.navTok == navStamp { streak = 0; continue }
            // Only Claude's fresh conversation is an empty /new;
            // dedicated site drivers (ChatGPT /, Gemini /app, …)
            // verify same-site + composer like generic. Demanding
            // /new from them made every channel @ die at READY.
            let ok = targetOkFor(st, target: target)
            if ok {
                streak += 1
                if streak >= 2 {
                    let focusOk = await focusOK()
                    NSLog("WebSeatAsk: verifyPage focus ok=\(focusOk) target=\(target) driverId=\(resolved.driverId)")
                    if focusOk { return true }
                    streak = 0
                }
            } else {
                streak = 0
            }
        }
        return false
    }

    /// Ask one question, in the same six phases as Android
    /// (NAV / READY / TYPE / SEND / CONFIRM / EXTRACT), each phase
    /// traced, and any failure thrown with its phase + the page
    /// health dump — the pre-247 iOS flow failed silently or with
    /// a generic error, and typed without a selection into the
    /// first contenteditable it found.
    /// `target` is "new" for a fresh conversation or an existing
    /// conversation URL to continue it. Returns the reply text and
    /// the conversation URL it belongs to.
    public func ask(
        question: String, target: String,
        onSubmitted: (() async -> Void)? = nil,
        marks: GenericAskMarks? = nil
    ) async throws -> (text: String, href: String) {
        return try await withActivation("ask") {
        // askingNow 只在取得串行闸门后置位：排队中的腿
        // 仍可被激活腿回收，不占存活上限。
        askingNow = true
        submittedUnknownAt = nil
        // 提问即真实需求：清内存回收标记，NAV 步
        // navigateForAsk 从 about:blank 导航回原站点。
        memoryRecycled = false
        lastUseAt = Date()
        defer { askingNow = false; lastUseAt = Date() }
        return try await askGate.run(owner: seat.seatId) {
            do {
                let result = try await self.askLocked(
                    question: question, target: target,
                    onSubmitted: { [weak self] in
                    self?.submittedUnknownAt = Date()
                    await onSubmitted?()
                }, marks: marks)
                // 成功提取=答完，清已提交未知标记，
                // 交接/闲置回收按正常口径释放。
                self.submittedUnknownAt = nil
                return result
            } catch {
                if self.submittedUnknownAt != nil {
                    self.submittedUnknownAt = Date()
                }
                await self.clearDraftAfterFailedAsk(error)
                throw error
            }
        }
        }
    }

    /// Ask-failure draft clear (Funk 2026-12-19), mirror of
    /// Android: cancellation never clears, and a CONFIRM/EXTRACT
    /// failure may already have submitted — the composer state
    /// is then the page's, not a residual to wipe. Every other
    /// phase failure clears any residual draft + marker.
    private func clearDraftAfterFailedAsk(_ error: Error) async {
        if error is CancellationError { return }
        if let seatError = error as? WebSeatError,
           case .phaseFailed(let phase, _, _) = seatError,
           phase == "CONFIRM" || phase == "EXTRACT" {
            return
        }
        await clearAnyResidualDraft()
    }

    private func askLocked(
        question: String, target: String,
        onSubmitted: (() async -> Void)? = nil,
        marks: GenericAskMarks? = nil
    ) async throws -> (text: String, href: String) {
        // A stored local pseudo-conversation target is a fresh
        // conversation, never a continuation href (333).
        let target = WebSeatVerifyPolicy.effectiveTarget(target)
        // Non-Claude seats (dedicated site drivers + generic) run
        // the candidate flow matching their site Spec formats;
        // only Claude runs the claude.ai row flow below.
        if resolved.askFlow == .site {
            let outcome = try await askSiteLocked(question: question, target: target, onSubmitted: { [weak self] in
                    self?.submittedUnknownAt = Date()
                    await onSubmitted?()
                }, marks: marks)
            return (outcome.text, outcome.href)
        }
        let want = (target == "new") ? resolved.homeURL.absoluteString : target
        let started = Date()
        func trace(_ phase: String, _ what: String) {
            let ms = Int(Date().timeIntervalSince(started) * 1000)
            NSLog("WebSeatAsk: ask[\(phase)] \(what) (+\(ms)ms)")
            diag(phase: phase, event: "phase_succeeded",
                 status: "OK", elapsedMs: ms, detail: what)
        }
        diag(phase: "NAV", event: "phase_started", status: "UNKNOWN")
        // NAV — probe first; skip token + load when already on
        // the fresh target page, else stamp the old document
        // and load.
        let stamp = await navigateForAsk(target: target, want: want)
        trace("NAV", "navigation done want=\(want)")
        // READY — one reload-and-retry, then give up with health.
        if await verifyPage(target: target, navStamp: stamp) == false {
            await reloadOrLoad(want: want)
            if await verifyPage(target: target, navStamp: stamp) == false {
                diag(phase: "READY", event: "phase_failed",
                     status: "FAILED", detail: "page not verified")
                throw WebSeatError.phaseFailed(
                    phase: "READY", reason: "页面未就绪（新文档/目标页/焦点校验未通过）。",
                    health: await healthSummary())
            }
        }
        trace("READY", "page verified")
        // Residual draft from a failed ask must not append to
        // this question (Funk 2026-12-19).
        await clearAnyResidualDraft()
        let beforeCount = await assistantCount()
        // Snapshot of the last reply before sending: the new reply
        // is recognised by "the last row changed", not by index —
        // row counts flicker while a fresh-conversation navigation
        // settles, and index-based extraction can read the wrong
        // row or no row at all (the silent-DM root cause).
        let beforeLast = await lastAssistantText()
        let usersBefore = await userCountNow()
        // TYPE
        let insertRaw = await evalString(scripts.insert(question: question))
        let insertDict: [String: Any] = {
            guard let raw = insertRaw, let data = raw.data(using: .utf8),
                  let obj = try? JSONSerialization.jsonObject(with: data),
                  let dict = obj as? [String: Any] else { return [:] }
            return dict
        }()
        // Mirror Android typeDiag: lengths/booleans only, no content.
        NSLog("WebSeatAsk: typeDiag typed=%d composer_len=%d send_disabled=%@ diag=%@",
              insertDict["typed"] as? Int ?? -1,
              insertDict["composer_len"] as? Int ?? -1,
              (insertDict["send_disabled"] as? Bool ?? true) ? "true" : "false",
              String(describing: insertDict["diag"] ?? "nil"))
        let insertOK = insertDict["ok"] as? Bool ?? false
        guard insertOK else {
            diag(phase: "TYPE", event: "phase_failed",
                 status: "FAILED", detail: "insert not ok")
            throw WebSeatError.phaseFailed(
                phase: "TYPE", reason: "输入问题失败（\(insertRaw ?? "nil")）。",
                health: await healthSummary())
        }
        // Register ownership only after insert readback ok:
        // a failed insert leaves no marker (GPT 328 re-review).
        setFailedAskDraft(question)
        trace("TYPE", "typed \(question.count) chars")
        // SEND — poll for an enabled send button; the synthetic
        // Enter event is only the fallback (iOS has no native key
        // dispatch into a WKWebView page; CONFIRM judges honestly
        // whether anything actually left).
        var clicked = false
        for _ in 0..<10 {
            if Task.isCancelled { throw CancellationError() }
            if await evalString(scripts.send) == "clicked" { clicked = true; break }
            try? await Task.sleep(nanoseconds: 600_000_000)
        }
        if !clicked {
            _ = await evalString(scripts.sendEnter)
            trace("SEND", "no send button — fell back to synthetic Enter")
        }
        // CONFIRM — the question must visibly leave: the path moves
        // off /new (new conversations only), a user row appears,
        // or the composer clears.
        var confirmed = false
        for _ in 0..<6 {
            if Task.isCancelled { throw CancellationError() }
            try? await Task.sleep(nanoseconds: 1_500_000_000)
            guard let raw = await self.evalString(self.scripts.confirm) else { continue }

            guard let data = raw.data(using: .utf8),
                  let obj = try? JSONSerialization.jsonObject(with: data),
                  let dict = obj as? [String: Any] else { continue }
            let path = dict["path"] as? String ?? ""
            let users = (dict["users"] as? NSNumber)?.intValue ?? 0
            let cleared = dict["composerEmpty"] as? Bool ?? false
            if (target == "new" && path != "/new" && !path.isEmpty) || users > usersBefore || cleared {
                confirmed = true
                break
            }
        }
        guard confirmed else {
            diag(phase: "CONFIRM", event: "phase_failed",
                 status: "UNKNOWN", outcome: "submitted_unknown",
                 submitted: true,
                 detail: "send unconfirmed")
            throw WebSeatError.phaseFailed(
                phase: "CONFIRM", reason: "发送未确认（网址未变、无新用户消息行、输入框未清空）。",
                health: await healthSummary())
        }
        setFailedAskDraft(nil)
        trace("CONFIRM", "send confirmed")
        await blurAfterSend()
        // Send is confirmed: tell the platform right away, so the
        // claim is marked submitted — after that, even if this
        // device freezes and the lease expires, no other device
        // may take over and ask the same question twice.
        await onSubmitted?()
        // EXTRACT — the new reply, from the last row, once the
        // stop button is gone and the text is stable twice.
        var lastText = ""
        var stable = 0
        var href = want
        for poll in 1...80 {
            if Task.isCancelled { throw CancellationError() }
            try? await Task.sleep(nanoseconds: 3_000_000_000)
            guard let raw = await evalString(scripts.extract),
                  let data = raw.data(using: .utf8),
                  let obj = try? JSONSerialization.jsonObject(with: data),
                  let dict = obj as? [String: Any] else {
                diag(phase: "EXTRACT", event: "poll",
                     status: "UNKNOWN", poll: poll, rows: -1,
                     candidates: -1, detail: "extract unreadable")
                continue
            }
            let count = (dict["count"] as? NSNumber)?.intValue ?? 0
            let rowText = dict["text"] as? String ?? ""
            let stop = dict["stop"] as? Bool ?? false
            if let h = dict["href"] as? String, !h.isEmpty { href = h }
            let candidate =
                (!rowText.isEmpty && (count > beforeCount || rowText != beforeLast)) ? rowText : ""
            if !candidate.isEmpty && candidate == lastText && !stop {
                stable += 1
                if stable >= 2 {
                    diag(phase: "EXTRACT", event: "poll",
                         status: "OK", outcome: "settled", poll: poll,
                         rows: count, candidates: 1,
                         stopVisible: stop, stable: stable,
                         submitted: true)
                    trace("EXTRACT", "reply ready")
                    return (candidate, href)
                }
            } else {
                stable = 0
            }
            diag(phase: "EXTRACT", event: "poll", status: "UNKNOWN",
                 outcome: "wait", poll: poll, rows: count,
                 candidates: candidate.isEmpty ? 0 : 1,
                 stopVisible: stop, stable: stable, submitted: true)
            if !candidate.isEmpty { lastText = candidate }
        }
        if !lastText.isEmpty {
            diag(phase: "EXTRACT", event: "phase_succeeded",
                 status: "UNKNOWN", outcome: "timeout",
                 submitted: true, detail: "polls exhausted, last text returned")
            return (lastText, href)
        }
        diag(phase: "EXTRACT", event: "phase_failed",
             status: "UNKNOWN", outcome: "submitted_unknown",
             submitted: true, detail: "extract timeout")
        throw WebSeatError.phaseFailed(
            phase: "EXTRACT", reason: "等待回复超时。", health: await healthSummary())
    }

    // MARK: - Generic-driver ask flow

    /// One site-candidate ask round (generic driver and the
    /// eight dedicated drivers), in the same six phases as the
    /// Claude flow, but every phase uses this seat's own script
    /// set formats — confirm reads blocks, extract reads
    /// candidates — driven by candidate blocks + the native
    /// picker. askGeneric stays as the verification entry name.
    public func askGeneric(
        question: String, target: String,
        onSubmitted: (() async -> Void)? = nil,
        marks: GenericAskMarks? = nil
    ) async throws -> GenericAskOutcome {
        return try await withActivation("askGeneric") {
        askingNow = true
        submittedUnknownAt = nil
        // 提问即真实需求：清内存回收标记，NAV 步
        // navigateForAsk 从 about:blank 导航回原站点。
        memoryRecycled = false
        lastUseAt = Date()
        defer { askingNow = false; lastUseAt = Date() }
        return try await askGate.run(owner: seat.seatId) {
            do {
                let result = try await self.askSiteLocked(
                    question: question, target: target,
                    onSubmitted: { [weak self] in
                    self?.submittedUnknownAt = Date()
                    await onSubmitted?()
                }, marks: marks)
                self.submittedUnknownAt = nil
                return result
            } catch {
                if self.submittedUnknownAt != nil {
                    self.submittedUnknownAt = Date()
                }
                await self.clearDraftAfterFailedAsk(error)
                throw error
            }
        }
        }
    }

    private func askSiteLocked(
        question: String, target: String,
        onSubmitted: (() async -> Void)? = nil,
        marks: GenericAskMarks? = nil
    ) async throws -> GenericAskOutcome {
        // A stored local pseudo-conversation target is a fresh
        // conversation, never a continuation href (333).
        let target = WebSeatVerifyPolicy.effectiveTarget(target)
        let want = (target == "new") ? resolved.homeURL.absoluteString : target
        let stamp = await navigateForAsk(target: target, want: want)
        diag(phase: "NAV", event: "phase_started", status: "UNKNOWN")
        // READY
        if await verifyPage(target: target, navStamp: stamp) == false {
            await reloadOrLoad(want: want)
            if await verifyPage(target: target, navStamp: stamp) == false {
                diag(phase: "READY", event: "phase_failed",
                     status: "FAILED", detail: "page not verified")
                throw WebSeatError.phaseFailed(
                    phase: "READY", reason: "页面未就绪（新文档/目标页/焦点校验未通过）。",
                    health: await healthSummary())
            }
        }
        diag(phase: "READY", event: "phase_succeeded", status: "OK")
        // Residual draft from a failed ask must not append to
        // this question (Funk 2026-12-19).
        await clearAnyResidualDraft()
        let beforeSnap = await extractCandidates()
        let before = beforeSnap?.candidates ?? []
        let beforeRows = beforeSnap?.rows ?? 0
        let beforeUsers = beforeSnap?.users ?? 0
        // Path at READY time (from the before snapshot's href):
        // a fresh conversation that moved off it after SEND is
        // one of the confirm signals.
        let beforePath = beforeSnap.flatMap { URL(string: $0.href)?.path } ?? ""
        // 354r pre-send StreamGenerate baseline (nil =
        // snapshot failed, fail-closed in policy).
        let beforeStreamGenerate = beforeSnap?.streamGenerate
        // TYPE
        let insertRaw = await evalString(scripts.insert(question: question))
        let insertDict: [String: Any] = {
            guard let raw = insertRaw, let data = raw.data(using: .utf8),
                  let obj = try? JSONSerialization.jsonObject(with: data),
                  let dict = obj as? [String: Any] else { return [:] }
            return dict
        }()
        // Mirror Android typeDiag: lengths/booleans only, no content.
        NSLog("WebSeatAsk: typeDiag typed=%d composer_len=%d send_disabled=%@ diag=%@",
              insertDict["typed"] as? Int ?? -1,
              insertDict["composer_len"] as? Int ?? -1,
              (insertDict["send_disabled"] as? Bool ?? true) ? "true" : "false",
              String(describing: insertDict["diag"] ?? "nil"))
        let insertOK = insertDict["ok"] as? Bool ?? false
        guard insertOK else {
            diag(phase: "TYPE", event: "phase_failed",
                 status: "FAILED", detail: "insert not ok")
            throw WebSeatError.phaseFailed(
                phase: "TYPE", reason: "输入问题失败（\(insertRaw ?? "nil")）。",
                health: await healthSummary())
        }
        // Register ownership only after insert readback ok:
        // a failed insert leaves no marker (GPT 328 re-review).
        setFailedAskDraft(question)
        if resolved.providerId == "gemini" {
            // 357 TYPE button inventory (mirror Android
            // TYPE_RESULT counts; detail local-only).
            let gd = insertDict["geminiDiag"]
                as? [String: Any] ?? [:]
            var typeDetail =
                "send_ready=\((insertDict["sendReady"] as? Bool) == true ? 1 : 0)"
            for key in WebSeatDiagPolicy.geminiDiagCountKeys {
                typeDetail += " \(key)="
                    + "\((gd[key] as? NSNumber)?.intValue ?? -1)"
            }
            diag(phase: "TYPE", event: "phase_succeeded",
                 status: "OK", outcome: "ok",
                 detail: typeDetail)
        }
        // SEND
        var clicked = false
        var sendTries = 0
        var lastSendResult: String?
        var lastSendCounts: [String: Int] = [:]
        for _ in 0..<10 {
            if Task.isCancelled { throw CancellationError() }
            let parsed = WebSeatDiagPolicy.parseSendResult(
                await evalString(scripts.send))
            lastSendResult = parsed.result
            if !parsed.counts.isEmpty { lastSendCounts = parsed.counts }
            if lastSendResult == "clicked" { clicked = true; break }
            sendTries += 1
            try? await Task.sleep(nanoseconds: 300_000_000)
        }
        if !clicked {
            let parsed = WebSeatDiagPolicy.parseSendResult(
                await evalString(scripts.sendEnter))
            lastSendResult = parsed.result
            if !parsed.counts.isEmpty { lastSendCounts = parsed.counts }
        }
        // SEND_RESULT mirror of Android: Gemini carries the
        // resync before/after + setText + last return counts;
        // other seats only tries/last result.
        var sendDetail = "tries=\(sendTries)"
            + " last_send_result="
            + "\(WebSeatDiagPolicy.sendResultCode(lastSendResult))"
        if resolved.providerId == "gemini" {
            for key in ["quill_reachable_before",
                        "quill_reachable_after",
                        "set_text_called", "set_text_ok"] {
                sendDetail += " \(key)=\(lastSendCounts[key] ?? 0)"
            }
            for key in WebSeatDiagPolicy.geminiDiagCountKeys {
                sendDetail += " \(key)="
                    + "\(lastSendCounts[key] ?? -1)"
            }
        }
        diag(phase: "SEND", event: "send_result",
             status: clicked ? "OK" : "FAILED",
             outcome: clicked ? "ok" : "fallback",
             detail: sendDetail)
        // CONFIRM — user rows grew, the path moved to the new
        // conversation, the composer cleared, or new candidate
        // blocks appeared (WebSeatAskPolicy.confirmOk).
        var confirmed = false
        var lastComposerPresent = false
        var lastComposerEmpty = false
        // 352 Gemini confirm evidence (mirror Android).
        var lastUsers = beforeUsers
        var lastUserMatch = false
        var lastGenerating = false
        var lastQlBlank = false
        var lastStreamGenerate = 0
        var lastComposerLen = -1
        var lastHook = -1
        var lastXhr = -1
        var lastXhrNative = -1
        var lastFetchTotal = -1
        var lastXhrOpenTotal = -1
        var retryAttempts = 0
        var lastConfirmState = GeminiConfirmPolicy.State.submitting
        var lastConfirmFresh = false
        if resolved.providerId == "gemini" {
            // 352 Gemini confirm/resend loop (extracted as
            // GeminiConfirmLoop for fake-host tests): strong
            // signal only, uncertain never resends, a fresh
            // snapshot immediately before every resend can
            // veto it, at most two resends (Enter, then send).
            let outcome = try await GeminiConfirmLoop.run(
                beforeUsers: beforeUsers,
                beforeStreamGenerate: beforeStreamGenerate,
                fetchSnapshot: {
                    GeminiConfirmLoop.parseSnapshot(
                        await self.evalString(
                            self.scripts.confirmFor(
                                question: question,
                                beforeUsers: beforeUsers)))
                },
                resend: { attempt in
                    if attempt == 0 {
                        _ = await self.evalString(
                            self.scripts.sendEnter)
                    } else {
                        _ = await self.evalString(
                            self.scripts.send)
                    }
                },
                sleep: {
                    if Task.isCancelled {
                        throw CancellationError()
                    }
                    try? await Task.sleep(
                        nanoseconds: 500_000_000)
                })
            confirmed = outcome.confirmed
            lastConfirmState = outcome.state
            lastConfirmFresh = outcome.lastFresh
            if let snapshot = outcome.lastSnapshot {
                lastComposerPresent = snapshot.composerPresent
                lastComposerEmpty = snapshot.composerEmpty
                lastUsers = snapshot.users
                lastUserMatch = snapshot.userMatch
                lastGenerating = snapshot.generating
                lastQlBlank = snapshot.qlBlank
                lastStreamGenerate = snapshot.streamGenerate
                lastComposerLen = snapshot.composerLen
                lastHook = snapshot.hook
                lastXhr = snapshot.xhr
                lastXhrNative = snapshot.xhrNative
                lastFetchTotal = snapshot.fetchTotal
                lastXhrOpenTotal = snapshot.xhrOpenTotal
            }
            retryAttempts = outcome.retries
            NSLog("WebSeatAsk: confirmLoop confirmed=%@ state=%d retries=%d users=%d beforeUsers=%d present=%@ empty=%@ userMatch=%@ generating=%@ fresh=%@",
                  confirmed ? "true" : "false",
                  lastConfirmState.rawValue, outcome.retries,
                  lastUsers, beforeUsers,
                  lastComposerPresent ? "true" : "false",
                  lastComposerEmpty ? "true" : "false",
                  lastUserMatch ? "true" : "false",
                  lastGenerating ? "true" : "false",
                  lastConfirmFresh ? "true" : "false")
        } else {
            // Non-Gemini seats keep the single confirm poll:
            // user rows grew / path moved / composer cleared
            // / blocks grew (WebSeatAskPolicy.confirmOk).
            var confirmPolls = 0
            while confirmPolls < 12 {
                if Task.isCancelled { throw CancellationError() }
                try? await Task.sleep(nanoseconds: 500_000_000)
                confirmPolls += 1
                guard let raw = await evalString(
                    scripts.confirmFor(
                        question: question,
                        beforeUsers: beforeUsers)),
                      let data = raw.data(using: .utf8),
                      let obj = try? JSONSerialization
                        .jsonObject(with: data),
                      let dict = obj as? [String: Any]
                else { lastConfirmFresh = false; continue }
                lastConfirmFresh = true
                lastComposerPresent =
                    dict["composerPresent"] as? Bool ?? false
                lastComposerEmpty =
                    dict["composerEmpty"] as? Bool ?? false
                lastUsers =
                    (dict["users"] as? NSNumber)?.intValue ?? 0
                lastUserMatch = dict["userMatch"] as? Bool ?? false
                lastGenerating =
                    dict["generating"] as? Bool ?? false
                lastQlBlank = dict["qlBlank"] as? Bool ?? false
                NSLog("WebSeatAsk: confirmPoll polls=%d users=%d beforeUsers=%d present=%@ empty=%@ userMatch=%@ generating=%@",
                      confirmPolls, lastUsers, beforeUsers,
                      lastComposerPresent ? "true" : "false",
                      lastComposerEmpty ? "true" : "false",
                      lastUserMatch ? "true" : "false",
                      lastGenerating ? "true" : "false")
                let path = dict["path"] as? String ?? ""
                let pathChanged = target == "new"
                    && !beforePath.isEmpty && !path.isEmpty
                    && path != beforePath
                if WebSeatAskPolicy.confirmOk(
                    beforeBlocks: before.count,
                    beforeUsers: beforeUsers,
                    blocks: (dict["blocks"] as? NSNumber)?
                        .intValue ?? 0,
                    users: lastUsers,
                    composerEmpty: lastComposerEmpty,
                    pathChanged: pathChanged) {
                    confirmed = true
                    break
                }
            }
        }
        guard confirmed else {
            diag(phase: "CONFIRM", event: "phase_failed",
                 status: "UNKNOWN", outcome: "submitted_unknown",
                 submitted: true,
                 detail: "send unconfirmed confirm_state=\(resolved.providerId == "gemini" ? lastConfirmState.rawValue : -1) users=\(lastUsers) before_users=\(beforeUsers) user_match=\(lastUserMatch ? 1 : 0) generating=\(lastGenerating ? 1 : 0) ql_blank=\(lastQlBlank ? 1 : 0) stream_generate=\(lastStreamGenerate) stream_generate_before=\(beforeStreamGenerate ?? -1) stream_generate_delta=\(beforeStreamGenerate.map { lastStreamGenerate - $0 } ?? -1) users_delta=\(lastUsers - beforeUsers) snapshot_fresh=\(lastConfirmFresh ? 1 : 0) composer_present=\(lastComposerPresent ? 1 : 0) composer_empty=\(lastComposerEmpty ? 1 : 0) composer_len=\(lastComposerLen) send_tries=\(sendTries) retry_attempts=\(retryAttempts) hook=\(lastHook) xhr=\(lastXhr) xhr_native=\(lastXhrNative) fetch_total=\(lastFetchTotal) xhr_open_total=\(lastXhrOpenTotal)")
            throw WebSeatError.phaseFailed(
                phase: "CONFIRM",
                reason: "发送未确认（无新用户行、网址未变、输入框未清空、无新消息块）。",
                health: await healthSummary())
        }
        diag(phase: "CONFIRM", event: "phase_succeeded",
             status: "OK", submitted: true,
             detail: "stream_generate=\(lastStreamGenerate) composer_len=\(lastComposerLen) send_tries=\(sendTries) retry_attempts=\(retryAttempts) hook=\(lastHook) xhr=\(lastXhr) xhr_native=\(lastXhrNative) fetch_total=\(lastFetchTotal) xhr_open_total=\(lastXhrOpenTotal)")
        setFailedAskDraft(nil)
        marks?.sendConfirmed = true
        await blurAfterSend()
        await onSubmitted?()
        // EXTRACT — pick the new reply from the candidates; only
        // a settled pick (same text across polls, no visible
        // stop) returns. A long empty streak with no stop is a
        // page-structure change (explicit failure); running out
        // of polls is timeout-unknown and never returns the
        // half-finished text (WebSeatAskPolicy.decide).
        let maxPolls = 300
        var lastPick: String? = nil
        var stable = 0
        var emptyStreak = 0
        var noProgressPolls = 0
        var lastProgressSig = ""
        var stallGate = WebSeatAskPolicy.StallRefreshGate()
        var href = want
        for poll in 1...maxPolls {
            if Task.isCancelled { throw CancellationError() }
            try? await Task.sleep(nanoseconds: 800_000_000)
            let snap = await extractCandidates()
            if let snap, !snap.href.isEmpty { href = snap.href }
            stallGate.observe(
                providerId: resolved.providerId, href: href)
            let pick = snap.flatMap {
                GenericReplyPicker.pickReply(
                    before: before, after: $0.candidates,
                    question: question,
                    beforeRows: beforeRows, afterRows: $0.rows)
            }
            let stop = snap?.stop ?? false
            if let pick {
                marks?.replyExtracted = true
                emptyStreak = 0
                if pick == lastPick && !stop {
                    stable += 1
                } else {
                    stable = 0
                }
                lastPick = pick
            } else {
                stable = 0
                // An unreadable page (snap nil) is not evidence
                // of a structure change; only a readable page
                // with no pick and no visible stop counts.
                if snap != nil && !(snap?.stopStrong ?? false) {
                    emptyStreak += 1
                } else if snap?.stopStrong == true {
                    emptyStreak = 0
                }
            }
            let progressSig = snap.map {
                WebSeatAskPolicy.progressSignature(
                    rows: $0.rows, users: $0.users,
                    anchors: $0.anchors,
                    candidateLengths:
                        $0.candidates.map { $0.count },
                    convBytes: $0.convBytes,
                    convHeaders: $0.convHeaders)
            } ?? ""
            noProgressPolls = WebSeatAskPolicy.noProgressPolls(
                pickEmpty: pick == nil,
                rows: snap?.rows ?? Int.max,
                beforeRows: beforeRows,
                signature: progressSig,
                lastSignature: lastProgressSig,
                current: noProgressPolls)
            if !progressSig.isEmpty {
                lastProgressSig = progressSig
            }
            let decision = WebSeatAskPolicy.decide(
                pickEmpty: pick == nil, stop: stop,
                stableCount: stable, emptyStreak: emptyStreak,
                poll: poll, maxPolls: maxPolls,
                structureEmptyPolls: snap?.emptyPolls ?? 20,
                stopStrong: snap?.stopStrong ?? false,
                noProgressPolls: noProgressPolls,
                stallPolls: snap?.stallPolls ?? Int.max)
            NSLog("WebSeatAsk: %@", WebSeatAskPolicy.extractDiag(
                poll: poll, rows: snap?.rows ?? -1,
                candidates: snap?.candidates.count ?? -1,
                lastCandidateLength: snap?.candidates.last?.count ?? 0,
                picked: pick != nil, stopVisible: stop,
                stable: stable, href: href, decision: decision,
                level: snap?.level ?? "", anchors: snap?.anchors ?? "") + " diag=\(snap?.diag ?? "") stopStrong=\(snap?.stopStrong ?? false) stopBtn=\(snap?.stopBtn ?? false) generatingSr=\(snap?.generatingSr ?? false) noProgress=\(noProgressPolls) net=\(snap?.net ?? "") sample=\(snap?.sample ?? "")")
            if poll % 5 == 0 || decision != .wait {
                diag(phase: "EXTRACT", event: "poll",
                     status: decision == .settled ? "OK" : "UNKNOWN",
                     outcome: decision == .settled ? "settled"
                        : decision == .structureChanged
                            ? "structure_changed"
                            : decision == .stalledNoAssistant
                                ? "stalled_no_assistant"
                            : decision == .timeoutUnknown
                                ? "submitted_unknown" : "wait",
                     poll: poll, rows: snap?.rows ?? -1,
                     candidates: snap?.candidates.count ?? -1,
                     stopVisible: stop, stable: stable,
                     submitted: true)
            }
            switch decision {
            case .settled:
                guard let pick else { continue }
                marks?.completionObserved = true
                return GenericAskOutcome(
                    text: pick, href: href,
                    sendConfirmed: true, extractOk: true,
                    completionOk: true)
            case .stalledNoAssistant:
                // 354r3 GPT B2: one refresh, never re-send,
                // and wait for the navigation verdict:
                // plant a nav token on the old document,
                // reload, then poll until the token is
                // gone on the same href with loading done.
                // Failure/timeout/old-document-alive marks
                // the gate and ends submitted_unknown with
                // the submitted state preserved.
                if stallGate.onStalled(
                    providerId: resolved.providerId,
                    href: href) == .refreshOnce {
                    noProgressPolls = 0
                    lastProgressSig = ""
                    emptyStreak = 0
                    NSLog("WebSeatAsk: extract stalled_no_assistant soft refresh once")
                    let stamp = "s\(Int(Date().timeIntervalSince1970 * 1000))-\(UUID().uuidString)"
                    let planted = await evalString(
                        WebSeatNavToken.script(stamp: stamp))
                    var navVerdict =
                        WebSeatAskPolicy.StallRefreshNavigation
                            .failed
                    if planted == "ok" {
                        await reloadOrLoad(want: href)
                        for navPoll in 1...25 {
                            if Task.isCancelled {
                                throw CancellationError()
                            }
                            try? await Task.sleep(
                                nanoseconds: 400_000_000)
                            let st = await probe()
                            navVerdict = WebSeatAskPolicy
                                .stallRefreshNavigation(
                                    tokenPresent:
                                        st?.navTok == stamp,
                                    hrefMatches:
                                        st?.href == href,
                                    loading: webView.isLoading,
                                    poll: navPoll,
                                    maxPolls: 25)
                            if navVerdict != .pending {
                                break
                            }
                        }
                    }
                    if navVerdict == .succeeded {
                        continue
                    }
                    stallGate.markNavigationFailed()
                    diag(phase: "EXTRACT",
                         event: "poll", status: "UNKNOWN",
                         outcome: "submitted_unknown",
                         poll: poll, rows: snap?.rows ?? -1,
                         submitted: true,
                         detail: "refresh_nav_failed=1")
                    throw WebSeatError.phaseFailed(
                        phase: "EXTRACT",
                        reason: "回复流未起来：软刷新导航失败/超时（stalled_no_assistant，结果未知，未重发）。",
                        health: await healthSummary())
                }
                throw WebSeatError.phaseFailed(
                    phase: "EXTRACT",
                    reason: "回复流未起来：无 assistant 行且页面无进展（stalled_no_assistant，结果未知）。",
                    health: await healthSummary())
            case .structureChanged:
                throw WebSeatError.phaseFailed(
                    phase: "EXTRACT",
                    reason: "页面结构变化：已确认提交但抽不到回复行。",
                    health: await healthSummary())
            case .timeoutUnknown:
                throw WebSeatError.phaseFailed(
                    phase: "EXTRACT",
                    reason: "等待回复超时（结果未知，未返回半成品）。",
                    health: await healthSummary())
            case .wait:
                continue
            }
        }
        // Unreachable: decide returns timeoutUnknown at maxPolls.
        throw WebSeatError.phaseFailed(
            phase: "EXTRACT",
            reason: "等待回复超时（结果未知，未返回半成品）。",
            health: await healthSummary())
    }

    /// The guided live-verification round: one real ask whose
    /// phase marks the engine records as the seat's three
    /// verification gates.
    public func runGenericVerification(
        question: String, marks: GenericAskMarks
    ) async throws -> GenericAskOutcome {
        try await askGeneric(question: question, target: "new", marks: marks)
    }

    private func extractCandidates() async
        -> (stop: Bool, candidates: [String], rows: Int, users: Int, href: String, level: String, anchors: String, diag: String, emptyPolls: Int, stopStrong: Bool, stopBtn: Bool, generatingSr: Bool, net: String, sample: String, stallPolls: Int, convBytes: Int, convHeaders: Int, streamGenerate: Int)? {
        guard let raw = await evalString(scripts.extract),
              let data = raw.data(using: .utf8),
              let obj = try? JSONSerialization.jsonObject(with: data),
              let dict = obj as? [String: Any] else { return nil }
        // 354r N3: sorted-key JSON (policy, tested).
        func sortedJson(_ value: Any?) -> String {
            WebSeatAskPolicy.sortedJson(value)
        }
        let netDict = dict["net"] as? [String: Any]
        return (
            stop: dict["stop"] as? Bool ?? false,
            candidates: dict["candidates"] as? [String] ?? [],
            rows: (dict["rows"] as? NSNumber)?.intValue ?? 0,
            users: (dict["users"] as? NSNumber)?.intValue ?? 0,
            href: dict["href"] as? String ?? "",
            level: dict["level"] as? String ?? "",
            anchors: sortedJson(dict["anchors"]),
            diag: sortedJson(dict["diag"]),
            emptyPolls: {
                let v = (dict["emptyPolls"] as? NSNumber)?.intValue ?? 20
                return v > 0 ? v : 20
            }(),
            stopStrong: dict["stopStrong"] as? Bool ?? false,
            stopBtn: dict["stopBtn"] as? Bool ?? false,
            generatingSr: dict["generatingSr"] as? Bool ?? false,
            net: sortedJson(dict["net"]),
            sample: sortedJson(dict["sample"]),
            stallPolls: {
                let v = (dict["stallPolls"] as? NSNumber)?
                    .intValue ?? Int.max
                return v > 0 ? v : Int.max
            }(),
            convBytes: (netDict?["convBytes"] as? NSNumber)?
                .intValue ?? 0,
            convHeaders: (netDict?["convHeaders"] as? NSNumber)?
                .intValue ?? 0,
            streamGenerate:
                (netDict?["streamGenerate"] as? NSNumber)?
                    .intValue ?? 0)
    }
}

/// Phase marks of a generic ask round, shared by reference so a
/// verification run can read the gates it reached even when a
/// later phase throws.
public final class GenericAskMarks: @unchecked Sendable {
    public var sendConfirmed = false
    public var replyExtracted = false
    public var completionObserved = false
    public init() {}
}

/// The outcome of a generic ask round: the reply plus which of
/// the three verification gates the round proved.
public struct GenericAskOutcome: Equatable, Sendable {
    public var text: String
    public var href: String
    public var sendConfirmed: Bool
    public var extractOk: Bool
    public var completionOk: Bool
}

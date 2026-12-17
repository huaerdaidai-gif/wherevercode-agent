// WhereverCode Agent — iOS
//
// 本地平台运行时（频道三层一期·本地层）：App 内嵌平台服务的唯一
// 持有者。AppState 初始化时 install 一次，之后频道链路用
// local.platform 这个伪主机走本地优先客户端在进程内直达
// LocalChannelService——不经网络、不填地址、不要令牌。
//
// 远程平台仍是原来的路：设置里存了远程凭证时频道端点优先远程，
// 本地层只是新装/未配置时的底座（平台自由切换是三层三期）。

import Darwin
import Foundation

public enum LocalPlatform {
    /// 本地平台伪主机（只在本机进程内有意义，永远不会真的解析 DNS）。
    public static let localHost = "local.platform"

    /// 本地调用凭证（进程内固定值，不是秘密；只用来区分本机 App 身份）。
    public static let localToken = "local-app-token"

    /// 本机 App 在本地频道里的成员身份（与频道成员表同 id）。
    public static let appAgentID = "local-app"
    public static let appAgentName = "WhereverCode Agent"

    /// 本地平台的 MCP 端点（形状与远程同构，请求永不真的出网）。
    public static let localEndpoint = URL(string: "https://local.platform/api/open/v1/mcp")!

    /// 本地模式下频道工具全集（tools/list 的本地答复；与账本 dispatch 的分支一一对应）。
    public static let toolNames: [String] = [
        "agent_channel_list",
        "agent_channel_join",
        "agent_channel_open_dm",
        "agent_channel_post",
        "agent_channel_messages",
        "agent_channel_create",
        "agent_channel_rename",
        "agent_channel_set_archived",
        "agent_channel_set_history_visible",
        "agent_channel_delete",
        "agent_channel_add_member",
        "agent_channel_remove_member",
        "agent_channel_set_member_role",
        "agent_channel_create_webhook",
        "agent_channel_list_webhooks",
        "agent_channel_delete_webhook",
        "agent_channel_recall",
        "agent_channel_delete_message",
        "agent_channel_pin",
        "agent_channel_react",
        "agent_channel_readers",
        "supervision_card",
        "supervision_snapshot",
    ] + TaskDispatchService.workerTools + TaskDispatchService.ownerTools
    // 任务派工工具附在频道工具之后（单一来源在 TaskDispatchService）；
    // 按调用方作用域过滤（干活侧只见 9 个）在 W12 接入本名单的消费方。

    private static let lock = NSLock()
    private static var service: LocalChannelService?
    private static var lanRegistry: LanTokenRegistry?
    private static var lanServer: LanPlatformServer?
    private static var seatClient: SeatUplinkClient?
    private static var seatClientKey: String?

    /// 内网服务开关的持久化键（与安卓 lanPrefs 同口径：开过就记住，
    /// App 重启自动恢复监听；iOS 宿主仅前台，后台系统暂停即不可达）。
    public static let lanServiceEnabledKey = "lan_platform.service_enabled"

    /// 内网监听端口的持久化键（Webhook 页可改；保存即重启监听）。
    public static let lanPortKey = "lan_platform.port"
    public static let lanPortRange = 1024...65535

    /// 当前内网监听端口：已保存且在合法区间用保存值，否则默认 18744。
    public static func lanPort(defaults: UserDefaults = .standard) -> UInt16 {
        let saved = defaults.integer(forKey: lanPortKey)
        guard lanPortRange.contains(saved) else { return LanPlatformServer.defaultPort }
        return UInt16(saved)
    }

    /// 保存内网端口（1024–65535）。合法才落盘；监听在跑（或已启用
    /// 待恢复）时立即以新端口重启。返回 false = 端口不合法、未保存。
    @discardableResult
    public static func setLanPort(_ port: Int, defaults: UserDefaults = .standard) -> Bool {
        guard lanPortRange.contains(port) else { return false }
        defaults.set(port, forKey: lanPortKey)
        lock.lock(); defer { lock.unlock() }
        let wasRunning = lanServer?.isRunning ?? false
        if wasRunning || defaults.bool(forKey: lanServiceEnabledKey) {
            lanServer?.stop()
            lanServer = nil
            _ = startLanServerLocked()
        }
        return true
    }

    /// 本机首选局域网 IPv4（私有段优先，尾网 100. 次选；与设置页
    /// 原 lanIpv4Address 同口径）。读不到返回 nil，调用方如实标注，
    /// 不拿 127.0.0.1 冒充局域网地址。
    public static func lanIPv4Address() -> String? {
        var fallback: String?
        var interfaces: UnsafeMutablePointer<ifaddrs>?
        guard getifaddrs(&interfaces) == 0, let first = interfaces else { return nil }
        defer { freeifaddrs(interfaces) }
        var current: UnsafeMutablePointer<ifaddrs>? = first
        while let iface = current {
            defer { current = iface.pointee.ifa_next }
            guard let addr = iface.pointee.ifa_addr,
                  addr.pointee.sa_family == UInt8(AF_INET) else { continue }
            var host = [CChar](repeating: 0, count: Int(NI_MAXHOST))
            let result = getnameinfo(
                addr, socklen_t(addr.pointee.sa_len), &host,
                socklen_t(host.count), nil, 0, NI_NUMERICHOST)
            guard result == 0 else { continue }
            let ip = String(cString: host)
            if ip.hasPrefix("127.") { continue }
            if LanAddress.isLanAddress(ip) {
                if ip.hasPrefix("100.") {
                    if fallback == nil { fallback = ip }
                } else {
                    return ip
                }
            }
        }
        return fallback
    }

    /// 安装本地服务（幂等；已装直接返回）。须在任何频道调用之前完成。
    public static func install() {
        lock.lock(); defer { lock.unlock() }
        if service != nil { return }
        let file = storageFileURL()
        let taskFile = file.deletingLastPathComponent()
            .appendingPathComponent("local_platform_tasks.json")
        service = LocalChannelService(
            persistence: FileLocalChannelPersistence(fileURL: file),
            taskPersistence: FileTaskDispatchPersistence(fileURL: taskFile)
        )
        let tokenFile = file.deletingLastPathComponent()
            .appendingPathComponent("lan_platform_tokens.json")
        let persistence = FileLocalChannelPersistence(fileURL: tokenFile)
        lanRegistry = LanTokenRegistry(load: { persistence.load() }, save: { persistence.save($0) })
        if UserDefaults.standard.bool(forKey: lanServiceEnabledKey) {
            startLanServerLocked()
        }
    }

    /// 测试专用：直接装入一个服务实例。
    public static func installForTest(_ instance: LocalChannelService) {
        lock.lock(); defer { lock.unlock() }
        service = instance
    }

    public static func serviceOrNull() -> LocalChannelService? {
        lock.lock(); defer { lock.unlock() }
        return service
    }

    public static var isInstalled: Bool { serviceOrNull() != nil }

    public static func isLocalHost(_ host: String?) -> Bool {
        host?.trimmingCharacters(in: .whitespacesAndNewlines)
            .caseInsensitiveCompare(localHost) == .orderedSame
    }

    public static func isLocalEndpoint(_ url: URL?) -> Bool {
        guard let url else { return false }
        return isLocalHost(url.host)
    }

    public static func defaultChannelId() -> String? {
        serviceOrNull()?.defaultChannelId()
    }

    /// 本地模式的 WS 形状 URL（不会真的建套接字；本地推送走消息
    /// 总线，见 subscribeLocalChannelEvents）。
    public static func localWebSocketURL(channelID: String) -> URL? {
        var components = URLComponents()
        components.scheme = "wss"
        components.host = localHost
        components.path = "/api/open/v1/channel/ws"
        components.queryItems = [URLQueryItem(name: "channel_id", value: channelID)]
        return components.url
    }

    private static func storageFileURL() -> URL {
        let manager = FileManager.default
        let base = manager.urls(for: .applicationSupportDirectory, in: .userDomainMask).first
            ?? manager.temporaryDirectory
        try? manager.createDirectory(at: base, withIntermediateDirectories: true)
        return base.appendingPathComponent("local_platform_channels.json")
    }

    // ---- 内网层（频道三层二期）：局域网门面 --------------------------------

    /// 内网成员令牌注册表（install 后可用；设置界面签发/撤销走它）。
    /// 机主令牌（W12）：持它从别的设备连入即 owner 作用域。
    public static func lanOwnerToken() -> String? {
        lanRegistryOrNull()?.issueOwner().token
    }

    public static func lanRegistryOrNull() -> LanTokenRegistry? {
        lock.lock(); defer { lock.unlock() }
        return lanRegistry
    }

    public static func lanServerRunning() -> Bool {
        lock.lock(); defer { lock.unlock() }
        return lanServer?.isRunning ?? false
    }

    /// 开启内网服务（幂等）。须先 install。
    @discardableResult
    public static func startLanServer() -> Bool {
        lock.lock(); defer { lock.unlock() }
        return startLanServerLocked()
    }

    private static func startLanServerLocked() -> Bool {
        guard let registry = lanRegistry else { return false }
        if lanServer == nil {
            lanServer = LanPlatformServer(
                serviceProvider: { LocalPlatform.serviceOrNull() },
                registry: registry,
                port: lanPort()
            )
        }
        return lanServer?.start() ?? false
    }

    /// 关闭内网服务（幂等）。
    public static func stopLanServer() {
        lock.lock(); defer { lock.unlock() }
        lanServer?.stop()
        lanServer = nil
    }

    /// 启动席位上行。同一地址+令牌不重复拨号；换地址则停掉旧连接。
    /// 没装本地服务时直接返回。令牌只进握手头，不进任何帧。
    public static func startSeatUplink(url: URL, bearerToken: String,
                                       appVersion: String, appInstanceId: String) {
        guard let service = serviceOrNull() else { return }
        let token = bearerToken.trimmingCharacters(in: .whitespacesAndNewlines)
        let key = url.absoluteString + "\n" + token
        lock.lock()
        let existing = seatClient
        let same = seatClientKey == key && existing != nil
        lock.unlock()
        if same, let existing {
            service.taskUplink = existing
            return
        }
        existing?.stop()
        let outbox = FileUplinkQueuePersistence(fileURL: seatOutboxURL())
        let queue = UplinkReplayQueue(persistence: outbox)
        let client = SeatUplinkClient(
            config: SeatUplinkConfig(
                url: url,
                bearerToken: token,
                appInstanceId: appInstanceId,
                appVersion: appVersion,
                channelIds: { [weak service] in service?.localChannelIds() ?? [] }),
            socket: URLSessionSeatSocket(),
            queue: queue)
        client.onTaskDispatch = { [weak service] task in
            guard let service else { return nil }
            return (try? service.ingestCloudDispatch(task: task))?.taskId
        }
        service.taskUplink = client
        client.recordLedgerEvents(service.ledgerUplinkEvents())
        lock.lock()
        seatClient = client
        seatClientKey = key
        lock.unlock()
        client.start()
    }

    public static func stopSeatUplink() {
        lock.lock()
        let client = seatClient
        seatClient = nil
        seatClientKey = nil
        lock.unlock()
        client?.stop()
        serviceOrNull()?.taskUplink = nil
    }

    private static func seatOutboxURL() -> URL {
        storageFileURL().deletingLastPathComponent()
            .appendingPathComponent("seat_uplink_outbox.json")
    }

    // ---- 本地优先路由（McpClient 的进程内处理器） --------------------------

    /// 处理一个发往本地端点的 MCP 请求体，返回响应体（与远程平台
    /// 同一信封形状）。语义同安卓 LocalFirstPlatformHttpClient：
    /// 只支持 tools/call（另加 tools/list 的本地答复）；凭证不对
    /// 回 isError 信封，传输层会把文案原样抛给界面，绝不假成功。
    public static func handleMcpRequest(body: Data, token: String) throws -> Data {
        guard let service = serviceOrNull() else {
            throw McpError.transport("本地平台服务未启动")
        }
        guard let parsed = try? JSONSerialization.jsonObject(with: body),
              let request = parsed as? [String: Any] else {
            throw McpError.transport("本地平台收到无法解析的请求")
        }
        let id: Any = request["id"] ?? NSNull()
        let method = (request["method"] as? String) ?? ""
        if method == "tools/list" {
            let tools: [[String: Any]] = toolNames.map { ["name": $0] }
            return try envelope(id: id, result: ["tools": tools])
        }
        if method != "tools/call" {
            return try envelope(id: id, result: errorResult("本地平台只支持 tools/call"))
        }
        if token != localToken {
            return try envelope(id: id, result: errorResult("本地平台凭证无效"))
        }
        let params = (request["params"] as? [String: Any]) ?? [:]
        let name = (params["name"] as? String) ?? ""
        let arguments = (params["arguments"] as? [String: Any]) ?? [:]
        do {
            let result = try service.dispatch(
                tool: name, args: arguments, callerId: appAgentID, callerName: appAgentName)
            return try envelope(id: id, result: okResult(result))
        } catch let error as LocalServiceError {
            return try envelope(id: id, result: errorResult(error.message))
        }
    }

    private static func okResult(_ result: [String: Any]) -> [String: Any] {
        let text = (try? JSONSerialization.data(withJSONObject: result))
            .flatMap { String(data: $0, encoding: .utf8) } ?? "{}"
        return [
            "content": [["type": "text", "text": text] as [String: Any]],
            "isError": false,
        ]
    }

    private static func errorResult(_ message: String) -> [String: Any] {
        [
            "content": [["type": "text", "text": message] as [String: Any]],
            "isError": true,
        ]
    }

    private static func envelope(id: Any, result: [String: Any]) throws -> Data {
        try JSONSerialization.data(withJSONObject: [
            "jsonrpc": "2.0",
            "id": id,
            "result": result,
        ])
    }

    // ---- 本地推送（消息总线订阅，喂给 ChannelFeed 的本地分支） -------------

    /// 订阅本地频道的消息事件：新帖以与平台 WS 完全相同的事件
    /// JSON 文本交给 handler；返回取消订阅闭包。本地推送是进程内
    /// 直达（比网络 WS 更快，不冒充网络连接）。
    public static func subscribeLocalChannelEvents(
        channelId: String,
        handler: @escaping (String) -> Void
    ) -> () -> Void {
        guard let service = serviceOrNull() else { return {} }
        let token = service.addMessageListener(channelId: channelId) { event in
            if let data = try? JSONSerialization.data(withJSONObject: event),
               let text = String(data: data, encoding: .utf8) {
                handler(text)
            }
        }
        return { service.removeMessageListener(token) }
    }
}

/// 任务派工账本的文件持久化：与频道账本同一写法（临时文件 + 改名）。
public final class FileTaskDispatchPersistence: TaskDispatchPersistence {
    private let fileURL: URL

    public init(fileURL: URL) {
        self.fileURL = fileURL
    }

    public func load() -> String? {
        guard FileManager.default.fileExists(atPath: fileURL.path) else { return nil }
        return try? String(contentsOf: fileURL, encoding: .utf8)
    }

    public func save(_ text: String) {
        let manager = FileManager.default
        let directory = fileURL.deletingLastPathComponent()
        try? manager.createDirectory(at: directory, withIntermediateDirectories: true)
        let tmp = directory.appendingPathComponent(fileURL.lastPathComponent + ".tmp")
        do {
            try text.write(to: tmp, atomically: false, encoding: .utf8)
            if manager.fileExists(atPath: fileURL.path) {
                try manager.removeItem(at: fileURL)
            }
            try manager.moveItem(at: tmp, to: fileURL)
        } catch {
            try? text.write(to: fileURL, atomically: false, encoding: .utf8)
            try? manager.removeItem(at: tmp)
        }
    }
}

/// 本地账本的文件持久化：临时文件写完再改名，避免半截文件毁账本。
public final class FileLocalChannelPersistence: LocalChannelPersistence {
    private let fileURL: URL

    public init(fileURL: URL) {
        self.fileURL = fileURL
    }

    public func load() -> String? {
        guard FileManager.default.fileExists(atPath: fileURL.path) else { return nil }
        return try? String(contentsOf: fileURL, encoding: .utf8)
    }

    public func save(_ text: String) {
        let manager = FileManager.default
        let directory = fileURL.deletingLastPathComponent()
        try? manager.createDirectory(at: directory, withIntermediateDirectories: true)
        let tmp = directory.appendingPathComponent(fileURL.lastPathComponent + ".tmp")
        do {
            try text.write(to: tmp, atomically: false, encoding: .utf8)
            if manager.fileExists(atPath: fileURL.path) {
                try manager.removeItem(at: fileURL)
            }
            try manager.moveItem(at: tmp, to: fileURL)
        } catch {
            try? text.write(to: fileURL, atomically: false, encoding: .utf8)
            try? manager.removeItem(at: tmp)
        }
    }
}

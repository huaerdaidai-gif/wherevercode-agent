import SwiftUI

/// 单聊中间区双端对齐口径（2026-12-13，见 docs/dm-middle-fold-chip-spec-20261213.md）。
///
/// 只管中间消息区的呈现决策，不碰顶栏、输入区、本机沙盒胶囊、任务中心
/// 独立按钮与频道：
/// - 不再出重复 working 任务卡，也不再常驻三按钮
///   （暂停任务 / 任务中心 / 交付成果）；一条用户消息只对应一轮回复。
/// - 过程收成一行「已处理 Ns ›」折叠，点开才看步骤。
/// - 结论正文直露，状态只做行内标签；working / P0 等内部字段永不外露
///   （未知状态宁可不显示，也不把原始字段贴给用户）。
/// - 交付成果做回复末尾文件芯片；底部小图标行只显示真支持的动作。
///
/// 与 Android DmMiddlePresentation.kt 同口径，改一处必须双端同步。
public enum DmMiddlePresentation {

    public enum BottomAction: String, CaseIterable, Equatable {
        case copy
        case feedback
        case readAloud
        case share
        case more

        public var label: String {
            switch self {
            case .copy: return "复制"
            case .feedback: return "反馈"
            case .readAloud: return "朗读"
            case .share: return "分享"
            case .more: return "更多"
            }
        }

        public var systemImage: String {
            switch self {
            case .copy: return "doc.on.doc"
            case .feedback: return "hand.thumbsup"
            case .readAloud: return "speaker.wave.2"
            case .share: return "square.and.arrow.up"
            case .more: return "ellipsis"
            }
        }
    }

    public struct ArtifactChip: Equatable {
        public let fileName: String
        public let kindLabel: String
        public init(fileName: String, kindLabel: String) {
            self.fileName = fileName
            self.kindLabel = kindLabel
        }
    }

    public struct Plan: Equatable {
        /// 折叠行文案；无过程步骤时为 nil（不显示折叠行）。
        public let foldLabel: String?
        /// 状态行内标签；未知/内部状态为 nil（不显示，绝不外露原值）。
        public let statusTag: String?
        /// 回复末尾文件芯片（已去重、保序）。
        public let artifactChips: [ArtifactChip]
        /// 底部小图标行动作（只含真支持的，按固定顺序）。
        public let bottomActions: [BottomAction]
        /// 中间区永不常驻三按钮。
        public let showResidentTaskButtons = false
        /// 中间区永不重复出 working 任务卡。
        public let showWorkingTaskCard = false
    }

    public static func plan(
        elapsedSeconds: Int,
        stepCount: Int,
        rawState: String?,
        artifactFileNames: [String],
        supportedActions: Set<BottomAction>
    ) -> Plan {
        Plan(
            foldLabel: foldLabel(elapsedSeconds: elapsedSeconds, stepCount: stepCount),
            statusTag: statusTag(rawState: rawState),
            artifactChips: artifactChips(fileNames: artifactFileNames),
            bottomActions: bottomActions(supported: supportedActions)
        )
    }

    /// 「已处理 Ns ›」；无步骤返回 nil。时长未知时只报步数，不编造秒数。
    public static func foldLabel(elapsedSeconds: Int, stepCount: Int) -> String? {
        guard stepCount > 0 else { return nil }
        guard elapsedSeconds > 0 else { return "已处理 \(stepCount) 步 ›" }
        let duration = elapsedSeconds < 60
            ? "\(elapsedSeconds)s"
            : "\(elapsedSeconds / 60)m \(elapsedSeconds % 60)s"
        return "已处理 \(duration) ›"
    }

    /// 内部状态 → 行内标签。只认已知状态；working 等内部词、优先级
    /// （P0…）一律不进文案，未知状态返回 nil 而不是原样外露。
    public static func statusTag(rawState: String?) -> String? {
        switch rawState?.trimmingCharacters(in: .whitespaces).lowercased() {
        case "working", "running", "claimed", "in_progress", "executing":
            return "进行中"
        case "queued", "pending", "pending_claim":
            return "排队中"
        case "paused":
            return "已暂停"
        case "reviewing", "in_review":
            return "审查中"
        case "completed", "done", "approved":
            return "已完成"
        case "failed", "error":
            return "失败"
        case "cancelled", "canceled":
            return "已取消"
        case "empty":
            return "空响应"
        case "stopped":
            return "已停止"
        case "goal_changed":
            return "已改目标"
        default:
            return nil
        }
    }

    /// 成果文件芯片：取文件名、去空、去重、保序，并给出粗粒度类型标签。
    public static func artifactChips(fileNames: [String]) -> [ArtifactChip] {
        var seen = Set<String>()
        var chips: [ArtifactChip] = []
        for raw in fileNames {
            let name = raw
                .trimmingCharacters(in: .whitespaces)
                .split(separator: "/").last.map(String.init) ?? ""
            let base = name.split(separator: "\\").last.map(String.init) ?? name
            guard !base.isEmpty, seen.insert(base).inserted else { continue }
            chips.append(ArtifactChip(fileName: base, kindLabel: kindLabel(fileName: base)))
        }
        return chips
    }

    private static func kindLabel(fileName: String) -> String {
        switch (fileName.split(separator: ".").last.map(String.init) ?? "").lowercased() {
        case "md", "txt", "pdf", "doc", "docx": return "文档"
        case "html", "htm": return "网页"
        case "png", "jpg", "jpeg", "webp", "gif": return "图片"
        case "csv", "xls", "xlsx": return "表格"
        case "kt", "swift", "py", "js", "ts", "json": return "代码"
        default: return "文件"
        }
    }

    /// 底部动作固定顺序：复制 / 反馈 / 朗读 / 分享 / 更多；不支持的不显示。
    public static func bottomActions(supported: Set<BottomAction>) -> [BottomAction] {
        BottomAction.allCases.filter { supported.contains($0) }
    }

    /// 从结论/成果文本里提取成果文件名（任务 result 无结构化附件字段
    /// 时用）。只认已知扩展名，去重保序，不把普通词当文件。
    public static func artifactFileNames(in text: String?) -> [String] {
        guard let text, !text.isEmpty else { return [] }
        let pattern = "[\\w\\-./\\\\]+\\.(?:md|txt|pdf|docx?|html?|png|jpe?g|webp|gif|csv|xlsx?|kt|swift|py|js|ts|json)"
        guard let regex = try? NSRegularExpression(pattern: pattern, options: [.caseInsensitive]) else {
            return []
        }
        let range = NSRange(text.startIndex..., in: text)
        let names = regex.matches(in: text, range: range).compactMap { match -> String? in
            guard let r = Range(match.range, in: text) else { return nil }
            return String(text[r])
        }
        return artifactChips(fileNames: names).map(\.fileName)
    }

    /// 一问一答去重：同一轮次（turnId）只保留第一张卡；同一任务
    /// （taskId 非空）跨轮次也只保留第一张，避免重复 working 卡刷屏。
    public static func dedupeTurnCards<T>(
        _ items: [T],
        turnId: (T) -> String,
        taskId: (T) -> String?
    ) -> [T] {
        var seenTurns = Set<String>()
        var seenTasks = Set<String>()
        return items.filter { item in
            let turn = turnId(item)
            let task = taskId(item).flatMap { $0.isEmpty ? nil : $0 }
            if seenTurns.contains(turn) { return false }
            if let task, seenTasks.contains(task) { return false }
            seenTurns.insert(turn)
            if let task { seenTasks.insert(task) }
            return true
        }
    }
    // ---- muse4 GPT 呈现叠加（2026-12-13 merge）----

    /// 内部任务状态 → 行内标签。未知/空状态返回 nil（不外露原值）。
    public static func statusLabel(state: String?, isPaused: Bool = false) -> String? {
        if isPaused { return "已暂停" }
        switch (state ?? "").lowercased() {
        case "queued", "pending", "waiting": return "等待中"
        case "working", "running", "claimed", "in_progress": return "进行中"
        case "completed", "complete", "done", "succeeded": return "已完成"
        case "failed", "error": return "失败"
        case "cancelled", "canceled", "stopped": return "已停止"
        case "paused": return "已暂停"
        default: return nil
        }
    }

    /// 过程折叠行文案：「已处理 Ns ›」（满分钟写 Mm Ss）。负数/未知不显示。
    public static func processLabel(elapsedSeconds: Int64?) -> String? {
        guard let elapsedSeconds, elapsedSeconds >= 0 else { return nil }
        if elapsedSeconds < 60 { return "已处理 \(elapsedSeconds)s ›" }
        return "已处理 \(elapsedSeconds / 60)m \(elapsedSeconds % 60)s ›"
    }

    /// 本轮耗时：用户消息 → 回复消息的时间差（秒）；倒挂/缺失返回 nil。
    public static func elapsedSeconds(userAt: Int64?, replyAt: Int64) -> Int64? {
        guard let userAt, replyAt >= userAt else { return nil }
        return replyAt - userAt
    }

    /// 展开过程折叠后看到的步骤：只写真实状态，不编造工具步骤。
    public static func processSteps(state: String?, isPaused: Bool = false) -> [String] {
        switch statusLabel(state: state, isPaused: isPaused) {
        case "已完成": return ["已发送", "对方已回复"]
        case "进行中": return ["已发送", "正在处理"]
        case "等待中": return ["已发送", "等待处理"]
        case "已暂停": return ["已发送", "已暂停"]
        case "已停止": return ["已发送", "已停止"]
        case "失败": return ["已发送", "处理失败"]
        default: return ["已发送"]
        }
    }

    /// 一问一答去重：同 taskId 且内容相同的后续回复丢弃；无 user 消息
    /// 相隔的连续同内容回复也只留一条。去重按轮次清理：新 user 轮次
    /// 重置 seen 集合，跨轮（中间有 user）的相同回复保留——同 taskId
    /// 跨轮相同回复也不丢。
    public static func deduplicated(_ messages: [ConversationMessage]) -> [ConversationMessage] {
        var seenTaskReply: Set<String> = []
        var lastKeptReply: String? = nil
        var out: [ConversationMessage] = []
        for message in messages {
            if message.role == "user" {
                seenTaskReply.removeAll()
                lastKeptReply = nil
                out.append(message)
                continue
            }
            let body = message.content.trimmingCharacters(in: .whitespacesAndNewlines)
            if message.role == "assistant", !body.isEmpty {
                if let taskId = message.taskId, !taskId.isEmpty {
                    let key = taskId + "\u{1}" + body
                    if seenTaskReply.contains(key) { continue }
                    seenTaskReply.insert(key)
                } else if body == lastKeptReply {
                    continue
                }
                lastKeptReply = body
            }
            out.append(message)
        }
        return out
    }

    /// 回复正文里提及的交付文件名（芯片）：已知扩展名、去重、保序、上限 6。
    public static func fileChips(in content: String) -> [String] {
        let pattern = "[A-Za-z0-9_\\-一-鿿]+(?:\\.[A-Za-z0-9]+)?\\.(?:pdf|docx?|xlsx?|pptx?|md|txt|csv|json|zip|png|jpe?g|gif|webp|mp3|mp4|swift|kt|py|js|ts|html|css)\\b"
        guard let regex = try? NSRegularExpression(pattern: pattern, options: [.caseInsensitive]) else {
            return []
        }
        let range = NSRange(content.startIndex..., in: content)
        var seen: Set<String> = []
        var chips: [String] = []
        for match in regex.matches(in: content, range: range) {
            guard let r = Range(match.range, in: content) else { continue }
            let name = String(content[r])
            let key = name.lowercased()
            if seen.contains(key) { continue }
            seen.insert(key)
            chips.append(name)
            if chips.count >= 6 { break }
        }
        return chips
    }
}

/// 折叠行：点按切换步骤区显隐；文案来自 `DmMiddlePresentation.foldLabel`。
public struct DmFoldRow<Steps: View>: View {
    public let label: String
    @State private var expanded = false
    private let steps: () -> Steps

    public init(label: String, @ViewBuilder steps: @escaping () -> Steps) {
        self.label = label
        self.steps = steps
    }

    public var body: some View {
        VStack(alignment: .leading, spacing: 6) {
            Button {
                expanded.toggle()
            } label: {
                Text(expanded ? label.replacingOccurrences(of: "›", with: "⌄") : label)
                    .font(.system(size: 12))
                    .foregroundStyle(.secondary)
            }
            .buttonStyle(.plain)
            .accessibilityLabel(expanded ? "收起处理过程" : "展开处理过程")
            if expanded {
                steps()
            }
        }
    }
}

/// 回复末尾文件芯片行；无芯片时不占位。
public struct DmArtifactChipRow: View {
    public let chips: [DmMiddlePresentation.ArtifactChip]
    public let onOpen: (String) -> Void

    public init(
        chips: [DmMiddlePresentation.ArtifactChip],
        onOpen: @escaping (String) -> Void
    ) {
        self.chips = chips
        self.onOpen = onOpen
    }

    public var body: some View {
        if !chips.isEmpty {
            HStack(spacing: 6) {
                ForEach(chips, id: \.fileName) { chip in
                    Button {
                        onOpen(chip.fileName)
                    } label: {
                        Text("\(chip.kindLabel) · \(chip.fileName)")
                            .font(.system(size: 11))
                            .foregroundStyle(.secondary)
                            .padding(.horizontal, 10)
                            .padding(.vertical, 5)
                            .background(Color.secondary.opacity(0.12), in: Capsule())
                    }
                    .buttonStyle(.plain)
                    .accessibilityLabel("打开成果文件 \(chip.fileName)")
                }
            }
        }
    }
}

/// 底部小图标行；只渲染传入的（已过滤支持集的）动作。
public struct DmBottomActionRow: View {
    public let actions: [DmMiddlePresentation.BottomAction]
    public let onAction: (DmMiddlePresentation.BottomAction) -> Void

    public init(
        actions: [DmMiddlePresentation.BottomAction],
        onAction: @escaping (DmMiddlePresentation.BottomAction) -> Void
    ) {
        self.actions = actions
        self.onAction = onAction
    }

    public var body: some View {
        if !actions.isEmpty {
            HStack(spacing: 14) {
                ForEach(actions, id: \.rawValue) { action in
                    Button {
                        onAction(action)
                    } label: {
                        Image(systemName: action.systemImage)
                            .font(.system(size: 13))
                            .foregroundStyle(.secondary)
                    }
                    .buttonStyle(.plain)
                    .accessibilityLabel(action.label)
                }
            }
        }
    }
}

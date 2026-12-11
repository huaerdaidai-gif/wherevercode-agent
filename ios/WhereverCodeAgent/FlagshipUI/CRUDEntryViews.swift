// WhereverCode Agent — iOS
//
// 271 增删改可见入口：频道 / 私聊 / 席位的增删改不再只藏在长按
// 菜单、管理页深处或滑动手势里（270 真机反馈：私聊归档、频道
// 归档/删除不好用）。主流软件做法：每行右侧常驻「…」菜单按钮
// （44pt 命中区），归档/管理/删除一眼可见；删除一律二次确认，
// 频道删除仅 owner 可执行，非 owner 点到时明确说明而不是把入口
// 藏掉。纯规则与 UI 分离，供单测断言。私聊关闭走服务端删除优先：
// 服务端成功后才移除本地行并刷新列表，失败保留并报错。频道删除
// 确认文案按当前真实角色动态生成，非 owner 不承诺可删除。

import SwiftUI

public enum CRUDTargetKind: String, CaseIterable {
    case channel
    case directMessage
    case seat
}

public enum CRUDEntryRules {
    /// 新建入口文案（顶栏「＋ 新建」菜单与空态共用口径）。
    public static func createLabel(_ kind: CRUDTargetKind) -> String {
        switch kind {
        case .channel: return "新建频道"
        case .directMessage: return "发起私聊"
        case .seat: return "添加席位"
        }
    }

    public static func manageLabel(_ kind: CRUDTargetKind) -> String {
        switch kind {
        case .channel: return "管理频道"
        case .directMessage: return "私聊设置"
        case .seat: return "管理席位"
        }
    }

    public static func deleteLabel(_ kind: CRUDTargetKind) -> String {
        switch kind {
        case .channel: return "删除频道"
        case .directMessage: return "关闭私聊"
        case .seat: return "删除席位"
        }
    }

    /// 行内「…」菜单里常驻可见的动作（顺序即展示顺序）。
    /// 频道删除对所有角色都可见：owner 点了走二次确认，非 owner
    /// 点了得到明确说明——入口可见、权限由服务端二次校验。
    public static func visibleRowActions(
        _ kind: CRUDTargetKind, isArchived: Bool
    ) -> [String] {
        switch kind {
        case .channel:
            return [
                ChannelManagementRules.archiveLabel(isArchived: isArchived, isDM: false),
                manageLabel(kind),
                deleteLabel(kind),
            ]
        case .directMessage:
            return [
                ChannelManagementRules.archiveLabel(isArchived: isArchived, isDM: true),
                manageLabel(kind),
                deleteLabel(kind),
            ]
        case .seat:
            return [manageLabel(kind), deleteLabel(kind)]
        }
    }

    /// 删除/关闭一律二次确认（不可撤销或会清登录态）。
    public static func deleteRequiresConfirmation(_ kind: CRUDTargetKind) -> Bool {
        true
    }

    /// 二次确认串（安全升级）：须与频道 id 完全一致服务端才删。
    public static func channelDeleteConfirmMatches(
        channelID: String, confirmChannelID: String?
    ) -> Bool {
        !channelID.isEmpty && confirmChannelID == channelID
    }

    /// 机主就是 owner：App 本机机主身份删频道放行 owner 门，
    /// 本地频道直接删本地记录，云端频道也不被角色查不到挡住；
    /// 非机主身份仍仅频道 owner 可删。
    public static func canDeleteChannel(
        myRole: String?, isLocal: Bool = false, isMachineOwner: Bool = false
    ) -> Bool {
        isMachineOwner || isLocal
            || ChannelManagementRules.canDeleteChannel(myRole: myRole)
    }

    /// 非 owner 点「删除频道」时的说明（入口不藏、话说清楚）。
    public static func channelDeleteDeniedHint(
        myRole: String?, isLocal: Bool = false, isMachineOwner: Bool = false
    ) -> String {
        if isLocal {
            return "这是本地频道，删除只清本机记录，删除无法撤销。"
        }
        if isMachineOwner {
            return "机主可删除云端频道，删除无法撤销，连同消息与成员记录一起删除。"
        }
        if canDeleteChannel(myRole: myRole) {
            return "删除无法撤销。仅频道 owner 有权限，服务端将验证权限。"
        }
        return "只有频道 owner 能删除这个频道。你可以归档它，或请 owner 在频道管理里删除。"
    }

    /// 删除确认弹窗文案必须按当前用户在该频道的真实角色动态生成，
    /// 不能硬编码 owner：非 owner 看到的是无权限说明而非删除承诺。
    public static func channelDeleteConfirmationHint(
        myRole: String?, isLocal: Bool = false, isMachineOwner: Bool = false
    ) -> String {
        channelDeleteDeniedHint(
            myRole: myRole, isLocal: isLocal, isMachineOwner: isMachineOwner)
    }

    /// 点「删除频道」后的决策：机主/owner 进二次确认，其余只给说明。
    public static func channelDeleteDecision(
        myRole: String?, isLocal: Bool = false, isMachineOwner: Bool = false
    ) -> ChannelDeleteDecision {
        if canDeleteChannel(
            myRole: myRole, isLocal: isLocal, isMachineOwner: isMachineOwner) {
            return .confirm(hint: channelDeleteConfirmationHint(
                myRole: myRole, isLocal: isLocal, isMachineOwner: isMachineOwner))
        }
        return .denied(hint: channelDeleteDeniedHint(
            myRole: myRole, isLocal: isLocal, isMachineOwner: isMachineOwner))
    }

    /// 关闭私聊的确认说明：走服务端删除（持久化），不是只从本地
    /// 列表移除；想保留消息应改用归档。
    public static func directMessageCloseHint() -> String {
        "将调用服务端删除这个私聊，删除无法撤销，重启或重新拉取后不会再出现。想保留消息以后看，请改用归档私聊。"
    }

    /// 席位行内「…」菜单常驻动作（管理页与 Agent 页共用同一口径）。
    public static func seatRowMenuLabels() -> [String] {
        visibleRowActions(.seat, isArchived: false)
    }
}

/// 频道删除决策（纯值，供行为测试断言 owner/非 owner 分流）。
public enum ChannelDeleteDecision: Equatable {
    case confirm(hint: String)
    case denied(hint: String)
}

/// 关闭私聊的副作用顺序：先服务端删除，成功后才移除本地行并刷新
/// 服务端列表；服务端失败时抛错，本地行保留、不刷新、不假装成功。
public enum CRUDDirectMessageCloseFlow {
    public static func run(
        serverDelete: () async throws -> Void,
        removeLocal: () -> Void,
        refresh: () async -> Void
    ) async throws {
        try await serverDelete()
        removeLocal()
        await refresh()
    }
}

/// 行内增删改菜单的一项。
public struct CRUDMenuAction: Identifiable {
    public let id: String
    public let label: String
    public let systemImage: String
    public let isDestructive: Bool
    public let action: () -> Void

    public init(
        id: String, label: String, systemImage: String,
        isDestructive: Bool = false, action: @escaping () -> Void
    ) {
        self.id = id
        self.label = label
        self.systemImage = systemImage
        self.isDestructive = isDestructive
        self.action = action
    }
}

/// 每行右侧常驻的「…」增删改入口（主流软件做法），不依赖长按/滑动发现。
public struct CRUDRowMenuButton: View {
    public let actions: [CRUDMenuAction]
    public let accessibilityIdentifier: String

    public init(actions: [CRUDMenuAction], accessibilityIdentifier: String) {
        self.actions = actions
        self.accessibilityIdentifier = accessibilityIdentifier
    }

    public var body: some View {
        Menu {
            ForEach(actions) { item in
                Button(role: item.isDestructive ? .destructive : nil) {
                    item.action()
                } label: {
                    Label(item.label, systemImage: item.systemImage)
                }
            }
        } label: {
            Image(systemName: "ellipsis.circle")
                .font(.system(size: 20))
                .foregroundStyle(.secondary)
                .frame(width: 44, height: 44)
                .contentShape(Rectangle())
        }
        .accessibilityIdentifier(accessibilityIdentifier)
        .accessibilityLabel("更多操作")
    }
}

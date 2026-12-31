// WhereverCode Agent — iOS
//
// 单席位监督卡（定稿设计：GPT 信息架构 + 图形化卡面）。
// 图形优先：左侧色条 + 在场点 + 状态药丸 + 进度新鲜度条 + 租约倒计时条，
// 扫一眼就知道谁停摆、谁租约将尽；文字只作补充。
// - 停摆（>300 秒无进度）红，租约将尽（<600 秒）橙；
// - 新鲜度条是「距上次进度的时间」派生量，不是完成百分比（平台无此数据源）；
// - 无当前任务显示空态；本视图只渲染模型，取数失败由外层显示真实错误。

import SwiftUI

public extension SupervisorSeatState {
    /// 状态色：与安卓端同一套语义色。
    var color: Color {
        switch self {
        case .stalled: return Color.red
        case .leaseExpiring: return Color.orange
        case .working: return Color.green
        case .reviewing: return Color.blue
        case .needsDecision: return Color(red: 0.85, green: 0.55, blue: 0.0)
        case .queued: return Color.purple
        case .idle: return Color.gray
        }
    }
}

public struct SupervisorSeatCardView: View {
    public let seat: SupervisorSeat
    public let liveActivity: SupervisionLiveFeedItem?
    private let onOpenTask: (String) -> Void
    private let now: Date

    public init(
        seat: SupervisorSeat,
        liveActivity: SupervisionLiveFeedItem? = nil,
        now: Date = Date(),
        onOpenTask: @escaping (String) -> Void = { _ in }
    ) {
        self.seat = seat
        self.liveActivity = liveActivity
        self.now = now
        self.onOpenTask = onOpenTask
    }

    public var body: some View {
        HStack(spacing: 10) {
            RoundedRectangle(cornerRadius: 2)
                .fill(seat.displayState.color)
                .frame(width: 4)

            VStack(alignment: .leading, spacing: 7) {
                header
                roundOverlay
                liveActivityBanner
                if let task = seat.currentTask {
                    taskBlock(task)
                } else {
                    Text(seat.taskTimeline.first.map {
                        "最近单 · \($0.title.isEmpty ? $0.id : $0.title) · \($0.state)"
                    } ?? "当前无任务")
                        .font(.caption)
                        .foregroundStyle(.secondary)
                        .frame(maxWidth: .infinity, alignment: .leading)
                        .padding(.vertical, 6)
                        .padding(.horizontal, 8)
                        .background(Color(red: 0.97, green: 0.97, blue: 0.96), in: RoundedRectangle(cornerRadius: 8))
                }
                footer
            }
        }
        .padding(12)
        .background(Color.white, in: RoundedRectangle(cornerRadius: 12))
        .overlay(
            RoundedRectangle(cornerRadius: 12)
                .stroke(seat.displayState == .stalled ? Color.red : Color(red: 0.90, green: 0.89, blue: 0.87),
                        lineWidth: seat.displayState == .stalled ? 1.5 : 1)
        )
    }

    private var header: some View {
        HStack(spacing: 6) {
            Circle()
                .fill(presenceColor)
                .frame(width: 8, height: 8)
            Text(seat.name)
                .font(.system(size: 14, weight: .semibold))
                .lineLimit(1)
            Spacer()
            Text(seat.stalledText ?? seat.displayState.label)
                .font(.caption2.weight(.bold))
                .foregroundStyle(seat.displayState.color)
                .padding(.horizontal, 8)
                .padding(.vertical, 3)
                .background(seat.displayState.color.opacity(0.12), in: Capsule())
        }
    }

    private var presenceColor: Color {
        switch seat.presenceState {
        case "online": return Color.green
        case "background": return Color.orange
        default: return Color.gray.opacity(0.5)
        }
    }

    @ViewBuilder
    private var roundOverlay: some View {
        if let state = SupervisorTurnMapping.label(seat.displayTurnState) {
            HStack(spacing: 6) {
                Text("轮次 · \(state)")
                    .font(.caption2.weight(.semibold))
                    .foregroundStyle(.primary)
                if let stage = seat.displayStage, !stage.isEmpty {
                    Text("阶段 · \(stage)")
                        .font(.caption2)
                        .foregroundStyle(.secondary)
                        .lineLimit(1)
                }
                if seat.turnPaused { Text("已暂停").font(.caption2).foregroundStyle(.secondary) }
                if seat.turnStale { Text("轮次报告滞后").font(.caption2).foregroundStyle(.orange) }
                Spacer(minLength: 0)
            }
        }
    }

    @ViewBuilder
    private var liveActivityBanner: some View {
        if let doingText = seat.liveDoingText(liveItem: liveActivity) {
            HStack(spacing: 6) {
                Circle()
                    .fill(Color.green)
                    .frame(width: 6, height: 6)
                Text("正在做：\(doingText)")
                    .font(.caption2.weight(.medium))
                    .foregroundStyle(Color(red: 0.07, green: 0.45, blue: 0.20))
                    .lineLimit(2)
                Spacer(minLength: 0)
            }
            .padding(.horizontal, 8)
            .padding(.vertical, 5)
            .background(Color(red: 0.91, green: 0.96, blue: 0.91), in: RoundedRectangle(cornerRadius: 6))
        } else if seat.isUnreported(liveItem: liveActivity) {
            HStack(spacing: 6) {
                Circle()
                    .fill(Color(red: 0.69, green: 0.38, blue: 0.0))
                    .frame(width: 6, height: 6)
                Text("无汇报 · 席位未上报进度")
                    .font(.caption2.weight(.medium))
                    .foregroundStyle(Color(red: 0.69, green: 0.38, blue: 0.0))
                    .lineLimit(1)
                Spacer(minLength: 0)
            }
            .padding(.horizontal, 8)
            .padding(.vertical, 5)
            .background(Color(red: 1.0, green: 0.97, blue: 0.88), in: RoundedRectangle(cornerRadius: 6))
        }
    }

    @ViewBuilder
    private func taskBlock(_ task: SupervisorCurrentTask) -> some View {
        VStack(alignment: .leading, spacing: 5) {
            Button {
                onOpenTask(task.id)
            } label: {
                HStack {
                    Text(task.title.isEmpty ? "未命名任务" : task.title)
                        .font(.system(size: 13))
                        .lineLimit(1)
                    Spacer(minLength: 4)
                    Image(systemName: "arrow.up.right")
                        .font(.caption2.weight(.semibold))
                }
                .frame(maxWidth: .infinity, alignment: .leading)
                .contentShape(Rectangle())
            }
            .buttonStyle(.borderless)
            .accessibilityLabel("打开任务详情：\(task.title.isEmpty ? "未命名任务" : task.title)")

            if let percent = seat.verifiedProgressPercent,
               let done = seat.stepsDone,
               let total = seat.stepsTotal {
                HStack(spacing: 6) {
                    SupervisorBar(fraction: Double(percent) / 100, color: seat.stalled ? Color.red : Color.green)
                    Text("\(done)/\(total) 步 · \(percent)%")
                        .font(.caption2.weight(.semibold))
                        .foregroundStyle(seat.stalled ? Color.red : .secondary)
                        .lineLimit(1)
                }
                if let step = seat.currentStep, !step.isEmpty {
                    Text("当前步骤 · \(step)")
                        .font(.caption2)
                        .foregroundStyle(.secondary)
                        .lineLimit(2)
                }
            } else {
                Text("阶段 · \(seat.displayStage ?? "—") · 最后活动 \(SupervisorTime.minutesAgo(seat.turnLastActivityAt ?? task.lastProgressAt ?? seat.lastActionAt, now: now))")
                    .font(.caption2)
                    .foregroundStyle(.secondary)
                    .lineLimit(2)
            }

            if let message = seat.progressMessage, !message.isEmpty {
                Text("进度说明 · \(message)")
                    .font(.caption2)
                    .foregroundStyle(.secondary)
                    .lineLimit(3)
            }

            if let lastProgressAt = task.lastProgressAt {
                Text("最后进度 \(SupervisorTime.minutesAgo(lastProgressAt, now: now))")
                    .font(.caption2)
                    .foregroundStyle(seat.stalled ? Color.red : .secondary)
            }
            if let leaseExpiresAt = task.leaseExpiresAt {
                Text("租约剩余 \(SupervisorTime.countdown(leaseExpiresAt.timeIntervalSince(now)))")
                    .font(.caption2.weight(.semibold))
                    .foregroundStyle(seat.leaseExpiring ? Color.orange : .secondary)
            }
        }
    }

    private var leaseBarColor: Color {
        if seat.stalled { return Color.red }
        if seat.leaseExpiring { return Color.orange }
        return Color.green
    }

    private var footer: some View {
        VStack(alignment: .leading, spacing: 4) {
            let extra = [
                seat.reviewerText.map { "审查人 \($0)" },
                seat.latestDeliveryText.map { "最近交付 \($0)" },
                seat.anomalyText.map { "异常 \($0)" },
                seat.quotaText.map { "额度 \($0)" },
                seat.wakeMethod.map { "唤醒 \($0)" },
            ].compactMap { $0 }.joined(separator: " · ")
            if !extra.isEmpty {
                Text(extra).font(.caption2).foregroundStyle(.secondary)
            }
        HStack(spacing: 6) {
            Text("在场：\(SupervisorTime.minutesAgo(seat.lastActionAt, now: now))")
                .font(.caption2)
                .foregroundStyle(.secondary)
            Spacer()
            Text("排队 \(seat.taskCounts.queuedWork) · 待审 \(seat.taskCounts.pendingReview) · 僵尸 \(seat.taskCounts.zombieSubtask) · 在办 \(seat.taskCounts.inProgress) · 待决 \(seat.taskCounts.needsDecision)")
                .font(.caption2)
                .foregroundStyle(.secondary)
                .padding(.horizontal, 7)
                .padding(.vertical, 2)
                .background(Color(red: 0.95, green: 0.94, blue: 0.92), in: Capsule())
        }
        }
    }
}

/// 细条形量表：底槽 + 按比例填充。
public struct SupervisorBar: View {
    public let fraction: Double
    public let color: Color

    public init(fraction: Double, color: Color) {
        self.fraction = min(1, max(0, fraction))
        self.color = color
    }

    public var body: some View {
        GeometryReader { proxy in
            ZStack(alignment: .leading) {
                Capsule().fill(Color(red: 0.92, green: 0.91, blue: 0.89))
                Capsule().fill(color)
                    .frame(width: max(3, proxy.size.width * CGFloat(fraction)))
            }
        }
        .frame(height: 5)
    }
}

// WhereverCode Agent — iOS
//
// 单席位监督卡。双端一致规则：
// - 每席一张卡；停摆标红，租约将尽标黄；
// - 在场时间显示为「x 分钟前」；
// - 无当前任务显示空态；
// - 本视图只渲染模型，取数失败由外层 Dashboard 显示真实错误。

import SwiftUI

public struct SupervisorSeatCardView: View {
    public let seat: SupervisorSeat
    private let now: Date

    public init(seat: SupervisorSeat, now: Date = Date()) {
        self.seat = seat
        self.now = now
    }

    public var body: some View {
        VStack(alignment: .leading, spacing: 8) {
            header
            presenceRow
            taskSection
            queueRow
        }
        .padding(12)
        .background(Color.white, in: RoundedRectangle(cornerRadius: 12))
        .overlay(
            RoundedRectangle(cornerRadius: 12)
                .stroke(accentColor, lineWidth: seat.stalled || seat.leaseExpiring ? 1.5 : 1)
        )
    }

    private var header: some View {
        HStack(alignment: .firstTextBaseline) {
            Text(seat.name)
                .font(.system(size: 14, weight: .semibold))
                .lineLimit(1)
            Spacer()
            if let state = seat.presenceState, !state.isEmpty {
                Text(state)
                    .font(.caption2)
                    .foregroundStyle(.secondary)
            }
        }
    }

    private var presenceRow: some View {
        HStack(spacing: 6) {
            Text("在场：\(SupervisorTime.minutesAgo(seat.lastActionAt, now: now))")
                .font(.caption2)
                .foregroundStyle(.secondary)
            if seat.stalled {
                Text("停摆")
                    .font(.caption2)
                    .fontWeight(.bold)
                    .foregroundStyle(Color.red)
            }
            if seat.leaseExpiring {
                Text("租约将尽")
                    .font(.caption2)
                    .fontWeight(.bold)
                    .foregroundStyle(Color.orange)
            }
        }
    }

    @ViewBuilder
    private var taskSection: some View {
        if let task = seat.currentTask {
            VStack(alignment: .leading, spacing: 4) {
                HStack(alignment: .firstTextBaseline) {
                    Text(task.title.isEmpty ? "未命名任务" : task.title)
                        .font(.system(size: 13))
                        .lineLimit(1)
                    Spacer()
                    Text(task.status.isEmpty ? "未知状态" : task.status)
                        .font(.caption2)
                        .foregroundStyle(.secondary)
                }
                Text(taskMeta(task))
                    .font(.caption2)
                    .foregroundStyle(.secondary)
            }
            .padding(8)
            .background(Color(red: 0.97, green: 0.97, blue: 0.96), in: RoundedRectangle(cornerRadius: 8))
        } else {
            Text("当前无任务")
                .font(.caption2)
                .foregroundStyle(.secondary)
                .padding(8)
                .frame(maxWidth: .infinity, alignment: .leading)
                .background(Color(red: 0.97, green: 0.97, blue: 0.96), in: RoundedRectangle(cornerRadius: 8))
        }
    }

    private var queueRow: some View {
        Text("排队 \(seat.queuedCount)")
            .font(.caption2)
            .foregroundStyle(.secondary)
    }

    private var accentColor: Color {
        if seat.stalled { return Color.red }
        if seat.leaseExpiring { return Color.orange }
        return Color(red: 0.90, green: 0.89, blue: 0.87)
    }

    private func taskMeta(_ task: SupervisorCurrentTask) -> String {
        var parts: [String] = []
        if let claimedAt = task.claimedAt {
            parts.append("领取：\(SupervisorTime.minutesAgo(claimedAt, now: now))")
        }
        if let leaseExpiresAt = task.leaseExpiresAt {
            parts.append("租约：\(leaseExpiresAt.formatted(date: .abbreviated, time: .shortened))")
        }
        if let lastProgressAt = task.lastProgressAt {
            parts.append("进度：\(SupervisorTime.minutesAgo(lastProgressAt, now: now))")
        }
        return parts.isEmpty ? "任务时间信息缺失" : parts.joined(separator: " · ")
    }
}

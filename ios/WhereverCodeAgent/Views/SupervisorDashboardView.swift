// WhereverCode Agent — iOS
//
// 席位监督仪表盘：每席一张 [SupervisorSeatCardView]。
// 取数由注入的 [SupervisorDataProvider] 完成；失败时保留真实错误文本，
// 不用空列表假装成功。

import SwiftUI

public protocol SupervisorDataProvider: Sendable {
    func loadSeatSupervisors() async throws -> [SupervisorSeat]
}

@MainActor
public final class SupervisorDashboardViewModel: ObservableObject {
    @Published public private(set) var seats: [SupervisorSeat] = []
    @Published public private(set) var errorText: String?
    @Published public private(set) var isLoading = false

    private let provider: SupervisorDataProvider

    public init(provider: SupervisorDataProvider) {
        self.provider = provider
    }

    public func refresh() async {
        isLoading = true
        errorText = nil
        do {
            seats = try await provider.loadSeatSupervisors()
        } catch {
            errorText = error.localizedDescription
            seats = []
        }
        isLoading = false
    }
}

public struct SupervisorDashboardView: View {
    @ObservedObject public var viewModel: SupervisorDashboardViewModel

    public init(viewModel: SupervisorDashboardViewModel) {
        self.viewModel = viewModel
    }

    public var body: some View {
        List {
            if let errorText = viewModel.errorText {
                Section {
                    Text(errorText)
                        .font(.system(size: 13))
                        .foregroundStyle(.red)
                }
            }

            if viewModel.isLoading {
                HStack {
                    Spacer()
                    ProgressView()
                    Spacer()
                }
            } else if viewModel.errorText == nil && viewModel.seats.isEmpty {
                Text("暂无席位数据")
                    .font(.subheadline)
                    .foregroundStyle(.secondary)
            } else {
                ForEach(viewModel.seats) { seat in
                    SupervisorSeatCardView(seat: seat)
                        .listRowSeparator(.hidden)
                        .listRowInsets(EdgeInsets(top: 6, leading: 12, bottom: 6, trailing: 12))
                }
            }
        }
        .navigationTitle("席位监督")
        .task { await viewModel.refresh() }
        .refreshable { await viewModel.refresh() }
    }
}

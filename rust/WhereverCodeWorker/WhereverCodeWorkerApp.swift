import SwiftUI
import FoundationModels

@main
struct WhereverCodeWorkerApp: App {
    var body: some Scene { WindowGroup { AFMTestView() } }
}

struct AFMTestView: View {
    @State private var status = ""
    @State private var prompt = "用中文介绍你能做什么，并计算 17 × 23。"
    @State private var output = ""
    @State private var busy = false
    private func refresh() {
        status = String(describing: SystemLanguageModel.default.availability)
    }
    var body: some View {
        NavigationStack {
            Form {
                Section("Foundation Models") {
                    Text(status).textSelection(.enabled)
                    Button("刷新模型状态") { refresh() }
                }
                Section("本地推理") {
                    TextEditor(text: $prompt).frame(minHeight: 100)
                    Button("运行测试") {
                        busy = true
                        Task { @MainActor in
                            defer { busy = false; refresh() }
                            do {
                                let session = LanguageModelSession()
                                let start = Date()
                                let response = try await session.respond(to: prompt)
                                output = response.content + "\n\n耗时：\(Date().timeIntervalSince(start)) 秒"
                            } catch { output = String(describing: error) }
                        }
                    }.disabled(busy || !SystemLanguageModel.default.isAvailable)
                    if busy { ProgressView() }
                    Text(output).textSelection(.enabled)
                }
            }.navigationTitle("AFM Test").onAppear { refresh() }
        }
    }
}

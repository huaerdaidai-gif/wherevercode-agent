import XCTest
@testable import WhereverCodeAgent

// 从 HandClientTests.swift 拆出（整文件被 ios/Package.swift testTarget
// exclude）：本文件不被 exclude，SPM 自动纳入，6 例在 SPM 与模拟器
// only-testing 均执行。acpModelKey 纯函数已移 Data/AcpModelKey.swift。

/// 通用模型切换（ACP session/set_model）：hello/结果模型清单解析。
final class AcpModelSwitchTests: XCTestCase {
    func testParseHelloAcpModelsRichAndFallback() {
        let rich = RemoteAgentInfo.parseAcpModels([
            "acp_models": [["modelId": "m1", "name": "M1"], ["modelId": "m2"]],
            "models": ["ignored"],
        ])
        XCTAssertEqual(rich.map(\.modelId), ["m1", "m2"])
        XCTAssertEqual(rich.first?.name, "M1")
        let fallback = RemoteAgentInfo.parseAcpModels(["models": ["a", "a", " b "]])
        XCTAssertEqual(fallback.map(\.modelId), ["a", "b"])
        XCTAssertTrue(RemoteAgentInfo.parseAcpModels([:]).isEmpty)
    }

    func testParseAcpModelsJsonGarbageIsEmpty() {
        let models = RemoteAgentInfo.parseAcpModelsJson(
            #"[{"modelId":"m1","name":"M1"},{"modelId":"m1"}]"#)
        XCTAssertEqual(models.map(\.modelId), ["m1"])
        XCTAssertTrue(RemoteAgentInfo.parseAcpModelsJson("not json").isEmpty)
        XCTAssertTrue(RemoteAgentInfo.parseAcpModelsJson(nil).isEmpty)
    }

    func testAcpModelKeyLegitDeviceCompositeSharesAcrossDevices() {
        XCTAssertEqual(
            AcpModelKey.normalize("deviceA:opencode",
                                       deviceId: "deviceA",
                                       adapterId: "opencode"),
            "opencode")
        XCTAssertEqual(
            AcpModelKey.normalize("deviceB:opencode",
                                       deviceId: "deviceB",
                                       adapterId: "opencode"),
            "opencode")
    }

    func testAcpModelKeyOtherNamespaceIsNotNormalized() {
        XCTAssertEqual(
            AcpModelKey.normalize("vendorA:codex",
                                       deviceId: "deviceA",
                                       adapterId: "codex"),
            "vendorA:codex")
        XCTAssertEqual(AcpModelKey.normalize("vendorA:codex"),
                       "vendorA:codex")
        XCTAssertEqual(
            AcpModelKey.normalize("opencode", deviceId: "deviceA",
                                       adapterId: "opencode"),
            "opencode")
        XCTAssertEqual(
            AcpModelKey.normalize("deviceA:other",
                                       deviceId: "deviceA",
                                       adapterId: "opencode"),
            "deviceA:other")
    }

    func testAcpModelKeyMissingAdapterIdIsNotNormalized() {
        // adapterId 缺失（nil/空/空白）时身份不完整：保留原始
        // 复合 ID，不得归一成纯 codex 与纯 ID 选择状态碰撞。
        for adapter in [nil, "", "   "] as [String?] {
            let key = AcpModelKey.normalize("deviceA:codex",
                                                 deviceId: "deviceA",
                                                 adapterId: adapter)
            XCTAssertEqual(key, "deviceA:codex")
            XCTAssertNotEqual(key, "codex")
        }
    }

    func testRemoteAgentInfoDecodesLegacyJsonWithoutModels() throws {
        let json = """
        {"agentId":"opencode","displayName":"OpenCode","kind":"agent",
         "capabilities":["dev"],"folder":"/tmp","available":true,"repos":[]}
        """
        let info = try JSONDecoder().decode(
            RemoteAgentInfo.self, from: Data(json.utf8))
        XCTAssertTrue(info.acpModels.isEmpty)
        XCTAssertNil(info.selectedModel)
    }
}

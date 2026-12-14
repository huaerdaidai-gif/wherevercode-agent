# 历史清洗盘点 1 补清单：五组完整命中清单（文件·行号·上下文分类）

- 任务：`f6e075fca4544945adea950e876bf2a1`「盘点1补清单-20261215」。
- 性质：只盘点不改。本清单不修改业务代码，不合 main，不部署；清洗动作需另派清洗单。
- 仓库：`huaerdaidai-gif/wherevercode-agent`；固定基线：main `1f6924353d8cf708c09032c6fb1bf0e551a8f0ef`（与盘点 1 报告 `docs/history-audit-1-20261215.md` 同一基线，便于逐项对照）。
- 口径说明：任务 goal 未细化「五组」构成、频道无派单帖、task_handoff 为空（已 report_progress 上报）；本清单按盘点 1 报告前五组补齐，即本地路径、内网地址、私人域名与账号标识、设备足迹、联系方式类。盘点 1 第 6–8 组（凭据形态、敏感文件名、提交历史）不在本补清单范围。
- 隐私边界：只记文件、行号、命中行数与上下文分类，不抄录内网地址原文、真实用户名、邮箱/号码或任何秘密值。词频命中不等于真实泄露，分类为「优先逐行复核」者仍需清洗单逐行判定。

## 方法与完整性对账

搜索在固定 ref 上执行。平台搜索结果按体积截断、单文件最多露出 5 个命中行，因此按目录分片搜索（顶层目录→子包/子目录→根文件与 channel-work/、tools/ 等顶层目录），每组分片文件数之和与未分片搜索 total_count 对账一致后才收录；命中行超过 5 行的文件再用 pattern 读回完整行号（搜索为大小写不敏感，iPhone/MacBook 用大小写不敏感 pattern 复核，行数与搜索 match_count 一致）。下表「命中行」为完整行号清单，行数与搜索 match_count 对应。

| 组 | 搜索词 | 文件数 | 命中行总数 |
|---|---|---:|---:|
| 1. 本地路径 | `/Users/` | 28 | 122 |
| 1. 本地路径 | `/home/` | 10 | 39 |
| 2. 内网地址与局域网足迹 | `192.168.` | 42 | 165 |
| 2. 内网地址与局域网足迹 | `100.64.` | 8 | 14 |
| 3. 私人域名与账号标识 | `cococolo` | 11 | 16 |
| 3. 私人域名与账号标识 | `huaerdaidai` | 44 | 110 |
| 4. 设备足迹 | `小米` | 34 | 89 |
| 4. 设备足迹 | `小米12` | 2 | 3 |
| 4. 设备足迹 | `MacBook` | 6 | 62 |
| 4. 设备足迹 | `iPhone` | 35 | 140 |
| 5. 联系方式类 | `@gmail.com` | 2 | 2 |
| 5. 联系方式类 | `@qq.com` | 0 | 0 |
| 5. 联系方式类 | `@163.com` | 0 | 0 |
| 5. 联系方式类 | `@outlook.com` | 0 | 0 |
| 5. 联系方式类 | `手机号` | 6 | 28 |
| 5. 联系方式类 | `身份证` | 2 | 2 |
| 5. 联系方式类 | `微信` | 2 | 4 |

注：`小米12` 是 `小米` 的子集，单独列出便于定位；两组文件数不可相加去重。`@qq.com`/`@163.com`/`@outlook.com` 为 0 命中，无清单行。

## 1. 本地路径

### `/Users/`（28 个文件）

| 文件 | 行号 | 行数 | 上下文分类 |
|---|---|---:|---|
| `android/app/src/main/assets/install/hand_server.py` | 3887,3911,3915,4286,4288,4299,4301 | 7 | 主代码/资源·通用示例路径 |
| `android/app/src/main/java/wherevercode/agent/MainActivity.kt` | 12941 | 1 | 主代码/资源·通用示例路径 |
| `android/app/src/main/java/wherevercode/agent/core/agent/DeviceAgentForm.kt` | 51 | 1 | 主代码/资源·通用示例路径 |
| `android/app/src/main/java/wherevercode/agent/core/project/HostProject.kt` | 64 | 1 | 主代码/资源·通用示例路径 |
| `android/app/src/test/java/wherevercode/agent/core/agent/DeviceAgentDiscoveryTest.kt` | 171 | 1 | 测试夹具·通用示例路径 |
| `android/app/src/test/java/wherevercode/agent/core/agent/DeviceAgentFormTest.kt` | 25,48,61,146 | 4 | 测试夹具·通用示例路径 |
| `android/app/src/test/java/wherevercode/agent/core/project/ActiveGitHomeTest.kt` | 31 | 1 | 测试夹具·通用示例路径 |
| `android/app/src/test/java/wherevercode/agent/core/project/HostProjectTest.kt` | 96,101,102,103,105,109,121,122,123,127,128,129,130,145,146,162,163,165,168,220,228,361,382 | 23 | 测试夹具·通用示例路径 |
| `android/app/src/test/java/wherevercode/agent/core/project/ProjectDispatchFolderTest.kt` | 23,24,45,78,83,132,137,148,162,168,188,193,207,236,241,245,254,258,263,266,274,278,286,290,293,295 | 26 | 测试夹具·通用示例路径 |
| `android/app/src/test/java/wherevercode/agent/core/project/SyncFolderWarningTest.kt` | 17,18,19,20,21,26,27,28,29,35,36,43 | 12 | 测试夹具·通用示例路径 |
| `android/app/src/test/java/wherevercode/agent/core/task/TaskEventLogTest.kt` | 185,190,197,202,212,217,222 | 7 | 测试夹具·通用示例路径 |
| `android/app/src/test/java/wherevercode/agent/core/team/PipelineRemoteCallerTest.kt` | 107 | 1 | 测试夹具·通用示例路径 |
| `android/app/src/test/java/wherevercode/agent/core/team/RemoteMemberVerdictTest.kt` | 18,99 | 2 | 测试夹具·通用示例路径 |
| `android/app/src/test/java/wherevercode/agent/core/team/RemoteTaskDispatcherVerdictTest.kt` | 143 | 1 | 测试夹具·通用示例路径 |
| `android/app/src/test/java/wherevercode/agent/core/team/RemoteTaskPumpFolderFallbackTest.kt` | 96,194,218,219,230,270 | 6 | 测试夹具·通用示例路径 |
| `android/app/src/test/java/wherevercode/agent/core/team/RemoteTaskPumpTest.kt` | 141 | 1 | 测试夹具·通用示例路径 |
| `android/app/src/test/java/wherevercode/agent/ui/ChatTextSanitizerTest.kt` | 141 | 1 | 测试夹具·通用示例路径 |
| `android/app/src/test/java/wherevercode/agent/ui/ChatViewModelProjectBindingTest.kt` | 197,210 | 2 | 测试夹具·通用示例路径 |
| `android/app/src/test/java/wherevercode/agent/ui/ListDialogTest.kt` | 69,73,74,76,90 | 5 | 测试夹具·通用示例路径 |
| `android/app/src/test/java/wherevercode/agent/ui/NewProjectFormTest.kt` | 57 | 1 | 测试夹具·通用示例路径 |
| `ios/WhereverCodeAgent/FlagshipUI/FlagshipRouteDestinations.swift` | 2083 | 1 | 主代码/资源·通用示例路径 |
| `ios/WhereverCodeAgentTests/DataLayerTests.swift` | 332 | 1 | 测试夹具·通用示例路径 |
| `ios/WhereverCodeAgentTests/HandClientTests.swift` | 80,101,142,143,155,157,180,186,188,745 | 10 | 测试夹具·通用示例路径 |
| `ios/WhereverCodeAgentTests/Phase2Tests.swift` | 535 | 1 | 测试夹具·通用示例路径 |
| `scripts/benchmark_latency.py` | 6 | 1 | 脚本·路径片段未在抽样行露出（长行截断）·待复核 |
| `scripts/test_agent_closed_loop.py` | 8,152 | 2 | 测试夹具·路径片段未在抽样行露出（长行截断）·待复核 |
| `scripts/test_device_management_regression.py` | 31 | 1 | 测试夹具·路径片段未在抽样行露出（长行截断）·待复核 |
| `server/acp_client.py` | 159 | 1 | 主代码/资源·含非通用路径片段·优先逐行复核 |

### `/home/`（10 个文件）

| 文件 | 行号 | 行数 | 上下文分类 |
|---|---|---:|---|
| `android/app/src/test/java/wherevercode/agent/core/agent/ManusChatBridgeTest.kt` | 352,433,446 | 3 | 测试夹具·通用示例路径 |
| `android/app/src/test/java/wherevercode/agent/core/agent/ManusTaskAdapterTest.kt` | 481,492 | 2 | 测试夹具·通用示例路径 |
| `android/app/src/test/java/wherevercode/agent/core/project/CheckoutLinkTest.kt` | 16,17,33,41 | 4 | 测试夹具·通用示例路径 |
| `android/app/src/test/java/wherevercode/agent/core/project/HostProjectTest.kt` | 185,194 | 2 | 测试夹具·通用示例路径 |
| `android/app/src/test/java/wherevercode/agent/core/project/ProjectStoreTest.kt` | 326,330 | 2 | 测试夹具·含非通用路径片段·优先逐行复核 |
| `android/app/src/test/java/wherevercode/agent/ui/ChatViewModelManusTaskTest.kt` | 203 | 1 | 测试夹具·通用示例路径 |
| `docs/ios-triad-checklist.md` | 16,17,18,19,20,21,29,30,31,32,40,41,42,43,44,45,46,55,56,57 | 20 | 文档·含非通用路径片段·优先逐行复核 |
| `docs/reviews/agy-ios-model-decouple.md` | 130 | 1 | 文档·含非通用路径片段·优先逐行复核 |
| `scripts/test_p1_cross_device_fixes.py` | 14,20,21 | 3 | 测试夹具·含非通用路径片段·优先逐行复核 |
| `server/docs/GITHUB_APP_SETUP.md` | 34 | 1 | 文档·含非通用路径片段·优先逐行复核 |


## 2. 内网地址与局域网足迹

### `192.168.`（42 个文件）

| 文件 | 行号 | 行数 | 上下文分类 |
|---|---|---:|---|
| `android/app/src/main/assets/install/hand_server.py` | 2842 | 1 | 主代码/资源·内网地址字面量（非测试·优先复核） |
| `android/app/src/main/java/wherevercode/agent/core/agent/PlatformAgent.kt` | 161 | 1 | 主代码/资源·内网地址字面量（非测试·优先复核） |
| `android/app/src/main/java/wherevercode/agent/core/webseat/WebSeat.kt` | 930 | 1 | 主代码/资源·内网地址字面量（非测试·优先复核） |
| `android/app/src/main/res/layout/screen_settings.xml` | 1454 | 1 | 主代码/资源·内网地址字面量（非测试·优先复核） |
| `android/app/src/test/java/wherevercode/agent/brain/BrainConfigTest.kt` | 330,338,339,344,351,352 | 6 | 测试夹具·内网地址字面量 |
| `android/app/src/test/java/wherevercode/agent/brain/generic/DeviceModelDiscoveryTest.kt` | 12,15,16,17 | 4 | 测试夹具·内网地址字面量 |
| `android/app/src/test/java/wherevercode/agent/brain/generic/GenericOpenAiBrainAdapterTest.kt` | 359 | 1 | 测试夹具·内网地址字面量 |
| `android/app/src/test/java/wherevercode/agent/core/agent/AgentBrainWiringTest.kt` | 262 | 1 | 测试夹具·内网地址字面量 |
| `android/app/src/test/java/wherevercode/agent/core/agent/AgentStoreTest.kt` | 70,133 | 2 | 测试夹具·内网地址字面量 |
| `android/app/src/test/java/wherevercode/agent/core/agent/PairingPayloadTest.kt` | 35,37,38,73,74 | 5 | 测试夹具·内网地址字面量 |
| `android/app/src/test/java/wherevercode/agent/core/agent/PlatformAgentTest.kt` | 60,74,75 | 3 | 测试夹具·内网地址字面量 |
| `android/app/src/test/java/wherevercode/agent/core/agent/PlatformConnectionStoreTest.kt` | 44,45,48 | 3 | 测试夹具·内网地址字面量 |
| `android/app/src/test/java/wherevercode/agent/core/agent/PlatformDiscoveryTest.kt` | 19,36,38 | 3 | 测试夹具·内网地址字面量 |
| `android/app/src/test/java/wherevercode/agent/core/agent/SeatEndpointTest.kt` | 19,20 | 2 | 测试夹具·内网地址字面量 |
| `android/app/src/test/java/wherevercode/agent/core/mcp/DelegationTest.kt` | 77 | 1 | 测试夹具·内网地址字面量 |
| `android/app/src/test/java/wherevercode/agent/core/mcp/HandAdminClientTest.kt` | 80 | 1 | 测试夹具·内网地址字面量 |
| `android/app/src/test/java/wherevercode/agent/core/mcp/HandClientTest.kt` | 101 | 1 | 测试夹具·内网地址字面量 |
| `android/app/src/test/java/wherevercode/agent/core/project/HostProjectTest.kt` | 214,265,274,283,284,321,330,339,355,381 | 10 | 测试夹具·内网地址字面量 |
| `android/app/src/test/java/wherevercode/agent/core/project/ProjectDispatchFolderTest.kt` | 218 | 1 | 测试夹具·内网地址字面量 |
| `android/app/src/test/java/wherevercode/agent/core/security/PairingRoomStoreTest.kt` | 61 | 1 | 测试夹具·内网地址字面量 |
| `android/app/src/test/java/wherevercode/agent/core/security/PairingTest.kt` | 21 | 1 | 测试夹具·内网地址字面量 |
| `android/app/src/test/java/wherevercode/agent/core/team/PipelineRemoteCallerTest.kt` | 30 | 1 | 测试夹具·内网地址字面量 |
| `android/app/src/test/java/wherevercode/agent/core/team/RemoteTaskPumpFolderFallbackTest.kt` | 67,75 | 2 | 测试夹具·内网地址字面量 |
| `android/app/src/test/java/wherevercode/agent/core/transport/DiscoveryTest.kt` | 113,116,127,128 | 4 | 测试夹具·内网地址字面量 |
| `android/app/src/test/java/wherevercode/agent/core/transport/HandDiscoveryTest.kt` | 23,33,41,44,50,51,52,103,104 | 9 | 测试夹具·内网地址字面量 |
| `android/app/src/test/java/wherevercode/agent/core/transport/HandPairingPayloadTest.kt` | 14,17,63,65,66,68,72 | 7 | 测试夹具·内网地址字面量 |
| `android/app/src/test/java/wherevercode/agent/ui/ChatViewModelProjectBindingTest.kt` | 189 | 1 | 测试夹具·内网地址字面量 |
| `android/app/src/test/java/wherevercode/agent/ui/ConsoleSnapshotTest.kt` | 261,285 | 2 | 测试夹具·内网地址字面量 |
| `android/app/src/test/java/wherevercode/agent/ui/DeviceDedupeRenderTest.kt` | 57 | 1 | 测试夹具·内网地址字面量 |
| `android/app/src/test/java/wherevercode/agent/ui/DeviceTapRefreshTest.kt` | 101 | 1 | 测试夹具·内网地址字面量 |
| `android/app/src/test/java/wherevercode/agent/ui/DeviceUnavailableLabelTest.kt` | 40,106,121 | 3 | 测试夹具·内网地址字面量 |
| `android/app/src/test/java/wherevercode/agent/ui/supervisor/SupervisionEventStreamTest.kt` | 36,38 | 2 | 测试夹具·内网地址字面量 |
| `ios/WhereverCodeAgent/Data/LocalData.swift` | 1917 | 1 | 主代码/资源·内网地址字面量（非测试·优先复核） |
| `ios/WhereverCodeAgent/Services/WebSeat.swift` | 171 | 1 | 主代码/资源·内网地址字面量（非测试·优先复核） |
| `ios/WhereverCodeAgent/Views/SettingsView.swift` | 130 | 1 | 主代码/资源·内网地址字面量（非测试·优先复核） |
| `ios/WhereverCodeAgentTests/DiscoveryTests.swift` | 7,11,17,18,19,25 | 6 | 测试夹具·内网地址字面量 |
| `ios/WhereverCodeAgentTests/HandClientTests.swift` | 250,262,276,288,308,316,322,326,349,350,413,468,499,554,620,621,630,652,753,756,779,780,781,782,790,796,802,820,823 | 29 | 测试夹具·内网地址字面量 |
| `ios/WhereverCodeAgentTests/LanAddressTests.swift` | 14,15,29,30,35,36,37,40 | 8 | 测试夹具·内网地址字面量 |
| `ios/WhereverCodeAgentTests/TriadFeaturesTests.swift` | 242,245,825,826,839,875,883,892 | 8 | 测试夹具·内网地址字面量 |
| `scripts/test_device_management_regression.py` | 92,108,116,148,160,169,178,179,192,193,250,298,371,379,404,407,414,442 | 18 | 测试夹具·内网地址字面量 |
| `server/test_discovery.py` | 53,57 | 2 | 测试夹具·内网地址字面量 |
| `server/test_hand_server.py` | 2078,2090,2101,2103,2105,2107,2108,2112 | 8 | 测试夹具·内网地址字面量 |

### `100.64.`（8 个文件）

| 文件 | 行号 | 行数 | 上下文分类 |
|---|---|---:|---|
| `android/app/src/test/java/wherevercode/agent/brain/BrainConfigTest.kt` | 335 | 1 | 测试夹具·内网地址字面量 |
| `android/app/src/test/java/wherevercode/agent/brain/generic/DeviceModelDiscoveryTest.kt` | 31,32 | 2 | 测试夹具·内网地址字面量 |
| `android/app/src/test/java/wherevercode/agent/core/transport/HandPairingPayloadTest.kt` | 28 | 1 | 测试夹具·内网地址字面量 |
| `docs/ios-triad-checklist.md` | 46 | 1 | 文档·内网地址字面量（非测试·优先复核） |
| `ios/WhereverCodeAgentTests/HandClientTests.swift` | 151,176,670,682,765 | 5 | 测试夹具·内网地址字面量 |
| `ios/WhereverCodeAgentTests/TriadFeaturesTests.swift` | 830,831 | 2 | 测试夹具·内网地址字面量 |
| `server/docs/SELFHOST_AUDIT_20261202.md` | 21 | 1 | 文档·内网地址字面量（非测试·优先复核） |
| `server/docs/selfhost-onboarding-wizard-20261208.md` | 110 | 1 | 文档·内网地址字面量（非测试·优先复核） |


## 3. 私人域名与账号标识

### `cococolo`（11 个文件）

| 文件 | 行号 | 行数 | 上下文分类 |
|---|---|---:|---|
| `android/app/src/main/java/wherevercode/agent/core/platform/uplink/UplinkClient.kt` | 21 | 1 | 主代码/资源·私人域名相关（非测试·优先复核） |
| `android/app/src/test/java/wherevercode/agent/core/agent/SeatEndpointTest.kt` | 11,12,36 | 3 | 测试夹具·私人域名相关 |
| `android/app/src/test/java/wherevercode/agent/core/platform/uplink/UplinkTest.kt` | 268 | 1 | 测试夹具·私人域名相关 |
| `docs/public-mcp-self-hosting.md` | 116 | 1 | 文档·私人域名相关（非测试·优先复核） |
| `ios/WhereverCodeAgent/Services/SeatUplinkFrames.swift` | 13 | 1 | 主代码/资源·私人域名相关（非测试·优先复核） |
| `ios/WhereverCodeAgentTests/LanAddressTests.swift` | 26,47 | 2 | 测试夹具·私人域名相关 |
| `ios/WhereverCodeAgentTests/SeatUplinkTests.swift` | 125,133,137 | 3 | 测试夹具·私人域名相关 |
| `server.json` | 3 | 1 | 根文档·私人域名相关（非测试·优先复核） |
| `server/test_oauth_authorize_csp.py` | 18 | 1 | 测试夹具·私人域名相关 |
| `server/test_oauth_gemini_redirect.py` | 13 | 1 | 测试夹具·私人域名相关 |
| `server/test_oauth_gemini_state.py` | 17 | 1 | 测试夹具·私人域名相关 |

### `huaerdaidai`（44 个文件）

| 文件 | 行号 | 行数 | 上下文分类 |
|---|---|---:|---|
| `.github/workflows/android-signed-verify.yml` | 25 | 1 | CI工作流·账号标识引用 |
| `AGENTS.md` | 5,7 | 2 | 文档·账号标识引用 |
| `OPEN_SOURCE_RELEASE.md` | 7 | 1 | 文档·账号标识引用 |
| `README.en.md` | 11,19 | 2 | 文档·账号标识引用 |
| `README.ja.md` | 11,19 | 2 | 文档·账号标识引用 |
| `README.md` | 13,23 | 2 | 文档·账号标识引用 |
| `SUPPORT.md` | 11,18 | 2 | 文档·账号标识引用 |
| `android/app/src/main/assets/install/v5-install-hand.ps1` | 54,55,56 | 3 | 主代码/资源·账号标识引用 |
| `android/app/src/main/assets/install/v5-install-hand.sh` | 158,164,165 | 3 | 主代码/资源·账号标识引用 |
| `android/app/src/main/java/wherevercode/agent/core/project/ProjectDispatchFolder.kt` | 103 | 1 | 主代码/资源·账号标识引用 |
| `android/app/src/test/java/wherevercode/agent/core/project/ActiveGitHomeTest.kt` | 21,25 | 2 | 测试夹具·账号标识引用 |
| `android/app/src/test/java/wherevercode/agent/core/project/GitRepoUrlTest.kt` | 19,21,26 | 3 | 测试夹具·账号标识引用 |
| `android/app/src/test/java/wherevercode/agent/core/project/ProjectDispatchFolderTest.kt` | 93,101,110,128 | 4 | 测试夹具·账号标识引用 |
| `android/app/src/test/java/wherevercode/agent/core/project/ProjectStoreTest.kt` | 26,389,394,397,538,544,577,584,590,600,606 | 11 | 测试夹具·账号标识引用 |
| `android/app/src/test/java/wherevercode/agent/core/task/TaskPacketTest.kt` | 37,44 | 2 | 测试夹具·账号标识引用 |
| `android/app/src/test/java/wherevercode/agent/core/team/RemoteTaskPumpFolderFallbackTest.kt` | 204,244,250 | 3 | 测试夹具·账号标识引用 |
| `android/app/src/test/java/wherevercode/agent/ui/ProjectScreenControllerTest.kt` | 305,313,330,341,426,433 | 6 | 测试夹具·账号标识引用 |
| `channel-work/p1-fixes-codex-report.md` | 32,33 | 2 | 频道工作报告·账号标识引用 |
| `channel-work/p1-rereview-fixes-report.md` | 31,32,34 | 3 | 频道工作报告·账号标识引用 |
| `channel-work/p1d-manus-report.md` | 3,31,32 | 3 | 频道工作报告·账号标识引用 |
| `channel-work/p3-trae-report.md` | 77,78 | 2 | 频道工作报告·账号标识引用 |
| `docs/CHANNEL_GOVERNANCE_AUDIT.md` | 7,8 | 2 | 文档·账号标识引用 |
| `docs/DUAL_REPO_AUDIT.md` | 14,15 | 2 | 文档·账号标识引用 |
| `docs/FEATURE_REGISTRY_AUDIT.md` | 5 | 1 | 文档·账号标识引用 |
| `docs/NATIVE_DUAL_UI.md` | 3 | 1 | 文档·账号标识引用 |
| `docs/PACKAGED_COPY_DIFF.md` | 12,13 | 2 | 文档·账号标识引用 |
| `docs/SECRET_SCAN_FULL.md` | 12,13 | 2 | 文档·账号标识引用 |
| `docs/SECRET_SCAN_PRIVATE_REPO.md` | 12,13 | 2 | 文档·账号标识引用 |
| `docs/WAKE_ENGINE_AUDIT.md` | 15,16 | 2 | 文档·账号标识引用 |
| `docs/WEBCHAT_FRAMEWORK_DESIGN.md` | 6,190 | 2 | 文档·账号标识引用 |
| `docs/ci/ios-simulator-timeout-20261209.md` | 9,10,11 | 3 | 文档·账号标识引用 |
| `docs/reviews/agy-ios-model-card.md` | 75 | 1 | 文档·账号标识引用 |
| `docs/reviews/agy-ios-model-decouple.md` | 7,140,207,210 | 4 | 文档·账号标识引用 |
| `docs/reviews/residual-scan-20261119.md` | 3 | 1 | 文档·账号标识引用 |
| `docs/verification/native-dual-20261114.md` | 7 | 1 | 文档·账号标识引用 |
| `ios/WhereverCodeAgent/Services/DeviceInstallGuide.swift` | 49 | 1 | 主代码/资源·账号标识引用 |
| `scripts/run_e2e_wiring_tests.py` | 106 | 1 | 脚本·账号标识引用 |
| `server/platform.py` | 9387,9388,13283,13284 | 4 | 主代码/资源·账号标识引用 |
| `server/test_github_app_auth.py` | 14,15 | 2 | 测试夹具·账号标识引用 |
| `server/test_github_tools.py` | 21,22,272 | 3 | 测试夹具·账号标识引用 |
| `server/test_mcp_ci_status.py` | 7 | 1 | 测试夹具·账号标识引用 |
| `server/test_mcp_composite_tools.py` | 15,16 | 2 | 测试夹具·账号标识引用 |
| `server/test_mcp_outbox_idempotency.py` | 558,561,599,607,637,680,790,817,838 | 9 | 测试夹具·账号标识引用 |
| `tools/zero-diff-gate/self-test-20261119.txt` | 3 | 1 | 工具/自测文件·账号标识引用 |


## 4. 设备足迹

### `小米`（34 个文件）

| 文件 | 行号 | 行数 | 上下文分类 |
|---|---|---:|---|
| `android/README.md` | 162,176 | 2 | 文档·设备名 |
| `android/app/src/main/assets/install/hand_server.py` | 3934 | 1 | 主代码/资源·设备名 |
| `android/app/src/main/java/wherevercode/agent/MainActivity.kt` | 12880,12924 | 2 | 主代码/资源·设备名 |
| `android/app/src/main/java/wherevercode/agent/core/agent/AgentRecord.kt` | 153 | 1 | 主代码/资源·设备名 |
| `android/app/src/main/java/wherevercode/agent/core/agent/DeviceAgentForm.kt` | 10 | 1 | 主代码/资源·设备名 |
| `android/app/src/main/java/wherevercode/agent/core/mcp/Delegation.kt` | 14,16 | 2 | 主代码/资源·设备名 |
| `android/app/src/main/java/wherevercode/agent/core/team/TeamMember.kt` | 18,72,225,399 | 4 | 主代码/资源·设备名 |
| `android/app/src/main/java/wherevercode/agent/core/transport/RemoteDeviceStore.kt` | 96 | 1 | 主代码/资源·设备名 |
| `android/app/src/main/res/layout/screen_settings.xml` | 1679 | 1 | 主代码/资源·设备名 |
| `android/app/src/test/java/wherevercode/agent/brain/AgentChatRouterTest.kt` | 171,576 | 2 | 测试夹具·设备名（含小米12） |
| `android/app/src/test/java/wherevercode/agent/core/agent/DeviceAgentFormTest.kt` | 12,15,73,77 | 4 | 测试夹具·设备名 |
| `android/app/src/test/java/wherevercode/agent/core/mcp/DelegationTest.kt` | 21 | 1 | 测试夹具·设备名 |
| `android/app/src/test/java/wherevercode/agent/core/task/TaskDatabaseMigration3To4Test.kt` | 257 | 1 | 测试夹具·设备名 |
| `android/app/src/test/java/wherevercode/agent/core/task/TaskDatabaseMigration4To5Test.kt` | 272 | 1 | 测试夹具·设备名 |
| `android/app/src/test/java/wherevercode/agent/core/task/TaskDatabaseMigration5To6Test.kt` | 338 | 1 | 测试夹具·设备名 |
| `android/app/src/test/java/wherevercode/agent/core/task/TaskDatabaseMigration6To7Test.kt` | 339 | 1 | 测试夹具·设备名 |
| `android/app/src/test/java/wherevercode/agent/core/task/TaskDatabaseMigration7To8Test.kt` | 374 | 1 | 测试夹具·设备名 |
| `android/app/src/test/java/wherevercode/agent/core/task/TaskDatabaseMigration8To9Test.kt` | 392 | 1 | 测试夹具·设备名 |
| `android/app/src/test/java/wherevercode/agent/core/task/TaskDatabaseMigration9To10Test.kt` | 433 | 1 | 测试夹具·设备名 |
| `android/app/src/test/java/wherevercode/agent/core/task/TaskDatabaseMigrationTest.kt` | 266 | 1 | 测试夹具·设备名 |
| `android/app/src/test/java/wherevercode/agent/core/team/TeamChannelTest.kt` | 91 | 1 | 测试夹具·设备名 |
| `android/app/src/test/java/wherevercode/agent/core/team/TeamMemberTest.kt` | 333,336 | 2 | 测试夹具·设备名 |
| `android/app/src/test/java/wherevercode/agent/core/transport/RemoteDeviceStoreTest.kt` | 60,76,81,288,326,328,329,335,337,358,360,361,362,416,430,432 | 16 | 测试夹具·设备名 |
| `android/app/src/test/java/wherevercode/agent/ui/DeviceUnavailableLabelTest.kt` | 48 | 1 | 测试夹具·设备名（含小米12） |
| `docs/channel-alignment-full-20261126.md` | 16,18,19,20,21,30,57,74,242,259,284,285 | 12 | 文档·设备名 |
| `docs/control-alignment-full-20261127.md` | 11,14,24,28,43,50,51,120,123,125,126,139,140,143 | 14 | 文档·设备名 |
| `docs/webseat-self-service-add-site.md` | 75 | 1 | 文档·设备名 |
| `ios/WhereverCodeAgent/FlagshipUI/FlagshipRouteDestinations.swift` | 9460 | 1 | 主代码/资源·设备名 |
| `ios/WhereverCodeAgent/Services/DeviceInstallGuide.swift` | 121 | 1 | 主代码/资源·设备名 |
| `ios/WhereverCodeAgent/Views/DevicesView.swift` | 325 | 1 | 主代码/资源·设备名 |
| `server/TERMUX_HAND_VERIFY.md` | 3,107 | 2 | 文档·设备名 |
| `server/docs/GITHUB_APP_SETUP.md` | 25 | 1 | 文档·设备名 |
| `server/test_seat_governance_integration.py` | 72,220,428 | 3 | 测试夹具·设备名 |
| `server/test_seat_state_governance.py` | 70,120,126 | 3 | 测试夹具·设备名 |

### `小米12`（2 个文件）

| 文件 | 行号 | 行数 | 上下文分类 |
|---|---|---:|---|
| `android/app/src/test/java/wherevercode/agent/brain/AgentChatRouterTest.kt` | 171,576 | 2 | 测试夹具·设备名 |
| `android/app/src/test/java/wherevercode/agent/ui/DeviceUnavailableLabelTest.kt` | 48 | 1 | 测试夹具·设备名 |

### `MacBook`（6 个文件）

| 文件 | 行号 | 行数 | 上下文分类 |
|---|---|---:|---|
| `android/app/src/main/assets/install/hand_server.py` | 3837 | 1 | 主代码/资源·设备名 |
| `docs/ios-triad-checklist.md` | 19 | 1 | 文档·设备名 |
| `ios/WhereverCodeAgentTests/HandClientTests.swift` | 153,178,187,244,247,261,275,462,464,465,471,489,505,579,581,625,626,627,633,636,638,640,648,650,655 | 25 | 测试夹具·设备名 |
| `scripts/benchmark_latency.py` | 107 | 1 | 脚本·设备名 |
| `scripts/test_agent_closed_loop.py` | 153 | 1 | 测试夹具·设备名 |
| `scripts/test_device_management_regression.py` | 10,85,88,89,93,95,106,107,139,153,157,166,246,247,251,273,275,294,295,299,333,348,368,369,372,373,378,410,411,415,428,440,445 | 33 | 测试夹具·设备名 |

### `iPhone`（35 个文件）

| 文件 | 行号 | 行数 | 上下文分类 |
|---|---|---:|---|
| `.github/workflows/ios-v5-70screen-build.yml` | 48,60,68,76 | 4 | CI工作流·设备名 |
| `.github/workflows/ios.yml` | 211,298,341,342,350,483,484,488,763,765,843,851,852,856 | 14 | CI工作流·设备名 |
| `contracts/routes_wiring.json` | 390,583 | 2 | 契约/配置·设备名 |
| `docs/NATIVE_DUAL_UI.md` | 60 | 1 | 文档·设备名 |
| `docs/WEBCHAT_IMPLEMENTATION_SPEC.md` | 187 | 1 | 文档·设备名 |
| `docs/channel-alignment-full-20261126.md` | 22 | 1 | 文档·设备名 |
| `docs/compatibility/20261114-code-handoff.md` | 111 | 1 | 文档·设备名 |
| `docs/p0/round2/prototype-70-pages.csv` | 28 | 1 | 文档·设备名 |
| `docs/reviews/agy-ios-model-decouple.md` | 148 | 1 | 文档·设备名 |
| `docs/verification/native-dual-20261114.md` | 39,44 | 2 | 文档·设备名 |
| `ios/README.md` | 3,62,72 | 3 | 文档·设备名 |
| `ios/WhereverCodeAgent.xcodeproj/project.pbxproj` | 16,25,42,51,145,149,321,325,589,593,602,606 | 12 | 主代码/资源·设备名 |
| `ios/WhereverCodeAgent/Data/AgentRegistryStore.swift` | 306 | 1 | 主代码/资源·设备名 |
| `ios/WhereverCodeAgent/Data/LocalData.swift` | 1791,1795,2043,2055,2056,2154,2312,2330,2495,2573 | 10 | 主代码/资源·设备名 |
| `ios/WhereverCodeAgent/FlagshipUI/FlagshipApp.swift` | 43,52 | 2 | 主代码/资源·设备名 |
| `ios/WhereverCodeAgent/FlagshipUI/FlagshipRouteDestinations.swift` | 330,344,1366,1388,1392,1394,9460,9658 | 8 | 主代码/资源·设备名 |
| `ios/WhereverCodeAgent/Info.plist` | 23 | 1 | 主代码/资源·设备名 |
| `ios/WhereverCodeAgent/Resources/Info.plist` | 51 | 1 | 主代码/资源·设备名 |
| `ios/WhereverCodeAgent/Services/DeviceInstallGuide.swift` | 27 | 1 | 主代码/资源·设备名 |
| `ios/WhereverCodeAgent/Services/HandClient.swift` | 626 | 1 | 主代码/资源·设备名 |
| `ios/WhereverCodeAgent/Services/WebSeatEngine.swift` | 651 | 1 | 主代码/资源·设备名 |
| `ios/WhereverCodeAgent/Views/DevicesView.swift` | 611 | 1 | 主代码/资源·设备名 |
| `ios/WhereverCodeAgentTests/HandClientTests.swift` | 77 | 1 | 测试夹具·设备名 |
| `scripts/device_auto/README.md` | 42 | 1 | 文档·设备名 |
| `scripts/device_auto/ios_sim_acceptance.py` | 70,75,85,96,102,104,108,109,220,322 | 10 | 脚本·设备名 |
| `scripts/device_auto/test_device_auto.py` | 29,173,174,179,180,303,304,310,313,317,340 | 11 | 测试夹具·设备名 |
| `scripts/device_walk/ios_sim_walk.py` | 63 | 1 | 脚本·设备名 |
| `scripts/test_agent_closed_loop.py` | 109,124,209 | 3 | 测试夹具·设备名 |
| `scripts/test_device_management_regression.py` | 452,611 | 2 | 测试夹具·设备名 |
| `scripts/verify_ios_v5_assembly.py` | 53,57 | 2 | 脚本·设备名 |
| `server/platform.py` | 13117,13930 | 2 | 主代码/资源·设备名 |
| `server/test_pairing.py` | 137,152,223,229 | 4 | 测试夹具·设备名 |
| `server/test_seat_active_instance.py` | 40,54,58,61,64,71,75,80,83,87,111,115,170,173,185,206 | 16 | 测试夹具·设备名 |
| `server/test_supervision_card.py` | 147 | 1 | 测试夹具·设备名 |
| `server/test_unified_web_seat.py` | 114,118,129,140,143,148,153,158,160,211,221,230,238,242,271,275 | 16 | 测试夹具·设备名 |


## 5. 联系方式类

### `@gmail.com`（2 个文件）

| 文件 | 行号 | 行数 | 上下文分类 |
|---|---|---:|---|
| `THIRD_PARTY_NOTICES/termux/libicu-79.1-LICENSE.txt` | 469 | 1 | 第三方声明·邮箱域名形态 |
| `THIRD_PARTY_NOTICES/termux/nodejs-lts_24.22.3-copyright.txt` | 1778 | 1 | 第三方声明·邮箱域名形态 |

### `@qq.com`（0 个文件）

无命中。

### `@163.com`（0 个文件）

无命中。

### `@outlook.com`（0 个文件）

无命中。

### `手机号`（6 个文件）

| 文件 | 行号 | 行数 | 上下文分类 |
|---|---|---:|---|
| `android/app/src/main/java/wherevercode/agent/brain/generic/FreeProviderPresets.kt` | 95,114 | 2 | 主代码/资源·联系方式类措辞（未核具体号码） |
| `docs/WEBCHAT_FRAMEWORK_DESIGN.md` | 141,144,145 | 3 | 文档·联系方式类措辞（未核具体号码） |
| `docs/WEBCHAT_IMPLEMENTATION_SPEC.md` | 102,146,154,155,157,186,276 | 7 | 文档·联系方式类措辞（未核具体号码） |
| `docs/WEBCHAT_TEST_PREP.md` | 25,26,137,155,209,226,228 | 7 | 文档·联系方式类措辞（未核具体号码） |
| `docs/webchat-driver-research.md` | 9,10,19,29,35,39,79 | 7 | 文档·联系方式类措辞（未核具体号码） |
| `ios/WhereverCodeAgent/Brain/FreeProviderPresets.swift` | 109,125 | 2 | 主代码/资源·联系方式类措辞（未核具体号码） |

### `身份证`（2 个文件）

| 文件 | 行号 | 行数 | 上下文分类 |
|---|---|---:|---|
| `android/app/src/main/java/wherevercode/agent/brain/generic/FreeProviderPresets.kt` | 95 | 1 | 主代码/资源·联系方式类措辞（未核具体号码） |
| `ios/WhereverCodeAgent/Brain/FreeProviderPresets.swift` | 109 | 1 | 主代码/资源·联系方式类措辞（未核具体号码） |

### `微信`（2 个文件）

| 文件 | 行号 | 行数 | 上下文分类 |
|---|---|---:|---|
| `docs/WEBCHAT_TEST_PREP.md` | 26,155,228 | 3 | 文档·联系方式类措辞（未核具体号码） |
| `docs/webchat-driver-research.md` | 45 | 1 | 文档·联系方式类措辞（未核具体号码） |

## 与盘点 1 报告的差异说明

- 文件数与盘点 1 报告一致：`/Users/` 28、`/home/` 10、`192.168.` 42、`100.64.` 8、cococolo 11、huaerdaidai 44、小米 34、小米12 2、MacBook 6、iPhone 35、`@gmail.com` 2、手机号 6、身份证 2、微信 2。
- 盘点 1 对 `/home/` 只抽样列了 10 处非通用片段；本清单给出全部 10 个文件的完整行号，其中含非通用片段的文件已在分类列标「优先逐行复核」（含 docs/ios-triad-checklist.md 的 20 行）。
- 盘点 1 称 `/Users/` 抽样均为通用名；本清单逐文件分类后，`server/acp_client.py:159` 为小写 `/users/` + 非通用片段，3 个 scripts 文件因长行截断片段未露出，均已标注待复核——这是补清单新发现的复核点，不改变「未见真实用户名形态」的抽样结论，但清洗时应先核这 4 处。
- huaerdaidai 的 44 个文件中含顶层目录 `channel-work/` 4 个频道工作报告与 `tools/` 1 个自测文件，盘点 1 未单列，本清单已完整列出。

## 验证

- 每词分片并集文件数 = 未分片 total_count（见汇总表），无截断遗漏；37 个命中行 >5 的文件已用 pattern 读回完整行号且行数 = match_count。
- 本文件以独立分支提交，提交后以 compare（基线..分支头）与读回本文件核实仅新增本清单文件；无业务代码改动，故无测试可跑，不宣称 CI 绿。

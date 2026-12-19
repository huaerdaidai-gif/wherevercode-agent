# 27 家网页 Agent 集成逐文件说明（2026-12-19）

基线：main `cf9037f3312cd78bfed587faa3c53fc187f2e04e`。
集成分支：`feat/webagent27-integration-20261219`。
本文只说明相对基线的 22 个文件；未合 main、未出包、真机探针/闭环 `NOT_RUN`。

## 范围说明

本集成按既定顺序合入四线：上下文/抽屉/27 家样式与 23 家评估、Claude 抽取、Gemini 抽取、豆包抽取。因此上下文生命周期文件是原任务范围的一部分，不是无关混入；若终审要求拆分，应按文件表中的“上下文”组整体拆出，不能只删单个文件。

分类口径：业务轴 4 家专用（Claude、ChatGPT、Gemini、豆包）+ 23 家通用；代码 driver 轴 9 家已有专用脚本 + 18 家通用。专用中 Claude/Gemini/ChatGPT 标 verified，其余 6 家与通用 18 家均为 `NOT_RUN`，不得据此宣称可用。

## 逐文件

| 文件 | 作用 |
|---|---|
| `android/app/build.gradle.kts` | 仅新增 Rhino `testImplementation`，供 JVM 行为夹具真实执行生成 JS；不进 APK。 |
| `android/app/src/main/java/wherevercode/agent/brain/BrainAdapter.kt` | Provider 能力解析与上下文策略接线。 |
| `android/app/src/main/java/wherevercode/agent/brain/BrainEngine.kt` | 大脑请求接入自适应上下文上限与摘要续新决策。 |
| `android/app/src/main/java/wherevercode/agent/brain/ContextLifecyclePolicy.kt` | 上下文生命周期状态机：独立话题新开、话题续聊、接近上限摘要续新。 |
| `android/app/src/main/java/wherevercode/agent/brain/ContextManager.kt` | 上下文组装与生命周期策略的衔接。 |
| `android/app/src/main/java/wherevercode/agent/brain/generic/GenericOpenAiApiClient.kt` | 通用 OpenAI 兼容客户端的上下文/能力参数传递。 |
| `android/app/src/main/java/wherevercode/agent/core/agent/DeviceDutyPolicy.kt` | 设备当值策略：默认不当值、仅显式切换、一账号一席位多实例一台当值。 |
| `android/app/src/main/java/wherevercode/agent/core/webseat/WebSeat.kt` | 27 家目录、域名识别（最长声明域名优先）、抽取脚本与严格正文行、验证等级。 |
| `android/app/src/main/java/wherevercode/agent/ui/DrawerGroupCollapse.kt` | 添加网页 Agent 抽屉分组折叠状态逻辑。 |
| `android/app/src/test/java/wherevercode/agent/brain/BrainEngineTest.kt` | BrainEngine 上下文接线回归测试。 |
| `android/app/src/test/java/wherevercode/agent/brain/ContextLifecyclePolicyTest.kt` | 上下文状态机行为与边界测试。 |
| `android/app/src/test/java/wherevercode/agent/brain/ProviderCapabilityWiringTest.kt` | Provider 能力、域名唯一性/识别与验证等级测试。 |
| `android/app/src/test/java/wherevercode/agent/core/agent/DeviceDutyPolicyTest.kt` | 当值策略行为测试。 |
| `android/app/src/test/java/wherevercode/agent/core/webseat/WebSeatDoubaoRhinoTest.kt` | 豆包生成 JS 的 Rhino 真实执行夹具，含负例。 |
| `android/app/src/test/java/wherevercode/agent/core/webseat/WebSeatGateTest.kt` | WebSeat 完成/角色门回归测试。 |
| `android/app/src/test/java/wherevercode/agent/core/webseat/WebSeatSelfServiceTest.kt` | Claude/Gemini/豆包/通用抽取行为夹具与负例。 |
| `android/app/src/test/java/wherevercode/agent/ui/DrawerGroupCollapseTest.kt` | 抽屉折叠行为测试。 |
| `docs/context-drawer27-inventory-20261218.md` | 上下文、抽屉、27 家样式与 23 家评估清单。 |
| `docs/doubao-channel-probe-20261218.md` | 豆包探针记录；真机证据缺口如实标注。 |
| `ios/Package.swift` | iOS 纯逻辑测试包纳入 WebSeat 相关源文件。 |
| `ios/WhereverCodeAgent/Services/WebSeat.swift` | iOS 27 家目录、域名识别、抽取脚本与严格正文行镜像。 |
| `ios/WhereverCodeAgentTests/WebSeatTests.swift` | iOS WebSeat 行为夹具、负例与域名/验证等级测试。 |

## 抽取安全口径

每一级回退都必须有 assistant 正面角色证据；拿不到证据时零候选，不猜。严格正文行只读配置的正文容器，排除工具栏、隐藏文本与页脚噪声。生成 JS 避免 Rhino 不支持的 `for-of`，双端使用同一方法、各自选择器。

## CI 证据（上一头）

上一头 `17ff4531f95ce0fc53287c1324b85f8392119f97` 实查 check-runs：Android Compile & Unit Tests、Android Lint、Android Gate、iOS Xcode Build & Simulator Tests、iOS Pure Logic SPM Tests、iOS Contract & Wiring Checks、iOS Gate、hand-server-tests 均为 success；Package、Smoke、Run Hand Server Tests 为 skipped，不计通过。最终头以推送后 check-runs 为准。

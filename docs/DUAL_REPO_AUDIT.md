# 双仓全量审计报告（任务 24a59155）

- 审计席：小豆
- 审查人：Muse
- 审计日期：2026-12-02
- 审计边界：只读源码、仓库元数据与公开测试引用；未改平台或 App 正式代码，未动生产，未复核生产库内部行状态。

## 1. 基线与证据规则

### 1.1 固定基线 SHA

| 仓库 | 角色 | main 完整 SHA |
| --- | --- | --- |
| `huaerdaidai-gif/wherevercode-agent` | 公开仓：App、桥、打包本地平台副本、公开文档 | `31f24589c3d15e8eaf527de2231cdbd30f4b0686` |
| `huaerdaidai-gif/wherevercode-v5-platform` | 私有仓：平台服务端主实现与服务端测试 | `21be9b7530594864a8d34209e8b724c3b8124a28` |

下文证据中的「平台 SHA」指私有仓上表 main SHA；「App SHA」指公开仓上表 main SHA。私有仓 `wherevercode_server.py` 远程 blob SHA：`a602a080a20b4ddd43cdf77e3d33aacf33eae52b`；`test_supervision_card.py` blob SHA：`64871a25e4b62ff16b0549972c8c432dd8c1e405`。

### 1.2 严重度口径

- **高**：注册表或契约断裂，会导致看板取数缺失、误判或工具不可用。
- **中**：字段/口径漂移、关键路径缺测试、打包副本滞后，存在后续接线或双端维护风险。
- **低 / 观察**：文档口径、展示模型未消费的服务端字段、配置暴露或静态扫描观察项。
- **未证**：当前环境无法编译、无法访问生产库、无法跑 CI，或源码引用关系未经编译器参考图确认。

### 1.3 已采用的任务给定事实（未在本审计中反查数据库）

- 生产库中 `mentions_all=1` 的消息为 0 条。
- Muse 频道发帖 `mentions` 字段为 NULL；其客户端只发 `channel_id` + `text`。
- ChatGPT 发帖带结构化 `mentions`。

这些事实只用于理解频道发帖现状；本报告不据数据库行状态反推其他结论。

## 2. 摘要结论

| 编号 | 维度 | 结论 | 严重度 |
| --- | --- | --- | --- |
| A1 | 注册表与实现 | 平台 `supervision_card` 已在 owner/coordinator 注册表、只读实现与 dispatch 中闭环；iOS/Android provider 均已调用该工具 | 观察（已对齐） |
| A2 | 注册表与实现 | `supervision_card` 不在 Agent 工具集；App 运行态凭证 scope 在源码层未证，不能断言生产上 App 调用是否被拒 | 中 |
| B1 | 契约漂移 | App 与平台监督卡根数组均为 `cards`；旧 `seats` 不是当前运行契约，未见 `seats` 兼容兜底需求被当前代码要求 | 观察（已对齐） |
| B2 | 契约漂移 | 平台卡 `presence.instances` 未进入 App 席位模型；App 只消费 `device_groups.agents` 做设备归集 | 中 |
| B3 | 契约漂移 | 平台发帖 schema、存储与唤醒链路支持结构化 `mentions`；iOS/Android 发帖传输层均未组 `mentions` 参数 | 中 |
| B4 | 契约漂移 | 平台根标记 `stalled` / `lease_expiring` 已被双端模型优先读取；旧时间派生仅作兜底 | 观察（已对齐） |
| C1 | 双端一致性 | iOS 与 Android 的监督阈值、卡片解析、设备分组与 provider 调用口径一致；未发现阈值类双端分叉 | 观察（已对齐） |
| D1 | 测试缺口 | 双端模型解析与状态映射已有测试；provider 工具调用、凭证 scope、阈值边界、设备分组兜底未见测试覆盖 | 中 |
| D2 | 测试缺口 | 本端无 Swift/Kotlin/Gradle 编译能力；CI 通过状态、双端构建结果不可宣称已复核 | 未证 |
| E1 | 文档与代码 | README 仍把监督控制台标为「未合入主线」，但监督 provider/model/view 源码已在 App main | 低 |
| E2 | 开源卫生 / 打包副本 | 公开仓打包的本地平台副本与私有仓 main 不一致；副本缺少设备轮次 overlay 相关代码 | 中 |
| F1 | 死代码 | 本轮未发现可由静态检索确认的监督卡解析死代码；旧 `seats` 解析路径已被 `cards` 路径替代 | 观察 |
| G1 | 开源卫生 | 已扫描源码未见生产密钥；公开仓命中项均为测试桩或固定主机地址；私有仓全文件密钥扫描未证 | 观察 |

## 3. 注册表与实现

### A1. `supervision_card` 平台注册表、实现与 App provider 已闭环

**平台证据（私有仓 SHA `21be9b7530594864a8d34209e8b724c3b8124a28`）**

- Owner 工具定义：`wherevercode_server.py:5574-5577`。
- Coordinator 工具定义：`wherevercode_server.py:5717-5720`。
- 只读实现：`wherevercode_server.py:4070-4192`；函数文档明确不写任务、不续租约、不重算在线状态（`4071-4079`）。
- Dispatch 分支：`wherevercode_server.py:6929-6934`；工具不接受参数，避免指向写入操作。
- 卡片根结构：`wherevercode_server.py:4187-4192`，包含 `seat_count`、阈值常量、`cards`、`device_groups`。
- 卡片字段：`wherevercode_server.py:4169-4180`，包含 `agent_id`、`name`、`presence`、`current_task`、`queued_count`、`stalled`、`seconds_since_progress`、`lease_expiring`。

**App 证据（公开仓 SHA `31f24589c3d15e8eaf527de2231cdbd30f4b0686`）**

- iOS provider：`ios/WhereverCodeAgent/Views/SupervisorDashboardView.swift:452-465`，`loadSnapshot()` 调用 `supervision_card`，解析 `SupervisorSeat.list` 与 `deviceGroups`。
- Android provider：`android/app/src/main/java/wherevercode/agent/ui/supervisor/PlatformSupervisorProvider.kt:20-43`，调用 `supervision_card`，解析 `parseSeats` 与 `parseDeviceGroups`。

**结论**

监督卡取数路径在平台注册表、服务端实现、dispatch 与双端 provider 之间已经接通。此前「provider 仍组合频道名册 + `list_tasks`」的状态在当前 main 上不再成立。

### A2. Agent scope 拒绝已由平台测试覆盖；App 凭证 scope 未证

**平台证据**

- `test_supervision_card.py:75-89`：`test_agent_call_is_rejected` 断言 Agent 工具集不含 `supervision_card`，owner/coordinator 定义包含该工具，Agent 调用返回未知工具错误。
- 平台工具集划分：`wherevercode_server.py:5052`（Agent）、`5438`（Owner）、`5628`（Coordinator）。

**未证部分**

App 当前用于连接平台的 Bearer 凭证究竟是 Agent、owner 还是 coordinator scope，源码中未直接给出运行态凭证角色；本审计不访问生产库或运行态令牌，标「未证」。

**结论与建议归属**

- 平台侧：现有 scope 拒绝语义保持只读审计结论，不建议在未复核凭证前放宽。
- App 接入侧：若后续增加凭证角色诊断或调试日志，应只暴露 scope 类别，不落原始令牌。
- 测试归属：App provider 应以 mock MCP client 覆盖 owner/coordinator 可见、Agent 拒绝两类响应；当前未见该用例，见 D1。

## 4. 契约漂移

### B1. 卡片根数组 `cards` 已对齐；旧 `seats` 不构成当前运行契约

**平台证据**

- 空卡根：`wherevercode_server.py:4084-4087`，根数组键为 `cards`。
- 正常返回：`wherevercode_server.py:4187-4192`，根数组键为 `cards`，同时返回 `device_groups`。

**App 证据**

- iOS：`ios/WhereverCodeAgent/Models/SupervisorModels.swift:235-238`，`SupervisorSeat.list(from:)` 只读根数组键 `cards`。
- Android：`android/app/src/main/java/wherevercode/agent/ui/supervisor/SupervisorModels.kt:97-106`，`parseSeats(root)` 只读根数组键 `cards`。

**结论**

当前平台与 App 均使用 `cards`。代码中未见仍在生产路径读取旧 `seats` 的 provider；是否保留旧 `seats` 兼容兜底，属于未来旧服务端兼容决策，不是当前 main 的已证漂移。

### B2. 平台 `presence.instances` 未进入 App 席位模型

**平台证据**

- 实例数组构造：`wherevercode_server.py:4123-4131`，字段为 `instance_id`、`state`、`healthy`、`accepting`、`last_seen`。
- 卡片挂载：`wherevercode_server.py:4172-4175`，`presence.last_action_at` 与 `presence.instances` 一并返回。

**App 证据**

- iOS 席位模型：`ios/WhereverCodeAgent/Models/SupervisorModels.swift:80-104`，席位字段无 `instances` 或 `instance_id` 列表；设备归集字段来自 `turn.deviceId`、`turn.deviceName`（`217-219`）。
- Android 席位模型：`android/app/src/main/java/wherevercode/agent/ui/supervisor/SupervisorModels.kt:34-58`，同样无实例列表字段；设备归集字段来自 `turn.deviceId`、`turn.deviceName`（`133-135`）。
- App 设备分组：iOS `SupervisorModels.swift:240-267`；Android `SupervisorModels.kt:152-184`，消费 `device_groups.agents`。

**结论**

平台保留了席位下的实例库存状态；App 看板当前按设备组与 Agent 归集展示，未展示席位内每个 `instance_id` 的 `healthy`、`accepting`、`last_seen`。若同一席位多实例需要在席位详情页区分哪台设备接单，当前模型字段不足。

**建议落地归属**

- App 模型：如产品要求实例级展示，在席位模型增加只读 `instances` 列表；不新增 App 侧在线状态派生。
- 平台侧：无需先改实例字段语义；现有 `seat_instances` 行口径已被监督卡复用。

### B3. 结构化 `mentions`：平台链路支持，双端发帖传输层未接线

**平台证据**

- Schema：`wherevercode_server.py:5228-5246`，`mentions` 为 Agent id 数组；不传走旧文本轨，空数组显式不唤醒，非空数组仅以这些 id 为收件依据。
- 存储列：`wherevercode_server.py:741-749`，`mentions_all` 与 `mentions` 列迁移定义。
- 发帖校验与清洗：`wherevercode_server.py:4438-4472`，数组长度、成员身份与频道成员校验。
- 结构化唤醒：`wherevercode_server.py:4514`，仅在 `mentions` 非空时进入结构化目标唤醒。

**App 证据**

- iOS 普通发帖：`ios/WhereverCodeAgent/Services/ChannelTransport.swift:41-47`；扩展发帖：`58-78`；两处参数组装均未包含 `mentions`。
- Android 发帖：`android/app/src/main/java/wherevercode/agent/core/agent/PlatformChannelTransport.kt:390-419`；`postMessageEx` 组装 `channel_id`、`text`、回复、幂等键、附件、转发、认领字段，未包含 `mentions`。

**结论**

平台契约已支持结构化收件人；双端 App 发送侧仍只走正文 `@<Name>` 文本轨。结合任务给定事实，不同客户端在 `mentions` 字段上现状不一致；本审计不反推数据库行状态，也不判定门铃桥剩余缺口（该范围属于频道治理审计单）。

**建议落地归属**

- App 传输层：已知结构化收件人 id 时增加可选 `mentions`；未知收件人保持现有文本轨。
- 文档：明确文本 `@Name` 与结构化 `mentions` 的优先级边界，避免桥端重复解析。

### B4. 平台根停摆/租约标记已被双端优先消费

**平台证据**

- 根标记：`wherevercode_server.py:4178-4180`，`stalled`、`seconds_since_progress`、`lease_expiring`。

**App 证据**

- iOS：`SupervisorModels.swift:177-190`；`cardStalled` / `cardLeaseExpiring` 存在时优先返回，否则按任务时间派生。
- Android：`SupervisorModels.kt:74-85`；同一优先顺序。

**结论**

服务端监督标记与 App 兜底派生的优先级已经对齐；未见根标记被 App 忽略的漂移。

## 5. 双端一致性

### C1. 阈值、卡片解析与设备分组口径双端一致

**阈值证据**

- iOS：`ios/WhereverCodeAgent/Models/SupervisorModels.swift:12-17`，停摆 900 秒，租约告急 600 秒。
- Android：`android/app/src/main/java/wherevercode/agent/ui/supervisor/SupervisorModels.kt:10-13`，同为 900.0 与 600.0 秒。

**解析与归集证据**

- iOS 卡片与设备分组：`SupervisorModels.swift:235-267`。
- Android 卡片与设备分组：`SupervisorModels.kt:97-184`。
- 双端 provider 均调用 `supervision_card`：iOS `SupervisorDashboardView.swift:452-465`；Android `PlatformSupervisorProvider.kt:20-43`。

**结论**

监督看板核心阈值、卡片解析、设备分组与 provider 调用未发现 iOS/Android 分叉。两端共同缺口集中在实例明细未建模、`mentions` 未接线，以及 provider 层测试不足。

## 6. 测试缺口

### D1. 模型解析已有测试；provider 调用与边界场景未见覆盖

**已有 App 测试证据**

- Android：`android/app/src/test/java/wherevercode/agent/ui/supervisor/SupervisorTurnMappingTest.kt:8-79`，覆盖排队/派发映射、步骤计数合法性、`cards` 与 `device_groups` 解析、跨对象步骤计数不合并、任务状态到轮次状态映射。
- iOS：`ios/WhereverCodeAgentTests/TriadFeaturesTests.swift:6-90`，覆盖已确认步骤计数、`cards`/设备分组解析、顶层未契约步骤计数不冒充百分比、本地任务状态映射。

**未见覆盖的场景**

- Provider 对 MCP client 的工具调用：工具名 `supervision_card`、空参数、返回快照映射。静态检索 `PlatformSupervisorProvider`、`loadSnapshot(`、`supervision_card` 在测试目录中只命中模型解析测试，未命中 provider 调用测试。
- Owner/coordinator 可见、Agent scope 拒绝的 App 侧 mock 适配。
- 900 秒边界不判停摆、超过 900 秒判停摆；600 秒边界不告急、低于 600 秒告急。
- `device_groups` 滞后或缺失时的兜底；席位 `presence.instances` 若后续建模后的解析容错。
- 催办前置条件：席位存在当前任务才允许发送；当前 provider 代码有前置检查（Android `PlatformSupervisorProvider.kt:79-84`；iOS `SupervisorDashboardView.swift:498-505` 附近），但未见对应单测。

**平台测试对照**

- 私有仓 `test_supervision_card.py` 覆盖 scope 拒绝、900/600 边界、实例在场、空席位、排队数、coordinator 授权隐藏越界任务、工具调用不写库。
- 平台服务端测试不能替代 App provider 的客户端契约测试。

### D2. 本地编译、CI 与真机运行结果未证

本环境为 Linux Python 3.12，无 Swift、Xcode、Kotlin/Gradle 编译链。报告中的测试缺口为静态源码与测试目录检索结果；GitHub Actions 当次通过或失败、双端构建是否全绿、真机端到端是否通过，本审计不宣称已复核。

## 7. 文档与打包副本一致性

### E1. README 监督控制台发布口径与 main 源码口径需对齐

**证据**

- `README.md:44`：云端协作能力列出 WhereverCode 频道、任务队列、席位在线状态、协调者裁定工具。
- `README.md:53`：只读监督控制台标注「双端已实现，评审中，未合入主线」。
- 当前 App main 已存在：
  - iOS provider：`SupervisorDashboardView.swift:439-465`
  - Android provider：`PlatformSupervisorProvider.kt:12-43`
  - iOS 模型：`SupervisorModels.swift`
  - Android 模型：`SupervisorModels.kt`

**结论**

README 可能表达「发行二进制未含」，而源码已在 main；两者需要明确区分。若 README 继续把 main 源码中的功能写成未合入主线，后续维护者会误判接线位置与发布状态。

### E2. 公开仓打包本地平台副本滞后于私有仓 main

**证据**

- 公开仓打包副本：`server/wherevercode/src/wherevercode_server.py:4068`，`supervision_cards` 所在函数。
- 静态检索该公开副本未命中 `device_turn_report`、`device_groups`、`submit_device_turn_report` 等私有仓 main 已存在的设备轮次 overlay 相关符号。
- 远程私有仓 `wherevercode_server.py` blob SHA `a602a080a20b4ddd43cdf77e3d33aacf33eae52b`；公开仓本地文件与远程私有仓文件二进制不一致（公开副本 435089 字节；远程私有主文件 444839 字节）。

**结论**

本地优先平台副本与私有仓 main 可能存在版本差。若该副本只用于自托管包离线兜底，需要在打包流程或 README 中标明同步来源、版本 SHA 与允许滞后窗口；否则 App 在本地平台上可能拿到缺少设备轮次 overlay 的旧服务端行为。

**建议落地归属**

- 打包/发布流程：发布前从私有仓 main 指定已审核 SHA 刷新 scrubbed 副本，并在公开仓记录来源 SHA。
- 文档：说明本地平台副本与云端平台主实例的版本关系。

## 8. 死代码核查

### F1. 监督卡解析路径未见静态可证死代码

- Android `SupervisorSeatJson.parseSeats`：`SupervisorModels.kt:97-106`；被 `PlatformSupervisorProvider.kt:27` 调用。
- Android `parseDeviceGroups`：`SupervisorModels.kt:152-184`；被 `PlatformSupervisorProvider.kt:28` 调用。
- iOS `SupervisorSeat.list`：`SupervisorModels.swift:235-238`；被 `SupervisorDashboardView.swift:454` 调用。
- iOS `SupervisorSeat.deviceGroups`：`SupervisorModels.swift:240-243`；被 `SupervisorDashboardView.swift:455` 调用。

本审计未使用编译器构建参考图，不能排除其他未检索到的辅助函数为死代码；监督卡主解析路径本身已有调用方，不作为删除候选。

## 9. 开源卫生

### G1. 密钥与主机地址扫描

**已证证据**

- 公开仓源码检索命中的 `token`、`secret`、`password` 类字符串均位于测试、fixture 或 mock 代码；未发现生产 API key、生产口令或私钥块硬编码在 App 主源码。
- 固定平台主机常量：
  - iOS：`ios/WhereverCodeAgent/Services/SeatUplinkFrames.swift:13`
  - Android：`android/app/src/main/java/wherevercode/agent/core/platform/uplink/UplinkClient.kt:21`
- 私有仓已拉取的 `wherevercode_server.py` 未检索到硬编码生产 API key、密码、Bearer 令牌或私钥块。

**未证部分**

- 私有仓除 `wherevercode_server.py`、`device_turn_report.py`、`server_seats.py`、`server_oauth.py` 与已列出测试文件外的全文件密钥扫描：未证。连接器按文件读取，未遍历全仓做秘密扫描。
- 运行态令牌、Keystore、数据库内容、CI 日志与构建产物内是否夹带秘密：未证。
- 主机域名不属于秘密；是否改为配置注入，由维护者按发行策略决定。

## 10. 现有体系衔接核对

### 10.1 席位注册、心跳与实例查询：注册表与 App 调用对齐

**平台证据**

- `agent_channel_seat_register`：`wherevercode_server.py:5277-5288`。
- `agent_channel_seat_heartbeat`：`wherevercode_server.py:5289-5291` 起，建议 15 秒一次，45 秒无心跳判离线。
- 服务端注册与心跳实现：`wherevercode_server.py:3812-3843`；实例查询：`3899-3912`。

**App 证据**

- iOS：`ios/WhereverCodeAgent/Services/ChannelTransport.swift:173-199`，注册、心跳、下岗、实例查询调用组。
- Android：`android/app/src/main/java/wherevercode/agent/core/agent/PlatformChannelTransport.kt:519-570`，同名调用组。

**结论**

设备实例注册与心跳工具链在平台定义与 App 调用侧未见注册表缺口。监督看板缺口集中在实例明细未建模、`mentions` 发送侧未接线、provider 层测试与打包副本同步。

### 10.2 任务状态机语义未被本审计改动

本报告未建议修改 `queued`、`claimed`、`submitted`、`reviewing`、`approved` 等任务状态机语义。监督看板只读消费任务与席位状态；阈值、展示派生与设备轮次 overlay 不得回写任务状态。App 到展示态的映射见 iOS `SupervisorModels.swift:380-419` 与 Android `SupervisorModels.kt:267-301`。

## 11. 建议清单（审计建议，不代表本次已改代码）

1. 补充 App provider 单测：mock MCP client 校验 `supervision_card` 工具名、空参数、快照映射，以及 owner/coordinator/Agent scope 响应分支。
2. 若产品要求席位内多实例可见，App 席位模型增加只读 `presence.instances` 列表，字段沿用平台 `instance_id`、`state`、`healthy`、`accepting`、`last_seen`。
3. App 发帖传输层在已知结构化收件人 id 时补 `mentions`；未知收件人保持正文文本轨。
4. 刷新公开仓打包本地平台副本时记录来源私有仓 SHA；README 标明本地副本与云端主实例的版本关系。
5. README 区分「main 源码已包含监督控制台」与「发行包是否已包含监督控制台」，消除发布口径漂移。
6. 复核服务端测试与 App 测试的覆盖边界：服务端测试覆盖平台规则，App 测试覆盖客户端解析、provider 调用与展示派生，两者不互相替代。

## 12. 未证事项汇总

- App 运行态平台凭证 scope：未证。
- GitHub Actions 当次构建、测试、双端编译结果：未证。
- 私有仓全文件秘密扫描：未证。
- F1 之外是否存在编译器参考图确认后的死代码：未证。
- 生产库消息行状态：按任务要求不反查；采用给定事实作为输入。
- 公开仓打包副本与私有仓 main 的逐行差异清单：本报告只记录符号缺失与字节/SHA 不一致，未做全量逐行 diff 审计。

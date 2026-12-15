# 双端对齐整顿补验证报告（muse4）— 20261215align4

- 任务：4842df3253c84f8ab6a17fb50b8febb9「双端对齐整顿补验证-20261215align4」
- 仓库：huaerdaidai-gif/wherevercode-agent
- 基线：main `bb8b2bb35cb5ca388fa7001ca7d07b59e9d03fa5`（build 292；领单时复核 main 头与基线一致）
- 性质：只补验证、不改代码。本报告为唯一新增文件。
- 执行环境说明：本席为 Linux VM，无 iOS/Android 真机、无 iOS 模拟器、无已配对设备、无双端登录态。故下述四项的真机/截图呈现一律标 ⚠ NOT_RUN 并写明缺什么，不编造截图、不宣称真机验收；本轮实测部分为基线代码锚点核对（固定 SHA 读回）与可达性/补拍清单。

## 结论总表

| 项 | 代码锚点核对（基线实测） | 真机/截图呈现 | 缺什么 |
|---|---|---|---|
| N5 设备去重 | ✅ 安卓去重防线与单测在位；iOS 设备页两块结构在位 | ⚠ NOT_RUN | 双端各配对同一台 Hand 设备（292 双端均无已添加设备） |
| N7 iOS Agent 页/任务中心 | ✅ 路由与页面结构在位、可达 | ⚠ NOT_RUN | iOS 真机或模拟器 + 登录态 |
| I09 事件页 | ✅ 独立事件页三段在位、路由 activity 可达 | ⚠ NOT_RUN | iOS 真机/模拟器（且需本机有任务/事件/审计记录才有非空态） |
| D02 iOS 私聊名单 | ✅ 去重防线与单测在位 | ⚠ NOT_RUN | iOS 真机/模拟器 + 频道登录态（含 webseat 镜像与平台 id 并存名单） |

## 1) N5 设备去重验证方案与证据

任务前提：292 双端均无已添加设备，重复设备卡去重无验证条件。本轮复核与该前提一致：无配对条件，呈现验证 ⚠。

基线代码证据（安卓，固定 SHA 读回）：
- `android/.../core/transport/RemoteDeviceStore.kt:397-417` `standalonePairings`：同一设备 RemoteDevice 与 PairingRecord 双记录按 deviceId 合并，已添加设备一台只出一张卡（远程卡为准，配对记录不单独出卡）。
- 同文件 `:419-448` `unregisteredDiscoveredPeers`（2026-12-15 双卡修复）：已配对/已添加设备不再以“未配对”出现在附近列表；判定只认 deviceId 或指纹相等，不按名称/IP 猜测；发现结果内部同 deviceId/同指纹只留第一条。
- 同文件 `:464-491` `buildDevicePickerRows`：聊天选设备对话框与设备页同一合并口径，同 deviceId 只出一行。
- 调用点：`AgentScreenController.kt:215-230`（附近列表 + 已添加区）、`ConsoleSnapshot.kt:368`（控制台计数同口径）。
- 单测在位：`DeviceDedupeRenderTest.kt`（双记录只渲染一张卡）、`RemoteDeviceStoreTest.kt:325-366`（standalonePairings / unregisteredDiscoveredPeers 用例）。
- iOS 侧：`ios/WhereverCodeAgent/Views/DevicesView.swift:102-142` 设备页为「添加设备」+「已添加设备」两块，空态文案「还没有添加设备。」；路由 `devices` → DevicesView（FlagshipRouteDestinations.swift:109-110）。

补验证方案（有条件时执行，逐项截图）：
1. 同一台 Hand 设备分别与安卓、iOS 配对成功后，双端各拍设备页：已添加设备区该设备只出现一张卡，控制台设备计数与卡数一致。
2. 配对后保持该设备 mDNS 广播，拍附近/发现列表：已添加设备不再以“未配对”重复出现。
3. 聊天选设备对话框拍一张：同设备只出一行。
4. 反例：同名同 IP 的另一台未配对设备仍正常显示在附近列表（不被误杀）。
通过判据：1–3 无重复卡/行，4 不误杀；任一重复即判 N5 未销项。
⚠ 缺：可配对的同一台 Hand 设备 + 双端真机（292 现状双端无已添加设备）。

## 2) N7 iOS Agent 页 / 任务中心走查补拍清单

基线可达性（代码实测）：
- Agent 页：路由 `agents`（及 team/agentdetail 等）→ CollaborationAndAgentsScreen（FlagshipRouteDestinations.swift:105-106）；抽屉入口 FlagshipApp.swift:106 `.init(id: "agents", title: "Agent", parent: .projects, group: "协作", p0: true)`。页面两块：「添加 Agent」(:1551-1561) +「已添加的 Agent（N）」(:1564, :1695，含网页席位行 WebSeatViews.swift:590)。
- 任务中心：路由 `tasks`（FlagshipRouteDestinations.swift:62）；抽屉入口 FlagshipApp.swift:88 `title: "任务中心", group: "任务", p0: true`。contracts/route_acceptance.csv:7 记可达路径：一级抽屉「项目」→ 二级分组「任务」→ tasks，Segmented 切换本地/平台任务。
结论：两页路由与入口在基线均在位、可达（代码层）；292 两页呈现 NOT_RUN 维持，待补拍。

补拍清单（iOS 真机/模拟器，build 292，逐项截图并注状态）：
Agent 页：
- [ ] 抽屉「协作 → Agent」入口与页标题
- [ ] 「添加 Agent」块与添加弹窗（自动发现入口）
- [ ] 「已添加的 Agent（N）」列表（含网页席位行如有）与空态
- [ ] 点任一 Agent 进详情/返回路径
任务中心：
- [ ] 抽屉「项目 → 任务 → 任务中心」入口与页标题
- [ ] 本地/平台 Segmented 两段各一张
- [ ] 队列/待审批/历史（或等价分组）与空态
- [ ] 点任一任务进详情/返回路径；下拉刷新后状态
通过判据：入口可达、标题与入口同名、两块/两段结构与安卓形态对齐、无白屏/崩溃；截图缺项逐项标 ⚠。
⚠ 缺：iOS 真机或模拟器 + 登录态（本席环境无）。

## 3) I09 事件页呈现补拍

基线代码证据：独立事件页 `EventTrailScreen` 在 FlagshipRouteDestinations.swift:8854（任务所述 :8854 与基线一致），路由 `activity` → EventTrailScreen（:134-136，注释“I09 独立事件页…不再混在系统子页”）。三段齐全：
- 任务状态轨迹（审计）：:8865-8884，空态「暂无本机任务，尚无任务状态轨迹」，行含当前状态与轨迹条数，accessibilityIdentifier `events.taskTrail.<taskId>`；
- 实时事件流：:8886-8897，空态「暂无实时事件」，标题带计数；
- 审计流水：:8899-8907，空态「暂无工具、审批与唤醒审计记录」。
数据源为本机真实记录（LocalTaskStore.task_events / InMemoryEventLog / approvalStore.auditTrail，:8841-8844），无记录如实空态。页面 accessibilityIdentifier `events.trailPage`（:8909），支持下拉刷新。
结论：三段结构与可达性代码层 ✅；292 无截图，呈现 ⚠ NOT_RUN。

补拍清单：
- [ ] 入口路径截图（到 activity 事件页）
- [ ] 三段同屏/滚动各一张：轨迹段、实时流段、审计段（标题与计数可见）
- [ ] 非空态优先：本机先产生一条任务状态迁移/事件/审批后再拍；只能拍到空态时注明空态原因
通过判据：三段标题齐全、空态文案如上、非空时轨迹行格式「kind：from → to」。
⚠ 缺：iOS 真机/模拟器；非空态另需本机任务/事件/审计记录。

## 4) D02 iOS 私聊名单呈现补拍

基线代码证据：去重防线在 `ios/WhereverCodeAgent/Models/Models.swift:275-313`（任务所述 :275-317 与基线一致）：
- `stableSeatId`（:279-284）：剥 `webseat-` 前缀，镜像 id 与平台 id 归一为同一席位键；
- `deduplicatedByStableSeatId`（:290-313）：按 stableSeatId 去重、首现胜出、保序，存活的镜像条目归一为平台 id（私聊指向真实席位）；
- 接线点：ChannelInfo 构造/解码两处均调用（Models.swift:346, :381），私聊候选名单取自去重后 participantDetails。
- 单测在位：`ChannelCollaborationTests.swift:25` `testD02ParticipantDedupeByStableSeatId`（webseat-claude-web + claude-web + 重复 claude-web + codex → 单个 Claude 行指向平台 id）。
任务前提：292 安卓 Claude 在线 1 个；iOS 名单真机呈现未拍。本轮维持该口径，iOS 呈现 ⚠ NOT_RUN。

补拍清单（iOS 真机/模拟器 + 频道登录态）：
- [ ] 发起私聊名单全屏截图：Claude（网页版）只出现 1 行
- [ ] 名单中其他席位各 1 行、无镜像/平台双行
- [ ] 点 Claude 行进入私聊，标题/对象为真实席位（非 webseat 镜像）
通过判据：同席位单行且可达真实私聊；出现双行即判 D02 未销项。
⚠ 缺：iOS 真机/模拟器 + 含 webseat 镜像与平台 id 并存的频道登录态。

## 未验汇总

- 四项真机/截图呈现全部 ⚠ NOT_RUN，缺口如上逐项写明；本报告不含任何截图证据路径（无实拍）。
- 本轮实测仅为基线固定 SHA 的代码锚点读回与路由可达性核对；单测仅核对在位，未在本机运行（无 iOS/Android 工具链），其通过与否以分支 CI 三线结果为准。
- 未合 main、未部署、未发版。

# 双端功能注册表全量对账审计报告

- 工单：`7f6149a412b34176a87b1bf1df04232d`《双端功能注册表全量对账》
- 审计席：小豆；审查：Muse；边界：只读审计，未改代码、未改注册表、未触生产。
- 公开仓基线：`huaerdaidai-gif/wherevercode-agent`，`main` SHA `31f24589c3d15e8eaf527de2231cdbd30f4b0686`。
- 审计日期：2026-12-02；证据均为上述基线源码静态证据；真机/模拟器运行验收不在本报告结论内。

## 1. 结论摘要

- EntryRegistry 条目：iOS 90 条、Android 90 条，ID 一一对应；双端注册表状态语义对齐（iOS `implemented/todo` ↔ Android `IMPLEMENTED/TODO`），各 41 条已实现、49 条待开发。
- 路由契约：`contracts/routes_wiring.json` 71 条，`contracts/route_acceptance.csv` 71 条；iOS `FlagshipRoutes` 71 条，Android `FlagshipRoutes` 70 条；缺失路由为 `supervision`（iOS、JSON、CSV 均有，Android 路由注册表无）。
- 任务说明写“89 项”，源码注册表与 iOS 测试均为 90 条；本报告以源码基线为准，89/90 计数差异列为元数据漂移，不推断为功能缺失。
- 本次未读取生产库、未运行双端构建或真机用例；凡代码中未找到处理器、屏控制器或契约组件的条目，结论写“未证/占位”，不补造实现。

### 1.1 汇总计数

| 结论类别 | 条数 |
|---|---:|
| 已实现 | 30 |
| 部分实现 | 45 |
| 标注存疑 | 2 |
| 仅注册占位 | 13 |

| 严重度 | 条数 |
|---|---:|
| Info | 43 |
| Low | 40 |
| Medium | 7 |

## 2. 审计口径与证据文件

### 2.1 注册表与路由源文件

| 侧/契约 | 文件 | 证据位置 |
|---|---|---|
| iOS 入口注册表 | `ios/WhereverCodeAgent/Data/EntryRegistry.swift` | `ENTRIES` 定义 L51–L153；每条行号见下表 |
| Android 入口注册表 | `android/app/src/main/java/wherevercode/agent/ui/EntryRegistry.kt` | `ENTRIES` 定义 L56–L388；每条行号见下表 |
| iOS 路由注册表 | `ios/WhereverCodeAgent/FlagshipUI/FlagshipApp.swift` | `FlagshipRoutes.all` L76–L150 |
| Android 路由注册表 | `android/app/src/main/java/wherevercode/agent/ui/flagship/FlagshipApp.kt` | `FlagshipRoutes.all` L5–L79 |
| iOS 适配器状态 | `ios/WhereverCodeAgent/FlagshipUI/AppFlagshipCapabilities.swift` | 已接线集合 L8–L23；待接集合 L26–L31；平台限制 L34–L36；状态判定 L76–L115 |
| Android 适配器状态 | `android/app/src/main/java/wherevercode/agent/ui/flagship/AppFlagshipCapabilities.kt` | 历史实测集合 L38–L55；未验收集合 L58–L61；route→entry 映射 L64–L90 |
| Android 注册表行分发 | `android/app/src/main/java/wherevercode/agent/MainActivity.kt` | `openRegistryEntry` L5970–L5991；功能中心行点按 L2160–L2164；功能中心特殊拦截 L1590–L1593 |
| 路由契约 JSON | `contracts/routes_wiring.json` | 71 条 route 记录 |
| 验收契约 CSV | `contracts/route_acceptance.csv` | 71 条 route 记录；状态列与 EntryRegistry 两态口径不同，不可直接等同 |

### 2.2 结论分档定义

- **已实现**：注册表双端均标已实现；路由/目标在源码中可定位；适配器未把该路由判为纯 `planned`；真机端到端验收仍未证。
- **部分实现**：存在单侧接入、父流程锚点、适配器待接、抽屉/导航可解析但路由屏滞后，或注册表动作未接线但后端/父流程存在。
- **仅注册占位**：注册表有条目，但未发现双端实现锚点；契约路由为设计预留。
- **标注存疑**：注册表标已实现，但代码证据显示动作未接线、UI 显式未开放或组件缺口；需维护者复核标注。

### 2.3 口径限制

- CSV 五态：`IMPLEMENTED_UNVERIFIED`、`ADAPTER_PENDING`、`DESIGN_ONLY`、`UNSUPPORTED`；EntryRegistry 只有“已实现/待开发”。CSV 未验收不等于 EntryRegistry 已实现，CSV 待接/设计预留也不等于注册表待开发条目错误。
- Android `SCREEN` 目标按注册表注释由父入口带参数打开；功能中心注册表行本身不走 `openRegistryEntry` 的 SCREEN 直达分支。下表区分“注册表行直达”与“父屏内能力锚点”。
- 未在源码中检索到对应处理器/控制器的，不依据 CSV 名称反推实现成立。

## 3. 高优先级漂移与标注问题

| 条目 ID | 标题 | 路由 | 问题 | 严重度 | 证据 |
|---|---|---|---|---|---|
| `feature_quick_actions` | 快速操作与自定义快捷入口 | `compose` | 标注存疑：Android 注册表动作 `quick_actions` 未在 `openRegistryEntry` 处理，仓内未检索到对应动作处理器。 | Medium | iOS L62；Android L86；iOS 适配器 `implemented`；Android 适配器 `historical`；CSV `IMPLEMENTED_UNVERIFIED`；补充代码锚点：Android `MainActivity.kt:L5985–L5988`；注册表 `EntryRegistry.kt:L86–L88`。 |
| `feature_voice_multimodal` | 语音与多模态 | `voice` | 标注存疑：Android 注册表标已实现；草稿语音识别可用，但语音波形模式 toast 未开放，且动作 `voice` 未在 `openRegistryEntry` 接线。 | Medium | iOS L64；Android L93；iOS 适配器 `implemented`；Android 适配器 `planned`；CSV `IMPLEMENTED_UNVERIFIED`；补充代码锚点：Android `MainActivity.kt:L2736–L2743`（草稿语音识别）；`L2745–L2747`（波形语音未开放）；`L5985–L5988`（ACTION 分支未列 `voice`）。 |
| `feature_create_task` | 新建任务 | `compose` | 部分实现：任务提交后端/父流程存在，但注册表 `create_task` 动作未接到 `openRegistryEntry`。 | Medium | iOS L85；Android L163；iOS 适配器 `implemented`；Android 适配器 `historical`；CSV `IMPLEMENTED_UNVERIFIED`；补充代码锚点：Android `MainActivity.kt:L5985–L5988`；`TaskComposer.kt:L10–L30`。 |
| `feature_message_center` | 消息中心 | `notifications` | 部分实现：消息中心抽屉目标可解析；notifications 路由 iOS 为 ADAPTER_PENDING、Android 适配器 planned，CSV 记 Android MISSING。 | Medium | iOS L101；Android L216；iOS 适配器 `adapterPending`；Android 适配器 `planned`；CSV `ADAPTER_PENDING` |
| `nav_devices` | 设备 | `devices` | 部分实现：适配器待接或单侧接线。 | Medium | iOS L107；Android L230；iOS 适配器 `adapterPending`；Android 适配器 `historical`；CSV `ADAPTER_PENDING` |
| `feature_device_detail` | 设备详情 | `devicedetail` | 部分实现：适配器待接或单侧接线。 | Medium | iOS L124；Android L292；iOS 适配器 `adapterPending`；Android 适配器 `historical`；CSV `ADAPTER_PENDING` |
| `feature_model_routing` | 智能模型路由 | `modelroute` | 部分实现：模型抽屉目标可解析；modelroute 路由 iOS ADAPTER_PENDING、Android planned，CSV 记 Android MISSING。 | Medium | iOS L129；Android L311；iOS 适配器 `adapterPending`；Android 适配器 `planned`；CSV `ADAPTER_PENDING` |

## 4. 逐条对账表

| # | 条目 ID | 标题 | routeId | iOS 注册表/证据 | Android 注册表/证据 | iOS 适配器 | Android 适配器/目标 | 契约 CSV | 结论 | 严重度 |
|---:|---|---|---|---|---|---|---|---|---|---|
| 1 | `home_dev_app` | 开发一个 App | `chat` | L53（已实现） | L58（已实现，建议填充 `开发一个 App：`；已接线） | `implemented` | `historical` | `IMPLEMENTED_UNVERIFIED`；Android：MainActivity / HomeScreenController / screen_chat.xml | 已实现：静态注册表、路由与目标接线已核；真机端到端验收未证。 | Info |
| 2 | `home_import_project` | 导入项目并交付 | `projects` | L54（已实现） | L61（已实现，建议填充 `导入项目并交付：`；已接线） | `implemented` | `historical` | `IMPLEMENTED_UNVERIFIED`；Android：ProjectScreenController / ProjectStore | 已实现：静态注册表、路由与目标接线已核；真机端到端验收未证。 | Info |
| 3 | `home_organize_team` | 组织多 Agent 团队 | `agents` | L55（已实现） | L64（已实现，建议填充 `组织多 Agent 团队：`；已接线） | `implemented` | `historical` | `IMPLEMENTED_UNVERIFIED`；Android：AgentScreenController / AgentStore | 已实现：静态注册表、路由与目标接线已核；真机端到端验收未证。 | Info |
| 4 | `home_automation` | 自动化任务 | `automation` | L56（已实现） | L67（已实现，建议填充 `自动化任务：`；已接线） | `planned` | `planned` | `DESIGN_ONLY`；Android：MISSING | 部分实现：首页建议仅填充意图文本；automation 路由在双端适配器均为 planned/DESIGN_ONLY。 | Low |
| 5 | `home_search` | 会话 | `history` | L57（已实现） | L70（已实现，抽屉 `history_search`；已接线） | `implemented` | `historical` | `IMPLEMENTED_UNVERIFIED`；Android：SessionListController / ConversationStore | 已实现：静态注册表、路由与目标接线已核；真机端到端验收未证。 | Info |
| 6 | `home_new` | 新建 | `chat` | L58（已实现） | L73（已实现，抽屉 `new_conversation`；已接线） | `implemented` | `historical` | `IMPLEMENTED_UNVERIFIED`；Android：MainActivity / HomeScreenController / screen_chat.xml | 已实现：静态注册表、路由与目标接线已核；真机端到端验收未证。 | Info |
| 7 | `nav_chat` | 对话 | `chat` | L59（已实现） | L76（已实现，抽屉 `new_conversation`；已接线） | `implemented` | `historical` | `IMPLEMENTED_UNVERIFIED`；Android：MainActivity / HomeScreenController / screen_chat.xml | 已实现：静态注册表、路由与目标接线已核；真机端到端验收未证。 | Info |
| 8 | `nav_history` | 会话 | `history` | L60（已实现） | L79（已实现，抽屉 `history_search`；已接线） | `implemented` | `historical` | `IMPLEMENTED_UNVERIFIED`；Android：SessionListController / ConversationStore | 已实现：静态注册表、路由与目标接线已核；真机端到端验收未证。 | Info |
| 9 | `feature_auto_exec` | 对话中自动执行 | `conversation` | L61（待开发） | L82（待开发，TODO ``；待开发占位） | `implemented` | `historical` | `IMPLEMENTED_UNVERIFIED`；Android：ChatViewModel / ChatTurnView | 部分实现：注册表诚实标待开发，代码/父流程或单侧接入存在锚点。 | Low |
| 10 | `feature_quick_actions` | 快速操作与自定义快捷入口 | `compose` | L62（已实现） | L86（已实现，动作 `quick_actions`；未接线） | `implemented` | `historical` | `IMPLEMENTED_UNVERIFIED`；Android：ChatTaskDispatcher / TaskStore.createTask；补充代码锚点：Android `MainActivity.kt:L5985–L5988`；注册表 `EntryRegistry.kt:L86–L88`。 | 标注存疑：Android 注册表动作 `quick_actions` 未在 `openRegistryEntry` 处理，仓内未检索到对应动作处理器。 | Medium |
| 11 | `feature_global_search` | 全局搜索 | `search` | L63（待开发） | L89（待开发，TODO ``；待开发占位） | `implemented` | `planned` | `IMPLEMENTED_UNVERIFIED`；Android：MISSING (Android 未实现统一搜索页) | 部分实现：注册表诚实标待开发，代码/父流程或单侧接入存在锚点。 | Low |
| 12 | `feature_voice_multimodal` | 语音与多模态 | `voice` | L64（已实现） | L93（已实现，动作 `voice`；未接线） | `implemented` | `planned` | `IMPLEMENTED_UNVERIFIED`；Android：PlusMenuSheet / ChatAttachment；补充代码锚点：Android `MainActivity.kt:L2736–L2743`（草稿语音识别）；`L2745–L2747`（波形语音未开放）；`L5985–L5988`（ACTION 分支未列 `voice`）。 | 标注存疑：Android 注册表标已实现；草稿语音识别可用，但语音波形模式 toast 未开放，且动作 `voice` 未在 `openRegistryEntry` 接线。 | Medium |
| 13 | `feature_long_memory` | 长期记忆 | `memory` | L65（待开发） | L96（待开发，TODO ``；待开发占位） | `implemented` | `planned` | `IMPLEMENTED_UNVERIFIED`；Android：MISSING | 部分实现：注册表诚实标待开发，代码/父流程或单侧接入存在锚点。 | Low |
| 14 | `feature_context_manager` | 上下文管理 | `context` | L66（待开发） | L100（待开发，TODO ``；待开发占位） | `implemented` | `planned` | `IMPLEMENTED_UNVERIFIED`；Android：ChatViewModel / ProjectStore | 部分实现：注册表诚实标待开发，代码/父流程或单侧接入存在锚点。 | Low |
| 15 | `feature_deep_research` | 深度研究 | `research` | L67（待开发） | L104（待开发，TODO ``；待开发占位） | `implemented` | `planned` | `IMPLEMENTED_UNVERIFIED`；Android：MISSING | 部分实现：注册表诚实标待开发，代码/父流程或单侧接入存在锚点。 | Low |
| 16 | `nav_projects` | 项目 | `projects` | L70（已实现） | L110（已实现，抽屉 `projects`；已接线） | `implemented` | `historical` | `IMPLEMENTED_UNVERIFIED`；Android：ProjectScreenController / ProjectStore | 已实现：静态注册表、路由与目标接线已核；真机端到端验收未证。 | Info |
| 17 | `nav_running_tasks` | 任务 | `tasks` | L71（已实现） | L113（已实现，抽屉 `tasks`；已接线） | `implemented` | `historical` | `IMPLEMENTED_UNVERIFIED`；Android：MainActivity.refreshTasks / TaskStore | 已实现：静态注册表、路由与目标接线已核；真机端到端验收未证。 | Info |
| 18 | `nav_results` | 成果 | `artifacts` | L72（已实现） | L116（已实现，抽屉 `results`；已接线） | `implemented` | `historical` | `IMPLEMENTED_UNVERIFIED`；Android：ResultsScreenController / ResultsAggregation | 已实现：静态注册表、路由与目标接线已核；真机端到端验收未证。 | Info |
| 19 | `feature_task_detail` | 任务详情 | `taskdetail` | L73（已实现） | L119（已实现，屏目标 `task_detail`；注册表行直达未接线（父屏内能力另见契约组件）） | `implemented` | `historical` | `IMPLEMENTED_UNVERIFIED`；Android：TaskDetailController / TaskControlActions | 已实现：静态注册表、路由与目标接线已核；真机端到端验收未证。 | Info |
| 20 | `feature_project_files` | 项目文件与代码 | `files` | L74（已实现） | L122（已实现，屏目标 `project_files`；注册表行直达未接线（父屏内能力另见契约组件）） | `implemented` | `historical` | `IMPLEMENTED_UNVERIFIED`；Android：ProjectScreenController / WorkspaceBrowser | 已实现：静态注册表、路由与目标接线已核；真机端到端验收未证。 | Info |
| 21 | `feature_project_overview` | 项目概览 | `projectdetail` | L75（已实现） | L125（已实现，屏目标 `project_detail`；注册表行直达未接线（父屏内能力另见契约组件）） | `implemented` | `historical` | `IMPLEMENTED_UNVERIFIED`；Android：ProjectScreenController / ProjectStore | 已实现：静态注册表、路由与目标接线已核；真机端到端验收未证。 | Info |
| 22 | `feature_change_diff` | 变更对比 | `diff` | L76（已实现） | L128（已实现，屏目标 `diff`；注册表行直达未接线（父屏内能力另见契约组件）） | `implemented` | `planned` | `IMPLEMENTED_UNVERIFIED`；Android：WorkspaceEdit / LineDiff | 部分实现：Android 适配器状态滞后；抽屉/父屏目标可解析。 | Low |
| 23 | `feature_terminal_logs` | 终端与日志 | `terminal` | L77（待开发） | L131（待开发，TODO ``；待开发占位） | `unsupported` | `planned` | `UNSUPPORTED`；Android：MISSING (Android 亦禁止伪装可用)；补充代码锚点：iOS `AppFlagshipCapabilities.swift:L34–L36,L77–L81`；CSV `terminal` 记 Android MISSING/禁止伪装可用。 | 仅注册占位：平台限制路由；双端不伪装本地 Shell，CSV 记 UNSUPPORTED。 | Info |
| 24 | `feature_git_worktree` | Git 与工作树 | `git` | L78（待开发） | L135（待开发，TODO ``；待开发占位） | `adapterPending` | `planned` | `ADAPTER_PENDING`；Android：ProjectScreenController / GitHostApiClient | 部分实现：适配器待远端/配对接线。 | Low |
| 25 | `feature_run_preview` | 运行预览 | `preview` | L79（待开发） | L139（待开发，TODO ``；待开发占位） | `planned` | `planned` | `DESIGN_ONLY`；Android：MISSING | 仅注册占位：未发现双端实现锚点；契约/路由为设计预留。 | Info |
| 26 | `feature_browser_workbench` | 浏览器工作台 | `browser` | L80（待开发） | L143（待开发，TODO ``；待开发占位） | `planned` | `planned` | `DESIGN_ONLY`；Android：MISSING | 仅注册占位：未发现双端实现锚点；契约/路由为设计预留。 | Info |
| 27 | `feature_test_matrix` | 测试矩阵 | `testmatrix` | L81（待开发） | L147（待开发，TODO ``；待开发占位） | `planned` | `planned` | `DESIGN_ONLY`；Android：MISSING | 仅注册占位：未发现双端实现锚点；契约/路由为设计预留。 | Info |
| 28 | `feature_plan_checkpoints` | 计划与检查点 | `plan` | L82（待开发） | L151（待开发，TODO ``；待开发占位） | `implemented` | `planned` | `IMPLEMENTED_UNVERIFIED`；Android：MISSING (Android 原生页未单独接线) | 部分实现：注册表诚实标待开发，代码/父流程或单侧接入存在锚点。 | Low |
| 29 | `feature_queue_schedule` | 队列与调度 | `queue` | L83（待开发） | L155（待开发，TODO ``；待开发占位） | `implemented` | `planned` | `IMPLEMENTED_UNVERIFIED`；Android：TaskScheduler | 部分实现：注册表诚实标待开发，代码/父流程或单侧接入存在锚点。 | Low |
| 30 | `feature_code_review` | 代码审查 | `review` | L84（待开发） | L159（待开发，TODO ``；待开发占位） | `implemented` | `planned` | `IMPLEMENTED_UNVERIFIED`；Android：ResultsScreenController / PipelineOrchestrator.recordReview | 部分实现：注册表诚实标待开发，代码/父流程或单侧接入存在锚点。 | Low |
| 31 | `feature_create_task` | 新建任务 | `compose` | L85（已实现） | L163（已实现，动作 `create_task`；未接线） | `implemented` | `historical` | `IMPLEMENTED_UNVERIFIED`；Android：ChatTaskDispatcher / TaskStore.createTask；补充代码锚点：Android `MainActivity.kt:L5985–L5988`；`TaskComposer.kt:L10–L30`。 | 部分实现：任务提交后端/父流程存在，但注册表 `create_task` 动作未接到 `openRegistryEntry`。 | Medium |
| 32 | `feature_auto_loop` | Auto-loop 自主循环 | `autoloop` | L86（待开发） | L166（待开发，TODO ``；待开发占位） | `planned` | `planned` | `DESIGN_ONLY`；Android：MISSING | 仅注册占位：未发现双端实现锚点；契约/路由为设计预留。 | Info |
| 33 | `feature_loop_guardrails` | 循环安全护栏 | `loopguard` | L87（待开发） | L170（待开发，TODO ``；待开发占位） | `adapterPending` | `planned` | `ADAPTER_PENDING`；Android：PipelineOrchestrator | 部分实现：适配器待远端/配对接线。 | Low |
| 34 | `feature_workflow_templates` | 工作流模板 | `templates` | L88（待开发） | L174（待开发，TODO ``；待开发占位） | `adapterPending` | `planned` | `ADAPTER_PENDING`；Android：MISSING | 部分实现：适配器待远端/配对接线。 | Low |
| 35 | `feature_automation_center` | 自动化中心 | `automation` | L89（待开发） | L178（待开发，TODO ``；待开发占位） | `planned` | `planned` | `DESIGN_ONLY`；Android：MISSING | 仅注册占位：未发现双端实现锚点；契约/路由为设计预留。 | Info |
| 36 | `feature_create_automation` | 创建自动化 | `automaker` | L90（待开发） | L182（待开发，TODO ``；待开发占位） | `planned` | `planned` | `DESIGN_ONLY`；Android：MISSING | 仅注册占位：未发现双端实现锚点；契约/路由为设计预留。 | Info |
| 37 | `feature_triggers_wakeup` | 触发器与唤醒 | `triggers` | L91（待开发） | L186（待开发，TODO ``；待开发占位） | `planned` | `planned` | `DESIGN_ONLY`；Android：MISSING | 仅注册占位：未发现双端实现锚点；契约/路由为设计预留。 | Info |
| 38 | `feature_code_editor` | 代码编辑器 | `editor` | L92（已实现） | L190（已实现，屏目标 `code_editor`；注册表行直达未接线（父屏内能力另见契约组件）） | `implemented` | `historical` | `IMPLEMENTED_UNVERIFIED`；Android：WorkspaceEdit / LineDiff | 已实现：静态注册表、路由与目标接线已核；真机端到端验收未证。 | Info |
| 39 | `nav_channels` | 频道 | `channels` | L95（已实现） | L195（已实现，抽屉 `team_channel`；已接线） | `implemented` | `historical` | `IMPLEMENTED_UNVERIFIED`；Android：TeamChannelController | 已实现：静态注册表、路由与目标接线已核；真机端到端验收未证。 | Info |
| 40 | `nav_team_channel` | 频道 | `channel` | L96（已实现） | L198（已实现，抽屉 `team_channel`；已接线） | `implemented` | `historical` | `IMPLEMENTED_UNVERIFIED`；Android：TeamChannelController / ChannelAgentRelay | 已实现：静态注册表、路由与目标接线已核；真机端到端验收未证。 | Info |
| 41 | `feature_channel_manage` | 频道管理 | `channels` | L97（已实现） | L201（已实现，动作 `channel_manage`；已接线） | `implemented` | `historical` | `IMPLEMENTED_UNVERIFIED`；Android：TeamChannelController | 已实现：静态注册表、路由与目标接线已核；真机端到端验收未证。 | Info |
| 42 | `feature_channel_files` | 频道文件 | `channels` | L98（待开发） | L204（待开发，TODO ``；待开发占位） | `implemented` | `historical` | `IMPLEMENTED_UNVERIFIED`；Android：TeamChannelController | 部分实现：注册表诚实标待开发，代码/父流程或单侧接入存在锚点。 | Low |
| 43 | `feature_direct_message` | 私聊服务 | `channel` | L99（待开发） | L208（待开发，TODO ``；待开发占位） | `implemented` | `historical` | `IMPLEMENTED_UNVERIFIED`；Android：TeamChannelController / ChannelAgentRelay | 部分实现：注册表诚实标待开发，代码/父流程或单侧接入存在锚点。 | Low |
| 44 | `feature_team_space` | 团队空间 | `team` | L100（待开发） | L212（待开发，TODO ``；待开发占位） | `adapterPending` | `historical` | `ADAPTER_PENDING`；Android：AgentScreenController / MemberManager | 部分实现：注册表诚实标待开发，代码/父流程或单侧接入存在锚点。 | Low |
| 45 | `feature_message_center` | 消息中心 | `notifications` | L101（已实现） | L216（已实现，抽屉 `message_center`；已接线） | `adapterPending` | `planned` | `ADAPTER_PENDING`；Android：MISSING | 部分实现：消息中心抽屉目标可解析；notifications 路由 iOS 为 ADAPTER_PENDING、Android 适配器 planned，CSV 记 Android MISSING。 | Medium |
| 46 | `feature_brain` | 大脑 | `models` | L104（已实现） | L221（已实现，抽屉 `tools_connections`；已接线） | `implemented` | `historical` | `IMPLEMENTED_UNVERIFIED`；Android：BrainLoginRows / BrainConfigStore | 已实现：静态注册表、路由与目标接线已核；真机端到端验收未证。 | Info |
| 47 | `nav_control` | 控制 | `control` | L105（已实现） | L224（已实现，抽屉 `console`；已接线） | `planned` | `planned` | `未入契约 CSV`；Android：未入契约 CSV；补充代码锚点：iOS `FlagshipApp.swift:L731–L734`；Android `MainActivity.kt:L2233,L2265`。 | 已实现：控制台导航入口，不属于 FlagshipRoute 屏。 | Info |
| 48 | `nav_team` | Agent 与团队 | `agents` | L106（已实现） | L227（已实现，抽屉 `agents_team`；已接线） | `implemented` | `historical` | `IMPLEMENTED_UNVERIFIED`；Android：AgentScreenController / AgentStore | 已实现：静态注册表、路由与目标接线已核；真机端到端验收未证。 | Info |
| 49 | `nav_devices` | 设备 | `devices` | L107（已实现） | L230（已实现，抽屉 `devices`；已接线） | `adapterPending` | `historical` | `ADAPTER_PENDING`；Android：RemoteDeviceStore / PairingClient | 部分实现：适配器待接或单侧接线。 | Medium |
| 50 | `nav_tools` | 工具与连接 | `connections` | L108（已实现） | L233（已实现，抽屉 `tools_connections`；已接线） | `implemented` | `historical` | `IMPLEMENTED_UNVERIFIED`；Android：BrainLoginRows / McpServerManager | 已实现：静态注册表、路由与目标接线已核；真机端到端验收未证。 | Info |
| 51 | `nav_pending_approval` | 待审批 | `approvals` | L109（已实现） | L236（已实现，抽屉 `console`；已接线） | `implemented` | `historical` | `IMPLEMENTED_UNVERIFIED`；Android：AndroidApprovalGate / ApprovalBroker / ExecutionFence | 已实现：静态注册表、路由与目标接线已核；真机端到端验收未证。 | Info |
| 52 | `nav_mcp_plugins` | MCP / 插件 | `mcp` | L110（已实现） | L239（已实现，抽屉 `mcp_plugins`；已接线） | `implemented` | `historical` | `IMPLEMENTED_UNVERIFIED`；Android：McpPluginScreenController / McpServerManager | 已实现：静态注册表、路由与目标接线已核；真机端到端验收未证。 | Info |
| 53 | `nav_models_skills` | 模型与技能 | `models` | L111（待开发） | L242（待开发，TODO ``；待开发占位） | `implemented` | `historical` | `IMPLEMENTED_UNVERIFIED`；Android：BrainLoginRows / BrainConfigStore | 部分实现：注册表诚实标待开发，代码/父流程或单侧接入存在锚点。 | Low |
| 54 | `nav_custom_modules` | 自定义模块 | `extensions` | L112（待开发） | L246（待开发，TODO ``；待开发占位） | `adapterPending` | `planned` | `ADAPTER_PENDING`；Android：McpPluginScreenController / ExtensionRegistry | 部分实现：适配器待远端/配对接线。 | Low |
| 55 | `feature_topology` | 团队拓扑 | `orchestrator` | L113（待开发） | L250（待开发，TODO ``；待开发占位） | `planned` | `planned` | `DESIGN_ONLY`；Android：MISSING | 仅注册占位：未发现双端实现锚点；契约/路由为设计预留。 | Info |
| 56 | `feature_usage_cost` | 用量与成本 | `usage` | L114（待开发） | L254（待开发，TODO ``；待开发占位） | `adapterPending` | `planned` | `ADAPTER_PENDING`；Android：MISSING | 部分实现：适配器待远端/配对接线。 | Low |
| 57 | `feature_run_logs` | 运行日志 | `activity` | L115（已实现） | L258（已实现，抽屉 `console`；已接线） | `implemented` | `historical` | `IMPLEMENTED_UNVERIFIED`；Android：ConsoleScreenController / ConsoleWsFeed | 已实现：静态注册表、路由与目标接线已核；真机端到端验收未证。 | Info |
| 58 | `feature_unified_access` | 统一接入与通信中心 | `connections` | L116（待开发） | L261（待开发，TODO ``；待开发占位） | `implemented` | `historical` | `IMPLEMENTED_UNVERIFIED`；Android：BrainLoginRows / McpServerManager | 部分实现：注册表诚实标待开发，代码/父流程或单侧接入存在锚点。 | Low |
| 59 | `feature_agent_detail` | Agent 详情 | `agentdetail` | L117（已实现） | L265（已实现，屏目标 `agent_detail`；注册表行直达未接线（父屏内能力另见契约组件）） | `implemented` | `historical` | `IMPLEMENTED_UNVERIFIED`；Android：AgentScreenController / AgentStore | 已实现：静态注册表、路由与目标接线已核；真机端到端验收未证。 | Info |
| 60 | `feature_orchestration` | 协作编排 | `delegate` | L118（待开发） | L268（待开发，TODO ``；待开发占位） | `implemented` | `planned` | `IMPLEMENTED_UNVERIFIED`；Android：AgentScreenController / TaskScheduler | 部分实现：注册表诚实标待开发，代码/父流程或单侧接入存在锚点。 | Low |
| 61 | `feature_import_agent` | 导入现有 Agent | `agentimport` | L119（待开发） | L272（待开发，TODO ``；待开发占位） | `adapterPending` | `planned` | `ADAPTER_PENDING`；Android：AgentScreenController / AgentStore | 部分实现：适配器待远端/配对接线。 | Low |
| 62 | `feature_session_handoff` | Agent 会话续接 | `agentresume` | L120（待开发） | L276（待开发，TODO ``；待开发占位） | `adapterPending` | `planned` | `ADAPTER_PENDING`；Android：ChatViewModel / ControlPlane (PARTIAL) | 部分实现：适配器待远端/配对接线。 | Low |
| 63 | `feature_agent_compare` | 多 Agent 对比 | `agentcompare` | L121（待开发） | L280（待开发，TODO ``；待开发占位） | `planned` | `planned` | `DESIGN_ONLY`；Android：MISSING | 仅注册占位：未发现双端实现锚点；契约/路由为设计预留。 | Info |
| 64 | `feature_visual_orchestration` | 可视化编排 | `orchestrator` | L122（待开发） | L284（待开发，TODO ``；待开发占位） | `planned` | `planned` | `DESIGN_ONLY`；Android：MISSING | 仅注册占位：未发现双端实现锚点；契约/路由为设计预留。 | Info |
| 65 | `feature_agent_persona` | Agent 个性与配置 | `personas` | L123（待开发） | L288（待开发，TODO ``；待开发占位） | `implemented` | `planned` | `IMPLEMENTED_UNVERIFIED`；Android：MISSING | 部分实现：注册表诚实标待开发，代码/父流程或单侧接入存在锚点。 | Low |
| 66 | `feature_device_detail` | 设备详情 | `devicedetail` | L124（已实现） | L292（已实现，屏目标 `device_detail`；注册表行直达未接线（父屏内能力另见契约组件）） | `adapterPending` | `historical` | `ADAPTER_PENDING`；Android：RemoteDeviceStore / HandClient | 部分实现：适配器待接或单侧接线。 | Medium |
| 67 | `feature_cross_device_relay` | 跨设备接力 | `handoff` | L125（待开发） | L295（待开发，TODO ``；待开发占位） | `adapterPending` | `planned` | `ADAPTER_PENDING`；Android：RemoteTaskPump / HandClient (PARTIAL) | 部分实现：适配器待远端/配对接线。 | Low |
| 68 | `feature_network` | 通信网络 | `network` | L126（待开发） | L299（待开发，TODO ``；待开发占位） | `adapterPending` | `planned` | `ADAPTER_PENDING`；Android：MISSING | 部分实现：适配器待远端/配对接线。 | Low |
| 69 | `feature_network_path` | 网络路径详情 | `routes` | L127（待开发） | L303（待开发，TODO ``；待开发占位） | `adapterPending` | `planned` | `ADAPTER_PENDING`；Android：MISSING | 部分实现：适配器待远端/配对接线。 | Low |
| 70 | `feature_model_wizard` | 连接模型向导 | `connectmodel` | L128（待开发） | L307（待开发，TODO ``；待开发占位） | `implemented` | `planned` | `IMPLEMENTED_UNVERIFIED`；Android：BrainLoginRows / OAuthEngine | 部分实现：注册表诚实标待开发，代码/父流程或单侧接入存在锚点。 | Low |
| 71 | `feature_model_routing` | 智能模型路由 | `modelroute` | L129（已实现） | L311（已实现，抽屉 `models`；已接线） | `adapterPending` | `planned` | `ADAPTER_PENDING`；Android：MISSING | 部分实现：模型抽屉目标可解析；modelroute 路由 iOS ADAPTER_PENDING、Android planned，CSV 记 Android MISSING。 | Medium |
| 72 | `feature_plugin_install` | 插件权限与安装 | `extensiondetail` | L130（待开发） | L315（待开发，TODO ``；待开发占位） | `adapterPending` | `planned` | `ADAPTER_PENDING`；Android：McpPluginScreenController / ExtensionManifest | 部分实现：适配器待远端/配对接线。 | Low |
| 73 | `feature_harness_runtime` | Harness 运行时 | `harness` | L131（待开发） | L319（待开发，TODO ``；待开发占位） | `unsupported` | `planned` | `UNSUPPORTED`；Android：AgentScreenController / AgentDiscovery；补充代码锚点：iOS `AppFlagshipCapabilities.swift:L34–L36,L77–L81`；EntryRegistry 为 TODO 占位。 | 仅注册占位：平台限制路由；Android 未发现 harness 运行时屏锚点，CSV 记 UNSUPPORTED。 | Info |
| 74 | `feature_extension_manifest` | 扩展 Manifest 导入 | `extensions` | L132（待开发） | L323（待开发，TODO ``；待开发占位） | `adapterPending` | `planned` | `ADAPTER_PENDING`；Android：McpPluginScreenController / ExtensionRegistry | 部分实现：适配器待远端/配对接线。 | Low |
| 75 | `feature_skills_automation` | 技能与自动化 | `skills` | L133（待开发） | L327（待开发，TODO ``；待开发占位） | `implemented` | `planned` | `IMPLEMENTED_UNVERIFIED`；Android：MISSING | 部分实现：注册表诚实标待开发，代码/父流程或单侧接入存在锚点。 | Low |
| 76 | `feature_events_notifications` | 事件与通知 | `activity` | L134（待开发） | L331（待开发，TODO ``；待开发占位） | `implemented` | `historical` | `IMPLEMENTED_UNVERIFIED`；Android：ConsoleScreenController / ConsoleWsFeed | 部分实现：注册表诚实标待开发，代码/父流程或单侧接入存在锚点。 | Low |
| 77 | `feature_supervision` | 监督 | `supervision` | L135（已实现） | L335（已实现，抽屉 `console`；已接线） | `planned` | `planned` | `IMPLEMENTED_UNVERIFIED`；Android：SupervisorActivity / SupervisorRoot；补充代码锚点：iOS `FlagshipRouteDestinations.swift:L120–L121`；Android `MainActivity.kt:L1907–L1909`；Android `FlagshipApp.kt` 路由列表缺 `supervision`。 | 部分实现：适配器与 Android 路由注册表滞后；双端监督屏代码存在。 | Low |
| 78 | `feature_cross_sync` | 跨端同步 | `sync` | L136（待开发） | L338（待开发，TODO ``；待开发占位） | `adapterPending` | `planned` | `ADAPTER_PENDING`；Android：MISSING | 部分实现：适配器待远端/配对接线。 | Low |
| 79 | `feature_recovery_rollback` | 恢复与回滚 | `recovery` | L137（待开发） | L342（待开发，TODO ``；待开发占位） | `adapterPending` | `planned` | `ADAPTER_PENDING`；Android：TaskRetry / ConsoleWsFeed | 部分实现：适配器待远端/配对接线。 | Low |
| 80 | `feature_skill_market` | 技能市场 | `skillsmarket` | L138（待开发） | L346（待开发，TODO ``；待开发占位） | `implemented` | `planned` | `IMPLEMENTED_UNVERIFIED`；Android：MISSING | 部分实现：注册表诚实标待开发，代码/父流程或单侧接入存在锚点。 | Low |
| 81 | `feature_skill_generate` | 技能自生成 | `skillbuilder` | L139（待开发） | L350（待开发，TODO ``；待开发占位） | `implemented` | `planned` | `IMPLEMENTED_UNVERIFIED`；Android：MISSING | 部分实现：注册表诚实标待开发，代码/父流程或单侧接入存在锚点。 | Low |
| 82 | `nav_help` | 帮助 | `onboarding` | L142（已实现） | L356（已实现，抽屉 `help`；已接线） | `implemented` | `planned` | `IMPLEMENTED_UNVERIFIED`；Android：OnboardingView / OnboardingController | 部分实现：Android 适配器状态滞后；抽屉/父屏目标可解析。 | Low |
| 83 | `nav_workbench` | 设置 | `settings` | L143（已实现） | L359（已实现，抽屉 `settings`；已接线） | `implemented` | `historical` | `IMPLEMENTED_UNVERIFIED`；Android：MainActivity / screen_settings.xml | 已实现：静态注册表、路由与目标接线已核；真机端到端验收未证。 | Info |
| 84 | `nav_theme` | 界面与主题 | `settings` | L144（已实现） | L362（已实现，动作 `cycle_theme`；已接线） | `implemented` | `historical` | `IMPLEMENTED_UNVERIFIED`；Android：MainActivity / screen_settings.xml | 已实现：静态注册表、路由与目标接线已核；真机端到端验收未证。 | Info |
| 85 | `feature_permissions` | 执行权限 L0–L4 | `audit` | L145（待开发） | L365（待开发，TODO ``；待开发占位） | `implemented` | `planned` | `IMPLEMENTED_UNVERIFIED`；Android：ControlAuditLog / AuthorizationStore | 部分实现：注册表诚实标待开发，代码/父流程或单侧接入存在锚点。 | Low |
| 86 | `feature_wakeup_policy` | 唤醒与自治策略 | `wakepolicy` | L146（待开发） | L369（待开发，TODO ``；待开发占位） | `planned` | `planned` | `DESIGN_ONLY`；Android：MISSING | 仅注册占位：未发现双端实现锚点；契约/路由为设计预留。 | Info |
| 87 | `feature_autonomy` | 自主度（监督 / 全自动） | `settings` | L147（已实现） | L373（已实现，抽屉 `settings`；已接线） | `implemented` | `historical` | `IMPLEMENTED_UNVERIFIED`；Android：MainActivity / screen_settings.xml | 已实现：静态注册表、路由与目标接线已核；真机端到端验收未证。 | Info |
| 88 | `feature_app_update` | 应用更新 | `settings` | L148（已实现） | L376（已实现，抽屉 `settings`；已接线） | `implemented` | `historical` | `IMPLEMENTED_UNVERIFIED`；Android：MainActivity / screen_settings.xml | 已实现：静态注册表、路由与目标接线已核；真机端到端验收未证。 | Info |
| 89 | `nav_feature_center` | 功能中心 | `feature_center` | L151（已实现） | L381（已实现，动作 `feature_center`；已接线） | `planned` | `planned` | `未入契约 CSV`；Android：未入契约 CSV；补充代码锚点：iOS `FlagshipApp.swift:L737–L739`；Android `MainActivity.kt:L1590–L1593`。 | 已实现：功能中心动作入口，不属于 FlagshipRoute 屏。 | Info |
| 90 | `feature_nesting` | 收纳系统与自定义引擎 | `settings` | L152（待开发） | L384（待开发，TODO ``；待开发占位） | `implemented` | `historical` | `IMPLEMENTED_UNVERIFIED`；Android：MainActivity / screen_settings.xml | 部分实现：注册表诚实标待开发，代码/父流程或单侧接入存在锚点。 | Low |

## 5. 未证事项清单

- 双端真机/模拟器端到端 UI 验收：未运行，未证。
- Android `SCREEN` 目标在父屏内的完整交互深度：本次只核到注册表目标、契约组件与 MainActivity 控制器绑定线索；屏内字段级交互未逐条复跑。
- CSV 中记为 `MISSING` 的 Android 组件：本次以契约记录和源码检索为准；未接入设备侧实测，不判断运行时隐藏实现。
- 私有仓 `wherevercode-v5-platform` 不在本工单范围；平台侧 MCP 契约与后端实现未纳入本次对账。

## 6. 建议后续归属（只读建议，未执行修改）

1. **Android 路由注册表补齐 `supervision`**：与 iOS `FlagshipRoutes`、JSON/CSV 对齐；归属 Android App 维护者。
2. **复核已实现动作接线**：`quick_actions`、`voice`、`create_task` 在 Android `openRegistryEntry` 的处理；若功能尚未开放，应把注册表状态或目标文案改为待开发，避免“已实现”入口落空。
3. **同步适配器状态与 EntryRegistry**：对 `notifications`、`modelroute` 等 CSV 记 Android MISSING 的路由，更新适配器集合或注册表标注；归属双端 App 维护者共同复核。
4. **统一计数口径**：任务说明 89 与源码 90 的差异写入产品/测试说明；归属文档与测试维护者。

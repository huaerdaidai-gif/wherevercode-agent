# iOS UI 按钮遍历清单（ce48a91a，返工版 round2）

基线 main `9b763d8a2873e92ddcaa6f340ab2fe6a3d83f8ce`（317），仓库 `huaerdaidai-gif/wherevercode-agent`，分支 `docs/ios-ui-buttons-ce48a91a-20261217`。真机/模拟器验证：NOT_RUN（本席无 iOS 设备/模拟器，全部为源码静态判定；静态枚举 ≠ 已支持操作，运行时可点性/无障碍树合并结果须真机复核）。

> 危险口径（与机主最新口径一致，覆盖一切冲突表述）：自家 App `wherevercode.agent` 内全部按钮直点、免逐个授权，危险等级只作清单标注、不在本 App 内设逐个确认门；其他 App 仍按原确认门；密码/令牌不采集、不代输（SecureField 9 处须机主本人输入）。

> 返工说明（round2，对审查 changes_requested 四条+b28407e3 三条）：①文首补短版可执行清单，79 处动态项逐项解析（§2）；②计数复算闭合（§3）：控件总数修正为 670（含 DatePicker 1、补漏 Button 1），TextField 精确 133；③缺口逐项标注可观察/可点/不支持及归属（§4），纯图标无标签由 20 处更正为 8 处（12 处为整行按钮误判，附文件:行号证据），CI 逐线清单（§5），docs-only skipped 不计真跑；④危险口径如上统一。附录保留全部控件聚合表，动态占位与误判行已就地更正。

## 1. 短版可执行清单（按页面/入口/定位）

定位法优先级：accessibilityIdentifier > accessibilityLabel > 静态文案 > 数据文案（运行时读无障碍树）> 图标+位置。下列每行是走查入口，页内全部控件见附录对应结构体表；「不支持」列为该页已知不可达/须手势项。

| 页面/入口 | 入口定位 | 主要控件定位（文案/identifier） | 不支持/注意 |
|---|---|---|---|
| 抽屉（FlagshipDrawerView） | 打开导航抽屉（accessibilityLabel，FlagshipApp.swift） | 一级菜单文案「对话/项目/频道/控制」(:314，identifier 见 §4 重复项)；搜索框 identifier `drawer.search`(:363)；会话行 Text(conv.title)+`drawer.conversation.\(conv.id)`(:400)；删除会话 trash 有标签(:418) | 清空搜索 xmark 纯图标无标签无 identifier(:368，§4) |
| 对话首页（LocalChatHomeView） | 抽屉「对话」 | 顶栏打开导航/搜索会话/删除当前会话/新对话均有 accessibilityLabel(LocalData.swift:1385/1398/1411/1428)；建议胶囊按 title 文案(:1731) | — |
| 输入栏（ChatComposerBar） | 对话页底部 | 模型 Menu `chat.modelSelect`(:2766)；加号 Menu `home.plusMenu`(:2840)；Agent 选择 `home.agentSelectorButton`(:2869)；对话连续性 `chat.conversationContinuity`(:2756)；发送/停止纯图标有 dialogAccessibilityID 变量(DialogComponents.swift:635/641) | 附件移除 xmark 纯图标无标签(LocalData.swift:2828)；SecureField 不代输 |
| 功能中心（FeatureCenterSheet） | 抽屉底部/新对话旁 | 入口行 Text(entry.title)+group/status(FlagshipApp.swift:863)，status=implemented 才跳路由 | 未实现入口只弹 toast「该功能尚未开发」 |
| 项目（ProjectsHomeView/ProjectCardView） | 抽屉「项目」 | 项目卡整卡 Text(project.project.name)(FlagshipRouteDestinations.swift:1012)；筛选标签「全部/本机/远端设备」(:864)；来源行「本机文件夹/远程设备上的文件夹/git 仓库地址」(:775) | 清空搜索 xmark 纯图标无标签(:845) |
| 项目工作区（ProjectWorkspaceDetailView） | 点项目卡 | 页签文案「概览/任务/文件/代码/Diff/产物/终端/Git」(:1113) | — |
| 频道列表（ChannelPartition） | 抽屉「频道」 | 新建 Menu `channels.addButton`，菜单项 identifier channels.action.*(:4084)；频道行 `channels.row.\(ch.id)`(:4294)；私聊行 `dms.row.\(dm.id)`(:4452) | 长按 contextMenu 3 处须手势注入(:4307/4461 及行内菜单项 §2)；清空搜索 xmark 无标签(:4153) |
| 频道详情（ChannelDetailWorkspaceView） | 点频道行 | 标题切换 `channel.switchButton`(:5216)；跳到哪一天 DatePicker(:5023，sheet 由 showingDatePicker 控制)；发送/附件等见附录 | contextMenu(:5932) 长按须手势；附件引用移除 xmark 无标签(:6123) |
| 控制（ControlHomeView） | 抽屉「控制」 | 控制首页控件见附录 ControlHomeView 表(:8395 动态项见 §2) | — |
| 监督（SupervisorDashboardView） | 控制页入口 | 待决任务行子视图文案(:775)；筛选胶囊 option.label(:853)；裁定钮「确认完成/取消任务」(:1751/1761，文案定义 Models/SupervisorModels.swift:664-665)；整单批准/打回返工同行双钮(:2321) | 选中态仅颜色区分(:853)，无文字标记 |
| 任务中心/派单（TasksView/TaskDispatchViews） | 控制页入口 | 领取任务/汇报进度/心跳/放手任务/提交结果文案(TasksView.swift:393-423)；派单卡整卡文案(TaskDispatchViews.swift:223) | — |
| 消息中心（MessageCenterView） | 频道新建 Menu「消息中心」 | 落地确认框按频道名 channel.name(:75) | — |
| 设备（DevicesView） | 功能中心/设置入口 | 确认添加/确认配对三元文案(:410)；设备控制点击钮三态文案(:1204) | 配对码 SecureField(:541) 不代输；远端点击注入属硬危险标注 |
| Agent（CollaborationAndAgentsScreen） | 功能中心入口 | 单兵运行测试/测试连接(:1629/1636)；保存 Agent/保存修改(:2179)；角色 Toggle 文案(:2142-2167) | — |
| 网页席位（WebSeatViews） | 功能中心入口 | 服务频道 Toggle 按频道名/id(:531) | swipeActions 2 处(:292/373) 须手势；浏览器登录页不可观察 |
| 模型（ModelSettingsView/BrainSettingsView） | 设置入口 | 服务商行 preset.displayName(BrainSettingsView.swift:616)；模型行 BrainRowView 整行(:515)；获取可用模型(ModelSettingsView.swift:581)；勾选行 Text(item.label)/Text(config.label)+checkmark 指示(BrainSettingsView.swift:1065/1236，非纯图标) | API Key SecureField 多处不代输；OAuth 外部浏览器不可观察 |
| 设置（AccountSettingsView/SettingsView） | 抽屉账号/功能中心 | 设置行 Label Text(title)(FlagshipRouteDestinations.swift:8711)；内网服务开关 `settings.toggleLanService`(SettingsView.swift:197)；频道行 Text(channel.displayName)(:59) | 平台凭证 SecureField(SettingsView.swift:156) 不代输 |
| Webhook/席位管理 | 设置入口 | 删除确认 identifier `webhook.deleteInboundConfirm`(:282)/`seatManagement.deleteConfirm`(:822) | secret SecureField(:580) 不代输 |
| 通用组件（DialogComponents/DmMiddlePresentation/CRUDEntryViews） | 各页内嵌 | 拉顶/拉底 identifier `dialog.scrollToTop`/`dialog.scrollToBottom`(:283/297)；展开/收起处理过程 accessibilityLabel(DmMiddlePresentation.swift:297)；行菜单「更多操作」label+入参 identifier(CRUDEntryViews.swift:193) | dialogTapContent 手势无独立控件(DialogComponents.swift:43)；抽屉遮罩点击(FlagshipApp.swift:727) 无控件节点 |

## 2. 79 处动态项逐项解析

原附录标「动态文案」79 处全部解析如下：实际文案来源/状态条件/稳定 identifier 或运行时定位法。数据变量项写明变量与来源集合，运行时按该文案读无障碍树定位；无 identifier 者已注明。

| 文件:行 | 结构体 | 解析后文案/来源 | 状态条件 | 定位法 |
|---|---|---|---|---|
| BrainSettingsView.swift:515 | BrainSettingsView（modelRow(config:)） | 无字面文案；label 为子视图 `BrainRowView(config: config, isCurrent: model.currentBrainId == config.brainId, hasKey: model.hasKey(for: config), credentialLabel: credentialLabel(for: config))`，行内文字由该子视图按数据变量 `config: BrainConfig`（modelRow 入参）渲染，本段未含其内部 Text；点击设 `editing = config` | `isCurrent`/`hasKey`/`credentialLabel` 随 config 与 model 状态变化；邻近无 accessibilityLabel/Identifier | 「已添加的模型」列表中按该模型行（BrainRowView 整行）点击 |
| BrainSettingsView.swift:616 | CommonProviderPickerSheet | label VStack 三行数据文案：`Text(preset.displayName)`、`Text(preset.baseUrl)`、`preset.note` 非空时 `Text(preset.note)`；`preset` 来自 `List(GenericOpenAiPresets.presets, id: \.displayName)` | note 行仅 `!preset.note.isEmpty` 显示；邻近无 accessibilityLabel/Identifier | 「常用模型服务商」sheet 列表中按服务商 displayName 文字行点击 |
| BrainSettingsView.swift:683 | FreeProviderStep | 三元原文 `step ==.selectProvider? "取消": "上一步"`，点击 `handleBackOrCancel()` | `step` 为本视图步骤状态；selectProvider 时「取消」，其余步骤（inputAccountId/inputApiKey/selectModels）「上一步」；位于 toolbar cancellationAction；无 accessibility 修饰 | 导航栏左上取消位按钮，按当前显示文字「取消」/「上一步」定位 |
| BrainSettingsView.swift:1048 | DiscoveryStep | 三元原文 `step ==.selectSources? "取消": "上一步"`；前者 `dismiss()`，后者 `step =.selectSources` | `step` 为本视图步骤状态；位于 toolbar cancellationAction；无 accessibility 修饰 | 导航栏左上取消位按钮，按当前显示文字「取消」/「上一步」定位 |
| CRUDEntryViews.swift:193 | CRUDRowMenuButton | Menu 本体无文字，label 为图标 `Image(systemName: "ellipsis.circle")`（44×44）；菜单项数据驱动：`ForEach(actions)` 中 `Label(item.label, systemImage: item.systemImage)`，`actions: [CRUDMenuAction]` 为 init 入参，destructive 项 `role:.destructive` | `.accessibilityLabel("更多操作")`；`.accessibilityIdentifier(accessibilityIdentifier)`，标识值由 init 入参 `accessibilityIdentifier: String` 传入 | 按调用方传入的 accessibilityIdentifier 定位，或 accessibilityLabel「更多操作」/ 省略号圆圈图标 |
| DevicesView.swift:410 | AddDeviceSheet | 三元原文 `hello.clientStatus == "APPROVED"? "确认添加": "确认配对"`，点击 `executePairConfirm()`；`hello` 来自状态变量 `probeHello` 解包 | 仅 `probeHello` 非 nil 时出现在 toolbar confirmationAction；disabled 条件 `isPairing` 或（clientStatus 非 APPROVED 且 `pairCode` 去空白后长度 ≠ 6）；无 accessibility 修饰 | 导航栏右上确认位按钮，按当前显示文字「确认添加」/「确认配对」定位 |
| DevicesView.swift:634 | AddDeviceSheet | label `Label(isRefreshingCode? "正在请求远端刷新…": "免命令行远程刷新配对码", systemImage: "arrow.triangle.2.circlepath")`，刷新中另显小号 ProgressView | 仅 `isLocallyAuthorizedPeer` 为真时显示；`isRefreshingCode` 时文案切换且 `.disabled(isRefreshingCode)`；无 accessibility 修饰 | 按显示文字「免命令行远程刷新配对码」（刷新中为「正在请求远端刷新…」）定位 |
| DevicesView.swift:1204 | DeviceDetailSheet | 嵌套三元原文 `screenshotPixelSize == nil? "点击（先截图）": (clickArmed? "取消点击": "点击")` | disabled 条件 `controlBusy` 或 `!isLocallyAuthorized` 或 `screenshotPixelSize == nil`（即「点击（先截图）」态不可点）；有截图后 clickArmed 决定「取消点击」/「点击」；无 accessibility 修饰 | 设备控制区与「截图」「状态」并列的按钮，按当前显示文字定位 |
| DialogComponents.swift:43 |?（View extension `dialogTapContent(_:)`） | 无文案；手势原文 `self.contentShape(Rectangle()).onTapGesture { action()}`，`action: (() -> Void)?` 为入参闭包，注释说明单聊用来收键盘 | `action` 为 nil 时不装手势、不改命中区（直接返回 self）；无 accessibility 修饰 | 无独立控件，按被修饰内容区整块点击触发，运行时以内容区位置定位 |
| DialogComponents.swift:635 | SendButtonStyle（stateButton） | 无文字，label 为图标 `stateIcon(systemName: "stop.fill", fontSize: 12)`，点击 `onStop()` | 仅 `isSending` 且 `onStop` 非 nil 时显示（三态按钮的停止态）；`.dialogAccessibilityID(stopAccessibilityID)`，标识值由变量 `stopAccessibilityID` 传入 | 按 stopAccessibilityID 对应的 accessibilityIdentifier 定位，或发送中输入框旁 stop.fill 图标 |
| DialogComponents.swift:638 | SendButtonStyle（stateButton） | 无字面文案，label 为图标 `stateIcon(systemName: emptyActionIcon, fontSize: 13)`，图标名与无障碍文案均为变量：`emptyActionIcon` / `emptyActionLabel`，点击 `onEmptyAction()` | 仅 `trimmedText.isEmpty &&!hasAttachment` 且 `onEmptyAction` 非 nil 时显示（空输入态）；`.dialogAccessibilityLabel(emptyActionLabel)` | 按 emptyActionLabel 传入值作 accessibilityLabel 定位，或空输入时输入框旁该图标 |
| DmMiddlePresentation.swift:297 | DmFoldRow | label `Text(expanded? label.replacingOccurrences(of: "›", with: "⌄"): label)`；`label: String` 为 init 入参（self.label），展开时把文案中 › 换成 ⌄ | `expanded` 状态切换展开/收起 steps；`.accessibilityLabel(expanded? "收起处理过程": "展开处理过程")`；无 Identifier | 按 accessibilityLabel「展开处理过程」/「收起处理过程」定位，或按 label 文字行点击 |
| DmMiddlePresentation.swift:365 | DmBottomActionRow | 无字面文案，label 为图标 `Image(systemName: action.systemImage)`；`action` 来自 `ForEach(actions, id: \.rawValue)`，actions 为本视图入参数组，点击 `onAction(action)` | 仅 `!actions.isEmpty` 时整行显示；`.accessibilityLabel(action.label)`，文案由每个 action 的 label 属性决定；无 Identifier | 按各 action.label 作 accessibilityLabel 定位，或回复末尾图标行按图标定位 |
| FlagshipApp.swift:314 | FlagshipDrawerView | label 为 `Image(systemName: menu.iconName)` + `Text(menu.rawValue)`；`menu` 来自 `ForEach(FlagshipDrawerMenu.allCases)`，注释写明一级菜单四项「对话」「项目」「频道」「控制」 | `isSelected = (selectedMenu == menu)` 决定字重/底色；点击设 selectedMenu 并关抽屉；无 accessibility 修饰 | 抽屉内按菜单文字（对话/项目/频道/控制）定位 |
| FlagshipApp.swift:727 | FlagshipShellView | 无文案；抽屉背景遮罩 `Color.black.opacity(0.28).ignoresSafeArea().onTapGesture { withAnimation { isDrawerOpen = false}}` | 仅 `isDrawerOpen` 为真时存在；无 accessibility 修饰 | 抽屉打开时点击抽屉外半透明遮罩区域关闭 |
| FlagshipApp.swift:863 | FeatureCenterSheet | label 数据文案三处：`Text(entry.title)`、`Text(entry.group.rawValue)`、状态胶囊 `Text(entry.status.rawValue)`；`entry` 来自 `ForEach(filteredEntries)` | `entry.status ==.implemented` 点击 `openRoute(entry.routeId)`，否则 toast `entry.todoMessage?? "该功能尚未开发"`；无 accessibility 修饰 | 「注册表入口列表」中按 entry.title 文字行定位 |
| FlagshipRouteDestinations.swift:775 | ProjectFilter | label 为 VStack：Text(title)+Text(detail)，均为 `projectSourceRow(_:detail:action:)` 参数；调用处（757/760/763 行）title 依次为「本机文件夹」「远程设备上的文件夹」「git 仓库地址」，detail 为对应说明句 | 无状态条件，点击先 `showProjectSources=false` 再执行传入 action | 按 title 文案找（如「本机文件夹」）；无 identifier、无图标 |
| FlagshipRouteDestinations.swift:864 | ProjectFilter | Text(filter.rawValue)，filter ∈ ProjectFilter.allCases，rawValue 依次「全部」「本机」「远端设备」（689-693 行枚举定义） | isSelected=(selectedFilter==filter) 只影响字重/底色/描边，文案不变；点击设 selectedFilter=filter | 按筛选标签文案找；无 identifier、无图标 |
| FlagshipRouteDestinations.swift:1113 | WorkspaceTab | Text(tab.rawValue)，tab ∈ WorkspaceTab.allCases，rawValue 依次「概览」「任务」「文件」「代码」「Diff」「产物」「终端」「Git」（1094-1102 行枚举定义） | isSelected=(selectedTab==tab) 只影响样式；点击设 selectedTab=tab | 按页签文案找；无 identifier、无图标 |
| FlagshipRouteDestinations.swift:1629 | CollaborationAndAgentsScreen | `testingAgentId == ag.agentId ? "正在测试…" : "单兵运行测试"` | 仅 ag.kind==.device 且 ag.baseUrl != nil 时出现（否则走 1636 行）；testingAgentId != nil 时 disabled | 在该 Agent 行内按「单兵运行测试」/「正在测试…」文案找；无 identifier、无图标 |
| FlagshipRouteDestinations.swift:1636 | CollaborationAndAgentsScreen | `probingAgentId == ag.agentId ? "正在测试…" : "测试连接"` | 1629 行条件不成立的 else 分支；probingAgentId != nil 时 disabled | 在该 Agent 行内按「测试连接」/「正在测试…」文案找；无 identifier、无图标 |
| FlagshipRouteDestinations.swift:2179 | FormAgentType | `editing == nil ? "保存 Agent" : "保存修改"` | editing 为 nil=新增、非 nil=编辑；newAgentName 与 newAgentId 均为空（trim 后）时 disabled | 按「保存 Agent」或「保存修改」文案找；无 identifier、无图标 |
| FlagshipRouteDestinations.swift:2775 | McpToolsInspectorScreen | `isCallingTool ? "正在向平台执行 tools/call…" : "执行真实 tools/call 调用"` | isCallingTool 或 !appState.hasToken 时 disabled | 按「执行真实 tools/call 调用」文案找；无 identifier、无图标 |
| FlagshipRouteDestinations.swift:3082 | McpToolsInspectorScreen | `serverStatuses[server.name]?.hasPrefix("已连接") == true ? "测连通" : "连接"`（「已连接」只是状态前缀条件，不是按钮文案） | 仅 server.enabled 时出现；serverBusy 含 server.name 时 disabled | 在该 MCP server 行内按「连接」/「测连通」文案找；无 identifier、无图标 |
| FlagshipRouteDestinations.swift:4084 | ChannelPartition | Menu label（4110-4122 行）：Image(systemName:"plus") + Text("新建")；菜单项为「管理频道」(slider.horizontal.3)、「新建频道」(number)、「发起私聊」(person.2)、「消息中心」(tray.full) | 无状态条件；菜单项各自带 identifier：channels.action.createChannel / channels.action.createDM / channels.action.messageCenter | identifier `channels.addButton`；或按「新建」文案+plus 图标找 |
| FlagshipRouteDestinations.swift:4294 | ChannelPartition | label 为 channelRow(ch) 子视图（4347 行起）：主文案 Text(ch.name)，ch ∈ channelLayerGroup 的 rows:[ChannelItem]；附带「（已归档）」「✓」标记与免打扰 bell.slash.fill 图标 | cacheLocked=(layer==.cloud 且 !cloudConnected) 时 disabled 且点击直接 return；图标 ch.isPrivate ? lock.fill : number | identifier `channels.row.\(ch.id)`；或按频道名 ch.name 找 |
| FlagshipRouteDestinations.swift:4308 | ChannelPartition | 频道行 contextMenu 内 Label：`ch.isMuted ? "取消免打扰" : "设为免打扰"`，图标 `ch.isMuted ? "bell" : "bell.slash"` | 由 ch.isMuted 决定文案与图标 | 长按频道行后按「设为免打扰」/「取消免打扰」文案找；无 identifier |
| FlagshipRouteDestinations.swift:4313 | ChannelPartition | 频道行 contextMenu 内 Label：`ch.isIgnored ? "取消忽略" : "忽略消息"`，图标 eye.slash | 由 ch.isIgnored 决定文案 | 长按频道行后按「忽略消息」/「取消忽略」文案找；无 identifier |
| FlagshipRouteDestinations.swift:4318 | ChannelPartition | 频道行 contextMenu 内 Label(ChannelManagementRules.archiveLabel(isArchived: ch.isArchived, isDM: false), systemImage:"archivebox")；函数定义（ConversationStore.swift:114-117）为已归档→「移出归档」、未归档→「归档频道」 | 由 ch.isArchived 决定文案 | 长按频道行后按「归档频道」/「移出归档」文案或 archivebox 图标找；无 identifier |
| FlagshipRouteDestinations.swift:4323 | ChannelPartition | 频道行 contextMenu 内 Label(CRUDEntryRules.manageLabel(.channel), systemImage:"slider.horizontal.3")；函数定义（CRUDEntryViews.swift:30-36）对 .channel 返回「管理频道」 | 无状态条件，点击设 settingsChannel=ch | 长按频道行后按「管理频道」文案或 slider.horizontal.3 图标找；无 identifier |
| FlagshipRouteDestinations.swift:4326 | ChannelPartition | 频道行 contextMenu 内 destructive Label(CRUDEntryRules.deleteLabel(.channel), systemImage:"trash")；函数定义（CRUDEntryViews.swift:38-44）对 .channel 返回「删除频道」 | role:.destructive，点击 requestDeleteChannel(ch) | 长按频道行后按「删除频道」文案或 trash 图标找；无 identifier |
| FlagshipRouteDestinations.swift:4452 | ChannelPartition | label 为 directMessageRow(dm) 子视图（4504 行起）：主文案 Text(dm.targetName)，dm ∈ filteredDMs；头像为 targetName 首字，附「Agent」/「用户」徽标（dm.isAgent）、「（已归档）」与 bell.slash.fill 标记 | 无 disabled 条件；点击设 activeWorkspaceDM=dm 并切到私聊分区 | identifier `dms.row.\(dm.id)`；或按对方名 dm.targetName 找 |
| FlagshipRouteDestinations.swift:4462 | ChannelPartition | 私聊行 contextMenu 内 Label：`dm.isMuted ? "取消免打扰" : "设为免打扰"`，图标 `dm.isMuted ? "bell" : "bell.slash"` | 由 dm.isMuted 决定文案与图标 | 长按私聊行后按「设为免打扰」/「取消免打扰」文案找；无 identifier |
| FlagshipRouteDestinations.swift:4467 | ChannelPartition | 私聊行 contextMenu 内 Label：`dm.isIgnored ? "取消忽略" : "忽略消息"`，图标 eye.slash | 由 dm.isIgnored 决定文案 | 长按私聊行后按「忽略消息」/「取消忽略」文案找；无 identifier |
| FlagshipRouteDestinations.swift:4472 | ChannelPartition | 私聊行 contextMenu 内 Label(ChannelManagementRules.archiveLabel(isArchived: dm.isArchived, isDM: true), systemImage:"archivebox")；即已归档→「移出归档」、未归档→「归档私聊」 | 由 dm.isArchived 决定文案 | 长按私聊行后按「归档私聊」/「移出归档」文案或 archivebox 图标找；无 identifier |
| FlagshipRouteDestinations.swift:5099 | ChannelDetailWorkspaceView | Button(target.displayName)，target ∈ otherChannels.filter{ $0.id != currentChannelId }，otherChannels 即 appState.availableChannels（4893 行）；位于转发 confirmationDialog 内 | 仅 forwardSource != nil 时对话框出现；点击转发到 target 并清空 forwardSource | 在转发对话框内按目标频道 displayName 文案找；无 identifier、无图标 |
| FlagshipRouteDestinations.swift:5287 | ChannelDetailWorkspaceView | Menu label（5321-5326 行）为 Image(systemName:"ellipsis.circle")，无文字；菜单项含「频道文件」「任务列表」「搜索消息」「话题列表…」「跳到日期」「新成员看历史：开/关」「频道设置」等 | channelItem != nil 时才有文件/任务/搜索/话题/跳日期/历史等项；「频道设置」恒有 | identifier `channel.settingsButton`，accessibilityLabel「频道菜单」；或按 ellipsis.circle 图标找 |
| FlagshipRouteDestinations.swift:5298 | ChannelDetailWorkspaceView | 5287 行频道菜单内 Label：`topicThreadsCount > 0 ? "话题列表 (\(topicThreadsCount))" : "话题列表"`，图标 bubble.left.and.bubble.right | 仅 channelItem != nil 时出现；计数为 0 时不带括号数字 | 开频道菜单后按「话题列表」前缀文案找；无 identifier |
| FlagshipRouteDestinations.swift:5558 | ChannelDetailWorkspaceView | label 为 Text：`topicThreadsCount > 0 ? "话题 (\(topicThreadsCount))" : "话题"`，蓝色 caption 字 | 计数为 0 时只显示「话题」 | 按「话题」前缀文案找（搜索栏旁）；无 identifier、无图标 |
| FlagshipRouteDestinations.swift:5582 | ChannelDetailWorkspaceView | Menu label 为 Text("成员：\(searchSender ?? "全部")")；菜单项为「全部成员」+ ForEach(memberNames) 的 Button(name)，memberNames=channelParticipants.map(\.name).filter{ !$0.isEmpty }（5522-5524 行） | searchSender 为 nil 时 label 显示「成员：全部」，选中后显示「成员：<name>」 | 按「成员：」前缀文案找；无 identifier、无图标 |
| FlagshipRouteDestinations.swift:5590 | ChannelDetailWorkspaceView | Menu label 为 Text("时间：\(Self.rangeLabels[searchRangeIndex])")，rangeLabels=["全部时间","今天","近7天","近30天"]（5575 行）；菜单项即这四项 | 由 searchRangeIndex 决定 label | 按「时间：」前缀文案找；无 identifier、无图标 |
| FlagshipRouteDestinations.swift:5600 | ChannelDetailWorkspaceView | Menu label 为 Text("分类：\(Self.kindNames[...])")，kindNames=["全部","图片","文件","链接"]（5577 行），对应 kindValues=[nil,"image","file","link"]；菜单项即四类名 | 由 searchKind 在 kindValues 中的下标决定 label，找不到时回落下标 0「全部」 | 按「分类：」前缀文案找；无 identifier、无图标 |
| FlagshipRouteDestinations.swift:5803 | ChannelDetailWorkspaceView | 消息行头像按钮，label 为 Circle + Text(String(msg.senderName.prefix(1)))，即发送者名首字；圆底色 msg.isAgent ? 橙色 : 蓝色；msg 为 PlatformChannelMessage | 无状态条件；点击看 Agent 资料，长按（simultaneousGesture LongPress 0.5s）把 @senderName 插入输入框 | 按消息行左侧圆形头像（发送者首字）找；无 identifier、无 accessibilityLabel |
| FlagshipRouteDestinations.swift:5945 | ChannelDetailWorkspaceView | Label：`msg.pinned ? "取消置顶" : "置顶"`，图标 pin；与「发起话题」「转发」等同属消息动作菜单（容器未在读取范围内） | 由 msg.pinned 决定文案；点击调用 setMessagePinned(pinned: !msg.pinned) | 在消息动作菜单内按「置顶」/「取消置顶」文案或 pin 图标找；无 identifier |
| FlagshipRouteDestinations.swift:5954 | ChannelDetailWorkspaceView | Label(emoji, systemImage:"face.smiling")，emoji ∈ ChannelExtras.reactionChoices.prefix(2)；reactionChoices 定义（Models.swift:671）为 ["👍","❤️","🎉","👀"]，故此处实际两项为「👍」「❤️」 | 点击以 on=!myReaction(msg.reactions, emoji:) 切换该表情反应 | 在消息动作菜单内按「👍」/「❤️」文案找；无 identifier |
| FlagshipRouteDestinations.swift:6136 | ChannelDetailWorkspaceView | Menu label（6184-6190 行）为 Image(systemName:"plus") 圆形按钮，无文字；菜单项含「上传附件」(arrow.up.doc)、「从项目选择」(folder)、「关联任务」(link)、子菜单「定时发送」(clock)、「加附件引用/附件引用已加」(paperclip) | 无状态条件（附件引用项文案随 pendingAttachmentRef 是否为 nil 变化） | identifier `channel.composer.plus`；或按输入框旁 plus 图标找；邻近未见 accessibilityLabel |
| FlagshipRouteDestinations.swift:6170 | ChannelDetailWorkspaceView | 6136 行 plus 菜单内的子 Menu，label 为 Label("定时发送", systemImage:"clock")；子项为「10 分钟后」「1 小时后」「3 小时后」 | 无状态条件 | 先开 plus 菜单，再按「定时发送」文案或 clock 图标找；无 identifier |
| FlagshipRouteDestinations.swift:6793 | ChannelDetailWorkspaceView | Menu label（6811-6815 行）为 Image(systemName:"ellipsis")，无文字；菜单项「预览文件」，file.linkURL 非 nil 时另有「下载至本地」与 ShareLink「分享链接」，否则「复制引用」，末项 destructive「从频道移除」(trash) | 由 file.linkURL 是否为 nil 决定中间项 | 在频道文件行内按 ellipsis 图标找，展开后按菜单项文案确认；无 identifier、无 accessibilityLabel |
| FlagshipRouteDestinations.swift:7560 | ChannelSettingsSheet | `(archivedState ?? ch.isArchived) ? "取消归档" : "归档频道"`（注意此处已归档文案是「取消归档」，与 archiveLabel 的「移出归档」不同） | 仅 channel（ch）非 nil 的「频道信息」区出现；isWorking 时 disabled | 按「归档频道」/「取消归档」文案找；无 identifier、无图标 |
| FlagshipRouteDestinations.swift:7585 | ChannelSettingsSheet | Button(ChannelManagementRules.archiveLabel(isArchived: archivedState ?? d.isArchived, isDM: true))，即已归档→「移出归档」、未归档→「归档私聊」 | 仅 dm（d）非 nil 的「私聊信息」区出现；isWorking 时 disabled | 按「归档私聊」/「移出归档」文案找；无 identifier、无图标 |
| FlagshipRouteDestinations.swift:7741 | AddCandidate | Button(candidate.name)，candidate ∈ addCandidates；addCandidates（7715-7729 行）= 其他频道 participantDetails 中非本人、非本频道成员者（name=p.name）+ 本机已注册 agents（name=agent.displayName），按 id 去重；位于 Menu("添加成员") 内 | 仅 channel != nil 且 addCandidates 非空时出现（空时显示「暂无可添加的成员」）；isWorking 时整个 Menu disabled | 先开「添加成员」菜单，再按候选人 candidate.name 文案找；无 identifier、无图标 |
| FlagshipRouteDestinations.swift:8395 | ControlHomeView | label 为 HStack：Image(systemName:icon) + Text(title) + Text(badge) + Text(subtitle) + chevron.right，均为 controlCard(title:subtitle:icon:badge:routeId:) 参数；已读调用处（8175-8230 行）title 依次「服务连接」「设备」「Agent」「监督」「席位管理」「模型」「MCP」，其后还有调用处未读（全仓该文件共 13 处匹配含定义），badge 多为计数/状态三元（如 hasToken ? "已连接" : "未配置"） | 无 disabled 条件；onTap 非 nil 时执行 onTap，否则 onNavigateRoute(routeId) | identifier `control.card.\(routeId)`（如 control.card.devices）；或按 title 文案找 |
| FlagshipRouteDestinations.swift:9920 | PrototypeRouteSections | label 为 Text(opt)，opt ∈ sel.1，sel ∈ spec.selectors，spec=PrototypeCatalog.specs[routeId]（9901 行）；分区标题 selectorTitle(for: sel.0)：trigger→「触发方式」、autonomy→「自治级别」、wake→「Agent 唤醒模式」、net→「网络环境模式」；opt 的实际取值在 PrototypeCatalog 定义中，本次未读 | isSel=(binding(for: sel.0).wrappedValue == opt) 只影响字重/底色/字色；点击写入绑定并弹 feedbackBanner | 在对应分区标题下按 opt 文案找；无 identifier、无图标 |
| LocalData.swift:1731 | LocalChatHomeView（suggestion(_:icon:route:fillPrefix:)） | label 为 `Image(systemName: icon)` + `Text(title)`，`title`/`icon` 均为 suggestion 函数入参，具体文案由调用方传入，本段无字面值 | 点击行为三分支：fillPrefix 非 nil 填草稿、route 非 nil 跳路由、否则草稿设为「title：」；无 accessibility 修饰 | 首页建议胶囊按调用方传入的 title 文字定位 |
| LocalData.swift:2354 | ProjectSourceStepView | label 为子视图 `sourceRow("本机文件夹", detail: "本机工作区里的文件夹；挂载、网盘同步下来的也是文件夹。")`，字面文案经 sourceRow 渲染；点击 markPendingProjectBind 后跳 "files" 路由 | 无状态条件（List 首项常显）；无 accessibility 修饰 | 项目来源列表按「本机文件夹」文字行定位 |
| LocalData.swift:2756 | ChatComposerBar | label `Text(model.conversationContinuity ==.same? "对话：同一": "对话：独立")`，点击 `model.toggleConversationContinuity()` | 文案随 `model.conversationContinuity` 状态切换；`.accessibilityIdentifier("chat.conversationContinuity")` | 按 accessibilityIdentifier `chat.conversationContinuity` 定位，或显示文字「对话：同一」/「对话：独立」 |
| LocalData.swift:2766 | ChatComposerBar | Menu label `Text("模型：\(shown) ⌄")`，其中 `shown = choice.models.first(where: { $0.modelId == shownId})?.name?? shownId?? "默认"`，`shownId = choice.selectedModel?? choice.currentModel`，`choice = model.acpModelChoice`；菜单项「默认模型」+ 各 `option.name`（选中加 checkmark、当前加「（当前）」后缀） | 仅 `!model.acpModelChoice.models.isEmpty` 时显示；`.accessibilityIdentifier("chat.modelSelect")` | 按 accessibilityIdentifier `chat.modelSelect` 定位，或「模型：… ⌄」胶囊文字 |
| LocalData.swift:2840 | ChatComposerBar | Menu 本体无文字，label 为图标 `Image(systemName: "plus")`（32×32）；菜单内容分区「添加到对话」（相机/照片/文件/网页搜索 Toggle）与「切换上下文」（项目/选 Agent/选设备）及工具与连接/插件行 | `.accessibilityIdentifier("home.plusMenu")`；网页搜索 Toggle 另有 `home.plusMenu.webSearch` | 按 accessibilityIdentifier `home.plusMenu` 定位，或输入区 leading 位加号图标 |
| MessageCenterView.swift:75 | MessageCenterView | `Button(channel.name)`；`channel` 来自 `ForEach(landingChannels, id: \.id)`，文案即频道名 `channel.name`（数据变量，无固定文案）；所在确认框 message 为 `把「\(task.title)」落地到哪个频道？`，`task` 为 `presenting: landingTask` | `landingTask != nil` 时弹出确认框；每频道一项，另有固定「取消」 | 确认框内按 `buttons[channel.name]`（频道名）定位；窗口内无 accessibilityIdentifier |
| ModelSettingsView.swift:422 | ModelCommonProviderPickerSheet | label 为 VStack：`Text(preset.displayName)` + `Text(preset.baseUrl)` +（note 非空时）`Text(preset.note)`；`preset` 来自 `List(GenericOpenAiPresets.presets, id: \.displayName)`，三行均为预设数据变量 | 无禁用/选中条件；`preset.note` 仅 `!preset.note.isEmpty` 时显示第三行 | 列表「常用模型服务商」内按行内 `preset.displayName`（辅以 `preset.baseUrl`）静态文案定位该行按钮；窗口内无 accessibilityIdentifier |
| ModelSettingsView.swift:492 | Step | `Button(step == .selectProvider ? "取消" : "上一步")`，点击 `handleBack()` | `step == .selectProvider` 显示「取消」，其余步骤（inputAccountId/inputApiKey/selectModels）显示「上一步」；位于 toolbar `.cancellationAction` | 导航栏左上按当前文案「取消」或「上一步」定位；窗口内无 accessibilityIdentifier |
| ModelSettingsView.swift:581 | Step | `Button(isFetchingLiveModels ? "正在拉取模型列表…" : "获取可用模型")`，点击 `fetchModels()` | `isFetchingLiveModels` 为真显示「正在拉取模型列表…」且禁用；`apiKey` 去空白为空时亦禁用（文案仍为「获取可用模型」） | 按文案「获取可用模型」/「正在拉取模型列表…」定位，并以禁用态区分 apiKey 未填；窗口内无 accessibilityIdentifier |
| ModelSettingsView.swift:907 | Candidate | label 为 HStack：左侧 `Text(source.label)` + `Text(source.host)`，右侧图标 `Image(systemName: checkedSourceIds.contains(source.id) ? "checkmark.circle.fill" : "circle")`；`source` 来自 `ForEach(sources)`，文案为数据源变量 | 选中态由 `checkedSourceIds.contains(source.id)` 决定：选中为蓝色 `checkmark.circle.fill`，未选为灰色 `circle`；点击切换 `checkedSourceIds` 中 `source.id` 的增删 | 按行内 `source.label`（辅以 `source.host`）定位；选中与否窗口内无文字/accessibility 标记，只能看勾选图标；窗口内无 accessibilityIdentifier |
| SettingsView.swift:197 | IssuedPlatformToken | `Button(lanRunning ? "关闭内网服务" : "开启内网服务")`，点击 `toggleLanService()`；`.accessibilityIdentifier("settings.toggleLanService")` | `lanRunning` 为真显示「关闭内网服务」（且上方显示「本机地址」`lanServiceAddressText`），为假显示「开启内网服务」 | 优先按 accessibilityIdentifier `settings.toggleLanService` 定位，其次按当前文案 |
| SupervisorDashboardView.swift:775 | SupervisorDashboardView | NavigationLink，label 为子视图 `SupervisorPendingDecisionRow(task: task)`；`task` 来自 `ForEach(viewModel.pendingDecisions)`，所在 Section 标题为 `待决任务（\(viewModel.pendingDecisions.count)）`，目的地 `SupervisorDecisionTaskDetailView(initialTask: task, viewModel: viewModel)`；行内具体文案在子视图内部，不在本窗口内 | `viewModel.pendingDecisions` 非空时逐条出现 | 在「待决任务（N）」Section 内按该行子视图实际渲染的任务文案定位整行；窗口内无 accessibilityIdentifier |
| SupervisorDashboardView.swift:853 | SupervisorDashboardView | label 为 `Text(option.label)`（胶囊样式）；`option` 来自 `ForEach(SupervisorFilter.chipCases, id: \.self)`，文案为筛选枚举的 `label` 变量，点击设 `viewModel.filter = option` | `viewModel.filter == option` 为选中态（深色底白字），否则白底深字；选中仅以颜色区分 | 筛选行内按 `buttons[option.label]`（各筛选名）定位；窗口内无 accessibilityIdentifier，选中态无文字标记 |
| SupervisorDashboardView.swift:1090 | NudgeState | label 为 `Label(isRenaming ? "迁移中…" : "修改席位 ID", systemImage: "arrow.left.arrow.right")`；位于 Section「席位 ID」，上方 `dataRow("当前 ID", displayedSeatID)`，点击以 `displayedSeatID` 预填 `renameInput` 并打开改名输入 | `isRenaming` 为真显示「迁移中…」且禁用，否则「修改席位 ID」 | 「席位 ID」Section 内按文案「修改席位 ID」/「迁移中…」定位；窗口内无 accessibilityIdentifier |
| SupervisorDashboardView.swift:1234 | NudgeState | label 为 `Text(executingAction == .requeue ? "重排中…" : "重排入队")`，点击预填 `actionReason = "监督页重排入队"` 并打开 `.requeue` 动作 sheet | 仅 `availableActions.contains(.requeue)` 时出现（Section「执行动作」）；`executingAction == .requeue` 显示「重排中…」；任一动作执行中（`executingAction != nil`）禁用 | 「执行动作」区按文案「重排入队」/「重排中…」定位；窗口内无 accessibilityIdentifier |
| SupervisorDashboardView.swift:1246 | NudgeState | label 为 `Text(executingAction == .reassign ? "转派中…" : "转派席位")`，点击预填 `actionReason = "监督页转派席位"`、清空 `selectedReassignAgentID`、打开 `.reassign` 动作 sheet 并 `loadCandidates()` | 仅 `availableActions.contains(.reassign)` 时出现；`executingAction == .reassign` 显示「转派中…」；任一动作执行中禁用 | 「执行动作」区按文案「转派席位」/「转派中…」定位；窗口内无 accessibilityIdentifier |
| SupervisorDashboardView.swift:1261 | NudgeState | `Button(role: .destructive)`，label 为 `Text(executingAction == .cancel ? "取消中…" : "取消任务")`（红色 prominent），点击预填 `actionReason = "监督页取消任务"` 并打开 `.cancel` 动作 sheet | 仅 `availableActions.contains(.cancel)` 时出现；`executingAction == .cancel` 显示「取消中…」；任一动作执行中禁用 | 「执行动作」区按文案「取消任务」/「取消中…」定位；窗口内无 accessibilityIdentifier |
| SupervisorDashboardView.swift:1400 | NudgeState | `Button(action == .cancel ? "确认取消" : "确认", role: action.isDangerous ? .destructive : nil)`，点击 `runExecutionAction(action)`；位于 toolbar `.confirmationAction`，同栏 `.cancellationAction` 为固定「返回」 | `action == .cancel` 显示「确认取消」，其余动作（requeue/reassign）显示「确认」；`action.isDangerous` 时为 destructive 角色；禁用条件 `isConfirmDisabled`：`executingAction != nil`，或 `actionReason` 去空白为空，或 reassign 且 `selectedReassignAgentID` 去空白为空 | 动作 sheet 导航栏右上按文案「确认」/「确认取消」定位；窗口内无 accessibilityIdentifier |
| SupervisorDashboardView.swift:1751 | SupervisorDecisionSectionView | label 为 `Text(submitting ? "提交中…" : SupervisorDecisionAction.done.label)`（绿色 borderedProminent，HStack 第一钮），点击 `submit(.done)`；`done.label` 定义于 Models/SupervisorModels.swift:664 =「确认完成」 | `submitting` 为真显示「提交中…」；`submitting` 或 `trimmedReason` 为空时禁用 | 决策区双钮中左侧绿色钮，按文案「确认完成」或「提交中…」定位；窗口内无 accessibilityIdentifier |
| SupervisorDashboardView.swift:1761 | SupervisorDecisionSectionView | `Button(role: .destructive)`，label 为 `Text(submitting ? "提交中…" : SupervisorDecisionAction.cancel.label)`（bordered，HStack 第二钮），点击 `submit(.cancel)`；`cancel.label` 定义于 Models/SupervisorModels.swift:665 =「取消任务」 | `submitting` 为真显示「提交中…」；`submitting` 或 `trimmedReason` 为空时禁用 | 决策区双钮中右侧 destructive 钮，按文案「取消任务」或「提交中…」定位（与左钮同显「提交中…」时靠左右位置区分）；窗口内无 accessibilityIdentifier |
| SupervisorDashboardView.swift:1925 | SessionLiveSectionView | `Button(sending ? "发送中…" : "发送")`（borderedProminent），点击 `sendInstruction()`；同行左侧 TextField 占位文案「发送指令到该席位会话」（绑定 `$instruction`） | `sending` 为真显示「发送中…」；`sending` 或 `instruction` 去空白为空时禁用 | 占位文案「发送指令到该席位会话」输入框右侧按文案「发送」/「发送中…」定位；窗口内无 accessibilityIdentifier |
| SupervisorDashboardView.swift:2346 | SupervisionLiveFeedSectionView | `Button(expanded ? "收起" : "展开")`，点击 `expanded.toggle()`；同行标题「实时流水」+ `\(events.count) 条` | `expanded` 为真显示「收起」且下方展开流水列表（空时显示等待/当前状态文案），为假显示「展开」 | 「实时流水」标题行右侧按文案「展开」/「收起」定位；窗口内无 accessibilityIdentifier |
| TaskDispatchViews.swift:223 | ChannelDispatchTasksSection | label 为子视图 `DispatchTaskCardView(task: task)`（`.buttonStyle(.plain)`）；`task` 来自 `ForEach(tasks)`，点击设 `selectedTask = task` 打开详情 sheet；卡片内具体文案在子视图内部，不在本窗口内 | `tasks` 非空时逐条出现（空态为另一分支的提示文案） | 按任务卡片子视图实际渲染的任务文案定位整卡；窗口内无 accessibilityIdentifier |
| WebSeatViews.swift:531 | WebSeatChannelPicker | `Toggle(channel.name.isEmpty ? channel.id : channel.name, isOn: …)`；`channel` 来自 `ForEach(serviceChannels)`，文案为频道名、为空时回退频道 `channel.id`（均为数据变量）；页面导航标题「服务的频道」 | 开关态 `currentSeat?.channelIds.contains(channel.id) ?? false`；切换时增删 `currentSeat.channelIds` 并 `engine.setChannels(current, channelIds: ids)`，`currentSeat` 为空时 set 直接返回 | 「服务的频道」页按开关文案（频道名或 id）定位 switch，并读其 on/off 值；窗口内无 accessibilityIdentifier |
| WebhookSeatManagementView.swift:282 | CreatedHookInfo | `Button(isDeleting ? "删除中…" : "确认删除", role: .destructive)`，点击 `deleteHook(hook)`（`hook = deleteTarget`）；`.accessibilityIdentifier("webhook.deleteInboundConfirm")`；所在 alert 标题「删除入站 Webhook」，message 含 `deleteTarget` 的 name（空则 id） | `deleteTarget != nil` 时弹出 alert；`isDeleting` 为真显示「删除中…」且禁用（同 alert「取消」钮亦禁用） | 优先按 accessibilityIdentifier `webhook.deleteInboundConfirm` 定位，其次 alert 内按「确认删除」/「删除中…」 |
| WebhookSeatManagementView.swift:822 | SeatManagementView | `Button(isDeletingSeat ? "删除中…" : "确认删除", role: .destructive)`，点击 `deleteSeat(seat)`（`seat = deleteTarget`）；`.accessibilityIdentifier("seatManagement.deleteConfirm")`；所在 alert 标题「删除席位」，message 含 `deleteTarget` 的 name（空则 id）与 id | `deleteTarget != nil` 时弹出 alert；`isDeletingSeat` 为真显示「删除中…」且禁用（同 alert「取消」钮亦禁用） | 优先按 accessibilityIdentifier `seatManagement.deleteConfirm` 定位，其次 alert 内按「确认删除」/「删除中…」 |

## 3. 计数闭合（可复现）

### 方法

- 文件清单：pbxproj PBXBuildFile 编译副本 22 个 UI 文件：App/WhereverCodeAgentApp.swift、FlagshipUI/{FlagshipApp,FlagshipRouteDestinations,CRUDEntryViews}.swift、Services/ChannelTransport.swift、Data/{LocalData,DmMiddlePresentation}.swift、Views/{BrainSettingsView,ConnectedAppsView,DeviceCodeLoginView,DevicesView,DialogComponents,MessageCenterView,ModelSettingsView,SettingsSectionsViews,SettingsView,SupervisorDashboardView,SupervisorSeatCardView,TaskDispatchViews,TasksView,WebSeatViews,WebhookSeatManagementView}.swift（均在 ios/WhereverCodeAgent/ 下；Views/PairingViews.swift 等未编译不计）。
- 控件 pattern（github_read_file pattern 模式逐文件）：`\b(Button|Picker|Toggle|NavigationLink|Menu|Link|ShareLink|Stepper|DatePicker)\s*(\(|\{)|\.onTapGesture\s*\{`，按构造器实例计（同行两个构造器计 2，见下 SupervisorDashboardView:2321）；注释/字符串中的裸词（如变量名 showingDatePicker）不计，须带构造器括号/闭包才命中。FRD 大文件 pattern 内容截断 100 行，改按类型逐个 pattern 取 match_count 复核（Button237/Picker13/Toggle11/NavigationLink12/Menu10/ShareLink1/Stepper1/DatePicker1/onTapGesture1，合计 287 行）。
- 输入框 pattern：`TextField|SecureField|DatePicker` 子串逐文件，再按词边界 `\b(TextField|SecureField|DatePicker)\b` 分项；子串命中行与实例数的差额逐处核对（见 DatePicker 说明）。

### 控件分项与总数（闭合）

| 控件 | 原报 | 修正 | 说明 |
|---|---|---|---|
| Button | 577 | 578 | 补漏 SupervisorDashboardView.swift:2321 同行第二钮「打回返工」（原附录只录「整单批准」） |
| Picker | 25 | 25 | 不含 DatePicker |
| Toggle | 24 | 24 | |
| NavigationLink | 22 | 22 | |
| Menu | 14 | 14 | |
| onTapGesture | 3 | 3 | DialogComponents:43、FlagshipApp:727、FRD 1 处 |
| Link/ShareLink | 2 | 2 | DeviceCodeLoginView Link 1 + FRD ShareLink 1 |
| Stepper | 1 | 1 | FRD |
| DatePicker | 「另 6 处」 | 1 | 见下，计入总数 |
| **控件总数** | 668（未含 DatePicker） | **670** | 578+25+24+22+14+3+2+1+1=670 |

文案分类闭合：静态文案 571（原 569 + 打回返工 1 + DatePicker「跳到哪一天」1）+ 动态文案 79（§2 全部解析）+ 整行数据文案 12（原误判纯图标，§4）+ 纯图标无文案 8 = 670。

### DatePicker 复核（原「6 处」为误计）

FRD pattern `TextField|SecureField|DatePicker` match_count=61 行，行内词边界关键词合计 56（TextField 55 + DatePicker 1），差额 5 行是变量名 `showingDatePicker` 的引用行（子串含 DatePicker、非构造器）：FRD:4907（@State 声明）、5020（sheet isPresented）、5029/5033（置 false）、5302（置 true）。真正的 DatePicker 构造器仅 1 处：FlagshipRouteDestinations.swift:5023 `DatePicker("跳到哪一天", selection: $jumpDate, displayedComponents: .date)`。原「6 处」即把这 6 行子串命中误作 6 个控件，现更正为 1 并计入总数 670。

### 输入框精确计数（不计入控件总数 670；若合并计交互元素为 670+142=812）

TextField 精确 133 处、SecureField 9 处，合计 142。逐文件（TextField/SecureField）：BrainSettingsView 10/2、ConnectedAppsView 1/0、DevicesView 11/1、DialogComponents 4/0、FlagshipApp 1/0、FlagshipRouteDestinations 55/0、LocalData 5/0、ModelSettingsView 9/3、SettingsSectionsViews 0/1、SettingsView 5/1、SupervisorDashboardView 7/0、TaskDispatchViews 3/0、TasksView 7/0、WebSeatViews 8/0、WebhookSeatManagementView 7/1，其余 7 文件 0。SecureField 9 处文件:行号：BrainSettingsView:790,1438；ModelSettingsView:303,572,710；DevicesView:541；SettingsView:156；SettingsSectionsViews:64；WebhookSeatManagementView:580。全部不采集、不代输。

### 无障碍标注计数（子串口径）

22 文件 pattern `accessibilityLabel|accessibilityIdentifier|dialogAccessibility`：accessibilityLabel 子串 26 处；accessibilityIdentifier 子串 119 处（含变量/入参引用，非全为静态字面量，原报「静态 104」口径未复现、作废，以此子串计数为准）；dialogAccessibilityLabel 2 处、dialogAccessibilityID 5 处（DialogComponents 封装）。

## 4. 缺口逐项标注（可观察/可点/不支持/归属/修法）

静态枚举 ≠ 已支持操作：下表「可点」均为源码静态判定，真机/模拟器 NOT_RUN，运行时无障碍树合并与可点性须真机复核。本单为清单交付，不改 App 代码；修法列文件:行号供后续修复单。

### 4.1 纯图标无 accessibilityLabel：原报 20 处更正为 8 处

逐处读源码复核：12 处为整行按钮（label 含 Text 文案、图标只是选中/行尾指示），原判定误判，现更正（附录已就地改）：

| 文件:行 | 实际 label | 判定 |
|---|---|---|
| BrainSettingsView.swift:1065 | Text(item.label)+Text(item.host)，checkmark.circle.fill/circle 选中指示 | 可观察（按 item.label）/可点，非纯图标 |
| BrainSettingsView.swift:1236 | Text(config.label)+免费档/付费档，checkmark 选中指示 | 可观察/可点，非纯图标 |
| FlagshipApp.swift:400 | Text(conv.title)+bubble.left，identifier drawer.conversation.\(conv.id) | 可观察/可点 |
| FlagshipRouteDestinations.swift:1012 | 项目卡 Text(project.project.name) 等整卡 | 可观察/可点 |
| FlagshipRouteDestinations.swift:2237 | Text(dev.displayName)+Text(dev.baseUrl)，checkmark 勾选指示 | 可观察/可点 |
| FlagshipRouteDestinations.swift:5216 | Text(displayName)+chevron.down，identifier channel.switchButton | 可观察/可点 |
| FlagshipRouteDestinations.swift:8711 | Label Text(title)+chevron.right 行尾指示 | 可观察/可点 |
| LocalData.swift:2211 | Text(display.text)+chevron.down，identifier chat.projectSource | 可观察/可点 |
| LocalData.swift:2292 | Text(project.project.name)，checkmark 当前指示 | 可观察/可点 |
| LocalData.swift:2662 | Text(AgentPickerLabels.title(ag))，checkmark 在按钮外 | 可观察/可点 |
| LocalData.swift:2869 | Text(partnerLabel)+chevron.down，identifier home.agentSelectorButton | 可观察/可点 |
| SettingsView.swift:59 | Text(channel.displayName)，checkmark 选中指示 | 可观察/可点 |

真纯图标无 accessibilityLabel 8 处：

| 文件:行 | 图标/作用 | 可观察 | 可点 | 归属/修法 |
|---|---|---|---|---|
| DialogComponents.swift:283 | arrow.up 拉顶 | 有 identifier dialog.scrollToTop | 静态可点（NOT_RUN） | 补 accessibilityLabel「回到顶部」 |
| DialogComponents.swift:297 | arrow.down 拉底 | 有 identifier dialog.scrollToBottom | 静态可点（NOT_RUN） | 补 accessibilityLabel「回到底部」 |
| DialogComponents.swift:641 | 发送 arrow.up/arrow.up.circle.fill | 有 dialogAccessibilityID(sendAccessibilityID 变量) | 静态可点（NOT_RUN） | 补 accessibilityLabel「发送」或确认变量值稳定 |
| FlagshipApp.swift:368 | xmark.circle.fill 清空抽屉搜索 | 无 label 无 identifier | 位置可点、不可按名定位 | 补 accessibilityLabel「清空搜索」+identifier |
| FlagshipRouteDestinations.swift:845 | xmark.circle.fill 清空项目搜索 | 无 | 同上 | 补「清空搜索」 |
| FlagshipRouteDestinations.swift:4153 | xmark.circle.fill 清空频道搜索 | 无 | 同上 | 补「清空搜索」 |
| FlagshipRouteDestinations.swift:6123 | xmark.circle.fill 移除附件引用 | 无 | 同上 | 补「移除附件引用」 |
| LocalData.swift:2828 | xmark.circle.fill 移除附件 | 无 | 同上 | 补「移除附件」 |

### 4.2 其他缺口

| 项 | 文件:行号 | 可观察/可点/不支持 | 归属/修法 |
|---|---|---|---|
| 抽屉重复 accessibilityIdentifier | FlagshipApp.swift:335-336 同一按钮连写 drawer.menu.\(menu.rawValue) 与 drawer.parent.\(menu.rawValue) | 可观察（文案对话/项目/频道/控制）/可点；identifier 后者覆盖前者，drawer.menu.* 不可达 | 只保留一个（建议 drawer.menu.*），删另一行 |
| contextMenu 5 处 | LocalData.swift:1646、FlagshipApp.swift:434、FlagshipRouteDestinations.swift:4307,4461,5932 | 菜单项文案可观察（展开后）；长按手势无注入时不支持 | 须手势注入（NOT_RUN）；或补等价可见入口 |
| swipeActions 3 处 | LocalData.swift:1639、WebSeatViews.swift:292,373 | 滑动动作展开后可观察；滑动手势无注入时不支持 | 须手势注入（NOT_RUN）；或补等价可见入口 |
| SecureField 9 处 | 见 §3 行号表 | 可观察占位文案；内容不采集、不代输，不支持代填 | 机主本人输入 |
| 跨 App 观察/点击 | ios/ 全树 ScreenLeg/AccessibilityService/AXUIElement/UIAccessibility 0 命中 | 不支持（iOS 沙盒无屏幕腿等价物） | 其他 App 按原确认门且实际不可达（NOT_RUN） |
| 系统弹窗/OAuth/App Store | 外部浏览器登录页等 | 不在本 App 无障碍树内，不支持 | 机主本人操作 |
| 离屏/折叠/虚拟列表未渲染项 | 各 List/ScrollView | 须先滚动或展开才可观察/可点（NOT_RUN） | 走查时先滚动定位 |

## 5. CI 逐线清单（docs-only，skipped 不计真跑）

上一头 404d6ec5c7ff3e84e2018925251dd486cca81aca 三线（本返工头 CI 在 submit/频道交付帖逐线列明，口径相同）：

| workflow | run id | 结论 | job 明细 |
|---|---|---|---|
| iOS | 49971330392 | success | Detect iOS Changes=success；iOS Gate (Build & Unit Tests)=success；skipped：iOS Simulator Smoke Capture、iOS Xcode Build & Simulator Tests、iOS Pure Logic SPM Tests、iOS Contract & Wiring Checks、iOS Package Unsigned IPA |
| Android CI | 49971330435 | success | Detect Android Changes=success；Android Gate (Compile & Unit Tests)=success；skipped：Android Emulator Smoke Capture、Android Compile & Unit Tests、Android Lint、Android Package APKs |
| Hand Server Tests | 49971330334 | success | Detect Server Changes=success；hand-server-tests=success（Gate 评估）；skipped：Run Hand Server Tests |

即 docs-only 变更下构建/测试 job 按路径过滤 skipped、Gate success，不宣称构建/测试真跑；真机/模拟器 NOT_RUN。

## 6. 编译副本与能力边界（保留原判定）

- 认 pbxproj PBXBuildFile：FlagshipUI/FlagshipRouteDestinations.swift（10100 行）、FlagshipApp、CRUDEntryViews、Services/ChannelTransport、Data/LocalData、Data/DmMiddlePresentation 及 Views/ 除 PairingViews 外均在编译列表；未编译不计：Views/PairingViews.swift、Services/HandNatTransport.swift、HandRelayTransport.swift、Pairing.swift、PlatformDiscovery.swift、Models/PlatformConnectionSummary.swift、ios/Package.swift。
- iOS 无屏幕腿（全树 0 命中，见 §4.2）；与安卓相同：71 屏路由注册表（FlagshipApp.swift:82 起）、91 条功能入口 EntryRegistry（Data/EntryRegistry.swift:51 起，FeatureCenterSheet 动态渲染 FlagshipApp.swift:798-907）、抽屉一级菜单四项对话/项目/频道/控制（安卓抽屉另有会话/任务/Agent 等行）。
- 与安卓不同：SwiftUI 文案与点击同节点，无安卓容器行 P0；对应风险为纯图标缺标签 8 处（§4.1）与动态文案 79 处（§2，运行时文案含发送/删除时按硬危险标注）。

## 附录：全部控件聚合表（670 处）

按文件→结构体聚合；同文案多处合并行号；动态行文案为解析摘要（详见 §2），误判行已更正（§4.1），补录打回返工与 DatePicker。危险等级仅标注（自家 App 直点免逐个授权）。

### BrainSettingsView.swift · BrainSettingsView

| 控件 | 文案 | 标签类型 | 无障碍标签 | 危险等级 | 行号 |
|---|---|---|---|---|---|
| Button | 恢复 \(BrainBootstrap.seedConfigFor(brainId: brainId)?.label ?? brainId) | 文案 | - | 状态变更(标注) | 311 |
| Button | 添加 | 文案 | - | 状态变更(标注) | 340 |
| Button | 取消 | 文案 | - | 状态变更(标注) | 347 |
| Button | 常用模型服务商 | 文案(子视图) | - | 普通 | 358 |
| Button | 免费 token 模型服务商 | 文案(子视图) | - | 状态变更(标注) | 368 |
| Button | 自动发现设备上的模型 | 文案(子视图) | - | 普通 | 378 |
| Button | 添加通用模型 API（手动输入） | 文案(子视图) | - | 状态变更(标注) | 388 |
| Toggle | 智能路由（自动切换模型） | 文案 | - | 普通 | 405 |
| Toggle | 允许切到付费模型 | 文案 | - | 状态变更(标注) | 414 |
| Button | 选择路由池模型 | 文案(子视图) | - | 普通 | 427 |
| Button | 无字面文案；label 为子视图 `BrainRowView(config: config, isCurrent: model.currentBrainId == config.b…（详见动态解析表） | 动态文案(已解析) | - | 普通 | 515 |

### BrainSettingsView.swift · CommonProviderPickerSheet

| 控件 | 文案 | 标签类型 | 无障碍标签 | 危险等级 | 行号 |
|---|---|---|---|---|---|
| Button | label VStack 三行数据文案：`Text(preset.displayName)`、`Text(preset.baseUrl)`、`preset.note` 非空时 `T…（详见动态解析表） | 动态文案(已解析) | - | 普通 | 616 |
| Button | 取消 | 文案 | - | 状态变更(标注) | 635 |

### BrainSettingsView.swift · FreeProviderStep

| 控件 | 文案 | 标签类型 | 无障碍标签 | 危险等级 | 行号 |
|---|---|---|---|---|---|
| Button | 三元原文 `step ==.selectProvider? "取消": "上一步"`，点击 `handleBackOrCancel()` | 动态文案(已解析) | - | 状态变更(标注) | 683 |
| Button | 自定义 | 文案(子视图) | - | 普通 | 710 |
| Button | ＋ 添加自定义服务商（名单上没有的） | 文案(子视图) | - | 状态变更(标注) | 746 |
| Button | 下一步 | 文案 | - | 普通 | 766,801 |
| Button | 勾选要添加的模型 | 文案(子视图) | - | 状态变更(标注) | 849 |
| Button | 添加所选 (\(checkedModelIndices.count)) | 文案 | - | 状态变更(标注) | 870 |

### BrainSettingsView.swift · CustomFreeProviderDialog

| 控件 | 文案 | 标签类型 | 无障碍标签 | 危险等级 | 行号 |
|---|---|---|---|---|---|
| Picker | 模式 | 文案 | - | 普通 | 937 |
| Button | 保存服务商 | 文案 | - | 状态变更(标注) | 957 |
| Button | 取消 | 文案 | - | 状态变更(标注) | 967 |

### BrainSettingsView.swift · DiscoveryStep

| 控件 | 文案 | 标签类型 | 无障碍标签 | 危险等级 | 行号 |
|---|---|---|---|---|---|
| Button | 三元原文 `step ==.selectSources? "取消": "上一步"`；前者 `dismiss()`，后者 `step =.selectSources` | 动态文案(已解析) | - | 状态变更(标注) | 1048 |
| Button | Text(item.label)+Text(item.host)，checkmark.circle.fill/circle 为选中指示 | 文案(子视图/数据) | - | 普通 | 1065 |
| Button | 开始扫描 | 文案 | - | 普通 | 1096 |
| Button | \(item.sourceLabel) · \(item.baseUrl) | 文案(子视图) | - | 普通 | 1112 |
| Button | 添加所选 (\(checkedDiscoveredIndices.count)) | 文案 | - | 状态变更(标注) | 1135 |

### BrainSettingsView.swift · RoutingPoolPickerSheet

| 控件 | 文案 | 标签类型 | 无障碍标签 | 危险等级 | 行号 |
|---|---|---|---|---|---|
| Button | Text(config.label)+免费档/付费档，checkmark.circle.fill 为选中指示 | 文案(子视图/数据) | - | 普通 | 1236 |
| Button | 取消 | 文案 | - | 状态变更(标注) | 1270 |
| Button | 保存 | 文案 | - | 状态变更(标注) | 1273 |

### BrainSettingsView.swift · BrainEditorView

| 控件 | 文案 | 标签类型 | 无障碍标签 | 危险等级 | 行号 |
|---|---|---|---|---|---|
| Menu | 套用预置 | 文案 | - | 普通 | 1387 |
| Button | 基本信息 | 文案(子视图) | - | 普通 | 1389 |
| Button | 刷新模型列表 | 文案 | - | 状态变更(标注) | 1409 |
| Button | 模型 | 文案(子视图) | - | 普通 | 1421 |
| Button | 设为当前模型 | 文案 | - | 状态变更(标注) | 1452 |
| Button | 取消当前模型（停用大脑层） | 文案 | - | 状态变更(标注) | 1477 |
| Button | 保存 | 文案 | - | 状态变更(标注) | 1482 |
| Button | 删除这个模型 | 文案 | - | 硬危险(标注) | 1486 |
| Button | 删除 | 文案 | - | 硬危险(标注) | 1506 |
| Button | 取消 | 文案 | - | 状态变更(标注) | 1510 |
| Button | 退出登录 | 文案 | - | 状态变更(标注) | 1555 |
| Button | 登录… | 文案 | - | 状态变更(标注) | 1559 |

### CRUDEntryViews.swift · CRUDRowMenuButton

| 控件 | 文案 | 标签类型 | 无障碍标签 | 危险等级 | 行号 |
|---|---|---|---|---|---|
| Menu | Menu 本体无文字，label 为图标 `Image(systemName: "ellipsis.circle")`（44×44）；菜单项数据驱动：`ForEach(action…（详见动态解析表） | 动态文案(已解析) | - | 普通 | 193 |
| Button | 更多操作 | 文案(子视图) | 更多操作 | 普通 | 195 |

### ConnectedAppsView.swift · ConnectedAppsView

| 控件 | 文案 | 标签类型 | 无障碍标签 | 危险等级 | 行号 |
|---|---|---|---|---|---|
| Button | 配对窗口 | 文案(子视图) | - | 状态变更(标注) | 72 |
| Button | 清理已撤销记录 | 文案(子视图) | - | 硬危险(标注) | 118 |
| Button | 完成 | 文案 | - | 普通 | 135 |
| Button | 撤销 | 文案 | - | 硬危险(标注) | 162 |
| Button | 取消 | 文案 | - | 状态变更(标注) | 168 |
| Button | 批准 | 文案(子视图) | - | 状态变更(标注) | 195 |
| Button | 拒绝 | 文案(子视图) | - | 状态变更(标注) | 204 |
| Button | 撤销连接 | 文案(子视图) | - | 硬危险(标注) | 246 |

### ConnectedAppsView.swift · ConnectedAppApproveFormView

| 控件 | 文案 | 标签类型 | 无障碍标签 | 危险等级 | 行号 |
|---|---|---|---|---|---|
| Button | 开启配对窗口（5 分钟） | 文案 | - | 状态变更(标注) | 457 |
| Toggle | 同时允许读取频道消息 | 文案 | - | 状态变更(标注) | 469 |
| Button | 确认批准 | 文案 | - | 状态变更(标注) | 489 |
| Button | 取消 | 文案 | - | 状态变更(标注) | 510 |

### DeviceCodeLoginView.swift · Phase

| 控件 | 文案 | 标签类型 | 无障碍标签 | 危险等级 | 行号 |
|---|---|---|---|---|---|
| Link | 打开浏览器 | 文案 | - | 状态变更(标注) | 64 |
| Button | 取消登录 | 文案 | - | 状态变更(标注) | 92 |

### DevicesView.swift · DevicesView

| 控件 | 文案 | 标签类型 | 无障碍标签 | 危险等级 | 行号 |
|---|---|---|---|---|---|
| Button | 取消 | 文案 | - | 状态变更(标注) | 57 |
| Button | 删除 | 文案 | - | 硬危险(标注) | 58 |
| Button | 添加设备 | 文案(子视图) | - | 状态变更(标注) | 104 |
| Button | 在新设备上安装 Hand | 文案(子视图) | - | 状态变更(标注) | 112 |
| Button | \(hostedCount) 个 Agent | 文案(子视图) | - | 普通 | 145 |

### DevicesView.swift · AddDeviceSheet

| 控件 | 文案 | 标签类型 | 无障碍标签 | 危险等级 | 行号 |
|---|---|---|---|---|---|
| Button | 取消 | 文案 | - | 状态变更(标注) | 406 |
| Button | 三元原文 `hello.clientStatus == "APPROVED"? "确认添加": "确认配对"`，点击 `executePairConfirm()`；`hello` …（详见动态解析表） | 动态文案(已解析) | - | 状态变更(标注) | 410 |
| Button | 扫码配对设备（推荐） | 文案(子视图) | - | 状态变更(标注) | 434 |
| Button | 从剪贴板粘贴 | 文案 | - | 普通 | 449 |
| Button | 自动配对 | 文案 | - | 状态变更(标注) | 457 |
| Button | 重新扫描 | 文案 | - | 普通 | 485 |
| Button | \(peer.host):\(String(peer.port)) | 文案(子视图) | - | 普通 | 488 |
| Button | 手动连接（主机/地址）… | 文案(子视图) | - | 状态变更(标注) | 515 |
| Button | 在新设备上安装 Hand | 文案(子视图) | - | 状态变更(标注) | 547 |
| Button | 正在连接… | 文案(子视图) | - | 状态变更(标注) | 566 |
| Button | label `Label(isRefreshingCode? "正在请求远端刷新…": "免命令行远程刷新配对码", systemImage: "arrow.triangle.2.…（详见动态解析表） | 动态文案(已解析) | - | 普通 | 634 |

### DevicesView.swift · HandQRScannerSheet

| 控件 | 文案 | 标签类型 | 无障碍标签 | 危险等级 | 行号 |
|---|---|---|---|---|---|
| Button | 取消 | 文案 | - | 状态变更(标注) | 920 |

### DevicesView.swift · InstallGuideSheet

| 控件 | 文案 | 标签类型 | 无障碍标签 | 危险等级 | 行号 |
|---|---|---|---|---|---|
| Picker | 操作系统 | 文案 | - | 普通 | 938 |
| Button | 复制命令 | 文案(子视图) | - | 状态变更(标注) | 966 |
| Button | 完成 | 文案 | - | 普通 | 1011 |

### DevicesView.swift · DeviceDetailSheet

| 控件 | 文案 | 标签类型 | 无障碍标签 | 危险等级 | 行号 |
|---|---|---|---|---|---|
| Button | 设备标识与连接 | 文案(子视图) | - | 状态变更(标注) | 1093 |
| Button | 进入 Agent 管理配置 / 调度 Agent | 文案 | - | 普通 | 1119 |
| Button | 承载 Agent（只读关联信息 · \(hello.agents.count) 个） | 文案(子视图) | - | 普通 | 1128 |
| Button | 向目标机授权此目录 (authorizeProjectFolder) | 文案 | - | 硬危险(标注) | 1155 |
| Button | 目录文件列表（\(directoryFiles.count) 项）： | 文案(子视图) | - | 普通 | 1168 |
| Button | 截图 | 文案 | - | 普通 | 1202 |
| Button | 嵌套三元原文 `screenshotPixelSize == nil? "点击（先截图）": (clickArmed? "取消点击": "点击")` | 动态文案(已解析) | - | 状态变更(标注) | 1204 |
| Button | 状态 | 文案 | - | 普通 | 1215 |
| Button | 查看关联任务 | 文案 | - | 普通 | 1251 |
| Button | 更新 Hand | 文案 | - | 状态变更(标注) | 1256 |
| Button | 取消配对并撤销凭据 | 文案 | - | 硬危险(标注) | 1261,1279 |
| Button | 删除设备 | 文案 | - | 硬危险(标注) | 1265,1287 |
| Button | 完成 | 文案 | - | 普通 | 1274 |
| Button | 取消 | 文案 | - | 状态变更(标注) | 1278,1286 |
| Button | 知道了 | 文案 | - | 普通 | 1295 |

### DialogComponents.swift · ?

| 控件 | 文案 | 标签类型 | 无障碍标签 | 危险等级 | 行号 |
|---|---|---|---|---|---|
| TapGesture | dialogTapContent 入参闭包手势（action 为 nil 不装手势，详见 §2） | 动态文案(已解析) | - | 普通 | 43 |

### DialogComponents.swift · DialogMessageListView

| 控件 | 文案 | 标签类型 | 无障碍标签 | 危险等级 | 行号 |
|---|---|---|---|---|---|
| Button | [图标 arrow.up] | 图标无文案 | - | 普通 | 283 |
| Button | [图标 arrow.down] | 图标无文案 | - | 普通 | 297 |

### DialogComponents.swift · SendButtonStyle

| 控件 | 文案 | 标签类型 | 无障碍标签 | 危险等级 | 行号 |
|---|---|---|---|---|---|
| Button | 无文字，label 为图标 `stateIcon(systemName: "stop.fill", fontSize: 12)`，点击 `onStop()` | 动态文案(已解析) | - | 普通 | 635 |
| Button | 无字面文案，label 为图标 `stateIcon(systemName: emptyActionIcon, fontSize: 13)`，图标名与无障碍文案均为变量：`empt…（详见动态解析表） | 动态文案(已解析) | - | 普通 | 638 |
| Button | [图标 arrow.up.circle.fill] | 图标无文案 | - | 普通 | 641 |

### DialogComponents.swift · PlatformConnectionCardSection

| 控件 | 文案 | 标签类型 | 无障碍标签 | 危险等级 | 行号 |
|---|---|---|---|---|---|
| Button | 去设置 | 文案 | - | 普通 | 704 |

### DmMiddlePresentation.swift · DmFoldRow

| 控件 | 文案 | 标签类型 | 无障碍标签 | 危险等级 | 行号 |
|---|---|---|---|---|---|
| Button | label `Text(expanded? label.replacingOccurrences(of: "›", with: "⌄"): label)`；`label: Stri…（详见动态解析表） | 动态文案(已解析) | - | 普通 | 297 |

### DmMiddlePresentation.swift · DmArtifactChipRow

| 控件 | 文案 | 标签类型 | 无障碍标签 | 危险等级 | 行号 |
|---|---|---|---|---|---|
| Button | \(chip.kindLabel) · \(chip.fileName) | 文案(子视图) | 打开成果文件 \(chip.fileName) | 普通 | 330 |

### DmMiddlePresentation.swift · DmBottomActionRow

| 控件 | 文案 | 标签类型 | 无障碍标签 | 危险等级 | 行号 |
|---|---|---|---|---|---|
| Button | 无字面文案，label 为图标 `Image(systemName: action.systemImage)`；`action` 来自 `ForEach(actions, id: …（详见动态解析表） | 动态文案(已解析) | - | 普通 | 365 |

### FlagshipApp.swift · FlagshipDrawerView

| 控件 | 文案 | 标签类型 | 无障碍标签 | 危险等级 | 行号 |
|---|---|---|---|---|---|
| Button | 关闭抽屉 | 文案(子视图) | 关闭抽屉 | 普通 | 294 |
| Button | label 为 `Image(systemName: menu.iconName)` + `Text(menu.rawValue)`；`menu` 来自 `ForEach(Flag…（详见动态解析表） | 动态文案(已解析) | - | 普通 | 314 |
| Button | [图标 xmark.circle.fill] | 图标无文案 | - | 普通 | 368 |
| Button | Text(conv.title) 会话行，bubble.left 为行图标，identifier drawer.conversation.\(conv.id) | 文案(子视图/数据) | - | 普通 | 400 |
| Button | 删除会话 | 文案(子视图) | 删除会话 | 硬危险(标注) | 418 |
| Button | 清空记录 | 文案(子视图) | - | 普通 | 436 |
| Button | 删除会话 | 文案(子视图) | - | 硬危险(标注) | 444 |
| Button | W | 文案(子视图) | - | 普通 | 465 |
| Button | 新对话 | 文案(子视图) | 新对话 | 普通 | 500 |
| Button | 全部功能（\(EntryRegistry.ENTRIES.count) 项全表） | 文案(子视图) | - | 普通 | 525 |

### FlagshipApp.swift · FlagshipShellView

| 控件 | 文案 | 标签类型 | 无障碍标签 | 危险等级 | 行号 |
|---|---|---|---|---|---|
| Button | 返回 | 文案(子视图) | 返回 | 普通 | 648 |
| Button | 打开导航抽屉 | 文案(子视图) | 打开导航抽屉 | 状态变更(标注) | 655 |
| TapGesture | 无文案；抽屉背景遮罩 `Color.black.opacity(0.28).ignoresSafeArea().onTapGesture { withAnimation { isD…（详见动态解析表） | 动态文案(已解析) | - | 普通 | 727 |

### FlagshipApp.swift · FeatureCenterSheet

| 控件 | 文案 | 标签类型 | 无障碍标签 | 危险等级 | 行号 |
|---|---|---|---|---|---|
| Button | 全部 (\(EntryRegistry.ENTRIES.count)) | 文案(子视图) | - | 普通 | 821 |
| Button | \(g.rawValue) (\(count)) | 文案(子视图) | - | 普通 | 832 |
| Button | 安全权限与操作审计 | 文案 | - | 普通 | 856 |
| Button | 检查点、恢复与扩展中心 | 文案 | - | 状态变更(标注) | 857 |
| Button | label 数据文案三处：`Text(entry.title)`、`Text(entry.group.rawValue)`、状态胶囊 `Text(entry.status.rawV…（详见动态解析表） | 动态文案(已解析) | - | 普通 | 863 |
| Button | 关闭 | 文案 | - | 普通 | 898 |

### FlagshipRouteDestinations.swift · HistoryConversationsScreen

| 控件 | 文案 | 标签类型 | 无障碍标签 | 危险等级 | 行号 |
|---|---|---|---|---|---|
| Button | 打开 | 文案 | - | 状态变更(标注) | 211 |
| Button | 分叉 | 文案 | - | 普通 | 216 |

### FlagshipRouteDestinations.swift · GlobalSearchScreen

| 控件 | 文案 | 标签类型 | 无障碍标签 | 危险等级 | 行号 |
|---|---|---|---|---|---|
| Button | 匹配会话 (\(convs.count)) | 文案(子视图) | - | 普通 | 251 |
| Button | \(t.title) [\(t.state)] | 文案 | - | 普通 | 259 |
| Button | 匹配项目 (\(projects.count)) | 文案(子视图) | - | 普通 | 266 |
| Button | \(r.title) (\(r.id)) — \(r.parent.rawValue)/\(r.group) | 文案 | - | 普通 | 273 |

### FlagshipRouteDestinations.swift · VoiceMultimodalScreen

| 控件 | 文案 | 标签类型 | 无障碍标签 | 危险等级 | 行号 |
|---|---|---|---|---|---|
| Button | 挂载到当前输入栏 | 文案 | - | 普通 | 299 |
| Button | 填入对话首页输入框 | 文案 | - | 普通 | 308 |

### FlagshipRouteDestinations.swift · ComposeTaskScreen

| 控件 | 文案 | 标签类型 | 无障碍标签 | 危险等级 | 行号 |
|---|---|---|---|---|---|
| Stepper | 优先级：P\(priority) | 文案 | - | 普通 | 340 |
| Picker | 目标执行环境 | 文案 | - | 状态变更(标注) | 343 |
| Button | 创建正式任务 | 文案 | - | 状态变更(标注) | 356 |

### FlagshipRouteDestinations.swift · PlanAndCheckpointsScreen

| 控件 | 文案 | 标签类型 | 无障碍标签 | 危险等级 | 行号 |
|---|---|---|---|---|---|
| Button | 执行 Planner 幂等键与工具白名单校验 | 文案 | - | 状态变更(标注) | 423 |

### FlagshipRouteDestinations.swift · QueueAndSchedulerScreen

| 控件 | 文案 | 标签类型 | 无障碍标签 | 危险等级 | 行号 |
|---|---|---|---|---|---|
| Button | 待审批 (\(current.pendingApprovalCount)) | 文案(子视图) | - | 普通 | 542 |

### FlagshipRouteDestinations.swift · ApprovalsCenterScreen

| 控件 | 文案 | 标签类型 | 无障碍标签 | 危险等级 | 行号 |
|---|---|---|---|---|---|
| Button | 模拟生成一条本地高危写入待审批请求 | 文案 | - | 普通 | 576 |
| Button | 批准执行 | 文案 | - | 状态变更(标注) | 603 |
| Button | 拒绝 | 文案 | - | 状态变更(标注) | 605 |

### FlagshipRouteDestinations.swift · CodeReviewScreen

| 控件 | 文案 | 标签类型 | 无障碍标签 | 危险等级 | 行号 |
|---|---|---|---|---|---|
| NavigationLink | 待审查 / 需返工任务 (\(tasks.count)) | 文案(子视图) | - | 普通 | 634 |

### FlagshipRouteDestinations.swift · ProjectFilter

| 控件 | 文案 | 标签类型 | 无障碍标签 | 危险等级 | 行号 |
|---|---|---|---|---|---|
| TapGesture | 打开文件夹 | 文案(子视图) | - | 状态变更(标注) | 730 |
| Button | 取消 | 文案 | - | 状态变更(标注) | 767,955 |
| Button | label 为 VStack：Text(title)+Text(detail)，均为 `projectSourceRow(_:detail:action:)` 参数；调用处（757…（详见动态解析表） | 动态文案(已解析) | - | 普通 | 775 |
| Button | Text(filter.rawValue)，filter ∈ ProjectFilter.allCases，rawValue 依次「全部」「本机」「远端设备」（689-693 行枚…（详见动态解析表） | 动态文案(已解析) | - | 普通 | 864 |
| Button | 打开导航抽屉 | 文案(子视图) | 打开导航抽屉 | 状态变更(标注) | 794 |
| Button | 新建项目 | 文案(子视图) | - | 状态变更(标注) | 815 |
| Button | [图标 xmark.circle.fill] | 图标无文案 | - | 普通 | 845 |
| Button | 创建 | 文案 | - | 状态变更(标注) | 958 |

### FlagshipRouteDestinations.swift · ProjectCardView

| 控件 | 文案 | 标签类型 | 无障碍标签 | 危险等级 | 行号 |
|---|---|---|---|---|---|
| Button | Text(project.project.name) 项目卡整卡 | 文案(子视图/数据) | - | 普通 | 1012 |

### FlagshipRouteDestinations.swift · WorkspaceTab

| 控件 | 文案 | 标签类型 | 无障碍标签 | 危险等级 | 行号 |
|---|---|---|---|---|---|
| Button | Text(tab.rawValue)，tab ∈ WorkspaceTab.allCases，rawValue 依次「概览」「任务」「文件」「代码」「Diff」「产物」「终端」「G…（详见动态解析表） | 动态文案(已解析) | - | 普通 | 1113 |
| Button | 浏览文件 | 文案 | - | 普通 | 1151 |
| Button | 开始对话 | 文案 | - | 普通 | 1152 |
| Button | Git 工作树 | 文案 | - | 普通 | 1153 |
| Button | 预览 | 文案 | - | 普通 | 1154 |
| Button | 新建此项目任务 | 文案 | - | 状态变更(标注) | 1155 |
| Button | 查看项目任务中心 | 文案 | - | 普通 | 1156 |
| Button | 打开代码编辑器 | 文案 | - | 状态变更(标注) | 1157 |
| Button | 执行环境与终端 | 文案 | - | 状态变更(标注) | 1158 |
| Button | 完成 | 文案 | - | 普通 | 1183 |

### FlagshipRouteDestinations.swift · SandboxFileBrowserScreen

| 控件 | 文案 | 标签类型 | 无障碍标签 | 危险等级 | 行号 |
|---|---|---|---|---|---|
| Button | 创建文件 | 文案 | - | 状态变更(标注) | 1217 |
| Button | 编辑 | 文案 | - | 普通 | 1235 |

### FlagshipRouteDestinations.swift · SandboxCodeEditorScreen

| 控件 | 文案 | 标签类型 | 无障碍标签 | 危险等级 | 行号 |
|---|---|---|---|---|---|
| Button | 读取 | 文案 | - | 普通 | 1270 |
| Button | 保存 | 文案 | - | 状态变更(标注) | 1278 |
| Button | 查看变更 | 文案 | - | 普通 | 1296 |
| Button | 局部编辑 | 文案 | - | 普通 | 1303 |
| Button | 询问 Agent | 文案 | - | 普通 | 1307 |

### FlagshipRouteDestinations.swift · TerminalAndExecutionTargetScreen

| 控件 | 文案 | 标签类型 | 无障碍标签 | 危险等级 | 行号 |
|---|---|---|---|---|---|
| Picker | 当前查看的执行面 | 文案 | - | 状态变更(标注) | 1384 |

### FlagshipRouteDestinations.swift · CollaborationAndAgentsScreen

| 控件 | 文案 | 标签类型 | 无障碍标签 | 危险等级 | 行号 |
|---|---|---|---|---|---|
| Button | 添加 Agent | 文案(子视图) | - | 状态变更(标注) | 1561 |
| Toggle | 启用 | 文案 | - | 状态变更(标注) | 1603 |
| Button | `testingAgentId == ag.agentId ? "正在测试…" : "单兵运行测试"` | 动态文案(已解析) | - | 状态变更(标注) | 1629 |
| Button | `probingAgentId == ag.agentId ? "正在测试…" : "测试连接"` | 动态文案(已解析) | - | 状态变更(标注) | 1636 |
| Button | 对话执行 | 文案 | - | 状态变更(标注) | 1643 |
| Button | 指派任务 | 文案 | - | 状态变更(标注) | 1649 |
| Button | 工具权限 | 文案 | - | 普通 | 1658 |
| Button | 编辑 | 文案 | - | 普通 | 1659 |
| Button | 删除 | 文案 | - | 硬危险(标注) | 1665 |
| Button | 管理 | 文案 | - | 普通 | 1686 |
| Button | 号池 | 文案(子视图) | - | 普通 | 1690 |
| Button | 取消 | 文案 | - | 状态变更(标注) | 1713,1769 |
| Button | 移除 | 文案 | - | 硬危险(标注) | 1714 |

### FlagshipRouteDestinations.swift · FormAgentType

| 控件 | 文案 | 标签类型 | 无障碍标签 | 危险等级 | 行号 |
|---|---|---|---|---|---|
| Button | 自动发现设备上的 Agent | 文案(子视图) | - | 普通 | 1985 |
| Button | 号池 | 文案(子视图) | - | 普通 | 2001 |
| Button | 网页版 Agent | 文案(子视图) | - | 普通 | 2011 |
| Picker | 类型 | 文案 | - | 普通 | 2032 |
| Toggle | Manus（云端任务型 API：任务型接口，不走 /models 探针） | 文案 | - | 普通 | 2054 |
| Picker | 绑定执行设备 | 文案 | - | 状态变更(标注) | 2084 |
| Toggle | 直接读 GitHub（该 Agent 能直接读 GitHub 审查完整代码） | 文案 | - | 普通 | 2117 |
| Button | 发一条测试通知 | 文案 | - | 普通 | 2118 |
| Picker | 在哪干活 | 文案 | - | 普通 | 2129 |
| Picker | 归属设备（分组） | 文案 | - | 普通 | 2135 |
| Toggle | 开发（领活写代码） | 文案 | - | 普通 | 2142 |
| Toggle | 审查（审查别人的交付） | 文案 | - | 普通 | 2143 |
| Toggle | 递代码（把交付的改动递给读不到 GitHub 的审查方） | 文案 | - | 普通 | 2144 |
| Toggle | 允许它派活（开着能给其他 Agent 派活，关掉只能领活、读、交结果） | 文案 | - | 状态变更(标注) | 2145 |
| Toggle | 可派单（不可派单的 Agent 只对话、不接任务） | 文案 | - | 状态变更(标注) | 2167 |
| Button | `editing == nil ? "保存 Agent" : "保存修改"` | 动态文案(已解析) | - | 状态变更(标注) | 2179 |
| Button | 取消 | 文案 | - | 状态变更(标注) | 2196,2282,2385 |
| Button | 自动发现 | 文案 | - | 普通 | 2199 |
| Button | Text(dev.displayName)+Text(dev.baseUrl)，checkmark 为勾选指示 | 文案(子视图/数据) | - | 普通 | 2237 |
| Button | 扫描 | 文案 | - | 普通 | 2268 |
| Button | \(item.info.displayName)（\(item.info.folder)）· \(item.device.displayNa | 文案(子视图) | - | 普通 | 2345 |
| Button | 添加所选 (\(checkedDiscoveredIndices.count)) | 文案 | - | 状态变更(标注) | 2375 |

### FlagshipRouteDestinations.swift · McpToolsInspectorScreen

| 控件 | 文案 | 标签类型 | 无障碍标签 | 危险等级 | 行号 |
|---|---|---|---|---|---|
| Button | 去连接管理 | 文案 | - | 状态变更(标注) | 2762 |
| Picker | 待测试调用工具 | 文案 | - | 普通 | 2766 |
| Button | `isCallingTool ? "正在向平台执行 tools/call…" : "执行真实 tools/call 调用"` | 动态文案(已解析) | - | 状态变更(标注) | 2775 |
| Button | 已签发给 \(issuedTokenAgentId ?? issueAgentId)（\(issuedTokenLabel ?? issue | 文案(子视图) | - | 状态变更(标注) | 2802 |
| Button | 复制令牌 | 文案 | - | 状态变更(标注) | 2831 |
| Button | 清除显示 | 文案 | - | 硬危险(标注) | 2837 |
| Button | 打开触发器 | 文案 | - | 状态变更(标注) | 2860 |
| Button | 唤醒策略 | 文案 | - | 普通 | 2863 |
| Button | 可调用 | 文案(子视图) | - | 普通 | 2870 |
| Button | ＋ 添加服务器 | 文案 | - | 状态变更(标注) | 2915 |
| Button | 导入配置 | 文案 | - | 状态变更(标注) | 2923 |
| Button | 插件 | 文案(子视图) | - | 普通 | 2963 |
| Button | 取消 | 文案 | - | 状态变更(标注) | 3019,3053 |
| Button | 导入 | 文案 | - | 状态变更(标注) | 3022 |
| Button | 删除 | 文案 | - | 硬危险(标注) | 3045,3094 |
| Toggle | 启用 | 文案 | - | 状态变更(标注) | 3069 |
| Button | `serverStatuses[server.name]?.hasPrefix("已连接") == true ? "测连通" : "连接"`（「已连接」只是状态前缀条件，不是按钮文…（详见动态解析表） | 动态文案(已解析) | - | 状态变更(标注) | 3082 |
| Button | 编辑 | 文案 | - | 普通 | 3088 |

### FlagshipRouteDestinations.swift · GenericMcpServerFormSheet

| 控件 | 文案 | 标签类型 | 无障碍标签 | 危险等级 | 行号 |
|---|---|---|---|---|---|
| Picker | 传输 | 文案 | - | 普通 | 3231 |
| Toggle | 走 OAuth 2.1 登录（401 时开浏览器授权） | 文案 | - | 状态变更(标注) | 3251 |
| Button | 取消 | 文案 | - | 状态变更(标注) | 3269 |
| Button | 保存 | 文案 | - | 状态变更(标注) | 3272 |

### FlagshipRouteDestinations.swift · SkillsManagementScreen

| 控件 | 文案 | 标签类型 | 无障碍标签 | 危险等级 | 行号 |
|---|---|---|---|---|---|
| Toggle | 已注册技能列表 (\(skillStore.skills.count)) | 文案(子视图) | - | 普通 | 3342 |
| Button | 保存技能 | 文案 | - | 状态变更(标注) | 3354 |

### FlagshipRouteDestinations.swift · ChannelPartition

| 控件 | 文案 | 标签类型 | 无障碍标签 | 危险等级 | 行号 |
|---|---|---|---|---|---|
| Button | 删除频道 | 文案 | - | 硬危险(标注) | 3892 |
| Button | 取消 | 文案 | - | 状态变更(标注) | 3898,3915 |
| Button | 删除私聊 | 文案 | - | 硬危险(标注) | 3909 |
| Button | 好 | 文案 | - | 普通 | 3923,3934 |
| Button | 我知道了 | 文案 | - | 普通 | 3926 |
| Button | 新建频道 | 文案(子视图) | - | 状态变更(标注) | 4005,4088 |
| Button | 关闭 | 文案 | - | 普通 | 4058 |
| Button | 打开导航抽屉 | 文案(子视图) | 打开导航抽屉 | 状态变更(标注) | 4067 |
| Menu | Menu label（4110-4122 行）：Image(systemName:"plus") + Text("新建")；菜单项为「管理频道」(slider.horizontal…（详见动态解析表） | 动态文案(已解析) | - | 普通 | 4084 |
| Button | 管理频道 | 文案(子视图) | - | 普通 | 4085 |
| Button | 发起私聊 | 文案(子视图) | - | 普通 | 4093 |
| Button | 消息中心 | 文案(子视图) | - | 普通 | 4104 |
| Picker | 分区 | 文案 | - | 普通 | 4132 |
| Button | [图标 xmark.circle.fill] | 图标无文案 | - | 普通 | 4153 |
| Button | 前往 Agent 管理 | 文案(子视图) | - | 普通 | 4186 |
| Button | 连接云端 | 文案(子视图) | - | 状态变更(标注) | 4271 |
| Button | label 为 channelRow(ch) 子视图（4347 行起）：主文案 Text(ch.name)，ch ∈ channelLayerGroup 的 rows:[Chann…（详见动态解析表） | 动态文案(已解析) | - | 普通 | 4294 |
| Button | 频道行 contextMenu 内 Label：`ch.isMuted ? "取消免打扰" : "设为免打扰"`，图标 `ch.isMuted ? "bell" : "bell.s…（详见动态解析表） | 动态文案(已解析) | - | 普通 | 4308 |
| Button | 频道行 contextMenu 内 Label：`ch.isIgnored ? "取消忽略" : "忽略消息"`，图标 eye.slash | 动态文案(已解析) | - | 普通 | 4313 |
| Button | 频道行 contextMenu 内 Label(ChannelManagementRules.archiveLabel(isArchived: ch.isArchived, isD…（详见动态解析表） | 动态文案(已解析) | - | 普通 | 4318 |
| Button | label 为 directMessageRow(dm) 子视图（4504 行起）：主文案 Text(dm.targetName)，dm ∈ filteredDMs；头像为 tar…（详见动态解析表） | 动态文案(已解析) | - | 普通 | 4452 |
| Button | 私聊行 contextMenu 内 Label：`dm.isMuted ? "取消免打扰" : "设为免打扰"`，图标 `dm.isMuted ? "bell" : "bell.s…（详见动态解析表） | 动态文案(已解析) | - | 普通 | 4462 |
| Button | 私聊行 contextMenu 内 Label：`dm.isIgnored ? "取消忽略" : "忽略消息"`，图标 eye.slash | 动态文案(已解析) | - | 普通 | 4467 |
| Button | 私聊行 contextMenu 内 Label(ChannelManagementRules.archiveLabel(isArchived: dm.isArchived, isD…（详见动态解析表） | 动态文案(已解析) | - | 普通 | 4472 |
| Button | 频道行 contextMenu 内 Label(CRUDEntryRules.manageLabel(.channel), systemImage:"slider.horizont…（详见动态解析表） | 动态文案(已解析) | - | 普通 | 4323 |
| Button | 频道行 contextMenu 内 destructive Label(CRUDEntryRules.deleteLabel(.channel), systemImage:"tra…（详见动态解析表） | 动态文案(已解析) | - | 硬危险(标注) | 4326 |
| Button | 删除私聊 | 文案(子视图) | - | 硬危险(标注) | 4478 |

### FlagshipRouteDestinations.swift · ChannelDetailWorkspaceView

| 控件 | 文案 | 标签类型 | 无障碍标签 | 危险等级 | 行号 |
|---|---|---|---|---|---|
| Button | 返回 | 文案(子视图) | - | 普通 | 4956 |
| Button | 完成 | 文案 | - | 普通 | 5002,5015 |
| Button | 取消 | 文案 | - | 状态变更(标注) | 5029,5086,5106,5128,5511 |
| Button | 跳转 | 文案 | - | 普通 | 5032 |
| Button | 好的 | 文案 | - | 普通 | 5059 |
| Button | 好 | 文案 | - | 普通 | 5067,5075,6830 |
| Button | 添加 | 文案 | - | 状态变更(标注) | 5081 |
| Button | Button(target.displayName)，target ∈ otherChannels.filter{ $0.id != currentChannelId }，othe…（详见动态解析表） | 动态文案(已解析) | - | 普通 | 5099 |
| Button | 创建 | 文案 | - | 状态变更(标注) | 5131 |
| Button | Text(displayName)+chevron.down，identifier channel.switchButton | 文案(子视图/数据) | - | 普通 | 5216 |
| Button | 查看连接诊断 | 文案(子视图) | - | 状态变更(标注) | 5258 |
| Menu | Menu label（5321-5326 行）为 Image(systemName:"ellipsis.circle")，无文字；菜单项含「频道文件」「任务列表」「搜索消息」「话题…（详见动态解析表） | 动态文案(已解析) | - | 普通 | 5287 |
| Menu | Menu label 为 Text("成员：\(searchSender ?? "全部")")；菜单项为「全部成员」+ ForEach(memberNames) 的 Button(…（详见动态解析表） | 动态文案(已解析) | - | 普通 | 5582 |
| Menu | Menu label 为 Text("时间：\(Self.rangeLabels[searchRangeIndex])")，rangeLabels=["全部时间","今天","近7…（详见动态解析表） | 动态文案(已解析) | - | 普通 | 5590 |
| Menu | Menu label 为 Text("分类：\(Self.kindNames[...])")，kindNames=["全部","图片","文件","链接"]（5577 行），对应 …（详见动态解析表） | 动态文案(已解析) | - | 普通 | 5600 |
| Menu | Menu label（6184-6190 行）为 Image(systemName:"plus") 圆形按钮，无文字；菜单项含「上传附件」(arrow.up.doc)、「从项目选择…（详见动态解析表） | 动态文案(已解析) | - | 普通 | 6136 |
| Menu | 6136 行 plus 菜单内的子 Menu，label 为 Label("定时发送", systemImage:"clock")；子项为「10 分钟后」「1 小时后」「3 小时后…（详见动态解析表） | 动态文案(已解析) | - | 普通 | 6170 |
| Menu | Menu label（6811-6815 行）为 Image(systemName:"ellipsis")，无文字；菜单项「预览文件」，file.linkURL 非 nil 时另有…（详见动态解析表） | 动态文案(已解析) | - | 普通 | 6793 |
| Button | 频道文件 | 文案(子视图) | - | 普通 | 5289 |
| Button | 任务列表 | 文案(子视图) | - | 普通 | 5292 |
| Button | 搜索消息 | 文案(子视图) | - | 普通 | 5295 |
| Button | 5287 行频道菜单内 Label：`topicThreadsCount > 0 ? "话题列表 (\(topicThreadsCount))" : "话题列表"`，图标 bubb…（详见动态解析表） | 动态文案(已解析) | - | 普通 | 5298 |
| Button | label 为 Text：`topicThreadsCount > 0 ? "话题 (\(topicThreadsCount))" : "话题"`，蓝色 caption 字 | 动态文案(已解析) | - | 普通 | 5558 |
| Button | 消息行头像按钮，label 为 Circle + Text(String(msg.senderName.prefix(1)))，即发送者名首字；圆底色 msg.isAgent ? …（详见动态解析表） | 动态文案(已解析) | - | 普通 | 5803 |
| Button | Label：`msg.pinned ? "取消置顶" : "置顶"`，图标 pin；与「发起话题」「转发」等同属消息动作菜单（容器未在读取范围内） | 动态文案(已解析) | - | 普通 | 5945 |
| Button | Label(emoji, systemImage:"face.smiling")，emoji ∈ ChannelExtras.reactionChoices.prefix(2)；r…（详见动态解析表） | 动态文案(已解析) | - | 普通 | 5954 |
| Button | 跳到日期 | 文案(子视图) | - | 普通 | 5301 |
| Button | 新成员看历史：\(historyVisibleNow ?  | 文案(子视图) | - | 普通 | 5305 |
| Button | 未读 \(messageCenterCounts.unread) · @我未读 \(messageCenterCounts.mentions | 文案(子视图) | - | 普通 | 5310 |
| Button | 频道设置 | 文案(子视图) | 频道菜单 | 普通 | 5318 |
| Button | 返回全部 | 文案 | - | 普通 | 5397 |
| Button | 清除 | 文案 | - | 硬危险(标注) | 5551 |
| Button | 搜索 | 文案 | - | 普通 | 5554 |
| Button | 全部成员 | 文案 | - | 普通 | 5583 |
| Button | 成员：\(searchSender ??  | 文案(子视图) | - | 硬危险(标注) | 5585 |
| Button | 时间：\(Self.rangeLabels[searchRangeIndex]) | 文案(子视图) | - | 普通 | 5592 |
| Button | 分类：\(Self.kindNames[Self.kindValues.firstIndex { $0 == searchKind } ?? | 文案(子视图) | - | 普通 | 5602 |
| Button | 加载更早 | 文案 | - | 普通 | 5620 |
| Button | 回到最新 | 文案 | - | 普通 | 5624 |
| Button | 回复 | 文案(子视图) | - | 普通 | 5934 |
| Button | 发起话题 | 文案(子视图) | - | 普通 | 5939 |
| Button | 转发 | 文案(子视图) | - | 状态变更(标注) | 5964 |
| Button | 已读情况 | 文案(子视图) | - | 普通 | 5969 |
| Button | 撤回 | 文案(子视图) | - | 普通 | 5977 |
| Button | 删除 | 文案(子视图) | - | 硬危险(标注) | 5986 |
| Button | 复制文本 | 文案(子视图) | - | 状态变更(标注) | 5995 |
| Button | 关联任务 | 文案(子视图) | - | 普通 | 6000,6163 |
| Picker | 发送方式 | 文案 | - | 硬危险(标注) | 6054 |
| Button | \(typing) 正在输入… | 文案(子视图) | - | 普通 | 6069 |
| Button | 附件引用将随下一条发出：\(ref) | 文案(子视图) | - | 普通 | 6101 |
| Button | [图标 xmark.circle.fill] | 图标无文案 | - | 普通 | 6123 |
| Button | 上传附件 | 文案(子视图) | - | 状态变更(标注) | 6137 |
| Button | 从项目选择 | 文案(子视图) | - | 普通 | 6151 |
| Button | 从网盘选择 | 文案(子视图) | - | 普通 | 6157 |
| Button | 10 分钟后 | 文案 | - | 普通 | 6171 |
| Button | 1 小时后 | 文案 | - | 普通 | 6172 |
| Button | 3 小时后 | 文案 | - | 普通 | 6173 |
| Button | 已超出 4000 字上限（当前 \(composerText.count) 字） | 文案(子视图) | - | 普通 | 6178 |
| Button | @\(name) | 文案(子视图) | - | 普通 | 6243 |
| Button | 预览文件 | 文案 | - | 普通 | 6794 |
| Button | 下载至本地 | 文案 | - | 状态变更(标注) | 6796 |
| Link | 分享链接 | 文案(子视图) | - | 状态变更(标注) | 6797 |
| Button | 复制引用 | 文案 | - | 状态变更(标注) | 6801 |
| Button | 从频道移除 | 文案(子视图) | - | 硬危险(标注) | 6806 |
| Button | 新建关联 | 文案(子视图) | - | 状态变更(标注) | 6882 |
| Button | 查看详情 | 文案 | - | 普通 | 6972,7019 |

### FlagshipRouteDestinations.swift · CreateDirectMessageSheet

| 控件 | 文案 | 标签类型 | 无障碍标签 | 危险等级 | 行号 |
|---|---|---|---|---|---|
| Picker | 选择成员 | 文案 | - | 普通 | 7198 |
| Button | 取消 | 文案 | - | 状态变更(标注) | 7229 |
| Button | 确定 | 文案 | - | 普通 | 7232 |

### FlagshipRouteDestinations.swift · AgentProfileSheet

| 控件 | 文案 | 标签类型 | 无障碍标签 | 危险等级 | 行号 |
|---|---|---|---|---|---|
| Button | 完成 | 文案 | - | 普通 | 7327 |

### FlagshipRouteDestinations.swift · CreateChannelSheet

| 控件 | 文案 | 标签类型 | 无障碍标签 | 危险等级 | 行号 |
|---|---|---|---|---|---|
| Picker | 放在 | 文案 | - | 普通 | 7358 |
| Button | 取消 | 文案 | - | 状态变更(标注) | 7372 |
| Button | 创建 | 文案 | - | 状态变更(标注) | 7374 |

### FlagshipRouteDestinations.swift · ChannelManagementListSheet

| 控件 | 文案 | 标签类型 | 无障碍标签 | 危险等级 | 行号 |
|---|---|---|---|---|---|
| Button | # \(ch.name) | 文案(子视图) | - | 普通 | 7426 |
| Button | 完成 | 文案 | - | 普通 | 7431 |

### FlagshipRouteDestinations.swift · TopicThreadsSheet

| 控件 | 文案 | 标签类型 | 无障碍标签 | 危险等级 | 行号 |
|---|---|---|---|---|---|
| Button | \(thread.messages.count) 条消息 | 文案(子视图) | - | 普通 | 7458 |
| Button | 完成 | 文案 | - | 普通 | 7490 |

### FlagshipRouteDestinations.swift · ChannelSettingsSheet

| 控件 | 文案 | 标签类型 | 无障碍标签 | 危险等级 | 行号 |
|---|---|---|---|---|---|
| Button | 完成 | 文案 | - | 普通 | 7539 |
| Button | 保存名称 | 文案 | - | 状态变更(标注) | 7559 |
| Button | `(archivedState ?? ch.isArchived) ? "取消归档" : "归档频道"`（注意此处已归档文案是「取消归档」，与 archiveLabel 的「移出归…（详见动态解析表） | 动态文案(已解析) | - | 状态变更(标注) | 7560 |
| Button | 删除频道 | 文案 | - | 硬危险(标注) | 7561 |
| Button | Button(ChannelManagementRules.archiveLabel(isArchived: archivedState ?? d.isArchived, isDM…（详见动态解析表） | 动态文案(已解析) | - | 普通 | 7585 |
| Picker | 通知级别 | 文案 | - | 普通 | 7593 |
| Button | 删除 | 文案 | - | 硬危险(标注) | 7634 |
| Button | 创建入帖 Webhook | 文案 | - | 状态变更(标注) | 7640 |

### FlagshipRouteDestinations.swift · AddCandidate

| 控件 | 文案 | 标签类型 | 无障碍标签 | 危险等级 | 行号 |
|---|---|---|---|---|---|
| Menu | 添加成员 | 文案 | - | 状态变更(标注) | 7739 |
| Button | Button(candidate.name)，candidate ∈ addCandidates；addCandidates（7715-7729 行）= 其他频道 particip…（详见动态解析表） | 动态文案(已解析) | - | 普通 | 7741 |
| Menu | 改角色 | 文案 | - | 普通 | 7760 |
| Button | 设为创建者 | 文案 | - | 状态变更(标注) | 7761 |
| Button | 设为协调员 | 文案 | - | 状态变更(标注) | 7762 |
| Button | 设为成员 | 文案 | - | 状态变更(标注) | 7763 |
| Button | 移除 | 文案 | - | 硬危险(标注) | 7769,7792 |
| Button | 删除频道 | 文案 | - | 硬危险(标注) | 7784 |
| Button | 取消 | 文案 | - | 状态变更(标注) | 7785,7798 |
| Button | 好的 | 文案 | - | 普通 | 7803 |

### FlagshipRouteDestinations.swift · ProjectFilePickerSheet

| 控件 | 文案 | 标签类型 | 无障碍标签 | 危险等级 | 行号 |
|---|---|---|---|---|---|
| Button | \(file.fileSize) · \(file.associatedProjectName ??  | 文案(子视图) | - | 普通 | 7885 |
| Button | 取消 | 文案 | - | 状态变更(标注) | 7903 |

### FlagshipRouteDestinations.swift · CloudDrivePickerSheet

| 控件 | 文案 | 标签类型 | 无障碍标签 | 危险等级 | 行号 |
|---|---|---|---|---|---|
| Button | \(file.fileSize) · 来源: \(file.uploaderName) | 文案(子视图) | - | 普通 | 7919 |
| Button | 取消 | 文案 | - | 状态变更(标注) | 7937 |

### FlagshipRouteDestinations.swift · LinkTaskPickerSheet

| 控件 | 文案 | 标签类型 | 无障碍标签 | 危险等级 | 行号 |
|---|---|---|---|---|---|
| Button | 状态: \(task.state) · 优先级: P\(task.priority) | 文案(子视图) | - | 普通 | 7961 |
| Button | 取消 | 文案 | - | 状态变更(标注) | 7978 |

### FlagshipRouteDestinations.swift · ControlHomeView

| 控件 | 文案 | 标签类型 | 无障碍标签 | 危险等级 | 行号 |
|---|---|---|---|---|---|
| Button | 刷新 | 文案(子视图) | - | 状态变更(标注) | 8125 |
| Button | 打开导航抽屉 | 文案(子视图) | 打开导航抽屉 | 状态变更(标注) | 8148 |
| Button | label 为 HStack：Image(systemName:icon) + Text(title) + Text(badge) + Text(subtitle) + chevr…（详见动态解析表） | 动态文案(已解析) | - | 普通 | 8395 |

### FlagshipRouteDestinations.swift · AccountSettingsView

| 控件 | 文案 | 标签类型 | 无障碍标签 | 危险等级 | 行号 |
|---|---|---|---|---|---|
| Button | \(level) \(Self.freedomLevelNames[level - 1]) | 文案(子视图) | - | 普通 | 8517 |
| NavigationLink | 个人资料 | 文案(子视图) | - | 普通 | 8576 |
| NavigationLink | 席位池（小号池） | 文案(子视图) | - | 普通 | 8584 |
| NavigationLink | 仓库授权 | 文案(子视图) | - | 状态变更(标注) | 8591 |
| NavigationLink | 隐私与安全 | 文案(子视图) | - | 普通 | 8597 |
| NavigationLink | 模型配置 | 文案(子视图) | - | 普通 | 8612 |
| NavigationLink | 平台连接与令牌签发 | 文案(子视图) | - | 状态变更(标注) | 8618 |
| NavigationLink | 工作区 | 文案(子视图) | - | 普通 | 8636 |
| Button | 切换深色模式 | 文案(子视图) | - | 普通 | 8644 |
| NavigationLink | 自主度 | 文案(子视图) | - | 普通 | 8660 |
| NavigationLink | 大脑 | 文案(子视图) | - | 普通 | 8667 |
| NavigationLink | 开发者选项 | 文案(子视图) | - | 普通 | 8676 |
| NavigationLink | 关于 | 文案(子视图) | - | 普通 | 8688 |
| Button | 完成 | 文案 | - | 普通 | 8701 |
| Button | Label Text(title) 设置行，chevron.right 为行尾指示 | 文案(子视图/数据) | - | 普通 | 8711 |

### FlagshipRouteDestinations.swift · DeveloperDiagnosticsScreen

| 控件 | 文案 | 标签类型 | 无障碍标签 | 危险等级 | 行号 |
|---|---|---|---|---|---|
| Button | 打开 Claude 18 屏基线对照 (baseline) | 文案 | - | 状态变更(标注) | 8813 |
| Button | \(route.id) · \(route.parent.rawValue)/\(route.group) · \(route.p0 ?  | 文案(子视图) | - | 普通 | 8823 |

### FlagshipRouteDestinations.swift · OnboardingLocalFirstScreen

| 控件 | 文案 | 标签类型 | 无障碍标签 | 危险等级 | 行号 |
|---|---|---|---|---|---|
| Button | 直接开始 | 文案 | - | 普通 | 8872 |
| Button | 连接设备 | 文案 | - | 状态变更(标注) | 8874 |
| Button | 导入项目 | 文案 | - | 状态变更(标注) | 8875 |
| Button | 配置推理模型 | 文案 | - | 普通 | 8876 |

### FlagshipRouteDestinations.swift · ConsoleSystemSubScreen

| 控件 | 文案 | 标签类型 | 无障碍标签 | 危险等级 | 行号 |
|---|---|---|---|---|---|
| Button | 前往任务中心 | 文案 | - | 普通 | 9020 |

### FlagshipRouteDestinations.swift · ConsoleAutomationSubScreen

| 控件 | 文案 | 标签类型 | 无障碍标签 | 危险等级 | 行号 |
|---|---|---|---|---|---|
| Button | 模拟收到 Git Push 唤醒事件并触发 Agent 派工 | 文案 | - | 普通 | 9071 |

### FlagshipRouteDestinations.swift · SettingsIntelligenceAndExtensionsScreen

| 控件 | 文案 | 标签类型 | 无障碍标签 | 危险等级 | 行号 |
|---|---|---|---|---|---|
| Button | 权限边界: \(plugin.permissions.joined(separator:  | 文案(子视图) | - | 普通 | 9193 |
| Button | 保存记忆 | 文案 | - | 状态变更(标注) | 9214 |
| Button | 执行实时检索 | 文案 | - | 状态变更(标注) | 9244 |

### FlagshipRouteDestinations.swift · PrototypeRouteSections

| 控件 | 文案 | 标签类型 | 无障碍标签 | 危险等级 | 行号 |
|---|---|---|---|---|---|
| Button | 关闭 | 文案 | - | 普通 | 9908 |
| Button | label 为 Text(opt)，opt ∈ sel.1，sel ∈ spec.selectors，spec=PrototypeCatalog.specs[routeId]（99…（详见动态解析表） | 动态文案(已解析) | - | 普通 | 9920 |
| Button | 执行阶段与步骤流 | 文案(子视图) | - | 状态变更(标注) | 9942 |
| Button | 功能入口与关联项 | 文案(子视图) | - | 普通 | 9968 |
| Button | 执行 | 文案(子视图) | - | 状态变更(标注) | 9981 |
| Button | 操作与快捷跳转 | 文案(子视图) | - | 普通 | 9992 |

### LocalData.swift · LocalChatHomeView

| 控件 | 文案 | 标签类型 | 无障碍标签 | 危险等级 | 行号 |
|---|---|---|---|---|---|
| Button | 打开导航 | 文案(子视图) | 打开导航 | 状态变更(标注) | 1385 |
| Button | 搜索会话 | 文案(子视图) | 搜索会话 | 普通 | 1398 |
| Button | 删除当前会话 | 文案(子视图) | 删除当前会话 | 硬危险(标注) | 1411 |
| Button | 新对话 | 文案(子视图) | 新对话 | 普通 | 1428 |
| Button | 清空搜索 | 文案(子视图) | 清空搜索 | 普通 | 1590 |
| Button | 新建对话 | 文案 | - | 状态变更(标注) | 1602 |
| Button | 模型：\(conv.brainId ??  | 文案(子视图) | - | 普通 | 1616 |
| Button | 删除会话 | 文案(子视图) | 删除会话 | 硬危险(标注) | 1629 |
| Button | 删除 | 文案(子视图) | - | 硬危险(标注) | 1640 |
| Button | 清空记录 | 文案(子视图) | - | 普通 | 1647 |
| Button | 删除会话 | 文案(子视图) | - | 硬危险(标注) | 1652 |
| Button | 分叉会话 | 文案(子视图) | - | 普通 | 1657 |
| Button | 完成 | 文案 | - | 普通 | 1672 |
| Button | label 为 `Image(systemName: icon)` + `Text(title)`，`title`/`icon` 均为 suggestion 函数入参，具体文案由调…（详见动态解析表） | 动态文案(已解析) | - | 普通 | 1731 |

### LocalData.swift · ProjectSourceChip

| 控件 | 文案 | 标签类型 | 无障碍标签 | 危险等级 | 行号 |
|---|---|---|---|---|---|
| Button | Text(display.text)+chevron.down，identifier chat.projectSource | 文案(子视图/数据) | - | 普通 | 2211 |

### LocalData.swift · ProjectPickerSheet

| 控件 | 文案 | 标签类型 | 无障碍标签 | 危险等级 | 行号 |
|---|---|---|---|---|---|
| Button | App 沙盒（无项目） | 文案(子视图) | - | 普通 | 2272 |
| Button | Text(project.project.name) 项目行，checkmark 为当前指示 | 文案(子视图/数据) | - | 普通 | 2292 |
| NavigationLink | 新建项目 | 文案(子视图) | - | 状态变更(标注) | 2318 |
| Button | 关闭 | 文案 | - | 普通 | 2331 |

### LocalData.swift · ProjectSourceStepView

| 控件 | 文案 | 标签类型 | 无障碍标签 | 危险等级 | 行号 |
|---|---|---|---|---|---|
| Button | label 为子视图 `sourceRow("本机文件夹", detail: "本机工作区里的文件夹；挂载、网盘同步下来的也是文件夹。")`，字面文案经 sourceRow 渲染；…（详见动态解析表） | 动态文案(已解析) | - | 普通 | 2354 |
| Button | 打开文件夹 | 文案(子视图) | - | 状态变更(标注) | 2361 |
| NavigationLink | 打开文件夹 | 文案(子视图) | - | 状态变更(标注) | 2368 |

### LocalData.swift · GitProjectFormView

| 控件 | 文案 | 标签类型 | 无障碍标签 | 危险等级 | 行号 |
|---|---|---|---|---|---|
| Button | 创建 | 文案 | - | 状态变更(标注) | 2418 |

### LocalData.swift · ModelAndAgentSheet

| 控件 | 文案 | 标签类型 | 无障碍标签 | 危险等级 | 行号 |
|---|---|---|---|---|---|
| Button | 本机大脑（不使用 Agent） | 文案(子视图) | - | 普通 | 2613 |
| Button | 暂无明确建议，请手动选择 Agent。 | 文案(子视图) | - | 普通 | 2635 |
| Button | Text(AgentPickerLabels.title(ag)) Agent 行，checkmark 为选中指示（行外） | 文案(子视图/数据) | - | 普通 | 2662 |
| Button | 可选 Agent（设备 / 平台 / 云端） | 文案(子视图) | - | 普通 | 2679 |
| Button | 管理 Agent | 文案 | - | 普通 | 2693 |

### LocalData.swift · ChatComposerBar

| 控件 | 文案 | 标签类型 | 无障碍标签 | 危险等级 | 行号 |
|---|---|---|---|---|---|
| Button | label `Text(model.conversationContinuity ==.same? "对话：同一": "对话：独立")`，点击 `model.toggleConve…（详见动态解析表） | 动态文案(已解析) | - | 普通 | 2756 |
| Menu | Menu label `Text("模型：\(shown) ⌄")`，其中 `shown = choice.models.first(where: { $0.modelId == …（详见动态解析表） | 动态文案(已解析) | - | 普通 | 2766 |
| Menu | Menu 本体无文字，label 为图标 `Image(systemName: "plus")`（32×32）；菜单内容分区「添加到对话」（相机/照片/文件/网页搜索 Toggle…（详见动态解析表） | 动态文案(已解析) | - | 普通 | 2840 |
| Button | 默认模型 | 文案 | - | 普通 | 2767 |
| Button | \(option.name)（当前） | 文案(子视图) | - | 普通 | 2769 |
| Button | [图标 xmark.circle.fill] | 图标无文案 | - | 普通 | 2828 |
| Button | 相机 | 文案(子视图) | - | 普通 | 2845 |
| Button | 照片 | 文案(子视图) | - | 普通 | 2846 |
| Button | 文件 | 文案(子视图) | - | 普通 | 2847 |
| Toggle | 网页搜索 | 文案(子视图) | - | 普通 | 2848 |
| Button | 项目 | 文案(子视图) | - | 普通 | 2854 |
| Button | 选 Agent | 文案(子视图) | - | 普通 | 2855 |
| Button | 选设备 | 文案(子视图) | - | 普通 | 2856 |
| Button | 工具与连接 | 文案(子视图) | - | 状态变更(标注) | 2859 |
| Button | 插件 | 文案(子视图) | - | 普通 | 2860 |
| Button | Text(partnerLabel)+chevron.down，identifier home.agentSelectorButton | 文案(子视图/数据) | - | 普通 | 2869 |
| Button | 语音输入（使用键盘听写） | 文案(子视图) | 语音输入（使用键盘听写） | 普通 | 2878 |

### MessageCenterView.swift · MessageCenterView

| 控件 | 文案 | 标签类型 | 无障碍标签 | 危险等级 | 行号 |
|---|---|---|---|---|---|
| Button | `Button(channel.name)`；`channel` 来自 `ForEach(landingChannels, id: \.id)`，文案即频道名 `channel.n…（详见动态解析表） | 动态文案(已解析) | - | 普通 | 75 |
| Button | 取消 | 文案 | - | 状态变更(标注) | 77 |
| Button | 刷新 | 文案(子视图) | - | 状态变更(标注) | 90 |
| Button | 执行人 \(task.assigneeName.isEmpty ?  | 文案(子视图) | - | 状态变更(标注) | 165 |
| Button | \(entry.channelName) · \(Self.timeText(entry.createdAtSeconds)) · 点按回到 | 文案(子视图) | - | 普通 | 226 |

### ModelSettingsView.swift · ModelSettingsView

| 控件 | 文案 | 标签类型 | 无障碍标签 | 危险等级 | 行号 |
|---|---|---|---|---|---|
| Button | 常用模型服务商 | 文案(子视图) | - | 普通 | 64 |
| Button | 免费 token 模型服务商 | 文案(子视图) | - | 状态变更(标注) | 74 |
| Button | 自动发现设备上的模型 | 文案(子视图) | - | 普通 | 87 |
| Button | 添加通用模型 API（OpenAI 兼容） | 文案(子视图) | - | 状态变更(标注) | 97 |
| Toggle | 启用智能路由 | 文案 | - | 状态变更(标注) | 110 |
| Toggle | 允许付费模型作为备选 | 文案 | - | 状态变更(标注) | 123 |
| Button | 路由降级链配置 | 文案(子视图) | - | 普通 | 132 |
| Button | ＋ 重新添加 \(seed.label) | 文案 | - | 状态变更(标注) | 177 |
| Button | 自定义 | 文案(子视图) | - | 普通 | 191 |

### ModelSettingsView.swift · ModelEditorView

| 控件 | 文案 | 标签类型 | 无障碍标签 | 危险等级 | 行号 |
|---|---|---|---|---|---|
| Button | 仅测试这一条已保存的连接。修改地址、模型或 Key 后，请保存并重新打开编辑页。 | 文案(子视图) | - | 状态变更(标注) | 310 |
| Button | 删除模型 | 文案 | - | 硬危险(标注) | 324 |
| Button | 取消 | 文案 | - | 状态变更(标注) | 333,344 |
| Button | 保存 | 文案 | - | 状态变更(标注) | 336 |
| Button | 删除 | 文案 | - | 硬危险(标注) | 340 |

### ModelSettingsView.swift · ModelCommonProviderPickerSheet

| 控件 | 文案 | 标签类型 | 无障碍标签 | 危险等级 | 行号 |
|---|---|---|---|---|---|
| Button | label 为 VStack：`Text(preset.displayName)` + `Text(preset.baseUrl)` +（note 非空时）`Text(preset…（详见动态解析表） | 动态文案(已解析) | - | 普通 | 422 |
| Button | 取消 | 文案 | - | 状态变更(标注) | 451 |

### ModelSettingsView.swift · Step

| 控件 | 文案 | 标签类型 | 无障碍标签 | 危险等级 | 行号 |
|---|---|---|---|---|---|
| Button | `Button(step == .selectProvider ? "取消" : "上一步")`，点击 `handleBack()` | 动态文案(已解析) | - | 状态变更(标注) | 492 |
| Button | 自定义 | 文案(子视图) | - | 普通 | 513 |
| Button | ＋ 添加自定义服务商（名单上没有的） | 文案 | - | 状态变更(标注) | 540 |
| Button | 下一步 | 文案 | - | 普通 | 563 |
| Button | `Button(isFetchingLiveModels ? "正在拉取模型列表…" : "获取可用模型")`，点击 `fetchModels()` | 动态文案(已解析) | - | 普通 | 581 |
| Button | 勾选要添加的模型 | 文案(子视图) | - | 状态变更(标注) | 593 |
| Button | 添加所选 (\(checkedModelIndices.count)) | 文案 | - | 状态变更(标注) | 610 |

### ModelSettingsView.swift · ModelGenericAddSheet

| 控件 | 文案 | 标签类型 | 无障碍标签 | 危险等级 | 行号 |
|---|---|---|---|---|---|
| Button | 测试连接会拉取该服务的模型列表，只证明服务可达并返回了模型。 | 文案(子视图) | - | 状态变更(标注) | 716 |
| Button | 取消 | 文案 | - | 状态变更(标注) | 733 |
| Button | 保存模型 | 文案 | - | 状态变更(标注) | 736 |

### ModelSettingsView.swift · ModelCustomProviderFormSheet

| 控件 | 文案 | 标签类型 | 无障碍标签 | 危险等级 | 行号 |
|---|---|---|---|---|---|
| Picker | 模型名单怎么来 | 文案 | - | 普通 | 809 |
| Button | 取消 | 文案 | - | 状态变更(标注) | 833 |
| Button | 保存并继续 | 文案 | - | 状态变更(标注) | 836 |

### ModelSettingsView.swift · Candidate

| 控件 | 文案 | 标签类型 | 无障碍标签 | 危险等级 | 行号 |
|---|---|---|---|---|---|
| Button | label 为 HStack：左侧 `Text(source.label)` + `Text(source.host)`，右侧图标 `Image(systemName: check…（详见动态解析表） | 动态文案(已解析) | - | 普通 | 907 |
| Button | 探测来源（勾选后才扫描） | 文案(子视图) | - | 普通 | 925 |
| Button | \(cand.label)：\(cand.modelName) | 文案(子视图) | - | 普通 | 944 |
| Button | 添加所选端点 (\(selectedIndices.count)) | 文案 | - | 状态变更(标注) | 965 |
| Button | 完成 | 文案 | - | 普通 | 976 |

### ModelSettingsView.swift · ModelRoutingPoolPickerSheet

| 控件 | 文案 | 标签类型 | 无障碍标签 | 危险等级 | 行号 |
|---|---|---|---|---|---|
| Button | 可选模型列表（点击加入/移出降级池） | 文案(子视图) | - | 普通 | 1070 |
| Button | 完成 | 文案 | - | 普通 | 1090 |

### SettingsSectionsViews.swift · RepoAuthorizationSection

| 控件 | 文案 | 标签类型 | 无障碍标签 | 危险等级 | 行号 |
|---|---|---|---|---|---|
| Button | 保存授权 | 文案 | - | 状态变更(标注) | 68 |
| Button | 清除授权 | 文案 | - | 硬危险(标注) | 73 |

### SettingsSectionsViews.swift · ConnectionManagementView

| 控件 | 文案 | 标签类型 | 无障碍标签 | 危险等级 | 行号 |
|---|---|---|---|---|---|
| Button | 发现附近的平台 | 文案 | - | 普通 | 183 |
| Button | 同一 Wi-Fi 下没有发现平台：请确认平台已启动、手机与平台在同一网络，或用下方「更多方式」/高级设置连接。 | 文案(子视图) | - | 状态变更(标注) | 193 |
| Button | 输入配对码 | 文案 | - | 状态变更(标注) | 206 |
| Button | 在本机使用 | 文案 | - | 普通 | 211 |
| Button | 重新检查连接 | 文案 | - | 状态变更(标注) | 214 |
| NavigationLink | 仓库授权 | 文案(子视图) | - | 状态变更(标注) | 224 |
| Button | 扫码连接 | 文案 | - | 状态变更(标注) | 229 |
| Button | 粘贴配对链接 | 文案 | - | 状态变更(标注) | 230 |
| NavigationLink | 手动地址、凭证与令牌签发 | 文案(子视图) | - | 状态变更(标注) | 233 |
| NavigationLink | MCP 工具 | 文案(子视图) | - | 普通 | 237 |

### SettingsView.swift · ChannelPickerContentView

| 控件 | 文案 | 标签类型 | 无障碍标签 | 危险等级 | 行号 |
|---|---|---|---|---|---|
| Button | Text(channel.displayName) 频道行，checkmark 为选中指示 | 文案(子视图/数据) | - | 普通 | 59 |

### SettingsView.swift · IssuedPlatformToken

| 控件 | 文案 | 标签类型 | 无障碍标签 | 危险等级 | 行号 |
|---|---|---|---|---|---|
| Button | 保存凭证 | 文案 | - | 状态变更(标注) | 167,306 |
| Button | 清除凭证 | 文案 | - | 硬危险(标注) | 173 |
| Button | `Button(lanRunning ? "关闭内网服务" : "开启内网服务")`，点击 `toggleLanService()`；`.accessibilityIdentifi…（详见动态解析表） | 动态文案(已解析) | - | 普通 | 197 |
| Button | 签发成员令牌 | 文案 | - | 状态变更(标注) | 203 |
| Button | 机主令牌（在其他设备上以机主身份连入） | 文案 | - | 状态变更(标注) | 207 |
| Button | 撤销 | 文案 | - | 硬危险(标注) | 222,374 |
| Button | 生成 Token | 文案 | - | 状态变更(标注) | 250 |
| Button | 重新检查连接 | 文案 | - | 状态变更(标注) | 264 |
| Button | 添加连接 | 文案 | - | 状态变更(标注) | 275 |
| Button | 权限管理 | 文案 | - | 普通 | 279 |
| Button | Webhook 唤醒 | 文案 | - | 普通 | 283 |
| Button | 保存 | 文案 | - | 状态变更(标注) | 301 |
| Button | 收起键盘 | 文案 | - | 普通 | 311 |
| Button | 复制令牌 | 文案 | - | 状态变更(标注) | 331,358 |
| Button | 关闭 | 文案 | - | 普通 | 338 |
| Button | 好 | 文案 | - | 普通 | 350 |
| Button | 完成 | 文案 | - | 普通 | 364 |
| Button | 取消 | 文案 | - | 状态变更(标注) | 381 |
| Button | 刷新频道列表 | 文案 | - | 状态变更(标注) | 420 |

### SupervisorDashboardView.swift · SupervisorDashboardView

| 控件 | 文案 | 标签类型 | 无障碍标签 | 危险等级 | 行号 |
|---|---|---|---|---|---|
| Button | 前往任务中心待审批区 | 文案(子视图) | - | 普通 | 760 |
| NavigationLink | NavigationLink，label 为子视图 `SupervisorPendingDecisionRow(task: task)`；`task` 来自 `ForEach(vi…（详见动态解析表） | 动态文案(已解析) | - | 普通 | 775 |
| NavigationLink | 打开席位详情：\(seat.name) | 文案(子视图) | 打开席位详情：\(seat.name) | 状态变更(标注) | 804 |
| Button | 刷新 | 文案(子视图) | 刷新监督数据 | 状态变更(标注) | 826 |
| Button | label 为 `Text(option.label)`（胶囊样式）；`option` 来自 `ForEach(SupervisorFilter.chipCases, id: \.…（详见动态解析表） | 动态文案(已解析) | - | 普通 | 853 |

### SupervisorDashboardView.swift · SupervisorSummaryView

| 控件 | 文案 | 标签类型 | 无障碍标签 | 危险等级 | 行号 |
|---|---|---|---|---|---|
| Button | \(item.count(in: summary)) | 文案(子视图) | - | 普通 | 953 |

### SupervisorDashboardView.swift · NudgeState

| 控件 | 文案 | 标签类型 | 无障碍标签 | 危险等级 | 行号 |
|---|---|---|---|---|---|
| Button | label 为 `Label(isRenaming ? "迁移中…" : "修改席位 ID", systemImage: "arrow.left.arrow.right")`；位于…（详见动态解析表） | 动态文案(已解析) | - | 普通 | 1090 |
| Button | label 为 `Text(executingAction == .requeue ? "重排中…" : "重排入队")`，点击预填 `actionReason = "监督页重排入…（详见动态解析表） | 动态文案(已解析) | - | 普通 | 1234 |
| Button | label 为 `Text(executingAction == .reassign ? "转派中…" : "转派席位")`，点击预填 `actionReason = "监督页转派…（详见动态解析表） | 动态文案(已解析) | - | 普通 | 1246 |
| Button | 查看任务 | 文案(子视图) | - | 普通 | 1197 |
| Button | 催办已发出（频道 @ 帖）。 | 文案(子视图) | - | 普通 | 1205 |
| Button | `Button(role: .destructive)`，label 为 `Text(executingAction == .cancel ? "取消中…" : "取消任务")`（…（详见动态解析表） | 动态文案(已解析) | - | 普通 | 1261 |
| Button | 取消 | 文案 | - | 状态变更(标注) | 1309 |
| Button | 继续 | 文案 | - | 普通 | 1315 |
| Button | 确认迁移 | 文案 | - | 状态变更(标注) | 1328 |
| Button | 返回 | 文案 | - | 普通 | 1332,1397 |
| Picker | 目标席位 | 文案 | - | 普通 | 1379 |
| Button | `Button(action == .cancel ? "确认取消" : "确认", role: action.isDangerous ? .destructive : nil)`…（详见动态解析表） | 动态文案(已解析) | - | 状态变更(标注) | 1400 |

### SupervisorDashboardView.swift · SupervisorDecisionSectionView

| 控件 | 文案 | 标签类型 | 无障碍标签 | 危险等级 | 行号 |
|---|---|---|---|---|---|
| Button | label 为 `Text(submitting ? "提交中…" : SupervisorDecisionAction.done.label)`（绿色 borderedPromi…（详见动态解析表） | 动态文案(已解析) | - | 普通 | 1751 |
| Button | `Button(role: .destructive)`，label 为 `Text(submitting ? "提交中…" : SupervisorDecisionAction.…（详见动态解析表） | 动态文案(已解析) | - | 普通 | 1761 |

### SupervisorDashboardView.swift · SessionLiveSectionView

| 控件 | 文案 | 标签类型 | 无障碍标签 | 危险等级 | 行号 |
|---|---|---|---|---|---|
| Button | `Button(sending ? "发送中…" : "发送")`（borderedProminent），点击 `sendInstruction()`；同行左侧 TextField…（详见动态解析表） | 动态文案(已解析) | - | 硬危险(标注) | 1925 |

### SupervisorDashboardView.swift · SupervisorTaskDiffView

| 控件 | 文案 | 标签类型 | 无障碍标签 | 危险等级 | 行号 |
|---|---|---|---|---|---|
| Button | 整单批准 | 文案 | - | 状态变更(标注) | 2321 |
| Button | 打回返工 | 文案 | - | 状态变更(标注) | 2321 |

### SupervisorDashboardView.swift · SupervisionLiveFeedSectionView

| 控件 | 文案 | 标签类型 | 无障碍标签 | 危险等级 | 行号 |
|---|---|---|---|---|---|
| Button | `Button(expanded ? "收起" : "展开")`，点击 `expanded.toggle()`；同行标题「实时流水」+ `\(events.count) 条` | 动态文案(已解析) | - | 普通 | 2346 |

### SupervisorSeatCardView.swift · SupervisorSeatCardView

| 控件 | 文案 | 标签类型 | 无障碍标签 | 危险等级 | 行号 |
|---|---|---|---|---|---|
| Button | 打开任务详情：\(task.title.isEmpty ?  | 文案(子视图) | 打开任务详情：\(task.title.isEmpty ?  | 状态变更(标注) | 160 |

### TaskDispatchViews.swift · ChannelDispatchTasksSection

| 控件 | 文案 | 标签类型 | 无障碍标签 | 危险等级 | 行号 |
|---|---|---|---|---|---|
| Button | 派单 | 文案(子视图) | - | 状态变更(标注) | 199 |
| Button | label 为子视图 `DispatchTaskCardView(task: task)`（`.buttonStyle(.plain)`）；`task` 来自 `ForEach(t…（详见动态解析表） | 动态文案(已解析) | - | 普通 | 223 |

### TaskDispatchViews.swift · CreateDispatchTaskView

| 控件 | 文案 | 标签类型 | 无障碍标签 | 危险等级 | 行号 |
|---|---|---|---|---|---|
| Picker | 执行 Agent | 文案 | - | 状态变更(标注) | 274 |
| Picker | 审查人（可选） | 文案 | - | 普通 | 280 |
| Button | 取消 | 文案 | - | 状态变更(标注) | 303 |
| Button | 派出 | 文案 | - | 普通 | 306 |

### TaskDispatchViews.swift · DispatchTaskDetailView

| 控件 | 文案 | 标签类型 | 无障碍标签 | 危险等级 | 行号 |
|---|---|---|---|---|---|
| Button | 完成 | 文案 | - | 普通 | 369 |
| Button | 删除 | 文案 | - | 硬危险(标注) | 376 |
| Button | 取消 | 文案 | - | 状态变更(标注) | 377 |
| Button | 验收通过 | 文案 | - | 普通 | 411 |
| Button | 取消任务 | 文案 | - | 状态变更(标注) | 412 |
| Button | 撤回任务 | 文案 | - | 普通 | 415 |
| Picker | 执行 Agent | 文案 | - | 状态变更(标注) | 424 |
| Picker | 审查人 | 文案 | - | 普通 | 429 |
| Button | 保存修改 | 文案 | - | 状态变更(标注) | 435 |
| Button | 重开任务 | 文案 | - | 普通 | 442 |
| Button | 删除任务 | 文案 | - | 硬危险(标注) | 445 |

### TasksView.swift · TaskListContentView

| 控件 | 文案 | 标签类型 | 无障碍标签 | 危险等级 | 行号 |
|---|---|---|---|---|---|
| Button | 重试 | 文案 | - | 状态变更(标注) | 32 |
| NavigationLink | 一次只领一个任务；领取后租约 2 小时，汇报进度或心跳可续租。平台没有创建 / 指派任务的接口，本页只做已分配任务的领取与交付。 | 文案(子视图) | - | 状态变更(标注) | 43 |

### TasksView.swift · TasksView

| 控件 | 文案 | 标签类型 | 无障碍标签 | 危险等级 | 行号 |
|---|---|---|---|---|---|
| Picker | 任务来源 | 文案 | - | 普通 | 169 |
| Picker | 任务筛选 | 文案 | - | 普通 | 174 |
| Button | ＋ 新建任务 | 文案 | - | 状态变更(标注) | 192 |
| NavigationLink | 本地任务（\(filteredLocalTasks.count)/\(localTasks.count)） | 文案(子视图) | - | 普通 | 201 |
| Button | 刷新 | 文案 | - | 状态变更(标注) | 240 |

### TasksView.swift · TaskDetailView

| 控件 | 文案 | 标签类型 | 无障碍标签 | 危险等级 | 行号 |
|---|---|---|---|---|---|
| Button | 平台返回的 diff 已截断。\(diffResult.truncationReason.isEmpty ?  | 文案(子视图) | - | 普通 | 345 |
| Button | 领取任务 | 文案 | - | 普通 | 393 |
| Button | 汇报进度（续租 2 小时） | 文案 | - | 普通 | 396 |
| Button | 心跳（只续租，不记进度） | 文案 | - | 普通 | 400 |
| Button | 放手任务 | 文案 | - | 普通 | 405 |
| Button | 提交结果 | 文案 | - | 状态变更(标注) | 423 |
| Button | 好 | 文案 | - | 普通 | 463 |

### TasksView.swift · LocalTaskDetailView

| 控件 | 文案 | 标签类型 | 无障碍标签 | 危险等级 | 行号 |
|---|---|---|---|---|---|
| Button | iOS 尚未接入本地任务执行器，无法确认控制回执；以上操作不可用。 | 文案(子视图) | - | 状态变更(标注) | 542 |

### TasksView.swift · LocalTaskDetailScreen

| 控件 | 文案 | 标签类型 | 无障碍标签 | 危险等级 | 行号 |
|---|---|---|---|---|---|
| Button | 流转至 -> \(TaskStates.displayLabel(for: nextState)) | 文案 | - | 普通 | 596 |
| Button | 暂停 | 文案 | - | 普通 | 613 |
| Button | 继续 | 文案 | - | 普通 | 616 |
| Button | 停止 | 文案 | - | 状态变更(标注) | 619 |
| Button | 改目标 | 文案 | - | 普通 | 624 |
| Button | 查看执行流 | 文案 | - | 状态变更(标注) | 625 |
| Button | 交付物 | 文案 | - | 普通 | 626 |

### WebSeatViews.swift · WebSeatManagerContent

| 控件 | 文案 | 标签类型 | 无障碍标签 | 危险等级 | 行号 |
|---|---|---|---|---|---|
| Button | 打开 / 登录 | 文案 | - | 状态变更(标注) | 154 |
| Button | 重新检测 | 文案 | - | 普通 | 156 |
| NavigationLink | 服务的频道 | 文案 | - | 普通 | 163 |
| Button | 删除席位 | 文案 | - | 硬危险(标注) | 168 |
| Button | 重新签发令牌 | 文案 | - | 状态变更(标注) | 173 |
| Toggle | 启用 | 文案 | - | 状态变更(标注) | 185 |
| Button | 实测验证（一轮真实收发） | 文案 | - | 普通 | 204 |
| Button | 设为当值 | 文案 | - | 状态变更(标注) | 252 |
| Button | 取消当值（全部待命） | 文案 | - | 状态变更(标注) | 270 |
| Button | 设本机当值 | 文案 | - | 普通 | 285 |
| Button | 删除 | 文案 | - | 硬危险(标注) | 293,394,434,447 |
| Button | 重新拉取 | 文案 | - | 普通 | 307 |
| Button | 加入本机 | 文案 | - | 普通 | 330 |
| Button | ＋ \(preset.name) | 文案 | - | 普通 | 346 |
| Button | 删除条目 | 文案 | - | 硬危险(标注) | 374 |
| Button | ＋ 添加 \(custom.displayName) | 文案 | - | 状态变更(标注) | 378 |
| Button | ＋ 自定义站点（填网址添加） | 文案 | - | 状态变更(标注) | 399 |
| Button | 取消 | 文案 | - | 状态变更(标注) | 438,451 |

### WebSeatViews.swift · WebSeatChannelPicker

| 控件 | 文案 | 标签类型 | 无障碍标签 | 危险等级 | 行号 |
|---|---|---|---|---|---|
| Toggle | `Toggle(channel.name.isEmpty ? channel.id : channel.name, isOn: …)`；`channel` 来自 `ForEach(…（详见动态解析表） | 动态文案(已解析) | - | 普通 | 531 |

### WebSeatViews.swift · WebSeatBrowserView

| 控件 | 文案 | 标签类型 | 无障碍标签 | 危险等级 | 行号 |
|---|---|---|---|---|---|
| Button | 完成 | 文案 | - | 普通 | 575 |
| Button | 检测登录 | 文案 | - | 状态变更(标注) | 578 |

### WebSeatViews.swift · WebSeatAddedRows

| 控件 | 文案 | 标签类型 | 无障碍标签 | 危险等级 | 行号 |
|---|---|---|---|---|---|
| Toggle | 启用 | 文案 | - | 状态变更(标注) | 612 |
| Button | 管理 | 文案 | - | 普通 | 616 |
| Button | 删除 | 文案 | - | 硬危险(标注) | 617 |
| Button | 删除席位 | 文案 | - | 硬危险(标注) | 639 |
| Button | 取消 | 文案 | - | 状态变更(标注) | 643 |

### WebSeatViews.swift · WebSeatCustomSiteForm

| 控件 | 文案 | 标签类型 | 无障碍标签 | 危险等级 | 行号 |
|---|---|---|---|---|---|
| Picker | 职责 | 文案 | - | 普通 | 691 |
| Toggle | 本机当值 | 文案 | - | 普通 | 696 |
| Button | 取消 | 文案 | - | 状态变更(标注) | 714 |
| Button | 添加 | 文案 | - | 状态变更(标注) | 717 |

### WebSeatViews.swift · SeatPoolManagerView

| 控件 | 文案 | 标签类型 | 无障碍标签 | 危险等级 | 行号 |
|---|---|---|---|---|---|
| Toggle | 可承接开发任务（work） | 文案 | - | 普通 | 789 |
| Toggle | 可承接审查任务（review） | 文案 | - | 普通 | 790 |
| Button | 加入号池 | 文案 | - | 普通 | 791 |
| Button | 删除 | 文案 | - | 硬危险(标注) | 810 |
| Button | 取消 | 文案 | - | 状态变更(标注) | 813 |

### WebSeatViews.swift · SeatPoolMemberRow

| 控件 | 文案 | 标签类型 | 无障碍标签 | 危险等级 | 行号 |
|---|---|---|---|---|---|
| Toggle | 启用 | 文案 | - | 状态变更(标注) | 917 |
| Button | 删除 | 文案 | - | 硬危险(标注) | 922 |

### WebhookSeatManagementView.swift · CreatedHookInfo

| 控件 | 文案 | 标签类型 | 无障碍标签 | 危险等级 | 行号 |
|---|---|---|---|---|---|
| Picker | 频道 | 文案 | - | 普通 | 101 |
| Button | 复制地址 | 文案(子视图) | - | 状态变更(标注) | 137,173 |
| Button | 删除 | 文案(子视图) | - | 硬危险(标注) | 144 |
| Button | 复制 secret | 文案(子视图) | - | 状态变更(标注) | 178 |
| Button | 登记入站 Webhook | 文案(子视图) | - | 普通 | 187 |
| Button | 保存端口 | 文案 | - | 状态变更(标注) | 210 |
| Button | 本地频道的入帖地址用上面的局域网 IPv4 与端口；保存端口后监听立即以新端口重启，旧地址随即失效。iOS 仅前台可用，App 退后台服务即 | 文案(子视图) | - | 状态变更(标注) | 218 |
| Button | 登记出站 Webhook | 文案(子视图) | - | 普通 | 231 |
| Button | 完成 | 文案 | - | 普通 | 243 |
| Button | 取消 | 文案 | - | 状态变更(标注) | 280 |
| Button | `Button(isDeleting ? "删除中…" : "确认删除", role: .destructive)`，点击 `deleteHook(hook)`（`hook = d…（详见动态解析表） | 动态文案(已解析) | - | 硬危险(标注) | 282 |

### WebhookSeatManagementView.swift · WebhookRegisterFormView

| 控件 | 文案 | 标签类型 | 无障碍标签 | 危险等级 | 行号 |
|---|---|---|---|---|---|
| Button | 提交登记 | 文案 | - | 状态变更(标注) | 600 |
| Button | 取消 | 文案 | - | 状态变更(标注) | 618 |

### WebhookSeatManagementView.swift · SeatManagementView

| 控件 | 文案 | 标签类型 | 无障碍标签 | 危险等级 | 行号 |
|---|---|---|---|---|---|
| Button | 新建席位 | 文案(子视图) | - | 状态变更(标注) | 725 |
| Button | 改名 | 文案(子视图) | - | 普通 | 769 |
| Button | 删除 | 文案(子视图) | - | 硬危险(标注) | 776 |
| Button | 完成 | 文案 | - | 普通 | 794 |
| Button | 取消 | 文案 | - | 状态变更(标注) | 820 |
| Button | `Button(isDeletingSeat ? "删除中…" : "确认删除", role: .destructive)`，点击 `deleteSeat(seat)`（`seat…（详见动态解析表） | 动态文案(已解析) | - | 硬危险(标注) | 822 |

### WebhookSeatManagementView.swift · SeatCreateFormView

| 控件 | 文案 | 标签类型 | 无障碍标签 | 危险等级 | 行号 |
|---|---|---|---|---|---|
| Button | 新建席位并签发令牌 | 文案 | - | 状态变更(标注) | 915 |
| Button | 取消 | 文案 | - | 状态变更(标注) | 933 |
| Button | 复制令牌 | 文案 | - | 状态变更(标注) | 940 |
| Button | 我已保存 | 文案 | - | 状态变更(标注) | 947 |

### WebhookSeatManagementView.swift · SeatRenameFormView

| 控件 | 文案 | 标签类型 | 无障碍标签 | 危险等级 | 行号 |
|---|---|---|---|---|---|
| Button | 确认改名 | 文案 | - | 状态变更(标注) | 1011 |
| Button | 取消 | 文案 | - | 状态变更(标注) | 1029 |
| Button | 确认迁移 | 文案 | - | 状态变更(标注) | 1033 |
| Button | 返回 | 文案 | - | 普通 | 1036 |

### WhereverCodeAgentApp.swift · WhereverCodeAgentApp

| 控件 | 文案 | 标签类型 | 无障碍标签 | 危险等级 | 行号 |
|---|---|---|---|---|---|
| Button | 好 | 文案 | - | 普通 | 86 |

### FlagshipRouteDestinations.swift · ChannelDetailWorkspaceView（DatePicker 补录）

| 控件 | 文案 | 标签类型 | 无障碍标签 | 危险等级 | 行号 |
|---|---|---|---|---|---|
| DatePicker | 跳到哪一天 | 文案 | - | 普通 | 5023 |

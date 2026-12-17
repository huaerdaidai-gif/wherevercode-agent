# iOS UI 按钮遍历清单（ce48a91a）

基线 main `9b763d8a2873e92ddcaa6f340ab2fe6a3d83f8ce`（317），仓库 `huaerdaidai-gif/wherevercode-agent`。真机/模拟器验证：NOT_RUN（本席无 iOS 设备/模拟器，全部为源码静态判定，运行时可点性/无障碍树合并结果须真机复核）。

> 口径（协调者频道帖 55f567d8 纠正，覆盖单内表述）：自家 App 内全部按钮直点、免逐个授权；下表「危险等级」只作标注、不在本 App 内设逐个确认门；其他 App 仍按原确认门；密码框内容不采集。

## 编译副本认定（pbxproj）

- 认 `ios/WhereverCodeAgent.xcodeproj/project.pbxproj` 的 PBXBuildFile 列表：`FlagshipUI/FlagshipRouteDestinations.swift`（10100 行）、`FlagshipUI/FlagshipApp.swift`、`FlagshipUI/CRUDEntryViews.swift`、`Services/ChannelTransport.swift`、`Data/LocalData.swift`（含对话首页/输入栏 UI）、`Data/DmMiddlePresentation.swift` 及 `Views/` 下除 `PairingViews.swift` 外的视图文件均在编译列表内。
- 未编译（不计入清单）：`Views/PairingViews.swift`、`Services/HandNatTransport.swift`、`Services/HandRelayTransport.swift`、`Services/Pairing.swift`、`Services/PlatformDiscovery.swift`、`Models/PlatformConnectionSummary.swift`、`ios/Package.swift`。
- 本清单静态遍历上述 22 个编译 UI 文件（App 入口+FlagshipUI 3+Data 3+Views 15），按源码行计控件 668 处：Button 577、Picker 25、Toggle 24、NavigationLink 22、Menu 14、onTapGesture 3、Link/ShareLink 2、Stepper 1（另 DatePicker 6 处在 FlagshipRouteDestinations）。文案可静态读出 569 处，动态文案 79 处，纯图标无文案 20 处。
- 无障碍：`accessibilityLabel` 全 UI 文件仅 26 处（打开导航抽屉×4、新对话×2、删除会话×2，及关闭抽屉/搜索会话/删除当前会话/频道菜单/返回/语音输入（使用键盘听写）/设备截图/清空搜索/更多操作/刷新监督数据/局域网共享中/打开导航/收起-展开处理过程各 1，动态拼接打开席位详情/打开成果文件/打开任务详情 3 处，变量透传 2 处）；`accessibilityIdentifier` 104 处静态字符串+动态拼接（UI 测试定位用，不等于无障碍标签）。SwiftUI 文案按钮默认以文案为无障碍标签（NOT_RUN 复核）；纯图标按钮无 accessibilityLabel 时 VoiceOver/自动化只能读 SF Symbol 名或无名，见待修清单。
- 输入框：TextField 约 133 处、SecureField 9 处（BrainSettingsView:790,1438；ModelSettingsView:303,572,710；DevicesView:541；SettingsView:156；SettingsSectionsViews:64；WebhookSeatManagementView:580）。SecureField 内容不采集、不代输，须 Funk 本人输入。

## iOS 能力边界（与安卓对照）

- iOS 无屏幕腿：`ios/` 全树搜 ScreenLeg/screenleg/AccessibilityService/AXUIElement/UIAccessibility 均为 0 命中。iOS 沙盒不允许跨 App 观察无障碍树或注入点击，故安卓屏幕腿的「观察/直点/危险确认」判定规则在 iOS 不适用；Muse 在 iOS 上只能靠 App 内导航（路由/入口注册表）与 accessibilityIdentifier 做 UI 测试定位，不能跨 App 控制其他 App，其他 App 仍按原确认门且实际不可达（NOT_RUN）。
- 与安卓相同：71 屏路由注册表（FlagshipApp.swift:82 起，注释称与 Android 及 contracts/routes_wiring.json 对齐）、91 条功能入口 EntryRegistry（Data/EntryRegistry.swift:51 起，功能中心 FeatureCenterSheet 动态渲染，FlagshipApp.swift:798-907）、抽屉一级菜单严格四项对话/项目/频道/控制（FlagshipApp.swift:4-9；安卓抽屉另有会话/任务/Agent 与团队/设备/工具与连接/成果/帮助/设置等行）。
- 与安卓不同：SwiftUI Button 文案与点击同节点，不存在安卓「可点容器无 contentDescription、文案在子 TextView」的 P0 类问题；对应风险转为纯图标按钮缺 accessibilityLabel（20 处）与动态文案按钮（79 处，运行时文案含发送/删除时按硬危险标注）。长按：contextMenu 5 处（LocalData:1646、FlagshipApp:434、FlagshipRouteDestinations:4307,4461,5932），自动化无长按注入时不支持（NOT_RUN）。滑动：swipeActions 3 处（LocalData:1639、WebSeatViews:292,373），同理须手势注入支持。
- 系统级不可达：系统权限弹窗、外部浏览器 OAuth 登录页、App Store/系统设置不在本 App 无障碍树内；离屏/折叠/虚拟列表未渲染项须先滚动或展开（NOT_RUN）。

## 逐页要点

- **对话/抽屉**：FlagshipApp.swift:242-563 FlagshipDrawerView：关闭抽屉(xmark,有标签:304)、四项一级菜单(动态文案+图标,accessibilityIdentifier 重复写两次 drawer.menu./drawer.parent. 同一按钮:335-336，后者覆盖前者，待修)、清空搜索(xmark.circle.fill 无标签:368)、会话行(动态标题:400)、删除会话(trash,有标签:418)；底部新对话/功能中心/账号设置见附录。LocalData.swift LocalChatHomeView 顶栏：打开导航(line.3.horizontal:1385)、搜索会话(magnifyingglass:1398)、删除当前会话(trash:1411)、新对话(square.and.pencil:1428) 均有 accessibilityLabel；ChatComposerBar 输入栏 17 处控件含发送/停止/附件/模型选择（附录），发送属硬危险标注。DialogComponents SendButtonStyle 发送/停止为纯图标 arrow.up.circle.fill/stop.fill（:635-641）无 accessibilityLabel，待修。
- **项目**：FlagshipRouteDestinations ProjectsHomeView:673 起、ProjectCardView:1006、ProjectWorkspaceDetailView:1086 起（文件/编辑器/终端/Git/预览等子页同文件）；项目卡图标 shippingbox.fill 纯图标无标签(:1012)、筛选清空 xmark.circle.fill 无标签(:845)。新建/导入/删除项目等见附录，删除硬危险标注。
- **频道**：ChannelsHomeView:3701 起、ChannelDetailWorkspaceView:4810 起（单文件 75 处控件，全清单最密）、CreateDirectMessageSheet:7170、CreateChannelSheet:7334、ChannelSettingsSheet:7504、ChannelManagementListSheet:7417、TopicThreadsSheet:7439；频道菜单有标签，消息发送/删除频道/移除成员/归档等硬危险或状态变更标注；多处 xmark.circle.fill/plus/chevron.down 纯图标无标签（:5216,6069,6101,6123,6178）待修。
- **控制**：ControlHomeView:7986 起、SupervisorDashboardView（监督，含批准/拒绝/发送输入，发送硬危险标注）、MessageCenterView（消息中心）、TasksView/TaskDispatchViews（任务中心/派单，派单状态变更标注）；刷新监督数据有标签。
- **设备**：DevicesView:添加设备/配对/设备详情 DeviceDetailSheet 18 处控件，含截图后点击注入远端设备（:1204 动态文案 点击/取消点击，硬危险标注）、删除设备/撤销配对硬危险标注；配对码/中继令牌 SecureField(:541) 不代输。PairingViews.swift 未编译，不计。
- **Agent**：CollaborationAndAgentsScreen（FlagshipRouteDestinations 内，14 处）：Agent 对话/指派/测试连接/单兵运行测试（动态文案:1629,1636）、保存 Agent(:2179)；FormAgentType 角色 Toggle 开发/审查/递代码/允许派活/可派单（:2142-2167）；WebSeatViews 网页席位 34 Button+8 Toggle，登录/重新签发令牌/删除硬危险标注，浏览器登录页不可观察。
- **模型**：ModelSettingsView+BrainSettingsView：添加/登录/删除模型、设为默认、获取可用模型（动态:581）、API Key SecureField 多处不代输；OAuth 登录走外部浏览器不可观察；RoutingPoolPickerSheet/DiscoveryStep 选中态 checkmark.circle.fill 纯图标无标签。
- **设置**：AccountSettingsView:8439 起（15 处）、SettingsView/SettingsSectionsViews、ConnectedAppsView（撤销授权硬危险标注）、WebhookSeatManagementView（创建/删除 Webhook 与席位，secret SecureField:580）、DeveloperDiagnosticsScreen:8783 起；设置行多为文案按钮/NavigationLink，SwiftUI 同节点标签，无安卓容器行问题。

## 无标签/不支持待修清单（文件:行号）

- [纯图标无 accessibilityLabel] [图标 checkmark.circle.fill] — BrainSettingsView.swift:1065（DiscoveryStep）— 修法：补 accessibilityLabel 中文语义
- [纯图标无 accessibilityLabel] [图标 checkmark.circle.fill] — BrainSettingsView.swift:1236（RoutingPoolPickerSheet）— 修法：补 accessibilityLabel 中文语义
- [纯图标无 accessibilityLabel] [图标 arrow.up] — DialogComponents.swift:283（DialogMessageListView）— 修法：补 accessibilityLabel 中文语义
- [纯图标无 accessibilityLabel] [图标 arrow.down] — DialogComponents.swift:297（DialogMessageListView）— 修法：补 accessibilityLabel 中文语义
- [纯图标无 accessibilityLabel] [图标 arrow.up.circle.fill] — DialogComponents.swift:641（SendButtonStyle）— 修法：补 accessibilityLabel 中文语义
- [纯图标无 accessibilityLabel] [图标 xmark.circle.fill] — FlagshipApp.swift:368（FlagshipDrawerView）— 修法：补 accessibilityLabel 中文语义
- [纯图标无 accessibilityLabel] [图标 bubble.left] — FlagshipApp.swift:400（FlagshipDrawerView）— 修法：补 accessibilityLabel 中文语义
- [纯图标无 accessibilityLabel] [图标 xmark.circle.fill] — FlagshipRouteDestinations.swift:845（ProjectFilter）— 修法：补 accessibilityLabel 中文语义
- [纯图标无 accessibilityLabel] [图标 shippingbox.fill] — FlagshipRouteDestinations.swift:1012（ProjectCardView）— 修法：补 accessibilityLabel 中文语义
- [纯图标无 accessibilityLabel] [图标 checkmark.circle.fill] — FlagshipRouteDestinations.swift:2237（FormAgentType）— 修法：补 accessibilityLabel 中文语义
- [纯图标无 accessibilityLabel] [图标 xmark.circle.fill] — FlagshipRouteDestinations.swift:4153（ChannelPartition）— 修法：补 accessibilityLabel 中文语义
- [纯图标无 accessibilityLabel] [图标 chevron.down] — FlagshipRouteDestinations.swift:5216（ChannelDetailWorkspaceView）— 修法：补 accessibilityLabel 中文语义
- [纯图标无 accessibilityLabel] [图标 xmark.circle.fill] — FlagshipRouteDestinations.swift:6123（ChannelDetailWorkspaceView）— 修法：补 accessibilityLabel 中文语义
- [纯图标无 accessibilityLabel] [图标 chevron.right] — FlagshipRouteDestinations.swift:8711（AccountSettingsView）— 修法：补 accessibilityLabel 中文语义
- [纯图标无 accessibilityLabel] [图标 chevron.down] — LocalData.swift:2211（ProjectSourceChip）— 修法：补 accessibilityLabel 中文语义
- [纯图标无 accessibilityLabel] [图标 checkmark] — LocalData.swift:2292（ProjectPickerSheet）— 修法：补 accessibilityLabel 中文语义
- [纯图标无 accessibilityLabel] [图标 checkmark] — LocalData.swift:2662（ModelAndAgentSheet）— 修法：补 accessibilityLabel 中文语义
- [纯图标无 accessibilityLabel] [图标 xmark.circle.fill] — LocalData.swift:2828（ChatComposerBar）— 修法：补 accessibilityLabel 中文语义
- [纯图标无 accessibilityLabel] [图标 chevron.down] — LocalData.swift:2869（ChatComposerBar）— 修法：补 accessibilityLabel 中文语义
- [纯图标无 accessibilityLabel] [图标 checkmark] — SettingsView.swift:59（ChannelPickerContentView）— 修法：补 accessibilityLabel 中文语义
- [重复 identifier] 抽屉一级菜单同一按钮连写两个 accessibilityIdentifier（drawer.menu./drawer.parent.）— FlagshipApp.swift:335-336 — 修法：只保留一个
- [动态文案] 79 处按钮文案运行时决定（附录标「动态:」），含发送/删除/确认删除等，自动化按文案定位前须先读运行时无障碍树（NOT_RUN）
- [不支持] iOS 跨 App 观察/点击：无屏幕腿等价物，全树 0 命中；其他 App、系统弹窗、外部 OAuth 页不可达
- [不支持] SecureField 9 处凭证输入不代输；contextMenu 5 处长按、swipeActions 3 处滑动须手势注入（NOT_RUN）

## 附录：全部控件聚合表

按文件→结构体（最近前置类型声明）聚合；同文案多处合并行号。危险等级仅标注（自家 App 直点免逐个授权）。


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
| Button | 动态:Button { | 动态文案 | - | 普通 | 515 |

### BrainSettingsView.swift · CommonProviderPickerSheet

| 控件 | 文案 | 标签类型 | 无障碍标签 | 危险等级 | 行号 |
|---|---|---|---|---|---|
| Button | 动态:Button { | 动态文案 | - | 普通 | 616 |
| Button | 取消 | 文案 | - | 状态变更(标注) | 635 |

### BrainSettingsView.swift · FreeProviderStep

| 控件 | 文案 | 标签类型 | 无障碍标签 | 危险等级 | 行号 |
|---|---|---|---|---|---|
| Button | 动态:取消/上一步 | 动态文案 | - | 状态变更(标注) | 683 |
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
| Button | 动态:取消/上一步 | 动态文案 | - | 状态变更(标注) | 1048 |
| Button | [图标 checkmark.circle.fill] | 图标无文案 | - | 普通 | 1065 |
| Button | 开始扫描 | 文案 | - | 普通 | 1096 |
| Button | \(item.sourceLabel) · \(item.baseUrl) | 文案(子视图) | - | 普通 | 1112 |
| Button | 添加所选 (\(checkedDiscoveredIndices.count)) | 文案 | - | 状态变更(标注) | 1135 |

### BrainSettingsView.swift · RoutingPoolPickerSheet

| 控件 | 文案 | 标签类型 | 无障碍标签 | 危险等级 | 行号 |
|---|---|---|---|---|---|
| Button | [图标 checkmark.circle.fill] | 图标无文案 | - | 普通 | 1236 |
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
| Menu | 动态:Menu { | 动态文案 | - | 普通 | 193 |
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
| Button | 动态:确认添加/确认配对 | 动态文案 | - | 状态变更(标注) | 410 |
| Button | 扫码配对设备（推荐） | 文案(子视图) | - | 状态变更(标注) | 434 |
| Button | 从剪贴板粘贴 | 文案 | - | 普通 | 449 |
| Button | 自动配对 | 文案 | - | 状态变更(标注) | 457 |
| Button | 重新扫描 | 文案 | - | 普通 | 485 |
| Button | \(peer.host):\(String(peer.port)) | 文案(子视图) | - | 普通 | 488 |
| Button | 手动连接（主机/地址）… | 文案(子视图) | - | 状态变更(标注) | 515 |
| Button | 在新设备上安装 Hand | 文案(子视图) | - | 状态变更(标注) | 547 |
| Button | 正在连接… | 文案(子视图) | - | 状态变更(标注) | 566 |
| Button | 动态:Button { | 动态文案 | - | 普通 | 634 |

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
| Button | 动态:点击（先截图）/取消点击/点击 | 动态文案 | - | 状态变更(标注) | 1204 |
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
| TapGesture | 动态:self.contentShape(Rectangle()).onTapGesture { action() } | 动态文案 | - | 普通 | 43 |

### DialogComponents.swift · DialogMessageListView

| 控件 | 文案 | 标签类型 | 无障碍标签 | 危险等级 | 行号 |
|---|---|---|---|---|---|
| Button | [图标 arrow.up] | 图标无文案 | - | 普通 | 283 |
| Button | [图标 arrow.down] | 图标无文案 | - | 普通 | 297 |

### DialogComponents.swift · SendButtonStyle

| 控件 | 文案 | 标签类型 | 无障碍标签 | 危险等级 | 行号 |
|---|---|---|---|---|---|
| Button | 动态:stop.fill | 动态文案 | - | 普通 | 635 |
| Button | 动态:Button { onEmptyAction() } label: { stateIcon(systemName: em | 动态文案 | - | 普通 | 638 |
| Button | [图标 arrow.up.circle.fill] | 图标无文案 | - | 普通 | 641 |

### DialogComponents.swift · PlatformConnectionCardSection

| 控件 | 文案 | 标签类型 | 无障碍标签 | 危险等级 | 行号 |
|---|---|---|---|---|---|
| Button | 去设置 | 文案 | - | 普通 | 704 |

### DmMiddlePresentation.swift · DmFoldRow

| 控件 | 文案 | 标签类型 | 无障碍标签 | 危险等级 | 行号 |
|---|---|---|---|---|---|
| Button | 动态:Button { | 动态文案 | - | 普通 | 297 |

### DmMiddlePresentation.swift · DmArtifactChipRow

| 控件 | 文案 | 标签类型 | 无障碍标签 | 危险等级 | 行号 |
|---|---|---|---|---|---|
| Button | \(chip.kindLabel) · \(chip.fileName) | 文案(子视图) | 打开成果文件 \(chip.fileName) | 普通 | 330 |

### DmMiddlePresentation.swift · DmBottomActionRow

| 控件 | 文案 | 标签类型 | 无障碍标签 | 危险等级 | 行号 |
|---|---|---|---|---|---|
| Button | 动态:Button { | 动态文案 | - | 普通 | 365 |

### FlagshipApp.swift · FlagshipDrawerView

| 控件 | 文案 | 标签类型 | 无障碍标签 | 危险等级 | 行号 |
|---|---|---|---|---|---|
| Button | 关闭抽屉 | 文案(子视图) | 关闭抽屉 | 普通 | 294 |
| Button | 动态:Button { | 动态文案 | - | 普通 | 314 |
| Button | [图标 xmark.circle.fill] | 图标无文案 | - | 普通 | 368 |
| Button | [图标 bubble.left] | 图标无文案 | - | 普通 | 400 |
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
| TapGesture | 动态:.onTapGesture { | 动态文案 | - | 普通 | 727 |

### FlagshipApp.swift · FeatureCenterSheet

| 控件 | 文案 | 标签类型 | 无障碍标签 | 危险等级 | 行号 |
|---|---|---|---|---|---|
| Button | 全部 (\(EntryRegistry.ENTRIES.count)) | 文案(子视图) | - | 普通 | 821 |
| Button | \(g.rawValue) (\(count)) | 文案(子视图) | - | 普通 | 832 |
| Button | 安全权限与操作审计 | 文案 | - | 普通 | 856 |
| Button | 检查点、恢复与扩展中心 | 文案 | - | 状态变更(标注) | 857 |
| Button | 动态:Button { | 动态文案 | - | 普通 | 863 |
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
| Button | 动态:Button { | 动态文案 | - | 普通 | 775,864 |
| Button | 打开导航抽屉 | 文案(子视图) | 打开导航抽屉 | 状态变更(标注) | 794 |
| Button | 新建项目 | 文案(子视图) | - | 状态变更(标注) | 815 |
| Button | [图标 xmark.circle.fill] | 图标无文案 | - | 普通 | 845 |
| Button | 创建 | 文案 | - | 状态变更(标注) | 958 |

### FlagshipRouteDestinations.swift · ProjectCardView

| 控件 | 文案 | 标签类型 | 无障碍标签 | 危险等级 | 行号 |
|---|---|---|---|---|---|
| Button | [图标 shippingbox.fill] | 图标无文案 | - | 普通 | 1012 |

### FlagshipRouteDestinations.swift · WorkspaceTab

| 控件 | 文案 | 标签类型 | 无障碍标签 | 危险等级 | 行号 |
|---|---|---|---|---|---|
| Button | 动态:Button { | 动态文案 | - | 普通 | 1113 |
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
| Button | 动态:正在测试…/单兵运行测试 | 动态文案 | - | 状态变更(标注) | 1629 |
| Button | 动态:正在测试…/测试连接 | 动态文案 | - | 状态变更(标注) | 1636 |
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
| Button | 动态:保存 Agent/保存修改 | 动态文案 | - | 状态变更(标注) | 2179 |
| Button | 取消 | 文案 | - | 状态变更(标注) | 2196,2282,2385 |
| Button | 自动发现 | 文案 | - | 普通 | 2199 |
| Button | [图标 checkmark.circle.fill] | 图标无文案 | - | 普通 | 2237 |
| Button | 扫描 | 文案 | - | 普通 | 2268 |
| Button | \(item.info.displayName)（\(item.info.folder)）· \(item.device.displayNa | 文案(子视图) | - | 普通 | 2345 |
| Button | 添加所选 (\(checkedDiscoveredIndices.count)) | 文案 | - | 状态变更(标注) | 2375 |

### FlagshipRouteDestinations.swift · McpToolsInspectorScreen

| 控件 | 文案 | 标签类型 | 无障碍标签 | 危险等级 | 行号 |
|---|---|---|---|---|---|
| Button | 去连接管理 | 文案 | - | 状态变更(标注) | 2762 |
| Picker | 待测试调用工具 | 文案 | - | 普通 | 2766 |
| Button | 动态:正在向平台执行 tools/call…/执行真实 tools/call 调用 | 动态文案 | - | 状态变更(标注) | 2775 |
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
| Button | 动态:已连接/测连通/连接 | 动态文案 | - | 状态变更(标注) | 3082 |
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
| Menu | 动态:Menu { | 动态文案 | - | 普通 | 4084 |
| Button | 管理频道 | 文案(子视图) | - | 普通 | 4085 |
| Button | 发起私聊 | 文案(子视图) | - | 普通 | 4093 |
| Button | 消息中心 | 文案(子视图) | - | 普通 | 4104 |
| Picker | 分区 | 文案 | - | 普通 | 4132 |
| Button | [图标 xmark.circle.fill] | 图标无文案 | - | 普通 | 4153 |
| Button | 前往 Agent 管理 | 文案(子视图) | - | 普通 | 4186 |
| Button | 连接云端 | 文案(子视图) | - | 状态变更(标注) | 4271 |
| Button | 动态:Button { | 动态文案 | - | 普通 | 4294,4308,4313,4318,4452,4462,4467,4472 |
| Button | 动态:Button { settingsChannel = ch } label: { | 动态文案 | - | 普通 | 4323 |
| Button | 动态:Button(role: .destructive) { requestDeleteChannel(ch) } labe | 动态文案 | - | 硬危险(标注) | 4326 |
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
| Button | 动态:Button(target.displayName) { | 动态文案 | - | 普通 | 5099 |
| Button | 创建 | 文案 | - | 状态变更(标注) | 5131 |
| Button | [图标 chevron.down] | 图标无文案 | - | 普通 | 5216 |
| Button | 查看连接诊断 | 文案(子视图) | - | 状态变更(标注) | 5258 |
| Menu | 动态:Menu { | 动态文案 | - | 普通 | 5287,5582,5590,5600,6136,6170,6793 |
| Button | 频道文件 | 文案(子视图) | - | 普通 | 5289 |
| Button | 任务列表 | 文案(子视图) | - | 普通 | 5292 |
| Button | 搜索消息 | 文案(子视图) | - | 普通 | 5295 |
| Button | 动态:Button { | 动态文案 | - | 普通 | 5298,5558,5803,5945,5954 |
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
| Button | 动态:取消归档/归档频道 | 动态文案 | - | 状态变更(标注) | 7560 |
| Button | 删除频道 | 文案 | - | 硬危险(标注) | 7561 |
| Button | 动态:Button(ChannelManagementRules.archiveLabel(isArchived: archi | 动态文案 | - | 普通 | 7585 |
| Picker | 通知级别 | 文案 | - | 普通 | 7593 |
| Button | 删除 | 文案 | - | 硬危险(标注) | 7634 |
| Button | 创建入帖 Webhook | 文案 | - | 状态变更(标注) | 7640 |

### FlagshipRouteDestinations.swift · AddCandidate

| 控件 | 文案 | 标签类型 | 无障碍标签 | 危险等级 | 行号 |
|---|---|---|---|---|---|
| Menu | 添加成员 | 文案 | - | 状态变更(标注) | 7739 |
| Button | 动态:Button(candidate.name) { Task { await add(agentID: candidate | 动态文案 | - | 普通 | 7741 |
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
| Button | 动态:Button { | 动态文案 | - | 普通 | 8395 |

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
| Button | [图标 chevron.right] | 图标无文案 | - | 普通 | 8711 |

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
| Button | 动态:Button { | 动态文案 | - | 普通 | 9920 |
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
| Button | 动态:Button { | 动态文案 | - | 普通 | 1731 |

### LocalData.swift · ProjectSourceChip

| 控件 | 文案 | 标签类型 | 无障碍标签 | 危险等级 | 行号 |
|---|---|---|---|---|---|
| Button | [图标 chevron.down] | 图标无文案 | - | 普通 | 2211 |

### LocalData.swift · ProjectPickerSheet

| 控件 | 文案 | 标签类型 | 无障碍标签 | 危险等级 | 行号 |
|---|---|---|---|---|---|
| Button | App 沙盒（无项目） | 文案(子视图) | - | 普通 | 2272 |
| Button | [图标 checkmark] | 图标无文案 | - | 普通 | 2292 |
| NavigationLink | 新建项目 | 文案(子视图) | - | 状态变更(标注) | 2318 |
| Button | 关闭 | 文案 | - | 普通 | 2331 |

### LocalData.swift · ProjectSourceStepView

| 控件 | 文案 | 标签类型 | 无障碍标签 | 危险等级 | 行号 |
|---|---|---|---|---|---|
| Button | 动态:Button { | 动态文案 | - | 普通 | 2354 |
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
| Button | [图标 checkmark] | 图标无文案 | - | 普通 | 2662 |
| Button | 可选 Agent（设备 / 平台 / 云端） | 文案(子视图) | - | 普通 | 2679 |
| Button | 管理 Agent | 文案 | - | 普通 | 2693 |

### LocalData.swift · ChatComposerBar

| 控件 | 文案 | 标签类型 | 无障碍标签 | 危险等级 | 行号 |
|---|---|---|---|---|---|
| Button | 动态:Button { | 动态文案 | - | 普通 | 2756 |
| Menu | 动态:Menu { | 动态文案 | - | 普通 | 2766,2840 |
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
| Button | [图标 chevron.down] | 图标无文案 | - | 普通 | 2869 |
| Button | 语音输入（使用键盘听写） | 文案(子视图) | 语音输入（使用键盘听写） | 普通 | 2878 |

### MessageCenterView.swift · MessageCenterView

| 控件 | 文案 | 标签类型 | 无障碍标签 | 危险等级 | 行号 |
|---|---|---|---|---|---|
| Button | 动态:Button(channel.name) { land(task, to: channel) } | 动态文案 | - | 普通 | 75 |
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
| Button | 动态:Button { | 动态文案 | - | 普通 | 422 |
| Button | 取消 | 文案 | - | 状态变更(标注) | 451 |

### ModelSettingsView.swift · Step

| 控件 | 文案 | 标签类型 | 无障碍标签 | 危险等级 | 行号 |
|---|---|---|---|---|---|
| Button | 动态:取消/上一步 | 动态文案 | - | 状态变更(标注) | 492 |
| Button | 自定义 | 文案(子视图) | - | 普通 | 513 |
| Button | ＋ 添加自定义服务商（名单上没有的） | 文案 | - | 状态变更(标注) | 540 |
| Button | 下一步 | 文案 | - | 普通 | 563 |
| Button | 动态:正在拉取模型列表…/获取可用模型 | 动态文案 | - | 普通 | 581 |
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
| Button | 动态:Button { | 动态文案 | - | 普通 | 907 |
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
| Button | [图标 checkmark] | 图标无文案 | - | 普通 | 59 |

### SettingsView.swift · IssuedPlatformToken

| 控件 | 文案 | 标签类型 | 无障碍标签 | 危险等级 | 行号 |
|---|---|---|---|---|---|
| Button | 保存凭证 | 文案 | - | 状态变更(标注) | 167,306 |
| Button | 清除凭证 | 文案 | - | 硬危险(标注) | 173 |
| Button | 动态:关闭内网服务/开启内网服务 | 动态文案 | - | 普通 | 197 |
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
| NavigationLink | 动态:NavigationLink { | 动态文案 | - | 普通 | 775 |
| NavigationLink | 打开席位详情：\(seat.name) | 文案(子视图) | 打开席位详情：\(seat.name) | 状态变更(标注) | 804 |
| Button | 刷新 | 文案(子视图) | 刷新监督数据 | 状态变更(标注) | 826 |
| Button | 动态:Button { | 动态文案 | - | 普通 | 853 |

### SupervisorDashboardView.swift · SupervisorSummaryView

| 控件 | 文案 | 标签类型 | 无障碍标签 | 危险等级 | 行号 |
|---|---|---|---|---|---|
| Button | \(item.count(in: summary)) | 文案(子视图) | - | 普通 | 953 |

### SupervisorDashboardView.swift · NudgeState

| 控件 | 文案 | 标签类型 | 无障碍标签 | 危险等级 | 行号 |
|---|---|---|---|---|---|
| Button | 动态:Button { | 动态文案 | - | 普通 | 1090,1234,1246 |
| Button | 查看任务 | 文案(子视图) | - | 普通 | 1197 |
| Button | 催办已发出（频道 @ 帖）。 | 文案(子视图) | - | 普通 | 1205 |
| Button | 动态:Button(role: .destructive) { | 动态文案 | - | 普通 | 1261 |
| Button | 取消 | 文案 | - | 状态变更(标注) | 1309 |
| Button | 继续 | 文案 | - | 普通 | 1315 |
| Button | 确认迁移 | 文案 | - | 状态变更(标注) | 1328 |
| Button | 返回 | 文案 | - | 普通 | 1332,1397 |
| Picker | 目标席位 | 文案 | - | 普通 | 1379 |
| Button | 动态:确认取消/确认 | 动态文案 | - | 状态变更(标注) | 1400 |

### SupervisorDashboardView.swift · SupervisorDecisionSectionView

| 控件 | 文案 | 标签类型 | 无障碍标签 | 危险等级 | 行号 |
|---|---|---|---|---|---|
| Button | 动态:Button { | 动态文案 | - | 普通 | 1751 |
| Button | 动态:Button(role: .destructive) { | 动态文案 | - | 普通 | 1761 |

### SupervisorDashboardView.swift · SessionLiveSectionView

| 控件 | 文案 | 标签类型 | 无障碍标签 | 危险等级 | 行号 |
|---|---|---|---|---|---|
| Button | 动态:发送中…/发送 | 动态文案 | - | 硬危险(标注) | 1925 |

### SupervisorDashboardView.swift · SupervisorTaskDiffView

| 控件 | 文案 | 标签类型 | 无障碍标签 | 危险等级 | 行号 |
|---|---|---|---|---|---|
| Button | 整单批准 | 文案 | - | 状态变更(标注) | 2321 |

### SupervisorDashboardView.swift · SupervisionLiveFeedSectionView

| 控件 | 文案 | 标签类型 | 无障碍标签 | 危险等级 | 行号 |
|---|---|---|---|---|---|
| Button | 动态:收起/展开 | 动态文案 | - | 普通 | 2346 |

### SupervisorSeatCardView.swift · SupervisorSeatCardView

| 控件 | 文案 | 标签类型 | 无障碍标签 | 危险等级 | 行号 |
|---|---|---|---|---|---|
| Button | 打开任务详情：\(task.title.isEmpty ?  | 文案(子视图) | 打开任务详情：\(task.title.isEmpty ?  | 状态变更(标注) | 160 |

### TaskDispatchViews.swift · ChannelDispatchTasksSection

| 控件 | 文案 | 标签类型 | 无障碍标签 | 危险等级 | 行号 |
|---|---|---|---|---|---|
| Button | 派单 | 文案(子视图) | - | 状态变更(标注) | 199 |
| Button | 动态:Button { | 动态文案 | - | 普通 | 223 |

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
| Toggle | 动态:Toggle(channel.name.isEmpty ? channel.id : channel.name, isO | 动态文案 | - | 普通 | 531 |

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
| Button | 动态:删除中…/确认删除 | 动态文案 | - | 硬危险(标注) | 282 |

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
| Button | 动态:删除中…/确认删除 | 动态文案 | - | 硬危险(标注) | 822 |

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

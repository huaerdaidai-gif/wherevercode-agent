> 脱敏版：已去精确行号、私人标识与门禁实现细节，弱点只作行为级描述；基线快照，计数非现状。

# 安卓 UI 按钮遍历清单（3198a0e4）

基线 main `9b763d8a2873e92ddcaa6f340ab2fe6a3d83f8ce`（317），仓库 `仓库账号/wherevercode-agent`。源码核对范围：`MainActivity.kt`（19799 行）+ `ui/**` 91 个 Kotlin 文件 + `core/screenleg/**` + `res/layout` 7 个布局。真机/模拟器验证：NOT_RUN（本席无设备/模拟器，全部结论为源码静态判定，运行时可点性标 NOT_RUN 处须真机复核）。返工轮（round 2）按终审 A–G 修正：CI 声明、派单入口、P0 漏项、长按表述、顶栏 buttonBell、Compose clickable 证据等级、危险口径三列拆分；round 3 按终审修正附录危险后果分类与文首自述不一致，全表复核凭证/授权/令牌/远程控制/资源消耗类条目（见下分类规则）。

> CI 口径（终审 A）：本清单为 docs-only 变更。上一轮目标 SHA 的 Android/iOS/Hand Server workflow overall success 仅为 Gate job（Evaluate Gate）通过；Android Compile & Unit Tests、Android Lint、iOS Xcode Build & Simulator Tests、Pure Logic SPM、Contract & Wiring、Run Hand Server Tests 均因 docs-only 路径过滤 skipped，未真跑。Gate success 不等于编译或测试通过，本清单不作此声明；新 SHA 的 CI 以提交后回读的原始 job 结果为准，skipped 如实标注。

> 口径补充（频道派单帖 277ebfb5，覆盖单内确认表述）：只针对自家 App `wherevercode.agent`，本 App 内全部按钮直点免逐个授权；其他 App 仍按原确认门；密码框内容仍不采集、不代输。下表只标「后果等级」，与「当前代码门禁」「目标包策略」分开（终审 G），三者不可混写：
>
> | 后果等级（本表标注） | 当前代码门禁（现行 performClick，ScreenLegAccessibilityService.kt） | 目标包策略（机主要求，待 muse1 包名分级单落地） |
> |---|---|---|
> | 普通 | 带标签且未命中高后果类别可直点；标签为空转 Funk 一次性确认 | 自家 App `wherevercode.agent` 内直点免逐项确认（含空标签，靠标签聚合识别）；其他 App 保留确认门 |
> | 状态变更 | 同上：门禁按标签与后果类别判定（行为级描述）（如发送/删除/授权/提交订单等，ScreenLegModels.kt），按类别判定；如「保存/新建」带标签现行即直点，「发送」命中关键词转确认 | 同上；后果等级仅供走查识别，不代表自家 App 内需逐个授权 |
> | 硬危险后果（删除/发送/付款/授权批准与裁决/凭证与令牌的保存·清除·生成·签发·撤销·复制/配对与远程控制/安装·更新/开启对外服务/终端 Shell 等） | 按后果类别转确认；部分硬危险文案与现行门禁不一致处已记账待修（行为级描述） | 同上；密码/令牌节点不采集、不代输，不因目标包策略放行；前台包名须实测、与目标包不一致拒绝放行（muse1 单 5671e408 验收项） |
>
> 附录分类规则（round 3 全表复核）：凭证/密钥/Token/令牌的保存、清除、生成、签发、撤销、复制一律「硬危险」；授权批准/拒绝裁决、配对建立与撤销、远程截图/安装/更新、开启内网服务与屏幕腿、终端 Shell 一律「硬危险」，其中「批准屏幕腿待确认动作」是授权批准动作，不得由屏幕腿自动代批（拒绝同理不得代决）；会消耗会员/模型调用或开启付费路径的条目标「状态变更（资源消耗/付费风险）」，不与普通无副作用按钮混同；仅导航到配置页的入口（如云端模型 API、免费 token 服务商）按入口本身标普通，页内凭证输入仍不采集、不代输，页内保存/清除/生成动作按硬危险标。
>
> 现行代码与目标策略的差距由 muse1 标签聚合/包名分级单跟进（标签聚合让容器可被准确识别；包名分级门负责自家 App 直点/外部 App 确认，两者不可混成同一 allowlist；`低风险放行名单（行为级描述，细节不入库）

## 屏幕腿判定规则（源码）

- 观察：`ScreenLegAccessibilityService.collect`（core/screenleg/ScreenLegAccessibilityService.kt）只收 `isVisibleToUser`、bounds 宽高>0、且（标签非空或 isClickable）的节点；标签 = text 优先、否则 contentDescription；密码节点标签强制清空。

- 点击：`performClick`要求身份指纹唯一匹配、节点 `isClickable && isEnabled`；标签为空或命中高后果类别（付款/支付/转账/删除/发送/授权/提交订单/下单/确认购买/注销/解绑/改密码/同意并继续/pay/delete/send/authorize/place order/buy now，ScreenLegModels.kt）时拒绝直点，转 Funk 一次性确认（`clickElement` ，确认后 30 秒内同指纹才点 ）。

- 推论 1（同节点）：文本与 setOnClickListener 在同一 TextView/Button 上（actionButton/taskButton/UiKit.text+click/AlertDialog 按钮/Compose Button 合并语义）→ 标签非空、可点，普通按钮可直点；命中高后果类别的按钮现行代码转 Funk 确认（目标包策略见上表）。

- 推论 2（容器行，最大不支持项）：可点容器（LinearLayout 行/卡）无 contentDescription、文案在子 TextView 上 → 容器节点标签为空（现行点它被拒、转确认）、子文本节点不可点（点它 REJECTED_NOT_CLICKABLE）。这类行屏幕腿不能准确识别直点，须给容器加 contentDescription=行文案（标签聚合验收项）。见「无标签待修」清单。

- 推论 3（符号按钮）：文案为 ✕/‹/›/⋯/＋/↓/↑/☰ 等符号时标签非空，屏幕腿会直点，但语义不明、易误点，须补 contentDescription。

- 推论 4：长按手势本身不支持（屏幕腿只有 ACTION_CLICK，无长按注入），但同功能均有可见菜单按钮、不是长按专属：项目行「···」管理按钮（ui/ProjectScreenController.kt）、模型行「···」（ui/BrainListRowView.kt）、频道选择行「⋯」菜单（ui/TeamChannelController.kt）；符号按钮语义不清另列待修。密码/令牌输入框标签被清空且 inputText 拒绝密码框→ 凭证输入不支持、须 Funk 本人输入；系统权限弹窗/外部 App（浏览器登录、系统设置）不在目标包内 → 不可观察；离屏/折叠/虚拟列表未渲染项不可观察，须先滚动（swipeElement ）或展开。

- 注：`低风险放行名单（行为级描述，细节不入库）

## 逐页要点

### 对话/抽屉
- 顶栏（activity_main.xml）：☰「打开抽屉」、搜索「搜索会话」、buttonBell（src=ic_new_conversation，contentDescription=「新对话」，activity_main.xml）均有 contentDescription，可直点。
- 对话页（screen_chat.xml）：暂停/停止/继续/改目标/控制台/回到底部/回到顶部为文本按钮；项目上下文「当前项目上下文」、直连 Agent 开关、模型选择、＋「更多操作」、选择对话方、语音输入、语音模式均有 desc；发送按钮 desc=「发送」（ChatComposerView.kt）属硬危险后果，现行命中关键词转确认（目标包免逐项）。附件移除 desc=「移除附件：文件名」（MainActivity.kt）高后果（门禁见口径表）。
- ＋菜单（PlusMenuSheet.kt）：相机/照片/文件/项目/选 Agent/选设备磁贴与网页搜索/工具与连接行，容器带 desc（plus_tile_*/plus_row_*，:261,294,324），可直点（desc 为英文 id 式标签，建议改中文语义）；关闭 ✕ desc=plus_close。
- 抽屉菜单行（DrawerView.kt）：新对话/会话/项目/任务/Agent 与团队/设备/工具与连接/成果/帮助/设置（DrawerController.kt）为容器行无 desc → 不能直点（待修 P0）；最近会话行同，其删除图标 namedIcon ic_delete 无 desc 且危险（，待修 P0）；底部账号行、新对话按钮、功能中心行同为容器无 desc；抽屉关闭 ✕ 符号按钮。
- 首页建议 pill（MainActivity.kt）：容器无 desc（图标有 label 但不可点）→ 不能直点。

### 项目
- 项目页（screen_projects.xml + ProjectScreenController.kt）：进入/··· 为文本按钮（:475,484，··· 符号待修）；项目选择整行可点（ui/ProjectScreenController.kt，isClickable+click listener，父容器无 contentDescription，P0 待修，见下）+长按管理（长按手势不支持，同功能有可见「···」）；重命名保存、删除项目高后果（门禁见口径表）；工作区文件行/面包屑 ›/加载更多文本可点，文件行容器需复核 desc（NOT_RUN）。新建项目表单保存/取消、选文件夹等见附录；文件夹选择器（RemoteFolderPicker）经复核不是容器问题：folderRow 是同节点 TextView 文案+点击（ui/RemoteFolderPicker.kt），目录行「名称 /」「↑ 上一级」带标签可点，文件行不可点；不列 P0。

### 频道
- 频道页（TeamChannelController.kt）：☰/＋新建/＋/⋯/✕/‹ 等符号按钮多处待修补 desc；新建频道/发起私聊/管理频道›/标为已读/返回全部/清除/新建关联/派单为文本可直点（派单/新建属状态变更，高后果（门禁见口径表））；频道选择器 nameRow（ui/TeamChannelController.kt，click listener、子 Text 有频道名、父容器无 desc，P0）、频道列表行 CommonCardRow（ui/TeamChannelController.kt + ui/common/CommonCardRow.kt，整行可点、标题在子 TextView、容器无 desc，P0）、私聊行（ui/TeamChannelController.kt，整行 click listener、文案在子节点、父容器无 desc，P0）、发起私聊成员行与 @成员行经复核为同节点文本+点击（ui/TeamChannelController.kt，不列 P0）、频道设置成员行本身不可点（仅「改角色/移除」同节点文本可点，MainActivity.kt，不列 P0），但私聊「选择成员」picker 行容器可点无 desc（MainActivity.kt，P0）；消息附件/转发自/@提及为动态文本可点。
- MainActivity 频道管理：频道设置/完成/添加成员/改角色/移除/删除频道/删除私聊/创建入帖 Webhook移除/删除硬危险后果现行可能转确认（目标包免逐项）；静音图标 desc=「静音」仅标记不可点。

### 控制
- 控制页（ConsoleScreenController.kt）：控制/刷新/返回控制/总览/隐藏/去监督页/去对话处理审批/打开完整任务页/查看连接诊断/查看网络诊断文本可直点；模块卡 controlCard容器无 desc → 不能直点（P0）；Webhook 删除硬危险后果；任务筛选 chip 文本可点。
- 监督页 Compose（SupervisorDashboardScreen.kt）：刷新/前往任务中心待审批区/管理席位（改 ID）›/继续/取消/‹返回/删除席位/查看任务/代码 Diff 审查/审查总评为 Compose Button 合并语义可直点（删除席位硬危险后果）；席位卡/选项行 .clickable均有 Text 后代或直接附着在 Text「收起/展开」上，Compose clickable 合并后代语义，不能仅凭 .clickable 推断无标签 → 需运行时无障碍树复核（NOT_RUN），不列已确认无标签；发送输入/提交类动态文案按钮运行时文案含发送/提交时现行可能转确认（目标包免逐项）。
- 已连接应用（ConnectedAppsScreenController.kt）：‹返回/刷新/清理已撤销记录/撤销，撤销高后果（门禁见口径表）；同时允许读取频道消息为开关行，标签在相邻文本（待修）。席位池（SeatPoolManager.kt）：删除/加入号池高后果（门禁见口径表），work/review 勾选行标签相邻（待修）。

### Agent/设备
- Agent 页（screen_agents.xml）：刷新 Agent 列表/刷新设备状态有 desc，＋添加 Agent 文本可点。Agent 卡动作（AgentScreenController.kt）：对话/指派/测试/工具权限/编辑/移除，移除硬危险后果、指派状态变更。
- 设备：＋添加设备/在新设备上安装 Hand/查看高级诊断/输入配对码完成配对/编辑地址/删除设备/更新 Hand/撤销配对/详情/发起配对/拒绝，删除/撤销/配对/安装/更新均硬危险后果（门禁见口径表），配对码/凭证输入不支持屏幕腿代输。设备截图/点击/状态（MainActivity.kt）为 Button 文本可点，但「点击」会向远端设备注入点击，属高后果（门禁见口径表）。
- 网页席位（WebSeatManager.kt）：打开/登录/重新检测/服务的频道/重新签发令牌/实测验证/设为当值/取消当值/设本机当值/删除等，令牌签发/删除/登录硬危险后果（门禁见口径表），浏览器内登录页不在目标包不可观察。MCP/插件（McpPluginScreenController.kt）：刷新/＋添加服务器/导入配置/保存 Token 并探测工具/清除凭证/编辑/删除/导入，Token 输入不支持代输、清除/删除硬危险后果。

### 模型
- 模型页（screen_models.xml + ModelListRows/BrainLoginRows）：添加/登录/删除…/设为默认等见附录；模型行长按管理手势不支持，但同功能有可见「···」按钮（ui/BrainListRowView.kt；行容器本身可点无 desc，见 P0 补充）；登录走外部浏览器/OAuth 不可观察；API Key/令牌密码框不支持代输。设为默认对话方为 Button 动态文案（MainActivity.kt）。

### 设置
- 设置首页行（SettingsHomeController.kt）：个人资料/连接管理/席位池（小号池）/仓库授权/隐私与安全/跨端同步/备份与恢复/用量与预算/模型配置/平台连接与令牌签发/插件与工具/Webhook 唤醒与自动触发/语音与多模态/消息与通知/长期记忆/项目上下文规则/工作区/Agent 偏好与技能/切换深色模式/首次使用指南/自主度/大脑/开发者选项/关于，均为容器行无 desc → 不能直点（P0）；完成、自由度 chip 文本可直点。
- 设置分节（screen_settings.xml 107 个带 id 元素，附录筛选后列出）：开关/保存/清除/授权类多，保存授权（MainActivity.kt）、保存/清除凭证、令牌签发/生成均硬危险后果（门禁见口径表）且凭证不支持代输；应用更新下载/安装（AppUpdateSettings.kt）硬危险后果（门禁见口径表）。

### 开发者诊断
- 入口：设置→开发者选项（SettingsHomeController.kt）→开发者诊断块（screen_settings.xml 起，SettingsSections.kt）。块内按钮见附录开发者诊断节；另有 Agent 页「查看高级诊断」（AgentScreenController.kt）、控制页「查看连接诊断/查看网络诊断」（ConsoleScreenController.kt）、对话错误「查看原始诊断」（ChatTurnView.kt）文本可直点。屏幕腿待确认项的 Funk 批准入口在 App 诊断页（ScreenLegAccessibilityService.kt 注释），该批准按钮是授权批准动作，不得由屏幕腿自动代批（拒绝按钮同理不得代决）。

## 无标签/不支持待修清单（文件:行号）

- [P0 容器行无 desc] 抽屉菜单行 — ui/DrawerView.kt — 修法：容器 contentDescription=menu.label
- [P0 容器行无 desc] 抽屉最近会话行/底部账号/新对话/功能中心行 — ui/DrawerView.kt — 修法：容器加 desc=会话标题/设置与配置/新对话/功能中心
- [P0 图标无 desc+危险] 抽屉会话删除图标 ic_delete — ui/DrawerView.kt — 修法：desc=删除会话（标题）
- [P0 容器行无 desc] 设置首页全部行 — ui/SettingsHomeController.kt — 修法：容器 desc=row.title
- [P0 容器卡无 desc] 控制页模块卡 controlCard — ui/ConsoleScreenController.kt — 修法：容器 desc=title
- [P0 容器行无 desc] 首页建议 pill — MainActivity.kt — 修法：容器 desc=label
- [P0 容器行无 desc] 项目选择整行 — ui/ProjectScreenController.kt — 修法：容器 desc=项目名（+选中态）；纳入标签聚合验收
- [P0 容器行无 desc] 频道选择器 nameRow — ui/TeamChannelController.kt — 修法：nameRow desc=「# 频道名，切换频道」；纳入标签聚合验收
- [P0 容器行无 desc] 频道列表行 CommonCardRow — ui/TeamChannelController.kt; ui/common/CommonCardRow.kt — 修法：CommonCardRow.bind 时容器 desc=title（+subtitle）；纳入标签聚合验收
- [P0 容器行无 desc] 私聊列表行 — ui/TeamChannelController.kt — 修法：容器 desc=对方名；纳入标签聚合验收
- [P0 容器行无 desc] 私聊「选择成员」picker 行 — MainActivity.kt — 修法：容器 desc=「选择成员：当前名」；纳入标签聚合验收
- [P0 容器行无 desc] 模型/大脑行容器 — ui/BrainListRowView.kt — 修法：容器 desc=row.title（+状态）；纳入标签聚合验收
- [复核排除，非 P0] RemoteFolderPicker 文件夹行同节点文本+点击 — ui/RemoteFolderPicker.kt；发起私聊成员行/@成员行同节点文本+点击 — ui/TeamChannelController.kt；频道设置成员行本身不可点、仅「改角色/移除」文本可点 — MainActivity.kt；ListDialog 选项行同节点文本+点击 — ui/ListDialog.kt
- [P1 图标无 desc] UiKit.icon/namedIcon 默认无 desc（namedIcon 显式 null） — ui/UiKit.kt — 修法：给可点图标强制传 desc
- [P1 符号按钮] ✕/‹/›/⋯/···/＋/↓/↑/☰ 多处 — ui/TeamChannelController.kt; ui/ProjectScreenController.kt; ui/DrawerView.kt — 修法：补中文 contentDescription
- [P1 desc 非语义] ＋菜单 desc 为 plus_tile_*/plus_row_* 英文 id — ui/PlusMenuSheet.kt — 修法：改中文语义标签
- [P1 开关标签分离] 已连接应用/席位池勾选/Compose Switch 等 — ui/ConnectedAppsScreenController.kt; ui/SeatPoolManager.kt — 修法：开关节点加 desc 或合并语义
- [需运行时复核，非已确认无标签] 监督页 Compose .clickable — ui/supervisor/SupervisorDashboardScreen.kt 均有 Text 后代/附着 Text，Compose 合并后代语义；须真机无障碍树复核合并后标签（NOT_RUN），复核不通过再补 semantics{contentDescription=...}
- [P2 长按手势不支持，同功能有可见菜单] 项目行「···」ui/ProjectScreenController.kt、模型行「···」ui/BrainListRowView.kt、频道选择行「⋯」ui/TeamChannelController.kt — 长按动作本身屏幕腿不支持，管理功能走可见菜单按钮（符号语义另列 P1 补 desc）
- [P2 门禁口径] 低风险放行名单（行为级描述，细节不入库）

不支持项汇总：密码/令牌/配对码输入（标签清空+拒绝代输，目标包策略亦不放行）、长按手势本身（同功能走可见菜单按钮）、系统权限弹窗与外部 App 页面、离屏未渲染项（须先滚动/展开）、容器行与无 desc 图标（修前不能准确识别直点，现行只能走确认通道且语义不明，靠标签聚合修复）。

## 附录：逐页按钮表（去重，源码抽取）

列：按钮文案 | 无障碍标签/可点/屏幕腿（现行门禁看标签为空/命中高后果类别，目标包策略见文首三列表） | 后果等级 | 来源（首处，×N 为同页同文案出现次数）。动态文案与容器行见逐页要点。附录计数可复现：各节表格行数之和（见文末）；原始抽取条数未随仓库保留脚本/映射，本轮删除不可复现的原始条数声明，不作该数字声明。

### 对话/抽屉（65 项）

| 按钮文案 | 标签/可点/屏幕腿 | 后果等级 | 来源 |
|---|---|---|---|
| 还没有连接 AI 模型　连接 › | 有文本;XML未声明可点(靠代码接线);屏幕腿可观察,文本节点可点性NOT_RUN | 后果:状态变更 | layout/screen_chat.xml |
| ☰（desc:打开抽屉） | 有文本;XML未声明可点(靠代码接线);屏幕腿可观察,文本节点可点性NOT_RUN | 后果:普通 | layout/activity_main.xml |
| 暂停 | 有文本;XML未声明可点(靠代码接线);屏幕腿可观察,文本节点可点性NOT_RUN | 后果:状态变更 | layout/screen_chat.xml |
| 继续 | 有文本;XML未声明可点(靠代码接线);屏幕腿可观察,文本节点可点性NOT_RUN | 后果:普通 | layout/screen_chat.xml |
| 搜索会话 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | layout/activity_main.xml |
| 改目标 | 有文本;XML未声明可点(靠代码接线);屏幕腿可观察,文本节点可点性NOT_RUN | 后果:普通 | layout/screen_chat.xml |
| 新对话 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | layout/activity_main.xml |
| 控制台 | 有文本;XML未声明可点(靠代码接线);屏幕腿可观察,文本节点可点性NOT_RUN | 后果:普通 | layout/screen_chat.xml |
| plus_close | 有无障碍标签;可点性看宿主;屏幕腿可观察 | 后果:普通 | ui/PlusMenuSheet.kt |
| ＋ 新对话 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | ui/SessionListController.kt |
| ↓ 回到底部 | 有文本;XML未声明可点(靠代码接线);屏幕腿可观察,文本节点可点性NOT_RUN | 后果:普通 | layout/screen_chat.xml |
| ↑ 回到顶部 | 有文本;XML未声明可点(靠代码接线);屏幕腿可观察,文本节点可点性NOT_RUN | 后果:普通 | layout/screen_chat.xml |
| 发送 | 有无障碍标签;可点性看宿主;屏幕腿可观察 | 后果:硬危险 | ui/ChatComposerView.kt |
| WhereverCode | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | ui/DrawerView.kt |
| 查看原始诊断 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | ui/ChatTurnView.kt |
| 重试本轮 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | ui/ChatTurnView.kt |
| ＋（desc:更多操作） | 有文本;XML未声明可点(靠代码接线);屏幕腿可观察,文本节点可点性NOT_RUN | 后果:普通 | layout/screen_chat.xml |
| 本机大脑（不使用 Agent） ⌄（desc:选择对话方） | 有文本;XML未声明可点(靠代码接线);屏幕腿可观察,文本节点可点性NOT_RUN | 后果:普通 | layout/screen_chat.xml |
| ‹ | 符号文案无语义标签;可点;屏幕腿可观察可直点但语义不明(待修) | 后果:普通 | ui/OnboardingView.kt |
| 展开处理过程 | 有无障碍标签;可点性看宿主;屏幕腿可观察 | 后果:普通 | ui/DmMiddlePresentation.kt |
| 语音输入 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | layout/screen_chat.xml |
| 语音模式 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | layout/screen_chat.xml |
| 打开成果文件 ${chip.fileName} | 有无障碍标签;可点性看宿主;屏幕腿可观察 | 后果:普通 | ui/DmMiddlePresentation.kt |
| 设置与配置 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | ui/DrawerView.kt |
| 结果 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | ui/ChatTurnView.kt |
| 强制开新对话 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | MainActivity.kt |
| 取消 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | MainActivity.kt ×22 |
| 关闭 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | MainActivity.kt ×2 |
| 知道了 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | MainActivity.kt ×3 |
| 删除 | 有文本标签;可点;屏幕腿可观察,现行门禁看标签关键词（目标包免逐项） | 后果:硬危险 | MainActivity.kt ×3 |
| (动态文案) | 动态文案;可点;屏幕腿可观察,直点与否看运行时文案 | 后果:普通 | MainActivity.kt ×4 |
| 管理 Agent | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | MainActivity.kt |
| $label ✕ | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | MainActivity.kt |
| 连接云端 | 有文本标签;可点;屏幕腿可观察,现行门禁看标签关键词（目标包免逐项） | 后果:状态变更 | MainActivity.kt ×3 |
| ✕ | 符号文案无语义标签;可点;屏幕腿可观察可直点但语义不明(待修) | 后果:普通 | MainActivity.kt ×3 |
| 频道设置 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | MainActivity.kt |
| 完成 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | MainActivity.kt ×2 |
| 删除频道 | 有文本标签;可点;屏幕腿可观察,现行门禁看标签关键词（目标包免逐项） | 后果:硬危险 | MainActivity.kt |
| 创建入帖 Webhook | 有文本标签;可点;屏幕腿可观察,现行门禁看标签关键词（目标包免逐项） | 后果:硬危险（Webhook 入帖凭证创建） | MainActivity.kt |
| 添加成员 | 有文本标签;可点;屏幕腿可观察,现行门禁看标签关键词（目标包免逐项） | 后果:状态变更 | MainActivity.kt |
| 改角色 | 有文本标签;可点;屏幕腿可观察,现行门禁看标签关键词（目标包免逐项） | 后果:硬危险（成员角色/权限变更） | MainActivity.kt |
| 不可移除 | 有文本标签;可点;屏幕腿可观察,现行门禁看标签关键词（目标包免逐项） | 后果:状态变更 | MainActivity.kt |
| 移除 | 有文本标签;可点;屏幕腿可观察,现行门禁看标签关键词（目标包免逐项） | 后果:硬危险（成员移除） | MainActivity.kt ×2 |
| 好 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | MainActivity.kt |
| 添加 | 有文本标签;可点;屏幕腿可观察,现行门禁看标签关键词（目标包免逐项） | 后果:状态变更 | MainActivity.kt |
| 保留 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | MainActivity.kt |
| 撤销 | 有文本标签;可点;屏幕腿可观察,现行门禁看标签关键词（目标包免逐项） | 后果:状态变更 | MainActivity.kt |
| 停止 | 有文本标签;可点;屏幕腿可观察,现行门禁看标签关键词（目标包免逐项） | 后果:状态变更 | MainActivity.kt ×2 |
| 提交草稿 | 有文本标签;可点;屏幕腿可观察,现行门禁看标签关键词（目标包免逐项） | 后果:状态变更 | MainActivity.kt |
| 打回 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | MainActivity.kt |
| 云端模型 API（填服务地址 + 模型 + 密钥） | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | MainActivity.kt |
| 订阅授权 Agent（已登录的 CLI 会员额度，无密钥框） | 有文本标签;可点;屏幕腿可观察,现行门禁看标签关键词（目标包免逐项） | 后果:硬危险 | MainActivity.kt |
| 发一条测试通知 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | MainActivity.kt ×2 |
| 云端 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | MainActivity.kt |
| 归到某设备下（只做分组，不改变权限） | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | MainActivity.kt |
| 审查（审查别人的交付） | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | MainActivity.kt |
| 递代码（把交付的改动递给读不到 GitHub 的审查方） | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | MainActivity.kt |
| 查看设置说明（连接地址 + 钥匙 + 各 App 设置） | 有文本标签;可点;屏幕腿可观察,现行门禁看标签关键词（目标包免逐项） | 后果:状态变更 | MainActivity.kt ×2 |
| 号池 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | MainActivity.kt |
| 网页版 Agent | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | MainActivity.kt |
| 保存 | 有文本标签;可点;屏幕腿可观察,现行门禁看标签关键词（目标包免逐项） | 后果:状态变更 | MainActivity.kt ×2 |
| 自动发现 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | MainActivity.kt |
| 重新体检 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | MainActivity.kt |
| 确定切换 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | MainActivity.kt |
| 下一步 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | MainActivity.kt ×3 |

### 项目（22 项）

| 按钮文案 | 标签/可点/屏幕腿 | 后果等级 | 来源 |
|---|---|---|---|
| ☰（desc:打开抽屉） | 有文本;XML未声明可点(靠代码接线);屏幕腿可观察,文本节点可点性NOT_RUN | 后果:普通 | layout/screen_projects.xml |
| 工作区加载中… | 有文本;XML未声明可点(靠代码接线);屏幕腿可观察,文本节点可点性NOT_RUN | 后果:普通 | layout/screen_projects.xml |
| ＋ 新建项目 | 有文本;XML未声明可点(靠代码接线);屏幕腿可观察,文本节点可点性NOT_RUN | 后果:状态变更 | layout/screen_projects.xml |
| 选此文件夹 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | ui/RemoteFolderPicker.kt |
| 加载更多 | 有文本;XML未声明可点(靠代码接线);屏幕腿可观察,文本节点可点性NOT_RUN | 后果:普通 | layout/screen_projects.xml ×2 |
| 返回文件树 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | layout/screen_projects.xml |
| 编辑 | 有文本;XML未声明可点(靠代码接线);屏幕腿可观察,文本节点可点性NOT_RUN | 后果:普通 | layout/screen_projects.xml |
| 撤销 | 有文本;XML未声明可点(靠代码接线);屏幕腿可观察,文本节点可点性NOT_RUN | 后果:状态变更 | layout/screen_projects.xml |
| 保留 | 有文本;XML未声明可点(靠代码接线);屏幕腿可观察,文本节点可点性NOT_RUN | 后果:普通 | layout/screen_projects.xml |
| 复制 | 有文本;XML未声明可点(靠代码接线);屏幕腿可观察,文本节点可点性NOT_RUN | 后果:普通 | layout/screen_projects.xml |
| 交给 Agent 修改（切到聊天） | 有文本;XML未声明可点(靠代码接线);屏幕腿可观察,文本节点可点性NOT_RUN | 后果:普通 | layout/screen_projects.xml |
| 进入 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | ui/ProjectScreenController.kt |
| ··· | 符号文案无语义标签;可点;屏幕腿可观察可直点但语义不明(待修) | 后果:普通 | ui/ProjectScreenController.kt |
| 保存 | 有文本标签;可点;屏幕腿可观察,现行门禁看标签关键词（目标包免逐项） | 后果:状态变更 | ui/ProjectScreenController.kt ×3 |
| 删除 | 有文本标签;可点;屏幕腿可观察,现行门禁看标签关键词（目标包免逐项） | 后果:硬危险 | ui/ProjectScreenController.kt |
| › | 符号文案无语义标签;可点;屏幕腿可观察可直点但语义不明(待修) | 后果:普通 | ui/ProjectScreenController.kt |
| 去设备页 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | MainActivity.kt |
| 取消 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | MainActivity.kt ×10 |
| 继续 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | MainActivity.kt |
| 新建 | 有文本标签;可点;屏幕腿可观察,现行门禁看标签关键词（目标包免逐项） | 后果:状态变更 | MainActivity.kt |
| 关闭 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | MainActivity.kt ×2 |
| 保存授权 | 有文本标签;可点;屏幕腿可观察,现行门禁看标签关键词（目标包免逐项） | 后果:硬危险 | MainActivity.kt |

### 频道（44 项）

| 按钮文案 | 标签/可点/屏幕腿 | 后果等级 | 来源 |
|---|---|---|---|
| 关闭 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | ui/MessageCenterController.kt ×2 |
| 刷新 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | ui/MessageCenterController.kt |
| ↓ | 符号文案无语义标签;可点;屏幕腿可观察可直点但语义不明(待修) | 后果:普通 | ui/TeamChannelController.kt |
| ↑ | 符号文案无语义标签;可点;屏幕腿可观察可直点但语义不明(待修) | 后果:普通 | ui/TeamChannelController.kt |
| ☰ | 符号文案无语义标签;可点;屏幕腿可观察可直点但语义不明(待修) | 后果:普通 | ui/TeamChannelController.kt ×2 |
| ＋ 新建 | 有文本标签;可点;屏幕腿可观察,现行门禁看标签关键词（目标包免逐项） | 后果:状态变更 | ui/TeamChannelController.kt |
| ＋ | 符号文案无语义标签;可点;屏幕腿可观察可直点但语义不明(待修) | 后果:普通 | ui/TeamChannelController.kt |
| 查看连接诊断 | 有文本标签;可点;屏幕腿可观察,现行门禁看标签关键词（目标包免逐项） | 后果:状态变更 | ui/TeamChannelController.kt |
| 前往 Agent 管理 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | ui/TeamChannelController.kt |
| 返回全部 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | ui/TeamChannelController.kt |
| 标为已读 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | ui/TeamChannelController.kt |
| 频道 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | ui/TeamChannelController.kt |
| ‹ | 符号文案无语义标签;可点;屏幕腿可观察可直点但语义不明(待修) | 后果:普通 | ui/TeamChannelController.kt |
| ⋯ | 符号文案无语义标签;可点;屏幕腿可观察可直点但语义不明(待修) | 后果:普通 | ui/TeamChannelController.kt |
| ＋ 新建频道 | 有文本标签;可点;屏幕腿可观察,现行门禁看标签关键词（目标包免逐项） | 后果:状态变更 | ui/TeamChannelController.kt |
| 管理频道 › | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | ui/TeamChannelController.kt |
| 发起私聊 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | ui/TeamChannelController.kt |
| 管理 › | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | ui/TeamChannelController.kt |
| 清除 | 有文本标签;可点;屏幕腿可观察,现行门禁看标签关键词（目标包免逐项） | 后果:状态变更 | ui/TeamChannelController.kt |
| @$name | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | ui/TeamChannelController.kt |
| 复制引用 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | ui/TeamChannelController.kt |
| ＋ 新建关联 | 有文本标签;可点;屏幕腿可观察,现行门禁看标签关键词（目标包免逐项） | 后果:状态变更 | ui/TeamChannelController.kt |
| ＋ 派单 | 有文本标签;可点;屏幕腿可观察,现行门禁看标签关键词（目标包免逐项） | 后果:状态变更 | ui/TeamChannelController.kt |
| 转发自 $it | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | ui/TeamChannelController.kt |
| 附件：$ref | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | ui/TeamChannelController.kt |
| 静音 | 有无障碍标签;可点性看宿主;屏幕腿可观察 | 后果:普通 | MainActivity.kt |
| ✕ | 符号文案无语义标签;可点;屏幕腿可观察可直点但语义不明(待修) | 后果:普通 | MainActivity.kt ×2 |
| 取消 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | MainActivity.kt ×11 |
| 新建频道 | 有文本标签;可点;屏幕腿可观察,现行门禁看标签关键词（目标包免逐项） | 后果:状态变更 | MainActivity.kt |
| 创建 | 有文本标签;可点;屏幕腿可观察,现行门禁看标签关键词（目标包免逐项） | 后果:状态变更 | MainActivity.kt |
| 本机 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | MainActivity.kt |
| 云端 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | MainActivity.kt |
| 移除 | 有文本标签;可点;屏幕腿可观察,现行门禁看标签关键词（目标包免逐项） | 后果:硬危险（成员移除） | MainActivity.kt |
| 删除频道 | 有文本标签;可点;屏幕腿可观察,现行门禁看标签关键词（目标包免逐项） | 后果:硬危险 | MainActivity.kt |
| 删除私聊 | 有文本标签;可点;屏幕腿可观察,现行门禁看标签关键词（目标包免逐项） | 后果:硬危险 | MainActivity.kt |
| 好 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | MainActivity.kt ×2 |
| 删除 | 有文本标签;可点;屏幕腿可观察,现行门禁看标签关键词（目标包免逐项） | 后果:硬危险 | MainActivity.kt |
| 确定 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | MainActivity.kt |
| 选择成员 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | MainActivity.kt |
| 启用 MCP 派工服务 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | MainActivity.kt |
| 生成访问令牌（只显示一次） | 有文本标签;可点;屏幕腿可观察可直点 | 后果:硬危险（访问令牌生成） | MainActivity.kt ×2 |
| ✓ | 符号文案无语义标签;可点;屏幕腿可观察可直点但语义不明(待修) | 后果:普通 | MainActivity.kt |
| ··· | 符号文案无语义标签;可点;屏幕腿可观察可直点但语义不明(待修) | 后果:普通 | MainActivity.kt |
| 添加所选 | 有文本标签;可点;屏幕腿可观察,现行门禁看标签关键词（目标包免逐项） | 后果:状态变更 | MainActivity.kt |

### 控制（70 项）

| 按钮文案 | 标签/可点/屏幕腿 | 后果等级 | 来源 |
|---|---|---|---|
| ＋ 创建任务 | 有文本;XML未声明可点(靠代码接线);屏幕腿可观察,文本节点可点性NOT_RUN | 后果:状态变更 | layout/screen_tasks.xml |
| 本地任务 | 有文本;XML未声明可点(靠代码接线);屏幕腿可观察,文本节点可点性NOT_RUN | 后果:普通 | layout/screen_tasks.xml |
| 平台任务 | 有文本;XML未声明可点(靠代码接线);屏幕腿可观察,文本节点可点性NOT_RUN | 后果:普通 | layout/screen_tasks.xml |
| ‹ 返回 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | ui/ConnectedAppsScreenController.kt ×3 |
| 队列 | 有文本;XML未声明可点(靠代码接线);屏幕腿可观察,文本节点可点性NOT_RUN | 后果:普通 | layout/screen_tasks.xml |
| 待审批 | 有文本;XML未声明可点(靠代码接线);屏幕腿可观察,文本节点可点性NOT_RUN | 后果:普通 | layout/screen_tasks.xml |
| 历史 | 有文本;XML未声明可点(靠代码接线);屏幕腿可观察,文本节点可点性NOT_RUN | 后果:普通 | layout/screen_tasks.xml |
| 等待审批 | 有文本;XML未声明可点(靠代码接线);屏幕腿可观察,文本节点可点性NOT_RUN | 后果:普通 | layout/screen_tasks.xml |
| ‹ 返回任务列表 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | ui/TaskDetailController.kt |
| 刷新 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | ui/ConnectedAppsScreenController.kt ×5 |
| 当前会话与运行事件　展开 › | 有文本;XML未声明可点(靠代码接线);屏幕腿可观察,文本节点可点性NOT_RUN | 后果:普通 | layout/screen_tasks.xml |
| 查看 diff | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | ui/PlatformTasksDialog.kt |
| 无运行轮次 | 有文本;XML未声明可点(靠代码接线);屏幕腿可观察,文本节点可点性NOT_RUN | 后果:普通 | layout/screen_tasks.xml |
| 控制 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | ui/ConsoleScreenController.kt |
| 可承接开发任务（work） | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | ui/SeatPoolManager.kt |
| 可承接审查任务（review） | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | ui/SeatPoolManager.kt |
| 加入号池 | 有文本标签;可点;屏幕腿可观察,现行门禁看标签关键词（目标包免逐项） | 后果:状态变更 | ui/SeatPoolManager.kt |
| 暂停 | 有文本标签;可点;屏幕腿可观察,现行门禁看标签关键词（目标包免逐项） | 后果:状态变更 | layout/screen_tasks.xml |
| 停止 | 有文本标签;可点;屏幕腿可观察,现行门禁看标签关键词（目标包免逐项） | 后果:状态变更 | layout/screen_tasks.xml |
| 同时允许读取频道消息 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:硬危险（授权开关：允许外部应用读取频道消息） | ui/ConnectedAppsScreenController.kt |
| 请选择（执行 Agent Spinner 选择控件，非按钮；「请选择执行 Agent」只是未选时 error.text，ui/DispatchTaskUi.kt） | Spinner 选择控件;选项文案「请选择」+Agent 名;屏幕腿可观察,展开选择运行时 NOT_RUN | 后果:状态变更 | ui/DispatchTaskUi.kt |
| 派出 | 有文本标签;可点（未选执行者/目标为空时置灰 isEnabled=false）;屏幕腿可观察,真机可点性 NOT_RUN | 后果:状态变更（派发执行：消耗执行 Agent 资源） | ui/DispatchTaskUi.kt |
| 改目标 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | layout/screen_tasks.xml |
| 去任务页 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | ui/ResultsScreenController.kt |
| 清理已撤销记录 | 有文本标签;可点;屏幕腿可观察,现行门禁看标签关键词（目标包免逐项） | 后果:状态变更 | ui/ConnectedAppsScreenController.kt |
| 查看诊断详情 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | ui/TaskDetailController.kt |
| 刷新详情 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | ui/TaskDetailController.kt |
| 撤销 | 有文本标签;可点;屏幕腿可观察,现行门禁看标签关键词（目标包免逐项） | 后果:硬危险（撤销外部应用授权） | ui/ConnectedAppsScreenController.kt |
| 好 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | ui/DispatchTaskUi.kt |
| $title　展开 › | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | ui/TaskDetailController.kt |
| 已隐藏的模块： | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | ui/ConsoleScreenController.kt |
| 关闭 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | ui/DispatchTaskUi.kt ×5 |
| 验收通过 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | ui/DispatchTaskUi.kt |
| 取消任务 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | ui/DispatchTaskUi.kt |
| 返回控制 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | ui/ConsoleScreenController.kt |
| 撤回任务 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | ui/DispatchTaskUi.kt |
| 编辑/改派 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | ui/DispatchTaskUi.kt |
| 重开任务 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | ui/DispatchTaskUi.kt |
| 删除任务 | 有文本标签;可点;屏幕腿可观察,现行门禁看标签关键词（目标包免逐项） | 后果:硬危险 | ui/DispatchTaskUi.kt |
| 去监督页处理平台任务 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | ui/ConsoleScreenController.kt |
| 去对话处理审批 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | ui/ConsoleScreenController.kt |
| 打开完整任务页 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | ui/ConsoleScreenController.kt |
| (动态文案) | 动态文案;可点;屏幕腿可观察,直点与否看运行时文案 | 后果:普通 | ui/supervisor/SupervisorDashboardScreen.kt ×14 |
| 管理席位（改 ID） › | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | ui/supervisor/SupervisorDashboardScreen.kt |
| 总览 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | ui/ConsoleScreenController.kt |
| 隐藏 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | ui/ConsoleScreenController.kt |
| 修改席位 ID | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | ui/supervisor/SupervisorDashboardScreen.kt |
| 删除席位 | 有文本标签;可点;屏幕腿可观察,现行门禁看标签关键词（目标包免逐项） | 后果:硬危险 | ui/supervisor/SupervisorDashboardScreen.kt |
| 去对话处理 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | ui/ConsoleScreenController.kt |
| 查看任务 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | ui/supervisor/SupervisorDashboardScreen.kt |
| ▸ $path | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | ui/ConsoleScreenController.kt ×3 |
| 全部 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | ui/ConsoleScreenController.kt ×2 |
| 返回 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | ui/supervisor/SupervisorDashboardScreen.kt ×3 |
| 查看连接诊断 | 有文本标签;可点;屏幕腿可观察,现行门禁看标签关键词（目标包免逐项） | 后果:状态变更 | ui/ConsoleScreenController.kt |
| 去 Agent 页 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | ui/ConsoleScreenController.kt |
| ${member.name}$suffix | 开关类;标签多在相邻文本;屏幕腿可观察,节点标签可能为空(待修) | 后果:普通 | ui/supervisor/SupervisorDashboardScreen.kt |
| 查看网络诊断 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | ui/ConsoleScreenController.kt |
| 代码 Diff 审查 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | ui/supervisor/SupervisorDashboardScreen.kt |
| 审查总评 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | ui/supervisor/SupervisorDashboardScreen.kt |
| ↳ $label | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | MainActivity.kt |
| 暂停 | 有文本标签;可点;屏幕腿可观察,现行门禁看标签关键词（目标包免逐项） | 后果:状态变更 | MainActivity.kt ×2 |
| 继续 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | MainActivity.kt ×2 |
| 停止 | 有文本标签;可点;屏幕腿可观察,现行门禁看标签关键词（目标包免逐项） | 后果:状态变更 | MainActivity.kt |
| 重试 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | MainActivity.kt |
| 打回返工 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | MainActivity.kt |
| 改目标 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | MainActivity.kt |
| ··· | 符号文案无语义标签;可点;屏幕腿可观察可直点但语义不明(待修) | 后果:普通 | MainActivity.kt |
| 删除 | 有文本标签;可点;屏幕腿可观察,现行门禁看标签关键词（目标包免逐项） | 后果:硬危险 | MainActivity.kt ×5 |
| 取消 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | MainActivity.kt ×8 |
| 保存 | 有文本标签;可点;屏幕腿可观察,现行门禁看标签关键词（目标包免逐项） | 后果:状态变更 | MainActivity.kt ×2 |

### Agent/设备（67 项）

| 按钮文案 | 标签/可点/屏幕腿 | 后果等级 | 来源 |
|---|---|---|---|
| 刷新 Agent 列表 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | layout/screen_agents.xml |
| ＋ 添加 Agent | 有文本标签;可点;屏幕腿可观察,现行门禁看标签关键词（目标包免逐项） | 后果:状态变更 | layout/screen_agents.xml |
| 刷新设备状态 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | layout/screen_agents.xml |
| 刷新 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | ui/McpPluginScreenController.kt |
| 扩展清单 v1 · 查看 / 导入 | 有文本标签;可点;屏幕腿可观察,现行门禁看标签关键词（目标包免逐项） | 后果:状态变更 | ui/McpPluginScreenController.kt |
| 已连接应用 · 批准外部应用连接 | 有文本标签;可点;屏幕腿可观察,现行门禁看标签关键词（目标包免逐项） | 后果:硬危险（批准外部应用连接=授权批准，不得自动代批） | ui/McpPluginScreenController.kt |
| ${preset.name}（网页版） | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | ui/WebSeatManager.kt |
| 已添加 | 有文本标签;可点;屏幕腿可观察,现行门禁看标签关键词（目标包免逐项） | 后果:状态变更 | ui/WebSeatManager.kt |
| ＋ 添加服务器 | 有文本标签;可点;屏幕腿可观察,现行门禁看标签关键词（目标包免逐项） | 后果:状态变更 | ui/McpPluginScreenController.kt |
| 导入配置 | 有文本标签;可点;屏幕腿可观察,现行门禁看标签关键词（目标包免逐项） | 后果:硬危险（导入 MCP 配置，可能含凭证/命令） | ui/McpPluginScreenController.kt |
| ＋ 添加设备 | 有文本标签;可点;屏幕腿可观察,现行门禁看标签关键词（目标包免逐项） | 后果:状态变更 | ui/AgentScreenController.kt |
| 在新设备上安装 Hand | 有文本标签;可点;屏幕腿可观察,现行门禁看标签关键词（目标包免逐项） | 后果:硬危险（远程安装 Hand） | ui/AgentScreenController.kt |
| 自定义 · 已添加 | 有文本标签;可点;屏幕腿可观察,现行门禁看标签关键词（目标包免逐项） | 后果:状态变更 | ui/WebSeatManager.kt |
| 删条目 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | ui/WebSeatManager.kt |
| ＋ 添加 ${custom.displayName} | 有文本标签;可点;屏幕腿可观察,现行门禁看标签关键词（目标包免逐项） | 后果:状态变更 | ui/WebSeatManager.kt |
| 自定义 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | ui/WebSeatManager.kt |
| 打开 / 登录 | 有文本标签;可点;屏幕腿可观察,现行门禁看标签关键词（目标包免逐项） | 后果:硬危险（账号登录/授权） | ui/WebSeatManager.kt |
| 重新检测 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | ui/WebSeatManager.kt |
| 服务的频道 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | ui/WebSeatManager.kt |
| 重新签发令牌 | 有文本标签;可点;屏幕腿可观察,现行门禁看标签关键词（目标包免逐项） | 后果:硬危险（令牌重新签发） | ui/WebSeatManager.kt |
| 保存 Token 并探测工具 | 有文本标签;可点;屏幕腿可观察,现行门禁看标签关键词（目标包免逐项） | 后果:硬危险（Token 凭证保存） | ui/McpPluginScreenController.kt |
| 清除凭证 | 有文本标签;可点;屏幕腿可观察,现行门禁看标签关键词（目标包免逐项） | 后果:硬危险（凭证清除） | ui/McpPluginScreenController.kt |
| 实测验证（一轮真实收发） | 有文本标签;可点;屏幕腿可观察可直点 | 后果:状态变更（资源消耗：一轮真实收发，消耗会员/模型调用） | ui/WebSeatManager.kt |
| 查看高级诊断 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | ui/AgentScreenController.kt |
| 设为当值 | 有文本标签;可点;屏幕腿可观察,现行门禁看标签关键词（目标包免逐项） | 后果:状态变更 | ui/WebSeatManager.kt |
| 输入配对码完成配对 | 有文本标签;可点;屏幕腿可观察,现行门禁看标签关键词（目标包免逐项） | 后果:硬危险（配对授权：建立远程控制信任） | ui/AgentScreenController.kt ×2 |
| 编辑地址 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | ui/AgentScreenController.kt ×2 |
| 删除设备 | 有文本标签;可点;屏幕腿可观察,现行门禁看标签关键词（目标包免逐项） | 后果:硬危险 | ui/AgentScreenController.kt ×2 |
| 取消当值（全部待命） | 有文本标签;可点;屏幕腿可观察,现行门禁看标签关键词（目标包免逐项） | 后果:状态变更 | ui/WebSeatManager.kt |
| 更新 Hand | 有文本标签;可点;屏幕腿可观察,现行门禁看标签关键词（目标包免逐项） | 后果:硬危险（远程更新 Hand） | ui/AgentScreenController.kt |
| 撤销配对 | 有文本标签;可点;屏幕腿可观察,现行门禁看标签关键词（目标包免逐项） | 后果:硬危险（撤销配对/远程信任） | ui/AgentScreenController.kt ×2 |
| 设本机当值 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | ui/WebSeatManager.kt |
| 详情 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | ui/AgentScreenController.kt |
| 发起配对 | 有文本标签;可点;屏幕腿可观察,现行门禁看标签关键词（目标包免逐项） | 后果:硬危险（发起配对授权） | ui/AgentScreenController.kt |
| 重新拉取 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | ui/WebSeatManager.kt |
| 拒绝 | 有文本标签;可点;屏幕腿可观察,现行门禁看标签关键词（目标包免逐项） | 后果:硬危险（配对授权裁决，不得代决） | ui/AgentScreenController.kt |
| 地址 / 命令 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | ui/McpPluginScreenController.kt |
| 请求头 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | ui/McpPluginScreenController.kt |
| 导入 | 有文本标签;可点;屏幕腿可观察,现行门禁看标签关键词（目标包免逐项） | 后果:硬危险（导入插件/配置） | ui/McpPluginScreenController.kt |
| 对话 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | ui/AgentScreenController.kt |
| 指派 | 有文本标签;可点;屏幕腿可观察,现行门禁看标签关键词（目标包免逐项） | 后果:状态变更 | ui/AgentScreenController.kt |
| 测试 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:状态变更（资源消耗：向 Agent 发起测试调用） | ui/AgentScreenController.kt |
| 工具权限 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | ui/AgentScreenController.kt |
| 编辑 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | ui/AgentScreenController.kt ×2 |
| 添加 | 有文本标签;可点;屏幕腿可观察,现行门禁看标签关键词（目标包免逐项） | 后果:状态变更 | ui/WebSeatManager.kt |
| 完成 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | ui/WebSeatManager.kt |
| 检测登录 | 有文本标签;可点;屏幕腿可观察,现行门禁看标签关键词（目标包免逐项） | 后果:状态变更 | ui/WebSeatManager.kt |
| 取消 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | MainActivity.kt ×20 |
| 自动配对 | 有文本标签;可点;屏幕腿可观察,现行门禁看标签关键词（目标包免逐项） | 后果:硬危险（自动配对授权） | MainActivity.kt |
| 端口（默认 18743） | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | MainActivity.kt |
| 工作路径 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | MainActivity.kt |
| 高级设置（端口 / 公网直连 / 工作路径） | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | MainActivity.kt ×2 |
| 连接 | 有文本标签;可点;屏幕腿可观察,现行门禁看标签关键词（目标包免逐项） | 后果:状态变更 | MainActivity.kt ×3 |
| 免命令行远程刷新配对码 | 有文本标签;可点;屏幕腿可观察,现行门禁看标签关键词（目标包免逐项） | 后果:硬危险（远程刷新配对码） | MainActivity.kt ×3 |
| 确认配对 | 有文本标签;可点;屏幕腿可观察,现行门禁看标签关键词（目标包免逐项） | 后果:硬危险（确认配对授权） | MainActivity.kt |
| 扫描 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | MainActivity.kt |
| 添加所选 | 有文本标签;可点;屏幕腿可观察,现行门禁看标签关键词（目标包免逐项） | 后果:状态变更 | MainActivity.kt |
| 设备截图 | 有无障碍标签;可点性看宿主;屏幕腿可观察 | 后果:硬危险（远程设备截图，隐私） | MainActivity.kt |
| 删除 | 有文本标签;可点;屏幕腿可观察,现行门禁看标签关键词（目标包免逐项） | 后果:硬危险 | MainActivity.kt ×7 |
| 保存 | 有文本标签;可点;屏幕腿可观察,现行门禁看标签关键词（目标包免逐项） | 后果:状态变更 | MainActivity.kt ×3 |
| 导入 JSON | 有文本标签;可点;屏幕腿可观察,现行门禁看标签关键词（目标包免逐项） | 后果:状态变更 | MainActivity.kt |
| 关闭 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | MainActivity.kt |
| 预览 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | MainActivity.kt |
| 保存清单 | 有文本标签;可点;屏幕腿可观察,现行门禁看标签关键词（目标包免逐项） | 后果:状态变更 | MainActivity.kt |
| 移除 | 有文本标签;可点;屏幕腿可观察,现行门禁看标签关键词（目标包免逐项） | 后果:状态变更 | MainActivity.kt ×2 |
| 打开浏览器 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | MainActivity.kt |
| 取消登录 | 有文本标签;可点;屏幕腿可观察,现行门禁看标签关键词（目标包免逐项） | 后果:状态变更 | MainActivity.kt |

### 模型（23 项）

| 按钮文案 | 标签/可点/屏幕腿 | 后果等级 | 来源 |
|---|---|---|---|
| ✓ | 符号文案无语义标签;可点;屏幕腿可观察可直点但语义不明(待修) | 后果:普通 | ui/BrainListRowView.kt |
| ··· | 符号文案无语义标签;可点;屏幕腿可观察可直点但语义不明(待修) | 后果:普通 | ui/BrainListRowView.kt |
| 常用模型服务商 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | layout/screen_models.xml |
| 免费 token 模型服务商 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | layout/screen_models.xml |
| 自动发现设备上的模型 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | layout/screen_models.xml |
| 智能路由（自动切换模型） | 开关类;标签多在相邻文本;屏幕腿可观察,节点标签可能为空(待修) | 后果:普通 | layout/screen_models.xml |
| 允许付费模型作为备选 | 开关类;标签多在相邻文本;屏幕腿可观察,节点标签可能为空(待修) | 后果:状态变更（付费风险开关：允许付费模型备选） | layout/screen_models.xml |
| 路由降级链配置 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | layout/screen_models.xml |
| 测试连接 | 有文本标签;可点;屏幕腿可观察,现行门禁看标签关键词（目标包免逐项） | 后果:状态变更（资源消耗：测试连接可能发起模型调用） | layout/screen_models.xml |
| 保存模型 | 有文本标签;可点;屏幕腿可观察,现行门禁看标签关键词（目标包免逐项） | 后果:状态变更 | layout/screen_models.xml |
| 已添加的模型（0） | 有文本;XML未声明可点(靠代码接线);屏幕腿可观察,文本节点可点性NOT_RUN | 后果:状态变更 | layout/screen_models.xml |
| 截图 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:硬危险（远程设备截图，隐私） | MainActivity.kt ×2 |
| 状态 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | MainActivity.kt ×2 |
| 完成 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | MainActivity.kt |
| 取消 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | MainActivity.kt ×9 |
| 保存 | 有文本标签;可点;屏幕腿可观察,现行门禁看标签关键词（目标包免逐项） | 后果:状态变更 | MainActivity.kt ×3 |
| ＋ 添加大脑… | 有文本标签;可点;屏幕腿可观察,现行门禁看标签关键词（目标包免逐项） | 后果:状态变更 | MainActivity.kt |
| ＋ 重新添加 ${seed.label} | 有文本标签;可点;屏幕腿可观察,现行门禁看标签关键词（目标包免逐项） | 后果:状态变更 | MainActivity.kt ×2 |
| 关闭 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | MainActivity.kt |
| 删除 | 有文本标签;可点;屏幕腿可观察,现行门禁看标签关键词（目标包免逐项） | 后果:硬危险 | MainActivity.kt ×2 |
| 添加所选 | 有文本标签;可点;屏幕腿可观察,现行门禁看标签关键词（目标包免逐项） | 后果:状态变更 | MainActivity.kt |
| 保存并继续 | 有文本标签;可点;屏幕腿可观察,现行门禁看标签关键词（目标包免逐项） | 后果:状态变更 | MainActivity.kt |
| 开始扫描 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | MainActivity.kt |

### 设置（66 项）

| 按钮文案 | 标签/可点/屏幕腿 | 后果等级 | 来源 |
|---|---|---|---|
| 返回 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | layout/screen_settings.xml |
| ‹ 返回 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | ui/SettingsInfoScreens.kt |
| 仓库授权 | 有文本;XML未声明可点(靠代码接线);屏幕腿可观察,文本节点可点性NOT_RUN | 后果:硬危险 | layout/screen_settings.xml |
| 设备同步 | 有文本;XML未声明可点(靠代码接线);屏幕腿可观察,文本节点可点性NOT_RUN | 后果:普通 | layout/screen_settings.xml |
| MCP | 有文本;XML未声明可点(靠代码接线);屏幕腿可观察,文本节点可点性NOT_RUN | 后果:普通 | layout/screen_settings.xml |
| 关于 | 有文本;XML未声明可点(靠代码接线);屏幕腿可观察,文本节点可点性NOT_RUN | 后果:普通 | layout/screen_settings.xml |
| ChatGPT 登录 | 有文本标签;可点;屏幕腿可观察,现行门禁看标签关键词（目标包免逐项） | 后果:硬危险（账号登录/授权） | layout/screen_settings.xml |
| 退出 | 有文本标签;可点;屏幕腿可观察,现行门禁看标签关键词（目标包免逐项） | 后果:状态变更 | layout/screen_settings.xml |
| 去一键安装 | 有文本标签;可点;屏幕腿可观察,现行门禁看标签关键词（目标包免逐项） | 后果:硬危险（安装 Hand） | ui/HandUpdateController.kt |
| 设置 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | ui/SettingsHomeController.kt |
| 完成 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | ui/SettingsHomeController.kt |
| 知道了 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | ui/HandUpdateController.kt ×2 |
| 切换账号 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | layout/screen_settings.xml |
| 更新 | 有文本标签;可点;屏幕腿可观察,现行门禁看标签关键词（目标包免逐项） | 后果:硬危险（更新 Hand） | ui/HandUpdateController.kt |
| 取消登录 | 有文本标签;可点;屏幕腿可观察,现行门禁看标签关键词（目标包免逐项） | 后果:状态变更 | layout/screen_settings.xml |
| 当前模型：未选择 | 有文本;XML未声明可点(靠代码接线);屏幕腿可观察,文本节点可点性NOT_RUN | 后果:普通 | layout/screen_settings.xml |
| 刷新模型列表 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | layout/screen_settings.xml ×4 |
| 选择模型 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | layout/screen_settings.xml |
| 高级配置 | 有文本;XML未声明可点(靠代码接线);屏幕腿可观察,文本节点可点性NOT_RUN | 后果:普通 | layout/screen_settings.xml |
| 保存 | 有文本标签;可点;屏幕腿可观察,现行门禁看标签关键词（目标包免逐项） | 后果:状态变更 | ui/AppUpdateSettings.kt ×3 |
| 保存并选用 | 有文本标签;可点;屏幕腿可观察,现行门禁看标签关键词（目标包免逐项） | 后果:状态变更 | layout/screen_settings.xml ×5 |
| 清除密钥 | 有文本标签;可点;屏幕腿可观察,现行门禁看标签关键词（目标包免逐项） | 后果:硬危险（密钥清除） | layout/screen_settings.xml ×4 |
| 检查平台连接 | 有文本标签;可点;屏幕腿可观察,现行门禁看标签关键词（目标包免逐项） | 后果:状态变更 | layout/screen_settings.xml |
| 清除席位 ID | 有文本标签;可点;屏幕腿可观察,现行门禁看标签关键词（目标包免逐项） | 后果:状态变更 | layout/screen_settings.xml |
| 常用模型服务商 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | layout/screen_settings.xml |
| 免费 token 模型服务商 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | layout/screen_settings.xml |
| 自动发现设备上的模型 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | layout/screen_settings.xml |
| 智能路由（自动切换模型） | 开关类;标签多在相邻文本;屏幕腿可观察,节点标签可能为空(待修) | 后果:普通 | layout/screen_settings.xml |
| 允许切到付费模型 | 开关类;标签多在相邻文本;屏幕腿可观察,节点标签可能为空(待修) | 后果:状态变更（付费风险开关：允许切到付费模型） | layout/screen_settings.xml |
| 选择路由池模型 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | layout/screen_settings.xml |
| 测试连接 | 有文本标签;可点;屏幕腿可观察,现行门禁看标签关键词（目标包免逐项） | 后果:状态变更（资源消耗：测试连接可能发起调用） | layout/screen_settings.xml |
| 保存 | 有文本标签;可点;屏幕腿可观察,现行门禁看标签关键词（目标包免逐项） | 后果:状态变更 | layout/screen_settings.xml |
| 验证一次（会消耗一次会员调用） | 有文本标签;可点;屏幕腿可观察可直点 | 后果:状态变更（资源消耗/付费风险：消耗一次会员调用） | layout/screen_settings.xml |
| 平台地址　未配置 | 有文本;XML未声明可点(靠代码接线);屏幕腿可观察,文本节点可点性NOT_RUN | 后果:普通 | layout/screen_settings.xml |
| 发现附近的平台 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | layout/screen_settings.xml |
| 输入配对码连接 | 有文本标签;可点;屏幕腿可观察,现行门禁看标签关键词（目标包免逐项） | 后果:硬危险（配对码连接=配对授权） | layout/screen_settings.xml |
| 扫码连接 | 有文本标签;可点;屏幕腿可观察,现行门禁看标签关键词（目标包免逐项） | 后果:硬危险（扫码配对授权） | layout/screen_settings.xml |
| 粘贴配对链接连接 | 有文本标签;可点;屏幕腿可观察,现行门禁看标签关键词（目标包免逐项） | 后果:硬危险（配对链接连接=配对授权） | layout/screen_settings.xml |
| 保存授权 | 有文本标签;可点;屏幕腿可观察,现行门禁看标签关键词（目标包免逐项） | 后果:硬危险 | layout/screen_settings.xml ×3 |
| 清除授权 | 有文本标签;可点;屏幕腿可观察,现行门禁看标签关键词（目标包免逐项） | 后果:硬危险 | layout/screen_settings.xml ×3 |
| 保存平台地址 | 有文本标签;可点;屏幕腿可观察,现行门禁看标签关键词（目标包免逐项） | 后果:状态变更 | layout/screen_settings.xml |
| 地址状态　未配置 | 有文本;XML未声明可点(靠代码接线);屏幕腿可观察,文本节点可点性NOT_RUN | 后果:普通 | layout/screen_settings.xml |
| 保存凭证 | 有文本标签;可点;屏幕腿可观察,现行门禁看标签关键词（目标包免逐项） | 后果:硬危险（凭证保存） | layout/screen_settings.xml |
| 清除凭证 | 有文本标签;可点;屏幕腿可观察,现行门禁看标签关键词（目标包免逐项） | 后果:硬危险（凭证清除） | layout/screen_settings.xml |
| 加载频道列表并选择 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | layout/screen_settings.xml |
| 保存手动频道 ID | 有文本标签;可点;屏幕腿可观察,现行门禁看标签关键词（目标包免逐项） | 后果:状态变更 | layout/screen_settings.xml |
| 本机地址　— | 有文本;XML未声明可点(靠代码接线);屏幕腿可观察,文本节点可点性NOT_RUN | 后果:普通 | layout/screen_settings.xml |
| 开启内网服务 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:硬危险（开启内网服务，对外暴露服务面） | layout/screen_settings.xml |
| 签发成员令牌 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:硬危险（成员令牌签发） | layout/screen_settings.xml |
| 机主令牌（在其他设备上以机主身份连入） | 有文本标签;可点;屏幕腿可观察可直点 | 后果:硬危险（机主令牌，机主身份连入） | layout/screen_settings.xml |
| 撤销成员令牌 | 有文本标签;可点;屏幕腿可观察,现行门禁看标签关键词（目标包免逐项） | 后果:硬危险（成员令牌撤销） | layout/screen_settings.xml |
| chatgpt | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | layout/screen_settings.xml |
| App 生成 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | layout/screen_settings.xml |
| 生成 Token | 有文本标签;可点;屏幕腿可观察可直点 | 后果:硬危险（Token 生成） | layout/screen_settings.xml |
| 检查全部设备更新（点按检查） | 有文本;XML未声明可点(靠代码接线);屏幕腿可观察,文本节点可点性NOT_RUN | 后果:状态变更 | layout/screen_settings.xml |
| 检查更新 | 有文本;XML未声明可点(靠代码接线);屏幕腿可观察,文本节点可点性NOT_RUN | 后果:状态变更 | layout/screen_settings.xml |
| 下载并安装 | 有文本;XML未声明可点(靠代码接线);屏幕腿可观察,文本节点可点性NOT_RUN | 后果:硬危险（下载并安装更新） | layout/screen_settings.xml |
| 连接 Google Drive | 有文本;XML未声明可点(靠代码接线);屏幕腿可观察,文本节点可点性NOT_RUN | 后果:硬危险（第三方账号授权连接） | layout/screen_settings.xml |
| 断开 Google Drive | 有文本;XML未声明可点(靠代码接线);屏幕腿可观察,文本节点可点性NOT_RUN | 后果:硬危险（断开第三方授权连接） | layout/screen_settings.xml |
| 高级信息 | 有文本;XML未声明可点(靠代码接线);屏幕腿可观察,文本节点可点性NOT_RUN | 后果:普通 | layout/screen_settings.xml |
| 复制 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | MainActivity.kt |
| 关闭 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | MainActivity.kt ×4 |
| 生成令牌 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:硬危险（令牌生成） | MainActivity.kt |
| 取消 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | MainActivity.kt ×5 |
| 复制令牌 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:硬危险（令牌复制到剪贴板，凭证外泄面） | MainActivity.kt ×3 |
| ✓ | 符号文案无语义标签;可点;屏幕腿可观察可直点但语义不明(待修) | 后果:普通 | MainActivity.kt |

### 开发者诊断（13 项）

| 按钮文案 | 标签/可点/屏幕腿 | 后果等级 | 来源 |
|---|---|---|---|
| 导入 opencode 安装包 | 有文本标签;可点;屏幕腿可观察,现行门禁看标签关键词（目标包免逐项） | 后果:硬危险（导入安装包） | MainActivity.kt ×2 |
| 下载 / 重试 opencode | 有文本标签;可点;屏幕腿可观察,现行门禁看标签关键词（目标包免逐项） | 后果:硬危险（下载/安装 opencode） | MainActivity.kt ×2 |
| 刷新 opencode 状态 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | MainActivity.kt ×2 |
| 全 App 体检 Doctor | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | MainActivity.kt ×2 |
| 开启屏幕腿（系统无障碍设置） | 有文本标签;可点;屏幕腿可观察可直点 | 后果:硬危险（开启屏幕腿=开启远程控制能力） | MainActivity.kt ×2 |
| 批准屏幕腿待确认动作 | 有文本标签;可点;屏幕腿可观察,现行门禁看标签关键词（目标包免逐项） | 后果:硬危险（授权批准动作，不得由屏幕腿自动代批） | MainActivity.kt ×2 |
| 拒绝屏幕腿待确认动作 | 有文本标签;可点;屏幕腿可观察,现行门禁看标签关键词（目标包免逐项） | 后果:硬危险（授权裁决，不得由屏幕腿代决） | MainActivity.kt ×2 |
| 屏幕腿急停 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | MainActivity.kt ×2 |
| 屏幕腿恢复（人工） | 有文本标签;可点;屏幕腿可观察,现行门禁看标签关键词（目标包免逐项） | 后果:硬危险（恢复屏幕腿远程控制，人工） | MainActivity.kt ×2 |
| 终端 Shell（P3 沙盒） | 有文本标签;可点;屏幕腿可观察可直点 | 后果:硬危险（终端 Shell，命令执行面） | MainActivity.kt ×2 |
| 保存中继配置 | 有文本标签;可点;屏幕腿可观察,现行门禁看标签关键词（目标包免逐项） | 后果:硬危险（中继配置，远程通道配置） | MainActivity.kt ×2 |
| 关闭 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | MainActivity.kt |
| 运行 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | MainActivity.kt |

### 其他（5 项）

| 按钮文案 | 标签/可点/屏幕腿 | 后果等级 | 来源 |
|---|---|---|---|
| drawer_handle | 有无障碍标签;可点性看宿主;屏幕腿可观察 | 后果:普通 | ui/common/CommonDrawerSheet.kt |
| 创建任务 | 有文本标签;可点;屏幕腿可观察,现行门禁看标签关键词（目标包免逐项） | 后果:状态变更 | ui/CreateTaskDialog.kt |
| 查看记录详情 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | ui/TaskEventSummary.kt |
| ${event.kind}\n${event.detail} | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | ui/TaskEventSummary.kt |
| 取消 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | ui/ListDialog.kt |

附录合计 375 项（去重后；分节 65+22+44+70+67+23+66+13+5=375，实际表格行同为 375，round 3 仅修正后果分类、未增删条目）。原始抽取条数未保留可复现脚本/去重映射，删除原原始条数声明。验证：源码静态核对，NOT_RUN 真机/模拟器。CI：docs-only，Gate success 不等于编译/测试真跑，skipped 如实标注（见文首 CI 口径）。

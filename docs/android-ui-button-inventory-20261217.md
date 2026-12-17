# 安卓 UI 按钮遍历清单（3198a0e4）

基线 main `9b763d8a2873e92ddcaa6f340ab2fe6a3d83f8ce`（317），仓库 `huaerdaidai-gif/wherevercode-agent`。源码核对范围：`MainActivity.kt`（19799 行）+ `ui/**` 91 个 Kotlin 文件 + `core/screenleg/**` + `res/layout` 7 个布局。真机/模拟器验证：NOT_RUN（本席无设备/模拟器，全部结论为源码静态判定，运行时可点性标 NOT_RUN 处须真机复核）。返工轮（round 2）按终审 A–G 修正：CI 声明、派单入口、P0 漏项、长按表述、顶栏 buttonBell、Compose clickable 证据等级、危险口径三列拆分；round 3 按终审修正附录危险后果分类与文首自述不一致，全表复核凭证/授权/令牌/远程控制/资源消耗类条目（见下分类规则）。

> CI 口径（终审 A）：本清单为 docs-only 变更。上一轮目标 SHA 的 Android/iOS/Hand Server workflow overall success 仅为 Gate job（Evaluate Gate）通过；Android Compile & Unit Tests、Android Lint、iOS Xcode Build & Simulator Tests、Pure Logic SPM、Contract & Wiring、Run Hand Server Tests 均因 docs-only 路径过滤 skipped，未真跑。Gate success 不等于编译或测试通过，本清单不作此声明；新 SHA 的 CI 以提交后回读的原始 job 结果为准，skipped 如实标注。

> 口径补充（频道派单帖 277ebfb5，覆盖单内确认表述）：只针对自家 App `wherevercode.agent`，本 App 内全部按钮直点免逐个授权；其他 App 仍按原确认门；密码框内容仍不采集、不代输。下表只标「后果等级」，与「当前代码门禁」「目标包策略」分开（终审 G），三者不可混写：
>
> | 后果等级（本表标注） | 当前代码门禁（现行 performClick，ScreenLegAccessibilityService.kt:221-307） | 目标包策略（机主要求，待 muse1 包名分级单落地） |
> |---|---|---|
> | 普通 | 带标签且未命中不可逆关键词可直点；标签为空转 Funk 一次性确认 | 自家 App `wherevercode.agent` 内直点免逐项确认（含空标签，靠标签聚合识别）；其他 App 保留确认门 |
> | 状态变更 | 同上：门禁只看标签是否为空/命中不可逆关键词（如发送/删除/授权/提交订单等，ScreenLegModels.kt:112-124），不按后果类别拦截；如「保存/新建」带标签现行即直点，「发送」命中关键词转确认 | 同上；后果等级仅供走查识别，不代表自家 App 内需逐个授权 |
> | 硬危险后果（删除/发送/付款/授权批准与裁决/凭证与令牌的保存·清除·生成·签发·撤销·复制/配对与远程控制/安装·更新/开启对外服务/终端 Shell 等） | 命中不可逆关键词或空标签转确认；未命中关键词的硬危险文案（如「撤销/清除凭证」）现行带标签亦可直点，是现行门禁与后果不一致处 | 同上；密码/令牌节点不采集、不代输，不因目标包策略放行；前台包名须实测、与目标包不一致拒绝放行（muse1 单 5671e408 验收项） |
>
> 附录分类规则（round 3 全表复核）：凭证/密钥/Token/令牌的保存、清除、生成、签发、撤销、复制一律「硬危险」；授权批准/拒绝裁决、配对建立与撤销、远程截图/安装/更新、开启内网服务与屏幕腿、终端 Shell 一律「硬危险」，其中「批准屏幕腿待确认动作」是授权批准动作，不得由屏幕腿自动代批（拒绝同理不得代决）；会消耗会员/模型调用或开启付费路径的条目标「状态变更（资源消耗/付费风险）」，不与普通无副作用按钮混同；仅导航到配置页的入口（如云端模型 API、免费 token 服务商）按入口本身标普通，页内凭证输入仍不采集、不代输，页内保存/清除/生成动作按硬危险标。
>
> 现行代码与目标策略的差距由 muse1 标签聚合/包名分级单跟进（标签聚合让容器可被准确识别；包名分级门负责自家 App 直点/外部 App 确认，两者不可混成同一 allowlist；`LowRiskAllowlist` 现无调用方，修订须明确如何收敛旧 allowlist，避免双重门禁）。Agent 单聊/派单入口链路：Agent 卡「对话/指派/测试」文本按钮（ui/AgentScreenController.kt:697-705）同节点标签可直点 →「指派」打开派单表单（ui/DispatchTaskUi.kt，见附录控制节 Spinner「请选择」与「派出」按钮）；真机点击验证 NOT_RUN。

## 屏幕腿判定规则（源码）

- 观察：`ScreenLegAccessibilityService.collect`（core/screenleg/ScreenLegAccessibilityService.kt:111-141）只收 `isVisibleToUser`、bounds 宽高>0、且（标签非空或 isClickable）的节点；标签 = text 优先、否则 contentDescription；密码节点标签强制清空（:98-100,124-127）。

- 点击：`performClick`（:221-255）要求身份指纹唯一匹配、节点 `isClickable && isEnabled`；标签为空或命中不可逆关键词（付款/支付/转账/删除/发送/授权/提交订单/下单/确认购买/注销/解绑/改密码/同意并继续/pay/delete/send/authorize/place order/buy now，ScreenLegModels.kt:112-124）时拒绝直点，转 Funk 一次性确认（`clickElement` :268-284，确认后 30 秒内同指纹才点 :286-307）。

- 推论 1（同节点）：文本与 setOnClickListener 在同一 TextView/Button 上（actionButton/taskButton/UiKit.text+click/AlertDialog 按钮/Compose Button 合并语义）→ 标签非空、可点，普通按钮可直点；命中不可逆关键词的按钮现行代码转 Funk 确认（目标包策略见上表）。

- 推论 2（容器行，最大不支持项）：可点容器（LinearLayout 行/卡）无 contentDescription、文案在子 TextView 上 → 容器节点标签为空（现行点它被拒、转确认）、子文本节点不可点（点它 REJECTED_NOT_CLICKABLE）。这类行屏幕腿不能准确识别直点，须给容器加 contentDescription=行文案（标签聚合验收项）。见「无标签待修」清单。

- 推论 3（符号按钮）：文案为 ✕/‹/›/⋯/＋/↓/↑/☰ 等符号时标签非空，屏幕腿会直点，但语义不明、易误点，须补 contentDescription。

- 推论 4：长按手势本身不支持（屏幕腿只有 ACTION_CLICK，无长按注入），但同功能均有可见菜单按钮、不是长按专属：项目行「···」管理按钮（ui/ProjectScreenController.kt:481-487）、模型行「···」（ui/BrainListRowView.kt:49-56）、频道选择行「⋯」菜单（ui/TeamChannelController.kt:1355-1364）；符号按钮语义不清另列待修。密码/令牌输入框标签被清空且 inputText 拒绝密码框（:344-357）→ 凭证输入不支持、须 Funk 本人输入；系统权限弹窗/外部 App（浏览器登录、系统设置）不在目标包内 → 不可观察；离屏/折叠/虚拟列表未渲染项不可观察，须先滚动（swipeElement :324-342）或展开。

- 注：`LowRiskAllowlist`（ScreenLegModels.kt:101-107）当前无调用方，实际门禁是「空标签/不可逆关键词」拒绝，其余带标签按钮默认可直点——与注释里 default-deny 口径不一致，列为待修/待确认项。

## 逐页要点

### 对话/抽屉
- 顶栏（activity_main.xml:51-98）：☰「打开抽屉」、搜索「搜索会话」、buttonBell（src=ic_new_conversation，contentDescription=「新对话」，activity_main.xml:84-90）均有 contentDescription，可直点。
- 对话页（screen_chat.xml）：暂停/停止/继续/改目标/控制台/回到底部/回到顶部为文本按钮；项目上下文「当前项目上下文」、直连 Agent 开关、模型选择、＋「更多操作」、选择对话方、语音输入、语音模式均有 desc；发送按钮 desc=「发送」（ChatComposerView.kt:157）属硬危险后果，现行命中关键词转确认（目标包免逐项）。附件移除 desc=「移除附件：文件名」（MainActivity.kt:6704）高后果（门禁见口径表）。
- ＋菜单（PlusMenuSheet.kt:47-56,156-191）：相机/照片/文件/项目/选 Agent/选设备磁贴与网页搜索/工具与连接行，容器带 desc（plus_tile_*/plus_row_*，:261,294,324），可直点（desc 为英文 id 式标签，建议改中文语义）；关闭 ✕ desc=plus_close（:99-106）。
- 抽屉菜单行（DrawerView.kt:286-320）：新对话/会话/项目/任务/Agent 与团队/设备/工具与连接/成果/帮助/设置（DrawerController.kt:103-112）为容器行无 desc → 不能直点（待修 P0）；最近会话行同（:470-492），其删除图标 namedIcon ic_delete 无 desc 且危险（:490-491，待修 P0）；底部账号行（:520-540）、新对话按钮（:542-560）、功能中心行（:576-599）同为容器无 desc；抽屉关闭 ✕ 符号按钮（:247-251）。
- 首页建议 pill（MainActivity.kt:6870-6897）：容器无 desc（图标有 label 但不可点）→ 不能直点。

### 项目
- 项目页（screen_projects.xml + ProjectScreenController.kt）：进入/··· 为文本按钮（:475,484，··· 符号待修）；项目选择整行可点（ui/ProjectScreenController.kt:398-414，isClickable+click listener，父容器无 contentDescription，P0 待修，见下）+长按管理（长按手势不支持，同功能有可见「···」:481-487）；重命名保存、删除项目（:615,637）高后果（门禁见口径表）；工作区文件行/面包屑 ›/加载更多文本可点，文件行容器需复核 desc（NOT_RUN）。新建项目表单保存/取消、选文件夹等见附录；文件夹选择器（RemoteFolderPicker）经复核不是容器问题：folderRow 是同节点 TextView 文案+点击（ui/RemoteFolderPicker.kt:141-153），目录行「名称 /」「↑ 上一级」带标签可点，文件行不可点；不列 P0。

### 频道
- 频道页（TeamChannelController.kt）：☰/＋新建/＋/⋯/✕/‹ 等符号按钮多处（:472,512,655,1312,1363,1457）待修补 desc；新建频道/发起私聊/管理频道›/标为已读/返回全部/清除/新建关联/派单为文本可直点（派单/新建属状态变更，高后果（门禁见口径表））；频道选择器 nameRow（ui/TeamChannelController.kt:1337-1341，click listener、子 Text 有频道名、父容器无 desc，P0）、频道列表行 CommonCardRow（ui/TeamChannelController.kt:1569-1596 + ui/common/CommonCardRow.kt:64-82，整行可点、标题在子 TextView、容器无 desc，P0）、私聊行（ui/TeamChannelController.kt:1668-1751，整行 click listener、文案在子节点、父容器无 desc，P0）、发起私聊成员行与 @成员行经复核为同节点文本+点击（ui/TeamChannelController.kt:1655-1662,2065-2078，不列 P0）、频道设置成员行本身不可点（仅「改角色/移除」同节点文本可点，MainActivity.kt:10319-10354，不列 P0），但私聊「选择成员」picker 行容器可点无 desc（MainActivity.kt:10470-10495，P0）；消息附件/转发自/@提及为动态文本可点。
- MainActivity 频道管理：频道设置/完成/添加成员/改角色/移除/删除频道/删除私聊/创建入帖 Webhook（:10158-10344,9745-9757）移除/删除硬危险后果现行可能转确认（目标包免逐项）；静音图标 desc=「静音」（:8771）仅标记不可点。

### 控制
- 控制页（ConsoleScreenController.kt）：控制/刷新/返回控制/总览/隐藏/去监督页/去对话处理审批/打开完整任务页/查看连接诊断/查看网络诊断文本可直点；模块卡 controlCard（:881-925）容器无 desc → 不能直点（P0）；Webhook 删除（:488）硬危险后果；任务筛选 chip 文本可点。
- 监督页 Compose（SupervisorDashboardScreen.kt）：刷新/前往任务中心待审批区/管理席位（改 ID）›/继续/取消/‹返回/删除席位/查看任务/代码 Diff 审查/审查总评为 Compose Button 合并语义可直点（删除席位硬危险后果）；席位卡/选项行 .clickable（:491,589,683,1577）均有 Text 后代或直接附着在 Text「收起/展开」上（:683），Compose clickable 合并后代语义，不能仅凭 .clickable 推断无标签 → 需运行时无障碍树复核（NOT_RUN），不列已确认无标签；发送输入/提交类动态文案按钮（:1868,2170）运行时文案含发送/提交时现行可能转确认（目标包免逐项）。
- 已连接应用（ConnectedAppsScreenController.kt）：‹返回/刷新/清理已撤销记录/撤销，撤销高后果（门禁见口径表）；同时允许读取频道消息为开关行，标签在相邻文本（待修）。席位池（SeatPoolManager.kt）：删除/加入号池高后果（门禁见口径表），work/review 勾选行标签相邻（待修）。

### Agent/设备
- Agent 页（screen_agents.xml:48,58,107）：刷新 Agent 列表/刷新设备状态有 desc，＋添加 Agent 文本可点。Agent 卡动作（AgentScreenController.kt:697-705）：对话/指派/测试/工具权限/编辑/移除，移除硬危险后果、指派状态变更。
- 设备：＋添加设备/在新设备上安装 Hand/查看高级诊断/输入配对码完成配对/编辑地址/删除设备/更新 Hand/撤销配对/详情/发起配对/拒绝（:207-552），删除/撤销/配对/安装/更新均硬危险后果（门禁见口径表），配对码/凭证输入不支持屏幕腿代输。设备截图/点击/状态（MainActivity.kt:4759-4882）为 Button 文本可点，但「点击」会向远端设备注入点击，属高后果（门禁见口径表）。
- 网页席位（WebSeatManager.kt）：打开/登录/重新检测/服务的频道/重新签发令牌/实测验证/设为当值/取消当值/设本机当值/删除等，令牌签发/删除/登录硬危险后果（门禁见口径表），浏览器内登录页不在目标包不可观察。MCP/插件（McpPluginScreenController.kt）：刷新/＋添加服务器/导入配置/保存 Token 并探测工具/清除凭证/编辑/删除/导入，Token 输入不支持代输、清除/删除硬危险后果。

### 模型
- 模型页（screen_models.xml + ModelListRows/BrainLoginRows）：添加/登录/删除…/设为默认等见附录；模型行长按管理手势不支持，但同功能有可见「···」按钮（ui/BrainListRowView.kt:49-56；行容器本身可点无 desc，见 P0 补充）；登录走外部浏览器/OAuth 不可观察；API Key/令牌密码框不支持代输。设为默认对话方为 Button 动态文案（MainActivity.kt:3357-3360）。

### 设置
- 设置首页行（SettingsHomeController.kt:66-112,237-262）：个人资料/连接管理/席位池（小号池）/仓库授权/隐私与安全/跨端同步/备份与恢复/用量与预算/模型配置/平台连接与令牌签发/插件与工具/Webhook 唤醒与自动触发/语音与多模态/消息与通知/长期记忆/项目上下文规则/工作区/Agent 偏好与技能/切换深色模式/首次使用指南/自主度/大脑/开发者选项/关于，均为容器行无 desc → 不能直点（P0）；完成、自由度 chip 文本可直点。
- 设置分节（screen_settings.xml 107 个带 id 元素，附录筛选后列出）：开关/保存/清除/授权类多，保存授权（MainActivity.kt:6359）、保存/清除凭证、令牌签发/生成均硬危险后果（门禁见口径表）且凭证不支持代输；应用更新下载/安装（AppUpdateSettings.kt）硬危险后果（门禁见口径表）。

### 开发者诊断
- 入口：设置→开发者选项（SettingsHomeController.kt:111）→开发者诊断块（screen_settings.xml:2154 起，SettingsSections.kt:36,51）。块内按钮见附录开发者诊断节；另有 Agent 页「查看高级诊断」（AgentScreenController.kt:353）、控制页「查看连接诊断/查看网络诊断」（ConsoleScreenController.kt:1522,1596）、对话错误「查看原始诊断」（ChatTurnView.kt:248）文本可直点。屏幕腿待确认项的 Funk 批准入口在 App 诊断页（ScreenLegAccessibilityService.kt:265-267 注释），该批准按钮是授权批准动作，不得由屏幕腿自动代批（拒绝按钮同理不得代决）。

## 无标签/不支持待修清单（文件:行号）

- [P0 容器行无 desc] 抽屉菜单行 — ui/DrawerView.kt:286-320 — 修法：容器 contentDescription=menu.label
- [P0 容器行无 desc] 抽屉最近会话行/底部账号/新对话/功能中心行 — ui/DrawerView.kt:470-492,520-560,576-599 — 修法：容器加 desc=会话标题/设置与配置/新对话/功能中心
- [P0 图标无 desc+危险] 抽屉会话删除图标 ic_delete — ui/DrawerView.kt:490-491 — 修法：desc=删除会话（标题）
- [P0 容器行无 desc] 设置首页全部行 — ui/SettingsHomeController.kt:237-262 — 修法：容器 desc=row.title
- [P0 容器卡无 desc] 控制页模块卡 controlCard — ui/ConsoleScreenController.kt:881-925 — 修法：容器 desc=title
- [P0 容器行无 desc] 首页建议 pill — MainActivity.kt:6870-6897 — 修法：容器 desc=label
- [P0 容器行无 desc] 项目选择整行 — ui/ProjectScreenController.kt:398-414 — 修法：容器 desc=项目名（+选中态）；纳入标签聚合验收
- [P0 容器行无 desc] 频道选择器 nameRow — ui/TeamChannelController.kt:1337-1341 — 修法：nameRow desc=「# 频道名，切换频道」；纳入标签聚合验收
- [P0 容器行无 desc] 频道列表行 CommonCardRow — ui/TeamChannelController.kt:1569-1596; ui/common/CommonCardRow.kt:64-82 — 修法：CommonCardRow.bind 时容器 desc=title（+subtitle）；纳入标签聚合验收
- [P0 容器行无 desc] 私聊列表行 — ui/TeamChannelController.kt:1668-1751 — 修法：容器 desc=对方名；纳入标签聚合验收
- [P0 容器行无 desc] 私聊「选择成员」picker 行 — MainActivity.kt:10470-10495 — 修法：容器 desc=「选择成员：当前名」；纳入标签聚合验收
- [P0 容器行无 desc] 模型/大脑行容器 — ui/BrainListRowView.kt:32-64 — 修法：容器 desc=row.title（+状态）；纳入标签聚合验收
- [复核排除，非 P0] RemoteFolderPicker 文件夹行同节点文本+点击 — ui/RemoteFolderPicker.kt:141-153；发起私聊成员行/@成员行同节点文本+点击 — ui/TeamChannelController.kt:1655-1662,2065-2078；频道设置成员行本身不可点、仅「改角色/移除」文本可点 — MainActivity.kt:10319-10354；ListDialog 选项行同节点文本+点击 — ui/ListDialog.kt:59-77
- [P1 图标无 desc] UiKit.icon/namedIcon 默认无 desc（namedIcon 显式 null） — ui/UiKit.kt:48-76 — 修法：给可点图标强制传 desc
- [P1 符号按钮] ✕/‹/›/⋯/···/＋/↓/↑/☰ 多处 — ui/TeamChannelController.kt:320,334,472,655,1312,1363,1457; ui/ProjectScreenController.kt:484,732; ui/DrawerView.kt:247 — 修法：补中文 contentDescription
- [P1 desc 非语义] ＋菜单 desc 为 plus_tile_*/plus_row_* 英文 id — ui/PlusMenuSheet.kt:47-56,156-191 — 修法：改中文语义标签
- [P1 开关标签分离] 已连接应用/席位池勾选/Compose Switch 等 — ui/ConnectedAppsScreenController.kt:212; ui/SeatPoolManager.kt:173-174 — 修法：开关节点加 desc 或合并语义
- [需运行时复核，非已确认无标签] 监督页 Compose .clickable — ui/supervisor/SupervisorDashboardScreen.kt:491,589,683,1577 均有 Text 后代/附着 Text，Compose 合并后代语义；须真机无障碍树复核合并后标签（NOT_RUN），复核不通过再补 semantics{contentDescription=...}
- [P2 长按手势不支持，同功能有可见菜单] 项目行「···」ui/ProjectScreenController.kt:481-487、模型行「···」ui/BrainListRowView.kt:49-56、频道选择行「⋯」ui/TeamChannelController.kt:1355-1364 — 长按动作本身屏幕腿不支持，管理功能走可见菜单按钮（符号语义另列 P1 补 desc）
- [P2 门禁口径] LowRiskAllowlist 无调用方，与 default-deny 注释不一致 — core/screenleg/ScreenLegModels.kt:95-107 — 修法：确认口径：要么接入门禁，要么改注释

不支持项汇总：密码/令牌/配对码输入（标签清空+拒绝代输，目标包策略亦不放行）、长按手势本身（同功能走可见菜单按钮）、系统权限弹窗与外部 App 页面、离屏未渲染项（须先滚动/展开）、容器行与无 desc 图标（修前不能准确识别直点，现行只能走确认通道且语义不明，靠标签聚合修复）。

## 附录：逐页按钮表（去重，源码抽取）

列：按钮文案 | 无障碍标签/可点/屏幕腿（现行门禁看标签为空/命中不可逆关键词，目标包策略见文首三列表） | 后果等级 | 来源（首处，×N 为同页同文案出现次数）。动态文案与容器行见逐页要点。附录计数可复现：各节表格行数之和（见文末）；原始抽取条数未随仓库保留脚本/映射，本轮删除不可复现的原始条数声明，不作该数字声明。

### 对话/抽屉（65 项）

| 按钮文案 | 标签/可点/屏幕腿 | 后果等级 | 来源 |
|---|---|---|---|
| 还没有连接 AI 模型　连接 › | 有文本;XML未声明可点(靠代码接线);屏幕腿可观察,文本节点可点性NOT_RUN | 后果:状态变更 | layout/screen_chat.xml:26 |
| ☰（desc:打开抽屉） | 有文本;XML未声明可点(靠代码接线);屏幕腿可观察,文本节点可点性NOT_RUN | 后果:普通 | layout/activity_main.xml:46 |
| 暂停 | 有文本;XML未声明可点(靠代码接线);屏幕腿可观察,文本节点可点性NOT_RUN | 后果:状态变更 | layout/screen_chat.xml:54 |
| 继续 | 有文本;XML未声明可点(靠代码接线);屏幕腿可观察,文本节点可点性NOT_RUN | 后果:普通 | layout/screen_chat.xml:77 |
| 搜索会话 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | layout/activity_main.xml:83 |
| 改目标 | 有文本;XML未声明可点(靠代码接线);屏幕腿可观察,文本节点可点性NOT_RUN | 后果:普通 | layout/screen_chat.xml:89 |
| 新对话 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | layout/activity_main.xml:92 |
| 控制台 | 有文本;XML未声明可点(靠代码接线);屏幕腿可观察,文本节点可点性NOT_RUN | 后果:普通 | layout/screen_chat.xml:101 |
| plus_close | 有无障碍标签;可点性看宿主;屏幕腿可观察 | 后果:普通 | ui/PlusMenuSheet.kt:106 |
| ＋ 新对话 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | ui/SessionListController.kt:108 |
| ↓ 回到底部 | 有文本;XML未声明可点(靠代码接线);屏幕腿可观察,文本节点可点性NOT_RUN | 后果:普通 | layout/screen_chat.xml:131 |
| ↑ 回到顶部 | 有文本;XML未声明可点(靠代码接线);屏幕腿可观察,文本节点可点性NOT_RUN | 后果:普通 | layout/screen_chat.xml:148 |
| 发送 | 有无障碍标签;可点性看宿主;屏幕腿可观察 | 后果:硬危险 | ui/ChatComposerView.kt:157 |
| WhereverCode | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | ui/DrawerView.kt:242 |
| 查看原始诊断 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | ui/ChatTurnView.kt:248 |
| 重试本轮 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | ui/ChatTurnView.kt:257 |
| ＋（desc:更多操作） | 有文本;XML未声明可点(靠代码接线);屏幕腿可观察,文本节点可点性NOT_RUN | 后果:普通 | layout/screen_chat.xml:281 |
| 本机大脑（不使用 Agent） ⌄（desc:选择对话方） | 有文本;XML未声明可点(靠代码接线);屏幕腿可观察,文本节点可点性NOT_RUN | 后果:普通 | layout/screen_chat.xml:292 |
| ‹ | 符号文案无语义标签;可点;屏幕腿可观察可直点但语义不明(待修) | 后果:普通 | ui/OnboardingView.kt:303 |
| 展开处理过程 | 有无障碍标签;可点性看宿主;屏幕腿可观察 | 后果:普通 | ui/DmMiddlePresentation.kt:306 |
| 语音输入 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | layout/screen_chat.xml:309 |
| 语音模式 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | layout/screen_chat.xml:318 |
| 打开成果文件 ${chip.fileName} | 有无障碍标签;可点性看宿主;屏幕腿可观察 | 后果:普通 | ui/DmMiddlePresentation.kt:353 |
| 设置与配置 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | ui/DrawerView.kt:537 |
| 结果 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | ui/ChatTurnView.kt:1011 |
| 强制开新对话 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | MainActivity.kt:1812 |
| 取消 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | MainActivity.kt:1819 ×22 |
| 关闭 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | MainActivity.kt:2406 ×2 |
| 知道了 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | MainActivity.kt:2748 ×3 |
| 删除 | 有文本标签;可点;屏幕腿可观察,现行门禁看标签关键词（目标包免逐项） | 后果:硬危险 | MainActivity.kt:2761 ×3 |
| (动态文案) | 动态文案;可点;屏幕腿可观察,直点与否看运行时文案 | 后果:普通 | MainActivity.kt:3357 ×4 |
| 管理 Agent | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | MainActivity.kt:3375 |
| $label ✕ | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | MainActivity.kt:6693 |
| 连接云端 | 有文本标签;可点;屏幕腿可观察,现行门禁看标签关键词（目标包免逐项） | 后果:状态变更 | MainActivity.kt:8946 ×3 |
| ✕ | 符号文案无语义标签;可点;屏幕腿可观察可直点但语义不明(待修) | 后果:普通 | MainActivity.kt:9214 ×3 |
| 频道设置 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | MainActivity.kt:10158 |
| 完成 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | MainActivity.kt:10165 ×2 |
| 删除频道 | 有文本标签;可点;屏幕腿可观察,现行门禁看标签关键词（目标包免逐项） | 后果:硬危险 | MainActivity.kt:10225 |
| 创建入帖 Webhook | 有文本标签;可点;屏幕腿可观察,现行门禁看标签关键词（目标包免逐项） | 后果:硬危险（Webhook 入帖凭证创建） | MainActivity.kt:10279 |
| 添加成员 | 有文本标签;可点;屏幕腿可观察,现行门禁看标签关键词（目标包免逐项） | 后果:状态变更 | MainActivity.kt:10281 |
| 改角色 | 有文本标签;可点;屏幕腿可观察,现行门禁看标签关键词（目标包免逐项） | 后果:硬危险（成员角色/权限变更） | MainActivity.kt:10320 |
| 不可移除 | 有文本标签;可点;屏幕腿可观察,现行门禁看标签关键词（目标包免逐项） | 后果:状态变更 | MainActivity.kt:10331 |
| 移除 | 有文本标签;可点;屏幕腿可观察,现行门禁看标签关键词（目标包免逐项） | 后果:硬危险（成员移除） | MainActivity.kt:10337 ×2 |
| 好 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | MainActivity.kt:11716 |
| 添加 | 有文本标签;可点;屏幕腿可观察,现行门禁看标签关键词（目标包免逐项） | 后果:状态变更 | MainActivity.kt:11728 |
| 保留 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | MainActivity.kt:12077 |
| 撤销 | 有文本标签;可点;屏幕腿可观察,现行门禁看标签关键词（目标包免逐项） | 后果:状态变更 | MainActivity.kt:12080 |
| 停止 | 有文本标签;可点;屏幕腿可观察,现行门禁看标签关键词（目标包免逐项） | 后果:状态变更 | MainActivity.kt:12445 ×2 |
| 提交草稿 | 有文本标签;可点;屏幕腿可观察,现行门禁看标签关键词（目标包免逐项） | 后果:状态变更 | MainActivity.kt:12755 |
| 打回 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | MainActivity.kt:12786 |
| 云端模型 API（填服务地址 + 模型 + 密钥） | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | MainActivity.kt:13208 |
| 订阅授权 Agent（已登录的 CLI 会员额度，无密钥框） | 有文本标签;可点;屏幕腿可观察,现行门禁看标签关键词（目标包免逐项） | 后果:硬危险 | MainActivity.kt:13209 |
| 发一条测试通知 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | MainActivity.kt:13340 ×2 |
| 云端 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | MainActivity.kt:13407 |
| 归到某设备下（只做分组，不改变权限） | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | MainActivity.kt:13408 |
| 审查（审查别人的交付） | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | MainActivity.kt:13428 |
| 递代码（把交付的改动递给读不到 GitHub 的审查方） | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | MainActivity.kt:13432 |
| 查看设置说明（连接地址 + 钥匙 + 各 App 设置） | 有文本标签;可点;屏幕腿可观察,现行门禁看标签关键词（目标包免逐项） | 后果:状态变更 | MainActivity.kt:13439 ×2 |
| 号池 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | MainActivity.kt:13552 |
| 网页版 Agent | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | MainActivity.kt:13560 |
| 保存 | 有文本标签;可点;屏幕腿可观察,现行门禁看标签关键词（目标包免逐项） | 后果:状态变更 | MainActivity.kt:13583 ×2 |
| 自动发现 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | MainActivity.kt:13586 |
| 重新体检 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | MainActivity.kt:15072 |
| 确定切换 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | MainActivity.kt:17642 |
| 下一步 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | MainActivity.kt:19058 ×3 |

### 项目（22 项）

| 按钮文案 | 标签/可点/屏幕腿 | 后果等级 | 来源 |
|---|---|---|---|
| ☰（desc:打开抽屉） | 有文本;XML未声明可点(靠代码接线);屏幕腿可观察,文本节点可点性NOT_RUN | 后果:普通 | layout/screen_projects.xml:18 |
| 工作区加载中… | 有文本;XML未声明可点(靠代码接线);屏幕腿可观察,文本节点可点性NOT_RUN | 后果:普通 | layout/screen_projects.xml:45 |
| ＋ 新建项目 | 有文本;XML未声明可点(靠代码接线);屏幕腿可观察,文本节点可点性NOT_RUN | 后果:状态变更 | layout/screen_projects.xml:58 |
| 选此文件夹 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | ui/RemoteFolderPicker.kt:130 |
| 加载更多 | 有文本;XML未声明可点(靠代码接线);屏幕腿可观察,文本节点可点性NOT_RUN | 后果:普通 | layout/screen_projects.xml:203 ×2 |
| 返回文件树 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | layout/screen_projects.xml:247 |
| 编辑 | 有文本;XML未声明可点(靠代码接线);屏幕腿可观察,文本节点可点性NOT_RUN | 后果:普通 | layout/screen_projects.xml:352 |
| 撤销 | 有文本;XML未声明可点(靠代码接线);屏幕腿可观察,文本节点可点性NOT_RUN | 后果:状态变更 | layout/screen_projects.xml:382 |
| 保留 | 有文本;XML未声明可点(靠代码接线);屏幕腿可观察,文本节点可点性NOT_RUN | 后果:普通 | layout/screen_projects.xml:396 |
| 复制 | 有文本;XML未声明可点(靠代码接线);屏幕腿可观察,文本节点可点性NOT_RUN | 后果:普通 | layout/screen_projects.xml:424 |
| 交给 Agent 修改（切到聊天） | 有文本;XML未声明可点(靠代码接线);屏幕腿可观察,文本节点可点性NOT_RUN | 后果:普通 | layout/screen_projects.xml:444 |
| 进入 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | ui/ProjectScreenController.kt:475 |
| ··· | 符号文案无语义标签;可点;屏幕腿可观察可直点但语义不明(待修) | 后果:普通 | ui/ProjectScreenController.kt:484 |
| 保存 | 有文本标签;可点;屏幕腿可观察,现行门禁看标签关键词（目标包免逐项） | 后果:状态变更 | ui/ProjectScreenController.kt:615 ×3 |
| 删除 | 有文本标签;可点;屏幕腿可观察,现行门禁看标签关键词（目标包免逐项） | 后果:硬危险 | ui/ProjectScreenController.kt:637 |
| › | 符号文案无语义标签;可点;屏幕腿可观察可直点但语义不明(待修) | 后果:普通 | ui/ProjectScreenController.kt:732 |
| 去设备页 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | MainActivity.kt:5142 |
| 取消 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | MainActivity.kt:5145 ×10 |
| 继续 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | MainActivity.kt:5663 |
| 新建 | 有文本标签;可点;屏幕腿可观察,现行门禁看标签关键词（目标包免逐项） | 后果:状态变更 | MainActivity.kt:5910 |
| 关闭 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | MainActivity.kt:6318 ×2 |
| 保存授权 | 有文本标签;可点;屏幕腿可观察,现行门禁看标签关键词（目标包免逐项） | 后果:硬危险 | MainActivity.kt:6359 |

### 频道（44 项）

| 按钮文案 | 标签/可点/屏幕腿 | 后果等级 | 来源 |
|---|---|---|---|
| 关闭 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | ui/MessageCenterController.kt:59 ×2 |
| 刷新 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | ui/MessageCenterController.kt:73 |
| ↓ | 符号文案无语义标签;可点;屏幕腿可观察可直点但语义不明(待修) | 后果:普通 | ui/TeamChannelController.kt:320 |
| ↑ | 符号文案无语义标签;可点;屏幕腿可观察可直点但语义不明(待修) | 后果:普通 | ui/TeamChannelController.kt:334 |
| ☰ | 符号文案无语义标签;可点;屏幕腿可观察可直点但语义不明(待修) | 后果:普通 | ui/TeamChannelController.kt:472 ×2 |
| ＋ 新建 | 有文本标签;可点;屏幕腿可观察,现行门禁看标签关键词（目标包免逐项） | 后果:状态变更 | ui/TeamChannelController.kt:512 |
| ＋ | 符号文案无语义标签;可点;屏幕腿可观察可直点但语义不明(待修) | 后果:普通 | ui/TeamChannelController.kt:655 |
| 查看连接诊断 | 有文本标签;可点;屏幕腿可观察,现行门禁看标签关键词（目标包免逐项） | 后果:状态变更 | ui/TeamChannelController.kt:912 |
| 前往 Agent 管理 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | ui/TeamChannelController.kt:1008 |
| 返回全部 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | ui/TeamChannelController.kt:1154 |
| 标为已读 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | ui/TeamChannelController.kt:1244 |
| 频道 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | ui/TeamChannelController.kt:1309 |
| ‹ | 符号文案无语义标签;可点;屏幕腿可观察可直点但语义不明(待修) | 后果:普通 | ui/TeamChannelController.kt:1312 |
| ⋯ | 符号文案无语义标签;可点;屏幕腿可观察可直点但语义不明(待修) | 后果:普通 | ui/TeamChannelController.kt:1363 |
| ＋ 新建频道 | 有文本标签;可点;屏幕腿可观察,现行门禁看标签关键词（目标包免逐项） | 后果:状态变更 | ui/TeamChannelController.kt:1560 |
| 管理频道 › | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | ui/TeamChannelController.kt:1587 |
| 发起私聊 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | ui/TeamChannelController.kt:1651 |
| 管理 › | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | ui/TeamChannelController.kt:1743 |
| 清除 | 有文本标签;可点;屏幕腿可观察,现行门禁看标签关键词（目标包免逐项） | 后果:状态变更 | ui/TeamChannelController.kt:1885 |
| @$name | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | ui/TeamChannelController.kt:2067 |
| 复制引用 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | ui/TeamChannelController.kt:2358 |
| ＋ 新建关联 | 有文本标签;可点;屏幕腿可观察,现行门禁看标签关键词（目标包免逐项） | 后果:状态变更 | ui/TeamChannelController.kt:2449 |
| ＋ 派单 | 有文本标签;可点;屏幕腿可观察,现行门禁看标签关键词（目标包免逐项） | 后果:状态变更 | ui/TeamChannelController.kt:2550 |
| 转发自 $it | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | ui/TeamChannelController.kt:2791 |
| 附件：$ref | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | ui/TeamChannelController.kt:2802 |
| 静音 | 有无障碍标签;可点性看宿主;屏幕腿可观察 | 后果:普通 | MainActivity.kt:8771 |
| ✕ | 符号文案无语义标签;可点;屏幕腿可观察可直点但语义不明(待修) | 后果:普通 | MainActivity.kt:8863 ×2 |
| 取消 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | MainActivity.kt:9452 ×11 |
| 新建频道 | 有文本标签;可点;屏幕腿可观察,现行门禁看标签关键词（目标包免逐项） | 后果:状态变更 | MainActivity.kt:9462 |
| 创建 | 有文本标签;可点;屏幕腿可观察,现行门禁看标签关键词（目标包免逐项） | 后果:状态变更 | MainActivity.kt:9467 |
| 本机 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | MainActivity.kt:9623 |
| 云端 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | MainActivity.kt:9624 |
| 移除 | 有文本标签;可点;屏幕腿可观察,现行门禁看标签关键词（目标包免逐项） | 后果:硬危险（成员移除） | MainActivity.kt:9712 |
| 删除频道 | 有文本标签;可点;屏幕腿可观察,现行门禁看标签关键词（目标包免逐项） | 后果:硬危险 | MainActivity.kt:9746 |
| 删除私聊 | 有文本标签;可点;屏幕腿可观察,现行门禁看标签关键词（目标包免逐项） | 后果:硬危险 | MainActivity.kt:9757 |
| 好 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | MainActivity.kt:9805 ×2 |
| 删除 | 有文本标签;可点;屏幕腿可观察,现行门禁看标签关键词（目标包免逐项） | 后果:硬危险 | MainActivity.kt:9843 |
| 确定 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | MainActivity.kt:10451 |
| 选择成员 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | MainActivity.kt:10474 |
| 启用 MCP 派工服务 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | MainActivity.kt:15396 |
| 生成访问令牌（只显示一次） | 有文本标签;可点;屏幕腿可观察可直点 | 后果:硬危险（访问令牌生成） | MainActivity.kt:15403 ×2 |
| ✓ | 符号文案无语义标签;可点;屏幕腿可观察可直点但语义不明(待修) | 后果:普通 | MainActivity.kt:18411 |
| ··· | 符号文案无语义标签;可点;屏幕腿可观察可直点但语义不明(待修) | 后果:普通 | MainActivity.kt:18415 |
| 添加所选 | 有文本标签;可点;屏幕腿可观察,现行门禁看标签关键词（目标包免逐项） | 后果:状态变更 | MainActivity.kt:19399 |

### 控制（70 项）

| 按钮文案 | 标签/可点/屏幕腿 | 后果等级 | 来源 |
|---|---|---|---|
| ＋ 创建任务 | 有文本;XML未声明可点(靠代码接线);屏幕腿可观察,文本节点可点性NOT_RUN | 后果:状态变更 | layout/screen_tasks.xml:28 |
| 本地任务 | 有文本;XML未声明可点(靠代码接线);屏幕腿可观察,文本节点可点性NOT_RUN | 后果:普通 | layout/screen_tasks.xml:52 |
| 平台任务 | 有文本;XML未声明可点(靠代码接线);屏幕腿可观察,文本节点可点性NOT_RUN | 后果:普通 | layout/screen_tasks.xml:62 |
| ‹ 返回 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | ui/ConnectedAppsScreenController.kt:80 ×3 |
| 队列 | 有文本;XML未声明可点(靠代码接线);屏幕腿可观察,文本节点可点性NOT_RUN | 后果:普通 | layout/screen_tasks.xml:81 |
| 待审批 | 有文本;XML未声明可点(靠代码接线);屏幕腿可观察,文本节点可点性NOT_RUN | 后果:普通 | layout/screen_tasks.xml:82 |
| 历史 | 有文本;XML未声明可点(靠代码接线);屏幕腿可观察,文本节点可点性NOT_RUN | 后果:普通 | layout/screen_tasks.xml:83 |
| 等待审批 | 有文本;XML未声明可点(靠代码接线);屏幕腿可观察,文本节点可点性NOT_RUN | 后果:普通 | layout/screen_tasks.xml:86 |
| ‹ 返回任务列表 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | ui/TaskDetailController.kt:97 |
| 刷新 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | ui/ConnectedAppsScreenController.kt:98 ×5 |
| 当前会话与运行事件　展开 › | 有文本;XML未声明可点(靠代码接线);屏幕腿可观察,文本节点可点性NOT_RUN | 后果:普通 | layout/screen_tasks.xml:98 |
| 查看 diff | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | ui/PlatformTasksDialog.kt:104 |
| 无运行轮次 | 有文本;XML未声明可点(靠代码接线);屏幕腿可观察,文本节点可点性NOT_RUN | 后果:普通 | layout/screen_tasks.xml:147 |
| 控制 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | ui/ConsoleScreenController.kt:154 |
| 可承接开发任务（work） | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | ui/SeatPoolManager.kt:173 |
| 可承接审查任务（review） | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | ui/SeatPoolManager.kt:174 |
| 加入号池 | 有文本标签;可点;屏幕腿可观察,现行门禁看标签关键词（目标包免逐项） | 后果:状态变更 | ui/SeatPoolManager.kt:177 |
| 暂停 | 有文本标签;可点;屏幕腿可观察,现行门禁看标签关键词（目标包免逐项） | 后果:状态变更 | layout/screen_tasks.xml:195 |
| 停止 | 有文本标签;可点;屏幕腿可观察,现行门禁看标签关键词（目标包免逐项） | 后果:状态变更 | layout/screen_tasks.xml:206 |
| 同时允许读取频道消息 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:硬危险（授权开关：允许外部应用读取频道消息） | ui/ConnectedAppsScreenController.kt:212 |
| 请选择（执行 Agent Spinner 选择控件，非按钮；「请选择执行 Agent」只是未选时 error.text，ui/DispatchTaskUi.kt:212） | Spinner 选择控件;选项文案「请选择」+Agent 名;屏幕腿可观察,展开选择运行时 NOT_RUN | 后果:状态变更 | ui/DispatchTaskUi.kt:170-175 |
| 派出 | 有文本标签;可点（未选执行者/目标为空时置灰 isEnabled=false）;屏幕腿可观察,真机可点性 NOT_RUN | 后果:状态变更（派发执行：消耗执行 Agent 资源） | ui/DispatchTaskUi.kt:190,207 |
| 改目标 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | layout/screen_tasks.xml:218 |
| 去任务页 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | ui/ResultsScreenController.kt:250 |
| 清理已撤销记录 | 有文本标签;可点;屏幕腿可观察,现行门禁看标签关键词（目标包免逐项） | 后果:状态变更 | ui/ConnectedAppsScreenController.kt:254 |
| 查看诊断详情 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | ui/TaskDetailController.kt:276 |
| 刷新详情 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | ui/TaskDetailController.kt:293 |
| 撤销 | 有文本标签;可点;屏幕腿可观察,现行门禁看标签关键词（目标包免逐项） | 后果:硬危险（撤销外部应用授权） | ui/ConnectedAppsScreenController.kt:306 |
| 好 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | ui/DispatchTaskUi.kt:313 |
| $title　展开 › | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | ui/TaskDetailController.kt:313 |
| 已隐藏的模块： | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | ui/ConsoleScreenController.kt:318 |
| 关闭 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | ui/DispatchTaskUi.kt:354 ×5 |
| 验收通过 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | ui/DispatchTaskUi.kt:356 |
| 取消任务 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | ui/DispatchTaskUi.kt:357 |
| 返回控制 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | ui/ConsoleScreenController.kt:364 |
| 撤回任务 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | ui/DispatchTaskUi.kt:405 |
| 编辑/改派 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | ui/DispatchTaskUi.kt:417 |
| 重开任务 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | ui/DispatchTaskUi.kt:423 |
| 删除任务 | 有文本标签;可点;屏幕腿可观察,现行门禁看标签关键词（目标包免逐项） | 后果:硬危险 | ui/DispatchTaskUi.kt:434 |
| 去监督页处理平台任务 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | ui/ConsoleScreenController.kt:827 |
| 去对话处理审批 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | ui/ConsoleScreenController.kt:845 |
| 打开完整任务页 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | ui/ConsoleScreenController.kt:863 |
| (动态文案) | 动态文案;可点;屏幕腿可观察,直点与否看运行时文案 | 后果:普通 | ui/supervisor/SupervisorDashboardScreen.kt:868 ×14 |
| 管理席位（改 ID） › | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | ui/supervisor/SupervisorDashboardScreen.kt:913 |
| 总览 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | ui/ConsoleScreenController.kt:1084 |
| 隐藏 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | ui/ConsoleScreenController.kt:1137 |
| 修改席位 ID | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | ui/supervisor/SupervisorDashboardScreen.kt:1212 |
| 删除席位 | 有文本标签;可点;屏幕腿可观察,现行门禁看标签关键词（目标包免逐项） | 后果:硬危险 | ui/supervisor/SupervisorDashboardScreen.kt:1221 |
| 去对话处理 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | ui/ConsoleScreenController.kt:1261 |
| 查看任务 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | ui/supervisor/SupervisorDashboardScreen.kt:1342 |
| ▸ $path | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | ui/ConsoleScreenController.kt:1367 ×3 |
| 全部 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | ui/ConsoleScreenController.kt:1381 ×2 |
| 返回 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | ui/supervisor/SupervisorDashboardScreen.kt:1501 ×3 |
| 查看连接诊断 | 有文本标签;可点;屏幕腿可观察,现行门禁看标签关键词（目标包免逐项） | 后果:状态变更 | ui/ConsoleScreenController.kt:1522 |
| 去 Agent 页 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | ui/ConsoleScreenController.kt:1553 |
| ${member.name}$suffix | 开关类;标签多在相邻文本;屏幕腿可观察,节点标签可能为空(待修) | 后果:普通 | ui/supervisor/SupervisorDashboardScreen.kt:1581 |
| 查看网络诊断 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | ui/ConsoleScreenController.kt:1596 |
| 代码 Diff 审查 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | ui/supervisor/SupervisorDashboardScreen.kt:2207 |
| 审查总评 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | ui/supervisor/SupervisorDashboardScreen.kt:2211 |
| ↳ $label | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | MainActivity.kt:11995 |
| 暂停 | 有文本标签;可点;屏幕腿可观察,现行门禁看标签关键词（目标包免逐项） | 后果:状态变更 | MainActivity.kt:12395 ×2 |
| 继续 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | MainActivity.kt:12396 ×2 |
| 停止 | 有文本标签;可点;屏幕腿可观察,现行门禁看标签关键词（目标包免逐项） | 后果:状态变更 | MainActivity.kt:12400 |
| 重试 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | MainActivity.kt:12406 |
| 打回返工 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | MainActivity.kt:12412 |
| 改目标 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | MainActivity.kt:12415 |
| ··· | 符号文案无语义标签;可点;屏幕腿可观察可直点但语义不明(待修) | 后果:普通 | MainActivity.kt:12421 |
| 删除 | 有文本标签;可点;屏幕腿可观察,现行门禁看标签关键词（目标包免逐项） | 后果:硬危险 | MainActivity.kt:12535 ×5 |
| 取消 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | MainActivity.kt:12536 ×8 |
| 保存 | 有文本标签;可点;屏幕腿可观察,现行门禁看标签关键词（目标包免逐项） | 后果:状态变更 | MainActivity.kt:12581 ×2 |

### Agent/设备（67 项）

| 按钮文案 | 标签/可点/屏幕腿 | 后果等级 | 来源 |
|---|---|---|---|
| 刷新 Agent 列表 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | layout/screen_agents.xml:42 |
| ＋ 添加 Agent | 有文本标签;可点;屏幕腿可观察,现行门禁看标签关键词（目标包免逐项） | 后果:状态变更 | layout/screen_agents.xml:52 |
| 刷新设备状态 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | layout/screen_agents.xml:101 |
| 刷新 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | ui/McpPluginScreenController.kt:142 |
| 扩展清单 v1 · 查看 / 导入 | 有文本标签;可点;屏幕腿可观察,现行门禁看标签关键词（目标包免逐项） | 后果:状态变更 | ui/McpPluginScreenController.kt:154 |
| 已连接应用 · 批准外部应用连接 | 有文本标签;可点;屏幕腿可观察,现行门禁看标签关键词（目标包免逐项） | 后果:硬危险（批准外部应用连接=授权批准，不得自动代批） | ui/McpPluginScreenController.kt:160 |
| ${preset.name}（网页版） | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | ui/WebSeatManager.kt:171 |
| 已添加 | 有文本标签;可点;屏幕腿可观察,现行门禁看标签关键词（目标包免逐项） | 后果:状态变更 | ui/WebSeatManager.kt:174 |
| ＋ 添加服务器 | 有文本标签;可点;屏幕腿可观察,现行门禁看标签关键词（目标包免逐项） | 后果:状态变更 | ui/McpPluginScreenController.kt:190 |
| 导入配置 | 有文本标签;可点;屏幕腿可观察,现行门禁看标签关键词（目标包免逐项） | 后果:硬危险（导入 MCP 配置，可能含凭证/命令） | ui/McpPluginScreenController.kt:191 |
| ＋ 添加设备 | 有文本标签;可点;屏幕腿可观察,现行门禁看标签关键词（目标包免逐项） | 后果:状态变更 | ui/AgentScreenController.kt:207 |
| 在新设备上安装 Hand | 有文本标签;可点;屏幕腿可观察,现行门禁看标签关键词（目标包免逐项） | 后果:硬危险（远程安装 Hand） | ui/AgentScreenController.kt:210 |
| 自定义 · 已添加 | 有文本标签;可点;屏幕腿可观察,现行门禁看标签关键词（目标包免逐项） | 后果:状态变更 | ui/WebSeatManager.kt:211 |
| 删条目 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | ui/WebSeatManager.kt:212 |
| ＋ 添加 ${custom.displayName} | 有文本标签;可点;屏幕腿可观察,现行门禁看标签关键词（目标包免逐项） | 后果:状态变更 | ui/WebSeatManager.kt:215 |
| 自定义 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | ui/WebSeatManager.kt:219 |
| 打开 / 登录 | 有文本标签;可点;屏幕腿可观察,现行门禁看标签关键词（目标包免逐项） | 后果:硬危险（账号登录/授权） | ui/WebSeatManager.kt:267 |
| 重新检测 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | ui/WebSeatManager.kt:268 |
| 服务的频道 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | ui/WebSeatManager.kt:273 |
| 重新签发令牌 | 有文本标签;可点;屏幕腿可观察,现行门禁看标签关键词（目标包免逐项） | 后果:硬危险（令牌重新签发） | ui/WebSeatManager.kt:278 |
| 保存 Token 并探测工具 | 有文本标签;可点;屏幕腿可观察,现行门禁看标签关键词（目标包免逐项） | 后果:硬危险（Token 凭证保存） | ui/McpPluginScreenController.kt:295 |
| 清除凭证 | 有文本标签;可点;屏幕腿可观察,现行门禁看标签关键词（目标包免逐项） | 后果:硬危险（凭证清除） | ui/McpPluginScreenController.kt:300 |
| 实测验证（一轮真实收发） | 有文本标签;可点;屏幕腿可观察可直点 | 后果:状态变更（资源消耗：一轮真实收发，消耗会员/模型调用） | ui/WebSeatManager.kt:324 |
| 查看高级诊断 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | ui/AgentScreenController.kt:353 |
| 设为当值 | 有文本标签;可点;屏幕腿可观察,现行门禁看标签关键词（目标包免逐项） | 后果:状态变更 | ui/WebSeatManager.kt:375 |
| 输入配对码完成配对 | 有文本标签;可点;屏幕腿可观察,现行门禁看标签关键词（目标包免逐项） | 后果:硬危险（配对授权：建立远程控制信任） | ui/AgentScreenController.kt:376 ×2 |
| 编辑地址 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | ui/AgentScreenController.kt:379 ×2 |
| 删除设备 | 有文本标签;可点;屏幕腿可观察,现行门禁看标签关键词（目标包免逐项） | 后果:硬危险 | ui/AgentScreenController.kt:382 ×2 |
| 取消当值（全部待命） | 有文本标签;可点;屏幕腿可观察,现行门禁看标签关键词（目标包免逐项） | 后果:状态变更 | ui/WebSeatManager.kt:397 |
| 更新 Hand | 有文本标签;可点;屏幕腿可观察,现行门禁看标签关键词（目标包免逐项） | 后果:硬危险（远程更新 Hand） | ui/AgentScreenController.kt:401 |
| 撤销配对 | 有文本标签;可点;屏幕腿可观察,现行门禁看标签关键词（目标包免逐项） | 后果:硬危险（撤销配对/远程信任） | ui/AgentScreenController.kt:404 ×2 |
| 设本机当值 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | ui/WebSeatManager.kt:408 |
| 详情 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | ui/AgentScreenController.kt:416 |
| 发起配对 | 有文本标签;可点;屏幕腿可观察,现行门禁看标签关键词（目标包免逐项） | 后果:硬危险（发起配对授权） | ui/AgentScreenController.kt:474 |
| 重新拉取 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | ui/WebSeatManager.kt:490 |
| 拒绝 | 有文本标签;可点;屏幕腿可观察,现行门禁看标签关键词（目标包免逐项） | 后果:硬危险（配对授权裁决，不得代决） | ui/AgentScreenController.kt:552 |
| 地址 / 命令 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | ui/McpPluginScreenController.kt:566 |
| 请求头 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | ui/McpPluginScreenController.kt:568 |
| 导入 | 有文本标签;可点;屏幕腿可观察,现行门禁看标签关键词（目标包免逐项） | 后果:硬危险（导入插件/配置） | ui/McpPluginScreenController.kt:635 |
| 对话 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | ui/AgentScreenController.kt:697 |
| 指派 | 有文本标签;可点;屏幕腿可观察,现行门禁看标签关键词（目标包免逐项） | 后果:状态变更 | ui/AgentScreenController.kt:699 |
| 测试 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:状态变更（资源消耗：向 Agent 发起测试调用） | ui/AgentScreenController.kt:701 |
| 工具权限 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | ui/AgentScreenController.kt:703 |
| 编辑 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | ui/AgentScreenController.kt:704 ×2 |
| 添加 | 有文本标签;可点;屏幕腿可观察,现行门禁看标签关键词（目标包免逐项） | 后果:状态变更 | ui/WebSeatManager.kt:718 |
| 完成 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | ui/WebSeatManager.kt:773 |
| 检测登录 | 有文本标签;可点;屏幕腿可观察,现行门禁看标签关键词（目标包免逐项） | 后果:状态变更 | ui/WebSeatManager.kt:782 |
| 取消 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | MainActivity.kt:3571 ×20 |
| 自动配对 | 有文本标签;可点;屏幕腿可观察,现行门禁看标签关键词（目标包免逐项） | 后果:硬危险（自动配对授权） | MainActivity.kt:3714 |
| 端口（默认 18743） | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | MainActivity.kt:3885 |
| 工作路径 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | MainActivity.kt:3888 |
| 高级设置（端口 / 公网直连 / 工作路径） | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | MainActivity.kt:3898 ×2 |
| 连接 | 有文本标签;可点;屏幕腿可观察,现行门禁看标签关键词（目标包免逐项） | 后果:状态变更 | MainActivity.kt:3911 ×3 |
| 免命令行远程刷新配对码 | 有文本标签;可点;屏幕腿可观察,现行门禁看标签关键词（目标包免逐项） | 后果:硬危险（远程刷新配对码） | MainActivity.kt:4048 ×3 |
| 确认配对 | 有文本标签;可点;屏幕腿可观察,现行门禁看标签关键词（目标包免逐项） | 后果:硬危险（确认配对授权） | MainActivity.kt:4118 |
| 扫描 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | MainActivity.kt:4332 |
| 添加所选 | 有文本标签;可点;屏幕腿可观察,现行门禁看标签关键词（目标包免逐项） | 后果:状态变更 | MainActivity.kt:4464 |
| 设备截图 | 有无障碍标签;可点性看宿主;屏幕腿可观察 | 后果:硬危险（远程设备截图，隐私） | MainActivity.kt:4708 |
| 删除 | 有文本标签;可点;屏幕腿可观察,现行门禁看标签关键词（目标包免逐项） | 后果:硬危险 | MainActivity.kt:4895 ×7 |
| 保存 | 有文本标签;可点;屏幕腿可观察,现行门禁看标签关键词（目标包免逐项） | 后果:状态变更 | MainActivity.kt:4957 ×3 |
| 导入 JSON | 有文本标签;可点;屏幕腿可观察,现行门禁看标签关键词（目标包免逐项） | 后果:状态变更 | MainActivity.kt:7614 |
| 关闭 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | MainActivity.kt:7615 |
| 预览 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | MainActivity.kt:7625 |
| 保存清单 | 有文本标签;可点;屏幕腿可观察,现行门禁看标签关键词（目标包免逐项） | 后果:状态变更 | MainActivity.kt:7632 |
| 移除 | 有文本标签;可点;屏幕腿可观察,现行门禁看标签关键词（目标包免逐项） | 后果:状态变更 | MainActivity.kt:14339 ×2 |
| 打开浏览器 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | MainActivity.kt:17768 |
| 取消登录 | 有文本标签;可点;屏幕腿可观察,现行门禁看标签关键词（目标包免逐项） | 后果:状态变更 | MainActivity.kt:17772 |

### 模型（23 项）

| 按钮文案 | 标签/可点/屏幕腿 | 后果等级 | 来源 |
|---|---|---|---|
| ✓ | 符号文案无语义标签;可点;屏幕腿可观察可直点但语义不明(待修) | 后果:普通 | ui/BrainListRowView.kt:46 |
| ··· | 符号文案无语义标签;可点;屏幕腿可观察可直点但语义不明(待修) | 后果:普通 | ui/BrainListRowView.kt:52 |
| 常用模型服务商 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | layout/screen_models.xml:56 |
| 免费 token 模型服务商 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | layout/screen_models.xml:67 |
| 自动发现设备上的模型 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | layout/screen_models.xml:80 |
| 智能路由（自动切换模型） | 开关类;标签多在相邻文本;屏幕腿可观察,节点标签可能为空(待修) | 后果:普通 | layout/screen_models.xml:93 |
| 允许付费模型作为备选 | 开关类;标签多在相邻文本;屏幕腿可观察,节点标签可能为空(待修) | 后果:状态变更（付费风险开关：允许付费模型备选） | layout/screen_models.xml:102 |
| 路由降级链配置 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | layout/screen_models.xml:119 |
| 测试连接 | 有文本标签;可点;屏幕腿可观察,现行门禁看标签关键词（目标包免逐项） | 后果:状态变更（资源消耗：测试连接可能发起模型调用） | layout/screen_models.xml:232 |
| 保存模型 | 有文本标签;可点;屏幕腿可观察,现行门禁看标签关键词（目标包免逐项） | 后果:状态变更 | layout/screen_models.xml:243 |
| 已添加的模型（0） | 有文本;XML未声明可点(靠代码接线);屏幕腿可观察,文本节点可点性NOT_RUN | 后果:状态变更 | layout/screen_models.xml:261 |
| 截图 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:硬危险（远程设备截图，隐私） | MainActivity.kt:4759 ×2 |
| 状态 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | MainActivity.kt:4807 ×2 |
| 完成 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | MainActivity.kt:4882 |
| 取消 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | MainActivity.kt:16726 ×9 |
| 保存 | 有文本标签;可点;屏幕腿可观察,现行门禁看标签关键词（目标包免逐项） | 后果:状态变更 | MainActivity.kt:16768 ×3 |
| ＋ 添加大脑… | 有文本标签;可点;屏幕腿可观察,现行门禁看标签关键词（目标包免逐项） | 后果:状态变更 | MainActivity.kt:17844 |
| ＋ 重新添加 ${seed.label} | 有文本标签;可点;屏幕腿可观察,现行门禁看标签关键词（目标包免逐项） | 后果:状态变更 | MainActivity.kt:17864 ×2 |
| 关闭 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | MainActivity.kt:18063 |
| 删除 | 有文本标签;可点;屏幕腿可观察,现行门禁看标签关键词（目标包免逐项） | 后果:硬危险 | MainActivity.kt:18547 ×2 |
| 添加所选 | 有文本标签;可点;屏幕腿可观察,现行门禁看标签关键词（目标包免逐项） | 后果:状态变更 | MainActivity.kt:19134 |
| 保存并继续 | 有文本标签;可点;屏幕腿可观察,现行门禁看标签关键词（目标包免逐项） | 后果:状态变更 | MainActivity.kt:19279 |
| 开始扫描 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | MainActivity.kt:19351 |

### 设置（66 项）

| 按钮文案 | 标签/可点/屏幕腿 | 后果等级 | 来源 |
|---|---|---|---|
| 返回 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | layout/screen_settings.xml:22 |
| ‹ 返回 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | ui/SettingsInfoScreens.kt:44 |
| 仓库授权 | 有文本;XML未声明可点(靠代码接线);屏幕腿可观察,文本节点可点性NOT_RUN | 后果:硬危险 | layout/screen_settings.xml:68 |
| 设备同步 | 有文本;XML未声明可点(靠代码接线);屏幕腿可观察,文本节点可点性NOT_RUN | 后果:普通 | layout/screen_settings.xml:69 |
| MCP | 有文本;XML未声明可点(靠代码接线);屏幕腿可观察,文本节点可点性NOT_RUN | 后果:普通 | layout/screen_settings.xml:70 |
| 关于 | 有文本;XML未声明可点(靠代码接线);屏幕腿可观察,文本节点可点性NOT_RUN | 后果:普通 | layout/screen_settings.xml:71 |
| ChatGPT 登录 | 有文本标签;可点;屏幕腿可观察,现行门禁看标签关键词（目标包免逐项） | 后果:硬危险（账号登录/授权） | layout/screen_settings.xml:103 |
| 退出 | 有文本标签;可点;屏幕腿可观察,现行门禁看标签关键词（目标包免逐项） | 后果:状态变更 | layout/screen_settings.xml:113 |
| 去一键安装 | 有文本标签;可点;屏幕腿可观察,现行门禁看标签关键词（目标包免逐项） | 后果:硬危险（安装 Hand） | ui/HandUpdateController.kt:119 |
| 设置 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | ui/SettingsHomeController.kt:119 |
| 完成 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | ui/SettingsHomeController.kt:121 |
| 知道了 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | ui/HandUpdateController.kt:123 ×2 |
| 切换账号 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | layout/screen_settings.xml:133 |
| 更新 | 有文本标签;可点;屏幕腿可观察,现行门禁看标签关键词（目标包免逐项） | 后果:硬危险（更新 Hand） | ui/HandUpdateController.kt:136 |
| 取消登录 | 有文本标签;可点;屏幕腿可观察,现行门禁看标签关键词（目标包免逐项） | 后果:状态变更 | layout/screen_settings.xml:145 |
| 当前模型：未选择 | 有文本;XML未声明可点(靠代码接线);屏幕腿可观察,文本节点可点性NOT_RUN | 后果:普通 | layout/screen_settings.xml:187 |
| 刷新模型列表 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | layout/screen_settings.xml:201 ×4 |
| 选择模型 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | layout/screen_settings.xml:212 |
| 高级配置 | 有文本;XML未声明可点(靠代码接线);屏幕腿可观察,文本节点可点性NOT_RUN | 后果:普通 | layout/screen_settings.xml:257 |
| 保存 | 有文本标签;可点;屏幕腿可观察,现行门禁看标签关键词（目标包免逐项） | 后果:状态变更 | ui/AppUpdateSettings.kt:351 ×3 |
| 保存并选用 | 有文本标签;可点;屏幕腿可观察,现行门禁看标签关键词（目标包免逐项） | 后果:状态变更 | layout/screen_settings.xml:351 ×5 |
| 清除密钥 | 有文本标签;可点;屏幕腿可观察,现行门禁看标签关键词（目标包免逐项） | 后果:硬危险（密钥清除） | layout/screen_settings.xml:362 ×4 |
| 检查平台连接 | 有文本标签;可点;屏幕腿可观察,现行门禁看标签关键词（目标包免逐项） | 后果:状态变更 | layout/screen_settings.xml:663 |
| 清除席位 ID | 有文本标签;可点;屏幕腿可观察,现行门禁看标签关键词（目标包免逐项） | 后果:状态变更 | layout/screen_settings.xml:691 |
| 常用模型服务商 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | layout/screen_settings.xml:845 |
| 免费 token 模型服务商 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | layout/screen_settings.xml:856 |
| 自动发现设备上的模型 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | layout/screen_settings.xml:869 |
| 智能路由（自动切换模型） | 开关类;标签多在相邻文本;屏幕腿可观察,节点标签可能为空(待修) | 后果:普通 | layout/screen_settings.xml:882 |
| 允许切到付费模型 | 开关类;标签多在相邻文本;屏幕腿可观察,节点标签可能为空(待修) | 后果:状态变更（付费风险开关：允许切到付费模型） | layout/screen_settings.xml:891 |
| 选择路由池模型 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | layout/screen_settings.xml:908 |
| 测试连接 | 有文本标签;可点;屏幕腿可观察,现行门禁看标签关键词（目标包免逐项） | 后果:状态变更（资源消耗：测试连接可能发起调用） | layout/screen_settings.xml:1013 |
| 保存 | 有文本标签;可点;屏幕腿可观察,现行门禁看标签关键词（目标包免逐项） | 后果:状态变更 | layout/screen_settings.xml:1024 |
| 验证一次（会消耗一次会员调用） | 有文本标签;可点;屏幕腿可观察可直点 | 后果:状态变更（资源消耗/付费风险：消耗一次会员调用） | layout/screen_settings.xml:1092 |
| 平台地址　未配置 | 有文本;XML未声明可点(靠代码接线);屏幕腿可观察,文本节点可点性NOT_RUN | 后果:普通 | layout/screen_settings.xml:1115 |
| 发现附近的平台 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | layout/screen_settings.xml:1142 |
| 输入配对码连接 | 有文本标签;可点;屏幕腿可观察,现行门禁看标签关键词（目标包免逐项） | 后果:硬危险（配对码连接=配对授权） | layout/screen_settings.xml:1170 |
| 扫码连接 | 有文本标签;可点;屏幕腿可观察,现行门禁看标签关键词（目标包免逐项） | 后果:硬危险（扫码配对授权） | layout/screen_settings.xml:1189 |
| 粘贴配对链接连接 | 有文本标签;可点;屏幕腿可观察,现行门禁看标签关键词（目标包免逐项） | 后果:硬危险（配对链接连接=配对授权） | layout/screen_settings.xml:1200 |
| 保存授权 | 有文本标签;可点;屏幕腿可观察,现行门禁看标签关键词（目标包免逐项） | 后果:硬危险 | layout/screen_settings.xml:1342 ×3 |
| 清除授权 | 有文本标签;可点;屏幕腿可观察,现行门禁看标签关键词（目标包免逐项） | 后果:硬危险 | layout/screen_settings.xml:1353 ×3 |
| 保存平台地址 | 有文本标签;可点;屏幕腿可观察,现行门禁看标签关键词（目标包免逐项） | 后果:状态变更 | layout/screen_settings.xml:1536 |
| 地址状态　未配置 | 有文本;XML未声明可点(靠代码接线);屏幕腿可观察,文本节点可点性NOT_RUN | 后果:普通 | layout/screen_settings.xml:1547 |
| 保存凭证 | 有文本标签;可点;屏幕腿可观察,现行门禁看标签关键词（目标包免逐项） | 后果:硬危险（凭证保存） | layout/screen_settings.xml:1585 |
| 清除凭证 | 有文本标签;可点;屏幕腿可观察,现行门禁看标签关键词（目标包免逐项） | 后果:硬危险（凭证清除） | layout/screen_settings.xml:1596 |
| 加载频道列表并选择 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | layout/screen_settings.xml:1636 |
| 保存手动频道 ID | 有文本标签;可点;屏幕腿可观察,现行门禁看标签关键词（目标包免逐项） | 后果:状态变更 | layout/screen_settings.xml:1670 |
| 本机地址　— | 有文本;XML未声明可点(靠代码接线);屏幕腿可观察,文本节点可点性NOT_RUN | 后果:普通 | layout/screen_settings.xml:1710 |
| 开启内网服务 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:硬危险（开启内网服务，对外暴露服务面） | layout/screen_settings.xml:1719 |
| 签发成员令牌 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:硬危险（成员令牌签发） | layout/screen_settings.xml:1761 |
| 机主令牌（在其他设备上以机主身份连入） | 有文本标签;可点;屏幕腿可观察可直点 | 后果:硬危险（机主令牌，机主身份连入） | layout/screen_settings.xml:1772 |
| 撤销成员令牌 | 有文本标签;可点;屏幕腿可观察,现行门禁看标签关键词（目标包免逐项） | 后果:硬危险（成员令牌撤销） | layout/screen_settings.xml:1792 |
| chatgpt | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | layout/screen_settings.xml:1833 |
| App 生成 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | layout/screen_settings.xml:1847 |
| 生成 Token | 有文本标签;可点;屏幕腿可观察可直点 | 后果:硬危险（Token 生成） | layout/screen_settings.xml:1861 |
| 检查全部设备更新（点按检查） | 有文本;XML未声明可点(靠代码接线);屏幕腿可观察,文本节点可点性NOT_RUN | 后果:状态变更 | layout/screen_settings.xml:1982 |
| 检查更新 | 有文本;XML未声明可点(靠代码接线);屏幕腿可观察,文本节点可点性NOT_RUN | 后果:状态变更 | layout/screen_settings.xml:2071 |
| 下载并安装 | 有文本;XML未声明可点(靠代码接线);屏幕腿可观察,文本节点可点性NOT_RUN | 后果:硬危险（下载并安装更新） | layout/screen_settings.xml:2084 |
| 连接 Google Drive | 有文本;XML未声明可点(靠代码接线);屏幕腿可观察,文本节点可点性NOT_RUN | 后果:硬危险（第三方账号授权连接） | layout/screen_settings.xml:2098 |
| 断开 Google Drive | 有文本;XML未声明可点(靠代码接线);屏幕腿可观察,文本节点可点性NOT_RUN | 后果:硬危险（断开第三方授权连接） | layout/screen_settings.xml:2111 |
| 高级信息 | 有文本;XML未声明可点(靠代码接线);屏幕腿可观察,文本节点可点性NOT_RUN | 后果:普通 | layout/screen_settings.xml:2125 |
| 复制 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | MainActivity.kt:15438 |
| 关闭 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | MainActivity.kt:15443 ×4 |
| 生成令牌 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:硬危险（令牌生成） | MainActivity.kt:15477 |
| 取消 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | MainActivity.kt:15484 ×5 |
| 复制令牌 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:硬危险（令牌复制到剪贴板，凭证外泄面） | MainActivity.kt:15588 ×3 |
| ✓ | 符号文案无语义标签;可点;屏幕腿可观察可直点但语义不明(待修) | 后果:普通 | MainActivity.kt:17911 |

### 开发者诊断（13 项）

| 按钮文案 | 标签/可点/屏幕腿 | 后果等级 | 来源 |
|---|---|---|---|
| 导入 opencode 安装包 | 有文本标签;可点;屏幕腿可观察,现行门禁看标签关键词（目标包免逐项） | 后果:硬危险（导入安装包） | MainActivity.kt:14617 ×2 |
| 下载 / 重试 opencode | 有文本标签;可点;屏幕腿可观察,现行门禁看标签关键词（目标包免逐项） | 后果:硬危险（下载/安装 opencode） | MainActivity.kt:14623 ×2 |
| 刷新 opencode 状态 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | MainActivity.kt:14641 ×2 |
| 全 App 体检 Doctor | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | MainActivity.kt:14664 ×2 |
| 开启屏幕腿（系统无障碍设置） | 有文本标签;可点;屏幕腿可观察可直点 | 后果:硬危险（开启屏幕腿=开启远程控制能力） | MainActivity.kt:14687 ×2 |
| 批准屏幕腿待确认动作 | 有文本标签;可点;屏幕腿可观察,现行门禁看标签关键词（目标包免逐项） | 后果:硬危险（授权批准动作，不得由屏幕腿自动代批） | MainActivity.kt:14697 ×2 |
| 拒绝屏幕腿待确认动作 | 有文本标签;可点;屏幕腿可观察,现行门禁看标签关键词（目标包免逐项） | 后果:硬危险（授权裁决，不得由屏幕腿代决） | MainActivity.kt:14712 ×2 |
| 屏幕腿急停 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | MainActivity.kt:14721 ×2 |
| 屏幕腿恢复（人工） | 有文本标签;可点;屏幕腿可观察,现行门禁看标签关键词（目标包免逐项） | 后果:硬危险（恢复屏幕腿远程控制，人工） | MainActivity.kt:14729 ×2 |
| 终端 Shell（P3 沙盒） | 有文本标签;可点;屏幕腿可观察可直点 | 后果:硬危险（终端 Shell，命令执行面） | MainActivity.kt:14736 ×2 |
| 保存中继配置 | 有文本标签;可点;屏幕腿可观察,现行门禁看标签关键词（目标包免逐项） | 后果:硬危险（中继配置，远程通道配置） | MainActivity.kt:14750 ×2 |
| 关闭 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | MainActivity.kt:14801 |
| 运行 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | MainActivity.kt:14802 |

### 其他（5 项）

| 按钮文案 | 标签/可点/屏幕腿 | 后果等级 | 来源 |
|---|---|---|---|
| drawer_handle | 有无障碍标签;可点性看宿主;屏幕腿可观察 | 后果:普通 | ui/common/CommonDrawerSheet.kt:48 |
| 创建任务 | 有文本标签;可点;屏幕腿可观察,现行门禁看标签关键词（目标包免逐项） | 后果:状态变更 | ui/CreateTaskDialog.kt:64 |
| 查看记录详情 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | ui/TaskEventSummary.kt:125 |
| ${event.kind}\n${event.detail} | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | ui/TaskEventSummary.kt:128 |
| 取消 | 有文本标签;可点;屏幕腿可观察可直点 | 后果:普通 | ui/ListDialog.kt:222 |

附录合计 375 项（去重后；分节 65+22+44+70+67+23+66+13+5=375，实际表格行同为 375，round 3 仅修正后果分类、未增删条目）。原始抽取条数未保留可复现脚本/去重映射，删除原原始条数声明。验证：源码静态核对，NOT_RUN 真机/模拟器。CI：docs-only，Gate success 不等于编译/测试真跑，skipped 如实标注（见文首 CI 口径）。

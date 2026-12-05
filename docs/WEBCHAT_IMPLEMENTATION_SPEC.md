# 网页 Chat 实施规格：App 宿主、八站驱动与当值轮换

**版本：** 1.0（2026-12-02）  
**状态：** 实施规格；八站当前均为 `observe_only`，无任何已验证的登录态发送/抽取/完成能力  
**基线：** [`WEBCHAT_FRAMEWORK_DESIGN.md`](./WEBCHAT_FRAMEWORK_DESIGN.md)，批准分支 `docs/webchat-framework-design-20261202`，基线提交 `a6cf3cc4`  
**相关调研：** [`webchat-driver-research.md`](./webchat-driver-research.md)（豆包、DeepSeek、千问、Kimi 的未登录公开页面观察）  
**目标宿主：** App 内嵌浏览器；Mac 四条脚本桥仅为守夜存量，不是产品主线。

---

## 0. 决策摘要与不可变边界

1. App 只编排由用户明确授权的指定站点、指定聊天页和指定话题线。页面登录由用户在浏览器或 OS 认证组件中自行完成。密码、短信/邮件验证码、扫码授权数据、恢复码、Cookie、OAuth authorization code/token 均不得进入 App、DriverContext、日志、持久化存储或任务负载。
2. `DriverContext` 是能力受限的单站、单页、短生命周期句柄；不能枚举其他标签、读写浏览器配置文件、导出存储、跨 origin 操作或自行切账号。业务核心不直接触碰 DOM。
3. 八个驱动一律从 `observe_only` 起步；在用户授权的隔离测试账号/设备上，`sendMessage`、`extractLatestReply`、`waitForReply` 完成判断三项全部经过实测且通过对应契约测试后，才能单站设置 `ready=true`。未验证时不得自动发送，UI 只可展示观察结果或请求用户人工确认。
4. 所有发送都是至多一次。提交结果不确定则置 `SUBMISSION_UNKNOWN` 并冻结该话题线的自动发送；不得重试提交、切别的账号/站点代发或切换实例抢答。
5. Google 账号登录必须跳到 OS/平台支持的受信系统浏览器或认证组件完成；禁止在嵌入式 WebView 内承载 Google OAuth。不得回拷 Cookie、令牌、授权码或浏览器存储；外跳回来若内嵌站点没有可验证的登录态，显示“请在主浏览器继续/手动返回”，不做隐式会话桥接。
6. 席位属于账号而非某一设备。一个话题线同一时刻仅一个实例拥有发送租约；同一席位的多端也必须经平台 `active instance` 与认领机制串行化。
7. 页面出现验证码/CAPTCHA、挑战页、风险提示、条款拦截、限流或结构漂移，立即 fail closed，交由用户人工处置；不模拟真人、不规避访问控制、不代理轮换 IP、不轮换账号逃避额度。

## 1. 规范术语与状态

### 1.1 状态模型

| 维度 | 状态 | 语义 |
|---|---|---|
| 驱动门 | `observe_only` | 允许识别页面、登录提示及非敏感页面状态；不得代表用户提交消息。八站初始状态。 |
| 驱动门 | `ready` | 对当前版本、宿主和站点组合，发送回执、最新回复归属及可靠完成判定三项均有已授权端到端证据；站点 kill switch 未关闭。 |
| 驱动门 | `disabled` | 用户/策略/运维逐站关闭；不创建新操作，不向站点发送；保留必要的本地状态以供人工恢复。 |
| 登录态 | `authenticated` / `login_required` / `challenge` / `restricted` / `unknown` | 只依据当前被授权页内可见证据判定；不以 landing page 可打开推断已认证。 |
| 请求态 | `accepted` / `submission_unknown` / `rejected` | `accepted` 需观测到本轮用户消息进入目标对话；点击发生但无法确认时必须 unknown。 |
| 回复态 | `streaming` / `complete` / `unknown` | `complete` 要求明确停止生成证据或“节点稳定窗口 + 无生成提示”等已实测的组合信号；DOM 静默单独不足。 |
| 运行态 | `on_duty` / `standby` / `resting` / `offline` / `manual_handoff` | 账号席位多端状态。额度限制进入 resting；人工接管时暂停自动驱动。 |

### 1.2 错误码映射约束

沿用框架的 `DriverErrorCode`。站点特有原文不得写入日志；错误映射只保留类别、站点、阶段、可重试性和安全证据键。

| 页面/驱动情况 | 统一结果 | 自动化行为 |
|---|---|---|
| 明确登录页/会话已失效 | `LOGIN_REQUIRED` / `SESSION_EXPIRED` | 停止发送；显示在站点页面由用户登录。 |
| 验证码、扫码确认、Google OAuth 页面、风险挑战 | `LOGIN_CHALLENGE` | 暂停驱动；打开人工接管入口，不读取验证码/二维码 payload。 |
| 账号/区域/组织策略不允许，站点明示不可用 | `ACCESS_RESTRICTED` | 关闭该次任务，不切换账号规避。 |
| 明示额度/频率限制 | `RATE_LIMITED` | 话题线保持不应答；席位进入 `resting`，登记恢复时间或探测策略。 |
| composer/发送目标不存在或多个候选 | `SELECTOR_NOT_FOUND` / `AMBIGUOUS_TARGET` | 最多只做无副作用的重新观察；不点击近似控件，不发送。 |
| 消息可能已发出但回执不确定 | `SUBMISSION_UNKNOWN` | 记录本地幂等键和 conversation 映射；同一话题线冻结发送，人工核实。 |
| 回答超时、有部分文本 | `REPLY_TIMEOUT`，completion=`unknown` | 可展示“部分/未确认完成”，不能把部分文本作为已完成答案转发。 |
| 错误横幅/服务故障/断网 | `SITE_ERROR` / `NETWORK_ERROR` | 依错误证据停机或有限只读恢复；不能重新提交原消息。 |
| 页面/会话归属无法证明 | `SESSION_UNKNOWN` / `REPLY_AMBIGUOUS` | 不抽取、不转发，不猜测当前会话。 |

## 2. App 宿主接口规格

### 2.1 组件责任与信任边界

- **App Host**：创建受限内嵌浏览器容器；在用户选定站点时打开配置 origin；提供页面可见性、用户焦点、输入/点击、可访问性树/授权 DOM 查询、页面事件、超时/取消和人工接管 UI。只能操作明确授权的当前页。
- **Site Page Handle**：宿主签发的不透明、进程内句柄；绑定 `siteId + origin + tabId + generation`。不能序列化、写磁盘、发至 Core 或跨用户/会话复用。导航离开允许 origin、页面关闭、用户撤销或容器销毁时立即失效。
- **WebChatDriver**：仅使用 Host 提供的受限动作和自身站点策略；不接触 OS keychain、密码管理器、Cookie jar、完整浏览器 profile、其他标签页或用户剪贴板。不得将 selector 返回为站点外可调用的任意执行能力。
- **Core**：负责线程映射、幂等、当值仲裁、消息路由、暂停/恢复和审计；只接收结构化 `SessionRef`、操作状态及经授权的回复文本，不读 DOM、不读取凭证。
- **OS Auth Component**：系统浏览器 / ASWebAuthenticationSession 等受信认证界面。Google 授权只走此边界。它不向 App 回传浏览器 Cookie 或 OAuth bearer token；如 OS 返回仅用于完成标准 OAuth 协议的临时结果，也不得被复用作网页 Cookie 或记录到日志。

### 2.2 `DriverContext` 暴露面

以下为实现契约伪签名，不要求特定 UI/WebView 技术。仅显式列出的最小能力可访问，调用结果均结构化、可取消且有超时。

```ts
type DriverContext = {
  siteId: SiteId;
  page: SitePageHandle;                 // 不透明、单页、进程内
  originPolicy: { allowedOrigins: string[]; externalAuth: "system_browser_only" };
  host: {
    getCurrentUrl(): Promise<SafeUrl>;  // 返回去除 query/hash 敏感值的 URL
    navigate(url: AllowedUrl, opts: { timeoutMs: number; signal?: AbortSignal }): Promise<void>;
    getVisibility(): Promise<"visible" | "hidden" | "unknown">;
    accessibilitySnapshot(opts: SnapshotOptions): Promise<AccessibleTree>;
    queryAuthorizedDom(query: ReadOnlyDomQuery): Promise<DomObservation[]>;
    perform(action: SemanticAction, opts: ActionOptions): Promise<ActionObservation>;
    subscribe(events: PageEventName[], cb: SafePageEvent): Unsubscribe;
    openTrustedSystemBrowser(url: ApprovedAuthUrl): Promise<AuthHandoffResult>;
    requestHumanTakeover(reason: TakeoverReason): Promise<void>;
  };
  clock: { now(): string; sleep(ms: number, signal?: AbortSignal): Promise<void> };
  limits: { actionTimeoutMs: number; maxTextBytes: number; stableWindowMs: number };
  cancellation: AbortSignal;
  consent: { grantId: string; siteId: SiteId; origin: string; scope: ConsentScope; expiresAt: string };
  diagnostics: SafeDiagnosticSink;      // 只收状态/枚举/证据键，不收正文或凭证
};
```

`SafeUrl` 对 URL query、fragment、userinfo 中的 token/secret/code/state 等值必须删除或掩码；驱动只用经白名单解析后的 origin 和允许路由。`ReadOnlyDomQuery` 仅允许查询已授权当前页面的可访问名称、角色、标签、属性和树位置；禁止任意 JS 执行、脚本注入、网络响应拦截、localStorage/IndexedDB/Cookie 读取、跨 frame 脚本或任意 XPath 执行。`SemanticAction` 只允许 `focus`、`typeAuthorizedText`、`clickUniqueVisibleTarget`、`pressSubmitKey`、`scrollWithinPage` 等有限动作，并要求命中唯一可见目标；不暴露任意坐标点击或任意脚本执行。

### 2.3 生命周期与句柄安全

1. 用户在 App 的站点选择器中选择站点；Host 创建新的 `siteGeneration` 和页句柄并导航到登记入口。切换站点、撤销授权、用户关闭 tab、origin 非白名单导航、App 退出时递增 generation 并废弃旧句柄。
2. `openConversation` 每一步重新校验句柄 generation、`siteId`、当前 origin、opt-in grant 和逐站 kill switch。任一校验失败即 `INVALID_ORIGIN` / `CANCELLED` / `ACCESS_RESTRICTED`，不得继续点击。
3. 句柄不暴露可复制的会话 Cookie，不写入数据库。持久化只允许随机 `grantId`、站点 ID、用户授权时间/范围、站点数据清除状态和非敏感会话映射；会话 ID 若被认为敏感，需设备本地加密存储且不可用于认证。
4. 页面刷新后句柄可保留，但已定位的 `ComposerRef`、节点引用和可访问树节点一律视为失效，必须重新定位并验证页面/会话。
5. `close(ctx)` 幂等地取消监听/等待器、销毁句柄引用；不清理用户本人站点 Cookie，除非用户明确点击“清除该站点本地数据”。

### 2.4 登录态边界

- 登录、改密、MFA、短信或邮件验证码、扫码确认、恢复码、账户恢复均由用户自己在站点 UI 或受信 OS 组件中完成。App 不提供密码输入代理、不读取输入事件、不截屏 OCR 验证码、不监听剪贴板、不观察二维码内容。
- 手机号、邮箱等可见账户标识仅在登录 UI 由站点自身呈现；除非用户另行授权明确的配置保存功能，否则 App 不提取、不绑定用户身份。
- `checkLoginState` 仅回报 `authenticated/login_required/challenge/restricted/unknown` 与不含正文的证据类别；只有看到站点经确认的登录后聊天 UI 且账号功能可以访问，才可能为 authenticated。仅能打开首页、历史侧栏或输入壳不构成认证证据。
- 系统浏览器 OAuth 外跳没有 Cookie 回拷。不要用共享 cookie store、剪贴板、URL query 或自定义深链把浏览器登录态带回 App。外跳结束后只可再次观察目标站点页面是否已自然呈现已登录状态；否则转人工继续。

### 2.5 首次授权 Opt-in 文案要点

首次启用每个站点前单独显示，不得用一次总授权覆盖八站。授权 UI 必须展示：

1. 明确站点名称、官方 origin、当前账户/会话由用户自己确认；本功能仅针对当前对话页，不读取其他标签。
2. 网页驱动可能读取用户在当前页面可见的消息和答案，并在用户触发任务后向该站点输入、发送指定内容；将把符合任务授权范围的回复交给指定对话线程。
3. App 不接收/存储密码、验证码、Cookie 或浏览器认证数据；Google 登录会外跳到受信系统浏览器，App 不回拷 Cookie。
4. 服务方可能触发验证码、异常登录检查、用量限制或暂停；网页布局改变也可能导致读写失败。遇到不确定发送将停止，不会自动重复发送或切换账号。
5. 明确站点启用范围、触发源、可见提示、保留期限、撤销方式和每站 kill switch；提供“仅观察”“允许本次发送”两级选择，默认“仅观察”。
6. 用户确认其有权处理该会话内容，并自行判断站点条款、账号资格及组织规则允许此用途。

可用短文案基线：

> 启用后，App 仅在你选择的 **{站点 origin} 当前聊天页**读取可见对话，并在你触发指定任务时代表你输入和发送消息。请自行登录；App 不接触密码、验证码或 Cookie。站点可能要求验证或限制账号。若页面变化或发送状态不确定，App 会停止，不会重发。你可随时暂停此站点并人工接管。请确认你有权授权处理该对话，并确认此用途符合站点及组织规则。

### 2.6 逐站 Kill Switch 与人工接管入口

每站至少有三个互相独立的开关：`enabled`（用户授权）、`ready`（工程验证门）、`killSwitch`（全局/运行安全停机）。真正可发须同时满足 `enabled && ready && !killSwitch && consent.valid && activeInstance`。任一为 false 均只读或拒绝。

Kill switch 设置顺序：先原子阻止新 `sendMessage`；中止尚未提交的动作；对已进入点击/提交临界区的动作返回 unknown（绝不可重发）；保留线程 `submission_unknown` 锁；再释放页面监听和认领；发站点级安全事件。用户重新启用也不得清除此锁，必须先核实当前站点对话或由用户显式解决。

每个站点页面提供常驻“暂停并接管”入口。点击后：停止自动动作、释放未提交的线程认领（已提交/unknown 则不释放发送责任）、聚焦当前站点页面、显示安全原因和待核对线程/消息状态；将控制权交给用户。恢复需用户确认状态并重新校验页句柄、origin、会话映射和 ready gate。

## 3. 八站驱动实施规格

### 3.1 实施共规与定位策略

- 只允许站点本身已观察到的语义控件作为候选。优先级为可访问性 role/name、可见文本、语义属性和稳定 label；禁止把猜测 CSS class、虚构 `data-*` 属性或“常见 ChatGPT selector”写成已验证定位器。
- 下表 `候选` 指可在授权环境重新观察后验证的定位家族，不是已经核验的 DOM selector。未授权登录/未登录时不可见的 composer、发送、回复节点及完成指示必须显式保持 `unverified`。
- `sendMessage` 的站点实施算法必须：锁定会话 ID 与本轮消息基线 → 唯一 composer 验证 → 输入消息 → 校验输入确已出现且内容长度符合限制 → 唯一提交动作 → 观察本轮用户消息新增/提交状态。输入成功但回执不明确统一为 `SUBMISSION_UNKNOWN`。禁止空输入、双击、回车/按钮双路同时触发。
- `createConversation` 只在用户明确要求新会话时执行；优先用经授权实测的“新对话”语义控件；执行前检查 composer 是否有未发送文本，若有则 `COMPOSER_DISABLED`/人工确认，不清空内容。新建后需确认 URL/显式页面状态变化，否则 `SESSION_UNKNOWN`。
- `conversationId` 映射：优先采用站点页面公开 URL 路径中稳定、不敏感且只读观察到的会话标识；否则只用本地随机 `localConversationKey` 绑定经过验证的 page generation + origin + 会话创建时间/标题的不可逆指纹。不得用完整 URL query/hash、账号标识、cookie 或消息正文生成 ID。稳定站点 ID 语义未确认时，`conversationId` 留空且禁止自动 resume。
- 站点错误/额度状态先识别明确可见错误类别，映射为统一码；避免保存或转发整段错误页面。模糊错误返回 `SITE_ERROR` / `GENERATION_STATE_UNKNOWN`，停发等待人工查看。
- 完成检测只有获得当前站点授权实测证据后才启用：优先已验证的生成状态控件/完成标记；否则以新 assistant 节点增长停止、跨经验证的稳定窗口不变、且无活跃生成提示的组合判定。固定 sleep、网络 idle、页面失焦或静态快照不得作为充分证据。

### 3.2 海外四站

| 站点 | 页面与登录态判定 | Composer / 发送 / 新会话 | 会话 ID 映射 | 完成与回复抽取 | 错误/限流映射与当前门 |
|---|---|---|---|---|---|
| **ChatGPT** | 入口 `https://chatgpt.com/`。登录页/已登录聊天页/挑战页需要通过可访问树、明确页面标题/可见认证控件及允许 origin 的组合识别；具体登录选择器未验证。已知可用登录方式可能含邮箱及原先绑定的 Google/Microsoft/Apple；不代用户选方式、不自动填凭证。Google 路径按 §2.4 外跳。 | 已登录 composer 的 role/name、textarea/contenteditable、发送按钮名称、停止生成按钮和新对话入口均未核验；只列这些为语义候选，实测前一律 `SELECTOR_NOT_FOUND`/observe only。若多个输入区或模型/工具弹层出现则拒绝，不猜。 | 允许 origin 为 `chatgpt.com`；路径可观察但不得假设具体结构。路径中经核验的 conversation id 可本地映射；新会话确认前不绑定。任何 query/hash 忽略并脱敏。 | 只在新发送后的目标会话基线中找 assistant 新增/变化节点；多模态、工具卡片与引用项按 DOM 阅读顺序作分段类型，不从历史回答推断本轮。完成按钮/标记、消息语义属性和 streaming 状态全部未验证。 | 明确登录/风险验证→`LOGIN_REQUIRED`/`LOGIN_CHALLENGE`；Cloudflare/风控环→`ACCESS_RESTRICTED`；明确额度/频率提示→`RATE_LIMITED`。网站错误未知时 `SITE_ERROR`。`ready=false`。 |
| **Claude** | 入口 `https://claude.ai/`。页面必须与登录/注册页区别；页面可用不等于会话认证。公开登录事实包括 Google 或邮箱安全链接，某些新注册/场景可要求手机号验证；邮件链接/验证码全部由用户处理。Google 外跳。登录后判定 DOM 未验证。 | composer、提交、停止生成、新对话及编辑器标记一律未验证；候选限于授权后观测到的 textbox/可访问名称按钮。不得按历史页面猜 class。只准单一路径提交，回执不明 unknown。 | 白名单 `claude.ai`。会话路由 ID 的稳定性未在本单独立实测；必须验证 path ID 与页面会话一致后映射，否则只用本地随机 key 并将 resume 标为 unsupported。 | 最新 assistant 消息、artifact/工具内容、结束状态均未实测。抽取需排除用户消息、系统卡、历史消息；多块输出按可见顺序合并并保留类型。无明确停止证据则 completion unknown。 | 登录挑战/邮件验证→`LOGIN_CHALLENGE`；访问策略/套餐限制→`ACCESS_RESTRICTED`；明确 rate limit→`RATE_LIMITED`。不得把订阅限制绕为自动重试。`ready=false`。 |
| **Gemini** | 入口 `https://gemini.google.com/`。部分能力可能未登录可用；需识别当前页实际是否已认证及是否有访问资格，不把 landing page 当 authenticated。所有 Google 登录在系统受信浏览器/OAuth 组件完成，不在 WebView。不得期待 Cookie 同步。 | 登录后输入框、发送、停止生成、新对话元素及其语义未验证。观察到可见聊天壳只允许报告页面状态；提交必须等授权实测确认唯一输入和发送控件。 | origin `gemini.google.com`；如需跨域认证则只允许按 OS 流程跳转且返回重新检查。会话 URL/ID 映射未验证，未证明稳定则不自动 resume。 | Gemini 回复可能含文本、卡片/多模态内容；抽取范围必须限定本轮 assistant 可见文本。停止/完成状态、回答节点归属和工具结果都未实测。完成条件不通过 gate 时只返回 `unknown`。 | Google OAuth/自动化浏览器拒绝→`LOGIN_CHALLENGE`或`ACCESS_RESTRICTED`；年龄、地域、Workspace 策略→`ACCESS_RESTRICTED`；明确限流→`RATE_LIMITED`。外跳不可回流时人工继续。`ready=false`。 |
| **Grok** | 入口 `https://grok.com/`。必须验证 grok.com 页面、X 登录/邮箱登录页、已认证聊天、套餐/地区拒绝和挑战状态；公开资料不足以确认稳定页面结构与登录控件。X 邮箱/账号流程由用户完成，Google 若出现仍外跳。 | composer、发送、停止生成、新会话标记均未知；不从 X 主站页面或营销页推导 Grok 控件。只在经授权实测的当前 Grok origin 内定义语义定位；每个操作需唯一可见候选。 | 白名单 `grok.com`；若服务另有批准 origin，须单独登记后才可导航。对话标识路由规则未验证；本地 key 暂不支持跨页恢复。 | assistant 区、工具/引用卡、完成提示均未确认。仅抽取本轮后目标会话内新增长的明确 assistant 内容；无法辨认则 `REPLY_AMBIGUOUS`，停止转发。 | 登录、X 账号风险/挑战→`LOGIN_CHALLENGE`；套餐/地区不可用→`ACCESS_RESTRICTED`；可见 rate limit→`RATE_LIMITED`。未知变化 fail closed。`ready=false`。 |

### 3.3 国内四站（基线为公开页面/未登录观察）

| 站点 | 页面与登录态判定（登录形态） | Composer / 发送 / 新会话 | 会话 ID 映射 | 完成与回复抽取 | 错误/限流映射与当前门 |
|---|---|---|---|---|---|
| **豆包** | 入口 `https://www.doubao.com/chat/`。未登录观察可能同时出现区域/登录提示与“新对话”页面外壳，不能由外壳判 authenticated。账号条款列出手机号/短信、运营商一键、Apple ID、抖音关联；不保证网页版/地区都显示全部。登录页 selector 未实测；由用户在站点自行处理验证码/扫码/风险校验。 | 实测未登录页面观察到 `div[role=button]` 可见文本“新对话”“新工作任务”，以及“对话”“工作”按钮；“新工作任务”不是新聊天。composer、发送控件、输入/回复节点均未观察。已登录下仍须重测；发送前确认唯一“对话”模式，找不到则拒绝。 | 只允许 `www.doubao.com`。登录后对话路径/ID 未验证；从真实 URL 证据确认稳定 ID 后映射，否则本地 key 并关闭 resume。 | assistant 节点、工具结果和完成/停止信号均未观察；在授权测试中从提交前基线识别新回复，需区分“工作”内容和聊天回答。完成未实测即 unknown。 | 页面明确区域限制/需登录→`ACCESS_RESTRICTED`/`LOGIN_REQUIRED`；额外身份验证→`LOGIN_CHALLENGE`；仅出现站点明示限流时映射 `RATE_LIMITED`。`ready=false`。 |
| **DeepSeek** | 入口 `https://chat.deepseek.com/`，未登录可到登录路由。已观察到手机号/邮箱与密码登录方式，以及 Google、Apple 登录按钮；区域/语言会变化。账号与 MFA 完全由用户输入；Google 外跳，Apple 流程由系统/站点受信体验完成。不能把登录页 `input[placeholder="Phone number / email address"]` 当 composer。 | 未登录只观察到认证输入框、密码框及可见名称的登录/注册/找回/Google/Apple 控件；没有观察到新会话、聊天 composer、发送或回复。登录后所有聊天控件均未验证；候选只允许语义 textbox/button，可唯一定位后运行测试。 | 允许 `chat.deepseek.com`。`/sign_in` 明确为登录状态证据；会话路由 ID 未验证。不可将认证路由 ID 当 conversationId；登录后确认真实会话 ID 前只使用临时本地 key。 | 回复节点、停止按钮、流结束/错误块全部未登录不可见；需在用户授权登录测试后验证基线差分和终止状态。部分输出超时标 `REPLY_TIMEOUT` + unknown。 | 明确登录页→`LOGIN_REQUIRED`；验证码/挑战→`LOGIN_CHALLENGE`；明确风控/地区拦截→`ACCESS_RESTRICTED`；明确限流→`RATE_LIMITED`。`ready=false`。 |
| **通义千问** | 消费者入口 `https://www.qianwen.com/`；官方登录路由 `https://chat.qwen.ai/auth?action=signin`。公开登录页显示邮箱验证码与密码登录；不得把通用 CIAM 的社交方式推断为千问可用方式。登录状态需同时核对实际聊天可用性、账号资格和登录 UI，不把首页壳视为 authenticated。 | 未登录/公开页已观察到 `[role="textbox"]` 提示“向千问提问”，`aria-label="添加附件"` 及带 aria-label 的工具按钮；没有提交消息，也未确认发送按钮。页面文本有“新对话”侧栏入口，但其 tag/role 未确认。已登录后发送、空态、新会话和多工具交互须授权实测；误命中工具按钮则停止。 | `www.qianwen.com` 与 `chat.qwen.ai` 作为分别登记的可导航 origin；认证路由 query 仅用于用户导航，不持久化/记录 query。两域间会话映射及 ID 规则未验证，不视为同一 session；由页面证据确认后才关联。 | 最新回复节点、消息身份、工具结果及完成信号未登录实测；assistant 文本须与侧栏、推荐问题、工具面板分离。流式停止按钮或稳定窗口组合需经实测才算完成。 | 登录验证→`LOGIN_CHALLENGE`；地区/组织限制→`ACCESS_RESTRICTED`；明示额度→`RATE_LIMITED`。页面有 composer 不等于 ready。`ready=false`。 |
| **Kimi** | 入口 `https://www.kimi.com/`。公开文本能看到“新建对话”和输入区；自动浏览器未稳定提取 DOM，消费者网页具体登录方式在调研中未确认。手机号/扫码等形态必须以用户当前网页实见为准，不得编造或假设。所有二维码/短信验证码由用户处理。 | “新建对话”和主输入区仅为文本层观察，不确认 tag、role、ARIA 或 selector；发送按钮、输入属性及其可用状态均未知。授权实测先保存脱敏可访问树证据；在此之前不提交任何内容。 | 允许 `www.kimi.com`。对话路径、URL 标识是否稳定均未确认；不得用标题/问题文本作 ID；仅临时本地随机 key，不能自动恢复跨 page generation 会话。 | DOM 不稳定；assistant 节点、工具内容、结束标记均未确认。直到用户授权实测并确认回复归属、停止状态为止，只报告 unknown，不提取/转发。 | 登录方式/挑战条件未知；仅对显式站点错误分类。已知官方故障材料提及发送频率限制/网络问题，清晰限流提示→`RATE_LIMITED`，网络→`NETWORK_ERROR`。`ready=false`。 |

### 3.4 八站 Ready 门与证据记录

单站 capability 以 `(siteId, hostKind, browserVersion, driverVersion, locale/region)` 为键。不同宿主/地区/页面实验不得相互借用证据。

```ts
type SiteReadiness = {
  mode: "observe_only" | "ready" | "disabled";
  checks: {
    sendReceipt: "unverified" | "pass" | "fail";
    replyAttribution: "unverified" | "pass" | "fail";
    completionSignal: "unverified" | "pass" | "fail";
  };
  evidenceId?: string;    // 脱敏测试记录 ID；不含消息文本、账号或 Cookie
  verifiedAt?: string;
  hostVersion?: string;
  expiresAt?: string;
};
```

放行必须满足三个 check 全部 `pass`，证据仍在有效期内、站点 kill switch 关闭、当前用户 opt-in 有效、宿主支持且 origin allowlist 命中。DOM 语义漂移、站点重大改版、连续定位歧义、账号/页面模式变更或证据过期，立即把对应检查重置为 unverified 并撤销 ready。任何站点不能继承另一站点或一个站点的旧语言/地区结果。

授权实测清单：未登录首页/登录页/Challenge 状态；用户自行完成登录后的对话页；唯一 composer 定位；输入后文本可见但尚未提交；单次提交回执；同会话新增用户消息和 assistant 回答归属；完成信号对完整回答、慢速流式、工具输出和空回复均正确；限流/网络断开/页面刷新；新建与恢复会话；取消/人工接管。测试文本使用无敏感合成数据，证据只保存结构化状态和脱敏可访问名称，不保存正文、账户标识、截屏中的敏感内容或存储信息。

## 4. 当值席位、轮换和话题线交接

### 4.1 账号席位与多端登记

- **Seat** 为某个 Web Chat 账号在本系统的逻辑席位，不等于用户密码或站点凭证。App 只保存 `seatId`、所属 `siteId`、非敏感用户自定义别名、许可状态和状态元数据；不抓取站点账户邮箱/手机号做设备身份。
- 一席可登记多个 App 实例（iPhone、iPad、Mac App 等）。实例启动时调用 `agent_channel_seat_register` 登记泛化 alias（不得发 OS 默认设备名），然后每 15 秒 `agent_channel_seat_heartbeat`；45 秒无新鲜心跳视为不可达，宿主明确后台/网络不可用可转 `background`。主动离线时调用 `seat_unregister`。
- 每个线程要触发回复前读取 `seat_get_active_instance`。`instance_id` 非空则仅该实例可进入当值候选；`standby=true` / `all_instances_standby` 表示没有默认抢答者，不表示所有设备可同时发。必须先由平台指定或遵循下述安全选举获得 active instance，再参加线程 claim。不可把“在线”误当“当值”。
- 用户对同一账号主动选择“设为当值设备”时，以服务端原子 CAS 更新 active instance + 单调递增 `seatEpoch`，通知同席其他端降为 standby。每次离线、重新注册、设备替换、手动切换都提高 epoch，旧 epoch 的本地 worker 不得提交。

### 4.2 当值候选排序与选举

当平台已设 `active instance`，它是硬门槛；不以本地“最近活动”覆盖。active 实例不可达时，不自动接管未过期的线程认领。发生故障时先执行线程 claim 查询：

1. 按在线心跳新鲜度筛除离线/过期实例；检查 App 前台/后台可被系统调度、网络可达、站点页句柄和 consent 有效、站点 driver readiness、站点未休息、无人工接管/无待处理 unknown。
2. 候选排序：平台 active instance（若存在）优先且唯一；否则仅在平台注册允许选举时按 `lastUserActiveAt` 新到旧，平手按确定性 instanceId 哈希序，避免时钟本地漂移。用户主动交互且页面处于前台可提高可达性，但不能越过服务端 CAS/claim。
3. 选举窗口内执行原子 `seatEpoch` CAS，再对特定 `threadKey` 原子 claim；只有同时持有当前 epoch 与线程 claimVersion 的端可发送。没拿到就不答，返回 standby。
4. 发送前再次验证 active instance、epoch、claimVersion、thread lock、ready gate、站点额度与 consent；任何信息已过期均取消。
5. 已知平台 active instance 与设备本地状态不一致，服务端为准；写入冲突诊断并停止发送，而非先发送再同步。

“最近活跃”只用于无平台指定且平台允许自动选举的待命实例间排序，绝不代表最近触屏设备自动拥有已提交线程。跨设备最近活跃时间由服务端接收用户主动操作时间并按服务端时钟记录，心跳本身不刷新用户活跃度。

### 4.3 单线程唯一应声、防双答

线程键 `threadKey` 用平台 conversation/thread ID；若来源没有稳定 ID，则在首次接收时生成随机 thread UUID，绑定 source + author scope + 原始事件稳定 ID，不以正文哈希或用户隐私字段构造。对同一 thread：

- 仅有一个 active lease：`(threadKey, seatId, instanceId, seatEpoch, claimVersion, expiresAt, phase)`；平台原子创建并防重复。消息源事件另有幂等键，重复 webhook/唤醒必须回到同一 thread 状态。
- 认领状态：`claimed_not_submitted` 可在租约过期且确认未提交后接管；`submitting` 与 `submitted_unknown` 不可转给另一实例；`submitted_waiting_reply` 只能由原责任实例续租，或通过服务端显式 transfer 将唯一责任转交给恢复后的 active 实例；`completed`/`failed_final` 为终态。
- 续租在等待/生成期间由持有者执行（建议每 15 秒一次；具体最大租期依平台合同）。失联后不立即释放 `submitting`。重启恢复先查询站点对话是否已出现带有该 operation 的用户消息；若无法安全确认则人工接管，不允许另一设备再提交一次。
- 同一 thread 的第二条新消息若前一条仍生成中，按队列串行，不并发打开另一个站点会话发送。站点端观察到重复用户消息时冻结该 thread 并发安全告警。
- 用户人工在站点输入消息时，自动发送立即暂停；不得覆盖或删除人工输入，要求人工确认后恢复。

### 4.4 额度耗尽、限流与“休息中”

- 若站点明示额度耗尽/速率限制，当前实例释放尚未提交的 claim，并将该 `seatId + siteId` 置 `resting`。对该账号的所有设备传播同一休息状态和服务端 `cooldownUntil`（若页面给出可信重置时间，只存时间，不存正文）；没有重置时间则 `cooldownUntil` 为空并进入探测等待。
- 限流响应绝不通过切换同账号其他设备、账号或站点规避；若产品有不同合法账号席位，也不得自动把同一任务改投另一个账号，需产品策略明确并重新获得用户授权。本规格默认不跨账号 failover。
- 探测采取低频、无副作用、仅页面读取：在 cooldown 到期后由当值端检查站点页面是否仍显示限制；首次只做 `checkLoginState` 与限制状态判断，不发探测消息。若仍限流，以站点返回的新明确时长更新 cooldown；不明确则指数退避并设置上限（实施配置指定）。
- 回岗条件同时满足：冷却结束/探测无明确限制；站点登录态 authenticated；没有 challenge；driver readiness 有效；active instance 新鲜在线；无 `submission_unknown`/人工接管锁；席位管理员或用户未暂停。恢复先进入 `standby`/`probing`，一轮只读探测通过后转 `on_duty`，不得在探测恢复时自动补发休息期间积压的旧消息。
- 休息标记为站点账号维度，而非设备维度；可区分 `rate_limited`、`quota_exhausted`、`manual_rest`、`challenge_pending`。challenge 不是可定时自动重试的休息状态，必须用户人工完成。

### 4.5 席位切换与上下文交接

上下文交接不得传递 Cookie 或浏览器页句柄。平台线程状态只保存：`threadKey`、站点 ID、经过验证的站点 conversationId（或本地映射）、最后提交 operationId、`submissionState`、`replyState`、安全时间戳、必要的来源消息 ID 和权限范围。默认不持久化完整提示/回答正文；如业务确需恢复上下文，必须由明确用户授权的应用消息存储策略管理，不能从浏览器历史抓取回填。

切换步骤：

1. 原实例收到切换/下线信号后停止接新线程；对 `claimed_not_submitted` 释放 claim。对 `submitting/submitted_unknown` 保持锁并报告 unknown；绝不把发送责任交给新实例。
2. 对 `submitted_waiting_reply`，原实例尽力完成当前回复等待；如主动交接，先将等待状态、站点 conversationId、本轮提交基线、开始时间和现有完成证据写入平台，再原子 transfer claimVersion/seatEpoch。
3. 新实例验证自身是当前 active instance、新 epoch 生效、同一站点已授权、登录状态已验证、站点在 ready、conversation ID 可恢复且页面会话身份匹配。登录态不同设备通常不共享；未登录时请用户在新设备自行登录，不从旧设备复制状态。
4. 若站点支持稳定 URL/session ID 且能在新设备验证同一 conversation，按 `resumeConversation` 恢复等待/抽取，不重复提交。若只可在旧实例继续运行，则保持旧实例责任，直到 reply completed 或人工取消；不切换。
5. 无法恢复同一会话/消息基线、站点 ID 缺失或回复归属不明，标 `SESSION_UNKNOWN`/`REPLY_AMBIGUOUS` 并请求人工接管。只有前一线程明确 `completed` 或用户显式关闭，后续消息才可在新会话建立新 thread 映射。
6. transfer 成功后旧实例本地租约与页内可写能力立即撤销；若旧实例网络分区无法收到撤销，服务端 epoch/claimVersion 校验必须拒绝其后续提交。

### 4.6 线程交接序列（规范）

```text
instance A                Platform/Seat             instance B
   | heartbeat + active       |                         |
   |-- claim(thread) -------->|                         |
   |<-- lease vN / epoch E ---|                         |
   |-- preflight + submit --->|  (唯一提交者)           |
   |-- reply wait/state ----->|                         |
   |          transfer request|                         |
   |-- checkpoint(thread) --->|                         |
   |                          |-- CAS epoch E+1 ------->|
   |<-- revoke vN/E -----------|-- transfer lease vN+1 ->|
   |                          |<-- verify active/session|
   |                          |                         |-- resume/read only
   |                          |<-- complete receipt -----|
```

如果发生在 `submitting`/unknown 段，不存在交接给 B 的 submit 权限；只能先人工核实或完成安全的状态恢复。

## 5. 日志、隐私、权限和故障安全

- 允许记录：站点 ID、driver/host 版本、步骤枚举、开始/结束时间、耗时、结果码、selector family/evidence key、匿名化 operationId、claimVersion/seatEpoch、ready 检查状态。
- 禁止记录：提示词、回复正文、用户账号标识、密码/OTP/二维码、Cookie、Authorization header、完整 query/hash URL、浏览器本地存储、网页截图原图、可能含正文的错误弹窗。
- 页面文本仅对当前授权动作在内存中使用；转发给业务线程前做目标/权限校验。常规错误与可观测性系统不得接收文本内容或未经脱敏截图。
- `observe_only` 可收集必要的页面结构状态与非敏感可访问属性用于后续人工验证，但默认不做持久截图；任何人工核验记录必须脱敏并仅保留结构性证据。
- 不调用站点私有 API、不直接复用网页 session 发 HTTP 请求、不拦截认证请求、不绕过 rate limit、不模拟人类行为或自动解 CAPTCHA。若站点提供官方 API 或允许的正式集成，应优先使用正式接口，但这不改变本单只定义网页宿主的范围。

## 6. 实施拆分与验收清单

### 6.1 宿主/核心

- [ ] 站点句柄不可序列化、单页绑定、origin 白名单、用户撤销和 kill switch 均在每个副作用前重验。
- [ ] DriverContext 不含认证/浏览器存储读取能力；任意 JS、网络注入、跨标签访问均不可达。
- [ ] Opt-in 按站点单独授予；默认 observe_only；人工接管可随时暂停，且提交 unknown 锁不能被简单清除。
- [ ] Google OAuth 只能系统受信浏览器外跳；没有 Cookie/token 回拷路径。
- [ ] 核验 `SUBMISSION_UNKNOWN` 永不重发，重复 operation key 无第二次站点动作。

### 6.2 八站驱动

- [ ] 八站都有 origin/routing config、登录页面状态识别策略、候选定位清单和未验证清单。
- [ ] 所有未实测 DOM/selector 明确标 `unverified`；不能因有未登录 composer 壳或可打开页面就置 `ready`。
- [ ] 国内登录形态按实见判定：豆包手机号/短信、运营商一键、Apple/抖音关联（仅公开条款列项）；DeepSeek 手机号/邮箱密码及公开 Google/Apple 按钮；千问邮箱验证码/密码；Kimi 登录方式待授权页面验证，不猜手机号/扫码方式。
- [ ] 新会话只在唯一目标控件、无未提交正文、变更结果已证实时可执行。
- [ ] 站点 conversation ID 经过页面/URL 证据核验；query/hash 永不记录；不稳定站点 ID 不支持自动 resume。
- [ ] 回复抽取基于本轮提交后的会话差分；不能用历史 assistant 消息、推荐问题、工具 UI 替代回答。
- [ ] 每站 error/rate limit 映射明确；challenge、风险警告、结构漂移与未知限流皆停止。
- [ ] 仅当发送、抽取、完成三项各有同宿主、同版本、用户授权端到端证据后，才允许该配置 ready=true。

### 6.3 当值与轮换

- [ ] 席位账号级、多端 alias 泛化、不采集系统默认设备名；15 秒心跳、45 秒失鲜规则可配置且服务端作权威。
- [ ] active instance 与线程 claim 是双重门槛；seatEpoch/claimVersion 使用服务端 CAS；standby 不会默认抢答。
- [ ] 同 thread 任一时刻最多一份可提交租约；submitting/unknown 状态不自动转给另一端。
- [ ] 额度/限流设置账号席位级 resting；探测只读、不补发旧消息、不跨账号切换逃避。
- [ ] 回岗要通过冷却、认证、无挑战、ready、active instance 新鲜、无 unknown/人工锁等所有条件。
- [ ] 席位切换只交接最小状态/ID/证据，不交接 Cookie、页句柄或认证数据；无法证明同一会话时人工接管。

## 7. 已知未验证项（本版本的真实状态）

1. 本规格编写时未登录 ChatGPT、Claude、Gemini、Grok、豆包、DeepSeek、千问或 Kimi，也未提交消息、点击新会话、观察真实生成流或实际限流状态。
2. 海外四站除框架设计已有公开资料结论外，登录后 DOM、composer selector、发送回执、conversationId 路由稳定性、assistant 节点、停止/完成信号、错误 banner 选择器均未验证。
3. 国内四站仅有 `webchat-driver-research.md` 所记录的未登录公开页观察。豆包新对话候选、DeepSeek 登录表单、千问 textbox/可访问名称、Kimi 可见文本不等同于已验证的登录后驱动；四站发送、抽取、完成均未实测。
4. 所有站点的限流提示/恢复时间均需真实页面状态证据；不得把框架/调研中笼统的风险说明当作实现后的 selector 或触发规则。
5. 所有站点在本版本都应设置 `mode=observe_only`、`ready=false`；需另开用户授权的隔离站点实测验收才能晋级。

## 8. 参考基线

- [网页 Chat 统一驱动框架：接入规格](./WEBCHAT_FRAMEWORK_DESIGN.md)，提交 `a6cf3cc4`。
- [国内 Chat 网页驱动调研：豆包、DeepSeek、千问与 Kimi](./webchat-driver-research.md)，提交 `73dd0b163e24dda191a002aa6c726528043ee8e1`。
- 用户任务 `f916285d` 指定的八站名单、宿主边界、ready gate、reviewer=Muse 与文档分支要求。

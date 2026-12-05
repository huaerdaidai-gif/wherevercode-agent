# 网页 Chat 统一驱动框架：接入规格

**版本：** 1.0（2026-12-02）  
**作者：** Manus AI  
**状态：** 设计稿；具体网页 DOM 和可用登录路径须按本文验证清单实测  
**基线调研：** [`docs/webchat-driver-research.md`](https://github.com/huaerdaidai-gif/wherevercode-agent/blob/73dd0b163e24dda191a002aa6c726528043ee8e1/docs/webchat-driver-research.md)

## 1. 目标、术语与不变量

本规格定义一份站点无关的网页 Chat 驱动契约，使轮询/门铃任务内核只依赖统一接口；每新增一家服务，只实现一个站点驱动及其配置，不复制认领、心跳或派单逻辑。首批站点包括 ChatGPT、Claude、Gemini、Grok 网页版，以及豆包、DeepSeek、通义千问、Kimi。国内四站的未登录页面观察、登录证据和引用来源来自基线调研 [1]。

**驱动（Driver）**是针对一家 Web Chat 服务的适配器，负责站点特定的页面识别、交互定位、结果抽取和状态映射。**宿主（Host）**是承载 WebView/系统浏览器或 Mac 脚本桥的运行环境。**内核（Core）**负责业务轮询、@/门铃判定、认领和投递语义，不了解站点 DOM。**运行上下文（Context）**绑定一个经过用户授权的站点 origin、浏览器页/标签、宿主能力、超时策略和取消信号；不得跨站复用登录态或页面句柄。

必须保持以下不变量：

1. 登录由用户在受信浏览器上下文中自行完成。应用不接收、保存、回放或代填密码、一次性验证码、恢复码、Cookie 或 OAuth 授权码。
2. 适配器只在配置的站点 origin 上操作。跨域跳转必须由明确的导航策略允许；登录跳转可交由系统浏览器，不能静默绕过站点或身份提供方拦截。
3. 一次业务消息最多提交一次。点击/键盘提交结果不确定时返回 `SUBMISSION_UNKNOWN`，内核不得盲目重发；必须由上层查验现有会话状态后决定恢复。
4. `reply_complete` 只在有可观察证据时为真。持续无 DOM 变化、超时或节点暂时消失均不等于生成完成。
5. 所有页面动作有总超时、取消支持、有限重试及结构化日志；日志不含提示正文、回复正文、登录字段、Cookie、URL 查询中的敏感值或认证数据。
6. 选择器优先级为可访问性角色/名称、语义属性、稳定标签/输入提示、经实测的站点标记，最后才是 CSS/XPath。不得把未经实测的猜测选择器合并为默认实现。

## 2. 公共数据类型与错误模型

下述接口为平台无关的 TypeScript 风格伪签名，执行层可以使用 Playwright、WKWebView 原生桥或 Mac 自动化桥实现。三类宿主必须暴露等价语义。

```ts
type SiteId =
  | "chatgpt" | "claude" | "gemini" | "grok"
  | "doubao" | "deepseek" | "qianwen" | "kimi";

type Result<T> =
  | { ok: true; value: T; evidence?: Evidence[] }
  | { ok: false; error: DriverError };

type DriverError = {
  code: DriverErrorCode;
  message: string;                 // 面向调用者，不含页面正文/凭证
  retryable: boolean;
  stage: string;
  details?: Record<string, string | number | boolean>;
};

type DriverErrorCode =
  | "UNSUPPORTED_HOST" | "INVALID_ORIGIN" | "NAVIGATION_FAILED"
  | "LOGIN_REQUIRED" | "LOGIN_CHALLENGE" | "ACCESS_RESTRICTED"
  | "SESSION_EXPIRED" | "SESSION_UNKNOWN" | "SELECTOR_NOT_FOUND"
  | "AMBIGUOUS_TARGET" | "COMPOSER_DISABLED" | "SUBMISSION_REJECTED"
  | "SUBMISSION_UNKNOWN" | "REPLY_TIMEOUT" | "REPLY_EMPTY"
  | "REPLY_AMBIGUOUS" | "GENERATION_STATE_UNKNOWN" | "RATE_LIMITED"
  | "NETWORK_ERROR" | "SITE_ERROR" | "CANCELLED" | "INTERNAL_ERROR";

type Evidence = {
  kind: "url" | "role_name" | "visible_text" | "attribute" | "state_transition";
  key: string;                     // selector family or state key, never raw text
  observedAt: string;
};

type SessionRef = { site: SiteId; conversationId?: string; url?: string };
type Reply = {
  text: string;
  conversation: SessionRef;
  messageOrdinal?: number;
  observedAt: string;
  completion: "complete" | "streaming" | "unknown";
  evidence: Evidence[];
};
```

统一错误处理规则：`LOGIN_REQUIRED`、`LOGIN_CHALLENGE`、`ACCESS_RESTRICTED`、`RATE_LIMITED` 为停止自动交互的显式状态；不能通过模拟鼠标轨迹、切代理、改变指纹、自动解 CAPTCHA 或循环登录来重试。`SELECTOR_NOT_FOUND` 和 `AMBIGUOUS_TARGET` 是适配器/页面漂移，应短暂复查一次并安全失败，不猜另一个按钮。`SUBMISSION_UNKNOWN` 不允许再次发送。`REPLY_TIMEOUT` 返回已观察到的部分内容（若有）但 completion=`unknown`；不得把部分回复伪装成完整答复。`SESSION_UNKNOWN` 与 `SESSION_EXPIRED` 区分：前者证据不足，后者有明确登录页/身份挑战证据。

## 3. 统一驱动接口

一个站点驱动必须实现以下动作。所有 `timeoutMs` 都是上限而非保证耗时；外部取消信号优先。

| 方法 | 输入 | 成功输出 | 失败形态与约束 |
|---|---|---|---|
| `capabilities()` | 无 | `SiteCapabilities`：站点 ID、允许的 origin、宿主支持矩阵、是否需要人工完成外部 OAuth、支持的会话导航方式、经验证的功能标记及版本 | 配置不全返回 `UNSUPPORTED_HOST` 或 `INTERNAL_ERROR`。能力项必须标记 `verified` / `unverified`，不得默认全支持。 |
| `openConversation(ctx, target)` | `ctx`；`target: {conversationId?, url?, createIfMissing, timeoutMs, signal?}` | `SessionRef`，确认最终 URL 处于允许的 origin 和正确聊天页 | 无目标且 `createIfMissing=false` 返回 `NAVIGATION_FAILED`；非允许 origin 返回 `INVALID_ORIGIN`；超时/网络分别为 `NAVIGATION_FAILED` / `NETWORK_ERROR`；发现登录页则 `LOGIN_REQUIRED`。不得从 query/hash 提取或记录令牌。 |
| `locateComposer(ctx)` | `ctx` | `ComposerRef`（仅内存对象/页内句柄，不序列化），包括可用性、输入类型及定位证据 | 0 个可见候选 `SELECTOR_NOT_FOUND`；多个同等候选 `AMBIGUOUS_TARGET`；只读/禁用态 `COMPOSER_DISABLED`；登录/挑战照常显式返回。 |
| `sendMessage(ctx, composer, request)` | `request: {text, idempotencyKey, submitTimeoutMs, signal?}` | `SubmissionReceipt: {conversation, submittedAt, observedUserMessage?, state:"accepted"}` | 发送前校验非空与大小上限。可输入但未确认提交为 `SUBMISSION_UNKNOWN`；明确被禁用/校验拒绝为 `SUBMISSION_REJECTED`；需验证码、风控或人工确认时停止并返 `LOGIN_CHALLENGE` / `ACCESS_RESTRICTED`。不得自动重试提交。 |
| `waitForReply(ctx, receipt, options)` | `options: {timeoutMs, stableWindowMs, pollIntervalMs, signal?}` | `ReplyWaitResult: {reply, elapsedMs, completionEvidence}`；初版建议 `stableWindowMs=1500–2500ms`，按站点实测调整 | 等待超时返回 `REPLY_TIMEOUT`（可附部分输出）；站点报错 `SITE_ERROR`；限流 `RATE_LIMITED`；断网 `NETWORK_ERROR`；无法判定停止态时 `GENERATION_STATE_UNKNOWN`。不得只靠固定 sleep 认定结束。 |
| `extractLatestReply(ctx, conversation)` | `ctx`；已打开的 `SessionRef` | `Reply`，只抽取本轮之后、目标会话内最新 assistant 消息；保留 DOM 顺序及来源证据 | 无 assistant 回复 `REPLY_EMPTY`；多个最新候选且无法归属本轮 `REPLY_AMBIGUOUS`；输出截断必须显式标记；不得混入历史回答、用户消息、建议问题或工具 UI。 |
| `createConversation(ctx, options)` | `options: {timeoutMs, signal?}` | 新的 `SessionRef`；确认会话身份/URL发生新建或页面明确显示空会话 | 新建控件不可见 `SELECTOR_NOT_FOUND`；多处匹配 `AMBIGUOUS_TARGET`；跳转未确认 `NAVIGATION_FAILED`；若可能丢失用户现有未发送内容则先失败，不擅自清空。 |
| `resumeConversation(ctx, ref, options)` | `ref: SessionRef`；`options: {timeoutMs, signal?}` | 已打开并核实的同一会话 `SessionRef` | ID/URL 不匹配、无权访问或页面无法证实会话身份分别为 `NAVIGATION_FAILED` / `ACCESS_RESTRICTED` / `SESSION_UNKNOWN`。 |
| `checkLoginState(ctx)` | `ctx` | `LoginState: {state:"authenticated"|"login_required"|"challenge"|"restricted"|"unknown", checkedAt, evidence[]}` | 网络或页面不可读可返回错误；只有有页面证据时才返回登录/限制状态。不得尝试登录或提交凭证。 |
| `close(ctx)` | `ctx` | `void` | 释放监听、计时器和宿主句柄；重复 close 幂等。清理失败记内部诊断，不覆盖原业务错误。 |

### 3.1 等待完成与回复抽取算法

`waitForReply` 与 `extractLatestReply` 分离：前者判定响应过程状态，后者确定回答内容。实现按以下优先级收集完成证据：站点明确的“停止生成”按钮消失且回复节点已出现；站点明确完成标记；提交后 assistant 节点停止增长并跨稳定窗口无变更，且没有活跃生成提示。DOM 静默、网络空闲、页面失焦、工具卡片出现，单独均不足以判定完成。多个信号矛盾时 completion=`unknown`。

抽取从提交回执时的会话及消息基线开始，定位之后新增或改变的 assistant 响应；如站点页面未提供可靠身份属性，则把归属结论标为低置信度并返回 `REPLY_AMBIGUOUS`，不猜。多段消息、工具输出、引用卡片按阅读顺序归并；附件/图片等非文本结果用显式类型占位，不伪造 OCR 内容。回复原文只传给有权限的业务调用方，不写普通运行日志。

## 4. 共享内核与站点驱动的边界

| 共享内核负责 | 每站驱动负责 |
|---|---|
| 轮询调度、门铃/@ 命中规则、消息规范化、任务去重与幂等键、认领/续租/释放、状态机、错误重试预算、回执与审计、并发上限、超时/取消传播、日志脱敏、人工接管入口。 | origin 与路由识别、聊天页/登录页判定证据、composer/发送/新会话定位、站点对话 ID 映射、提交结果确认、回复节点与顺序识别、流式/工具执行/完成信号识别、站点错误/限流提示映射、宿主特殊 OAuth 外跳策略。 |
| 业务逻辑只调用 `DriverRegistry.get(site).openConversation/sendMessage/waitForReply/...`，不读写 DOM。 | 不轮询频道、不判定谁被 @、不认领任务、不自行重试业务消息、不维护第二套 outbox。 |

内核唯一可见的驱动注册接口建议为：

```ts
interface WebChatDriver {
  capabilities(): SiteCapabilities;
  openConversation(ctx: DriverContext, target: OpenTarget): Promise<Result<SessionRef>>;
  locateComposer(ctx: DriverContext): Promise<Result<ComposerRef>>;
  sendMessage(ctx: DriverContext, composer: ComposerRef, request: SendRequest): Promise<Result<SubmissionReceipt>>;
  waitForReply(ctx: DriverContext, receipt: SubmissionReceipt, options: WaitOptions): Promise<Result<ReplyWaitResult>>;
  extractLatestReply(ctx: DriverContext, conversation: SessionRef): Promise<Result<Reply>>;
  createConversation(ctx: DriverContext, options: ActionOptions): Promise<Result<SessionRef>>;
  resumeConversation(ctx: DriverContext, ref: SessionRef, options: ActionOptions): Promise<Result<SessionRef>>;
  checkLoginState(ctx: DriverContext): Promise<Result<LoginState>>;
  close(ctx: DriverContext): Promise<Result<void>>;
}
```

## 5. 新增一个站点的接入清单

增加一个 `SiteId` 时只加一个适配器目录，例如 `drivers/<site>/`，目录含驱动实现、站点配置、人工核验样例及契约测试。接入顺序：

1. 登记官方聊天 origin、路由、地区/账号资格要求及许可的导航范围；列明来源与核查日期。
2. 建立未经登录的只读基线，记录页面是否直接访问、是否出现登录页/挑战页、可访问性树和稳定语义标记；未经用户授权不得登录。
3. 在用户自登录的隔离测试账号/设备中实测新会话、续会话、输入框、发送前状态、消息提交回执、assistant 节点和明确生成状态；记录宿主/平台/时间。未实测项目保持 `unverified`。
4. 实现 `checkLoginState` 和 `openConversation`，再实现 composer、发送、等待、抽取，最后补 `createConversation` / `resumeConversation`。保持 selector 只在该驱动内部。
5. 通过共享 driver contract tests：空输入拒绝、登录态各分支、非法 origin、selector 缺失/重复、发送回执不确定不重发、超时保留 partial 且标 unknown、回复归属与历史排除、取消和 close 幂等。
6. 通过站点实测矩阵：首次访问、已有登录态、失效态、OAuth 外跳、网络断开、站点维护、流式长回答、限流/弹窗、对话新建与恢复。保存脱敏证据，禁止提交用户会话正文或 cookie。
7. 更新 `capabilities()` 的已验证能力、证据日期和已知限制；注册到 `DriverRegistry`。内核代码不得为单站添加 if/else 业务分支。
8. 发布配置先灰度给明确 opt-in 用户；监测 login challenge、unknown completion、selector drift 和重复提交；提供随时停用单站驱动的开关。

**准入门槛：** 新站不能仅因 `openConversation` 成功就标记“已接入”。`sendMessage`、`extractLatestReply` 和可靠的 completion 状态均通过已授权端到端测试后，方可标记 `ready=true`。未验证时仅允许 `observe_only` 或显式人工确认模式。

## 6. 逐站接入规格与优先级

优先级：**P0** 表示完成共用契约和受控验证；**P1** 表示首批生产前接入；**P2** 表示能力/登录或结构证据仍不足，先做只读观察。分值不代表服务稳定性或安全性。本表的登录方式仅为公开资料/未登录页面能确认的选项；不是建议由 App 自动执行登录。

| 站点 | 官方入口与已知登录事实 | WebView / 风控与结构风险 | 当前可证实 DOM / 未验证项 | 优先级 |
|---|---|---|---|---|
| ChatGPT | `https://chatgpt.com/`。OpenAI 帮助列出邮箱和关联的 Google、Microsoft、Apple 登录方式；必须使用原先绑定的方法，错误方法会触发登录失败。 | OpenAI 文档记录 Cloudflare 验证循环、可疑登录提示与短期限制等常见问题，并建议浏览器/网络排障。官方未在所引用页面中声明所有内嵌 WebView 都被 ChatGPT 拦截；Google OAuth 嵌入式 WebView 阻断见统一身份层说明。DOM 变化及实验功能会让 class/按钮变动。 | 本规格不宣称已验证登录后 ChatGPT composer、消息节点或完成按钮选择器。必须在用户授权登录的测试环境中实测。 | P1 |
| Claude | `https://claude.ai/`。Anthropic 说明消费者网页可通过 Google，或邮箱安全登录链接；跨设备打开邮件链接可能需要把验证码填回原设备。手机号验证可能出现在新注册/首次登录场景。 | Google 登录受 Google 嵌入式 OAuth 限制影响；邮箱魔法链接/跨设备验证码是人工认证步骤，驱动不读取邮件或代码。Anthropic明确推荐第三方软件通过 API 或支持的云提供方接入，订阅用途限于原生产品；不得伪装第三方流量或绕用订阅限额。[3] | Claude 官方说明对话界面含输入区与提交按钮，但本规格未验证消息 DOM、完成信号或选择器。 | P1 |
| Gemini | `https://gemini.google.com/`。部分网页功能可能未登录可用；保存历史/更多功能需要 Google Account。 | Google 官方说明可阻止自动化控制浏览器及内嵌于应用中的浏览器登录，并明确禁止 OAuth 在嵌入式 WebView 中运行。主宿主仍以 App 内浏览器为主，但 Google 授权须显式交由系统支持浏览器/认证会话；不能假设 cookie 自动共享，也不得向用户承诺授权一定能回流。地区、年龄、Workspace 管理策略可限制可用性。 | 不存在本规格确认的登录后 composer、assistant DOM 或结束信号。仅登录状态判定不得以可访问 landing page 作为已认证依据。 | P1（认证外跳先验） |
| Grok | `https://grok.com/`；X 帮助确认 Grok 可在 X 网页与移动端访问；xAI 官方页面指引使用 X 或邮箱账号。 | 页面/品牌、套餐权限和入口可能变化，可能受 X 账户、地域与套餐政策影响；网页登录选项页的公开抽取没有确认具体交互选择器。没有本轮找到足以证明内嵌 WebView 必然被拦截的官方资料；OAuth 与挑战需运行时检测。 | 公开来源未提供稳定 composer、消息节点和停止生成 DOM 属性；一律标记未验证，不能用营销页面截图替代 DOM 核验。 | P2 |
| 豆包 | `https://www.doubao.com/chat/`。官方账号条款提到手机号/短信、运营商一键、Apple ID、抖音关联；不保证每个地区/网页版均显示全部方式。 | 基线观察显示部分地区/状态需登录，区域提示与可见聊天外壳并存；插件 `web-view` 白名单不是主站登录政策。可能有新设备/异地/异常操作身份核验。未证实主站普遍阻止内嵌 WebView。[1] | 基线观测到“新对话”“新工作任务” `div[role=button]` 和“对话/工作”按钮；未登录页面未见输入框、发送、回复节点或完成状态。新工作任务不可误判为新聊天。 | P1 |
| DeepSeek | `https://chat.deepseek.com/`。未登录登录页可见手机号/邮箱+密码、Google 和 Apple 按钮；网页选项可能因地区/语言变化。 | 登录页有认证和可能的风控/验证码；第三方旧 WebView 个案不足以推断普遍拦截。使用 Google 的路径受嵌入式 WebView OAuth 限制影响。[1] | 基线观察到登录页输入框 placeholder `Phone number / email address`、密码框和可访问名称按钮。聊天 composer、assistant 节点与完成指示器未登录不可观察。 | P1 |
| 通义千问 | `https://www.qianwen.com/`；官方登录路由 `https://chat.qwen.ai/auth?action=signin`，公开页面显示邮箱验证码和密码登录。 | 可能受账号地区/组织策略、验证码与页面灰度影响。没有公开证据证明主站普遍拦截 WebView；不从阿里云通用 CIAM 的可配置社交登录推断千问已经开通对应登录方式。[1] | 基线观察到 `[role="textbox"]`，提示“向千问提问”，以及带 `aria-label` 的附件/功能按钮。发送结果、最新回复节点和完成状态未登录实测。 | P0 |
| Kimi | `https://www.kimi.com/`。基线所查官方帮助资料未能确认普通消费者网页具体登录选项；开放平台/代码产品的登录方式不代表消费者网页方式。[1] | 自动浏览器本轮不能稳定提取 DOM；故不能验证 WebView 拦截、验证码或异常登录规则。官方故障材料提到发送频率限制/网络问题；出现限流时停止自动重试。 | 页面文本观察到“新建对话”和主输入区，但 tag/role/ARIA、发送控件、消息节点、完成标记均未确认。 | P2 |

本表不得作为“站点允许自动化”或“服务稳定可用”的承诺。上表国内四站的控件观察均来自未登录状态；“未观察到”表示证据不足，不表示页面没有该功能。原始报告逐站列出链接与限制 [1]。

## 7. 宿主形态

### App 内嵌浏览器：主要形态

App 持有一个受限的浏览器容器和站点页句柄，向内核暴露统一 `DriverContext`。用户亲自打开站点并登录；密码、验证码、Cookie 和授权码只留在浏览器/操作系统认证组件中，App 不接触。首次授权用前置说明告知目标域名、网页驱动会读取该页面的输入和可见回复，并要求用户明确 opt-in。App 提供每站停用、清除本地站点数据、退出授权和人工接管。

Google 身份认证是强制例外：Google 官方政策要求授权不在嵌入式 WebView 中执行，并指出自动化浏览器也可能被拒绝。Gemini 必须使用系统支持的受信浏览器流程；ChatGPT、Claude 或其他站点若选择 Google 登录，同样受该 OAuth 限制。[6] [7]。外跳可使用 OS 支持的浏览器/OAuth session；App 不复制浏览器 cookie 回 WebView，不收集回调中的访问令牌。外跳完成后若内嵌会话仍未认证，显示“需要在主浏览器中使用/手动继续”而不是绕过限制。

### Mac 脚本桥：存量守夜形态

Mac 桥提供同一 `WebChatDriver` 语义，以用户现有、显式选择的浏览器配置文件/标签作为 `Context`，或经许可的自动化宿主。复用已有登录态不等于取得无限范围授权；先展示目标 origin、会话和待发送文本预览，再按机主的门铃/认领规则触发。系统脚本不得导出、复制或上传浏览器配置文件/Cookie。浏览器进程关闭、profile 被占用或用户切换账户时，返回 `SESSION_UNKNOWN` / `NAVIGATION_FAILED`，不得启动无痕登录或自行切 profile。

### 共用规格的实现适配

宿主适配层只实现页面导航、可见性/焦点、输入/点击、可访问性树/DOM读取、取消和外跳授权。站点驱动不判断宿主类型；调用 `capabilities()` 宣告能力差异，如不支持 iOS 下载/文件附件或需要系统浏览器完成 OAuth。跨宿主 contract tests 保证相同行为拥有相同错误码。宿主特定操作只能放在 `HostAdapter`，避免把 `if (isMac)` 塞进站点驱动或内核。

## 8. 风控、安全与对用户明示

网页自动化可能触发验证码、速率限制、异常登录校验、临时锁定，或因站点 UI 改版而误发/误读。不同服务政策会变，站点能看见真实账户的交互；本框架不能保证账号不受限制、会话永久有效或第三方网页操作受服务方认可。OpenAI 明确列举 Cloudflare 验证循环和可疑登录行为；Google 明确限制嵌入式与自动化浏览器登录；Anthropic 对第三方工具如何使用消费者订阅有额外政策说明 [2] [3] [6] [7]。

必须向用户明示：

> 网页驱动会在你授权的浏览器会话中读取当前 Chat 对话页面，并在你触发指定任务时代表你输入和发送消息。你自行登录；我们不收集密码、验证码或 Cookie。平台可能要求额外验证、限制或暂停账号。自动读取和发送可能因页面更新而失败；发送状态不确定时我们会停止，不自动重复发送。请勿在该会话中处理你无权交给自动化系统的数据，并自行确认目标站点条款与你的账号权限允许这种用法。

停机条件：遇到 CAPTCHA、`disallowed_useragent`、账户风险警告、明确限流、站点错误、疑似挑战页或页面语义漂移，驱动立即停止提交，向用户返回具体状态并要求人工处理；不会隐藏拦截、模拟真人、自动切换 IP、轮换账户或突破访问控制。除明确同意外，不抓取其他标签页，不导出历史记录，不把网页对话发送给第三方分析服务。

## 9. 上线前验收标准

- [ ] 八家站点均有独立 driver skeleton；未验证的站点能力为 false/unverified，不能被默认调度。
- [ ] 共享契约单测覆盖接口成功/失败、登录状态、非法 origin、多个 composer、提交不确定、完成状态未知、取消、限流和清理。
- [ ] 对每个 ready 站点有授权测试证据：站点/浏览器/宿主版本、日期、DOM 语义定位依据、正常与异常用例、completion 证据。证据不含账号和对话明文。
- [ ] 端到端只触发一次业务发送；重复任务 key 被内核去重；不确定提交不会自动重发。
- [ ] 完整回答、分段/长回答、工具输出、回答为空、网络断开、页面刷新、限流/挑战都可映射为明确状态。
- [ ] 登录转跳和 Google OAuth 遵循系统受信浏览器路径；不导入/导出 Cookie，不持有凭证。
- [ ] UI 漂移会 fail closed；selector 错误不会点击相邻的“新任务”“删除”或其他 destructive control。
- [ ] 文档和用户提示明确风险、权限边界、停止/人工接管方式；功能具备逐站 kill switch 和 opt-out。

## References

[1]: https://github.com/huaerdaidai-gif/wherevercode-agent/blob/73dd0b163e24dda191a002aa6c726528043ee8e1/docs/webchat-driver-research.md "国内 Chat 网页驱动调研报告，2026-12-02"
[2]: https://help.openai.com/en/articles/7426629-why-cant-i-log-in-to-chatgpt "OpenAI ChatGPT 登录故障排查"
[3]: https://support.claude.com/en/articles/13189465-log-in-to-your-claude-account "Anthropic Claude 账号登录方式"
[4]: https://support.claude.com/en/articles/8114491-how-to-log-in-to-claude "Anthropic Claude 网页使用说明"
[5]: https://support.google.com/gemini/answer/13278668?hl=en "Google Gemini Apps 使用资格与网页登录"
[6]: https://developers.googleblog.com/en/upcoming-security-changes-to-googles-oauth-20-authorization-endpoint-in-embedded-webviews/ "Google OAuth 嵌入式 WebView 安全政策"
[7]: https://support.google.com/accounts/answer/7675428?hl=en "Google 支持的浏览器与登录限制"
[8]: https://x.ai/grok "xAI Grok 官方产品与访问说明"
[9]: https://help.x.com/en/using-x/about-grok "X 官方 Grok 使用说明"

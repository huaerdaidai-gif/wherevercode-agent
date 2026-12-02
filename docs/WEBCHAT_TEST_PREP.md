# Web Chat 八站登录实测准备包

**依据：** 已批准的 `docs/WEBCHAT_IMPLEMENTATION_SPEC.md` v1.0（分支 `docs/webchat-implementation-spec-20261202`，当前文档提交 `0b34363e`；该规格指向框架设计基线 `a6cf3cc4`）。本准备包不替代规格，也不执行登录态测试。

> **当前状态：八站全部保持 `mode=observe_only`、`ready=false`。** 公开登录入口核对不证明登录后控件、发送、会话续接、回复归属或完成判定。本文所有登录后选择器只作为候选记录栏，须由 Muse 在授权 Mac Chrome 登录实测后填写；不得把空白或推测写成已证。

## 使用边界与证据规则

本准备包只核对可公开访问的官网入口、官方登录帮助和公开页面结构。没有登录任何站点，也没有提交表单、使用凭证或访问账户内页面。网页登录方式可能因地区、账户资格、页面实验或时间发生变化；表格把无法由官方公开页面明确确认的内容保留为“未证”。选择器未登录后实测前一律写“候选 / 未证”。

每一份证据都必须绑定站点、宿主、浏览器/应用版本、地区/语言和测试时间。仅记录必要的结构信息：脱敏后的 URL 形态、可访问性角色与名称、控件可见/唯一/启用状态、匿名证据锚点编号和结果码。不得记录消息正文、账号标识、密码、验证码、二维码内容、Cookie、完整 URL query/hash、截图中的个人信息或浏览器存储。验证码、挑战页、风险提示、限流或布局漂移出现时停止并交由机主人工处理，不尝试绕过或反复触发。

规格 §3.4 要求 `sendReceipt`、`replyAttribution`、`completionSignal` 三项均有同宿主、同版本、已授权的端到端证据且为 `pass`，同时证据有效、opt-in 有效、kill switch 关闭、origin allowlist 命中，才能逐站设置 `ready=true`。本准备包不含上述登录态证据，因此不会将任何站标为 ready。

## 公开入口形态核对

“公开已证”仅指指定官网公开页或官方文档中可直接核实的事实，不代表账户可用或登录成功。入口登录方式以 Muse 在 Mac Chrome 实际看到的页面为准；如实测页面与公开说明不一致，应并列记录而非覆盖。

| 站点 | 官方公开入口 / 页结构 | 可由公开来源核实的登录方式 | 尚未公开核实或仍待实测 |
|---|---|---|---|
| ChatGPT | [登录页](https://chatgpt.com/auth/login) 当前公开呈现登录/注册标题、Google、Apple、电话、邮箱和 Continue。[1] | 当前公开入口列出 Google、Apple、电话与邮箱；OpenAI 帮助提醒应使用账户启用的原有登录方式，Microsoft 登录对相应既有账户适用。[2] | 本次未见扫码或设备码选项，不代表所有账户都没有；后续密码/MFA 步骤和登录后聊天 DOM、选择器、会话 URL、续聊均未证。 |
| Claude | [登录页](https://claude.ai/login) 的公开内容显示邮箱登录引导、账户选择和 passkey/security key 验证提示。[3] | 公开页面可核实邮箱链接与 passkey/security key 提示；其他按钮因登录状态或页面动态内容未在本次抓取中确认，不作推断。[3] | 是否显示 Google/Apple、密码、扫码或设备码须由 Muse 现场记录；登录后聊天 DOM、选择器、会话 URL、续聊均未证。 |
| Gemini | [公开入口](https://gemini.google.com/) 显示 Sign in 与未登录欢迎页。[4] 官方说明部分功能可在未登录时使用，更多功能或保存活动需要 Google Account 登录。[5] | 需登录的功能使用 Google Account；具体密码、passkey、扫码或验证码由 Google 账户认证流程决定，本次未进入。[5] | 登录后聊天 DOM、选择器、会话 URL、线程续接均未证；Google 登录必须走系统受信认证边界，不在嵌入式 WebView 承载。 |
| Grok | [公开登录入口](https://grok.com/sign-in) 显示 “You are signing into Grok” 与服务条款/隐私链接。[6] | 页面当前列出 Google、X、Apple、GitHub、email。[6] | email 后续认证步骤、密码/验证码、扫码/设备码未证；登录后网页操作、选择器、会话 URL 和续聊均未证。 |
| 豆包 | [豆包官网](https://www.doubao.com/) 当前公开读取到区域/登录提示；官方 [扫码登录说明](https://www.doubao.com/inapp/scan-login/outside) 指引用豆包 App 扫码。[7] [8] | 官方隐私政策列有手机号、运营商一键、Apple ID、抖音账号等注册/登录方式；不保证当前网页入口全部呈现。[9] | 当前网页的密码、短信验证码、设备码等步骤未知；地区/页面差异可能改变入口。登录后聊天控件与所有线程行为均未证。 |
| DeepSeek | [公开入口](https://chat.deepseek.com/) 当前中文页可见 +86 手机号验证码、密码登录、Apple 与微信扫码选项；[官网](https://www.deepseek.com/zh) 有网页版聊天入口。[10] [11] | 当前核对入口显示手机号验证码、密码、Apple 与微信扫码；本次页面未观察到 Google 按钮。[10] | 此次 +86/中文快照不代表所有地区/语言；邮箱、Google 登录可用性及后续额外验证均不推断。登录后 DOM、会话 URL、线程行为未证。 |
| 千问 | [Qwen 聊天入口](https://chat.qwen.ai/) 和 [独立登录页](https://chat.qwen.ai/auth?action=signin) 均公开可读；登录页有邮箱输入、Continue 与密码登录入口。[12] [13] | 登录页明确列邮箱验证码和密码登录；没有以阿里云通用 CIAM 推断其他社交登录。[13] | 其他认证因子、两域会话关系及登录后控件、会话 URL、线程续接未证。 |
| Kimi | [Kimi 官网](https://www.kimi.com/) 可见产品入口与 Log in；[旧入口 kimi.moonshot.cn](https://kimi.moonshot.cn/) 的公开内容亦有登录入口，不据此假定两域登录态互通。[14] [15] | 消费者网页登录的具体认证方式在所查公开页面未说明；不以开放平台认证推断消费者网页方式。[14] [15] | 密码、扫码、短信验证码、设备码等均未证；登录后 DOM、会话 URL 和续聊未证。 |

公开页面可能随地区、浏览器、语言、账户状态和时间动态变化。上表事实只描述核对时可见的官网公开内容；登录入口本身不证明账户资格、认证成功、登录后 UI 或任何站点 readiness。官方页未清楚说明的方式均留作未知。

## 每站实测清单与“已证”判定

请 Muse 对每站单独执行；不要在一次测试中借用另一站或另一地区的结果。

| 项目 | 采集方法 | “已证 / pass”判定 | 失败或不确定时的记录口径 |
|---|---|---|---|
| 运行环境 | 记录宿主类型、Mac Chrome 版本、站点/页面版本（若可见）、地区/语言、日期时间；不得记账户名。 | 每条证据均可回溯到同一环境配置。 | 缺字段写“未采集”，不得借用其他站点或历史记录。 |
| 入口与登录形态 | 打开上表官网入口，仅观察公开页/登录入口；记录页面显示的按钮文本与可见方式类别，不点提交、不采集任何秘密。实际登录由机主自行在页面完成。 | 入口 origin 属批准白名单；登录方式来自官网当前实见或官方公开来源。 | 跳转、区域差异、第三方登录或动态入口无法确认时记“未证/待机主实见”。 |
| 登录后页面状态 | 由机主完成登录后，观察当前被授权页面中的聊天界面及可见登录/挑战提示。 | 页面证据来自登录后聊天 UI 与当前会话，不以首页能打开推断 `authenticated`。 | Challenge、风险、受限、空白或归属不明分别记录；停止自动操作。 |
| 输入区候选 | 保存脱敏 accessibility snapshot；按 role/name、label、placeholder、可见文本及候选唯一性记录。selector 原文逐项标注“候选/未证”，直到实测。 | 唯一、可见、可编辑输入目标与用户当前目标会话一致；只记录定位证据，不保存正文。 | 0 个或多个候选、可能是搜索/登录框、不可编辑：`SELECTOR_NOT_FOUND` 或 `AMBIGUOUS_TARGET`，不尝试相似控件。 |
| 发送控件候选 | 观察唯一可见按钮的 role/name、disabled 状态和它与输入区的结构关系；仅在获授权测试阶段执行单一路径提交。 | 单一提交动作；提交前确认文本出现在预定 composer；提交后目标会话新增本轮用户消息恰好一次。 | 双按钮、禁用、提交回执不明、疑似已发送：记录 `SUBMISSION_UNKNOWN` 并冻结该线程，不重发。 |
| 完成信号候选 | 观察本轮回复对应的生成/停止控件、消息节点变化以及已验证的稳定窗口；覆盖正常流式、慢速流式与空回复测试情形。 | 以实测完成标记或“assistant 新节点稳定 + 无生成提示”的组合判定；单独 DOM 静默、固定 sleep 或网络 idle 不算通过。 | 信号冲突或回复仍增长：`completion=unknown`，不可转发为已完成。 |
| 会话 URL / conversationId | 在同一测试会话观察脱敏后的 path 形态；记录 query/hash 已剥离。执行获授权的新会话/刷新观察，核对 URL 与页面会话身份。 | 稳定、非敏感的路径 ID 与页面实际会话一致，才可记录“映射候选已证”；否则关闭自动 resume。 | ID 缺失、易变、位于 query/hash 或刷新后无法证明同一会话：ID/续接写“未证”，用本地随机 key 仅用于记录，不宣称可恢复。 |
| 线程延续 | 在授权测试中从同一对话继续、刷新或重开当前站点；核对当前 thread 与最后消息归属。 | 能从页面证据确认同一个会话，并仅续接原 thread；不重复提交。 | 无法证明同一会话：`SESSION_UNKNOWN`；不从标题/提示词推导 ID。 |
| 回复归属与抽取 | 仅用无敏感合成测试文本；以提交前基线和提交后 DOM 差分确认新增 user 与 assistant 节点。 | 新增回复确属目标会话、本轮消息之后的 assistant 输出；历史消息、推荐问题、工具 UI 不混入。 | 角色或边界不清：`REPLY_AMBIGUOUS`，不抽取/转发。 |
| 错误与结束整理 | 只记录当次实际出现的明确分类与证据锚点；结束时停止测试、清除本地临时合成数据（若站点支持）。 | 仅将清楚可见的登录、挑战、访问限制、限流、网络错误映射到规格错误码。 | 不为验证而刻意触发 CAPTCHA/限流；未知提示写原类别“未知（脱敏）”，立即暂停并交机主。 |

### 每站证据记录表（每站各填写一份）

以下表格共八份，采集到的信息必须逐项填写；未测试项写 `未证`，候选控件写 `候选 / 未证`。不可留空后被误解为通过。

#### ChatGPT

| 字段 | 填写值 |
|---|---|
| 站点 / 官方宿主 / 官方 origin | ChatGPT / OpenAI / `https://chatgpt.com/`；公开登录入口 `https://chatgpt.com/auth/login` |
| 测试状态 | `observe_only`；`ready=false`；登录态实测：未开始 / 进行中 / 完成 |
| 测试日期时间 / 地区语言 / Mac Chrome 版本 | 未证：待 Muse 填写 |
| 页面/站点版本（若可见）/ 入口公开形态 | 公开登录页列 Google、Apple、电话、邮箱与 Continue；页面因账户/地区可变；登录后页面版本未证 |
| 登录方式实见（只记类别，不记凭证）/是否需机主操作 | 公开可证方式见入口表；Microsoft 仅对相应既有账户的帮助说明适用；实际账户验证步骤待实见，凭证由机主处理 |
| 登录后状态 / 挑战或限制状态 | 未证 |
| 输入框 role/name/label 候选 / selector / 唯一性与可见性 | 候选 / 未证；未做登录实测 |
| 发送键 role/name 候选 / selector / disabled 状态 | 候选 / 未证；未做登录实测 |
| 完成信号候选 / 实测信号与观测窗口 | 候选 / 未证；未做登录实测 |
| 脱敏会话 URL path 形态 / query/hash 是否剥离 / ID 稳定性 | 未证；不要记录完整 query/hash |
| 线程延续方式 / 刷新或新会话证据 | 未证 |
| 发送回执 / 回复归属 / 完成三门状态 | `unverified / unverified / unverified` |
| 证据锚点编号（脱敏 snapshot、记录或截图 ID） | 未证 |
| 失败、歧义、未证项 / 下一步 | 未证；不得标记 ready |

#### Claude

| 字段 | 填写值 |
|---|---|
| 站点 / 官方宿主 / 官方 origin | Claude / Anthropic / `https://claude.ai/`；公开登录入口 `https://claude.ai/login` |
| 测试状态 | `observe_only`；`ready=false`；登录态实测：未开始 / 进行中 / 完成 |
| 测试日期时间 / 地区语言 / Mac Chrome 版本 | 未证：待 Muse 填写 |
| 页面/站点版本（若可见）/ 入口公开形态 | 本次可读的公开登录页含邮箱登录引导、账户选择与 passkey/security key 提示；登录后页面版本未证 |
| 登录方式实见（只记类别，不记凭证）/是否需机主操作 | 当前页面公开可核实邮箱链接与 passkey/security key 提示；Google/Apple/其它方式留待 Muse 现场记录，不作推断 |
| 登录后状态 / 挑战或限制状态 | 未证 |
| 输入框 role/name/label 候选 / selector / 唯一性与可见性 | 候选 / 未证；未做登录实测 |
| 发送键 role/name 候选 / selector / disabled 状态 | 候选 / 未证；未做登录实测 |
| 完成信号候选 / 实测信号与观测窗口 | 候选 / 未证；未做登录实测 |
| 脱敏会话 URL path 形态 / query/hash 是否剥离 / ID 稳定性 | 未证；不要记录完整 query/hash |
| 线程延续方式 / 刷新或新会话证据 | 未证 |
| 发送回执 / 回复归属 / 完成三门状态 | `unverified / unverified / unverified` |
| 证据锚点编号（脱敏 snapshot、记录或截图 ID） | 未证 |
| 失败、歧义、未证项 / 下一步 | 未证；不得标记 ready |

#### Gemini

| 字段 | 填写值 |
|---|---|
| 站点 / 官方宿主 / 官方 origin | Gemini / Google / `https://gemini.google.com/` |
| 测试状态 | `observe_only`；`ready=false`；登录态实测：未开始 / 进行中 / 完成 |
| 测试日期时间 / 地区语言 / Mac Chrome 版本 | 未证：待 Muse 填写 |
| 页面/站点版本（若可见）/ 入口公开形态 | 本次公开入口显示 Sign in 与未登录欢迎页；官方说明部分功能可未登录使用；登录后页面版本未证 |
| 登录方式实见（只记类别，不记凭证）/是否需机主操作 | 需要登录的 Gemini 功能使用 Google Account；机主通过系统受信浏览器/认证组件操作，不在 WebView 输入凭证 |
| 登录后状态 / 挑战或限制状态 | 未证 |
| 输入框 role/name/label 候选 / selector / 唯一性与可见性 | 候选 / 未证；未做登录实测 |
| 发送键 role/name 候选 / selector / disabled 状态 | 候选 / 未证；未做登录实测 |
| 完成信号候选 / 实测信号与观测窗口 | 候选 / 未证；未做登录实测 |
| 脱敏会话 URL path 形态 / query/hash 是否剥离 / ID 稳定性 | 未证；不要记录完整 query/hash |
| 线程延续方式 / 刷新或新会话证据 | 未证；无 Cookie/token/授权码回拷 |
| 发送回执 / 回复归属 / 完成三门状态 | `unverified / unverified / unverified` |
| 证据锚点编号（脱敏 snapshot、记录或截图 ID） | 未证 |
| 失败、歧义、未证项 / 下一步 | 未证；不得标记 ready |

#### Grok

| 字段 | 填写值 |
|---|---|
| 站点 / 官方宿主 / 官方 origin | Grok / xAI / `https://grok.com/` |
| 测试状态 | `observe_only`；`ready=false`；登录态实测：未开始 / 进行中 / 完成 |
| 测试日期时间 / 地区语言 / Mac Chrome 版本 | 未证：待 Muse 填写 |
| 页面/站点版本（若可见）/ 入口公开形态 | 登录页显示 “You are signing into Grok”；登录后页面版本未证 |
| 登录方式实见（只记类别，不记凭证）/是否需机主操作 | 公开页当前列 Google、X、Apple、GitHub、email；email 后续步骤未证，机主自行完成 |
| 登录后状态 / 挑战或限制状态 | 未证 |
| 输入框 role/name/label 候选 / selector / 唯一性与可见性 | 候选 / 未证；未做登录实测 |
| 发送键 role/name 候选 / selector / disabled 状态 | 候选 / 未证；未做登录实测 |
| 完成信号候选 / 实测信号与观测窗口 | 候选 / 未证；未做登录实测 |
| 脱敏会话 URL path 形态 / query/hash 是否剥离 / ID 稳定性 | 未证；不要记录完整 query/hash |
| 线程延续方式 / 刷新或新会话证据 | 未证 |
| 发送回执 / 回复归属 / 完成三门状态 | `unverified / unverified / unverified` |
| 证据锚点编号（脱敏 snapshot、记录或截图 ID） | 未证 |
| 失败、歧义、未证项 / 下一步 | 未证；不得标记 ready |

#### 豆包

| 字段 | 填写值 |
|---|---|
| 站点 / 官方宿主 / 官方 origin | 豆包 / ByteDance / `https://www.doubao.com/`；官方扫码说明见 `/inapp/scan-login/outside` |
| 测试状态 | `observe_only`；`ready=false`；登录态实测：未开始 / 进行中 / 完成 |
| 测试日期时间 / 地区语言 / Mac Chrome 版本 | 未证：待 Muse 填写 |
| 页面/站点版本（若可见）/入口公开形态 | 当前公开首页出现区域/登录提示；官方扫码说明指引用豆包 App 扫码；登录后版本未证 |
| 登录方式实见（只记类别，不记凭证）/是否需机主操作 | 网页扫码方式有官方说明；隐私政策列举的手机号、运营商一键、Apple ID、抖音账号不代表网页当前均展示；机主操作 |
| 登录后状态 / 挑战或限制状态 | 未证 |
| 输入框 role/name/label 候选 / selector / 唯一性与可见性 | 候选 / 未证；公开观察到的“新对话”不等于登录后输入框 |
| 发送键 role/name 候选 / selector / disabled 状态 | 候选 / 未证；未做登录实测 |
| 完成信号候选 / 实测信号与观测窗口 | 候选 / 未证；未做登录实测 |
| 脱敏会话 URL path 形态 / query/hash 是否剥离 / ID 稳定性 | 未证；不要记录完整 query/hash |
| 线程延续方式 / 刷新或新会话证据 | 未证 |
| 发送回执 / 回复归属 / 完成三门状态 | `unverified / unverified / unverified` |
| 证据锚点编号（脱敏 snapshot、记录或截图 ID） | 未证 |
| 失败、歧义、未证项 / 下一步 | 未证；不得标记 ready |

#### DeepSeek

| 字段 | 填写值 |
|---|---|
| 站点 / 官方宿主 / 官方 origin | DeepSeek / `https://chat.deepseek.com/` |
| 测试状态 | `observe_only`；`ready=false`；登录态实测：未开始 / 进行中 / 完成 |
| 测试日期时间 / 地区语言 / Mac Chrome 版本 | 未证：待 Muse 填写 |
| 页面/站点版本（若可见）/入口公开形态 | 当前中文公开页显示 +86 手机号验证码、密码、Apple 与微信扫码；本次快照未见 Google 按钮 |
| 登录方式实见（只记类别，不记凭证）/是否需机主操作 | 当前公开入口只记录所见方式；此前规格观察提到邮箱/Google，与本次快照不一致，须由 Muse 按现场页面记录，不合并推断 |
| 登录后状态 / 挑战或限制状态 | 未证 |
| 输入框 role/name/label 候选 / selector / 唯一性与可见性 | 候选 / 未证；认证页输入框不得误认聊天 composer |
| 发送键 role/name 候选 / selector / disabled 状态 | 候选 / 未证；未做登录实测 |
| 完成信号候选 / 实测信号与观测窗口 | 候选 / 未证；未做登录实测 |
| 脱敏会话 URL path 形态 / query/hash 是否剥离 / ID 稳定性 | 未证；认证路径不是 conversationId 证据 |
| 线程延续方式 / 刷新或新会话证据 | 未证 |
| 发送回执 / 回复归属 / 完成三门状态 | `unverified / unverified / unverified` |
| 证据锚点编号（脱敏 snapshot、记录或截图 ID） | 未证 |
| 失败、歧义、未证项 / 下一步 | 未证；不得标记 ready |

#### 千问

| 字段 | 填写值 |
|---|---|
| 站点 / 官方宿主 / 官方 origin | 千问 / Alibaba / `https://chat.qwen.ai/`；独立登录页 `https://chat.qwen.ai/auth?action=signin`。`www.qianwen.com` 不默认与其认证态关联 |
| 测试状态 | `observe_only`；`ready=false`；登录态实测：未开始 / 进行中 / 完成 |
| 测试日期时间 / 地区语言 / Mac Chrome 版本 | 未证：待 Muse 填写 |
| 页面/站点版本（若可见）/入口公开形态 | 登录页当前显示邮箱输入、Continue 与密码登录入口 |
| 登录方式实见（只记类别，不记凭证）/是否需机主操作 | 邮箱验证码和密码登录；其它认证因子未证，邮箱验证码由机主处理 |
| 登录后状态 / 挑战或限制状态 | 未证 |
| 输入框 role/name/label 候选 / selector / 唯一性与可见性 | 候选 / 未证；未登录公开页 textbox 不能证明登录后稳定性 |
| 发送键 role/name 候选 / selector / disabled 状态 | 候选 / 未证；未做登录实测 |
| 完成信号候选 / 实测信号与观测窗口 | 候选 / 未证；未做登录实测 |
| 脱敏会话 URL path 形态 / query/hash 是否剥离 / ID 稳定性 | 未证；不得持久化认证路由 query |
| 线程延续方式 / 刷新或新会话证据 | 未证；两域不默认视为同一 session |
| 发送回执 / 回复归属 / 完成三门状态 | `unverified / unverified / unverified` |
| 证据锚点编号（脱敏 snapshot、记录或截图 ID） | 未证 |
| 失败、歧义、未证项 / 下一步 | 未证；不得标记 ready |

#### Kimi

| 字段 | 填写值 |
|---|---|
| 站点 / 官方宿主 / 官方 origin | Kimi / Moonshot AI / `https://www.kimi.com/` |
| 测试状态 | `observe_only`；`ready=false`；登录态实测：未开始 / 进行中 / 完成 |
| 测试日期时间 / 地区语言 / Mac Chrome 版本 | 未证：待 Muse 填写 |
| 页面/站点版本（若可见）/入口公开形态 | 官网公开产品入口可访问；相关旧域 `kimi.moonshot.cn` 也出现登录入口，不预设与当前域会话互通 |
| 登录方式实见（只记类别，不记凭证）/是否需机主操作 | 消费者网页登录选项在已查公开页面未说明；开放平台认证不得代替消费者网页登录证据 |
| 登录后状态 / 挑战或限制状态 | 未证 |
| 输入框 role/name/label 候选 / selector / 唯一性与可见性 | 候选 / 未证；公开文本不是 DOM selector 证据 |
| 发送键 role/name 候选 / selector / disabled 状态 | 候选 / 未证；未做登录实测 |
| 完成信号候选 / 实测信号与观测窗口 | 候选 / 未证；未做登录实测 |
| 脱敏会话 URL path 形态 / query/hash 是否剥离 / ID 稳定性 | 未证；不要以会话标题/正文构造 ID |
| 线程延续方式 / 刷新或新会话证据 | 未证 |
| 发送回执 / 回复归属 / 完成三门状态 | `unverified / unverified / unverified` |
| 证据锚点编号（脱敏 snapshot、记录或截图 ID） | 未证 |
| 失败、歧义、未证项 / 下一步 | 未证；不得标记 ready |

## Muse 登录实测 runbook

### 推荐顺序

建议先完成 ChatGPT、Claude、Gemini、Grok 四站，再做千问、DeepSeek、豆包、Kimi。前四站可先统一 Mac Chrome 记录法与语义证据格式；Gemini 的 Google 登录需单独验证系统受信浏览器/认证组件边界，不在嵌入式 WebView 输入账号资料。国内四站放在后半段，给机主预留手机号/邮箱验证码、设备确认或地区/账号资格问题的人工协助时间。此顺序只是排程建议，不是登录方式或页面稳定性的判断，也不意味着任何站已 ready。

### 每站预计采集量

每站计划至少 10 个结构化证据锚点：公开入口/登录提示 1；登录后认证状态 1；输入框候选 1；发送控件候选与启用状态 1；一次无敏感合成消息的单次提交及回执 1；会话 URL 脱敏形态 1；新增 user/assistant 消息归属 1；完成信号与稳定窗口 1；线程续接或刷新结果 1；结束状态/未证项记录 1。出现新的会话入口或错误分类时按实际增加证据锚点。截图不是必须项；若截图可能包含账户/消息/凭证，一律不留存，优先使用脱敏结构记录。不得为了采样而诱发验证码、风险挑战或限流。

### 操作步骤

1. 在测试记录中先写站点、Mac Chrome 版本、地区语言、时间、测试者代号和证据记录 ID；确认用户已在该站授权的隔离测试环境中操作，且站点仍为 `observe_only`。
2. Muse 打开上表官网入口并记录未登录公开页可见的登录方式。机主自行操作登录；助手不代输账号、不读取 OTP/二维码、不记录秘密。若页面出现挑战、风险、条款、地区限制或账户资格问题，暂停并标注状态，不继续猜测。
3. 登录后先保存脱敏 accessibility snapshot 或经人工检查的结构记录，确认站点 origin、会话身份与唯一可见候选。只把 role/name/label 或 selector 暂记“候选”；不要立即将候选变成驱动配置或 ready 证据。
4. 在用户批准的测试对话中，用无敏感合成文本做单次提交。记录提交前后匿名状态锚点、提交回执和消息数量；若是否提交不确定，置 `SUBMISSION_UNKNOWN` 并冻结线程，严禁重发。
5. 观察本轮回复归属、生成状态、停止/完成提示与稳定窗口。只有回到当前本轮 assistant 消息且完成证据充分时才记 `pass`；否则写 `unknown`。按用户授权范围测试同会话续聊、刷新或新建会话，不操作其它标签或账号。
6. 逐站分别填写证据表，保留每一未证项和失败事实。确认测试结束后由 Muse 复核同宿主、版本、地区证据并按 §3.4 决定后续验收；本准备包本身不改变 `mode` 或 `ready`。

### 国内四站机主配合点

豆包：官方隐私政策列有手机号/短信、运营商一键、Apple ID 与抖音账号等方式，但不证明网页版当前都展示。公开扫码说明明确要求用豆包 App 扫码。机主需自行选用已授权账号并完成人机验证或设备确认；不要将工作版入口当作消费者网页入口。

DeepSeek：本次中文公开页显示 +86 手机号验证码、密码、Apple 和微信扫码；未观察到 Google 按钮。此前批准规格记录了不同入口观察，Muse 应以自己测试时实际页面为准，并分别记录地区/语言；不得据此推断邮箱或 Google 登录。若出现 Google 外跳，须遵从规格的系统认证组件边界，不做 WebView Cookie/令牌回拷。

千问：公开登录路由显示邮箱验证码和密码选项。邮箱验证码须由机主现场输入；如出现其他账号/组织或地区条件，记录实见，不从通用阿里云 CIAM 列表推测更多千问网页登录方式。

Kimi：消费者网页登录方式仍未证。机主到场查看当前页面并自行完成其要求的授权；若实际出现短信、扫码、设备确认或其它验证，只记录“页面实见的方式类别”，不向准备包/频道发送验证码或二维码内容。

## References

[1]: https://chatgpt.com/auth/login "ChatGPT sign-in"
[2]: https://help.openai.com/en/articles/7426629-why-cant-i-log-in-to-chatgpt "OpenAI troubleshooting login issues"
[3]: https://claude.ai/login "Claude sign-in"
[4]: https://gemini.google.com/ "Gemini web app"
[5]: https://support.google.com/gemini/answer/13278668 "Use Gemini Apps without signing in"
[6]: https://grok.com/sign-in "Grok sign-in"
[7]: https://www.doubao.com/ "豆包官网"
[8]: https://www.doubao.com/inapp/scan-login/outside "豆包扫码登录说明"
[9]: https://www.doubao.com/legal/privacy "豆包隐私政策"
[10]: https://chat.deepseek.com/ "DeepSeek Chat sign-in"
[11]: https://www.deepseek.com/zh "DeepSeek 官网"
[12]: https://chat.qwen.ai/ "Qwen Chat"
[13]: https://chat.qwen.ai/auth?action=signin "Qwen sign-in"
[14]: https://www.kimi.com/ "Kimi 官网"
[15]: https://kimi.moonshot.cn/ "Kimi legacy web入口"

实施依据：仓库 `docs/WEBCHAT_IMPLEMENTATION_SPEC.md`（分支 `docs/webchat-implementation-spec-20261202`，基线提交 `0b34363e`；其 §3.4 为 ready gate）。国内四站既有未登录观察见 `docs/webchat-driver-research.md`，提交 `73dd0b163e24dda191a002aa6c726528043ee8e1`；与本次公开页不同的地方保留为差异，不覆盖为同一事实。

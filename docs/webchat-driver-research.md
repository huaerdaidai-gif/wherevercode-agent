# 国内 Chat 网页驱动调研：豆包、DeepSeek、千问与 Kimi

**核查日期：2026-12-02。** 以下结论来自公开官方网页、公开帮助文档及未登录页面观察。没有登录任何账号，也没有使用或尝试任何凭证。UI 会因地区、语言、灰度发布和时间变化；选择器应优先使用语义角色、可访问名称和可见文本，不依赖易变的 CSS 类名。

## 对照表

| 产品 | 网页入口与本次未登录观察 | 登录方式 | WebView 登录拦截 | 新建会话、输入与回复状态的选择器线索 |
|---|---|---|---|---|
| 豆包 | [doubao.com](https://www.doubao.com/)，聊天路径 `/chat/`。本次站点页面显示“受区域限制，请先登录再使用豆包”，但浏览器实际打开 `/chat/` 时可见侧栏和“新对话”等会话外壳；未显示可提交消息的输入框。[1] [2] | 账号条款列出手机号/短信、运营商一键登录、Apple ID、抖音账号绑定等方式；不能据此推断当前普通网页版在每个地区都显示全部选项。[3] | 未证实。豆包插件的 `web-view` 域名白名单规则不是主站账号登录政策。[5] | 本次 DOM 观察到 `div[role="button"]` 且文本为“新对话”或“新工作任务”，以及“对话”“工作”按钮。输入、发送、最新回复容器和完成状态在本次登录外页面未观察到。建议只在获准登录的测试环境中再定位。 |
| DeepSeek | [chat.deepseek.com](https://chat.deepseek.com/)。未登录时进入登录页，没有可用聊天输入框。[6] | 实际页面可见手机号/邮箱输入框、密码输入框，以及 Google、Apple 登录按钮；官方 App 公告也列出邮箱、Google、Apple 方式。网页界面可能因地区/语言不同而变化。[6] [7] | 未证实。公开的单个历史 WebView/CAPTCHA 故障报告不足以证明普遍拦截。[10] | 登录页实际观察到 `input[placeholder="Phone number / email address"]`、`input[type="password"]`，及按可见名称定位的 `Log in`、`Sign up`、`Forgot password?`、`Log in with Google`、`Login with Apple` 控件。聊天页的新对话、composer、回答节点及完成指示器未登录不可观察。 |
| 千问 | [qianwen.com](https://www.qianwen.com/)。公开首页呈现对话侧栏与“向千问提问”composer；本次没有提交消息。官方登录路由为 [chat.qwen.ai/auth?action=signin](https://chat.qwen.ai/auth?action=signin)。[11] [12] | 官方登录路由显示邮箱验证码登录和密码登录。通用阿里云 CIAM 文档里的社交登录选项不代表千问消费者网页已经启用这些方式。[12] [13] | 未证实。 | 本次 DOM 观察到 composer 为 `[role="textbox"]`，可见提示“向千问提问”；还观察到 `button[aria-label="添加附件"]` 和按 `aria-label` 命名的功能按钮（如“快速”“AI生图”）。新建会话可优先按侧栏可见文本/按钮名称定位；发送按钮、最新 assistant 回复节点和完成状态没有在未登录状态下实测。 |
| Kimi | [kimi.com](https://www.kimi.com/)。官方公开页面文本列出“新建对话”、聊天导航和主输入区；本次自动浏览器未能稳定提取 DOM，因此这些只能作页面文本观察，不是已验证的 CSS 选择器。[14] | 普通消费者网页的具体登录选项未能从所查官方帮助文档确认。开放平台登录方式不等同于 Kimi 消费者网页方式。[15] | 未证实。没有找到确认主站 WebView 普遍拦截的官方资料。[14] [16] | 页面文本观察提示可用“新建对话”可见名称和主输入区文案作语义定位候选；实际角色、属性、发送按钮、最新回复节点及生成完成标识均未在本次 DOM 观察中确认。登录后的驱动流程需在获准账号测试中验证。 |

## 对话操作的选择器级核对

| 产品 | 新建会话 | 输入与发送 | 读取最新回复 | 判断回复完成 |
|---|---|---|---|---|
| 豆包 | 已观察到 `div[role="button"]` 文本“新对话”；“新工作任务”是另一项功能，勿混淆。 | 未登录页面没有观察到输入框或发送按钮。 | 未观察到回复节点。 | 未观察到停止生成/完成状态。 |
| DeepSeek | 登录页无聊天会话控件，未观察。 | 登录页只有手机号/邮箱及密码等认证字段；聊天输入与发送未观察。 | 未观察到回复节点。 | 未观察到生成状态指示器。 |
| 千问 | 官方页面文本有“新对话”侧栏入口；DOM 查询未确认它的具体 tag/role。 | 已观察到 `[role="textbox"]`，提示“向千问提问”；本次空输入状态未确认发送按钮名称，也没有提交。 | 未观察到真实回复节点。 | 未观察到回答中的停止按钮或完成标记。 |
| Kimi | 页面文本观察到“新建对话”，DOM 定位未能确认。 | 页面文本观察到主 composer；本次 DOM 不可用，发送控件未确认。 | 未观察到真实回复节点。 | 未观察到完成标记。 |

以上“未观察到”只表示本次不登录的公开页面没有提供足以证明的可用控件，并不表示该产品没有这些功能。对这四个站点，页面语义可能变化；后续获准测试时应记录当前 DOM，再使用可访问名称、`role` 和输入框语义定位。对于流式回答结束信号，本次四家均未实测，不应把某个通用 CSS selector 宣称为已验证实现。

## 豆包

普通网页聊天入口为 `https://www.doubao.com/chat/`。本次访问同时看到区域提示“受区域限制，请先登录再使用豆包”，而聊天路径的 DOM 仍呈现“新对话”“新工作任务”、侧栏项目链接、“更多”以及“对话/工作”切换。两种观察说明页面状态可能受区域或页面路由影响；不能把这一轮看到的登录门槛泛化到所有用户。[1] [2]

账号服务须知描述手机号验证、运营商一键登录、Apple ID 和抖音账号关联等账号方式。豆包工作帮助页另列飞书扫码等企业产品方式，不能直接当作个人版网页登录菜单。官方账号说明提到新设备、异地登录和异常操作可能触发额外身份核验；它没有说每次登录都要 CAPTCHA。Cookie 可用于安全登录和减少重复输入，但公开条款没有给出固定会话时长。[3] [4] [8]

页面选择器方面，本次 DOM 看到可用文本为“新对话”的 `div[role="button"]`，可见文本为“新工作任务”的 `div[role="button"]`，以及文本“对话”“工作”的 `button`。本次没有看到 composer 或发送按钮，也没有真实回复可用于定位最新消息和生成完成状态。这些步骤应标为未验证，不要用猜测的类名当稳定定位器。豆包插件自身的 `web-view` 组件需要域名白名单，仅适用于插件内容加载，与主站账号登录是否允许 WebView 无关。[5]

## DeepSeek

官方入口为 `https://chat.deepseek.com/`。本次页面导航到 `/sign_in`，可见手机号/邮箱和密码输入框，以及 Google、Apple 登录按钮；ChatGPT式对话页的输入、发送和回复区在登录前不可见。官方 App 公告同样列出邮箱、Google Account 和 Apple ID，但公告不保证每个地区的网页都呈现完全相同的登录菜单。[6] [7]

DeepSeek Cookie 政策区分浏览器会话 Cookie 与持久 Cookie，并列出用于安全目的的 Cookie 时长；这不是“登录一定持续多久”的承诺。官方资料没有确认固定 CAPTCHA 触发规则或“异地登录”提示条件。第三方论坛曾有 Android WebView 中 CAPTCHA 循环的个案，时间较早且非官方，不能据此认定现行网页普遍阻止 WebView 登录。[9] [10]

登录页可用语义属性定位：手机号/邮箱框的 placeholder 为 `Phone number / email address`，密码框为 `input[type="password"]`；Google、Apple 和登录动作可按可见名称匹配。不要在无账号状态下猜测聊天 composer 的 selector，也不要把登录页按钮误认成聊天发送按钮。最新回复和完成状态没有在本次未登录观察中验证。

## 千问

消费者入口为 `https://www.qianwen.com/`。页面可见新对话/侧栏区域和“向千问提问”输入区域，并显示快速、PPT 创作、AI 生视频、AI 生图、代码、翻译等功能入口。官方登录页 `https://chat.qwen.ai/auth?action=signin` 显示邮箱验证码登录和密码登录。本次未提交输入，因此没有验证发送或回复流程。[11] [12]

DOM 中 composer 暴露为 `[role="textbox"]`，并显示文本“向千问提问”；附件按钮有 `aria-label="添加附件"`，其他功能按钮也使用可访问名称。驱动实现宜先用 role 与名称查找，再将 CSS 类作为临时诊断信息，而不是硬编码。阿里云通用 CIAM 文档提及的支付宝、微信等第三方授权是可配置能力，不是千问已开放对应登录方式的证据。[13]

公开资料没有确认千问网页登录是否会阻止嵌入式 WebView、何时出现 CAPTCHA、陌生地点登录的具体规则，也没有披露普通对话登录态的 Cookie 生命周期；这些都标为未证实。

## Kimi

官方网页入口为 `https://www.kimi.com/`。公开页面文本提到“新建对话”、聊天历史、主 composer、模型选择和工具入口。由于本次浏览器没有稳定提取出 Kimi 的页面 DOM，无法确认这些控件对应的具体 tag、role 或 ARIA 名称。消费者网页登录方式也没有从所查官方帮助材料中得到明确答案；不要把 Kimi 开放平台或 Kimi Code 登录方式套用于普通网页聊天。[14] [15]

官方浏览器扩展说明其可以操作网页、填写表单并使用浏览器中已有的登录状态。这只说明该扩展自己的运行方式，不是任意第三方自动化获准登录 Kimi 的依据。官方设备管理说明支持查看并移除账号设备，但没有给出普通网页会话的过期时长。官方聊天故障说明提到发送频率限制和网络不稳定可能造成发送失败。未找到官方材料确认主站 WebView 拦截、CAPTCHA 或陌生登录告警规则，因此这些项均为未证实。[16] [17] [18]

## 驱动实现建议与未验证项

本轮没有使用账号登录或发送测试消息。因此四个平台的“读取最后一条 assistant 回复”和“可靠判定生成完成”均没有实测证据。当前可观察到的选择器只覆盖登录外页面中真实出现的控件，不能据此推导登录后的消息 DOM。

实现时先查 `getByRole('button', {name: /新对话|新建对话|new chat/i})` 或精确可见文本；输入优先查 `[role="textbox"]`、`textarea` 或 `[contenteditable="true"]`，并以页面可访问名称复核。发送按钮应先查可访问名称或按钮文本，再判断是否被禁用。只有获准登录的验证环境才能确认这些定位是否适用于已登录页面。

若后续获得授权做登录态测试，可用“最后一个 assistant 消息容器”作为候选回复区域，并同时检测页面的停止生成/发送按钮状态与回复文本是否持续变化。产品页面可能没有稳定公开的 `data-*` 消息属性；在观察到真实 DOM 之前，不要把 `[data-message-author-role="assistant"]` 或特定 class 写成产品已验证 selector。发送结果和完成判定仍需分别覆盖正常回答、流式输出、错误提示、网络中断和空回复等情形。

## References

[1]: https://www.doubao.com/ "豆包官网"
[2]: https://www.doubao.com/chat/ "豆包聊天页"
[3]: https://www.doubao.com/legal/doubao_account_service_terms "豆包账号服务须知"
[4]: https://www.doubao.com/work/docs/zh-cn/articles/517981729995-account "豆包工作登录与管理账号"
[5]: https://open.doubao.com/apps-plugin/docs/components/open/web-view "豆包插件 web-view 文档"
[6]: https://chat.deepseek.com/ "DeepSeek 聊天登录页"
[7]: https://api-docs.deepseek.com/news/news250115/ "DeepSeek 官方 App 公告"
[8]: https://www.doubao.com/legal/privacy "豆包隐私政策"
[9]: https://cdn.deepseek.com/policies/en-US/cookies-policy.html "DeepSeek Cookies Policy"
[10]: https://community.cloudflare.com/t/android-webview-and-cloudflare-captcha/791093 "Android WebView and Cloudflare CAPTCHA 个案讨论"
[11]: https://www.qianwen.com/ "千问官方网页"
[12]: https://chat.qwen.ai/auth?action=signin "千问官方登录页"
[13]: https://help.aliyun.com/zh/idaas/ciam/user-guide/social-media "阿里云 CIAM 社交平台登录文档"
[14]: https://www.kimi.com/ "Kimi 官方网页"
[15]: https://www.kimi.com/help/others/phone-profile "Kimi 手机号与个人资料帮助"
[16]: https://www.kimi.com/en/help/kimi-browser-extension/kimi-browser-extension-how-it-works "Kimi 浏览器扩展工作方式"
[17]: https://www.kimi.com/help/others/device-management "Kimi 登录设备管理说明"
[18]: https://www.kimi.com/en/help/others/chat-issues "Kimi 聊天常见问题"

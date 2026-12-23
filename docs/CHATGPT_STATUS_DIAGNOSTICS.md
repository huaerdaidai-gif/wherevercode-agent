# ChatGPT 显示状态不一致排查清单

## 范围与结论

本文只提供排查顺序和验收证据，不改变 App 状态机、不代替用户登录、不读取或保存密码、验证码、Cookie、完整 URL query/hash 或聊天正文。当前不能把“网页能打开”当成 ChatGPT 已登录，也不能把平台席位 `online` 当成站点会话可发送。

问题应先拆成三个独立事实：

1. **平台席位身份**：服务端 token 是否认证为预期 seat，是否因旧别名/合并显示为 canonical seat。
2. **设备实例在线性**：该 seat 是否有新鲜实例心跳；实例是否被错误地保留、重复注册或主动注销。
3. **站点会话可用性**：用户当前授权的 ChatGPT 页面是否真的处于已认证聊天页、是否出现挑战/限制、composer 是否经过授权实测可用。

## 排查顺序

### 1. 固定时间与身份边界

记录 UTC 时间、App 版本、服务端版本、设备平台、实例 ID 的脱敏标识和 canonical seat ID。只记录状态枚举、时间戳和证据键，不记录账号邮箱、消息正文、Cookie 或完整地址参数。

验收：同一份证据能明确区分 `authenticated_agent_id`、canonical `agent_id`、实例 ID 和站点 ID；没有把显示名当作身份主键。

### 2. 核对服务端席位认证

用当前 App 使用的凭证做一次只读认证/状态读取，检查：token 未过期、未撤销、设备绑定没有冲突、旧身份是否通过 `seat_id_aliases` 或 web seat alias 解析到预期 canonical seat、canonical seat 未被禁用。若 alias 正在收敛，先停止改名/合并动作，确认旧身份没有 `dispatched`、`claimed`、`submitted`、`reviewing` 或 `needs_decision` 任务。

验收：服务端返回的 canonical ID、scope、role 与预期一致；旧别名只作为兼容入口，不在 UI 中再生成第二个独立在线席位。

### 3. 核对实例与心跳

读取服务端实例列表和 active-instance 记录，比较最近心跳年龄、实例平台、`healthy`、`accepting`、`answering`。按服务端规则解释：新鲜心跳是 `online`/`working`，短时断联是 `unknown`，没有新鲜实例且没有近期 presence 才是 `offline`。不要仅凭客户端缓存显示判断。

验收：同一 canonical seat 只有预期的 active instance；旧设备实例不再抢占 active 标记；心跳年龄、服务端状态和 UI 诊断卡一致。

### 4. 核对 Web Chat 站点页面状态

在用户本人已完成登录的授权页面中，只做无副作用观察：页面 origin 是否为允许的 ChatGPT origin；是否明确出现登录页、挑战/风控页、额度/频率限制或已认证聊天壳；页面是否有唯一且可访问的 composer 候选。不要从首页、标题或历史选择器推断登录成功。遇到挑战、风险验证、空白页或多个 composer，停止自动操作并转人工。

验收：页面状态得到结构化证据，例如 `LOGIN_REQUIRED`、`LOGIN_CHALLENGE`、`ACCESS_RESTRICTED`、`RATE_LIMITED`、`AUTHENTICATED_CHAT_UNVERIFIED`；没有把 `AUTHENTICATED_CHAT_UNVERIFIED` 误标为 ready。

### 5. 核对三道发送门

即使页面看起来已登录，也要分别核对：`ready` 门、唯一 composer 门、单次提交回执门。当前规格中 ChatGPT 登录后 composer、发送按钮、停止生成、会话 ID 和完成标记仍需授权实测；未验证时保持 `observe_only` / `ready=false`。不要为了验证状态发送测试消息，不要双击、回车和按钮并行提交。

验收：三门都具有本轮脱敏证据；回执不明确时记为 `SUBMISSION_UNKNOWN` 并冻结线程，不重发。

### 6. 排除展示层缓存与别名残留

比较服务端实时查询、App 本地缓存和重启后的只读结果。重点看：canonical seat 显示名是否稳定、旧 alias 是否仍被单独计数、实例注销是否已落库、`last_seen` 是否被另一个 token 刷新。仅清理缓存不能修复服务端真实状态；服务端真实状态不一致时先保留证据，再人工决定是否清理。

验收：冷启动后 UI 与服务端同一时间点的结构化状态一致；旧 alias 不会额外贡献一个在线席位；没有通过“显示在线”绕过站点 `ready` 门。

## 结果码与处置

| 观察结果 | 处理 |
|---|---|
| 服务端 token 无效、过期或设备不匹配 | 停止自动动作，走正常重新授权/轮换流程 |
| 旧身份有进行中任务 | 先完成、释放或由协调方按版本围栏重派，禁止别名收敛 |
| 新鲜实例为 0，但近期 presence 存在 | 标记为在线但未托管，继续核对实例注册，不直接判定 ChatGPT 已登录 |
| ChatGPT 登录/挑战/风险页 | `LOGIN_REQUIRED` 或 `LOGIN_CHALLENGE`，由用户人工处理 |
| 明示额度或速率限制 | `RATE_LIMITED`，按站点提示等待；不自动绕过或重试 |
| 页面可见但 composer/回执未验证 | `AUTHENTICATED_CHAT_UNVERIFIED`，保持 `ready=false` |
| 多个输入区、提交回执不明、页面结构漂移 | `SELECTOR_NOT_FOUND` 或 `SUBMISSION_UNKNOWN`，人工接管 |

## 最小验收记录

完成一次排查至少应留下：UTC 时间、服务端版本、canonical seat ID、旧 alias（如有）、实例数量与最近心跳年龄、站点 origin、结构化页面状态、ready 门结果、是否发生任何副作用（应为否）以及下一步责任人。不得附带令牌、Cookie、验证码、账号标识或聊天内容。

## 别名收敛与 watchdog 候选边界（PR #152 返修）

- `server/stale_alias_cleanup.py` 的 mapping 显式拒绝 owner/app、机主席（muse）、local-app 测试席、grok-chat 已删席，以及带 owner/coordinator scope、已删除或 disabled canonical target 的映射；`local-app` 是 app 机主席的 alias，拒绝映射它是为了不误伤 app 本席。
- 在途任务保护覆盖 `assigned_reviewer_id`：只被在途审查单以 assigned_reviewer 引用的旧席位同样阻断收敛。
- apply 前 journal 保存 `web_seat_aliases` / `seat_id_aliases` 原有行，rollback 完整恢复原映射；无原行时才删除本轮写入行。
- watchdog 候选安全边界：本工具提供候选解析层硬过滤 `filter_watchdog_candidates`（排除 owner/app、机主席、测试席、已删/禁用席，work 单排除 review-only 席；无合格候选时调用方须保持 queued 并升级，不得改派被排除席位）。**生产 watchdog 路径尚未接入该过滤**，不得宣称已实现；后续单建议：在 watchdog 改派候选解析处调用该过滤并补生产路径测试（watchdog 候选排除正式单承接），接入前改派仍可能落到被排除席位，须人工核对。

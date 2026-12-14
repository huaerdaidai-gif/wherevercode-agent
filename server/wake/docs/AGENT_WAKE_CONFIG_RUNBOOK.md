# 唤醒配置 runbook（05c8bfa0）

本文件只说明怎么配。它不创建 Trigger，不填写真实 URL 或密钥，不发请求，不测付费额度。

## 先记住的自述

以下来自 Manus 自述，真实环境还没验，代码不依赖它们：

- Catch Hook 接受 POST，用 `Authorization: Bearer` 做请求头鉴权。
- 对方可以做事件过滤，也可以把最多 20 个请求合成一次。
- 对方一创建就启用，没有草稿。
- 免费额度和每次消耗都未知。

因此：我们仍一条一条发，不把 20 个事件并成一个 body；不把对方的过滤当成我们的门；不在这里创建 Trigger。

## 和入站频道 webhook 分开

WhereverCode 的 `channel_webhooks` 是别人往频道里发帖。验的是入站 HMAC，写的是消息。出站唤醒用另一份受控配置：另一条 URL、另一份密钥。两套不能抄来抄去，也不能写在同一条审计里。出站不读入站 webhook 的代码路径。

## 出站鉴权：hmac 或 bearer

同一条请求只选一种。适配器入口是 `wake_adapters/outbound_auth.py` 的 `apply_auth_mode`。

| auth_mode | 请求上有 | 请求上没有 |
|---|---|---|
| hmac | `X-Webhook-Timestamp`、`X-Webhook-Signature` | `Authorization` |
| bearer | `Authorization: Bearer <token>` | 签名头、时间戳头 |

Manus 条目固定 bearer。token 用 `set_manus_authorization_bearer(token)` 写进唤醒库。token 本身不要带 `Bearer`。返回值、body、审计里都没有这个值。审计只留事件 id 和 `http=` 状态码。

引擎源码不写 bearer 这个词，库存成通用 header 配置（`opaque_header`）。两种模式塞进同一次请求时，传输层回 `auth_mode_mismatch`，不发出去。Settings 里如果不是这个头，仍可用 `set_manus_trigger_header` 原样保存那一个 header，同样不附 HMAC。不要把入站频道 webhook 的签名密钥拿来当 bearer token，也不要拿来当引擎 HMAC 密钥。

## 默认状态

示例 `docs/agents/manus.example.json`：

- `trigger_authorized` 是 false。
- URL 是 `example.invalid`，占位主机不能打开。
- `daily_budget` 是 0，表示还没设我们自己的每日上限。
- 文件里没有密钥。`secret`、`token`、`password` 出现在这份 JSON 里会被注册拒绝。

这样注册之后，`pump` 的 POST 次数是 0。

## WhereverCode 任务分配事件桥接（代码已接线，默认不启用）

`platform.Store.create_task` 对发给 `manus` 且路由为 `claim` 的新工作任务，在 WhereverCode 数据库事务中写入 `manus_task_wake_outbox`；App/Seat 任务不进入该 outbox。`wake_adapters/manus_bridge.py` 将已提交的 outbox row 幂等转入现有 Manus adapter / WakeEngine。只有引擎已接受或识别重复 event 后才 ack；失败继续留在 pending，供恢复重放。

服务默认不连接 wake DB，也不调用外部 pump。显式提供 `--manus-wake-db <existing-wake-db>` 只装配桥接并 drain 到 WakeEngine 队列；还需另外显式传 `--enable-manus-wake-pump` 才会调用既有 engine pump。该参数不会创建 Trigger，也不会自行配置 Trigger URL 或授权；仅在已核验的 receiver、鉴权、额度门控与授权全部准备好时才可启用。本任务未启用 runtime 参数、未运行服务、未发真实请求。

## 机主批准之前停在这里

1. 目标 id 必须写明。当前样本只允许 `manus`。别的 id 不入库。
2. 只接两件事：结构化 `mentions` 里精确有这个 id，以及派给这个 id 的 `task.assigned`（`kind=work`，且不是 App 席位路线）。
3. 单席 `max_concurrency` 保持 1。
4. 限频旋钮是 `set_delivery_caps` 的 `rate_limit` 和 `window_seconds`（样本默认 5 次 / 60 秒，即每席每分钟）。每日预算旋钮是 `daily_budget` 和 `budget_window_seconds`。计数落在唤醒库的投递行上，重启还在。超限不占新槽、不 POST，审计写 `window held; not sent` 或 `daily budget held; not sent`。这和 credits 阻断并行：credits 只看完成回执自己报的数；额度未知时 credits 是 `unknown`，不挡发送。所以未知额度时不能靠 credits。
5. 额度未知时，不要把 `daily_budget` 留在 0 就去打开真实地址。0 表示这个计数关掉。先设一个机主同意的正数。这两个数不是对方公布的余额。
6. 密钥放在频道和仓库以外。Manus 用上面的 bearer。返回值和审计里都没有 token。
7. `manus_live_arm_blockers` 在头没配、每日预算没设、还没授权、自述未验证时会列出原因。它不发请求。

对方创建即启用，所以第 6 步之前不要在 Manus 里点创建。点了就没有草稿可撤回。

## 批准之后才做的两步

等机主明确说可以，并且安全路径里已经有 URL 和 token：

1. `authorize_trigger(agent_id, url)` 只保存地址并打开开关。它自己不 POST。
2. 第一次真实投递和第一次额度测试仍要另一次批准。本分支不代做。

HTTP 超时、断连、非 2xx 记成 `unknown`，不自动再发。2xx 只表示对方收下，不释放席位，也不当成执行完成。不要假设对方会按我们的 HMAC 回执来核销。进程在发出途中崩溃时，重启把 `leased` 收成 `unknown`，同样不重发。

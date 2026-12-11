# 平台集成契约（WO-AGENT-WAKE 补充）

初审提交 `26c7ae739cdcda3bf5fb0bc948016c4d3333784b` 封存，不改写。
本文件描述尚未接入进程的接线合同。不要把唤醒库并进 `platform.py`
的事务，也不要和 `feat/coordinator-p0` 抢写核心。

## 1. 事件来源

只有下表里 `wakes=yes` 的提交点可以调用唤醒库。每个来源只用自己的幂等键。

| 来源 | 提交点之后调用 | 幂等键 | 唤醒 |
|---|---|---|---|
| 平台新插入的正式派单 `Store.create_task` | `ingest_task(kind="dispatch")` | `task:{task_id}:{agent}:dispatch`；有 effect 时另登记 `awm:{effect}:{agent}` alias | 是，且仅当本次插入了新行 |
| 平台新插入的审查任务 | `ingest_task(kind="review")` | `task:{task_id}:{agent}:review`；有 effect 时另登记 AWM alias | 是，同样只在新插入时 |
| 新轮次真正开启 | `ingest_task(kind="rework", round_no=N)` 或带新的 effect_key | `task:{id}:{agent}:rework:{N}`；有 effect 时另登记 AWM alias | 是 |
| 频道消息 `Store.post_message` 提交之后 | `ingest_channel_message` | `mention:{message_id}:{agent}` | 仅定向 `@agent_id` |
| AWM `push_sender` | `as_awm_push_sender` → `ingest_awm_envelope` | 有 task_id 时使用与平台相同的任务键，并登记 `awm:{effect_key}:{agent}` alias；无 task_id 时用 AWM 键 | 是，同一任务或 effect 只建一个唤醒 |
| `Store.request_rework` | 不调用 | — | 否。它只写 `rework_pending` 和审计事件，不推进轮次 |
| `SeatRegistry.enqueue_task` / `app_seat_dispatches` | 不调用 | 席位表 `task_id` 唯一 | 否。这是 App 席位 outbox |
| `sweep_pending_dispatches` | 不调用 | — | 否。启动补派只补席位 outbox |
| `post_webhook_message`、`MCPService.handle` | 不调用 | — | 否 |

`create_task` 的平台幂等回放（同一 `idempotency_key` 返回旧任务）不是新插入，禁止再次 `ingest_task`。崩溃若发生在平台提交成功、唤醒入库之前，恢复程序只对「平台有任务、唤醒库没有对应幂等键」的行补一次 `ingest_task`。补登记本身仍是幂等的。

## 2. 与 coordinator 席位 outbox 的分工

`feat/coordinator-p0` 的持久 outbox 是 `app_seat_dispatches`：`INSERT OR IGNORE` 按 `task_id`，启动时 `sweep_pending_dispatches` 把已建未下发的席位任务再交给在线 App。那条链路的投递目标是席位连接，不是 Webhook Agent。

一个任务只进一个投递面：

- 受派者是 App 席位：只写 `app_seat_dispatches`。不要调用唤醒库。
- 受派者是已注册的 Webhook Agent：平台任务提交成功后只调用 `ingest_task`。不要再 `enqueue_task`。
- 该派单同时带有 AWM `effect_key`：平台与带 `task_id` 的 AWM push 共用任务级规范键；唤醒库另存 `awm:{effect_key}:{agent_id}` alias，因此旧式无 `task_id` 的同 effect 重放也只命中同一事件、只发一次 HTTP。
- 新返工轮次必须使用新的 `round_no` 或 AWM `resend` 出来的新 effect。把旧 effect_key 再传一次会被当成重复，这是故意的。
- `request_rework` 成功不等于返工已经开始，禁止因此唤醒。

唤醒库自己的队列表不取代 `app_seat_dispatches`，也不取代 AWM `relay.outbox`。AWM outbox 仍然表示「信号已交给唤醒引擎」；Agent 是否执行完只看唤醒库的回执。

## 3. 事务提交点

两套库不能做同一个事务。顺序固定为：平台先提交，唤醒库后提交。

1. 平台事务提交任务（以及席位面自己的 outbox 行，如果走席位）。
2. 提交成功且是新插入时，唤醒库 `_enqueue` 单独提交 `events.state=queued`。此时还没有占槽，也还没有 HTTP。
3. `pump` 在同一次 `BEGIN IMMEDIATE` 里把事件改为 `leased`、写入 `deliveries`、`calls_started+1`，提交并 fsync 之后才 POST。
4. POST 返回后的另一次事务把状态写成 `transport_accepted`（2xx）或 `unknown`（其它结果）。这一步不放槽。
5. `accept_receipt` 在同一次事务里验完所有权、插入 `receipts`、把状态写成 `completed` 或 `not_started`。提交之后槽才释放。
6. 进程死在第 3 步提交之后、第 4 步提交之前：下次打开把残留的 `leased` 改成 `unknown`，不重发，槽继续占着。
7. 进程死在 HTTP 已到对方、本地还没记下 2xx：同样变成 `unknown`。不得因为「可能已经成功」再 POST 一次。

## 4. 回执认证

- 密钥按 `agent_id` 隔离。验签用的是被点名的那个 Agent 的密钥，通过之后还要核对事件的 `target_agent_id`。
- 签名覆盖 `timestamp + "." + 原始 body`。改 body 或改时间戳，旧签名失效。
- 时间窗 300 秒。过窗的原样重放拒绝，且不改变状态。
- 同一事件、同一 `status` 的再次提交返回 duplicate，不第二次放槽，不增加 `calls_started`。
- 同一事件改成另一个 `status` 拒绝，已落地的回执保持不变。
- 没有该 Agent 的密钥就不能伪造回执。用另一个 Agent 的密钥调用 `accept_receipt`，要么验签失败，要么在所有权检查处失败。
- 撤权不轮换密钥，所以撤权前已经占槽的回执仍能核销。
- 占槽期间禁止更换密钥。否则旧回执无法再验，槽会失去正常核销路径。槽清空之后才可以换密钥。

## 5. 撤权竞态

`revoke` 与 `ingest` / `pump` 都走 `BEGIN IMMEDIATE`，同一进程还有引擎锁。后提交的一方看见先提交的结果。

- 撤权先提交：之后的 `ingest_*` 得到 `revoked`，不入库；`pump` 不再为该 Agent 租约。
- 入库先提交、尚未租约：事件留在 `queued`。撤权后不再投递，也不占槽。它不是 `unknown`，`abandon` 不动它。这是留档，不是待执行。
- 已经 `leased` / `transport_accepted` / `unknown`：槽继续占到签名回执、`abandon`，或无签名回执的槽位租约到期。撤权不把这些状态假写成完成。
- 回执与撤权并发：回执事务只接受仍处于上述三种占槽状态的事件。撤权不删除这些行。

## 6. unknown 的人工解除

`unknown` 表示结果未知，不是失败重试队列。`timeout_seconds` 到点时，`sweep` 把未完成投递推进 `unknown`，不 POST，也不放槽。崩溃恢复同样不重发。无签名回执超过槽位租约时的放槽见 6.1，那不是人工解除。

唯一的人工解除是 `abandon(event_id, actor, reason)`：

- 只接受 `unknown` 或 `transport_accepted`。
- 状态变为 `abandoned`，槽释放。
- 不写入完成回执，不减少 `calls_started`，不把积分从 `unknown` 改成数字。
- 不把原事件重新排回 `queued`。同一幂等键再 ingest 仍然是 duplicate。
- 要再做这件工作，必须使用新的任务 id、新的返工轮次，或新的 effect_key。

`queued` 且已撤权的事件不能靠 `abandon` 清除，它们本来就不占槽。

## 6.1 无回执的槽位租约

`slot_lease_seconds` 按席位配置，缺省 1800 秒（30 分钟）。时钟从投递时刻起算：有 `transport_at` 用它，否则用 `leased_at`。

`sweep`，以及下一次 `pump` 在租新槽之前，发现占槽投递超过该时限仍没有签名回执，就把状态写成 `lease_expired`，放槽，并写审计 `slot_lease_release`。不 POST，不把原事件排回 `queued`，不写完成回执，不减少 `calls_started`。同一幂等键再 ingest 仍然是 duplicate。放槽之后，同一 Agent 可以投递另一件新工作。

时限内的签名回执仍按第 4 节核销。已经 `completed` 或 `not_started` 的事件，之后的 `sweep` 不会改判，也不会写 `slot_lease_release`。已经 `lease_expired` 的事件再送签名回执会被拒绝，不改回完成，也不再占槽。

`timeout_seconds` 不变：它只把仍处于 `leased` / `transport_accepted` 的投递标成 `unknown` 并继续占槽。它短于槽位租约时，先 `unknown` 占槽，租约到点再释放。两条都不会重发。

## 7. 并发预算

同一次租约事务里检查 `max_concurrency`、`max_calls` 和（仅当积分合计完整时）`credit_limit`，并递增 `calls_started`。同一事件不能被两个 `pump` 各发一次。HTTP 在锁外进行，所以慢请求不会挡住别的 Agent；回来写状态时若发现已经不是 `leased`（例如超时先写成了 `unknown`，或槽位租约已写成 `lease_expired`），保留该状态，不改判为完成。

积分规则不变：没有计量或有回执缺数字时，对外只有 `credits="unknown"`。

## 8. 明确不做

不合并 main，不部署，不连真实 Manus，不读生产库。本契约本身不修改平台进程。

## 9. Trigger 未授权

回执认证、撤权和次数预算仍按第 4、5、7 节。coordinator 席位 outbox 仍按
第 2 节：`app_seat_dispatches` 不调用唤醒库，唤醒库也不写回这张表。

文档注册 `register_webhook_agent` 在文件没写 `trigger_authorized` 时按
`false`。示例席位显式为 `false`。

- 未授权：事件可以 `queued`，`pump` 不占槽、不 POST，`calls_started` 不增加。
- `example.invalid` 以及任何以 `.invalid` 结尾的主机不能 `authorize_trigger`，也不能在 `trigger_authorized=true` 时注册。
- `authorize_trigger` 只保存目标，自己不 POST。撤权后的席位不能再授权。
- 直接调用 `register_agent` 仍默认已授权，只给已经决定要打开的席位用。
- 构造函数拒绝文件名是 `v5.db` 的库，避免把唤醒队写进平台库。

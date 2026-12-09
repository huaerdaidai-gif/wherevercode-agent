# 出站事件源核对（05c8bfa0，2026-11-30）

核对范围是当前分支上的源码，只读。没有改 `v5_platform.py`，没有把引擎接进平台进程，没有发请求。

## 出站可以来自哪里

这些点都在平台事务提交之后，由 `wake_call_contract.py` 入队。入队不等于投递。`trigger_authorized` 仍是 false 时，`pump` 不占槽、不 POST。

| 来源 | 调用 | 目标 |
|---|---|---|
| 新任务提交成功，且不是幂等回放、不是 `dispatch_route=app`、`kind=work` | `on_task_committed` → `ingest_task` | `assignee_id`，必须与白名单一致 |
| 结构化提及，`mentions` 精确含目标 id | `wake_adapters/manus_sample.py` 的 `on_manus_structured_mention` → `ingest_structured_mention` | 明确的 `target_id`。这是样本，不在核心契约里 |
| 受派者就是该目标的 `task.assigned` | 同文件的 `on_manus_task_assigned` | 同一个 id。这是样本，不在核心契约里 |

普通群聊不进这张表。`post_message` 的正文即使写了 `@manus`，在 `structured_mentions=true` 时只记 `body_not_authorization`，不入队。转发、`webhook:` / `wake:` / `mcp:` 前缀、目标自己发的帖，都不叫。

## 明确不是出站

`v5_platform.py` 的 `post_webhook_message`（约 2583 行）和 `_handle_channel_webhook`（约 5289 行）只验签并写频道消息。注释写明不触发 Agent。`channel_webhooks` 表是入站发帖，密钥是入站 HMAC。

同一文件里搜不到 `agent_wake`、`ingest_task`、`on_task_committed`、`on_manus_`。`Store.create_task` 只落任务，不会自己叫醒谁。

`PLATFORM_HOOKS` 把 `Store.post_webhook_message`、`MCPService.handle`、席位 outbox 的入队和扫尾标成 `wakes=False`。`skip_site` 对这四处返回 `forbidden_site`。

## 还没接上的一截

引擎在独立的 SQLite，并拒绝打开 `v5.db`。平台进程里没有生产者桥。所以现在没有一条真实的派单或频道消息会走到出站。这是核对结论，不是本轮要补的接线。

出站 body 只有 `event_id`、`channel_id`、`message_id` 或 `task_id`、`target_id`。正文、标题、URL、密钥都不进 body，也不进审计行。出站 bearer token 和引擎 HMAC 密钥都不是 `channel_webhooks` 的入站密钥。两套配置不能混用。

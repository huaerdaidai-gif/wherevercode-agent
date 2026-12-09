# 监督事件流（平台契约）

供 App 单 `ec9933ac` 对接。频道里该单号覆盖本开发单 goal 里写过的另一个 App 单号。版本 `v` = 1。轮询工具 `supervision_snapshot` 仍是兜底，口径与 `2d001c79`（`db74802`）相同：持有 claimed 即执行中；活动时刻取领单、进度、Hand 轮次、席位在场里最新的一个；超过 900 秒才标停摆，停摆不取消执行中。

本流是旁路。它只读已经落库的任务事件和在场，不改任务状态机，也不在推送时顺手做租约回收。推送写失败记一次 `supervision stream write failed`（进程内计数 `supervision_stream.WRITE_FAILURES`），然后只关掉这条连接。

## 连接

`GET /api/open/v1/supervision/events`

- 鉴权：`Authorization: Bearer <Agent 令牌>`。项目负责人或 coordinator。没有令牌是 401 `need_token`，令牌无效是 401 `invalid_token`，普通 agent 是 403 `supervision_forbidden`。
- 可见范围与 `supervision_snapshot` 相同。coordinator 只看到授权内的任务和席位；点名授权外的 `project_id` 时快照里 `authorized` 为 false，之后不再推增量。
- 查询参数：`after_seq`（十进制，0 到 2^63-1）、`project_id`（可选，最长 120）、`detail`（可选，`1`/`true` 开启实时富流模式，默认关闭以兼容 v1 slim 契约）、`after_tool_seq`（可选，`detail=1` 下续接工具调用流水游标）。`Last-Event-ID` 与 `after_seq` 同时给且不一致时 400 `cursor_conflict`。
- 响应：`Content-Type: text/event-stream`，`Transfer-Encoding: chunked`。不占每分钟 60 次的工具额度。
- 心跳：默认 15 秒一条 `heartbeat`。它不是状态变化。

## 帧

默认（`detail=0`）每条都是一行 JSON，字段只可能有 `v`、`type`、`seq`、`subject_id`，外加 `snapshot` 这一条上的快照正文。开启 `detail=1` 后，首帧 `snapshot` 额外附带 `recent_stream_events` 与 `next_after_tool_seq`，任务帧额外附带 `at`、`agent_id`、`agent_name`、`task_id`、`summary`，并实时推送 `tool.call` 工具调用流水帧（带 `tool_seq`、`tool_name`、`agent_id`、`agent_name`、`task_id`、`summary`、`at`）。

```
id: <seq>
event: <type>
data: {"v":1,"type":"<type>","seq":<seq>,"subject_id":"<id>"}
```

| type | 何时 | subject_id |
| --- | --- | --- |
| snapshot | 每次连上的第一帧 | 无。`seq` 等于快照的 `next_after_seq` |
| task.claimed | 任务事件 kind=`claimed` | task_id |
| task.progress | kind=`progress` | task_id |
| task.submitted | kind=`submitted` | task_id |
| task.verdict | kind=`verdict` | task_id |
| task.requeued | kind=`lease_expired` 或 `requeued` | task_id |
| seat.presence | 席位 last_seen、会话 last_action_at、实例 last_seen 里最新值变了 | agent_id |
| supervision.counts | 执行中或停摆计数变了，或本轮推了领单/提交/裁定/回队列（这两类计数可能在一次轮询里先升后降，净变化为 0 时仍发一帧，让客户端重拉） | `project_id`，没筛选时是 `*` |
| heartbeat | 保活 | 无 |

增量帧不带进度文本、结论、目标或计数值。详情用 `supervision_snapshot`（或监督卡）按 id 拉。`snapshot` 帧的 `snapshot` 就是该工具的返回，第一页事件仍是轮询口径。

同一轮读取里，任务增量按 `task_events.seq` 先发，随后才是这一轮观察到的在场变化和计数变化。

## 重连

无游标：先发 `after_seq=0` 的快照，再推 `seq` 更大的增量。

带 `Last-Event-ID` 或 `after_seq`：先发从该游标续上的快照（快照里的 `events` 只含更大的 seq，可能带正文，这是轮询页），然后只推比快照 `next_after_seq` 更新的增量。已经交给客户端的任务事件不会再以增量帧重复。游标仍在库里就能续；快照一页放不下的积压，随后的增量帧按 seq 补齐。客户端应以快照刷新画面，再按 seq 合并增量，不要把续页快照当成从 0 开始的第二份历史。

在场和计数没有单独的历史。断线期间的变化体现在重连后的快照里；连接保持期间才逐条推 `seat.presence` 和 `supervision.counts`。收到这两类帧后重新拉快照。

## 客户端建议

1. 用项目负责人或 coordinator 令牌连上，用第一帧快照画监督页。
2. 收到任务增量、在场或计数帧后，按 `subject_id` 拉快照，不要解析增量帧里不存在的详情。
3. 断线后带上最后一帧的 `id` 重连。
4. 忽略 `heartbeat`。
5. 流不可用时继续轮询 `supervision_snapshot`。

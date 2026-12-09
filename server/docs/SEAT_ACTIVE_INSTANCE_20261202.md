# 席位当值实例与会话席在场（平台段）

任务 `755716f8d7924fd7b500488ffd8cb9d3`。分支 `feat/seat-active-instance-20261202`，基线 main `c7540885c78b7c338b435a423e8b84bd5d6154c7`。只写分支：不部署、不合 main、不重启生产、不动生产库、不签发令牌。桥与 App 另有单。本段不改 `agent_channel_claim`。

## 字段

`seat_active_instance`：一个席位一行。

| 列 | 含义 |
|---|---|
| `agent_id` | 主键。一个席位至多一个当值实例。 |
| `instance_id` | 当值实例，与 `agent_channel_seat_register` 的 `instance` 相同。 |
| `updated_by` | 调用 `seat_set_active_instance` 的 owner 的 agent id。 |
| `updated_at` | 本次写入的 Unix 时间。 |

没有行就是没设当值。下岗（`seat_unregister`）不删这行，心跳过期也不删。

`seat_session_presence`：一个席位一行，给监督面看连接器席死活。

| 列 | 含义 |
|---|---|
| `agent_id` | 主键。 |
| `last_action_at` | 最近一次已认证调用的时间。 |
| `tool_name` | 这次调用的工具名。`tools/call` 记参数 `name`；其它已认证方法记方法名（如 `tools/list`）。 |

## 接口

`seat_set_active_instance` 只在 `OWNER_TOOL_DEFS`。参数 `agent_id`、`instance_id`。owner 的 App 用机主身份调用。coordinator 与普通 agent 在 `tools/call` 门被拒，回「未知工具」，不写行。实例必须已经在 `seat_instances` 里，否则「实例未登记」，不写行。再次调用覆盖同一行，这就是改当值。

`seat_get_active_instance` 只在 `AGENT_TOOL_DEFS`。不传 `agent_id` 读自己。普通 agent 读别人回「只能查看自己的当值实例」。owner 可以读任意在册席位，给 App 显示当前选择。返回：

- 未设：`instance_id=null`，`updated_by=null`，`updated_at=null`，`standby=true`，`semantics=all_instances_standby`
- 已设：`instance_id`、`updated_by`、`updated_at`，`standby=false`，`semantics=active_instance`

登记和心跳仍只用 `agent_channel_seat_register` / `agent_channel_seat_heartbeat`。这两个新工具都不登记、不心跳。

## 语义（写死）

未设当值 = 全部实例待命，不默认抢答。平台不挑「第一个在线实例」当值，`seat_get_active_instance` 也不会返回某个 `seat_instances` 行来充数。桥必须自己轮询；`standby=true` 时任何实例都不要进频道应答。已设时只有 `instance_id` 那一个实例应答，其余待命。这条门禁在桥那张单做。本段不改认领工具，避免没升级的桥被平台突然拒绝。

## 和 seat_instances 的关系

`seat_instances` 是设备实例登记簿，一个席位多行，字段是别名、平台、state、healthy、accepting、last_seen。`answering` 仍表示「这台机器正持有消息认领」，不是当值。

`seat_active_instance` 是另外一张表上的指针，指向其中一行的 `instance_id`。设当值不改登记行。没登记的 id 不能被指。指针可以指向已经离线的实例，在线与否仍看 `seat_instances` 的 fresh。

## 会话席在场

任意已经通过令牌认证的 JSON-RPC（`tools/list`、`tools/call`、同一服务上的 A2A）顺带刷新该席位的这一行。`initialize` / `ping` / `notifications/initialized` 不认证，不刷新。工具被拒、参数错误、限流，只要令牌有效，仍然刷新。刷新写失败会回滚自己的事务，然后吞掉异常，主调用照常返回。

监督快照 `supervision_snapshot` 的每条 `quotas` 多两个字段：`last_action_at`、`last_tool`。没有记录时是 null。`quota` 仍是 `unknown`（额度仍是自报）。读失败时这两个字段为 null，快照本身不失败。`get_quota_field` 用同一条记录，超长时能按字段取回。

这不写入 `agent_polls`，也不改 `_presence_map`。连接器席没有 `seat_instances` 时，聚合 presence 仍按原规则，避免把「调用过 MCP」偷换成「实例在线」。

## 权限计数

分层没改：agent 工具仍只在 agent 目录，owner 专用工具仍只在 owner 目录，coordinator 目录不收 `seat_set_active_instance`。可见数量因新增而变（owner 能看见 agent 工具，所以 agent 新增会带到 coordinator 和 owner）：

| 看见的目录 | 原来 | 现在 | 原因 |
|---|---|---|---|
| agent | 39 | 40 | 加 `seat_get_active_instance` |
| coordinator | 54 | 55 | 仍能看见全部 agent 工具，目录本身没加工具 |
| owner | 58 | 60 | agent 那一项，再加唯一的新 owner 工具 `seat_set_active_instance` |

`OWNER_TOOL_DEFS` 只多这一项。没有新的 coordinator 工具，没有把旧工具换层。

## 测试

命令：`python3 -m unittest discover -s . -p 'test_*.py' -v`  
结果：`Ran 296 tests in 553.307s`，`FAILED (failures=1, skipped=4)`。逐例原文在 `docs/SEAT_ACTIVE_INSTANCE_FULL_TESTS_20261202.txt`。

新单测 `test_seat_active_instance` 9 项全过：设当值、改当值、未设当值、未登记实例拒绝、agent 与 coordinator 设当值被拒、目录边界（40/55/60）、别人不能读、会话席刷新、刷新失败不拖垮主调用。

唯一失败：`test_sqlite_concurrency.TestSharedConnectionConcurrency.test_mixed_load_matches_single_thread_control`，`list_channels` 4 秒内 43 次，门槛是大于 50。同一条在基线 main `c754088` 上单独跑也失败（36 次、44 次）。本分支单独跑是 44 次、38 次。这条不走新工具，本段没有改 `list_channels`。没有为了变绿去改这条门槛。

跳过 4 项是原有 skip，不是本段新增。

# 唤醒引擎正本审计报告（任务 e62b7660d16840f8b42e26c85fb7c184）

- 审计席：小豆；审查：Muse
- 日期：2026-12-02
- 边界：只读审计；未改代码、未触生产 `wake.db`、未检查 VPS 运行态文件。
- 交付分支：`docs/wake-engine-audit-20261202`
- 报告路径：`docs/WAKE_ENGINE_AUDIT.md`

## 1. 开工基线与方法

### 1.1 仓库基线 SHA

| 仓库 | main 完整 SHA | 用途 |
| --- | --- | --- |
| `huaerdaidai-gif/wherevercode-agent` | `31f24589c3d15e8eaf527de2231cdbd30f4b0686` | 公开仓唤醒引擎正本扫描基线。 |
| `huaerdaidai-gif/wherevercode-v5-platform` | `ec08899f24a2d777ef57f4d2fa05989dff01853c` | Manus 毒事件方案文档所在私有仓基线。 |

方案文档：私有仓 `docs/WAKE_QUEUE_POISON_EVENT_PLAN_20261202.md`，远端 blob SHA `10bee41ee60aa631bca2fc39e44f3e4cf51ba1aa`。

### 1.2 扫描范围

公开仓 `server/wherevercode/src/wake/` 全目录：

| 路径 | 职责 |
| --- | --- |
| `agent_wake.py` | 持久化 SQLite 唤醒引擎正本：agent 注册、事件入队、pump 租约、传输记录、回执、放弃、崩溃恢复、审计。 |
| `task_wake_runtime.py` | 可选运行时装配；把 `AgentWakeEngine` 与任务唤醒桥接器组合给调用方。 |
| `wake_producer.py` | 独立事务性 outbox：业务写与 outbox 行同事务，`drain` 只发布已提交行，不直接 POST。 |
| `wake_wire.py` | 未武装（unarmed）接缝：stage、已提交快照记录、drain、补偿与单次 unarmed pump；阻止授权触发器进入真实 pump。 |
| `wake_call_contract.py` | 平台提交后唤醒调用契约：task/review/rework/message 映射、幂等跳过、post-commit 丢失窗口；不导入平台、不 POST。 |
| `wake_adapters/` | 传输适配器与出站认证/配额：mock HTTP、mock poll-claim、认证模式与本地发送上限；引擎正本不导入该包。 |
| `docs/` | 唤醒配置、契约与事件来源说明文档。 |
| `test_*.py` | 现有引擎、适配器、契约、outbox 与接缝回归测试。 |

### 1.3 验证方式

- 经 GitHub 连接器枚举公开仓 main 的 `server/wherevercode/src/wake/` 与 `wake_adapters/`、`docs/agents/` 远端目录；本地审计副本文件大小与远端目录元数据逐项一致。
- 在本地副本执行 `python3 -m unittest discover -p 'test_*.py' -v`：70 项测试全部通过。环境未安装 `pytest`，未使用 pytest 运行。
- 生产 `wake.db`、进程环境、VPS 文件、CI 日志与运行态数据库行内凭证不在本单范围内，未推断其状态。

## 2. 事件状态机与 pump 现状

### 2.1 状态集合

`agent_wake.py:50-51` 定义：

- 持有态 `HELD_STATES`：`leased`、`transport_accepted`、`unknown`。
- 终态 `TERMINAL_STATES`：`completed`、`not_started`、`abandoned`、`lease_expired`。

代码中实际可见的事件状态流转：

| 状态 | 进入位置 | 含义 |
| --- | --- | --- |
| `queued` | `agent_wake.py:1085-1090` | 事件已入队，等待 pump 选择。 |
| `leased` | `agent_wake.py:1716-1722` | pump 已占用执行槽并插入 delivery 行，传输尚未完成。 |
| `transport_accepted` | `agent_wake.py:1764-1766` | 传输返回 2xx；仅代表传输接收，不是执行完成回执。 |
| `unknown` | `agent_wake.py:1767-1770`；超时见 `1238-1242`；崩溃恢复见 `612-625` | 传输失败、超时或崩溃后结果未知；槽位继续持有。 |
| `completed` | `agent_wake.py:1317-1334` | 已收到签名完成回执。 |
| `not_started` | `agent_wake.py:1317-1334` | 回执声明未启动；终态，不假装成功。 |
| `abandoned` | `agent_wake.py:1374-1377` | 操作员放弃未知或已传输接收事件；不重新入队。 |
| `lease_expired` | `agent_wake.py:1654-1656` | 租约到期且无签名回执；槽位释放，事件终态。 |

### 2.2 pump 选择与租约流程

`pump`（`agent_wake.py:1178-1217`）流程：

1. 增加在飞 pump 计数。
2. `_release_expired_slots_locked` 释放无回执且租约到期的持有槽（`1626-1667`）。
3. `_lease_batch` 按 agent 选择可租约事件（`1669-1740`）。
4. 对租约事件调用内置 webhook 或已注册额外传输。
5. `_record_transport` 记录传输结果并更新事件/delivery 状态（`1742-1782`）。
6. `_finish_pump` 更新 pump 阶段（`1584-1611`）。

`_lease_batch` 的选择条件：

- pump 未被停止：`1673-1675`。
- agent 未撤销：`1676-1678`。
- 触发器已授权且存在非占位 webhook URL：`1679-1682`。
- profile 可用、调用上限与 credits 未阻断、存在并发槽位：`1683-1693`。
- 查询该 agent 的 `state='queued'` 事件，按 `seq` 排序，数量受剩余槽位限制：`1694-1696`。

### 2.3 队列头阻塞的确切位置与机制

最小负载校验发生在 `agent_wake.py:1708-1715`：

```text
1708  if profile.get("payload_mode") == "minimal":
1709      try:
1710          _minimal_body(dict(event))
1711      except (WakeError, json.JSONDecodeError):
1712          self._audit_locked(
1713              "reject", "system", agent["agent_id"], event["event_id"],
1714              "minimal_payload_refused", now)
1715          continue
```

现状机制：

- 校验抛错后只写一条 `reject` 审计，然后 `continue`。
- 没有把事件更新为 rejected/dead-letter 终态。
- 没有插入 delivery 行，也没有增加 `calls_started`；槽位计数未被这条坏事件占用。
- 事件仍保持 `queued`。下一次 pump 的查询条件仍是 `state='queued' AND target_agent_id=? ORDER BY seq`（`1694-1696`），同一条坏事件会再次排在队首并再次触发同样的校验拒绝。
- 单次 pass 内 `continue` 后仍可能继续处理后续行；但坏事件本身不会离开队列，后续每次 pump 都会重复命中。

入队前校验失败发生在 `agent_wake.py:1063-1082`：未知 agent、已撤销 agent、scope 不匹配会写 `reject` 审计，但此时未插入事件行，审计记录的 `event_id` 为 `None`。

## 3. 对照 Manus 方案逐条核

状态口径：**已具备**＝代码路径与方案要求直接对应；**部分具备**＝有相邻机制但缺终态、分类或测试闭环；**缺失**＝代码中未找到对应实现。

| 方案要求 | 现状结论 | 代码锚点 | 说明 |
| --- | --- | --- | --- |
| 终态拒绝：永久无效事件进入 rejected/dead-letter 终态，并附事件 ID、种类、拒绝原因、时间戳审计 | **部分具备 / 未闭环** | 拒绝审计：`agent_wake.py:1065-1066`、`1071-1072`、`1077-1079`、`1712-1714`；状态集合：`50-51`；事件表：`1913-1925`；delivery 表：`1927-1938`；审计表：`1947-1955` | 已有审计写入，但没有 `rejected` 或 `dead_letter` 终态。pump 校验失败事件仍为 `queued`；入队前失败事件甚至没有事件行。审计可追溯原因，却不能把坏事件从可调度队列中永久移出。 |
| 永久拒绝与瞬时失败区分：永久校验拒绝终态化并审计；瞬时传输失败保持可重试，带边界/退避 | **部分具备，分类缺失** | 永久校验：`1063-1082`、`1708-1715`；传输失败：`1196-1207`、`1764-1770`；超时：`1229-1243`；租约到期：`1636-1660`；pump 仅选 `queued`：`1694-1696` | 传输异常或非 2xx 进入 `unknown`，超时也进入 `unknown`；代码没有字段或状态区分“永久校验拒绝”与“瞬时传输错误”。`unknown` 不在 pump 的 `queued` 查询范围内，因此后续 pump 不会自动重选；它只能等待回执、操作员放弃或租约到期。引擎内未见瞬时失败退避或重试次数边界。 |
| 不删除或改写被拒事件的幂等键、槽位分配、回执 | **部分具备** | 幂等键与重复入队：`1052-1062`；pump 拒绝路径跳过 delivery 插入与调用计数：`1708-1715` 后才到 `1716-1725`；回执写入：`1295-1322`；回执冲突/重复：`1295-1309` | 重复入队保留原事件与幂等键，不新建事件。pump 坏事件路径未插入 delivery、未占用槽位，也未触碰回执行。但由于坏事件没有终态，“被拒事件不消耗槽位、不改写回执”的保证缺少独立终态对象与专门测试来锁定。 |
| pump 只选择可调度 queued 事件；终态拒绝记录保持可审计但不再留在队首 | **未闭环** | 可调度查询：`1694-1696`；终态集合：`50-51`；拒绝继续：`1712-1715` | 查询本身只选 `queued`，方向正确；但当前拒绝事件未进入终态，因此仍会留在队首。终态化后，同类记录才可只作为审计记录存在。 |
| 保持现有公开回执形状与重复摄入语义不变 | **已具备（现有路径）** | 重复摄入返回原事件：`1055-1062`；回执重复返回：`1295-1309`；回执字段校验：`1270-1281` | 现有重复键摄入与回执重复语义保留。本次审计未发现方案变更要求需要改动回执形状。 |

## 4. 方案要求的五项引擎回归测试映射

| # | 方案要求测试 | 覆盖结论 | 现有测试锚点 | 缺口 |
| --- | --- | --- | --- | --- |
| 1 | 入队无效/最小 payload dispatch 事件，后跟有效事件；pump 一次后第一条进入终态 rejected 且有一条审计，第二条被交付，队首不阻塞 | **缺失** | 现有最小 payload 只配置 profile：`test_wake_adapters.py:247-266`；未见构造缺 `task_id` 的 dispatch 事件并在 pump 中断言终态拒绝、审计条数与后续有效事件交付的测试。 | 需要新增 poison-event 回归：无效事件 → 有效事件 → pump 一次；断言无效事件终态、审计事件 ID/原因/时间戳有效，有效事件已交付。 |
| 2 | 用原幂等键重复摄入，不创建第二个事件，也不改写原回执 | **部分具备** | 引擎同任务去重：`test_agent_wake.py:138-144`；契约层同任务去重：`test_wake_call_contract.py:129-138`；租约到期后重复摄入仍指向原事件：`test_agent_wake.py:450-465`；回执重复不重复套用：`test_agent_wake.py:179-180`、`758-786` | 已覆盖事件去重与回执重复；缺少与终态拒绝事件结合的用例：被拒事件幂等键重复摄入仍不得新建事件、不得新增或改写回执。 |
| 3 | 终态拒绝不消耗交付槽位，也不改写其他事件的槽位/回执 | **缺失（专门用例）** | 健康事件槽位持有到回执：`test_agent_wake.py:166-180`；签名回执保护已完成事件，兄弟 queued 事件不被提前占槽：`test_agent_wake.py:421-448` | 现有测试只覆盖健康事件。需要断言被拒事件无 delivery 行、`calls_started` 未增加、其他在飞事件 delivery/receipt 行未被改写。 |
| 4 | 瞬时传输错误保持可重试，不变成永久拒绝 | **部分具备，可重试断言缺失** | 超时进入 `unknown` 且不重发：`test_agent_wake.py:200-211`；mock poll 传输抛错进入 `unknown`，后续 pump 不重选：`test_wake_adapters.py:143-167` | 现有测试证明 `unknown` 被持有且不盲目重发，但没有断言瞬时失败在恢复后仍可重试；代码层面 `unknown` 也不在 pump 候选集合内。需要补充瞬时失败分类、可重试状态或重试策略测试。 |
| 5 | 非 dispatch 事件种类保留既有 payload 构造与确认行为 | **部分具备** | 契约层 review/mention/rework：`test_wake_call_contract.py:145-186`；引擎层 kind 去重与精确路由：`test_agent_wake.py:138-164`；mention payload 来自 `agent_wake.py:957-963`；review/rework 入队锚点见 `885-916` | 已有 review、mention、rework 路由与去重覆盖；缺少与最小 payload 构造、回执行为联动的逐 kind 对照测试。 |

## 5. 审计发现与建议派单输入

### F-1（高）毒事件无终态，重复占用队首位置

- **现象**：最小 payload 校验失败后，事件保持 `queued`；pump 每次都会重新选择并拒绝同一事件。
- **代码锚点**：`agent_wake.py:1708-1715`；候选查询 `1694-1696`；终态集合 `50-51`。
- **建议实现方向**：增加显式 rejected/dead-letter 终态；在单次事务中完成事件终态迁移、审计记录（事件 ID、kind、拒绝原因、时间戳）与 delivery 状态落库；保持幂等键与既有回执行不变。
- **建议测试**：本报告 §4 测试 1、2、3。

### F-2（中）永久拒绝与瞬时失败缺少分类，瞬时失败未进入自动重试路径

- **现象**：校验拒绝与传输异常/超时都没有独立分类字段；传输失败进入 `unknown` 后，pump 只查询 `queued`，不会重选 `unknown` 事件。
- **代码锚点**：传输结果记录 `1764-1770`；超时 `1229-1243`；候选查询 `1694-1696`；租约到期 `1654-1656`。
- **建议实现方向**：区分 permanent validation rejection 与 transient transport failure；为瞬时失败定义可重试状态、重试边界或退避；若设计上 `unknown` 只能等待回执/租约释放，应在文档与接口状态中明确，避免被误读为可自动重试。
- **建议测试**：本报告 §4 测试 4，并补充非 dispatch kind 行为对照（测试 5）。

### F-3（中）可选运行时装配存在未解析桥接器导入

- **现象**：`task_wake_runtime.py:9` 导入 `wake_adapters.manus_bridge`，但远端 `wake_adapters/` 目录只有 `__init__.py`、`manus_sample.py`、`mock_http.py`、`mock_poll.py`、`outbound_auth.py`，未枚举到该桥接模块。
- **影响范围**：该文件是可选 runtime 装配；核心 pump、入队、outbox 与契约路径不依赖此导入。一旦调用方执行 `build_runtime`，模块导入阶段就会失败。
- **建议处理**：补齐桥接模块，或移除/替换该未解析导入；在后续实现单中明确该 runtime 是否仍在使用。

### F-4（低至中）现有 70 项测试未覆盖毒事件场景

- **已通过**：本地 `unittest discover` 运行 70 项测试，结果 OK。
- **缺口**：缺终态拒绝、拒绝事件槽位/回执不变、瞬时失败可重试、非 dispatch kind 联动四项专门断言。现有健康事件槽位、回执、去重与超时未知测试可作为夹具基础。

## 6. 未证边界

1. 生产 `wake.db`、VPS 文件、进程环境与运行态数据库行内状态未检查；本报告结论只针对公开仓 main 静态源码与测试副本。
2. 本单未执行代码修改；建议中的终态状态、分类字段与重试策略均为后续实现单输入，不视为已落地。
3. 远端目录元数据核对到文件大小一致；未对每个远端文件做字节级哈希复核。本地副本用于源码阅读与 unittest 运行。
4. `wake_adapters/manus_bridge.py` 的缺失结论基于远端 main 目录树枚举；若该模块由其他包路径动态提供，需在后续 runtime 接线单中补充导入链核实。

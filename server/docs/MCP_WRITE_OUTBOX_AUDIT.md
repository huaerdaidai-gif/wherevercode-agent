# MCP 写接口 Outbox 与幂等审计

- 基线：`main 6547939e`（96 工具，含 top-3）
- 日期：2026-12-07
- 任务：P0-2（`6dde0f93`）
- 方法：逐一核对 `v5_platform.py` 的 Store 写方法、MCP `_dispatch` 分支、GitHub 外调 helper、`awm/webhook_wake_outbox.py` 与 wake 泵；逐项判定两条标准。
- 判定标准：
  - **Outbox**：状态变更与待投递事件行在同一 SQLite 事务提交，投递在提交后异步进行（Transactional Outbox）。
  - **幂等**：同一 key 重试返回原结果，不重复创建；内容不同同 key 必须报 409 冲突，不许静默别名。

## 已合规（核实通过）

| 接口 | Outbox | 幂等 | 依据 |
|---|---|---|---|
| `start_task`（coordinator 路径） | ✅ | ✅ | `create_task_coordinated`：授权＋成员检查＋建单＋`app_seat_dispatches` 行在同一个 `_begin_atomic` 事务内提交（F2）；`idempotency_key` 走 `task_idempotency` 表，绑定请求内容哈希，同 key 同内容返原单、同 key 不同内容 409（F3） |
| `start_task`（owner 路径） | ❌ 见 G1 | ✅ | 幂等同上（`task_idempotency`）；但 webhook 唤醒行在提交后才写 |
| `claim_task` / `start_rework` / `rebind_submission` / `report_progress` / `heartbeat` / `release_task` / `submit_result` | ✅（状态＋事件＋`idempotency` 行同一事务） | ✅ | `attempt_id` 走 `idempotency` 表：`_stored_attempt` 先查，`_record_attempt` 随状态变更同事务记录；重放返回原结果 |
| `decide_task` / `coordinator_decide_task` / `coordinator_cancel_task` / `coordinator_reassign_task` / `coordinator_requeue_task` / `request_rework` | ✅（单事务提交） | ✅（状态机天然防重） | 状态门＋`expected_version` 乐观锁；重试撞上已变状态直接 409，不会重复生效；无外部 IO |
| `post_webhook_message`（Webhook 入帖） | ✅（消息＋`webhook_effects` 行同一事务） | ✅ | `effect_key` 唯一键；同 key 返原消息＋`duplicate=true` |
| `agent_channel_claim` / `claim_renew` / `claim_release` | ✅ | ✅ | `claim_version` 围栏；重试撞上已完成／已失效直接 409 |
| `memory_invalidate` | ✅ | ✅（状态门） | 仅 `active` 可作废；重试撞上非 `active` 直接拒绝 |
| `recall/delete/pin/react_message`、频道管理（建／改名／归档／删／成员／webhook） | ✅ | ✅（状态门） | 纯本地状态变更，单事务提交；无外部 IO，无重复创建面 |
| `github_commit_files` / `github_apply_patch` | —（外部调用，无本地事务可言） | ◐ 部分 | `expected_head_sha` 乐观锁：重试撞上已移动的头直接 409，不会重复提交；但不返回原提交结果，且 commit 已建、ref 未更新的崩溃窗口会留孤儿提交 |
| `github_commit_staged` | — | ◐ 部分 | 分片成功后即消费（`_GITHUB_STAGED.pop`）；重试报分片不存在，不会重复提交；但不返回原结果 |
| `github_create_branch` | — | ◐ 部分 | 分支已存在直接失败，不会重复建；但不返回原结果 |
| 唤醒 outbox 行本身 | ✅（行内） | ✅ | `webhook_wake_dispatches.idempotency_key` 唯一（`kind:target:ref_id`）；重复提交返回已有行报告，不重复投递 |

## 缺口（本轮修复）

### G1 — 唤醒 outbox 行不在状态事务内（核心缺口）
- 位置：`Store.create_task`（owner 路径）、`Store.post_message`。
- 现状：状态先 `COMMIT`，再在事务外调 `wake_for_task` / `wake_for_message` 写 outbox 行并同步投递。提交与写行之间崩溃（或 outbox 异常被 `try/except: pass` 吞掉）→ 任务／消息已落库、唤醒永久丢失，无任何对账能发现。
- 另：`retry_failed` 在生产代码里没有任何调用方；`pending` 状态的行（INSERT 已提交、`_deliver` 状态更新前崩溃）没有任何回收路径——`retry_failed` 只捡 `failed`。
- 修复：outbox 行随状态变更在同一事务内写（`record_pending`，不提交、不投递）；提交后由调用方立即投递（行为与现有一致）；常驻泵每轮顺带回收 `failed` 与超期 `pending` 行（`reap_wake_outbox`）。
- **第 2 轮收紧（ChatGPT 复审意见）**：首轮的事务内写仍留了缺口——写行异常被 `try/except` 吞掉后状态照常提交，再退回事务外补写，持久化失败时仍可出现“任务／消息已保存、唤醒未保存”。本轮删掉全部兜底：事务内 `record_pending_*` 不再捕获异常，提交后也不再调旧的 `wake_for_task` / `wake_for_message` 补写；写行失败直接让状态事务回滚（`create_task` 靠已有的 sqlite 重试围栏回滚＋非 sqlite 通用回滚分支；`post_message` 在记录处回滚后重抛）。新测试 `test_outbox_failure_rolls_back_task` / `test_outbox_failure_rolls_back_message` 用强制写行失败证明任务／消息均未落库。
- **第 3 轮收紧（ChatGPT 复审意见）**：`post_message` 嵌套在外层事务里调用时，写行失败只在 `_txn_depth == 0` 时回滚，嵌套时直接重抛，外层捕获后照常提交会留下无唤醒行的半成品消息。本轮 `post_message` 在外层事务里开 `SAVEPOINT pm_post`（仿 `create_task` 的 `ct_claim`），写行失败时回滚到 savepoint 后重抛，成功时释放 savepoint；同时 outbox 的独立写操作（`_deliver` / `_submit` / `_record_skipped` / `_insert_status`）改走 store 的嵌套感知 `_commit()`，不再用裸 `commit()` 提前结束外层事务。新测试 `test_outbox_failure_rolls_back_message_nested`（嵌套＋强制写行失败＋外层照常提交 → 消息未落库）与 `test_nested_post_message_success_still_commits`（嵌套成功路径照常提交）覆盖。
- **第 4 轮收紧（ChatGPT 复审意见，P0-2-G1）**：第 3 轮的 `SAVEPOINT pm_post` 只在写行失败与正常成功两条路径上释放／回滚，另有两条提前退出路径漏了：同 key 同内容幂等重放直接 `return` 未 RELEASE；幂等键冲突或 claim 校验失败直接抛异常，未回滚／释放 savepoint。重复调用会累积保存点，后续回滚边界不可靠。本轮把 savepoint 之后整段包进 `try/except`：任何异常都回滚到 savepoint 并释放（只撤销 savepoint 之后的操作，外层已有操作不动）；重放路径在 `return` 前先 RELEASE；写行失败的内层处理在释放后把标志位置空，避免外层处理重复回滚。非嵌套时异常路径同样回滚（与原写行失败处理一致）。新测试 4 例：`test_nested_replay_same_key_releases_savepoint`（嵌套重放＋外层照常提交）、`test_nested_idempotency_conflict_releases_savepoint`（嵌套冲突＋外层照常提交＋此前同外层消息幸存）、`test_nested_claim_failure_releases_savepoint`（嵌套 claim 失败＋外层照常提交＋claim 行状态不变）、`test_nested_savepoint_paths_do_not_pollute_boundaries`（三条漏点路径同一外层事务内连走＋一次成功提交＋随后独立提交照常）。各测试用 `RELEASE pm_post` 探针直接证明无泄漏保存点（干净栈上 RELEASE 应报 "no such savepoint"）。

### G2 — `agent_channel_post` 无幂等键
- 现状：schema 与 `post_message` 均无 `idempotency_key`；重试即产生一条重复消息。
- 修复：新增可选 `idempotency_key`；新表 `message_idempotency (agent_id, channel_id, idempotency_key, message_id, content_hash)`；同 key 同内容返原消息，同 key 不同内容 409；key 行与消息行同一事务提交。

### G3 — `github_open_pr` 无幂等键
- 现状：schema 无 `idempotency_key`，`_github_open_pr` 直接 POST；重试即产生重复 PR。GitHub 自身无 PR 创建幂等。
- 修复：新增可选 `idempotency_key`；新表 `github_pr_idempotency (agent_id, idempotency_key, repo, head, base, title, pr_number, url)`；先查表命中返原 PR；POST 成功后记表；POST 撞 422 “已存在”时按 head 反查已有的 open PR 返回并记表；同 key 不同内容 409。
- **第 2 轮收紧（ChatGPT 复审意见）**：首轮的幂等记录只存了 repo/head/base/title，未存 body——同 key 同标题同分支、只改 PR 描述时仍会静默返回旧 PR。本轮记录改为存 `body_hash`（body 的 SHA-256，`github_pr_idempotency` 新增列，旧库由 `ALTER TABLE` 迁移补列，旧行空哈希 fail-closed）；重放时比对 body 哈希，不一致即 409 `idempotency_conflict`。新测试 `test_github_open_pr_same_key_different_body_conflicts` 覆盖同 key＋同标题＋同分支＋不同 body → 409 且只发一次 POST。
- **第 3 轮收紧（ChatGPT 复审意见）**：第 2 轮仍留并发竞态——两个同 key 不同 body 的并发请求可同时通过查表、先后 POST，第二个走 422 回查（只比 head/base/title）后错误地返回第一个的 PR。修复：`github_pr_idempotency` 加 `state` 列（`pending`/`done`，旧行默认 `done`），POST 前先原子预留——`INSERT` 待处理行，`(agent_id, idempotency_key)` 主键唯一约束即原子 claim，DB 保证而非进程锁；抢到预留的才 POST，抢输的按赢家的行裁决（同内容等赢家完成返原 PR，不同内容立即 409，超期未完成的待处理行由内容相同的等待者回收）；422 回查时取回已存在 PR 的 body 再比哈希，不一致即 409；POST 成功后把预留翻为 `done`，再重读最终行逐字段验过才返回。`INSERT OR IGNORE` 事后记表已删。新测试：`test_concurrent_same_key_different_body_one_gets_409`（双线程同 key 不同 body → 一人得 PR、一人 409、只发一次 POST）、`test_concurrent_same_key_same_body_single_post`（双线程同 key 同 body → 同一 PR、只发一次 POST）、`test_github_open_pr_422_different_body_conflicts`（422 回查 body 不一致 → 409 且预留已释放）、`test_stale_pending_pr_reservation_reclaimed` / `test_stale_pending_pr_different_body_conflicts`（超期待处理行的回收与不回收）。

### G4 — `memory_write_handoff` / `memory_write_note` 无幂等键
- 现状：每次调用生成新 `memory_id` 插入新行；重试即产生重复条目（`supersedes_id` 只能链式替代，不能防重发）。
- 修复：新增可选 `idempotency_key`；新表 `memory_idempotency (agent_id, scope_type, idempotency_key, memory_id, content_hash)`；同 key 同内容返原条目，同 key 不同内容 409；key 行与条目行同一事务提交。

## 已知缺口（本轮不修，留待后续）

| 接口 | 缺口 | 备注 |
|---|---|---|
| `github_create_issue` / `github_comment_issue` / `github_create_pr_review` / `github_update_pr` / `github_rerun_workflow` | 无幂等键，重试即重复副作用 | 与 G3 同一模式（`github_pr_idempotency` 的表结构可推广为按工具分键）；本轮只修审阅点名的三项＋内存写入，避免一次改动过大 |
| `github_commit_files` / `github_apply_patch` | 不返回原结果；commit 已建、ref 未更新的崩溃窗口 | 可在 key 表里记 `expected_head_sha → commit` 映射做重放；后续轮次再做 |
| `create_channel` | 无幂等键，重试建重名频道 | 频道名本身不唯一，业务上低危；后续如需可按 G2 模式加 key |

## 回归基线
- 主干 CI 五文件（`test_github_tools`、`test_seat_active_instance`、`test_mcp_memory`、`test_mcp_composite_tools`、`test_mcp_top3_e2e`）：本地 **122 例全过**（2026-12-07 实测，63 秒）。
- 新增 `test_mcp_outbox_idempotency.py` 已接进 `ci.yml`（语法检查与单测两行）。
- 第 2 轮：全仓 discover **535 例全过**（skipped=4，2026-12-07 21:54 实测，467 秒）；首轮基线 532 例，新增 3 例（回滚证明 2 例＋PR body 冲突 1 例），零新增失败。
- 第 3 轮：全仓 discover **542 例全过**（skipped=4，2026-12-07 22:21 实测，463 秒）；第 2 轮基线 535 例，新增 7 例（嵌套回滚证明 1 例＋嵌套成功 1 例＋422 body 冲突 1 例＋并发竞态 2 例＋超期待处理行 2 例），零新增失败。
- 第 4 轮：全仓 discover **546 例全过**（skipped=4，2026-12-07 22:48 实测，461 秒）；第 3 轮基线 542 例，新增 4 例（嵌套重放释放 1 例＋嵌套冲突释放 1 例＋嵌套 claim 失败释放 1 例＋三路径连走边界无污染 1 例），零新增失败。

# wc-task-server

任务派单 / 领单 / 审查流转服务层：类型与校验、租约与幂等键、字段私有化。

- 依赖 `wc-task-core` 状态机（`contracts/transitions.json` 为单一事实源），不重复定义状态迁移。
- 纯类型 + 内存服务层，无网络 IO、无模型调用；宿主（MCP 服务端 / 桌面主机）负责传输，落库走本 crate 的 `WCT1` 整台账快照编解码（`to_snapshot_bytes` / `from_snapshot_bytes`，版本化 + 校验和 + 不变式严格解码，租约/fencing epoch/双幂等索引重启后完整恢复），`wc-runtime` 的 `PersistentTaskService` 提供双槽崩溃恢复。
- 时间以调用方传入的墙钟秒（`now`）为准，租约比较为 `lease_until < now`，无额外宽限常量（与契约 §4.1 一致）。
- 错误模型 `{status, code, message}`：404 不存在/不可见、409 状态/ fencing / 幂等冲突、422 证据不足、403 越权删除。

## 覆盖的契约操作

派单侧：`start_task`（通道作用域幂等）、`update_task`（内容/改派，`expected_version` 必填；改派时 epoch+1 并清理该任务全部动作幂等记录）、`withdraw_task`（幂等重复成功）、`reopen_task`（epoch+1）、`decide_task`、软删除。

干活侧：`claim_task`（返工预留、持有人重领续租、动作幂等；重放须为原调用者且当前仍为 assignee/持有人，改派后旧 attempt_id 一律失效）、`heartbeat`、`report_progress`、`release_task`（按 kind 分流）、`submit_result`（work 证据门 / review verdict / pack 误用守卫）、`attach_delivery_diff`（页边界与总量不可变、2MiB 上限；页须严格递增到达，乱序/跳页/重复页一律拒绝且不计数）、`list_my_tasks`。

系统清扫：过期租约回队、过期预留清理、pack 超时跳过（父任务直接开审或转待决定）。

## 字段私有化

`TaskRecord` 全部字段私有，只读访问器对外；请求类型（`StartTask`、`Evidence`、`Fence`、`DispatchKey`、`ActionKey`）经校验构造器创建，非法值无法构造。

## 验证

```shell
cargo test -p wc-task-server
cargo clippy -p wc-task-server --all-targets -- -D warnings
```

License: Apache-2.0

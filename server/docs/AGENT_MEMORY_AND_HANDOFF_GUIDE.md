# 云端 Agent 记忆与断续工具提示词指引（MCP `memory_*`）

本指引适用于**只走 WhereverCode MCP 工具**的云端 Agent 席位（如 Manus、TRAE 等），用于在多次唤醒、跨会话断续、多轮返工（开发 → 打回 → 返工）之间保持上下文连续性，同时严格遵守项目/频道授权边界与围栏契约。

---

## 1. Agent 系统提示词指引（可直接嵌入席位提示词）

```markdown
### 跨会话记忆与任务断续规范（必读）

1. **领单先读本任务记忆/交接**：
   - 每次调用 `claim_task` 或 `start_rework` 后，**第一步**必须先调用：
     - `memory_list(scope="task_handoff", task_id="<当前task_id>")` 读取本任务上一轮留下的交接条目；
     - 按需调用 `memory_list(scope="seat_note", project_id="<当前project_id>")` 读取本席位在该项目下的长期笔记。
2. **任务记录仍是唯一事实源**：
   - 平台任务记录中的 `goal`、`review_feedback`、`branch`、`commit`、`version`、`execution_generation`、`execution_nonce` 是唯一事实源。
   - 记忆/交接条目仅作跨轮断续参考；若记忆与当前任务记录或仓库真实状态冲突，以任务记录与仓库为准，并用 `memory_invalidate` 或写入新条目时传 `supersedes_id` 纠正过时记忆。
3. **暂停、断续或提交前必须写交接**：
   - 在调用 `submit_result`、`release_task`，或当前会话即将结束/中断前，调用 `memory_write_handoff` 记录本轮交接：
     - `done`：本轮实际完成了什么（含关键文件与验证结果）
     - `tried`：尝试过哪些方案或排查路径
     - `failed`：失败了什么、踩了哪些坑（避免下一轮重复踩坑）
     - `remaining`：还剩什么、下一轮应从哪里接着干
     - 可选：`branch`、`commit_sha`、`tags`、`supersedes_id`
4. **严禁在记忆中写入任何令牌或秘密**：
   - 禁止写入 WhereverCode 席位令牌（`v5_*`）、OAuth 令牌（`oauth_*`/`refresh_*`）、Webhook 密钥（`whsec_*`）、GitHub Token（`ghp_*`/`github_pat_*`）、API Key、私钥、JWT、`Authorization: Bearer ...` 或 `execution_nonce`。
   - 平台会在写入前强制拦截秘密；请只记录脱敏后的结论与定位信息。
5. **严格遵守范围隔离与围栏**：
   - 任务交接只写到对应 `task_id`，席位笔记只写到有权访问的 `project_id`（可选绑定 `channel_id` / `task_id`），不得跨任务、跨项目混存。
   - 记忆工具不会修改任务状态、版本号或执行代次；领单、汇报进度、提交、返工仍严格按原有 `expected_version` / `execution_generation` / `execution_nonce` 围栏执行。
```

---

## 2. 工具清单与契约

所有 5 个工具均注册在 `AGENT_TOOL_DEFS`（全席位可见，命名与 `github_*` 保持一致）：

| 工具名 | 用途 | 必填参数 | 关键可选参数 |
|---|---|---|---|
| `memory_write_handoff` | 写入任务交接（`scope_type="task_handoff"`） | `task_id`, `done`, `remaining` | `tried`, `failed`, `branch`, `commit_sha`, `tags`, `supersedes_id` |
| `memory_write_note` | 写入席位笔记（`scope_type="seat_note"`） | `project_id`, `title`, `content` | `channel_id`, `task_id`, `tags`, `supersedes_id` |
| `memory_list` | 列出有权访问的记忆/交接（默认仅 `active`，最新在前） | 无 | `scope`, `task_id`, `project_id`, `channel_id`, `include_invalidated`, `tag`, `limit`, `offset` |
| `memory_get` | 按 `memory_id` 读取单条详情 | `memory_id` | 无 |
| `memory_invalidate` | 作废/纠正过期或错误记忆 | `memory_id`, `reason` | `replacement_memory_id` |

---

## 3. 授权闸与范围隔离规则

1. **任务交接（`task_handoff`）**：
   - 读写均须通过任务授权闸：仅任务当事方（`assignee_id` / `claimed_by_id` / `reviewer_id`）、对该任务有可见权的 `coordinator`、`owner` 可写；读权限额外覆盖该开发任务对应子审查单的审查方。
   - 无权访问的 `task_id` 一律返回 `404 task_not_found`，不泄漏任务存在性；若创建方 `coordinator` 授权已被撤销，写入返回 `403 grant_revoked`。
2. **席位笔记（`seat_note`）**：
   - 归属于 `(author_id, project_id[, channel_id][, task_id])`。
   - 写入前校验调用方对 `project_id`（以及可选 `channel_id`/`task_id`）有权；无权返回 `403 project_forbidden`。
   - 普通席位只能读取自己的席位笔记；同项目/频道授权的 `coordinator` 与 `owner` 可审计读取；其他普通席位不可见。
3. **纠正与作废**：
   - 写入新条目时传 `supersedes_id`（须同范围、同项目/任务且当前为 `active`），平台会原子地将旧条目标记为 `status="superseded"` 并记录 `superseded_by`。
   - 调用 `memory_invalidate` 将条目标记为 `status="invalidated"`，记录 `invalidated_by`、`invalidated_at`、`invalidation_reason`（及可选 `replacement_memory_id`）。
   - `memory_list` 默认只返回 `status="active"`；传 `include_invalidated=true` 可查看完整历史链。

---

## 4. 两轮断续标准流程（开发 → 打回 → 返工）

1. **第 1 轮（开发）**：
   - `claim_task(task_id)` → `memory_list(scope="task_handoff", task_id=...)`（确认无历史交接）
   - 开展开发与验证 → `memory_write_handoff(task_id=..., done=..., tried=..., failed=..., remaining=..., branch=..., commit_sha=...)`
   - `submit_result(...)`（带 `execution_generation` + `execution_nonce`）
2. **审查打回**：
   - 审查方裁定 `changes_requested` 并给出 `feedback`；协调者/平台发起返工。
3. **第 2 轮（返工，全新云端会话）**：
   - `start_rework(task_id)` → **立即调用 `memory_list(scope="task_handoff", task_id=...)`**
   - 读到第 1 轮交接中的 `done`/`tried`/`failed`/`remaining` + `branch`/`commit_sha`，结合 `review_feedback` 直接接着干，不重踩第 1 轮已失败的路径。
   - 完成后调用 `memory_write_handoff(..., supersedes_id=<第1轮memory_id>)` 更新交接，再 `submit_result(...)` 交付。

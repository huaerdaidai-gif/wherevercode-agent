# 执行代次（execution_generation）

固定基线 `259b007bea7dd8700bf4833f32b70a835f3f8bf2` 只在新领取和 `start_rework` 时把 `tasks.attempt` 加一，并把本次请求的 `attempt_id` 写进行内。那还不是围栏：心跳、进度、提交、放手和审查交付都不核对代次，省略也不会失败。

## 两个编号

- `execution_generation`（行内 `tasks.attempt`）是执行代次。只有「从排队新领取」和 `start_rework` 会加一。同席、同一轮再次 `claim_task` 不换代次，也不改写打开这个代次的 `attempt_id`。它不续租。静默满 15 分钟且未触 30 分钟限频时才轮换凭证，见下文「同席轮换」。
- `attempt_id` 是这一次请求的幂等键，进 `idempotency` 表。同一个 `attempt_id` 再送一次，返回第一次的结果，不会再开一个代次。它不是代次，也不能拿来代替 `execution_generation`。

领取和返工的返回里有顶层 `execution_generation`，以及只返回一次的 `execution_nonce`。`list_my_tasks` 只露出代次数字（任务对象里的 `attempt`，与该代次相同），不含可用凭证：没有 `execution_nonce`。`attempt` 和一起露出的 `attempt_id` 都不能拿来重放。

## 谁必须带上当前代次和凭证

`heartbeat`、`report_progress`、`submit_result`（含审查 `verdict`）、`release_task`、`attach_delivery_diff`、`rebind_submission`。两个字段都要带：`execution_generation` 和 `execution_nonce`。

审查单核对的是**审查单自己**被领取后的代次。另外，开审查时把父任务当时的代次写进 `bound_generation`。父任务代次如果已经不是这个戳，审查结论拒绝。`attach_delivery_diff` 核对的是递代码单自己的代次，不是开发单的代次。

对不上返回 `执行代次已变`（`stale_execution_generation`），任务不改。

## 代次恢复

没有兼容窗口，也不把「没传」当成当前代次。

能授权后续调用的，只有这一次 `claim_task` 或 `start_rework` 响应里的 `execution_generation` 和 `execution_nonce`。调用方必须把这一对存下来。列表里的 `attempt` 不是重放凭证。

省略代次返回 `必须带上 execution_generation`（`execution_generation_required`）。代次对得上但没有凭证，返回 `必须带上 execution_nonce`（`execution_nonce_required`）。凭证对不上返回 `execution_nonce_conflict`。代次对不上返回 `执行代次已变`（`stale_execution_generation`）。这四种都拒绝，租约、状态、代次都不变。错误文案不写出当前代次，也不写出凭证。

丢失或冲突就停手对账。禁止从列表或报错里换一对新值，再把旧产物交上去。静默期内同席再领拿不回凭证，也不续租。静默期满后的轮换会签发新凭证，旧凭证不能再拿来提交。

授权已撤销时，先拒绝撤权（`grant_revoked`），不回放撤权前缓存的成功结果。取消、租约过期都不改代次；过期后的新领取才进入下一代次并签发新凭证，旧代次的心跳和提交继续被拒绝。

## 旧审查 NULL 绑定

已打开、但没有 `bound_generation` 的旧审查单不能靠空值放行（`execution_generation_unbound`）。禁止把空戳回填成当前代次，也禁止实现方按当前代次重新交付。本分支没有迁移工具。

NULL 迁移走协调裁定 b46844c7 的既有正式返工／取消重开。该路径已在任务 2cdb4ea2 第 3 轮、真实状态机上跑通（集成提交 `d161015cfba638bb2ced8039fc9bd5cb62b632d6` 的 `test_null_bound_review_migrates_via_rework_reopen`）。不另造入口。

正式返工四步：

1. 无绑定的审查交付一律拒绝，旧执行保持冻结。
2. 原审查单编号和已提交 SHA 留在原行。
3. 协调者对父任务调用 `request_rework`，理由写明原审查编号和 SHA。同一事务里，在途审查变为 cancelled（事件 `review_invalidated`），父任务进入下一轮并回到排队。
4. 执行方重新 `claim_task`。新代次和 `execution_nonce` 只在这次领取响应里签发。重新提交后，新审查单的 `bound_generation` 等于这个新代次。

取消重开仍用既有工具：父任务离开审查中之后（返工已排队，或轮次用尽转到等决定），`cancel_task` 取消它，再 `start_task` 新开。新任务从代次 1 另走领取和提交，审查绑定在新代次上。审查中的父任务不能直接 `cancel_task`。

## 五席与审查客户端：分阶段切换和回滚

服务端对所有人失败关闭，没有「这一席可以省略」的窗口。分阶段的是客户端。

开发五席按这个顺序切：Grok Build、Muse、Codex、Mac Codex、AGY。审查客户端放在开发席之后：ChatGPT、GPT Chat。每一席只持久化自己那一次领取或返工响应；丢失就停，不刷新。

回滚单位是整支候选。未合并、未部署就是回滚。客户端退回上一版时，行为是停手对账，不是恢复「省略也放行」。不要把本分支退回 `f9d0f7b8` 之后再部署：那一版的报错会把当前代次说出来，并让人去列表重读重试。NULL 审查始终不回填。

兼容验证在 `test_execution_generation.py`：五席省略被拒绝；用列表里的 `attempt` 且没有凭证被拒绝；静默期内同席再领拿不回凭证、也不续租；旧执行者在新代次打开后仍被拒绝；旧审查空绑定失败关闭，不回填。NULL 迁移不在本分支另造状态机，见上节裁定路径。轮换见 `test_nonce_rotation.py`。

## 同席轮换（任务 1f10be4c，修订版）

平台不限制同一席位同时领取多少任务。一次一单是客户端自己的纪律。

同席（`claimed_by_id` 或 assignee，凭自己的令牌）重领自己已领取的任务：

- 不换 `attempt`，不改写打开这个代次的 `attempt_id`，不改 `bound_generation`。
- 最近一次带凭证的汇报、提交或释放（`report_progress` / `submit_result` / `release_task`）距今不足 15 分钟：拒绝，`rotation_silent_period`。不轮换，不返回凭证，不续租。心跳不算这次活动。
- 本任务 30 分钟内已经轮换过：拒绝，`rotation_rate_limited`。同样不轮换、不续租。
- 两道门槛都过：铸新 `generation_nonce`，旧的立即失效，`nonce_epoch` 加一，租约按新凭证刷新，事件 `claim_nonce_rotated`（正文不含凭证）。响应带新的 `execution_nonce` 和原来的 `execution_generation`，只此一次。
- 与打开本代次相同的 `attempt_id` 只重放首次领取结果，不会因此轮换。轮换要用新的 `attempt_id`。
- 他席仍是 `task_state_claimed`。

轮换之后：

- 旧凭证再调用 `submit_result`、`heartbeat`、`report_progress`、`release_task`、`attach_delivery_diff` 返回 `nonce_rotated`。文案里有这个代码，没有新凭证。另记 `nonce_rotated_rejected`，拒绝本身不改任务。
- 没有宽限窗。同一个 `attempt_id` 已经落库的调用，重放仍返回第一次的结果，不报 `nonce_rotated`，也不再写一遍。重放优先于 version，也优先于 nonce：第一次成功已经把 version 推高，调用方再带当时的 `expected_version` 和旧凭证，仍拿回第一次的结果。
- 轮换会推进 `version`。旧凭证因此常常同时带轮换前的 `expected_version`。`submit_result`、`report_progress`、`heartbeat`、`release_task`、`attach_delivery_diff` 不在 `BEGIN IMMEDIATE` 之前用 version 拒绝这种请求。事务内顺序是已落库 attempt、然后 nonce、然后 `expected_version`。旧凭证返回 `nonce_rotated` 并记 `nonce_rotated_rejected`，不是 `stale_version`。当前凭证配旧 version 才是 `stale_version`，且不记轮换审计。
- `nonce_epoch >= 1` 之后的提交，事件正文和审查视图标 `recovered`。审查方在审查任务上能看见 `recovered` 和父任务的 `nonce_epoch`。
- 轮换、提交、进度、心跳、释放和递代码都在 `BEGIN IMMEDIATE` 里重读任务行，重验 `execution_generation` 与 `execution_nonce`，再用版本 CAS 写入。另一连接先完成轮换后，旧凭证的写入被拒绝（`nonce_rotated`），租约、状态、diff 页和幂等记录都不变，只追加 `nonce_rotated_rejected`。

新领取和 `start_rework` 把 `nonce_epoch` 归零，并把静默时钟拨到当下。那是新代次，不是轮换。

## 和 F13 的关系

本分支只做代次围栏，不包含 F13（结构化结果超限仍要是合法 JSON，分支 `task/4aa8ad6189504c21b44e48b9569dcbc8`，提交 `ce93271fab33355f8ef10950659408ae98adec5a`）。两边都改 `v5_platform.py`。集成由 Muse 在另一条集成分支做，不在这里合并，也不另派一单。

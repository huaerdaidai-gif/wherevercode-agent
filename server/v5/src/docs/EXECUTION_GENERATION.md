# 执行代次（execution_generation）

固定基线 `259b007bea7dd8700bf4833f32b70a835f3f8bf2` 只在新领取和 `start_rework` 时把 `tasks.attempt` 加一，并把本次请求的 `attempt_id` 写进行内。那还不是围栏：心跳、进度、提交、放手和审查交付都不核对代次，省略也不会失败。

## 两个编号

- `execution_generation`（行内 `tasks.attempt`）是执行代次。只有「从排队新领取」和 `start_rework` 会加一。同席、同一轮再次 `claim_task` 只续租，不换代次，也不改写打开这个代次的 `attempt_id`。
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

丢失或冲突就停手对账。禁止从列表、报错或同席再次领取里换一对新值，再把旧产物交上去。同席、同一轮再次 `claim_task` 只续租：代次不变，响应里不再带 `execution_nonce`。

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

兼容验证在 `test_execution_generation.py`：五席省略被拒绝；用列表里的 `attempt` 且没有凭证被拒绝；同席再领拿不回凭证；旧执行者在新代次打开后仍被拒绝；旧审查空绑定失败关闭，不回填。NULL 迁移不在本分支另造状态机，见上节裁定路径。

## 和 F13 的关系

本分支只做代次围栏，不包含 F13（结构化结果超限仍要是合法 JSON，分支 `task/4aa8ad6189504c21b44e48b9569dcbc8`，提交 `ce93271fab33355f8ef10950659408ae98adec5a`）。两边都改 `v5_platform.py`。集成由 Muse 在另一条集成分支做，不在这里合并，也不另派一单。

# 契约：交付证据绑定与审查流转阻塞根治（任务 3a688455）

基线：生产 main a34ce930836efa368e816455829a0af429c2253f（已部署）。
既有候选：feat/state-transitions-20261201 @ 53fc02f0（close 侧未绑定 SHA 拒绝）——本单不重复实现 close 围栏，只补提交侧与补正侧。

## 1. 问题（L15，三单生产实证）

submit_result 的提交 SHA 参数名是 `commit`，不是 `commit_sha`。调用方误传 `commit_sha` 时，服务端静默忽略未知参数，提交「成功」但任务行 commit_sha 被写空，任务进入 reviewing 却无法被 decide_task close 合法绑定关闭。三次实证：

- 5092f213（S3）：第 2 轮误传，经返工轮次修复，第 3 轮以正确参数重交，行内 SHA 已核实。
- f42eae93（README）：第 1 轮误传，第 2 轮修复，reviewing v6、commit_sha=b4df5cf2 已核实。
- 3b590987（状态转换）：第 3 轮（max_rounds=3 最后一轮）再次误传，行内 commit_sha=None（生产库实查）；start_rework 实测 409 round_limit；已部署 close 对未绑定行恰好放行（缺陷），候选 53fc02f0 则硬拒绝——两条路都不合法。此单即本契约补正入口的首个适用对象。

## 2. 契约一：提交参数严格校验

- submit_result 对参数键做白名单校验：出现未知键（如 commit_sha）→ 返回明确错误信封，点名未知键并提示合法键名（commit），任务状态不变、不写行。
- 同一校验适用于全部任务类工具（claim_task／report_progress／start_rework／decide_task 等已有 expected_version、attempt_id 的先例），未知键一律拒绝，不静默吞。
- 错误为 4xx 语义，文本含：未知键列表、该工具的合法键列表。

## 3. 契约二：可关闭审查的提交门

- 代码类任务 submit_result 时，commit 与 pr_url 至少其一必须存在且 commit 可解析为 40 位 SHA；缺失 → 拒绝（409 submit_unbound），任务保持 claimed，不进入 reviewing。
- 非代码类任务（文档／审查类）沿用既有 summary 交付，不受本门限制；任务的「代码类」判定以建单时的 kind／交付要求字段为准，不靠提交方自称。

## 4. 契约三：合法证据补正入口（新工具，暂名 rebind_submission）

适用：任务已达 max_rounds、处于 reviewing／needs_decision、行内 commit_sha 为空或与实际交付不符。

- 主体：仅原承办人本人（assignee）可发起；协调者与机主也不能代办，只能裁定。
- 围栏：expected_version 必填且须等于当前行版本；并发第二个补正请求以版本冲突拒绝。
- 内容：补正只追加一条 correction 记录（新 SHA、理由、时间、操作者、审计事件），原提交记录与原证据不可改、不可删。
- 审查失效：补正成功即作废当前轮次的既有审查结论（verdict 清空、审查单回 queued），必须独立复审后才可再走 decide_task close。
- 不放宽 close：close 规则不变——expected_commit_sha 须等于补正后行内记录的 SHA。
- 幂等：同一 (task_id, version, sha) 的重复补正返回既有结果，不产生第二条记录。
- 禁止直改生产库：补正只能经此工具落库，带完整审计事件。

## 5. 测试要求（候选交付时全量附日志）

- 三单历史复现：以 5092f213／f42eae93／3b590987 的参数序列回放，验证新校验在第 1 次误传即拦截。
- 越权：非承办人补正 → 拒绝；协调者代办 → 拒绝。
- 并发：两请求同版本补正 → 仅一成一败（版本冲突）。
- 幂等：同键重放 → 同一结果、无重复记录。
- HTTP 负例：未知键、缺 commit 的代码类提交、空 SHA 补正、超轮次 start_rework 既有行为不回归。
- 全量套件：仅允许两条既有基线失败（test_tools_list_agent_vs_owner、test_unknown_tool_is_error_envelope），不得新增失败。

## 6. 未决点（先交审批，不擅自定版）

- 甲：补正入口形态——新工具 rebind_submission（承办人工具集新增一项）vs 仅协调者面挂载、承办人申请制。建议新工具：主体限定在服务端校验，申请制多一轮人工往返且与「承办人本人」原则不符。
- 乙：补正是否消耗轮次——建议不耗轮（轮次约束的是重做，不是证据订正），但补正次数上限为 1 次／任务，防滥用。
- 丙：审查失效的落点——verdict 清空＋审查单回 queued（建议），vs 保持审查单状态仅标记 stale。前者语义干净，后者实现小但易误关。

## 7. 边界

不部署、不合 main、不重启生产；候选只交分支＋固定 SHA＋测试日志，等协调者裁定与机主批准后再议部署。53fc02f0 的部署审批与本单候选分开走。

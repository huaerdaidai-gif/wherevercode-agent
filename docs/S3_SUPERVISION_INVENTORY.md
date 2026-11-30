# S3 双端只读监督控制台 · 现状盘点 v1（基线 wherevercode-agent main cb631ef4）

## 平台契约（已冻结、已部署，coordinator 线）
supervision_snapshot(after_seq=0, limit<=200, project_id?)
→ { tasks: [owner_view], events: [...], next_after_seq,
    instances: [...], claims: [聚合], quotas: [{agent_id, quota, last_report}] }
- owner_view 字段：state/state_label、assignee/claimed_by、lease_until、
  verdict/feedback/decision_reason（卡住原因来源）、rework_pending、
  branch/commit/pr_url、version、created_at/updated_at。
- 权限：owner 全量；coordinator 仅授权项目；越权项目返回全空（非报错）
  ——控制台「无权」态按空态呈现并标注无权，不伪造数据。
- quotas：未自报一律 "unknown"，last_report 为最近自报。

## 双端已有呈现（main 实查）
- 安卓：抽屉「控制」ConsoleScreenController；派单线 DispatchTaskUi +
  TaskDispatchModels/Service（任务状态）；PlatformChannelTransport
  .seatInstances + WebSeatEngine（网页席实例/在岗）。
- iOS：TasksView/TaskDispatchViews（派单）；ChannelTransport
  .seatInstances + WebSeatEngine.instances。
- 两端均无 supervision_snapshot 消费方。

## 缺口（S3 只补这些）
1. 无统一只读监督页：任务+实例+认领聚合+额度未在一处聚合呈现。
2. 实例新鲜度：S1 已在双端加 ageSeconds/fresh 解析（feat/s1-contract
   分支，未合 main）——S3 候选基于 S1 合入后的基线，或先以实例自带
   时间戳呈现并标注口径，二选一在开工帖中声明。
3. 额度：无席位额度呈现（现有仅大脑模型 quota 错误）——按契约
   unknown 如实显示「未知」。
4. 卡住原因：派单视图有 state，但 decision_reason/feedback/租约到期
   未在监督语境呈现——监督页逐任务给出 state_label + 最近裁定理由
   /反馈 + 租约剩余。

## 三态样本（模拟快照，注入走查）
- 正常：tasks/instances/claims/quotas 均有值，fresh=true。
- 陈旧：instance fresh=false、age_seconds 大；任务 lease_until 已过。
- 无权：project_id 越权 → 全空 + 无权标注（与「无数据」区分呈现）。

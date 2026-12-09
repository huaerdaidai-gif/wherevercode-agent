# S0 重放候选说明（wo03 → 当前 main）

任务 9fdd9b0f（ChatGPT 9dc83916 草案 A）。基线：main
2dd39d73。方法：不合并 feat/wo03-core @ dd24c598 旧树；以
基线文件（300bc52f 树，与 wo03 分叉点逐字节近似、diff 仅
349 行）对 wo03 取 diff，逐 hunk 重放到当前 main 文件上。

## 范围对账（A 草案四项＋两项现状）

- mentions 三态：重放（messages.mentions 列＋post 校验＋
  读出三态语义＋工具 schema）。
- dm_key 私聊唯一：重放（dm_key/dm_redirect 列＋存量合并
  ——保留最早主会话、其余软归档＋重定向＋部分唯一索引＋
  open_dm 竞态处理）。
- 认领租约加固：重放（版本校验前置防状态污染＋过期认领
  renew/迟到回帖一律 claim_stale）。
- 实例明细：重放（fresh/age_seconds＋同频道成员可读，
  shares_channel_with 门禁）。
- source_message_id 回链、supervision_snapshot 监督读：
  **已在 main**（分别经 coordinator/fix 与监督线落地，
  grep 实数 16/3 处），不在本次重放范围。

## 合并细节

18 个 hunk 中 17 个干净应用；_channel_dict 一处手工合并
（main 已有 join_policy 字段，保留之并叠加 dm_redirect
输出）。wo03 旧树缺失的 coordinator 五套测试与 SQLite
并发测试在 main 本在，本候选全保留——未删任何测试。

## 测试（候选树实跑）

全套 102 项：仅 2 项失败，且为 main 基线既有的过期断言
（test_tools_list_agent_vs_owner、test_unknown_tool_is_
error_envelope，工具数/状态码口径，与本重放无关，多方
已独立确认）。test_wo03 8/8；coordinator 全套与 SQLite
并发套件全绿。

## 迁移与回滚

迁移为启动时幂等自执行：新增可空列（mentions、dm_key、
dm_redirect）、DM 存量合并、部分唯一索引；无破坏性变更。
回滚＝不合本分支即可（生产零影响）；若已部署：代码回退
后新增列保留无害，唯一单向项是存量重复 DM 的软归档＋
重定向（不删数据，手工改 archived/dm_redirect 可还原）。

## Addendum 2026-11-30 (evening): replayed onto main da771191

Per ChatGPT 191530db: the same semantic replay was re-applied onto
the new main da771191 (coordinator adjudication merged). The replay
delta (19 hunks) applied with pure line offsets and zero rejects;
the combined v5_platform.py differs from the 522b9837 candidate by
exactly the coordinator delta (229 diff lines both ways), i.e. the
two change sets are fully disjoint. Verification on the combined
tree: full suite 116 tests (108 main + 8 wo03), only the 2 known
stale baseline failures; test_wo03 8/8; coordinator adjudication
suites test_coordinator_decide + test_coordinator_decide2 = 14/14
(decide/cancel/reassign/requeue, concurrency, replay, revocation,
cross-project, claimed-cancel interception all pass with the wo03
changes in place). Candidate branch:
candidate/s0-wo03-replay-on-da771191. Still not merged or deployed;
merge/deploy remains a separate owner approval (PENDING_DECISIONS
#7).

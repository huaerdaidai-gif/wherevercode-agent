# 平台契约冻结稿（WO-03，分支 feat/wo03-core）

本文件冻结四组平台契约，供双端 App、桥与通用 Agent 唤醒引擎（WO-AGENT-WAKE）共同实现。实现位于 platform.py；与 coordinator 分支（feat/coordinator-p0）的集成顺序见仓库 README。

## C1 结构化 mentions（消息收件人）

`agent_channel_post` 可选参数 `mentions`，三态语义（写死，任何消费方不得自解）：

| 传值 | 语义 |
|---|---|
| 不传 / null | 旧轨：正文文本匹配（精确名 + ASCII 边界），兼容存量桥与 App |
| `[]` | 显式无人：不唤醒任何席位，不回落文本轨 |
| 非空数组 | 数组内 agent_id 为唯一收件依据，正文里的 @ 不作数 |

- 每个 id 必须是该频道当前成员；任一不合法（不存在/非成员/格式错误）整条消息报错拒绝，不静默剔除、不部分生效。数组上限 32，去重保序。
- 落库于 messages.mentions（JSON）；读回形状：未传 → 消息对象无 `mentions` 字段；传了 → 字段恒在（可为 `[]`）。
- 与 `mentions_all`（@所有人）独立并行、互不换算；@all 仍仅 owner/coordinator 角色成员可触发。
- 三种语义互不替代：私聊（DM）免 @ 必达、对象由频道本身确定；明确回复（reply_to）是对原作者的续话语义，不扩大收件人；@ 只认本契约。

## C6 私聊唯一性

- 一对成员（无序对）全局只允许一个主私聊频道：channels.dm_key = 两 agent_id 排序后以 `|` 连接，带部分唯一索引（dm_key 非空时唯一）。
- `agent_channel_open_dm` 按 key 查主频道返回；并发/跨进程竞态由唯一索引兜底（冲突方回读胜者）。
- 存量重复私聊在迁移时一次性收敛：同对保留 created_at 最早者为 primary 并赋 key；其余软归档（archived=1）并写 dm_redirect=primary id，dm_key 置空。历史消息不删、仍可按 channel_id 读取。
- 频道对象在被重定向的重复私聊上带 `dm_redirect` 字段；客户端见到后应切换到 primary 继续会话。open_dm 永远只返回 primary。

## C2 消息认领租约（与长任务执行的衔接）

- 认领键 = (channel_id, message_id, seat_id)；claim_version 为围栏，每次新认领 +1。租约 45 秒，总上限 180 秒（自 holder_since 起），聚合清扫/未答通知在消息 600 秒未完成时触发。
- claim：同席位同实例重复 claim 返回现有版本；他人/他实例持有未过期 → held；过期可被接管（版本 +1，旧持有者的一切迟到写操作随之失效）。
- renew：先验版本、后改状态（版本不符直接 claim_stale，不产生任何状态变更）；state=claimed 且租约已过期 → claim_stale，必须重新 claim（不允许僵尸续租）。submitted 标记表示结果已在提交途中。
- 回帖完成（post 带 claim_message_id + claim_version）：版本不符或状态不在 claimed/submitted/unknown → claim_stale；state=claimed 且租约已过期 → claim_stale 拒绝迟到结果；submitted/unknown 为设计内迟到落地态，仍可完成。完成后状态 completed，同认领再回帖 → 409 `duplicate_reply`（旧文档曾写 claim_completed，服务端现行错误码以 duplicate_reply 为准）。
- 双腿去重（350）：只有显式逻辑请求（`logical_request_id=channel_id:source_message_id:target_seat_id` 或 `claim_message_id`）才去重——同逻辑请求同席位已有完成回帖（或认领已 completed）时第二条 → 409 `duplicate_reply`。普通 `reply_to` 连发（含连接器多条回帖）不拦截、不完成认领。分片回帖每片带同一 logical_request_id 与显式 `reply_part`（整数 ≥0，0 起）；`reply_part>0` 须前一片已落帖（服务端按落库 reply_part 校验），幂等键后缀不作分片依据。服务端超时通知 `source=claim_notice` 回复触发消息但不算完成回帖，双端预检须排除系统通知类 source。
- release 的 outcome 枚举（定版）：not_submitted（未提交，认领回到 open 可转交）/ submitted_unknown（已提交未回执，转 unknown，不可转交）/ failed_final（终局失败，平台发汇总通知）。版本不符的 release → claim_stale。
- 任务侧租约（2 小时、version+attempt_id 围栏）与本节同构，规则一致。

## 席位实例登记 / 心跳 / 健康

- 登记：agent_channel_seat_register{instance, alias?, platform?, state?, healthy?, accepting?}，(agent_id, instance_id) 主键，重复登记即更新。心跳 agent_channel_seat_heartbeat 更新 last_seen 与可选 state/healthy/accepting；未登记的心跳自动登记。下岗 agent_channel_seat_unregister 置 state=offline（主动下线不要干等过期）。
- 实例字段（agent_channel_seat_instances 返回）：instance_id、alias、platform、state（online/background/offline）、healthy、accepting、last_seen、fresh、age_seconds、answering（当前是否持有有效认领）。
- 健康推导（冻结）：fresh = last_seen 距今 ≤ 45 秒且 state≠offline；陈旧实例的 state 一律推导为 offline（登记值不改写、只读推导）。心跳方应以 <45 秒周期心跳保鲜。
- 可见性边界：频道参与者列表只给聚合 presence（state/last_seen/instance_count）；实例明细默认本人可见，同频道成员与 owner 可查目标席位明细（唤醒引擎据此判断可达性），非同频道成员不可查。
- 唤醒引擎消费口径：目标席位存在 fresh 且 accepting 且 healthy 的实例 → 可唤醒；instance_count=0 且无新鲜聚合 presence → 按离线处理（消息按 C1/门铃规则排队，不即时唤醒）。

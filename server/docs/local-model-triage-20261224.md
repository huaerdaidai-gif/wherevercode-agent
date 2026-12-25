# 本地模型席C：分拣 / 巡检 / 看门狗判断（2026-12-24）

模块：`server/local_model_triage.py`，单测：`server/test_local_model_triage.py`
（`PYTHONPATH=server:. python -m unittest server.test_local_model_triage -v`）。

## 定位

平台侧判断层，不发消息、不领单/改派/取消、不查库。宿主（现有
`task_watchdog_host.py` 一侧）实时查库组装快照，调用本模块拿到
`Decision`，再经现有看门狗/频道路径执行。生产保持
`V5_WATCHDOG_OFF=1`，本单不接生产、不部署、不合 main。

本地判断接口（席B常驻服务或云端兜底实现均可）：

```python
Judge = Callable[[str], Optional[str]]  # prompt -> 原始文本(含一个JSON对象) / None=不可用
```

席A下载器、席B常驻服务落地后，只需把常驻服务的调用适配成上面的
`Judge` 注入即可，本模块不依赖具体模型。

## 三项活

1. **看门狗判断** `judge_watchdog(task, judge=..., idle_seats=...)`
   输入实时快照（task_id/title/state/assignee/claimed_by/version/
   queued_at/last_progress_at/fetched_at）。规则先算允许动作集
   （queued 5 分钟可催领、15 分钟可改派；claimed 15 分钟可催、
   60 分钟可升级；reviewing 等状态不动作），模型只能在集内选
   wait/nudge/reassign/escalate。催领/改派短消息只带目标席位自己的
   连接器提示词（`SEAT_PROMPTS` 按席位隔离，不混用）；改派无空闲
   候选时降级升级主席位；`@V5 Platform` 只派 Gemini
   （`validate_dispatch`）。
2. **消息分拣** `triage_message(message, judge=...)`
   输入消息 dict 必须带 `fetched_at`（epoch 秒，宿主从库读出该消息
   的时刻，不是消息发送时刻）；缺失或超过 60 秒一律
   wait/stale_state、不唤醒任何人。发送者 id 读 `sender` 或原始
   频道/库记录的 `agent_id`。显式 `mentions` 字段（含 `[]`，契约=
   明确不唤任何人）是唯一唤醒依据：只唤醒被 @ 的已知席位（不含
   发送者），过滤后为空（未知席/只 @自己）直接
   wait/explicit_mentions_no_wake，绝不落到模型分拣。仅字段缺失
   时才读正文：正文 `@V5 Platform`（现网写法，频道无 v5-platform
   成员）只派 Gemini——有显式 mentions 时只认其中 gemini，无
   mentions 字段时只认正文显式 `@gemini`，其余一律
   wait/platform_gemini_only、不进模型；正文显式 `@席位` 只唤醒
   那些席位。无任何 mention 信号时，仅 app/muse/chatgpt 等派单
   方发送、且模型高置信（≥0.8）点名已知席位才唤醒，其余不唤醒。
3. **任务巡检** `patrol_tasks(tasks)`
   扫 claimed 卡死、queued 同题同席位疑似重复、返修预留过期、
   前置已完成/取消仍 queued。全部只生成给主席位的 report，
   不擅自取消/改派/催领。

## 硬规则

- **状态必须实时**：快照带 `fetched_at`，超过 60 秒（可调
  `max_state_age`）禁止判断，返回 wait/stale_state 且无消息。
- **模型不可用退回等待**：judge 为 None、抛错、超时返回 None、
  输出非 JSON、或选了允许集外动作，一律 wait 且不发消息，
  宿主可重试或转云端；绝无无判断刷屏。
- 每条 Decision 带 `idempotency_key`（任务+版本），宿主沿用现有
  看门狗去重/审计存储防重复通知。

## 未验

- 真机/生产 NOT_RUN；未接常驻模型服务实测延迟与判断质量；
  未接宿主执行路径（等席A/B落地后由协调线整合，整合时保持
  `V5_WATCHDOG_OFF=1` 直到 Funk 点头开启）。

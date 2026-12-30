# wc-channel

频道实时信令零额度语义的类型层：`MentionSignal`（Mention 信令）、
`WakeEvent`（Wake 唤醒事件）、`Presence`（在线状态）、`DedupKey`
（channel_id + message_id + seat_id 去重键）与 `DedupLedger` 幂等判定；
另有顺序语义 `ChannelSequence`/`SequenceTracker`（每频道序号严格单调、
允许跳号、重复/乱序拒绝且不推进状态、跨频道隔离）与成员语义
`MemberSet`（加入/离开、重复加入与移除不存在成员拒绝、mention 目标
必须为当前成员，空成员集时任何 mention 都被拒绝）。

纯类型 + 校验：无网络 IO、无模型调用、无新依赖。字段私有化 + 只读
访问器，构造走校验构造函数，非法信令（空/超长/含空白 ID、无目标、
重复目标、零时间戳、唤醒与去重键席位不一致、零序号、成员重复）
在构造或校验时即被拒绝，负例均断言具体 `SignalError` 变体。
新增类型为纯增量，现有构造与判定语义不变。

License: Apache-2.0

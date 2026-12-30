# API 面与兼容规则

快照基线：rust `main` `19ee996cb8b400b07e88b1de8ef629e153f3577d`
（2026-12-29）。本文是公开 API 的地图与兼容纪律，不是逐项签名手册；
逐项签名以 `cargo doc` 生成的 rustdoc 与各 crate `README.md` 为准。
未 100% 不拉回。

## 通用约定

- **构造即校验**：公开类型字段私有，经校验构造器创建，非法值不能存在；
  访问走只读 accessor，变更走校验方法。
- **错误结构化**：每个 crate 有自己的错误类型，实现
  `Display + std::error::Error`；不靠字符串匹配判错。
  FFI 面另有稳定 `i32` 错误码（只追加、永不重排）。
- **无 IO / 无时钟**（`wc-storage` 文件实现除外）：时间戳由调用方以
  参数注入（`now` / `at`），保证确定性与可测性；宿主层负责真实时钟、
  传输与持久化。
- **版本**：workspace 统一 `0.1.0`、edition 2021、`rust-version` 1.87、
  Apache-2.0。0.x 阶段不承诺 semver 稳定；拉回前必须定版策略
  （见剩余清单「接口」面）。
- **线格式只追加**：已发布的数值编码（协议消息类型、FFI 枚举值、
  错误码）只许追加新值，禁止重排或复用；改格式必须升版本号并保留
  旧版解码或明确拒绝。

## 各 crate 公开面要点

### wc-task-core
`transition(kind, from, action) -> Option<State>`、`is_terminal`、
`Kind`（Work/Review/Pack）、`State`、`Task` 与结构化
`TransitionError` / `StateParseError`。转移表与
`contracts/transitions.json` v1 逐行对应，是全仓状态语义的唯一真源；
其他 crate 只映射、不重实现。

### wc-task-server
`TaskService` 内存台账：`start_task`（频道级幂等）、领单与租约续期
（heartbeat / report_progress / 重领）、`submit_result`（work/review/
pack 误用守卫）、`release_task` / `decide_task` / `withdraw_task` /
`reopen_task` / `update_task`、租约清扫（过期回 queued、预留清除、
pack 超时）、fencing（`expected_version` 先于 `attempt_id` 校验，
epoch 级幂等命名空间）。无网络、无持久化：宿主把自己的传输与存储
映射到本服务。公开类型量为全仓最大，拉回前需做 API 收窄审查。

### wc-channel
`MentionSignal` / `WakeEvent` / `Presence`、`DedupKey`
（channel_id + message_id + seat_id）与 `DedupLedger` 幂等裁定、
`ChannelSequence` / `SequenceTracker`（频道内单调序号、跨频道隔离）、
`MemberSet`（加入/离开与 mention 目标校验）、`SignalError`。
只表达零额度信令语义，不做传输、不唤模型。

### wc-audit
`AuditLog::append`（自动填 seq/prev_hash/hash）、`verify`
（报首个坏 seq）、检查点、WCA1 字节编解码（`to_bytes`/`from_bytes`）。
哈希为 FNV-1a 64 位，字段长度前缀防边界歧义；非密码学，见架构文档
安全边界。持久化与 `at` 语义归调用方。

### wc-hand
决策引擎 + `Executor` trait（壳注入真实 tap/type/open）、审批门、
急停闩、命令校验与超时、审计落账（长度+头哈希锚点防删尾）。
审计校验失败即动作失败（fail-closed）。不做任何设备 IO。
`*_with_audit_sink` 变体在每次审计追加后回调宿主持久化
（`AuditSink`）：`hand_allowed` 先落盘才执行，sink 失败在
执行前中止；sink 错误是 ambiguous（可能已落盘），重试前
必须 restore/reopen，悬空 `hand_allowed` 的命令 id 保持拒绝。

### wc-runtime
真实 IO 层：协议帧流（损坏字节 resync）、`PersistentAudit`、
`PersistentTaskService`（`WCT1` 双槽）、`ChannelInbox`
（`WCD2` 双槽 + `WCD1` 迁移）、`PersistentHand`（hand 审计+
锚点+急停闩一体的 `WCH1` 双槽记录，generation 仲裁、旧槽
审计须为新槽前缀、等代分歧/双坏 fail-closed、部分写 poison
待 reopen、急停在 poison 时仍闩锁并重试落盘）、`WCM1`
mention 编解码与 `Signal` 帧信令、`PersistentGateway`
（网关配置+用户规则+订阅组健康/游标一体的 `WCG1` 双槽记录，
变更先落盘后可见、等代分歧/双坏 fail-closed、部分写 poison
待 reopen 且 poison 时拒绝 decide）。单写者宿主前提不变；
真机/真执行器/真实出站 NOT_RUN。

### wc-storage
`Store` trait + `MemoryStore` + `FileStore`（临时文件 + fsync +
rename 原子替换）；键与命名空间校验并 hex 编码防路径穿越；
`StorageError` 结构化。无加密、无配额、无迁移工具。

### wc-gateway
规则引擎：用户规则（后缀匹配、后加覆盖先加）> 内置广告拦截 >
内置国外域名 > 内置国内域名 > 兜底直连；`subscription` 子模块做
节点选择/健康/故障转移，`validation` 子模块做规则与节点配置校验。
纯决策，不发真实网络请求，不解析真实订阅拉取。持久化与重启
恢复在 `wc-runtime` 的 `PersistentGateway`（`WCG1` 双槽）；
`SubscriptionGroup::restore` / `HealthState::restore` 为其
再水合入口，结构不一致（健康与节点数不符、游标/上次选中越界、
阈值为零）明确拒绝。

### wc-protocol
帧格式（大端）：magic `"WC"` 2B + version 1B（现 1）+ message type 1B +
payload length u32 + payload + CRC32(IEEE) 4B（覆盖帧头+payload）。
编解码区分 Incomplete（可续读）与 Corrupt（拒绝）；有最大帧长上限。
消息类型只追加（Hello=1 … Error=6、Signal=7，旧端对新类型
明确报未知、不误读）。`Signal` 载荷语义已定版：u64 LE 频道
序号（非零）+ `WCM1` mention 记录，编解码在 `wc-runtime`
（`encode_mention_frame` / `decode_mention_frame`，序号频道
恒等于 mention 频道，错类型/损坏载荷为结构化错误）；其余
消息类型的业务载荷编码仍是接口剩余项。

### wc-bindings（FFI 面）
UniFFI 导出：`CoreHandle` 对象（`new` / `handle_id` / `state` /
`is_closed` / `close` / `health_check` /
`echo_task_state_checked` / `validate_task_transition` /
`is_terminal_task_state`，Mutex 串行化生命周期，二次 close 与
close 后使用返回结构化错误）、`TaskState` / `TaskKind` /
`HandleState` / `BindingErrorCode` 枚举（稳定 i32，只追加）、
`BindingError`（`code()` / `code_i32()`）。
`validate_task_transition` 委托 `wc-task-core`，只校验不变更。
`crate-type = ["cdylib", "staticlib", "rlib"]`；`bindgen` feature
默认关，开启后用 `uniffi-bindgen` 从库文件生成 Kotlin
（`com.wherevercode.bindings`）/ Swift（`WhereverCodeBindings`）绑定，
脚本 `crates/wc-bindings/scripts/generate-bindings.sh`。
现状：仅任务状态一小片核心面过 FFI；channel/audit/hand/gateway/
storage/task-server 均未导出；异步与生命周期探针未完成；
Android/iOS 壳均未链接，生成绑定未在真机加载——**NOT_RUN**。

### wc-integration-tests
无生产 API；`tests/cross_crate.rs` 做跨 crate 组合验证，
`tests/gateway_chain.rs` 覆盖 gateway 决策 -> `PersistentGateway`
落盘 -> 重启恢复链（`wc-gateway` 与 `wc-runtime` 依赖已补齐）。

## 兼容与变更纪律

1. 改公开签名、错误变体、线格式数值前，先查金标与契约：
   `wc-protocol` / `wc-audit` 金标、`contracts/transitions.json`、
   FFI 数值表，任一被打破必须在同一变更里说明迁移方式。
2. 内部模块拆分不得改变 `pub use` 公开路径；拆分型变更须证明
   公开导出与生成绑定不变。
3. 新错误变体只追加；旧变体语义不改。调用方对错误做穷举匹配时，
   新增变体是破坏性变更，0.x 阶段靠审查把关，定版后靠 semver。
4. 文档与代码同变更：改 API 必须同 PR 更新 crate README 与本文；
   `cargo doc` 警告即红（CI `-D warnings`）。

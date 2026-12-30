# 迁移与拉回计划

> **2026-12-31 owner批准拉回**：workspace已拉回主仓`rust/`（源rust-lab main `0c681ca5`）。真机验收仍NOT_RUN、双跑未开始；下文拉回门为历史口径，真机/双跑门在接壳前继续有效。

**历史默认门：未 100% 不拉回；2026-12-31 owner豁免批准本次提前拉回，不代表100%门满足，真机与双跑门仍未通过。** Rust 全部工作只在
`huaerdaidai-gif/wherevercode-rust-lab` 沙盒内推进；主仓
`wherevercode-agent` 在拉回门全部通过前不引入任何 Rust 代码、
不混编、不双跑。100% 的口径见
[remaining-checklist.md](remaining-checklist.md)。

## 为什么不提前拉回

- 现状是纯逻辑层：无运行时宿主、无壳链接、无真机证据。提前拉回
  只会把未证明的 FFI 形态与未定版 API 冻进主仓，之后每处修正
  都要双仓同步。
- 主仓是 Funk 的日常生产工具；沙盒的价值就是失败不污染主线。
  模块先在沙盒证明自己，再谈毕业。

## 拉回前置门（全部满足才可启动拉回）

1. **完成度 100%**：剩余清单十个面（模块化 / 接口 / 运行时 / 金标 /
   fuzz / 性能 / 审计 / FFI / 交叉编译 / 真机）全部清零，
   百分比按清单权重算满，不许以「基本完成」替代。
2. **外部审查 APPROVE 落账**：拉回候选头经外部审查席正式
   APPROVE（审查单 verdict 原文可查），同头 CI 全绿；
   未审、打回、审查未落账一律停在沙盒分支。
3. **owner 批准**：Funk 明确批准拉回的范围与顺序；批准前不做
   任何主仓侧准备性改动。
4. **真机证据**：Android 与 iOS 两端壳链接 Rust 库后在真机跑通
   约定验收项（见剩余清单「真机」面），NOT_RUN 项清零或经
   owner 明确豁免并记录。
5. **数据迁移方案**：凡触及数据、令牌、配对、频道历史、Agent
   身份的模块，必须有无损迁移 + 回滚方案并演练过，否则不启动
   该模块拉回。

## 拉回顺序（建议，owner 定案为准）

按「无状态纯逻辑先行、有状态与身份最后」排：

1. `wc-protocol` + `wc-task-core`：线格式与状态机，金标/契约已锁，
   先以影子校验方式接入（只校验、不裁决），与旧实现差分对账。
2. `wc-audit` + `wc-channel` + `wc-gateway`：纯决策层，差分测试
   对旧实现逐例比对后切裁决权。
3. `wc-storage` + `wc-hand`：带 IO 与设备决策，需真机验收与
   急停/恢复演练后接入。
4. `wc-task-server`：服务层替换需 API/DB 兼容、无损迁移与回滚
   演练，是最重的一步，单独排期。
5. `wc-bindings` 随各模块 FFI 面扩大同步进壳；壳保持薄，
   业务规则不回流壳层。

目标形态：主仓内独立 Rust workspace（如 `rust/` 目录），薄壳经
FFI 绑定；不把 crate 散进主仓各处。拉回本身也走分支 + 外部审查
APPROVE + 合并门，不直推主仓 main。

## 双跑与差分

- 每模块切裁决权前先双跑：旧实现裁决、Rust 实现影子计算，
  结果逐例对账；不一致即停切、先查根因，不许带病切换。
- 金标向量与契约 fixtures 是差分的共同输入；生产语义变更先改
  契约与金标，再改两边实现。
- 双跑期设明确退出条件（对账零差异的样本量与时长），达标即拆
  旧实现，不长期双维护。

## 回滚

- 每步拉回保持可回滚：切换开关在壳/宿主层，Rust 路径可一键
  切回旧实现；数据格式变更必须向后可读或有逆迁移。
- 回滚演练在切换前做，不在事故后补。

## 发布准备（拉回前在沙盒内完成）

- 版本策略定版：workspace 版本号规则、FFI 数值表冻结清单、
  线协议版本协商与旧版拒绝策略。
- 交叉编译矩阵：Android 各 ABI cdylib、iOS device+simulator
  staticlib/XCFramework，CI 产工件并记录体积。
- 发布工件：绑定生成脚本、壳接入说明、CHANGELOG 从拉回点起记。
- 许可证与公开材料审查：Apache-2.0、无私有数据、无令牌、
  无第三方功能源码复用（只用库依赖）。

## WCS 信封迁移核实结论（2026-12-30 收尾核实）

迁移本体（`77c4f6fa`）已是 rust main 祖先，本节只记录对现行
`crates/wc-storage/src/migrate.rs` 与
`crates/wc-integration-tests/tests/migration.rs` 的覆盖核实与补齐，
不重做迁移。信封格式：`WCS1` 魔数（尾数字为版本）+ u64 LE
载荷长度 + u64 LE FNV-1a 校验（覆盖魔数/长度/载荷）+ 原始载荷
逐字节存放，头部共 20 字节；FNV 只防意外损坏，不防能重算校验的
攻击者。

| 核实项 | 结论 | 证据（测试） |
|---|---|---|
| WCS+数字历史 raw | `WCS<digit>` 前缀为保留前缀；历史 raw 撞前缀（如 `WCS1…`/`WCS7…` 二进制）不猜测、不吞没 | `reserved_prefix_legacy_value_fails_closed_unmarked`、`marked_reserved_prefix_legacy_values_migrate_and_roll_back_losslessly`、集成 `marked_conflict_and_unmarked_fail_closed_survive_reopen` |
| 显式标记 | 仅操作者显式点名 `legacy_keys` 才按历史 raw 包裹；标记是调用方断言，绝不由解码失败推断；标记缺席键为 no-op，标记写错名真实冲突仍 fail-closed | `marking_other_keys_does_not_swallow_corrupt_or_unknown_envelopes`、`absent_marked_key_is_ignored_but_a_typo_still_fails_closed` |
| 未标记冲突 fail-closed | 未标记的损坏/未知版本信封在任何写入前整单中止并点名键；版本化读同样报错不回 raw | `corrupt_envelope_aborts_before_any_write`、`unsupported_version_is_not_migrated_or_rolled_back`、`decode_rejects_every_corruption_shape` |
| 逐字节恢复幂等 | 迁移/回滚重跑均为 no-op 且不改字节；中断（写入失败/读回校验失败）后同标记续跑不双包，回滚逐字节还原含空值与二进制 | `migrate_mixed_namespace_is_lossless_and_idempotent`、`rollback_restores_exact_legacy_bytes`、`interrupted_migration_resumes_without_double_wrap`、`interrupted_rollback_resumes_byte_exact`、`read_back_mismatch_is_reported_and_resumable` |
| 混合槽 | raw/已信封/标记冲突同命名空间可读（`get_versioned`）、可迁、可回滚，落盘重开后仍成立；审计金标 raw（WCA1）跨 crate 无损 | `marked_reserved_prefix_legacy_values_migrate_and_roll_back_losslessly`、`file_store_migration_survives_reopen`、集成 `legacy_audit_bytes_migrate_reopen_and_roll_back_losslessly` |

操作口径：先无标记跑迁移，失败点名的键经带外核实确为历史 raw
后，用 `migrate_namespace_marking_legacy` 点名重跑；回滚用同一
标记名单。迁移/回滚为两阶段（先全量校验、后逐个写入读回），
对并发写入不事务，执行前须静默该命名空间。未迁移的标记 raw 值
经 `get_versioned` 仍 fail-closed，须先完成标记迁移再读。真机
NOT_RUN；拉回门与顺序仍以上文为准，本节不构成拉回批准。

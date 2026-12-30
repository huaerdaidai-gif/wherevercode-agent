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


## Pullback manifest (250 payload files, SHA-256)

Changed files are exactly 250; this manifest is embedded here instead of a separate file. The line for this document itself is omitted to avoid self-reference; all other 249 payload files are listed. Verify against source rust-lab main 0c681ca563627687fd25031b6eb9ef8f17498201 blobs.

```
ca7223c9847dbbfcb721236819df5bdf73e091b037b9b76d24d09d1b6788ee63  .github/workflows/rust-cross-compile.yml
6c17eab7ae68f1d1011803caf91b88f5f9c2e96d9bf5359eb9b7aa1f04a99b9b  .github/workflows/rust.yml
1dd4058631be8b38723990dfc132999b2fc9c1e66c7426e1138b5f4cb1dc80f2  rust/.cargo/audit.toml
44c92e3a70ad3307b7056871c2bdb096d8bfa9373f5bf06a79bb6324a20ff2fb  rust/.gitignore
d58179378bea292d6d7c7004d7c4b6f393f3da468ff101366744574e9b9346af  rust/Cargo.lock
ba16a4bb6e7093dcf7538396840f625e54a3c4f78a1f6f615b5ffe5f54cea9a4  rust/Cargo.toml
46400b6fbb306204d34ba6146101a868477da387073f0a5677f3e2b27cc1c895  rust/LICENSE
a6653c8350942bb5b9129d7ed4249d10fffb92def46bd1df403f99944b9ae4b6  rust/README.md
ae9ab40dd16cc4386698cce0b6a19538a38e1933283eab105ea1c2002ca9cf75  rust/WhereverCodeWorker/Info.plist
e9e47f52784650dae8ec6d4f87b3f6d5d1b304e5b5d3a1c27629ec6feea21e86  rust/WhereverCodeWorker/WhereverCodeWorker.xcodeproj/project.pbxproj
79415397e5841f344fb8cda2f86dd41129d14c6afa30457658fc7807a47ab137  rust/WhereverCodeWorker/WhereverCodeWorkerApp.swift
3d044a2e78f9564df6b454ab0800cbffcecd3ce9778f112b4e37f46727a6143b  rust/contracts/CONTRACT_HASHES.txt
2ff1372d8223a35fad0515523f4586790361fae6044a7369c33327ca784f5679  rust/contracts/spec.md
472e9eab4bd91eeb972bab8a595e77c1c43025cd0a64a3d7738e11890da7d82e  rust/contracts/transitions.json
d5cb861c42a02bd3097e6c19e8436cd238dd0eafe2d27b42ec4e27a0783090ed  rust/crates/wc-audit/Cargo.toml
14092645d520d2533394afb1664c64bed27603c8556c0b30303f0a7db7b4a92e  rust/crates/wc-audit/README.md
c9eb9181aca1ab08d39e77840508d53415c866dfd61ec7ece80d22ad081cdd42  rust/crates/wc-audit/src/checkpoint.rs
1286b734cb687c1f6c8b9dbdae36c9f7ff1447acfd94813635a33c15658ca04b  rust/crates/wc-audit/src/codec.rs
6416c22c57943bfa9fcb75052d5942e5d2b4fb0cab7dfd0fa067d26f2549269b  rust/crates/wc-audit/src/entry.rs
db368607eec1c37396c30a36a37bdfe030098bc530df6db670f328a952b25998  rust/crates/wc-audit/src/hash.rs
898324a64126e394933f379130195952e5281d17adf70d64414dbf9825fb6e9e  rust/crates/wc-audit/src/lib.rs
378b2596cdd71941ca2ca8588ef84e3509713e1b1ae325b325ebf104856d3563  rust/crates/wc-audit/src/log.rs
430085aab7897ee33db3f8e85e8979d5de8c4ecac5025ab98abf3f7f8835a479  rust/crates/wc-audit/src/tests.rs
5dfd670bfbdf49c0350833ad618c18d311887fd1ffa3e08e95ad38637017c1ac  rust/crates/wc-audit/tests/golden.rs
37a0daef4bd295ca9905e9656cbd71f04bc1353461d97481fc5f5d001ad5942f  rust/crates/wc-audit/tests/property.rs
d6c42c61fc6d6ebb1436331dcaac25734673c60c4e978d61c024cd3699fca11f  rust/crates/wc-bench/Cargo.toml
e9e3fb7b0123595208cc9eea10b4fa2ab3b71c39c86492f99453862588e00eb4  rust/crates/wc-bench/README.md
1e0fa76b0b030ad4ba80003cc899bcf323276772318aedc396cb4eabae01f214  rust/crates/wc-bench/src/lib.rs
3383d137a4076700f946de299840a4002c7fee2400faf9f23bc57be6e7065d9f  rust/crates/wc-bench/src/main.rs
d5e4e9be6143836d589988234c4da7c46ada2af1372218ba05a30300a91a706a  rust/crates/wc-bindings/Cargo.toml
8ddf051884d5a5aaa62873096b0065816c48fb388e15a020930d79dd58ec4fc7  rust/crates/wc-bindings/README.md
2ee10f2422774eb491867976ec43a3ea7db156fb6d8d59510a971333940a1ed5  rust/crates/wc-bindings/examples/shell/android/CoreHandleSmoke.kt
032f01e3e5b3963bb754c7f7bf24197c93fe5c73ad44a3c9b9464700db786c1e  rust/crates/wc-bindings/examples/shell/ios/CoreHandleSmoke.swift
6fa71e0e4c2c35701a6066b77e48b3318cbaff531c12ff29482b5455a4a570dd  rust/crates/wc-bindings/scripts/check-artifact-symbols.sh
4b0f0d41801d868715e791707c4c13de7e6d923e57928663223de536ef39b88e  rust/crates/wc-bindings/scripts/check-bindings-consistency.sh
be535c334375283a29c1554b76b1633d29c4b867a1ec24cb291965ff9dd9ee4e  rust/crates/wc-bindings/scripts/generate-bindings.sh
069d17e3785fa8d08a5580a053ab50f72ffca9ea915813d6c92207f51c34844b  rust/crates/wc-bindings/src/bin/uniffi-bindgen.rs
8c6ebdb538c1dc655be4f9dfc369722e3f7b7cb8cb1829b7861f92d848626d6a  rust/crates/wc-bindings/src/error.rs
70ed76aa3ab3eb2747b17ec3bb6d3f05d9a0c40c23b5e5e1d598f29e32163fee  rust/crates/wc-bindings/src/handle.rs
209c2a3fd7b276bf498b66ccc7737beb546cd2a928bb8e2da35ca4ba7d017128  rust/crates/wc-bindings/src/lib.rs
4fa50443a34625096a9ac6a50db64d9c79239577f04008a5870593eba900ca2d  rust/crates/wc-bindings/src/task.rs
77cefaed0fd7df2f15de669a18310446d0c5110aa9edba0baf944caef2f2911d  rust/crates/wc-bindings/src/tests.rs
a9dad0b9ffb0a483f59e09e5742f12359164ea576c6c5be41e58cc7dddb1e8db  rust/crates/wc-bindings/tests/core_surface.rs
08919c921ee808a59747cd6660e432669c40d3eb867c64fdaa70852109a12eff  rust/crates/wc-bindings/tests/ffi_contract.rs
538a363c80a2ada245aec31638a761951df4d14e325d9887cf19b648155ce2bc  rust/crates/wc-bindings/tests/shell_examples.rs
15ca8a7f053473b337ec226ac184a0f128286e3cff6d03b6254e6916f65b9286  rust/crates/wc-bindings/tests/shell_smoke.rs
bdd375af078164a97332833d3dc1e46bffab6c1c91547a477d576655ed6b6117  rust/crates/wc-bindings/uniffi.toml
7aa77d6854f343122db43907ba22b958dce96a06b595759e5bfd9427ac7ed716  rust/crates/wc-channel/Cargo.toml
6cec1fb251f25b4089d72fd46cde667a992a374989e1863d07490a61042b7145  rust/crates/wc-channel/README.md
3ba59d6bbf8015328794e666815af8d411c869ba5b44ff171e88668b7465d5c9  rust/crates/wc-channel/benches/perf.rs
2ffeee49573809b7a685b86b1b346f4d32c22e1eb1aa4992c7e2331a7bf40227  rust/crates/wc-channel/src/dedup.rs
9c66ee12765e3b0b73ae32221ae54d3c20fa9c991e3d1d2b9ca221e998d70eff  rust/crates/wc-channel/src/error.rs
4a2ff9e7871b56d5227e263b7b68b43422668b7f62daa3a6a832729f748b889c  rust/crates/wc-channel/src/id.rs
085a7861efbeadd1f73572c340421cb513259d13a9c2f2c6d6f986ab9b339024  rust/crates/wc-channel/src/lib.rs
32a74a6ae25a2b7c4bec459b2405a8db6f9886610bb5d802d846889dcf8767a8  rust/crates/wc-channel/src/member.rs
809095dde3e8f82f4e9b0ada811a9a4f5e0c3209a679ef86209c1d1fe57bac7f  rust/crates/wc-channel/src/sequence.rs
1ba33616fe6fc68de9f0ce71e8e9b3b2d534762f38928d32bbfd20c2799b26e3  rust/crates/wc-channel/src/signal.rs
83c0c1d82fe424c9157bf4737814da15a65a77ea8af6bd88329cb67fb9a47f48  rust/crates/wc-channel/src/tests.rs
4c259be3363bf731ce03d21a52cdbd8896bc64a892faa19fbaa8fb51c0455ae2  rust/crates/wc-channel/tests/fuzz_property.rs
cdb7546bc2e37b09135809c5a2244ae872062d4d329ce16567c30f11b9544082  rust/crates/wc-channel/tests/property.rs
33642f153319472ed04922b6ee0e5d3c5a83585e672bebf5295793250b6829f0  rust/crates/wc-fuzz/Cargo.toml
9387203e63397a7ed8314e5fb14b485e07f5aa8660ba37cd3d91d3bd6fb87083  rust/crates/wc-fuzz/README.md
806bdb986f3b41bde86b20bf8b0edc4da30a3c1f91fe297f1aa54cc9df3e686d  rust/crates/wc-fuzz/corpus/audit-log--empty.hex
46dfd4fb6186a2389d783870a292877cef90a10d58dccafd17c3a290e225049d  rust/crates/wc-fuzz/corpus/audit-log--future-version.hex
593d312fbee61431842360aacabcf9da042ef35cac1ce8ff3e7df0ba4fab393a  rust/crates/wc-fuzz/corpus/audit-log--huge-count.hex
cb4c7fd9719c67c4d7980443c68d0ee7d5842f076cf2c97e3a9aa2c38f56dcc0  rust/crates/wc-fuzz/corpus/audit-log--malformed-bad-magic.hex
a9f282695f975d695daa304254deee0ff3c6fce0ff60e77bd0a3e88df7a78c1e  rust/crates/wc-fuzz/corpus/audit-log--malformed-trailing-count.hex
3b88287e362904b8561e3b27db00d9029336baa15c13febb092179f139d002ab  rust/crates/wc-fuzz/corpus/audit-log--oversized-trailing.hex
123b398d94646ae1ba4459429cf8aa993fbc7d4b9edeba50e13360bb679561ad  rust/crates/wc-fuzz/corpus/audit-log--truncated-magic.hex
9f0443999e9833efd232dee135928979459e0ab939819caff094d98dd7aa7e06  rust/crates/wc-fuzz/corpus/frame-stream--future-version-frame.hex
f6263e5506628b7a4a0a1b1b27fb38cf93fb38e05d58c9acb41393734c637479  rust/crates/wc-fuzz/corpus/frame-stream--garbage-between.hex
6673c676163004efd0333aea4c88e47b549a732c7375a0cbf0da1ee05eabd9b7  rust/crates/wc-fuzz/corpus/frame-stream--malformed-bad-checksum-between.hex
9e9db454e2ef52d45c8db6b726ba561fd695d6c2b915099eec921e88eea6ce8e  rust/crates/wc-fuzz/corpus/frame-stream--malformed-only-garbage.hex
5c6fdbc789b3f2e23e2da6d3bdb9082625c93b6294999de345059b7cbd4ed3b1  rust/crates/wc-fuzz/corpus/frame-stream--oversized-many-frames.hex
5625ad0db6651ed4bdc1bd2b17114a6dc26b9635960e44eb405c43a04f5423c8  rust/crates/wc-fuzz/corpus/frame-stream--truncated-header-only.hex
702ac45df0f6b8c7eeda932a6183f0a7e47355e66d77daf18ecc008903ff2c8d  rust/crates/wc-fuzz/corpus/frame-stream--truncated-tail.hex
ed3fad48991eb44c25b718b88224d3f4f4ee18c3f412b8c940238c7b6872428c  rust/crates/wc-fuzz/corpus/gateway-record--future-version.hex
502473966cfd8bd6dd7d246aebc7cc901035934e96f6ee8ff7a6c6d64d2930d4  rust/crates/wc-fuzz/corpus/gateway-record--malformed-bad-checksum.hex
0468544f8e61cfcb74939aa1384c98f48471d6c1e8db9084bf5f600ad7be5cf6  rust/crates/wc-fuzz/corpus/gateway-record--malformed-bad-magic.hex
2e23aa38732ea7b6259d0ae95cb23128a09ecc9017e33ac9300591534333976c  rust/crates/wc-fuzz/corpus/gateway-record--oversized-trailing.hex
c882b3e335bc0cffd2b54e2e101a53ae4f1bda5ed7c84793c8a63fd94cfc82dc  rust/crates/wc-fuzz/corpus/gateway-record--reject.hex
55d40a91ba1fed02b5ab7af4c88f5ed3d3e707ce470fc7764fa0c434425f6e31  rust/crates/wc-fuzz/corpus/gateway-record--truncated-record.hex
c21d7c5309166f8e41d1c8d69f97dc75b992edce6b0497eb1b3a36c7e54054de  rust/crates/wc-fuzz/corpus/hand-record--future-version.hex
cf82d3bf29bdff43cadc1e48864b1efb9e5c6f22637d2f512775464528c77bed  rust/crates/wc-fuzz/corpus/hand-record--malformed-bad-checksum.hex
7dfd6f48e8cab264829364972d76948e7c701ac35a13df08ac49948cc2c3b6ce  rust/crates/wc-fuzz/corpus/hand-record--malformed-bad-magic.hex
48630c7ede92fa23ab0bc0b32066650ef4eb1d9bee84ae8538f4245b90be1317  rust/crates/wc-fuzz/corpus/hand-record--oversized-trailing.hex
6c15f7c9d84cf738a189e5a854f4c2600940b7dd3156d0b0b0dffa5f72e29cad  rust/crates/wc-fuzz/corpus/hand-record--stopped.hex
e7f13c8dd0e1e7434c8931cabbf33e9003572cc2b24cff36393dc577e2a5f589  rust/crates/wc-fuzz/corpus/hand-record--truncated-record.hex
d9982141c04a0f910f676b424e5906eebaaad3782aa54618ef77417696ac85fd  rust/crates/wc-fuzz/corpus/mention--future-version.hex
38d2327824d5dc3c229f0f0ea55f3d84f920fd5afe110a0699204794a201d095  rust/crates/wc-fuzz/corpus/mention--malformed-bad-magic.hex
ac8aba5ff55ccd79beceb4d1514ba8a6096a790cbdf3eae20494158e87ab3ebf  rust/crates/wc-fuzz/corpus/mention--malformed-huge-count.hex
57562b7d9d7bbdf8785333e79652a137dc5c39dbf106a1e2d682b738abe54a42  rust/crates/wc-fuzz/corpus/mention--one-target.hex
a64ad1876332f57a72932d99fd3bfb6ef8a7c9ccf5584930cdb19a8e8000ef39  rust/crates/wc-fuzz/corpus/mention--oversized-trailing.hex
f884613672d7d1f21f33b339cecc054083b21c39d0c7f51a708614296e1a483d  rust/crates/wc-fuzz/corpus/mention--truncated-target.hex
e5451de46d6ed9e95bcff23f81a8ff2d92fbe7ba3463055c1c561ec229a8bb91  rust/crates/wc-fuzz/corpus/protocol-frame--future-version.hex
3a4b044e3b41d16e40912b16d6b6d03572b247f89061287ce50ada4e000878c1  rust/crates/wc-fuzz/corpus/protocol-frame--huge-length.hex
b02da7aecbaba14b5aa6056006dedb5e1c836a03509a6c9d5968cfd1902f2134  rust/crates/wc-fuzz/corpus/protocol-frame--malformed-bad-checksum.hex
9032c5a6b60e819ff1cecf560d5d2c66f1ab585ed0e91c4ccb3fd5da70115fbb  rust/crates/wc-fuzz/corpus/protocol-frame--malformed-bad-magic.hex
f4f30e0120ea0c03ff8f458dd9081a34aa4bd5b50793d205e4b78d377a60d424  rust/crates/wc-fuzz/corpus/protocol-frame--oversized-trailing.hex
107374d8a983a532c9bbdb9ed7a45f252357801ac4efd367167aa0bfb69c5c6f  rust/crates/wc-fuzz/corpus/protocol-frame--task-dispatch.hex
941f32bbe77a02ef34ad37e4d16c32ae1eb0940c6c0ba69a2b046db2dd078287  rust/crates/wc-fuzz/corpus/protocol-frame--truncated-header.hex
3f5f40e297fcf3104da3bc85b3ce68c2762fb63e03d4d61a235cd02f817f25a4  rust/crates/wc-fuzz/corpus/signal-frame--future-version-mention.hex
016874f57bc51d8628b56a4a59425fb196dafa8d8298e9cf802548111a5e5f8f  rust/crates/wc-fuzz/corpus/signal-frame--malformed-bad-checksum.hex
503a9fdc82b6d952ec400e91886bb206c1e9e2e6df0fe5dc03eb80e1b2a06031  rust/crates/wc-fuzz/corpus/signal-frame--malformed-bad-magic.hex
f5ca5160525811d136f7b0cec6322a4ace77c42f14a67fa6fda5ef6994780d8b  rust/crates/wc-fuzz/corpus/signal-frame--mention.hex
ffac76ba21cb4effee1fb43980b6aae090902aa3ff5fabfd85a6cbb4a34aba69  rust/crates/wc-fuzz/corpus/signal-frame--oversized-trailing.hex
457de1f01b062f84aec9349216b8657120cc73c7ab29dc6e50df03025dbba7c6  rust/crates/wc-fuzz/corpus/signal-frame--truncated-payload.hex
a84d5fb6341c8a80f65b29e202461dbe0a34213580685352d4b63068b9b3f600  rust/crates/wc-fuzz/corpus/storage-envelope--empty.hex
a0fa9be9707cfdefa6d5d38764e571f6acb404554516af23e13e4d2e74091bd7  rust/crates/wc-fuzz/corpus/storage-envelope--future-version.hex
79b4a09ef871868dc062de13091fd435a35fccb7295842a4e32f6bba30e4e2e3  rust/crates/wc-fuzz/corpus/storage-envelope--hello.hex
1ac0852d7181b7ca7f16201e26a57a24dcabd80e8edda6269edb809b3d7d50ef  rust/crates/wc-fuzz/corpus/storage-envelope--malformed-bad-checksum.hex
c66bf13bd4c8b9dfab592681f9d19663fd69fb80ef06e2a3b86822884a3e22a3  rust/crates/wc-fuzz/corpus/storage-envelope--malformed-bad-magic.hex
d3af83eae48e50daeebf08aeabdfba33f6eda506280da7bdb12e773f3e318878  rust/crates/wc-fuzz/corpus/storage-envelope--oversized-trailing.hex
4a4eaaf30d2779d839867260ea04dbfac1534a771359f5de4a17553a0bef3520  rust/crates/wc-fuzz/corpus/storage-envelope--truncated-payload.hex
d6ae5fdc09619b0398e9773838760cabad8d58f0514785a6c8f81765bdd3f290  rust/crates/wc-fuzz/corpus/task-snapshot--empty.hex
6d41816f1616c330ad0dd5ec888b1ef3d5ddb105713fad73230fdec9db8a3d08  rust/crates/wc-fuzz/corpus/task-snapshot--future-version.hex
5091264cbcf822b69df57d091c07a659cc5d714cb8f8cdb8904330e596d1bcef  rust/crates/wc-fuzz/corpus/task-snapshot--malformed-bad-checksum.hex
eeb6d1255ce5d140010cdfc78e6adbe8dde728cc60aa24eb5e11c046d8a6b3be  rust/crates/wc-fuzz/corpus/task-snapshot--malformed-bad-magic.hex
29a09c9a5b28eeef88ced80b79ba63479526390ae4c1e7da3b76c3a63ddb4abb  rust/crates/wc-fuzz/corpus/task-snapshot--oversized-trailing.hex
23554e0e64d34c2c2514fc622eea16753f788574b852c4cae55001593201be47  rust/crates/wc-fuzz/corpus/task-snapshot--truncated-header.hex
d66c6f7ab2e9fcef04c2a9f628bf0abfc9c2d2b2928a10fa1f8db81fef5e805d  rust/crates/wc-fuzz/src/lib.rs
b203b16fa0fc25dc7c94cdae95646b2dac124d0e4e34b653e0972d53cac6c826  rust/crates/wc-fuzz/src/main.rs
2f3bacc7d74b5e098b2f8a2f854a3fa0000cc02c3a756d9d7ee3f77b3cd0b18a  rust/crates/wc-fuzz/tests/harness.rs
fe6a5b054737267a67808c8a19abc920cb0ec35125de1595ff739843462c04f9  rust/crates/wc-gateway/Cargo.toml
d393c34469f2899ef99541bb66c72fe71f5df9678df59553910f24a283f6bd4d  rust/crates/wc-gateway/README.md
48176df411122f1eb5be6fa9bd03c2eda6748ccdb7046c4dc715b713343b3829  rust/crates/wc-gateway/src/builtin.rs
71c8f91d70d37e70409ef429a175e30799c998b37b77eb6f650d3431d1028fa4  rust/crates/wc-gateway/src/config.rs
bbb595152965e643bb8e429a0c5b4af972a8d3432c9a56f42d62958a680ad1a0  rust/crates/wc-gateway/src/decision.rs
e66ffc8333c11b554b83e6b9cf09613094e9fe945fb59ea8113b80c083349149  rust/crates/wc-gateway/src/engine.rs
a6faa801f971b09b61297256c0d9bbb3a7339f8aa28f497ee095f3d5ce5b519e  rust/crates/wc-gateway/src/lib.rs
7418ab4759680e7ba3a4877099dd2c9b37126ed1c0b98f1e19c5db915e79b9f3  rust/crates/wc-gateway/src/rule.rs
0a884a04f6eaa1daa2d4ac46f4ed6a08afb7233491d4f49b8a2fe3b2dde1cf83  rust/crates/wc-gateway/src/subscription/group.rs
0c6b165f305e311d0c0790290556257667073c15bf7720fd6be7f3567f9593d7  rust/crates/wc-gateway/src/subscription/health.rs
6857010992a4ecc29d61d6f5fdb448cc8ded003cb3e7c9d04d4d77a00f8b92d1  rust/crates/wc-gateway/src/subscription/mod.rs
c257d8cfcd1583964405d728da50209b6f2826c0113331490240ec6e676069bf  rust/crates/wc-gateway/src/subscription/node.rs
894ba6a50c44e5541ab1de4485bf9de41b37d3fb1b1b5d1a6704f817b36a6f6c  rust/crates/wc-gateway/src/subscription/selection.rs
2c2ccb870db312c79b6a0686f85677507e20d257102a5468f90973f03d79dbcc  rust/crates/wc-gateway/src/subscription/validate.rs
2496decc66dc3d693c3d0fb4ddb44324bbfac8315dd771239f392c4d1060d28c  rust/crates/wc-gateway/src/suffix.rs
f994fd5c4e0830e8716fccdead1a1d73fcc2e91ee25f004b867c9d5f5768adca  rust/crates/wc-gateway/src/table.rs
8e02c696d9315f46e8aa808b36d48f0be1081849f3343112340521cad1e63bc1  rust/crates/wc-gateway/src/validation/error.rs
4428ad019dbdd54d63cd97c6a06192ff45f8d4f7ca185d5458dcef2519ff861e  rust/crates/wc-gateway/src/validation/mod.rs
198f5a527ed108875a6850bd0b2b50584bd5478a98b7cca0e3c2a11ee5d35542  rust/crates/wc-gateway/src/validation/rule.rs
4ebcc15264c909e4e95833713ccff9d431d85b9aefb16673229e104fbca1603a  rust/crates/wc-gateway/tests/deepen.rs
a731b431dae5a3fa33b47f31bc139d5ce77f01a3786f30c15c306fc0b9598945  rust/crates/wc-gateway/tests/property.rs
d81467c8d355293e7cff008a56e929748ac413b067b69ed140db11a911d59649  rust/crates/wc-hand/Cargo.toml
56a60bb57941cbcd4cf24e106352c017b7f1c79f6044b22f021a387d889dc042  rust/crates/wc-hand/README.md
9c2fee077d011f7f688dce16965feb74fdec6040ae51dd423a2fa57f98a4f81e  rust/crates/wc-hand/src/audit.rs
b6c40ed3ebd292df344aa11552d6dec4998dbe589e242c874b71352fed03817d  rust/crates/wc-hand/src/constants.rs
923062dcf200513990c0abd51c408c11ce2188a8d96d4649d1a62a3bf947938a  rust/crates/wc-hand/src/engine.rs
075c2586e30b10814a04d027110ad7ae60df8c2064bf11fc5ac1577bac41e825  rust/crates/wc-hand/src/error.rs
b57116ab22314693017ab215b25d09102ae8522a99e7de44b39cd148e8f2c6c4  rust/crates/wc-hand/src/executor.rs
d8e52ce7ea262be8567d8934bf1fd496911adece32c17177979fa1b01e005e78  rust/crates/wc-hand/src/gate.rs
c3c7b7e608a6b48c79a8b89504a4557ba918f02d7103b4b99e4c695adb79374f  rust/crates/wc-hand/src/lib.rs
c5e50ff706d13f3daa243c782f2dfbd57a4dd4832f39e152127f34294199df28  rust/crates/wc-hand/src/restore.rs
90cd9779fa3b8473bd4bcb4fc9122c2d6f8fc3bb1b98907c3fe957b1d8088fdf  rust/crates/wc-hand/src/tests.rs
720fcb7d6ce387813272626c2d627d53715b495a4ff697b263491d43c7d9b7ac  rust/crates/wc-hand/src/timeout.rs
a26f3508c7280a54e5a536c65db3541416e210705c8b1c1365478f0297f2413d  rust/crates/wc-hand/src/types.rs
d8410267f8c6cb7ed9588ed26a985cf16eb7e43abf221053bc1d712827567898  rust/crates/wc-hand/src/validate.rs
b81601380795d20b3436be9879cbf2677ab016891ba9146e96b7579b786b0ae2  rust/crates/wc-hand/tests/deepen.rs
855ac7c7ba9b2ad7f693974a272889111c2c81ab1dd75dfb8596db058437f275  rust/crates/wc-integration-tests/Cargo.toml
7717d048331b07077ed366847fe5056bb2165aed59e0db30699a2a00ce179f5f  rust/crates/wc-integration-tests/README.md
1bdb8f5c0118a05a0172ad4c70ebab8fe67234bd6251a2b55f0120e13ad71cdc  rust/crates/wc-integration-tests/src/lib.rs
087b4c9f3bb97d0c633f9fbd7cbf45819376c2f0b456a7dcffb4072cb1623711  rust/crates/wc-integration-tests/tests/concurrency_recovery.rs
61de26551f27a63b8b1762d88cf12e1801597c0bd8c2c80aff124a8c7c56e7cf  rust/crates/wc-integration-tests/tests/cross_crate.rs
f83d291ce41ca4ce6a93a82d8afc5ed46c123b35e8637d7fe6e62646616ddbaa  rust/crates/wc-integration-tests/tests/gateway_chain.rs
0217114acbf7790102a895ee94cd2f6710d5a4071ad60820e59c8abfbe013ac3  rust/crates/wc-integration-tests/tests/migration.rs
eda878ffcd095856c91fa25b1710b7cae0212daaab9e6f40eaad9bf8ed23ab14  rust/crates/wc-protocol/Cargo.toml
8fde514eda4789aee14d881c0a39259b68806d4f104fcafe806c0021084ec552  rust/crates/wc-protocol/README.md
f4aff4c0fdd2b005ca13f8b14ff65d35b6c594d77cb9343a844a55632ad1b669  rust/crates/wc-protocol/benches/perf.rs
e1784ed1ab474f27369c3ba74fbcd12dbb36143aa89866b20c5dfed5a9b832ce  rust/crates/wc-protocol/src/codec.rs
3d01da2a669888abac0b7c6f437ddffdb9ade2205f703b4a19c63fb13d71d290  rust/crates/wc-protocol/src/constants.rs
51cc26a95f3ea61d1d48b091376de31537d314ca8a36d057d3df6218382b9651  rust/crates/wc-protocol/src/crc32.rs
c6d11d55357853060a00c53f23ccb48002ed6bce166cab503d3cc408d813c806  rust/crates/wc-protocol/src/error.rs
9a419ac33c8bb43f362d06d752709a5b37141999fdf84a49e53aa204126bf655  rust/crates/wc-protocol/src/frame.rs
a59559e7d2040f61b4e68deb33725778950da9226af71365baf0bba2ce4ba4fd  rust/crates/wc-protocol/src/lib.rs
8f7fd768292663f8852c923302fb0f53b6d864b88b0eca4ad412d22c17ae4ad9  rust/crates/wc-protocol/src/message_type.rs
83b333fd565231d8e4c0b7fddccf4d74de8d8dc361dcaca45ecdd6a3b2970415  rust/crates/wc-protocol/tests/frame.rs
79555e2e2c1297c28e6ef8c2448c1fa9e61859514f042d6141e0c1814474dccd  rust/crates/wc-protocol/tests/fuzz_stream.rs
4e00487105430b3d6f10f31881e424e7a1d4850e5cc643f6a1ae0434e95d012b  rust/crates/wc-protocol/tests/golden.rs
891183d0b21b030129acf4cfbdc2adc835985b3b2a959e970f9a038ab97ede71  rust/crates/wc-protocol/tests/negative.rs
7e6317401cad95bf10042a5456bc7510085010f5fd72849788f30df186863c9f  rust/crates/wc-protocol/tests/property.rs
6fd40e6bcb63e96686bb2b979ba2e6832a79751329dd87d1bf64c623a0d75a49  rust/crates/wc-runtime/Cargo.toml
08a1269cdbf41ebf2cbb1ae35e46ee411d9264cc931b54d49e25d6b235ec6c49  rust/crates/wc-runtime/README.md
afc7f151651dee1cdb004f4eeaf16d7282b4a1d8f97b12958aa99bbc875083ba  rust/crates/wc-runtime/src/audit_store.rs
7e63ee8fbe5945d60aae88e4133687877ad0fbf24718be7b8695e312eea78744  rust/crates/wc-runtime/src/error.rs
2ea3739cfc15c71ea8a7a6fff9ae9909dd069d1b24ccd0782e369455b1e8528e  rust/crates/wc-runtime/src/gateway_store.rs
e5658ee7580d1659fb85a7fea22fb6636d9c929e2cffb8e2e2bf00127e8a7d55  rust/crates/wc-runtime/src/hand_store.rs
a3c87362ae6b9918fe434622f75f151860d349778ce39d4c5f4f731d2adbacbf  rust/crates/wc-runtime/src/host.rs
59b7b253c41860417b305e0234d2d1156f93d7bd6c0b856aa5186acc5bae22ad  rust/crates/wc-runtime/src/inbox.rs
a7fe537ea0c0e428cd435e6b0bceb40d13e80434fd7b57c5d835112ab82f5bb6  rust/crates/wc-runtime/src/lib.rs
a82ef33ab4e3e15fc1b3a51c9fa4ef993c81fe139cf6d36755747a5b1c1db53b  rust/crates/wc-runtime/src/mention_codec.rs
63b509929344d61944e2e183db25c2a1ab417729828aedbbd412b90364c43cd8  rust/crates/wc-runtime/src/signal_frame.rs
34926f1a1ba64ae148f1db69ac020ef8033cee9e6ee6e57c44aff41038eed5f8  rust/crates/wc-runtime/src/stream.rs
1ecdb486a2e05dbe48346c98eb85a442a5f57d55a42ceb5a40c11d983d8fd9ef  rust/crates/wc-runtime/src/task_store.rs
2eedf67f3ff6eef5f70056f3d0dabcbe93e72b490d44f653d1407e443c0fb45a  rust/crates/wc-runtime/tests/gateway_persistence.rs
a9b15284dfb627dcb6be017453fdd768c9b2525b8eaa453ee4e5e9b08232b832  rust/crates/wc-runtime/tests/golden.rs
4bbf286525d8f467c5dd342f7dacd38a13e8a469a4a9aad15e7b64efc0ec0e3e  rust/crates/wc-runtime/tests/hand_persistence.rs
26e056774927eb5a930d6ee67ad7312e0f930bbbfa760d73ee40e61e7efd85e5  rust/crates/wc-runtime/tests/host_recovery.rs
21ee8aa837d9d92bcf1ac4924373e4222ad984f6985031d8a06cd8ad79c16f68  rust/crates/wc-runtime/tests/inbox_slots.rs
cdafc8c89333a50a9fd74e21f5ebcefc473fcbd72981bf164db681a6965f9c9d  rust/crates/wc-runtime/tests/runtime.rs
81b6c346a1f03bb6c602278d43e07efdcfbc32ab50294bcc75acf3ab22cbd190  rust/crates/wc-runtime/tests/signal_frame.rs
730e37b51f41279d55b59ad75c8f160872e48f8a26aa7dd3ee0c8fb97542e25f  rust/crates/wc-runtime/tests/task_ledger.rs
12fab1af05ab4efd97f4fcdc0ba7a4cb9e9d17ce673901d0def203b85c0c27b0  rust/crates/wc-storage/Cargo.toml
3d504e3e44c78a2329177fdb1c6a05a3d089f47738e7fa630c91b49971f4d7e4  rust/crates/wc-storage/README.md
1fbf6f79b8a5718f55aae2239813db5cd8624eff8b47288a18514e087b65fc94  rust/crates/wc-storage/benches/perf.rs
1baace27d009faef133736ace1fa641ce5c6dba5a5174857dfa9e3cab60a9789  rust/crates/wc-storage/src/error.rs
80b2cda15894bec2a5cdb62441019097cc38edd9e1f08c60e1b3898f0410fde8  rust/crates/wc-storage/src/file.rs
6ac276f55f290b1071f8733e6a5c1d190493bf6a96d88d16ebdf5da89822ef52  rust/crates/wc-storage/src/lib.rs
d796689c3cfa3271061a395223601beebdd949b995141320e604dd6413106b00  rust/crates/wc-storage/src/memory.rs
8fce6baeb5d2fe8d7c245ba08096ced4ee3caeca9828ee449853bc3c52df8e1c  rust/crates/wc-storage/src/migrate.rs
b9313a7af3b98ac223b77cc5b13f52fa3c2285a253060af915d85421536a7966  rust/crates/wc-storage/src/name.rs
c658536b89c170b13397541103dee6355d77ad43fc90511050b62befe6841bdd  rust/crates/wc-storage/src/store.rs
b1a7ce38bc6dc4689ae5634041c4624781424f2c8261dcf7094da850b4514165  rust/crates/wc-storage/src/tests.rs
1973f4e9c9cab695067af3c8028204d95d7962b92db6f756b74fce34a46173f9  rust/crates/wc-storage/tests/property.rs
4e6394dbe2ea8dcd6eb99640e87cbf122687b9e74a0cf4d62037b7d43110292b  rust/crates/wc-task-core/Cargo.toml
38d0fed60b128ac2970acbdab918974539853329177da76e179abe3491901c47  rust/crates/wc-task-core/README.md
9a358490ca340d0d72a0943e2274c6f0f7373b06b0a5632e201c3060ea61edd7  rust/crates/wc-task-core/benches/perf.rs
e38dd540e7be1e76531154efa78279b4b21d7af5fdc2ab1e78ac4bd57caeabea  rust/crates/wc-task-core/src/error.rs
43a1ea17fdc6c61a87c0de04408b899037ec83077f8a51568bf8ff9a7b9d34d2  rust/crates/wc-task-core/src/lib.rs
1ea282aafbbff66c4f9558bbe06748988f37185116953662bdcbfa0ad6e12e6a  rust/crates/wc-task-core/src/state.rs
454d476ac4ce63a9fc586d926bb95ea16ee88b4614752dd4a04d7a5cd4822250  rust/crates/wc-task-core/src/task.rs
3835990cc0304114d3ec1a28bd14fb3e9faccff1c042d9afcb41395f6e1784de  rust/crates/wc-task-core/src/tests.rs
a59d7ccbcdd844d730133fa356130a5c456687fa408e34f5160de436529183e8  rust/crates/wc-task-core/src/transition.rs
104c61aec53181fd8c46599ae5d3215d4250f2bf81db2641c06528cf80a9824a  rust/crates/wc-task-core/src/types.rs
cae48bee2303e67bc697d0994536f3e08170132fa4f377daa90139c7a2265848  rust/crates/wc-task-core/tests/invalid_inputs.rs
8a5d03c9929a1585da68867c6419ddf0148302f426abf6ea9e3fde89a3ca826b  rust/crates/wc-task-core/tests/property.rs
cf84bd089199eadb62a35c250c99f52858ae1a3822dd8fa6bdb8899bd0365d76  rust/crates/wc-task-core/tests/transitions.rs
828d772f83cf7296757895a6649ae29b9bf37ce969e60013bbd9e883ce43eec9  rust/crates/wc-task-server/Cargo.toml
af481c6b5c73247293337ed6c41424dd79b83bcd8506c51d31f4d4284c6d32df  rust/crates/wc-task-server/README.md
aed6977b9c612d7cf8db3657f83667fe5a9687e3fe01ced30fc4444d542beb99  rust/crates/wc-task-server/src/lease.rs
6e3a4632b0e3fc288048c2c1e33ee151679eb26cc418884f72929e3f5f8b90c8  rust/crates/wc-task-server/src/lib.rs
f142e5d1ad28090409962a3bceaed93c0697a65a94f412f0376ed6cafd243271  rust/crates/wc-task-server/src/review.rs
40781352a1acd1e79414c047f4f2dfd70c17ee7f21e4bfaae7203f9928fcb147  rust/crates/wc-task-server/src/service.rs
4f4b1484e0ccbb3b05a4d560530ffef44e5bd0475472a69b794e4a7822ec50e0  rust/crates/wc-task-server/src/snapshot.rs
0f8e4f9f1ccefb8bf80455484bae14b59a7d1bebba267575b4958b6a7ae5d70d  rust/crates/wc-task-server/src/test_support.rs
442f0c3b6bd235927c62e534a30edc5fe6c0d4082ef7748ccd454f28135f70dd  rust/crates/wc-task-server/src/types.rs
a6810b341b0d586ef6060cabcae7f90f9a87fb14e43797b78c7468239887dbc4  rust/crates/wc-task-server/tests/service_flow.rs
af4d2270dcc170e405aa8bcf87d0d614d19a78a7529ca9dacb89563b067e17cc  rust/crates/wc-task-server/tests/snapshot.rs
05aa63adc1170dae4de822f566061d4f242e77f3a8748d3f51d97a7519c53361  rust/docs/README.md
01b420f4c1aa8816ee6255f909ddd919babd748a92ac856434eb9adf8542c81e  rust/docs/api-narrowing-audit-20261229.md
b0a379c24263e839c6754822689e008b7ce1477665cadd3e59456e727cca0ca4  rust/docs/api.md
6096460d0466994996c2ef748d7091e949bb864bbb9854bfd63700e1e7db5c60  rust/docs/architecture.md
f3df6f5be4edbdc5ca3ecfc9ecc7cb6d7db53c7f475eabe7b0de2bd7bdb944e4  rust/docs/dependency-audit.md
f09548c910f3ee261107abfceb5779b748df3b7f4f903da0a791b8ad1f9eca49  rust/docs/fuzz-property-perf.md
adb13fcb824ffd3c01165e264f37d5d2d3a8583fcae475b05da2d64367303f5a  rust/docs/remaining-checklist.md
9ea79750d1a5d21ffdb2da7e6617df706798cab173d36b896136c43e4b563e34  rust/docs/rustsec-audit.md
3981cfcf3b950a3784ac420659cc698eca6b39d8ace0b7dff5394130015ed8d0  rust/docs/unsafe-dependency-audit.md
47962388b16fa46d2a742751c9d841a210977745fc2058c0522864a5e9ca7db9  rust/scripts/audit-unsafe-deps.py
1b78d052b6cf3e2d8ed162272bb82ea7d17aade41e01c266c843362f97a13bde  rust/scripts/test_audit_unsafe_deps.py
```

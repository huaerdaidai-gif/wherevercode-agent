# B4 DerivedData 缓存冷/热实测报告（2026-12-23）

单：d07eb8acdc564822aeac62396cc3900c「工作流后续B4-DerivedData冷热实测-20261223」
仓：huaerdaidai-gif/wherevercode-agent；基线 main b2888ecd07c34f44b3ea74dbe7d3cd37b313af9c（2026-12-23 08:40 CST 实查）
口径：只读现有 CI 实测数据判定去留；不新增 workflow、不改 .github/workflows/、不合 main。真机 NOT_RUN。

## 缓存配置现状（main .github/workflows/ios.yml，gate-run job）

- `Cache Xcode DerivedData (incremental build)`（id: derived-cache，actions/cache v4 SHA pin）：
  - path：`.build/derived/Build/Intermediates.noindex`、`.build/derived/Build/Products`、`.build/derived/ModuleCache.noindex`、`.build/derived/.source-mtimes.json`
  - key：`ios-derived-v6-cov-wmo-${runner.os}-${xcode version}-${hashFiles(ios/WhereverCodeAgent/**, ios/WhereverCodeAgentTests/**, project.pbxproj, UnitTests scheme)}`
  - restore-keys：`ios-derived-v6-cov-wmo-${runner.os}-${xcode version}-`（同 Xcode 版本前缀回退）
- 随后 `Restore unchanged source mtimes` 步骤按 sha256 manifest 恢复未变文件/目录 mtime，并输出
  `DerivedData cache state: COLD/WARM (restored_files, restored_dirs, changed_files, assets_cached)` notice；
  build 步骤输出 `DerivedData cache hit=<exact-key hit> assets_cached=<0/1> build-for-testing finished ... in <N>s` 与缓存体积。

## CI 实测样本（iOS Xcode Build & Simulator Tests job，日志实读）

| run | head | exact-key hit | restore-key | 缓存体积 | cache state | build-for-testing | gate job 总时长 | job 结果 |
|---|---|---|---|---|---|---|---|---|
| 51188815809 | main 425b81f3 | false | hit（…-0cef90ce…） | ~77 MB (80,686,904 B)，恢复约2.4s | WARM restored_files=172 restored_dirs=12 changed_files=7 assets_cached=True | 154s (rc=0, jobs=3) | 590s | success（run 整体 failure 系 SPM job failure，非 gate job） |
| 51208691839 | main b2888ecd | false | hit（…-f0042913…，即上一 run 保存的 key） | ~77 MB (80,666,770 B)，恢复约2.5s | WARM restored_files=176 restored_dirs=12 changed_files=3 assets_cached=True | 360s (rc=0, jobs=3) | 655s | success（run 整体 failure 系 SPM failure + Package cancelled，非 gate job） |

- 两次均为 restore-key 部分命中（WARM），build 后 DerivedData 体积 311M / 320M，post-cache 成功保存新 key（51188815809 保存 …-f0042913…，被 51208691839 恢复，形成连续链）。
- assets_cached=1 两次均成立：Assets.xcassets 未变时跳过 actool 重编译并走快速 simctl 预启动路径。
- 历史对照（频道 2026-12-09 agy 帖 100df499，phase-4 缓存引入前口径，仅作背景、不可直接对比）：
  冷缓存 iOS build 260s / Gate 6m05s；热缓存轮 build 405s（runner CPU 抖动）/ Gate 8m45s。

## 冷样本缺口（如实标注）

- 当前 v6 key 时代未取得 true COLD（exact + restore-key 全 miss、cache state: COLD）样本：
  key 对全部 iOS 源码 hash，任一源码变更 exact 必 miss，restore-key 前缀回退是常态路径；
  近期 main 两次实跑均为 WARM。被取消的 run 51188554211 gate job 日志 GitHub API 404，无数据。
- 因此本报告不能给出「冷 vs 热节省 X 秒」的量化结论；warm-warm 两样本 build 154s vs 360s
  （changed_files 7 vs 3）方差主要来自 runner 抖动/wholemodule 编译，非缓存状态差异。

## 判定：保留 DerivedData 缓存，不删

1. 恢复成本极低：~77 MB、约2.4–2.5s 恢复，相对 build 154–360s 可忽略；无负收益证据。
2. 机制实际生效：mtime manifest 恢复 172–176 个未变文件（changed 仅 3–7），assets_cached=1
   两次成立，避免 actool 重跑与 simctl/actool 争锁等待路径。
3. 删除无证据支撑：单内口径「无证据不许直接删」；现有数据既无冷样本证明无收益，
   也无缓存导致错误增量构建的实例（两次 TEST BUILD SUCCEEDED、gate job success）。
4. 已知局限：exact-key hit 在源码变更时恒为 false，notice 中 `hit=false` 易误读为全 miss；
   实际判定应看 cache state WARM/COLD + restored/changed 文件数。建议后续（需主席位批准、
   且 workflow 写入不在本席权限内）把 notice 改为同时输出 restore-key 命中，并择机用
   key 版本 bump 做一次受控 COLD 样本，再量化冷/热差。

## 未验证项

- true COLD 构建秒数：未实测（见上缺口），不编造。
- 本分支仅新增本报告文档，未改代码/workflow；CI 实质 job 若因 docs-only 路径过滤 skipped，
  不计为通过。真机 NOT_RUN，未合 main、未部署、未出包。

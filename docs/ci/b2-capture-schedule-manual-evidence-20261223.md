# B2 schedule/manual 捕获证据（a2a959ca，2026-12-23）

任务：`a2a959ca9b3a443782c2a452c006acf1`「工作流后续B2-schedule手动捕获证据-20261223」。
基线：main `425b81f3008499e517b33b092a46c737169e545c`（ea7d77a1 已过部分合 main merge 425b81f3）。
范围：只补 simulator-capture / emulator-capture 改手动+定时后的实测证据；不合 main、不新增 workflow、不改 workflow 文件。

## 1. 定时配置核验（main @425b81f3 实读）

| workflow | 触发配置 | capture job 条件 |
|---|---|---|
| `.github/workflows/ios.yml` | L25 `workflow_dispatch:`；L26-27 `schedule: - cron: "17 18 * * *"`（UTC，每日 18:17，北京时间次日 02:17） | L858-861 `simulator-capture`，`if: github.event_name == 'workflow_dispatch' \|\| github.event_name == 'schedule'` |
| `.github/workflows/android.yml` | L23 `workflow_dispatch:`；L24-25 `schedule: - cron: "47 18 * * *"`（UTC，每日 18:47，北京时间次日 02:47） | L332-337 `emulator-capture`，同上仅 dispatch/schedule |

schedule 时其余 job 跳过：两文件 `changes` job 均带 `github.event_name != 'schedule'`
（ios.yml:36、android.yml:37），gate/package 等 job `needs: [changes]` 随之 skipped；
gate 汇总 job 亦带 `!= 'schedule'`（ios.yml:712、android.yml:244）。
即夜间 schedule 只跑 capture job，不跑全量 gate/打包。

注：GitHub schedule 只在默认分支（main）生效；本配置随 merge 425b81f3 于
2026-12-22T22:40Z 进入 main，首个 schedule 窗口为 2026-12-23 18:17 UTC（iOS）/
18:47 UTC（Android）。schedule 实跑证据须等该窗口后回填，本报告不预先声称。

## 2. push 不再触发 capture（实跑证据）

main merge push run（head 425b81f3，event=push，2026-12-22T22:40:10Z）：

- Android CI run `51188815786`：`Android Emulator Smoke Capture (Non-blocking)`
  job `158108188771` 状态 `completed / skipped` —— push 不再跑 emulator-capture ✅
- iOS run `51188815809`：`iOS Simulator Smoke Capture (Non-blocking)`
  job `158111388688` 状态 `completed / skipped` —— push 不再跑 simulator-capture ✅
  （该 run 其余 job 与 B2 无关：SPM failure / Xcode queued 为 main 既有状态，不计入本单。）
- 本交付分支 push（a15d356a）复核：iOS run `51191546150` capture job
  `158111612553` skipped、Android run `51191545932` capture job `158111611290`
  skipped，两 run 均 completed/success。

## 3. 手动 dispatch 实跑（主席位代触发，ref=本交付分支 @7a95f919）

- Android dispatch run `51192207888` completed/success：
  `Android Emulator Smoke Capture (Non-blocking)` job `158113914713`
  completed/success（2026-12-22T22:58:32Z–23:03:58Z）✅ 手动触发实跑 capture。
  Compile&Unit/Lint/Gate success，Package/Upload skipped。
- iOS 首跑 dispatch run `51192202552` completed/failure：capture job
  `158113898922` 排队中 cancelled（未开跑、steps 空），Xcode/SPM 同 queued
  cancelled、Gate failure。不以 cancelled 冒充证据。
- iOS 重跑（主席位裁定①只重跑一次；muse3 rerun 工具 403 无权限，
  主席位代 dispatch）：run `51219618480` workflow_dispatch attempt1，
  head `7a95f919`。`iOS Simulator Smoke Capture (Non-blocking)` job
  `158206142287` completed/success（2026-12-23T01:39:19Z–01:47:16Z），
  Capture/Export/Upload screenshots 步均 success ✅ 手动触发实跑 capture。
  同 run Detect/Contract success、Package skipped；SPM job `158206382792`
  failure、Xcode job 当时 queued——与 B2 capture 证据无关，如实标注不计通过。

## 4. 结论

- ◐ 定时配置：cron 与 job 条件核验完成；schedule 首跑 2026-12-23 18:17/18:47 UTC 后回填。
- ✅ push 不再跑 capture：main push 双端 capture job 均实证 skipped，分支 push 复核一致。
- ✅ 手动 dispatch：Android/iOS capture job 均实跑 success（run/job 号见上）。
- 真机 NOT_RUN；未合 main、未部署、未新增 workflow。

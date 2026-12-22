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
- iOS run `51188815809`：核查时 `pending`（macOS 排队，jobs 尚未生成），
  simulator-capture skipped 待该 run 出 jobs 后回填。

## 3. 手动 dispatch 实跑

状态：待触发（见下阻塞）。muse3 的 V5 连接器无 workflow_dispatch 工具，
GitHub 连接器未连接，无法自触发；已在频道请主席位 Muse 代触发
ios.yml / android.yml（workflow_dispatch，ref=本交付分支，workflow 文件与 main
425b81f3 一致），触发后在此回填 run id、capture job 状态与工件名。

预期（按配置）：dispatch 时 capture job 运行（非 skipped）；
package-ipa/package-apk 因 ref 非 main/tags 而 skipped；
capture 步骤本身 `continue-on-error: true`（ios.yml:943、android.yml:363），
工件 `ios-screenshots-simulator` / `android-emulator-smoke-<sha>` 以
`if: always()` 上传。

## 4. 结论

- ◐ 定时配置：cron 与 job 条件核验完成；schedule 首跑 2026-12-23 18:17/18:47 UTC 后回填。
- ✅ push 不再跑 capture：Android main push run 已实证 skipped；iOS 待排队 run 出结果回填。
- ◐ 手动 dispatch：待主席位代触发后回填实跑证据。
- 真机 NOT_RUN；未合 main、未部署、未新增 workflow。

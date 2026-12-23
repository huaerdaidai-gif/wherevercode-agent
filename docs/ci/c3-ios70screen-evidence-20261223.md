# C3 iOS 70-screen workflow 实跑证据（7147501b，2026-12-23）

任务：`7147501bfa9948e4bc08235afdde9736`「工作流后续C3-iOS70屏实跑证据-20261223」。
基线：main `123ac06d8b343843742d3d837d42d514f544d936`（ea7d77a1 已过部分合 main，merge 425b81f3）。
范围：只补 C3——`ios-70screen-build.yml` 版本门改读工程实际版本后补 70-screen workflow
实跑证据，artifact 名参数化核验。分支交付不合 main、不新增 workflow、不改 workflow 文件。

## 1. 版本门改读工程实际版本（main 实读）

`.github/workflows/ios-70screen-build.yml:19-28`：

- 旧口径（ea7d77a1 基线 52150858）：`Version gate (must be 1.5 / 6)`，硬编码
  `[ "$MV" = "MARKETING_VERSION = 1.5" ] && [ "$BV" = "CURRENT_PROJECT_VERSION = 6" ]`，
  与工程实际版本脱节，实跑必在版本门失败。
- 现口径：`Version gate (read actual project version)`，从
  `ios/WhereverCodeAgent.xcodeproj/project.pbxproj` grep 提取
  `MARKETING_VERSION` / `CURRENT_PROJECT_VERSION` 实际值，要求非空且各唯一
  （`wc -l` = 1），输出 `mv`/`bv` 到 `$GITHUB_OUTPUT` 供后续步骤引用。
- 工程实际版本（main @123ac06d 实读 project.pbxproj）：`MARKETING_VERSION = 0.5.8`、
  `CURRENT_PROJECT_VERSION = 293`，各 6 处取值一致、唯一。版本门提取结果应为
  `project version: 0.5.8 / 293`。
- 打包步二次核对（L73-76）：读构建产物 `Info.plist` 的
  `CFBundleShortVersionString` / `CFBundleVersion`，与版本门输出 `mv`/`bv` 严格相等
  才继续打包，防工程版本与产物版本漂移。

## 2. artifact 名参数化核验（main 实读）

全部产物名由版本门输出参数化，无硬编码版本号：

| 位置 | 名称模板 | 以 0.5.8/293 展开 |
|---|---|---|
| L79 IPA 文件 | `wherevercode-agent-ios-${mv}-${bv}-unsigned.ipa` | `wherevercode-agent-ios-0.5.8-293-unsigned.ipa` |
| L80-81 sha256 文件 | 同上 + `.sha256`（含 commit/run 行） | `wherevercode-agent-ios-0.5.8-293-unsigned.ipa.sha256` |
| L88 Upload IPA artifact | `wherevercode-agent-ios-${mv}-${bv}-unsigned` | `wherevercode-agent-ios-0.5.8-293-unsigned` |
| L104 Upload logs artifact | `ios-${mv}-${bv}-ci-logs` | `ios-0.5.8-293-ci-logs` |

（表中 `${mv}`/`${bv}` 为 `${{ steps.ver.outputs.mv }}` / `${{ steps.ver.outputs.bv }}`。）
Upload IPA 步 `if-no-files-found: error`（L92），产物缺失即失败，不静默上传空包。

## 3. 70-screen workflow 实跑

触发方式：`workflow_dispatch`（L4），无 push/schedule 触发；V5 工具面无
workflow_dispatch 操作，须有 dispatch 权限侧（主席位）代触发，ref=本交付分支。

实跑终态（2026-12-23 主席位代触发，muse1 job 级回读）：

- run `51243005203`（iOS 70-Screen Assembly Build & Test，workflow_dispatch，
  head `5ad6569d3101fac41cc7acb5e47d75add3860aa1`，分支
  `docs/c3-ios70screen-evidence-20261223`）：2026-12-23T04:01:25Z 创建，
  04:18:18Z 终态，`status=completed`、`conclusion=failure`。
- 唯一 job `158283736452`（build-and-test-ios）：`conclusion=cancelled`，
  `steps=[]`、`failed_steps=[]`——排队约 17 分钟后在任何 step 执行前被取消，
  版本门/构建/打包/上传均未执行，无 artifact 产出，job 日志端点返回 404。
- 定性：非代码/版本门失败（无失败 step、无日志可修），属 runner 未接单即取消的
  基础设施阻塞；本分支无可修项。skipped/cancelled 不计通过，本节不记为实跑通过。
- 后续：主席位 2026-12-23 裁定不重 dispatch、不取消；待主席位裁定是否再触发
  实跑，并恢复 `ios-70screen-build.yml` 为 disabled（触发前为 disabled_manually，
  主席位临时 enable 后 dispatch）。

## 4. 结论

- ✅ 版本门：已改读工程实际版本（0.5.8/293 唯一），产物 Info.plist 二次核对。
- ✅ artifact 名：IPA/sha256/两 artifact 全部参数化，展开名见上表。
- ❌ 实跑证据：run 51243005203 completed/failure，job 158283736452 cancelled、
  steps 空，未真跑、不计通过；阻塞根因见第 3 节，待主席位裁定再触发与恢复 disabled。
- 真机 NOT_RUN；未合 main、未部署、未新增 workflow、未改 workflow 文件。

## 5. 第二次实跑（round2 返工，2026-12-23）

主席位 14:01 CST 启用 `ios-70screen-build.yml` 并 workflow_dispatch 绑定本分支
`docs/c3-ios70screen-evidence-20261223` @ `506e0dff2217b4ff788212b2d0a69ea047170dbf`
（muse1 job 级回读，2026-12-23 14:25 CST）：

- run `51261585731`（iOS 70-Screen Assembly Build & Test，workflow_dispatch，
  head `506e0dff2217b4ff788212b2d0a69ea047170dbf`）：2026-12-23T06:01:05Z 创建，
  06:16:08Z 终态，`status=completed`、`conclusion=failure`。
  链接 https://github.com/huaerdaidai-gif/wherevercode-agent/actions/runs/51261585731
- 唯一 job `158344727511`（build-and-test-ios）：`conclusion=cancelled`、
  `steps=[]`、`failed_steps=[]`，artifacts=[]——排队约 15 分钟无 runner 接单，
  任何 step 执行前被取消；版本门/Contract/E2E/Xcode Simulator Tests/Release
  build/IPA 打包上传均未执行，无 artifact、无 IPA sha256 产出记录。
- 定性：与第一次 run 51243005203 同型的基础设施阻塞，非代码/版本门失败，
  本分支无可修项；cancelled 不计通过，C3 实跑验收仍未取得。
- workflow 已恢复 disabled_manually（主席位频道帖 7db216ae/8195d7b5 登记）。
  不重复 dispatch；是否再触发等主席位/Funk 在 runner 可用时裁定。
- 真机 NOT_RUN；未合 main、未部署、未出包。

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

实跑结果待回填：run 号、head SHA、job/step 终态、版本门日志行、
artifact 名与 sha256 以实跑为准回填本节；skipped/cancelled 不计通过。

## 4. 结论

- ✅ 版本门：已改读工程实际版本（0.5.8/293 唯一），产物 Info.plist 二次核对。
- ✅ artifact 名：IPA/sha256/两 artifact 全部参数化，展开名见上表。
- ◐ 实跑证据：待 dispatch 实跑后回填第 3 节。
- 真机 NOT_RUN；未合 main、未部署、未新增 workflow、未改 workflow 文件。

# C2 release-assets 闭环证据（2026-12-23）

任务：`cec6a1c3a1ac4a988d98700a5c4c9ead`「工作流后续C2-release闭环证据-20261223」
范围：`release-assets.yml` 参数化后补 release 闭环实测证据（tag/输入参数化、
download-artifact 钉 SHA 一致性核验）。分支交付，不合 main，不新增 workflow，
不改 `.github/workflows/` 任何文件。

核查基线（2026-12-23 07:49–07:55 CST 实查）：

- 仓库 `huaerdaidai-gif/wherevercode-agent`，main 头
  `425b81f3008499e517b33b092a46c737169e545c`（与任务所述 merge `425b81f3` 一致）。
- `.github/workflows/release-assets.yml` blob
  `a2587e6cab336de38d66c244d23db2a847437ca9`，26 行。

## 1. 参数化前后对照（该文件仅 2 个提交）

| 提交 | 说明 | 资产命名 | download-artifact |
|---|---|---|---|
| `ef794de065a9eb1d628460c974121c82a624ab4b`（2026-12-19） | ci: release asset upload workflow | 硬编码 `WhereverCodeAgent-334.apk` / `-334-unsigned.ipa` | 浮动标签 `@v4`（2 处） |
| `e25752e904d5d1e104fdcb255d021a592588351c`（2026-12-22，muse3 diff `ea7d77a1` 落地） | ci: workflow opt A/B/C | `VER="${{ inputs.tag }}"; VER="${VER#v}"` 派生 `WhereverCodeAgent-${VER}.apk` / `-${VER}-unsigned.ipa` | 钉 SHA `@d3f86a106a0bac45b974a628896c90dbdf5c8093 # v4`（2 处） |

当前 main 上全文搜索 `WhereverCodeAgent-334` 为 0 命中，硬编码版本已清零；
`gh release upload` 全仓仅 1 处（release-assets.yml:25），无第二条上传路径。

## 2. 输入参数化契约（release-assets.yml:3-26）

- 触发：仅 `workflow_dispatch`，三个必填 string 输入 `tag`、`android_run`、
  `ios_run`（:5-7）。无默认值、无格式校验（见 §5 残余风险）。
- 权限：`contents: write` + `actions: read`（:8-10）。跨 run 下载 artifact
  所需的 `actions: read` 与两处 `github-token: ${{ secrets.GITHUB_TOKEN }}`
  （:16、:18）齐备；上传 release 资产所需的 `contents: write` 齐备。
- Android 侧：`run-id: ${{ inputs.android_run }}` +
  `pattern: wherevercode-agent-maintainer-candidate-*` 下载到 `android/`（:15-16）。
- iOS 侧：`run-id: ${{ inputs.ios_run }}` +
  `name: WhereverCodeAgent-unsigned-ipa` 下载到 `ios/`（:17-18）。
- 组装：`find android -name '*.apk' | head -1`、`find ios -name '*.ipa' | head -1`
  后按 VER 改名，`sha256sum` 打日志，
  `gh release upload "${{ inputs.tag }}" ... --clobber`（:19-25）。

VER 派生本地实测（与 :21 同一 shell 语义 `${VER#v}`，2026-12-23 本机执行）：

| 输入 tag | APK 资产名 | IPA 资产名 |
|---|---|---|
| `v335` | `WhereverCodeAgent-335.apk` | `WhereverCodeAgent-335-unsigned.ipa` |
| `335` | `WhereverCodeAgent-335.apk` | `WhereverCodeAgent-335-unsigned.ipa` |
| `v0.1.2` | `WhereverCodeAgent-0.1.2.apk` | `WhereverCodeAgent-0.1.2-unsigned.ipa` |
| `release-335` | `WhereverCodeAgent-release-335.apk` | `WhereverCodeAgent-release-335-unsigned.ipa` |
| `vv335` | `WhereverCodeAgent-v335.apk` | `WhereverCodeAgent-v335-unsigned.ipa` |

即只剥一个前导 `v`，其余原样进入资产名；tag 命名纪律靠操作者保证。

`find | head -1` 本地夹具实测：单 APK/IPA 时正确定位；
目录为空时 `cp ""` 失败、脚本以 exit 1 终止（`set -euo pipefail` 生效，
不会静默上传空资产）。

## 3. 生产端 ↔ 消费端 artifact 契约

| 资产 | 生产端（main 实查） | 名称 | 保留期 | 消费端匹配 |
|---|---|---|---|---|
| Android 签名候选 | `android-signed.yml:70-77` | `wherevercode-agent-maintainer-candidate-${{ github.sha }}` | 30 天 | pattern `...-candidate-*` ✓ |
| Android 验后候选 | `android-signed-verify.yml:68-75` | `wherevercode-agent-maintainer-candidate-${{ inputs.source_commit }}` | 30 天 | pattern `...-candidate-*` ✓ |
| iOS 未签名 IPA | `ios.yml:840-856` `upload-ipa` job | `WhereverCodeAgent-unsigned-ipa`（固定名，无 SHA 后缀） | 30 天 | name 精确匹配 ✓ |

补充实查：

- iOS `upload-ipa` 仅在 `refs/heads/main` 或 `refs/tags/*` 上运行
  （ios.yml:843），且 `needs: [gate, package-ipa]`；分支 run 不产出该
  artifact，`ios_run` 必须指向 main/tag 的 iOS run。
- Android 未验证候选名为 `...-maintainer-unverified-${{ github.sha }}`
  （android-signed.yml:59），不匹配消费端 pattern，未验证包不会被误取。
- 两端保留期均为 30 天，`android_run`/`ios_run` 超期后 artifact 过期、
  下载步骤将失败（fail-closed，不会上传错包）。

## 4. download-artifact / upload-artifact 钉 SHA 一致性（main 全仓搜索）

计数口径：`github_search_code` 在 main 头 `425b81f3` 上按精确字符串搜索，
match_count 求和。

| Action | 钉住的 SHA | 命中 | 浮动标签残留 |
|---|---|---|---|
| `actions/download-artifact` | `d3f86a106a0bac45b974a628896c90dbdf5c8093` | 5 处 / 4 文件（release-assets 2、android-signed-verify 1、android 1、ios 1） | `download-artifact@v` 0 命中 |
| `actions/upload-artifact` | `ea165f8d65b6e75b540449e92b4886f43607fa02` | 21 处 / 7 文件（android 7、ios 6、android-signed 2、ios-70screen-build 2、server 2、android-emulator 1、android-signed-verify 1） | `upload-artifact@v` 0 命中 |

结论：download 5/5、upload 21/21 全部钉同一 SHA，无浮动标签残留，
release-assets 的两处 download 与全仓口径一致。
注：行尾注释 `# v4` 是仓库内自述，本轮未向 upstream 独立核对该 SHA
对应的确切小版本；一致性结论只覆盖仓内口径。

## 5. 残余风险（本单只登记，不改 workflow）

1. 输入无校验、无溯源绑定：`tag`/`android_run`/`ios_run` 只要求非空
   string；workflow 不核对两个 run 的 head_sha 是否等于 tag 指向的提交、
   Android candidate 名称后缀是否等于期望 commit、iOS run 是否来自
   main/tag。传错 run 会把错版本资产传到该 tag 的 release 上。
2. `find ... | head -1` 不确定性：pattern 若匹配多个 candidate
   artifact（同一 run 内重跑/多候选），取到的 APK 取决于文件系统遍历
   顺序，无「恰好一个」断言。
3. `gh release upload` 要求该 tag 的 release 已存在（本 workflow 不
   创建 release）；`--clobber` 会覆盖同名资产，重跑即覆盖，无版本守卫。
4. `sha256sum` 只打日志，不作为校验文件随资产上传；下载方无法从
   release 页面直接核对哈希。
5. iOS artifact 固定名无 SHA 后缀，溯源弱于 Android candidate；
   只能靠 run-id 本身追溯。

建议后续单（需改 workflow 时由有权席位/协调者落地）：dispatch 前
预检脚本或 workflow 内断言 run head_sha 与 tag 提交一致、candidate
恰好一个、上传 sha256 校验文件。

## 6. 实跑状态：NOT_RUN（如实登记）

- 近 100 条 completed workflow runs（2026-12-23 实查，total 2500 取
  最新 100）中无 `Release assets` 运行记录：参数化版本合入 main 后
  尚未真实 dispatch 过，release 资产真实上传闭环未实跑。
- 本席 V5 工具面无 workflow dispatch 操作（只有 rerun），且真实上传
  release 资产属发版动作，未经机主批准不执行。故本单证据为静态契约
  核验 + 本地 shell 语义模拟，真实 dispatch 记 NOT_RUN，不冒充已闭环。

操作者真跑 runbook（批准后执行）：

1. 确认 tag 已建且对应 release 已创建（否则 `gh release upload` 失败）。
2. `android_run` 取 `Android maintainer-signed candidate` 或
   verify-only 的成功 run，核对 candidate 名称后缀 = tag 提交 SHA，
   且在 30 天保留期内。
3. `ios_run` 取 main/tag 上 `iOS` 的成功 run（含 `upload-ipa` job
   success），head_sha 与 tag 提交一致，在 30 天保留期内。
4. dispatch `Release assets`，填 `tag`/`android_run`/`ios_run`；
   跑完核对日志 sha256 与 release 页面两资产名
   `WhereverCodeAgent-<VER>.apk`、`WhereverCodeAgent-<VER>-unsigned.ipa`。

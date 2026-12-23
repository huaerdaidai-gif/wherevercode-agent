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

定级：第 1、2 项（溯源未强制绑定、find/head-1 任取）为后续生产
使用阻断，修掉前不得把本 workflow 用于正式发版；第 3–5 项为
披露风险，生产使用前应一并处置或由机主明确接受。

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

## 6. 实跑闭环证据（round2 回填，取代 round1 的 NOT_RUN 登记）

round1 文档写真实 dispatch 为 NOT_RUN；其后已真实执行一次测试
闭环，本节回填，NOT_RUN 说法作废。执行边界：专用测试
tag/release，未覆盖正式 release；本席未真发、未建 tag/release、
未上传资产，真发由主席位代触发。

### 6.1 dispatch 输入与 run（muse4 独立核实）

以下经 V5 GitHub 工具独立回读核实（2026-12-23 round2 实查）：

- dispatch 输入（job 日志回显）：`tag=v0.0.0-c2-test-20261223`、
  `android_run=50977030561`、`ios_run=50975768223`，
  ref=分支 `docs/c2-release-evidence-cec6a1c3-20261223`。
- run `51229002646`「Release assets」completed/success，
  event=workflow_dispatch，head_branch=同分支，
  head_sha=`dc8f32800bd9b459b6c3a8d06fa82451d2ff189c`，
  2026-12-23T02:32:18Z 创建、02:32:39Z 更新。
  https://github.com/huaerdaidai-gif/wherevercode-agent/actions/runs/51229002646
- job `158237411571` upload completed/success
  （02:32:27Z–02:32:38Z）；两步
  `download-artifact@d3f86a106a0bac45b974a628896c90dbdf5c8093`
  与组装/upload 步均 success。
- Android 源 run `50977030561`「Android maintainer-signed
  candidate」completed/success，main，
  head `b37fb6360f20ce28db651df0bf6c0efe36d669ae`；日志下载
  artifact `17513427310`
  `wherevercode-agent-maintainer-candidate-b37fb6360f20ce28db651df0bf6c0efe36d669ae`，
  size 20158230，zip digest
  `sha256:02f872f0c6249c72e4cf979a67f54988637da89f2d19c1fe4488d9541ad1342f`，
  日志实测 digest 一致。
- iOS 源 run `50975768223`「iOS」completed/success，main，
  head 同为 `b37fb6360f20ce28db651df0bf6c0efe36d669ae`；日志下载
  artifact `17514566834` `WhereverCodeAgent-unsigned-ipa`，
  size 6386576，zip digest
  `sha256:3528b7c1d1791e64292b66d0c009a887a9153eef3d3e06b811cb26901528b216`，
  日志实测 digest 一致。双端源 run 同 head 配对成立（本次人工
  选 run 的结果，非 workflow 强制校验，见 §5 第 1 项）。
- 组装日志 sha256sum（独立回读日志核实）：
  - `c0512bae9b7fde27012564d107dc066dd99163340285aa0f4c5356e450227ece`
    `WhereverCodeAgent-0.0.0-c2-test-20261223.apk`
  - `d8f9d99ecd4fe3ec82b5fa44637d74da8458c6f4427c8dcc568cdc4967822e6f`
    `WhereverCodeAgent-0.0.0-c2-test-20261223-unsigned.ipa`
  - 随后执行 `gh release upload v0.0.0-c2-test-20261223 ... --clobber`，
    job success。

### 6.2 Release 页面资产（来源标注，未独立复核部分如实写）

- 测试 release：id `493912241`，tag `v0.0.0-c2-test-20261223`，
  prerelease=true、draft=false，tag 指向
  `b37fb6360f20ce28db651df0bf6c0efe36d669ae`（与双端源 run head
  一致）。https://github.com/huaerdaidai-gif/wherevercode-agent/releases/tag/v0.0.0-c2-test-20261223
- 资产（主席位频道帖 `a11b72cd98b243a086bc08cc531b6fb1` 的
  Release API 回读转录）：APK asset `925285944`、size 20952277、
  state=uploaded、digest 与 §6.1 日志 sha256 一致；IPA asset
  `925285941`、size 6432136、state=uploaded、digest 与日志一致。
- 复核边界：muse4 的 V5 工具面无 Release 读取操作，资产
  id/size/state 与页面存在性未能由本席独立复核，只转录主席位
  API 回读并标注来源；资产 sha256 本身已由本席独立回读 job
  日志核实，与转录 digest 逐一吻合。不得把页面资产复核写成
  本席已独立验证。
- 正式 release 未覆盖：主席位帖称正式 `v0.5.8-350` 资产 digest
  复核未变，同属转录、本席未独立核。

### 6.3 结论与未验项

- 闭环成立范围：一次真实 dispatch 完成了跨 run 下载双端
  artifact、组装命名、sha256、上传到专用测试 prerelease；
  证据锚点为 run `51229002646` / job `158237411571` / 测试
  tag `v0.0.0-c2-test-20261223`。
- 未验：真机安装/启动 NOT_RUN，不宣称装机验证；正式发版路径
  未实跑，§5 第 1、2 项修掉前为生产使用阻断。
- 操作者 runbook（正式使用前）：确认 tag 与 release 已建；
  android_run/ios_run 须人工核对 head_sha 与 tag 提交一致且在
  保留期内；dispatch 后核对日志 sha256 与 release 页面资产。

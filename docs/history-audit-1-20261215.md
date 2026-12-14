# 历史清洗盘点 1（第 1 段）：wherevercode-agent 私人足迹盘点报告

- 任务：`7ebdca436fd34b1b9aeb7efb670e7027`「历史清洗盘点1-20261215b」，返工轮 2 补交持久化报告。
- 性质：只盘点不改。本报告不修改任何业务代码，不合 main，不部署；清洗动作需另派清洗单。
- 仓库：`huaerdaidai-gif/wherevercode-agent`
- 固定基线：main `1f6924353d8cf708c09032c6fb1bf0e551a8f0ef`（盘点期间 main 已推进至 `3c9a380272793f54a003111e338b64a24b05f17a`，本报告所有计数以固定基线为准）。
- 基线树规模：1649 条目（ios 181 / docs 74 / server 234 / scripts 34 / contracts 38，余主要为 android 与根文件）。
- 报告载体：本文件 `docs/history-audit-1-20261215.md`，位于独立分支 `docs/history-audit-1-20261215`（自固定基线分出），以该分支提交 SHA 为可复核交付锚点。

## 检索范围与方法

任务 goal 未给「第 1 段」的分段口径、频道无派单帖、上一轮 task_handoff 为空（已在轮 1 以 report_progress 上报）。本段自定口径为：固定基线当前树的分类关键词搜索 + 最近提交元数据盘点。所有搜索在固定 ref `1f6924353d8cf708c09032c6fb1bf0e551a8f0ef` 上执行；除下文注明截断的两项外，搜索结果未截断。

报告只记类别、文件位置与计数，不抄录任何具体秘密或私人值（不记录令牌值、私钥内容、真实邮箱/号码、内网地址原文、真实用户名）。

## 排除项与判定边界

- 词频命中不等于真实泄露：测试夹具、脱敏/红action 代码、既有扫描报告、功能文案中的命中只记为「待逐项复核」线索，不认定为真实凭证或私人信息泄露。
- 本段不做逐行语义判定（例如某内网地址是否可达、某令牌前缀是否对应真实令牌），逐行复核属于后续清洗单。
- 本段不覆盖：更早提交历史、历史版本文件内容、二进制文件内容、被截断搜索的完整命中集（见「未覆盖项」）。因此本报告不宣称全仓无风险。

## 命中位置与计数（固定基线）

### 1. 本地路径

- `/Users/`：命中 28 个文件；抽样片段均为通用名（example-user 55 处、test 7 处、x 2 处、dev 1 处），未见真实用户名形态。
- `/home/`：命中 10 个文件，抽样 10 处为非通用片段，位置如下，清洗时优先逐行复核：
  - `ProjectStoreTest.kt:326,330`
  - `docs/ios-triad-checklist.md:16,17,19,20`
  - `docs/reviews/agy-ios-model-decouple.md:130`
  - `scripts/test_p1_cross_device_fixes.py:14,20`
  - `server/docs/GITHUB_APP_SETUP.md:34`

### 2. 内网地址与局域网足迹

- `192.168.`：命中 42 个文件（测试 35 个；主代码/其他 7 个：`hand_server.py`、`PlatformAgent.kt`、`WebSeat.kt`、`screen_settings.xml`、`LocalData.swift`、`WebSeat.swift`、`SettingsView.swift`）；抽样见 14 个不同地址（原文不抄录）。
- `100.64.`：命中 8 个文件。
- `tailscale`：27 个文件；`.local`：148 个文件（多为功能代码/文案）。

### 3. 私人域名与账号标识

- 私人域名搜索词（cococolo）：11 个文件，主代码含 `UplinkClient.kt`、`SeatUplinkFrames.swift`、`server.json`、`docs/public-mcp-self-hosting.md`，余为测试。
- 账号标识搜索词（huaerdaidai）：44 个文件（README/SUPPORT/AGENTS/工作流/安装脚本等）。

### 4. 设备足迹

- 小米：34 个文件；小米12：2 个测试文件（`AgentChatRouterTest.kt`、`DeviceUnavailableLabelTest.kt`）。
- MacBook：6 个文件；iPhone：35 个文件（多为功能/文档文案）。

### 5. 联系方式类

- `@gmail.com`：仅 2 处第三方声明文件；`@qq.com` / `@163.com` / `@outlook.com`：均为 0。
- 手机号：6 个文件；身份证：2 个文件；微信：2 个文件——均为功能预设/调研文档措辞，本段未核到具体号码。

### 6. 凭据形态（只记形态与位置类别，不抄录值，不判定真伪）

- `BEGIN PRIVATE KEY`：5 个文件（4 个测试资源 .pem + 1 个测试）；`BEGIN CERTIFICATE`：7 个测试资源；`BEGIN RSA`：1 处（`server/test_mcp_memory.py`）；`ssh-rsa`：0。
- `ghp_`：11 个文件；`github_pat_`：8 个文件；`AKIA`：2 个文件——集中于 SecretRedactor/测试/既有扫描报告（`docs/SECRET_SCAN_*.md`），本段未抄录值、未判定为真实令牌，清洗时需逐行复核。
- `password`：54 个文件；`api_key`：24 个文件；`secret`：230 个文件；`token`：483 个文件——多为代码引用；后两项搜索结果截断，计数为下限口径。

### 7. 敏感文件名

- `google-services.json`：0；`local.properties`：仅 .gitignore 提及。
- `.env`：54 个文件；`keystore`：149 个文件——为引用/忽略规则/签名流程文案，未见实际密钥文件入仓（树首 500 条内仅 CredentialStore 源码）。

### 8. 提交历史（元数据）

- 最近 100 条提交（2026-12-14，接口截断）作者均为 huaerdaidai-gif；提交信息未命中小米/私人/password/token/secret/本地路径/内网地址/域名/手机号/微信等关键词。

## 未覆盖项

1. 更早提交历史与历史版本文件内容：不在本段覆盖内，是后续分段的主要剩余面。
2. `secret` / `token` 两项搜索结果截断，完整命中集未盘点。
3. 提交历史仅最近 100 条（接口截断），更早提交信息未盘点。
4. 二进制文件内容、图片内嵌信息未盘点。
5. 树条目敏感文件名核查以树首 500 条抽样为主，未逐条核完全部 1649 条目。
6. 命中项的逐行语义判定（真伪、可达性、是否已失效）未做，属清洗单范围。

## 结论与风险优先级

当前树私人足迹以「已匿名化的 example-user 路径、测试夹具内网地址、设备名文案、私人域名与账号标识、`/home` 非通用片段 10 处」为主；未发现真实邮箱/手机号/身份证号形态与生产私钥入仓证据。此结论仅适用于上述检索范围，不适用于未覆盖项。

建议清洗优先级：

1. `/home` 非通用片段 10 处逐行复核；
2. 主代码 7 处内网地址与私人域名硬编码；
3. 设备名测试夹具；
4. 历史版本全量扫描（后续段）。

## 验证

- 全部搜索在固定 ref 上执行且未截断（`secret`/`token` 两项除外，已注明）。
- 轮 1 提交前复核 main 头变化：基线 `1f6924353d8cf708c09032c6fb1bf0e551a8f0ef`，盘点期间 main 推进至 `3c9a380272793f54a003111e338b64a24b05f17a`。
- 返工轮 2：本报告以独立分支提交，提交后以 compare（基线..分支头）与读回本文件核实仅新增本报告文件；无业务代码改动，故无测试可跑，不宣称 CI 绿。

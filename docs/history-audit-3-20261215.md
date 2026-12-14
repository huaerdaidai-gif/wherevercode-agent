# 历史私人足迹盘点（第 3 段）— 2026-12-15

任务：93ef88306f9d4c29b0a98b9716632829「历史清洗盘点3-20261215b」
基线：`huaerdaidai-gif/wherevercode-agent` main `1f6924353d8cf708c09032c6fb1bf0e551a8f0ef`
性质：只盘点，不改业务代码；本文件是本单唯一新增文件。未合 main、未部署。

## 0. 分段口径（重要假设）

goal、历史交接（空）与任务频道均未定义「第 3 段」的范围；频道仅见第 4 段
（933749e7，Muse 4）自报计划分支 `docs/history-audit-4-20261215`，亦未写分段定义。
为避免与客户端面（android/ios）重复，本段自定深挖范围为：

- `server/`（234 条目 / 218 文件）、`hand/`（4/3）、`scripts/`（34/30）、`tools/`（8/5）
- 根目录开源/发布文档与 `.github/workflows/`

并附全仓关键词计数作对照（全仓树 1649 条目：android 1019、server 234、ios 181、
docs 74、contracts 38、scripts 34、tools 8、channel-work 7、hand 4 等）。
若协调席原意是按提交时间分段或整仓复核，本报告的计数表仍可直接复用，
但深挖清单只覆盖上述目录，需另单补 android/ios/docs/contracts/channel-work。

方法：平台 GitHub 只读工具在基线 SHA 上 `github_list_tree` + `github_search_code`
（repo_archive 精确文本匹配，带行号）；密钥样式命中逐处抽查上下文分类。
本报告不抄录任何令牌、IP 地址、私人路径原文，只给文件与行号。

## 1. 全仓关键词计数（文件数，基线树）

| 词 | 全仓文件数 | 主要分布 |
|---|---|---|
| huaerdaidai（仓主账号名） | 44 | docs 14、android 10、server 6、channel-work 4、根文档 5、ios/scripts/tools/.github 各 1 |
| Funk（真人称呼） | 30 | android 11、server 8、ios 7、docs/channel-work 各 2 |
| wesly | 0 | — |
| cococolo | 11 | android/ios/server 各 3、docs 1、server.json 1 |
| v5.cococolo（生产域名） | 6 | android 3、ios 3；本段目录 0 |
| muse3 | 2 | android 2；本段 0 |
| Muse | 137（返回截断 100） | android 71、docs 20、channel-work 3、ios 3、contracts 2 |
| 机主 | 63 | android 26、ios 18、server 10、docs 7、tools/根 各 1 |
| 小米（个人设备） | 34 | android 24、server 4、docs/ios 各 3 |
| K70（个人设备） | 89 | android 65、docs 17、ios 6、scripts 1 |
| /Users/（个人路径形态） | 28 | android 20、ios 4、scripts 3、server 1（误报，见 §3） |
| /home/ | 10 | android 6、docs 2、scripts/server 各 1 |
| 192.168.（局域网地址形态） | 42 | android 32、ios 7、server 2、scripts 1 |
| 100.64.（Tailnet 地址形态） | 8 | android 3、ios/server 各 2、docs 1 |
| tailnet / Tailscale | 15 / 27 | 以 android/ios 为主，server 3/2 |
| @gmail.com | 2 | 均在 THIRD_PARTY_NOTICES（第三方署名，非仓主） |
| debug.keystore | 2 | OPEN_SOURCE_SECURITY_REVIEW.md、docs 1 |
| .keystore | 33 | android 14、ios 13、.github 2、scripts/根 各 1 |
| BEGIN PRIVATE KEY | 5 | 均 android（不在本段，未逐处分类） |
| ghp_ / github_pat_ / AKIA | 11 / 8 / 2 | 见 §3，本段均为正则/夹具 |
| xoxb- / Simular | 0 / 0 | — |
| ab6379bf（团队频道 ID 前缀） | 3 | android/docs/server 各 1 |
| wherevercode-v5-platform（旧平台仓名） | 17 | server 10、docs 7 |
| v5_ 前缀 | 131（截断口径外） | android 28、contracts 23、server 23、docs 12、ios 8 等 |

注：`sk-` 命中 163 文件绝大多数是 task-/disk- 等子串误报，未作足迹计数；
`Muse`/`v5_` 返回截断，分布为已返回部分。

## 2. 本段深挖清单（server/hand/scripts/tools/根/.github）

### 2.1 真人称呼与仓主账号
- `Funk`：server 8 文件——`server/platform.py`（14 处，行 1347/2750/3535/3977/4243…）、
  `server/test_public_pool.py`（1/427/592）、`server/test_platform.py`（233/473）、
  `server/test_evidence_binding.py`（154/277）、`server/awm/tests/test_evidence.py:73`、
  `server/test_nonce_rotation.py:70`、`server/test_supervision_card.py:57`、
  `server/web_seat_sites.py:338`。多为测试夹具/席位示例名，platform.py 内为业务代码注释或默认值，需清洗裁定。
- `huaerdaidai`：本段 15 文件——根 README 三语/SUPPORT/AGENTS/OPEN_SOURCE_RELEASE（仓链接，属正常开源署名）、
  `.github/workflows/android-signed-verify.yml:25`（仓库名守卫）、
  `server/platform.py`（9387/9388/13283/13284）、server 测试 5 文件（test_github_app_auth、
  test_github_tools、test_mcp_ci_status、test_mcp_composite_tools、test_mcp_outbox_idempotency，
  多为白名单/夹具仓名）、`scripts/run_e2e_wiring_tests.py:106`、
  `tools/zero-diff-gate/self-test-20261119.txt:3`（dated 证据文件）。

### 2.2 生产/团队标识
- `cococolo`：本段 4 文件——`server.json:3`、`server/test_oauth_authorize_csp.py:18`、
  `server/test_oauth_gemini_redirect.py:13`、`server/test_oauth_gemini_state.py:17`（OAuth 测试夹具域名）。
  生产域名 `v5.cococolo` 在本段 0 命中（仅 android/ios）。
- 频道 ID 前缀 `ab6379bf`：server 1 文件（全仓 3）。
- 旧仓名 `wherevercode-v5-platform`：server 10 文件；`v5_` 前缀 server 23 文件——
  改名清扫的遗留面，与个人足迹同属「历史包袱」，清洗时一并裁定。
- `机主`：server 10、tools 1 文件。

### 2.3 个人设备与网络
- `小米`：server 4 文件——`server/TERMUX_HAND_VERIFY.md`（3/107）、
  `server/docs/GITHUB_APP_SETUP.md:25`、`server/test_seat_governance_integration.py`（72/220/428）、
  `server/test_seat_state_governance.py`（70/120/126）。
- `K70`：本段仅 `scripts/test_device_management_regression.py`（10 处，396 起）。
- `192.168.`：`scripts/test_device_management_regression.py`（18 处）、
  `server/test_hand_server.py`（8 处）、`server/test_discovery.py`（53/57）——均为测试夹具地址形态，
  未抄录具体地址；清洗价值低，但属个人局域网拓扑示例。
- `100.64.`：`server/docs/SELFHOST_AUDIT_20261202.md:21`、
  `server/docs/selfhost-onboarding-wizard-20261208.md:110`（dated 审计文档内）。
- tailnet/Tailscale：`server/HAND_SERVER_PROTOCOL.md:10`、`server/hand_server.py:9`、
  `server/docs/SELFHOST_AUDIT_20261202.md`（13/21/354/361/364）、
  `server/docs/selfhost-onboarding-wizard-20261208.md`（7 处）。

### 2.4 个人路径形态
- `/Users/`：`scripts/benchmark_latency.py:6`（已参数化：环境变量拼路径，非硬编码真名）、
  `scripts/test_agent_closed_loop.py`（8/152）、`scripts/test_device_management_regression.py:31`；
  `server/acp_client.py:159` 为 qwen.github.io/users 误报。
- `/home/`：`scripts/test_p1_cross_device_fixes.py`（14/20/21）、`server/docs/GITHUB_APP_SETUP.md:34`。

### 2.5 dated 历史证据文件（本段）
- server/docs 8 个：EVIDENCE_BINDING_CONTRACT_20261201、SEAT_ACTIVE_INSTANCE_20261202、
  SELFHOST_AUDIT_20261202、WAKE_QUEUE_POISON_EVENT_PLAN_20261202、
  deploy-cleanroom-drill-20261203、dag-baseline-evidence-20261206/、
  selfhost-onboarding-wizard-20261208、MCP_GOVERNANCE_FINISH_20261209。
- tools 1 个：`tools/zero-diff-gate/self-test-20261119.txt`。
- 这类文件是「历史足迹」最集中处（生产拓扑、席位、设备、审计结论），
  清洗决策应先定：保留为公开审计记录，还是移出公开仓。

### 2.6 签名与发布
- `.keystore`：`.github/workflows/android-signed.yml`（47/48/69/80）、
  `android-signed-verify.yml`（60/67/78）、`scripts/release/android_release.py`（129/131/133）、
  `.gitignore:9`、`OPEN_SOURCE_SECURITY_REVIEW.md`（102/104，历史 debug.keystore 说明）。
  本段未见 keystore 文件本体（树中 server/hand/scripts/tools 无 .keystore/.jks 条目）；
  历史可达性以 OPEN_SOURCE_RELEASE.md 的既有警告为准，本单未查旧 refs。

## 3. 密钥样式抽查（本段）

- `server/platform.py:12620-12638`：`_MEMORY_SECRET_PATTERNS` 脱敏正则表
  （ghp_/github_pat_/sk-/AKIA/BEGIN PRIVATE KEY 等均为模式本身，非真实凭据）。
- `server/test_mcp_memory.py:209-240`：秘密拦截测试的合成样本（形状像令牌，属夹具）。
- `server/docs/AGENT_MEMORY_AND_HANDOFF_GUIDE.md:27`、
  `server/docs/SELFHOST_AUDIT_20261202.md:298`：文档中仅提及前缀名。
- 结论：本段抽查范围内未发现真实令牌/私钥；android 5 处 `BEGIN PRIVATE KEY`
  与全仓高熵串不在本段，未分类，不据此宣称全仓无秘密。

## 4. 提交历史面（可达范围）

- 平台 `github_list_commits` 单页上限 100、无分页参数：仅核到基线往前 100 提交
  （2026-12-14T00:32Z–17:37Z），作者全部为仓主账号 `huaerdaidai-gif`，
  提交信息中 Funk/wesly/cococolo/muse/小米/K70 均 0 命中。
- 更早历史、旧分支/tag/PR refs、作者邮箱面：本工具面不可达，未盘点。
  已知既有结论（仓内文档）：仓库公开且带完整开发历史，非干净快照发布
  （OPEN_SOURCE_SECURITY_REVIEW.md 2026-12-14 更正段）；历史 debug keystore
  可能仍可达（OPEN_SOURCE_RELEASE.md）。历史重写/refs 清理属协调席裁定，本单不执行。

## 5. 清洗优先级建议（仅建议，未执行）

1. 先裁定 dated 审计/证据文档（§2.5）去留——足迹密度最高。
2. `server/platform.py` 内 Funk 14 处与旧仓名/v5_ 前缀：业务代码面，改名清扫时一并处理。
3. 测试夹具中的真人称呼/设备名/频道 ID/局域网地址：批量替换为中性占位，风险低。
4. 根文档仓主链接、.github 仓库守卫：正常开源署名，建议保留。
5. 历史 refs 与旧 keystore 可达性：需仓主/协调席决策，工具面不足以在本单核实。

## 6. 未覆盖 / 阻塞说明

- 分段口径未定义（§0 假设）；android/ios/docs/contracts/channel-work 仅计数未深挖。
- 提交历史仅最近 100 条；旧 refs、作者邮箱、二进制文件内容、图片 EXIF 未查。
- 搜索为精确文本匹配：变形/拼接/编码后的足迹（如分片字符串）不在覆盖内。
- 以上均非执行阻塞：本段范围已盘完；扩大范围请另单或协调席确认分段定义。

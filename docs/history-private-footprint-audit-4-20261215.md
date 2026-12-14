# 历史私人足迹盘点（第 4 段）— 2026-12-15

任务：`933749e744f54eef88f284dd9de2573f`「历史清洗盘点4-20261215b」
基线：`main` @ `1f6924353d8cf708c09032c6fb1bf0e551a8f0ef`（全树 1649 条目）
性质：**只盘点不改**。本报告是本分支唯一新增文件，未修改任何既有文件、未清理、未合 main、未部署。

## 口径与限制（先读）

- 任务 goal 只写「盘点 wherevercode-agent 历史私人足迹第4段」，任务记录、历史交接（为空）、频道检索（`历史清洗`/`私人足迹`/单号均 0 命中）均未给出第 4 段的分段边界。为避免漏段，本次按**全仓当前树**盘点（分段的超集），并按顶层目录拆分计数，协调席可按实际分段截取对应行。
- 方法：在固定 SHA 上用仓库代码搜索（archive 精确文本匹配）逐词检索，只记录**文件数与路径**，不抄录任何疑似秘密值、邮箱、令牌或个人标识原文。
- 限制：① `keystore` 命中 149 文件、搜索只返回前 100（truncated），该行计数为下限拆分；② 二进制文件（APK/归档/图片）未做内容扫描；③ Git 历史只核了最近 100 个提交的作者字段与仓内既有审查文档结论，未做全历史 blob 扫描；④ 搜索为精确词表，未覆盖的私人词（如未列出的设备昵称）不在内。

## 结论摘要

当前树没有发现明文个人邮箱（163/qq 域 0 命中）、Drive 文件链接（0 命中）；`gmail.com` 2 命中均在第三方许可证文本。私人足迹主要集中在四类：**个人/生产标识残留**（仓库 owner 名、生产域名、频道 ID 前缀）、**个人设备与本地路径示例**（设备型号词、`/Users/`、`/home/`）、**历史过程文档**（dated 审计/验收/频道工作报告）、**秘密形态词**（绝大多数是脱敏器与测试夹具，属功能代码而非泄漏）。历史维度上，仓内 `OPEN_SOURCE_RELEASE.md` 已自述：历史共享 Android debug keystore 可能仍可从旧历史/refs 到达——这是清洗优先级最高的一项，且不在当前树搜索可见范围内。

## 分项盘点（文件数 @ 基线 SHA）

### A. 个人 / 生产标识

| 检索词 | 文件数 | 分布（顶层） | 判断 |
| --- | ---: | --- | --- |
| owner 名（huaerdaidai） | 44 | docs 14、android 10、server 6、channel-work 4、根文档 6、ios/scripts/tools/.github 各 1 | 多为仓库全名引用（README 徽章、AGENTS、安装脚本、URL 解析测试）；属公开仓库身份，清洗价值低，但 `channel-work/` 与 dated docs 内的引用随 C 类一并处理 |
| 生产域名（cococolo） | 11 | android 3、ios 3、server 3、docs 1、server.json 1 | 含主代码（UplinkClient、SeatUplinkFrames）与测试、server.json、self-hosting 文档。**建议逐处确认**：是公开自托管示例还是生产端点默认值；后者应改为占位/本地配置（与 OPEN_SOURCE_CONFIGURATION 口径一致） |
| 频道 ID 前缀（ab6379） | 3 | android 测试 1、docs 1、server 测试 1（6 处） | 真实频道标识进测试/审计文档。建议换合成 ID |
| 席位名（muse4） | 6 | android 3、ios 3 | 主代码与测试中的席位示例/映射。属内部席位命名，建议确认是否应泛化为示例席位名 |
| 个人邮箱域（163.com / qq.com） | 0 / 0 | — | 未发现 |
| gmail.com | 2 | THIRD_PARTY_NOTICES 2 | 第三方许可证文本，非个人足迹 |
| drive.google / docs.google | 0 / 0 | — | 未发现（与开源审查「已移除 Drive 文件 ID」结论一致） |

### B. 个人设备与本地路径

| 检索词 | 文件数 | 分布 | 判断 |
| --- | ---: | --- | --- |
| K70 | 89 | android 65、docs 17、ios 6、scripts 1 | 个人设备型号词渗透主代码注释、README、测试与文档。**量最大的一类**，清洗时需区分「设备兼容性说明」与「个人设备叙事」 |
| 小米 | 34 | android 24、server 4、docs 3、ios 3 | 同上，含主代码（AgentRecord、DeviceAgentForm、TeamMember 等） |
| Funk | 30 | android 11、server 8、ios 7、docs 2、channel-work 2 | 含 UI 资源与主代码；需确认是功能命名还是个人设备/实例名后决定 |
| /Users/ | 28 | android 20、ios 4、scripts 3、server 1 | 多为路径解析测试夹具（单文件最高 26 处）；需抽查是否含真实用户名，合成路径可保留 |
| /home/ | 10 | android 6、docs 2、scripts 1、server 1 | `docs/ios-triad-checklist.md` 一处 20 处命中，优先抽查 |
| C:\Users | 1 | android 测试 1 | 测试夹具 |
| tailscale / Tailnet | 27 / 15 | android 为主，ios/server/docs 也有 | 功能集成词本身非足迹；风险在是否硬编码了个人 Tailnet 地址——本次未检出地址形态，需清洗轮按 IP/主机名模式复扫 |

### C. 历史过程文档（dated 审计 / 验收 / 频道工作）

- `docs/` 65 个文件：含 `SECRET_SCAN_FULL.md`、`SECRET_SCAN_PRIVATE_REPO.md`、`CHANNEL_GOVERNANCE_AUDIT.md`、`DUAL_REPO_AUDIT.md`、`WAKE_ENGINE_AUDIT.md` 及大量 dated 文件（20261109–20261213）、`docs/p0/` 三轮验收 CSV/结果表、`docs/reviews/`、`docs/verification/`、4 张界面截图。
- `server/docs/` 15 个文件：含 dated 审计/契约/演练文档与 `dag-baseline-evidence-20261206/` 证据目录。
- `channel-work/` 6 个频道工作报告（p1/p3/phase2 等）。
- 检索词 `202612` 命中 24 文件（server 13、docs 5、android 5、ios 1），与上述 dated 文档互为印证。
- 判断：这类是「历史足迹」主体——记录了内部治理、席位、设备与验收过程。清洗决策应先定性：归档到私有仓 / 删除 / 脱敏保留，而不是逐词替换。截图（docs/images/ 4 张）需人工看图确认是否含真实频道/设备信息，本次未看图。

### D. 秘密形态词（多为功能代码，非泄漏）

| 检索词 | 文件数 | 判断 |
| --- | ---: | --- |
| keystore | 149（返回截断 100） | 绝大多数是 Android Keystore API 使用与签名流程代码/工作流；`.jks` 仅 `.gitignore` 1 处。当前树未见 keystore 文件本身（树清单口径），但历史 refs 风险见下 |
| PRIVATE KEY | 25 | 脱敏器（SecretRedactor）、测试夹具与安全文档表述；与开源审查「标记为脱敏测试夹具」结论一致，未见密钥材料形态 |
| ghp_ / github_pat_ / AKIA | 11 / 8 / 2 | 脱敏规则（SecretRedactor、server/platform.py）、令牌保护测试与 secret-scan 文档中的模式串；属防御代码 |
| ab6379 等真实 ID | 见 A | 唯一确认的「真实标识进仓」类 |

### E. 历史维度（非当前树）

- 最近 100 个提交作者均为同一 owner 账号（100/100），作者身份足迹与仓库公开身份一致。
- `OPEN_SOURCE_SECURITY_REVIEW.md`（基线 cdd0c1c9、673 文件）结论：当时工作树 gitleaks 0 命中，生产 IP/Tailnet/证书指纹/Drive ID 已移除；但**仓库历史仍含被移除的签名密钥与生产配置**。
- `OPEN_SOURCE_RELEASE.md` 现行口径：源码已公开，但**历史共享 Android debug keystore 可能仍可从旧历史或 refs 到达**，发布构建前检查仍有效。
- 本次未做全历史扫描，以上为仓内文档自述，未独立复核旧 refs 可达性。

## 清洗建议（仅建议，本单未执行）

1. **P0 历史 refs**：核旧分支/tag/PR refs 中 debug keystore 与生产配置的可达性，决定轮换/清理（机主裁定，涉及已装设备签名兼容）。
2. **P1 生产标识**：cococolo 11 处、频道 ID 3 处逐处定性，生产默认值改本地配置/占位，测试换合成 ID。
3. **P2 过程文档**：docs dated 审计、channel-work、server/docs 证据目录整类定性（私有归档或删除），截图人工看图。
4. **P3 设备叙事**：K70 89 + 小米 34 + Funk 30 处区分兼容性说明与个人叙事后批量泛化；`/Users/`、`/home/` 抽查真实用户名。
5. 保留：脱敏器/令牌保护测试中的秘密形态模式串、第三方许可证、仓库公开身份引用。

## 未验项

- 第 4 段分段边界未定义（已用全仓超集覆盖，需协调席确认截取口径）。
- 二进制文件内容、截图画面、全 Git 历史 blob、旧 refs 可达性均未独立核验。
- 词表外私人词未覆盖；Tailnet/IP 地址形态未按模式复扫。

# 历史私人足迹盘点（第 2 段）— 2026-12-15

- 任务：`27c2b9a8cdd846d68f52a9780e05515e`「历史清洗盘点2-20261215b」
- 席位：muse-2；边界：只盘点、不改（本报告为唯一新增文件，未改动任何足迹本身，未合 main、未部署）
- 仓库：`huaerdaidai-gif/wherevercode-agent`，基线 main `1f6924353d8cf708c09032c6fb1bf0e551a8f0ef`
- 交接状态：`memory_list(scope='task_handoff', task_id=本任务)` 为空；频道 `q=历史清洗` 无记录；项目记忆 17 条中无「盘点/足迹/清洗」先例。因此「第 2 段」的分段口径无交接定义，本报告按下方自定范围盘点，审查时请按此口径判定覆盖是否足够。
- 报告不抄录任何疑似密钥、令牌、主机名或用户名明文；命中只记路径、行号与类别。

## 1. 盘点范围与方法

| 面 | 方法 | 覆盖 |
| --- | --- | --- |
| 现树代码搜索 | `github_search_code`（ref=main）26 个类别词 | 私钥标记、令牌前缀、tailnet/局域网地址、生产域名、个人路径、keystore、邮箱域、Drive 链接等 |
| 目录树文件名 | `github_list_tree` main 及 android/ios/server/docs/scripts 子树 | main 共 1649 条，单次返回上限 500；ios 181、server 234、docs 74、scripts 34 全量，android 1019 只返回前 500（截断） |
| 提交历史 | `github_list_commits` main 最近 100 条 | 2026-12-14T00:32:33Z 至 2026-12-14T17:37:13Z；作者均为仓库所有者账号 |
| 敏感路径历史 | `github_list_commits(path=...)` 逐路径查 | `android/debug.keystore`、`debug.keystore`、`.env`、`android/app/debug.keystore`、`keystore.properties`、`local.properties` |
| 既有审计文档 | 读 `OPEN_SOURCE_RELEASE.md`、`OPEN_SOURCE_SECURITY_REVIEW.md`（含 2026-12-14 更正节）、`OPEN_SOURCE_CONFIGURATION.md`、`docs/SECRET_SCAN_FULL.md`、`docs/SECRET_SCAN_PRIVATE_REPO.md` | 与本轮结果对照，避免重复结论 |

未覆盖（工具边界，明说不推断为干净）：全历史逐提交 diff 扫描（连接器无此能力）、100 条之前的提交信息、android 子树 500 条之后的文件名、二进制/图片内容、其他分支与 tag、PR/issue 正文、CI 日志与工件。

## 2. 真私人足迹（建议清洗，待协调席裁定）

1. **Tailnet 主机名进公开文档**：`docs/channel-alignment-full-20261126.md` L21 含一个具体的 `*.ts.net` MCP 地址（本报告不抄录）。同仓 `server/docs/SELFHOST_AUDIT_20261202.md` L21 称源码与部署单元无 tailnet 地址——该结论对 docs 不成立，清洗时两处口径需一并更正。
2. **本机绝对路径含用户名段**：`docs/ios-triad-checklist.md` L16-L19 多处 `file:///data/data/com.termux/files/home/<用户名>/wherevercode-agent/...` 链接；`server/docs/GITHUB_APP_SETUP.md` L34 示例私钥路径同为 Termux home 绝对路径。`/home/` 类别共命中 10 个文件，其余为测试夹具路径。
3. **生产端点默认值**：`v5.cococolo.xyz` 命中 6 个文件，含主代码默认值 `android/.../uplink/UplinkClient.kt` L21 `DEFAULT_URL` 及 iOS 对应服务与测试。与 `OPEN_SOURCE_CONFIGURATION.md`「公开构建不含生产平台地址」的口径不一致，属已知生产域名足迹，是否保留为产品默认端点需机主裁定，本单不改。
4. **设备/真机叙事文档**：`docs/channel-alignment-full-20261126.md`、`docs/ios-triad-checklist.md` 等含具体机型、build 号、截图路径与哈希、设备角标名。此类为开发过程足迹，非凭证；清洗与否属编辑裁定。
5. **局域网地址字面量**：`192.168.` 命中 42 个文件，含主代码 `PlatformAgent.kt`、`WebSeat.kt`、`hand_server.py` 与大量测试；`10.0.` 8 个、`172.16.` 5 个，多为测试/发现逻辑示例。未逐行区分真实家庭网段与示例网段，列为待复核而非确认泄露。

## 3. 类别命中但属预期（非泄露）

- 私钥标记：`BEGIN PRIVATE KEY` 5 个文件，均为 TLS 测试夹具（`android/app/src/test/resources/.../tls-*-key.pem` 4 个 + 集成测试 1 个），与 2026-12-14 安全复核结论一致。`BEGIN RSA PRIVATE KEY` 1 处在 `server/test_mcp_memory.py` L217，为脱敏测试的截断桩字符串。EC/OpenSSH 私钥标记 0 命中。
- 令牌前缀：`ghp_` 11、`github_pat_` 8、`AKIA` 2、`AIza` 1、`sk-proj-` 2、`xoxb-` 0；命中路径集中在 `SecretRedactor.kt`、令牌保护测试、`server/platform.py` 的脱敏规则与既有扫描报告，未见可用真实令牌形态（本轮只核路径类别，未抄值；与 `docs/SECRET_SCAN_*.md` 结论一致）。
- `keystore` 字面 149 个文件、`.keystore` 33 个，均为签名配置/忽略规则/文档引用；`debug.keystore` 仅 2 处文档提及。敏感路径历史 6 条全为 0 提交，与安全复核「debug.keystore 不在公开历史」一致。
- 邮箱域：`@gmail.com` 仅第三方许可文本 2 处；`@qq.com`、`@163.com`、`@outlook.com` 0 命中。`drive.google.com`、`docs.google.com` 0 命中（旧 Drive 更新文件 ID 已移除，与复核一致）。
- 最近 100 条提交：作者单一，提交信息未见邮箱、地址、口令类字面（仅 1 条含 "private-chat" 功能描述）。

## 4. 与既有结论的关系

- 2026-12-14 安全复核的现树重扫结论（无私钥标记外泄、无令牌形态、无 keystore/.env 文件）在本轮基线仍成立，唯一新增口径差是其未覆盖 docs 里的 tailnet 主机名与 Termux 绝对路径（§2.1、§2.2）。
- 本仓为公开仓且携带完整开发历史（复核更正节已确认）；现树清洗不能消除历史中已出现的上述足迹，是否做历史重写/快照仓属机主裁定，`AGENTS.md` 明令未经批准不重写历史，本单未做。

## 5. 建议的后续清洗顺序（仅建议，未执行）

1. 先裁定生产端点默认值（§2.3）与设备叙事文档（§2.4）的保留口径。
2. 现树替换 tailnet 主机名与 Termux 绝对路径为占位符，并更正 SELFHOST_AUDIT 的对应结论句。
3. 逐行复核 42 个 `192.168.` 命中，区分示例网段与真实网段。
4. 若要清历史：另行批准后做全历史扫描（需本地克隆 + gitleaks 类工具，连接器做不到），再决定重写或快照。

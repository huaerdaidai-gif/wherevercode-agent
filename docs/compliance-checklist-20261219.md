# 合规核查清单与问题报告（2026-12-19）

- 任务：开源优化 T4 路线图与合规（`69ac44d5588c4ea79600f40038271528`）
- 基线：main `fa67cd826278e5ea28e11ad2172ca6c041535d15`（332 合包）
- 范围：LICENSE 与协议说明、第三方依赖及许可证（对照 `THIRD_PARTY_NOTICES/`）、
  隐私/安全/凭据处理说明、全仓公开文档的功能承诺与 332 状态一致性。
- 方法：逐文件读取根目录公开文档与构建声明（`android/app/build.gradle.kts`、
  `android/build.gradle.kts`、`android/settings.gradle.kts`、`ios/Package.swift`），
  核对相对链接目标是否存在；未做全仓密钥扫描、未重新解析 Gradle 传递依赖图
  （见文末 NOT_RUN）。

## 结论摘要

协议与隐私/安全/凭据说明总体一致；主要问题是**文档时效漂移**（日文 README、
两份 2026-11-12 的历史审查文档、开源构建配置中的 workflows 描述）与
**第三方声明未跟上当前依赖**（ZXing、Rhino 缺失，Chaquopy 已移除仍按现行列示）。
本分支已修复 T4 范围内的问题；属 T1/T2/T3 范围的只报告、不代改，避免跨线冲突。

## 核查清单

| # | 项目 | 结果 | 证据 / 说明 | 处置 |
| --- | --- | --- | --- | --- |
| 1 | 仓库协议 | ✅ 一致 | `LICENSE` 为 Apache License 2.0 全文；README 徽章、`TERMS.md`、`THIRD_PARTY_NOTICES/README.md` 均称 Apache-2.0 | 无需改 |
| 2 | NOTICE | ✅ 一致 | `NOTICE` 指向 `THIRD_PARTY_NOTICES/`，并说明 Termux 二进制不随源码快照分发 | 无需改 |
| 3 | 第三方声明：ZXing | ❌ 缺失 | `android/app/build.gradle.kts` 声明 `com.google.zxing:core:3.5.3`（`PairingScanActivity.kt` 实际使用），`THIRD_PARTY_NOTICES/README.md` 未列 | 本分支补列（Apache-2.0） |
| 4 | 第三方声明：Rhino | ❌ 缺失 | `testImplementation("org.mozilla:rhino:1.8.1")`（仅测试，不进 APK），声明未列；MPL-2.0 全文已在 `android/MPL-2.0.txt` | 本分支补列并注明 test-only |
| 5 | 第三方声明：Chaquopy | ⚠️ 过时 | 现行构建文件已无 Chaquopy 插件（原生 Hand 已去除该依赖，README 亦如此表述），声明仍按现行依赖列 Chaquopy/CPython/certifi | 本分支标注为历史项，保留许可证文本不删 |
| 6 | 第三方声明：其余 Android 依赖 | ✅ 基本一致 | AndroidX/Compose/Room/Kotlin/coroutines/JSch/JUnit/Robolectric/org.json 与声明的许可证族对应；KSP 插件未单独列 | 本分支补 KSP 一行；传递依赖未重新解析（NOT_RUN） |
| 7 | iOS 第三方依赖 | ✅ 无 | `ios/Package.swift` 无外部 SPM 依赖，仅链接系统 `sqlite3` | 本分支在声明中明示 |
| 8 | 服务端第三方依赖 | ✅ 未发现 | `server/` 未检出 requests/flask/fastapi/websockets 等第三方导入；无 requirements/pyproject | 仅抽查常用库，全量导入审计 NOT_RUN |
| 9 | 隐私说明 | ✅ 一致 | `PRIVACY.md`：无官方云服务、不收集数据、无广告/统计/遥测、第三方 AI 按其政策处理；与 README「不绑定官方服务器」一致 | 无需改 |
| 10 | 安全/凭据说明 | ✅ 一致 | `SECURITY.md`（私下报告、勿提交令牌/密钥、targetSdk 28 取舍）、`OPEN_SOURCE_CONFIGURATION.md`（公开构建不内置生产地址/频道/指纹/签名凭据）口径一致 | 无需改（但见 #13） |
| 11 | 使用条款/支持 | ✅ 一致 | `TERMS.md` 按现状提供、无官方托管；`SUPPORT.md` 指向 GitHub Issues 与 `SECURITY.md`，链接目标存在 | 无需改 |
| 12 | README 中/英状态段 | ⚠️ 落后 | 仍写「318 包 · 2026-12-17」、v0.5.20 无二进制附件；332 已合包但真机 `NOT_RUN`，更新时须保留未验标注 | 报告 T1（README 线），本分支只改路线图段为指针 |
| 13 | 开源构建配置时效 | ⚠️ 过时 | `OPEN_SOURCE_CONFIGURATION.md` 称公开快照不含 GitHub Actions workflows；现仓 `.github/workflows/` 已有 7 个 workflow | 报告协调者/T2，建议改述为现行 CI 说明 |
| 14 | 历史审查文档时效 | ⚠️ 过时 | `OPEN_SOURCE_SECURITY_REVIEW.md`（2026-11-12）称仓库仍 Private；`OPEN_SOURCE_RELEASE.md` 的 2026-11-12 门禁段称 Android workflow 已移除、发布前勿公开，与文首「源码已发布」矛盾 | 报告协调者：建议加「历史记录」横幅或更新门禁段 |
| 15 | README 日文版 | ❌ 与中/英矛盾 | `README.ja.md` 写 v0.5.25 / Build 278 且「提供 APK 与未签名 IPA」，与中/英「v0.5.20 无二进制附件」直接冲突，属虚假下载承诺风险 | 报告 T1 优先修复；本分支仅改日文版路线图段为指针，下载口径未代改 |
| 16 | 未验功能表述 | ✅ 中/英合规 | README 中/英对 GPT/Gemini、opencode 中继、NAT、iOS 前台主机均标 `NOT_RUN`/未验；27 家文档标候选/`NOT_RUN` | `ROADMAP.md` 沿用同一口径 |
| 17 | 贡献入口 | ⚠️ 偏薄 | `CONTRIBUTING.md` 约 1.1k；无 `.github/ISSUE_TEMPLATE/`、无 PR 模板 | 属 T3 范围，报告不代改 |
| 18 | 路线图双处漂移 | ✅ 本分支已修复 | 原路线图只存在于三语 README 且内容不一致（日文版条目不同） | 本分支新建 `ROADMAP.md` 为唯一事实源，中/英/日三语 README 路线图段均改指针 |
| 19 | 相对链接 | ✅ 本分支文件 | 本分支新增/修改文件中的相对链接逐一核对目标存在（LICENSE、PRIVACY、SECURITY、TERMS、SUPPORT、CONTRIBUTING、OPEN_SOURCE_CONFIGURATION、THIRD_PARTY_NOTICES/README、本文） | 全仓历史文档死链全量扫描 NOT_RUN |
| 20 | 密钥/个人信息 | ✅ 已读文档内未见 | 本轮逐读的公开文档未见令牌、私钥、个人账号或真实对话内容 | 全仓密钥扫描 NOT_RUN（历史扫描见 `docs/SECRET_SCAN_*.md`） |
| 21 | 跨线一致性：Python 要求（T3） | ⚠️ 残留矛盾，T3 续单已 approve、待集成 | T3 分支 `43448d6eb8296c8a3ca284edcf44ae15d48324e7` 的 `android/README.md` 已删 Chaquopy/Python 构建要求，但同分支 `CONTRIBUTING.md` Android 行仍列 Python 3.11 为必需，口径冲突；T3 原单因此 changes_requested、轮数用完转 needs_decision。实查 CI `android.yml` 全量 JVM 单测（含 Hand E2E）确用 Python 3.11 + `cryptography`，构建 App 则不需要 | T3 续单 `57eb0f78804a43358edc0672ffb83034` 的 `07219f3e866a29d9f62f9c3f259fd69f18864a56` 统一为「构建不需要、全量单测需要」，已获高级复审 approve；尚未合入 main，跨线集成仍未闭环，合入后回读 main 全文确认前不得称已完全闭环 |
| 22 | 构建工具版本：Gradle | ⚠️ 版本漂移，待集成统一 | 本分支 `README.md`/`README.en.md` Android 要求仍写 Gradle 8.2.1；CI `android.yml` 四处 `setup-gradle` 均为 8.0，T3 分支 `CONTRIBUTING.md`/`android/README.md`/`README.md` 为 8.0，其 `README.en.md` 原亦 8.2.1、已由 T3 续单 `07219f3e…` 改 8.0 | 归 T1/T3：集成合并时中/英 README 一律以 CI 的 Gradle 8.0 为准，本分支不跨线代改 README；合并后须回读三语 README 与 CONTRIBUTING 确认无 8.2.1 残留 |

## 本分支已修复（T4 范围）

1. 新建 `ROADMAP.md`：已完成/进行中（`NOT_RUN`）/计划中/非目标，唯一事实源。
2. `README.md`、`README.en.md`、`README.ja.md` 路线图段改为指向 `ROADMAP.md`
   的短指针，防漂移（三语统一完成，`ROADMAP.md` 为全仓唯一事实源）。
3. `THIRD_PARTY_NOTICES/README.md`：补 ZXing、Rhino（test-only）、KSP；
   Chaquopy 段标注为历史项；明示 iOS 无第三方 SPM 依赖。
4. 新增本清单。

## 待其他线/协调者处理（只报告）

- T1：README 三语状态段更新到 332（保留 `NOT_RUN`）、日文版下载承诺纠正、效果图。
- T2：安装配置文档；`OPEN_SOURCE_CONFIGURATION.md` workflows 描述更新。
- T3：CONTRIBUTING 扩充、Issue/PR 模板。
- 跨线待修（GPT 高级复审 2026-12-19，清单 #21/#22）：`android/README.md`
  开头曾将 Chaquopy 15.0.1 / Python 3.11 列为当前构建要求，T3 分支
  `43448d6eb8296c8a3ca284edcf44ae15d48324e7` 已删该构建要求；但同分支
  `CONTRIBUTING.md` 仍列 Python 3.11 为 Android 必需，残留矛盾未闭环，
  T3 原单 changes_requested 且轮数用完。T3 续单
  `57eb0f78804a43358edc0672ffb83034` 已推
  `07219f3e866a29d9f62f9c3f259fd69f18864a56`：两文件统一为「构建 App
  不需要 Python/Chaquopy、全量 JVM 单测（含 Hand E2E）需要 Python 3.11 +
  `cryptography`（与 CI 一致）」，并把 `README.en.md` Gradle 8.2.1 改
  8.0；该续单已获高级复审 approve，尚未合入 main，跨线集成仍未闭环，
  合入后回读 main 全文确认。Gradle
  漂移另见 #22：本分支中/英 README 仍 8.2.1，集成时以 CI 8.0 统一，
  合并后回读 main 全文为准。
- 协调者：`OPEN_SOURCE_RELEASE.md` / `OPEN_SOURCE_SECURITY_REVIEW.md` 历史横幅；
  公开 Release 安装包与发版决策（不在本任务授权内）。

## NOT_RUN 清单

- 332 真机功能（四家频道/设置/opencode/熄屏）：`NOT_RUN`，与本线并行验证。
- Gradle 传递依赖图重新解析与逐件 POM 许可证复核：未运行（沿用既有声明 + 直接依赖核对）。
- 全仓密钥扫描、全仓历史文档死链扫描、服务端全量导入审计：未运行。
- 本分支 CI：以推送后 exact SHA 的 workflow 结果为准（skipped 不计通过）。


## 集成统一（2026-12-19）

- #21/#22 与日文下载承诺 #15 已在开源优化集成分支统一：三语 README Gradle 改为 CI 的 8.0、路线图段收口为 ROADMAP.md 指针、日文下载段与中/英一致指向 v0.5.8-332 Release；合入 main 后以 main 全文为准。

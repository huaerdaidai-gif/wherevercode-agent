# 上下文治理 / 抽屉 27 家盘点（muse4，2026-12-18；第 2 轮返工版）

任务：`13aee1892627415a99d3e6cb87b88011`「上下文治理抽屉27家-20261218」
仓库：`huaerdaidai-gif/wherevercode-agent`
基线：main `cf9037f3312cd78bfed587faa3c53fc187f2e04e`
分支：`feat/context-drawer27-muse4-20261218`
第 1 轮交付头 `e2f5679e452ae580d1a6e03d9eb990d96b4a54c9` 被 GPT 初审
changes_requested；本版按初审与协调双轴定案修正。

## 双轴分类（两轴并列，不混算）

- **业务轴（Funk 2026-12-18 定案）**：27 家 = 4 专用 + 23 通用。
  4 家专用适配 = Claude（claude）、ChatGPT（gpt）、Gemini（gemini）、
  豆包（doubao）——依据：内嵌版已登录这 4 家先做频道搬运专用适配
  （GPT 样板、其余三家复用），其余 23 家按通用引擎评估沿用 GPT 模式。
  23 家通用名单：meta, grok, muse, deepseek, qwen, kimi, copilot, perplexity, poe, mistral, huggingchat, falcon, sarvam, sakana, zhipu, wenxin, yuanbao, minimax, xinghuo, stepfun, qwen-global, kimi-global, zhipu-global。
- **代码 driver 轴（代码事实，不改写）**：27 家 = 9 专用驱动 + 18
  通用驱动。`DEDICATED_PROVIDER_IDS`（WebSeat.kt 1476–1479 行）9 家：
  claude、gemini、gpt、grok、muse、doubao、deepseek、qwen、kimi；
  其余 18 家 effectiveDriverId = `generic-web`。
- 两轴不一致是口径不同、不是错误：第 1 轮文档把 driver 轴 9+18
  当业务分类，已按本节拆轴修正。例：grok/muse/deepseek/qwen/kimi
  业务轴属 23 通用、driver 轴已有专用驱动；doubao 两轴都专用。
- 内置 27 家 = `WebSeatPresets.ALL`（WebSeat.kt 1351–1470 行），
  **不含用户自助加站**（自助加站是 WebSeatCustomSite 独立存储，
  不进 ALL、不计入 27）。
- effectiveDriverId 由 `WebSeatDriverKind.forProvider`
  （WebSeat.kt 986–1002 行）决定；脚本来源为内置脚本集
  `WebSeatScriptLibrary.builtinSet`（2016–2040 行），已装驱动包
  可按字段覆盖（410–414 行 scriptSet），表中记内置来源。
- verificationLevel 未标注者取数据类默认值
  `second_batch_unverified`（WebSeat.kt 1340 行）。
- 计数闭合：业务 4+23=27；driver 9+18=27；verificationLevel
  verified 3 + first_batch_unverified 8 + second_batch_unverified
  16 = 27。

| # | providerId | 名称 | 业务轴 | driver 轴 | effectiveDriverId | 脚本来源（内置） | verificationLevel |
|---|---|---|---|---|---|---|---|
| 1 | claude | Claude | 专用 | 专用驱动 | claude-web | ClaudeSeatScripts | verified |
| 2 | gemini | Gemini | 专用 | 专用驱动 | gemini-web | SiteSeatScripts.scriptSet("gemini") | verified |
| 3 | gpt | ChatGPT | 专用 | 专用驱动 | gpt-web | SiteSeatScripts.scriptSet("gpt") | verified |
| 4 | meta | Meta AI | 通用 | 通用驱动 | generic-web | GenericSeatScripts（genericSet） | second_batch_unverified |
| 5 | grok | Grok | 通用 | 专用驱动 | grok-web | SiteSeatScripts.scriptSet("grok") | second_batch_unverified |
| 6 | muse | Muse | 通用 | 专用驱动 | muse-web | SiteSeatScripts.scriptSet("muse") | second_batch_unverified |
| 7 | doubao | 豆包 | 专用 | 专用驱动 | doubao-web | SiteSeatScripts.scriptSet("doubao") | first_batch_unverified |
| 8 | deepseek | DeepSeek | 通用 | 专用驱动 | deepseek-web | SiteSeatScripts.scriptSet("deepseek") | first_batch_unverified |
| 9 | qwen | 千问 | 通用 | 专用驱动 | qwen-web | SiteSeatScripts.scriptSet("qwen") | first_batch_unverified |
| 10 | kimi | Kimi | 通用 | 专用驱动 | kimi-web | SiteSeatScripts.scriptSet("kimi") | first_batch_unverified |
| 11 | copilot | Microsoft Copilot | 通用 | 通用驱动 | generic-web | GenericSeatScripts（genericSet） | second_batch_unverified |
| 12 | perplexity | Perplexity | 通用 | 通用驱动 | generic-web | GenericSeatScripts（genericSet） | second_batch_unverified |
| 13 | poe | Poe | 通用 | 通用驱动 | generic-web | GenericSeatScripts（genericSet） | second_batch_unverified |
| 14 | mistral | Mistral Le Chat | 通用 | 通用驱动 | generic-web | GenericSeatScripts（genericSet） | first_batch_unverified |
| 15 | huggingchat | HuggingChat | 通用 | 通用驱动 | generic-web | GenericSeatScripts（genericSet） | first_batch_unverified |
| 16 | falcon | Falcon / TII | 通用 | 通用驱动 | generic-web | GenericSeatScripts（genericSet） | second_batch_unverified |
| 17 | sarvam | Sarvam | 通用 | 通用驱动 | generic-web | GenericSeatScripts（genericSet） | second_batch_unverified |
| 18 | sakana | Sakana Chat | 通用 | 通用驱动 | generic-web | GenericSeatScripts（genericSet） | first_batch_unverified |
| 19 | zhipu | 智谱清言 | 通用 | 通用驱动 | generic-web | GenericSeatScripts（genericSet） | second_batch_unverified |
| 20 | wenxin | 文心一言 | 通用 | 通用驱动 | generic-web | GenericSeatScripts（genericSet） | second_batch_unverified |
| 21 | yuanbao | 腾讯元宝 | 通用 | 通用驱动 | generic-web | GenericSeatScripts（genericSet） | first_batch_unverified |
| 22 | minimax | MiniMax Agent | 通用 | 通用驱动 | generic-web | GenericSeatScripts（genericSet） | second_batch_unverified |
| 23 | xinghuo | 讯飞星火 | 通用 | 通用驱动 | generic-web | GenericSeatScripts（genericSet） | second_batch_unverified |
| 24 | stepfun | 阶跃 AI | 通用 | 通用驱动 | generic-web | GenericSeatScripts（genericSet） | second_batch_unverified |
| 25 | qwen-global | Qwen Chat（海外） | 通用 | 通用驱动 | generic-web | GenericSeatScripts（genericSet） | second_batch_unverified |
| 26 | kimi-global | Kimi（海外） | 通用 | 通用驱动 | generic-web | GenericSeatScripts（genericSet） | second_batch_unverified |
| 27 | zhipu-global | Z.ai（智谱国际） | 通用 | 通用驱动 | generic-web | GenericSeatScripts（genericSet） | second_batch_unverified |

## 现状缺口

- 上下文：`brain/ContextManager.kt` 默认 24000 估算 token 预算；
  第 3 轮起生产路径已接线自适应判定：BrainEngine 组装前从适配
  入口解析 provider 真实 capability（adapter 自报
  `maxContextTokens` / `/models` 模型元数据 `contextTokens`，
  generic 客户端已解析 context 字段），ContextManager.build
  实际调用 `evaluateAdaptive` 并按有效容量触发阈值收紧预算；
  容量未知时 percent=null、保守回退，绝不猜上限。独立/续聊/
  摘要续新的完整产品流程与结构化检查点落库仍未完成。
- 抽屉：`ui/DrawerController.kt` 只有单个 `moreExpanded` 开关；
  分组级折叠纯逻辑已补（见下），**持久化与 UI 接线尚未完成**，
  27 家统一样式抽屉未落地、测试遗迹未清。
- 设备当值：此前无可测判定层；本轮纯逻辑已补，未接线、未实测。
- 真机探针 anchors：本席无真机，**NOT_RUN**。站点 anchors 必须
  真机探针后才能写，禁止凭经验猜选择器。

## 本轮落地（纯逻辑 + 负例测试；上下文判定第 3 轮已接线，抽屉/当值仍纯逻辑）

- `brain/ContextLifecyclePolicy.kt`：provider capability
  （来源分 vendor/model-metadata/unknown，未知不伪造容量）；
  按可用上限自适应 70–80% 触发摘要/续新，截断/溢出错误反馈
  下调有效容量估算与触发阈值；估算永不标真实；percent 溢出
  安全（BigInteger，usedTokens 接近 Long.MAX_VALUE 不溢出）；
  checkpoint 含 conversationId/旧 conversation id/providerId、
  confirmed/unconfirmed 分栏、SHA-256 内容哈希完整性校验
  （缺字段/错会话/错 provider/目标不匹配/新旧同 id/空条目/
  重复/串栏/截断/哈希不符逐项报码）；续新首轮重述目标，
  任一不匹配 abort；assistant 候选零/多/无正面证据一律不选。
- `core/agent/DeviceDutyPolicy.kt`：默认不当值、只认显式切换、
  并列歧义无人当值；**instanceId 全局唯一契约**——同一
  instanceId 跨账号/跨席位出现即全部作废（fail-closed），
  isOnDuty 须账号+席位+instanceId 三者一致。
- `ui/DrawerGroupCollapse.kt`：分组默认折叠、按组记忆、稳定
  编解码；坏数据负例（未知组、空已知集、重复项、空段、非法
  字符、超长 id）一律丢弃/拒绝、永不抛错。仅纯逻辑，
  持久化与 UI 未完成，不得宣称已落地。
- 对应单测三份，负例覆盖上述每一项。

## 未完成（不声称通）

- 上下文自适应判定已接生产路径，但各 adapter 自报
  `maxContextTokens` 现多为 null、`/models` 是否带 context 字段
  因家而异，未报即未知保守回退，不宣称各家容量已实测；抽屉
  持久化/UI、23 家通用引擎升级均未做。
- 真机探针 anchors 与 27 家真机闭环：NOT_RUN；设备当值未实测。
- iOS 双端对齐：本轮仅 Android 纯逻辑，未做 iOS。
- 不合 main、不出包、不部署；CI 绿仅代表单测/构建，≠ 功能通，
  CI 中 skipped 项目不计作通过。

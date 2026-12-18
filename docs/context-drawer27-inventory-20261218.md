# 上下文治理 / 抽屉 27 家 R0 盘点（muse4，2026-12-18）

任务：`13aee1892627415a99d3e6cb87b88011`「上下文治理抽屉27家-20261218」
仓库：`huaerdaidai-gif/wherevercode-agent`
基线：main `cf9037f3312cd78bfed587faa3c53fc187f2e04e`（已核 branch head 一致）
分支：`feat/context-drawer27-muse4-20261218`

## 27 家实证（代码，不是猜测）

来源：`android/app/src/main/java/wherevercode/agent/core/webseat/WebSeat.kt`
`WebSeatPresets.ALL`（1351–1470 行）共 27 家：

claude、gemini、gpt、meta、grok、muse、doubao、deepseek、qwen、kimi、
copilot、perplexity、poe、mistral、huggingchat、falcon、sarvam、sakana、
zhipu、wenxin、yuanbao、minimax、xinghuo、stepfun、qwen-global、
kimi-global、zhipu-global。

- 专用驱动：`DEDICATED_PROVIDER_IDS`（1476–1479 行）9 家：
  claude、gemini、gpt、grok、muse、doubao、deepseek、qwen、kimi。
- 通用驱动：27 − 9 = 18 家。
- **口径不一致（待协调确认）**：任务文本写「23 家通用引擎评估」，
  与代码实证的 18 家通用不一致。本轮按代码实证记录，不猜 23 的构成；
  请 Muse 总协调确认 23 的口径（是否含目录外自助加站等）。
- verificationLevel 实证：verified = claude、gemini、gpt；
  first_batch_unverified = doubao、deepseek、qwen、kimi、mistral、
  huggingchat、sakana、yuanbao；其余未标注。

## 现状缺口

- 上下文：`brain/ContextManager.kt` 固定 24000 估算 token 预算
  （37 行）+ 最旧轮压缩（184–203 行）；无 60/70/80/85 自适应分级、
  无独立/续聊/摘要续新模式判定、无结构化检查点校验。
  估算永不冒充厂商用量（该文件 13–17 行已有口径，本轮沿用）。
- 抽屉：`ui/DrawerController.kt` 只有单个 `moreExpanded` 开关
  （42、135 行），`ui/DrawerPrefsDatabase.kt` 只持久化该单开关；
  无分组级折叠状态。27 家统一样式 UI 尚未接线。
- 设备当值：代码树中未见当值（duty）策略实现（文件名级盘点）；
  「只认 Funk 显式切换、默认不当值、一账号一席位多实例一台当值」
  此前无可测判定层。
- 真机探针 anchors：本席无真机，**NOT_RUN**。每级正面 assistant
  角色证据、零候选不猜先落判定层；站点 anchors 必须真机探针后
  才能写，禁止凭经验猜选择器。

## 本轮落地（阶段 A 地基，纯逻辑 + 负例测试）

- `brain/ContextLifecyclePolicy.kt`：60/70/80/85 分级；真实/估算/
  保守回退三 basis，未知容量 percent 恒 null 不伪造；独立新开/
  话题续聊/超限摘要续新模式；结构化检查点完整性校验（完整 40 位
  SHA 等）；assistant 候选零候选/多候选/无正面证据一律不选。
- `core/agent/DeviceDutyPolicy.kt`：默认不当值；只认显式切换；
  多实例序号最大者当值，并列歧义无人当值不猜；按账号+席位独立。
- `ui/DrawerGroupCollapse.kt`：分组默认折叠、按分组记忆（切换站点
  不重置）、稳定编解码、坏数据回默认、未知分组丢弃（清遗迹）。
- 对应单测三份，含负例清单：未知容量伪造百分比、估算冒充真实、
  短 SHA 检查点、零/多候选、无正面证据、默认当值、并列切换、
  空身份、抽屉坏编码、未知分组、重复展开。

## 未完成（不声称通）

- 真机探针 anchors 与 27 家真机闭环：NOT_RUN。
- 27 家统一样式 UI 接线（DrawerView/CommonDrawerSheet）与清测试
  遗迹的真机核对：未做，等阶段 A 接口冻结。
- 23 家通用引擎口径确认与沿用 GPT 模式更新：待协调确认口径后评估。
- iOS 双端对齐：本轮仅 Android 纯逻辑，未做 iOS。
- 不合 main、不出包；CI 绿仅代表单测/构建，≠ 功能通。

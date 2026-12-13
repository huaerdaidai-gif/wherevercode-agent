# 单聊中间区双端折叠/芯片对齐规范（2026-12-13）

范围严格最小：只改单聊中间消息区。顶栏、输入区、本机沙盒胶囊、
任务中心独立按钮全部原样；频道不动；不加助手/指挥/自动路由。

## 中间区形态（Android / iOS 同口径）

1. 去掉重复 working 任务卡和常驻三按钮（暂停任务 / 任务中心 / 交付成果）。
   暂停、进任务中心、看成果走既有独立入口，不在每条回复下常驻。
2. 一条用户消息只对应一轮回复，不重复出卡：同一轮次只保留第一张卡，
   同一任务跨轮次也只保留第一张（`dedupeTurnCards`）。
3. 过程收成一行「已处理 Ns ›」折叠，点开看步骤；无步骤不显示折叠行，
   时长未知只报步数（「已处理 N 步 ›」），不编造秒数；≥60s 写「Xm Ys」。
4. 结论正文直露，状态做行内标签（进行中 / 排队中 / 已暂停 / 审查中 /
   已完成 / 失败 / 已取消）。`working`、`P0` 等内部字段永不外露；
   未知状态宁可不显示，也不原样贴出。
5. 交付成果做回复末尾文件芯片：文件名 + 粗粒度类型（文档 / 图片 /
   表格 / 代码 / 文件），去重保序，点按打开；无成果不占位。
6. 回复底部小图标行固定顺序：复制 / 反馈 / 朗读 / 分享 / 更多；
   不支持的动作不显示，不留灰色占位。

## 实现落点（本单新增文件，避免同文件冲突）

- Android：`android/app/src/main/java/wherevercode/agent/ui/DmMiddlePresentation.kt`
  （纯逻辑 `DmMiddlePresentation` + `dmFoldRow` / `dmArtifactChipRow` /
  `dmBottomActionRow`），单测
  `android/app/src/test/java/wherevercode/agent/ui/DmMiddlePresentationTest.kt`。
- iOS：`ios/WhereverCodeAgent/Data/DmMiddlePresentation.swift`
  （纯逻辑 `DmMiddlePresentation` + `DmFoldRow` / `DmArtifactChipRow` /
  `DmBottomActionRow`），单测
  `ios/WhereverCodeAgentTests/DmMiddlePresentationTests.swift`。

单聊页接线（各端负责人在自己文件里完成，本单不抢改）：
Android 在 `ChatTurnView` 终态轮次以折叠行替代工具组汇总文案口径、
成果芯片移到正文末尾；iOS 在 `LocalData.swift` 消息区以折叠行 +
行内状态标签替代 `AgentTaskInlineCard` 的三按钮卡。接线时只调用
上面的纯逻辑取文案/标签/芯片/动作集，保证双端形态一致。

## 验收口径

- 中间区无 working 卡、无常驻三按钮；一问一答不重复出卡。
- 过程一行折叠可展开；结论直露；状态仅行内标签且无内部字段。
- 成果在回复末尾以文件芯片呈现；底部图标行只含真支持动作。
- 顶栏 / 输入区 / 沙盒胶囊 / 任务中心独立按钮 / 频道无改动。

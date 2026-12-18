# 设置 T0 基准清单（返修第二轮）
仓库 huaerdaidai-gif/wherevercode-agent，基线 main cf9037f3312cd78bfed587faa3c53fc187f2e04e。GPT初审、Claude终审、合并须Funk批准。不合main不出包。
## 24行逐行双端证据
Android 声明 android/app/src/main/java/wherevercode/agent/ui/SettingsHomeController.kt:65 Row、:70-115 groups；下表行号为各 Row 声明行。iOS 声明 ios/WhereverCodeAgent/FlagshipUI/FlagshipRouteDestinations.swift:8576-8699 AccountSettingsView body（账户 Section :8577、应用 :8612、尾组 :8680），下表为各 Label/settingsRouteButton 行。两列同序逐行对应。
|#|名称|Android行|iOS行|
|---|---|---|---|
|1|个人资料|android/app/src/main/java/wherevercode/agent/ui/SettingsHomeController.kt:77|ios/WhereverCodeAgent/FlagshipUI/FlagshipRouteDestinations.swift:8580|
|2|连接管理|android/app/src/main/java/wherevercode/agent/ui/SettingsHomeController.kt:78|ios/WhereverCodeAgent/FlagshipUI/FlagshipRouteDestinations.swift:8583|
|3|席位池（小号池）|android/app/src/main/java/wherevercode/agent/ui/SettingsHomeController.kt:79|ios/WhereverCodeAgent/FlagshipUI/FlagshipRouteDestinations.swift:8588|
|4|仓库授权|android/app/src/main/java/wherevercode/agent/ui/SettingsHomeController.kt:80|ios/WhereverCodeAgent/FlagshipUI/FlagshipRouteDestinations.swift:8595|
|5|隐私与安全|android/app/src/main/java/wherevercode/agent/ui/SettingsHomeController.kt:81|ios/WhereverCodeAgent/FlagshipUI/FlagshipRouteDestinations.swift:8601|
|6|跨端同步|android/app/src/main/java/wherevercode/agent/ui/SettingsHomeController.kt:82|ios/WhereverCodeAgent/FlagshipUI/FlagshipRouteDestinations.swift:8604|
|7|备份与恢复|android/app/src/main/java/wherevercode/agent/ui/SettingsHomeController.kt:83|ios/WhereverCodeAgent/FlagshipUI/FlagshipRouteDestinations.swift:8606|
|8|用量与预算|android/app/src/main/java/wherevercode/agent/ui/SettingsHomeController.kt:84|ios/WhereverCodeAgent/FlagshipUI/FlagshipRouteDestinations.swift:8608|
|9|模型配置|android/app/src/main/java/wherevercode/agent/ui/SettingsHomeController.kt:90|ios/WhereverCodeAgent/FlagshipUI/FlagshipRouteDestinations.swift:8616|
|10|平台连接与令牌签发|android/app/src/main/java/wherevercode/agent/ui/SettingsHomeController.kt:91|ios/WhereverCodeAgent/FlagshipUI/FlagshipRouteDestinations.swift:8622|
|11|插件与工具|android/app/src/main/java/wherevercode/agent/ui/SettingsHomeController.kt:92|ios/WhereverCodeAgent/FlagshipUI/FlagshipRouteDestinations.swift:8625|
|12|Webhook 唤醒与自动触发|android/app/src/main/java/wherevercode/agent/ui/SettingsHomeController.kt:93|ios/WhereverCodeAgent/FlagshipUI/FlagshipRouteDestinations.swift:8627|
|13|语音与多模态|android/app/src/main/java/wherevercode/agent/ui/SettingsHomeController.kt:94|ios/WhereverCodeAgent/FlagshipUI/FlagshipRouteDestinations.swift:8629|
|14|消息与通知|android/app/src/main/java/wherevercode/agent/ui/SettingsHomeController.kt:95|ios/WhereverCodeAgent/FlagshipUI/FlagshipRouteDestinations.swift:8631|
|15|长期记忆|android/app/src/main/java/wherevercode/agent/ui/SettingsHomeController.kt:96|ios/WhereverCodeAgent/FlagshipUI/FlagshipRouteDestinations.swift:8633|
|16|项目上下文规则|android/app/src/main/java/wherevercode/agent/ui/SettingsHomeController.kt:97|ios/WhereverCodeAgent/FlagshipUI/FlagshipRouteDestinations.swift:8635|
|17|工作区|android/app/src/main/java/wherevercode/agent/ui/SettingsHomeController.kt:98|ios/WhereverCodeAgent/FlagshipUI/FlagshipRouteDestinations.swift:8640|
|18|Agent 偏好与技能|android/app/src/main/java/wherevercode/agent/ui/SettingsHomeController.kt:99|ios/WhereverCodeAgent/FlagshipUI/FlagshipRouteDestinations.swift:8643|
|19|切换深色模式|android/app/src/main/java/wherevercode/agent/ui/SettingsHomeController.kt:100|ios/WhereverCodeAgent/FlagshipUI/FlagshipRouteDestinations.swift:8650|
|20|首次使用指南|android/app/src/main/java/wherevercode/agent/ui/SettingsHomeController.kt:101|ios/WhereverCodeAgent/FlagshipUI/FlagshipRouteDestinations.swift:8659|
|21|自主度|android/app/src/main/java/wherevercode/agent/ui/SettingsHomeController.kt:102|ios/WhereverCodeAgent/FlagshipUI/FlagshipRouteDestinations.swift:8664|
|22|大脑|android/app/src/main/java/wherevercode/agent/ui/SettingsHomeController.kt:105|ios/WhereverCodeAgent/FlagshipUI/FlagshipRouteDestinations.swift:8671|
|23|开发者选项|android/app/src/main/java/wherevercode/agent/ui/SettingsHomeController.kt:111|ios/WhereverCodeAgent/FlagshipUI/FlagshipRouteDestinations.swift:8683|
|24|关于|android/app/src/main/java/wherevercode/agent/ui/SettingsHomeController.kt:112|ios/WhereverCodeAgent/FlagshipUI/FlagshipRouteDestinations.swift:8692|

## 13项登记（全路径+行号+符号）
状态四类：已实现可用/已实现未接线/规划未实现/平台不支持。

|#|问题|证据（路径:行 符号）|状态|主责|协作|
|---|---|---|---|---|---|
|1|iOS个人资料仅@State无保存|ios/WhereverCodeAgent/FlagshipUI/FlagshipRouteDestinations.swift:8730 ProfileEditScreen、:8731 @State nickname、:8732 email，无保存钮/持久层|已实现未接线|T1 muse2|无|
|2|iOS备份恢复落任务暂停恢复|同上:8606 routeId=recovery、:137 case recovery、:9016 case "recovery" 标题「任务暂停、恢复与回滚」；Android SettingsHomeController.kt:83 Dest.Todo|已实现未接线|T3 Muse|T2 muse4（Android Todo 口径）|
|3|iOS Agent偏好落沙盒说明|同上:8643 routeId=personas、:143 case personas、:9262 default 沙盒说明 Text；Android :99 Dest.Todo|已实现未接线|T3 Muse|T2 muse4|
|4|iOS项目上下文只有容量说明|同上:8635 routeId=context、:9235 case "context"、:9237 budgetEstimatedTokens 仅容量；Android :97 Dest.Todo|已实现未接线|T3 Muse|T2 muse4|
|5|iOS权限管理回落设置首页|同上:9546 navBtns ("权限管理","settings")、:127 case "settings" AccountSettingsView|已实现未接线|T3 Muse|无|
|6|跨端同步未接线|ios/WhereverCodeAgent/Views/SettingsSectionsViews.swift:277 CrossDeviceSyncView、:282「未接入」、:286「尚未接入 Hand 自动同步开关」；Android SettingsHomeController.kt:82 Section.HAND、android/app/src/main/java/wherevercode/agent/ui/SettingsSections.kt:34 HAND|已实现未接线|T4 Muse|T2 muse4|
|7|自主度无控件|SettingsSectionsViews.swift:320 AutonomySettingsView、:327「尚未接入自主度设置」；Android SettingsHomeController.kt:102 Section.AUTONOMY、SettingsSections.kt:33 AUTONOMY|已实现未接线|T4 Muse|T2 muse4|
|8|Webhook模拟未验证|FlagshipRouteDestinations.swift:8627 routeId=triggers、:9056 case "triggers"、:9076 webhookStateBadge「本机未验证」、:9082 simulateWebhookWakeup()；Android SettingsHomeController.kt:93 settings_webhook|已实现未接线|T5 Muse|无|
|9|Android四行待开发|android/app/src/main/java/wherevercode/agent/ui/SettingsHomeController.kt:83,96,97,99 Dest.Todo（备份/长期记忆/项目上下文/Agent偏好）|规划未实现|T2 muse4|T3 Muse|
|10|Android检查更新独有|android/app/src/main/java/wherevercode/agent/ui/AppUpdateSettings.kt:53 class AppUpdateSettings、:146 fun checkUpdate()、:198 downloadAndInstall()；iOS 24行表无此行（FlagshipRouteDestinations.swift:8576-8699）|平台不支持|T2 muse4|无|
|11|消息与通知只是消息中心无开关|Android SettingsHomeController.kt:95 Dest.Screen("notifications")；iOS FlagshipRouteDestinations.swift:8631 routeId=notifications、:131-133 case notifications MessageCenterView、:8968 case activity/notifications 事件流，无通知开关符号|已实现未接线|T3 Muse（主责：iOS语义+双端改名口径）|T2 muse4（协作：Android行文案/开关）|
|12|开发者选项落点不一|Android SettingsHomeController.kt:111 Section.DEV、SettingsSections.kt:36 DEV、:51 Block.DEV「开发者诊断」；iOS FlagshipRouteDestinations.swift:8683 Label开发者选项、:8784 DeveloperDiagnosticsScreen；另 SettingsSectionsViews.swift:340 DeveloperOptionsView 本机信息版未被首页引用|已实现可用|T3 Muse（主责：iOS合并两份）|T2 muse4（协作：Android诊断深度对齐）|
|13|长期记忆iOS真存Android待开发|iOS FlagshipRouteDestinations.swift:8633 routeId=memory、:9211 case "memory"、:9217 LocalData.shared.memoryStore.addFact、:9223 listEntries；Android SettingsHomeController.kt:96 Dest.Todo|规划未实现|T2 muse4|T3 Muse|

## T1-T5负责人边界
- T1 muse2：仅iOS个人资料页及专属Store，禁改首页/Android/同步。
- T2 muse4：仅Android设置首页独有入口，禁改iOS/共享模型；#11/#12 为协作非主责。
- T3 Muse：iOS备份/Agent偏好/项目上下文/权限语义，#11/#12 主责，禁改个人资料/Android/同步。
- T4 Muse：共享同步/自主度模块，禁改两端首页布局。
- T5 Muse：Webhook模拟器/请求/测试，禁改设置首页。
- T6 Muse总协调验收。公共文件先申请所有权，严禁多人同改一文件。

## 验收矩阵
|项|CI|模拟器|真机|
|---|---|---|---|
|1-13逐项|NOT_RUN|NOT_RUN|NOT_RUN|
|24行同序|NOT_RUN|NOT_RUN|NOT_RUN|
CI绿不等于设备验证，模拟器不等于真机，未执行标NOT_RUN。

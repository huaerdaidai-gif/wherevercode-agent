# 设置 T0 基准清单（返修版）

仓库 huaerdaidai-gif/wherevercode-agent，基线 main cf9037f3312cd78bfed587faa3c53fc187f2e04e。GPT初审、Claude终审、合并须Funk批准。不合main不出包。

## 24行逐行（双端同序）
Android证据 android/app/src/main/java/wherevercode/agent/ui/SettingsHomeController.kt:77-112；iOS ios/WhereverCodeAgent/Views/SettingsView.swift + SettingsSectionsViews.swift 同序（账户8+应用14+尾组2，不含用户卡/自由度/连接行/分组标题）。

|#|Android|iOS|组|
|---|---|---|---|
|1|个人资料|个人资料|账户|
|2|连接管理|连接管理|账户|
|3|席位池（小号池）|席位池（小号池）|账户|
|4|仓库授权|仓库授权|账户|
|5|隐私与安全|隐私与安全|账户|
|6|跨端同步|跨端同步|账户|
|7|备份与恢复|备份与恢复|账户|
|8|用量与预算|用量与预算|账户|
|9|模型配置|模型配置|应用|
|10|平台连接与令牌签发|平台连接与令牌签发|应用|
|11|插件与工具|插件与工具|应用|
|12|Webhook 唤醒与自动触发|Webhook 唤醒与自动触发|应用|
|13|语音与多模态|语音与多模态|应用|
|14|消息与通知|消息与通知|应用|
|15|长期记忆|长期记忆|应用|
|16|项目上下文规则|项目上下文规则|应用|
|17|工作区|工作区|应用|
|18|Agent 偏好与技能|Agent 偏好与技能|应用|
|19|切换深色模式|切换深色模式|应用|
|20|首次使用指南|首次使用指南|应用|
|21|自主度|自主度|应用|
|22|大脑|大脑|应用|
|23|开发者选项|开发者选项|尾组|
|24|关于|关于|尾组|

## 13项登记
状态四类：已实现可用/已实现未接线/规划未实现/平台不支持。

|#|问题|基线路径证据|状态|责任|
|---|---|---|---|---|
|1|iOS个人资料仅@State无保存不持久|ios/WhereverCodeAgent/Views/SettingsSectionsViews.swift 个人资料段；Android SettingsHomeController.kt:77|已实现未接线|T1 muse2|
|2|iOS备份恢复落任务暂停恢复名实不符|SettingsSectionsViews.swift 备份段；Android :83 Todo|已实现未接线|T3 Muse|
|3|iOS Agent偏好落沙盒说明|SettingsSectionsViews.swift；Android :99 Todo|已实现未接线|T3 Muse|
|4|iOS项目上下文只有容量说明无编辑|SettingsSectionsViews.swift；Android :97 Todo|已实现未接线|T3 Muse|
|5|iOS权限管理回落设置首页假入口|ios/WhereverCodeAgent/Views/SettingsView.swift:279-281 onNavigateRoute("settings")；FlagshipRouteDestinations.swift:127-128|已实现未接线|T3 Muse|
|6|跨端同步未接线无Hand开关|Android :82 Section.HAND；SettingsSections.kt|已实现未接线|T4 Muse|
|7|自主度只有说明无四项控件|Android :102 Section.AUTONOMY；SettingsSections.kt|已实现未接线|T4 Muse|
|8|Webhook模拟未验证真实接收验签|Android :93 settings_webhook；iOS SettingsView.swift Webhook唤醒|已实现未接线|T5 Muse|
|9|Android四行待开发|SettingsHomeController.kt:83,96,97,99 Dest.Todo|规划未实现|T2 muse4|
|10|Android检查更新独有iOS无对应|android/.../ui/AppUpdateSettings.kt；iOS无APK式安装|平台不支持|T2 muse4|
|11|消息与通知双端只是消息中心无开关|Android :95 notifications；iOS同名行|已实现未接线|T3 Muse/T2 muse4|
|12|开发者选项落点不一|Android :111 Section.DEV；iOS SettingsView.swift 开发者段|已实现可用|T3 Muse/T2 muse4|
|13|长期记忆iOS真存Android待开发|Android :96 Todo；iOS LocalData.memoryStore|规划未实现|T2 muse4|

## T1-T5负责人边界
- T1 muse2：仅iOS个人资料页及专属Store，禁改首页/Android/同步。
- T2 muse4：仅Android设置首页独有入口，禁改iOS/共享模型。
- T3 Muse：iOS备份/Agent偏好/项目上下文/权限/消息/开发者语义，禁改个人资料/Android/同步。
- T4 Muse：共享同步/自主度模块，禁改两端首页布局。
- T5 Muse：Webhook模拟器/请求/测试，禁改设置首页。
- T6 Muse总协调验收。跨端协作：公共文件先申请所有权，严禁多人同改一文件。

## 验收矩阵
|项|CI|模拟器|真机|
|---|---|---|---|
|1-13逐项|NOT_RUN|NOT_RUN|NOT_RUN|
|24行同序|NOT_RUN|NOT_RUN|NOT_RUN|
CI绿不等于设备验证，模拟器不等于真机，未执行标NOT_RUN。

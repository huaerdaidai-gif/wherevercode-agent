# 设置双端对齐处置表（09165bfa，2026-12-26）
基线 main b36c10850284c499addb7aa82e5d88ebc2788e59，分支 fix/settings-align-09165bfa-20261226。不合 main。真机 NOT_RUN。
逐项核当前代码（非旧清单盲改）：
|#|历史差异|当前核实|处置|
|1|iOS个人资料不保存|已修：ProfileStore保存+回读|无改动|
|2|备份恢复名实不符|iOS真实现：FlagshipRouteDestinations.swift SettingsBackup（约9089行）+recovery路由屏（约9199行），测试 SettingsKeychainTests.testSettingsBackupRestoreValidation；Android待开发|Android补备份屏同口径，严格JSON拒未知键/尾随/错型|
|3|Agent偏好落沙盒说明|双端本机持久，未接真实消费点|双端界面明标「仅保存，不影响 Agent/项目执行」|
|4|项目上下文只有容量|双端规则本机持久，未接项目上下文构建/Agent prompt/执行|双端界面明标「仅保存，不影响 Agent/项目执行」|
|5|权限管理假入口回落首页|iOS已有PermissionManagementView真页|无改动|
|6|跨端同步未接线|双端开关本机持久，自动执行明标未接入|保留明标，不假报|
|7|自主度未接线|双端已接本机审批决策，高风险闸保留|无改动|
|8|Webhook模拟未验证|本机未验证明标，未验证不标绿|保留明标|
|9|Android四行待开发|备份/记忆/上下文/偏好仍Todo|四行接真实屏，待开发徽标清零|
|10|Android检查更新独有|Android专属治理口径已明标，iOS不用此方式|平台差异明标保留|
|11|消息与通知只是消息中心|双端同落消息中心，无通知开关|同名同落点保留|
|12|开发者选项货不对版|iOS诊断+70屏，Android诊断+网关|iOS开发者页补本机信息+网关口径明标；Android设置补「网关（App内）」行与iOS同序|
|13|长期记忆双端管理口径|双端本机新增/列表，无编辑/删除一致管理，Agent不读取|双端界面明标「本机手动备忘录」，不称 Agent 可用长期记忆|
备份范围：双端白名单均不含长期记忆（iOS settings.* 三键、Android三键），隐私刻意排除，界面明标，导出/恢复不保留记忆。
网关：iOS App内口径无全局TUN（付费NE），Android页内含TUN，明标不假装一致。不改网页腿代码。
证据口径（round3）：本地单测 NOT_RUN（本机未运行，不与 CI 执行混同）；CI 执行以最终同一 SHA 的实质 job 为准（Android Compile&Unit/Lint、iOS Pure Logic SPM/Xcode Build & Simulator/Contract & Wiring），Gate 不替代实质 job，skipped 不计通过。Hand 实际测试对本单 skipped/不适用（无 server 改动），不计通过。真机 NOT_RUN。

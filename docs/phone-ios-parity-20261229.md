# 手机控制 iOS parity 与回环诊断（2026-12-29）

基线：本交付指定基线 main
`b02ac204d9df3ff27346cb0111bd512b49cbe597`（分支已合入该 main，
merge-base 即此 SHA）；56 项 canonical 清单针对该基线的
`server/platform.py` `SCREEN_ACTIONS` 核对。
真机 / 侧载 / 回环配对：**NOT_RUN**。未出包。

## 核查结论（live main）

- 服务端 canonical 清单：`server/platform.py` `SCREEN_ACTIONS`
  共 56 个唯一 action（含输入系统 `screen_text_action` /
  `screen_ime`，注册表 union 已合 main）。
- Android 接线不在 iOS 清单内声称（已删自证式
  `androidWired` 字段）：由
  `server/test_phone_capability_registry.py` 解析真实
  `ScreenLegHost` 派发表逐项与 `SCREEN_ACTIONS` 比对证明；
  iOS 清单与服务端清单的同序相等由同一测试 +
  `scripts/verify_ios_assembly.py` Check 9 双向真读两端源码
  在 CI 强制，不靠硬编码副本自比。
- iOS：**无 Screen Bridge**（无 claim/result 循环），
  56 项中 0 项可经平台派发。
  - 49 项 `NOT_IMPLEMENTED`（含 text_action/ime：跨 App 文本
    动作与输入法显隐需回环 HID 注入，blocker 同 screen_input）；
  - 7 项文件操作（`screen_file_list/read/write/mkdir/delete/
    move/share`）仅 App 沙盒逻辑（`ScreenFileOps`），
    本次补 pbxproj 四处注册使其真正编进 App 与 Xcode 测试
    （此前只进 SPM、未进 Xcode App target），但仍无派发/界面
    接线，共享存储不可达，不算已实现。
- 回环探针 `LoopbackProbe`（10.7.0.1:62078 TCP）已合且
  pbxproj 四处注册，但其按钮所在的 `DeveloperOptionsView`
  无任何路由引用——编译了却到不了，属假入口。本次删除该死
  视图，把探针与能力清单接进真入口
  `DeveloperDiagnosticsScreen`（FlagshipUI，设置→开发者选项）。
- 跨 App 观察/点按/截图/录屏等需外部回环配对+截图+HID，
  尚未建成；TCP 可达不代表配对/截图/点按可用。

## 本分支补齐（代码面）

- `Services/PhoneCapabilityParity.swift`：56 项清单
  （action / iOS 状态 / blocker；无 Android 接线声称）、统一
  `NOT_IMPLEMENTED` 错误契约（outcome=`NOT_IMPLEMENTED`、
  error=`screen_not_implemented_ios`、platform=`ios`、
  blocker、中文 message、retryable=false；未知 action 仍
  `screen_unknown_action` 与 Android 一致）、回环只读诊断
  状态（`NOT_RUN` / `TCP_REACHABLE` / `TCP_UNREACHABLE`，
  不升级声称）。
- `PhoneCapabilityParityTests`：56 项唯一、状态计数 49+7、
  text_action/ime 契约、统一错误码、回环诊断不升级声称；
  与服务端清单的跨端相等由上述 CI 真读比对强制。
- pbxproj 四处注册：`PhoneCapabilityParity.swift`、
  `PhoneCapabilityParityTests.swift`、`ScreenFileOps.swift`、
  `ScreenFileOpsTests.swift`。
- 真入口诊断页新增「iOS 屏幕腿回环与手机控制」段：
  能力汇总行、回环地址/诊断状态、只读探测按钮、诚实说明。

## 仍缺（不在本分支声称完成）

- iOS Screen Bridge 端到端（claim/执行/result、确认闸、
  紧急停止）未建；建前所有 action 保持上述诚实状态。
- 回环配对、截图、HID 注入未建；真机验证 NOT_RUN。
- 剪贴板/亮度/手电筒/振动/设备状态等 App 内可做项，
  须随 Bridge 一起接线，单加死代码不算实现。

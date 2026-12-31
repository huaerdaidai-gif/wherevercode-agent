# 手机控制能力清单（57 规范动作 + 4 别名）

基线 main `1b92147ed29abc36ce73c1454cb294c5475af063`（2026-12-29）。
单一事实源：`server/platform.py` 的 `SCREEN_ACTIONS`（57 个规范动作，有序、无重复）。
Android dispatch（`android/.../core/screenleg/`）、MCP `agent_screen_command` 文案（由注册表生成）、本表三者必须与注册表逐字相等，`server/test_phone_capability_registry.py` 强制校验，任一处增删动作未同步即红。

## 状态口径

- Android：下表 57 个均有 dispatch 入口（代码在仓）；逐项真机验收未全、未出新包，整体标 `NOT_RUN`，不以 CI 绿冒充真机可用。
- iOS：无屏幕命令桥，57 个规范动作与 4 个别名全部 `NOT_IMPLEMENTED`。服务端 `screen_command_create` 以目标设备席位的新鲜登记（`seat_instances`，45 秒心跳窗、非 offline）解析平台，调用方 `target_platform` 只是声明、不作依据：登记含 iOS（含与 Android 并存、目标不明确）或声明 `target_platform=ios` 时入队前显式拒绝（`screen_not_implemented_ios`，HTTP 501），省略/空值/伪造 `android` 不能绕过；无新鲜 Android 登记（未登记、平台为空、登记过期）时 fail-closed 拒绝排队（`screen_platform_unconfirmed`，HTTP 409），不把空值当 Android。均不排队、不造结果。
- iOS 半成品：`screen_file_list/read/write/mkdir/delete/move/share` 在 `ios/WhereverCodeAgent/Services/ScreenFileOps.swift` 只有 App 沙盒（Documents）内逻辑，无 shared 根、share 只是校验过的计划（未真正弹出分享面板）、无命令桥不可下发——标半成品，不算已实现。

## 57 规范动作

| 动作 | 分组 | Android dispatch | iOS |
| --- | --- | --- | --- |
| `screen_status` | 状态/目标/观察 | ScreenLegHost.kt | NOT_IMPLEMENTED |
| `screen_set_target` | 状态/目标/观察 | ScreenLegHost.kt | NOT_IMPLEMENTED |
| `screen_observe` | 状态/目标/观察 | ScreenLegHost.kt | NOT_IMPLEMENTED |
| `screen_click` | 点按/滑动/输入 | ScreenLegHost.kt | NOT_IMPLEMENTED |
| `screen_swipe` | 点按/滑动/输入 | ScreenLegHost.kt | NOT_IMPLEMENTED |
| `screen_input` | 点按/滑动/输入 | ScreenLegHost.kt | NOT_IMPLEMENTED |
| `screen_text_action` | 点按/滑动/输入 | ScreenLegHost.kt + ScreenInputSystem.kt | NOT_IMPLEMENTED |
| `screen_ime` | 点按/滑动/输入 | ScreenLegHost.kt + ScreenInputSystem.kt | NOT_IMPLEMENTED |
| `screen_multi_swipe` | 手势/按键 | ScreenLegHost.kt + ScreenGestures.kt | NOT_IMPLEMENTED |
| `screen_gesture` | 手势/按键 | ScreenLegHost.kt + ScreenGestures.kt | NOT_IMPLEMENTED |
| `screen_key` | 手势/按键 | ScreenLegHost.kt + ScreenGestures.kt | NOT_IMPLEMENTED |
| `screen_global` | 全局/急停/复位 | ScreenLegHost.kt + ScreenGlobalApp.kt | NOT_IMPLEMENTED |
| `screen_stop` | 全局/急停/复位 | ScreenLegHost.kt + ScreenGlobalApp.kt | NOT_IMPLEMENTED |
| `screen_reset` | 全局/急停/复位 | ScreenLegHost.kt + ScreenGlobalApp.kt | NOT_IMPLEMENTED |
| `screen_ocr_locate` | OCR 定位 | ScreenLegHost.kt | NOT_IMPLEMENTED |
| `screen_volume` | 音量/亮度 | ScreenLegHost.kt | NOT_IMPLEMENTED |
| `screen_brightness` | 音量/亮度 | ScreenLegHost.kt | NOT_IMPLEMENTED |
| `screen_app_list` | 应用管理 | ScreenLegHost.kt + ScreenGlobalApp.kt | NOT_IMPLEMENTED |
| `screen_app_kill_background` | 应用管理 | ScreenLegHost.kt + ScreenGlobalApp.kt | NOT_IMPLEMENTED |
| `screen_app_uninstall` | 应用管理 | ScreenLegHost.kt + ScreenGlobalApp.kt | NOT_IMPLEMENTED |
| `screen_app_info` | 应用管理 | ScreenLegHost.kt + ScreenGlobalApp.kt | NOT_IMPLEMENTED |
| `screen_app_clear_cache` | 应用管理 | ScreenLegHost.kt + ScreenGlobalApp.kt | NOT_IMPLEMENTED |
| `screen_app_open_settings` | 应用管理 | ScreenLegHost.kt + ScreenGlobalApp.kt | NOT_IMPLEMENTED |
| `screen_wifi` | 无线开关 | ScreenLegHost.kt + ScreenPhoneToggles.kt | NOT_IMPLEMENTED |
| `screen_bluetooth` | 无线开关 | ScreenLegHost.kt + ScreenPhoneToggles.kt | NOT_IMPLEMENTED |
| `screen_airplane_mode` | 无线开关 | ScreenLegHost.kt + ScreenPhoneToggles.kt | NOT_IMPLEMENTED |
| `screen_dnd` | 无线开关 | ScreenLegHost.kt + ScreenPhoneToggles.kt | NOT_IMPLEMENTED |
| `screen_clipboard_get` | 剪贴板/文件 | ScreenClipboardFiles.kt | NOT_IMPLEMENTED |
| `screen_clipboard_set` | 剪贴板/文件 | ScreenClipboardFiles.kt | NOT_IMPLEMENTED |
| `screen_file_list` | 剪贴板/文件 | ScreenClipboardFiles.kt | NOT_IMPLEMENTED（半成品沙盒逻辑，不可下发） |
| `screen_file_read` | 剪贴板/文件 | ScreenClipboardFiles.kt | NOT_IMPLEMENTED（半成品沙盒逻辑，不可下发） |
| `screen_file_write` | 剪贴板/文件 | ScreenClipboardFiles.kt | NOT_IMPLEMENTED（半成品沙盒逻辑，不可下发） |
| `screen_file_mkdir` | 剪贴板/文件 | ScreenClipboardFiles.kt | NOT_IMPLEMENTED（半成品沙盒逻辑，不可下发） |
| `screen_file_delete` | 剪贴板/文件 | ScreenClipboardFiles.kt | NOT_IMPLEMENTED（半成品沙盒逻辑，不可下发） |
| `screen_file_move` | 剪贴板/文件 | ScreenClipboardFiles.kt | NOT_IMPLEMENTED（半成品沙盒逻辑，不可下发） |
| `screen_file_share` | 剪贴板/文件 | ScreenClipboardFiles.kt | NOT_IMPLEMENTED（半成品沙盒逻辑，不可下发） |
| `screen_dialog` | 系统弹窗 | ScreenLegHost.kt | NOT_IMPLEMENTED |
| `screen_location` | 设备开关二组 | ScreenDeviceToggles2.kt | NOT_IMPLEMENTED |
| `screen_hotspot` | 设备开关二组 | ScreenDeviceToggles2.kt | NOT_IMPLEMENTED |
| `screen_nfc` | 设备开关二组 | ScreenDeviceToggles2.kt | NOT_IMPLEMENTED |
| `screen_auto_rotate` | 设备开关二组 | ScreenDeviceToggles2.kt | NOT_IMPLEMENTED |
| `screen_screen_timeout` | 设备开关二组 | ScreenDeviceToggles2.kt | NOT_IMPLEMENTED |
| `screen_font_scale` | 设备开关二组 | ScreenDeviceToggles2.kt | NOT_IMPLEMENTED |
| `screen_media` | 媒体/常醒 | ScreenLegHost.kt + ScreenMediaAwake.kt | NOT_IMPLEMENTED |
| `screen_keep_awake` | 媒体/常醒 | ScreenLegHost.kt + ScreenMediaAwake.kt | NOT_IMPLEMENTED |
| `screen_notification_list` | 通知 | ScreenLegHost.kt + ScreenNotifications.kt | NOT_IMPLEMENTED |
| `screen_notification_action` | 通知 | ScreenLegHost.kt + ScreenNotifications.kt | NOT_IMPLEMENTED |
| `screen_torch` | 手电/震动/设备状态 | ScreenLegHost.kt | NOT_IMPLEMENTED |
| `screen_vibrate` | 手电/震动/设备状态 | ScreenLegHost.kt | NOT_IMPLEMENTED |
| `screen_device_status` | 手电/震动/设备状态 | ScreenLegHost.kt | NOT_IMPLEMENTED |
| `screen_screenshot` | 截图/录屏 | ScreenLegHost.kt + ScreenCaptureManager | NOT_IMPLEMENTED |
| `screen_capture` | 截图/录屏 | ScreenLegHost.kt + ScreenCaptureManager | NOT_IMPLEMENTED |
| `screen_record_start` | 截图/录屏 | ScreenLegHost.kt + ScreenCaptureManager | NOT_IMPLEMENTED |
| `screen_record_stop` | 截图/录屏 | ScreenLegHost.kt + ScreenCaptureManager | NOT_IMPLEMENTED |
| `screen_capture_status` | 截图/录屏 | ScreenLegHost.kt + ScreenCaptureManager | NOT_IMPLEMENTED |
| `screen_capture_release` | 截图/录屏 | ScreenLegHost.kt + ScreenCaptureManager | NOT_IMPLEMENTED |
| `screen_permission` | 权限（通知/WRITE_SETTINGS/定位/热点/NFC，op=status/request） | ScreenLegHost.kt + ScreenPermissions.kt | NOT_IMPLEMENTED |

## 别名（非规范动作，下发即归一）

| 别名 | 归一为 | 参数 | iOS |
| --- | --- | --- | --- |
| `wake_front` | `screen_global` name=wake_front | 无 | NOT_IMPLEMENTED |
| `screen_rotate` | `screen_global` name=rotate:<direction> | direction 必填 | NOT_IMPLEMENTED |
| `screen_lock` | `screen_global` name=lock | 无 | NOT_IMPLEMENTED |
| `screen_wake` | `screen_global` name=wake_screen | 无 | NOT_IMPLEMENTED |

别名登记在 `server/platform.py` 的 `SCREEN_ACTION_ALIASES`，不在 57 规范动作内；MCP 文案与本表同步列出，一致性测试一并校验。

# 手机控制全局与应用补齐（D 组，2026-12-29）

已合：global back/home/recents/notifications/quick_settings/
dismiss_shade/launch/tap/swipe/rotate/lock/wake，
app_list/kill_background/uninstall。本单补齐其余全局动作与
应用详情类动作。屏幕腿是 Android 无障碍服务；服务端只做
白名单与参数校验，下发仍仅协调者席位，设备端门控不变。

## 新增 global 动作（`screen_global` name）

| name | 系统动作 | 最低 API | 系统不支持时 |
|---|---|---|---|
| `power_menu` | `GLOBAL_ACTION_POWER_DIALOG` | 21 | `REJECTED_UNSUPPORTED_SYSTEM` |
| `split_screen` | `GLOBAL_ACTION_TOGGLE_SPLIT_SCREEN` | 24 | 前台 App 不支持分屏时系统返回 false → `REJECTED_UNSUPPORTED_SYSTEM` |
| `take_screenshot` | `GLOBAL_ACTION_TAKE_SCREENSHOT`（系统截图入相册，区别于 `screen_screenshot` 的 MediaProjection 回包） | 28 | `REJECTED_UNSUPPORTED_SYSTEM` |
| `accessibility_button` | `GLOBAL_ACTION_ACCESSIBILITY_BUTTON` | 28 | 未配置无障碍按钮/OEM 拒绝 → `REJECTED_UNSUPPORTED_SYSTEM` |

API 低于动作引入版本 → `REJECTED_UNSUPPORTED_API`。四者均为
设备全局动作：自家 App 实测前台时直行，其余（别家 App/桌面/
前台未知）须 human arm，未 arm 返回
`REJECTED_CONFIRMATION_REQUIRED` 且不执行。服务端对
`screen_global` name 做白名单校验（含既有名字与
launch:/tap:/swipe:/rotate:/dialog: 前缀形），未知 name
在服务端即拒绝，不下发设备。

## 新增应用动作

| 动作 | 参数 | 门控 | 结果语义 |
|---|---|---|---|
| `screen_app_info` | `package` | 只读，不需 arm，自家包可查 | `DONE` 回 label/版本名+版本号/首次安装与更新时间/target+min SDK/启用与系统应用标记/安装来源/权限摘要（请求数、已授予数、已授予名单上限 100 并标截断）；存储大小仅在用户授予使用情况访问（`PACKAGE_USAGE_STATS`，manifest 已声明）时回 app/data/cache/total 字节，未授予回 `storage=null` + 显式原因，不编数。包在启动器可见但完整 PackageInfo 被 Android 11+ 包可见性过滤时回 `DONE_PARTIAL_VISIBILITY` + `visibility_limited`；未安装 `REJECTED_NOT_INSTALLED` |
| `screen_app_clear_cache` | `package`、`confirm=true` 必填、`mode=cache`（默认）/`data` | confirm + human arm，自家包拒绝 | 非系统应用清不了别家缓存/数据（`CLEAR_APP_CACHE` 为签名权限，`clearApplicationUserData` 只清自家），故只打开系统应用详情页回 `PENDING_USER_CONFIRM`，semantics 明示未清、由机主点「存储 > 清除缓存/清除存储」；mode=data 同样只跳转，不假装清数据。缺 confirm/未 arm → `REJECTED_CONFIRMATION_REQUIRED` 且不开页 |
| `screen_app_open_settings` | `package` | 自家包直行；别家须 human arm（自家 App 前台时同层级直行） | 打开系统应用详情页回 `DONE`（仅表示页已打开） |

共同规则：包名服务端与设备端双重校验；每次调用进审计日志
（动作、包名/mode、outcome），不记内容；`screen_status` 广播
`global_app_actions` 与 `global_action_names`。

## iOS 受限说明

iOS 无屏幕腿、无公开 API 可做全局电源菜单/分屏/系统截图/
无障碍按钮/别家应用详情与清缓存；以上动作在 iOS 为
NOT_IMPLEMENTED，如实报错，不假装双端同逻辑、不造结果。

## 验证

- 纯逻辑单测 `ScreenGlobalAppTest`：name 解析、常量/minSdk、
  门控层级、未 arm 不执行、旧 API 与系统拒绝显式报错、
  权限摘要计数/去重/截断、clear_cache confirm/arm/自家包/
  未安装/跳转失败全路径且成功恒 PENDING 不报 DONE、
  open_settings 门控。
- 服务端单测 `server/test_screen_command.py`：新动作白名单与
  参数归一化、global name 白名单（含既有名字/前缀不回归）、
  非法参数拒绝、非协调者下发拒绝。
- 真机 NOT_RUN：电源菜单/分屏/系统截图/无障碍按钮的 OEM
  行为、应用详情页跳转、存储统计授权后读数需真机确认。

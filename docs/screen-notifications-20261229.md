# 手机控制通知补齐（2026-12-29）

此前已合的只有通知栏打开/关闭（`screen_global`
name=notifications / dismiss_shade）。本单补通知列表、点按与
清除：`screen_notification_list`、`screen_notification_action`
（op=click/dismiss/dismiss_all）。

## 机制选择（现查仓内后定）

基线仓内没有任何通知列表机制：无 NotificationListenerService、
无 activeNotifications 使用，Manifest 也没有监听服务声明。
无障碍服务本身没有 activeNotifications API；打开通知栏刮
节点拿不到稳定的 key / 可清除标记 / 时间，点按与清除只能
猜。平台上提供 key、包名、postTime、isClearable、
contentIntent 与 cancel 的正是 NotificationListenerService，
故新增 `ScreenNotificationListenerService`（与纯逻辑同在
`ScreenNotifications.kt`），Manifest 以
`BIND_NOTIFICATION_LISTENER_SERVICE` 声明。

监听服务本身不存储、不转发、不自动处理任何通知；只在屏幕腿
调用时回答快照 / 点按 / 清除。撤销授权即断开，调用如实报错。

## 权限缺口（如实，不假装可用）

通知访问必须由用户在系统设置授予
（`android.settings.ACTION_NOTIFICATION_LISTENER_SETTINGS`，
设置里显示为「WhereverCode 通知读取」），App 无法自授。
未授权时列表与动作都回 `REJECTED_PERMISSION_REQUIRED` 并
打开授权设置引导，不回假空列表；已授权但系统尚未绑定监听
服务回 `REJECTED_NOT_CONNECTED`。另外路由与审计在无障碍
服务内，故无障碍未开启时仍回 `screen_not_connected`——
两个授权缺一不可，`screen_status` 回
`notification_listener_connected` 与 `notification_actions`
供核对。

## 契约

| 动作 | 参数 | 回包要点 |
|---|---|---|
| `screen_notification_list` | `limit` 1..100 可选，默认 50 | `notifications[]`：key、package、title（≤80 字）、text（≤200 字）、post_time_ms、clearable、has_click_action；另 count/total/access_granted/listener_connected |
| `screen_notification_action` op=click | key 必填，confirm=true 必填 | 发送该通知 contentIntent；DONE 只表示已发送（是否自动消失由发布方决定） |
| 同上 op=dismiss | key 必填 | cancelNotification 后回读确认 key 已消失才 DONE，超时 `PENDING_STATE_UNCONFIRMED` |
| 同上 op=dismiss_all | confirm=true 必填，不接受 key | 只清可清除的，affected 为清除前可清除数；无可清除回 `DONE_ALREADY` |

共同规则：

- 读列表不需 arm；click/dismiss/dismiss_all 均需 App 内
  human arm，未 arm 回 `REJECTED_CONFIRMATION_REQUIRED`；
  click/dismiss_all 另需 confirm=true，缺失回
  `REJECTED_CONFIRM_REQUIRED`（服务端先行拒绝）。
- key 校验：非空、≤512、无控制字符；dismiss_all 带 key
  直接拒绝，不静默忽略。找不到 key 回
  `REJECTED_NOT_FOUND`，不可清除回
  `REJECTED_NOT_CLEARABLE`，无 contentIntent 回
  `REJECTED_NO_CLICK_ACTION`。
- 标题/正文截断并脱敏后才出设备：4 位以上数字串、带分隔
  的数字码、邮箱、长 token 串均打码（验证码不外泄）。
  审计只记 op + 包名 + outcome，不记通知内容。
- 服务端只做白名单与参数校验，下发仍仅协调者席位。

## iOS

NOT_IMPLEMENTED。iOS 无公开 API 读取、点按或清除其他 App
的通知，iOS 也没有屏幕命令桥；本单不假装双端同逻辑，
服务端工具描述中已明示。

## 验证

- 纯逻辑单测 `ScreenNotificationsTest`：脱敏/截断、排序限量、
  授权串解析、未授权引导、已授权未绑定、confirm/arm 门控、
  not-found/不可清除/无点击动作、dismiss 回读未落地不报
  DONE、dismiss_all 契约。
- 服务端单测 `server/test_screen_command.py`：两动作白名单、
  参数归一化、非法参数拒绝、非协调者下发拒绝。
- 真机 NOT_RUN：通知访问授权引导、监听绑定、真实通知的
  列表/点按/清除均需真机确认后才算可用。

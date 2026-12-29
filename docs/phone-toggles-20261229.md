# 手机控制开关类补齐（f578cf68，2026-12-29）

四个开关的现状与本单补齐范围。屏幕腿（screen leg）是 Android
无障碍服务；服务端只做白名单与参数校验，下发仍仅协调者席位，
设备端 human arm 门控不变。

| 开关 | 动作 | 状态读 | 开/关 | 系统限制（如实报错） |
|---|---|---|---|---|
| WiFi | `screen_wifi` | `state=status` | `state=on/off` | Android 10+ 非系统应用 `setWifiEnabled` 被拒 → 打开系统 WiFi 面板，`PENDING_USER_CONFIRM`；接受后回读验证才 `DONE`（既有） |
| 蓝牙 | `screen_bluetooth` | `state=status` | `state=on/off` | Android 13+ `enable()/disable()` 受限 → 打开蓝牙设置，`PENDING_USER_CONFIRM`；回读验证才 `DONE`（既有） |
| 飞行模式 | `screen_airplane_mode` | `state=status` | `state=on/off` | `Settings.Global.AIRPLANE_MODE_ON` 仅系统应用可写（或带外授予 `WRITE_SECURE_SETTINGS`）；被拒 → 打开飞行模式设置，`PENDING_USER_CONFIRM`；写接受后回读轮询，超时 `PENDING_STATE_UNCONFIRMED`（本单新增） |
| 勿扰 | `screen_dnd` | `state=status` | `state=on/off`，`mode=priority/none/alarms`（默认 priority） | 改 interruption filter 需用户授予通知策略访问（`ACCESS_NOTIFICATION_POLICY` + 系统设置授权）；未授权 → `REJECTED_PERMISSION_REQUIRED` 并打开授权设置引导；回读验证才 `DONE`（本单新增） |

共同规则：

- 读状态不需 arm；改开关是设备全局动作（飞行模式还会断开控制
  通道本身），须 human arm，未 arm 返回
  `REJECTED_CONFIRMATION_REQUIRED`，与 WiFi/蓝牙同一门控
  （`AppManageGate.radioAllowed`）。
- 已在目标状态返回 `DONE_ALREADY`，不重复写。
- 参数非法（`state=toggle`、`mode` 配 `off/status`、未知 mode）
  服务端与设备端双重拒绝 `screen_bad_args` /
  `REJECTED_BAD_ARGS`，不猜测、不静默忽略。
- 每次调用进审计日志（动作、目标状态、outcome），不记内容。

## iOS 受限说明

iOS 无公开 API 可读写 WiFi/蓝牙/飞行模式/勿扰开关，屏幕腿在
iOS 上不存在对应实现；本单不假装双端同逻辑，iOS 侧如实标注
受限：iOS 状态为 `NOT_IMPLEMENTED`。服务端动作下发到 iOS 设备席位时无执行端，不会伪造结果。

## 验证

- 纯逻辑单测 `ScreenPhoneTogglesTest`：参数契约、arm 门控、
  已达状态、写被拒开设置、SecurityException、回读未落地、
  勿扰无策略访问引导、静默 no-op 不报 DONE。
- 服务端单测 `server/test_screen_command.py`：两动作白名单、
  参数归一化与非法参数拒绝、非协调者下发拒绝。
- 真机 NOT_RUN：飞行模式/勿扰的系统面板与授权引导需真机确认。

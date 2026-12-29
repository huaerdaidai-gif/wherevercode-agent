# 手机控制设备开关二期（2026-12-29）

基线 main `68a00ed561767401c55fa8195ac92c73b6d07505`，分支
`feat/phone-device2-20261229`。已合的 wifi/bluetooth/airplane/dnd/
torch/vibrate/volume/brightness/device_status 不动；本期补六项。
屏幕腿是 Android 无障碍服务；服务端只做白名单与参数校验，下发
仍仅协调者席位（muse/owner）。

| 开关 | 动作 | 参数 | 系统限制（如实报错，不假装） |
|---|---|---|---|
| 定位 | `screen_location` | `state=on/off/status`，开启另需 `confirm=true` | `Settings.Secure.LOCATION_MODE` 仅系统应用可写，或带外授予 `WRITE_SECURE_SETTINGS`（`adb pm grant`）；被拒 → 打开系统定位设置，`PENDING_USER_CONFIRM`；写接受后回读轮询才 `DONE`。开启选高精度模式 |
| 热点 | `screen_hotspot` | `state=on/off/status`，开启另需 `confirm=true` | 无公开 API 切换系统 WiFi 热点（`startTethering`/`setWifiApEnabled` 为系统 API；`startLocalOnlyHotspot` 是另一张本地网，不冒充用户热点）→ 打开系统热点设置，`PENDING_USER_CONFIRM`。状态尽力读隐藏 `isWifiApEnabled`，系统不披露时 `enabled=null`，不编造 |
| NFC | `screen_nfc` | `state=on/off/status` | `NfcAdapter.enable()/disable()` 系统专用 → 打开 NFC 设置，`PENDING_USER_CONFIRM`；无 NFC 硬件回 `REJECTED_NO_ADAPTER`（含 status） |
| 自动旋转 | `screen_auto_rotate` | `state=on/off/status` | 写 `Settings.System.ACCELEROMETER_ROTATION`，需用户授予 `WRITE_SETTINGS` 特殊访问；未授权 → `REJECTED_PERMISSION_REQUIRED` 并打开授权引导；回读验证才 `DONE` |
| 息屏超时 | `screen_screen_timeout` | `op=get/set`，`seconds` 1..86400 | 设备钳制到 15..1800 秒，回 `requested_seconds`/`applied_seconds`；写 `SCREEN_OFF_TIMEOUT` 需 `WRITE_SETTINGS`，未授权显式 `REJECTED_PERMISSION_REQUIRED` + 引导；回读与钳制值一致才 `DONE` |
| 字体缩放 | `screen_font_scale` | `op=get/set`，`scale` 0.5..2.0 | 二选一选它（显示密度 `DISPLAY_DENSITY_FORCED` 需 `WRITE_SECURE_SETTINGS`，字体缩放 `FONT_SCALE` 走 `WRITE_SETTINGS` 可写）；设备钳制到 0.85..1.30，回 `requested_scale`/`applied_scale`；未授权显式拒绝 + 引导；回读一致才 `DONE` |

共同规则（与现有 toggles 一致）：

- 读状态（`state=status`/`op=get`）不需 arm；一切变更是设备
  全局动作，须 human arm，未 arm 回
  `REJECTED_CONFIRMATION_REQUIRED`（`AppManageGate.radioAllowed`）。
- 危险项：定位/热点开启另需 `confirm=true`，缺确认回
  `REJECTED_CONFIRMATION_REQUIRED` + `needs_confirmation=true`，
  不写、不跳设置。关闭不需 confirm。
- 已在目标状态回 `DONE_ALREADY`，不重复写。
- 参数非法（`state=toggle`、未知键、`op=get` 带值、bool 冒充
  数值、NaN/Inf scale、越界 seconds/scale）服务端与设备端
  双重拒绝 `screen_bad_args` / `REJECTED_BAD_ARGS`，不猜测、
  不静默忽略。钳制只发生在合法输入区间内并显式回报。
- 每次调用进审计日志（动作、目标、outcome，含坏参数），不记内容。
- 动作广播在 `screen_status.device_toggle_actions`。

## iOS：NOT_IMPLEMENTED

iOS 无公开 API 读写定位总开关/热点/NFC/自动旋转/息屏超时/
字体缩放，屏幕腿在 iOS 上无对应实现；本期不假装双端同逻辑，
iOS 侧如实标注 `NOT_IMPLEMENTED`。服务端动作下发到 iOS 设备
席位时无执行端，不会伪造结果。

## 验证

- 纯逻辑单测 `ScreenDeviceToggles2Test`：参数契约、arm 门控、
  confirm 危险项、已达状态、写被拒开设置 PENDING、热点状态
  null、NFC 无硬件、WRITE_SETTINGS 缺失引导、超时/字体钳制
  与回读、静默 no-op 不报 DONE。
- 服务端单测 `server/test_screen_command.py`：六动作白名单、
  参数归一化、非法参数拒绝、非协调者下发拒绝。
- 真机 NOT_RUN：定位/热点/NFC 的系统设置跳转、WRITE_SETTINGS
  授权引导、热点状态披露需真机确认。

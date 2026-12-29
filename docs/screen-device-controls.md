# Screen device controls （通知栏/快捷设置/音量/亮度）

Android screen-leg tools (branch `feat/screen-device-controls-20261228`):

- `screen_global` name `notifications` / `notification_shade`: open the
  notification shade (`GLOBAL_ACTION_NOTIFICATIONS`).
- `screen_global` name `quick_settings`: open quick settings
  (`GLOBAL_ACTION_QUICK_SETTINGS`).
- `screen_global` name `dismiss_shade` / `close_shade`: close the shade
  (`GLOBAL_ACTION_DISMISS_NOTIFICATION_SHADE`, API 31+; older API
  returns `REJECTED_UNSUPPORTED_API`).
- `screen_volume` args: `op=get|set|up|down|mute|unmute`,
  `stream=music|ring|notification|alarm|call`, `percent` 0-100 for
  set, `steps` 1-20 for up/down. Result carries index/max/percent/muted.
- `screen_volume` needs the `MODIFY_AUDIO_SETTINGS` manifest
  declaration; a `SecurityException` from AudioManager returns
  `REJECTED_PERMISSION_REQUIRED` with readable state, never DONE.
- `screen_brightness` args: `op=get|set|up|down|auto_on|auto_off`,
  `percent` 0-100 for set (switches to manual mode), `delta_percent`
  1-100 for up/down (default 10 percent points; the stepped result
  is clamped to 0-100% / 0-255 and switches to manual mode, with
  readback verification; an unreadable current value is
  `REJECTED_WRITE_FAILED`, never a step from an invented default).
  Writing needs
  the user-granted WRITE_SETTINGS special access (declared in the
  manifest); without it the outcome is
  `REJECTED_PERMISSION_REQUIRED`, the
  `ACTION_MANAGE_WRITE_SETTINGS` guidance screen for this package is
  launched (`guidance_launched`/`settings_action` in the result),
  and nothing is written. A refused write or readback mismatch is
  `REJECTED_WRITE_FAILED`. Execution semantics are unit-tested with
  fake Volume/Brightness backends plus a manifest-declaration test.

Invalid arguments return `REJECTED_BAD_ARGS`; nothing falls back to a
default action silently. The server validates and normalizes
`screen_volume` / `screen_brightness` arguments (op/stream enums,
integer percent/steps/delta_percent ranges, bool/string rejection,
unknown-key rejection) before queueing, mirroring the Android
contract, so malformed values never reach the device.

iOS: `NOT_IMPLEMENTED`. iOS has no accessibility screen leg and no
public API for another app to open the notification shade / quick
settings or set system volume/brightness; this is an honest platform
gap, not a hidden stub. Real-device verification NOT_RUN.
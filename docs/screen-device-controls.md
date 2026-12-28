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
- `screen_brightness` args: `op=get|set|auto_on|auto_off`,
  `percent` 0-100 for set (switches to manual mode). Writing needs
  the user-granted WRITE_SETTINGS special access; without it the
  outcome is `REJECTED_PERMISSION_REQUIRED`, never a fake success.

Invalid arguments return `REJECTED_BAD_ARGS`; nothing falls back to a
default action silently.

iOS: NOT implemented. iOS has no accessibility screen leg and no
public API for another app to open the notification shade / quick
settings or set system volume/brightness; this is an honest platform
gap, not a hidden stub. Real-device verification NOT_RUN.

# 屏幕截图录屏（MediaProjection）

屏幕腿新增工具（`ScreenLegHost` 动作，经既有 screen 命令通道下发）：

- `screen_screenshot`（别名 `screen_capture`）：截 PNG，回
  `format/width/height/bytes/png_base64`。参数 `max_dimension`
  （长边上限，默认 1280，钳制 320–2560）。
- `screen_record_start`：开始录屏（MP4/H.264，无音频），参数
  `max_dimension`、`fps`（默认 15，钳制 5–30）、`max_duration_ms`
  （默认 30000，钳制 1000–120000，到时自动停）。回文件路径与尺寸。
- `screen_record_stop`：停录，回 `file/bytes/duration_ms/format`；
  参数 `include_base64=true` 且文件 ≤8MB 时附 `mp4_base64`，超限
  只回路径并明示 `base64_omitted`。文件落在 App 外部专属目录
  `screen-recordings/`。
- `screen_capture_status`：授权/录制状态（也并入 `screen_status`
  的 `capture` 字段）。
- `screen_capture_release`：停录并释放授权与前台服务。

授权：首次截图/录屏弹出系统 MediaProjection 授权框，动作回
`screen_capture_consent_required`，机主在手机上点允许后重试。
授权保持期间有 mediaProjection 前台服务与常驻通知。系统停止、
释放、或平台拒绝复用授权（Android 14+ 单次令牌）时自动清掉并
重新弹授权。不绕过系统授权与锁屏：锁屏时截到的是锁屏界面。

真机 NOT_RUN：本分支只过 CI 编译/单测/Lint，授权弹窗、截图
内容、录屏文件可播性须真机验收后才算通。

前提：屏幕腿无障碍服务已开启（与其它 screen 动作同一入口）；
未开启时回 `screen_not_connected`，`screen_status.capture`
仍可看授权/录制状态。

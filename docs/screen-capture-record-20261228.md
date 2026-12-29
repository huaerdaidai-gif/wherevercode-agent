# 屏幕截图录屏（MediaProjection）

屏幕腿新增工具（`ScreenLegHost` 动作，经既有 screen 命令通道下发）：

- `screen_screenshot`（别名 `screen_capture`）：截 PNG，回
  `format/width/height/bytes/max_bytes/downsampled/png_base64`。参数
  `max_dimension`（长边上限，默认 1280，钳制 320–2560）。PNG 硬上限
  4MiB：超限有界降采样重试（最多 3 次），仍超限回
  `screen_screenshot_too_large` 并给文件路径（`screen-screenshots/`），
  不回无界 Base64。
- `screen_record_start`：开始录屏（MP4/H.264，无音频），参数
  `max_dimension`、`fps`（默认 15，钳制 5–30）、`max_duration_ms`
  （默认 30000，钳制 1000–120000，到时自动停）。回文件路径与尺寸。
  文件名带毫秒与唯一后缀并以 CREATE_NEW 语义预留，同秒重复录制
  不覆盖既有文件。
- `screen_record_stop`：停录，回 `file/bytes/duration_ms/format/valid`；
  停止异常或空文件回 `screen_record_invalid` 如实报失败。参数
  `include_base64=true`、文件有效且 ≤8MB 时附 `mp4_base64`，否则
  只回路径并明示 `base64_omitted`。文件落在 App 外部专属目录
  `screen-recordings/`。
- `screen_capture_status`：授权/录制状态（也并入 `screen_status`
  的 `capture` 字段），无障碍服务未开启时仍可查询；含
  `display_created`、录制中 `recording_elapsed_ms`/
  `recording_max_duration_ms`/`recording_remaining_ms`，与最近
  录制文件/字节/时长/有效性/错误。
- `screen_capture_release`：停录并释放授权与前台服务。

授权：首次截图/录屏弹出系统 MediaProjection 授权框，动作回
`screen_capture_consent_required`，机主在手机上点允许后重试。
授权后先启动 mediaProjection 前台服务并等其 `startForeground()`
成功回调（5 秒超时/失败不取 projection），再获取 projection。
每个 projection 只创建一个 VirtualDisplay，截图与录屏复用同一
display 并切换 surface（Android 14+ 单次限制），连续
截图→截图、截图→录屏、录屏停止→截图不重复弹授权。系统停止
投屏时统一停录、释放 display、清理状态并停前台服务，状态不再
误报录制中。不绕过系统授权与锁屏：锁屏时截到的是锁屏界面。

服务端注册（2026-12-29 补齐）：上述动作已注册进平台
`agent_screen_command` 白名单并做参数校验/清洗（范围与
`ScreenCaptureLogic` 钳制一致，越界/类型错回
`screen_bad_args` 不下发设备）；结果超 60000 字符上限时只省略
`*_base64` 载荷并明示 `base64_omitted`，文件路径/字节/时长/
有效性元数据保留，不再整单替换成错误。

双端口径：Android 为 MediaProjection 系统授权 + mediaProjection
前台服务通知（`POST_NOTIFICATIONS` 已声明），文件落 App 外部
专属目录 `screen-recordings/`。iOS 暂无屏幕腿（无 ReplayKit
扩展），录屏动作在 iOS 上为 `NOT_IMPLEMENTED`、不造文件；补齐需单独的
Broadcast Upload Extension 任务，不在本单范围冒充完成。

真机 NOT_RUN：本分支只过 CI 编译/单测/Lint，授权弹窗、截图
内容、录屏文件可播性须真机验收后才算通。

前提：截图/录屏动作经屏幕腿入口，无障碍服务未开启时回
`screen_not_connected`；`screen_capture_status` 与
`screen_status.capture` 不受此限，仍可看授权/录制状态。

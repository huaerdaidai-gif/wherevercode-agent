# 手机控制补齐：媒体与常亮（2026-12-29）

`screen_media` / `screen_keep_awake` 两项缺口补齐。语义在
`ScreenMediaAwake.kt`（纯逻辑，fake-backend 单测），服务层只做
AudioManager / PowerManager 适配；服务端 `server/platform.py`
白名单 + 严格参数校验（未知 op/未知键/非对象/非字符串 op/
minutes 越界双端拒绝），审计只记 op/outcome 不记内容。
变更类操作须 App 内人工武装（human arm），只读 status 不需。

| 工具 | 读 | 写 | 系统限制与如实回报 |
|---|---|---|---|
| 媒体 | `screen_media op=status` | `op=play/pause/play_pause/next/previous/stop/fast_forward/rewind` | status 只回 `AudioManager.isMusicActive` 等可读状态；无媒体会话权限，不编造曲目/歌手/进度。控制经 `AudioManager.dispatchMediaKeyEvent` 发 KeyEvent（DOWN+UP 成对）；该 API 为 void、无投递结果，纯逻辑层检查 DOWN/UP 两次派发结果（返回 false 或抛错均失败）：DOWN 失败仍尽力补 UP 防按键悬挂，UP 失败重试一次，任一最终失败 `REJECTED_PERFORM_FAILED` 不报 DONE。`DONE` 只表示两次派发调用无失败完成，不保证系统投递或播放器响应，回读 `music_active` 如实附带不冒充确认。未武装 `REJECTED_CONFIRMATION_REQUIRED` 且不发键 |
| 常亮 | `screen_keep_awake op=status` | `op=on`（可带 `minutes` 1..240，默认 30，越界拒绝不钳制）/ `op=off` | `PARTIAL_WAKE_LOCK` 只保持 CPU 唤醒，**不保证屏幕常亮**（屏幕超时归 device2 的 `screen_screen_timeout`）。重复 `on` 刷新截止时间并回报 `refreshed`；`off` 释放并回读 `isHeld` 才 `DONE`，已关回 `DONE_ALREADY`；带超时 acquire 到期自动释放；`screen_stop` 急停释放。状态回 `held`/`remaining_seconds`，未知不编数。`WAKE_LOCK` 权限 manifest 已声明 |

## iOS

iOS 无屏幕腿对应实现：两项均为 `NOT_IMPLEMENTED`，如实标注，
不假装双端一致。

## 验证

- Android 纯逻辑单测 `ScreenMediaAwakeTest`：op 解析/键码映射、
  arm 门控不发键、DOWN+UP 成对、派发抛错/返回 false 如实报错、UP 失败重试、时长校验、
  重复 on 刷新、off/DONE_ALREADY、到期自动释放、急停释放。
- 服务端单测 `server/test_screen_command.py`：合法透传/归一化、
  非法拒绝、非协调者拒绝。
- 真机 NOT_RUN；未合 main、未出包、未部署。

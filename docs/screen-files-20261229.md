# 手机控制文件控制（965，2026-12-29）

基线 main `9ecc63d08ab52e2c3ea7ce685b24d68e54be1fa8`，分支
`feat/phone-files-20261229`（分支-only，不合 main、不出包）。

## 已有（不改已通路径）

Android `screen_file_list/read/write/mkdir/delete/move` 与服务端
`agent_screen_command` 白名单此前已通：`root=app|shared` + 相对
path，绝对路径 / `..` / symlink（内链外链）逃逸一律拒绝；读
32KiB 分片、写 3800B 分片 append 续写；shared 根无全部文件访问
权限时显式 `file_permission_denied`，不伪造成功；审计只记路径。

## 本单补齐

- `screen_file_share`（Android + 服务端白名单）：沙箱内单个文件、
  上限 64MiB，暂存 `cache/screen-share/<uuid>/` 后经 FileProvider
  只读 URI 打开系统分享面板，目标由机主在面板选择，未选不发送；
  旧暂存（>1h）自动清理。目录/不存在/逃逸/超限显式报错。
- 危险操作确认门（双端同逻辑 `ScreenFileConfirmGate`）：
  share/delete 恒需 `confirm=true`；move/write 仅在覆盖已有内容时
  需 `confirm=true`；list/read/mkdir/append/新文件写不设门。
  未确认返回 `file_confirmation_required` + `needs_confirmation`。
  注意：delete 以往无 confirm 即可执行，本单起为有意收紧，
  调用方须带 `confirm=true`（非空目录仍另需 `recursive=true`，
  move 覆盖仍另需 `overwrite=true`）。

## iOS 受限（如实标注）

iOS 无 screen 命令桥、无 shared 存储根，只有 App 沙箱；平台下发面为 `NOT_IMPLEMENTED`。
`ios/WhereverCodeAgent/Services/ScreenFileOps.swift` 落同逻辑
（路径围栏 fail-closed、list/read 分片 bounded/write/mkdir/move/delete、caps、确认门、share 校验计划；目录枚举或文件大小确认失败一律 fail-closed 报错，不当空目录/0 字节），但尚未接平台下发，
share 呈现（UIActivityViewController）未接，不宣称 iOS 已通。

## 验证

本地单测：Android `ScreenClipboardFilesTest`、iOS
`ScreenFileOpsTests`、服务端 `test_screen_command.py`（CI 同头）。
真机 NOT_RUN，未合 main。

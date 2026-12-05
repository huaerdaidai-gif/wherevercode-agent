# 96e4aff2 第 3 轮证据包（双端 CI 绑定 + Android 真机原始证据）

最终交付头: 067679f391e4f4ec338ccbc230d3348b2a10d54f
分支: feat/channel-push-fix-20261206
（本证据提交为该 SHA 的子提交，仅新增 docs/96e4aff2-r3-evidence/ 下
文件，代码树与最终交付头逐字节一致，可 compare 核验）

## 一、CI 运行与 SHA 的绑定（逐 run 按 ID 核验）

GitHub Actions run 对象本身即带 head_branch / head_sha / event，
按 run ID GET /actions/runs/<id> 即可核验，不要按 event 过滤
（iOS 工作流只有 workflow_dispatch 触发，按 push/pull_request
过滤会漏掉它——上一轮审查未绑定成功的原因在此）。

| run ID | 工作流 | event | head_branch | head_sha | 结论 |
|---|---|---|---|---|---|
| 47575968085 | iOS | workflow_dispatch | feat/channel-push-fix-20261206 | 067679f391e4f4ec338ccbc230d3348b2a10d54f | success（全步，含步 14 导航测试、步 15 模拟器测试） |
| 47567430879 | iOS | workflow_dispatch | feat/channel-push-fix-20261206 | fc0d22878d129747746323c7046f391d0e9e41b1 | success（全步） |
| 47575926524 | Android CI | push | feat/channel-push-fix-20261206 | 067679f391e4f4ec338ccbc230d3348b2a10d54f | success |
| 47572624744 | Android 签名候选 | workflow_dispatch | fix/channel-offline-render-20261206 | cc80258daf6fd1d84b935bcfd9fa45221255d6e1 | success（产出下方真机所装的 261 包） |

067679f3 = 合并提交，双亲为 fc0d2287（iOS 修复 + Android 推送修复）
与 cc80258d（离线渲染修复）；iOS 代码在合并前后未变（合并只并入
Android 侧 MainActivity/测试改动），故 iOS 在 fc0d2287 与 067679f3
两跑均全步成功。

## 二、Android 真机端到端（原始截图在本目录）

- 设备: 小米 12（adb serial 50223a6f，LineageOS / Android 16），
  经 Mac USB adb 控制，截图为 exec-out screencap 原始帧
- 安装包: 签名候选 261（run 47572624744 的 candidate 工件
  15953864870），versionCode 261，
  versionName 0.5.8-native.261+cc80258d，
  apkSha256 3a920484a02b699316a47adfa0f2a50c3098c28001e99cd6a058748316c32ee4
  （android-release-candidate.json 原件在本目录）
- 安装: adb install -r 原位覆盖 260，dumpsys 读回 versionCode=261 双验

步骤与结果（2026-12-06 06:12–06:16 CST）:
1. 在线打开频道 → 最新消息正常显示（e261-online.png）；
   本地盘缓存由 10 条增长到 15 条（feed 投递落盘）。
2. 关 WiFi + 强停 + 冷启 → 频道页立即渲染盘缓存 15 条
   （e261-offline.png）。对照：260 包同场景全空——这就是
   cc80258d 修的缺陷（refreshTeamChannel 网络预拉堵死单飞刷新、
   唯一渲染排在其后；改为先渲染后预拉＋回填落盘）。
3. 强停期间发帖 fcc2d32130c34db7bf4a6c6222b87bde → 冷启后
   自动补齐出现（e261-catchup.png）。
4. App 停留频道页时发帖 → 在线推送即时到达（e261-live.png）。

四项全部通过。真机现仍装 261 包。

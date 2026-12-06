# 631f8391 TRAE 内嵌腿 Android 真机走查证据（登录前全链路）

- **任务号**: `631f83918340475980b047633c428907`（第 2 轮返工，`gen=2`）
- **设备**: 小米 12（LineageOS / Android 16，1080×2400），本机 root 控制，`screencap -p` 原始帧
- **测试安装包**:
  - 来源: GitHub Actions Android CI run `47624452699`，artifact `wherevercode-agent-ci-apk-32d0ea60f494ac37a83be9997a4b255f0b97b539`（id `15976853066`）
  - 绑定源码提交: `32d0ea60f494ac37a83be9997a4b255f0b97b539`（分支 `feat/trae-web-seat-20261206`）
  - 包名: `wherevercode.agent.ci`（与生产包 `wherevercode.agent` build 262 共存，未改动生产包及数据）
  - `versionName`: `0.5.8-native.212+32d0ea60.20261206075234`
  - `apkSha256`: `dec71b9c36aea9eb49fbbf644802246685e1efc11d79f350d97128749df88207`
- **走查时间**: 2026-12-06 17:33–17:42 CST
- **环境备注**: 真机 `settings get global http_proxy` 原设为 `127.0.0.1:18081` 且无监听进程（首次加载报 `net::ERR_PROXY_CONNECTION_FAILED`）；走查期间经本机既有 `127.0.0.1:1081`（`sslocal-arm`）临时桥接 `18081 → 1081` 后正常加载，走查结束即关闭临时桥，未改动系统设置。

## 步骤与截图清单（均在本目录）

1. `trae-01-add-agent.png` — 控制 → Agent →「＋ 添加 Agent」弹窗：展示「网页版 Agent」与「一键添加云端席」双入口。
2. `trae-02-webseat-catalog.png` — 网页版 Agent 目录页：标题「添加席位（9 站可插拔驱动）」，底部可见「＋ 一键添加 TRAE（网页版）」及安全提示（密码只输官网、Google 登录外跳不回拷 Cookie、默认仅观察）。
3. `trae-03-consent-dialog.png` — 点「＋ 一键添加 TRAE（网页版）」弹出 Opt-in 授权同意书（`https://work.trae.ai`），选择「仅观察（默认）」。
4. `trae-04-seat-added.png` — TRAE（网页版）席位落座：卡片显示「驱动门：仅观察 · 授权：仅观察」，操作按钮齐全（打开/登录、重新检测、暂停并接管、服务的频道、删除），目录项切换为「已添加」。
5. `trae-05-webview-open.png` — 点「打开 / 登录」：内嵌 WebView 正常加载 `https://work.trae.ai/`（「Build with TRAE」工作台入口与输入框可见），顶部操作栏展示「完成 / 登录页 / 暂停并接管 / 检测登录」。
6. `trae-06-login-page.png` — 点顶部「登录页」：内嵌 WebView 准确跳转并完整渲染 `https://www.trae.ai/login`（「Log in」含 GitHub / Google / Email + Password 入口）。
7. `trae-07-detect-login.png` / `trae-07-recheck-status.png` — 在登录页点「检测登录」及返回席位页点「重新检测」，未登录态下保持安全门，不触发自动发送。

## 驱动与落盘状态日志

- `trae-webseats.xml` — 实机 `shared_prefs/webseats.xml` 落盘快照：`seatId=trae-web-b951`、`driverId=trae-web`、`driverGate=observe_only`、`consentScope=observe_only`、`killSwitch=false`。
- `trae-logcat-filtered.log` — 实机 `logcat` 过滤日志，包含 WebView 沙盒进程拉起（Chromium `153.0.8010.36`）、`https://www.trae.ai/login` 页面加载与未登录态回执（`GetUserInfo` 401 `user_is_login: false`）以及 `work.trae.ai` 加载记录。

## 喊停边界（待机主接力）

- **已停在真人登录一步**：未输入任何账号密码，未解除 `observe_only` / `verified=false`。
- 待机主在真机内嵌浏览器完成 TRAE 官网真人登录后，再继续登录后 DOM 核验与频道 `@` 一轮对话 E2E。

# d336f6e4 AWS Quick 席位 Android 真机走查证据（登录前全链路）

- **任务号**: `d336f6e48c02408890aa7e08d2a18727`（第 2 轮返工，`gen=2`）
- **设备**: 小米 12（LineageOS / Android 16，1080×2400），本机 root 控制，`screencap -p` 原始帧
- **测试安装包**:
  - 来源: GitHub Actions Android CI run `47625170336`，artifact `wherevercode-agent-ci-apk-74a33bd128494697c00d38a22c71a4f89e80a912`（id `15977631227`）
  - 绑定源码提交: `74a33bd128494697c00d38a22c71a4f89e80a912`（分支 `feat/aws-quick-web-seat-20261206`）
  - 包名: `wherevercode.agent.ci`（与生产包 `wherevercode.agent` build 262 共存，未改动生产包及数据）
  - `versionName`: `0.5.8-native.212+74a33bd1.20261206080205`
  - `apkSha256`: `b623d283844e75ae78cae6b5d458c13697756d8f65a10694e17537782b907dbc`
- **走查时间**: 2026-12-06 17:42–17:46 CST
- **环境备注**: 真机 `settings get global http_proxy` 原设为 `127.0.0.1:18081` 且无监听进程；走查期间经本机既有 `127.0.0.1:1081`（`sslocal-arm`）临时桥接 `18081 → 1081` 完成实网加载，走查结束即关闭临时桥，未改动系统设置。

## 步骤与截图清单（均在本目录）

1. `quick-01-add-agent.png` — 控制 → Agent →「＋ 添加 Agent」弹窗。
2. `quick-02-webseat-catalog.png` — 网页版 Agent 目录页：标题「添加席位（9 站可插拔驱动）」，底部可见「＋ 一键添加 AWS Quick（网页版）」。
3. `quick-03-consent-dialog.png` — 点「＋ 一键添加 AWS Quick（网页版）」弹出授权同意书（`https://quick.aws.com`），明确显示邮箱＋密码登录引导（「请使用『邮箱＋密码』登录 AWS Quick……请勿默认点击 Google 社交登录」），选择「仅观察（默认）」。
4. `quick-04-seat-added.png` — AWS Quick（网页版）席位落座：「驱动门：仅观察 · 授权：仅观察」，目录项切换为「已添加」。
5. `quick-05-webview-open.png` — 点「打开 / 登录」：内嵌 WebView 顶部常驻邮箱＋密码引导条及「完成 / 登录页 / 暂停并接管 / 检测登录」操作栏，页面成功加载 `aws quick` 落地页（含 `Sign in` / `Sign up for free`）。
6. `quick-06-login-page.png` / `quick-07-detect-login.png` — 点顶部「登录页」（`https://quick.aws.com/sn`）及「检测登录」，页面完整渲染无 WebView 拦截。
7. `quick-07-signin-form.png` — 点网页内 `Sign in` 后顺利到达官方邮箱登录表单（「aws quick / Get started / Email (`username@example.com`) / 继续」），顶部仍清晰展示邮箱＋密码引导条，无浏览器拦截。

## 驱动与落盘状态日志

- `quick-webseats.xml` — 实机 `shared_prefs/webseats.xml` 落盘快照：`seatId=aws-quick-web-26af`、`driverId=aws-quick-web`、`driverGate=observe_only`、`consentScope=observe_only`、`killSwitch=false`。
- `quick-logcat-filtered.log` — 实机 `logcat` 过滤日志，记录 WebView 沙盒进程拉起（Chromium `153.0.8010.36`）以及真实登录重定向链：`quick.aws.com/sn` → `https://profile.aws.amazon.com` → `https://us-east-1.sso.signin.aws`（`Shortbread script loaded and ready`）。
- **真机实测新发现（供登录后驱动校准）**: 真实 `Sign in` 流程会经 `profile.aws.amazon.com` 跳至 `us-east-1.sso.signin.aws`；待机主登录后一并核对登录后工作台域名/DOM 并把 `signin.aws` 补入 `AwsQuickWebDriver` 登录态识别列表。

## 喊停边界（待机主接力）

- **已停在真人邮箱登录一步**：未输入任何邮箱或密码，未解除 `observe_only` / `verified=false`。
- 待机主在真机内嵌浏览器输入邮箱＋密码完成 AWS Quick 真人登录后，再继续登录后 DOM 核验与频道 `@` 一轮对话 E2E。

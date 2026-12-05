# fb50bab5 Android 真机走查证据（收尾第 2 项）

- 设备: 小米 12（adb serial 50223a6f，LineageOS / Android 16），经 Mac USB adb
  控制，截图为 exec-out screencap 原始帧
- 安装包: 签名候选 262（run 47578078985，工件 15957267874），
  versionCode 262，versionName 0.5.8-native.262+10e44ba5.20261205223932，
  apkSha256 41c9920cce5826f6703127b91d459d403c0b08aaaf71a668fb312bb20971e5dd
  （android-release-candidate.json 原件在本目录）
- 安装: adb install -r 覆盖 261，dumpsys 读回 versionCode=262 双验
- 时间: 2026-12-06 07:01–07:03 CST

步骤与结果（截图在本目录，文件名对应）:
1. w262-add.png — 控制 → Agent →「添加 Agent」：顶部两席位入口
   「网页版 Agent（8 站内嵌浏览器）」「一键添加云端席（MCP 连接器 / 扫码导入）」
   与说明文案（密码只在官网输；云端席支持一键预设与扫码/粘贴配对）。
2. w262-web.png — 网页版 Agent 页：已添加 Claude（网页版）席位卡
   （仅观察；驱动门/授权均仅观察；打开/登录、重新检测、暂停并接管、
   服务的频道、删除；启用开关；Kill Switch；在岗设备：本机在线、iPhone 离线）
   ＋「添加席位（8 站可插拔驱动）」一键添加列表。
3. w262-added.png — 点「一键添加 ChatGPT」先弹授权同意书（读取范围、
   自行登录、App 不接触密码/验证码/Cookie、不确定即停不重发、可随时接管），
   三个选择：允许发送 / 取消 / 仅观察（默认）。本次选「仅观察（默认）」。
4. w262-seat2.png — ChatGPT（网页版）席位落座：驱动门仅观察 · 授权仅观察，
   目录项变「已添加」。
5. w262-toggle.png — 关「启用」开关：徽标变「已停用」，开关即时生效。
6. w262-del.png — 点「删除」弹确认：明示仅删本席位记录与平台令牌，
   不影响设备/项目/模型/其他 Agent，网页登录态不清除。
7. w262-final.png — 确认删除后：已添加席位仅剩 Claude，
   目录恢复「+ 一键添加 ChatGPT」。

全部通过。走查后真机仍装 262 包，席位状态恢复走查前（仅 Claude 席）。

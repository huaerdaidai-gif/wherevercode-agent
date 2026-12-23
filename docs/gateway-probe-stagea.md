# 网关阶段 A 探针：iOS 代理覆盖 + 安卓 loopback

状态：代码 + CI 层交付；**真机覆盖 NOT_RUN**，待 Funk 在 iPhone / 小米 12
按本清单验证后才可称覆盖成立。本探针不合 main、不出包、不装机，
不碰四腿 SeatScripts / 共享引擎，不改 `.github/workflows/`。

## 目标与口径

最小探针验证 App 内本地代理能否接管一条网页腿的流量，不做全量网关：

- 本地代理只听 `127.0.0.1` 临时端口，借系统出口转发
  （CONNECT 隧道 + 明文 HTTP 绝对 URI 改写）。
- 探针默认关，开关在开发者选项可达；打开才启动代理。
- 失败明说、不静默直连（fail-closed）：代理没起来或 WebView
  代理设置失败时拒绝加载并在日志写清原因。
  - iOS：`ProxyConfiguration.allowFailover = false`。
  - 安卓：网络库显式 `Proxy(127.0.0.1:port)` 无直连回退；
    WebView 走 `ProxyController`，设置失败拒绝 load。
- 目的地最小 allowlist（双端统一）：CONNECT 只许
  `httpbin.org:443` / `ws.postman-echo.com:443`，明文 HTTP 只许
  `httpbin.org:80`；其余域名/IP/端口一律 403。DNS 解析后只从
  公网/VPN fake-ip（198.18/15、fc00::/18、fdfe:dcba:9876::/48）
  里选一个钉死直连（IPv4 fake-ip 优先），私网条目永不连接
  （防 DNS rebinding），无可用地址才 403 且日志打印全部解析
  结果。安卓探针独立进程配 WebView 数据目录后缀
  `gatewayprobe`，避免与主进程共用 app_webview 锁。随机端口与 UI 开关
  不作为安全边界。
- 调用方认证（双端统一）：每次启动生成 32 字节不可猜测随机
  凭证，只在进程内存交给本 App 探针客户端（iOS
  `ProxyConfiguration.applyCredential`；安卓网络库/WebSocket
  带 `Proxy-Authorization`，WebView 只应答 127.0.0.1 代理的
  407），不写日志/不落盘。入口转发前验证，缺失/错误一律
  407 fail-closed、不连目标；stop 清空，下次启动重新生成。
- 证据三件套对上才算真走本地网关：探针随机串 `gwprobe=<16 位>`
  被 echo 服务回显、代理日志出现对应 `CONNECT host:443`、
  代理计数（CONNECT 数 / 上下行字节）增加。

## iOS 实现要点

- `ios/WhereverCodeAgent/Services/GatewayProbe.swift`
  - `GatewayProbePolicy`：默认关 + fail-closed 决策（纯逻辑单测）。
  - `GatewayLoopbackProxy`：NWListener 只听 127.0.0.1 临时端口，
    CONNECT / 明文 HTTP 转发到系统出口，记事件与计数。
  - `GatewayProbeConfiguration`：URLSession 与 WKWebsiteDataStore
    共用同一 `ProxyConfiguration`（127.0.0.1:port，allowFailover=false）。
- `ios/WhereverCodeAgent/Views/GatewayProbeView.swift`
  - 开发者选项入口页；开关打开才启动代理，失败关开关并明说。
  - WebView 探针顺序：独立 nonPersistent 数据仓 →
    `store.proxyConfigurations = [...]` → 创建 WKWebView → load。
    不碰四腿席位的 WebView / 数据仓。
  - 四个按钮：URLSession（HTTPS echo）、WebView（WKWebView echo）、
    WebSocket（WSS echo）、长连接（服务端延迟 3 秒）。
- `ios/WhereverCodeAgentTests/GatewayProbeTests.swift`
  - 默认关 / fail-closed / CONNECT 解析 / 随机串 / URLSession 代理配置。

## 安卓实现要点

- `android/app/src/main/java/wherevercode/agent/core/gateway/GatewayProbe.kt`
  - `GatewayProbePolicy` / `GatewayProbeToken` / CONNECT 解析 /
    绝对 URI 改写（纯逻辑单测）。
  - `GatewayLoopbackProxy`：ServerSocket 只听 127.0.0.1 临时端口，
    CONNECT / 明文 HTTP 转发到系统出口，记事件与计数。
  - `GatewayProbeClient`：HttpURLConnection 显式 Proxy 跑
    HTTPS / 长连接；WebSocket 走 CONNECT 隧道 + TLS + 最小
    RFC6455 握手/文本帧，无直连回退。
  - `GatewayWebViewProxy`：直调 `androidx.webkit.ProxyController`
    异步设置进程级代理覆盖（主线程只发起不等待，旧同步
    latch 等待真机死锁+ANR）；设置失败/超时明说并拒绝加载
    WebView，迟到回调清覆盖。关闭/离开页面即清除。
- `android/app/src/main/java/wherevercode/agent/ui/GatewayProbeScreen.kt`
  - 开发者选项入口页；开关、四个探针按钮、日志与计数同 iOS。
  - 顺序：异步设 ProxyController，回调成功后才创建 WebView 并 load。
  - 隔离：探针 Activity 在 Manifest 声明独立进程
    `:gatewayprobe`，该进程只创建探针 WebView；
    ProxyController 进程级覆盖只作用于该进程，
    设置/清除不影响主进程四腿 WebView。
  - 关闭语义：`stop()` 原子禁止新连接并关闭全部活动
    client/target 连接，已建立隧道立即中断。
- `android/app/src/test/java/wherevercode/agent/core/gateway/GatewayProbeTest.kt`
  - 默认关 / fail-closed / CONNECT 解析 / 改写 / 随机串。

## 真机清单（NOT_RUN，待 Funk 验）

### iPhone

1. 装探针分支构建（出包/装机由 Funk 决定，本单未做）。
2. 打开 App → 开发者选项 →「网关阶段 A 探针」，确认开关默认关、
   端口显示「未启动」、无日志加载。
3. 打开开关：日志应出现随机串与「loopback 代理已监听 127.0.0.1:<端口>」；
   若启动失败，日志明说失败且开关自动关、无任何页面加载（fail-closed）。
4. 点「URLSession 探针」：日志出现 `CONNECT httpbin.org:443`、
   status=200、随机串回显=true、CONNECT 计数增加。
5. 点「WebView 探针」：日志先写 proxyConfigurations 已设再 load；
   页面显示 echo JSON 且含随机串；CONNECT 计数再次增加。
   这一步是 WKWebView 覆盖的关键证据。
6. 点「WebSocket 探针」：日志出现 `CONNECT ws.postman-echo.com:443`，
   回话含随机串（回显=true）。若失败，看有无 CONNECT：
   有 CONNECT 无回话 = 隧道通、WS 层问题；无 CONNECT = 未覆盖。
7. 点「长连接探针」：耗时约 3 秒、status=200、随机串回显=true。
8. 关开关：日志写代理停止、探针 WebView 已销毁；再点探针按钮应
   提示未打开/不加载，不出现直连请求。
9. 记录：iOS 版本、构建号、每步日志截图、CONNECT 计数前后值。
   任一步随机串回显但 CONNECT 未增加 = 未走本地网关，判未覆盖。

### 小米 12

1. 装探针分支构建（出包/装机由 Funk 决定，本单未做）。
2. 打开 App → 开发者选项 →「网关阶段 A 探针」，确认开关默认关。
3. 打开开关：日志出现随机串与「loopback 代理已监听 127.0.0.1:<端口>」；
   失败则明说且拒绝加载（fail-closed）。
4. 点「网络库探针」：`CONNECT httpbin.org:443`、status=200、
   随机串回显=true、计数增加。
5. 点「WebView 探针」：日志先写设置中、回调后写已设再 load；
   页面 echo 含随机串、CONNECT 计数增加。若日志写
   「WebView 代理设置失败…拒绝直连加载」，说明该构建无
   androidx.webkit 或系统 WebView 不支持覆盖，如实记录，
   不要改直连凑数。
6. 点「WebSocket 探针」：`CONNECT ws.postman-echo.com:443` +
   回话含随机串；失败判读同 iPhone 第 6 步。
7. 点「长连接探针」：耗时约 3 秒、status=200、随机串回显=true。
8. 关开关：代理停止且活动连接全部关闭、WebView 代理覆盖清除；
   探针在独立进程 :gatewayprobe，主进程四腿不受影响（真机待验）。
9. 记录：MIUI/Android 版本、WebView 版本、构建号、每步日志截图、
   CONNECT 计数前后值。

## 未验项（NOT_RUN）

- iPhone 真机 WKWebView / URLSession / WSS / 长连接覆盖：NOT_RUN。
- 小米 12 真机 WebView（ProxyController）/ 网络库 / WSS / 长连接覆盖：NOT_RUN。
- 熄屏、后台、切网、代理进程被杀后的恢复：本阶段不验，NOT_RUN。
- 四腿真实站点（ChatGPT/Gemini/豆包/Claude）经代理登录态：本阶段不碰，NOT_RUN。

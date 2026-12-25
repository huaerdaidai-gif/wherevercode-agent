# iOS 出站内核阻塞说明（形态一 App 内网关）

## 现状（真阻塞，不假装通）

- 安卓：shoes v0.3.8 以 exec 二进制随 APK 打包，本地 SOCKS5
  入站 -> AnyTLS / VLESS+REALITY 出站，节点路由已通。
- iOS：仓内无 libshoes 内核打包——无 xcframework、无 SPM
  依赖、无 Rust static lib。`GatewayProbe.swift` 只有
  NWConnection loopback CONNECT 代理（借系统出口转发）+
  `ProxyConfiguration(httpCONNECTProxy, allowFailover=false)`
  + 调用方凭证 + 目的地 allowlist，没有 AnyTLS/VLESS 出站。
- iOS 沙盒不许 exec 随包二进制（与安卓根本不同），所以
  「把安卓那个二进制塞进 IPA」这条路不存在；内核必须以
  静态/动态库形式链进 App 进程内运行。
- 本交付的处置：纯逻辑与 UI 先齐，节点路由 fail-closed 并
  明说（`GatewayB2RoutePolicy.kernelMissingReason`、
  `GatewayB2MissingKernel.start` 恒抛 `kernelMissing`、
  设置页顶部橙色横幅）。豆包字节系/国内精选直连、广告
  REJECT、bypass 判定不依赖内核，可正常工作；走节点的
  域名一律拒绝，绝不静默直连。测速（TCP 计时）可跑，
  但测速通不等于出站可用，UI 已明说。

## 集成点（已留接口）

`GatewayB2OutboundKernel` 协议（GatewayB2.swift）：
`isAvailable` / `unavailableReason` /
`start(node:) async throws -> UInt16`（起本地 SOCKS5 入站
返回端口）/ `stop()`。内核落地后实现该协议，loopback
CONNECT 代理把节点路由转发到该 SOCKS 上游（域名透传、
远端解析，与安卓同形），纯逻辑与 UI 不动。

## 方案选项

### A. shoes Rust static lib -> xcframework（推荐，难度中）

- 做法：shoes 本就是 Rust 项目（安卓 exec 二进制同源）。
  CI 里用 Rust iOS target（aarch64-apple-ios +
  aarch64-apple-ios-sim）编 static lib，配 C 头文件
  （start/stop/端口查询的 FFI 面），`xcodebuild
  -create-xcframework` 打包，SPM binaryTarget 或直接进
  Xcode 工程链接；Swift 侧实现 `GatewayB2OutboundKernel`
  调 FFI，配置渲染复用安卓 `GatewayB2CoreConfig` 的 YAML
  形状（SOCKS 入站 -> 节点出站）。
- 优点：与安卓同内核同协议实现，AnyTLS + VLESS+REALITY
  + Vision 一次齐；行为口径双端一致；不重写协议。
- 难度/风险：
  - shoes 是否已有 library 入口（非 main 二进制）需核：
    若只有 bin target，要给上游加 lib 入口或在自有 fork
    抽一层，属可控改造但要维护 fork 与钉版升级。
  - Rust 交叉编译链进 CI：iOS CI 现为 Xcode 15.2 口径，
    加 rustup target + 链接参数（-lc++ 等系统库依赖以
    实际链接错误为准逐个补），CI 时长与缓存要管。
  - 包体积：安卓 libshoes.so 约 28MB，iOS static lib
    链接后增量同量级，IPA 明显变大（功能必需，明说）。
  - 进程内运行：内核与 App 同进程，崩溃即 App 崩；
    需 FFI 层 panic 捕获（catch_unwind）与启停幂等。
  - 侧载签名：xcframework 静态链接不新增 entitlement，
    不交费侧载口径不变；不做 TUN 就不需要
    NetworkExtension 付费能力，这条不碰。
  - App Store 审核口径（若将来上架）：代理类功能审核
    风险与本方案无关地存在，当前侧载分发不涉及。

### B. Swift 原生实现 AnyTLS 客户端（难度高，不推荐作主线）

- 做法：AnyTLS 外层是 TLS，内层是其自有帧协议（认证、
  流复用、padding 等）。用 Network.framework 的 TLS
  （NWConnection + NWProtocolTLS）做外层，Swift 实现
  内层帧编解码与多流复用，再接 loopback 代理的每条
  CONNECT 到一条流。
- 可行性：协议本身不算庞大，单做 AnyTLS 理论可达；
  但 VLESS+REALITY 完全是另一套（REALITY 握手涉及
  X25519、伪装 TLS ClientHello、Vision 流控），Swift
  原生重写等于重造半个内核，且要跟上游协议演进。
- 难度/风险：双协议双实现、与安卓行为口径漂移、
  TLS 指纹/握手细节踩坑面大、长期维护成本最高；
  只在「只要 AnyTLS、不要 VLESS」且拒绝 Rust 链时
  才成立。Funk 的节点两种都有，此路不齐。

### C. 其他现成内核库（sing-box / Xray 的 iOS 库形态）

- sing-box 有 libbox（gomobile 打的 xcframework，
  官方 iOS 客户端在用）；Xray-core 亦有社区 iOS 库
  封装。两者都支持 AnyTLS（sing-box）/ VLESS+REALITY。
- 难度/风险：引入第二套内核与配置方言（与安卓 shoes
  配置渲染分叉）、体积大、许可证与上游更新节奏要核、
  gomobile 产物与 Xcode 15.2 链接兼容性要实测；
  换内核等于双端行为口径重新对齐。除非 A 的 fork
  维护被证伪，不优先。

## 结论

走 A：shoes Rust static lib CI 构建 xcframework，
`GatewayB2OutboundKernel` 已留好接缝。在 A 落地前，
iOS 节点路由保持 fail-closed 明说，不出「假通」包；
直连/拒绝/规则/订阅/测速/诊断先行可用。A 的第一步
是核 shoes 上游有无 library 入口并在 CI 试编
aarch64-apple-ios static lib（只验编译链接，不接 UI），
这一步需要 Funk 批准动 CI 后再做，本交付未动。

## E 单补记（2026-12-24）

订阅自动更新已接线：已存链接到期打开网关页自动拉取，
失败保留旧节点（`GatewayB2SubscriptionAutoUpdate` 判定 +
单测负例）。同头 iOS CI run 51520638833 的 Xcode
模拟器 job 两次 wedged rc=124（TEST BUILD SUCCEEDED、
SPM 纯逻辑 success），属模拟器队列故障非代码失败；
rerun 被 GitHub 403 拒，故以本补记推新头重触发 CI。

## E 单 round2 返工状态（2026-12-24）

审查 CHANGES_REQUESTED 三阻断处置：

1. 导航可达（已修）：`ConnectionManagementView`（活路由
   `connections`）新增「网关」section，NavigationLink 到
   `GatewayB2View`（accessibilityIdentifier
   `connections.gateway`），并加模拟器渲染测试
   `testScreenshotGatewayB2`。此前该页仅 pbxproj 编译引用、
   App 内无入口。
2. 节点出站内核（仍真阻塞，未完成）：仓内 shoes 只有安卓
   `android/tools/provision-shoes.sh` 下载的 aarch64 Linux
   musl exec 二进制（v0.3.8 钉版校验），iOS 沙盒不能 exec；
   无 xcframework/SPM/Rust static lib。落地须方案 A：
   Rust iOS target 编 static lib + C FFI + xcframework +
   CI workflow 改造。`.github/workflows/` 对 muse4 为
   写禁区，且上文结论明示 A 第一步需 Funk 批准动 CI。
   在 Funk 裁定（批准 CI 改造 / E 降级为阻塞未完成 /
   另派内核单）前，E 不得报交付完成，节点路由保持
   fail-closed 明确拒绝，绝不直连兜底。
3. 运行验收（仍 NOT_RUN）：真机 WKWebView
   proxyConfigurations 覆盖、真实订阅拉取、节点出站/出口
   IP、shoes iOS arm64 构建均未验，模拟器测试不替代。

## E 单 round2 CI 补记（2026-12-24）

头 `d4cc1a45` 同头 iOS run 51541309875：Xcode Build &
Simulator、Contract 实质 success，SPM 纯逻辑测试步骤
success，但 coverage artifact 上传 FinalizeArtifact
ETIMEDOUT 致 SPM job 与 Gate failure，属基础设施故障
非代码失败；rerun 被 GitHub 403 拒，故以本补记推新头
重触发 CI。Settings「网关（App 内）」入口亦已补
（accessibilityIdentifier `settings.gateway`）。

## E 单 round3 返工状态（2026-12-24）

审查 CHANGES_REQUESTED 三阻断处置：

1. 节点出站内核（仍未完成，等内核单）：iOS 内核
   xcframework 正式单 `79db48d37ee64fe1b05c649f84379072`
   已派 muse3（频道登记，Funk 已批准口径以主对话为准）。
   内核交付前本单不冒充可用：`GatewayB2MissingKernel`
   恒不可用、NODE 路由 fail-closed 502 明确拒绝，
   绝不直连兜底。内核落地后实现
   `GatewayB2OutboundKernel` 接线再验。
2. App 内全部 WKWebView 覆盖（本轮已盘点+统一）：
   全仓实查 import WebKit / WKWebViewConfiguration /
   SFSafariViewController / ASWebAuthenticationSession，
   生产代码只有两个 WKWebView 创建点——网页腿席位
   `WebSeatSession`（登录浏览器与隐藏宿主同一实例，
   `WebSeatViews` 只包装不新建）与网关探针页
   `GatewayProbeModel.runWebViewProbe`；无通用内嵌
   浏览器、无打开链接 WebView、无 SafariServices。
   两处统一经 `GatewayB2WebViewWiring` 应用
   proxyConfigurations（allowFailover=false）+
   `GatewayB2LoadGate` 加载门 fail-closed；覆盖清单
   登记于 `GatewayWebViewCoverage` 注册表并有单测
   `testWebViewCoverageRegistry` /
   `testProbeLoadGateParity`。附件 URL 预览走
   `UIApplication.shared.open` 离开 App 到系统浏览器，
   不在 App 内、proxyConfigurations 无法覆盖，
   注册表如实登记 externalOpen 未覆盖，不冒充。
3. 运行验收（仍 NOT_RUN）：真机 WKWebView
   proxyConfigurations 覆盖、真实订阅拉取、节点出站/
   出口 IP、iOS arm64 内核构建均未验，模拟器/纯逻辑
   测试不替代。未合 main、未出包、未部署。

## 内核单 79db48d3 进展（2026-12-24）

- CI：ios.yml 新增 shoes-kernel job（主席位落，分支
  `feat/gateway-ios-kernel-20261224` 头 `0222ea8c`）：钉
  shoes v0.3.8 tag 编 aarch64-apple-ios +
  aarch64-apple-ios-sim static lib，xcodebuild 打
  Shoes.xcframework，manifest 记 commit/sha256；
  gate-run/package-ipa 下载到 ios/Frameworks 并校验
  存在，缺失 fail-closed。iOS run 51556571296 已触发。
- Swift/pbxproj 接线（muse3，头 `9f6fb701`）：
  `GatewayShoesKernel.swift` 配置渲染（与安卓
  GatewayB2CoreConfig 同形）+ manifest 解析/哈希校验 +
  可用性判定；project.pbxproj 把 Shoes.xcframework 链入
  App target Frameworks 阶段并加 FRAMEWORK_SEARCH_PATHS；
  `GatewayShoesKernelTests` 覆盖渲染/清单负例/判定矩阵。
- 仍阻塞（如实）：v0.3.8 的 include/shoes.h 本地未核实
  ——github.com 下载 cfal/shoes 审批卡待 wesly 批，未批
  不冒充已下载、不猜 FFI 符号。FFI 接通前
  GatewayShoesKernel 恒不可用、节点路由 fail-closed，
  不报可用。真机/真实订阅/真实节点 NOT_RUN，未合 main。

## 内核单 79db48d3 落地（2026-12-24）

Funk 批准方案 A 后：CI `shoes-kernel` job 按钉版 v0.3.8
（与安卓同版）下载源码包并校验 sha256、应用仓内补丁
`ios/tools/shoes-ffi-server-only.patch`（上游 FFI 原生强制
TUN device_fd，补丁使 TUN 可选、server-only SOCKS 入站
可跑），Rust 编 aarch64-apple-ios / aarch64+x86_64
apple-ios-sim static lib，`xcodebuild -create-xcframework`
打包 `Shoes.xcframework`（不入库），gate-run/package-ipa
下载校验后链接 App target。Swift `GatewayShoesKernel`
接 shoes.h FFI（init/start/stop/version 钉版判定），
`GatewayB2Runtime` 开关开时起内核、节点路由经
`GatewaySocks5Client` SOCKS5 上游出站（域名透传远端
解析）；内核缺失/版本不符/启动失败一律 fail-closed
明说，绝不直连兜底。真机/真实订阅/真实节点出口
NOT_RUN。

## 内核单 79db48d3 CI 复核（2026-12-25）

头 `670a11344e9964f66692764b43e76938ed9a55a8` 同头 iOS
run 51572987075：Detect / Contract & Wiring success；
Shoes Kernel XCFramework job cancelled 未跑、Xcode Build &
Simulator Tests skipped（不计通过）；SPM 唯一红为
LanPlatformServerTests webhook replay 用例（不在本单
diff 内）。rerun 被 GitHub 403 拒（token 无 Actions 写
权限），故以本补记推新头重触发 CI，验 Shoes/Xcode/SPM/
Contract 实质结果。真机/真实节点 NOT_RUN，未合 main。

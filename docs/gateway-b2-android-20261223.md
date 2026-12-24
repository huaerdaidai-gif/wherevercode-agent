# 网关阶段 B2 安卓最小交付

任务 `62ca9ce35a1e438a8fafdfd0ed6b06bd`，分支
`feat/gateway-b2-android-20261223`，基线 main
`31c3a3085e7f10f71974bf4a4e2b9e87b59d76cf`（B1 已合 main）。
不合 main、不部署、不发版。真机 NOT_RUN。

## 交付

- 开关默认关（`GatewayB2Store`，SharedPreferences 默认 false）；
  手填一个 VLESS+REALITY 节点（server/port/UUID/REALITY
  public key/short id/SNI/flow），不内置节点/订阅/密钥；
  节点 JSON 经 AndroidKeyStore AES-GCM 加密落盘，密钥字段
  不进日志/toString，设置页不回显。
- 正式版进四腿主进程：`GatewayB2Runtime` 由现有 specialUse
  前台服务 `AgentService` 同进程托管，开关开时持有 partial
  WakeLock + WifiLock；探针独立进程未验主进程，本单主进程
  接线如实测（CI 编译/单测，真机 NOT_RUN）。
- 本地 loopback CONNECT 代理（407 调用方认证在转发前）路由：
  bypass（回环/私网/`*.ts.net`/平台域名）与豆包域名直连，
  其余（Gemini 等）走节点：经本地内核 SOCKS5 上游、
  ATYP=domain 域名透传远端解析；节点未配置/内核未就绪/
  上游失败一律 502 fail-closed，绝不直连兜底。
- WebView 最小钩子：`WebSeatEngine` 的 WebViewClient 新增
  `onReceivedHttpAuthRequest`，只应答 127.0.0.1 网关代理
  407，其他 host 取消；不碰脚本/确认逻辑。round2 加载门
  统一收口：初始 load、`loadHome()`、`navigateForAsk()`、
  `reloadOrLoad()` 的全部 loadUrl/reload 入口经
  `gatedLoad/gatedReload` + `GatewayB2LoadGate.guard`，
  代理开关开且覆盖未确认成功时一律拦截并暂停/销毁现有
  WebView，绝不直连兜底；回归测试覆盖失败后三入口。
- 内核主进程集成（round2）：`GatewayB2CoreLifecycle` 由
  AgentService 同进程托管启动 `nativeLibraryDir/libshoes.so`
  （jniLibs exec 模式同 libnode.so），按手填节点渲染 shoes
  客户端配置（SOCKS5 入站 -> VLESS+REALITY+Vision，私有
  目录 0600），SOCKS 探针就绪才记 Ready（host/child pid
  同进程验证），切网重启、关开关停止删配置。设置页已去掉
  手填外部 SOCKS 端口，旧字段仅 JSON 兼容、不再作就绪依据。
- 内核二进制打包（round3）：shoes v0.3.8 上游
  `shoes-aarch64-unknown-linux-musl.tar.gz`（静态 musl、
  ELF64 AArch64、无 PT_INTERP/DT_NEEDED，Android arm64 直跑），
  `android/tools/provision-shoes.sh` 钉版下载 + SHA-256 校验
  （tarball `e394e1f4…`，与上游 SHA256SUMS 一致）后装入
  `jniLibs/arm64-v8a/libshoes.so`（二进制不进 Git，同
  provision-node 模式）；CI gate/package/signed 三处构建前
  provision，package job 构建后逐 APK 校验
  `lib/arm64-v8a/libshoes.so` 在包。许可证 MIT，notices 见
  `THIRD_PARTY_NOTICES/shoes-0.3.8/`。
- 切网监听（ConnectivityManager NetworkCallback）：onAvailable/
  onLost 断旧上游活动连接、保留本地监听端口、按需重连，
  绝不直连兜底。关开关清除代理覆盖、停代理、释放锁，
  并经重建回调销毁席位 WebView，不自动降级。
- 诊断页：开关/本地端口/覆盖状态/节点与内核就绪/最近域名
  走向/计数/最近错误；出口 IP 未实测明说 NOT_RUN，不编造。

## 未验项（NOT_RUN）

- 真实节点出站、真实出口 IP、节点域名走向实测：NOT_RUN
  （无真实参数）。`libshoes.so` 已随 APK 打包（provision
  脚本 + CI 校验，见上）；本地 assembleDebug 包内校验与
  CI 实质 job 以交付帖实读为准，Package job 按 354 口径
  只在 main/tag 跑、分支 skipped 不计通过。真机内核
  Ready（小米 12 实机启动 shoes）NOT_RUN，装机后验。
- 真机（小米 12）四腿主进程覆盖、切网、熄屏保活：NOT_RUN。
- 不做 TUN（本阶段口径不变）。

## 验证

- `GatewayB2Test`（round3 恢复生命周期 Ready 测试：假
  launcher 按配置端口真开 ServerSocket、默认探针真连、
  childPid 注入、restart/stop/删配置全断言；此前删测根因
  是假 Process 无 pid 字段断言 childPid!=0）：加载门三入口
  拦截、内核配置渲染、缺二进制 fail-closed、生命周期
  Ready 启停重启，及路由表（含仿冒豆包子域不直连）、
  加载门 fail-closed、节点校验/脱敏/JSON 往返、诊断出口
  不编造、node 无内核 502、缺凭证 407、SOCKS5 域名透传、
  切网断上游保端口、豆包直连校验地址。
- CI 实质 job 以提交头实读为准（skipped/cancelled 不计通过），
  见交付帖。
## AnyTLS 节点支持（2026-12-24，Funk 批准「你改」）

背景：368 装机后 Funk 现有机场节点是 AnyTLS（日本 02）与
未开 TLS 的 VLESS，均无 REALITY 参数，原网关只能配
VLESS+REALITY 填不了。Funk 批准改网关支持 AnyTLS，不找
免费 REALITY 节点、不买香港服务器（香港出口 ChatGPT/Claude
不支持）。

内核证据（先核实后动手）：钉版 cfal/shoes v0.3.8
（tag commit `7680938b96a245a21d9e481ad009205b956e4436`）
原生支持 AnyTLS 出站——上游 `examples/anytls.yaml` 客户端段
为 SOCKS5 入站 -> `client_chain` tls(sni_hostname) 套
anytls(password/udp_enabled)；源码
`src/config/types/client.rs` 的 `ClientProxyConfig::Anytls`
（password 必填、udp_enabled 默认 true、padding_scheme 可选）
与 `TlsClientRecord`（verify 默认 true、sni_hostname 可选）。
无需换内核、不链接 GPL sing-box。

改动（安卓端，iOS 尚无 B2 网关、只有探针，双端差异如实记）：

- `GatewayNodeConfig` 加 `type`（VLESS_REALITY / ANYTLS）、
  `password`、`tlsVerify`（默认 true；机场自签证书须用户显式
  关，设置页「跳过 TLS 证书校验」开关默认关）。旧存量 JSON
  无 type 按 VLESS+REALITY 兼容读回，未知 type 读为 null
  fail-closed。校验按类型分流：AnyTLS 只需
  server/port/password/SNI，密码空/含控制字符拒绝；密钥字段
  不进 toString/日志，保存即 Keystore 加密、页面不回显。
- `GatewayB2CoreConfig.render` 按类型渲染 shoes 配置：
  AnyTLS 为 tls(verify/sni_hostname) 套
  anytls(password/udp_enabled: true)，与上游客户端示例同形；
  YAML 引号/反斜杠/控制字符转义。fail-closed 加载门、豆包
  直连、其余走节点、内核生命周期/恢复 Ready 行为不变，
  不动网页腿脚本/确认逻辑。
- 设置页节点类型二选一（无存量时默认 AnyTLS），字段按类型
  显示；诊断行显示节点类型。
- `GatewayB2Test` 新增：AnyTLS 校验/脱敏/JSON 往返、旧 JSON
  兼容与未知类型负例、AnyTLS 配置渲染（含 verify 默认 true
  与密码转义）、AnyTLS 无内核 502、AnyTLS 内核生命周期
  Ready 启停。测试只用假参数，真实节点密码不进代码/提交。

未验项（NOT_RUN）：真机（小米 12）AnyTLS 内核 Ready、真实
机场节点出站、出口 IP、熄屏/切网端到端、iOS 端 AnyTLS
（iOS 无 B2 网关）。合 main 与出包等 Funk 点头。

本地内核实证（2026-12-24，VM x86_64 同钉版 v0.3.8 官方
musl 包，SHA256SUMS 校验一致）：渲染同形 AnyTLS 客户端配置
`shoes check` 通过；自建 AnyTLS 服务端（自签证书、假密码）+
客户端（verify: false）+ 本地 HTTP 目标，curl 经 SOCKS5
入站真出站回环取回目标内容，证明配置字段与出站链路可用。
真机/真实机场节点仍 NOT_RUN。

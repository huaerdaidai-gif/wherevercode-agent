# 沙盒 opencode 修通第一步：定位与代理探针（20261223）

任务：`c64248b31fed4791a5ee1fad7f4ee2eb`
对象：K70 WhereverCode App 沙盒 opencode v2.5.1（P3 托管）。
严格区分 Termux 容器版 v2.6.6（席位 opencode-devecocode），不碰容器版。

**真机状态：NOT_RUN。** 本单只落代码侧定位改造 + B 路代理探针 +
端口分配；没有在 K70 上验证任何一项。不合 main、不出包、不装机，
等 Funk 批准。

## 本单改了什么（代码侧）

1. **诊断日志落盘** `<state>/p3/diag.log`（上限 256KB，超限按 UTF-8
   字节截头留标记、行边界切分不劈多字节字符）：
   - `status_transition`：p3-status 状态变迁（from→to）+ App PID；
   - `prepare_start/prepare_ok/prepare_error`：App PID 前后；
   - `shell_start/shell_exit/shell_timeout/shell_busy`：命令首 token
     与长度（不记完整命令，防密钥入日志）、App PID 前后、退出码/信号
     （128+signal 解码，如 137=SIGKILL、139=SIGSEGV）、超时杀掉的
     后代 PID、输出截断丢弃字符数、当时的 p3-status；
   - `proc_start/proc_exit/proc_timeout`（runCapture：--version 等探针）；
   - `acp_start/acp_exit/acp_destroy/acp_close_killed`：子进程 PID、
     分配端口、代理探针判定、退出码/信号、杀掉的后代 PID；
   - `proxy_probe` / `port_alloc_failed`。
2. **超时杀进程组**：P3Shell 60 秒超时、runCapture 超时、ACP
   destroy/close 超时都先快照 /proc 后代树、 deepest-first SIGKILL
   后代再杀根进程。正常退出时 daemon 化的 service 不会被杀
   （只在超时/销毁路径杀树）。
3. **输出上限（流式分块限长读）**：Shell 与 runCapture 输出各封顶
   256000 字符，读取按 8K 字符分块、读入时即封顶，单行无换行的
   巨量输出也不会整行驻留内存；超出计数并在尾部写
   `[output truncated: N chars dropped...]`；ACP stderr 同样分块
   读取、保留最后 64000 字符并写截断标记。防 OOM 闪退无痕。
4. **并发不静默**：Shell 已有命令在跑时第二次运行返回显式
   `[busy] 上一条命令仍在运行，本次未执行`（含 doctor 期间点运行）；
   `P3Shell.busyMessage(phase)` 给 UI 同口径文案。
5. **B 路代理探针（默认关，App 可达开关）**：开启路径是状态目录
   配置文件 `<state>/p3/proxy-probe.json`（Shell 内 HOME 即 state，
   可直接写 `$HOME/p3/proxy-probe.json`），内容如
   `{"enabled":true,"proxy_url":"http://127.0.0.1:<port>"}`；
   sandboxEnv 在每次 Shell/ACP 启动前读取它（显式 env
   `P3_PROXY_PROBE=1` + `P3_PROXY_URL` 仍可注入且优先于文件）。
   注意：在 Shell 命令里临时 `export P3_PROXY_PROBE=1` 无效——
   sandboxEnv 在命令启动前已做完判定。探针开启且 URL 合法
   （仅 loopback、仅 http、无凭据）时才注入
   `HTTPS_PROXY/HTTP_PROXY/https_proxy/http_proxy` +
   `NO_PROXY=127.0.0.1,localhost`；默认关时剥掉继承的代理变量，
   保证默认直连。URL 须纯 origin（loopback http、无凭据、无
   path/query/fragment）；非法 URL 不启用并在 diag.log 记 reason，
   日志只记 scheme://host:port，不记完整 URL。
   **未证实**：沙盒 opencode 与 pair 通道是否认代理 env，
   必须真机验证，不许宣称已通。App 本地代理服务本身不在本单范围。
6. **端口 App 分配**：`<state>/p3/opencode-port.json` 持久化
   `{port, instance_id}`；分配范围 49375–49474，**永不使用容器版
   49374**；持久端口空闲则复用，被占时生产路径
   （P3Shell/P3Native 两个 sandboxEnv）都接真实身份探针
   `probeOpencodeIdentity`（loopback 有界 HTTP GET
   `/global/health`、8192 字节限长读（超限整拒、不按截断前缀判定），
   严格验 HTTP 200 + 必需的 application/json media type + 完整无歧义
   framing（严格 chunked 与精确 Content-Length 二选一，重复/冲突头、
   trailer 畸形、尾随字节全拒）+ 单个 JSON 对象（重复同名 JSON key 任意深度、转义解码后比较，解析前整拒，防后值覆盖冒充）：instance_id/instanceId
   必需且在场字段须全部与自家精确一致，healthy=true 单独不算身份
   （其他本机服务可伪造），healthy 在场须布尔 true，子串命中不算）
   证明是自家实例才复用、不漂移，否则顺延重试并持久化；
   真机 serve 是否回 instance_id 未证实，若不回则永不复用被占端口
   （安全方向、可能顺延），仍属真机探针项。端口持久化失败（mkdir/write/rename/copy）
   与分配失败一律抛 P3Error 阻启动，不静默无端口继续；
   范围耗尽抛完整错误，不静默回落 49374。env 暴露
   `P3_OPENCODE_PORT` / `P3_OPENCODE_INSTANCE_ID` / `OPENCODE_PORT`，
   p3-status ready 带 `opencode_port`。注意 free-check 有 TOCTOU
   竞态，真机 bind 失败仍要看 diag.log。opencode 是否读
   `OPENCODE_PORT` env 未证实；手动 serve 请显式
   `opencode serve --port $P3_OPENCODE_PORT --hostname 127.0.0.1`，
   不要用 `--hostname 0.0.0.0`（局域网暴露无需求）。

## 真机步骤清单（需 Funk 在 K70 配合，一次只改一变量）

每步都记录：随机串、opencode 版本、App PID（前后）、分配端口、
diag.log 新增行、p3-status.json。先亮屏，后熄屏。

0. **基线**：装本分支包（等 Funk 批准出包后）；确认容器版仍占
   49374（`ss -tlnp | grep 49374` 或等价）；记录 App PID 与
   `dumpsys activity exit-info wherevercode.agent` 基线；
   开 `logcat -b all` 落盘。
1. **分层探针**（沙盒 Shell 内，逐条）：
   `opencode --version` → `opencode models`（exit 码）→
   `echo $P3_OPENCODE_PORT`（应为 49375–49474，非 49374）→
   `cat $HOME/p3/diag.log` 核对 shell_start/shell_exit 与 PID。
2. **doctor 并发**：打开终端等 doctor 自动跑，期间立刻点「运行」
   任意命令，应看到显式 busy 文案而不是无反应；doctor 结束后
   再运行应正常。核对 diag.log 的 shell_busy。
3. **run 死因**：Shell 跑 `opencode run <随机串>`（免费模型）；
   若 Shell/App 闪退，立刻记录新 App PID、
   `dumpsys activity exit-info wherevercode.agent`、
   diag.log 最后 50 行、logcat 尾部；区分 App 静默重启
   （PID 变）与子进程被杀（exit 信号）。
4. **service 并存**：容器版占 49374 时沙盒
   `opencode serve --port $P3_OPENCODE_PORT --hostname 127.0.0.1`
   应能起；关 Shell 后 service 是否存活、p3-status 变迁、
   diag.log 记录；再起第二个 serve 应换端口或明确报错，不抢 49374。
5. **pair（B 路代理探针）**：先不开探针跑 pair 记录
   `getaddrinfo EAI_AGAIN opentunnel.xyz` 基线；再由 App 本地代理
   （下一单实现/提供）给出 loopback 地址，在沙盒 Shell 里写
   配置文件开启探针（命令里临时设变量无效，见上）：
   `printf '%s' '{"enabled":true,"proxy_url":"http://127.0.0.1:<代理端口>"}' > $HOME/p3/proxy-probe.json`
   然后新开一次 Shell/ACP 重跑 pair 与 `opencode run <随机串>`；
   只改这一个变量，对照 diag.log 的 proxy_probe 行
   （应为 enabled=true、source=file）。关探针：删该文件或写
   `{"enabled":false}` 后重跑。认不认代理以真实回复为准，
   models exit 0 / ready 不算联网通。
6. **三连不闪退**：hostname（仅 127.0.0.1）/restart/pair 三连跑，
   每步记录 App PID 与 exit-info；任一闪退停下保留日志，不连环改。
7. **亮屏回话**：Hand/ACP 派真活（随机串），300 秒内拿到真实回复，
   截图 + diag.log + acp-probe.log。
8. **后台/熄屏**（常驻阶段，另单）：关 Shell 不杀服务、切后台
   2 分钟仍回；熄屏未插电 2/10 分钟回话（亮屏补答不算）；
   深度 Doze、切网/VPN、划任务、重启扰动逐项记录。

## 验收口径（全程）

亮屏真回复（截图+日志）；pair 成功；关 Shell 不杀服务、切后台
2 分钟仍回；熄屏未插电 2/10 分钟回话；hostname/restart/pair
三连不闪退；容器版占 49374 时沙盒照常起；Hand/ACP 派真活
300 秒内回复。以上本单全部 **NOT_RUN**。

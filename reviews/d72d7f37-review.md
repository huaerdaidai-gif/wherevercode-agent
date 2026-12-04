approve

依据（① F11/F2 修复真实性）：
- server/hand_server.py:642-643 —— hello 回包新增 client_status，agents 仅在 status=="APPROVED" 时返回；未配对（PENDING/REVOKED/KEY_MISMATCH）不再泄露 agents，且不再触发 agents() 里的 git_repos_for_folder 泄露分支。对应报告 2.4。
- server/hand_server.py:787-803 与 810 —— 新增 _is_forbidden_grant_dir 并接入 _do_authorize_project_folder：拒绝 state_dir 及其祖先/子目录、/、/etc、/proc、/sys、/dev、/root、/var、/usr、/bin、/sbin、/lib、/boot、~/.ssh；并增加 NUL 字节校验。对应报告 2.3。
- server/hand_server.py:870-888 —— 新增 _is_within_base，_resolve_path 增加 folder/rel 类型与 NUL 校验、绝对路径/反斜杠前缀拒绝、backslash 归一化的 .. 段校验，并以 realpath 做 within-base 门禁。对应报告 2.1。
- server/hand_server.py:915-951 —— _do_read 改 os.open(O_RDONLY|O_NOFOLLOW|O_NONBLOCK)+fstat+S_ISREG+大小上限，杜绝符号链接/FIFO/目录读取与阻塞。对应报告 2.1。
- server/hand_server.py:957-990 —— _do_write 改 O_WRONLY|O_CREAT|O_TRUNC|O_NOFOLLOW(0o600)+S_ISREG，写前二次 _resolve_path 复核（缩小 TOCTOU）。对应报告 2.1。
- server/hand_server.py:1024 —— _do_run 由 len(argv)<3 收紧为 len(argv)!=3。对应报告 2.2。
- android/app/src/main/assets/install/hand_server.py:1042-1069 —— authorized_folders 移除对 resolve_adapters reg["folder"] 与 agent_config cfg["folder"] 的隐式自动授权，与源码版对齐仅认显式 auth.json 与 project_grants。对应报告 2.2 的 $HOME 越权。
- android/app/src/main/assets/install/hand_server.py:1165-1172 —— 未批准客户端 hello 不再返回 agents（gated APPROVED），且 hand_version/update_supported/extensions 仅在 APPROVED 时附加。对应报告 2.4。
- android/app/src/main/assets/install/hand_server.py:1546-1557 —— _handle_pending_pairing 在验码前拦截 status=="REVOKED" 返回 ERR_PAIR_REVOKED，撤销客户端无法再借配对码自我重批准，也不消耗配对码。对应报告 2.3。
- android/app/src/main/assets/install/hand_server.py:1747-1763 与 1770 —— 同源码版新增 _is_forbidden_grant_dir 并接入 _do_authorize_project_folder。对应报告 2.3。
- android/app/src/main/assets/install/hand_server.py:2093-2119 —— 同源码版 _is_within_base/_resolve_path 加固（NUL、绝对/反斜杠前缀、.. 段、realpath within-base）。
- android/app/src/main/assets/install/hand_server.py:2137-2171 与 2179-2232 —— _do_read/_do_write 同源码版改 O_NOFOLLOW+S_ISREG 加固（含 base64 分支统一 raw_bytes）。
- android/app/src/main/assets/install/hand_server.py:4264/4288/4316/4365 —— _mcp_call_tool 的 list/read/write/run 由词法 canonical_folder 比较改为 is_folder_authorized（realpath 门禁），对应报告 2.1/2.2 的 MCP 越权。
- android/app/src/main/java/wherevercode/agent/core/security/SafePaths.kt:94-108 —— argsEscapingRoot 对非选项相对参数增加 Files.exists(NOFOLLOW_LINKS) 存在性检查 + resolveInside 越界判定，拦截工作区内指向根外的相对符号链接。对应报告 2.1 交叉核查。

依据（② 回归测试覆盖修复点）：
- server/test_hand_security_audit.py:49 —— BOTH_MODULES 同时覆盖 server/hand_server.py 与 assets/install/hand_server.py 两份实现。
- server/test_hand_security_audit.py:216 / 288 / 331 / 354 / 382 / 410 / 433 / 453 —— 8 个测试逐一覆盖：符号链接逃逸(list/read/write/NUL/FIFO)、MCP realpath 门禁、空 auth 不自动授权 $HOME、run 严格 argv、禁止授权 state_dir/祖先、REVOKED 不可自我重批准、APPROVED 幂等不耗码、未配对 hello 不泄露 agents/extensions。
- android/app/src/test/java/wherevercode/agent/core/security/SafePathsTest.kt:93-97 —— 新增相对符号链接指向根外逃逸的 argsEscapingRoot 断言。
- 实测验证：在目标提交（3cdc763）解包目录下，PYTHONPATH=. python3 -m unittest server.test_hand_security_audit 8/8 通过；server.test_hand_server 38/38 通过（Python 3.14.8 + cryptography 50.0.2）。

依据（③ 是否引入新问题）：
- 未发现新引入的功能性缺陷：逐段核查两份 _do_read/_do_write/_resolve_path/_do_run/配对与 hello 逻辑，fd 生命周期（fd=-1 防双重 close）、base64/utf-8 分支、raw_bytes 定义均正确；全量测试通过。
- 非阻塞遗留（报告中已如实登记、本提交按“不部署/不扩权”原则未改，建议发版前处理）：
  1) android/app/src/main/assets/install/CHECKSUMS.sha256 未随 hand_server.py 变更更新（其 hand_server.py 条目与 tar.gz/zip 内版本一致，与被修改的独立文件不一致；App 安装走 HandInstallBundleLoader 的内容哈希，不读此文件，故非功能性破坏）。
  2) android/app/src/main/assets/install/wherevercode-v5-hand-1.5.6.tar.gz/.zip 仍含未修复的旧 hand_server.py（报告登记“待发版统一重打”；App SSH 安装实际使用独立 hand_server.py + install 脚本，不从此归档解包）。
  3) 打包版 BUILTIN_EXTENSIONS 默认 -y/--always-approve/--dangerously-skip-permissions、以及 wherevercode_device_admin.update_hand 仅校验客户端自报 sha256 缺乏代码签名验真，为登记待决风险（本提交未擅自改外部 CLI 行为）。
  4) _do_write 的二次 _resolve_path 复核与 os.open 之间仍存窄 TOCTOU 窗口（JVM/Python 无 openat2 手段，已记录）。

实际读过的文件清单：
docs/HAND_SECURITY_AUDIT_F11_F2.md; server/hand_server.py; android/app/src/main/assets/install/hand_server.py; server/test_hand_security_audit.py; server/test_hand_server.py; android/app/src/main/java/wherevercode/agent/core/security/SafePaths.kt; android/app/src/test/java/wherevercode/agent/core/security/SafePathsTest.kt; android/app/src/main/assets/install/v5-install-hand.sh; android/app/src/main/java/wherevercode/agent/core/install/HandInstallBundle.kt; android/app/src/main/assets/install/CHECKSUMS.sha256

# RSI门服务端模块方案（Funk 2026-12-30批准）

## 定位
Python模块进 wherevercode-agent `server/`（新文件 `server/rsi_gate.py` + platform.py调用点），非插件，默认开。关须机主批准+审计落账。席位绕不过：校验在服务端派单/提交/取消路径。门逻辑源自 ~/workspace/rsi/governance/gates/p1_gates.py（dispatch_check/merge_check），服务端版适配平台字段，不改席位权限。

## 拦哪几处
1. start_task：goal必填仓库/目标分支/完整40-hex基线SHA/验收（含阻塞report_progress字样）；缺一拒绝。幂等防重复：repo|branch|base_sha|title哈希与inflight（queued/claimed/reviewing）及已done/merged记录比对，重复拒绝并回已有task_id。积分检查：看板席位（manus/workbuddy）派单时余额字段若提供则校验，不足拒绝；未提供不拦（服务端无积分源时明示NOT_CHECKED入审计）。
2. submit_result：summary须含固定头完整40-hex SHA；与分支声明头不一致拒绝（stale）。pack未附不算交付完成（现有pack门保留）。
3. review verdict（submit_result kind=review）：approver≠implementer（自审拒绝）；APPROVE须绑完整SHA且=交付头；同头CI未绿的APPROVE落账标ci_not_green警告不阻断裁定本身，合并门另拦（服务端无CI源时记录NOT_CHECKED，不假装绿）。
4. cancel_task：kind=review子单直接cancel拒绝，提示走cancel_review（治本已部署的父单回queued保留为兜底）；cancel须带reason，缺拒绝。
5. 合并：服务端不执行git合并，merge_check以校验API/审计形式提供（approver/implementer/approved_sha/head_sha/ci_green入参），主席合并前调用，拒绝即停；不宣称服务端能物理阻止GitHub合并。

## 拒绝格式
统一 `{"ok":false,"error":"rsi_gate_rejected","gate":"dispatch|submit|review|cancel|merge","reason":"<具体>","hint":"<怎么改>"}`，HTTP层沿用现有错误信封。不静默、不自动改写。

## 审计落账
每次校验（过/拒）写审计表/事件：ts, actor, gate, task_id, key_hash, verdict, reason。只追加不改删；统计拦截/误拦/漏拦/返修供真实使用验证。

## 开关与批准
默认开。关：仅机主（owner）可关，须带reason，关/开均审计；关闭期间校验跳过但审计记gate_off。席位无权开关。阈值/规则变更走分支+外部审查+合main门，不运行时自改。

## 测试计划
server/test_rsi_gate.py：dispatch缺字段/短SHA/重复inflight/已merged/积分不足；submit缺SHA/stale头；review自审/APPROVE绑错SHA；cancel review子单直cancel拒绝/缺reason；开关非机主拒绝/机主关后跳过+审计；审计每校验一行。本地pytest+同头CI绿才送审。

## 边界
不改权限、不绕过现有pack/claim/租约门；真机NOT_RUN；部署等Funk批；Rust版待服务端拉回时替换，接口保持。

## Round2补齐（GPT 4c181a73 changes_requested）
1. CI信任：merge_check不收调用方ci_green。服务端以固定repo+head_sha查GitHub check-runs（服务端持只读凭证/或主席提交的run_id由服务端回查验证workflow身份与conclusion），全部阻断job终态success才绿；无CI源/查询失败/queued/cancelled一律fail-closed拒绝合并校验，NOT_CHECKED不放行。review APPROVE同理记录服务端查得的CI状态，查不到标ci_unverified且合并门必拦。
2. owner开关：owner身份取平台可信会话actor+项目ACL owner角色，请求参数自报无效。开关状态存DB表rsi_gate_config单行，事务更新+审计同事务；默认迁移：表不存在视为开。审计写入失败：关键门（dispatch/submit/review/cancel/merge）拒绝继续（fail-closed），不出现通过无审计。
3. SHA绑定：用结构化commit字段为据，与交付固定头、pack绑定SHA三方一致；分支实际HEAD由服务端查GitHub branch ref比对，HEAD漂移/force-push后旧pack判stale拒绝，须新头重附pack。summary SHA仅冗余校验，格式`head: <40hex>`，不一致拒绝。
4. 幂等：canonical payload=repo|branch|base_sha|title|goal规范化（空白折叠）|acceptance，sha256为键；DB唯一约束原子防并发重复。重复请求返回409冲突+已有task_id（非成功），调用方据此复用，不新建。不同goal/验收不同键不误判。
5. 入口覆盖：platform.py真实调用点逐一接入——start_task处理、submit_result（work与review两路）、cancel_task、cancel_review、merge_check校验API；其余写入口（reassign/report_progress）不拦但审计。拒绝契约：HTTP 422（校验）/409（重复冲突）/403（非owner开关），error=rsi_gate_rejected+gate+reason+hint，旧调用方收到明确错误不静默。cancel_review：仅父单reviewer/chair/owner可调，须reason，子单cancelled+父单回queued清lease同事务。
6. 测试补：伪造ci_green入参被忽略、无CI源fail-closed、非owner冒充/权限撤销、审计存储故障拒绝、并发重复派单只建一单、同键不同验收不误判、HEAD漂移/force-push stale、每入口旁路、父子取消状态机、配置迁移/回滚（关门回滚不删审计）。单元+集成，同SHA CI证据。

## Round3补齐（GPT fa797e63 changes_requested）
1. CI必需项：权威来源=仓库受保护分支Rulesets/branch protection required contexts，服务端API读取并缓存版本号（ruleset updated_at），清单非空才判定；无规则/清单空/API失败/分页不全/权限不足一律fail-closed。check-runs分页取全，按context唯一匹配最新run，required项缺失/重复歧义/skipped/cancelled/无run/rerun旧run冒充均拒绝。token最小权限：fine-grained只读checks+contents，绑单一repo，缓存TTL 60s且head_sha变化即失效。
2. SHA语义：结构化commit=开发交付头（不可变）；pack绑定SHA=attach时声明的交付头；分支HEAD仅作漂移检测不作身份。审查绑定交付SHA；HEAD≠交付SHA即旧pack stale，拒绝并要求新头新pack新审查轮。force-push/分支删除改名/API不可用fail-closed。pack与commit一致性：pack changed_files与GitHub compare(base,commit)文件集比对，不一致拒绝attach完成。
3. 审计：事件UUID唯一ID+request_id+幂等键+prev_hash哈希链，表只追加（应用层无UPDATE/DELETE路径，DB权限收紧）。状态变更与审计同事务，审计失败整事务回滚无部分变更。不拦写入口（reassign/report_progress）审计失败同样拒绝写入。
4. 开关：仅owner可关，须二次确认凭据（owner会话+confirm_token），作用域按项目+门类别，有效期默认1小时到期自动恢复开，关闭期间每请求审计gate_off+关闭人/到期时间；自审拦截与审计本身为不可关紧急保护项。
5. 拒绝契约示例：`{"ok":false,"error":"rsi_gate_rejected","gate":"dispatch","reason":"missing branch","hint":"goal须含目标分支"}` HTTP422；重复409同结构gate=dispatch reason=duplicate+existing_task_id；非owner开关403。信封不嵌套包装，字段顶层，旧调用方按error字段解析兼容。
6. 测试关键断言：required空集→拒绝、分页第二页失败→拒绝、旧run success新run cancelled→拒绝、分支删除→stale拒绝、pack文件集≠compare→拒绝、审计故障→状态未变、并发同键只一单、开关到期自动开、作用域外门仍拦、旧调用方解析gate/reason成功。集成测试覆盖每入口。

## Round4补齐（GPT 112aa838 changes_requested）
1. CI字段级：合并Rulesets(GET /repos/{o}/{r}/rules/branches/{branch})与经典protection(GET /branches/{branch}/protection required_status_checks.contexts+checks[{context,app_id}])，并集去重，任一API失败fail-closed。check-run校验name=context且app.id=app_id（app_id=-1/缺失时要求唯一app来源否则拒绝）；传统status走GET /commits/{sha}/statuses按context取最新state=success。check与status同名冲突以两者都须success判。
2. pack内容：每页sha256+总哈希存审计；服务端以base+commit调compare API取真实patch逐文件规范化（去index行）哈希比对pack对应文件段；rename按previous_filename+filename双绑；binary/submodule无patch时以blob SHA比对，取不到blob拒绝complete。文件集+内容双一致才complete。
3. 审计链并发：DB单调sequence（AUTOINCREMENT）+唯一约束，追加事务内SELECT链头FOR UPDATE（SQLite BEGIN IMMEDIATE串行写），canonical JSON（sort_keys,ensure_ascii=False）sha256(prev_hash+event)。启动+每日全链验证，断链报警且关键门fail-closed。测试并发追加不分叉、篡改/删除检出、回滚无残留。
4. confirm_token：服务端签发，绑owner_id+project+gate_scope+action+nonce，5分钟有效，一次性消费（DB标记used），撤销即失效；执行事务内重查owner ACL。开关读取与门校验同事务快照，过期判断用服务端时钟，缓存不跨请求。
5. 入口矩阵：start_task(字段goal/title/agent/reviewer→dispatch门→建单事务)、submit_result work(commit/summary→submit门→pack排队)、submit_result review(verdict→review门→裁定落账)、cancel_task(reason→cancel门)、cancel_review(reason→授权+父子事务)、merge_check API(approver/head→merge门→审计)、开关API(owner+token→403/422)。每入口错误信封顶层字段，旧调用方解析测试逐入口断言。未列写入口默认拒绝新功能接入直至纳入矩阵。

## 实现 round4（2026-12-30 返修）
- 门进 Store 层真实入口：create_task（dispatch 无条件审计+canonical 幂等键 DB 唯一约束，重复 409+existing_task_id；dev 派单强信号触发 repo/branch/完整基线SHA/验收/report_progress 必填）、submit_work、submit_verdict（自审不可关、dev APPROVE 三方 SHA 绑定、CI 状态落审计）、coordinator_cancel_task、cancel_review（mcp_top3 同事务审计）、attach_delivery（pack digest/文件集审计；GitHub 配置时 compare 文件集+patch 内容+HEAD 漂移校验，RSI_GATE_REQUIRE_GITHUB=1 时无源 fail-closed）。
- 新工具 rsi_merge_check（服务端回查 Rulesets+protection required contexts/app_id、statuses、check-runs 分页最新 rerun，空集/API 失败 fail-closed，调用方 ci_verified 不信任）、rsi_gate_confirm_token（机主签发一次性绑作用域 5 分钟）、rsi_gate_switch（机主+token、按项目+门、限时自动恢复、自审/审计不可关）。owner 身份只取会话 scopes。
- 审计：request_id+idempotency_key+prev_hash 哈希链，状态变更与审计同事务，拒绝审计独立事务落账，启动 verify_chain 断链关键门 fail-closed。ensure_schema 不在事务内 executescript（防隐式提交分叉）。
- 拒绝信封顶层 gate/reason/hint/existing_task_id，HTTP 422/409/403。
- 测试 server/test_rsi_gate.py 34 例（CI 分页/rerun/status/app_id/空集、幂等并发、审计篡改/删除/回滚/并发、token 重放/过期/作用域、pack compare、Store 集成），已加入 Hand Server Tests 阻断步。
- 残余：GitHub 未配置时 pack compare/HEAD 记 not_checked_no_source（merge 门仍 fail-closed）；部署时设 RSI_GATE_GITHUB_TOKEN（只读 checks+contents）+ RSI_GATE_REQUIRE_GITHUB=1 全闭环。真机 NOT_RUN，部署等 Funk 批。

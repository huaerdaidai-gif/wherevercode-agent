# Android Rust wiring 真机验收清单（2026-12-31）

任务 `de22a5152f924e038ff4c47a1efeddef`。基线 main
`031881e9e84923b70292fd10fd271baecc5ed36f`，分支
`feat/rust-android-acceptance-20261231`。本清单只做验收准备与自检，
不改 muse2 的 `feat/rust-android-wiring-20261231`、不重复实现其接线。
真机状态：**NOT_RUN**（本文写就时未在小米 12 上执行任何一步）。

## 验收对象与前置条件

- 被测包必须来自包含以下两部分的代码，缺一即不算通过、记 NOT_RUN/FAIL，
  不得用旧包或 CI 绿代替：
  1. 基线已有：`android/app/src/main/java/wherevercode/agent/rustcore/CoreHandleSmoke.kt`
     的 `coreHandleSmoke()` / `runCoreHandleSmoke()`，以及
     `android/app/build.gradle.kts` 中 buildWcBindings 生成 UniFFI Kotlin
     绑定并把 `libwc_bindings.so`（arm64-v8a）打入 jniLibs 的接线。
  2. muse2 单 `f315504f907746989f90d99cbc45ec8f` 合入后新增（如被测包
     声称包含 channel 接线）：`CoreHandle.offerMention` 与
     `mentionCodecRoundtrip`（WCM1 往返）。基线
     `031881e9e84923b70292fd10fd271baecc5ed36f` 上这两个符号不存在
     （2026-12-31 代码搜索 total_count=0），所以只测基线包时第 4 节
     必须记 NOT_RUN，不得记 PASS。
- 设备：小米 12（arm64-v8a），记录型号、Android 版本、包名、versionName/
  versionCode、被测 commit 完整 SHA、安装包 sha256。
- 安装前先跑仓库自检（见下），自检不过不装机、不进入真机判定。

## 0. 仓库自检（装机前，主机执行）

```bash
python3 android/tools/rust-android-acceptance-selfcheck.py --repo-root .
# 有被测 APK 时追加：
python3 android/tools/rust-android-acceptance-selfcheck.py --repo-root . --apk <path-to-apk>
```

通过判据：退出码 0 且每行 `PASS`；出现 `FAIL` 即停，先修再测；
`NOT_RUN` 行（无 APK/无设备）必须原样记录，不计通过。

## 1. 安装与启动（小米 12）

1. `adb install -r <apk>` 退出码 0；`adb shell pm path wherevercode.agent`
   有输出（包名以被测包实际 applicationId 为准，记录实际值）。
2. 冷启动 App，进程存活 ≥60 秒，无崩溃弹窗；`adb logcat` 中无
   `UnsatisfiedLinkError`、`libwc_bindings.so` 加载失败、
   `RUST_CORE_LOAD_FAILED`。
3. 通过判据：1、2 全满足。任一失败记 FAIL 并附 logcat 尾部 200 行。

## 2. Rust core smoke（真机 instrumented）

```bash
./gradlew :app:connectedDebugAndroidTest \
  -Pandroid.testInstrumentationRunnerArguments.class=wherevercode.agent.rustcore.RustCoreDeviceSmokeTest
```

（在 `android/` 目录执行；无 gradle wrapper 时用 CI 同款 gradle 命令，
记录完整命令与退出码。）

通过判据（`RustCoreDeviceSmokeTest` 断言，全部满足）：
- `coreHandleSmoke()` 返回 `RustCoreSmokeResult.Ok`，health 含
  `wc-bindings`；
- 连续调用 3 次均 Ok（句柄构造/关闭可重复，无泄漏式失败）；
- 返回 `Failed` 时 code 必须是
  `RUST_CORE_LOAD_FAILED` / `RUST_CORE_BINDING_ERROR` /
  `RUST_CORE_SMOKE_FAILED` 之一且 message 非空——出现 Failed 即本节
  FAIL（fail-closed 只是错误面正确，不算功能通过）。

## 3. 失败面（fail-closed）核对

- JVM 单测 `CoreHandleSmokeTest` 全绿（CI 或本地
  `./gradlew :app:testDebugUnitTest --tests '*CoreHandleSmokeTest*'`
  退出码 0）：覆盖 success、UnsatisfiedLinkError 与
  NoClassDefFoundError → `RUST_CORE_LOAD_FAILED`、其它异常 →
  `RUST_CORE_SMOKE_FAILED`。
- 通过判据：单测全绿且无 skipped 冒充通过（skipped 不计绿）。

## 4. Channel 接线（仅 muse2 合入后的被测包）

前置：被测 commit 含 `offerMention` / `mentionCodecRoundtrip`
（自检脚本 `--require-channel` 退出码 0）。不满足则本节 NOT_RUN。

逐项判据（在真机或同头 CI 的绑定层单测中验证，记录执行位置）：
- 同一 mention id 首次 offer → Fresh；再次 offer 同 id → Duplicate；
- 非法 id（空/超长/非法字符，以 muse2 实现的校验为准）被拒绝且不入账；
- handle close 后 offer 被拒绝（BindingException 或等价错误面），
  不静默成功；
- `mentionCodecRoundtrip` 对合法帧往返等值（WCM1 前缀不变），
  损坏帧被拒绝。
任一项无执行证据记 NOT_RUN，不以代码阅读代替。

## 5. 稳定性与回归（小米 12）

1. 熄屏 10 分钟后亮屏，App 进程仍在或可正常冷启，重复第 2 节仍 Ok。
2. 飞行模式开关各一次后重复第 2 节仍 Ok（Rust core 本地调用不依赖网络）。
3. 通过判据：两项均满足；失败附时间、logcat 与进程状态。

## 证据包（每轮验收必附）

- 被测 commit 完整 40 位 SHA、分支、APK sha256、设备型号/Android 版本；
- 自检脚本完整输出与退出码；instrumented 测试完整命令、退出码与报告路径；
- 每节结论只能是 PASS / FAIL / NOT_RUN，并注明执行位置（真机/CI/本地）；
- CI 绿只证明编译与单测，不证明真机加载成功；真机未跑必须写 NOT_RUN。

## 不通过处理

任一 FAIL：停在该节，记录失败步、错误码、logcat/报告原文，
report_progress 上报，不改判、不跳步、不以其它节 PASS 抵消。

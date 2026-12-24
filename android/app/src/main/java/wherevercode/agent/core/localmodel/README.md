# 本地模型席 B — 常驻判断服务

安卓常驻判断：前台服务熄屏保活、llama.cpp 加载启用模型权重闲置、
统一判断接口、App 开关启停释放。真机未验，一律 **NOT_RUN**。

## 文件

- `LocalJudge.kt` — 纯逻辑：`JudgeAction`（等待/催领/改派/升级）、
  `JudgeDecision.toJson()`、`JudgeDecisionParser`（输出不合格返回 null）、
  `JudgePrompt`、`GuardedJudge`（超时/无模型/不合格/防刷屏一律等待不发）。
- `LocalModelStore.kt` — models 目录启用模型解析 + GGUF 头校验。
- `LlamaRuntime.kt` — `NativeLlamaRuntime` 加载
  `libwherevercode_llama.so`；库缺失报 `UNAVAILABLE`，不假装已加载。
- `LocalModelApi.kt` — 状态发布 `LocalModelState.statusLines()` +
  沙箱内部接口 `LocalModelJudgeApi`（判断时临时 WakeLock，判完释放）。
- `../../LocalModelService.kt` — 前台服务（通知、specialUse、加载闲置、
  销毁释放权重、开关落盘 `local_model` prefs）。
- `LocalModelBootReceiver.kt` — 开机自启（只认用户开关）。
- `../../ui/LocalModelScreen.kt` — 设置页：开关、状态、电池豁免、
  自启动引导、重读模型、判断自测。入口在设置页本机诊断区按钮
  「本地模型常驻判断（默认关）」。
- `../../../cpp/llama_jni.cpp` + `CMakeLists.txt` — JNI 桥源码与打包说明。

## 与下载器席 A 的目录约定

- 模型放 `<filesDir>/models/*.gguf`（App 私有目录，沙箱不碰）。
- 启用模型：`models/enabled.txt` 第一行写纯文件名（如 `qwen.gguf`）；
  无标记时恰好一个 `.gguf` 才启用，多个不猜（`ambiguous`，判断等待）。
- 下载完成/切换启用后调 `LocalModelService.requestReload(context)`
  或设置页「重读启用模型」；半截文件会被 GGUF 头校验挡下。

## 与沙箱/调用方的接口约定

```kotlin
// 同步阻塞，勿在主线程调用；入参只有文本，不接触模型文件
val json = LocalModelJudgeApi.judgeJson(context, taskState, rules)
// {"action":"等待|催领|改派|升级","message":"短消息",
//  "should_send":true|false,"reason":"model|timeout|invalid_output|
//  no_model_or_runtime|runtime_*|service_off|suppressed_*"}
```

- `should_send=false` 时调用方不得发消息（等待/防刷屏/降级都是它）。
- 防刷屏：同 action+message 10 分钟冷却；任意两次发送间隔至少 60 秒。
- 判断超时 20 秒；WakeLock 只罩单次判断（25 秒兜底自动释放）。

## native 库打包（集成席）

本分支不含预编译 `.so`。按 `cpp/CMakeLists.txt` 注释用 NDK + 钉版
llama.cpp 编 `libwherevercode_llama.so` 进 `jniLibs/arm64-v8a/`，
核 APK 内 ELF/ABI，真机验：开关开→权重加载闲置（内存占用）、
判断出 JSON、熄屏判断、关开关释放、开机自启。在此之前
运行时状态 `UNAVAILABLE`、判断等待，属预期降级而非故障。

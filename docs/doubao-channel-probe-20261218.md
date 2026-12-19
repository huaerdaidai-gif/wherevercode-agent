# 豆包频道搬运探针与抽取（f9143f50，2026-12-18）

基线 main `cf9037f3312cd78bfed587faa3c53fc187f2e04e`。阶段A接口冻结：
extract 返回 `{stop,candidates,users,rows,level,anchors,path,href}`，
level=`rows|replies|turn|main|sr|none`，anchors 只记计数。
CI 绿报审，不合 main，不出包；真机闭环才算通。

## 已知结构（本轮实现依据）

```
[data-testid="union_message"]
  [data-testid="receive_message"]            <- assistant 行（正面角色证据）
    [data-testid="message_content"]
      .flow-markdown-body[data-testid="message_text_content"]
```

- rows = `[data-testid="receive_message"]`
- text = `[data-testid="message_text_content"]`（行内正文，只取此后代；
  节点缺失或正文空时行文本为空，不回退 .markdown/TreeWalker 捞
  thinking/tool/其他行内文本）
- replies = receive 行内的 message_text_content（收窄，不再用未收窄的
  `[class*="markdown-body"]`，用户/历史/页脚 markdown 不成候选）
- users：B3（4bf3312d）已删 send_message 猜测（无脱敏真机 DOM
  证据）；strictRowText（muse1 机制）只认 receive 行内
  message_text_content，users 仅 data-turn/SR 回退计数，
  confirm 回退 composer/blocks/path
- stop = 停止生成/停止 aria-label、role=button 停止、data-testid stop
- 完成判定沿用通用引擎：stop 不可见且候选文本连续稳定 >=2 轮才 SETTLED，
  流式半截不交付；text 选择器存在时零候选直接 level=none，
  不走 turn/main/sr 猜测（零候选不猜）。

`data-show-indicator` 在 message_text_content 上出现过（值为 false 的
完成态样本）；语义未证实，本轮不作 stop 判据，列入探针待核项。

## 负例清单（双端形状断言 + iOS 真 DOM 夹具，真机行为待探针）

1. user：send 行文本不得进入 candidates（replies 只在 receive 内）。
2. history：旧 receive 行只作 before 基线，新行靠 rows 增量挑选。
3. thinking/tool：receive 行内 message_text_content 之外的块不取；
   正文为空时零候选 level=none，不抓 main .markdown。
4. empty：无 receive 行 / 正文空 -> candidates=[]、level=none。
5. footer：页脚/侧栏 markdown-body 不在 receive 内，不成候选。
6. streaming：stop 可见或文本仍变化 -> WAIT，不交付半截。
7. 其他 provider 脚本不得带 receive_message/message_text_content。

## 真机探针（NOT_RUN）

设备当值未核到 Funk 显式切换（默认不当值、一账号一席位多实例一台当值），
本轮未操作真机。探针时记录：provider、device、app version、
extractDiag 的 poll/rows/candidates/level/anchors、claim 状态、回复码；
并核 send_message 是否存在、stop 控件形态、data-show-indicator
流式/完成两态取值。夹具只从脱敏真实 DOM 派生（tags/class/data-*/role/
aria、文本长度），猜测夹具标注且不作验收。

## 双端对齐

Android `WebSeat.kt` 与 iOS `WebSeat.swift` 的 SiteSeatScripts 同步：
Spec rowText/strictRowText（muse1 机制）、豆包 Spec 严格行内取文、
strictRowText 守卫（sr 不捞 thinking）；完成判定双端同口径
`!pickEmpty && !stopVisible && stable>=2`。负例断言在 Android
WebSeatSelfServiceTest 与 iOS WebSeatTests；iOS 有 WKWebView
真 DOM 夹具，Android B2 补 Rhino 真行为夹具
WebSeatDoubaoRhinoTest（user/thinking 行、text 缺失/空、
send_message 缺失、stop 可见）。

# 手机控制手势/按键补齐（2026-12-29）

屏幕腿是 Android 无障碍服务；服务端只做白名单与参数校验，
下发仍仅协调者席位，设备端门控不变。

| 动作 | 参数 | 说明 |
|---|---|---|
| `screen_multi_swipe` | `strokes=[[x1,y1,x2,y2],...]`（2-10 条）+ 可选 `duration_ms`（钳制 50..3000，默认 300） | 主机端早有实现，服务端 `_SCREEN_ACTIONS` 缺失导致不可达，本单放行并校验：坐标须有限、0..10000，设备端再按真实屏幕尺寸复验 |
| `screen_gesture` `op=long_press` | `x,y` + 可选 `duration_ms`（保持时长，钳制 400..3000，默认 600） | 单点长按 |
| `screen_gesture` `op=double_tap` | `x,y` + 可选 `duration_ms`（两次点按间隔，钳制 50..500，默认 120） | 双击 |
| `screen_gesture` `op=drag` | `x,y,x2,y2` + 可选 `duration_ms`（移动时长，钳制 100..5000，默认 600） | 先固定保持 350ms 再 continueStroke 拖动；起终点相同拒绝 |
| `screen_gesture` `op=pinch` | `x,y`（中心）+ `scale`（0.1..10 且 ≠1，<1 缩小、>1 放大）+ 可选 `span_px`（初始指距 40..4000，默认 200）+ 可选 `duration_ms`（钳制 100..3000，默认 500） | 水平双指捏合；派生指位出屏拒绝 |
| `screen_key` | `op=enter/backspace/tab/delete/space` | 作用于目标窗口焦点字段，见下 |

共同门控（与坐标 tap/swipe 同级，fail-closed）：

- 实测前台包必须与已设目标包一致；非自家 App 须诊断页人工
  武装（raw-control arm），未武装返回
  `REJECTED_CONFIRMATION_REQUIRED`。急停（`screen_stop`）清武装。
- 不可逆元素确认待决或已批准待执行时，raw 手势/按键一律
  `REJECTED_CONFIRMATION_PENDING`，不许用坐标手势点穿确认门。
- 坐标非有限/负数/出屏、未知参数、字符串冒充数字：服务端
  `screen_bad_args` 与设备端双重拒绝，不猜测、不静默忽略。
  时长只钳制不拒绝（非整数时长仍拒绝）。
- 每次调用进审计日志（动作、op、outcome），不记字段文本。

`screen_key` 安全路径：只用无障碍动作，不合成 KeyEvent、
不注入输入法。密码字段一律 `REJECTED_PASSWORD_FIELD`
（读文本之前就拒绝）；space/backspace/delete 与多行 enter
按焦点字段实时选区经 `ACTION_SET_TEXT` 改写并回置光标
（选区缺失拒绝，不猜光标在末尾；删字按 code point，
不劈代理对；文本超 20000 字拒绝）；单行 enter 走
`ACTION_IME_ENTER`（API 30+，字段不提供该动作或低版本
如实拒绝）；tab 把输入焦点移到目标窗口下一个可聚焦节点。

## iOS 受限说明

iOS 无公开 API 可向其他 App 注入手势/按键，屏幕腿在 iOS
上无对应实现：`screen_multi_swipe` / `screen_gesture` /
`screen_key` 标 **NOT_IMPLEMENTED（Android only）**，服务端
工具描述已注明；下发到 iOS 设备席位无执行端，不伪造结果。

## 验证

- 纯逻辑单测 `ScreenGesturesTest`：op 解析、多指轨迹校验、
  时长钳制、drag 保持后移动、pinch 几何与拒绝、确认门阻断、
  密码/可编辑门、选区编辑、enter/tab 计划。
- 服务端单测 `server/test_screen_command.py`：三动作白名单、
  参数归一化与钳制、非法参数拒绝、非协调者下发拒绝。
- 真机 NOT_RUN：手势落点、drag 拖动识别、pinch 缩放、
  IME enter 与 tab 焦点移动需真机确认。

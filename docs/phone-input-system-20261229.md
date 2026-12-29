# 手机控制输入系统补齐（2026-12-29）

基线 main `1b92147e`。屏幕腿是 Android 无障碍服务；服务端只做
白名单与严格参数校验，下发仍仅协调者席位，设备端门控不变。
审计只记动作/mode/op/长度与 outcome，**不记输入文本**。
与 `feat/phone-device-state-20261229`、`feat/phone-ios-parity-20261229`
并行：新逻辑在新文件 `ScreenInputSystem.kt`，共享文件
（platform.py / ScreenLegHost / AccessibilityService / 测试）只做
加法钩子，union 时保留两边新增段，不要整文件覆盖；iOS parity
分支合入后把下表动作补进 `PhoneCapabilityParity` 清单。

## ① screen_input 严格校验 + mode

| 参数 | 规则 |
|---|---|
| `element` | 正整数（bool/字符串/浮点拒绝，服务端+设备双重） |
| `text` | 字符串，≤4000 字，无 NUL/C0 控制字符（`\n\r\t` 除外） |
| `mode` | `set`（默认）/`append`/`insert_at_cursor`（别名 `insert`）/`clear` |
| `confirm` | 布尔，默认 false；未知键一律拒绝 |

- `append` 追加到字段末尾；`insert_at_cursor` 在实时选区插入
  （替换选区），无有效选区回 `REJECTED_NO_SELECTION`，不猜光标。
- `clear` 须 `confirm=true`，缺失回
  `REJECTED_CONFIRMATION_REQUIRED` 且不执行；`clear` 不带 text。
- 空 `set/append/insert` 一律拒绝，防止用空 set 绕过 clear 的
  confirm 门。结果字段总长上限 20000，超限
  `REJECTED_TEXT_TOO_LARGE`。
- 密码字段在读文本前拒绝（`REJECTED_PASSWORD_FIELD`），不可编辑
  `REJECTED_NOT_EDITABLE`；成功回 `INPUT_SET/INPUT_APPENDED/
  INPUT_INSERTED/INPUT_CLEARED`（选区设置失败加
  `_SELECTION_UNCONFIRMED` 后缀，不假报）。

## ② paste/copy/cut/select_all

新动作 `screen_text_action`，`op=paste/copy/cut/select_all`，
作用于目标窗口焦点字段；`screen_key` 同名 op 等价。
走节点 `ACTION_PASTE/ACTION_COPY/ACTION_CUT`，节点不提供该动作
回 `REJECTED_ACTION_UNAVAILABLE`，执行返回 false 回
`REJECTED_PERFORM_FAILED`，不假报 DONE。`select_all` 用
`ACTION_SET_SELECTION(0, len)`。copy/cut 无非空选区回
`REJECTED_NO_SELECTION`；paste/cut 须可编辑字段，copy/select_all
可作用于可选中只读文本；密码字段四者全拒（copy 防泄漏、paste
防注入凭证）。门控与 screen_key 相同：实测前台须与目标包一致、
非自家 App 需人工 arm、不可逆确认待决时拒绝。

## ③ screen_key 光标/行首行尾/全选/dpad

新增 op：`cursor_left/cursor_right`（有选区先折叠到边缘，按
code point 移动不劈代理对，到头回
`REJECTED_CURSOR_AT_START/END`）、`line_home/line_end`（当前行
行首/行尾）、`select_all`、`paste/copy/cut`（见②）、
`dpad_up/dpad_down/dpad_left/dpad_right/dpad_center`。
dpad 走系统全局动作 `GLOBAL_ACTION_DPAD_*`（API 33+），低于
33 回 `REJECTED_UNSUPPORTED_API`，不拿焦点搜索冒充 dpad。
光标类只动选区、不重写文本。

## ④ IME status/show/hide

新动作 `screen_ime`，`op=status`（默认）`/show/hide`，走无障碍
`SoftKeyboardController`（API 24+，低于回
`REJECTED_UNSUPPORTED_API`）。

- `status` 只读不需 arm：回 `show_mode=auto/hidden`、
  `ime_window_visible`（是否存在输入法窗口）、
  `default_ime_package`。
- `show` 恢复 `SHOW_MODE_AUTO`；IME 是否真正弹出仍取决于焦点
  是否在可编辑字段，semantics 明示，不假报已弹出。
- `hide` 置 `SHOW_MODE_HIDDEN`，**持久生效直到下一次 show**，
  semantics 明示；不用 back 键冒充隐藏（无 IME 时 back 会导航）。
- show/hide 为设备全局 UI：自家 App 实测前台直行，其余需人工
  arm，未 arm 回 `REJECTED_CONFIRMATION_REQUIRED`。

## ⑤ screen_global 新增与 arm 分级一致

新增 name：`accessibility_shortcut`（13）、
`accessibility_button_chooser`（12，别名 `button_chooser`）、
`accessibility_all_apps`（14，别名 `all_apps`）、
`dpad_up/down/left/right/center`（16–20，API 33+）。
无障碍按钮家族 API 31+，低于回 `REJECTED_UNSUPPORTED_API`；
系统返回 false 回 `REJECTED_UNSUPPORTED_SYSTEM`。

顺带修正既有错误：`accessibility_button` 常量原写 10/API 28，
实为 **11/API 31**（10 是 `GLOBAL_ACTION_KEYCODE_HEADSETHOOK`，
旧代码会误触耳机钩）。

arm 分级统一：`back/home/recents/notifications/quick_settings/
dismiss_shade` 此前无门控直接执行，现与
`power_menu/split_screen/take_screenshot/accessibility_* /
all_apps/dpad_*` 同一层级——自家 App 实测前台直行，其余
（别家 App/桌面/前台未知）须人工 arm，未 arm 回
`REJECTED_CONFIRMATION_REQUIRED` 且不执行。`wake/wake_screen/
wake_front` 是恢复方向，保持不 arm；`lock/rotate/launch/tap/
swipe/dialog` 保持原有目标匹配门（不弱于此层级）。

## ⑥ 硬件键注入不可做（如实标注）

无障碍服务**不能**合成任意硬件键事件：注入 KeyEvent 需要签名级
`INJECT_EVENTS` 权限，普通应用拿不到，也没有公开 API 可伪造
音量键/电源键/相机键/耳机键。能做的只有系统提供的全局动作
（back/home/dpad 等，见⑤）与媒体会话键（`screen_media`，DONE
只表示已派发）。`volume_up` 等 name/op 在服务端白名单即拒绝，
不下发、不伪造成功。需要真硬件键只能机主物理按键或 adb
（`input keyevent`，不在 App 能力内）。

## iOS 受限说明

iOS 无屏幕腿、无公开 API 做跨 App 文本输入/粘贴/光标/IME
显隐/全局动作/dpad；以上全部动作在 iOS 为 NOT_IMPLEMENTED，
如实报错，不假装双端同逻辑、不造结果。

## 验证

- 纯逻辑单测 `ScreenInputSystemTest`：四种 mode 规划、clear
  confirm 与空 set 防绕过、严格文本/选区、text_action 门控与
  节点常量、光标/行首行尾/全选规划（含代理对、多行）、IME
  门控。
- `ScreenGlobalAppTest` 更新：新 name/别名、常量与 minSdk
  （含 accessibility_button 11/31 修正）、back/home/dpad arm
  层级与 API 33 拒绝。
- 服务端单测 `server/test_screen_command.py`：新动作白名单与
  归一化、非法参数拒绝且不入队、global 新 name 白名单、
  非协调者拒绝。
- 真机 NOT_RUN：各 OEM 输入法 show/hide 实际弹出、paste/copy/
  cut 节点动作提供情况、dpad 全局动作响应、accessibility
  shortcut/chooser/all_apps 的 OEM 行为需真机确认。未出包。

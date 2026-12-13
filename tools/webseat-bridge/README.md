# Mac 网页腿桥当值门禁接入

Mac 上的 GPT / Gemini / Grok / Claude 四条网页腿桥代码不在本仓库内。
本目录提供可部署的 `duty_gate.py`，不包含令牌，也不要求改生产授权。

## 接入顺序（部署时，须机主批准重启桥）

1. 先完成服务端统一席位迁移：桥使用的令牌身份必须已经是稳定席位，
   或已通过 `web_seat_alias_merge` 别名收敛到稳定席位。旧桥身份在迁移前
   继续按旧原子认领运行，不要先重启新门禁再迁身份。
2. 把 `duty_gate.py` 放到桥脚本同目录，桥启动时构造：

   ```python
   from duty_gate import DutyGate
   gate = DutyGate(call_tool, instance_id="mac-gpt-web", alias="Mac 网页腿")
   gate.register(healthy=page_healthy())
   ```

   四桥实例 ID 建议固定为 `mac-gpt-web`、`mac-gemini-web`、
   `mac-grok-web`、`mac-claude-web`；同一席位多台 Mac 必须各用不同 ID。
3. 轮询循环每 15 秒调用 `gate.heartbeat(healthy=...)`。
4. 收到结构化 @ 后、触碰输入框之前调用 `gate.claim(channel_id, message_id)`；
   只有返回 `state == "claimed"` 才允许输入和发送。`standby`、
   `duty_offline`、查询失败、认领失败一律不碰输入框。
5. 每条平台话题使用独立网页线程；恢复上下文只从平台任务/频道读取，
   不复用另一实例的网页会话上下文。
6. 部署后逐桥验证：未设当值全部待命；设 Mac 当值后只有 Mac 应答；
   改设手机当值后 Mac 不碰输入框；当值离线不自动切换。

本分支只提供脚本与语法验证，未重启任何生产桥。

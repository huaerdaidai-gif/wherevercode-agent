# Muse 席位大脑

目标：App 大脑推理走 Muse 席位（网络），不用 Muse Spark API 配置点。

方案：双端新增 MuseSeatBrainAdapter，实现 BrainAdapter；推理请求经平台频道/任务派给 muse 席位，等待回帖作为大脑回复；工具调用走现有 96 工具。

状态：开工，Android/iOS 双端。

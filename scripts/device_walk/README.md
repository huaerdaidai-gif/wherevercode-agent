# 双端八屏真机走查

`device_walk` 为 Android 与 iOS 使用同一份八屏导航契约和证据清单：

1. 首页 `home`
2. 频道 `channel`
3. 控制 `control`
4. 设备 `devices`
5. Agent `agent`
6. 模型 `model`
7. 监督 `supervision`
8. 设置 `settings`

## 证据要求

每个屏幕必须输出：

- 一张非空、可解码、尺寸合法的 PNG；
- UI dump 或 XCTest 可见标记断言；
- 字节数、SHA-256、SHA-1；
- 与其他屏幕不同的截图字节（禁止整组复用首页截图）。

`verify_manifest` 校验清单完整性、哈希、字节大小、截图唯一性和标记记录。

## 运行

Android（已连接设备或模拟器）：

```bash
python scripts/device_walk/android_adb_walk.py --evidence device-walk-evidence/android
```

iOS（macOS + Xcode；先由 XCTest 导出截图）：

```bash
python scripts/device_walk/ios_sim_walk.py --evidence device-walk-evidence/ios
```

单元测试：

```bash
python -m unittest scripts/test_device_walk.py -v
```

契约只保存通用路由标签与界面标记；服务名、账号数量、仓库名、地址和令牌均属于用户运行数据，不写入脚本。

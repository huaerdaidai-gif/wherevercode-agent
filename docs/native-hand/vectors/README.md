# Native Hand golden vectors — 三端独立复算 (muse4, 阶段1)

固定基线: `43611e1793d5f46316622eddf65c4f8439b96698`
向量源: `docs/native-hand/golden-vectors.json` (基线版, 51 行)
范围: 只复算, 不改生产代码。三端各自独立实现/平台加密库, 互不调用,
也不调用生产 Hand 代码, 避免同一套错误实现自证正确。

## 参数口径 (复算确认)

- `relay_proof` = hex(HMAC-SHA256(secret, nonce_bytes + "|hand|app-host|"))
  (target 为空串, 尾随分隔符保留)
- 帧 = 4 字节大端长度 (含 kind) + kind + body; 合法 kind 1..8
- `hkdf_salt` = SHA-256(两公钥按字节序排序拼接)
- `x25519`: priv_a=0x01*32, priv_b=0x02*32
- `session_key` = HKDF-SHA256(shared, salt=SHA-256(排序后两公钥),
  info="wherevercode-cross-device/v1", 32B)
- `aesgcm`: key=session_key, nonce=0*12, aad="aad", 明文 "hello",
  输出 ct||tag
- `direction_keys`: HKDF-SHA256(session_key,
  salt=SHA-256("wherevercode-cross-device/v1/<dir>"),
  info="wherevercode-cross-device/v1/<dir>", 32B), dir ∈ {h2c, c2h}
- `aad_hex`: 2 字节大端长度前缀字段
  session="12345678" | device="app-host" | direction="h2c" |
  version="2" | seq="1"
- `transcript_hex`: 同样长度前缀
  device_a="a" | device_b="b" | SHA-256(0x00*32) | SHA-256(0x01*32) |
  session="12345678" | version="2" | role="hand" | challenge=0x00*32

## 三端 runner

- Python: `docs/native-hand/vectors/run_vectors.py`
  (纯标准库; X25519 与 AES-256-GCM 按 RFC 7748 / FIPS 197 /
  SP 800-38D 在文件内独立实现)
  运行: `python3 docs/native-hand/vectors/run_vectors.py`
- Kotlin/Android:
  `android/app/src/test/java/wherevercode/agent/hand/NativeHandGoldenVectorsTest.kt`
  (测试内 BigInteger Montgomery ladder + JCE HMAC/HKDF/AES-GCM;
  随 `:app:testDebugUnitTest` 在 Android CI 运行)
- Swift/iOS:
  `ios/WhereverCodeAgentTests/NativeHandGoldenVectorsTests.swift`
  (CryptoKit; 随 SPM `swift test` 在 iOS CI 运行)

每端覆盖全部正向向量, 以及负向: bad_proof、错误 role 的 proof、
超长帧、零长帧、未知 kind、截断帧、GCM 篡改密文、GCM 错误 AAD、
方向密钥交叉解密、重放重复/倒退序号、序号前跳 >1024、
transcript 篡改对端、全零 X25519 共享秘密。

原始日志: `logs/python.log` 为本地实跑逐项输出;
`logs/kotlin.log` / `logs/swift.log` 为 CI 原始日志摘录与 run/job
标识 (Gradle 与 swift test 不把单测 stdout 回显进 CI 日志, 故
Kotlin/Swift 逐项 `VECTOR ...` 行不在 CI 原始日志中; 测试断言
任一失败都会使对应 job 失败)。

## 复算发现 (只记录, 未改生产)

- 帧长上限口径不一致: 服务端 `MAX_FRAME_BYTES = 4MiB`
  (`server/hand_server.py:197`), 而 RelayClient 为 `4MiB + 1KiB`。
  向量 `oversize_frame_len_hex=00400001` (4194305) 只超过前者。
  本复算按服务端 4MiB 判定拒绝; 两端上限需协调者统一。
- `SPEC.md:19` 写向量文件名为 `native-hand-golden-vectors.json`,
  实际文件为 `docs/native-hand/golden-vectors.json`。

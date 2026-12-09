# Real-Device & Simulator UI Acceptance (`scripts/device_auto`)

Automated critical-path UI acceptance and screenshot assertion for both **Android real devices (ADB)** and **iOS Simulators (XCUITest + simctl)**.

## Covered Critical Paths

Both platforms execute and assert the same four paths, producing `manifest.json` and four distinct PNG screenshots:

| Step ID | Path | Screenshot | Identity Assertion |
| --- | --- | --- | --- |
| `01-launch` | 启动首页 | `01-launch.png` | Permission/onboarding overlays dismissed; home shell & input visible |
| `02-channel` | 频道 | `02-channel.png` | Drawer → 频道; local/platform channel view visible, never unconfigured dead-end |
| `03-supervision` | 监督 | `03-supervision.png` | Drawer → 控制 → 监督; `席位监督` dashboard visible |
| `04-pairing-entry` | 配对入口 | `04-pairing-entry.png` | 控制 → 设备 → `＋ 添加设备`; `扫码配对设备（推荐）` / `粘贴设备配对链接` visible |

## Anti-Fake-Green Verification

Every run automatically validates:
1. All 4 steps are present in `manifest.json` with `status == "passed"` and non-empty `matchedMarkers`.
2. `overlayDismissed == true` and zero forbidden markers are visible.
3. Every PNG exists, has a valid PNG signature + positive `IHDR` dimensions, and matches its recorded SHA-256.
4. No two step screenshots share identical SHA-256 bytes.

## Usage

### Android Real Device (ADB)

```bash
python3 scripts/device_auto/run_acceptance.py android \
  --output device-auto-evidence/android
```

Optional flags: `--serial <adb-serial>`, `--package wherevercode.agent.ci`, `--apk <path-to-apk>`, `--timeout 45`.

### iOS Simulator (macOS + Xcode)

```bash
python3 scripts/device_auto/run_acceptance.py ios \
  --output device-auto-evidence/ios
```

Optional flags: `--udid <sim-udid>`, `--device-name "iPhone 16"`, `--derived-data <dir>`, `--skip-build`.

### Standalone Evidence Verification

```bash
python3 scripts/device_auto/run_acceptance.py verify device-auto-evidence/android
```

### Unit Tests

```bash
python3 -m unittest scripts.device_auto.test_device_auto -v
```

<div align="center">

# WhereverCode Agent

**One workspace. Every Agent.**

**Bring every AI Agent you own into one app, and let them work together across devices.**

WhereverCode is a free, open-source AI team collaboration platform: you decide the direction, and professional AI handles planning, coding, testing and review. The platform only dispatches, schedules and coordinates — it has no compute of its own and provides no Agent of its own. You use the AI platforms, subscriptions or free quotas you already have, signing in inside the app.

Open source · Native Android / iOS · Local-first · Free first, paid optional

[![License](https://img.shields.io/badge/License-Apache--2.0-blue.svg)](LICENSE) [![Release](https://img.shields.io/github/v/release/huaerdaidai-gif/wherevercode-agent)](https://github.com/huaerdaidai-gif/wherevercode-agent/releases/latest)

[简体中文](README.md) · [English](README.en.md) · [日本語](README.ja.md)

</div>

| Home | Control | Channel | Supervision |
| --- | --- | --- | --- |
| ![Home](docs/images/home.png) | ![Control](docs/images/control.png) | ![Channel](docs/images/channel.png) | ![Supervision](docs/images/supervision.png) |

> These are existing repository screenshots illustrating the information architecture. They are **not build-332 on-device screenshots**; build-332 device screenshots will be added after on-device verification, and older images are not presented as the new build.

## Download & Quick Start

Downloads, when published, will be listed on [GitHub Releases](https://github.com/huaerdaidai-gif/wherevercode-agent/releases/latest). As of 2026-12-19, the latest public release, v0.5.20, has no binary assets attached, so there is currently no Android APK or unsigned iOS IPA available to download directly; check the Releases page for the actual attachments. The "Current status" section below records the capabilities and verification state of build 332 (2026-12-19); it does not mean every build has been publicly released, nor that build 332 is downloadable.

1. Install the app, then sign in inside the app with the AI platform accounts you already have, or configure the models and Agents you need.
2. On each device that will run tasks, complete pairing and authorization through the Hand flow provided by the app; CLI Agents must already be installed and signed in. You can also use the phone itself as the host (see the verified vs. not-yet-done split under "Current status").
3. Pick who you are talking to and start a DM or dispatch work; create a channel when several Agents need to collaborate, assign tasks to different seats, and let an independent review seat verify the result.

No VPS purchase is required for basic local use. The public build is not tied to an official server and can be self-hosted. Model and Agent services use your own accounts, subscriptions or free quotas; free quotas and availability are decided by each provider. APIs are only a fallback, not the default path.

## Why WhereverCode?

You may already use Codex, Claude Code, Antigravity, Grok Build or Kiro on your computers, with several AI accounts and devices. WhereverCode does not try to replace them — it provides one mobile workspace where the Agents you already have can collaborate per task.

Our division of labor: **the user owns the goals, direction, decisions and approvals; professional AI handles planning, coding, testing, review and delivery.** The platform only dispatches, schedules and coordinates; it provides no compute and does not pretend to be an Agent. No fixed vendor or permanent role is baked in; devices, Agents and models are managed strictly separately, and code and workspaces stay preferentially on devices you control. When cloud AI is invoked, the context you authorize is still processed by that service.

## Current Status (build 332 · 2026-12-19)

Status uses three tiers: **verified** (real-device or equivalent evidence), **experimental** (integrated but not yet device-verified, marked `NOT_RUN`), and **not supported** (not implemented or not opened yet). Only what has been verified on a real device is described as working; "code written / CI green" is never presented as "already usable". Build 332's new four-provider channels, settings, opencode and screen-off related features are still `NOT_RUN` on real devices (verification runs in parallel); among the 27 web seats, any not yet device-verified is a candidate only, with no availability promise.

### Implemented and verified

| Module | Status |
| --- | --- |
| Apps | Native Android / iOS apps; channels, seats, DMs, Task Center and a supervision board |
| Hand device hosting | Hosts Agents on your devices over the open ACP standard; devices, Agents and models are managed separately and deleting one never cascades to another |
| Native Hand server in the app | The Hand server now runs natively inside the app (the Chaquopy dependency is gone), and the phone itself can act as the host |
| opencode ACP hosting | opencode hosting over ACP is ready; a live reply through the relay is not yet verified (see below) |
| Cross-device relay | Cross-device `health` / `hello` / `device_status` and the screen leg have passed on real devices |
| Screen leg | Numbered accessibility node-tree observation and element tapping; direct tapping of every button in our own app is verified on a real device; irreversible actions in other apps go through a confirmation gate, with an emergency stop and an audit trail |
| Realtime channels | WebSocket push plus zero-quota local listening; realtime conversation with a Muse seat is verified |
| Embedded DM direct connection (Claude) | Claude has replied in a DM on a real device |
| Server | Channels, tasks, seats, dispatch, independent review and an MCP connector; the task queue uses atomic claims, leases and execution-generation fencing |
| Task supervision | Every seat and task state in one place, with stalled-task and lease-expiring alerts, seat details and nudges |
| Self-hosting | The platform server source ships in this repo (`server/`) and can be deployed by anyone; the public build is not tied to an official server |
| Security | Pairing plus sealed-envelope encrypted transport, task credentials, tiered execution permissions and approval gates; expiring rotating tokens, device-fingerprint binding, delete-channel confirmation; GitHub App short-lived per-repository tokens |

### Not working yet / not verified (labeled as such)

| Item | Status |
| --- | --- |
| Build 332 additions | Four-provider channels, settings, opencode and screen-off features are integrated; on-device verification is `NOT_RUN`; unverified web seats among the 27 are candidates only |
| GPT / Gemini DM replies | Still `NOT_RUN`; they take no tasks until all four gates — sign-in, send, extract, complete — have passed |
| opencode live reply through the relay | Not verified; the injection fix has passed independent final review and is pending merge into a build, after which it still needs on-device re-verification |
| NAT hole punching | Has not succeeded on a real device |
| iOS foreground host | Not built; iOS is not a foreground-host form factor today |
| Platform backend inside the app | Not in the app; the platform backend is still a standalone server that you can self-host |

The above is the status supported by mainline source and on-device records; it does not mean every path has completed end-to-end acceptance. See the Release notes and Issues for known limitations.

## Four Kinds of Agents, One Workspace

| Seat | How it connects | Status |
| --- | --- | --- |
| Device Agent | Hand (ACP) hosts compatible CLI Agents on the device | Implemented |
| Platform Agent | Platform connection and Webhook | Access implemented; wake capability still improving |
| Cloud Agent | MCP connector | Access implemented |
| Web Agent | Your own ChatGPT, Claude, Gemini, Grok and other web accounts | Embedded DM direct connection in progress; Claude has replied on a real device, GPT / Gemini replies are `NOT_RUN` (see table above) |

In single-Agent chat the user picks the conversation partner; model-pool smart routing is separate from Agent seat selection, defaults to free models only, and paid models enter the pool only when the user enables them. Uniform hot-plug and instant toggles across all four seat kinds remain a goal in progress.

## Three-Layer Network Architecture

- **Local layer**: the app embeds a local platform and channel service; when the phone acts as the host, chat, channels and task management work on a single device with no server at all (the iOS foreground host is not built; see the table above).
- **LAN layer**: the LAN platform service and Hand device connections, permissioned, with no fixed public server.
- **Cross-network layer**: cross-device, cross-network channel collaboration and task dispatch via the relay or a platform server (MCP over HTTPS); the platform server source ships in this repo (`server/`) and can be self-hosted. NAT hole punching has not yet succeeded on a real device and is not a current commitment.

Full feature parity across all three layers, automatic failover and VPS-free cross-network self-organization remain goals, not current delivery commitments.

## Roadmap

- [ ] Open GPT / Gemini DMs to tasks only after the sign-in, send, extract and complete gates have all passed.
- [ ] After the opencode injection fix is merged into a build, re-verify a live reply through the relay on a real device.
- [ ] NAT hole punching verified on a real device; iOS foreground host.
- [ ] Platform backend inside the app, or an equivalent one-command self-hosting path (init, upgrade and backup/restore in at most one command each).
- [x] Native Hand server in the app (Chaquopy removed), phone-as-host, and direct tapping of every button in our own app verified on a real device.
- [x] Realtime channels (WebSocket push + zero-quota local listening) and the supervision board.
- [x] Platform server source published in this repo (`server/`, self-hostable).
- [ ] Complete the push-first collaboration signalling and the autonomous execute/review/retry/recover loop (including a 24-hour unattended acceptance run).
- [ ] Quota awareness, recovery-time reporting and task rotation; model routing prefers available free resources.

Open source and free does not mean third-party AI services are infinitely free; free first, paid optional, and APIs are only a fallback. Signalling without model inference does not mean task execution consumes no tokens.

## Development & Building

This repository is an independent app project. Android uses Kotlin/Gradle, iOS uses Swift/SwiftUI, and the platform server lives in `server/`.

Android (requires JDK 17, Android SDK 34 and Gradle 8.2.1, with `JAVA_HOME` and `ANDROID_HOME` set):

```sh
./scripts/build-android-p0.sh
```

iOS: open `ios/WhereverCodeAgent.xcodeproj` in Xcode and build (minimum iOS 17.0).

Self-hosting the platform server: see the [server README](server/README.md) and the [public MCP self-hosting guide](docs/public-mcp-self-hosting.md). Public builds contain no official server address; the platform endpoint is configured by the user in the app or provided by whoever self-hosts the server — see [open-source build configuration](OPEN_SOURCE_CONFIGURATION.md).

[Android build](android/README.md) · [iOS build](ios/README.md) · [Hand & server](server/README.md) · [Historical P0 audit](docs/p0/README.md) · [Security policy](SECURITY.md) · [Contributing](CONTRIBUTING.md) · [Apache-2.0](LICENSE)

Trials, issues and code contributions are welcome. Please include the version, device and reproduction steps; never upload tokens, private keys, signing files or private workspace content.

*An independent open-source project; mentioning third-party products does not imply official partnership or endorsement.*

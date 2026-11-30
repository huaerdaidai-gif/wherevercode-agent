<div align="center">

# WhereverCode Agent

**One workspace. Every Agent.**

**Bring the AI Agents you already have into one app, and let them work together across your devices.**

Open source · Native Android / iOS · Local-first

[![License](https://img.shields.io/badge/License-Apache--2.0-blue.svg)](LICENSE) [![Release](https://img.shields.io/github/v/release/huaerdaidai-gif/wherevercode-agent)](https://github.com/huaerdaidai-gif/wherevercode-agent/releases/latest)

[简体中文](README.md) · [English](README.en.md) · [日本語](README.ja.md)

</div>

## Download & Quick Start

[Android APK](https://github.com/huaerdaidai-gif/wherevercode-agent/releases/download/v0.5.17/WhereverCodeAgent-252.apk) · [iOS IPA](https://github.com/huaerdaidai-gif/wherevercode-agent/releases/download/v0.5.17/WhereverCodeAgent-252-unsigned.ipa) · [Release v0.5.17](https://github.com/huaerdaidai-gif/wherevercode-agent/releases/tag/v0.5.17) · [All releases](https://github.com/huaerdaidai-gif/wherevercode-agent/releases)

Current release: **v0.5.17 / Build 252** (early development build). Android ships as an APK; iOS ships as an unsigned IPA that you sign and sideload yourself with tools such as Sideloadly or AltStore, subject to Apple's restrictions.

1. Install the app, then configure the models or Agents you need under "Control".
2. On the computer or compatible terminal that will run tasks, paste the Hand install command provided by the app to start the device-side component, then complete pairing and authorization. CLI Agents must be installed and signed in beforehand.
3. Pick who you are talking to and start a conversation or dispatch work; for multi-Agent collaboration, create a channel and configure the connection for the network mode you need.

No VPS purchase is required for basic local use. Model services may require your own account or API key; free quotas and availability are decided by each provider.

## Why WhereverCode?

You may already use Codex, Claude Code, Antigravity, Grok Build or Kiro on your computers, and hold several AI accounts and devices. WhereverCode does not try to replace them; it provides one mobile workspace where your existing Agents collaborate by task.

Our goal: **the user owns the goals, decisions and approvals; Agents handle dispatch, execution, reporting and delivery.** No fixed vendor or permanent role is imposed; code and workspaces stay first on devices under your control. When a cloud AI is called, the context you authorized is still processed by that service.

## Current Capabilities (released in v0.5.17)

| Module | Status |
| --- | --- |
| Conversations & projects | Native mobile workspace; the conversation partner is chosen manually by the user (an Agent or a configured model), with no background auto-routing; project and file management |
| Devices & Agents | One-line Hand install, pairing authorization, devices and Agents managed separately (deleting one never cascades to the other); automatic discovery of CLI Agents on a device |
| Models | Models managed separately from Agents and devices; presets for common/free providers (enter an address or a key and the model list refreshes automatically); smart routing switches only among free models by default, paid models require explicit opt-in |
| Collaboration channels | Channels and DMs, members, message edit/recall, file references, scheduled sending, explicit task dispatch with structured receipts; the channel page shares the same conversation component as single-Agent chat; channels themselves execute no code |
| LAN | LAN platform services implemented on both ends; collaborate on a local network with no public internet |
| Cloud collaboration | V5 platform (MCP) integration: channels, a task queue (atomic claim + leases), seat presence, coordinator adjudication tools |
| Security | Pairing + sealed-envelope encrypted transport, task credentials, execution permission tiers and approval gates |

The above is the capability range supported by the source code and release records of the shipped version; it does not mean every path has completed on-device end-to-end acceptance in the current version. See the release notes and repository Issues for known limitations.

## In Development (not released, not part of the current version)

| Item | Status |
| --- | --- |
| Read-only supervision console (tasks / seats / claims / quotas in one place) | Implemented on both ends, under review, not merged to mainline |
| Platform supervision fields and contract hardening (mentions / DM uniqueness) | On a candidate branch awaiting review, not deployed |
| Web Agent seats integrated into the app (embedded browser + your own sign-in) | Development direction, see the roadmap |
| Convenient self-hosted V5 platform deployment (one-line self-hosting) | Planned; the current platform is a single-instance deployment |

## Four Kinds of Agents, One Workspace

| Seat | How it connects | Status |
| --- | --- | --- |
| Device Agent | Hand discovers compatible CLI Agents on the device | Implemented |
| Platform Agent | Platform connection and Webhooks | Integration implemented; wake capability keeps improving |
| Cloud Agent | MCP connector | Integration implemented |
| Web Agent | Your own web accounts for ChatGPT, Claude, Gemini, Grok, etc. | App integration in development |

In single-Agent chat the user picks the conversation partner; smart routing over the model pool is separate from Agent seat selection. Uniform hot-plug and instant on/off switches for all four seat kinds remain an ongoing goal.

## Three-Layer Network Architecture

- **Local layer**: the app embeds a local platform and channel service; conversations, channels and task management work on a single device with no server at all.
- **LAN layer**: LAN platform services and Hand device connections, permissioned, with no fixed public server required.
- **Cross-network layer**: connect to the V5 platform (MCP over HTTPS) for cross-device, cross-network channel collaboration and task dispatch; the platform can be self-hosted (convenient one-command deployment is a planned item).

Full feature parity across all three layers, automatic failover, and VPS-free cross-network self-organization are goals, not current delivery commitments.

## Roadmap

- [ ] Integrate the verified desktop web-seat results into the app, respecting provider account and automation rules.
- [ ] Ship the supervision console and the platform supervision surface (under review).
- [ ] Convenient self-hosted V5 platform deployment: initialization, upgrade, and backup/restore in at most one command each.
- [ ] Complete push-first collaboration signalling and the autonomous execute / review / retry / recover loop (including a 24-hour unattended acceptance run).
- [ ] Quota awareness, recovery-time reporting and task rotation; model routing prefers available free resources.
- [ ] Complete the three-layer service integration and VPS-free self-organization.

Open source and free does not mean third-party AI services are infinitely free; signalling that needs no model inference does not mean task execution consumes no tokens.

## Development & Contributing

This repository is an independent app project, not the legacy `wherevercode` platform. Android uses Kotlin/Gradle; iOS uses Swift/SwiftUI.

[Android build](android/README.md) · [iOS build](ios/README.md) · [Hand service](server/README.md) · [Historical P0 audit](docs/p0/README.md) · [Security policy](SECURITY.md) · [Contributing guide](CONTRIBUTING.md) · [Apache-2.0](LICENSE)

Trial use, issue reports and code contributions are welcome. Please include the version, device and reproduction steps; do not upload tokens, private keys, signing files or private workspace content.

*An independent open-source project; mentioning third-party products does not imply official partnership or endorsement.*

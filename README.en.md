<div align="center">

# WhereverCode Agent

**One workspace. Every Agent.**

**Bring every AI Agent you own into one app, and let them work together across devices.**

Open source · Native Android / iOS · Local-first

[![License](https://img.shields.io/badge/License-Apache--2.0-blue.svg)](LICENSE) [![Release](https://img.shields.io/github/v/release/huaerdaidai-gif/wherevercode-agent)](https://github.com/huaerdaidai-gif/wherevercode-agent/releases/latest)

[简体中文](README.md) · [English](README.en.md) · [日本語](README.ja.md)

</div>

## Download & Quick Start

[Latest release (v0.5.23 · Build 276)](https://github.com/huaerdaidai-gif/wherevercode-agent/releases/latest)

Latest release: **v0.5.23 (Build 276)**. Older releases have been removed; only the latest release is kept. Android ships as an APK; iOS ships as an unsigned IPA that you sign and sideload yourself with tools such as Sideloadly or AltStore, subject to Apple's restrictions.

1. Install the app, then configure the models or Agents you need under "Control".
2. On each computer or compatible terminal that will run tasks, paste the Hand install command provided by the app, start the device-side component, and complete pairing and authorization. CLI Agents must already be installed and signed in.
3. Pick who you are talking to and start a conversation or dispatch work; create a channel when several Agents need to collaborate, and configure the connection for your network mode.

No VPS purchase is required for basic local use. Model services may require your own account or API key; free quotas and availability are decided by each provider.

## Why WhereverCode?

You may already use Codex, Claude Code, Antigravity, Grok Build or Kiro on your computers, with several AI accounts and devices. WhereverCode does not try to replace them — it provides one mobile workspace where the Agents you already have can collaborate per task.

Our goal: **the user owns the goals, decisions and approvals; Agents handle dispatch, execution, reporting and delivery.** No fixed vendor or permanent role is baked in; code and workspaces stay preferentially on devices you control. When cloud AI is invoked, the context you authorize is still processed by that service.

## Current Capabilities (v0.5.23 · Build 276)

| Module | Status |
| --- | --- |
| v0.5.23 / Build 276 | Channel, seat and DM create/edit/delete on both platforms, inbound and outbound Webhooks, aligned Task Center, unified shared components; full machine-owner access; expiring rotating tokens, device-fingerprint binding, delete-channel confirmation; GitHub App short-lived per-repository tokens | Latest release; this does not mean end-to-end acceptance of every scenario |
| Chat & projects | Native mobile workspace; the conversation partner is chosen manually by the user (an Agent or a configured model) with no background auto-routing; project and file management |
| Devices & Agents | One-line Hand install, pairing authorization, devices and Agents managed separately (deleting one never cascades to the other); CLI Agents on a device are auto-discovered |
| Models | Models managed separately from Agents and devices; presets for common/free providers (enter an endpoint or a key and the model list refreshes automatically); smart routing defaults to free models only — paid models enter the pool only when the user enables them |
| Collaboration channels | Channels and DMs, members, message edit/recall, file references, scheduled sends, explicit task dispatch with structured receipts; the channel page reuses the same conversation component as single-Agent chat; channels never execute code |
| Task supervision | Platform supervision snapshot plus a dual-end supervision board: every seat and task state in one place, stalled (>900s) and lease-expiring (<600s) alerts, seat details and nudges; device-side Hand turn reports (step-level progress recomputed server-side from verifiable steps — self-reported percentages are never trusted) |
| LAN | Dual-end LAN platform service; collaborate on a local network with no public internet |
| Cloud collaboration | platform (MCP) access: channels, a task queue (atomic claim + lease + execution-generation fencing), seat presence, coordinator decision tools |
| Self-hosting | The platform server source ships in this repo (`server/`, including the generic wake engine, migrations and config templates) — deploy it yourself, no single cloud vendor required |
| Security | Pairing plus sealed-envelope encrypted transport, task credentials, tiered execution permissions and approval gates; expiring rotating tokens, device-fingerprint binding, delete-channel confirmation; GitHub App short-lived per-repository tokens |

The above is the capability range supported by the mainline source and release records; it does not mean every path has completed on-device end-to-end acceptance. See the Release notes and Issues for known limitations.

## In Development (not released, not part of the current version)

| Item | Status |
| --- | --- |
| Web Agent seats integrated into the app (embedded browser + your own sign-in) | Core implemented; structured doorbell decision under rework |
| Broadcast (@everyone) production wiring | Platform assembly fix under review, not deployed; a real broadcast acceptance is required after deployment |
| Wake-engine poison-event cure | Plan settled (Manus plan + audit mapping); implementation in progress |
| Owner decides cloud tasks inside the app (supervision board pending-decision entry) | In development; pending tasks are currently decided by a coordinator on the owner's behalf |
| One-command platform deployment (init/upgrade/backup-restore in at most one command each) | Source package published; convenience scripts being polished |

## Four Kinds of Agents, One Workspace

| Seat | How it connects | Status |
| --- | --- | --- |
| Device Agent | Hand discovers compatible CLI Agents on the device | Implemented |
| Platform Agent | Platform connection and Webhook | Access implemented; wake capability still improving |
| Cloud Agent | MCP connector | Access implemented |
| Web Agent | Your own ChatGPT, Claude, Gemini, Grok and other web accounts | App integration in development |

In single-Agent chat the user picks the conversation partner; model-pool smart routing is separate from Agent seat selection. Uniform hot-plug and instant toggles across all four seat kinds remain a goal in progress.

## Three-Layer Network Architecture

- **Local layer**: the app embeds a local platform and channel service; chat, channels and task management work on a single device with no server at all.
- **LAN layer**: the LAN platform service and Hand device connections, permissioned, with no fixed public server.
- **Cross-network layer**: connect to the platform (MCP over HTTPS) for cross-device, cross-network channel collaboration and task dispatch; the platform server source ships in this repo (`server/`) and can be self-hosted.

Full feature parity across all three layers, automatic failover and VPS-free cross-network self-organization remain goals, not current delivery commitments.

## Roadmap

- [ ] Integrate the desktop web-seat validation results into the app, respecting provider account and automation rules.
- [x] Ship the supervision console and platform supervision surface (platform snapshot + dual-end board + Hand turn reports).
- [x] Publish the platform server source in this repo (`server/`, self-hostable).
- [ ] One-command self-hosted deployment: init, upgrade and backup/restore in at most one command each.
- [ ] Complete the push-first collaboration signalling and the autonomous execute/review/retry/recover loop (including a 24-hour unattended acceptance run).
- [ ] Quota awareness, recovery-time reporting and task rotation; model routing prefers available free resources.
- [ ] Complete the three-layer service integration and VPS-free self-organization.

Open source and free does not mean third-party AI services are infinitely free; signalling without model inference does not mean task execution consumes no tokens.

## Development & Contributing

This repository is an independent app project, not the legacy `wherevercode` platform. Android uses Kotlin/Gradle; iOS uses Swift/SwiftUI.

[Android build](android/README.md) · [iOS build](ios/README.md) · [Hand service](server/README.md) · [Historical P0 audit](docs/p0/README.md) · [Security policy](SECURITY.md) · [Contributing](CONTRIBUTING.md) · [Apache-2.0](LICENSE)

Trials, issues and code contributions are welcome. Please include the version, device and reproduction steps; never upload tokens, private keys, signing files or private workspace content.

*An independent open-source project; mentioning third-party products does not imply official partnership or endorsement.*

# WhereverCode TCP Relay Protocol

Outbound relay (mainstream shape): Hand dials out to the relay and stays
registered; control clients dial the relay and name a target device.
LAN direct remains the fast path; relay is the guaranteed path (works
while a proxy VPN occupies the device VPN slot and Tailscale is displaced).
The relay forwards sealed Hand payloads as opaque DATA bodies. It never
decrypts and logs metadata only (device ids, byte counts), never DATA
bodies or tokens.

## Frame format

4-byte big-endian length (including the kind byte) + 1 kind byte + body.
Max frame 4 MiB + 1 KiB.

| Kind | Name       | Body                                             |
|------|------------|--------------------------------------------------|
| 1    | REGISTER   | JSON, see below                                  |
| 2    | REGISTERED | JSON `{type, device_id, target_device_id, target_present}` |
| 3    | DATA       | Raw Hand protocol payload (sealed, opaque)       |
| 4    | PING       | empty                                            |
| 5    | PONG       | empty                                            |
| 6    | ERROR      | JSON `{code, message}`                           |
| 7    | CHALLENGE  | 32-byte nonce                                    |
| 8    | PROOF      | HMAC-SHA256 hex, see Registration                |

## Registration

First frame on a connection must be REGISTER:

```json
{"role": "hand", "device_id": "k70"}
{"role": "control", "device_id": "iphone", "target_device_id": "k70"}
```

- Token never crosses the wire: relay replies CHALLENGE (nonce), client
  answers PROOF = HMAC-SHA256(secret, nonce|role|device_id|target) hex.
  Optional TLS: relay `--tls-cert/--tls-key` (must be paired, startup fails otherwise), client `tls_ca=<ca file>` verifies cert and hostname.
- Per-device identity binding: relay `--devices devices.json` (private
  file, `chmod 600`) maps `role:device_id` to a per-device secret;
  unlisted identities rejected.
- Session isolation: relay tags control DATA with an 8-byte session id
  toward Hand; Hand replies carry the same id; relay routes each reply
  only to the originating control. No broadcast.
- A newer connection with the same role+device_id supersedes the old one.
- Control DATA forwards to the hand named by `target_device_id`.
- Hand DATA carries the session id and forwards only to that control.
- DATA before REGISTER, or to an absent target, returns ERROR.

## Heartbeat and reconnect

Clients PING every 25s; relay drops connections silent for 90s.
Clients reconnect with backoff 1/2/4/8/16/30s (cap) and re-register.
Relay mode runs in its own threads; Agent sessions never block keepalive.

## Error codes

1 unauthorized (bad token), 2 bad request, 3 duplicate/invalid device id,
4 target not found, 5 frame too large, 6 not registered.

## Run

The shared relay token lives in a private file, never on a command line
(argv is visible in `ps` and shell history). The environment carries only
the path: `WHEREVERCODE_TCP_RELAY_TOKEN_FILE`. The relay refuses to start
if that file is missing, empty, a symlink, or readable by group/world
(must be `chmod 600`); the old `--token` argument is rejected without
echoing its value. The `--devices` per-device secrets file follows the
same `chmod 600` rule, and with `--devices` set no shared token file is
required.

```sh
install -m 600 /dev/null ~/.wherevercode/relay-token  # then write the token into it
WHEREVERCODE_TCP_RELAY_TOKEN_FILE=~/.wherevercode/relay-token \
  python3 relay_server.py --host 0.0.0.0 --port 18744
WHEREVERCODE_TCP_RELAY_TOKEN_FILE=~/.wherevercode/relay-token \
  wherevercode-hand serve --tcp-relay <relay-host>:18744
```

Self-host the relay on any always-on device (e.g. a spare phone);
public relay fallback is a later option. Token storage on clients:
Android EncryptedSharedPreferences, iOS Keychain. Pairing reuses the
existing pair code + fingerprint; relay token only gates forwarding,
Hand sealing and pairing approval remain the trust boundary.

## Known limits

- App-side relay transport/settings UI not yet landed; reference client
  is `relay_tcp_client.py` (both roles).
- Shared-secret mode (no `--devices`) trusts every token holder; use
  per-device secrets and TLS beyond a private LAN.

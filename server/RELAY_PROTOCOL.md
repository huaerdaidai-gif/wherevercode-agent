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

## Registration

First frame on a connection must be REGISTER:

```json
{"role": "hand", "device_id": "k70", "token": "<shared relay token>"}
{"role": "control", "device_id": "iphone", "target_device_id": "k70", "token": "..."}
```

- A newer connection with the same role+device_id supersedes the old one.
- Control DATA forwards to the hand named by `target_device_id`.
- Hand DATA forwards to every control targeting that hand.
- DATA before REGISTER, or to an absent target, returns ERROR.

## Heartbeat and reconnect

Clients PING every 25s; relay drops connections silent for 90s.
Clients reconnect with backoff 1/2/4/8/16/30s (cap) and re-register.
Relay mode runs in its own threads; Agent sessions never block keepalive.

## Error codes

1 unauthorized (bad token), 2 bad request, 3 duplicate/invalid device id,
4 target not found, 5 frame too large, 6 not registered.

## Run

```sh
python3 relay_server.py --host 0.0.0.0 --port 18744 --token <shared>
wherevercode-hand serve --tcp-relay <relay-host>:18744 --tcp-relay-token <shared>
```

Self-host the relay on any always-on device (e.g. a spare phone);
public relay fallback is a later option. Token storage on clients:
Android EncryptedSharedPreferences, iOS Keychain. Pairing reuses the
existing pair code + fingerprint; relay token only gates forwarding,
Hand sealing and pairing approval remain the trust boundary.

## Known v1 limits

- One bridge connection per Hand: multiple controls share it and hand
  replies broadcast to controls targeting that hand. Per-control
  multiplexing is a later step.
- App-side relay transport/settings UI not yet landed; reference client
  is `relay_tcp_client.py` (both roles).

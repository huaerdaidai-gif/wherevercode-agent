"""Local VLESS+REALITY test fixture generator (B1, test-only).

Purpose: everything about the local-node verification that does NOT
need a core binary (shoes/leaf/Xray) or real node parameters:

- generate test-only parameters at runtime: a fresh UUID and a fresh
  X25519 key pair (REALITY keys), plus a random short id;
- render an Xray-format server config (VLESS inbound, REALITY,
  flow xtls-rprx-vision) and client config (SOCKS5 inbound on
  loopback -> VLESS+REALITY outbound to 127.0.0.1). The server side
  may run Xray while the client side is shoes/leaf: that is exactly
  the Vision interop check. Shoes/leaf client config rendering is
  deliberately NOT guessed here; it lands once the binary and its
  config schema are verified on this machine;
- hard loopback guard: fixture configs only ever listen on and dial
  127.0.0.1, so generated parameters can never become a production
  node. Generated files are written mode 0600 into a caller-chosen
  directory (use a temp dir), are labelled test-only, and must never
  be committed, logged or pasted into chat.

No real node address, UUID or key lives in this file.
"""
from __future__ import annotations

import argparse
import base64
import ipaddress
import json
import os
import secrets
import sys
import uuid
from dataclasses import dataclass

FLOW = "xtls-rprx-vision"
TEST_ONLY_MARKER = "TEST-ONLY local fixture; never a production node"

# --- X25519 (RFC 7748), pure stdlib -------------------------------------
_P = 2 ** 255 - 19
_A24 = 121665


def _x25519(scalar: bytes, u: int = 9) -> bytes:
    k = bytearray(scalar)
    k[0] &= 248
    k[31] &= 63
    k[31] |= 64
    n = int.from_bytes(k, "little")
    x1, x2, z2, x3, z3, swap = u, 1, 0, u, 1, 0
    for t in range(254, -1, -1):
        bit = (n >> t) & 1
        swap ^= bit
        if swap:
            x2, x3 = x3, x2
            z2, z3 = z3, z2
        swap = bit
        a = (x2 + z2) % _P
        aa = a * a % _P
        b = (x2 - z2) % _P
        bb = b * b % _P
        e = (aa - bb) % _P
        c = (x3 + z3) % _P
        d = (x3 - z3) % _P
        da = d * a % _P
        cb = c * b % _P
        x3 = (da + cb) ** 2 % _P
        z3 = x1 * (da - cb) ** 2 % _P
        x2 = aa * bb % _P
        z2 = e * (aa + _A24 * e) % _P
    if swap:
        x2, x3 = x3, x2
        z2, z3 = z3, z2
    result = x2 * pow(z2, _P - 2, _P) % _P
    return result.to_bytes(32, "little")


def _b64url(raw: bytes) -> str:
    return base64.urlsafe_b64encode(raw).rstrip(b"=").decode("ascii")


@dataclass
class FixtureParams:
    uuid: str
    private_key: str  # base64url X25519, server side, test-only
    public_key: str   # base64url X25519, client side, test-only
    short_id: str     # hex, <= 16 chars
    server_name: str  # REALITY SNI / dest host for the local test
    server_port: int = 10443
    socks_port: int = 11080
    marker: str = TEST_ONLY_MARKER


def generate_params(server_name: str = "www.microsoft.com") -> FixtureParams:
    """Fresh test-only parameters. Nothing here is a real node."""
    private = secrets.token_bytes(32)
    public = _x25519(private)
    return FixtureParams(
        uuid=str(uuid.uuid4()),
        private_key=_b64url(private),
        public_key=_b64url(public),
        short_id=secrets.token_hex(4),
        server_name=server_name,
    )


def _require_loopback(host: str) -> None:
    try:
        ip = ipaddress.ip_address(host)
    except ValueError:
        raise ValueError(f"fixture host must be a loopback IP, got {host!r}")
    if not ip.is_loopback:
        raise ValueError(f"fixture refuses non-loopback host {host!r}")


def render_server_config(params: FixtureParams,
                         listen_host: str = "127.0.0.1") -> dict:
    """Xray-format VLESS+REALITY server, loopback only."""
    _require_loopback(listen_host)
    return {
        "_comment": params.marker,
        "log": {"loglevel": "warning"},
        "inbounds": [{
            "listen": listen_host,
            "port": params.server_port,
            "protocol": "vless",
            "settings": {
                "clients": [{"id": params.uuid, "flow": FLOW}],
                "decryption": "none",
            },
            "streamSettings": {
                "network": "tcp",
                "security": "reality",
                "realitySettings": {
                    "show": False,
                    "dest": f"{params.server_name}:443",
                    "xver": 0,
                    "serverNames": [params.server_name],
                    "privateKey": params.private_key,
                    "shortIds": [params.short_id],
                },
            },
        }],
        "outbounds": [{"protocol": "freedom", "tag": "direct"}],
    }


def render_client_config(params: FixtureParams,
                         server_host: str = "127.0.0.1") -> dict:
    """Xray-format client: loopback SOCKS5 inbound (the sidecar port
    gateway_b1.Socks5Upstream dials) -> VLESS+REALITY to loopback."""
    _require_loopback(server_host)
    return {
        "_comment": params.marker,
        "log": {"loglevel": "warning"},
        "inbounds": [{
            "listen": "127.0.0.1",
            "port": params.socks_port,
            "protocol": "socks",
            "settings": {"udp": False},
        }],
        "outbounds": [{
            "protocol": "vless",
            "settings": {"vnext": [{
                "address": server_host,
                "port": params.server_port,
                "users": [{"id": params.uuid, "flow": FLOW,
                           "encryption": "none"}],
            }]},
            "streamSettings": {
                "network": "tcp",
                "security": "reality",
                "realitySettings": {
                    "serverName": params.server_name,
                    "publicKey": params.public_key,
                    "shortId": params.short_id,
                    "fingerprint": "chrome",
                },
            },
        }],
    }


def validate_params(params: FixtureParams) -> None:
    uuid.UUID(params.uuid)  # raises on malformed
    for key in (params.private_key, params.public_key):
        raw = base64.urlsafe_b64decode(key + "=" * (-len(key) % 4))
        if len(raw) != 32:
            raise ValueError("REALITY key must decode to 32 bytes")
    if len(params.short_id) > 16 or len(params.short_id) % 2:
        raise ValueError("short id must be even-length hex, <=16 chars")
    int(params.short_id, 16)  # raises on non-hex
    if params.marker != TEST_ONLY_MARKER:
        raise ValueError("fixture marker missing; refusing unlabelled params")


def write_fixture(out_dir: str, params: FixtureParams) -> dict:
    """Write server/client configs + params, mode 0600. Returns paths.
    Secret values are never printed by this module."""
    validate_params(params)
    os.makedirs(out_dir, exist_ok=True)
    files = {
        "server.json": render_server_config(params),
        "client.json": render_client_config(params),
        "params.json": {
            "_comment": params.marker,
            "uuid": params.uuid,
            "public_key": params.public_key,
            "short_id": params.short_id,
            "server_name": params.server_name,
            "server_port": params.server_port,
            "socks_port": params.socks_port,
            "flow": FLOW,
        },
    }
    paths = {}
    for name, payload in files.items():
        path = os.path.join(out_dir, name)
        fd = os.open(path, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
        with os.fdopen(fd, "w", encoding="utf-8") as fh:
            json.dump(payload, fh, indent=2)
            fh.write("\n")
        os.chmod(path, 0o600)
        paths[name] = path
    return paths


def main(argv=None) -> int:
    parser = argparse.ArgumentParser(prog="gateway-b1-fixture")
    parser.add_argument("--out", required=True,
                        help="directory for generated test-only configs")
    parser.add_argument("--server-name", default="www.microsoft.com",
                        help="REALITY SNI/dest host for the local test")
    args = parser.parse_args(argv)
    params = generate_params(server_name=args.server_name)
    paths = write_fixture(args.out, params)
    # Paths and ports only: never print uuid/keys.
    print(f"fixture written ({TEST_ONLY_MARKER})")
    for name in sorted(paths):
        print(f"  {paths[name]}")
    print(f"  server 127.0.0.1:{params.server_port} "
          f"socks 127.0.0.1:{params.socks_port} flow={FLOW}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())

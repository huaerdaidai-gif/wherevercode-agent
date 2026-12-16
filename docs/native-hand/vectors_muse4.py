#!/usr/bin/env python3
"""Native Hand golden vectors: independent Python recomputation (muse4).

Independence: this script does NOT import any production code from this
repository. HMAC/HKDF/SHA-256 use the Python standard library; X25519 is a
pure-Python RFC 7748 ladder written here; AES-256-GCM is a pure-Python
implementation written here (S-box derived from GF(2^8) inversion).
Expected values are embedded below, transcribed from
docs/native-hand/golden-vectors.json at baseline
43611e1793d5f46316622eddf65c4f8439b96698. If a golden-vectors.json sits
next to this script, the embedded values are cross-checked against it.

Run:  python3 docs/native-hand/vectors_muse4.py
Exit code 0 iff every positive vector matches and every negative is rejected.
"""
import hashlib
import hmac
import json
import os
import sys

FAILURES = []


def check(name, actual_hex, expected_hex):
    ok = actual_hex == expected_hex
    print(f"{'PASS' if ok else 'FAIL'} {name} actual={actual_hex} expected={expected_hex}")
    if not ok:
        FAILURES.append(name)


def check_reject(name, rejected, detail=""):
    print(f"{'PASS' if rejected else 'FAIL'} negative.{name} rejected={rejected} {detail}")
    if not rejected:
        FAILURES.append("negative." + name)


# ---------------------------------------------------------------- embedded
V = {
    "proof": "2293a59245e350114939d1aa72d1b0bd4813311bf80027d394ff8ea691bdb16b",
    "frame_data": "00000003036869",
    "frame_ping": "0000000104",
    "salt": "bba91ca85dc914b2ec3efb9e16e7267bf9193b14350d20fba8a8b406730ae30a",
    "shared": "2ed76ab549b1e73c031eb49c9448f0798aea81b698279a0c3dc3e49fbfc4b953",
    "session_key": "701c2fb2e79db5559d418ee2eb2455d63247f666060911dda55adb290cad93c1",
    "aesgcm_ct": "208eab615ab1b3aca84bde1b8ef5a1a0959293ff1a",
    "h2c": "d7af1a7ff6a6cb06e409a548fd46afaad880ed1ee962d016689e8e46adc04228",
    "c2h": "5de5bb94e81a04bc339493983a00561bcb92858a49e7dacad2f3d55289a86327",
    "aad": "0008313233343536373800086170702d686f73740003683263000132000131",
    "transcript": (
        "000161000162002066687aadf862bd776c8fc18b8e9f8e20089714856ee233b3902"
        "a591d0d5f2925002072cd6e8422c407fb6d098690f1130b7ded7ec2f7f5e1d30bd9d"
        "521f01536379300083132333435363738000132000468616e640020"
        "0000000000000000000000000000000000000000000000000000000000000000"
    ),
    "bad_proof": "0000000000000000000000000000000000000000000000000000000000000000",
    "oversize_len": "00400001",
    "zero_len_frame": "00000000",
    "unknown_kind_frame": "0000000163",
    "truncated_frame": "0000001003",
}
HKDF_INFO = b"wherevercode-cross-device/v1"
# hand_server.py MAX_FRAME_BYTES (baseline :197); SPEC.md/relay limit is
# 4MiB+1KiB, under which the oversize vector (4MiB+1) would NOT be oversize.
# Recorded as a finding in vectors-muse4-evidence.md; not masked here.
MAX_FRAME_BYTES = 4 * 1024 * 1024
KNOWN_KINDS = set(range(1, 9))


# ---------------------------------------------------------------- primitives
def hkdf_sha256(ikm, salt, info, length=32):
    prk = hmac.new(salt, ikm, hashlib.sha256).digest()
    okm, t, i = b"", b"", 1
    while len(okm) < length:
        t = hmac.new(prk, t + info + bytes([i]), hashlib.sha256).digest()
        okm += t
        i += 1
    return okm[:length]


def x25519(private_bytes, u=9):
    p = 2**255 - 19
    k = bytearray(private_bytes)
    k[0] &= 248
    k[31] &= 127
    k[31] |= 64
    n = int.from_bytes(k, "little")
    x1, x2, z2, x3, z3, swap = u, 1, 0, u, 1, 0
    for t in range(254, -1, -1):
        kt = (n >> t) & 1
        swap ^= kt
        if swap:
            x2, x3 = x3, x2
            z2, z3 = z3, z2
        swap = kt
        a, aa = (x2 + z2) % p, ((x2 + z2) % p) ** 2 % p
        b, bb = (x2 - z2) % p, ((x2 - z2) % p) ** 2 % p
        e = (aa - bb) % p
        c, d = (x3 + z3) % p, (x3 - z3) % p
        da, cb = d * a % p, c * b % p
        x3 = (da + cb) ** 2 % p
        z3 = x1 * (da - cb) ** 2 % p
        x2 = aa * bb % p
        z2 = e * (aa + 121665 * e) % p
    if swap:
        x2, x3 = x3, x2
        z2, z3 = z3, z2
    return (x2 * pow(z2, p - 2, p) % p).to_bytes(32, "little")


def _gf_mul(a, b):
    r = 0
    while b:
        if b & 1:
            r ^= a
        a = ((a << 1) ^ 0x11B) & 0xFF if a & 0x80 else a << 1
        b >>= 1
    return r


def _sbox():
    box = []
    for x in range(256):
        inv = 0
        if x:
            # brute-force multiplicative inverse in GF(2^8)/0x11b
            inv = next(y for y in range(1, 256) if _gf_mul(x, y) == 1)
        s = inv
        for shift in (1, 2, 3, 4):
            s ^= ((inv << shift) | (inv >> (8 - shift))) & 0xFF
        box.append((s ^ 0x63) & 0xFF)
    return box


SBOX = _sbox()
RCON = [0x01, 0x02, 0x04, 0x08, 0x10, 0x20, 0x40]


def _aes256_round_keys(key):
    words = [list(key[i:i + 4]) for i in range(0, 32, 4)]
    for i in range(8, 60):
        temp = list(words[i - 1])
        if i % 8 == 0:
            temp = [SBOX[temp[1]] ^ RCON[i // 8 - 1], SBOX[temp[2]],
                    SBOX[temp[3]], SBOX[temp[0]]]
        elif i % 8 == 4:
            temp = [SBOX[b] for b in temp]
        words.append([words[i - 8][j] ^ temp[j] for j in range(4)])
    return [[words[4 * r + c][row] for c in range(4) for row in range(4)]
            for r in range(15)]


def _aes_encrypt_block(round_keys, block):
    state = [block[i] ^ round_keys[0][i] for i in range(16)]  # column-major
    for rnd in range(1, 15):
        state = [SBOX[b] for b in state]
        # ShiftRows: row r rotates left by r (state index = col*4+row)
        state = [state[((i // 4 + i % 4) % 4) * 4 + i % 4] for i in range(16)]
        if rnd < 14:  # MixColumns
            mixed = [0] * 16
            for c in range(4):
                a = state[4 * c:4 * c + 4]
                mixed[4 * c + 0] = _gf_mul(a[0], 2) ^ _gf_mul(a[1], 3) ^ a[2] ^ a[3]
                mixed[4 * c + 1] = a[0] ^ _gf_mul(a[1], 2) ^ _gf_mul(a[2], 3) ^ a[3]
                mixed[4 * c + 2] = a[0] ^ a[1] ^ _gf_mul(a[2], 2) ^ _gf_mul(a[3], 3)
                mixed[4 * c + 3] = _gf_mul(a[0], 3) ^ a[1] ^ a[2] ^ _gf_mul(a[3], 2)
            state = mixed
        state = [state[i] ^ round_keys[rnd][i] for i in range(16)]
    return bytes(state)


def _ghash(h, data):
    hint = int.from_bytes(h, "big")
    y = 0
    for i in range(0, len(data), 16):
        y ^= int.from_bytes(data[i:i + 16].ljust(16, b"\0"), "big")
        # multiply y * h in GF(2^128), GCM bit convention
        z, v = 0, hint
        for bit in range(128):
            if (y >> (127 - bit)) & 1:
                z ^= v
            v = (v >> 1) ^ (0xE1000000000000000000000000000000 if v & 1 else 0)
        y = z
    return y.to_bytes(16, "big")


def aes_gcm_encrypt(key, nonce, plaintext, aad):
    rk = _aes256_round_keys(key)
    h = _aes_encrypt_block(rk, bytes(16))
    j0 = nonce + b"\x00\x00\x00\x01"
    ct = bytearray()
    counter = 2
    for i in range(0, len(plaintext), 16):
        ks = _aes_encrypt_block(rk, nonce + counter.to_bytes(4, "big"))
        chunk = plaintext[i:i + 16]
        ct += bytes(a ^ b for a, b in zip(chunk, ks))
        counter += 1
    lens = (len(aad) * 8).to_bytes(8, "big") + (len(ct) * 8).to_bytes(8, "big")
    s = _ghash(h, aad.ljust((len(aad) + 15) // 16 * 16, b"\0")
               + bytes(ct).ljust((len(ct) + 15) // 16 * 16, b"\0") + lens)
    tag = bytes(a ^ b for a, b in zip(s, _aes_encrypt_block(rk, j0)))
    return bytes(ct) + tag


def aes_gcm_decrypt(key, nonce, ct_and_tag, aad):
    if len(ct_and_tag) < 16:
        raise ValueError("too short")
    ct, tag = ct_and_tag[:-16], ct_and_tag[-16:]
    # recompute via encrypt of recovered plaintext is circular; instead
    # decrypt CTR then verify tag over the received ciphertext.
    rk = _aes256_round_keys(key)
    h = _aes_encrypt_block(rk, bytes(16))
    j0 = nonce + b"\x00\x00\x00\x01"
    pt = bytearray()
    counter = 2
    for i in range(0, len(ct), 16):
        ks = _aes_encrypt_block(rk, nonce + counter.to_bytes(4, "big"))
        chunk = ct[i:i + 16]
        pt += bytes(a ^ b for a, b in zip(chunk, ks))
        counter += 1
    lens = (len(aad) * 8).to_bytes(8, "big") + (len(ct) * 8).to_bytes(8, "big")
    s = _ghash(h, aad.ljust((len(aad) + 15) // 16 * 16, b"\0")
               + ct.ljust((len(ct) + 15) // 16 * 16, b"\0") + lens)
    expected = bytes(a ^ b for a, b in zip(s, _aes_encrypt_block(rk, j0)))
    if not hmac.compare_digest(expected, tag):
        raise ValueError("gcm tag mismatch")
    return bytes(pt)


# ---------------------------------------------------------------- protocol
def lp(part):
    return len(part).to_bytes(2, "big") + part


def build_aad(session_id, device_id, direction, version, seq):
    parts = [session_id, device_id.encode(), direction.encode(),
             str(version).encode(), str(seq).encode()]
    return b"".join(lp(p) for p in parts)


def build_transcript(device_a, device_b, pub_a, pub_b, session_id, version,
                     role, challenge):
    parts = [device_a.encode(), device_b.encode(),
             hashlib.sha256(pub_a).digest(), hashlib.sha256(pub_b).digest(),
             session_id, str(version).encode(), role.encode(), challenge]
    return b"".join(lp(p) for p in parts)


def direction_key(session_key, direction):
    info = HKDF_INFO + b"/" + direction.encode()
    return hkdf_sha256(session_key, hashlib.sha256(info).digest(), info, 32)


def parse_frame(data):
    """Return (kind, body) or raise ValueError. Length includes kind byte."""
    if len(data) < 4:
        raise ValueError("truncated header")
    length = int.from_bytes(data[:4], "big")
    if length <= 0 or length > MAX_FRAME_BYTES:
        raise ValueError(f"bad length {length}")
    if len(data) < 4 + length:
        raise ValueError("truncated frame")
    kind = data[4]
    if kind not in KNOWN_KINDS:
        raise ValueError(f"unknown kind {kind}")
    return kind, data[5:4 + length]


def main():
    print(f"python={sys.version.split()[0]} platform={sys.platform}")
    here = os.path.dirname(os.path.abspath(__file__))
    sibling = os.path.join(here, "golden-vectors.json")
    if os.path.exists(sibling):
        gv = json.load(open(sibling))
        pairs = [("relay_proof.proof", gv["relay_proof"]["proof"], V["proof"]),
                 ("session_key_hex", gv["session_key_hex"], V["session_key"]),
                 ("direction_keys.h2c_hex", gv["direction_keys"]["h2c_hex"], V["h2c"]),
                 ("direction_keys.c2h_hex", gv["direction_keys"]["c2h_hex"], V["c2h"]),
                 ("aad_hex", gv["aad_hex"], V["aad"]),
                 ("transcript_hex", gv["transcript_hex"], V["transcript"])]
        for name, file_val, embedded in pairs:
            check(f"embedded==golden-vectors.json:{name}", embedded, file_val)
    else:
        print("NOTE golden-vectors.json not adjacent; embedded values only")

    # relay proof: HMAC-SHA256(secret, nonce | "|" role "|" device "|" target)
    nonce = bytes(range(32))
    proof = hmac.new(b"test-secret", nonce + b"|hand|app-host|",
                     hashlib.sha256).hexdigest()
    check("relay_proof", proof, V["proof"])

    # frames
    check("frame_data",
          ((1 + 2).to_bytes(4, "big") + bytes([3]) + b"hi").hex(),
          V["frame_data"])
    check("frame_ping", (1).to_bytes(4, "big").hex() + bytes([4]).hex(),
          V["frame_ping"])
    kind, body = parse_frame(bytes.fromhex(V["frame_data"]))
    print(f"PASS parse_frame_data kind={kind} body={body!r}")

    # hkdf salt example: SHA-256(sorted(pub_a=0*32, pub_b=0xff*32))
    salt_example = hashlib.sha256(bytes(32) + bytes([0xFF] * 32)).hexdigest()
    check("hkdf_salt", salt_example, V["salt"])

    # x25519 + session key (salt from the two real public keys, sorted)
    priv_a, priv_b = bytes([1] * 32), bytes([2] * 32)
    pub_a, pub_b = x25519(priv_a), x25519(priv_b)
    print(f"INFO pub_a={pub_a.hex()} pub_b={pub_b.hex()}")
    shared_ab = x25519(priv_a, int.from_bytes(pub_b, "little"))
    shared_ba = x25519(priv_b, int.from_bytes(pub_a, "little"))
    check("x25519.shared_ab", shared_ab.hex(), V["shared"])
    check("x25519.shared_ba", shared_ba.hex(), V["shared"])
    salt = hashlib.sha256(b"".join(sorted([pub_a, pub_b]))).digest()
    session_key = hkdf_sha256(shared_ab, salt, HKDF_INFO, 32)
    check("session_key", session_key.hex(), V["session_key"])

    # aes-gcm vector: key=session_key, nonce=0*12, aad=b"aad", pt=b"hello"
    ct = aes_gcm_encrypt(session_key, bytes(12), b"hello", b"aad")
    check("aesgcm.ct_and_tag", ct.hex(), V["aesgcm_ct"])
    pt = aes_gcm_decrypt(session_key, bytes(12), ct, b"aad")
    print(f"PASS aesgcm.decrypt plaintext={pt!r}")

    # direction keys / aad / transcript
    h2c, c2h = direction_key(session_key, "h2c"), direction_key(session_key, "c2h")
    check("direction_keys.h2c", h2c.hex(), V["h2c"])
    check("direction_keys.c2h", c2h.hex(), V["c2h"])
    aad = build_aad(b"12345678", "app-host", "h2c", 2, 1)
    check("aad", aad.hex(), V["aad"])
    transcript = build_transcript("a", "b", bytes(32), bytes([1] * 32),
                                  b"12345678", 2, "hand", bytes(32))
    check("transcript", transcript.hex(), V["transcript"])

    # ------------------------------------------------------------ negatives
    check_reject("bad_proof",
                 not hmac.compare_digest(proof, V["bad_proof"]),
                 "all-zero proof != computed proof")
    wrong_secret = hmac.new(b"wrong-secret", nonce + b"|hand|app-host|",
                            hashlib.sha256).hexdigest()
    check_reject("proof_wrong_secret", wrong_secret != V["proof"])
    for name, frame_hex in [("oversize", V["oversize_len"] + "03"),
                            ("zero_len", V["zero_len_frame"]),
                            ("unknown_kind", V["unknown_kind_frame"]),
                            ("truncated", V["truncated_frame"])]:
        try:
            parse_frame(bytes.fromhex(frame_hex))
            check_reject(name, False, "parser accepted")
        except ValueError as exc:
            check_reject(name, True, str(exc))
    print("NOTE oversize length 0x00400001=4194305 > hand MAX_FRAME_BYTES="
          f"{MAX_FRAME_BYTES} (rejected above) but <= SPEC/relay limit "
          "4MiB+1KiB=4195328; see evidence doc finding F1")

    def gcm_rejects(name, key, nonce12, blob, aad_bytes):
        try:
            aes_gcm_decrypt(key, nonce12, blob, aad_bytes)
            check_reject(name, False, "decrypt accepted")
        except ValueError as exc:
            check_reject(name, True, str(exc))

    tampered_tag = ct[:-1] + bytes([ct[-1] ^ 1])
    gcm_rejects("aesgcm_tampered_tag", session_key, bytes(12), tampered_tag, b"aad")
    gcm_rejects("aesgcm_wrong_aad", session_key, bytes(12), ct, b"aae")
    gcm_rejects("aesgcm_wrong_key", c2h, bytes(12), ct, b"aad")

    # direction isolation: seal under h2c key + h2c AAD, open as c2h / swapped
    sealed = aes_gcm_encrypt(h2c, bytes(12), b"hello", aad)
    ok_pt = aes_gcm_decrypt(h2c, bytes(12), sealed, aad)
    print(f"PASS direction.h2c_roundtrip plaintext={ok_pt!r}")
    gcm_rejects("direction_key_swap_c2h_opens_h2c", c2h, bytes(12), sealed, aad)
    aad_c2h = build_aad(b"12345678", "app-host", "c2h", 2, 1)
    gcm_rejects("direction_aad_swap", h2c, bytes(12), sealed, aad_c2h)
    aad_v1 = build_aad(b"12345678", "app-host", "h2c", 1, 1)
    gcm_rejects("aad_version_downgrade_v1", h2c, bytes(12), sealed, aad_v1)
    aad_old_session = build_aad(b"87654321", "app-host", "h2c", 2, 1)
    gcm_rejects("aad_old_session", h2c, bytes(12), sealed, aad_old_session)
    aad_seq2 = build_aad(b"12345678", "app-host", "h2c", 2, 2)
    gcm_rejects("aad_wrong_seq", h2c, bytes(12), sealed, aad_seq2)

    # transcript tamper: any field change changes the transcript bytes/hash
    tampered = build_transcript("a", "b", bytes(32), bytes([1] * 32),
                                b"12345678", 2, "control", bytes(32))
    check_reject("transcript_tampered_role", tampered.hex() != V["transcript"])
    # low-order / all-zero peer public key -> all-zero shared secret, reject
    zero_shared = x25519(priv_a, 0)
    check_reject("x25519_all_zero_peer_pub", zero_shared == bytes(32),
                 f"shared={zero_shared.hex()}")
    # replay: monotonic seq per (session,direction); duplicate/rollback reject
    last = {}
    def replay_ok(session, direction, seq):
        key = (session, direction)
        if seq <= last.get(key, 0) or seq - last.get(key, 0) > 1024:
            return False
        last[key] = seq
        return True
    seq_results = [replay_ok(b"12345678", "h2c", 1),
                   replay_ok(b"12345678", "h2c", 1),
                   replay_ok(b"12345678", "h2c", 0),
                   replay_ok(b"12345678", "h2c", 5000)]
    print(f"INFO replay seq 1,1,0,5000 -> {seq_results}")
    check_reject("replay_duplicate_rollback_jump",
                 seq_results == [True, False, False, False])

    print(f"RESULT {'ALL PASS' if not FAILURES else 'FAILURES: ' + ','.join(FAILURES)}")
    return 1 if FAILURES else 0


if __name__ == "__main__":
    sys.exit(main())

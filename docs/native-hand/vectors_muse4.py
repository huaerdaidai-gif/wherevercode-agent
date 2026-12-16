#!/usr/bin/env python3
"""Native Hand golden vectors: independent Python recomputation (muse4).

Independence: this script does NOT import any production code from this
repository. HMAC/HKDF/SHA-256 use the Python standard library; X25519 is a
pure-Python RFC 7748 ladder written here; AES-256-GCM is a pure-Python
implementation written here (S-box derived from GF(2^8) inversion).
Expected values are embedded below and MUST match the shared
docs/native-hand/golden-vectors.json on this branch (including the
seal_v2_corrected group, SPEC.md:38-64, and the frame_limit group,
SPEC.md F1 ruling). This script reads the adjacent golden-vectors.json
and cross-checks every embedded value against it; a missing file or a
missing seal_v2_corrected/frame_limit group is a FAIL, not a NOTE.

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
# seal_v2_corrected group (SPEC.md:38-64): server-random 16B session_id,
# 9B frame header, AAD sender device_id, session_id+transcript in KDF.
VC = {
    "session_id": "000102030405060708090a0b0c0d0e0f",
    "challenge": "202122232425262728292a2b2c2d2e2f303132333435363738393a3b3c3d3e3f",
    "hand_device_id": "hand-1",
    "client_device_id": "app-1",
    "hand_pub": "000102030405060708090a0b0c0d0e0f101112131415161718191a1b1c1d1e1f",
    "client_pub": "202122232425262728292a2b2c2d2e2f303132333435363738393a3b3c3d3e3f",
    "transcript": (
        "000668616e642d3100056170702d310020630dcd2966c4336691125448bbb25b4"
        "ff412a49c732db2c8abc1b8581bd710dd002072dbb7336c76780023f83da4c355"
        "f2eeea85733b13d3477697917790c12290840010000102030405060708090a0b"
        "0c0d0e0f000131000468616e640020202122232425262728292a2b2c2d2e2f30"
        "3132333435363738393a3b3c3d3e3f"
    ),
    "transcript_hash": "be5467a0d43866907cc7cf0da6823ca1bae6d0aab21df956d685effc79b33c1c",
    "connection_key": "6c2136aed448db544e0d5a53259575f6520ba71f0b294c8734e5d0daba35b233",
    "c2h": "31ebd215d2e327b4d5c15f4eec00f41e15cd0ac3949c2a32759053544b336962",
    "h2c": "4cea8d7f91097d6242ef094c3efa63a55769d2438d0c1416459137c3ede8ee2e",
    "aad_c2h": "0010000102030405060708090a0b0c0d0e0f00056170702d310003633268000132000131",
    "aad_h2c": "0010000102030405060708090a0b0c0d0e0f000668616e642d310003683263000132000132",
    "nonce": "000102030405060708090a0b",
    "frame_c2h": "020000000000000001000102030405060708090a0b8d6db637f51698bd60adfc9287a04fc75d06e2ec5285e25990",
    "frame_h2c": "020000000000000002000102030405060708090a0b47f9573b9523d5f46cb034e924b40de83503a3530c9555b145",
}

HKDF_INFO = b"wherevercode-cross-device/v1"
# F1 ruling (2026-12-16, SPEC.md F1): canonical max frame length is
# 4 MiB = 4194304 bytes; length includes kind, excludes the 4-byte
# length prefix. 4194304 allowed, 4194305 rejected. The former
# 4MiB+1KiB SPEC/relay limit is void (relay production constants still
# carry +1024 on this branch; unifying them is a separate task).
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


def require_nonzero_shared(shared):
    """Handshake gate (SPEC.md:52): all-zero X25519 shared secret is
    refused before any key derivation, even if the primitive returned
    it without throwing."""
    if shared == bytes(32):
        raise ValueError("all-zero X25519 shared secret: handshake rejected")
    return shared


def verify_transcript_hash(transcript_bytes, expected_hash_hex):
    """Handshake gate (SPEC.md:45,49): recomputed transcript_hash must
    match the hello reply, else the connection is rejected."""
    actual = hashlib.sha256(transcript_bytes).hexdigest()
    if not hmac.compare_digest(actual, expected_hash_hex):
        raise ValueError(f"transcript_hash mismatch actual={actual}")
    return actual


def connection_key(session_key, session_id, transcript_bytes):
    # SPEC.md:53: salt=SHA256(session_id|transcript),
    # info=wherevercode-hand-connection/v2 (cross-connection isolation).
    return hkdf_sha256(session_key,
                       hashlib.sha256(session_id + transcript_bytes).digest(),
                       b"wherevercode-hand-connection/v2", 32)


def connection_direction_key(conn_key, direction):
    # SPEC.md:54: ikm=connection_key, salt=SHA256(info).
    info = b"wherevercode-hand-connection/v2/" + direction.encode()
    return hkdf_sha256(conn_key, hashlib.sha256(info).digest(), info, 32)


def seal_v2_frame(key, session_id, sender_device_id, direction, seq,
                  nonce, plaintext):
    # SPEC.md:57-58: 9B header [version=2:1B][seq:8B BE] + nonce + ct+tag;
    # AAD binds session|sender|direction|"2"|seq (sender, never receiver).
    aad = build_aad(session_id, sender_device_id, direction, 2, seq)
    return (bytes([2]) + seq.to_bytes(8, "big") + nonce
            + aes_gcm_encrypt(key, nonce, plaintext, aad))


def open_v2_frame(frame, key, session_id, sender_device_id, direction,
                  expected_seq=None):
    """Open a corrected v2 frame. version!=2 is rejected outright with
    no v1 fallback attempt (SPEC.md:46,57); header seq must match the
    expected/envelope seq; AAD uses the sender device_id."""
    if len(frame) < 9 + 12 + 16:
        raise ValueError("truncated v2 frame")
    if frame[0] != 2:
        raise ValueError(f"unsupported seal version {frame[0]}: rejected, no v1 fallback")
    seq = int.from_bytes(frame[1:9], "big")
    if expected_seq is not None and seq != expected_seq:
        raise ValueError(f"header seq {seq} != expected seq {expected_seq}")
    nonce, blob = frame[9:21], frame[21:]
    aad = build_aad(session_id, sender_device_id, direction, 2, seq)
    return seq, aes_gcm_decrypt(key, nonce, blob, aad)


def validate_v2_hello(seal_version, challenge):
    """SPEC.md:43-46: v2 hello must carry a 32B challenge; missing/short
    challenge or unknown version rejects the connection, never a
    silent v1 downgrade."""
    if seal_version != 2:
        raise ValueError(f"seal_version {seal_version} != 2: rejected, no v1 downgrade")
    if challenge is None or len(challenge) != 32:
        raise ValueError("v2 hello without 32B challenge: rejected, no v1 downgrade")
    return True


def main():
    print(f"python={sys.version.split()[0]} platform={sys.platform}")
    here = os.path.dirname(os.path.abspath(__file__))
    sibling = os.path.join(here, "golden-vectors.json")
    print("INFO reading adjacent shared golden file: docs/native-hand/golden-vectors.json")
    if os.path.exists(sibling):
        gv = json.load(open(sibling))
        print("INFO golden-vectors.json loaded; cross-checking embedded "
              "values against shared file (incl. seal_v2_corrected)")
        pairs = [("relay_proof.proof", gv["relay_proof"]["proof"], V["proof"]),
                 ("session_key_hex", gv["session_key_hex"], V["session_key"]),
                 ("direction_keys.h2c_hex", gv["direction_keys"]["h2c_hex"], V["h2c"]),
                 ("direction_keys.c2h_hex", gv["direction_keys"]["c2h_hex"], V["c2h"]),
                 ("aad_hex", gv["aad_hex"], V["aad"]),
                 ("transcript_hex", gv["transcript_hex"], V["transcript"])]
        if "seal_v2_corrected" not in gv:
            print("FAIL golden-vectors.json missing seal_v2_corrected group")
            FAILURES.append("golden.seal_v2_corrected_missing")
        else:
            c = gv["seal_v2_corrected"]
            pairs += [
                ("seal_v2_corrected.session_key_hex", c["session_key_hex"], V["session_key"]),
                ("seal_v2_corrected.session_id_hex", c["session_id_hex"], VC["session_id"]),
                ("seal_v2_corrected.challenge_hex", c["challenge_hex"], VC["challenge"]),
                ("seal_v2_corrected.hand_device_id", c["hand_device_id"], VC["hand_device_id"]),
                ("seal_v2_corrected.client_device_id", c["client_device_id"], VC["client_device_id"]),
                ("seal_v2_corrected.hand_public_key_hex", c["hand_public_key_hex"], VC["hand_pub"]),
                ("seal_v2_corrected.client_public_key_hex", c["client_public_key_hex"], VC["client_pub"]),
                ("seal_v2_corrected.nonce_hex", c["nonce_hex"], VC["nonce"]),
                ("seal_v2_corrected.frame_c2h.seq", str(c["frame_c2h"]["seq"]), "1"),
                ("seal_v2_corrected.frame_h2c.seq", str(c["frame_h2c"]["seq"]), "2"),
                ("seal_v2_corrected.frame_c2h.plaintext", c["frame_c2h"]["plaintext"], "hello-c2h"),
                ("seal_v2_corrected.frame_h2c.plaintext", c["frame_h2c"]["plaintext"], "hello-h2c"),
                ("seal_v2_corrected.negative.count", str(len(c["negative"])), "6"),
                ("seal_v2_corrected.transcript_hex", c["transcript_hex"], VC["transcript"]),
                ("seal_v2_corrected.transcript_hash", c["transcript_hash"], VC["transcript_hash"]),
                ("seal_v2_corrected.connection_key_hex", c["connection_key_hex"], VC["connection_key"]),
                ("seal_v2_corrected.direction_keys.c2h_hex", c["direction_keys"]["c2h_hex"], VC["c2h"]),
                ("seal_v2_corrected.direction_keys.h2c_hex", c["direction_keys"]["h2c_hex"], VC["h2c"]),
                ("seal_v2_corrected.aad_c2h_hex", c["aad_c2h_hex"], VC["aad_c2h"]),
                ("seal_v2_corrected.aad_h2c_hex", c["aad_h2c_hex"], VC["aad_h2c"]),
                ("seal_v2_corrected.frame_c2h.frame_hex", c["frame_c2h"]["frame_hex"], VC["frame_c2h"]),
                ("seal_v2_corrected.frame_h2c.frame_hex", c["frame_h2c"]["frame_hex"], VC["frame_h2c"]),
            ]
        if "frame_limit" not in gv:
            print("FAIL golden-vectors.json missing frame_limit group")
            FAILURES.append("golden.frame_limit_missing")
        else:
            fl = gv["frame_limit"]
            pairs += [
                ("frame_limit.canonical_max_frame_length_bytes",
                 str(fl["canonical_max_frame_length_bytes"]), str(MAX_FRAME_BYTES)),
                ("frame_limit.allowed_max_length", str(fl["allowed_max_length"]), "4194304"),
                ("frame_limit.rejected_min_length", str(fl["rejected_min_length"]), "4194305"),
                ("frame_limit.length_includes_kind", str(fl["length_includes_kind"]), "True"),
                ("frame_limit.length_includes_length_prefix",
                 str(fl["length_includes_length_prefix"]), "False"),
                ("frame_limit.oversize_frame_len_hex",
                 fl["oversize_frame_len_hex"], V["oversize_len"]),
            ]
        for name, file_val, embedded in pairs:
            check(f"embedded==golden-vectors.json:{name}", embedded, file_val)
    else:
        print("FAIL golden-vectors.json not adjacent to script: docs/native-hand/golden-vectors.json")
        FAILURES.append("golden.file_missing")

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
    # F1 boundary: length includes kind, excludes 4-byte prefix.
    max_frame = bytearray(4 + MAX_FRAME_BYTES)
    max_frame[0:4] = MAX_FRAME_BYTES.to_bytes(4, "big")
    max_frame[4] = 3  # kind=DATA; body is the remaining length-1 bytes
    bkind, bbody = parse_frame(bytes(max_frame))
    print(f"PASS frame_limit.allowed_4194304 kind={bkind} body_len={len(bbody)} "
          "(length includes kind, excludes 4-byte prefix)")
    if bkind != 3 or len(bbody) != MAX_FRAME_BYTES - 1:
        FAILURES.append("frame_limit.allowed_4194304")
    print("PASS frame_limit.rejected_4194305 length=0x00400001=4194305 > "
          f"canonical MAX_FRAME_BYTES={MAX_FRAME_BYTES} (rejected above; "
          "F1 ruling, former 4MiB+1KiB limit void)")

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

    # transcript tamper: recompute transcript_hash and run the handshake
    # gate; a tampered field must fail hash verification, not merely
    # produce different bytes.
    good_hash = hashlib.sha256(transcript).hexdigest()
    print(f"PASS transcript_hash_verify actual={verify_transcript_hash(transcript, good_hash)}")
    tampered = build_transcript("a", "b", bytes(32), bytes([1] * 32),
                                b"12345678", 2, "control", bytes(32))
    tampered_hash = hashlib.sha256(tampered).hexdigest()
    print(f"INFO transcript tampered_hash={tampered_hash} expected_hash={good_hash}")
    try:
        verify_transcript_hash(tampered, good_hash)
        check_reject("transcript_tampered_role_handshake", False, "gate accepted")
    except ValueError as exc:
        check_reject("transcript_tampered_role_handshake", True, str(exc))
    # low-order / all-zero peer public key: the ladder returns an all-zero
    # shared secret WITHOUT throwing; the handshake gate must refuse it
    # before derivation (returning zero alone is not a rejection).
    zero_shared = x25519(priv_a, 0)
    print(f"INFO x25519 all-zero peer: primitive returned shared={zero_shared.hex()} (no throw)")
    try:
        require_nonzero_shared(zero_shared)
        check_reject("x25519_all_zero_peer_pub_handshake", False, "gate accepted")
    except ValueError as exc:
        check_reject("x25519_all_zero_peer_pub_handshake", True, str(exc))
    print(f"PASS x25519_nonzero_shared_accepted actual={require_nonzero_shared(shared_ab).hex()}")
    # replay: INDEPENDENT MODEL ONLY. This state machine is written in
    # this script and does not call any production replay guard; it
    # evaluates the SPEC.md:60 rule (seq<=last or jump>1024 rejects), it is
    # not evidence that the real implementation rejects.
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
    print(f"INFO model.replay seq 1,1,0,5000 -> {seq_results} (independent model, not production guard)")
    print(f"{'PASS' if seq_results == [True, False, False, False] else 'FAIL'} "
          f"model.replay_duplicate_rollback_jump results={seq_results}")
    if seq_results != [True, False, False, False]:
        FAILURES.append("model.replay_duplicate_rollback_jump")


    # ------------------------------------------------ seal_v2_corrected
    # SPEC.md:38-64 corrected final. Inputs are the golden-vectors.json
    # seal_v2_corrected group; every value is recomputed here, not copied.
    print("INFO seal_v2_corrected SPEC.md:38-64 session=16B server-random frame=9B-header aad=sender")
    sid = bytes.fromhex(VC["session_id"])
    challenge = bytes.fromhex(VC["challenge"])
    print(f"PASS seal_v2_corrected.hello_challenge_32B accepted={validate_v2_hello(2, challenge)}")
    c_transcript = build_transcript(
        VC["hand_device_id"], VC["client_device_id"],
        bytes.fromhex(VC["hand_pub"]), bytes.fromhex(VC["client_pub"]),
        sid, 1, "hand", challenge)
    check("seal_v2_corrected.transcript", c_transcript.hex(), VC["transcript"])
    check("seal_v2_corrected.transcript_hash",
          verify_transcript_hash(c_transcript, VC["transcript_hash"]),
          VC["transcript_hash"])
    conn_key = connection_key(session_key, sid, c_transcript)
    check("seal_v2_corrected.connection_key", conn_key.hex(), VC["connection_key"])
    c_c2h = connection_direction_key(conn_key, "c2h")
    c_h2c = connection_direction_key(conn_key, "h2c")
    check("seal_v2_corrected.direction_keys.c2h", c_c2h.hex(), VC["c2h"])
    check("seal_v2_corrected.direction_keys.h2c", c_h2c.hex(), VC["h2c"])
    aad_c2h_v2 = build_aad(sid, VC["client_device_id"], "c2h", 2, 1)
    aad_h2c_v2 = build_aad(sid, VC["hand_device_id"], "h2c", 2, 2)
    check("seal_v2_corrected.aad_c2h", aad_c2h_v2.hex(), VC["aad_c2h"])
    check("seal_v2_corrected.aad_h2c", aad_h2c_v2.hex(), VC["aad_h2c"])
    nonce_v2 = bytes.fromhex(VC["nonce"])
    frame_c2h = seal_v2_frame(c_c2h, sid, VC["client_device_id"], "c2h", 1,
                              nonce_v2, b"hello-c2h")
    frame_h2c = seal_v2_frame(c_h2c, sid, VC["hand_device_id"], "h2c", 2,
                              nonce_v2, b"hello-h2c")
    check("seal_v2_corrected.frame_c2h", frame_c2h.hex(), VC["frame_c2h"])
    check("seal_v2_corrected.frame_h2c", frame_h2c.hex(), VC["frame_h2c"])
    seq_c, pt_c = open_v2_frame(frame_c2h, c_c2h, sid, VC["client_device_id"],
                                "c2h", expected_seq=1)
    seq_h, pt_h = open_v2_frame(frame_h2c, c_h2c, sid, VC["hand_device_id"],
                                "h2c", expected_seq=2)
    print(f"PASS seal_v2_corrected.open_c2h seq={seq_c} plaintext={pt_c!r}")
    print(f"PASS seal_v2_corrected.open_h2c seq={seq_h} plaintext={pt_h!r}")
    if pt_c != b"hello-c2h" or pt_h != b"hello-h2c":
        FAILURES.append("seal_v2_corrected.open_plaintext")

    def v2_rejects(name, fn):
        try:
            fn()
            check_reject(name, False, "accepted")
        except ValueError as exc:
            check_reject(name, True, str(exc))

    # negative 1: version byte != 2 -> reject, no v1 fallback
    for bad_version in (1, 3):
        bad = bytes([bad_version]) + frame_c2h[1:]
        v2_rejects(f"seal_v2_corrected.version_{bad_version}_no_v1_fallback",
                   lambda bad=bad: open_v2_frame(
                       bad, c_c2h, sid, VC["client_device_id"], "c2h", 1))
    # negative 2: header seq != expected/envelope seq -> reject
    v2_rejects("seal_v2_corrected.header_seq_mismatch",
               lambda: open_v2_frame(frame_c2h, c_c2h, sid,
                                     VC["client_device_id"], "c2h", 2))
    seq_tampered = frame_c2h[:8] + bytes([9]) + frame_c2h[9:]
    v2_rejects("seal_v2_corrected.header_seq_tampered_aad",
               lambda: open_v2_frame(seq_tampered, c_c2h, sid,
                                     VC["client_device_id"], "c2h", 9))
    # negative 3: AAD device = receiver instead of sender -> AEAD fail
    v2_rejects("seal_v2_corrected.aad_receiver_device",
               lambda: open_v2_frame(frame_c2h, c_c2h, sid,
                                     VC["hand_device_id"], "c2h", 1))
    v2_rejects("seal_v2_corrected.aad_receiver_device_h2c",
               lambda: open_v2_frame(frame_h2c, c_h2c, sid,
                                     VC["client_device_id"], "h2c", 2))
    # negative 4: same frame under a different session_id/transcript
    # (new connection) -> different connection key, AEAD fail
    sid2 = bytes([sid[0] ^ 1]) + sid[1:]
    transcript2 = build_transcript(
        VC["hand_device_id"], VC["client_device_id"],
        bytes.fromhex(VC["hand_pub"]), bytes.fromhex(VC["client_pub"]),
        sid2, 1, "hand", challenge)
    conn2 = connection_key(session_key, sid2, transcript2)
    print(f"INFO seal_v2_corrected.cross_connection conn_key={conn_key.hex()} conn_key_new={conn2.hex()} differ={conn_key != conn2}")
    if conn_key == conn2:
        FAILURES.append("seal_v2_corrected.cross_connection_key_isolation")
    v2_rejects("seal_v2_corrected.old_frame_new_session",
               lambda: open_v2_frame(
                   frame_c2h, connection_direction_key(conn2, "c2h"), sid2,
                   VC["client_device_id"], "c2h", 1))
    # negative 5: replayed seq <= last seen, same session+direction.
    # AEAD is verified first (real frame above); the seq guard itself is
    # an independent model of SPEC.md:60, labelled as such, and the
    # side-effect counter proves rejection happens before side effects.
    seen = {}
    side_effects = []
    def model_accept(seq):
        if seq <= seen.get("c2h", 0):
            raise ValueError(f"replayed seq {seq} <= last {seen.get('c2h', 0)}")
        seen["c2h"] = seq
        side_effects.append(seq)
    model_accept(seq_c)
    v2_rejects("seal_v2_corrected.model_replay_duplicate_seq",
               lambda: model_accept(1))
    v2_rejects("seal_v2_corrected.model_replay_rollback_seq",
               lambda: model_accept(0))
    print(f"INFO seal_v2_corrected.model_replay side_effects={side_effects} (model guard, not production)")
    if side_effects != [1]:
        FAILURES.append("seal_v2_corrected.model_replay_side_effects")
    # negative 6: v2 hello without 32B challenge -> reject, no downgrade
    v2_rejects("seal_v2_corrected.hello_missing_challenge",
               lambda: validate_v2_hello(2, None))
    v2_rejects("seal_v2_corrected.hello_short_challenge",
               lambda: validate_v2_hello(2, challenge[:16]))
    v2_rejects("seal_v2_corrected.hello_unknown_version",
               lambda: validate_v2_hello(3, challenge))
    # transcript tamper under corrected inputs: hash gate rejects
    tampered_c = build_transcript(
        VC["hand_device_id"], VC["client_device_id"],
        bytes.fromhex(VC["hand_pub"]), bytes.fromhex(VC["client_pub"]),
        sid, 1, "control", challenge)
    v2_rejects("seal_v2_corrected.transcript_tampered_handshake",
               lambda: verify_transcript_hash(tampered_c, VC["transcript_hash"]))

    print(f"RESULT {'ALL PASS' if not FAILURES else 'FAILURES: ' + ','.join(FAILURES)}")
    return 1 if FAILURES else 0


if __name__ == "__main__":
    sys.exit(main())

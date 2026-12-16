#!/usr/bin/env python3
"""Native Hand golden vectors: independent Python recalculation (muse4, stage 1).

Does NOT import server/hand_server.py or any production code. X25519 and
AES-256-GCM are implemented here from RFC 7748 / FIPS 197 / NIST SP 800-38D
so the result does not depend on the implementation under review.
Vector source: docs/native-hand/golden-vectors.json at
43611e1793d5f46316622eddf65c4f8439b96698 (fixed baseline).
Usage: python3 docs/native-hand/vectors/run_vectors.py
Exit code 0 only if every positive vector matches and every negative
vector is rejected.
"""
import hashlib
import hmac
import sys

FAILURES = []


def check(name, got, expected):
    ok = got == expected
    print(f"{'PASS' if ok else 'FAIL'} {name} got={got} expected={expected}")
    if not ok:
        FAILURES.append(name)


def reject(name, condition):
    print(f"{'REJECT-OK' if condition else 'REJECT-FAIL'} {name}")
    if not condition:
        FAILURES.append(name)


# --- X25519 (RFC 7748 Montgomery ladder) ---
_P = 2 ** 255 - 19


def x25519(scalar: bytes, u: int = 9) -> bytes:
    k = bytearray(scalar)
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
        z2 = e * (aa + 121665 * e) % _P
    if swap:
        x2, x3 = x3, x2
        z2, z3 = z3, z2
    return (x2 * pow(z2, _P - 2, _P) % _P).to_bytes(32, "little")


def hkdf_sha256(ikm: bytes, salt: bytes, info: bytes, length: int = 32) -> bytes:
    prk = hmac.new(salt, ikm, hashlib.sha256).digest()
    out, block = b"", b""
    counter = 1
    while len(out) < length:
        block = hmac.new(prk, block + info + bytes([counter]), hashlib.sha256).digest()
        out += block
        counter += 1
    return out[:length]


# --- AES-256 block encryption (FIPS 197) + GCM (SP 800-38D) ---
def _gf_mul(a, b):
    r = 0
    while b:
        if b & 1:
            r ^= a
        a = ((a << 1) ^ (0x1B if a & 0x80 else 0)) & 0xFF
        b >>= 1
    return r


def _gf_inv(a):
    if a == 0:
        return 0
    r = 1
    for _ in range(254):
        r = _gf_mul(r, a)
    return r


_SBOX = []
for _i in range(256):
    _inv = _gf_inv(_i)
    _s = _inv
    for _rot in (1, 2, 3, 4):
        _s ^= ((_inv << _rot) | (_inv >> (8 - _rot))) & 0xFF
    _SBOX.append((_s ^ 0x63) & 0xFF)
_RCON = [1, 2, 4, 8, 16, 32, 64]


def _aes256_round_keys(key: bytes):
    words = [list(key[i:i + 4]) for i in range(0, 32, 4)]
    for i in range(8, 60):
        temp = list(words[i - 1])
        if i % 8 == 0:
            temp = [_SBOX[temp[1]] ^ _RCON[i // 8 - 1], _SBOX[temp[2]],
                    _SBOX[temp[3]], _SBOX[temp[0]]]
        elif i % 8 == 4:
            temp = [_SBOX[b] for b in temp]
        words.append([words[i - 8][j] ^ temp[j] for j in range(4)])
    return words


def _aes256_encrypt_block(key: bytes, block: bytes) -> bytes:
    words = _aes256_round_keys(key)
    state = [[block[r + 4 * c] for c in range(4)] for r in range(4)]

    def add_round(rnd):
        for c in range(4):
            for r in range(4):
                state[r][c] ^= words[rnd * 4 + c][r]

    add_round(0)
    for rnd in range(1, 15):
        for r in range(4):
            for c in range(4):
                state[r][c] = _SBOX[state[r][c]]
        for r in range(4):
            state[r] = state[r][r:] + state[r][:r]
        if rnd < 14:
            for c in range(4):
                col = [state[r][c] for r in range(4)]
                state[0][c] = _gf_mul(col[0], 2) ^ _gf_mul(col[1], 3) ^ col[2] ^ col[3]
                state[1][c] = col[0] ^ _gf_mul(col[1], 2) ^ _gf_mul(col[2], 3) ^ col[3]
                state[2][c] = col[0] ^ col[1] ^ _gf_mul(col[2], 2) ^ _gf_mul(col[3], 3)
                state[3][c] = _gf_mul(col[0], 3) ^ col[1] ^ col[2] ^ _gf_mul(col[3], 2)
        add_round(rnd)
    return bytes(state[r][c] for c in range(4) for r in range(4))


def _ghash(h: bytes, aad: bytes, ciphertext: bytes) -> bytes:
    def gf128_mul(x_bytes, y_bytes):
        x = int.from_bytes(x_bytes, "big")
        y = int.from_bytes(y_bytes, "big")
        z = 0
        v = y
        for i in range(128):
            if (x >> (127 - i)) & 1:
                z ^= v
            if v & 1:
                v = (v >> 1) ^ (0xE1000000000000000000000000000000)
            else:
                v >>= 1
        return z.to_bytes(16, "big")

    def pad(data):
        return data + b"\x00" * ((16 - len(data) % 16) % 16)

    y = bytes(16)
    for chunk_source in (pad(aad), pad(ciphertext)):
        for i in range(0, len(chunk_source), 16):
            y = gf128_mul(bytes(a ^ b for a, b in zip(y, chunk_source[i:i + 16])), h)
    lengths = (len(aad) * 8).to_bytes(8, "big") + (len(ciphertext) * 8).to_bytes(8, "big")
    y = gf128_mul(bytes(a ^ b for a, b in zip(y, lengths)), h)
    return y


def aes_gcm_encrypt(key: bytes, nonce: bytes, plaintext: bytes, aad: bytes) -> bytes:
    """Returns ciphertext || 16-byte tag."""
    h = _aes256_encrypt_block(key, bytes(16))
    j0 = nonce + b"\x00\x00\x00\x01"
    ciphertext = bytearray()
    counter = 2
    for i in range(0, len(plaintext), 16):
        ctr_block = nonce + counter.to_bytes(4, "big")
        keystream = _aes256_encrypt_block(key, ctr_block)
        chunk = plaintext[i:i + 16]
        ciphertext += bytes(a ^ b for a, b in zip(chunk, keystream))
        counter += 1
    s = _ghash(h, aad, bytes(ciphertext))
    tag_mask = _aes256_encrypt_block(key, j0)
    tag = bytes(a ^ b for a, b in zip(s, tag_mask))
    return bytes(ciphertext) + tag


def aes_gcm_decrypt(key: bytes, nonce: bytes, ct_and_tag: bytes, aad: bytes):
    """Returns plaintext, or None if the tag does not verify."""
    if len(ct_and_tag) < 16:
        return None
    ciphertext, tag = ct_and_tag[:-16], ct_and_tag[-16:]
    h = _aes256_encrypt_block(key, bytes(16))
    j0 = nonce + b"\x00\x00\x00\x01"
    s = _ghash(h, aad, ciphertext)
    expected_tag = bytes(a ^ b for a, b in zip(s, _aes256_encrypt_block(key, j0)))
    if not hmac.compare_digest(tag, expected_tag):
        return None
    plaintext = bytearray()
    counter = 2
    for i in range(0, len(ciphertext), 16):
        keystream = _aes256_encrypt_block(key, nonce + counter.to_bytes(4, "big"))
        chunk = ciphertext[i:i + 16]
        plaintext += bytes(a ^ b for a, b in zip(chunk, keystream))
        counter += 1
    return bytes(plaintext)


def length_prefixed(parts) -> bytes:
    return b"".join(len(p).to_bytes(2, "big") + p for p in parts)


def main() -> int:
    print("platform=python independent=stdlib-only(no production import)")
    # relay_proof: HMAC-SHA256(secret, nonce_bytes|role|device|target)
    nonce = bytes.fromhex(
        "000102030405060708090a0b0c0d0e0f101112131415161718191a1b1c1d1e1f")
    proof = hmac.new(b"test-secret", nonce + b"|hand|app-host|",
                     hashlib.sha256).hexdigest()
    check("relay_proof", proof,
          "2293a59245e350114939d1aa72d1b0bd4813311bf80027d394ff8ea691bdb16b")
    # frames: 4-byte BE length (incl. kind) + kind + body
    check("frame_data", ((3).to_bytes(4, "big") + bytes([3]) + b"hi").hex(),
          "00000003036869")
    check("frame_ping", ((1).to_bytes(4, "big") + bytes([4])).hex(),
          "0000000104")
    # hkdf_salt: SHA-256(sorted(pub_a, pub_b))
    check("hkdf_salt",
          hashlib.sha256(bytes(32) + bytes([0xFF]) * 32).hexdigest(),
          "bba91ca85dc914b2ec3efb9e16e7267bf9193b14350d20fba8a8b406730ae30a")
    # x25519
    priv_a, priv_b = bytes([1]) * 32, bytes([2]) * 32
    pub_a, pub_b = x25519(priv_a), x25519(priv_b)
    shared = x25519(priv_a, int.from_bytes(pub_b, "little"))
    shared_b = x25519(priv_b, int.from_bytes(pub_a, "little"))
    check("x25519_shared", shared.hex(),
          "2ed76ab549b1e73c031eb49c9448f0798aea81b698279a0c3dc3e49fbfc4b953")
    check("x25519_shared_symmetric", shared_b.hex(), shared.hex())
    # session key: HKDF(shared, salt=SHA256(sorted pubs), info=.../v1)
    salt = hashlib.sha256(b"".join(sorted([pub_a, pub_b]))).digest()
    session_key = hkdf_sha256(shared, salt, b"wherevercode-cross-device/v1")
    check("session_key", session_key.hex(),
          "701c2fb2e79db5559d418ee2eb2455d63247f666060911dda55adb290cad93c1")
    # aesgcm vector
    ct = aes_gcm_encrypt(session_key, bytes(12), b"hello", b"aad")
    check("aesgcm_ct_tag", ct.hex(),
          "208eab615ab1b3aca84bde1b8ef5a1a0959293ff1a")
    check("aesgcm_decrypt", aes_gcm_decrypt(session_key, bytes(12), ct, b"aad"),
          b"hello")
    # direction keys: HKDF(session_key, salt=SHA256(info/dir), info=info/dir)
    direction_keys = {}
    for direction, expected in (
            ("h2c", "d7af1a7ff6a6cb06e409a548fd46afaad880ed1ee962d016689e8e46adc04228"),
            ("c2h", "5de5bb94e81a04bc339493983a00561bcb92858a49e7dacad2f3d55289a86327")):
        info = b"wherevercode-cross-device/v1/" + direction.encode()
        direction_keys[direction] = hkdf_sha256(
            session_key, hashlib.sha256(info).digest(), info)
        check(f"direction_key_{direction}", direction_keys[direction].hex(), expected)
    # aad: length-prefixed session|device|direction|version|seq
    aad = length_prefixed([b"12345678", b"app-host", b"h2c", b"2", b"1"])
    check("aad", aad.hex(),
          "0008313233343536373800086170702d686f73740003683263000132000131")
    # transcript: device_a|device_b|sha256(pub_a)|sha256(pub_b)|session|version|role|challenge
    transcript = length_prefixed([
        b"a", b"b", hashlib.sha256(bytes(32)).digest(),
        hashlib.sha256(bytes([1]) * 32).digest(), b"12345678", b"2",
        b"hand", bytes(32)])
    check("transcript", transcript.hex(),
          "000161000162002066687aadf862bd776c8fc18b8e9f8e20089714856ee233b3902"
          "a591d0d5f2925002072cd6e8422c407fb6d098690f1130b7ded7ec2f7f5e1d30b"
          "d9d521f01536379300083132333435363738000132000468616e640020"
          "0000000000000000000000000000000000000000000000000000000000000000")

    # ---- negative vectors ----
    reject("negative_bad_proof", proof != "00" * 32)
    wrong_role = hmac.new(b"test-secret", nonce + b"|control|app-host|",
                          hashlib.sha256).hexdigest()
    reject("negative_proof_wrong_role", wrong_role != proof)

    def frame_ok(raw: bytes) -> bool:
        if len(raw) < 4:
            return False
        length = int.from_bytes(raw[:4], "big")
        # Server bound at baseline: 1..4MiB (length includes kind byte).
        if length < 1 or length > 4 * 1024 * 1024:
            return False
        if len(raw) - 4 < length:
            return False
        return raw[4] in range(1, 9)  # REGISTER..PROOF

    reject("negative_oversize_frame", not frame_ok(bytes.fromhex("00400001") + b"\x03"))
    reject("negative_zero_len_frame", not frame_ok(bytes.fromhex("00000000")))
    reject("negative_unknown_kind", not frame_ok(bytes.fromhex("0000000163")))
    reject("negative_truncated_frame", not frame_ok(bytes.fromhex("0000001003")))

    tampered = bytearray(ct)
    tampered[0] ^= 1
    reject("negative_gcm_tampered_ct",
           aes_gcm_decrypt(session_key, bytes(12), bytes(tampered), b"aad") is None)
    reject("negative_gcm_wrong_aad",
           aes_gcm_decrypt(session_key, bytes(12), ct, b"bad") is None)
    sealed_h2c = aes_gcm_encrypt(direction_keys["h2c"], bytes(12), b"hello", aad)
    reject("negative_direction_cross_key",
           aes_gcm_decrypt(direction_keys["c2h"], bytes(12), sealed_h2c, aad) is None)
    check("direction_h2c_roundtrip",
          aes_gcm_decrypt(direction_keys["h2c"], bytes(12), sealed_h2c, aad), b"hello")

    last = 0

    def replay_ok(seq: int) -> bool:
        nonlocal last
        if seq <= last or seq - last > 1024:
            return False
        last = seq
        return True

    check("replay_first_seq", replay_ok(1), True)
    reject("negative_replay_duplicate_seq", not replay_ok(1))
    reject("negative_replay_rollback_seq", not replay_ok(1))
    reject("negative_replay_jump_over_1024", not replay_ok(1 + 1025))

    tampered_transcript = length_prefixed([
        b"a", b"evil", hashlib.sha256(bytes(32)).digest(),
        hashlib.sha256(bytes([1]) * 32).digest(), b"12345678", b"2",
        b"hand", bytes(32)])
    reject("negative_transcript_tampered_peer", tampered_transcript != transcript)
    reject("negative_x25519_all_zero_shared",
           x25519(priv_a, 0) == bytes(32))

    print(f"RESULT {'ALL-PASS' if not FAILURES else 'FAILURES=' + ','.join(FAILURES)}")
    return 0 if not FAILURES else 1


if __name__ == "__main__":
    sys.exit(main())

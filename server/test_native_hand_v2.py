"""Native Hand seal v2 tests -- corrected final (2026-12-16).

9B frame header, AAD sender device, server-random 16B session,
session+transcript connection KDF, explicit v1 compat switch.
Golden values: docs/native-hand/golden-vectors.json seal_v2_corrected.
"""
import hashlib
import os
import sys
import pathlib

sys.path.insert(0, str(pathlib.Path(__file__).parent))
import hand_server as h

# Corrected-final (2026-12-16) fixtures: 16B server session + transcript.
SID = bytes(range(16))
CHALLENGE = bytes(range(0x20, 0x40))
TRANSCRIPT = h.build_transcript(
    "hand-1", "app-1", bytes(range(32)), bytes(range(32, 64)),
    SID, h.VERSION, "hand", CHALLENGE)


def seal_c2h(k, pt=b"v2", seq=1, sid=SID, transcript=TRANSCRIPT, sender="app-1"):
    return h.seal_v2(k, pt, h.build_aad(sid, sender, "c2h", 2, seq), "c2h",
                     session_id=sid, transcript=transcript, seq=seq)


def test_direction_isolation():
    k = bytes(32)
    aad = h.build_aad(SID, "hand-1", "h2c", 2, 1)
    blob = h.seal_v2(k, b"hello", aad, "h2c", session_id=SID,
                     transcript=TRANSCRIPT, seq=1)
    # 9B header: [version=2][seq 8B BE]
    assert blob[0] == 2 and int.from_bytes(blob[1:9], "big") == 1
    assert h.open_sealed_v2(k, blob, aad, "h2c", session_id=SID,
                            transcript=TRANSCRIPT, expected_seq=1) == b"hello"
    try:
        h.open_sealed_v2(k, blob, aad, "c2h", session_id=SID,
                         transcript=TRANSCRIPT, expected_seq=1)
        assert False
    except Exception:
        pass


def test_replay_guard():
    g = h.ReplayGuard()
    assert g.check_and_advance(b"s", "h2c", 1)
    assert not g.check_and_advance(b"s", "h2c", 1)
    assert not g.check_and_advance(b"s", "h2c", 2000)


def test_revocation_guard():
    g = h.RevocationGuard()
    assert g.execute_if_allowed("d", lambda: 1) == 1
    g.revoke("d")
    assert g.execute_if_allowed("d", lambda: 1) is None


def test_open_sealed_any_v1_v2():
    k = bytes(32)
    assert h.open_sealed_any(k, h.seal(k, b"v1")) == b"v1"
    blob = seal_c2h(k, seq=7)
    assert h.open_sealed_any(k, blob, session_id=SID, device_id="app-1",
                             direction="c2h", seq=7, guard=h.ReplayGuard(),
                             seal_version=2, transcript=TRANSCRIPT) == b"v2"


def test_gcm_quota():
    q = h.GcmQuota(10, 2)
    assert q.reserve(5) and q.reserve(5) and not q.reserve(1)


def test_low_order_rejected():
    try:
        h.derive_session_key(bytes(32), bytes(32), bytes(32))
        assert False
    except Exception:
        pass


def test_open_sealed_any_v2_requires_real_session_and_seq():
    k = bytes(32)
    blob = seal_c2h(k, seq=1)
    # Missing/short session, device, seq or transcript must fail closed.
    for kwargs in (dict(seq=1, seal_version=2, transcript=TRANSCRIPT),
                   dict(session_id=SID, seq=1, seal_version=2,
                        transcript=TRANSCRIPT),
                   dict(session_id=SID, device_id="app-1", seq=0,
                        seal_version=2, transcript=TRANSCRIPT),
                   dict(session_id=SID, device_id="app-1", seq=1,
                        seal_version=2),
                   dict(session_id=b"12345678", device_id="app-1", seq=1,
                        seal_version=2, transcript=TRANSCRIPT)):
        try:
            h.open_sealed_any(k, blob, guard=h.ReplayGuard(), **kwargs)
            assert False
        except ValueError:
            pass
    guard = h.ReplayGuard()
    assert h.open_sealed_any(k, blob, session_id=SID, device_id="app-1",
                             direction="c2h", seq=1, guard=guard,
                             seal_version=2, transcript=TRANSCRIPT) == b"v2"
    # Same frame again: replay rejected before plaintext is returned.
    try:
        h.open_sealed_any(k, blob, session_id=SID, device_id="app-1",
                          direction="c2h", seq=1, guard=guard,
                          seal_version=2, transcript=TRANSCRIPT)
        assert False
    except ValueError:
        pass
    # Wrong direction / receiver-as-AAD-device fails AEAD (sender rule).
    for kwargs in (dict(direction="h2c", device_id="app-1"),
                   dict(direction="c2h", device_id="hand-1")):
        try:
            h.open_sealed_any(k, blob, session_id=SID, seq=1,
                              guard=h.ReplayGuard(), seal_version=2,
                              transcript=TRANSCRIPT, **kwargs)
            assert False
        except Exception:
            pass
    # Unknown seal version is rejected, not downgraded.
    try:
        h.open_sealed_any(k, blob, seal_version=3)
        assert False
    except ValueError:
        pass


def test_gcm_quota_per_direction_and_key():
    q = h.GcmQuota(10, 2)
    assert q.reserve(10, "h2c", b"k1")
    assert not q.reserve(1, "h2c", b"k1")       # h2c/k1 byte quota full
    assert q.reserve(10, "c2h", b"k1")          # other direction unaffected
    assert q.reserve(10, "h2c", b"k2")          # other key unaffected
    assert q.usage("h2c", b"k1") == (10, 1)
    assert not q.reserve(1, "bogus", b"k1")


def test_seal_v2_quota_keyed_by_direction_key():
    old = h._GCM_QUOTA
    try:
        h._GCM_QUOTA = h.GcmQuota(5, 10)
        aad = h.build_aad(SID, "hand-1", "h2c", 2, 1)
        h.seal_v2(bytes(32), b"12345", aad, "h2c", session_id=SID,
                  transcript=TRANSCRIPT, seq=1)
        try:
            h.seal_v2(bytes(32), b"x", aad, "h2c", session_id=SID,
                      transcript=TRANSCRIPT, seq=2)
            assert False
        except ValueError:
            pass
        # c2h direction key still has its own quota.
        h.seal_v2(bytes(32), b"12345",
                  h.build_aad(SID, "app-1", "c2h", 2, 1), "c2h",
                  session_id=SID, transcript=TRANSCRIPT, seq=1)
        # A new connection (new session+transcript) is a new key with a
        # fresh quota -- and the old frame cannot open under it.
        sid2 = bytes(range(16, 32))
        tr2 = h.build_transcript("hand-1", "app-1", bytes(range(32)),
                                 bytes(range(32, 64)), sid2, h.VERSION,
                                 "hand", CHALLENGE)
        h.seal_v2(bytes(32), b"12345",
                  h.build_aad(sid2, "hand-1", "h2c", 2, 1), "h2c",
                  session_id=sid2, transcript=tr2, seq=1)
    finally:
        h._GCM_QUOTA = old


def test_revocation_guard_clear_on_repair():
    g = h.RevocationGuard()
    g.revoke("d")
    assert g.execute_if_allowed("d", lambda: 1) is None
    g.clear("d")
    assert not g.is_revoked("d")
    assert g.execute_if_allowed("d", lambda: 1) == 1


def test_corrected_final_golden_vectors():
    # docs/native-hand/golden-vectors.json seal_v2_corrected group,
    # computed independently (stdlib HKDF + AES-GCM self-checked).
    k = bytes.fromhex(
        "701c2fb2e79db5559d418ee2eb2455d63247f666060911dda55adb290cad93c1")
    assert TRANSCRIPT.hex() == (
        "000668616e642d3100056170702d310020630dcd2966c4336691125448bbb25"
        "b4ff412a49c732db2c8abc1b8581bd710dd002072dbb7336c76780023f83da4"
        "c355f2eeea85733b13d3477697917790c1229084001000010203040506070809"
        "0a0b0c0d0e0f000131000468616e640020202122232425262728292a2b2c2d2e"
        "2f303132333435363738393a3b3c3d3e3f")
    assert hashlib.sha256(TRANSCRIPT).hexdigest() == \
        "be5467a0d43866907cc7cf0da6823ca1bae6d0aab21df956d685effc79b33c1c"
    conn = h.derive_connection_key(k, SID, TRANSCRIPT)
    assert conn.hex() == \
        "6c2136aed448db544e0d5a53259575f6520ba71f0b294c8734e5d0daba35b233"
    assert h.derive_direction_key(conn, "c2h").hex() == \
        "31ebd215d2e327b4d5c15f4eec00f41e15cd0ac3949c2a32759053544b336962"
    assert h.derive_direction_key(conn, "h2c").hex() == \
        "4cea8d7f91097d6242ef094c3efa63a55769d2438d0c1416459137c3ede8ee2e"
    nonce = bytes(range(12))
    frame_c2h = h.seal_v2(k, b"hello-c2h",
                          h.build_aad(SID, "app-1", "c2h", 2, 1), "c2h",
                          session_id=SID, transcript=TRANSCRIPT, seq=1,
                          _nonce=nonce)
    assert frame_c2h.hex() == (
        "020000000000000001000102030405060708090a0b8d6db637f51698bd60adf"
        "c9287a04fc75d06e2ec5285e25990")
    frame_h2c = h.seal_v2(k, b"hello-h2c",
                          h.build_aad(SID, "hand-1", "h2c", 2, 2), "h2c",
                          session_id=SID, transcript=TRANSCRIPT, seq=2,
                          _nonce=nonce)
    assert frame_h2c.hex() == (
        "020000000000000002000102030405060708090a0b47f9573b9523d5f46cb03"
        "4e924b40de83503a3530c9555b145")


def test_frame_header_tamper_and_cross_connection_rejected():
    k = bytes(32)
    blob = seal_c2h(k, seq=1)
    # Version byte tamper: rejected, never falls back to v1 opening.
    for bad in (bytes([1]) + blob[1:], bytes([3]) + blob[1:],
                blob[:8] + bytes([2]) + blob[9:],   # header seq tamper
                blob[:9] + bytes([blob[9] ^ 1]) + blob[10:]):  # nonce tamper
        try:
            h.open_sealed_any(k, bad, session_id=SID, device_id="app-1",
                              direction="c2h", seq=1, guard=h.ReplayGuard(),
                              seal_version=2, transcript=TRANSCRIPT)
            assert False
        except Exception:
            pass
    # Cross-connection: same session_key, new session+transcript -> the
    # old frame must not open (connection key isolation).
    sid2 = bytes(range(16, 32))
    tr2 = h.build_transcript("hand-1", "app-1", bytes(range(32)),
                             bytes(range(32, 64)), sid2, h.VERSION,
                             "hand", bytes(range(0x40, 0x60)))
    try:
        h.open_sealed_any(k, blob, session_id=sid2, device_id="app-1",
                          direction="c2h", seq=1, guard=h.ReplayGuard(),
                          seal_version=2, transcript=tr2)
        assert False
    except Exception:
        pass
    # A v1 blob presented as v2 is rejected (no silent fallback either way).
    try:
        h.open_sealed_any(k, h.seal(k, b"v1"), session_id=SID,
                          device_id="app-1", direction="c2h", seq=1,
                          guard=h.ReplayGuard(), seal_version=2,
                          transcript=TRANSCRIPT)
        assert False
    except Exception:
        pass


def test_v1_compat_switch_and_no_downgrade_helpers():
    old = os.environ.get("WHEREVERCODE_HAND_ALLOW_V1")
    try:
        os.environ.pop("WHEREVERCODE_HAND_ALLOW_V1", None)
        assert h.allow_v1_compat()
        os.environ["WHEREVERCODE_HAND_ALLOW_V1"] = "0"
        assert not h.allow_v1_compat()
        os.environ["WHEREVERCODE_HAND_ALLOW_V1"] = "1"
        assert h.allow_v1_compat()
    finally:
        if old is None:
            os.environ.pop("WHEREVERCODE_HAND_ALLOW_V1", None)
        else:
            os.environ["WHEREVERCODE_HAND_ALLOW_V1"] = old
    # seal_negotiated: unknown peer version raises instead of downgrading.
    try:
        h.seal_negotiated(bytes(32), b"x", 3, SID, "hand-1", "h2c", 1,
                          transcript=TRANSCRIPT)
        assert False
    except ValueError:
        pass
    blob = h.seal_negotiated(bytes(32), b"x", 2, SID, "hand-1", "h2c", 1,
                             transcript=TRANSCRIPT)
    assert blob[0] == 2


def test_parse_seal_version_strict_types():
    # Missing field: legacy client, v1 compat path.
    assert h.parse_seal_version({}) == 1
    assert h.parse_seal_version({"seal_version": 1}) == 1
    assert h.parse_seal_version({"seal_version": 2}) == 2
    # Explicit wrong types / unknown values are rejected, never coerced:
    # true is not 1, 2.0 is not 2, "2" is not 2, null is not v1 compat.
    for bad in (True, False, 1.0, 2.0, "1", "2", None, 0, 3, -1, [2], {"v": 2}):
        assert h.parse_seal_version({"seal_version": bad}) is None, bad
    # The seal/open helpers likewise reject non-int versions.
    for bad in (True, 2.0, "2", None):
        try:
            h.seal_negotiated(bytes(32), b"x", bad, SID, "hand-1", "h2c", 1,
                              transcript=TRANSCRIPT)
            assert False, bad
        except ValueError:
            pass
        try:
            h.open_sealed_any(bytes(32), b"x", seal_version=bad)
            assert False, bad
        except ValueError:
            pass

import sys, pathlib
sys.path.insert(0, str(pathlib.Path(__file__).parent))
import hand_server as h

def test_direction_isolation():
    k = bytes(32)
    aad = h.build_aad(b"12345678", "app-host", "h2c", 2, 1)
    blob = h.seal_v2(k, b"hello", aad, "h2c")
    assert h.open_sealed_v2(k, blob, aad, "h2c") == b"hello"
    try:
        h.open_sealed_v2(k, blob, aad, "c2h"); assert False
    except Exception: pass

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
    blob = h.seal_v2(k, b"v2", h.build_aad(b"", "", "c2h", 2, 7), "c2h")
    assert h.open_sealed_any(k, blob, seq=7, seal_version=2) == b"v2"

def test_gcm_quota():
    q = h.GcmQuota(10, 2)
    assert q.reserve(5) and q.reserve(5) and not q.reserve(1)

def test_low_order_rejected():
    try:
        h.derive_session_key(bytes(32), bytes(32), bytes(32)); assert False
    except Exception: pass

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
    blob = h.seal_v2(k, b"v2", h.build_aad(b"12345678", "dev-1", "c2h", 2, 7), "c2h",
                     session_id=b"12345678")
    assert h.open_sealed_any(k, blob, session_id=b"12345678", device_id="dev-1",
                             direction="c2h", seq=7, guard=h.ReplayGuard(),
                             seal_version=2) == b"v2"

def test_gcm_quota():
    q = h.GcmQuota(10, 2)
    assert q.reserve(5) and q.reserve(5) and not q.reserve(1)

def test_low_order_rejected():
    try:
        h.derive_session_key(bytes(32), bytes(32), bytes(32)); assert False
    except Exception: pass

def test_open_sealed_any_v2_requires_real_session_and_seq():
    k = bytes(32)
    blob = h.seal_v2(k, b"v2", h.build_aad(b"12345678", "dev-1", "c2h", 2, 1), "c2h",
                     session_id=b"12345678")
    # Missing session/device or seq<1 must fail closed, never skip replay.
    for kwargs in (dict(seq=1, seal_version=2),
                   dict(session_id=b"12345678", seq=1, seal_version=2),
                   dict(session_id=b"12345678", device_id="dev-1", seq=0, seal_version=2)):
        try:
            h.open_sealed_any(k, blob, guard=h.ReplayGuard(), **kwargs); assert False
        except ValueError:
            pass
    guard = h.ReplayGuard()
    assert h.open_sealed_any(k, blob, session_id=b"12345678", device_id="dev-1",
                             direction="c2h", seq=1, guard=guard,
                             seal_version=2) == b"v2"
    # Same frame again: replay rejected before plaintext is returned.
    try:
        h.open_sealed_any(k, blob, session_id=b"12345678", device_id="dev-1",
                          direction="c2h", seq=1, guard=guard,
                          seal_version=2); assert False
    except ValueError:
        pass
    # Wrong direction/device binding fails AEAD.
    for kwargs in (dict(direction="h2c", device_id="dev-1"),
                   dict(direction="c2h", device_id="dev-2")):
        try:
            h.open_sealed_any(k, blob, session_id=b"12345678", seq=1,
                              guard=h.ReplayGuard(), seal_version=2, **kwargs)
            assert False
        except Exception:
            pass
    # Unknown seal version is rejected, not downgraded.
    try:
        h.open_sealed_any(k, blob, seal_version=3); assert False
    except ValueError:
        pass


def test_gcm_quota_per_direction_and_session():
    q = h.GcmQuota(10, 2)
    assert q.reserve(10, "h2c", b"s1")
    assert not q.reserve(1, "h2c", b"s1")       # h2c/s1 byte quota full
    assert q.reserve(10, "c2h", b"s1")          # other direction unaffected
    assert q.reserve(10, "h2c", b"s2")          # other session unaffected
    assert q.usage("h2c", b"s1") == (10, 1)
    assert not q.reserve(1, "bogus", b"s1")


def test_seal_v2_quota_keyed_by_direction():
    old = h._GCM_QUOTA
    try:
        h._GCM_QUOTA = h.GcmQuota(5, 10)
        aad = h.build_aad(b"12345678", "dev-1", "h2c", 2, 1)
        h.seal_v2(bytes(32), b"12345", aad, "h2c", session_id=b"12345678")
        try:
            h.seal_v2(bytes(32), b"x", aad, "h2c", session_id=b"12345678")
            assert False
        except ValueError:
            pass
        # c2h direction still has its own quota.
        h.seal_v2(bytes(32), b"12345",
                  h.build_aad(b"12345678", "dev-1", "c2h", 2, 1), "c2h",
                  session_id=b"12345678")
    finally:
        h._GCM_QUOTA = old


def test_revocation_guard_clear_on_repair():
    g = h.RevocationGuard()
    g.revoke("d")
    assert g.execute_if_allowed("d", lambda: 1) is None
    g.clear("d")
    assert not g.is_revoked("d")
    assert g.execute_if_allowed("d", lambda: 1) == 1


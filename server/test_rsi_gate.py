import sys; sys.path.insert(0,'server')
from rsi_gate import *
import pytest
G='仓库 x 基线 '+'a'*40+' 分支 feat/x-1 验收 阻塞立刻 report_progress'
def test_dispatch_ok(): assert dispatch_check(G,'t')
def test_dispatch_missing_sha():
    with pytest.raises(GateRejected): dispatch_check('feat/x report_progress','t')
def test_dispatch_dup():
    k=dispatch_check(G,'t')
    with pytest.raises(GateRejected) as e: dispatch_check(G,'t',inflight_keys={k})
    assert e.value.status==409
def test_submit_stale():
    with pytest.raises(GateRejected): submit_check('a'*40,'head: '+'b'*40)
def test_self_review():
    with pytest.raises(GateRejected): review_check('muse','muse','approve','a'*40)
def test_cancel_review_child():
    with pytest.raises(GateRejected): cancel_check('review','r')
def test_merge_ci_failclosed():
    with pytest.raises(GateRejected): merge_check('gpt','muse','a'*40,'a'*40,None)
def test_gate_expiry(): assert gate_enabled({'enabled':False,'expires_at':1},now=2)
def test_audit_chain():
    e1=audit_event('muse','dispatch','t1','pass',''); e2=audit_event('muse','dispatch','t2','pass','',e1['hash'])
    assert e2['prev_hash']==e1['hash'] and e1['hash']!=e2['hash']
def test_audit_persist_chain(tmp_path):
    db=str(tmp_path/'a.db'); audit_persist(db,'m','dispatch','t','pass',''); assert verify_chain(db)
def test_switch_non_owner(tmp_path):
    import pytest as _p
    with _p.raises(GateRejected): set_gate(str(tmp_path/'a.db'),'x',False,'p','dispatch',False,True)
def test_ci_failclosed(): assert ci_verified_github('a/b','a'*40) is False

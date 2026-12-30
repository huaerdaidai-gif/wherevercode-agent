"""RSI gate server module (Funk 2026-12-30). Default on; owner-only timed off."""
import hashlib, json, re, time, uuid
SHA40=re.compile(r'\b[0-9a-f]{40}\b')
class GateRejected(Exception):
    def __init__(self,gate,reason,hint='',status=422,extra=None):
        self.payload={'ok':False,'error':'rsi_gate_rejected','gate':gate,'reason':reason,'hint':hint}
        if extra: self.payload.update(extra)
        self.status=status
        super().__init__(reason)
def dispatch_check(goal,title,inflight_keys=(),done_keys=()):
    goal=goal or ''
    if 'report_progress' not in goal: raise GateRejected('dispatch','acceptance missing blocker report_progress','goal须含阻塞立刻report_progress')
    if not SHA40.search(goal): raise GateRejected('dispatch','missing full 40-hex base_sha','goal须含完整40位基线SHA')
    if not re.search(r'(feat|fix|docs|chore)/[\w./-]+',goal): raise GateRejected('dispatch','missing target branch','goal须含目标分支名')
    canon=' '.join(goal.split())+'|'+(title or '')
    key=hashlib.sha256(canon.encode()).hexdigest()
    if key in inflight_keys: raise GateRejected('dispatch','duplicate inflight','复用已有单',409,{'key':key})
    if key in done_keys: raise GateRejected('dispatch','already done/merged','勿重复派',409,{'key':key})
    return key
def submit_check(commit,summary=''):
    if not commit or not re.fullmatch(r'[0-9a-f]{40}',commit): raise GateRejected('submit','commit not full 40-hex','带结构化commit完整SHA')
    m=re.search(r'head:\s*([0-9a-f]{40})',summary or '')
    if m and m.group(1)!=commit: raise GateRejected('submit','summary head != commit','summary head须与commit一致')
    return True
def review_check(approver,implementer,verdict,commit):
    if approver==implementer: raise GateRejected('review','self-review forbidden','换审查席')
    if verdict=='approve': submit_check(commit)
    return True
def cancel_check(kind,reason):
    if kind=='review': raise GateRejected('cancel','review child must use cancel_review','走cancel_review')
    if not reason: raise GateRejected('cancel','missing reason','cancel须带reason')
    return True
def merge_check(approver,implementer,approved_sha,head_sha,ci_verified):
    if approver==implementer: raise GateRejected('merge','self-review forbidden','')
    if not approved_sha or not re.fullmatch(r'[0-9a-f]{40}',approved_sha): raise GateRejected('merge','approved sha not full','')
    if approved_sha!=head_sha: raise GateRejected('merge','stale approval sha mismatch','')
    if ci_verified is not True: raise GateRejected('merge','same-head CI not verified green (fail-closed)','服务端回查required checks')
    return True
def audit_event(actor,gate,task_id,verdict,reason,prev_hash=''):
    ev={'id':uuid.uuid4().hex,'ts':time.time(),'actor':actor,'gate':gate,'task_id':task_id,'verdict':verdict,'reason':reason,'prev_hash':prev_hash}
    ev['hash']=hashlib.sha256((prev_hash+json.dumps(ev,sort_keys=True,ensure_ascii=False)).encode()).hexdigest()
    return ev
def gate_enabled(config,now=None):
    if not config: return True
    if config.get('enabled',True): return True
    exp=config.get('expires_at')
    return bool(exp and (now or time.time())>=exp)  # expired off -> back on

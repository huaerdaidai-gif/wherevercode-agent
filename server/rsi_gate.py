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

import os, sqlite3
def _db(db_path):
    conn=sqlite3.connect(db_path,timeout=10); conn.execute("CREATE TABLE IF NOT EXISTS rsi_gate_audit(seq INTEGER PRIMARY KEY AUTOINCREMENT,id TEXT UNIQUE,ts REAL,actor TEXT,gate TEXT,task_id TEXT,verdict TEXT,reason TEXT,prev_hash TEXT,hash TEXT)")
    conn.execute("CREATE TABLE IF NOT EXISTS rsi_gate_config(project TEXT,gate TEXT,enabled INTEGER,expires_at REAL,updated_by TEXT,PRIMARY KEY(project,gate))")
    return conn
def audit_persist(db_path,actor,gate,task_id,verdict,reason):
    conn=_db(db_path)
    try:
        conn.execute("BEGIN IMMEDIATE")
        row=conn.execute("SELECT hash FROM rsi_gate_audit ORDER BY seq DESC LIMIT 1").fetchone()
        ev=audit_event(actor,gate,task_id,verdict,reason,row[0] if row else '')
        conn.execute("INSERT INTO rsi_gate_audit(id,ts,actor,gate,task_id,verdict,reason,prev_hash,hash) VALUES(?,?,?,?,?,?,?,?,?)",(ev['id'],ev['ts'],actor,gate,task_id,verdict,reason,ev['prev_hash'],ev['hash']))
        conn.commit(); return ev
    except Exception:
        conn.rollback(); raise
    finally: conn.close()
def verify_chain(db_path):
    conn=_db(db_path); prev=''
    for r in conn.execute("SELECT id,ts,actor,gate,task_id,verdict,reason,prev_hash,hash FROM rsi_gate_audit ORDER BY seq"):
        if r[7]!=prev: return False
        ev={'id':r[0],'ts':r[1],'actor':r[2],'gate':r[3],'task_id':r[4],'verdict':r[5],'reason':r[6],'prev_hash':r[7]}
        if hashlib.sha256((prev+json.dumps(ev,sort_keys=True,ensure_ascii=False)).encode()).hexdigest()!=r[8]: return False
        prev=r[8]
    conn.close(); return True
def set_gate(db_path,actor,is_owner,project,gate,enabled,confirm_ok,ttl=3600):
    if not is_owner: raise GateRejected('switch','only owner can toggle gate','',403)
    if not enabled and not confirm_ok: raise GateRejected('switch','confirm_token required to disable','',422)
    conn=_db(db_path); exp=time.time()+ttl if not enabled else None
    conn.execute("INSERT OR REPLACE INTO rsi_gate_config VALUES(?,?,?,?,?)",(project,gate,1 if enabled else 0,exp,actor)); conn.commit(); conn.close()
    audit_persist(db_path,actor,'switch',project,'on' if enabled else 'off',gate)
def is_dev_goal(goal,args):
    g=(goal or '')
    return bool(args.get('reviewer') or args.get('branch') or re.search(r'仓库|分支|commit|merge|APPROVE|feat/|fix/',g))
def ci_verified_github(repo,head_sha):
    """Fail-closed: no token/source -> False. Caller ci_verified never trusted."""
    token=os.environ.get('RSI_GITHUB_TOKEN')
    if not token or not repo or not head_sha: return False
    import urllib.request
    def get(path):
        req=urllib.request.Request(f'https://api.github.com{path}',headers={'Authorization':f'Bearer {token}','Accept':'application/vnd.github+json'})
        with urllib.request.urlopen(req,timeout=15) as r: return json.load(r)
    try:
        prot=get(f'/repos/{repo}/branches/main/protection')
        required=[c['context'] for c in prot.get('required_status_checks',{}).get('checks',[])]
        if not required: return False
        runs=get(f'/repos/{repo}/commits/{head_sha}/check-runs?per_page=100')['check_runs']
        latest={}
        for r in runs: latest[r['name']]=r
        return all(latest.get(c,{}).get('conclusion')=='success' for c in required)
    except Exception:
        return False

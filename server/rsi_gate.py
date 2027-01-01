"""RSI gate server module (Funk 2026-12-30, approved proposal rounds 1-4).

Server-side, default-on gate on the real write paths (dispatch / submit /
review / cancel / cancel_review / merge_check / switch). Seats cannot
bypass it by not calling a local wrapper: validation, the dispatch
idempotency key and the audit row are written in the SAME SQLite
transaction as the business state change (callers pass the Store
connection and commit/rollback as one unit). Rejections are audited in
their own transaction after the business transaction rolls back, so a
rejected attempt still leaves a row and no partial state.

Fail-closed rules: broken audit chain, missing CI source, empty
required-checks set, any GitHub API failure, HEAD drift and pack
mismatch all reject. Caller-supplied ``ci_verified`` is never trusted;
CI is re-checked server-side against Rulesets + classic branch
protection required contexts (with app_id), traditional commit
statuses and paginated check-runs (latest run per name+app).

The self-review ban and the audit write itself can never be switched
off. Other gates may be disabled by the owner only, per project+gate,
for a bounded TTL, with a one-time server-issued confirm_token; expiry
re-enables automatically.
"""
import hashlib
import json
import os
import re
import secrets
import sqlite3
import time
import uuid

SHA40 = re.compile(r"\b[0-9a-f]{40}\b")
FULL_SHA = re.compile(r"^[0-9a-f]{40}$")
BRANCH_RE = re.compile(r"\b((?:feat|fix|docs|chore|hotfix|release)/[\w./-]+)")
REPO_RE = re.compile(r"\b([\w.-]+/[\w.-]+)\b")
# Any of these structured/textual signals makes a dispatch a dev
# dispatch subject to the full field requirements. The gate itself
# (audit + canonical idempotency key) runs unconditionally on every
# work dispatch; omitting every dev signal gains nothing downstream,
# because submit/review/merge gates are unconditional for dev
# deliveries (branch/reviewer/commit present).
DEV_SIGNALS = ("仓库", "目标分支", "基线", "feat/", "fix/", "docs/",
               "chore/", "合 main", "合main", "送审")
NON_DISABLEABLE = frozenset({"review", "audit"})
GATES = ("dispatch", "submit", "review", "cancel", "merge", "switch")
CONFIRM_TTL = 300
SWITCH_TTL = 3600


class GateRejected(Exception):
    def __init__(self, gate, reason, hint="", status=422, extra=None):
        self.payload = {"ok": False, "error": "rsi_gate_rejected",
                        "gate": gate, "reason": reason, "hint": hint}
        if extra:
            self.payload.update(extra)
        self.gate = gate
        self.reason = reason
        self.status = status
        super().__init__(reason)


# ---------------------------------------------------------------- schema
_SCHEMA = """
CREATE TABLE IF NOT EXISTS rsi_gate_audit(
 seq INTEGER PRIMARY KEY AUTOINCREMENT, id TEXT UNIQUE, ts REAL,
 actor TEXT, gate TEXT, task_id TEXT, verdict TEXT, reason TEXT,
 request_id TEXT, idempotency_key TEXT, prev_hash TEXT, hash TEXT);
CREATE TABLE IF NOT EXISTS rsi_gate_config(
 project TEXT, gate TEXT, enabled INTEGER, expires_at REAL,
 updated_by TEXT, PRIMARY KEY(project, gate));
CREATE TABLE IF NOT EXISTS rsi_dispatch_keys(
 key TEXT PRIMARY KEY, task_id TEXT NOT NULL, project TEXT,
 created_at REAL NOT NULL);
CREATE TABLE IF NOT EXISTS rsi_confirm_tokens(
 token_hash TEXT PRIMARY KEY, owner_id TEXT NOT NULL, project TEXT,
 gate TEXT, action TEXT, expires_at REAL NOT NULL, used_at REAL);
"""


def ensure_schema(conn):
    # executescript implicitly commits any open transaction, which
    # would break same-transaction audit+state atomicity and fork the
    # hash chain under concurrency: only run it when tables are absent.
    have = {r[0] for r in conn.execute(
        "SELECT name FROM sqlite_master WHERE type='table'").fetchall()}
    if not {"rsi_gate_audit", "rsi_gate_config", "rsi_dispatch_keys",
            "rsi_confirm_tokens"} <= have:
        conn.executescript(_SCHEMA)
    cols = [r[1] for r in conn.execute(
        "PRAGMA table_info(rsi_gate_audit)").fetchall()]
    for col in ("request_id", "idempotency_key"):
        if col not in cols:
            conn.execute(
                f"ALTER TABLE rsi_gate_audit ADD COLUMN {col} TEXT")


def _db(db_path):
    conn = sqlite3.connect(db_path, timeout=10)
    conn.row_factory = sqlite3.Row
    ensure_schema(conn)
    return conn


# ---------------------------------------------------------------- audit
def _event_hash(ev):
    body = {k: ev[k] for k in
            ("id", "ts", "actor", "gate", "task_id", "verdict", "reason",
             "request_id", "idempotency_key", "prev_hash")}
    return hashlib.sha256(
        (ev["prev_hash"] + json.dumps(
            body, sort_keys=True, ensure_ascii=False)).encode()
    ).hexdigest()


def audit_append(conn, actor, gate, task_id, verdict, reason,
                 request_id=None, idempotency_key=None):
    """Append one hash-chained audit row. No commit: the caller owns
    the transaction, so audit + state change commit or roll back
    together. Raises on storage failure (fail-closed)."""
    ensure_schema(conn)
    row = conn.execute(
        "SELECT hash FROM rsi_gate_audit ORDER BY seq DESC LIMIT 1"
    ).fetchone()
    ev = {"id": uuid.uuid4().hex, "ts": time.time(), "actor": actor,
          "gate": gate, "task_id": task_id or "", "verdict": verdict,
          "reason": reason or "", "request_id": request_id or uuid.uuid4().hex,
          "idempotency_key": idempotency_key or "",
          "prev_hash": row[0] if row else ""}
    ev["hash"] = _event_hash(ev)
    conn.execute(
        "INSERT INTO rsi_gate_audit(id,ts,actor,gate,task_id,verdict,"
        "reason,request_id,idempotency_key,prev_hash,hash) "
        "VALUES(?,?,?,?,?,?,?,?,?,?,?)",
        (ev["id"], ev["ts"], actor, gate, ev["task_id"], verdict,
         ev["reason"], ev["request_id"], ev["idempotency_key"],
         ev["prev_hash"], ev["hash"]))
    return ev


def audit_persist(db_path, actor, gate, task_id, verdict, reason,
                  request_id=None, idempotency_key=None):
    conn = _db(db_path)
    try:
        conn.execute("BEGIN IMMEDIATE")
        ev = audit_append(conn, actor, gate, task_id, verdict, reason,
                          request_id, idempotency_key)
        conn.commit()
        return ev
    except BaseException:
        conn.rollback()
        raise
    finally:
        conn.close()


def verify_chain_conn(conn):
    ensure_schema(conn)
    prev = ""
    rows = conn.execute(
        "SELECT id,ts,actor,gate,task_id,verdict,reason,request_id,"
        "idempotency_key,prev_hash,hash FROM rsi_gate_audit ORDER BY seq"
    ).fetchall()
    for r in rows:
        ev = {"id": r[0], "ts": r[1], "actor": r[2], "gate": r[3],
              "task_id": r[4], "verdict": r[5], "reason": r[6],
              "request_id": r[7] or "", "idempotency_key": r[8] or "",
              "prev_hash": r[9]}
        # Legacy rows (pre request_id) hashed without those fields.
        legacy = r[7] is None and r[8] is None
        if legacy:
            body = {k: ev[k] for k in
                    ("id", "ts", "actor", "gate", "task_id", "verdict",
                     "reason", "prev_hash")}
            digest = hashlib.sha256(
                (prev + json.dumps(body, sort_keys=True,
                                   ensure_ascii=False)).encode()
            ).hexdigest()
        else:
            digest = _event_hash(ev)
        if r[9] != prev or digest != r[10]:
            return False
        prev = r[10]
    return True


def verify_chain(db_path):
    conn = _db(db_path)
    try:
        return verify_chain_conn(conn)
    finally:
        conn.close()


# ---------------------------------------------------------------- switch
def gate_enabled_conn(conn, project, gate, now=None):
    if gate in NON_DISABLEABLE:
        return True
    ensure_schema(conn)
    row = conn.execute(
        "SELECT enabled, expires_at FROM rsi_gate_config "
        "WHERE project=? AND gate=?", (project or "", gate)).fetchone()
    if row is None:
        return True
    if row[0]:
        return True
    exp = row[1]
    return bool(exp and (now or time.time()) >= exp)


def gate_enabled(config, now=None):
    if not config:
        return True
    if config.get("enabled", True):
        return True
    exp = config.get("expires_at")
    return bool(exp and (now or time.time()) >= exp)


def issue_confirm_token(conn, owner_id, project, gate, action="switch",
                        ttl=CONFIRM_TTL, now=None):
    """Server-issued one-time token bound to owner+project+gate+action.
    Only its hash is stored; the raw value is returned once."""
    ensure_schema(conn)
    raw = secrets.token_urlsafe(32)
    digest = hashlib.sha256(raw.encode()).hexdigest()
    conn.execute(
        "INSERT INTO rsi_confirm_tokens(token_hash,owner_id,project,gate,"
        "action,expires_at,used_at) VALUES(?,?,?,?,?,?,NULL)",
        (digest, owner_id, project or "", gate, action,
         (now or time.time()) + ttl))
    return raw


def _consume_confirm_token(conn, raw, owner_id, project, gate,
                           action="switch", now=None):
    if not raw or not isinstance(raw, str):
        return False
    digest = hashlib.sha256(raw.encode()).hexdigest()
    cur = conn.execute(
        "UPDATE rsi_confirm_tokens SET used_at=? WHERE token_hash=? "
        "AND owner_id=? AND project=? AND gate=? AND action=? "
        "AND used_at IS NULL AND expires_at>?",
        (now or time.time(), digest, owner_id, project or "", gate,
         action, now or time.time()))
    return cur.rowcount == 1


def set_gate_conn(conn, actor, is_owner, project, gate, enabled,
                  confirm_token=None, ttl=SWITCH_TTL, now=None):
    """Toggle one gate for one project. Owner identity is the caller's
    authenticated session scope (is_owner), re-checked by the platform
    handler; disabling additionally consumes a one-time confirm_token.
    Config + token consumption + audit are one transaction (caller
    commits)."""
    if gate not in GATES:
        raise GateRejected("switch", f"unknown gate {gate}", "", 422)
    if gate in NON_DISABLEABLE and not enabled:
        raise GateRejected("switch", f"gate {gate} cannot be disabled",
                           "自审拦截与审计为不可关紧急保护项", 403)
    if not is_owner:
        raise GateRejected("switch", "only owner can toggle gate", "", 403)
    ensure_schema(conn)
    if not enabled:
        if not _consume_confirm_token(conn, confirm_token, actor,
                                      project, gate, now=now):
            raise GateRejected(
                "switch", "confirm_token invalid/expired/replayed",
                "先经 rsi_gate_confirm_token 签发一次性令牌", 422)
    exp = (now or time.time()) + ttl if not enabled else None
    conn.execute(
        "INSERT OR REPLACE INTO rsi_gate_config VALUES(?,?,?,?,?)",
        (project or "", gate, 1 if enabled else 0, exp, actor))
    audit_append(conn, actor, "switch", project or "",
                 "on" if enabled else "off", gate)
    return {"ok": True, "project": project or "", "gate": gate,
            "enabled": bool(enabled), "expires_at": exp}


def set_gate(db_path, actor, is_owner, project, gate, enabled,
             confirm_ok, ttl=SWITCH_TTL):
    """Legacy path-based wrapper (tests/tools). confirm_ok here is a
    raw confirm_token value, not a boolean."""
    conn = _db(db_path)
    try:
        conn.execute("BEGIN IMMEDIATE")
        out = set_gate_conn(conn, actor, is_owner, project, gate, enabled,
                            confirm_token=confirm_ok, ttl=ttl)
        conn.commit()
        return out
    except BaseException:
        conn.rollback()
        raise
    finally:
        conn.close()


# ---------------------------------------------------------------- checks
REPO_ANCHORED_RE = re.compile(
    r"(?:\b(?:repo|repository)\b|仓库|仓)\s*[:：]?\s*[`'\"]?"
    r"([\w.-]+/[\w.-]+)", re.IGNORECASE)
# Path-like pairs in prose that are never a GitHub owner/name; a goal
# mentioning e.g. audit/protocol before the real repo must not have
# that pair extracted as the repo (compare then 404s).
NON_REPO_PAIRS = frozenset({"audit/protocol"})


def _repo_candidate(cand):
    return (cand and "/" in cand and cand not in NON_REPO_PAIRS
            and not cand.startswith(
                ("feat/", "fix/", "docs/", "chore/", "hotfix/",
                 "release/")))


def extract_dev_fields(goal):
    goal = goal or ""
    sha = SHA40.search(goal)
    branch = BRANCH_RE.search(goal)
    repo = None
    # Repo keyword anchored extraction first: prose pairs such as
    # audit/protocol appearing before the real repo are not the repo.
    for m in REPO_ANCHORED_RE.finditer(goal):
        if _repo_candidate(m.group(1)):
            repo = m.group(1)
            break
    if repo is None:
        for m in REPO_RE.finditer(goal):
            if _repo_candidate(m.group(1)):
                repo = m.group(1)
                break
    # Prefer the SHA explicitly labelled as baseline/main; the first
    # SHA in prose may be the branch head (e.g. continuation tickets
    # naming the current head before the baseline), which made the
    # pack gate compare head...head and reject with compare=[].
    labelled = None
    for m in SHA40.finditer(goal):
        ctx = goal[max(0, m.start() - 24):m.start()]
        if any(k in ctx for k in ("基线", "main", "baseline", "base")):
            labelled = m.group(0)
            break
    return {"repo": repo, "branch": branch.group(1) if branch else None,
            "base_sha": labelled or (sha.group(0) if sha else None)}


def is_dev_goal(goal, args=None):
    # Reviewer/branch alone are normal platform flow, not a dev
    # declaration. Strong textual signals (repo/branch/base SHA)
    # declare a dev dispatch; downstream submit/review/merge gates
    # are unconditional for dev deliveries, so omitting every signal
    # cannot smuggle a code delivery past them.
    g = goal or ""
    if any(s in g for s in DEV_SIGNALS):
        return True
    fields = extract_dev_fields(g)
    return bool(fields["base_sha"] or
                (fields["repo"] and fields["branch"]))


def canonical_dispatch_key(project, title, goal, assignee, reviewer):
    fields = extract_dev_fields(goal)
    # Canonical payload per acceptance: repo|branch|base_sha|title|
    # goal|acceptance (goal carries acceptance). Assignee/reviewer are
    # NOT distinguishing factors: swapping seats must not bypass
    # duplicate detection.
    canon = {"project": project or "", "title": (title or "").strip(),
             "goal": " ".join((goal or "").split()),
             "repo": fields["repo"] or "",
             "branch": fields["branch"] or "",
             "base_sha": fields["base_sha"] or ""}
    return hashlib.sha256(json.dumps(
        canon, sort_keys=True, ensure_ascii=False).encode()).hexdigest()


def dispatch_validate(goal, title, reviewer=None, branch_hint=None):
    """Unconditional gate entry. Returns (is_dev, fields). Dev
    dispatches must carry repo/branch/full base SHA/acceptance with
    blocker report_progress; missing any field rejects."""
    goal = goal or ""
    dev = is_dev_goal(goal, {"reviewer": reviewer,
                             "branch": branch_hint})
    fields = extract_dev_fields(goal)
    if branch_hint and not fields["branch"]:
        fields["branch"] = branch_hint
    if not dev:
        return False, fields
    if "report_progress" not in goal:
        raise GateRejected("dispatch",
                           "acceptance missing blocker report_progress",
                           "goal须含阻塞立刻report_progress")
    if not fields["base_sha"]:
        raise GateRejected("dispatch", "missing full 40-hex base_sha",
                           "goal须含完整40位基线SHA")
    if not fields["branch"]:
        raise GateRejected("dispatch", "missing target branch",
                           "goal须含目标分支名")
    if not fields["repo"]:
        raise GateRejected("dispatch", "missing repo",
                           "goal须含仓库 owner/name")
    if "验收" not in goal and "acceptance" not in goal.lower():
        raise GateRejected("dispatch", "missing acceptance",
                           "goal须含验收标准")
    return True, fields


def dispatch_check(goal, title, inflight_keys=(), done_keys=(),
                   reviewer=None):
    dev, _ = dispatch_validate(goal, title, reviewer=reviewer)
    key = canonical_dispatch_key("", title, goal, "", reviewer or "")
    if key in inflight_keys:
        raise GateRejected("dispatch", "duplicate inflight",
                           "复用已有单", 409, {"key": key})
    if key in done_keys:
        raise GateRejected("dispatch", "already done/merged",
                           "勿重复派", 409, {"key": key})
    return key


def claim_dispatch_key(conn, key, task_id, project):
    """Atomically claim the canonical dispatch key inside the create
    transaction. Returns existing task_id on duplicate (caller decides
    by that task's state), else None after inserting."""
    ensure_schema(conn)
    row = conn.execute(
        "SELECT task_id FROM rsi_dispatch_keys WHERE key=?",
        (key,)).fetchone()
    if row is not None:
        return row[0]
    conn.execute(
        "INSERT INTO rsi_dispatch_keys(key,task_id,project,created_at) "
        "VALUES(?,?,?,?)", (key, task_id, project or "", time.time()))
    return None


def submit_validate(commit, summary="", branch=None, reviewer=None,
                    goal=""):
    dev = bool(is_dev_goal(goal) or
               (branch and BRANCH_RE.match(branch)))
    if dev:
        if not commit or not FULL_SHA.match(commit):
            raise GateRejected("submit", "commit not full 40-hex",
                               "开发交付须带结构化commit完整SHA")
        decls = re.findall(r"head:", summary or "")
        heads = re.findall(r"head:\s*([0-9a-f]{40})(?![0-9a-fA-F])",
                           summary or "")
        if len(decls) != 1 or len(heads) != 1:
            raise GateRejected(
                "submit", "summary must carry exactly one head SHA",
                "summary须含恰一个 head: <40hex>")
        if heads[0] != commit:
            raise GateRejected("submit", "summary head != commit",
                               "summary head须与commit一致")
    return dev


def submit_check(commit, summary=""):
    return submit_validate(commit, summary, branch="feat/x")


def review_validate(approver, implementer, verdict, commit,
                    review_commit=None, pack_commit=None):
    if approver and implementer and approver == implementer:
        raise GateRejected("review", "self-review forbidden", "换审查席")
    if verdict == "approve":
        if not commit or not FULL_SHA.match(commit or ""):
            raise GateRejected("review", "approve not bound to full SHA",
                               "APPROVE须绑交付完整SHA")
        for label, other in (("review", review_commit),
                             ("pack", pack_commit)):
            if other and other != commit:
                raise GateRejected(
                    "review", f"{label} sha != delivery sha (stale)",
                    "固定头漂移，须新头新pack新审查轮")
    return True


def review_check(approver, implementer, verdict, commit):
    return review_validate(approver, implementer, verdict, commit)


def approved_head_task(conn, project, commit):
    """Task that already carries an APPROVE verdict for this exact
    head SHA in this project, or None. A head that already passed
    external review must never be sent for review again (Funk
    2026-12-31, after the same FFI head was reviewed twice via the
    original task and a carry-over task)."""
    if not commit or not FULL_SHA.match(commit):
        return None
    have = {r[0] for r in conn.execute(
        "SELECT name FROM sqlite_master WHERE type='table'").fetchall()}
    if "tasks" not in have:
        return None
    if project:
        row = conn.execute(
            "SELECT task_id FROM tasks WHERE project_id=? "
            "AND commit_sha=? AND verdict='approve' "
            "ORDER BY created_at LIMIT 1",
            (project, commit)).fetchone()
    else:
        row = conn.execute(
            "SELECT task_id FROM tasks WHERE commit_sha=? "
            "AND verdict='approve' ORDER BY created_at LIMIT 1",
            (commit,)).fetchone()
    return row[0] if row else None


def assert_head_not_approved(conn, project, commit):
    """Non-disableable review-integrity check (like the self-review
    ban): re-submitting an already-approved head for review is
    rejected 409, naming the task that holds the APPROVE."""
    existing = approved_head_task(conn, project, commit)
    if existing:
        raise GateRejected(
            "review", "duplicate review: head already approved",
            "同头已APPROVE，禁止重复送审；复用已批准结论",
            409, {"existing_task_id": existing, "commit": commit})
    return True


def cancel_validate(kind, reason):
    if not reason or not str(reason).strip():
        raise GateRejected("cancel", "missing reason",
                           "cancel须带reason")
    return True


def cancel_check(kind, reason):
    # Direct cancel of a review child is handled by the platform
    # orphan fix (parent requeued in the same transaction); the gate
    # requires a reason and audits it. cancel_review remains the
    # preferred path.
    return cancel_validate(kind, reason)


def merge_validate(approver, implementer, approved_sha, head_sha,
                   ci_verified):
    if approver and implementer and approver == implementer:
        raise GateRejected("merge", "self-review forbidden", "")
    if not approved_sha or not FULL_SHA.match(approved_sha):
        raise GateRejected("merge", "approved sha not full", "")
    if approved_sha != head_sha:
        raise GateRejected("merge", "stale approval sha mismatch", "")
    if ci_verified is not True:
        raise GateRejected(
            "merge", "same-head CI not verified green (fail-closed)",
            "服务端回查required checks")
    return True


def merge_check(approver, implementer, approved_sha, head_sha,
                ci_verified):
    return merge_validate(approver, implementer, approved_sha, head_sha,
                          ci_verified)


# ---------------------------------------------------------------- pack
def parse_pack_files(text):
    files = []
    for m in re.finditer(r"^diff --git a/(.+?) b/(.+?)$", text or "",
                         re.M):
        files.append(m.group(2))
    return files


def pack_digest(text):
    return hashlib.sha256((text or "").encode()).hexdigest()


def _norm_patch(patch):
    lines = [ln for ln in (patch or "").splitlines()
             if not ln.startswith("index ")]
    return "\n".join(lines)


def _section_patch(section):
    """Exact normalized patch of one diff section: hunk lines only,
    metadata (diff/index/---/+++/rename/binary headers) excluded."""
    lines = section.splitlines()
    out, in_hunk = [], False
    for ln in lines:
        if ln.startswith("@@"):
            in_hunk = True
        if in_hunk:
            out.append(ln)
    return "\n".join(out).strip()


def _valid_compare_files(files):
    """Strict structural check of a GitHub compare ``files`` value.

    Must be a list of dict file records, each with a non-empty string
    ``filename`` (unique); known optional fields, when present, must
    carry their expected types. Anything else is malformed and the
    caller fails closed instead of crashing pack attach."""
    if not isinstance(files, list):
        return False
    seen = set()
    for f in files:
        if not isinstance(f, dict):
            return False
        name = f.get("filename")
        if not isinstance(name, str) or not name or name in seen:
            return False
        seen.add(name)
        for key in ("sha", "status", "previous_filename", "patch",
                    "blob_url", "raw_url", "contents_url"):
            if key in f and not isinstance(f[key], str):
                return False
        if "previous_filename" in f and not f["previous_filename"]:
            return False
        for key in ("additions", "deletions", "changes"):
            if key in f and (not isinstance(f[key], int)
                             or isinstance(f[key], bool)
                             or f[key] < 0):
                return False
    return True


def verify_pack_against_compare(text, compare_files):
    """compare_files: GitHub compare API files list. File set and
    per-file patch content must EXACTLY match the pack (no substring
    containment: extra hunks/lines, truncation and duplicate sections
    reject). Rename binds previous_filename; binary/submodule entries
    without patch are bound by blob sha in the section."""
    if compare_files is None or not _valid_compare_files(compare_files):
        # Compare fetch failed (e.g. GitHub 404) or returned a
        # malformed files payload: fail closed with a gate
        # rejection, never crash the pack attach path.
        raise GateRejected("submit", "pack compare unavailable",
                           "compare回查失败，fail-closed拒绝")
    sections = [sec for sec in re.split(r"(?=^diff --git )", text or "",
                                        flags=re.M) if sec.strip()]
    by_name, headers = {}, {}
    for sec in sections:
        m = re.match(r"diff --git a/(.+?) b/(.+?)\n", sec)
        if not m:
            raise GateRejected("submit", "pack section header invalid",
                               "pack正文须为diff --git文件段")
        if m.group(2) in by_name:
            raise GateRejected(
                "submit", f"pack duplicate section: {m.group(2)}",
                "同一文件多段拒绝")
        by_name[m.group(2)] = sec
        headers[m.group(2)] = m.group(1)
    pack_files = list(by_name)
    if not pack_files:
        raise GateRejected("submit", "pack has no diff files",
                           "pack正文须以diff --git开头")
    cmp_names = [f.get("filename") for f in compare_files]
    if sorted(pack_files) != sorted(cmp_names):
        raise GateRejected(
            "submit", "pack file set != compare file set",
            f"pack={sorted(pack_files)} compare={sorted(cmp_names)}")
    for f in compare_files:
        name = f.get("filename")
        sec = by_name.get(name, "")
        prev = f.get("previous_filename")
        if prev and headers.get(name) != prev:
            raise GateRejected(
                "submit", f"pack rename source mismatch: {name}",
                f"expected a/{prev}")
        patch = f.get("patch")
        if patch:
            if _section_patch(sec) != _norm_patch(patch).strip():
                raise GateRejected(
                    "submit", f"pack patch mismatch: {name}",
                    "pack内容与compare真实patch须精确一致")
        else:
            sha = f.get("sha") or ""
            if not sha or sha[:7] not in sec:
                raise GateRejected(
                    "submit", f"pack blob binding missing: {name}",
                    "binary/submodule须以blob SHA绑定")
            if _section_patch(sec):
                raise GateRejected(
                    "submit", f"pack binary section has hunks: {name}",
                    "binary段不得附加未证明修改")
    return True


# ---------------------------------------------------------------- GitHub CI
def _github_fetch_factory():
    cred = os.environ.get("RSI_GATE_GITHUB_TOKEN") or os.environ.get(
        "GITHUB_TOKEN")
    if not cred:
        return None
    import urllib.request

    def fetch(path):
        req = urllib.request.Request(
            "https://api.github.com" + path,
            headers={"Authorization": "Bearer " + cred,
                     "Accept": "application/vnd.github+json",
                     "User-Agent": "wherevercode-rsi-gate"})
        with urllib.request.urlopen(req, timeout=15) as resp:
            return json.load(resp)
    return fetch


def required_contexts(repo, branch, fetch):
    """Union of Rulesets required status checks and classic branch
    protection. Returns {(context, app_id_or_None)}; raises on any
    API failure (caller fails closed)."""
    required = set()
    rules = fetch(f"/repos/{repo}/rules/branches/{branch}")
    for rule in rules or []:
        if rule.get("type") == "required_status_checks":
            params = rule.get("parameters") or {}
            for chk in params.get("required_status_checks") or []:
                ctx = chk.get("context")
                if ctx:
                    required.add((ctx, chk.get("integration_id")))
    try:
        prot = fetch(f"/repos/{repo}/branches/{branch}/protection")
    except Exception as exc:
        # 404 = no classic protection; rulesets may still apply.
        if getattr(exc, "code", None) != 404:
            raise
        prot = {}
    rsc = (prot or {}).get("required_status_checks") or {}
    for chk in rsc.get("checks") or []:
        ctx = chk.get("context")
        if ctx:
            app = chk.get("app_id")
            required.add((ctx, None if app in (None, -1) else app))
    for ctx in rsc.get("contexts") or []:
        if not any(c == ctx for c, _ in required):
            required.add((ctx, None))
    return required


def _paginated(fetch, path, key):
    items, page = [], 1
    while True:
        sep = "&" if "?" in path else "?"
        data = fetch(f"{path}{sep}per_page=100&page={page}")
        batch = data.get(key) if isinstance(data, dict) else data
        if batch is None:
            raise ValueError(f"missing {key} in {path}")
        items.extend(batch)
        if len(batch) < 100:
            return items
        page += 1
        if page > 50:
            raise ValueError("pagination too deep")


def ci_verified_github(repo, head_sha, branch="main", fetch=None):
    """Fail-closed server-side CI verification. Caller-supplied
    ci_verified is never an input here."""
    if not repo or not head_sha or not FULL_SHA.match(head_sha or ""):
        return False
    fetch = fetch or _github_fetch_factory()
    if fetch is None:
        return False
    try:
        required = required_contexts(repo, branch, fetch)
        if not required:
            return False
        runs = _paginated(
            fetch, f"/repos/{repo}/commits/{head_sha}/check-runs",
            "check_runs")
        statuses, page = [], 1
        while True:
            batch = fetch(f"/repos/{repo}/commits/{head_sha}/statuses"
                          f"?per_page=100&page={page}")
            if not isinstance(batch, list):
                return False
            statuses.extend(batch)
            if len(batch) < 100:
                break
            page += 1
            if page > 50:
                return False
        # Latest check-run per (name, app_id) by id (rerun = new id).
        latest = {}
        for run in runs:
            app = (run.get("app") or {}).get("id")
            k = (run.get("name"), app)
            if k not in latest or (run.get("id") or 0) > (
                    latest[k].get("id") or 0):
                latest[k] = run
        latest_status = {}
        for st in statuses:
            ctx = st.get("context")
            if ctx not in latest_status or (st.get("id") or 0) > (
                    latest_status[ctx].get("id") or 0):
                latest_status[ctx] = st
        for ctx, app_id in required:
            candidates = [r for (name, app), r in latest.items()
                          if name == ctx
                          and (app_id is None or app == app_id)]
            status = latest_status.get(ctx)
            if candidates:
                if app_id is None and len(
                        {(r.get("app") or {}).get("id")
                         for r in candidates}) > 1:
                    return False  # ambiguous source
                run = max(candidates, key=lambda r: r.get("id") or 0)
                if run.get("status") != "completed" or \
                        run.get("conclusion") != "success":
                    return False
                if status is not None and status.get("state") != "success":
                    return False
            elif status is not None:
                if status.get("state") != "success":
                    return False
            else:
                return False
        return True
    except Exception:
        return False


def branch_head_github(repo, branch, fetch=None):
    fetch = fetch or _github_fetch_factory()
    if fetch is None or not repo or not branch:
        return None
    try:
        data = fetch(f"/repos/{repo}/branches/{branch}")
        return (data.get("commit") or {}).get("sha")
    except Exception:
        return None


def compare_files_github(repo, base, head, fetch=None):
    fetch = fetch or _github_fetch_factory()
    if fetch is None or not repo or not base or not head:
        return None
    try:
        data = fetch(f"/repos/{repo}/compare/{base}...{head}")
    except Exception:
        # Any GitHub failure (404 wrong repo, network, auth) returns
        # None; the caller fails closed with GateRejected instead of
        # crashing pack attach on an uncaught exception.
        return None
    if not isinstance(data, dict):
        return None
    files = data.get("files")
    # Missing/malformed files (string, object, non-dict elements,
    # wrong field types) fails closed as None -> GateRejected in
    # the verifier, never an uncaught crash in pack attach.
    if not _valid_compare_files(files):
        return None
    return files


def github_configured():
    return bool(os.environ.get("RSI_GATE_GITHUB_TOKEN")
                or os.environ.get("GITHUB_TOKEN"))


def github_required():
    return os.environ.get("RSI_GATE_REQUIRE_GITHUB") == "1"


# ---------------------------------------------------------------- merge entry
def merge_check_entry(conn, actor, project, repo, branch, approver,
                      implementer, approved_sha, head_sha, fetch=None,
                      request_id=None):
    """Platform merge_check entry: server-side CI re-verification +
    audit. Raises GateRejected (audited) or returns ok payload.
    Caller commits the audit row with its transaction."""
    ensure_schema(conn)
    if not gate_enabled_conn(conn, project, "merge"):
        audit_append(conn, actor, "merge", head_sha or "", "gate_off",
                     "merge gate disabled by owner", request_id)
        return {"ok": True, "gate_off": True}
    try:
        merge_validate(approver, implementer, approved_sha, head_sha,
                       True)
        verified = ci_verified_github(repo, head_sha, branch or "main",
                                      fetch=fetch)
        if verified is not True:
            raise GateRejected(
                "merge",
                "same-head CI not verified green (fail-closed)",
                "服务端回查required checks")
    except GateRejected as exc:
        audit_append(conn, actor, "merge", head_sha or "", "reject",
                     exc.reason, request_id)
        raise
    audit_append(conn, actor, "merge", head_sha, "pass",
                 f"repo={repo} branch={branch}", request_id)
    return {"ok": True, "repo": repo, "branch": branch,
            "head_sha": head_sha, "ci_verified": True}


__all__ = [n for n in dir() if not n.startswith("_")]

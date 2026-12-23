#!/usr/bin/env python3
"""Offline tests for ci_queue_watch.evaluate (no network).

Run: python3 scripts/test_ci_queue_watch.py
Fixtures mirror the real 2026-12-23 05:18-05:44 CST incident shapes:
two serial main iOS runs, substantive macOS jobs queued behind
concurrency, skipped jobs on a docs-only branch head.
"""
import os
import sys
from datetime import datetime, timezone

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from ci_queue_watch import evaluate, is_substantive

NOW = datetime(2026, 12, 23, 5, 44, 57, tzinfo=timezone.utc)  # 05:44 CST


def run(rid, path, branch, sha, status, created, name="iOS"):
    return {"id": rid, "path": path, "head_branch": branch,
            "head_sha": sha, "status": status, "created_at": created,
            "name": name}


def job(name, status, started, conclusion=None, created=None):
    # Real API shape: queued job started_at is null until it starts;
    # created_at is when it entered the queue.
    return {"name": name, "status": status, "started_at": started,
            "created_at": created if created is not None else started,
            "conclusion": conclusion}


IOS = ".github/workflows/ios.yml"
failures = []


def check(label, cond):
    print(("PASS " if cond else "FAIL ") + label)
    if not cond:
        failures.append(label)


# substantive classification
check("xcode job substantive", is_substantive("iOS Xcode Build & Simulator Tests"))
check("spm job substantive", is_substantive("iOS Pure Logic SPM Tests (No Simulator)"))
check("detect not substantive", not is_substantive("Detect iOS Changes"))
check("gate not substantive", not is_substantive("iOS Gate (Build & Unit Tests)"))
check("non-blocking not substantive",
      not is_substantive("iOS Simulator Smoke Capture (Non-blocking)"))
check("upload not substantive", not is_substantive("iOS Upload Unsigned IPA (after gate)"))
check("package substantive", is_substantive("iOS Package Unsigned IPA"))

# 1. Real main run 51172474643 shape: substantive queued since 21:34:21Z,
#    now 05:44:57 CST == 21:44:57Z previous day -> queued ~636 s.
items = [{"run": run(51172474643, IOS, "main", "26537294" + "0" * 32,
                     "queued", "2026-12-22T21:18:45Z"),
          "jobs": [job("Detect iOS Changes", "completed",
                       "2026-12-22T21:34:12Z", "success"),
                   job("iOS Xcode Build & Simulator Tests", "queued",
                       None, created="2026-12-22T21:34:21Z"),
                   job("iOS Simulator Smoke Capture (Non-blocking)",
                       "queued", "2026-12-22T21:34:06Z")]}]
now = datetime(2026, 12, 22, 21, 44, 57, tzinfo=timezone.utc)
f = evaluate(items, {"main": "26537294" + "0" * 32}, now)
check("ios queued 5m fires once (non-blocking ignored)",
      len(f) == 1 and f[0]["rule"] == "ios_queued_5m")
check("queued age ~636s", abs(f[0]["queued_age_s"] - 636) < 2)
check("mac instruction carries exact sha",
      f[0]["mac"]["head_sha"].startswith("26537294"))

# 2. Queued only 3 minutes -> no finding.
items[0]["jobs"][1]["created_at"] = "2026-12-22T21:42:00Z"
check("queued 3m no finding",
      evaluate(items, {"main": "26537294" + "0" * 32}, now) == [])

# 3. Concurrency-pending run: no substantive jobs yet, run queued 10 min.
items = [{"run": run(1, IOS, "main", "a" * 40, "queued",
                     "2026-12-22T21:34:57Z"),
          "jobs": [job("Detect iOS Changes", "queued",
                       "2026-12-22T21:34:57Z")]}]
f = evaluate(items, {"main": "a" * 40}, now)
check("run-level queued 5m fires",
      len(f) == 1 and f[0]["rule"] == "ios_run_queued_5m")

# 4. Running 25 min -> cancel candidate; running 10 min -> none.
items = [{"run": run(2, IOS, "fix/x", "b" * 40, "in_progress",
                     "2026-12-22T21:15:00Z"),
          "jobs": [job("iOS Xcode Build & Simulator Tests", "in_progress",
                       "2026-12-22T21:19:57Z")]}]
f = evaluate(items, {"fix/x": "b" * 40}, now)
check("running 25m cancel candidate",
      len(f) == 1 and f[0]["rule"] == "ios_running_20m_cancel"
      and f[0]["cancel"] is True)
items[0]["jobs"][0]["started_at"] = "2026-12-22T21:34:57Z"
check("running 10m no finding",
      evaluate(items, {"fix/x": "b" * 40}, now) == [])

# 5. Non-iOS long run (signed candidate, 45-min timeout) -> report-only:
#    no 20-min cancel finding.
items = [{"run": run(3, ".github/workflows/android-signed.yml", "main",
                     "c" * 40, "in_progress", "2026-12-22T21:00:00Z",
                     name="Android maintainer-signed candidate"),
          "jobs": [job("signed-candidate", "in_progress",
                       "2026-12-22T21:05:00Z")]}]
check("non-ios long run not cancelled",
      evaluate(items, {"main": "c" * 40}, now) == [])

# 6. Superseded branch run: older sha, newer run, branch head moved.
old = {"run": run(10, IOS, "fix/y", "d" * 40, "queued",
                  "2026-12-22T21:40:00Z"),
       "jobs": [job("iOS Xcode Build & Simulator Tests", "queued",
                    None, created="2026-12-22T21:43:00Z")]}
new = {"run": run(11, IOS, "fix/y", "e" * 40, "queued",
                  "2026-12-22T21:43:30Z"),
       "jobs": [job("iOS Xcode Build & Simulator Tests", "queued",
                    None, created="2026-12-22T21:44:00Z")]}
f = evaluate([old, new], {"fix/y": "e" * 40}, now)
check("superseded branch run cancel candidate",
      len(f) == 1 and f[0]["rule"] == "superseded_cancel"
      and f[0]["run_id"] == 10)

# 7. Same shape on main -> report only, never auto-cancel.
old["run"]["head_branch"] = new["run"]["head_branch"] = "main"
f = evaluate([old, new], {"main": "e" * 40}, now)
check("superseded main report only",
      len(f) == 1 and f[0]["rule"] == "superseded_main_report_only"
      and f[0]["cancel"] is False)

# 8. Branch head lookup failed -> report only.
old["run"]["head_branch"] = new["run"]["head_branch"] = "fix/y"
f = evaluate([old, new], {"fix/y": None}, now)
check("superseded unconfirmed report only",
      len(f) == 1
      and f[0]["rule"] == "superseded_unconfirmed_report_only")

# 9. Skipped substantive jobs (docs-only head) -> no findings, and a
#    skipped job is never treated as a pass that suppresses rule 1b
#    for a still-queued run... completed runs are not fed in at all;
#    here a queued run whose only substantive job is skipped must not
#    fire the job-level rule.
items = [{"run": run(20, IOS, "fix/docs", "f" * 40, "queued",
                     "2026-12-22T21:44:00Z"),
          "jobs": [job("iOS Xcode Build & Simulator Tests", "completed",
                       "2026-12-22T21:44:10Z", "skipped")]}]
check("skipped job no finding",
      evaluate(items, {"fix/docs": "f" * 40}, now) == [])

# 10. Real queued shape regression (GPT blocker): started_at=null,
#     created_at 10 min ago -> must fire (old code read started_at).
items = [{"run": run(30, IOS, "fix/z", "a" * 40, "in_progress",
                     "2026-12-22T21:30:00Z"),
          "jobs": [job("Detect iOS Changes", "completed",
                       "2026-12-22T21:30:10Z", "success",
                       created="2026-12-22T21:30:00Z"),
                   job("iOS Xcode Build & Simulator Tests", "queued",
                       None, created="2026-12-22T21:34:57Z")]}]
f = evaluate(items, {"fix/z": "a" * 40}, now)
check("queued started_at=null fires via created_at",
      len(f) == 1 and f[0]["rule"] == "ios_queued_5m"
      and abs(f[0]["queued_age_s"] - 600) < 2
      and f[0]["queue_anchor"] == "2026-12-22T21:34:57Z")
# Job created fresh (needs just finished) though run is old -> no fire.
items[0]["jobs"][1]["created_at"] = "2026-12-22T21:43:57Z"
check("queued job created 1m ago no finding",
      evaluate(items, {"fix/z": "a" * 40}, now) == [])
# No job timestamps at all -> run created_at fallback fires.
items[0]["jobs"][1]["created_at"] = None
f = evaluate(items, {"fix/z": "a" * 40}, now)
check("queued no job ts falls back to run created_at",
      len(f) == 1 and f[0]["rule"] == "ios_queued_5m")

# 11. Superseded by an already-completed newer run (history).
old = {"run": run(40, IOS, "fix/w", "d" * 40, "queued",
                  "2026-12-22T21:40:00Z"),
       "jobs": [job("iOS Xcode Build & Simulator Tests", "queued",
                    None, created="2026-12-22T21:44:00Z")]}
done_new = run(41, IOS, "fix/w", "e" * 40, "completed",
               "2026-12-22T21:43:30Z")
check("superseded needs history (active only misses)",
      evaluate([old], {"fix/w": "e" * 40}, now) == [])
f = evaluate([old], {"fix/w": "e" * 40}, now, history_runs=[done_new])
check("superseded by completed newer run cancel candidate",
      len(f) == 1 and f[0]["rule"] == "superseded_cancel"
      and f[0]["newer_run_id"] == 41 and f[0]["cancel"] is True)
# History from another workflow/branch must not prove superseded.
other = run(42, ".github/workflows/android.yml", "fix/w", "e" * 40,
            "completed", "2026-12-22T21:43:30Z", name="Android CI")
check("other-workflow history does not supersede",
      evaluate([old], {"fix/w": "e" * 40}, now,
               history_runs=[other]) == [])

# 12. Host loop: notify + dedup state + history diagnostic (GPT round3)
import tempfile, os
from ci_queue_watch import run_once
class FakeGH:
    repo="x/y"
    def active_runs_with_jobs(self): return [{"run":run(50,IOS,"fix/q","a"*40,"in_progress","2026-12-22T21:30:00Z"),"jobs":[job("iOS Xcode Build & Simulator Tests","queued",None,created="2026-12-22T21:34:57Z")]}]
    def branch_head(self,b): return "a"*40
    def history_runs(self,b): raise RuntimeError("boom")
    def cancel_run(self,i): return 202
with tempfile.TemporaryDirectory() as d:
    state=os.path.join(d,"s.json"); notes=os.path.join(d,"n.jsonl")
    r1=run_once(FakeGH(),now=now,notify_cmd="cat >> "+notes,state_path=state)
    r2=run_once(FakeGH(),now=now,notify_cmd="cat >> "+notes,state_path=state)
    check("history failure diagnostic not silent", any(f["rule"]=="superseded_unknown" for f in r1["findings"]))
    check("notify deduped second cycle", all(f.get("notify_result")=="deduped" for f in r2["findings"]))
    check("notify delivered once per finding", open(notes).read().count("dedup_key")==2)

# 13. Failed cancel must not dedup: retry next cycle (403 token case).
class FailGH(FakeGH):
    def history_runs(self,b): return []
    def active_runs_with_jobs(self): return [{"run":run(60,IOS,"fix/q","a"*40,"in_progress","2026-12-22T21:20:00Z"),"jobs":[job("iOS Xcode Build & Simulator Tests","in_progress","2026-12-22T21:20:00Z",created="2026-12-22T21:20:00Z")]}]
    def cancel_run(self,i): raise RuntimeError("HTTP 403")
with tempfile.TemporaryDirectory() as d:
    state=os.path.join(d,"s.json")
    r1=run_once(FailGH(),apply=True,now=now,state_path=state)
    r2=run_once(FailGH(),apply=True,now=now,state_path=state)
    check("failed cancel recorded verbatim", "CANCEL FAILED" in r1["findings"][0]["cancel_result"])
    check("failed cancel backoff deduped", r2["findings"][0].get("notify_result")=="deduped")
    from datetime import timedelta
    r3=run_once(FailGH(),apply=True,now=now+timedelta(seconds=901),state_path=state)
    check("failed cancel retries after backoff", "CANCEL FAILED" in r3["findings"][0]["cancel_result"])


# 14. dry-run / no-notifier observations are "reported", never "done"
# (ChatGPT blocker on 3eb95cad): switching to --apply or gaining a
# notifier afterwards must still execute the real cancel + notification
# instead of being swallowed by dedupe.
import json as _json
class CancelGH(FakeGH):
    def __init__(self): self.cancels=0
    def history_runs(self,b): return []
    def active_runs_with_jobs(self): return [{"run":run(70,IOS,"fix/q","a"*40,"in_progress","2026-12-22T21:20:00Z"),"jobs":[job("iOS Xcode Build & Simulator Tests","in_progress","2026-12-22T21:20:00Z",created="2026-12-22T21:20:00Z")]}]
    def cancel_run(self,i): self.cancels+=1; return 202
def state_of(path):
    return list(_json.load(open(path)).values())[0]
with tempfile.TemporaryDirectory() as d:
    state=os.path.join(d,"s.json"); notes=os.path.join(d,"n.jsonl"); gh=CancelGH()
    r1=run_once(gh,now=now,notify_cmd="cat >> "+notes,state_path=state)
    check("dry-run cancel finding is reported not done",
          r1["findings"][0]["state_status"]=="reported"
          and state_of(state)["status"]=="reported" and gh.cancels==0)
    r2=run_once(gh,now=now,notify_cmd="cat >> "+notes,state_path=state)
    check("identical dry-run cycle deduped, no notify spam",
          r2["findings"][0].get("notify_result")=="deduped"
          and open(notes).read().count("dedup_key")==1)
    r3=run_once(gh,apply=True,now=now,notify_cmd="cat >> "+notes,state_path=state)
    check("dry-run then apply really cancels and re-notifies",
          gh.cancels==1 and "cancel requested" in r3["findings"][0]["cancel_result"]
          and open(notes).read().count("dedup_key")==2
          and state_of(state)["status"]=="done")
    r4=run_once(gh,apply=True,now=now,notify_cmd="cat >> "+notes,state_path=state)
    check("done is terminal dedupe",
          r4["findings"][0].get("notify_result")=="deduped" and gh.cancels==1)
with tempfile.TemporaryDirectory() as d:
    state=os.path.join(d,"s.json"); notes=os.path.join(d,"n.jsonl"); gh=CancelGH()
    r1=run_once(gh,apply=True,now=now,state_path=state)
    check("apply without notifier is reported not done",
          gh.cancels==1 and r1["findings"][0]["state_status"]=="reported"
          and r1["findings"][0]["notify_result"].startswith("NOT_SENT"))
    r2=run_once(gh,apply=True,now=now,state_path=state)
    check("no-notifier repeat deduped, no re-cancel",
          r2["findings"][0].get("notify_result")=="deduped" and gh.cancels==1)
    r3=run_once(gh,apply=True,now=now,notify_cmd="cat >> "+notes,state_path=state)
    check("notifier added later delivers without re-cancel",
          gh.cancels==1
          and r3["findings"][0]["cancel_result"].startswith("already cancelled")
          and open(notes).read().count("dedup_key")==1
          and state_of(state)["status"]=="done")
with tempfile.TemporaryDirectory() as d:
    # Notify failure after a real cancel: retry after backoff must
    # deliver the notification without cancelling a second time.
    state=os.path.join(d,"s.json"); notes=os.path.join(d,"n.jsonl"); gh=CancelGH()
    r1=run_once(gh,apply=True,now=now,notify_cmd="exit 3",state_path=state)
    check("failed notify is failed not done",
          gh.cancels==1 and state_of(state)["status"]=="failed")
    r2=run_once(gh,apply=True,now=now+timedelta(seconds=901),
                notify_cmd="cat >> "+notes,state_path=state)
    check("notify retry after backoff, still one cancel",
          gh.cancels==1 and open(notes).read().count("dedup_key")==1
          and state_of(state)["status"]=="done")


# 15. Mac build subprocess non-zero -> failed + 15-min backoff, never
# "reported" with an immediate re-trigger next cycle (continuation
# task 279bbbe5 blocker 1). After backoff it retries; a later success
# completes the finding.
with tempfile.TemporaryDirectory() as d:
    state=os.path.join(d,"s.json"); notes=os.path.join(d,"n.jsonl")
    runs=os.path.join(d,"mac-runs")
    bad="echo run >> %s; exit 7" % runs
    kw=dict(apply=True,execute_mac_build=True,notify_cmd="cat >> "+notes,
            state_path=state)
    r1=run_once(FakeGH(),now=now,mac_build_cmd=bad,**kw)
    f1=[f for f in r1["findings"] if f["rule"]=="ios_queued_5m"][0]
    check("mac non-zero is failed not reported",
          f1["state_status"]=="failed"
          and f1["mac_build_result"]["exit_code"]==7)
    r2=run_once(FakeGH(),now=now,mac_build_cmd=bad,**kw)
    f2=[f for f in r2["findings"] if f["rule"]=="ios_queued_5m"][0]
    check("mac failure backoff: no immediate re-trigger",
          f2.get("notify_result")=="deduped"
          and open(runs).read().count("run")==1)
    r3=run_once(FakeGH(),now=now+timedelta(seconds=901),
                mac_build_cmd=bad,**kw)
    check("mac failure retries after backoff",
          open(runs).read().count("run")==2
          and [f for f in r3["findings"]
               if f["rule"]=="ios_queued_5m"][0]["state_status"]=="failed")
    r4=run_once(FakeGH(),now=now+timedelta(seconds=1802),
                mac_build_cmd="true",**kw)
    f4=[f for f in r4["findings"] if f["rule"]=="ios_queued_5m"][0]
    check("mac success after backoff completes",
          f4["state_status"]=="done"
          and f4["mac_build_result"]["exit_code"]==0)
with tempfile.TemporaryDirectory() as d:
    # Bad template / timeout class: exception is failed, not a crash.
    state=os.path.join(d,"s.json")
    r1=run_once(FakeGH(),apply=True,execute_mac_build=True,
                mac_build_cmd="build {bogus}",now=now,state_path=state)
    f1=[f for f in r1["findings"] if f["rule"]=="ios_queued_5m"][0]
    check("mac command exception is failed with verbatim error",
          f1["state_status"]=="failed"
          and "MAC BUILD FAILED" in f1["mac_build_result"]["error"])

# 16. Channel notify interface (blocker 2): payload shape, env builder
# missing-name error, delivery, and failure -> failed/backoff/retry
# without repeating a completed cancel.
from ci_queue_watch import (channel_notifier_from_env,
                            channel_notify_text, post_channel_notify)
import io as _io
captured={}
class FakeResp:
    status=201
    def read(self): return b'{"id":"post-1"}'
    def __enter__(self): return self
    def __exit__(self,*a): return False
def fake_opener(req,timeout=None):
    captured["url"]=req.full_url
    captured["auth"]=req.headers.get("Authorization")
    captured["body"]=_json.loads(req.data.decode("utf-8"))
    return FakeResp()
finding={"rule":"ios_queued_5m","run_id":50,"branch":"fix/q",
         "head_sha":"a"*40,"mode":"apply","dedup_key":"k1",
         "mac":{"instruction":"verify on Mac","commands":["xcodebuild"]},
         "mac_build_result":"NOT_RUN"}
out=post_channel_notify(finding,"https://example.invalid/post","tok",
                        "chan-1",mentions=["muse"],opener=fake_opener)
check("channel notify posts text+mentions+idempotency key",
      "HTTP 201" in out and captured["body"]["channel_id"]=="chan-1"
      and captured["body"]["mentions"]==["muse"]
      and captured["body"]["idempotency_key"]=="ci-watch-k1"
      and "ios_queued_5m" in captured["body"]["text"]
      and "xcodebuild" in captured["body"]["text"])
check("channel notify text carries sha and dedup key",
      "a"*40 in channel_notify_text(finding)
      and "k1" in channel_notify_text(finding))
try:
    channel_notifier_from_env({})
    check("channel env missing names reported", False)
except ValueError as err:
    check("channel env missing names reported",
          "CI_WATCH_CHANNEL_URL" in str(err)
          and "CI_WATCH_CHANNEL_TOKEN" in str(err))
with tempfile.TemporaryDirectory() as d:
    state=os.path.join(d,"s.json"); gh=CancelGH(); posts=[]
    def flaky(f):
        if not posts:
            posts.append("fail"); raise RuntimeError("HTTP 403")
        posts.append(f["dedup_key"]); return "channel notify HTTP 201"
    r1=run_once(gh,apply=True,now=now,notify_channel=flaky,
                state_path=state)
    check("channel notify failure is failed, cancel kept",
          gh.cancels==1 and state_of(state)["status"]=="failed"
          and "NOTIFY FAILED" in r1["findings"][0]["notify_result"])
    r2=run_once(gh,apply=True,now=now,notify_channel=flaky,
                state_path=state)
    check("channel notify failure backoff deduped",
          r2["findings"][0].get("notify_result")=="deduped"
          and len(posts)==1)
    r3=run_once(gh,apply=True,now=now+timedelta(seconds=901),
                notify_channel=flaky,state_path=state)
    check("channel notify retry after backoff, still one cancel",
          gh.cancels==1 and len(posts)==2
          and state_of(state)["status"]=="done")


print("FAILURES:", failures if failures else "none")
sys.exit(1 if failures else 0)
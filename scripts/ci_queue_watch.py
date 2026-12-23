#!/usr/bin/env python3
"""CI queue watchdog for wherevercode-agent (queue 5 min / run 20 min rules).

Rules enforced (owner rulings, see AGENTS.md):
  1. iOS substantive job queued >= 5 minutes  -> trigger a Mac local build
     verification for that exact head SHA and report it. The cloud run is
     NOT cancelled by this rule; the Mac build is the verification path
     while the macOS runner queue is stuck.
  2. iOS substantive job running >= 20 minutes -> cancel the run and record
     it. (Other workflows legitimately run longer -- signed candidate
     45 min, emulator acceptance 60 min -- so they are report-only here.)
  3. Superseded run: same workflow + same branch, an older queued/running
     run whose head SHA is no longer the branch head and a newer run for
     that branch+workflow exists -> cancel candidate. Runs on `main` or
     tags are NEVER auto-cancelled (the workflows deliberately set
     cancel-in-progress=false there); they are reported only, because a
     human may be waiting on that exact main head's artifacts.

Safety defaults:
  * Dry-run is the default. Nothing is cancelled and no Mac command is
    executed unless --apply is given (and, for the Mac build, also
    --execute-mac-build with an explicit --mac-build-cmd template).
  * A cancel is only attempted when the evidence above is complete:
    branch head re-read live, newer run present, SHA mismatch confirmed.
    Any lookup failure downgrades that run to report-only.
  * Skipped/cancelled jobs are never counted as substantive passes; they
    are simply not substantive jobs in flight.
  * Dedup state (--state): "done" is written only when, in --apply mode,
    the cancel really happened, the Mac build really ran (when the
    finding carries that instruction) and the notification was really
    delivered. A dry-run or no-notifier cycle records "reported" instead,
    so switching to --apply or adding a notifier later still executes the
    real cancel/notification; "failed" retries after a 15-minute backoff
    without repeating steps that already succeeded.
  * Auth: reads work unauthenticated on this public repo (rate-limited).
    Cancelling needs a token with Actions write permission in GH_TOKEN or
    GITHUB_TOKEN. If the API rejects the cancel (e.g. 403), the failure is
    reported verbatim -- this script never pretends a cancel happened.

Usage:
  python3 scripts/ci_queue_watch.py                 # read-only report
  python3 scripts/ci_queue_watch.py --json          # machine-readable
  python3 scripts/ci_queue_watch.py --watch 120     # re-check every 120 s
  python3 scripts/ci_queue_watch.py --apply         # really cancel rule 2/3
  python3 scripts/ci_queue_watch.py --record watch.jsonl

Exit codes: 0 = nothing needs action, 2 = action needed/taken,
            1 = the check itself failed (API unreachable etc.).
"""

import argparse
import json
import os
import re
import subprocess
import sys
import time
import urllib.error
import urllib.parse
import urllib.request
from datetime import datetime, timezone

REPO = "huaerdaidai-gif/wherevercode-agent"
API = "https://api.github.com"
IOS_WORKFLOW_PATH = ".github/workflows/ios.yml"
QUEUE_LIMIT_S = 5 * 60
RUN_LIMIT_S = 20 * 60

# Job-name fragments that are not substantive verification work: change
# detection, summary gates, artifact upload, and explicitly non-blocking
# capture/discovery jobs. Everything else counts as substantive.
NON_SUBSTANTIVE_MARKERS = (
    "detect ",
    " gate",
    "gate (",
    "upload ",
    "(non-blocking)",
)


def is_substantive(job_name):
    name = (job_name or "").strip().lower()
    if not name:
        return False
    return not any(marker in name for marker in NON_SUBSTANTIVE_MARKERS)


def parse_ts(value):
    if not value:
        return None
    return datetime.strptime(value, "%Y-%m-%dT%H:%M:%SZ").replace(
        tzinfo=timezone.utc
    )


def age_s(now, value):
    ts = parse_ts(value)
    if ts is None:
        return None
    return max(0.0, (now - ts).total_seconds())


def mac_build_instruction(run):
    """Explicit, copy-pasteable Mac local-build verification instruction.

    The watchdog does not invent a remote-exec path: whoever operates the
    Mac (human or the agent session that owns the Mac route) runs this for
    the exact SHA and reports the result. DEVELOPER_DIR matches the
    documented Mac toolchain location (Xcode 15.2 in /Applications).
    """
    sha = run["head_sha"]
    return {
        "action": "mac_local_build",
        "run_id": run["id"],
        "branch": run.get("head_branch"),
        "head_sha": sha,
        "instruction": (
            "iOS cloud job queued >=5 min: verify this head on the Mac "
            "locally and report the result; do not wait for the cloud "
            "queue and do not claim the cloud run passed."
        ),
        "commands": [
            "git fetch origin && git checkout %s" % sha,
            "DEVELOPER_DIR=/Applications/Xcode.app/Contents/Developer "
            "xcodebuild -project ios/WhereverCodeAgent.xcodeproj "
            "-scheme WhereverCodeAgent -destination "
            "'generic/platform=iOS Simulator' build",
        ],
        "note": (
            "Scheme name is the one documented in ios/README.md; if the Mac "
            "route is blocked by a safety gate "
            "or the machine is unavailable, report that verbatim instead "
            "of claiming a local build ran."
        ),
    }


def evaluate(runs_with_jobs, branch_heads, now, history_runs=()):
    """Pure decision logic. Returns a list of finding dicts.

    runs_with_jobs: [{run: {...}, jobs: [{...}, ...]}, ...] for runs in
    queued/waiting/pending/in_progress.
    branch_heads: {branch_name: head_sha or None if lookup failed}.
    history_runs: recent run dicts for the same branches in ANY status
    (incl. completed), so a newer already-finished run still proves an
    older active run superseded.
    """
    findings = []

    # Newest run per (workflow path, branch) for superseded detection,
    # over active + history (a completed newer run counts).
    newest = {}
    for run in [i["run"] for i in runs_with_jobs] + list(history_runs):
        key = (run.get("path"), run.get("head_branch"))
        created = run.get("created_at") or ""
        if key not in newest or created > (newest[key].get("created_at") or ""):
            newest[key] = run

    for item in runs_with_jobs:
        run = item["run"]
        jobs = item.get("jobs") or []
        substantive = [j for j in jobs if is_substantive(j.get("name"))]
        is_ios = run.get("path") == IOS_WORKFLOW_PATH
        base = {
            "run_id": run["id"],
            "workflow": run.get("name"),
            "path": run.get("path"),
            "branch": run.get("head_branch"),
            "head_sha": run.get("head_sha"),
            "run_status": run.get("status"),
            "run_age_s": age_s(now, run.get("created_at")),
        }

        if is_ios:
            queued = [j for j in substantive if j.get("status") == "queued"]
            running = [
                j for j in substantive if j.get("status") == "in_progress"
            ]
            done_ok = [
                j
                for j in substantive
                if j.get("status") == "completed"
                and j.get("conclusion") == "success"
            ]
            # Rule 1a: a substantive job itself has been queued >= 5 min.
            # Real API shape: a queued job's started_at is null until it
            # actually starts (some responses echo the queue time);
            # created_at is when the job entered the queue and is the
            # provable anchor. Fall back started_at -> run created_at.
            queued_ages = []
            for job in queued:
                anchor = (job.get("created_at") or job.get("started_at")
                          or run.get("created_at"))
                q_age = age_s(now, anchor)
                queued_ages.append(q_age)
                if q_age is not None and q_age >= QUEUE_LIMIT_S:
                    findings.append(
                        dict(
                            base,
                            rule="ios_queued_5m",
                            job=job.get("name"),
                            queued_age_s=q_age,
                            queue_anchor=anchor,
                            **{"mac": mac_build_instruction(run)},
                        )
                    )
            # Rule 1b: the whole run is still queued/waiting (concurrency
            # pending: substantive jobs may not exist yet) for >= 5 min
            # and no substantive job has run yet.
            if (
                run.get("status") in ("queued", "waiting", "pending")
                and not any(a is not None for a in queued_ages)
                and not running
                and not done_ok
                and base["run_age_s"] is not None
                and base["run_age_s"] >= QUEUE_LIMIT_S
            ):
                findings.append(
                    dict(
                        base,
                        rule="ios_run_queued_5m",
                        job=None,
                        queued_age_s=base["run_age_s"],
                        **{"mac": mac_build_instruction(run)},
                    )
                )
            # Rule 2: substantive job running >= 20 min -> cancel run.
            for job in running:
                r_age = age_s(now, job.get("started_at"))
                if r_age is not None and r_age >= RUN_LIMIT_S:
                    findings.append(
                        dict(
                            base,
                            rule="ios_running_20m_cancel",
                            job=job.get("name"),
                            running_age_s=r_age,
                            cancel=True,
                        )
                    )

        # Rule 3: superseded older run on the same branch+workflow.
        key = (run.get("path"), run.get("head_branch"))
        newer = newest.get(key)
        branch = run.get("head_branch") or ""
        head = branch_heads.get(branch)
        if (
            newer is not None
            and newer["id"] != run["id"]
            and (newer.get("created_at") or "") > (run.get("created_at") or "")
            and newer.get("head_sha") != run.get("head_sha")
        ):
            if branch == "main" or bool(re.match(r"^v\d", branch)):
                findings.append(
                    dict(
                        base,
                        rule="superseded_main_report_only",
                        newer_run_id=newer["id"],
                        newer_head_sha=newer.get("head_sha"),
                        cancel=False,
                        reason=(
                            "main/tag runs are never auto-cancelled; a "
                            "human decides whether anyone still needs "
                            "this head's artifacts"
                        ),
                    )
                )
            elif head is None:
                findings.append(
                    dict(
                        base,
                        rule="superseded_unconfirmed_report_only",
                        newer_run_id=newer["id"],
                        newer_head_sha=newer.get("head_sha"),
                        cancel=False,
                        reason="branch head lookup failed; not cancelling "
                        "on unconfirmed evidence",
                    )
                )
            elif head != run.get("head_sha"):
                findings.append(
                    dict(
                        base,
                        rule="superseded_cancel",
                        newer_run_id=newer["id"],
                        newer_head_sha=newer.get("head_sha"),
                        branch_head_sha=head,
                        cancel=True,
                    )
                )
            # head == run sha: this run is for the current head even
            # though a newer-created run exists (e.g. re-run); leave it.
    return findings


class GitHub:
    def __init__(self, repo=REPO, token=None):
        self.repo = repo
        self.token = token or os.environ.get("GH_TOKEN") or os.environ.get(
            "GITHUB_TOKEN"
        )

    def call(self, method, path):
        req = urllib.request.Request(
            API + path,
            method=method,
            headers={
                "Accept": "application/vnd.github+json",
                "X-GitHub-Api-Version": "2022-11-28",
                "User-Agent": "ci-queue-watch/1.0",
            },
        )
        if self.token:
            req.add_header("Authorization", "Bearer " + self.token)
        try:
            with urllib.request.urlopen(req, timeout=30) as resp:
                body = resp.read()
                return resp.status, (json.loads(body) if body else {})
        except urllib.error.HTTPError as err:
            detail = err.read().decode(errors="replace")[:300]
            raise RuntimeError(
                "GitHub HTTP %s on %s %s: %s" % (err.code, method, path, detail)
            ) from None

    def active_runs_with_jobs(self):
        items = []
        seen = set()
        for status in ("queued", "waiting", "pending", "in_progress"):
            _, data = self.call(
                "GET",
                "/repos/%s/actions/runs?status=%s&per_page=50"
                % (self.repo, status),
            )
            for run in data.get("workflow_runs", []):
                if run["id"] in seen:
                    continue
                seen.add(run["id"])
                _, jobs = self.call(
                    "GET",
                    "/repos/%s/actions/runs/%s/jobs?per_page=50"
                    % (self.repo, run["id"]),
                )
                items.append({"run": run, "jobs": jobs.get("jobs", [])})
        return items

    def history_runs(self, branch):
        """Recent runs for a branch in any status (superseded proof
        must include an already-completed newer run)."""
        try:
            _, data = self.call(
                "GET",
                "/repos/%s/actions/runs?branch=%s&per_page=50"
                % (self.repo, urllib.parse.quote(branch, safe="")),
            )
            return data.get("workflow_runs", [])
        except Exception as err:
            raise RuntimeError("history lookup failed for %s: %s"%(branch,err)) from None

    def branch_head(self, branch):
        try:
            _, data = self.call(
                "GET",
                "/repos/%s/git/ref/heads/%s"
                % (self.repo, urllib.parse.quote(branch, safe="")),
            )
            return data["object"]["sha"]
        except Exception:
            return None

    def cancel_run(self, run_id):
        status, _ = self.call(
            "POST", "/repos/%s/actions/runs/%s/cancel" % (self.repo, run_id)
        )
        return status


def channel_notify_text(finding):
    """Human-readable channel post body for one finding."""
    lines = [
        "[ci-queue-watch] %s run %s branch=%s sha=%s mode=%s" % (
            finding.get("rule"), finding.get("run_id"),
            finding.get("branch"), finding.get("head_sha"),
            finding.get("mode")),
    ]
    if finding.get("job"):
        lines.append("job: %s" % finding["job"])
    if finding.get("reason"):
        lines.append("reason: %s" % finding["reason"])
    if finding.get("cancel_result"):
        lines.append("cancel: %s" % finding["cancel_result"])
    if finding.get("mac"):
        lines.append("mac: %s" % finding["mac"]["instruction"])
        lines.extend("  $ %s" % c for c in finding["mac"]["commands"])
        lines.append("mac_build_result: %s"
                     % finding.get("mac_build_result"))
    lines.append("dedup_key: %s" % finding.get("dedup_key"))
    return "\n".join(lines)


def post_channel_notify(finding, url, token, channel_id, mentions=(),
                        opener=None):
    """POST one finding to the team channel endpoint.

    Explicit interface (the resident host owns the real endpoint and
    credential; nothing is baked into this script):
      POST <url>  Authorization: Bearer <token>
      {"channel_id": ..., "text": ..., "mentions": [...],
       "idempotency_key": <dedup_key>}
    Any non-2xx or transport error raises, so the caller records the
    notification as failed (backoff + retry) instead of delivered.
    Returns a short verbatim result string on success.
    """
    body = json.dumps({
        "channel_id": channel_id,
        "text": channel_notify_text(finding),
        "mentions": list(mentions),
        "idempotency_key": "ci-watch-" + str(finding.get("dedup_key")),
    }, ensure_ascii=False).encode("utf-8")
    req = urllib.request.Request(url, data=body, method="POST", headers={
        "Content-Type": "application/json",
        "Authorization": "Bearer " + token,
        "User-Agent": "ci-queue-watch/1.0",
    })
    open_fn = opener or urllib.request.urlopen
    try:
        with open_fn(req, timeout=30) as resp:
            detail = resp.read().decode(errors="replace")[:300]
            status = resp.status
    except urllib.error.HTTPError as err:
        detail = err.read().decode(errors="replace")[:300]
        raise RuntimeError(
            "channel notify HTTP %s: %s" % (err.code, detail)) from None
    if not 200 <= status < 300:
        raise RuntimeError(
            "channel notify HTTP %s: %s" % (status, detail))
    return "channel notify HTTP %s %s" % (status, detail)


def channel_notifier_from_env(env=None):
    """Build the channel notifier from CI_WATCH_CHANNEL_* env vars.

    Required: CI_WATCH_CHANNEL_URL, CI_WATCH_CHANNEL_TOKEN,
    CI_WATCH_CHANNEL_ID. Optional: CI_WATCH_CHANNEL_MENTIONS
    (comma-separated seat ids). Missing names are reported by name
    only; values never appear in errors or logs.
    """
    env = os.environ if env is None else env
    required = ("CI_WATCH_CHANNEL_URL", "CI_WATCH_CHANNEL_TOKEN",
                "CI_WATCH_CHANNEL_ID")
    missing = [k for k in required if not env.get(k)]
    if missing:
        raise ValueError(
            "channel notify env missing: %s" % ", ".join(missing))
    mentions = [m.strip() for m in
                env.get("CI_WATCH_CHANNEL_MENTIONS", "").split(",")
                if m.strip()]

    def notify(finding):
        return post_channel_notify(
            finding, env["CI_WATCH_CHANNEL_URL"],
            env["CI_WATCH_CHANNEL_TOKEN"], env["CI_WATCH_CHANNEL_ID"],
            mentions=mentions)

    return notify



def run_once(gh, apply=False, execute_mac_build=False, mac_build_cmd=None,
             now=None, notify_cmd=None, state_path=None,
             notify_channel=None):
    now = now or datetime.now(timezone.utc)
    items = gh.active_runs_with_jobs()
    branches = {
        (i["run"].get("head_branch") or "") for i in items
    }
    heads = {b: gh.branch_head(b) for b in branches if b}
    history = []; diagnostics=[]
    for b in branches:
        if b:
            try: history.extend(gh.history_runs(b))
            except Exception as err: diagnostics.append({"rule":"superseded_unknown","branch":b,"reason":str(err),"cancel":False})
    findings = evaluate(items, heads, now, history_runs=history)+diagnostics
    seen={}
    if state_path and os.path.exists(state_path):
        try:
            raw=json.load(open(state_path))
            seen={k:{"status":"done"} for k in raw} if isinstance(raw,list) else raw
        except Exception: seen={}

    for finding in findings:
        finding["mode"] = "apply" if apply else "dry-run"
        key="%s:%s:%s"%(finding.get("rule"),finding.get("run_id"),finding.get("head_sha"))
        finding["dedup_key"]=key
        prev=seen.get(key) or {}
        # State machine: "done" is terminal and is written only when every
        # required step actually happened in apply mode -- the cancel was
        # really requested (when the finding asks for one), the Mac build
        # really ran (when the finding carries that instruction) and the
        # notification was really delivered. A dry-run observation, or a
        # cycle with no notify_cmd configured, is only "reported": it
        # dedupes an identical repeat cycle (no notification spam) but a
        # later cycle that can do something new -- switching to --apply,
        # gaining a notifier, gaining the Mac route -- must still run, so
        # the real cancel/notification is never swallowed by dedupe.
        # "failed" (cancel/notify error, e.g. read-only Actions token 403)
        # keeps the 15-minute backoff, then retries; steps that already
        # succeeded are remembered so a retry never re-cancels.
        mac_failed = False
        needs_cancel = bool(finding.get("cancel"))
        needs_mac = bool(finding.get("mac"))
        cancel_done = bool(prev.get("cancel_done"))
        mac_done = bool(prev.get("mac_done"))
        notified = bool(prev.get("notified"))
        can_cancel_now = needs_cancel and apply and not cancel_done
        can_mac_now = (needs_mac and execute_mac_build and mac_build_cmd
                       and not mac_done)
        can_notify_now = bool(notify_cmd or notify_channel) and not notified
        # A notification sent for a dry-run observation does not cover the
        # apply cycle: when a real action runs now, notify again with its
        # result even if an earlier cycle already notified.
        if can_cancel_now or can_mac_now:
            can_notify_now = bool(notify_cmd or notify_channel)
        if prev.get("status")=="done" or (
                prev.get("status")=="failed"
                and now.timestamp()-prev.get("at",0)<900) or (
                prev.get("status")=="reported"
                and not (can_cancel_now or can_mac_now or can_notify_now)
                and not (apply and prev.get("mode")!="apply"
                         and (needs_cancel or needs_mac) and notify_cmd)):
            finding["notify_result"]="deduped"
            finding["state_status"]=prev.get("status")
            continue
        if needs_cancel:
            if cancel_done:
                finding["cancel_result"]="already cancelled in an earlier cycle"
            elif apply:
                try:
                    status = gh.cancel_run(finding["run_id"])
                    finding["cancel_result"] = "cancel requested, HTTP %s" % status
                    cancel_done = True
                except Exception as err:  # report verbatim, never fake it
                    finding["cancel_result"] = "CANCEL FAILED: %s" % err
            else:
                finding["cancel_result"] = "dry-run: would cancel"
        if finding["rule"].startswith("ios_") and "queued" in finding["rule"]:
            if mac_done:
                finding["mac_build_result"]="already executed in an earlier cycle"
            elif execute_mac_build and mac_build_cmd:
                try:
                    cmd = mac_build_cmd.format(
                        sha=finding["head_sha"],
                        branch=finding["branch"] or "",
                    )
                    proc = subprocess.run(
                        cmd, shell=True, capture_output=True, text=True,
                        timeout=3600,
                    )
                    finding["mac_build_result"] = {
                        "command": cmd,
                        "exit_code": proc.returncode,
                        "stdout_tail": proc.stdout[-2000:],
                        "stderr_tail": proc.stderr[-2000:],
                    }
                    mac_done = proc.returncode == 0
                    # Non-zero exit is a failed step (failed/backoff
                    # below), not a reported observation: otherwise the
                    # next watch cycle re-triggers the same broken
                    # build with no backoff.
                    mac_failed = proc.returncode != 0
                except Exception as err:  # timeout, bad template, ...
                    finding["mac_build_result"] = {
                        "command": mac_build_cmd,
                        "error": "MAC BUILD FAILED: %s" % err,
                    }
                    mac_done = False
                    mac_failed = True
            else:
                finding["mac_build_result"] = (
                    "NOT_RUN: instruction emitted only "
                    "(pass --execute-mac-build --mac-build-cmd to run it "
                    "on a machine that owns the Mac route)"
                )
        if (notify_cmd or notify_channel) and can_notify_now:
            try:
                if notify_channel:
                    finding["notify_result"] = notify_channel(finding)
                    notified = True
                else:
                    proc=subprocess.run(notify_cmd,shell=True,input=json.dumps(finding,ensure_ascii=False),capture_output=True,text=True,timeout=120)
                    finding["notify_result"]="exit %s %s"%(proc.returncode,(proc.stderr or proc.stdout)[-500:])
                    notified = proc.returncode == 0
            except Exception as err:  # undelivered is not done
                finding["notify_result"]="NOTIFY FAILED: %s" % err
                notified = False
        elif notify_cmd or notify_channel:
            finding["notify_result"]="already notified in an earlier cycle"
        else:
            finding["notify_result"]=("NOT_SENT: no notify_cmd or "
                                      "channel notifier configured")
            notified = False
        cancel_failed = str(finding.get("cancel_result","")).startswith("CANCEL FAILED")
        notify_failed = (bool(notify_cmd or notify_channel)
                         and can_notify_now and not notified)
        complete = (apply and notified
                    and (not needs_cancel or cancel_done)
                    and (not needs_mac or mac_done))
        if cancel_failed or notify_failed or mac_failed:
            status = "failed"
        elif complete:
            status = "done"
        else:
            status = "reported"
        finding["state_status"] = status
        seen[key]={"status":status,"at":now.timestamp(),
                   "mode":finding["mode"],"cancel_done":cancel_done,
                   "mac_done":mac_done,"notified":notified}
    if state_path:
        tmp=state_path+".tmp"
        with open(tmp,"w") as fh: json.dump(seen,fh)
        os.replace(tmp,state_path)
    return {
        "checked_at": now.strftime("%Y-%m-%dT%H:%M:%SZ"),
        "repo": gh.repo,
        "active_runs": len(items),
        "findings": findings,
    }


def print_human(report):
    print(
        "ci-queue-watch %s repo=%s active_runs=%d findings=%d"
        % (
            report["checked_at"],
            report["repo"],
            report["active_runs"],
            len(report["findings"]),
        )
    )
    for f in report["findings"]:
        line = "[%s] run %s %s branch=%s sha=%s status=%s" % (
            f["rule"],
            f["run_id"],
            f["workflow"],
            f["branch"],
            (f["head_sha"] or "")[:8],
            f["run_status"],
        )
        if f.get("job"):
            line += " job=%r" % f["job"]
        if f.get("queued_age_s") is not None:
            line += " queued=%.0fs" % f["queued_age_s"]
        if f.get("running_age_s") is not None:
            line += " running=%.0fs" % f["running_age_s"]
        print(line)
        if f.get("reason"):
            print("  reason: %s" % f["reason"])
        if f.get("cancel_result"):
            print("  cancel: %s" % f["cancel_result"])
        if f.get("mac"):
            print("  mac: %s" % f["mac"]["instruction"])
            for cmd in f["mac"]["commands"]:
                print("    $ %s" % cmd)
            print("  mac_build_result: %s" % f.get("mac_build_result"))


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--repo", default=REPO)
    parser.add_argument("--apply", action="store_true",
                        help="really cancel rule-2/3 runs (default dry-run)")
    parser.add_argument("--execute-mac-build", action="store_true")
    parser.add_argument("--mac-build-cmd", default=None,
                        help="template with {sha}/{branch}; only run with "
                        "--execute-mac-build")
    parser.add_argument("--watch", type=int, default=0,
                        help="re-check every N seconds until no findings")
    parser.add_argument("--json", action="store_true")
    parser.add_argument("--notify-cmd",default=None,help="shell cmd receiving finding JSON on stdin (channel notifier)")
    parser.add_argument("--notify-channel",action="store_true",help="post findings to the team channel via CI_WATCH_CHANNEL_URL/TOKEN/ID env (see docs/ci-queue-watch-host.md)")
    parser.add_argument("--state",default=None,help="dedup state JSON file")
    parser.add_argument("--watch-max",type=int,default=0)
    parser.add_argument("--record", default=None,
                        help="append each report as one JSON line here")
    args = parser.parse_args(argv)
    if args.execute_mac_build and not args.mac_build_cmd:
        parser.error("--execute-mac-build requires --mac-build-cmd")

    notify_channel = None
    if args.notify_channel:
        try:
            notify_channel = channel_notifier_from_env()
        except ValueError as err:
            print("ci-queue-watch FAILED: %s" % err, file=sys.stderr)
            return 1
    gh = GitHub(repo=args.repo); cycles=0
    while True:
        try:
            report = run_once(
                gh,
                apply=args.apply,
                execute_mac_build=args.execute_mac_build,
                mac_build_cmd=args.mac_build_cmd,notify_cmd=args.notify_cmd,state_path=args.state,notify_channel=notify_channel)
        except Exception as err:
            print("ci-queue-watch FAILED: %s" % err, file=sys.stderr)
            return 1
        if args.json:
            print(json.dumps(report, ensure_ascii=False, indent=1))
        else:
            print_human(report)
        if args.record:
            with open(args.record, "a", encoding="utf-8") as fh:
                fh.write(json.dumps(report, ensure_ascii=False) + "\n")
        cycles+=1
        if not args.watch or (args.watch_max and cycles>=args.watch_max):
            return 2 if report["findings"] else 0
        time.sleep(args.watch)


if __name__ == "__main__":
    sys.exit(main())
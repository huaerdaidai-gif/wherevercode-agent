"""RSI gate server module tests (unittest, no network: GitHub fetch
is injected). Covers proposal rounds 2-4 acceptance: dispatch fields
+ canonical idempotency, submit/review SHA binding, cancel, merge CI
fail-closed (rulesets/protection/statuses/pagination/rerun/app_id),
audit hash chain + tamper, confirm_token one-time, gate switch scope
+ expiry, pack compare consistency, Store integration same-transaction.
"""
import os
import sqlite3
import sys
import tempfile
import threading
import time
import unittest

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import rsi_gate
from rsi_gate import GateRejected

SHA = "a" * 40
SHA2 = "b" * 40
GOAL = (f"仓库 owner/repo 基线 {SHA} 目标分支 feat/x-1 "
        "验收：测试绿 阻塞立刻 report_progress")


def memdb():
    conn = sqlite3.connect(":memory:")
    conn.row_factory = sqlite3.Row
    rsi_gate.ensure_schema(conn)
    return conn


class DispatchTest(unittest.TestCase):
    def test_dev_ok(self):
        dev, fields = rsi_gate.dispatch_validate(GOAL, "t")
        self.assertTrue(dev)
        self.assertEqual(fields["branch"], "feat/x-1")
        self.assertEqual(fields["base_sha"], SHA)

    def test_labelled_baseline_wins_over_head_first(self):
        # Continuation tickets name the branch head before the
        # labelled baseline; base_sha must be the labelled one,
        # not the first SHA in prose (pack gate compare bug).
        goal = (f"Repo owner/repo，现头 {SHA2}，"
                f"基线 main {SHA}，目标分支 feat/x-1 "
                "验收：测试绿 阻塞立刻 report_progress")
        fields = rsi_gate.extract_dev_fields(goal)
        self.assertEqual(fields["base_sha"], SHA)

    def test_missing_fields_reject(self):
        for goal in ("仓库 o/r 目标分支 feat/x 验收 report_progress",
                     f"仓库 o/r 基线 {SHA} 验收 report_progress",
                     f"基线 {SHA} 目标分支 feat/x 验收 report_progress",
                     f"仓库 o/r 基线 {SHA} 目标分支 feat/x 验收",
                     f"仓库 o/r 基线 {SHA} 目标分支 feat/x report_progress"):
            with self.assertRaises(GateRejected):
                rsi_gate.dispatch_validate(goal, "t")

    def test_repo_anchored_keyword_beats_prose_pair(self):
        # audit/protocol in prose before the real repo must not be
        # extracted as the repo (that made compare 404 and crashed
        # pack attach).
        for goal in (
                f"audit/protocol 审查 Repo owner/real-repo 基线 {SHA} "
                "目标分支 feat/x-1 验收：测试绿 report_progress",
                f"audit/protocol 先行 仓库 owner/real-repo 基线 {SHA} "
                "目标分支 feat/x-1 验收：测试绿 report_progress",
                f"audit/protocol only, repo: owner/real-repo {SHA} "
                "feat/x-1 acceptance report_progress"):
            fields = rsi_gate.extract_dev_fields(goal)
            self.assertEqual(fields["repo"], "owner/real-repo", goal)
        # No anchored repo: the prose pair alone is not a repo.
        fields = rsi_gate.extract_dev_fields(
            f"audit/protocol 基线 {SHA} 目标分支 feat/x-1")
        self.assertIsNone(fields["repo"])

    def test_non_dev_passes(self):
        dev, _ = rsi_gate.dispatch_validate("do the thing", "t",
                                            reviewer="gpt")
        self.assertFalse(dev)

    def test_canonical_key_stable_and_sensitive(self):
        k1 = rsi_gate.canonical_dispatch_key("p", "t", GOAL, "muse", "gpt")
        k2 = rsi_gate.canonical_dispatch_key(
            "p", "t", "  " + GOAL.replace(" ", "  ") + " ", "muse", "gpt")
        self.assertEqual(k1, k2)
        k3 = rsi_gate.canonical_dispatch_key(
            "p", "t", GOAL + " 验收补充", "muse", "gpt")
        self.assertNotEqual(k1, k3)

    def test_claim_key_duplicate(self):
        conn = memdb()
        self.assertIsNone(rsi_gate.claim_dispatch_key(conn, "k", "t1", "p"))
        self.assertEqual(
            rsi_gate.claim_dispatch_key(conn, "k", "t2", "p"), "t1")

    def test_concurrent_claim_one_winner(self):
        fd, path = tempfile.mkstemp(suffix=".db")
        os.close(fd)
        results = []

        def claim(tid):
            conn = sqlite3.connect(path, timeout=10)
            try:
                conn.execute("BEGIN IMMEDIATE")
                r = rsi_gate.claim_dispatch_key(conn, "k", tid, "p")
                conn.commit()
                results.append(r)
            finally:
                conn.close()

        conn = sqlite3.connect(path)
        rsi_gate.ensure_schema(conn)
        conn.commit()
        conn.close()
        threads = [threading.Thread(target=claim, args=(f"t{i}",))
                   for i in range(8)]
        for t in threads:
            t.start()
        for t in threads:
            t.join()
        self.assertEqual(results.count(None), 1)
        os.unlink(path)


class SubmitReviewCancelTest(unittest.TestCase):
    def test_submit_dev_requires_full_commit(self):
        with self.assertRaises(GateRejected):
            rsi_gate.submit_validate("", "s", branch="feat/x")
        with self.assertRaises(GateRejected):
            rsi_gate.submit_validate("abc123", "s", branch="feat/x")
        self.assertTrue(rsi_gate.submit_validate(
            SHA, f"done head: {SHA}", branch="feat/x"))

    def test_submit_summary_head_mismatch(self):
        with self.assertRaises(GateRejected):
            rsi_gate.submit_validate(SHA, f"head: {SHA2}",
                                     branch="feat/x")

    def test_self_review_always_rejected(self):
        with self.assertRaises(GateRejected):
            rsi_gate.review_validate("muse", "muse", "approve", SHA)
        with self.assertRaises(GateRejected):
            rsi_gate.review_validate("muse", "muse",
                                     "changes_requested", "")

    def test_approve_sha_binding_three_way(self):
        self.assertTrue(rsi_gate.review_validate(
            "gpt", "muse", "approve", SHA, review_commit=SHA,
            pack_commit=SHA))
        with self.assertRaises(GateRejected):
            rsi_gate.review_validate("gpt", "muse", "approve", SHA,
                                     review_commit=SHA2)
        with self.assertRaises(GateRejected):
            rsi_gate.review_validate("gpt", "muse", "approve", "short")

    def test_cancel_reason_required(self):
        with self.assertRaises(GateRejected):
            rsi_gate.cancel_validate("work", "")
        self.assertTrue(rsi_gate.cancel_validate("review", "dup"))


class AuditTest(unittest.TestCase):
    def test_chain_and_tamper_and_delete(self):
        conn = memdb()
        rsi_gate.audit_append(conn, "m", "dispatch", "t1", "pass", "")
        rsi_gate.audit_append(conn, "m", "submit", "t1", "reject", "x",
                              request_id="r1", idempotency_key="k1")
        conn.commit()
        self.assertTrue(rsi_gate.verify_chain_conn(conn))
        conn.execute("UPDATE rsi_gate_audit SET reason='y' WHERE seq=2")
        self.assertFalse(rsi_gate.verify_chain_conn(conn))
        conn.rollback()
        conn.execute("DELETE FROM rsi_gate_audit WHERE seq=1")
        self.assertFalse(rsi_gate.verify_chain_conn(conn))

    def test_audit_rollback_no_residue(self):
        conn = memdb()
        conn.execute("BEGIN IMMEDIATE")
        rsi_gate.audit_append(conn, "m", "dispatch", "t", "pass", "")
        conn.rollback()
        self.assertEqual(conn.execute(
            "SELECT COUNT(*) FROM rsi_gate_audit").fetchone()[0], 0)
        self.assertTrue(rsi_gate.verify_chain_conn(conn))

    def test_concurrent_append_no_fork(self):
        fd, path = tempfile.mkstemp(suffix=".db")
        os.close(fd)
        conn = sqlite3.connect(path)
        rsi_gate.ensure_schema(conn)
        conn.commit()
        conn.close()

        def append(i):
            c = sqlite3.connect(path, timeout=10)
            try:
                c.execute("BEGIN IMMEDIATE")
                rsi_gate.audit_append(c, "m", "dispatch", f"t{i}",
                                      "pass", "")
                c.commit()
            finally:
                c.close()

        threads = [threading.Thread(target=append, args=(i,))
                   for i in range(10)]
        for t in threads:
            t.start()
        for t in threads:
            t.join()
        self.assertTrue(rsi_gate.verify_chain(path))
        os.unlink(path)


class SwitchTest(unittest.TestCase):
    def test_owner_token_one_time_scope_expiry(self):
        conn = memdb()
        with self.assertRaises(GateRejected) as e:
            rsi_gate.set_gate_conn(conn, "x", False, "p", "dispatch",
                                   False, confirm_token="z")
        self.assertEqual(e.exception.status, 403)
        raw = rsi_gate.issue_confirm_token(conn, "owner", "p", "dispatch")
        out = rsi_gate.set_gate_conn(conn, "owner", True, "p",
                                     "dispatch", False,
                                     confirm_token=raw, ttl=60)
        conn.commit()
        self.assertFalse(out["enabled"])
        self.assertFalse(rsi_gate.gate_enabled_conn(conn, "p",
                                                    "dispatch"))
        # scope: other project / other gate still on
        self.assertTrue(rsi_gate.gate_enabled_conn(conn, "q",
                                                   "dispatch"))
        self.assertTrue(rsi_gate.gate_enabled_conn(conn, "p", "submit"))
        # replay rejected
        with self.assertRaises(GateRejected):
            rsi_gate.set_gate_conn(conn, "owner", True, "p", "dispatch",
                                   False, confirm_token=raw)
        conn.rollback()
        # expiry re-enables
        self.assertTrue(rsi_gate.gate_enabled_conn(
            conn, "p", "dispatch", now=time.time() + 61))

    def test_token_wrong_scope_and_expired(self):
        conn = memdb()
        raw = rsi_gate.issue_confirm_token(conn, "owner", "p", "submit")
        with self.assertRaises(GateRejected):
            rsi_gate.set_gate_conn(conn, "owner", True, "p", "dispatch",
                                   False, confirm_token=raw)
        conn.rollback()
        raw2 = rsi_gate.issue_confirm_token(
            conn, "owner", "p", "dispatch", ttl=-1)
        with self.assertRaises(GateRejected):
            rsi_gate.set_gate_conn(conn, "owner", True, "p", "dispatch",
                                   False, confirm_token=raw2)

    def test_non_disableable(self):
        conn = memdb()
        raw = rsi_gate.issue_confirm_token(conn, "owner", "p", "review")
        with self.assertRaises(GateRejected):
            rsi_gate.set_gate_conn(conn, "owner", True, "p", "review",
                                   False, confirm_token=raw)


def fake_fetch(rules=None, prot=None, runs=None, statuses=None,
               fail_paths=()):
    def fetch(path):
        for fp in fail_paths:
            if fp in path:
                raise RuntimeError("api down")
        if "/rules/branches/" in path:
            return rules or []
        if "/protection" in path:
            if prot is None:
                err = RuntimeError("not found")
                err.code = 404
                raise err
            return prot
        if "/check-runs" in path:
            page = int(path.rsplit("page=", 1)[1])
            batch = (runs or [])[(page - 1) * 100:page * 100]
            return {"check_runs": batch}
        if "/statuses" in path:
            page = int(path.rsplit("page=", 1)[1])
            return (statuses or [])[(page - 1) * 100:page * 100]
        raise AssertionError(path)
    return fetch


def run(name, conclusion="success", rid=1, app=1, status="completed"):
    return {"name": name, "conclusion": conclusion, "id": rid,
            "status": status, "app": {"id": app}}


RULES = [{"type": "required_status_checks",
          "parameters": {"required_status_checks": [
              {"context": "build", "integration_id": 1}]}}]


class CITest(unittest.TestCase):
    def test_green_ruleset(self):
        f = fake_fetch(rules=RULES, runs=[run("build")])
        self.assertTrue(rsi_gate.ci_verified_github(
            "o/r", SHA, fetch=f))

    def test_empty_required_fail_closed(self):
        f = fake_fetch(rules=[], prot={}, runs=[run("build")])
        self.assertFalse(rsi_gate.ci_verified_github(
            "o/r", SHA, fetch=f))

    def test_no_source_fail_closed(self):
        os.environ.pop("RSI_GATE_GITHUB_TOKEN", None)
        os.environ.pop("GITHUB_TOKEN", None)
        self.assertFalse(rsi_gate.ci_verified_github("o/r", SHA))

    def test_api_failure_fail_closed(self):
        f = fake_fetch(rules=RULES, runs=[run("build")],
                       fail_paths=("/check-runs",))
        self.assertFalse(rsi_gate.ci_verified_github(
            "o/r", SHA, fetch=f))

    def test_rerun_latest_wins(self):
        f = fake_fetch(rules=RULES, runs=[
            run("build", "success", rid=1),
            run("build", "cancelled", rid=2)])
        self.assertFalse(rsi_gate.ci_verified_github(
            "o/r", SHA, fetch=f))
        f = fake_fetch(rules=RULES, runs=[
            run("build", "cancelled", rid=1),
            run("build", "success", rid=2)])
        self.assertTrue(rsi_gate.ci_verified_github(
            "o/r", SHA, fetch=f))

    def test_app_id_mismatch_and_ambiguity(self):
        f = fake_fetch(rules=RULES, runs=[run("build", app=2)])
        self.assertFalse(rsi_gate.ci_verified_github(
            "o/r", SHA, fetch=f))
        prot = {"required_status_checks": {
            "checks": [{"context": "build", "app_id": -1}]}}
        f = fake_fetch(rules=[], prot=prot,
                       runs=[run("build", app=1), run("build", app=2)])
        self.assertFalse(rsi_gate.ci_verified_github(
            "o/r", SHA, fetch=f))

    def test_status_context_and_conflict(self):
        prot = {"required_status_checks": {"contexts": ["legacy"]}}
        f = fake_fetch(rules=[], prot=prot, runs=[],
                       statuses=[{"context": "legacy",
                                  "state": "success", "id": 1}])
        self.assertTrue(rsi_gate.ci_verified_github(
            "o/r", SHA, fetch=f))
        f = fake_fetch(rules=RULES, runs=[run("build")],
                       statuses=[{"context": "build",
                                  "state": "failure", "id": 1}])
        self.assertFalse(rsi_gate.ci_verified_github(
            "o/r", SHA, fetch=f))

    def test_pagination(self):
        runs = [run(f"other{i}", rid=i) for i in range(100)]
        runs.append(run("build", rid=1000))
        f = fake_fetch(rules=RULES, runs=runs)
        self.assertTrue(rsi_gate.ci_verified_github(
            "o/r", SHA, fetch=f))

    def test_missing_required_run(self):
        f = fake_fetch(rules=RULES, runs=[run("other")])
        self.assertFalse(rsi_gate.ci_verified_github(
            "o/r", SHA, fetch=f))


class MergeEntryTest(unittest.TestCase):
    def test_merge_pass_and_reject_audited(self):
        conn = memdb()
        f = fake_fetch(rules=RULES, runs=[run("build")])
        out = rsi_gate.merge_check_entry(
            conn, "muse", "p", "o/r", "main", "gpt", "muse", SHA, SHA,
            fetch=f)
        conn.commit()
        self.assertTrue(out["ci_verified"])
        with self.assertRaises(GateRejected):
            rsi_gate.merge_check_entry(
                conn, "muse", "p", "o/r", "main", "muse", "muse",
                SHA, SHA, fetch=f)
        conn.commit()
        rows = conn.execute(
            "SELECT verdict FROM rsi_gate_audit ORDER BY seq").fetchall()
        self.assertEqual([r[0] for r in rows], ["pass", "reject"])
        self.assertTrue(rsi_gate.verify_chain_conn(conn))

    def test_merge_ci_red_rejected_caller_flag_ignored(self):
        conn = memdb()
        f = fake_fetch(rules=RULES,
                       runs=[run("build", "failure")])
        with self.assertRaises(GateRejected):
            rsi_gate.merge_check_entry(
                conn, "muse", "p", "o/r", "main", "gpt", "muse",
                SHA, SHA, fetch=f)


class PackTest(unittest.TestCase):
    PACK = ("diff --git a/x.py b/x.py\nindex 111..222 100644\n"
            "--- a/x.py\n+++ b/x.py\n@@ -1 +1 @@\n-old\n+new\n")

    def test_pack_match(self):
        cmp_files = [{"filename": "x.py",
                      "patch": "@@ -1 +1 @@\n-old\n+new"}]
        self.assertTrue(rsi_gate.verify_pack_against_compare(
            self.PACK, cmp_files))

    def test_pack_file_set_mismatch(self):
        with self.assertRaises(GateRejected):
            rsi_gate.verify_pack_against_compare(
                self.PACK, [{"filename": "y.py", "patch": "p"}])

    def test_compare_404_rejection_not_crash(self):
        class Http404(Exception):
            code = 404

        def fetch404(path):
            raise Http404(path)

        # Uncaught compare exception used to crash pack attach; now
        # it returns None and verification fails closed.
        files = rsi_gate.compare_files_github(
            "audit/protocol", SHA, SHA2, fetch=fetch404)
        self.assertIsNone(files)
        with self.assertRaises(GateRejected):
            rsi_gate.verify_pack_against_compare(self.PACK, files)
        # Malformed payloads also fail closed, never crash.
        self.assertIsNone(rsi_gate.compare_files_github(
            "o/r", SHA, SHA2, fetch=lambda path: ["not-a-dict"]))
        self.assertIsNone(rsi_gate.compare_files_github(
            "", SHA, SHA2, fetch=lambda path: {"files": []}))

    def test_compare_malformed_files_rejection_not_crash(self):
        # files field itself malformed inside a dict payload:
        # missing, string, object, non-dict elements, wrong field
        # types, duplicate filenames -- all fail closed as None
        # and GateRejected, never crash pack attach.
        bad_payloads = [
            {},
            {"files": None},
            {"files": "unexpected"},
            {"files": {"filename": "x.py"}},
            {"files": ["x.py"]},
            {"files": [None]},
            {"files": [{"patch": "p"}]},
            {"files": [{"filename": 7}]},
            {"files": [{"filename": ""}]},
            {"files": [{"filename": "x.py", "patch": 7}]},
            {"files": [{"filename": "x.py", "sha": None}]},
            {"files": [{"filename": "x.py",
                         "previous_filename": 7}]},
            {"files": [{"filename": "x.py", "additions": "1"}]},
            {"files": [{"filename": "x.py", "additions": True}]},
            {"files": [{"filename": "x.py", "changes": -1}]},
            {"files": [{"filename": "x.py"},
                        {"filename": "x.py"}]},
        ]
        for payload in bad_payloads:
            files = rsi_gate.compare_files_github(
                "o/r", SHA, SHA2, fetch=lambda path, p=payload: p)
            self.assertIsNone(files, payload)
            with self.assertRaises(GateRejected):
                rsi_gate.verify_pack_against_compare(self.PACK, files)
            # Direct malformed input to the verifier also rejects.
            with self.assertRaises(GateRejected):
                rsi_gate.verify_pack_against_compare(
                    self.PACK, payload.get("files"))
        # Well-formed record with optional fields still passes.
        good = {"files": [{"filename": "x.py", "sha": "a" * 40,
                           "status": "modified", "additions": 1,
                           "deletions": 1, "changes": 2,
                           "patch": "@@ -1 +1 @@\n-old\n+new"}]}
        files = rsi_gate.compare_files_github(
            "o/r", SHA, SHA2, fetch=lambda path: good)
        self.assertEqual(files, good["files"])
        self.assertTrue(rsi_gate.verify_pack_against_compare(
            self.PACK, files))

    def test_pack_patch_mismatch(self):
        with self.assertRaises(GateRejected):
            rsi_gate.verify_pack_against_compare(
                self.PACK, [{"filename": "x.py",
                             "patch": "@@ -1 +1 @@\n-old\n+evil"}])


class StoreIntegrationTest(unittest.TestCase):
    def setUp(self):
        import platform as platform_mod
        self.platform = platform_mod
        fd, self.path = tempfile.mkstemp(suffix=".db")
        os.close(fd)
        self.store = platform_mod.Store(self.path)

    def tearDown(self):
        os.unlink(self.path)

    def test_dev_dispatch_duplicate_409_existing(self):
        t = self.store.create_task("p", GOAL, "muse1", "M1",
                                   reviewer_id="gpt",
                                   reviewer_name="GPT",
                                   title="dev task", created_by="muse")
        with self.assertRaises(self.platform.PlatformError) as e:
            self.store.create_task("p", GOAL, "muse1", "M1",
                                   reviewer_id="gpt",
                                   reviewer_name="GPT",
                                   title="dev task", created_by="muse")
        self.assertEqual(e.exception.http_status, 409)
        self.assertEqual(e.exception.extra["existing_task_id"],
                         t["task_id"])
        self.assertTrue(rsi_gate.verify_chain_conn(self.store._conn))

    def test_dev_dispatch_missing_sha_rejected_no_task(self):
        with self.assertRaises(self.platform.PlatformError):
            self.store.create_task(
                "p", "仓库 o/r 目标分支 feat/x 验收 report_progress",
                "muse1", "M1", title="bad", created_by="muse")
        n = self.store._conn.execute(
            "SELECT COUNT(*) FROM tasks").fetchone()[0]
        self.assertEqual(n, 0)
        rows = self.store._conn.execute(
            "SELECT verdict FROM rsi_gate_audit").fetchall()
        self.assertEqual([r[0] for r in rows], ["reject"])

    def test_non_dev_dispatch_audited(self):
        self.store.create_task("p", "do the thing", "muse1", "M1",
                               title="plain", created_by="muse")
        rows = self.store._conn.execute(
            "SELECT gate,verdict FROM rsi_gate_audit").fetchall()
        self.assertEqual([(r[0], r[1]) for r in rows],
                         [("dispatch", "pass")])




class Round5Test(unittest.TestCase):
    def test_key_ignores_assignee_reviewer(self):
        k1 = rsi_gate.canonical_dispatch_key("p", "t", GOAL, "muse1",
                                             "gpt")
        k2 = rsi_gate.canonical_dispatch_key("p", "t", GOAL, "muse2",
                                             "doubao")
        self.assertEqual(k1, k2)

    def test_pack_extra_hunk_rejected(self):
        pack = PackTest.PACK + "@@ -5 +5 @@\n-x\n+evil\n"
        with self.assertRaises(GateRejected):
            rsi_gate.verify_pack_against_compare(
                pack, [{"filename": "x.py",
                        "patch": "@@ -1 +1 @@\n-old\n+new"}])

    def test_pack_truncated_rejected(self):
        pack = ("diff --git a/x.py b/x.py\n--- a/x.py\n+++ b/x.py\n"
                "@@ -1 +1 @@\n-old\n")
        with self.assertRaises(GateRejected):
            rsi_gate.verify_pack_against_compare(
                pack, [{"filename": "x.py",
                        "patch": "@@ -1 +1 @@\n-old\n+new"}])

    def test_pack_duplicate_section_rejected(self):
        with self.assertRaises(GateRejected):
            rsi_gate.verify_pack_against_compare(
                PackTest.PACK + PackTest.PACK,
                [{"filename": "x.py",
                  "patch": "@@ -1 +1 @@\n-old\n+new"}])

    def test_pack_rename_binding(self):
        pack = ("diff --git a/old.py b/new.py\n"
                "similarity index 90%\nrename from old.py\n"
                "rename to new.py\n--- a/old.py\n+++ b/new.py\n"
                "@@ -1 +1 @@\n-old\n+new\n")
        cmp_files = [{"filename": "new.py",
                      "previous_filename": "old.py",
                      "patch": "@@ -1 +1 @@\n-old\n+new"}]
        self.assertTrue(rsi_gate.verify_pack_against_compare(
            pack, cmp_files))
        cmp_files[0]["previous_filename"] = "other.py"
        with self.assertRaises(GateRejected):
            rsi_gate.verify_pack_against_compare(pack, cmp_files)

    def test_pack_binary_binding(self):
        pack = ("diff --git a/x.bin b/x.bin\nindex abc1234..def5678\n"
                "Binary files a/x.bin and b/x.bin differ\n")
        cmp_files = [{"filename": "x.bin", "sha": "def5678" + "0" * 33}]
        self.assertTrue(rsi_gate.verify_pack_against_compare(
            pack, cmp_files))
        with self.assertRaises(GateRejected):
            rsi_gate.verify_pack_against_compare(
                pack + "@@ -1 +1 @@\n-a\n+b\n", cmp_files)


class StoreRound5Test(StoreIntegrationTest):
    def test_duplicate_swap_seats_409(self):
        self.store.create_task("p", GOAL, "muse1", "M1",
                               reviewer_id="gpt", reviewer_name="GPT",
                               title="dev task", created_by="muse")
        with self.assertRaises(self.platform.PlatformError) as e:
            self.store.create_task("p", GOAL, "muse2", "M2",
                                   reviewer_id="doubao",
                                   reviewer_name="DB",
                                   title="dev task", created_by="muse")
        self.assertEqual(e.exception.http_status, 409)

    def test_gate_off_still_dedupes(self):
        conn = self.store._conn
        raw = rsi_gate.issue_confirm_token(conn, "owner", "p",
                                           "dispatch")
        rsi_gate.set_gate_conn(conn, "owner", True, "p", "dispatch",
                               False, confirm_token=raw)
        conn.commit()
        self.store.create_task("p", GOAL, "muse1", "M1",
                               title="dev task", created_by="muse")
        with self.assertRaises(self.platform.PlatformError) as e:
            self.store.create_task("p", GOAL, "muse1", "M1",
                                   title="dev task", created_by="muse")
        self.assertEqual(e.exception.http_status, 409)
        self.assertIn("existing_task_id", e.exception.extra)

    def test_reject_audit_failure_surfaces(self):
        conn = self.store._conn
        conn.execute(
            "CREATE TRIGGER rsi_fail_audit BEFORE INSERT ON "
            "rsi_gate_audit BEGIN SELECT RAISE(ABORT,'injected'); END")
        conn.commit()
        with self.assertRaises(self.platform.PlatformError) as e:
            self.store._rsi_reject_audit("muse", "dispatch", "t",
                                         "reason")
        self.assertEqual(e.exception.code, "rsi_audit_failed")
        conn.execute("DROP TRIGGER rsi_fail_audit")
        conn.commit()

class Round6Test(unittest.TestCase):
    def test_summary_head_missing_dup_bad(self):
        for summary in ("done", f"head: {SHA} head: {SHA}",
                        "head: abc123", f"head: {SHA} head: garbage",
                        "head:", f"head: {SHA.upper()}",
                        f"head: {SHA}a"):
            with self.assertRaises(GateRejected):
                rsi_gate.submit_validate(SHA, summary,
                                         branch="feat/x")


class StoreRound6Test(StoreIntegrationTest):
    def _pack_task(self):
        # work task with pack lane: reviewer + branch submit
        t = self.store.create_task(
            "p", GOAL, "muse1", "M1", reviewer_id="gpt",
            reviewer_name="GPT", title="dev task", created_by="muse")
        # simulate pack child directly (pack agent lane setup is
        # covered elsewhere); attach_delivery operates on pack row.
        import time as _t
        now = _t.time()
        self.store._conn.execute(
            "INSERT INTO tasks(task_id,project_id,kind,parent_id,"
            "assignee_id,assignee_name,title,goal,state,round,"
            "max_rounds,summary,branch,commit_sha,created_at,"
            "updated_at,channel_id) VALUES(?,?,?,?,?,?,?,?,?,?,?,?,"
            "?,?,?,?,?)",
            ("pack1", "p", "pack", t["task_id"], "muse", "Muse",
             "pack", GOAL, "queued", 1, 10, "s", "feat/x-1", SHA,
             now, now, None))
        self.store._conn.execute(
            "INSERT OR REPLACE INTO agents(id,name,token_hash,scopes,"
            "roles,created_at) VALUES('muse','Muse','h1','agent',"
            "'pack',?)", (now,))
        self.store._conn.execute(
            "UPDATE tasks SET state='reviewing',branch='feat/x-1',"
            "commit_sha=? WHERE task_id=?", (SHA, t["task_id"]))
        self.store._conn.commit()
        cl = self.store.claim_task("pack1", "muse", "Muse")
        self._gen = cl["execution_generation"]
        self._nonce = cl["execution_nonce"]
        return t

    def test_attach_truncated_rejected_no_advance(self):
        t = self._pack_task()
        diff = PackTest.PACK
        with self.assertRaises(self.platform.PlatformError):
            self.store.attach_delivery(
                "pack1", "muse", "Muse", 1, 1, diff, truncated=True,
                execution_generation=self._gen,
                execution_nonce=self._nonce)
        row = self.store._row("pack1")
        self.assertEqual(row["state"], "claimed")
        rows = self.store._conn.execute(
            "SELECT verdict,reason FROM rsi_gate_audit "
            "WHERE gate='submit'").fetchall()
        self.assertTrue(any(r[0] == "reject" and
                            "truncated" in r[1] for r in rows))


    def test_attach_truncated_middle_page_rejected(self):
        t = self._pack_task()
        with self.assertRaises(self.platform.PlatformError):
            self.store.attach_delivery(
                "pack1", "muse", "Muse", 1, 2, PackTest.PACK,
                truncated=True, execution_generation=self._gen,
                execution_nonce=self._nonce)
        self.assertEqual(self.store._row("pack1")["state"],
                         "claimed")
        pages = self.store._conn.execute(
            "SELECT COUNT(*) FROM delivery_pages WHERE task_id=?",
            (t["task_id"],)).fetchone()[0]
        self.assertEqual(pages, 0)
        rows = self.store._conn.execute(
            "SELECT verdict,reason FROM rsi_gate_audit "
            "WHERE gate='submit'").fetchall()
        self.assertTrue(any(r[0] == "reject" and
                            "truncated" in r[1] for r in rows))

    def test_attach_complete_page_hashes_audited(self):
        t = self._pack_task()
        r = self.store.attach_delivery(
            "pack1", "muse", "Muse", 1, 1, PackTest.PACK,
            execution_generation=self._gen,
            execution_nonce=self._nonce)
        self.assertTrue(r["complete"])
        rows = self.store._conn.execute(
            "SELECT reason FROM rsi_gate_audit "
            "WHERE verdict='pack_complete'").fetchall()
        self.assertEqual(len(rows), 1)
        self.assertIn("page_sha256=", rows[0][0])
        self.assertIn(rsi_gate.pack_digest(PackTest.PACK), rows[0][0])


    def test_verdict_ci_uses_target_branch(self):
        t = self.store.create_task(
            "p", GOAL, "muse1", "M1", reviewer_id="gpt",
            reviewer_name="GPT", title="dev task", created_by="muse")
        import time as _t
        now = _t.time()
        self.store._conn.execute(
            "INSERT INTO tasks(task_id,project_id,kind,parent_id,"
            "assignee_id,assignee_name,title,goal,state,round,"
            "max_rounds,commit_sha,created_at,updated_at) VALUES(?,"
            "?,?,?,?,?,?,?,?,?,?,?,?,?)",
            ("rev9", "p", "review", t["task_id"], "gpt", "GPT",
             "review", GOAL, "queued", 1, 10, SHA, now, now))
        self.store._conn.execute(
            "UPDATE tasks SET state='reviewing',branch='feat/x-1',"
            "commit_sha=? WHERE task_id=?", (SHA, t["task_id"]))
        self.store._conn.execute(
            "UPDATE tasks SET bound_generation=(SELECT attempt FROM "
            "tasks WHERE task_id=?) WHERE task_id='rev9'",
            (t["task_id"],))
        self.store._conn.commit()
        cl = self.store.claim_task("rev9", "gpt", "GPT")
        seen = {}
        orig_ci = rsi_gate.ci_verified_github
        orig_cfg = rsi_gate.github_configured
        rsi_gate.github_configured = lambda: True
        rsi_gate.ci_verified_github = (
            lambda repo, sha, branch="main", fetch=None:
            seen.update(repo=repo, sha=sha, branch=branch) or True)
        try:
            self.store.submit_verdict(
                "rev9", "gpt", "GPT", "approve", "ok",
                execution_generation=cl["execution_generation"],
                execution_nonce=cl["execution_nonce"])
        finally:
            rsi_gate.ci_verified_github = orig_ci
            rsi_gate.github_configured = orig_cfg
        self.assertEqual(seen["branch"], "feat/x-1")
        self.assertEqual(seen["sha"], SHA)

    def test_cancel_review_broken_chain_fail_closed(self):
        import mcp_top3
        t = self.store.create_task("p", "do thing", "muse1", "M1",
                                   reviewer_id="gpt",
                                   reviewer_name="GPT", title="w",
                                   created_by="muse")
        import time as _t
        now = _t.time()
        self.store._conn.execute(
            "INSERT INTO tasks(task_id,project_id,kind,parent_id,"
            "assignee_id,assignee_name,title,goal,state,round,"
            "max_rounds,created_at,updated_at) VALUES(?,?,?,?,?,?,?,"
            "?,?,?,?,?,?)",
            ("rev1", "p", "review", t["task_id"], "gpt", "GPT",
             "review", "g", "queued", 1, 10, now, now))
        self.store._conn.execute(
            "UPDATE tasks SET state='reviewing' WHERE task_id=?",
            (t["task_id"],))
        # break chain: tamper an existing audit row
        rsi_gate.audit_append(self.store._conn, "m", "dispatch",
                              t["task_id"], "pass", "")
        self.store._conn.commit()
        self.store._conn.execute(
            "UPDATE rsi_gate_audit SET reason='tampered' "
            "WHERE seq=(SELECT MAX(seq) FROM rsi_gate_audit)")
        self.store._conn.commit()
        agent = {"id": "owner", "name": "Owner", "scopes": ["owner"]}
        with self.assertRaises(GateRejected):
            mcp_top3.cancel_review(self.store, agent, "rev1", "dup")
        self.assertEqual(self.store._row("rev1")["state"], "queued")
        self.assertEqual(self.store._row(t["task_id"])["state"],
                         "reviewing")


class ApprovedDuplicateTest(unittest.TestCase):
    """Funk 2026-12-31: an already-APPROVE head must never be sent
    for review again (same FFI head was reviewed twice)."""

    def _conn_with_approved(self):
        conn = memdb()
        conn.execute(
            "CREATE TABLE tasks(task_id TEXT, project_id TEXT, "
            "commit_sha TEXT, verdict TEXT, created_at REAL)")
        conn.execute(
            "INSERT INTO tasks VALUES('t-approved','p',?,'approve',1)",
            (SHA,))
        conn.execute(
            "INSERT INTO tasks VALUES('t-rework','p',?,"
            "'changes_requested',2)", (SHA2,))
        conn.commit()
        return conn

    def test_approved_head_rejected_409_existing(self):
        conn = self._conn_with_approved()
        with self.assertRaises(GateRejected) as e:
            rsi_gate.assert_head_not_approved(conn, "p", SHA)
        self.assertEqual(e.exception.status, 409)
        self.assertEqual(e.exception.payload["existing_task_id"],
                         "t-approved")

    def test_other_head_and_rework_head_pass(self):
        conn = self._conn_with_approved()
        self.assertTrue(
            rsi_gate.assert_head_not_approved(conn, "p", SHA2))
        self.assertTrue(
            rsi_gate.assert_head_not_approved(conn, "p", "c" * 40))

    def test_other_project_passes(self):
        conn = self._conn_with_approved()
        self.assertTrue(
            rsi_gate.assert_head_not_approved(conn, "other", SHA))

    def test_no_tasks_table_or_bad_sha_passes(self):
        conn = memdb()
        self.assertTrue(
            rsi_gate.assert_head_not_approved(conn, "p", SHA))
        conn = self._conn_with_approved()
        self.assertTrue(
            rsi_gate.assert_head_not_approved(conn, "p", None))
        self.assertTrue(
            rsi_gate.assert_head_not_approved(conn, "p", "abc123"))


class StoreApprovedDuplicateTest(StoreRound6Test):
    def _insert_approved(self, task_id="approved1"):
        import time as _t
        now = _t.time()
        self.store._conn.execute(
            "INSERT INTO tasks(task_id,project_id,kind,parent_id,"
            "assignee_id,assignee_name,title,goal,state,round,"
            "max_rounds,commit_sha,verdict,created_at,updated_at) "
            "VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
            (task_id, "p", "work", None, "muse1", "M1", "done", GOAL,
             "approved", 1, 10, SHA, "approve", now, now))
        self.store._conn.commit()

    def test_submit_approved_head_rejected_no_review(self):
        t = self.store.create_task(
            "p", GOAL, "muse1", "M1", reviewer_id="gpt",
            reviewer_name="GPT", title="carry over",
            created_by="muse")
        self._insert_approved()
        cl = self.store.claim_task(t["task_id"], "muse1", "M1")
        with self.assertRaises(self.platform.PlatformError) as e:
            self.store.submit_work(
                t["task_id"], "muse1", "M1",
                f"done head: {SHA}", branch="feat/x-1", commit=SHA,
                execution_generation=cl["execution_generation"],
                execution_nonce=cl["execution_nonce"])
        self.assertEqual(e.exception.http_status, 409)
        self.assertEqual(self.store._row(t["task_id"])["state"],
                         "claimed")
        n = self.store._conn.execute(
            "SELECT COUNT(*) FROM tasks WHERE parent_id=?",
            (t["task_id"],)).fetchone()[0]
        self.assertEqual(n, 0)
        rows = self.store._conn.execute(
            "SELECT verdict,reason FROM rsi_gate_audit "
            "WHERE gate='submit'").fetchall()
        self.assertTrue(any(
            r[0] == "reject" and "already approved" in r[1]
            for r in rows))

    def test_attach_approved_head_rejected_no_review(self):
        t = self._pack_task()
        self._insert_approved()
        with self.assertRaises(self.platform.PlatformError) as e:
            self.store.attach_delivery(
                "pack1", "muse", "Muse", 1, 1, PackTest.PACK,
                execution_generation=self._gen,
                execution_nonce=self._nonce)
        self.assertEqual(e.exception.http_status, 409)
        self.assertEqual(self.store._row("pack1")["state"],
                         "claimed")
        n = self.store._conn.execute(
            "SELECT COUNT(*) FROM tasks WHERE parent_id=? "
            "AND kind='review'", (t["task_id"],)).fetchone()[0]
        self.assertEqual(n, 0)
        rows = self.store._conn.execute(
            "SELECT verdict,reason FROM rsi_gate_audit "
            "WHERE gate='submit'").fetchall()
        self.assertTrue(any(
            r[0] == "reject" and "already approved" in r[1]
            for r in rows))

    def test_rebind_approved_head_rejected_unapproved_passes(self):
        import hashlib
        t = self.store.create_task(
            "p", GOAL, "muse1", "M1", reviewer_id="gpt",
            reviewer_name="GPT", title="rebind carry over",
            created_by="muse")
        self._insert_approved()
        cl = self.store.claim_task(t["task_id"], "muse1", "M1")
        summary = f"done head: {SHA2}"
        self.store.submit_work(
            t["task_id"], "muse1", "M1", summary,
            branch="feat/x-1", commit=SHA2,
            execution_generation=cl["execution_generation"],
            execution_nonce=cl["execution_nonce"])
        row = self.store._row(t["task_id"])
        self.assertEqual(row["state"], "reviewing")
        anchor = hashlib.sha256(summary.encode("utf-8")).hexdigest()
        with self.assertRaises(self.platform.PlatformError) as e:
            self.store.rebind_submission(
                t["task_id"], "muse1", "M1",
                expected_version=row["version"], commit=SHA,
                reason="correct evidence", evidence_anchor=anchor,
                attempt_id="rebind-approved-1",
                execution_generation=cl["execution_generation"],
                execution_nonce=cl["execution_nonce"])
        self.assertEqual(e.exception.http_status, 409)
        after = self.store._row(t["task_id"])
        self.assertEqual(after["state"], "reviewing")
        self.assertEqual(after["commit_sha"], SHA2)
        self.assertEqual(after["version"], row["version"])
        n_review = self.store._conn.execute(
            "SELECT COUNT(*) FROM tasks WHERE parent_id=? "
            "AND kind='review'", (t["task_id"],)).fetchone()[0]
        self.assertEqual(n_review, 1)
        n_corr = self.store._conn.execute(
            "SELECT COUNT(*) FROM submission_corrections "
            "WHERE task_id=?", (t["task_id"],)).fetchone()[0]
        self.assertEqual(n_corr, 0)
        rows = self.store._conn.execute(
            "SELECT verdict,reason FROM rsi_gate_audit "
            "WHERE gate='review'").fetchall()
        self.assertTrue(any(
            r[0] == "reject" and "already approved" in r[1]
            for r in rows))
        # Unapproved head still passes the gate and rebinds.
        sha3 = "c" * 40
        result = self.store.rebind_submission(
            t["task_id"], "muse1", "M1",
            expected_version=after["version"], commit=sha3,
            reason="correct evidence", evidence_anchor=anchor,
            attempt_id="rebind-unapproved-1",
            execution_generation=cl["execution_generation"],
            execution_nonce=cl["execution_nonce"])
        self.assertTrue(result["ok"])
        self.assertEqual(result["commit_sha"], sha3)
        self.assertEqual(
            self.store._row(t["task_id"])["commit_sha"], sha3)


if __name__ == "__main__":
    unittest.main()

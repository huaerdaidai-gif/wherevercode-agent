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

    def test_missing_fields_reject(self):
        for goal in ("仓库 o/r 目标分支 feat/x 验收 report_progress",
                     f"仓库 o/r 基线 {SHA} 验收 report_progress",
                     f"基线 {SHA} 目标分支 feat/x 验收 report_progress",
                     f"仓库 o/r 基线 {SHA} 目标分支 feat/x 验收",
                     f"仓库 o/r 基线 {SHA} 目标分支 feat/x report_progress"):
            with self.assertRaises(GateRejected):
                rsi_gate.dispatch_validate(goal, "t")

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
        self.assertTrue(rsi_gate.submit_validate(SHA, "s",
                                                 branch="feat/x"))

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

if __name__ == "__main__":
    unittest.main()

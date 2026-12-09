#!/usr/bin/env python3
"""Tests for the additive seat-pool module."""
import os
import tempfile
import time
import unittest

import v5_platform
import seat_pool


class SeatPoolTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.mkdtemp(prefix="seat-pool-test-")
        self.store = v5_platform.Store(os.path.join(self.tmp, "test.db"))
        seat_pool.ensure_schema(self.store)

    def tearDown(self):
        self.store._conn.close()

    def test_group_member_add_list_remove(self):
        group = seat_pool.create_group(self.store, "group-label", "测试组", created_by="tester")
        first = seat_pool.add_member(
            self.store, group["pool_id"], "seat-one", alias="席位一",
            capabilities=["work", "review"], ordinal=0, quota_limit=10)
        second = seat_pool.add_member(
            self.store, group["pool_id"], "seat-two", alias="席位二",
            capabilities="work", ordinal=1, quota_limit=10)

        members = seat_pool.list_members(self.store, group["pool_id"])
        self.assertEqual([member["member_id"] for member in members],
                         [first["member_id"], second["member_id"]])

        removed = seat_pool.remove_member(self.store, first["member_id"])
        self.assertEqual(removed["status"], seat_pool.DISABLED)
        active = seat_pool.list_members(self.store, group["pool_id"], eligible_only=True)
        self.assertEqual([member["member_id"] for member in active], [second["member_id"]])

    def test_quota_accounting_exhaustion_and_switch(self):
        group = seat_pool.create_group(self.store, "quota-label", "额度组")
        first = seat_pool.add_member(
            self.store, group["pool_id"], "seat-one", capabilities="work",
            ordinal=0, quota_limit=10)
        second = seat_pool.add_member(
            self.store, group["pool_id"], "seat-two", capabilities="work",
            ordinal=1, quota_limit=10)

        updated = seat_pool.report_quota(self.store, first["member_id"], used_units=7)
        self.assertEqual(updated["used_quota"], 7)
        self.assertEqual(updated["remaining_quota"], 3)
        self.assertEqual(updated["status"], seat_pool.ACTIVE)

        selected = seat_pool.select_seat(self.store, group["pool_id"], "work")
        self.assertTrue(selected["selected"])
        self.assertEqual(selected["member"]["member_id"], first["member_id"])

        seat_pool.report_quota(self.store, first["member_id"], used_units=3)
        exhausted = seat_pool.get_member(self.store, first["member_id"])
        self.assertEqual(exhausted["status"], seat_pool.EXHAUSTED)
        self.assertEqual(exhausted["remaining_quota"], 0)

        switched = seat_pool.select_seat(self.store, group["pool_id"], "work")
        self.assertTrue(switched["selected"])
        self.assertEqual(switched["member"]["member_id"], second["member_id"])

    def test_capability_filter_for_work_and_review(self):
        group = seat_pool.create_group(self.store, "capability-label", "能力组")
        review_only = seat_pool.add_member(
            self.store, group["pool_id"], "review-seat", capabilities="review",
            ordinal=0, quota_limit=10)
        work_only = seat_pool.add_member(
            self.store, group["pool_id"], "work-seat", capabilities="work",
            ordinal=1, quota_limit=10)

        work = seat_pool.select_seat(self.store, group["pool_id"], "work")
        self.assertTrue(work["selected"])
        self.assertEqual(work["member"]["member_id"], work_only["member_id"])

        review = seat_pool.select_seat(self.store, group["pool_id"], "review")
        self.assertTrue(review["selected"])
        self.assertEqual(review["member"]["member_id"], review_only["member_id"])

    def test_failure_cooldown_skips_member_then_recovers(self):
        group = seat_pool.create_group(self.store, "cooldown-label", "冷却组")
        member = seat_pool.add_member(
            self.store, group["pool_id"], "cooldown-seat", capabilities="work",
            quota_limit=10)

        failed = seat_pool.record_failure(self.store, member["member_id"], "临时失败", 300)
        self.assertEqual(failed["status"], seat_pool.COOLDOWN)
        during = seat_pool.select_seat(self.store, group["pool_id"], "work")
        self.assertFalse(during["selected"])
        self.assertEqual(during["reason"], f"号池组 {group['pool_id']} 没有可承接 work 的额度充足席位")

        past = time.time() - 1
        self.store._conn.execute(
            "UPDATE seat_pool_members SET cooldown_until=? WHERE member_id=?",
            (past, member["member_id"]))
        self.store._conn.commit()

        recovered = seat_pool.select_seat(self.store, group["pool_id"], "work")
        self.assertTrue(recovered["selected"])
        self.assertEqual(recovered["member"]["member_id"], member["member_id"])

    def test_quota_reset_restores_member(self):
        group = seat_pool.create_group(self.store, "reset-label", "重置组")
        member = seat_pool.add_member(
            self.store, group["pool_id"], "reset-seat", capabilities="review",
            quota_limit=10)
        seat_pool.report_quota(self.store, member["member_id"], used_units=10)
        exhausted = seat_pool.get_member(self.store, member["member_id"])
        self.assertEqual(exhausted["status"], seat_pool.EXHAUSTED)

        self.store._conn.execute(
            "UPDATE seat_pool_members SET quota_reset_at=? WHERE member_id=?",
            (time.time() - 1, member["member_id"]))
        self.store._conn.commit()
        restored = seat_pool.report_quota(self.store, member["member_id"], used_units=0)
        self.assertEqual(restored["used_quota"], 0)
        self.assertEqual(restored["remaining_quota"], 10)
        self.assertEqual(restored["status"], seat_pool.ACTIVE)

    def test_disabled_group_and_invalid_task_type(self):
        group = seat_pool.create_group(self.store, "disabled-label", "停用组")
        seat_pool.add_member(self.store, group["pool_id"], "disabled-seat",
                             capabilities="work", quota_limit=10)
        self.store._conn.execute(
            "UPDATE seat_pool_groups SET status=? WHERE pool_id=?",
            (seat_pool.DISABLED, group["pool_id"]))
        self.store._conn.commit()

        result = seat_pool.select_seat(self.store, group["pool_id"], "work")
        self.assertFalse(result["selected"])
        self.assertEqual(result["reason"], "号池组已停用")

        with self.assertRaises(ValueError):
            seat_pool.select_seat(self.store, group["pool_id"], "pack")


if __name__ == "__main__":
    unittest.main()

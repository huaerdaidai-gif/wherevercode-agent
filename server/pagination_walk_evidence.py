# Pagination completeness evidence (release task 02548fcc round 2,
# Claude re-review item 4): seed 250 seat instances and 250 message
# claims, then walk supervision_snapshot page by page over HTTP
# printing every page's size and running totals. Completeness =
# 250 unique instances and 250 unique claims, zero duplicates.
import sys

sys.path.insert(0, ".")
from test_snapshot_bounds import TestSnapshotBounds


class Walk(TestSnapshotBounds):
    def runTest(self):
        for i in range(250):
            self._sql(
                "INSERT INTO seat_instances (agent_id, instance_id,"
                " last_seen, created_at, updated_at)"
                " VALUES ('bulk-agent', ?, 1.0, 1.0, 1.0)",
                (f"inst-{i:04d}",))
        for i in range(250):
            self._sql(
                "INSERT INTO message_claims (channel_id, message_id,"
                " seat_id, state, updated_at)"
                " VALUES (?, ?, 'seat', 'claimed', 1.0)",
                (f"ch-{i:04d}", f"m-{i}"))

        seen, cursor, page_no = [], None, 0
        while True:
            args = {} if cursor is None else {"instances_after": cursor}
            res = self.snap(self.owner, **args)
            page = [i for i in res["instances"]
                    if i["agent_id"] == "bulk-agent"]
            page_no += 1
            seen += [(i["agent_id"], i["instance_id"]) for i in page]
            print(f"instances page {page_no}: +{len(page)} "
                  f"(total {len(seen)}), envelope_chars<=6000, "
                  f"next={res['next_instances_after']}")
            cursor = res["next_instances_after"]
            if cursor is None:
                break
        assert len(seen) == 250, len(seen)
        assert len(set(seen)) == 250
        assert {k[1] for k in seen} == {f"inst-{i:04d}" for i in range(250)}
        print(f"INSTANCES COMPLETE: 250/250 unique over {page_no} pages")

        seen, cursor, page_no = [], None, 0
        while True:
            args = {} if cursor is None else {"claims_after": cursor}
            res = self.snap(self.owner, **args)
            page = [c for c in res["claims"]
                    if c["channel_id"].startswith("ch-")]
            page_no += 1
            # Snapshot claims aggregate by (channel_id, state)
            # with a count n; each seeded channel carries n=1.
            assert all(c["n"] == 1 for c in page)
            seen += [c["channel_id"] for c in page]
            print(f"claims page {page_no}: +{len(page)} "
                  f"(total {len(seen)}), "
                  f"next={res['next_claims_after']}")
            cursor = res["next_claims_after"]
            if cursor is None:
                break
        assert len(seen) == 250, len(seen)
        assert len(set(seen)) == 250
        assert set(seen) == {f"ch-{i:04d}" for i in range(250)}
        print(f"CLAIMS COMPLETE: 250/250 unique over {page_no} pages")
        print("PAGINATION WALK: PASS")


if __name__ == "__main__":
    case = Walk("runTest")
    case.setUp()
    try:
        case.runTest()
    finally:
        case.tearDown()

import unittest

from mcp_governance import (
    ToolTelemetry, annotate_tool_defs, catalog_gap_report,
    resolve_worker_profile, search_tools,
)


class GovernanceCatalogTests(unittest.TestCase):
    def test_annotations_are_additive_and_safe(self):
        defs = [{"name": "github_read_file", "description": "read"},
                {"name": "github_commit_files", "description": "write"}]
        out = annotate_tool_defs(defs)
        self.assertEqual(defs[0], {"name": "github_read_file", "description": "read"})
        self.assertTrue(out[0]["annotations"]["readOnlyHint"])
        self.assertFalse(out[1]["annotations"]["readOnlyHint"])
        self.assertTrue(out[1]["annotations"]["destructiveHint"])

    def test_search_is_bounded_and_matches_metadata(self):
        defs = [{"name": "github_read_file", "description": "read source"},
                {"name": "heartbeat", "description": "renew lease"}]
        self.assertEqual([x["name"] for x in search_tools(defs, "source")],
                         ["github_read_file"])
        self.assertEqual(len(search_tools(defs, limit=1)), 1)

    def test_telemetry_aggregates_by_seat_and_tool(self):
        telemetry = ToolTelemetry()
        telemetry.record("manus-2", "tools/call", 2.5, output_bytes=10)
        telemetry.record("manus-2", "tools/call", 1.5, error=True, output_bytes=3)
        self.assertEqual(telemetry.snapshot(), [{"seat": "manus-2", "tool": "tools/call",
            "calls": 2, "errors": 1, "duration_ms": 4.0, "output_bytes": 13}])

    def test_named_seat_aliases_include_instance_suffixes(self):
        self.assertEqual(resolve_worker_profile({"id": "manus-2"}), "worker_core")
        self.assertEqual(resolve_worker_profile({"name": "ChatGPT"}), "worker_review")
        self.assertEqual(resolve_worker_profile({"id": "xiaodou-1"}), "worker_review")
        self.assertEqual(resolve_worker_profile({"id": "trae"}), "worker_review")
        self.assertEqual(resolve_worker_profile({"id": "muse"}), "worker_code")
        self.assertEqual(resolve_worker_profile({"id": "agy-prod"}), "worker_core")
        self.assertEqual(resolve_worker_profile({"id": "admin"}), "worker_full")
        self.assertEqual(resolve_worker_profile({"id": "agyx"}), "worker_full")

    def test_catalog_gap_report_is_set_derived_and_reasoned(self):
        defs = [{"name": "worker"}, {"name": "github_write"},
                {"name": "agent_channel_delete"}]
        gaps = catalog_gap_report(defs, {"worker"})
        self.assertEqual([item["name"] for item in gaps],
                         ["agent_channel_delete", "github_write"])
        self.assertTrue(all(item["reason"] for item in gaps))


if __name__ == "__main__":
    unittest.main()

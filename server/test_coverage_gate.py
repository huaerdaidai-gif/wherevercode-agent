import json
import os
import tempfile
import unittest

from scripts import check_coverage


class CoverageGateTests(unittest.TestCase):
    def test_coverage_py_pass_and_fail_threshold(self):
        with tempfile.TemporaryDirectory() as tmp:
            report = os.path.join(tmp, "cov.json")
            summary_md = os.path.join(tmp, "summary.md")
            out_json = os.path.join(tmp, "out.json")
            with open(report, "w", encoding="utf-8") as fh:
                json.dump(
                    {
                        "totals": {"covered_lines": 60, "num_statements": 100},
                        "files": {
                            "server/hand_server.py": {
                                "summary": {"covered_lines": 60, "num_statements": 100}
                            }
                        },
                    },
                    fh,
                )
            rc_pass = check_coverage.main(
                [
                    "--format", "coverage-py",
                    "--input", report,
                    "--suite", "Server",
                    "--min", "55",
                    "--summary-file", summary_md,
                    "--json-out", out_json,
                ]
            )
            self.assertEqual(rc_pass, 0)
            with open(out_json, encoding="utf-8") as fh:
                payload = json.load(fh)
            self.assertTrue(payload["passed"])
            self.assertAlmostEqual(payload["line_coverage_percent"], 60.0)
            with open(summary_md, encoding="utf-8") as fh:
                self.assertIn("PASS", fh.read())

            rc_fail = check_coverage.main(
                [
                    "--format", "coverage-py",
                    "--input", report,
                    "--suite", "Server",
                    "--min", "65",
                    "--summary-file", summary_md,
                    "--json-out", out_json,
                ]
            )
            self.assertEqual(rc_fail, 1)
            with open(out_json, encoding="utf-8") as fh:
                payload_fail = json.load(fh)
            self.assertFalse(payload_fail["passed"])
            with open(summary_md, encoding="utf-8") as fh:
                self.assertIn("FAIL", fh.read())

    def test_jacoco_xml_parsing_and_threshold(self):
        xml_body = """<?xml version="1.0" encoding="UTF-8"?>
<report name="app">
  <package name="wherevercode/agent">
    <sourcefile name="Foo.kt">
      <counter type="LINE" missed="20" covered="30"/>
    </sourcefile>
    <sourcefile name="Bar.kt">
      <counter type="LINE" missed="50" covered="0"/>
    </sourcefile>
  </package>
  <counter type="INSTRUCTION" missed="10" covered="90"/>
  <counter type="LINE" missed="70" covered="30"/>
</report>
"""
        with tempfile.TemporaryDirectory() as tmp:
            report = os.path.join(tmp, "jacoco.xml")
            with open(report, "w", encoding="utf-8") as fh:
                fh.write(xml_body)
            self.assertEqual(
                check_coverage.main(["--format", "jacoco", "--input", report, "--suite", "Android", "--min", "25"]),
                0,
            )
            self.assertEqual(
                check_coverage.main(["--format", "jacoco", "--input", report, "--suite", "Android", "--min", "35"]),
                1,
            )

    def test_llvm_cov_filtering_and_threshold(self):
        llvm_json = {
            "data": [
                {
                    "files": [
                        {
                            "filename": "/repo/ios/WhereverCodeAgent/Services/McpClient.swift",
                            "summary": {"lines": {"count": 100, "covered": 70}},
                        },
                        {
                            "filename": "/repo/ios/WhereverCodeAgentTests/Phase2Tests.swift",
                            "summary": {"lines": {"count": 100, "covered": 10}},
                        },
                    ],
                    "totals": {"lines": {"count": 200, "covered": 80}},
                }
            ]
        }
        with tempfile.TemporaryDirectory() as tmp:
            report = os.path.join(tmp, "llvm.json")
            with open(report, "w", encoding="utf-8") as fh:
                json.dump(llvm_json, fh)
            self.assertEqual(
                check_coverage.main(
                    [
                        "--format", "llvm-cov",
                        "--input", report,
                        "--suite", "iOS SPM",
                        "--include-substr", "WhereverCodeAgent/",
                        "--exclude-substr", "Tests/",
                        "--min", "65",
                    ]
                ),
                0,
            )
            self.assertEqual(
                check_coverage.main(
                    [
                        "--format", "llvm-cov",
                        "--input", report,
                        "--suite", "iOS SPM",
                        "--include-substr", "WhereverCodeAgent/",
                        "--exclude-substr", "Tests/",
                        "--min", "75",
                    ]
                ),
                1,
            )

    def test_xccov_target_filter_and_threshold(self):
        xccov_json = {
            "targets": [
                {
                    "name": "WhereverCodeAgent.app",
                    "coveredLines": 40,
                    "executableLines": 100,
                    "files": [
                        {"name": "SettingsView.swift", "coveredLines": 40, "executableLines": 100}
                    ],
                },
                {
                    "name": "WhereverCodeAgentTests.xctest",
                    "coveredLines": 95,
                    "executableLines": 100,
                    "files": [],
                },
            ]
        }
        with tempfile.TemporaryDirectory() as tmp:
            report = os.path.join(tmp, "xccov.json")
            with open(report, "w", encoding="utf-8") as fh:
                json.dump(xccov_json, fh)
            self.assertEqual(
                check_coverage.main(
                    [
                        "--format", "xccov",
                        "--input", report,
                        "--suite", "iOS App",
                        "--target", "WhereverCodeAgent.app",
                        "--min", "35",
                    ]
                ),
                0,
            )
            self.assertEqual(
                check_coverage.main(
                    [
                        "--format", "xccov",
                        "--input", report,
                        "--suite", "iOS App",
                        "--target", "WhereverCodeAgent.app",
                        "--min", "45",
                    ]
                ),
                1,
            )

    def test_zero_lines_always_fails(self):
        with tempfile.TemporaryDirectory() as tmp:
            report = os.path.join(tmp, "empty.json")
            with open(report, "w", encoding="utf-8") as fh:
                json.dump({"totals": {"covered_lines": 0, "num_statements": 0}, "files": {}}, fh)
            self.assertEqual(
                check_coverage.main(["--format", "coverage-py", "--input", report, "--suite", "Empty", "--min", "0"]),
                1,
            )


if __name__ == "__main__":
    unittest.main()

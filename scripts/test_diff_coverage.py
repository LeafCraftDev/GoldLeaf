#!/usr/bin/env python3
"""Unit tests for GoldLeaf scripts/diff_coverage.py."""

from __future__ import annotations

import sys
import tempfile
import unittest
from pathlib import Path

SCRIPTS_DIR = Path(__file__).resolve().parent
if str(SCRIPTS_DIR) not in sys.path:
    sys.path.insert(0, str(SCRIPTS_DIR))

import diff_coverage as dc  # noqa: E402


SAMPLE_JACOCO_XML = """<?xml version="1.0" encoding="UTF-8"?>
<report name="folia-server">
  <package name="dev/leafcraft/goldleaf/sharding">
    <sourcefile name="GoldLeafShardLeaseTable.java">
      <line nr="10" mi="0" ci="3" mb="0" cb="0"/>
      <line nr="11" mi="0" ci="4" mb="0" cb="0"/>
      <line nr="12" mi="5" ci="0" mb="0" cb="0"/>
      <line nr="13" mi="0" ci="2" mb="0" cb="0"/>
      <line nr="14" mi="0" ci="2" mb="0" cb="0"/>
    </sourcefile>
  </package>
</report>
"""


class GoldLeafDiffCoverageTest(unittest.TestCase):
    def test_diff_coverage_passes_at_80_percent_and_fails_below(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            xml = Path(tmp) / "jacocoTestReport.xml"
            xml.write_text(SAMPLE_JACOCO_XML, encoding="utf-8")
            cov = dc.load_coverage([xml])

        diff_pass = {
            "folia-server/src/main/java/dev/leafcraft/goldleaf/sharding/GoldLeafShardLeaseTable.java": {10, 11, 12, 13, 14}
        }
        covered, total, uncovered, passed = dc.evaluate_diff_coverage(diff_pass, cov, 0.80)
        self.assertEqual((covered, total), (4, 5))
        self.assertTrue(passed)
        self.assertEqual(len(uncovered), 1)

        diff_fail = {
            "folia-server/src/main/java/dev/leafcraft/goldleaf/sharding/GoldLeafShardLeaseTable.java": {11, 12}
        }
        covered2, total2, _, passed2 = dc.evaluate_diff_coverage(diff_fail, cov, 0.80)
        self.assertEqual((covered2, total2), (1, 2))
        self.assertFalse(passed2)

    def test_parses_paperweight_patch_inner_java_lines(self) -> None:
        patch = """--- a/dev/leafcraft/goldleaf/sharding/GoldLeafShardLeaseTable.java
+++ b/dev/leafcraft/goldleaf/sharding/GoldLeafShardLeaseTable.java
@@ -10,2 +10,3 @@
 context line
+added line 11
+added line 12
"""
        parsed = dc.parse_patch_inner_java_lines(patch)
        self.assertEqual(
            parsed["dev/leafcraft/goldleaf/sharding/GoldLeafShardLeaseTable.java"],
            {11, 12},
        )


if __name__ == "__main__":
    unittest.main()

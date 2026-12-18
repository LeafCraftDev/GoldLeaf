#!/usr/bin/env python3
"""Unit tests for GoldLeaf scripts/pr_intake_gate.py."""

from __future__ import annotations

import sys
import unittest
from pathlib import Path

SCRIPTS_DIR = Path(__file__).resolve().parent
if str(SCRIPTS_DIR) not in sys.path:
    sys.path.insert(0, str(SCRIPTS_DIR))

import pr_intake_gate as gate  # noqa: E402


GOOD_BODY = """## Summary & Scope
Fix shard lease timeout rounding in `GoldLeafShardLeaseTable`.

## Linked Issue / Requirements
- Fixes #88 (`REQ-GL-SHARD-005`, `goldleaf-ADR-036`)

## Type of Change
- [x] Bug fix

## Empirical Evidence & Root Cause (Rule D-012)
Confirmed by failing JUnit test `GoldLeafShardLeaseTableTest#expiresAtExactBoundary` and 60 s JFR capture showing stalled lease reaps.

## Verification Commands & Receipts (Gate 8)
- `./gradlew :folia-server:test --tests "*GoldLeafShardLeaseTableTest" --console=plain -q` -> PASS
"""


class GoldLeafPrIntakeGateTest(unittest.TestCase):
    def test_valid_goldleaf_pr_passes_and_emits_diff_pit_targets(self) -> None:
        diff = """+++ b/folia-server/src/main/java/dev/leafcraft/goldleaf/sharding/GoldLeafShardLeaseTable.java
@@ -40,0 +41,1 @@
+        if (remaining <= 0L) return true;
+++ b/folia-server/src/test/java/dev/leafcraft/goldleaf/sharding/GoldLeafShardLeaseTableTest.java
@@ -12,0 +13,4 @@
+    @Test
+    void expiresAtExactBoundary() {
+        assertTrue(table.isExpired(0L));
+    }
"""
        report = gate.evaluate_pr(
            changed_paths=[
                "folia-server/src/main/java/dev/leafcraft/goldleaf/sharding/GoldLeafShardLeaseTable.java",
                "folia-server/src/test/java/dev/leafcraft/goldleaf/sharding/GoldLeafShardLeaseTableTest.java",
            ],
            file_diffs=gate.parse_unified_diff(diff),
            commit_messages="Fix boundary expiry",
            pr_body=GOOD_BODY,
            pr_title="fix: shard lease boundary",
        )
        self.assertEqual(report["status"], "PASS", report["findings"])
        self.assertEqual(
            report["pit_targets"],
            ["dev.leafcraft.goldleaf.sharding.GoldLeafShardLeaseTable*"],
        )
        self.assertEqual(
            report["pit_tests"],
            ["dev.leafcraft.goldleaf.sharding.*"],
        )

    def test_immutable_folia_base_patch_fails_intake_004(self) -> None:
        report = gate.evaluate_pr(
            changed_paths=[
                "folia-server/minecraft-patches/features/0002-Region-Threading-Base.patch",
                "folia-server/src/test/java/dev/leafcraft/goldleaf/DummyTest.java",
            ],
            file_diffs=[],
            commit_messages="Edit base patch",
            pr_body=GOOD_BODY,
        )
        self.assertEqual(report["status"], "FAIL")
        self.assertIn("INTAKE-004", {f["code"] for f in report["findings"]})

    def test_native_change_without_design_ref_fails_intake_005(self) -> None:
        body = """## Summary & Scope
Tweak native kernel loop unrolling for speed.

## Type of Change
- [x] Performance

## Empirical Evidence & Root Cause (Rule D-012)
Benchmark run shows 1.3x speedup with ASan clean.

## Verification Commands & Receipts (Gate 8)
- `./gradlew :folia-server:testGoldLeafNativeSanitizers` -> PASS
"""
        report = gate.evaluate_pr(
            changed_paths=[
                "folia-server/native/goldleaf_native_avx2.c",
                "folia-server/native/test_goldleaf_native_sanitizers.c",
            ],
            file_diffs=[],
            commit_messages="Unroll AVX2 loop",
            pr_body=body,
            pr_title="perf: unroll loop",
        )
        self.assertEqual(report["status"], "FAIL")
        self.assertIn("INTAKE-005", {f["code"] for f in report["findings"]})

    def test_owner_bypass_and_honeypot_routing(self) -> None:
        owner_report = gate.evaluate_pr(
            changed_paths=["folia-server/src/main/java/dev/leafcraft/goldleaf/sharding/GoldLeafShardLeaseTable.java"],
            file_diffs=[],
            commit_messages="Owner quick fix",
            pr_body="[skip-intake] [skip-heavy-ci]",
            pr_author="LeafCraftDev",
            repo_owner="LeafCraftDev",
            author_association="OWNER",
        )
        self.assertEqual(owner_report["status"], "PASS")
        self.assertTrue(owner_report["bypassed"])
        self.assertTrue(owner_report["heavy_bypassed"])
        self.assertEqual(owner_report["pit_targets"], [])

        tripped = gate.evaluate_pr(
            changed_paths=[
                "folia-server/src/main/java/dev/leafcraft/goldleaf/sharding/GoldLeafShardLeaseTable.java",
                "folia-server/src/test/java/dev/leafcraft/goldleaf/sharding/GoldLeafShardLeaseTableTest.java",
            ],
            file_diffs=[],
            commit_messages="Fix",
            pr_body=GOOD_BODY + "\nCONFIRM-UNVERIFIED-TEMPLATE-SCAN\n",
        )
        self.assertEqual(tripped["status"], "PASS")
        self.assertEqual(tripped["route_tier"], "honeypot-triage")
        self.assertTrue(tripped["honeypot_triggered"])

    def test_docs_diff_triggers_intake_006_on_definitions_drift(self) -> None:
        import tempfile

        with tempfile.TemporaryDirectory() as td:
            root = Path(td)
            (root / "docs").mkdir(parents=True)
            (root / "docs" / "DEFINITIONS.md").write_text(
                "# Definitions\n\n#### S-004\n\n- **Kind:** `prohibition`\n- **Definition:** Fail closed.\n",
                encoding="utf-8",
            )
            (root / "AGENTS.md").write_text("# Agents\n\nBroken: [nope](docs/MISSING.md)\n", encoding="utf-8")
            report = gate.evaluate_pr(
                changed_paths=["AGENTS.md"],
                file_diffs=[],
                commit_messages="Update agents doc",
                pr_body=GOOD_BODY,
                repo_root=root,
            )
            self.assertEqual(report["status"], "FAIL")
            self.assertIn("INTAKE-006", {f["code"] for f in report["findings"]})


if __name__ == "__main__":
    unittest.main()

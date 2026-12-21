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

    def test_owned_folia_base_patch_edit_with_test_passes(self) -> None:
        report = gate.evaluate_pr(
            changed_paths=[
                "folia-server/paper-patches/features/0001-Region-Threading-Base.patch",
                "folia-server/src/test/java/dev/leafcraft/goldleaf/DummyTest.java",
            ],
            file_diffs=[],
            commit_messages="Update directly-maintained Folia base patch",
            pr_body=GOOD_BODY,
        )
        self.assertEqual(report["status"], "PASS", report["findings"])

    def test_ai_trailer_fails_intake_004(self) -> None:
        report = gate.evaluate_pr(
            changed_paths=[
                "folia-server/src/main/java/dev/leafcraft/goldleaf/Dummy.java",
                "folia-server/src/test/java/dev/leafcraft/goldleaf/DummyTest.java",
            ],
            file_diffs=[],
            commit_messages="Fix\n\nCo-authored-by: Claude <noreply@anthropic.com>",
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
            (root / "README.md").write_text("# GoldLeaf\n\nBroken: [nope](docs/MISSING.md)\n", encoding="utf-8")
            report = gate.evaluate_pr(
                changed_paths=["README.md"],
                file_diffs=[],
                commit_messages="Update readme doc",
                pr_body=GOOD_BODY,
                repo_root=root,
            )
            self.assertEqual(report["status"], "FAIL")
            self.assertIn("INTAKE-006", {f["code"] for f in report["findings"]})

    def test_access_order_linked_hashmap_lru_fails_intake_004_single_and_multiline_including_anvil_api(self) -> None:
        # Single-line access-order LinkedHashMap(..., true) in api/anvil-api without D-011 justification -> FAIL
        single_line_diff = """+++ b/api/anvil-api/src/main/java/io/github/dailystruggle/anvil/audit/LcauArchiveEngine.java
@@ -100,0 +101,1 @@
+  private final Map<Long, FileChannel> channels = new LinkedHashMap<>(64, 0.75f, true);
"""
        report_single = gate.evaluate_pr(
            changed_paths=[
                "api/anvil-api/src/main/java/io/github/dailystruggle/anvil/audit/LcauArchiveEngine.java",
                "api/anvil-api/src/test/java/io/github/dailystruggle/anvil/audit/LcauSplitPlaneSidecarTest.java",
            ],
            file_diffs=gate.parse_unified_diff(single_line_diff),
            commit_messages="Cap channels",
            pr_body=GOOD_BODY,
        )
        self.assertEqual(report_single["status"], "FAIL")
        self.assertIn("INTAKE-004", {f["code"] for f in report_single["findings"]})
        self.assertIn("anvil-api", report_single["stats"]["prod_layers"])

        # Multi-line access-order LinkedHashMap(..., true) without D-011 justification -> FAIL
        multiline_diff = """+++ b/api/anvil-api/src/main/java/io/github/dailystruggle/anvil/pitr/LcpSlabPool.java
@@ -90,0 +91,2 @@
+  private final Map<Integer, FileChannel> readChannels =
+      new LinkedHashMap<>(64, 0.75f, true);
"""
        report_multi = gate.evaluate_pr(
            changed_paths=[
                "api/anvil-api/src/main/java/io/github/dailystruggle/anvil/pitr/LcpSlabPool.java",
                "api/anvil-api/src/test/java/io/github/dailystruggle/anvil/pitr/LcpFormatAndFaultIsolationTest.java",
            ],
            file_diffs=gate.parse_unified_diff(multiline_diff),
            commit_messages="Cap slab channels",
            pr_body=GOOD_BODY,
        )
        self.assertEqual(report_multi["status"], "FAIL")
        self.assertIn("INTAKE-004", {f["code"] for f in report_multi["findings"]})

        # Same construct WITH explicit Rule D-011 / revisitation justification -> PASS
        justified_diff = """+++ b/api/anvil-api/src/main/java/io/github/dailystruggle/anvil/pitr/LcpSlabPool.java
@@ -90,0 +91,2 @@
+  // Rule D-011 justified hot working set revisitation
+  private final Map<Integer, FileChannel> readChannels = new LinkedHashMap<>(64, 0.75f, true);
"""
        report_ok = gate.evaluate_pr(
            changed_paths=[
                "api/anvil-api/src/main/java/io/github/dailystruggle/anvil/pitr/LcpSlabPool.java",
                "api/anvil-api/src/test/java/io/github/dailystruggle/anvil/pitr/LcpFormatAndFaultIsolationTest.java",
            ],
            file_diffs=gate.parse_unified_diff(justified_diff),
            commit_messages="Justified cache",
            pr_body=GOOD_BODY,
        )
        self.assertEqual(report_ok["status"], "PASS", report_ok["findings"])

    def test_collect_sibling_anvil_api_diffs_detects_unjustified_lru_in_sibling_monorepo(self) -> None:
        import subprocess
        import tempfile

        with tempfile.TemporaryDirectory() as td:
            mono = Path(td)
            subprocess.run(["git", "init", "-q"], cwd=str(mono), check=True)
            subprocess.run(["git", "config", "user.email", "test@example.com"], cwd=str(mono), check=True)
            subprocess.run(["git", "config", "user.name", "Test"], cwd=str(mono), check=True)

            goldleaf = mono / "GoldLeaf"
            goldleaf.mkdir()
            anvil_src = mono / "api" / "anvil-api" / "src" / "main" / "java" / "io" / "example"
            anvil_src.mkdir(parents=True)
            sample_java = anvil_src / "SamplePool.java"
            sample_java.write_text("package io.example;\nclass SamplePool {}\n", encoding="utf-8")
            subprocess.run(["git", "add", "."], cwd=str(mono), check=True)
            subprocess.run(["git", "commit", "-q", "-m", "init"], cwd=str(mono), check=True)

            # Introduce an unjustified access-order LRU in sibling api/anvil-api
            sample_java.write_text(
                "package io.example;\n"
                "import java.util.LinkedHashMap;\n"
                "class SamplePool {\n"
                "  final LinkedHashMap<Long, Object> c = new LinkedHashMap<>(64, 0.75f, true);\n"
                "}\n",
                encoding="utf-8",
            )
            anvil_paths, anvil_diffs = gate.collect_sibling_anvil_api_diffs(goldleaf)
            self.assertEqual(
                anvil_paths,
                ["api/anvil-api/src/main/java/io/example/SamplePool.java"],
            )
            report = gate.evaluate_pr(
                changed_paths=anvil_paths,
                file_diffs=anvil_diffs,
                commit_messages="Edit sibling anvil-api",
                pr_body=GOOD_BODY,
            )
            self.assertEqual(report["status"], "FAIL")
            codes = {f["code"] for f in report["findings"]}
            self.assertIn("INTAKE-002", codes)
            self.assertIn("INTAKE-004", codes)

    def test_false_positive_boundaries_for_cli_daemon_patch_deletions_and_py_fixtures(self) -> None:
        phase_label = "Ph" + "ase 1"
        diff = f"""\\
diff --git a/folia-server/src/main/java/dev/leafcraft/goldleaf/storage/SampleCli.java b/folia-server/src/main/java/dev/leafcraft/goldleaf/storage/SampleCli.java
--- a/folia-server/src/main/java/dev/leafcraft/goldleaf/storage/SampleCli.java
+++ b/folia-server/src/main/java/dev/leafcraft/goldleaf/storage/SampleCli.java
@@ -1,0 +1,2 @@
+System.out.println("ok");
+System.err.println("err");
diff --git a/storage-daemon/src/main/java/dev/leafcraft/goldleaf/storagedaemon/Pacer.java b/storage-daemon/src/main/java/dev/leafcraft/goldleaf/storagedaemon/Pacer.java
--- a/storage-daemon/src/main/java/dev/leafcraft/goldleaf/storagedaemon/Pacer.java
+++ b/storage-daemon/src/main/java/dev/leafcraft/goldleaf/storagedaemon/Pacer.java
@@ -1,0 +1,1 @@
+Thread.sleep(5L);
diff --git a/folia-server/minecraft-patches/features/0099-Cleanup.patch b/folia-server/minecraft-patches/features/0099-Cleanup.patch
--- /dev/null
+++ b/folia-server/minecraft-patches/features/0099-Cleanup.patch
@@ -0,0 +1,2 @@
+-        // {phase_label} old comment removed
++        // Pass 1 domain comment added
diff --git a/scripts/test_sample_gate.py b/scripts/test_sample_gate.py
--- a/scripts/test_sample_gate.py
+++ b/scripts/test_sample_gate.py
@@ -1,0 +1,3 @@
+def test_disabled_fixture():
+    sample = "@Disabled\\n"
+    assert sample
"""
        report = gate.evaluate_pr(
            changed_paths=[
                "folia-server/src/main/java/dev/leafcraft/goldleaf/storage/SampleCli.java",
                "storage-daemon/src/main/java/dev/leafcraft/goldleaf/storagedaemon/Pacer.java",
                "folia-server/minecraft-patches/features/0099-Cleanup.patch",
                "scripts/test_sample_gate.py",
            ],
            file_diffs=gate.parse_unified_diff(diff),
            commit_messages="Refine intake gate false positives",
            pr_body=GOOD_BODY,
        )
        self.assertEqual(report["status"], "PASS", report["findings"])


if __name__ == "__main__":
    unittest.main()

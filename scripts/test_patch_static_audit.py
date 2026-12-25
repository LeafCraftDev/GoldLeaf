#!/usr/bin/env python3
"""Unit tests for GoldLeaf patch-hunk static analysis (patch_static_audit.py)."""

from __future__ import annotations

import json
import tempfile
import unittest
from pathlib import Path

import patch_static_audit as psa


class PatchStaticAuditTest(unittest.TestCase):
    def _write_patch(self, root: Path, rel: str, content: str) -> Path:
        p = root / rel
        p.parent.mkdir(parents=True, exist_ok=True)
        p.write_text(content, encoding="utf-8")
        return p

    def test_parse_and_custom_rules_detect_violations_and_respect_exemptions(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            # Layer 1 patch referencing dev.leafcraft.goldleaf + debug stdio + swallowed InterruptedException
            self._write_patch(
                root,
                "folia-server/minecraft-patches/features/0017-Paper-Layer-1-test.patch",
                "\n".join(
                    [
                        "diff --git a/net/minecraft/server/Foo.java b/net/minecraft/server/Foo.java",
                        "--- a/net/minecraft/server/Foo.java",
                        "+++ b/net/minecraft/server/Foo.java",
                        "@@ -10,3 +10,16 @@ public class Foo {",
                        "     void tick() {",
                        "+        dev.leafcraft.goldleaf.Internal.call();",
                        "+        System.out.println(\"debug\");",
                        "+        Thread.sleep(5);",
                        "+        Thread.sleep(1); // goldleaf-audit-ok: GL-PATCH-004",
                        "+        java.nio.file.Files.write(out, data);",
                        "+        java.nio.file.Files.write(out, data); // goldleaf-audit-ok: GL-PATCH-007",
                        "+        try {",
                        "+            wait();",
                        "+        } catch (InterruptedException e) {",
                        "+            log.warn(\"oops\");",
                        "+        }",
                        "+        try {",
                        "+            risky();",
                        "+        } catch (Exception e) {}",
                        "+        try {",
                        "+            ok();",
                        "+        } catch (Exception ignored) {}",
                        "     }",
                    ]
                )
                + "\n",
            )
            # Layer 2 CLI patch in Main.java is allowed to use System.out and dev.leafcraft.goldleaf
            self._write_patch(
                root,
                "folia-server/paper-patches/features/0012-GoldLeaf-zero-boot-CLI-entry-points-in-Main.patch",
                "\n".join(
                    [
                        "diff --git a/src/main/java/org/bukkit/craftbukkit/Main.java b/src/main/java/org/bukkit/craftbukkit/Main.java",
                        "--- a/src/main/java/org/bukkit/craftbukkit/Main.java",
                        "+++ b/src/main/java/org/bukkit/craftbukkit/Main.java",
                        "@@ -1,2 +1,5 @@",
                        " class Main {",
                        "+    void run() {",
                        "+        dev.leafcraft.goldleaf.Cli.run();",
                        "+        System.out.println(\"ok\");",
                        "+    }",
                        " }",
                    ]
                )
                + "\n",
            )
            # Folia base patch (0004 < 11) should be skipped by default
            self._write_patch(
                root,
                "folia-server/minecraft-patches/features/0004-Region-Threading-Base.patch",
                "\n".join(
                    [
                        "--- a/net/minecraft/server/Bar.java",
                        "+++ b/net/minecraft/server/Bar.java",
                        "@@ -1,1 +1,2 @@",
                        "+        System.out.println(\"upstream\");",
                    ]
                )
                + "\n",
            )

            hunks, findings = psa.run_audit(root)
            self.assertEqual(len(hunks), 2)
            rule_ids = [f.rule_id for f in findings]
            self.assertEqual(
                sorted(rule_ids),
                [
                    "GL-PATCH-001",
                    "GL-PATCH-002",
                    "GL-PATCH-003",
                    "GL-PATCH-004",
                    "GL-PATCH-005",
                    "GL-PATCH-007",
                ],
            )
            # All 5 findings should point into the 0017 patch, none into Main.java or upstream 0004
            for f in findings:
                self.assertIn("0017-Paper-Layer-1-test.patch", f.file_path)

    def test_interrupted_exception_with_restore_is_clean(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            self._write_patch(
                root,
                "folia-server/minecraft-patches/features/0025-GoldLeaf-test.patch",
                "\n".join(
                    [
                        "--- a/net/minecraft/server/Clean.java",
                        "+++ b/net/minecraft/server/Clean.java",
                        "@@ -1,1 +1,6 @@",
                        "+        try {",
                        "+            latch.await();",
                        "+        } catch (InterruptedException e) {",
                        "+            Thread.currentThread().interrupt();",
                        "+        }",
                    ]
                )
                + "\n",
            )
            _, findings = psa.run_audit(root)
            self.assertEqual(findings, [])

    def test_javac_log_filters_strictly_to_goldleaf_added_lines(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            self._write_patch(
                root,
                "folia-server/minecraft-patches/features/0024-GoldLeaf-hooks.patch",
                "\n".join(
                    [
                        "--- a/net/minecraft/world/Chunk.java",
                        "+++ b/net/minecraft/world/Chunk.java",
                        "@@ -50,2 +50,4 @@",
                        "     int unchanged = 0;",
                        "+    int addedLine51 = 1;",
                        "+    int addedLine52 = 2;",
                        "     int unchanged53 = 3;",
                    ]
                )
                + "\n",
            )
            javac_log = root / "javac.log"
            applied = root / "folia-server/src/minecraft/java/net/minecraft/world/Chunk.java"
            javac_log.write_text(
                "\n".join(
                    [
                        f"{applied}:50: warning: [rawtypes] upstream warning on untouched line",
                        f"{applied}:51: warning: [unchecked] unchecked cast on added line",
                        f"{applied}:53: warning: [deprecation] upstream warning after hunk",
                    ]
                )
                + "\n",
                encoding="utf-8",
            )

            _, findings = psa.run_audit(root, javac_logs=[javac_log])
            javac_findings = [f for f in findings if f.rule_id == "GL-JAVAC-PATCH"]
            self.assertEqual(len(javac_findings), 1)
            self.assertEqual(javac_findings[0].file_path, "folia-server/minecraft-patches/features/0024-GoldLeaf-hooks.patch")
            self.assertEqual(javac_findings[0].line, 5)
            self.assertIn("[unchecked]", javac_findings[0].message)

    def test_clang_tidy_log_and_report_formats(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            tidy_log = root / "clang-tidy.log"
            native_c = root / "folia-server/native/goldleaf_native_core.c"
            tidy_log.write_text(
                "\n".join(
                    [
                        f"{native_c}:42:12: warning: potential null dereference [clang-analyzer-core.NullDereference]",
                        "/usr/include/stdio.h:10:1: warning: external header ignored [bugprone-foo]",
                    ]
                )
                + "\n",
                encoding="utf-8",
            )
            _, findings = psa.run_audit(root, clang_tidy_logs=[tidy_log])
            self.assertEqual(len(findings), 1)
            self.assertEqual(findings[0].file_path, "folia-server/native/goldleaf_native_core.c")
            self.assertEqual(findings[0].line, 42)

            sarif = psa.to_sarif(findings)
            self.assertEqual(sarif["version"], "2.1.0")
            self.assertEqual(len(sarif["runs"][0]["results"]), 1)

            sonar = psa.to_sonar_generic_issues(findings)
            self.assertEqual(len(sonar["issues"]), 1)
            self.assertEqual(sonar["issues"][0]["primaryLocation"]["filePath"], "folia-server/native/goldleaf_native_core.c")
            # Ensure JSON serializability
            json.dumps(sarif)
            json.dumps(sonar)

    def test_cli_fail_on_error_exit_code(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            self._write_patch(
                root,
                "folia-server/minecraft-patches/features/0020-GoldLeaf-bad.patch",
                "\n".join(
                    [
                        "--- a/net/minecraft/Bad.java",
                        "+++ b/net/minecraft/Bad.java",
                        "@@ -1,1 +1,2 @@",
                        "+        System.err.println(\"bad\");",
                    ]
                )
                + "\n",
            )
            sarif_out = root / "out/audit.sarif"
            sonar_out = root / "out/sonar.json"
            rc = psa.main(
                [
                    "--repo-root",
                    str(root),
                    "--sarif",
                    str(sarif_out),
                    "--sonar-json",
                    str(sonar_out),
                    "--fail-on-error",
                ]
            )
            self.assertEqual(rc, 1)
            self.assertTrue(sarif_out.is_file())
            self.assertTrue(sonar_out.is_file())
            # .patch findings are excluded from Sonar external issues by default
            sonar_data = json.loads(sonar_out.read_text(encoding="utf-8"))
            self.assertEqual(sonar_data["issues"], [])

    def test_gl_patch_006_respects_hunk_suppression_and_stable_fingerprints(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root_a = Path(tmp) / "a"
            root_b = Path(tmp) / "b"
            body = "\n".join(
                [
                    "--- a/net/minecraft/world/level/BlockGetter.java",
                    "+++ b/net/minecraft/world/level/BlockGetter.java",
                    "@@ -10,1 +10,8 @@",
                    "+    int x0 = 0;",
                    "+    int x1 = 1;",
                    "+    int x2 = 2;",
                    "+    int x3 = 3;",
                    "+    int x4 = 4;",
                    "+    int x5 = 5;",
                    "+    int x6 = 6;",
                    "+    int x7 = 7;",
                ]
            ) + "\n"
            # Same patch slug renumbered from 0042 -> 0041 must keep identical SARIF fingerprints
            self._write_patch(
                root_a,
                "folia-server/minecraft-patches/features/0042-Paper-Layer-1-test.patch",
                body,
            )
            self._write_patch(
                root_b,
                "folia-server/minecraft-patches/features/0041-Paper-Layer-1-test.patch",
                body,
            )
            _, findings_a = psa.run_audit(root_a, max_hunk_lines=5)
            _, findings_b = psa.run_audit(root_b, max_hunk_lines=5)
            self.assertEqual(len(findings_a), 1)
            self.assertEqual(len(findings_b), 1)
            sarif_a = psa.to_sarif(findings_a)["runs"][0]["results"][0]
            sarif_b = psa.to_sarif(findings_b)["runs"][0]["results"][0]
            self.assertEqual(sarif_a["partialFingerprints"], sarif_b["partialFingerprints"])
            self.assertIn("primaryLocationLineHash", sarif_a["partialFingerprints"])
            self.assertIn("goldleafPatchHunk/v1", sarif_a["partialFingerprints"])

            # Hunk-level goldleaf-audit-ok: GL-PATCH-006 suppresses oversized hunk note
            root_c = Path(tmp) / "c"
            suppressed = body.replace(
                "+    int x0 = 0;",
                "+    // goldleaf-audit-ok: GL-PATCH-006\n+    int x0 = 0;",
            )
            self._write_patch(
                root_c,
                "folia-server/minecraft-patches/features/0041-Paper-Layer-1-test.patch",
                suppressed,
            )
            _, findings_c = psa.run_audit(root_c, max_hunk_lines=5)
            self.assertEqual([f for f in findings_c if f.rule_id == "GL-PATCH-006"], [])


if __name__ == "__main__":
    unittest.main()

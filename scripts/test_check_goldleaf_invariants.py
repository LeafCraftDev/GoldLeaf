#!/usr/bin/env python3
"""Unit tests for GoldLeaf ADR-to-Requirement Invariant & Regression-Lock Gate."""

from __future__ import annotations

import json
import os
import subprocess
import tempfile
import time
import unittest
from pathlib import Path

import check_goldleaf_invariants as gate


def _git(repo: Path, *args: str) -> None:
    proc = subprocess.run(
        ["git", *args],
        cwd=repo,
        capture_output=True,
        text=True,
        check=False,
    )
    if proc.returncode != 0:
        raise RuntimeError(f"git {' '.join(args)} failed: {proc.stderr}")


def _write_junit_xml(junit_dir: Path, fqcn: str, tests: int = 3, failures: int = 0, errors: int = 0, skipped: int = 0) -> Path:
    junit_dir.mkdir(parents=True, exist_ok=True)
    xml = (
        f'<?xml version="1.0" encoding="UTF-8"?>\n'
        f'<testsuite name="{fqcn}" tests="{tests}" failures="{failures}" errors="{errors}" skipped="{skipped}">\n'
        f'  <testcase classname="{fqcn}" name="sampleTest"/>\n'
        f'</testsuite>\n'
    )
    out = junit_dir / f"TEST-{fqcn}.xml"
    out.write_text(xml, encoding="utf-8")
    return out


def _make_synthetic_repo(root: Path) -> None:
    (root / "docs" / "adr").mkdir(parents=True)
    (root / "folia-server" / "src" / "main" / "java" / "dev" / "leafcraft" / "goldleaf" / "config").mkdir(parents=True)
    (root / "folia-server" / "src" / "main" / "java" / "dev" / "leafcraft" / "goldleaf" / "worldgen").mkdir(parents=True)
    (root / "folia-server" / "src" / "main" / "java" / "io" / "papermc" / "paper" / "spi").mkdir(parents=True)
    (root / "folia-server" / "src" / "test" / "java" / "dev" / "leafcraft" / "goldleaf").mkdir(parents=True)
    (root / "folia-server" / "native").mkdir(parents=True)
    (root / "folia-server" / "minecraft-patches" / "features").mkdir(parents=True)

    (root / "docs" / "adr" / "goldleaf-ADR-001-core.md").write_text(
        "# goldleaf-ADR-001 — Core\n\n**Status:** Accepted (Implemented)\n",
        encoding="utf-8",
    )
    (root / "docs" / "REQUIREMENTS.md").write_text(
        "# Requirements\n\n"
        "| Req ID | Title | Status | Governing ADR(s) | Requirement |\n"
        "|---|---|---|---|---|\n"
        "| `REQ-GL-ARCH-001` | Core | `ACTIVE` | `goldleaf-ADR-001` | Shall preserve default. |\n",
        encoding="utf-8",
    )
    (root / "docs" / "TRACEABILITY.md").write_text(
        "# Traceability\n\n"
        "| Req ID | Summary | Design Ref | Implementing Class(es) / File(s) | Test(s) | Status |\n"
        "|---|---|---|---|---|---|\n"
        "| REQ-GL-ARCH-001 | Core | `goldleaf-ADR-001` | `GoldLeafConfig`, `SampleSpi` | `SampleInvariantTest` | `ACTIVE` |\n",
        encoding="utf-8",
    )
    (root / "docs" / "DEFINITIONS.md").write_text(
        "# Definitions\n\n"
        "#### Core Invariant\n\n"
        "- **Kind:** `concept` | **Domain:** `architecture`\n"
        "- **Governed by:** `goldleaf-ADR-001`, `REQ-GL-ARCH-001`\n"
        "- **Verified symbols:** `folia-server/src/main/java/dev/leafcraft/goldleaf/config/GoldLeafConfig.java#GoldLeafConfig`\n"
        "- **Definition:** Synthetic repo core invariant entry.\n",
        encoding="utf-8",
    )
    (root / "folia-server" / "src" / "main" / "java" / "dev" / "leafcraft" / "goldleaf" / "config" / "GoldLeafConfig.java").write_text(
        "package dev.leafcraft.goldleaf.config;\n"
        "public final class GoldLeafConfig {\n"
        "    public static final class Storage {\n"
        "        public boolean autoMigrateMca = false;\n"
        "    }\n"
        "}\n",
        encoding="utf-8",
    )
    (root / "folia-server" / "src" / "main" / "java" / "dev" / "leafcraft" / "goldleaf" / "worldgen" / "SampleWg.java").write_text(
        "package dev.leafcraft.goldleaf.worldgen;\n"
        "// Never call getDeclaredField() here\n"
        "public final class SampleWg {}\n",
        encoding="utf-8",
    )
    (root / "folia-server" / "src" / "main" / "java" / "io" / "papermc" / "paper" / "spi" / "SampleSpi.java").write_text(
        "package io.papermc.paper.spi;\n"
        "public interface SampleSpi {\n"
        "    void execute(int value);\n"
        "}\n",
        encoding="utf-8",
    )
    (root / "folia-server" / "src" / "test" / "java" / "dev" / "leafcraft" / "goldleaf" / "SampleInvariantTest.java").write_text(
        "package dev.leafcraft.goldleaf;\n"
        "import org.junit.jupiter.api.Test;\n"
        "public final class SampleInvariantTest {\n"
        "    @Test void checksDefault() {}\n"
        "    @Test void checksBounds() {}\n"
        "}\n",
        encoding="utf-8",
    )
    (root / "folia-server" / "native" / "goldleaf_native.h").write_text(
        "#define GOLDLEAF_NATIVE_ABI_VERSION 2u\n",
        encoding="utf-8",
    )
    (root / "folia-server" / "minecraft-patches" / "features" / "0002-Region-Threading-Base.patch").write_text(
        "immutable upstream patch\n",
        encoding="utf-8",
    )
    contracts = {
        "schema_version": 1,
        "config_defaults": [
            {
                "id": "CFG-AUTO-MIGRATE",
                "req_id": "REQ-GL-ARCH-001",
                "adr_id": "goldleaf-ADR-001",
                "file": "folia-server/src/main/java/dev/leafcraft/goldleaf/config/GoldLeafConfig.java",
                "nested_class": "Storage",
                "field": "autoMigrateMca",
                "expected": "false",
            }
        ],
        "source_assertions": [
            {
                "id": "ABI-V2",
                "req_id": "REQ-GL-ARCH-001",
                "adr_id": "goldleaf-ADR-001",
                "file": "folia-server/native/goldleaf_native.h",
                "regex": r"#define\s+GOLDLEAF_NATIVE_ABI_VERSION\s+2u\b",
                "description": "ABI must stay 2u",
            }
        ],
        "forbid_patterns": [
            {
                "id": "NO-WG-REFLECTION",
                "req_id": "REQ-GL-ARCH-001",
                "adr_id": "goldleaf-ADR-001",
                "globs": ["folia-server/src/main/java/dev/leafcraft/goldleaf/worldgen/**/*.java"],
                "regex": r"\b(?:getDeclaredField|setAccessible)\s*\(",
                "strip_comments": True,
                "description": "No reflection in worldgen",
            }
        ],
        "immutable_files": [
            {
                "id": "IMM-0002",
                "req_id": "REQ-GL-ARCH-001",
                "adr_id": "goldleaf-ADR-001",
                "path": "folia-server/minecraft-patches/features/0002-Region-Threading-Base.patch",
                "description": "Immutable Folia patch",
            }
        ],
        "contract_surfaces": [
            {
                "id": "SURF-SPI",
                "req_id": "REQ-GL-ARCH-001",
                "adr_id": "goldleaf-ADR-001",
                "globs": ["folia-server/src/main/java/io/papermc/paper/spi/**/*.java"],
                "require_adr_on_signature_change": True,
                "signature_regex": r"^-(?!--)\s*(?:public\s+)?(?:interface|void|int)\s+[a-zA-Z0-9_]+\s*\(",
            }
        ],
    }
    (root / "docs" / "INVARIANT_CONTRACTS.json").write_text(json.dumps(contracts, indent=2) + "\n", encoding="utf-8")

    _git(root, "init", "-q")
    _git(root, "config", "user.email", "test@leafcraft.dev")
    _git(root, "config", "user.name", "GoldLeaf Test")
    _git(root, "add", ".")
    _git(root, "commit", "-q", "-m", "baseline")


class GoldLeafInvariantGateTest(unittest.TestCase):
    def test_clean_repo_and_fresh_receipt_pass(self) -> None:
        with tempfile.TemporaryDirectory() as td:
            root = Path(td)
            _make_synthetic_repo(root)
            junit_dir = root / "folia-server" / "build" / "test-results" / "test"
            receipt = root / "build" / "reports" / "receipt.json"
            _write_junit_xml(junit_dir, "dev.leafcraft.goldleaf.SampleInvariantTest")
            rc = gate.write_test_receipt(root, junit_dir, receipt)
            self.assertEqual(rc, 0)
            findings, summary = gate.evaluate_all(
                repo_root=root,
                junit_dir=junit_dir,
                receipt_path=receipt,
                diff_base="HEAD",
                verify_test_results=True,
                verify_all_tests=True,
                require_receipt=True,
            )
            self.assertEqual(findings, [])
            self.assertEqual(summary["errors"], 0)
            self.assertEqual(summary["verified_test_classes"], ["SampleInvariantTest"])

    def test_orphan_adr_and_untraced_req_fail(self) -> None:
        with tempfile.TemporaryDirectory() as td:
            root = Path(td)
            _make_synthetic_repo(root)
            (root / "docs" / "adr" / "goldleaf-ADR-002-new.md").write_text(
                "# goldleaf-ADR-002\n\n**Status:** Proposed\n", encoding="utf-8"
            )
            req_file = root / "docs" / "REQUIREMENTS.md"
            req_file.write_text(
                req_file.read_text(encoding="utf-8")
                + "| `REQ-GL-ARCH-002` | Extra | `ACTIVE` | `goldleaf-ADR-001` | Shall exist. |\n",
                encoding="utf-8",
            )
            findings, _ = gate.evaluate_all(root, root / "no-junit", None, "HEAD", False, False, False)
            rule_ids = {f.rule_id for f in findings}
            self.assertIn("GL-INV-003", rule_ids)
            self.assertIn("GL-INV-004", rule_ids)

    def test_implemented_adr_still_planned_fails_escalation(self) -> None:
        with tempfile.TemporaryDirectory() as td:
            root = Path(td)
            _make_synthetic_repo(root)
            trace = root / "docs" / "TRACEABILITY.md"
            trace.write_text(trace.read_text(encoding="utf-8").replace("`ACTIVE`", "`PLANNED`"), encoding="utf-8")
            findings, _ = gate.evaluate_all(root, root / "no-junit", None, "HEAD", False, False, False)
            self.assertTrue(any(f.rule_id == "GL-INV-005" for f in findings))

    def test_missing_active_test_or_symbol_fails(self) -> None:
        with tempfile.TemporaryDirectory() as td:
            root = Path(td)
            _make_synthetic_repo(root)
            (root / "folia-server/src/test/java/dev/leafcraft/goldleaf/SampleInvariantTest.java").unlink()
            findings, _ = gate.evaluate_all(root, root / "no-junit", None, "HEAD", False, False, False)
            self.assertTrue(any(f.rule_id == "GL-INV-007" for f in findings))

    def test_config_default_drift_and_contract_tampering_require_adr_update(self) -> None:
        with tempfile.TemporaryDirectory() as td:
            root = Path(td)
            _make_synthetic_repo(root)
            cfg = root / "folia-server/src/main/java/dev/leafcraft/goldleaf/config/GoldLeafConfig.java"
            cfg.write_text(cfg.read_text(encoding="utf-8").replace("false", "true"), encoding="utf-8")
            findings, _ = gate.evaluate_all(root, root / "no-junit", None, "HEAD", False, False, False)
            self.assertTrue(any(f.rule_id == "GL-INV-009" for f in findings))

            # Trying to silence the gate by editing INVARIANT_CONTRACTS.json alone must trigger GL-INV-012
            cpath = root / "docs/INVARIANT_CONTRACTS.json"
            cpath.write_text(cpath.read_text(encoding="utf-8").replace('"expected": "false"', '"expected": "true"'), encoding="utf-8")
            findings2, _ = gate.evaluate_all(root, root / "no-junit", None, "HEAD", False, False, False)
            self.assertFalse(any(f.rule_id == "GL-INV-009" for f in findings2))
            self.assertTrue(any(f.rule_id == "GL-INV-012" for f in findings2))

            # Updating the governing ADR reconciles GL-INV-012 cleanly
            adr = root / "docs/adr/goldleaf-ADR-001-core.md"
            adr.write_text(adr.read_text(encoding="utf-8") + "\nUpdated default.\n", encoding="utf-8")
            findings3, _ = gate.evaluate_all(root, root / "no-junit", None, "HEAD", False, False, False)
            self.assertEqual(findings3, [])

    def test_forbid_pattern_ignores_comments_and_catches_code(self) -> None:
        with tempfile.TemporaryDirectory() as td:
            root = Path(td)
            _make_synthetic_repo(root)
            wg = root / "folia-server/src/main/java/dev/leafcraft/goldleaf/worldgen/SampleWg.java"
            # Comment-only mention passes
            findings0, _ = gate.evaluate_all(root, root / "no-junit", None, "HEAD", False, False, False)
            self.assertEqual(findings0, [])
            # Actual code call fails
            wg.write_text(
                "package dev.leafcraft.goldleaf.worldgen;\n"
                "public final class SampleWg { void bad() throws Exception { SampleWg.class.getDeclaredField(\"x\"); } }\n",
                encoding="utf-8",
            )
            findings1, _ = gate.evaluate_all(root, root / "no-junit", None, "HEAD", False, False, False)
            self.assertTrue(any(f.rule_id == "GL-INV-011" for f in findings1))

    def test_immutable_file_and_spi_signature_require_adr(self) -> None:
        with tempfile.TemporaryDirectory() as td:
            root = Path(td)
            _make_synthetic_repo(root)
            imm = root / "folia-server/minecraft-patches/features/0002-Region-Threading-Base.patch"
            imm.write_text("edited patch\n", encoding="utf-8")
            spi = root / "folia-server/src/main/java/io/papermc/paper/spi/SampleSpi.java"
            spi.write_text(spi.read_text(encoding="utf-8").replace("int value", "long value"), encoding="utf-8")

            findings, _ = gate.evaluate_all(root, root / "no-junit", None, "HEAD", False, False, False)
            rules = {f.rule_id for f in findings}
            self.assertIn("GL-INV-013", rules)
            self.assertIn("GL-INV-014", rules)

            adr = root / "docs/adr/goldleaf-ADR-001-core.md"
            adr.write_text(adr.read_text(encoding="utf-8") + "\nSPI signature changed.\n", encoding="utf-8")
            findings2, _ = gate.evaluate_all(root, root / "no-junit", None, "HEAD", False, False, False)
            self.assertEqual(findings2, [])

    def test_gate9_blocks_disabled_and_deleted_tests_without_adr(self) -> None:
        with tempfile.TemporaryDirectory() as td:
            root = Path(td)
            _make_synthetic_repo(root)
            tf = root / "folia-server/src/test/java/dev/leafcraft/goldleaf/SampleInvariantTest.java"
            tf.write_text(
                "package dev.leafcraft.goldleaf;\n"
                "import org.junit.jupiter.api.Disabled;\n"
                "import org.junit.jupiter.api.Test;\n"
                "public final class SampleInvariantTest {\n"
                "    @Disabled\n"
                "    @Test void checksDefault() {}\n"
                "}\n",
                encoding="utf-8",
            )
            findings, _ = gate.evaluate_all(root, root / "no-junit", None, "HEAD", False, False, False)
            g9 = [f for f in findings if f.rule_id == "GL-INV-015"]
            self.assertEqual(len(g9), 2)  # @Disabled + net deleted @Test

    def test_verify_test_results_detects_missing_failed_and_stale_xml(self) -> None:
        with tempfile.TemporaryDirectory() as td:
            root = Path(td)
            _make_synthetic_repo(root)
            junit_dir = root / "folia-server/build/test-results/test"
            receipt = root / "build/reports/receipt.json"
            # Touch an implementing class without changing defaults
            spi = root / "folia-server/src/main/java/io/papermc/paper/spi/SampleSpi.java"
            spi.write_text(spi.read_text(encoding="utf-8") + "// benign comment\n", encoding="utf-8")

            # 1. Missing junit dir -> GL-INV-017
            f1, _ = gate.evaluate_all(root, junit_dir, receipt, "HEAD", True, False, False)
            self.assertTrue(any(f.rule_id == "GL-INV-017" for f in f1))

            # 2. Failed test XML -> GL-INV-018
            xml_path = _write_junit_xml(junit_dir, "dev.leafcraft.goldleaf.SampleInvariantTest", tests=2, failures=1)
            f2, _ = gate.evaluate_all(root, junit_dir, receipt, "HEAD", True, False, False)
            self.assertTrue(any(f.rule_id == "GL-INV-018" for f in f2))

            # 3. Stale passing XML (mtime older than touched source) -> GL-INV-019
            xml_path = _write_junit_xml(junit_dir, "dev.leafcraft.goldleaf.SampleInvariantTest", tests=2, failures=0)
            old_t = spi.stat().st_mtime - 60.0
            os.utime(xml_path, (old_t, old_t))
            f3, _ = gate.evaluate_all(root, junit_dir, receipt, "HEAD", True, False, False)
            self.assertTrue(any(f.rule_id == "GL-INV-019" for f in f3))

            # 4. Writing fresh content-hashed receipt clears freshness check (DSN-1)
            gate.write_test_receipt(root, junit_dir, receipt)
            f4, s4 = gate.evaluate_all(root, junit_dir, receipt, "HEAD", True, False, True)
            self.assertEqual(f4, [])
            self.assertEqual(s4["verified_test_classes"], ["SampleInvariantTest"])

            # 4b. Python __pycache__ created after tests must not invalidate receipt
            pycache = root / "scripts" / "__pycache__"
            pycache.mkdir(parents=True, exist_ok=True)
            (pycache / "check_goldleaf_invariants.cpython-312.pyc").write_bytes(b"\x00\x01bytecode")
            f4b, _ = gate.evaluate_all(root, junit_dir, receipt, "HEAD", True, False, True)
            self.assertEqual(f4b, [])

            # 5. Editing source after receipt invalidates receipt -> GL-INV-016
            spi.write_text(spi.read_text(encoding="utf-8") + "// another edit\n", encoding="utf-8")
            f5, _ = gate.evaluate_all(root, junit_dir, receipt, "HEAD", True, False, True)
            self.assertTrue(any(f.rule_id == "GL-INV-016" for f in f5))

    def test_live_goldleaf_repo_clears_static_invariant_gate(self) -> None:
        repo_root = Path(__file__).resolve().parent.parent
        findings, summary = gate.evaluate_all(
            repo_root=repo_root,
            junit_dir=repo_root / "folia-server" / "build" / "test-results" / "test",
            receipt_path=None,
            diff_base="none",
            verify_test_results=False,
            verify_all_tests=False,
            require_receipt=False,
        )
        self.assertEqual(findings, [], msg="\n".join(f"{f.rule_id}: {f.message}" for f in findings))
        self.assertGreaterEqual(summary["adrs_total"], 50)
        self.assertGreaterEqual(summary["requirements_total"], 90)


if __name__ == "__main__":
    unittest.main()

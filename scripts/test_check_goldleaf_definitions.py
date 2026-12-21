#!/usr/bin/env python3
"""Unit tests for GoldLeaf scripts/check_goldleaf_definitions.py (DEF-001..DEF-006)."""

from __future__ import annotations

import sys
import tempfile
import unittest
from pathlib import Path

SCRIPTS_DIR = Path(__file__).resolve().parent
if str(SCRIPTS_DIR) not in sys.path:
    sys.path.insert(0, str(SCRIPTS_DIR))

import check_goldleaf_definitions as gate  # noqa: E402


def _make_clean_repo(root: Path) -> None:
    (root / "docs" / "adr").mkdir(parents=True)
    (root / "folia-server" / "native").mkdir(parents=True)
    (root / "folia-server" / "src" / "test" / "java" / "dev" / "leafcraft" / "goldleaf" / "diagnostics").mkdir(
        parents=True
    )
    (root / "scripts").mkdir(parents=True)

    (root / "docs" / "adr" / "goldleaf-ADR-001-core.md").write_text(
        "# goldleaf-ADR-001 — Core\n\nHistorical ADR mentioning S-004 without link.\n",
        encoding="utf-8",
    )
    (root / "docs" / "REQUIREMENTS.md").write_text(
        "# Requirements\n\n"
        "| Req ID | Title | Status | Governing ADR(s) | Requirement |\n"
        "|---|---|---|---|---|\n"
        "| `REQ-GL-ARCH-001` | Core | `ACTIVE` | `goldleaf-ADR-001` | Enforces [`S-004`](DEFINITIONS.md#s-004). |\n",
        encoding="utf-8",
    )
    (root / "folia-server" / "native" / "goldleaf_native.h").write_text(
        "#define GOLDLEAF_NATIVE_ABI_VERSION 3u\n"
        "#define GL_OK 0\n"
        "#define GL_ERR_NULL (-1)\n",
        encoding="utf-8",
    )
    (root / "scripts" / "patch_static_audit.py").write_text(
        'RULES = {"GL-PATCH-001": RuleSpec()}\n',
        encoding="utf-8",
    )
    (root / "scripts" / "pr_intake_gate.py").write_text(
        'Finding(code="INTAKE-001")\n',
        encoding="utf-8",
    )
    (
        root
        / "folia-server"
        / "src"
        / "test"
        / "java"
        / "dev"
        / "leafcraft"
        / "goldleaf"
        / "diagnostics"
        / "DeviationBoundaryPreflightTest.java"
    ).write_text(
        "class DeviationBoundaryPreflightTest {\n"
        "  String d = \"DEVIATION_SPARSE_LCA_RESIDENCY\";\n"
        "  String s = \"SHARD_READY\";\n"
        "}\n",
        encoding="utf-8",
    )
    (root / "docs" / "DEFINITIONS.md").write_text(
        "# Definitions\n\n"
        "#### S-004\n\n"
        "- **Kind:** `prohibition` | **Domain:** `safety`\n"
        "- **Governed by:** `goldleaf-ADR-001`, `REQ-GL-ARCH-001`, `external:ADR-115`\n"
        "- **Definition:** Fail closed; never swallow errors.\n\n"
        "#### Native ABI\n\n"
        "- **Kind:** `registry` | **Domain:** `compute`\n"
        "- **Aliases:** `GL_OK`, `GL_ERR_NULL`\n"
        "- **Verified symbols:** `folia-server/native/goldleaf_native.h#GOLDLEAF_NATIVE_ABI_VERSION`, "
        "`folia-server/native/goldleaf_native.h#GL_OK`, `folia-server/native/goldleaf_native.h#GL_ERR_NULL`\n"
        "- **Definition:** Frozen ABI (`GOLDLEAF_NATIVE_ABI_VERSION = 3u`).\n\n"
        "#### Patch Audit\n\n"
        "- **Kind:** `registry` | **Domain:** `verification`\n"
        "- **Aliases:** `GL-PATCH-001`, `INTAKE-001`\n"
        "- **Verified symbols:** `scripts/patch_static_audit.py#GL-PATCH-001`, "
        "`scripts/pr_intake_gate.py#INTAKE-001`\n"
        "- **Definition:** Static patch and intake rules.\n\n"
        "#### Deviations and Sharding\n\n"
        "- **Kind:** `registry` | **Domain:** `compat`\n"
        "- **Aliases:** `DEVIATION_SPARSE_LCA_RESIDENCY`, `SHARD_READY`, `SHARD_WARN_LOCAL_HEAP`, `SHARD_UNSUPPORTED_LOCAL_CLOSURE`\n"
        "- **Verified symbols:** `folia-server/src/test/java/dev/leafcraft/goldleaf/diagnostics/DeviationBoundaryPreflightTest.java#DEVIATION_SPARSE_LCA_RESIDENCY`\n"
        "- **Definition:** Deviation and sharding codes.\n",
        encoding="utf-8",
    )
    (root / "README.md").write_text(
        "# GoldLeaf\n\nAlways obey [`S-004`](docs/DEFINITIONS.md#s-004).\n",
        encoding="utf-8",
    )


class GoldLeafDefinitionsGateTest(unittest.TestCase):
    def test_clean_repo_passes_with_advisory_adr_warning_only(self) -> None:
        with tempfile.TemporaryDirectory() as td:
            root = Path(td)
            _make_clean_repo(root)
            findings, summary = gate.evaluate_all(root)
            self.assertEqual(summary["errors"], 0, findings)
            self.assertEqual(summary["warnings"], 1, findings)
            self.assertEqual(findings[0].rule_id, "DEF-006")
            self.assertEqual(findings[0].severity, "WARN")

    def test_def001_catches_broken_file_anchor_and_repo_escape(self) -> None:
        with tempfile.TemporaryDirectory() as td:
            root = Path(td)
            _make_clean_repo(root)
            (root / "README.md").write_text(
                "# GoldLeaf\n\n"
                "Broken file: [missing](docs/NOPE.md)\n"
                "Broken anchor: [`S-004`](docs/DEFINITIONS.md#nonexistent)\n"
                "Escape: [outside](../../outside.md)\n",
                encoding="utf-8",
            )
            findings, summary = gate.evaluate_all(root)
            self.assertGreaterEqual(summary["errors"], 3)
            def001 = [f for f in findings if f.rule_id == "DEF-001"]
            self.assertEqual(len(def001), 3, def001)

    def test_def002_catches_drifted_deviation_and_abi_mismatch(self) -> None:
        with tempfile.TemporaryDirectory() as td:
            root = Path(td)
            _make_clean_repo(root)
            (root / "docs" / "OPERATORS_GUIDE.md").write_text(
                "# Ops\n\nRejects `DEVIATION_UNSAFE_MEMORY`.\n",
                encoding="utf-8",
            )
            defs = root / "docs" / "DEFINITIONS.md"
            defs.write_text(
                defs.read_text(encoding="utf-8").replace("= 3u", "= 2u"),
                encoding="utf-8",
            )
            findings, _ = gate.evaluate_all(root)
            def002 = [f for f in findings if f.rule_id == "DEF-002"]
            self.assertTrue(any("DEVIATION_UNSAFE_MEMORY" in f.message for f in def002), def002)
            self.assertTrue(any("GOLDLEAF_NATIVE_ABI_VERSION" in f.message for f in def002), def002)

    def test_def003_catches_untagged_external_and_missing_adr(self) -> None:
        with tempfile.TemporaryDirectory() as td:
            root = Path(td)
            _make_clean_repo(root)
            defs = root / "docs" / "DEFINITIONS.md"
            defs.write_text(
                defs.read_text(encoding="utf-8").replace("`external:ADR-115`", "`ADR-115`, `goldleaf-ADR-999`"),
                encoding="utf-8",
            )
            findings, _ = gate.evaluate_all(root)
            def003 = [f for f in findings if f.rule_id == "DEF-003"]
            self.assertTrue(any("ADR-115" in f.message for f in def003), def003)
            self.assertTrue(any("goldleaf-ADR-999" in f.message for f in def003), def003)

    def test_def004_catches_undocumented_live_registry_constant(self) -> None:
        with tempfile.TemporaryDirectory() as td:
            root = Path(td)
            _make_clean_repo(root)
            hdr = root / "folia-server" / "native" / "goldleaf_native.h"
            hdr.write_text(hdr.read_text(encoding="utf-8") + "#define GL_ERR_CORRUPT (-6)\n", encoding="utf-8")
            findings, _ = gate.evaluate_all(root)
            def004 = [f for f in findings if f.rule_id == "DEF-004"]
            self.assertTrue(any("GL_ERR_CORRUPT" in f.message for f in def004), def004)

    def test_def005_catches_duplicate_slug_and_alias_collision(self) -> None:
        with tempfile.TemporaryDirectory() as td:
            root = Path(td)
            _make_clean_repo(root)
            defs = root / "docs" / "DEFINITIONS.md"
            defs.write_text(
                defs.read_text(encoding="utf-8")
                + "\n#### S-004\n\n- **Kind:** `prohibition`\n- **Definition:** Duplicate.\n"
                + "\n#### Extra\n\n- **Kind:** `concept`\n- **Aliases:** `GL_OK`\n- **Definition:** Colliding alias.\n",
                encoding="utf-8",
            )
            findings, _ = gate.evaluate_all(root)
            def005 = [f for f in findings if f.rule_id == "DEF-005"]
            self.assertTrue(any("Duplicate definition heading slug" in f.message for f in def005), def005)
            self.assertTrue(any("collides" in f.message for f in def005), def005)

    def test_def006_fails_closed_on_unlinked_term_in_normative_doc(self) -> None:
        with tempfile.TemporaryDirectory() as td:
            root = Path(td)
            _make_clean_repo(root)
            (root / "README.md").write_text("# GoldLeaf\n\nAlways obey `S-004`.\n", encoding="utf-8")
            findings, summary = gate.evaluate_all(root)
            self.assertEqual(summary["errors"], 1, findings)
            self.assertEqual(findings[0].rule_id, "DEF-006")
            self.assertEqual(findings[0].severity, "ERROR")

    def test_live_goldleaf_repo_clears_definitions_gate(self) -> None:
        live_root = Path(__file__).resolve().parent.parent
        findings, summary = gate.evaluate_all(live_root)
        errors = [f for f in findings if f.severity == "ERROR"]
        self.assertEqual(summary["errors"], 0, errors)
        self.assertGreaterEqual(summary["definitions_count"], 100)


if __name__ == "__main__":
    unittest.main()

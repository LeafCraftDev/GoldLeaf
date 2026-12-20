#!/usr/bin/env python3
"""Unit tests for scripts/check_goldleaf_doc_sync.py."""

from __future__ import annotations

import json
import sys
import tempfile
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
import check_goldleaf_doc_sync as doc_sync  # noqa: E402


class CheckGoldLeafDocSyncTest(unittest.TestCase):
    def test_repo_passes_doc_sync_gate(self) -> None:
        repo_root = Path(__file__).resolve().parents[1]
        errors = doc_sync.check_repo(repo_root)
        self.assertEqual([], errors, f"Unexpected doc sync errors: {errors}")

    def test_detects_stale_paperclip_and_key_mismatch(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            for rel in doc_sync.OPERATOR_DOCS:
                p = root / rel
                p.parent.mkdir(parents=True, exist_ok=True)
                p.write_text("clean doc\n", encoding="utf-8")
            (root / "README.md").write_text("java -jar goldleaf-26.3-paperclip.jar\n", encoding="utf-8")
            (root / "docs/OPERATORS_GUIDE.md").write_text(
                "GoldLeaf writes **2 operator-facing keys**.\n"
                "### Complete Key Table (2 Keys)\n"
                "| YAML Path | Default | Purpose |\n"
                "| :--- | :--- | :--- |\n"
                "| `a` | `1` | x |\n"
                "| `b` | `2` | y |\n",
                encoding="utf-8",
            )
            (root / "docs/OVERVIEW.md").write_text(
                "GoldLeaf writes **25 operator-facing keys**.\nWAF = 0.734x\n",
                encoding="utf-8",
            )
            egg = root / "packaging/egg-goldleaf.json"
            egg.parent.mkdir(parents=True, exist_ok=True)
            egg.write_text(
                json.dumps({"meta": {"version": "PTDL_v1"}, "startup": "java -jar app.jar", "docker_images": {}}),
                encoding="utf-8",
            )

            errors = doc_sync.check_repo(root)
            joined = "\n".join(errors)
            self.assertIn("goldleaf-26.3-paperclip.jar", joined)
            self.assertIn("declares 25 keys", joined)
            self.assertIn("WAF = 0.734x", joined)
            self.assertIn("PTDL_v2", joined)
            self.assertIn("--enable-native-access=ALL-UNNAMED", joined)


if __name__ == "__main__":
    unittest.main()

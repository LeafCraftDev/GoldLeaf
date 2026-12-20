#!/usr/bin/env python3
"""GoldLeaf public-documentation consistency and packaging sync gate.

Checks four concrete cross-file invariants:
  1. No stale `goldleaf-26.3-paperclip.jar` or `goldleaf-26.3-beta.1-paperclip.jar`
     filenames in operator-facing documentation (canonical name: `goldleaf-26.3-<build>.jar`).
  2. `config/goldleaf.yml` key count documented in `docs/OVERVIEW.md` matches the exact
     key table row count in `docs/OPERATORS_GUIDE.md`.
  3. Core `m6-scorecard-v2` figures in `docs/testing/SCORECARD.md` are not contradicted by
     stale `m6-scorecard-v1` values in `docs/OVERVIEW.md` or `docs/ROADMAP.md`.
  4. `packaging/egg-goldleaf.json` parses as valid PTDL_v2 JSON with Java 25 and
     `--enable-native-access=ALL-UNNAMED`.
"""

from __future__ import annotations

import json
import re
import sys
from pathlib import Path

OPERATOR_DOCS: tuple[str, ...] = (
    "README.md",
    "docs/COMPATIBILITY.md",
    "docs/COMPATIBILITY_MATRIX.md",
    "docs/OPERATORS_GUIDE.md",
    "docs/PLUGIN_SECURITY_CATALOG.md",
    "docs/SUPPORT_POLICY.md",
    "docs/plugins/COMPATIBILITY_AND_CI.md",
    "docs/testing/SELF_VERIFICATION.md",
    "packaging/README.md",
)

STALE_JAR_RE = re.compile(r"goldleaf-26\.3(?:-beta\.\d+)?-paperclip\.jar")
STALE_V1_TOKENS: tuple[tuple[str, str], ...] = (
    ("223.9 players/used_core", "stale m6-scorecard-v1 efficiency figure (expected 197.9)"),
    ("WAF = 0.734x", "stale m6-scorecard-v1 NVMe WAF figure (expected 0.801x)"),
    ("1,132", "stale m6-scorecard-v1 S5b bot count (expected 1,146)"),
    ("23.81-26.53 MiB/player", "stale m6-scorecard-v1 PSS slope (expected 23.20-26.82 MiB/player)"),
    ("23.81–26.53 MiB/player", "stale m6-scorecard-v1 PSS slope (expected 23.20-26.82 MiB/player)"),
)


def count_operators_guide_keys(operators_guide_text: str) -> int:
    in_table = False
    count = 0
    for line in operators_guide_text.splitlines():
        if line.startswith("### Complete Key Table"):
            in_table = True
            continue
        if in_table:
            if line.startswith("### ") or line.startswith("## "):
                break
            if line.startswith("| `") and not line.startswith("| :---"):
                count += 1
    return count


def check_repo(repo_root: Path) -> list[str]:
    errors: list[str] = []

    # 1. No stale paperclip JAR names in operator docs.
    for rel in OPERATOR_DOCS:
        p = repo_root / rel
        if not p.is_file():
            errors.append(f"Missing expected operator doc: {rel}")
            continue
        text = p.read_text(encoding="utf-8")
        for match in STALE_JAR_RE.finditer(text):
            errors.append(f"{rel}: stale JAR filename '{match.group(0)}' (use goldleaf-26.3-<build>.jar)")

    # 2. Key count parity between OPERATORS_GUIDE.md table and OVERVIEW.md prose.
    op_path = repo_root / "docs/OPERATORS_GUIDE.md"
    ov_path = repo_root / "docs/OVERVIEW.md"
    if op_path.is_file() and ov_path.is_file():
        op_text = op_path.read_text(encoding="utf-8")
        ov_text = ov_path.read_text(encoding="utf-8")
        table_keys = count_operators_guide_keys(op_text)
        m_ov = re.search(r"writes \*\*(\d+) operator-facing keys\*\*", ov_text)
        if not m_ov:
            errors.append("docs/OVERVIEW.md: missing 'writes **N operator-facing keys**' declaration")
        elif int(m_ov.group(1)) != table_keys:
            errors.append(
                f"docs/OVERVIEW.md declares {m_ov.group(1)} keys but docs/OPERATORS_GUIDE.md table has {table_keys}"
            )
        m_op = re.search(r"writes \*\*(\d+) operator-facing keys\*\*", op_text)
        if m_op and int(m_op.group(1)) != table_keys:
            errors.append(
                f"docs/OPERATORS_GUIDE.md prose declares {m_op.group(1)} keys but table has {table_keys}"
            )

    # 3. No stale m6-scorecard-v1 figures in OVERVIEW.md or ROADMAP.md.
    for rel in ("docs/OVERVIEW.md", "docs/ROADMAP.md"):
        p = repo_root / rel
        if not p.is_file():
            continue
        text = p.read_text(encoding="utf-8")
        for token, reason in STALE_V1_TOKENS:
            if token in text:
                errors.append(f"{rel}: contains '{token}' ({reason})")

    # 4. Validate Pterodactyl / Pelican egg JSON.
    egg_path = repo_root / "packaging/egg-goldleaf.json"
    if not egg_path.is_file():
        errors.append("Missing packaging/egg-goldleaf.json")
    else:
        try:
            egg = json.loads(egg_path.read_text(encoding="utf-8"))
        except json.JSONDecodeError as ex:
            errors.append(f"packaging/egg-goldleaf.json invalid JSON: {ex}")
        else:
            if egg.get("meta", {}).get("version") != "PTDL_v2":
                errors.append("packaging/egg-goldleaf.json: meta.version must be 'PTDL_v2'")
            startup = egg.get("startup", "")
            if "--enable-native-access=ALL-UNNAMED" not in startup:
                errors.append("packaging/egg-goldleaf.json: startup must include --enable-native-access=ALL-UNNAMED")
            images = egg.get("docker_images", {})
            if not any("java_25" in str(v) for v in images.values()):
                errors.append("packaging/egg-goldleaf.json: docker_images must include a java_25 image")

    return errors


def main(argv: list[str] | None = None) -> int:
    root = Path(argv[0]).resolve() if argv else Path(__file__).resolve().parents[1]
    errors = check_repo(root)
    if errors:
        for err in errors:
            print(f"ERROR: {err}", file=sys.stderr)
        return 1
    print(f"PASS: GoldLeaf doc & packaging sync gate verified ({len(OPERATOR_DOCS)} docs + egg JSON)")
    return 0


if __name__ == "__main__":
    raise SystemExit(main(sys.argv[1:]))

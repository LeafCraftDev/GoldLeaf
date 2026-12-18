#!/usr/bin/env python3
"""Changed-line JaCoCo coverage gate for GoldLeaf (minimum 80% on PR diffs).

Cross-references lines added/modified since `--baseline` against JaCoCo XML
reports (`folia-api/build/reports/jacoco/test/jacocoTestReport.xml` and
`folia-server/build/reports/jacoco/test/jacocoTestReport.xml`).

Handles both:
  1. Direct Java source changes (`folia-api/src/main/java/**`,
     `folia-server/src/main/java/**`).
  2. Paperweight `.patch` files (`folia-server/minecraft-patches/**`,
     `folia-server/paper-patches/**`, `folia-api/paper-patches/**`), extracting
     target `.java` paths and added line numbers from inner patch hunks.

Only instrumented lines present in JaCoCo XML count toward the ratio; blank
lines, comments, and uninstrumented files are ignored. Stdlib only (Python 3.12+).
"""

from __future__ import annotations

import argparse
import fnmatch
import re
import subprocess
import sys
import xml.etree.ElementTree as ET
from pathlib import Path

EXCLUDED_PATTERNS: tuple[str, ...] = (
    "**/test/**",
    "**/testFixtures/**",
    "**/*Test*.java",
    "**/*Benchmark*.java",
    "**/testing/**",
    "**/mock/**",
)

_HUNK_RE = re.compile(r"^@@\s+-\d+(?:,\d+)?\s+\+(\d+)(?:,(\d+))?\s+@@")


def is_excluded(path: str) -> bool:
    norm = path.replace("\\", "/")
    norm_slash = norm if norm.startswith("/") else f"/{norm}"
    return any(
        fnmatch.fnmatch(norm, pat) or fnmatch.fnmatch(norm_slash, pat)
        for pat in EXCLUDED_PATTERNS
    )


def load_coverage(report_paths: list[Path]) -> dict[str, dict[int, bool]]:
    coverage: dict[str, dict[int, bool]] = {}
    for report in report_paths:
        try:
            root = ET.parse(report).getroot()
        except (ET.ParseError, OSError) as exc:
            print(f"warning: could not parse {report}: {exc}", file=sys.stderr)
            continue
        for package in root.iter("package"):
            pkg = package.get("name", "")
            for sourcefile in package.findall("sourcefile"):
                suffix = f"{pkg}/{sourcefile.get('name')}" if pkg else sourcefile.get("name", "")
                lines = coverage.setdefault(suffix, {})
                for line in sourcefile.findall("line"):
                    nr = int(line.get("nr", "0"))
                    covered = int(line.get("ci", "0")) > 0
                    lines[nr] = lines.get(nr, False) or covered
    return coverage


def discover_reports(root: Path) -> list[Path]:
    return sorted(root.rglob("build/reports/jacoco/**/*.xml"))


def parse_java_diff(diff_text: str) -> dict[str, set[int]]:
    result: dict[str, set[int]] = {}
    current: str | None = None
    for raw in diff_text.splitlines():
        if raw.startswith("+++ b/"):
            current = raw[6:].strip()
            result.setdefault(current, set())
        elif raw.startswith("+++ /dev/null"):
            current = None
        elif raw.startswith("@@") and current is not None:
            m = _HUNK_RE.match(raw)
            if m:
                start = int(m.group(1))
                count = int(m.group(2)) if m.group(2) is not None else 1
                for n in range(start, start + count):
                    result[current].add(n)
    return {f: lines for f, lines in result.items() if lines}


def parse_patch_inner_java_lines(patch_text: str) -> dict[str, set[int]]:
    """Extract target `.java` paths and added line numbers from a Paperweight `.patch`."""
    result: dict[str, set[int]] = {}
    current_java: str | None = None
    new_line = 0
    for raw in patch_text.splitlines():
        if raw.startswith("+++ b/") and raw.strip().endswith(".java"):
            current_java = raw[6:].strip()
            result.setdefault(current_java, set())
        elif raw.startswith("+++ "):
            current_java = None
        elif raw.startswith("@@") and current_java is not None:
            m = _HUNK_RE.match(raw)
            if m:
                new_line = int(m.group(1))
        elif current_java is not None:
            if raw.startswith("+") and not raw.startswith("+++"):
                result[current_java].add(new_line)
                new_line += 1
            elif raw.startswith(" "):
                new_line += 1
    return {f: lines for f, lines in result.items() if lines}


def changed_lines(baseline: str, repo_root: Path) -> dict[str, set[int]]:
    out = subprocess.run(
        ["git", "diff", "--unified=0", "--no-color", baseline, "--", "*.java"],
        cwd=str(repo_root),
        capture_output=True,
        text=True,
        encoding="utf-8",
        errors="replace",
        check=False,
    )
    if out.returncode != 0:
        print(f"error: git diff failed:\n{out.stderr}", file=sys.stderr)
        raise SystemExit(2)

    combined = parse_java_diff(out.stdout)

    patch_names = subprocess.run(
        ["git", "diff", "--name-only", "--no-renames", baseline, "--", "*.patch"],
        cwd=str(repo_root),
        capture_output=True,
        text=True,
        encoding="utf-8",
        errors="replace",
        check=False,
    )
    if patch_names.returncode == 0:
        for rel in patch_names.stdout.splitlines():
            p = repo_root / rel.strip()
            if p.is_file():
                inner = parse_patch_inner_java_lines(p.read_text(encoding="utf-8", errors="replace"))
                for java_path, lines in inner.items():
                    combined.setdefault(java_path, set()).update(lines)

    return combined


def coverage_for_file(
    path: str, coverage: dict[str, dict[int, bool]]
) -> dict[int, bool] | None:
    best: dict[int, bool] | None = None
    best_len = -1
    for suffix, lines in coverage.items():
        if path.endswith(suffix) and len(suffix) > best_len:
            best, best_len = lines, len(suffix)
    return best


def evaluate_diff_coverage(
    diff: dict[str, set[int]],
    coverage: dict[str, dict[int, bool]],
    min_ratio: float,
) -> tuple[int, int, list[str], bool]:
    total = 0
    covered = 0
    uncovered: list[str] = []
    for path in sorted(diff):
        if is_excluded(path):
            continue
        file_cov = coverage_for_file(path, coverage)
        if file_cov is None:
            continue
        misses: list[int] = []
        for line_no in sorted(diff[path]):
            if line_no not in file_cov:
                continue
            total += 1
            if file_cov[line_no]:
                covered += 1
            else:
                misses.append(line_no)
        if misses:
            uncovered.append(f"  {path}: uncovered {misses}")
    passed = True if total == 0 else (covered / total) >= min_ratio
    return covered, total, uncovered, passed


def main(argv: list[str]) -> int:
    parser = argparse.ArgumentParser(description="GoldLeaf changed-line JaCoCo coverage gate.")
    parser.add_argument("--baseline", default="origin/ver/26.3", help="Git ref/SHA to diff against")
    parser.add_argument("--min", type=float, default=0.80, help="Minimum covered fraction (default: 0.80)")
    parser.add_argument("--report", action="append", default=[], help="Explicit JaCoCo XML path (repeatable)")
    args = parser.parse_args(argv[1:])

    root = Path.cwd()
    reports = [Path(r) for r in args.report] or discover_reports(root)
    if not reports:
        print("No JaCoCo XML reports found. Run :folia-api:jacocoTestReport :folia-server:jacocoTestReport first.", file=sys.stderr)
        return 2

    coverage = load_coverage(reports)
    diff = changed_lines(args.baseline, root)
    if not diff:
        print(f"No changed Java or patch lines vs {args.baseline}; passing.")
        return 0

    covered, total, uncovered, passed = evaluate_diff_coverage(diff, coverage, args.min)
    print(f"=== GoldLeaf diff coverage vs {args.baseline} ===")
    print(f"reports: {len(reports)}  instrumented changed lines: {total}")
    if total == 0:
        print("No instrumented changed lines to measure; passing.")
        return 0

    ratio = covered / total
    print(f"covered {covered}/{total} = {ratio:.1%}  (threshold {args.min:.0%})")
    if uncovered:
        print("uncovered changed lines:")
        print("\n".join(uncovered))
    if not passed:
        print(f"FAIL: changed-line coverage {ratio:.1%} < {args.min:.0%}")
        return 1
    print("PASS")
    return 0


if __name__ == "__main__":
    raise SystemExit(main(sys.argv))

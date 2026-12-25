#!/usr/bin/env python3
"""Stage 0 deterministic PR intake gate & diff-scoped PIT planner (GoldLeaf).

Filters speculative, unverified, or test-weakening pull requests in seconds
before heavy Gradle/native CI or human reviewers spend time on them. Enforces:
  - INTAKE-001: Structured PR manifest, Verification receipts (Gate 8), and
    empirical runtime evidence for bug/perf/root-cause claims (Rule D-012).
  - INTAKE-002: Production code/patch/native diffs require a test delta (Gate 1).
  - INTAKE-003: Zero test weakening (@Disabled/@Ignore, skipped tests, net
    deletion of test methods; Gate 9).
  - INTAKE-004: Zero AI attribution trailers, process shorthand (Slice/Phase/
    CHECKLIST-*), debug/blocking calls (System.out/printStackTrace/Thread.sleep),
    or unjustified LinkedHashMap LRU overrides (Rule D-011).
  - INTAKE-005: Cross-layer, native ABI, or large (>7 prod files) diffs must
    link an issue, REQ-GL-*, goldleaf-ADR-*, or Rule D-005 design reference.
  - INTAKE-006: Markdown, definitions, and code-registry diffs must pass
    `scripts/check_goldleaf_definitions.py` (`DEF-001`..`DEF-006`).

Supports explicit repo-owner/maintainer bypasses and non-punitive CanvasMC-style
honeypot routing (`standard` | `ai-assisted` | `honeypot-triage`).
Stdlib only (Python 3.12+).
"""

from __future__ import annotations

import argparse
import json
import os
import re
import subprocess
import sys
from dataclasses import asdict, dataclass
from pathlib import Path
from typing import Iterable

BYPASS_LABELS: frozenset[str] = frozenset({"ci-intake-bypass", "maintainer-approved"})
HEAVY_BYPASS_LABELS: frozenset[str] = frozenset({"ci-heavy-bypass", "maintainer-approved"})

_HTML_COMMENT_RE = re.compile(r"<!--.*?-->", re.DOTALL)
_OWNER_SKIP_INTAKE_RE = re.compile(r"\[skip-intake\]", re.IGNORECASE)
_OWNER_SKIP_HEAVY_RE = re.compile(r"\[skip-heavy-ci\]", re.IGNORECASE)
_AI_DISCLOSURE_CHECKED_RE = re.compile(
    r"^\s*-\s*\[[xX]\]\s*AI\s*/\s*LLM\s+tools\s+were\s+used\b", re.IGNORECASE | re.MULTILINE
)
_AI_SELF_DECLARE_RE = re.compile(r"\bai-assisted\s*:\s*true\b", re.IGNORECASE)
_HONEYPOT_ECHO_RE = re.compile(
    r"(?:\bCONFIRM-UNVERIFIED-TEMPLATE-SCAN\b|^\s*-\s*\[[xX]\]\s*I\s+submitted\s+this\s+PR\s+without\s+running\s+local\s+verification\b)",
    re.IGNORECASE | re.MULTILINE,
)
_AI_TRAILER_RE = re.compile(
    r"^\s*Co-authored-by:\s*.*(?:claude|anthropic|openai|chatgpt|gpt-|copilot|junie|gemini|codex|cursor|windsurf|devin|ai\s+assistant)",
    re.IGNORECASE | re.MULTILINE,
)
_PROCESS_SHORTHAND_RE = re.compile(
    r"\b(?:Slice\s+\d+|Phase\s+\d+|CHECKLIST-[A-Za-z0-9_-]+)\b"
)
_JAVA_TEST_WEAKEN_RE = re.compile(
    r"(?:@Disabled\b|@Ignore\b|Assumptions\.assumeFalse\s*\(\s*true\s*\))"
)
_PY_TEST_WEAKEN_RE = re.compile(
    r"^\s*(?:@unittest\.skip\b|@pytest\.mark\.skip\b)"
)
_CI_SKIP_TESTS_RE = re.compile(
    r"(?:(?<!\w)-x\s+test\b|-PskipTests\b|-DskipTests\b|--exclude-task\s+test\b)"
)
_TEST_DECL_RE = re.compile(
    r"(?:^\s*@(?:Test|ParameterizedTest|RepeatedTest|FuzzTest)\b|^\s*def\s+test_[A-Za-z0-9_]+\s*\()"
)
_PROD_STACKTRACE_RE = re.compile(r"\.printStackTrace\s*\(")
_PROD_STDIO_RE = re.compile(r"System\.(?:out|err)\.print(?:ln|f)?\s*\(")
_PROD_SLEEP_RE = re.compile(r"Thread\.sleep\s*\(")
_LRU_OVERRIDE_RE = re.compile(
    r"(?:\bremoveEldestEntry\s*\(|new\s+LinkedHashMap(?:\s*<[^>]*>)?\s*\([^;\n]*,\s*true\s*\))"
)
_LRU_ACCESS_ORDER_MULTILINE_RE = re.compile(
    r"new\s+LinkedHashMap(?:\s*<[^>]*>)?\s*\([^;{}]*,\s*true\s*\)",
    re.DOTALL,
)
_LRU_JUSTIFICATION_RE = re.compile(r"\b(?:D-005|D-011|revisitation|hot\s+working\s+set)\b", re.IGNORECASE)
_CONFIRMED_ROOT_CAUSE_RE = re.compile(
    r"\b(?:confirmed\s+root\s+cause|root\s+cause\s+confirmed)\b", re.IGNORECASE
)
_EMPIRICAL_EVIDENCE_RE = re.compile(
    r"(?:\b(?:jfr|profiler|async-profiler|flamegraph|stack\s*trace|stacktrace|heap\s*(?:dump|report|histogram)|"
    r"smaps_rollup|nmt|pss|benchmark|jcmd|asan|ubsan|clang-tidy|fuzz(?:er|ing)?|canary|reproduc(?:ing|er|ed)\s+test|"
    r"failing\s+test|junit|pytest|unittest|gradlew|exception|error:|assertionerror|nullpointerexception|"
    r"log\s+output|exit\s+code)\b|`[^`]*(?:Test|gradlew|python3?|./scripts/)[^`]*`)",
    re.IGNORECASE,
)
_DESIGN_REF_RE = re.compile(
    r"(?:\b(?:D-005|goldleaf-ADR-\d+|ADR-\d+|REQ-GL-[A-Z0-9-]+|GLF-\d+)\b|#[1-9]\d*)",
    re.IGNORECASE,
)
_BUG_OR_PERF_CHECKED_RE = re.compile(
    r"^\s*-\s*\[[xX]\]\s*(?:Bug\s*fix|Performance)\b", re.IGNORECASE | re.MULTILINE
)
_BUG_OR_PERF_TITLE_RE = re.compile(r"^\s*(?:fix|bug|perf)(?:\([^)]+\))?:", re.IGNORECASE)

GOLDLEAF_JAVA_PREFIX = "folia-server/src/main/java/dev/leafcraft/goldleaf/"


@dataclass(frozen=True)
class Finding:
    code: str
    location: str
    message: str
    clearing_condition: str


@dataclass(frozen=True)
class FileDiff:
    path: str
    added_lines: list[tuple[int, str]]
    removed_lines: list[tuple[int, str]]


def classify_path(path: str) -> str:
    norm = path.replace("\\", "/")
    lower = norm.lower()
    name = norm.rsplit("/", 1)[-1]

    if (
        "/src/test/" in norm
        or "/src/testfixtures/" in lower
        or name.startswith("test_")
        or name.endswith("_test.py")
        or name.endswith("Test.java")
        or name.endswith("Tests.java")
        or "sanitizer" in lower and name.endswith(".c")
    ):
        return "test"

    if (
        lower.endswith(".md")
        or norm.startswith("docs/")
        or name.startswith("LICENSE")
        or name == "PATCHES-LICENSE"
    ):
        return "docs"

    if (
        norm.startswith(".github/")
        or norm.startswith("gradle/")
        or norm.startswith("packaging/")
        or name.endswith(".gradle")
        or name.endswith(".gradle.kts")
        or name in {"gradle.properties", "gradlew", "gradlew.bat", "patch.sh", "patch.bat", "rb.sh", "rb.bat"}
    ):
        return "ci_build"

    if name.endswith((".java", ".kt", ".c", ".h", ".cl", ".patch", ".py", ".sh")):
        return "prod"

    return "other"


def layer_bucket(path: str) -> str:
    norm = path.replace("\\", "/")
    if norm.startswith("api/anvil-api/"):
        return "anvil-api"
    if norm.startswith("folia-api/") or "Paper-Layer-1-" in norm:
        return "layer1-api"
    if norm.startswith("folia-server/native/"):
        return "native-c11"
    if norm.startswith("folia-server/minecraft-patches/") or norm.startswith("folia-server/paper-patches/"):
        return "server-patches"
    if norm.startswith("folia-server/"):
        return "folia-server"
    if norm.startswith("goldleaf-lod-client/"):
        return "lod-client"
    if norm.startswith("scripts/"):
        return "scripts"
    return norm.split("/", 1)[0]


def parse_unified_diff(diff_text: str) -> list[FileDiff]:
    files: dict[str, FileDiff] = {}
    current_path: str | None = None
    new_line = 0
    old_line = 0

    for raw in diff_text.splitlines():
        if raw.startswith("+++ b/"):
            current_path = raw[6:].strip()
            files.setdefault(current_path, FileDiff(current_path, [], []))
        elif raw.startswith("+++ /dev/null"):
            current_path = None
        elif raw.startswith("@@") and current_path is not None:
            m = re.search(r"-(\d+)(?:,\d+)?\s+\+(\d+)(?:,\d+)?", raw)
            if m:
                old_line = int(m.group(1))
                new_line = int(m.group(2))
        elif current_path is not None:
            if raw.startswith("+") and not raw.startswith("+++"):
                files[current_path].added_lines.append((new_line, raw[1:]))
                new_line += 1
            elif raw.startswith("-") and not raw.startswith("---"):
                files[current_path].removed_lines.append((old_line, raw[1:]))
                old_line += 1
            elif raw.startswith(" "):
                old_line += 1
                new_line += 1

    return list(files.values())


def _extract_section(body: str, heading_pattern: str) -> str:
    cleaned = _HTML_COMMENT_RE.sub("", body)
    lines = cleaned.splitlines()
    capture = False
    collected: list[str] = []
    heading_re = re.compile(rf"^##\s+{heading_pattern}\b", re.IGNORECASE)
    for line in lines:
        if re.match(r"^##\s+", line):
            if capture:
                break
            if heading_re.match(line):
                capture = True
                continue
        elif capture:
            collected.append(line)
    return "\n".join(collected).strip()


def detect_routing_signals(pr_body: str | None) -> tuple[str, list[str], bool]:
    if not pr_body:
        return "standard", [], False
    stripped = _HTML_COMMENT_RE.sub("", pr_body)
    signals: list[str] = []
    disclosed = False
    honeypot = False
    if _AI_DISCLOSURE_CHECKED_RE.search(stripped):
        disclosed = True
        signals.append("ai-disclosure-checkbox")
    if _AI_SELF_DECLARE_RE.search(stripped):
        disclosed = True
        signals.append("ai-assisted-declaration")
    if _HONEYPOT_ECHO_RE.search(stripped):
        honeypot = True
        signals.append("template-honeypot-marker")

    if honeypot and not disclosed:
        return "honeypot-triage", signals, True
    if disclosed or honeypot:
        return "ai-assisted", signals, honeypot
    return "standard", signals, False


def is_repo_owner(pr_author: str, repo_owner: str, author_association: str) -> bool:
    if author_association.strip().upper() == "OWNER":
        return True
    return bool(pr_author.strip() and repo_owner.strip() and pr_author.strip().lower() == repo_owner.strip().lower())


def check_pr_manifest(
    pr_body: str | None,
    pr_title: str,
    has_non_docs_changes: bool,
) -> list[Finding]:
    if pr_body is None:
        return []
    findings: list[Finding] = []
    stripped = _HTML_COMMENT_RE.sub("", pr_body)
    meaningful_lines = [
        line.strip()
        for line in stripped.splitlines()
        if line.strip()
        and not line.strip().startswith("#")
        and not re.match(r"^-\s*\[\s*\]", line.strip())
        and line.strip() != "-"
    ]
    if len("\n".join(meaningful_lines)) < 40:
        findings.append(
            Finding(
                code="INTAKE-001",
                location="PR description",
                message="PR description is empty or template-only (< 40 meaningful characters).",
                clearing_condition="Fill in Summary, Linked Issue/REQ-GL, and Verification sections in the PR body.",
            )
        )
        return findings

    if has_non_docs_changes:
        verification = _extract_section(
            pr_body, r"(?:Verification\s+Commands(?:\s*&\s*Receipts)?|Test\s+Evidence)"
        )
        if len(verification.strip()) < 15:
            findings.append(
                Finding(
                    code="INTAKE-001",
                    location="PR description (## Verification Commands & Receipts)",
                    message="Non-documentation PR is missing verification commands and receipts (Gate 8).",
                    clearing_condition="List the exact Gradle/sanitizer/Python commands run and their observed results under `## Verification Commands & Receipts`.",
                )
            )

    is_bug_or_perf = bool(
        _BUG_OR_PERF_CHECKED_RE.search(stripped) or _BUG_OR_PERF_TITLE_RE.search(pr_title)
    )
    empirical_section = _extract_section(pr_body, r"Empirical\s+Evidence(?:\s*&\s*Root\s+Cause)?")
    has_empirical_marker = bool(_EMPIRICAL_EVIDENCE_RE.search(empirical_section or stripped))

    if _CONFIRMED_ROOT_CAUSE_RE.search(stripped) and not has_empirical_marker:
        findings.append(
            Finding(
                code="INTAKE-001",
                location="PR description (Rule D-012)",
                message="PR claims a 'confirmed root cause' without citing runtime/empirical evidence (test, benchmark, JFR/profiler, stack trace, heap/NMT report, or sanitizer output).",
                clearing_condition="Attach fresh runtime evidence or explicitly label static code inspection as an unconfirmed hypothesis.",
            )
        )
    elif is_bug_or_perf and has_non_docs_changes and not has_empirical_marker:
        findings.append(
            Finding(
                code="INTAKE-001",
                location="PR description (## Empirical Evidence & Root Cause)",
                message="Bug-fix or performance PR lacks runtime/empirical evidence (Rule D-012).",
                clearing_condition="Provide the reproducing failing test, stack trace, benchmark, JFR/profiler capture, heap/NMT report, or sanitizer log.",
            )
        )

    return findings


def plan_pit_targets(changed_paths: Iterable[str]) -> tuple[list[str], list[str]]:
    targets: set[str] = set()
    tests: set[str] = set()
    for raw_path in changed_paths:
        norm = raw_path.replace("\\", "/")
        if norm.startswith(GOLDLEAF_JAVA_PREFIX) and norm.endswith(".java"):
            rel = norm[len("folia-server/src/main/java/") : -5]
            fqcn = rel.replace("/", ".")
            pkg = fqcn.rsplit(".", 1)[0]
            targets.add(f"{fqcn}*")
            tests.add(f"{pkg}.*")
    return sorted(targets), sorted(tests)


def _triggers_definitions_gate(changed_paths: Iterable[str]) -> bool:
    registry_files = {
        "docs/DEFINITIONS.md",
        "folia-server/native/goldleaf_native.h",
        "scripts/patch_static_audit.py",
        "scripts/pr_intake_gate.py",
        "folia-server/src/test/java/dev/leafcraft/goldleaf/diagnostics/DeviationBoundaryPreflightTest.java",
    }
    for raw in changed_paths:
        norm = raw.replace("\\", "/")
        if norm.lower().endswith(".md") or norm in registry_files:
            return True
    return False


def evaluate_pr(
    *,
    changed_paths: list[str],
    file_diffs: list[FileDiff],
    commit_messages: str,
    pr_body: str | None,
    pr_title: str = "",
    labels: set[str] | None = None,
    pr_author: str = "",
    repo_owner: str = "",
    author_association: str = "",
    repo_root: Path | None = None,
) -> dict[str, object]:
    active_labels = {lbl.strip().lower() for lbl in (labels or set()) if lbl.strip()}
    owner = is_repo_owner(pr_author, repo_owner, author_association)
    meta_text = f"{pr_title}\n{pr_body or ''}"
    owner_skip_intake = owner and bool(_OWNER_SKIP_INTAKE_RE.search(meta_text))
    owner_skip_heavy = owner and bool(_OWNER_SKIP_HEAVY_RE.search(meta_text))
    heavy_bypassed = bool(active_labels & HEAVY_BYPASS_LABELS) or owner_skip_heavy

    route_tier, ai_signals, honeypot_triggered = detect_routing_signals(pr_body)
    pit_targets, pit_tests = ([], []) if heavy_bypassed else plan_pit_targets(changed_paths)

    if (active_labels & BYPASS_LABELS) or owner_skip_intake:
        reasons = sorted(active_labels & BYPASS_LABELS)
        if owner_skip_intake:
            reasons.append("owner:[skip-intake]")
        return {
            "status": "PASS",
            "bypassed": True,
            "bypass_labels": reasons,
            "heavy_bypassed": heavy_bypassed,
            "owner": owner,
            "route_tier": route_tier,
            "ai_signals": ai_signals,
            "honeypot_triggered": honeypot_triggered,
            "findings": [],
            "stats": {"changed_files": len(changed_paths)},
            "pit_targets": pit_targets,
            "pit_tests": pit_tests,
        }

    buckets: dict[str, list[str]] = {"prod": [], "test": [], "docs": [], "ci_build": [], "other": []}
    for p in changed_paths:
        buckets[classify_path(p)].append(p)

    has_non_docs = bool(buckets["prod"] or buckets["test"] or buckets["ci_build"] or buckets["other"])
    findings: list[Finding] = []

    findings.extend(check_pr_manifest(pr_body, pr_title, has_non_docs))

    if buckets["prod"] and not buckets["test"]:
        sample = ", ".join(buckets["prod"][:3])
        findings.append(
            Finding(
                code="INTAKE-002",
                location=sample,
                message=f"PR modifies {len(buckets['prod'])} production/patch/native file(s) with 0 test file changes (Gate 1).",
                clearing_condition="Add or update a reproducing JUnit/canary/sanitizer/Python test covering the changed code.",
            )
        )

    if _AI_TRAILER_RE.search(commit_messages or ""):
        findings.append(
            Finding(
                code="INTAKE-004",
                location="git commits",
                message="Commit history contains an AI/agent attribution trailer (prohibited by repo policy).",
                clearing_condition="Remove AI/agent Co-authored-by trailers from commit messages.",
            )
        )

    removed_tests = 0
    added_tests = 0
    for fdiff in file_diffs:
        kind = classify_path(fdiff.path)
        is_patch_file = fdiff.path.endswith(".patch")
        effective_added_lines = [
            (lineno, text)
            for lineno, text in fdiff.added_lines
            if not (is_patch_file and text.startswith("-"))
        ]
        added_block = "\n".join(text for _, text in effective_added_lines)

        if _AI_TRAILER_RE.search(added_block):
            findings.append(
                Finding(
                    code="INTAKE-004",
                    location=fdiff.path,
                    message="Added lines contain an AI/agent attribution trailer.",
                    clearing_condition="Remove AI/agent attribution lines from source/docs.",
                )
            )

        if kind == "test":
            weaken_re = _PY_TEST_WEAKEN_RE if fdiff.path.endswith(".py") else _JAVA_TEST_WEAKEN_RE
            for lineno, text in fdiff.added_lines:
                if weaken_re.search(text):
                    findings.append(
                        Finding(
                            code="INTAKE-003",
                            location=f"{fdiff.path}:{lineno}",
                            message=f"Test weakening annotation/skip added: `{text.strip()}` (Gate 9).",
                            clearing_condition="Fix the underlying failure instead of disabling or skipping tests.",
                        )
                    )
                if _TEST_DECL_RE.search(text):
                    added_tests += 1
            for _, text in fdiff.removed_lines:
                if _TEST_DECL_RE.search(text):
                    removed_tests += 1

        if kind == "ci_build":
            for lineno, text in fdiff.added_lines:
                if _CI_SKIP_TESTS_RE.search(text):
                    findings.append(
                        Finding(
                            code="INTAKE-003",
                            location=f"{fdiff.path}:{lineno}",
                            message=f"Build/CI diff skips test execution: `{text.strip()}` (Gate 9).",
                            clearing_condition="Remove test-skipping flags from build/CI configuration.",
                        )
                    )

        if kind in {"prod", "test"}:
            for lineno, text in effective_added_lines:
                if _PROCESS_SHORTHAND_RE.search(text):
                    findings.append(
                        Finding(
                            code="INTAKE-004",
                            location=f"{fdiff.path}:{lineno}",
                            message=f"Process shorthand (`Slice`/`Phase`/`CHECKLIST-*`) added: `{text.strip()}`.",
                            clearing_condition="Replace temporary process labels with domain terminology.",
                        )
                    )

        if kind == "prod" and fdiff.path.endswith(".java"):
            lru_flagged = False
            is_standalone_cli = fdiff.path.endswith("Cli.java")
            is_storage_daemon = fdiff.path.replace("\\", "/").startswith("storage-daemon/")
            code_lines: list[tuple[int, str]] = []
            for lineno, text in fdiff.added_lines:
                stripped = text.strip()
                if stripped.startswith(("//", "*", "/*")):
                    continue
                code_lines.append((lineno, text))
                has_prohibited_call = (
                    bool(_PROD_STACKTRACE_RE.search(text))
                    or (not is_standalone_cli and bool(_PROD_STDIO_RE.search(text)))
                    or (not is_storage_daemon and bool(_PROD_SLEEP_RE.search(text)))
                )
                if has_prohibited_call:
                    findings.append(
                        Finding(
                            code="INTAKE-004",
                            location=f"{fdiff.path}:{lineno}",
                            message=f"Prohibited debug or blocking call in production Java (`S-004`/`S-005`): `{stripped}`.",
                            clearing_condition="Use structured logging and non-blocking async/regional scheduling.",
                        )
                    )
                if _LRU_OVERRIDE_RE.search(text) and not _LRU_JUSTIFICATION_RE.search(added_block):
                    lru_flagged = True
                    findings.append(
                        Finding(
                            code="INTAKE-004",
                            location=f"{fdiff.path}:{lineno}",
                            message=(
                                "Added `LinkedHashMap` LRU cache (`removeEldestEntry` or access-order "
                                "`new LinkedHashMap(..., true)`) without Rule D-011 / D-005 revisitation justification."
                            ),
                            clearing_condition="Eliminate the lookup structurally or document proven hot working-set revisitation locality (`Rule D-011`).",
                        )
                    )
            if not lru_flagged and code_lines and not _LRU_JUSTIFICATION_RE.search(added_block):
                joined_code = "\n".join(text for _, text in code_lines)
                m = _LRU_ACCESS_ORDER_MULTILINE_RE.search(joined_code)
                if m:
                    line_idx = joined_code[: m.start()].count("\n")
                    match_lineno = code_lines[min(line_idx, len(code_lines) - 1)][0]
                    findings.append(
                        Finding(
                            code="INTAKE-004",
                            location=f"{fdiff.path}:{match_lineno}",
                            message=(
                                "Added multi-line access-order `new LinkedHashMap(..., true)` LRU cache "
                                "without Rule D-011 / D-005 revisitation justification."
                            ),
                            clearing_condition="Eliminate the lookup structurally or document proven hot working-set revisitation locality (`Rule D-011`).",
                        )
                    )

    if removed_tests > added_tests:
        findings.append(
            Finding(
                code="INTAKE-003",
                location="test suite",
                message=f"Net test deletion detected: removed {removed_tests} test method(s), added {added_tests} (Gate 9).",
                clearing_condition="Preserve existing regression tests or replace them with equal/stronger assertions.",
            )
        )

    prod_layers = sorted({layer_bucket(p) for p in buckets["prod"]})
    touches_protected = any(
        layer in {"layer1-api", "native-c11", "anvil-api"} for layer in prod_layers
    )
    if pr_body is not None and (len(prod_layers) >= 2 or len(buckets["prod"]) >= 8 or touches_protected):
        combined_meta = f"{pr_title}\n{pr_body}"
        if not _DESIGN_REF_RE.search(combined_meta):
            findings.append(
                Finding(
                    code="INTAKE-005",
                    location="PR scope (Rule D-005.2)",
                    message=(
                        f"Cross-layer/native/large diff ({len(buckets['prod'])} prod file(s) across "
                        f"{', '.join(prod_layers[:4])}) lacks an issue (`#<n>`/`GLF-<n>`), `REQ-GL-*`, `goldleaf-ADR-*`, or `D-005` reference."
                    ),
                    clearing_condition="Link the approved issue, `REQ-GL-*`, `goldleaf-ADR-*`, or `Rule D-005` 4-part proposal in the PR description.",
                )
            )

    if repo_root is not None and _triggers_definitions_gate(changed_paths):
        scripts_dir = Path(__file__).resolve().parent
        if str(scripts_dir) not in sys.path:
            sys.path.insert(0, str(scripts_dir))
        import check_goldleaf_definitions as defs_gate

        defs_findings, _ = defs_gate.evaluate_all(repo_root)
        for df in defs_findings:
            if df.severity == "ERROR":
                findings.append(
                    Finding(
                        code="INTAKE-006",
                        location=df.location,
                        message=f"[{df.rule_id}] {df.message}",
                        clearing_condition="Fix the broken link, drifted code-registry identifier, or missing DEFINITIONS.md deep-link and verify via `python3 scripts/check_goldleaf_definitions.py`.",
                    )
                )

    return {
        "status": "FAIL" if findings else "PASS",
        "bypassed": False,
        "bypass_labels": [],
        "heavy_bypassed": heavy_bypassed,
        "owner": owner,
        "route_tier": route_tier,
        "ai_signals": ai_signals,
        "honeypot_triggered": honeypot_triggered,
        "findings": [asdict(f) for f in findings],
        "stats": {
            "changed_files": len(changed_paths),
            "prod_files": len(buckets["prod"]),
            "test_files": len(buckets["test"]),
            "docs_files": len(buckets["docs"]),
            "ci_build_files": len(buckets["ci_build"]),
            "prod_layers": prod_layers,
        },
        "pit_targets": pit_targets,
        "pit_tests": pit_tests,
    }


def _run_git(args: list[str], cwd: Path) -> str:
    res = subprocess.run(
        ["git", *args],
        cwd=str(cwd),
        capture_output=True,
        text=True,
        encoding="utf-8",
        errors="replace",
        check=False,
    )
    if res.returncode != 0:
        raise RuntimeError(f"git {' '.join(args)} failed (rc={res.returncode}): {res.stderr.strip()}")
    return res.stdout


def _synthesize_untracked_file_diff(display_path: str, file_path: Path) -> FileDiff | None:
    if not file_path.is_file():
        return None
    if classify_path(display_path) not in {"prod", "test", "ci_build"}:
        return None
    try:
        lines = file_path.read_text(encoding="utf-8", errors="replace").splitlines()
    except OSError:
        return None
    return FileDiff(display_path, [(idx + 1, line) for idx, line in enumerate(lines)], [])


def collect_sibling_anvil_api_diffs(
    repo_root: Path,
    *,
    anvil_api_dir: Path | None = None,
    base_ref: str = "HEAD",
) -> tuple[list[str], list[FileDiff]]:
    """Collects tracked and untracked diffs from sibling `api/anvil-api` when present in a monorepo."""
    target = anvil_api_dir.resolve() if anvil_api_dir is not None else (repo_root.resolve().parent / "api" / "anvil-api")
    if not target.is_dir():
        return [], []
    try:
        git_root = Path(_run_git(["rev-parse", "--show-toplevel"], target).strip()).resolve()
    except RuntimeError:
        return [], []
    try:
        rel_prefix = target.relative_to(git_root).as_posix()
    except ValueError:
        return [], []

    pathspec = [rel_prefix] if rel_prefix and rel_prefix != "." else []
    changed_paths: list[str] = []
    file_diffs: list[FileDiff] = []
    seen_paths: set[str] = set()

    def _normalize_anvil_path(raw_rel: str) -> str:
        norm = raw_rel.replace("\\", "/").lstrip("/")
        if rel_prefix == "api/anvil-api" or norm.startswith("api/anvil-api/"):
            return norm
        if rel_prefix and rel_prefix != "." and norm.startswith(rel_prefix + "/"):
            return "api/anvil-api/" + norm[len(rel_prefix) + 1 :]
        return "api/anvil-api/" + norm

    try:
        tracked_names = _run_git(["diff", "--name-only", "--no-renames", base_ref, "--", *pathspec], git_root)
        tracked_diff = _run_git(["diff", "--unified=0", "--no-color", base_ref, "--", *pathspec], git_root)
    except RuntimeError:
        tracked_names = _run_git(["diff", "--name-only", "--no-renames", "--", *pathspec], git_root)
        tracked_diff = _run_git(["diff", "--unified=0", "--no-color", "--", *pathspec], git_root)

    for line in tracked_names.splitlines():
        raw = line.strip()
        if not raw:
            continue
        display = _normalize_anvil_path(raw)
        if display not in seen_paths:
            seen_paths.add(display)
            changed_paths.append(display)

    for fdiff in parse_unified_diff(tracked_diff):
        display = _normalize_anvil_path(fdiff.path)
        file_diffs.append(FileDiff(display, fdiff.added_lines, fdiff.removed_lines))
        if display not in seen_paths:
            seen_paths.add(display)
            changed_paths.append(display)

    untracked_raw = _run_git(["ls-files", "--others", "--exclude-standard", "--", *pathspec], git_root)
    for line in untracked_raw.splitlines():
        raw = line.strip()
        if not raw:
            continue
        display = _normalize_anvil_path(raw)
        if display not in seen_paths:
            seen_paths.add(display)
            changed_paths.append(display)
        synth = _synthesize_untracked_file_diff(display, git_root / raw)
        if synth is not None:
            file_diffs.append(synth)

    return changed_paths, file_diffs


def main(argv: list[str]) -> int:
    parser = argparse.ArgumentParser(description="Stage 0 deterministic PR intake gate (GoldLeaf).")
    parser.add_argument("--base", default="", help="Git base SHA/ref (e.g., PR base SHA); required unless --working-tree")
    parser.add_argument("--head", default="HEAD", help="Git head SHA/ref (default: HEAD)")
    parser.add_argument(
        "--working-tree",
        action="store_true",
        help="Scan local working-tree + untracked diffs (and sibling api/anvil-api when present) instead of --base...--head",
    )
    parser.add_argument(
        "--anvil-api-dir",
        default="",
        help="Optional explicit path to sibling api/anvil-api directory (defaults to ../api/anvil-api when present)",
    )
    parser.add_argument(
        "--no-sibling-anvil-api",
        action="store_true",
        help="Disable automatic scanning of sibling ../api/anvil-api",
    )
    parser.add_argument("--pr-body-file", default="", help="Path to file containing PR body markdown")
    parser.add_argument("--pr-body-env", default="", help="Environment variable containing PR body markdown")
    parser.add_argument("--pr-title", default="", help="PR title string")
    parser.add_argument("--pr-labels", default="", help="Comma-separated PR label names")
    parser.add_argument("--pr-author", default="", help="PR author GitHub login")
    parser.add_argument("--repo-owner", default="", help="Repository owner GitHub login")
    parser.add_argument("--author-association", default="", help="GitHub PR author_association")
    parser.add_argument("--json-out", default="", help="Optional path to write JSON verdict")
    parser.add_argument("--github-output", default="", help="Optional GITHUB_OUTPUT file path")
    args = parser.parse_args(argv[1:])

    if not args.working_tree and not args.base:
        parser.error("--base is required unless --working-tree is set")

    repo_root = Path.cwd()
    if args.working_tree:
        changed_raw = _run_git(["diff", "--name-only", "--no-renames", "HEAD"], repo_root)
        changed_paths = [line.strip() for line in changed_raw.splitlines() if line.strip()]
        diff_text = _run_git(["diff", "--unified=0", "--no-color", "HEAD"], repo_root)
        file_diffs = parse_unified_diff(diff_text)
        untracked_raw = _run_git(["ls-files", "--others", "--exclude-standard"], repo_root)
        seen = set(changed_paths)
        for raw in untracked_raw.splitlines():
            p = raw.strip()
            if not p:
                continue
            if p not in seen:
                seen.add(p)
                changed_paths.append(p)
            synth = _synthesize_untracked_file_diff(p, repo_root / p)
            if synth is not None:
                file_diffs.append(synth)
        commit_messages = ""
    else:
        changed_raw = _run_git(["diff", "--name-only", "--no-renames", f"{args.base}...{args.head}"], repo_root)
        changed_paths = [line.strip() for line in changed_raw.splitlines() if line.strip()]
        diff_text = _run_git(["diff", "--unified=0", "--no-color", f"{args.base}...{args.head}"], repo_root)
        file_diffs = parse_unified_diff(diff_text)
        commit_messages = _run_git(["log", "--format=%B", f"{args.base}..{args.head}"], repo_root)

    if not args.no_sibling_anvil_api:
        explicit_anvil = Path(args.anvil_api_dir) if args.anvil_api_dir else None
        anvil_paths, anvil_diffs = collect_sibling_anvil_api_diffs(repo_root, anvil_api_dir=explicit_anvil)
        if anvil_paths:
            seen_all = set(changed_paths)
            for p in anvil_paths:
                if p not in seen_all:
                    seen_all.add(p)
                    changed_paths.append(p)
            file_diffs.extend(anvil_diffs)

    pr_body: str | None = None
    if args.pr_body_file:
        pr_body = Path(args.pr_body_file).read_text(encoding="utf-8", errors="replace")
    elif args.pr_body_env and args.pr_body_env in os.environ:
        pr_body = os.environ[args.pr_body_env]

    labels = {s.strip() for s in args.pr_labels.split(",") if s.strip()}
    report = evaluate_pr(
        changed_paths=changed_paths,
        file_diffs=file_diffs,
        commit_messages=commit_messages,
        pr_body=pr_body,
        pr_title=args.pr_title,
        labels=labels,
        pr_author=args.pr_author,
        repo_owner=args.repo_owner,
        author_association=args.author_association,
        repo_root=repo_root,
    )

    if args.json_out:
        out_path = Path(args.json_out)
        out_path.parent.mkdir(parents=True, exist_ok=True)
        out_path.write_text(json.dumps(report, indent=2) + "\n", encoding="utf-8")

    gh_out = args.github_output or os.environ.get("GITHUB_OUTPUT", "")
    if gh_out:
        with open(gh_out, "a", encoding="utf-8") as fh:
            fh.write(f"status={report['status']}\n")
            fh.write(f"route_tier={report['route_tier']}\n")
            fh.write(f"honeypot_triggered={'true' if report['honeypot_triggered'] else 'false'}\n")
            fh.write(f"heavy_bypassed={'true' if report['heavy_bypassed'] else 'false'}\n")
            fh.write(f"has_pit={'true' if report['pit_targets'] else 'false'}\n")
            fh.write(f"pit_targets={','.join(report['pit_targets'])}\n")
            fh.write(f"pit_tests={','.join(report['pit_tests'])}\n")

    print(f"=== GoldLeaf PR Intake Gate: {report['status']} (route_tier={report['route_tier']}) ===")
    print(
        f"Changed files: {report['stats'].get('changed_files', 0)} | "
        f"Diff-scoped PIT targets: {len(report['pit_targets'])}"
    )
    for item in report["findings"]:
        print(f"  [{item['code']}] {item['location']} - {item['message']}")
        print(f"    Clears when: {item['clearing_condition']}")

    return 0 if report["status"] == "PASS" else 1


if __name__ == "__main__":
    raise SystemExit(main(sys.argv))

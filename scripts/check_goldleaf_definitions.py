#!/usr/bin/env python3
"""GoldLeaf Canonical Definitions, Link Integrity & Non-Drift Gate.

Enforces six fail-closed mechanical accuracy checks across GoldLeaf docs and code:
  - DEF-001: Markdown relative file link, #anchor, and repo-boundary integrity (all .md).
  - DEF-002: Verified code/header symbol binding + repo-wide registry anti-drift scan
             (rejects stale/invented DEVIATION_*, GL_ERR_*, GL-PATCH-*, INTAKE-*, SHARD_*
             tokens anywhere in GoldLeaf Markdown, and checks GOLDLEAF_NATIVE_ABI_VERSION).
  - DEF-003: goldleaf-ADR-NNN & REQ-GL-* referential integrity + explicit `external:`
             tagging for parent-monorepo / sibling-repo provenance IDs in DEFINITIONS.md.
  - DEF-004: Live code-registry completeness (every GL_OK/GL_ERR_*, GL-PATCH-*, INTAKE-*,
             DEVIATION_*, and core COMPAT_* constant in code is documented in DEFINITIONS.md).
  - DEF-005: DEFINITIONS.md entry schema, slug uniqueness, and alias-collision hygiene.
  - DEF-006: First-use deep-linking of curated defined terms to `DEFINITIONS.md#<slug>`
             (fail-closed ERROR on top-level normative docs; advisory WARN on historical ADRs).

Stdlib Python 3.12+ only. Zero external dependencies. Fail-closed (`S-004`).
"""

from __future__ import annotations

import argparse
import dataclasses
import json
import os
import re
import sys
from pathlib import Path
from typing import Any

# Top-level normative docs where DEF-006 first-use deep-linking is fail-closed (ERROR).
NORMATIVE_DOCS: tuple[str, ...] = (
    "AGENTS.md",
    "README.md",
    "docs/BUILDING.md",
    "docs/OPERATORS_GUIDE.md",
    "docs/REQUIREMENTS.md",
    "docs/ROADMAP.md",
    "docs/testing/README.md",
)

EXCLUDED_DIR_PARTS: frozenset[str] = frozenset(
    {
        ".git",
        "build",
        ".gradle",
        "paper-api",
        "paper-server",
        ".checkstyle",
        "paper-checkstyle",
        "work",
        "node_modules",
        "__pycache__",
    }
)

HEADING_RE = re.compile(r"^(#{1,6})\s+(.+?)\s*#*\s*$")
HTML_ANCHOR_RE = re.compile(r'<a\s+[^>]*(?:id|name)\s*=\s*["\']([^"\']+)["\']', re.IGNORECASE)
HTML_HREF_RE = re.compile(r'<a\s+[^>]*href\s*=\s*["\']([^"\']+)["\']', re.IGNORECASE)
MD_LINK_RE = re.compile(r"(?<!!)\[([^\]]*)\]\(([^)]+)\)")
BACKTICK_TOKEN_RE = re.compile(r"`([^`\r\n]+)`")
REQ_ID_RE = re.compile(r"\b(REQ-GL-[A-Z0-9]+-\d{3})\b")
GOLDLEAF_ADR_RE = re.compile(r"\b(goldleaf-ADR-\d{3})\b", re.IGNORECASE)
HTML_COMMENT_RE = re.compile(r"<!--.*?-->", re.DOTALL)

# Core COMPAT_* identifiers checked for DEF-004 completeness in DEFINITIONS.md.
CORE_COMPAT_CODES: tuple[str, ...] = (
    "COMPAT_AUTO_BRIDGED",
    "COMPAT_INTAKE_REWRITTEN",
    "COMPAT_ESCALATED_WARN",
    "COMPAT_REJECTED_UNSAFE",
    "COMPAT_UNLIFTABLE_SYNC_CONTINUATION",
    "COMPAT_DEADLOCK_WOUND",
    "COMPAT_BLOCKING_CALL",
)

CANONICAL_SHARD_CODES: frozenset[str] = frozenset(
    {
        "SHARD_READY",
        "SHARD_WARN_LOCAL_HEAP",
        "SHARD_UNSUPPORTED_LOCAL_CLOSURE",
    }
)


@dataclasses.dataclass(frozen=True)
class Finding:
    rule_id: str
    severity: str  # ERROR | WARN
    location: str
    message: str


@dataclasses.dataclass(frozen=True)
class DefinitionEntry:
    title: str
    slug: str
    lineno: int
    kind: str
    domain: str
    aliases: tuple[str, ...]
    disambiguates: tuple[str, ...]
    governed_by: tuple[str, ...]
    verified_symbols: tuple[str, ...]
    definition: str


@dataclasses.dataclass(frozen=True)
class RequiredLinkTerm:
    label: str
    pattern: re.Pattern[str]
    target_slug: str
    alt_slugs: tuple[str, ...] = ()


# Curated high-signal terms requiring first-use deep-linking to DEFINITIONS.md#<slug>.
REQUIRED_LINK_TERMS: tuple[RequiredLinkTerm, ...] = (
    # Work classes & empirical root-cause terms
    RequiredLinkTerm("PR Blocker", re.compile(r"\bPR Blocker\b"), "pr-blocker"),
    RequiredLinkTerm("Release Blocker", re.compile(r"\bRelease Blocker\b"), "release-blocker"),
    RequiredLinkTerm("Release Task", re.compile(r"\bRelease Task\b"), "release-task"),
    RequiredLinkTerm("Pending Verification", re.compile(r"\bPending Verification\b"), "pending-verification"),
    RequiredLinkTerm("Tracked Debt", re.compile(r"\bTracked Debt\b"), "tracked-debt"),
    RequiredLinkTerm(
        "Unconfirmed Hypothesis",
        re.compile(r"\b(?:unconfirmed hypothesis|hypothesis \(unconfirmed\))\b", re.IGNORECASE),
        "unconfirmed-hypothesis",
    ),
    RequiredLinkTerm(
        "Confirmed Root Cause",
        re.compile(r"\bconfirmed root cause\b", re.IGNORECASE),
        "confirmed-root-cause",
    ),
    # Safety prohibitions S-001..S-007 (range `S-001..S-007` may link to #s-001)
    RequiredLinkTerm("S-001", re.compile(r"\bS-001\b"), "s-001"),
    RequiredLinkTerm("S-002", re.compile(r"\bS-002\b"), "s-002", ("s-001",)),
    RequiredLinkTerm("S-003", re.compile(r"\bS-003\b"), "s-003", ("s-001",)),
    RequiredLinkTerm("S-004", re.compile(r"\bS-004\b"), "s-004", ("s-001",)),
    RequiredLinkTerm("S-005", re.compile(r"\bS-005\b"), "s-005", ("s-001",)),
    RequiredLinkTerm("S-006", re.compile(r"\bS-006\b"), "s-006", ("s-001",)),
    RequiredLinkTerm("S-007", re.compile(r"\bS-007\b"), "s-007", ("s-001",)),
    # Folia threading rules F-001..F-003 (range `F-001..F-003` may link to #f-001)
    RequiredLinkTerm("F-001", re.compile(r"\bF-001\b"), "f-001"),
    RequiredLinkTerm("F-002", re.compile(r"\bF-002\b"), "f-002", ("f-001",)),
    RequiredLinkTerm("F-003", re.compile(r"\bF-003\b"), "f-003", ("f-001",)),
    # Process rules
    RequiredLinkTerm("Rule D-002", re.compile(r"\bRule D-002\b"), "rule-d-002"),
    RequiredLinkTerm("Rule D-005", re.compile(r"\bRule D-005(?:\.\d+)?\b"), "rule-d-005"),
    RequiredLinkTerm("Rule D-010", re.compile(r"\bRule D-010\b"), "rule-d-010"),
    RequiredLinkTerm("Rule D-011", re.compile(r"\bRule D-011\b"), "rule-d-011"),
    RequiredLinkTerm("Rule D-012", re.compile(r"\bRule D-012\b"), "rule-d-012"),
    # Global verification gates
    RequiredLinkTerm("Gate 1", re.compile(r"\bGate 1\b(?!\s*[A-Z])"), "gate-1"),
    RequiredLinkTerm("Gate 8", re.compile(r"\bGate 8\b"), "gate-8"),
    RequiredLinkTerm("Gate 9", re.compile(r"\bGate 9\b"), "gate-9"),
    RequiredLinkTerm("Gate 10", re.compile(r"\bGate 10\b"), "gate-10"),
    # Fork boundaries
    RequiredLinkTerm("Layer 1", re.compile(r"\bLayer 1\b"), "layer-1-spi", ("verification-pyramid",)),
    RequiredLinkTerm("Layer 2", re.compile(r"\bLayer 2\b"), "layer-2-engine", ("verification-pyramid",)),
    # Key GoldLeaf domain terms & code registries
    RequiredLinkTerm("Paperweight", re.compile(r"\bPaperweight\b"), "paperweight"),
    RequiredLinkTerm("QSBR", re.compile(r"\b(?:QSBR|QsbrReclaimer)\b"), "qsbr"),
    RequiredLinkTerm("ActiveSlab", re.compile(r"\bActiveSlab\b"), "activeslab"),
    RequiredLinkTerm("OffHeapDirtyOverlay", re.compile(r"\bOffHeapDirtyOverlay\b"), "offheapdirtyoverlay"),
    RequiredLinkTerm("Ghost View-Ring", re.compile(r"\bGhost View-Ring\b"), "ghost-view-ring"),
    RequiredLinkTerm("SectionFolio", re.compile(r"\bSectionFolio\b"), "sectionfolio"),
    RequiredLinkTerm("sectionEpoch", re.compile(r"\bsectionEpoch\b"), "sectionepoch"),
    RequiredLinkTerm("RegionLocal", re.compile(r"\bRegionLocal\b"), "regionlocal"),
    RequiredLinkTerm("Engine-Managed Locality", re.compile(r"\bEngine-Managed Locality\b"), "engine-managed-locality"),
    RequiredLinkTerm("GlobalStatusPlane", re.compile(r"\bGlobalStatusPlane\b"), "globalstatusplane"),
    RequiredLinkTerm("CompatEscrowSpi", re.compile(r"\bCompatEscrowSpi\b"), "compatescrowspi"),
    RequiredLinkTerm("NativeComputeRing", re.compile(r"\bNativeComputeRing\b"), "nativecomputering"),
    RequiredLinkTerm("ConnectionPacketRing", re.compile(r"\bConnectionPacketRing\b"), "connectionpacketring"),
    RequiredLinkTerm("NO_HZ", re.compile(r"\bNO_HZ\b"), "no_hz"),
    RequiredLinkTerm("TTSP", re.compile(r"\bTTSP\b"), "ttsp"),
    RequiredLinkTerm("Stillness SLO", re.compile(r"\b(?:Stillness SLO|stillness SLO)\b"), "stillness-slo"),
    RequiredLinkTerm("LCA-ICD-3.0", re.compile(r"\bLCA-ICD-3\.0\b"), "lca-icd-30"),
    RequiredLinkTerm("0-LZ", re.compile(r"\b0-LZ\b"), "0-lz"),
    RequiredLinkTerm("LCD2", re.compile(r"\bLCD2\b"), "lcd2"),
    RequiredLinkTerm("LCA_NET_V1", re.compile(r"\bLCA_NET_V1\b"), "lca_net_v1"),
    RequiredLinkTerm("DELTA_ROARING", re.compile(r"\bDELTA_ROARING\b"), "delta_roaring"),
    RequiredLinkTerm("FLAT_BITPACK", re.compile(r"\bFLAT_BITPACK\b"), "flat_bitpack"),
    RequiredLinkTerm("SEC-DED", re.compile(r"\bSEC-DED\b"), "hamming-sec-ded"),
    RequiredLinkTerm("CBIT", re.compile(r"\bCBIT\b"), "cbit-t1-t8"),
    RequiredLinkTerm("WAF", re.compile(r"\bWAF\b"), "waf"),
    RequiredLinkTerm("AIMD", re.compile(r"\bAIMD\b"), "aimd"),
    RequiredLinkTerm("LSHD", re.compile(r"\bLSHD\b"), "lshd-v1"),
    RequiredLinkTerm("startConfigCount", re.compile(r"\bstartConfigCount\b"), "startconfigcount"),
    RequiredLinkTerm("RYOW", re.compile(r"\bRYOW\b"), "ryow"),
    RequiredLinkTerm("ODCT", re.compile(r"\bODCT\b"), "odct"),
    RequiredLinkTerm("E-HRW", re.compile(r"\bE-HRW\b"), "e-hrw"),
    RequiredLinkTerm("GWAL", re.compile(r"\bGWAL\b"), "gwal"),
    RequiredLinkTerm("GL-PATCH", re.compile(r"\bGL-PATCH-\d{3}\b"), "gl-patch-rules"),
    RequiredLinkTerm("INTAKE", re.compile(r"\bINTAKE-\d{3}\b"), "intake-rules"),
    RequiredLinkTerm("GL_ERR", re.compile(r"\bGL_ERR_[A-Z0-9_*]+\b"), "native-c11-abi-and-error-codes"),
    RequiredLinkTerm("DEVIATION", re.compile(r"\bDEVIATION_[A-Z0-9_*]+\b"), "deviation-codes"),
    RequiredLinkTerm(
        "SHARD_COMPAT",
        re.compile(r"\bSHARD_(?:READY|WARN_[A-Z0-9_]+|UNSUPPORTED_[A-Z0-9_]+)\b"),
        "shard-compatibility-codes",
    ),
)


def github_slug(heading_text: str) -> str:
    """Computes GitHub Flavored Markdown heading anchor slug."""
    s = MD_LINK_RE.sub(r"\1", heading_text)
    s = re.sub(r"<[^>]+>", "", s)
    s = s.replace("`", "").replace("**", "").replace("*", "")
    s = s.strip().lower()
    out: list[str] = []
    for ch in s:
        if ch.isalnum() or ch in (" ", "-", "_"):
            out.append("-" if ch == " " else ch)
    return "".join(out)


def _canonical_adr_id(raw: str) -> str:
    m = re.search(r"ADR-0*(\d+)", raw, re.IGNORECASE)
    if not m:
        return raw.strip()
    return f"goldleaf-ADR-{int(m.group(1)):03d}"


def discover_markdown_files(repo_root: Path) -> list[Path]:
    files: list[Path] = []
    for path in sorted(repo_root.rglob("*.md")):
        rel_parts = path.relative_to(repo_root).parts
        if any(part in EXCLUDED_DIR_PARTS for part in rel_parts):
            continue
        files.append(path)
    return files


def extract_anchors(md_path: Path) -> set[str]:
    """Extracts all GitHub heading anchors and explicit HTML <a id/name> anchors from a Markdown file."""
    anchors: set[str] = set()
    counts: dict[str, int] = {}
    in_fence = False
    fence_char = ""
    text = md_path.read_text(encoding="utf-8", errors="replace")
    for line in text.splitlines():
        stripped = line.lstrip()
        if stripped.startswith(("```", "~~~")):
            ch = stripped[0]
            if not in_fence:
                in_fence = True
                fence_char = ch
            elif ch == fence_char:
                in_fence = False
            continue
        if in_fence:
            continue
        for am in HTML_ANCHOR_RE.finditer(line):
            anchors.add(am.group(1).strip())
        hm = HEADING_RE.match(line)
        if hm:
            base = github_slug(hm.group(2))
            if base in counts:
                counts[base] += 1
                anchors.add(f"{base}-{counts[base]}")
            else:
                counts[base] = 0
                anchors.add(base)
    return anchors


def _extract_line_links(line: str) -> list[tuple[int, int, str, str]]:
    """Extracts markdown `[text](url)` spans while skipping literal inline code spans."""
    results: list[tuple[int, int, str, str]] = []
    n = len(line)
    i = 0
    while i < n:
        ch = line[i]
        if ch == "`":
            # Skip inline code span outside any markdown link
            ticks = 1
            while i + ticks < n and line[i + ticks] == "`":
                ticks += 1
            end = line.find("`" * ticks, i + ticks)
            i = (end + ticks) if end != -1 else n
            continue
        if ch == "!" and i + 1 < n and line[i + 1] == "[":
            # Skip image syntax `![alt](url)`
            i += 2
            continue
        if ch == "[":
            start = i
            j = i + 1
            bracket_depth = 1
            while j < n and bracket_depth > 0:
                if line[j] == "`":
                    ticks = 1
                    while j + ticks < n and line[j + ticks] == "`":
                        ticks += 1
                    end = line.find("`" * ticks, j + ticks)
                    j = (end + ticks) if end != -1 else n
                    continue
                if line[j] == "[":
                    bracket_depth += 1
                elif line[j] == "]":
                    bracket_depth -= 1
                j += 1
            if bracket_depth == 0 and j < n and line[j] == "(":
                text_content = line[start + 1 : j - 1]
                k = j + 1
                paren_depth = 1
                while k < n and paren_depth > 0:
                    if line[k] == "(":
                        paren_depth += 1
                    elif line[k] == ")":
                        paren_depth -= 1
                    k += 1
                if paren_depth == 0:
                    url_content = line[j + 1 : k - 1]
                    results.append((start, k, text_content, url_content))
                    i = k
                    continue
        i += 1
    return results


def _clean_link_target(raw: str) -> str:
    t = raw.strip()
    if t.startswith("<") and ">" in t:
        t = t[1 : t.index(">")]
    else:
        # Strip optional markdown link title `(path "title")`
        t = t.split()[0] if t else ""
    return t


def _check_def001_links(repo_root: Path, md_files: list[Path]) -> list[Finding]:
    """DEF-001: Validates all local file links, #anchors, and repo boundaries across all .md files."""
    findings: list[Finding] = []
    repo_resolved = repo_root.resolve()
    anchor_cache: dict[Path, set[str]] = {p.resolve(): extract_anchors(p) for p in md_files}

    for md_path in md_files:
        rel = md_path.relative_to(repo_root).as_posix()
        base_dir = md_path.parent
        text = md_path.read_text(encoding="utf-8", errors="replace")
        in_fence = False
        fence_char = ""

        for lineno, raw_line in enumerate(text.splitlines(), 1):
            stripped = raw_line.lstrip()
            if stripped.startswith(("```", "~~~")):
                ch = stripped[0]
                if not in_fence:
                    in_fence = True
                    fence_char = ch
                elif ch == fence_char:
                    in_fence = False
                continue
            if in_fence:
                continue

            raw_targets: list[str] = [url for _, _, _, url in _extract_line_links(raw_line)]
            for m in HTML_HREF_RE.finditer(raw_line):
                raw_targets.append(m.group(1))

            for raw_t in raw_targets:
                target = _clean_link_target(raw_t)
                if not target or target.startswith(("http://", "https://", "mailto:", "data:", "javascript:")):
                    continue
                if "#" in target:
                    fpath_part, anchor = target.split("#", 1)
                else:
                    fpath_part, anchor = target, None

                if not fpath_part:
                    target_path = md_path.resolve()
                else:
                    candidate = (base_dir / fpath_part).resolve()
                    try:
                        candidate.relative_to(repo_resolved)
                    except ValueError:
                        findings.append(
                            Finding(
                                "DEF-001",
                                "ERROR",
                                f"{rel}:{lineno}",
                                f"Relative link `{target}` escapes GoldLeaf repository root (use `DEFINITIONS.md#external-monorepo-provenance` for external monorepo docs).",
                            )
                        )
                        continue
                    target_path = candidate

                if not target_path.exists():
                    findings.append(
                        Finding(
                            "DEF-001",
                            "ERROR",
                            f"{rel}:{lineno}",
                            f"Broken relative link `{target}` (resolved path does not exist).",
                        )
                    )
                    continue

                if anchor:
                    if target_path.suffix.lower() == ".md":
                        anchors = anchor_cache.get(target_path)
                        if anchors is None:
                            anchors = extract_anchors(target_path)
                            anchor_cache[target_path] = anchors
                        if anchor not in anchors:
                            findings.append(
                                Finding(
                                    "DEF-001",
                                    "ERROR",
                                    f"{rel}:{lineno}",
                                    f"Broken anchor link `{target}`: heading slug `#{anchor}` not found in `{target_path.relative_to(repo_resolved).as_posix()}`.",
                                )
                            )
    return findings


def parse_definitions_md(defs_path: Path) -> tuple[list[DefinitionEntry], list[Finding]]:
    """Parses #### entries and machine-readable metadata bullets from docs/DEFINITIONS.md."""
    entries: list[DefinitionEntry] = []
    findings: list[Finding] = []
    if not defs_path.is_file():
        findings.append(Finding("DEF-005", "ERROR", "docs/DEFINITIONS.md", "Missing canonical docs/DEFINITIONS.md"))
        return entries, findings

    lines = defs_path.read_text(encoding="utf-8", errors="replace").splitlines()
    seen_slugs: dict[str, int] = {}

    cur_title: str | None = None
    cur_line = 0
    cur_body: list[str] = []

    def flush_entry() -> None:
        nonlocal cur_title, cur_line, cur_body
        if cur_title is None:
            return
        slug = github_slug(cur_title)
        if slug in seen_slugs:
            findings.append(
                Finding(
                    "DEF-005",
                    "ERROR",
                    f"docs/DEFINITIONS.md:{cur_line}",
                    f"Duplicate definition heading slug `#{slug}` (already defined at line {seen_slugs[slug]}).",
                )
            )
        else:
            seen_slugs[slug] = cur_line

        kind = ""
        domain = ""
        aliases: list[str] = []
        disambiguates: list[str] = []
        governed_by: list[str] = []
        verified_symbols: list[str] = []
        def_lines: list[str] = []
        in_def = False

        for ln in cur_body:
            s = ln.strip()
            if s.startswith("- **Kind:**"):
                in_def = False
                km = re.search(r"\*\*Kind:\*\*\s*`([^`]+)`", s)
                dm = re.search(r"\*\*Domain:\*\*\s*`([^`]+)`", s)
                kind = km.group(1).strip() if km else ""
                domain = dm.group(1).strip() if dm else ""
            elif s.startswith("- **Aliases:**"):
                in_def = False
                aliases.extend(BACKTICK_TOKEN_RE.findall(s))
            elif s.startswith("- **Disambiguates:**"):
                in_def = False
                disambiguates.extend(BACKTICK_TOKEN_RE.findall(s))
            elif s.startswith("- **Governed by:**"):
                in_def = False
                governed_by.extend(BACKTICK_TOKEN_RE.findall(s))
            elif s.startswith("- **Verified symbols:**"):
                in_def = False
                verified_symbols.extend(BACKTICK_TOKEN_RE.findall(s))
            elif s.startswith("- **Definition:**"):
                in_def = True
                def_lines.append(s[len("- **Definition:**") :].strip())
            elif in_def and (ln.startswith("  ") or not s):
                def_lines.append(s)
            elif s == "---":
                in_def = False

        definition = "\n".join(def_lines).strip()
        if not kind:
            findings.append(
                Finding(
                    "DEF-005",
                    "ERROR",
                    f"docs/DEFINITIONS.md:{cur_line}",
                    f"Definition `#### {cur_title}` is missing required `- **Kind:**` metadata.",
                )
            )
        if not definition:
            findings.append(
                Finding(
                    "DEF-005",
                    "ERROR",
                    f"docs/DEFINITIONS.md:{cur_line}",
                    f"Definition `#### {cur_title}` is missing required `- **Definition:**` text.",
                )
            )

        entries.append(
            DefinitionEntry(
                title=cur_title,
                slug=slug,
                lineno=cur_line,
                kind=kind,
                domain=domain,
                aliases=tuple(aliases),
                disambiguates=tuple(disambiguates),
                governed_by=tuple(governed_by),
                verified_symbols=tuple(verified_symbols),
                definition=definition,
            )
        )
        cur_title = None
        cur_body = []

    in_fence = False
    for idx, line in enumerate(lines, 1):
        if line.lstrip().startswith(("```", "~~~")):
            in_fence = not in_fence
            if cur_title is not None:
                cur_body.append(line)
            continue
        if in_fence:
            if cur_title is not None:
                cur_body.append(line)
            continue
        if re.match(r"^#{1,3}\s+", line):
            flush_entry()
            continue
        m4 = re.match(r"^####\s+(.+?)\s*#*\s*$", line)
        if m4:
            flush_entry()
            cur_title = m4.group(1).strip()
            cur_line = idx
            cur_body = []
            continue
        if cur_title is not None:
            cur_body.append(line)
    flush_entry()

    # Alias collision hygiene (unqualified aliases must be unique unless Disambiguates is declared)
    alias_owners: dict[str, DefinitionEntry] = {}
    for entry in entries:
        if entry.disambiguates:
            continue
        for alias in entry.aliases:
            key = alias.strip()
            if key in alias_owners:
                prev = alias_owners[key]
                findings.append(
                    Finding(
                        "DEF-005",
                        "ERROR",
                        f"docs/DEFINITIONS.md:{entry.lineno}",
                        f"Alias `{key}` in `#### {entry.title}` collides with `#### {prev.title}` (line {prev.lineno}) without `Disambiguates:` scope.",
                    )
                )
            else:
                alias_owners[key] = entry

    return entries, findings


def discover_live_registries(repo_root: Path) -> dict[str, set[str]]:
    """Extracts authoritative code registries directly from GoldLeaf source/header/script files."""
    regs: dict[str, set[str]] = {
        "gl_err": set(),
        "gl_patch": set(),
        "intake": set(),
        "deviation": set(),
        "compat_core": set(),
        "shard": set(),
        "native_abi_version": set(),
    }

    native_h = repo_root / "folia-server" / "native" / "goldleaf_native.h"
    if native_h.is_file():
        txt = native_h.read_text(encoding="utf-8", errors="replace")
        for m in re.findall(r"^\s*#define\s+(GL_(?:OK|ERR_[A-Z0-9_]+))\b", txt, re.MULTILINE):
            regs["gl_err"].add(m)
        vm = re.search(r"^\s*#define\s+GOLDLEAF_NATIVE_ABI_VERSION\s+(\d+u?)\b", txt, re.MULTILINE)
        if vm:
            regs["native_abi_version"].add(vm.group(1))

    patch_audit = repo_root / "scripts" / "patch_static_audit.py"
    if patch_audit.is_file():
        txt = patch_audit.read_text(encoding="utf-8", errors="replace")
        for m in re.findall(r'["\'](GL-PATCH-\d{3})["\']\s*:\s*RuleSpec', txt):
            regs["gl_patch"].add(m)

    pr_intake = repo_root / "scripts" / "pr_intake_gate.py"
    if pr_intake.is_file():
        txt = pr_intake.read_text(encoding="utf-8", errors="replace")
        for m in re.findall(r'code\s*=\s*["\'](INTAKE-\d{3})["\']', txt):
            regs["intake"].add(m)

    dev_test = (
        repo_root
        / "folia-server"
        / "src"
        / "test"
        / "java"
        / "dev"
        / "leafcraft"
        / "goldleaf"
        / "diagnostics"
        / "DeviationBoundaryPreflightTest.java"
    )
    if dev_test.is_file():
        txt = dev_test.read_text(encoding="utf-8", errors="replace")
        for m in re.findall(r"\b(DEVIATION_[A-Z0-9_]+)\b", txt):
            regs["deviation"].add(m)

    # Also cross-check sibling api/bytecode-api CompatStaticAnalysisReport if available in workspace
    sibling_report = (
        repo_root.parent
        / "api"
        / "bytecode-api"
        / "src"
        / "main"
        / "java"
        / "io"
        / "github"
        / "dailystruggle"
        / "bytecode"
        / "CompatStaticAnalysisReport.java"
    )
    if sibling_report.is_file():
        txt = sibling_report.read_text(encoding="utf-8", errors="replace")
        for m in re.findall(r"\b(DEVIATION_[A-Z0-9_]+)\s*\(", txt):
            regs["deviation"].add(m)
        for m in re.findall(r"\b(SHARD_(?:READY|WARN_[A-Z0-9_]+|UNSUPPORTED_[A-Z0-9_]+))\b", txt):
            regs["shard"].add(m)
    if not regs["shard"] and dev_test.is_file():
        regs["shard"] = set(CANONICAL_SHARD_CODES)

    # Core COMPAT_* codes present in GoldLeaf Java sources
    java_root = repo_root / "folia-server" / "src" / "main" / "java" / "dev" / "leafcraft" / "goldleaf"
    if java_root.is_dir():
        found_compat: set[str] = set()
        for jf in java_root.rglob("*.java"):
            jtxt = jf.read_text(encoding="utf-8", errors="replace")
            for code in CORE_COMPAT_CODES:
                if code in jtxt:
                    found_compat.add(code)
        regs["compat_core"] = found_compat

    return regs


def _symbol_exists_in_text(symbol: str, text: str) -> bool:
    escaped = re.escape(symbol)
    pat = re.compile(rf"(?<![A-Za-z0-9_]){escaped}(?![A-Za-z0-9_])")
    return pat.search(text) is not None


def _check_def002_and_def004(
    repo_root: Path,
    entries: list[DefinitionEntry],
    md_files: list[Path],
    regs: dict[str, set[str]],
    defs_path: Path,
) -> list[Finding]:
    findings: list[Finding] = []
    file_cache: dict[Path, str] = {}

    def read_text(p: Path) -> str | None:
        if p not in file_cache:
            if not p.is_file():
                return None
            file_cache[p] = p.read_text(encoding="utf-8", errors="replace")
        return file_cache[p]

    # DEF-002a: Verified symbols in DEFINITIONS.md exist verbatim in declared files
    documented_tokens: set[str] = set()
    for entry in entries:
        documented_tokens.add(entry.title)
        documented_tokens.update(entry.aliases)
        for spec in entry.verified_symbols:
            if "#" in spec:
                rel_file, sym = spec.split("#", 1)
            else:
                rel_file, sym = spec, ""
            target = (repo_root / rel_file).resolve()
            txt = read_text(target)
            if txt is None:
                findings.append(
                    Finding(
                        "DEF-002",
                        "ERROR",
                        f"docs/DEFINITIONS.md:{entry.lineno}",
                        f"Verified symbol file `{rel_file}` in `#### {entry.title}` does not exist.",
                    )
                )
                continue
            if sym:
                documented_tokens.add(sym)
                if not _symbol_exists_in_text(sym, txt):
                    findings.append(
                        Finding(
                            "DEF-002",
                            "ERROR",
                            f"docs/DEFINITIONS.md:{entry.lineno}",
                            f"Verified symbol `{sym}` not found in `{rel_file}` (from `#### {entry.title}`).",
                        )
                    )

    # DEF-002b: Native ABI version parity in DEFINITIONS.md
    if regs["native_abi_version"] and defs_path.is_file():
        expected_abi = next(iter(regs["native_abi_version"]))
        defs_txt = read_text(defs_path) or ""
        m = re.search(r"GOLDLEAF_NATIVE_ABI_VERSION\s*=\s*(\d+u?)\b", defs_txt)
        if m and m.group(1) != expected_abi:
            findings.append(
                Finding(
                    "DEF-002",
                    "ERROR",
                    "docs/DEFINITIONS.md",
                    f"Drifted `GOLDLEAF_NATIVE_ABI_VERSION` in docs/DEFINITIONS.md (`{m.group(1)}`, live header is `{expected_abi}`).",
                )
            )

    # DEF-002c: Repo-wide anti-drift scan across ALL GoldLeaf Markdown files
    drift_checks: list[tuple[str, re.Pattern[str], set[str]]] = []
    if regs["deviation"]:
        drift_checks.append(("DEVIATION_*", re.compile(r"\b(DEVIATION_[A-Z0-9_]+)\b"), regs["deviation"]))
    if regs["gl_err"]:
        drift_checks.append(("GL_ERR_*", re.compile(r"\b(GL_(?:OK|ERR_[A-Z0-9_]+))\b"), regs["gl_err"]))
    if regs["gl_patch"]:
        drift_checks.append(("GL-PATCH-*", re.compile(r"\b(GL-PATCH-\d{3})\b"), regs["gl_patch"]))
    if regs["intake"]:
        drift_checks.append(("INTAKE-*", re.compile(r"\b(INTAKE-\d{3})\b"), regs["intake"]))
    if regs["shard"]:
        drift_checks.append(
            ("SHARD_*", re.compile(r"\b(SHARD_(?:READY|WARN_[A-Z0-9_]+|UNSUPPORTED_[A-Z0-9_]+))\b"), regs["shard"])
        )

    for md_path in md_files:
        rel = md_path.relative_to(repo_root).as_posix()
        txt = read_text(md_path) or ""
        in_fence = False
        for lineno, line in enumerate(txt.splitlines(), 1):
            if line.lstrip().startswith(("```", "~~~")):
                in_fence = not in_fence
                continue
            if in_fence:
                continue
            for family, pat, valid_set in drift_checks:
                for tok in pat.findall(line):
                    if tok not in valid_set:
                        findings.append(
                            Finding(
                                "DEF-002",
                                "ERROR",
                                f"{rel}:{lineno}",
                                f"Drifted/unknown {family} identifier `{tok}` (valid live registry: {', '.join(sorted(valid_set))}).",
                            )
                        )

    # DEF-004: Live code-registry completeness in DEFINITIONS.md
    for family, key in (
        ("GL_OK/GL_ERR_*", "gl_err"),
        ("GL-PATCH-*", "gl_patch"),
        ("INTAKE-*", "intake"),
        ("DEVIATION_*", "deviation"),
        ("COMPAT_*", "compat_core"),
        ("SHARD_*", "shard"),
    ):
        for tok in sorted(regs[key]):
            if tok not in documented_tokens:
                findings.append(
                    Finding(
                        "DEF-004",
                        "ERROR",
                        "docs/DEFINITIONS.md",
                        f"Live code registry constant `{tok}` ({family}) is missing from `docs/DEFINITIONS.md`.",
                    )
                )

    return findings


def _check_def003_governance_refs(
    repo_root: Path,
    entries: list[DefinitionEntry],
    md_files: list[Path],
) -> list[Finding]:
    """DEF-003: Validates goldleaf-ADR-NNN, REQ-GL-*, and explicit external: tags."""
    findings: list[Finding] = []
    adr_dir = repo_root / "docs" / "adr"
    valid_adrs: set[str] = set()
    if adr_dir.is_dir():
        for p in adr_dir.glob("goldleaf-ADR-*.md"):
            m = re.match(r"^(goldleaf-ADR-\d+)", p.name, re.IGNORECASE)
            if m:
                valid_adrs.add(_canonical_adr_id(m.group(1)))

    req_path = repo_root / "docs" / "REQUIREMENTS.md"
    valid_reqs: set[str] = set()
    if req_path.is_file():
        valid_reqs.update(REQ_ID_RE.findall(req_path.read_text(encoding="utf-8", errors="replace")))

    # Check Governed by: tokens in DEFINITIONS.md
    for entry in entries:
        for tok in entry.governed_by:
            t = tok.strip()
            if t.startswith("external:"):
                continue
            if GOLDLEAF_ADR_RE.fullmatch(t):
                cid = _canonical_adr_id(t)
                if valid_adrs and cid not in valid_adrs:
                    findings.append(
                        Finding(
                            "DEF-003",
                            "ERROR",
                            f"docs/DEFINITIONS.md:{entry.lineno}",
                            f"Unknown GoldLeaf ADR `{t}` in `#### {entry.title}` `Governed by:`.",
                        )
                    )
            elif REQ_ID_RE.fullmatch(t):
                if valid_reqs and t not in valid_reqs:
                    findings.append(
                        Finding(
                            "DEF-003",
                            "ERROR",
                            f"docs/DEFINITIONS.md:{entry.lineno}",
                            f"Unknown requirement `{t}` in `#### {entry.title}` `Governed by:`.",
                        )
                    )
            else:
                findings.append(
                    Finding(
                        "DEF-003",
                        "ERROR",
                        f"docs/DEFINITIONS.md:{entry.lineno}",
                        f"Unrecognized or untagged external governance reference `{t}` in `#### {entry.title}` (prefix external monorepo IDs with `external:`).",
                    )
                )

    # Check all GoldLeaf .md files (except ADR-TEMPLATE.md) for unknown goldleaf-ADR-NNN or REQ-GL-* IDs
    for md_path in md_files:
        rel = md_path.relative_to(repo_root).as_posix()
        if rel.endswith("ADR-TEMPLATE.md"):
            continue
        in_fence = False
        for lineno, line in enumerate(md_path.read_text(encoding="utf-8", errors="replace").splitlines(), 1):
            if line.lstrip().startswith(("```", "~~~")):
                in_fence = not in_fence
                continue
            if in_fence:
                continue
            if valid_adrs:
                for adr in GOLDLEAF_ADR_RE.findall(line):
                    cid = _canonical_adr_id(adr)
                    if cid not in valid_adrs:
                        findings.append(
                            Finding(
                                "DEF-003",
                                "ERROR",
                                f"{rel}:{lineno}",
                                f"Reference to non-existent ADR `{adr}`.",
                            )
                        )
            if valid_reqs:
                for req in REQ_ID_RE.findall(line):
                    if req not in valid_reqs:
                        findings.append(
                            Finding(
                                "DEF-003",
                                "ERROR",
                                f"{rel}:{lineno}",
                                f"Reference to non-existent requirement `{req}`.",
                            )
                        )
    return findings


def _check_def006_deep_links(
    repo_root: Path,
    defs_path: Path,
    md_files: list[Path],
) -> list[Finding]:
    """DEF-006: First-use deep-linking of curated terms in normative docs (ERROR) and historical ADRs (WARN)."""
    findings: list[Finding] = []
    if not defs_path.is_file():
        return findings
    defs_resolved = defs_path.resolve()
    defs_anchors = extract_anchors(defs_path)

    targets: list[tuple[Path, str]] = []
    for rel in NORMATIVE_DOCS:
        p = repo_root / rel
        if p.is_file():
            targets.append((p, "ERROR"))
    for p in md_files:
        rel = p.relative_to(repo_root).as_posix()
        if rel.startswith("docs/adr/goldleaf-ADR-") and rel.endswith(".md"):
            targets.append((p, "WARN"))

    for md_path, severity in targets:
        rel = md_path.relative_to(repo_root).as_posix()
        rel_to_defs = os.path.relpath(defs_resolved, md_path.parent.resolve()).replace("\\", "/")
        raw_text = md_path.read_text(encoding="utf-8", errors="replace")
        # Strip HTML comments while preserving newline count
        cleaned_text = HTML_COMMENT_RE.sub(lambda m: "\n" * m.group(0).count("\n"), raw_text)

        satisfied: set[str] = set()
        reported: set[str] = set()
        in_fence = False
        fence_char = ""

        for lineno, line in enumerate(cleaned_text.splitlines(), 1):
            stripped = line.lstrip()
            if stripped.startswith(("```", "~~~")):
                ch = stripped[0]
                if not in_fence:
                    in_fence = True
                    fence_char = ch
                elif ch == fence_char:
                    in_fence = False
                continue
            if in_fence:
                continue
            # Skip headings and HTML-only lines
            if stripped.startswith("#") or stripped.startswith("<"):
                continue

            # Tokenize line into ordered segments: ("link", text, resolved_anchor_or_none) | ("plain", text, None)
            segments: list[tuple[str, str, str | None]] = []
            cursor = 0
            for start, end, link_text, raw_url_full in _extract_line_links(line):
                if start > cursor:
                    segments.append(("plain", line[cursor:start], None))
                raw_url = _clean_link_target(raw_url_full)
                resolved_anchor: str | None = None
                if raw_url and not raw_url.startswith(("http://", "https://", "mailto:")) and "#" in raw_url:
                    fpath_part, anc = raw_url.split("#", 1)
                    if fpath_part:
                        cand = (md_path.parent / fpath_part).resolve()
                        if cand == defs_resolved and anc in defs_anchors:
                            resolved_anchor = anc
                segments.append(("link", link_text, resolved_anchor))
                cursor = end
            if cursor < len(line):
                segments.append(("plain", line[cursor:], None))

            for seg_kind, seg_text, seg_anchor in segments:
                for term in REQUIRED_LINK_TERMS:
                    if term.label in satisfied or term.label in reported:
                        continue
                    if not term.pattern.search(seg_text):
                        continue
                    allowed_slugs = {term.target_slug, *term.alt_slugs}
                    if seg_kind == "link" and seg_anchor in allowed_slugs:
                        satisfied.add(term.label)
                    else:
                        reported.add(term.label)
                        findings.append(
                            Finding(
                                "DEF-006",
                                severity,
                                f"{rel}:{lineno}",
                                f"First occurrence of defined term `{term.label}` is not deep-linked to "
                                f"`[{term.label}]({rel_to_defs}#{term.target_slug})`.",
                            )
                        )
    return findings


def evaluate_all(repo_root: Path) -> tuple[list[Finding], dict[str, Any]]:
    repo_root = repo_root.resolve()
    defs_path = repo_root / "docs" / "DEFINITIONS.md"
    md_files = discover_markdown_files(repo_root)

    findings: list[Finding] = []
    entries, parse_findings = parse_definitions_md(defs_path)
    findings.extend(parse_findings)

    findings.extend(_check_def001_links(repo_root, md_files))
    regs = discover_live_registries(repo_root)
    findings.extend(_check_def002_and_def004(repo_root, entries, md_files, regs, defs_path))
    findings.extend(_check_def003_governance_refs(repo_root, entries, md_files))
    findings.extend(_check_def006_deep_links(repo_root, defs_path, md_files))

    errors = sum(1 for f in findings if f.severity == "ERROR")
    warnings = sum(1 for f in findings if f.severity == "WARN")
    summary = {
        "repo_root": str(repo_root),
        "markdown_files_scanned": len(md_files),
        "definitions_count": len(entries),
        "live_registries": {k: len(v) for k, v in regs.items()},
        "errors": errors,
        "warnings": warnings,
    }
    return findings, summary


def main(argv: list[str] | None = None) -> int:
    default_root = Path(os.environ.get("GOLDLEAF_REPO_ROOT") or Path(__file__).resolve().parent.parent)
    p = argparse.ArgumentParser(description="GoldLeaf Definitions, Link Integrity & Non-Drift Gate")
    p.add_argument("--repo-root", type=Path, default=default_root, help="GoldLeaf repository root")
    p.add_argument("--json-out", type=Path, default=None, help="Optional JSON report path")
    p.add_argument("--verbose", action="store_true", help="Print detailed gate summary and advisory warnings")
    args = p.parse_args(argv)

    findings, summary = evaluate_all(args.repo_root)
    if args.json_out is not None:
        args.json_out.parent.mkdir(parents=True, exist_ok=True)
        args.json_out.write_text(
            json.dumps({"summary": summary, "findings": [dataclasses.asdict(f) for f in findings]}, indent=2) + "\n",
            encoding="utf-8",
        )

    if args.verbose or summary["errors"] > 0:
        print(
            f"GoldLeaf Definitions Gate: {summary['definitions_count']} definitions | "
            f"{summary['markdown_files_scanned']} markdown files | "
            f"errors={summary['errors']}, warnings={summary['warnings']}"
        )

    for f in findings:
        if f.severity == "ERROR" or args.verbose:
            stream = sys.stderr if f.severity == "ERROR" else sys.stdout
            print(f"  [{f.severity}] {f.rule_id} [{f.location}]: {f.message}", file=stream)

    if summary["errors"] == 0:
        print(
            f"PASS: GoldLeaf Definitions & Non-Drift Gate cleared "
            f"(0 errors, {summary['warnings']} advisory ADR warnings)."
        )
        return 0
    print(f"FAIL: GoldLeaf Definitions & Non-Drift Gate found {summary['errors']} error(s).", file=sys.stderr)
    return 1


if __name__ == "__main__":
    raise SystemExit(main())

"""MkDocs build hook for GoldLeaf documentation (https://docs.leafcraft.net/goldleaf/).

Enforces search-index hygiene and link integrity:
  - Rewrites relative links escaping docs/ (e.g., ../packaging/README.md) to GitHub URLs.
  - Marks internal engineering specs and ADRs `noindex, follow` and drops them from
    sitemap.xml / sitemap.xml.gz so search engines focus on operator and plugin-developer docs.
  - Injects Open Graph metadata on every page and SoftwareApplication JSON-LD on index.md.
"""

from __future__ import annotations

import gzip
import html
import json
from pathlib import Path
import re

_REPO_URL_BASE = "https://github.com/LeafCraftDev/GoldLeaf"
_MD_LINK_RE = re.compile(r"\]\(\s*([^)\s]+?)((?:\s+\"[^\"]*\")?)\s*\)")
_SKIP_LINK_PREFIXES = (
    "http://",
    "https://",
    "mailto:",
    "tel:",
    "ftp:",
    "//",
)

_NOINDEX_PREFIXES: tuple[str, ...] = ("adr/",)
_NOINDEX_URIS: frozenset[str] = frozenset(
    {
        "CONTRIBUTING_INTERNAL.md",
        "REQUIREMENTS.md",
        "TRACEABILITY.md",
        "DEFINITIONS.md",
        "UPSTREAM_CANDIDATES.md",
        "REFERENCES.md",
        "testing/BENCHMARK_PORTABILITY_AUDIT.md",
        "testing/PUBLIC_BETA_SCOPE_RULES.md",
        "testing/BETA_TEST_CHECKLIST.md",
        "testing/BETA_TEST_PROCEDURES.md",
        "testing/TEST_PROCEDURES_CATALOG.md",
    }
)
_NOINDEX_META = '<meta name="robots" content="noindex, follow">'
_SITEMAP_URL_RE = re.compile(r"\s*<url>\s*<loc>([^<]*)</loc>.*?</url>", re.DOTALL)


def _is_noindex(src_uri: str) -> bool:
    norm = src_uri.replace("\\", "/")
    return norm.startswith(_NOINDEX_PREFIXES) or norm in _NOINDEX_URIS


def _uri_to_site_url(src_uri: str, site_url: str) -> str:
    base = site_url.rstrip("/")
    norm = src_uri.replace("\\", "/").lstrip("/")
    if norm.endswith(".md"):
        norm = norm[:-3]
    parts = [p for p in norm.split("/") if p]
    if parts and parts[-1] in ("index", "README"):
        parts.pop()
    return f"{base}/" + ("/".join(parts) + "/" if parts else "")


def on_page_markdown(markdown, page, config, files):
    """Rewrite relative links escaping docs_dir to canonical GitHub URLs."""
    docs_dir = Path(config["docs_dir"]).resolve()
    repo_root = docs_dir.parent
    src_uri = page.file.src_uri.replace("\\", "/")
    page_dir = (docs_dir / src_uri).parent.resolve()

    def repl(match: re.Match[str]) -> str:
        target = match.group(1)
        title = match.group(2) or ""
        lowered = target.lower()
        if lowered.startswith(_SKIP_LINK_PREFIXES) or target.startswith("/"):
            return match.group(0)
        if target.startswith("#"):
            norm_in_page = re.sub(r"-{2,}", "-", target)
            return f"]({norm_in_page}{title})" if norm_in_page != target else match.group(0)

        path_part, sep, frag = target.partition("#")
        raw_frag = f"#{frag}" if sep else ""
        norm_frag = f"#{re.sub(r'-{2,}', '-', frag)}" if sep else ""
        if not path_part:
            return match.group(0)

        resolved = (page_dir / path_part).resolve()
        try:
            resolved.relative_to(docs_dir)
            if norm_frag != raw_frag and path_part.endswith(".md"):
                return f"]({path_part}{norm_frag}{title})"
            return match.group(0)
        except ValueError:
            pass

        try:
            rel = resolved.relative_to(repo_root).as_posix()
        except ValueError:
            return match.group(0)

        kind = "tree" if path_part.endswith("/") or resolved.is_dir() else "blob"
        return f"]({_REPO_URL_BASE}/{kind}/HEAD/{rel}{raw_frag}{title})"

    return _MD_LINK_RE.sub(repl, markdown)


def _build_home_json_ld(site_url: str) -> str:
    payload = {
        "@context": "https://schema.org",
        "@type": "SoftwareApplication",
        "name": "GoldLeaf",
        "alternateName": "GoldLeaf Minecraft Server",
        "applicationCategory": "GameApplication",
        "operatingSystem": "Linux, Windows, macOS",
        "softwareRequirements": "Java 25 (OpenJDK 25), Minecraft 26.3+",
        "softwareVersion": "26.3-beta.1",
        "license": "https://www.gnu.org/licenses/gpl-3.0.en.html",
        "url": "https://leafcraft.net/mc/goldleaf/",
        "downloadUrl": "https://github.com/LeafCraftDev/GoldLeaf/releases",
        "codeRepository": _REPO_URL_BASE,
        "documentation": site_url,
        "description": (
            "Multithreaded Minecraft 26.3+ (Java 25) server built on Paper and Folia that runs "
            "Paper and Folia plugins together across CPU cores with native .lca world storage "
            "and CPU/GPU worldgen acceleration."
        ),
        "author": {
            "@type": "Organization",
            "name": "LeafCraft",
            "url": "https://leafcraft.net/",
        },
    }
    return '<script type="application/ld+json">\n' + json.dumps(payload, indent=2) + "\n</script>"


def on_post_page(output, page, config):
    """Add Open Graph metadata, home JSON-LD, and robots noindex on internal pages."""
    head_end = output.find("</head>")
    if head_end < 0:
        raise ValueError(f"no </head> in {page.file.src_uri}; cannot inject metadata")

    site_url = config.get("site_url") or "https://docs.leafcraft.net/goldleaf/"
    site_name = config.get("site_name") or "GoldLeaf Docs"
    meta_title = page.meta.get("title") if isinstance(page.meta, dict) else None
    page_title = meta_title or page.title or site_name
    full_title = page_title if page_title == site_name else f"{page_title} - {site_name}"
    meta_desc = (
        (page.meta.get("description") if isinstance(page.meta, dict) else None)
        or config.get("site_description")
        or ""
    )
    canonical = _uri_to_site_url(page.file.src_uri, site_url)
    og_image = "https://leafcraft.net/assets/img/GoldLeaf_icon.svg"

    injections: list[str] = []
    if 'property="og:title"' not in output:
        injections.extend(
            [
                '<meta property="og:type" content="website">',
                f'<meta property="og:site_name" content="{html.escape(str(site_name), quote=True)}">',
                f'<meta property="og:title" content="{html.escape(str(full_title), quote=True)}">',
                f'<meta property="og:description" content="{html.escape(str(meta_desc), quote=True)}">',
                f'<meta property="og:url" content="{html.escape(canonical, quote=True)}">',
                f'<meta property="og:image" content="{html.escape(og_image, quote=True)}">',
                '<meta name="twitter:card" content="summary">',
                f'<meta name="twitter:title" content="{html.escape(str(full_title), quote=True)}">',
                f'<meta name="twitter:description" content="{html.escape(str(meta_desc), quote=True)}">',
            ]
        )

    if page.file.src_uri.replace("\\", "/") == "index.md":
        injections.append(_build_home_json_ld(site_url))

    if _is_noindex(page.file.src_uri):
        injections.append(_NOINDEX_META)

    if not injections:
        return output
    return output[:head_end] + "\n".join(injections) + "\n" + output[head_end:]


def on_post_build(config):
    """Drop noindex internal engineering pages from sitemap.xml and sitemap.xml.gz."""
    site_dir = Path(config["site_dir"])
    sitemap = site_dir / "sitemap.xml"
    if not sitemap.is_file():
        return

    site_url = config.get("site_url") or "https://docs.leafcraft.net/goldleaf/"
    base = site_url.rstrip("/") + "/"
    noindex_prefixes = tuple(base + prefix for prefix in _NOINDEX_PREFIXES)
    noindex_exact = frozenset(_uri_to_site_url(uri, site_url) for uri in _NOINDEX_URIS)

    def keep(match: re.Match[str]) -> str:
        loc = match.group(1).strip()
        if loc in noindex_exact or loc.startswith(noindex_prefixes):
            return ""
        return match.group(0)

    text = _SITEMAP_URL_RE.sub(keep, sitemap.read_text(encoding="utf-8"))
    sitemap.write_text(text, encoding="utf-8")
    gz = site_dir / "sitemap.xml.gz"
    if gz.is_file():
        gz.write_bytes(gzip.compress(text.encode("utf-8"), mtime=0))

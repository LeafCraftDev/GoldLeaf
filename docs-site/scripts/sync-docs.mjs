/**
 * Syncs canonical Markdown from ../docs/ into docs-site/src/content/docs/ for Astro Starlight.
 *
 * Guarantees single-source-of-truth repo docs (GitHub browsing and invariant checks stay untouched)
 * while performing link rewriting, Mermaid wrapping, frontmatter synthesis, and noindex tagging.
 */

import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const SITE_ROOT = path.resolve(__dirname, '..');
const REPO_ROOT = path.resolve(SITE_ROOT, '..');
const DOCS_DIR = path.resolve(REPO_ROOT, 'docs');
const CONTENT_DIR = path.resolve(SITE_ROOT, 'build', 'docs');
const PUBLIC_DIR = path.resolve(SITE_ROOT, 'public');
const SRC_ASSETS_DIR = path.resolve(SITE_ROOT, 'src', 'assets');
const LANDING_SRC = path.resolve(SITE_ROOT, 'src', 'landing', 'index.mdx');

const REPO_URL_BASE = 'https://github.com/LeafCraftDev/GoldLeaf';
const rawBase = process.env.SITE_BASE || '/goldleaf';
const BASE_PREFIX = rawBase === '/' ? '/' : `/${rawBase.replace(/^\/+|\/+$/g, '')}/`;

const NOINDEX_PREFIXES = ['adr/'];
const NOINDEX_URIS = new Set([
  'CONTRIBUTING_INTERNAL.md',
  'REQUIREMENTS.md',
  'TRACEABILITY.md',
  'DEFINITIONS.md',
  'UPSTREAM_CANDIDATES.md',
  'REFERENCES.md',
  'testing/BENCHMARK_PORTABILITY_AUDIT.md',
  'testing/PUBLIC_BETA_SCOPE_RULES.md',
  'testing/BETA_TEST_CHECKLIST.md',
  'testing/BETA_TEST_PROCEDURES.md',
  'testing/TEST_PROCEDURES_CATALOG.md',
]);

const SKIP_LINK_PREFIXES = ['http://', 'https://', 'mailto:', 'tel:', 'ftp:', '//'];

function isNoindex(relPosix) {
  return NOINDEX_PREFIXES.some((p) => relPosix.startsWith(p)) || NOINDEX_URIS.has(relPosix);
}

function escapeYaml(str) {
  return JSON.stringify(String(str));
}

function escapeHtml(str) {
  return str
    .replace(/&/g, '&amp;')
    .replace(/</g, '&lt;')
    .replace(/>/g, '&gt;');
}

function copyDirRecursive(src, dest) {
  if (!fs.existsSync(src)) return;
  fs.mkdirSync(dest, { recursive: true });
  for (const entry of fs.readdirSync(src, { withFileTypes: true })) {
    const s = path.join(src, entry.name);
    const d = path.join(dest, entry.name);
    if (entry.isDirectory()) {
      copyDirRecursive(s, d);
    } else {
      fs.copyFileSync(s, d);
    }
  }
}

function walkMarkdown(dir, base = dir) {
  const results = [];
  for (const entry of fs.readdirSync(dir, { withFileTypes: true })) {
    const full = path.join(dir, entry.name);
    if (entry.isDirectory()) {
      results.push(...walkMarkdown(full, base));
    } else if (entry.name.endsWith('.md')) {
      results.push(path.relative(base, full).replace(/\\/g, '/'));
    }
  }
  return results;
}

function relDocToRoute(relPosix) {
  const noExt = relPosix.replace(/\.md$/i, '');
  if (noExt === 'index' || noExt === 'README') return BASE_PREFIX;
  if (noExt.endsWith('/index') || noExt.endsWith('/README')) {
    return `${BASE_PREFIX}${noExt.replace(/\/(index|README)$/, '')}/`;
  }
  return `${BASE_PREFIX}${noExt}/`;
}

function normalizeFragment(frag) {
  if (!frag) return '';
  return `#${frag.replace(/-{2,}/g, '-')}`;
}

function extractFrontmatter(content) {
  const match = content.match(/^---\r?\n([\s\S]*?)\r?\n---\r?\n?/);
  if (!match) return { rawFm: null, body: content };
  return { rawFm: match[1], body: content.slice(match[0].length) };
}

function parseSimpleFrontmatter(rawFm) {
  const meta = {};
  if (!rawFm) return meta;
  for (const line of rawFm.split(/\r?\n/)) {
    const m = line.match(/^([A-Za-z0-9_-]+):\s*(.*)$/);
    if (m) {
      let val = m[2].trim();
      if ((val.startsWith('"') && val.endsWith('"')) || (val.startsWith("'") && val.endsWith("'"))) {
        val = val.slice(1, -1);
      }
      meta[m[1]] = val;
    }
  }
  return meta;
}

function stripLeadingH1(body) {
  const lines = body.split(/\r?\n/);
  let i = 0;
  while (i < lines.length && lines[i].trim() === '') i++;
  if (i < lines.length && /^#\s+/.test(lines[i])) {
    const title = lines[i].replace(/^#\s+/, '').trim().replace(/`/g, '');
    const rest = lines.slice(i + 1).join('\n').replace(/^\r?\n+/, '');
    return { title, body: rest };
  }
  return { title: null, body };
}

function transformBodyOutsideCodeFences(body, relPosix) {
  const pageDir = path.dirname(path.resolve(DOCS_DIR, relPosix));

  // Split around fenced code blocks so we transform mermaid fences and leave other code fences intact.
  const fenceRe = /(^|\r?\n)(```+)([^\r\n]*)\r?\n([\s\S]*?)\r?\n\2(?=\r?\n|$)/g;
  let out = '';
  let lastIdx = 0;
  let match;

  while ((match = fenceRe.exec(body)) !== null) {
    const before = body.slice(lastIdx, match.index);
    out += rewriteMarkdownLinks(before, pageDir);

    const lead = match[1];
    const fence = match[2];
    const info = match[3].trim();
    const code = match[4];

    if (info.toLowerCase() === 'mermaid') {
      out += `${lead}<div class="goldleaf-mermaid"><pre class="mermaid">${escapeHtml(code)}</pre></div>`;
    } else if (info.toLowerCase() === 'adr-contract') {
      out += `${lead}${fence}yaml\n${code}\n${fence}`;
    } else {
      out += match[0];
    }
    lastIdx = fenceRe.lastIndex;
  }
  out += rewriteMarkdownLinks(body.slice(lastIdx), pageDir);
  return out;
}

function rewriteMarkdownLinks(segment, pageDir) {
  // Rewrite both image links ![alt](target) and standard links [text](target)
  return segment.replace(/(!?\[[^\]]*\]\()\s*([^)\s]+?)((?:\s+"[^"]*")?)\s*\)/g, (full, prefix, target, title) => {
    const isImage = prefix.startsWith('!');
    const lowered = target.toLowerCase();
    if (SKIP_LINK_PREFIXES.some((p) => lowered.startsWith(p)) || target.startsWith('/')) {
      return full;
    }
    if (target.startsWith('#')) {
      const norm = normalizeFragment(target.slice(1));
      return `${prefix}${norm}${title || ''})`;
    }

    const hashIdx = target.indexOf('#');
    const pathPart = hashIdx >= 0 ? target.slice(0, hashIdx) : target;
    const rawFrag = hashIdx >= 0 ? target.slice(hashIdx + 1) : '';
    if (!pathPart) return full;

    const resolved = path.resolve(pageDir, pathPart);
    const relFromDocs = path.relative(DOCS_DIR, resolved).replace(/\\/g, '/');

    if (!relFromDocs.startsWith('..') && !path.isAbsolute(relFromDocs)) {
      if (isImage) {
        return `${prefix}${BASE_PREFIX}${relFromDocs}${title || ''})`;
      }
      if (relFromDocs.toLowerCase().endsWith('.md')) {
        const route = relDocToRoute(relFromDocs);
        return `${prefix}${route}${normalizeFragment(rawFrag)}${title || ''})`;
      }
      // Static non-markdown asset inside docs/ (e.g. JSON, SVG, JPG)
      if (fs.existsSync(resolved) && fs.statSync(resolved).isFile()) {
        if (relFromDocs.startsWith('assets/') || relFromDocs.startsWith('media/')) {
          return `${prefix}${BASE_PREFIX}${relFromDocs}${title || ''})`;
        }
        const relFromRepo = path.relative(REPO_ROOT, resolved).replace(/\\/g, '/');
        return `${prefix}${REPO_URL_BASE}/blob/HEAD/${relFromRepo}${title || ''})`;
      }
      // Directory link inside docs/ with README.md
      if (fs.existsSync(resolved) && fs.statSync(resolved).isDirectory()) {
        const readme = path.join(resolved, 'README.md');
        if (fs.existsSync(readme)) {
          const dirRoute = `${BASE_PREFIX}${relFromDocs.replace(/\/+$/, '')}/`;
          return `${prefix}${dirRoute}${normalizeFragment(rawFrag)}${title || ''})`;
        }
      }
      return full;
    }

    // Link escapes docs/ -> rewrite to canonical GitHub blob/tree URL
    const relFromRepo = path.relative(REPO_ROOT, resolved).replace(/\\/g, '/');
    if (relFromRepo.startsWith('..') || path.isAbsolute(relFromRepo)) {
      return full;
    }
    const isDir = pathPart.endsWith('/') || (fs.existsSync(resolved) && fs.statSync(resolved).isDirectory());
    const kind = isDir ? 'tree' : 'blob';
    const frag = rawFrag ? `#${rawFrag}` : '';
    return `${prefix}${REPO_URL_BASE}/${kind}/HEAD/${relFromRepo}${frag}${title || ''})`;
  });
}

function buildFrontmatter({ title, description, noindex, editUrl }) {
  const lines = ['---', `title: ${escapeYaml(title)}`];
  if (description) {
    lines.push(`description: ${escapeYaml(description)}`);
  }
  if (editUrl) {
    lines.push(`editUrl: ${escapeYaml(editUrl)}`);
  }
  if (noindex) {
    lines.push('head:');
    lines.push('  - tag: meta');
    lines.push('    attrs:');
    lines.push('      name: robots');
    lines.push('      content: noindex, follow');
  }
  lines.push('---', '');
  return lines.join('\n');
}

function main() {
  fs.rmSync(path.join(SITE_ROOT, '.astro', 'data-store.json'), { force: true });
  fs.rmSync(CONTENT_DIR, { recursive: true, force: true });
  fs.mkdirSync(CONTENT_DIR, { recursive: true });
  fs.rmSync(PUBLIC_DIR, { recursive: true, force: true });
  fs.mkdirSync(PUBLIC_DIR, { recursive: true });
  fs.rmSync(SRC_ASSETS_DIR, { recursive: true, force: true });
  fs.mkdirSync(SRC_ASSETS_DIR, { recursive: true });

  // Copy static assets and media
  copyDirRecursive(path.join(DOCS_DIR, 'assets'), path.join(PUBLIC_DIR, 'assets'));
  copyDirRecursive(path.join(DOCS_DIR, 'assets'), SRC_ASSETS_DIR);
  copyDirRecursive(path.join(DOCS_DIR, 'media'), path.join(PUBLIC_DIR, 'media'));

  // Write curated Starlight landing page
  const landingContent = fs.readFileSync(LANDING_SRC, 'utf8').replaceAll('{{BASE}}', BASE_PREFIX);
  fs.writeFileSync(path.join(CONTENT_DIR, 'index.mdx'), landingContent, 'utf8');

  const mdFiles = walkMarkdown(DOCS_DIR);
  let syncedCount = 0;

  for (const relPosix of mdFiles) {
    if (relPosix === 'index.md') continue; // replaced by curated src/landing/index.mdx

    const srcPath = path.join(DOCS_DIR, relPosix);
    const raw = fs.readFileSync(srcPath, 'utf8');
    const { rawFm, body: bodyWithoutFm } = extractFrontmatter(raw);
    const existingMeta = parseSimpleFrontmatter(rawFm);
    const { title: h1Title, body: bodyWithoutH1 } = stripLeadingH1(bodyWithoutFm);

    const fallbackTitle = path
      .basename(relPosix, '.md')
      .replace(/[_-]+/g, ' ');
    const title = existingMeta.title || h1Title || fallbackTitle;
    const description = existingMeta.description || '';
    const noindex = isNoindex(relPosix);

    const transformedBody = transformBodyOutsideCodeFences(bodyWithoutH1, relPosix);

    // Map foo/README.md -> foo/index.md so Starlight serves /foo/ cleanly
    let destRel = relPosix;
    if (destRel === 'README.md') {
      continue;
    } else if (destRel.endsWith('/README.md')) {
      destRel = destRel.replace(/\/README\.md$/, '/index.md');
    }

    const editUrl = `${REPO_URL_BASE}/edit/ver/26.3.x/docs/${relPosix}`;
    const fm = buildFrontmatter({ title, description, noindex, editUrl });

    const destPath = path.join(CONTENT_DIR, destRel);
    fs.mkdirSync(path.dirname(destPath), { recursive: true });
    fs.writeFileSync(destPath, `${fm}${transformedBody}`, 'utf8');
    syncedCount++;
  }

  console.log(`Synced ${syncedCount} Markdown docs + landing page from ${DOCS_DIR} (base=${BASE_PREFIX})`);
}

main();

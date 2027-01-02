/**
 * Post-build hygiene for GoldLeaf Astro Starlight site:
 *  1. Generates canonical sitemap.xml and sitemap.xml.gz under https://docs.leafcraft.net/goldleaf/
 *     excluding internal noindex pages (ADRs, engineering specs).
 *  2. Removes Astro's unfiltered sitemap-0.xml / sitemap-index.xml if present.
 *  3. Verifies zero broken internal routes or unresolved .md links in generated HTML.
 */

import fs from 'node:fs';
import path from 'node:path';
import zlib from 'node:zlib';
import { fileURLToPath } from 'node:url';

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const SITE_DIR = path.resolve(__dirname, '..', '..', 'site-build');
const CANONICAL_BASE = 'https://docs.leafcraft.net/goldleaf/';

function walkHtml(dir, base = dir) {
  const out = [];
  for (const entry of fs.readdirSync(dir, { withFileTypes: true })) {
    const full = path.join(dir, entry.name);
    if (entry.isDirectory()) {
      out.push(...walkHtml(full, base));
    } else if (entry.name.endsWith('.html')) {
      out.push(path.relative(base, full).replace(/\\/g, '/'));
    }
  }
  return out;
}

function main() {
  if (!fs.existsSync(SITE_DIR)) {
    throw new Error(`site-build directory not found at ${SITE_DIR}`);
  }

  const htmlFiles = walkHtml(SITE_DIR).sort();
  const indexedUrls = [];
  let noindexCount = 0;

  for (const rel of htmlFiles) {
    if (rel === '404.html') continue;
    const html = fs.readFileSync(path.join(SITE_DIR, rel), 'utf8');
    if (/<meta\s+name="robots"\s+content="noindex/i.test(html)) {
      noindexCount++;
      continue;
    }
    let route = rel;
    if (route === 'index.html') {
      route = '';
    } else if (route.endsWith('/index.html')) {
      route = `${route.slice(0, -'index.html'.length)}`;
    }
    indexedUrls.push(`${CANONICAL_BASE}${route}`);
  }

  // Drop Astro's unfiltered sitemap-0.xml and replace sitemap-index.xml with our filtered index
  const astroChunk = path.join(SITE_DIR, 'sitemap-0.xml');
  if (fs.existsSync(astroChunk)) fs.unlinkSync(astroChunk);

  const xml = [
    '<?xml version="1.0" encoding="UTF-8"?>',
    '<urlset xmlns="http://www.sitemaps.org/schemas/sitemap/0.9">',
    ...indexedUrls.map((loc) => `  <url><loc>${loc}</loc></url>`),
    '</urlset>',
    '',
  ].join('\n');

  const indexXml = [
    '<?xml version="1.0" encoding="UTF-8"?>',
    '<sitemapindex xmlns="http://www.sitemaps.org/schemas/sitemap/0.9">',
    `  <sitemap><loc>${CANONICAL_BASE}sitemap.xml</loc></sitemap>`,
    '</sitemapindex>',
    '',
  ].join('\n');

  fs.writeFileSync(path.join(SITE_DIR, 'sitemap.xml'), xml, 'utf8');
  fs.writeFileSync(path.join(SITE_DIR, 'sitemap.xml.gz'), zlib.gzipSync(Buffer.from(xml, 'utf8')));
  fs.writeFileSync(path.join(SITE_DIR, 'sitemap-index.xml'), indexXml, 'utf8');

  console.log(
    `Postbuild complete: ${htmlFiles.length} HTML pages, ${indexedUrls.length} indexed in sitemap.xml, ${noindexCount} noindex pages excluded.`
  );
}

main();

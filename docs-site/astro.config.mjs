import { defineConfig } from 'astro/config';
import starlight from '@astrojs/starlight';

const siteOrigin = (process.env.SITE_URL || 'https://docs.leafcraft.net').replace(/\/+$/, '');
const rawBase = process.env.SITE_BASE || '/goldleaf';
const siteBase = rawBase === '/' ? '/' : `/${rawBase.replace(/^\/+|\/+$/g, '')}`;

export default defineConfig({
  site: siteOrigin,
  base: siteBase,
  outDir: '../site-build',
  trailingSlash: 'always',
  integrations: [
    starlight({
      title: 'GoldLeaf Docs',
      description:
        'Documentation for GoldLeaf, a multithreaded Minecraft 26.3+ (Java 25) server built on Paper and Folia that runs Paper and Folia plugins together with .lca storage and native worldgen.',
      logo: {
        src: './src/assets/GoldLeaf_icon.svg',
        alt: 'GoldLeaf',
      },
      favicon: '/assets/GoldLeaf_icon.svg',
      social: [
        {
          icon: 'github',
          label: 'GitHub',
          href: 'https://github.com/LeafCraftDev/GoldLeaf',
        },
        {
          icon: 'external',
          label: 'LeafCraft',
          href: 'https://leafcraft.net/mc/goldleaf/',
        },
      ],
      editLink: {
        baseUrl: 'https://github.com/LeafCraftDev/GoldLeaf/edit/ver/26.3.x/docs/',
      },
      customCss: ['./src/styles/custom.css'],
      components: {
        Head: './src/components/Head.astro',
      },
      sidebar: [
        {
          label: 'Overview',
          items: [
            { label: 'Home', link: '/' },
            { label: 'Engine Overview', slug: 'OVERVIEW' },
            { label: 'Support Policy', slug: 'SUPPORT_POLICY' },
            { label: 'Roadmap', slug: 'ROADMAP' },
          ],
        },
        {
          label: 'Operators',
          items: [
            { label: 'Operator Runbook', slug: 'OPERATORS_GUIDE' },
            { label: 'Plugin Compatibility', slug: 'COMPATIBILITY' },
            { label: 'Verified Plugin Matrix', slug: 'COMPATIBILITY_MATRIX' },
            { label: 'Security Catalog', slug: 'PLUGIN_SECURITY_CATALOG' },
          ],
        },
        {
          label: 'Plugin Developers',
          items: [
            { label: 'Plugin API Overview', slug: 'plugins' },
            { label: 'Non-Hydrating I/O & Scheduling', slug: 'plugins/IO_AND_SCHEDULING' },
            { label: 'Region Files & anvil-api', slug: 'plugins/REGION_FILES_AND_ANVIL_API' },
            { label: 'History & Block Logging', slug: 'plugins/HISTORY_AND_BLOCK_LOGGING' },
            { label: 'Telemetry, Compute & Sharding', slug: 'plugins/TELEMETRY_COMPUTE_AND_SHARDING' },
            { label: 'Compatibility & CI', slug: 'plugins/COMPATIBILITY_AND_CI' },
          ],
        },
        {
          label: 'Benchmarks & Verification',
          items: [
            { label: 'Barbell Scorecard', slug: 'testing/SCORECARD' },
            { label: 'Independent Self-Verification', slug: 'testing/SELF_VERIFICATION' },
            { label: 'Testing Overview', slug: 'testing' },
            { label: 'Methodology', slug: 'testing/METHODOLOGY' },
            { label: 'Automated Suites', slug: 'testing/AUTOMATED_SUITES' },
            { label: 'Portability Audit', slug: 'testing/BENCHMARK_PORTABILITY_AUDIT' },
            { label: 'Public Beta Scope Rules', slug: 'testing/PUBLIC_BETA_SCOPE_RULES' },
          ],
        },
        {
          label: 'Architecture & Specs',
          collapsed: true,
          items: [
            { label: 'Building & Patching', slug: 'BUILDING' },
            { label: 'Upstream PR Candidates', slug: 'UPSTREAM_CANDIDATES' },
            { label: 'Requirements', slug: 'REQUIREMENTS' },
            { label: 'Traceability', slug: 'TRACEABILITY' },
            { label: 'Definitions', slug: 'DEFINITIONS' },
            { label: 'References', slug: 'REFERENCES' },
            { label: 'ADR Index', slug: 'adr' },
          ],
        },
      ],
    }),
  ],
});

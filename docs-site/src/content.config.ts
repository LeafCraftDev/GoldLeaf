import { defineCollection } from 'astro:content';
import { glob } from 'astro/loaders';
import { docsSchema } from '@astrojs/starlight/schema';

export const collections = {
  docs: defineCollection({
    loader: glob({
      base: './build/docs',
      pattern: '**/[^_]*.{md,mdx}',
      generateId: ({ entry }) => {
        const normalized = entry.replace(/\\/g, '/').replace(/\.(md|mdx)$/i, '');
        if (normalized === 'index') return 'index';
        if (normalized.endsWith('/index')) return normalized.slice(0, -6);
        return normalized;
      },
    }),
    schema: docsSchema(),
  }),
};

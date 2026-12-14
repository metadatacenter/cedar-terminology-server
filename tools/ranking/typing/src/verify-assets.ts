import { createHash } from 'node:crypto';
import { readFileSync } from 'node:fs';
import { join } from 'node:path';
import type { BuildManifest } from './build-variants.ts';
import { getVariantSpec } from './variants.ts';

const REQUIRED_BROWSER_FILES = ['index.html', 'styles.css', 'main.js', 'favicon.ico'] as const;

// Test and time only the assets produced by this build, including the host page.
export function verifyAssets(manifest: BuildManifest, ids: readonly string[], root: string): void {
  for (const id of ids) {
    getVariantSpec(id);
    const rec = manifest.variants[id];
    if (rec?.id !== id) throw new Error('Missing build for ' + id);
    for (const name of REQUIRED_BROWSER_FILES) {
      const expected = rec.assets.find(a => a.file === name);
      const bytes = readFileSync(join(root, id, 'browser', name));
      if (!expected || createHash('sha256').update(bytes).digest('hex') !== expected.sha256 ||
          (name === 'main.js' && expected.sha256 !== rec.mainJsSha256)) {
        throw new Error('Asset mismatch for ' + id + '/' + name);
      }
    }
  }
}

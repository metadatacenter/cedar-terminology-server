import { existsSync, lstatSync, mkdirSync, readlinkSync, unlinkSync, symlinkSync } from 'node:fs';
import { join } from 'node:path';
import { pathToFileURL } from 'node:url';
import { LAB_ROOT, ensureLabDirs, resolveCevcdCheckout } from './config.ts';

interface LinkSpec {
  readonly name: string;
  readonly target: string;
}

export function setupLocalLinks(): { readonly cetpCheckout: string; readonly linked: readonly string[] } {
  ensureLabDirs();
  const cetpCheckout = resolveCevcdCheckout();
  const labNodeModules = join(LAB_ROOT, 'node_modules');
  const labBin = join(labNodeModules, '.bin');
  mkdirSync(labNodeModules, { recursive: true });
  mkdirSync(labBin, { recursive: true });

  const cetpModules = join(cetpCheckout, 'node_modules');
  const browserModules = join(cetpCheckout, 'browser', 'node_modules');

  const specs: LinkSpec[] = [
    { name: '@playwright', target: join(browserModules, '@playwright') },
    { name: 'playwright', target: join(browserModules, 'playwright') },
    { name: 'playwright-core', target: join(browserModules, 'playwright-core') },
    { name: 'typescript', target: join(cetpModules, 'typescript') },
    { name: '@types', target: join(cetpModules, '@types') },
    { name: '.bin/tsc', target: join(cetpModules, '.bin', 'tsc') },
  ];

  // The harness borrows installed dependencies. Never replace a developer's installs.
  for (const {name, target} of specs) {
    if (!existsSync(target)) throw new Error('Missing picker dependency ' + target);
    const dest = join(labNodeModules, name);
    const stat = lstatSync(dest, {throwIfNoEntry: false});
    if (stat) {
      if (!stat.isSymbolicLink()) throw new Error('Refusing to overwrite ' + dest);
      if (readlinkSync(dest) === target) continue;
      unlinkSync(dest);
    }
    symlinkSync(target, dest);
  }
  return { cetpCheckout, linked: specs.map(s => s.name) };
}

if (process.argv[1] && import.meta.url === pathToFileURL(process.argv[1]).href) {
  const result = setupLocalLinks();
  console.log(JSON.stringify(result));
}

import { execFileSync, spawnSync } from 'node:child_process';
import { createHash } from 'node:crypto';
import {
  cpSync,
  existsSync,
  mkdirSync,
  readdirSync,
  readFileSync,
  rmSync,
  statSync,
  symlinkSync,
  writeFileSync,
} from 'node:fs';
import { join, relative } from 'node:path';
import { pathToFileURL } from 'node:url';
import {
  LAB_ROOT,
  VARIANTS_DIR,
  ensureLabDirs,
  resolveCevcdCheckout,
  resolveNodeBin,
  resolveTerminologyServerCheckout,
} from './config.ts';
import {
  VARIANT_SPECS,
  type VariantId,
  type VariantSpec,
  computeLineDiff,
  formatDiffSummary,
  getVariantSpec,
} from './variants.ts';

export interface AssetIdentity {
  readonly file: string;
  readonly bytes: number;
  readonly sha256: string;
}

export interface VariantBuildRecord {
  readonly id: VariantId;
  readonly role: 'control' | 'experiment' | 'negative-control';
  readonly description: string;
  readonly debouncePolicy: string;
  readonly builtAt: string;
  readonly buildDurationMs: number;
  readonly browserDir: string;
  readonly changedFiles: readonly string[];
  readonly removedLines: number;
  readonly addedLines: number;
  readonly diffSha256: string;
  readonly diffSummary: string;
  readonly sourceFingerprintSha256: string;
  readonly assets: readonly AssetIdentity[];
  readonly mainJsSha256: string;
  readonly mainJsBytes: number;
  readonly matchesCheckoutDistMainJs?: boolean;
}

export interface BuildManifest {
  readonly schemaVersion: 1;
  readonly generatedAt: string;
  readonly nodeVersion: string;
  readonly angularVersion: string;
  readonly cetpGitCommit: string;
  readonly cetpGitDirty: boolean;
  readonly cetpPackageVersion: string;
  readonly cetpCheckoutDistMainJsSha256: string | null;
  readonly cetpCheckoutDistMainJsBytes: number | null;
  readonly cetpCheckoutBuildProvenance: unknown;
  readonly terminologyServerGitCommit: string | null;
  readonly variants: Record<string, VariantBuildRecord>;
}

const REQUIRED_BROWSER_FILES = ['index.html', 'styles.css', 'main.js', 'favicon.ico'] as const;

function sha256Buffer(buf: Buffer | string): string {
  return createHash('sha256').update(buf).digest('hex');
}

function hashDirectory(root: string, relPaths: readonly string[]): string {
  const hash = createHash('sha256');
  const visit = (absPath: string): void => {
    hash.update(relative(root, absPath) + '\0');
    if (!existsSync(absPath)) {
      hash.update('missing\0');
      return;
    }
    const st = statSync(absPath);
    if (st.isDirectory()) {
      for (const entry of readdirSync(absPath).sort()) {
        if (entry === 'node_modules' || entry === '.git' || entry === '.angular') continue;
        visit(join(absPath, entry));
      }
    } else {
      hash.update(readFileSync(absPath));
      hash.update('\0');
    }
  };
  for (const rel of relPaths) visit(join(root, rel));
  return hash.digest('hex');
}

function listAllFiles(dir: string, baseDir = dir): string[] {
  const out: string[] = [];
  for (const entry of readdirSync(dir).sort()) {
    const abs = join(dir, entry);
    const st = statSync(abs);
    if (st.isDirectory()) {
      out.push(...listAllFiles(abs, baseDir));
    } else {
      out.push(relative(baseDir, abs));
    }
  }
  return out;
}

/**
 * Verifies that every single file under `scratchSrc` equals `origSrc` EXCEPT the spec's allowed changed files,
 * and validates the exact line-level diff on the target file.
 */
export function validateScratchSourceTree(
  origCheckout: string,
  scratchDir: string,
  spec: VariantSpec,
): {
  readonly changedFiles: string[];
  readonly removedLines: number;
  readonly addedLines: number;
  readonly diffSummary: string;
  readonly diffSha256: string;
} {
  const origSrc = join(origCheckout, 'src');
  const scratchSrc = join(scratchDir, 'src');
  const origFiles = listAllFiles(origSrc);
  const scratchFiles = listAllFiles(scratchSrc);

  if (JSON.stringify(origFiles) !== JSON.stringify(scratchFiles)) {
    throw new Error(`${spec.id}: scratch src/ file list diverged from read-only checkout`);
  }

  const changedFiles: string[] = [];
  let targetDiffSummary = '(no source changes)';
  let removedLines = 0;
  let addedLines = 0;

  for (const rel of origFiles) {
    const repoRel = `src/${rel}`;
    const origBuf = readFileSync(join(origSrc, rel));
    const scratchBuf = readFileSync(join(scratchSrc, rel));
    if (!origBuf.equals(scratchBuf)) {
      changedFiles.push(repoRel);
      if (repoRel === spec.targetRelPath) {
        const diffLines = computeLineDiff(origBuf.toString('utf8'), scratchBuf.toString('utf8'));
        spec.validateDiff(diffLines);
        removedLines = diffLines.filter((d) => d.kind === 'remove').length;
        addedLines = diffLines.filter((d) => d.kind === 'add').length;
        if (removedLines > spec.maxRemovedLines || addedLines > spec.maxAddedLines) {
          throw new Error(
            `${spec.id}: diff size -${removedLines}/+${addedLines} exceeded bounds -${spec.maxRemovedLines}/+${spec.maxAddedLines}`,
          );
        }
        targetDiffSummary = formatDiffSummary(repoRel, diffLines);
      }
    }
  }

  const expected = [...spec.expectedChangedFiles].sort();
  const actual = [...changedFiles].sort();
  if (JSON.stringify(actual) !== JSON.stringify(expected)) {
    throw new Error(
      `${spec.id}: unexpected changed files. Expected ${JSON.stringify(expected)}, got ${JSON.stringify(actual)}`,
    );
  }
  if (expected.length === 0) {
    spec.validateDiff([]);
  }

  return {
    changedFiles: actual,
    removedLines,
    addedLines,
    diffSummary: targetDiffSummary,
    diffSha256: sha256Buffer(targetDiffSummary),
  };
}

/**
 * Stages a completely isolated Angular build workspace inside LAB_ROOT/.tmp-build/<variant>.
 * Creates a real local node_modules directory populated with per-entry read-only symlinks
 * (excluding any .cache/.vite/.angular directories) so build tools never write into the read-only checkout.
 */
function stageIsolatedWorkspace(cetpCheckout: string, workDir: string): void {
  rmSync(workDir, { recursive: true, force: true });
  mkdirSync(workDir, { recursive: true });

  cpSync(join(cetpCheckout, 'src'), join(workDir, 'src'), { recursive: true });
  cpSync(join(cetpCheckout, 'public'), join(workDir, 'public'), { recursive: true });

  for (const configFile of ['package.json', 'tsconfig.json', 'tsconfig.app.json']) {
    cpSync(join(cetpCheckout, configFile), join(workDir, configFile));
  }

  // Disable Angular persistent disk cache inside the scratch copy's angular.json
  const angularJson = JSON.parse(readFileSync(join(cetpCheckout, 'angular.json'), 'utf8')) as {
    cli?: Record<string, unknown>;
  };
  angularJson.cli = {
    ...(angularJson.cli ?? {}),
    analytics: false,
    cache: { enabled: false },
  };
  writeFileSync(join(workDir, 'angular.json'), JSON.stringify(angularJson, null, 2) + '\n');

  const scratchNodeModules = join(workDir, 'node_modules');
  mkdirSync(scratchNodeModules, { recursive: true });
  const origNodeModules = join(cetpCheckout, 'node_modules');
  for (const entry of readdirSync(origNodeModules)) {
    if (entry === '.cache' || entry === '.vite' || entry === '.angular') continue;
    symlinkSync(join(origNodeModules, entry), join(scratchNodeModules, entry));
  }
}

function gitOutput(cwd: string, args: readonly string[]): string {
  return execFileSync('git', [...args], { cwd, encoding: 'utf8' }).trim();
}

export function buildVariant(cetpCheckout: string, spec: VariantSpec, nodeBin: string): VariantBuildRecord {
  const tmpRoot = join(LAB_ROOT, '.tmp-build');
  const workDir = join(tmpRoot, spec.id);
  const outBrowserDir = join(VARIANTS_DIR, spec.id, 'browser');
  const start = Date.now();

  try {
    stageIsolatedWorkspace(cetpCheckout, workDir);

    const targetPath = join(workDir, spec.targetRelPath);
    const origContent = readFileSync(targetPath, 'utf8');
    const patchedContent = spec.apply(origContent);
    if (patchedContent !== origContent) {
      writeFileSync(targetPath, patchedContent, 'utf8');
    }

    const diffValidation = validateScratchSourceTree(cetpCheckout, workDir, spec);
    const sourceFingerprintSha256 = hashDirectory(workDir, [
      'src',
      'public',
      'package.json',
      'tsconfig.json',
      'tsconfig.app.json',
    ]);

    const ngBin = join(workDir, 'node_modules', '@angular', 'cli', 'bin', 'ng.js');
    const result = spawnSync(nodeBin, [ngBin, 'build', '--configuration=production'], {
      cwd: workDir,
      encoding: 'utf8',
      env: {
        ...process.env,
        NG_CLI_ANALYTICS: 'false',
        NG_PERSISTENT_BUILD_CACHE: '0',
      },
    });
    if (result.error) throw result.error;
    if (result.status !== 0) {
      throw new Error(
        `Angular build failed for ${spec.id} (exit ${result.status}):\n${result.stdout}\n${result.stderr}`,
      );
    }

    const builtBrowserDir = join(workDir, 'dist', 'cedar-embeddable-value-constraint-designer', 'browser');
    rmSync(outBrowserDir, { recursive: true, force: true });
    mkdirSync(outBrowserDir, { recursive: true });

    const assets: AssetIdentity[] = [];
    for (const file of REQUIRED_BROWSER_FILES) {
      const srcFile = join(builtBrowserDir, file);
      if (!existsSync(srcFile)) {
        throw new Error(`Expected built asset missing for ${spec.id}: ${srcFile}`);
      }
      const buf = readFileSync(srcFile);
      writeFileSync(join(outBrowserDir, file), buf);
      assets.push({
        file,
        bytes: buf.length,
        sha256: sha256Buffer(buf),
      });
    }

    const mainAsset = assets.find((a) => a.file === 'main.js')!;
    const buildDurationMs = Date.now() - start;

    return {
      id: spec.id,
      role: spec.role,
      description: spec.description,
      debouncePolicy: spec.debouncePolicy,
      builtAt: new Date().toISOString(),
      buildDurationMs,
      browserDir: relative(LAB_ROOT, outBrowserDir),
      changedFiles: diffValidation.changedFiles,
      removedLines: diffValidation.removedLines,
      addedLines: diffValidation.addedLines,
      diffSha256: diffValidation.diffSha256,
      diffSummary: diffValidation.diffSummary,
      sourceFingerprintSha256,
      assets,
      mainJsSha256: mainAsset.sha256,
      mainJsBytes: mainAsset.bytes,
    };
  } finally {
    rmSync(workDir, { recursive: true, force: true });
    if (existsSync(tmpRoot) && readdirSync(tmpRoot).length === 0) {
      rmSync(tmpRoot, { recursive: true, force: true });
    }
  }
}

export function buildVariants(variantIds?: readonly string[]): BuildManifest {
  ensureLabDirs();
  const cetpCheckout = resolveCevcdCheckout();
  const nodeBin = resolveNodeBin();
  const termServer = resolveTerminologyServerCheckout();

  const nodeVersion = execFileSync(nodeBin, ['-v'], { encoding: 'utf8' }).trim();
  const cetpPkg = JSON.parse(readFileSync(join(cetpCheckout, 'package.json'), 'utf8')) as {
    version: string;
    dependencies?: Record<string, string>;
    devDependencies?: Record<string, string>;
  };
  const angularVersion = cetpPkg.devDependencies?.['@angular/cli'] ?? 'unknown';

  const cetpGitCommit = gitOutput(cetpCheckout, ['rev-parse', 'HEAD']);
  const cetpGitDirty = gitOutput(cetpCheckout, ['status', '--porcelain']).length > 0;
  const terminologyServerGitCommit = termServer ? gitOutput(termServer, ['rev-parse', 'HEAD']) : null;

  const checkoutMainJsPath = join(
    cetpCheckout,
    'dist',
    'cedar-embeddable-value-constraint-designer',
    'browser',
    'main.js',
  );
  const checkoutMainJsBuf = existsSync(checkoutMainJsPath) ? readFileSync(checkoutMainJsPath) : null;
  const checkoutMainJsSha256 = checkoutMainJsBuf ? sha256Buffer(checkoutMainJsBuf) : null;
  const checkoutMainJsBytes = checkoutMainJsBuf ? checkoutMainJsBuf.length : null;

  const provenancePath = join(
    cetpCheckout,
    'dist',
    'cedar-embeddable-value-constraint-designer',
    'cevcd-build-inputs.json',
  );
  const cetpCheckoutBuildProvenance = existsSync(provenancePath)
    ? JSON.parse(readFileSync(provenancePath, 'utf8'))
    : null;

  const specs =
    variantIds && variantIds.length > 0 ? variantIds.map((id) => getVariantSpec(id)) : [...VARIANT_SPECS];

  const manifestPath = join(VARIANTS_DIR, 'manifest.json');
  const existingVariants: Record<string, VariantBuildRecord> = {};

  for (const spec of specs) {
    process.stderr.write(`[build-variants] Building ${spec.id} (${spec.debouncePolicy})...\n`);
    const record = buildVariant(cetpCheckout, spec, nodeBin);
    const enriched: VariantBuildRecord =
      spec.id === 'baseline-250ms' && checkoutMainJsSha256 !== null
        ? { ...record, matchesCheckoutDistMainJs: record.mainJsSha256 === checkoutMainJsSha256 }
        : record;
    existingVariants[spec.id] = enriched;
    process.stderr.write(
      `[build-variants] Built ${spec.id}: main.js=${record.mainJsBytes}B sha256=${record.mainJsSha256.slice(0, 12)} (${record.buildDurationMs}ms)\n`,
    );
  }

  // Verify read-only checkout remained clean after all builds
  const postDirty = gitOutput(cetpCheckout, ['status', '--porcelain']).length > 0;
  if (postDirty !== cetpGitDirty) {
    throw new Error('Safety invariant violated: read-only CEVCD checkout dirty state changed during build!');
  }

  const manifest: BuildManifest = {
    schemaVersion: 1,
    generatedAt: new Date().toISOString(),
    nodeVersion,
    angularVersion,
    cetpGitCommit,
    cetpGitDirty,
    cetpPackageVersion: cetpPkg.version,
    cetpCheckoutDistMainJsSha256: checkoutMainJsSha256,
    cetpCheckoutDistMainJsBytes: checkoutMainJsBytes,
    cetpCheckoutBuildProvenance,
    terminologyServerGitCommit,
    variants: existingVariants,
  };

  writeFileSync(manifestPath, JSON.stringify(manifest, null, 2) + '\n');
  return manifest;
}

if (process.argv[1] && import.meta.url === pathToFileURL(process.argv[1]).href) {
  const args = process.argv.slice(2);
  const manifest = buildVariants(args.length > 0 ? args : undefined);
  console.log(
    JSON.stringify(
      {
        generatedAt: manifest.generatedAt,
        nodeVersion: manifest.nodeVersion,
        cetpGitCommit: manifest.cetpGitCommit,
        cetpCheckoutDistMainJsSha256: manifest.cetpCheckoutDistMainJsSha256,
        variants: Object.fromEntries(
          Object.entries(manifest.variants).map(([k, v]) => [
            k,
            {
              role: v.role,
              debouncePolicy: v.debouncePolicy,
              changedFiles: v.changedFiles,
              removedLines: v.removedLines,
              addedLines: v.addedLines,
              mainJsBytes: v.mainJsBytes,
              mainJsSha256: v.mainJsSha256,
              matchesCheckoutDistMainJs: v.matchesCheckoutDistMainJs,
            },
          ]),
        ),
      },
      null,
      2,
    ),
  );
}

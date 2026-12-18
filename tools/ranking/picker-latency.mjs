// Bundle with the picker's esbuild. Run against the native loopback stack only.
import {searchKey} from '../../../cedar-embeddable-value-constraint-designer/src/app/search/text-match.ts';
import {createHash} from 'node:crypto';
import {readFileSync} from 'node:fs';
import {createRequire} from 'node:module';
import {basename, dirname, resolve} from 'node:path';
import {verifyAssets} from './typing/src/verify-assets.ts';
import assert from 'node:assert/strict';

const [picker, samples = '5', clients = '1', variantDir] = process.argv.slice(2);
const cycles = Number(samples), width = Number(clients);
if (!picker || !Number.isInteger(cycles) || cycles < 1 || cycles > 30 ||
    !Number.isInteger(width) || width < 1 || width > 4) {
  throw Error('Expected PICKER_CHECKOUT [MEASURED_CYCLES 1–30] [BROWSERS 1–4] [VARIANT_DIRECTORY]');
}
const {chromium} = createRequire(resolve(picker, 'browser/package.json'))('playwright');
const variant = variantDir ? basename(resolve(variantDir)) : null;
if (variant) {
  const root = dirname(resolve(variantDir));
  const manifest = JSON.parse(readFileSync(resolve(root, 'manifest.json'), 'utf8'));
  verifyAssets(manifest, [variant], root);
  assert.notEqual(manifest.variants[variant].role, 'negative-control');
}
const dist = variantDir ? resolve(variantDir, 'browser') : resolve(picker, 'dist/cedar-embeddable-value-constraint-designer/browser');
const assets = new Map(['index.html', 'styles.css', 'main.js', 'favicon.ico'].map(name =>
  ['/' + name, readFileSync(resolve(dist, name))]));
const hash = createHash('sha256').update(assets.get('/main.js')).digest('hex');
const origin = 'http://127.0.0.1:9004';
const history = 'b7f8737b79453d6e5736901ff74362e6b0918e27ad285a2fb1d07669dec9979b';
const obo = 'http://purl.obolibrary.org/obo/';
const cases = [
  {query:'CL:0000066', term:'CL_0000066'},
  {query:'UBERON:0000948', term:'UBERON_0000948', all:true},
  {query:'GO_0005634', term:'GO_0005634'},
  {query:obo+'CL_0000084', term:'CL_0000084'},
  {query:'CL:0000084', term:'CL_0000084', pin:history},
  ...[{}, {all:true}, {pin:history}].map(scope => ({
    ...scope, query:'epithelial cell', term:'CL_0000066',
    steps:[['epi', 85], ['epith', 310], ['epithelial', 95]],
  })),
  {query:'cell', term:'CL_0000000', all:true, steps:[['cel', 95]]},
];

// Use the actual embedder attributes, request construction, timeout and rendering.
// Only the four static files come from disk. The browser talks directly to /search.
async function open(browser) {
  const page = await browser.newPage({viewport:{width:1280, height:880}, locale:'en-US'});
  await page.route('**/*', async route => {
    const request = route.request();
    const url = new URL(request.url());
    if (url.origin !== origin) return route.abort();
    if (url.pathname === '/search' && request.method() === 'POST') return route.continue();
    const asset = assets.get(url.pathname);
    if (!asset || request.method() !== 'GET') return route.abort();
    const type = {'/index.html':'text/html', '/styles.css':'text/css', '/main.js':'text/javascript',
      '/favicon.ico':'image/x-icon'}[url.pathname];
    await route.fulfill({contentType:type, body:url.pathname === '/index.html'
      ? asset.toString().replace('query="disease"', 'query=""') : asset});
  });
  await page.goto(origin + '/index.html?mode=constraint');
  await page.locator('cedar-embeddable-term-picker input[type=search]').waitFor();
  return page;
}

// In-page clocks avoid Playwright polling time in the measurements. Capture the first
// animation frame with the expected row in view and separately the full page with counts.
// The race control buffers the earlier response until the later result is already visible.
async function measure(test) {
  const host = document.querySelector('cedar-embeddable-term-picker');
  const root = host.shadowRoot;
  const input = root.querySelector('input[type=search]');
  const wait = ms => new Promise(resolve => setTimeout(resolve, ms));
  const frame = () => new Promise(resolve => requestAnimationFrame(() => resolve(performance.now())));
  const now = () => performance.now();
  const source = test.term.split('_')[0];
  const iri = 'http://purl.obolibrary.org/obo/' + test.term;
  const selector = {sourceSystem:'bioportal', sourceAcronym:source};
  if (test.pin) selector.version = {id:test.pin};
  const requests = [];
  let answer, error, release, buffered = false, delivered = false, cancelled = false;
  const hold = new Promise(resolve => { release = resolve; });
  const fetch = window.fetch.bind(window);
  window.fetch = async (url, options) => {
    const req = JSON.parse(options.body);
    const call = {query:req.query, start:now(), offset:req.offset};
    requests.push(call);
    const stale = test.race && req.query === 'neuron';
    try {
      // Simulate a transport which has already read the old bytes and cannot be cancelled.
      const response = await fetch(url, stale ? {...options, signal:undefined} : options);
      const json = response.json.bind(response);
      response.json = async () => {
        const payload = await json();
        call.decoded = now();
        if (stale) {
          buffered = true;
          await hold;
          cancelled = options.signal.aborted;
          delivered = true;
        } else if (req.query === test.query && !req.offset) {
          if (!response.ok || payload.query !== test.query || !payload.results?.class) {
            error = 'Missing class page, HTTP ' + response.status;
          } else {
            answer = {call, req, payload};
          }
        }
        return payload;
      };
      return response;
    } catch (e) {
      call.aborted = Boolean(options.signal?.aborted);
      if (!call.aborted) error = e.message;
      throw e;
    }
  };
  host.sources = test.all ? [] : [selector];
  host.disableSelectionTelemetry = true;
  await frame();
  const type = (value, inputType = 'insertText') => {
    input.value = value;
    const start = now();
    input.dispatchEvent(new InputEvent('input', {bubbles:true, composed:true, inputType}));
    return start;
  };
  const deadline = now() + 30000;
  const check = () => {
    if (error || now() > deadline) throw Error(test.query + ' ' + (error ?? 'timed out') +
      ' ' + JSON.stringify(requests) + ' ' + root.textContent.trim().slice(-240));
  };
  if (test.race) {
    type('neuron');
    while (!buffered) { check(); await frame(); }
  }
  for (const [text, delay] of test.steps ?? []) {
    type(text);
    await wait(delay);
  }
  const start = type(test.query, test.steps ? 'insertText' : 'insertFromPaste');
  while (!answer) { check(); await frame(); }
  const {req, payload, call} = answer;
  const block = payload.sources.find(s => s.sourceAcronym === source);
  const page = payload.results.class;
  const hits = page.collection.filter(h => h.sourceAcronym === source && h.termIri === iri);
  if (hits.length !== 1 || block?.served !== 'local' || !block.version?.id ||
      hits[0].sourceSystem !== block.sourceSystem || (test.pin && block.version.id !== test.pin) ||
      (test.all ? req.sources?.length : req.sources?.length !== 1 || req.sources[0].sourceAcronym !== source ||
        req.sources[0].version?.id !== test.pin || page.collection.some(h => h.sourceAcronym !== source))) {
    throw Error('Unexpected scope, release or target for ' + JSON.stringify(test));
  }
  if (!test.steps && (hits[0].matchType !== 'identifier' || page.collection[0] !== hits[0])) {
    throw Error('Expected exact identifier first for ' + test.query);
  }
  const label = hits[0].termLabel.toLowerCase();
  const visible = node => {
    const box = node.getBoundingClientRect();
    const clip = node.closest('#cetp-results')?.getBoundingClientRect();
    return node.checkVisibility() && box.height > 0 && box.width > 0 &&
      box.top >= Math.max(0, clip?.top ?? 0) && box.bottom <= Math.min(innerHeight, clip?.bottom ?? innerHeight);
  };
  const titles = () => [...root.querySelectorAll('.rowhead .title')];
  const counts = () => Object.entries(payload.results).every(([type, result]) => {
    const count = result.distinctLabelCount ?? result.totalCount;
    const capped = result.distinctLabelCountCapped ?? result.countCapped;
    const shown = root.querySelector('#cetp-tab-' + type + ' .badge');
    return shown && visible(shown) && shown.textContent.trim() === count.toLocaleString('en-US') + (capped ? '+' : '');
  });
  let first, full, shown;
  do {
    check();
    const at = await frame();
    const nodes = titles();
    if (!nodes.some(node => node.textContent.trim().toLowerCase() === label && visible(node))) continue;
    first ??= at;
    if (root.querySelector('.working.idle') && counts()) {
      full = at;
      shown = nodes.map(n => n.textContent.trim());
    }
  } while (!full);
  if (test.race) {
    release();
    for (let i = 0; i < 8; i++) {
      await frame();
      if (JSON.stringify(titles().map(n => n.textContent.trim())) !== JSON.stringify(shown) || !counts()) {
        throw Error('Late response replaced current results');
      }
    }
    if (!delivered || !cancelled) throw Error('Race did not deliver an aborted response');
  }
  return {query:test.query, scope:test.all ? 'all' : test.pin ? 'pinned' : 'source',
    version:block.version.id, target:iri, sentAt:performance.timeOrigin+call.start,
    dispatchMs:call.start-start, fetchAndDecodeMs:call.decoded-call.start,
    firstMs:first-start, fullMs:full-start, requests:requests.length,
    aborted:requests.filter(r => r.aborted).length, groups:shown, labels:page.collection.map(h => h.termLabel)};
}

async function trial(pages, test) {
  const results = await Promise.all(pages.map(page => page.evaluate(measure, test)));
  const overlap = results.length > 1 && Math.max(...results.map(r => r.sentAt)) <
    Math.min(...results.map(r => r.sentAt + r.fetchAndDecodeMs));
  for (const row of results) {
    const groups = [...new Set(row.labels.map(searchKey))];
    assert.deepEqual(row.groups.slice(0, groups.length).map(searchKey), groups, 'Incomplete or reordered page');
    row.groupCount = groups.length;
    row.allOverlapped = overlap;
    delete row.groups;
    delete row.labels;
  }
  return results;
}

async function sample(browser, test, count) {
  const pages = await Promise.all(Array.from({length:count}, () => open(browser)));
  try {
    return await trial(pages, test);
  } finally {
    await Promise.all(pages.map(page => page.close()));
  }
}

const browser = await chromium.launch();
try {
  const race = await sample(browser, {...cases[0], race:true}, 1);
  const rows = [];
  for (let cycle = -1; cycle < cycles; cycle++) {
    for (let i = 0; i < cases.length; i++) {
      const test = cases[(i + cycle + 1) % cases.length];
      const results = await sample(browser, test, width);
      if (cycle >= 0) rows.push(...results.map((r, client) => ({...r, cycle, client})));
    }
  }
  const summary = cases.map(test => {
    const scope = test.all ? 'all' : test.pin ? 'pinned' : 'source';
    const hits = rows.filter(r => r.query === test.query && r.scope === scope);
    assert.equal(hits.length, cycles * width);
    assert.equal(new Set(hits.map(r => r.version)).size, 1, 'Release changed during trial');
    const timings = {};
    for (const name of ['dispatchMs','fetchAndDecodeMs','firstMs','fullMs']) {
      const values = hits.map(r => r[name]).sort((a,b) => a-b);
      const percentile = p => Math.round(values[Math.ceil(values.length*p)-1] * 10) / 10;
      timings[name] = {p50:percentile(.5), p95:percentile(.95)};
    }
    return {query:test.query, scope, timings, overlapCycles:hits.filter(r => r.client===0 && r.allOverlapped).length,
      within250ms:hits.filter(r => r.firstMs < 250).length, within500ms:hits.filter(r => r.fullMs < 500).length};
  });
  console.log(JSON.stringify({variant, bundleSha256:hash, chromium:browser.version(), cycles, width, race, summary, rows}));
} finally {
  await browser.close();
}

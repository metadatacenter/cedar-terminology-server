// Local-only exercise of the built picker. No persistent browser, service or telemetry changes.
import { chromium } from '../../../cedar-embeddable-value-constraint-designer/browser/node_modules/playwright/index.mjs';
import { spawn } from 'node:child_process';
import { createInterface } from 'node:readline';
import { readFileSync } from 'node:fs';
import { fileURLToPath } from 'node:url';
import { join } from 'node:path';
import assert from 'node:assert/strict';

const [bundle, store] = process.argv.slice(2);
const fields = process.argv.includes('--field');
const script = fields ? 'field_worker.py' : 'third_shadow.py';
const worker = spawn('python3', ['-B', fileURLToPath(new URL(script, import.meta.url)), store, '--graduated'],
  {stdio: ['pipe', 'pipe', 'inherit']});
const answers = createInterface({input: worker.stdout})[Symbol.asyncIterator]();
const browser = await chromium.launch();
const trial = [
  [['hour', 'UO'], ['week', 'UO'], ['month', 'UO']],
  [['germany', 'GAZ'], ['canada', 'GAZ']],
  [['male', 'PATO'], ['female', 'PATO']],
  // The author can intentionally switch. Never feed the next choice to the comparison.
  [['male', 'PATO'], ['female', 'LOINC'], ['white', 'NCIT']],
  [['hour', 'UO'], ['week', 'HL7']],
  [['hour', 'UO'], ['week', 'UO'], ['month', 'HL7']],
  // Matched continuations and switches for the stronger bonus, using the
  // same final query and observed field history until the last selection.
  [['brazil', 'GAZ'], ['germany', 'GAZ'], ['canada', 'GAZ']],
  [['brazil', 'GAZ'], ['germany', 'GAZ'], ['canada', 'LOINC']],
];
const results = [];
let selectionPosts = 0;
try {
  for (const [n, sequence] of trial.entries()) {
    const scenario = ['time','country','sex','sex','time','time','country','country'][n];
    const page = await browser.newPage({viewport: {width: 1400, height: 950}});
    page.setDefaultTimeout(8000);
    const requests = [];
    let previous = [];
    await page.route('**/*', async route => {
      const req = route.request();
      const url = new URL(req.url());
      if (url.origin !== 'http://127.0.0.1:9004') return route.abort();
      if (url.pathname === '/probe') return route.fulfill({contentType:'text/html',
        body:'<body style="height:850px"><script type="module" src="/main.js"></script></body>'});
      if (url.pathname === '/main.js') return route.fulfill({contentType:'text/javascript',
        body: readFileSync(join(bundle,'main.js'))});
      if (url.pathname === '/search/selections') selectionPosts++;
      if (url.pathname === '/search/hierarchy' && req.method() === 'GET') {
        return route.fulfill({response: await route.fetch({maxRedirects:0})});
      }
      if (url.pathname !== '/search' || req.method() !== 'POST') return route.abort();
      const request = req.postDataJSON();
      const before = structuredClone(previous);
      const live = await route.fetch({maxRedirects:0});
      const response = await live.json();
      requests.push({request, response, previous:before});
      // The picker receives the original HTTP response before any shadow work.
      await route.fulfill({response:live});
      worker.stdin.write(JSON.stringify({...requests.at(-1), scenario})+'\n');
    });
    await page.goto('http://127.0.0.1:9004/probe');
    await page.evaluate(async () => {
      await customElements.whenDefined('cedar-embeddable-term-picker');
      const picker = document.createElement('cedar-embeddable-term-picker');
      picker.selectionMode = 'constraints';
      picker.termTypes = ['class'];
      picker.terminologyBaseUrl = '/';
      picker.disableSelectionTelemetry = true;
      picker.addEventListener('constraintsSelected', e => {window.applied = e.detail.constraints;});
      document.body.append(picker);
    });
    const picker = page.locator('cedar-embeddable-term-picker');
    for (const [query, chosen] of sequence) {
      const ready = page.waitForResponse(r => r.url().endsWith('/search') && r.request().postDataJSON().query === query);
      await picker.locator('input[type=search]').first().fill(query);
      const returned = await ready;
      const live = requests.at(-1);
      assert.deepEqual(await returned.json(), live.response);
      assert.deepEqual(live.previous, previous);
      const hits = live.response.results.class.collection.filter(h=>h.termLabel.toLowerCase()===query);
      const title = picker.locator('.rowhead .title').filter({hasText:new RegExp('^'+query+'$','i')});
      await title.first().click();
      const rows = picker.locator('.children.terms .child');
      await rows.first().waitFor();
      const displayed = await rows.locator('.who').allTextContents();
      assert.deepEqual(displayed,hits.map(h=>h.sourceAcronym));
      const rank = displayed.indexOf(chosen);
      assert.ok(rank>=0);
      await rows.nth(rank).dblclick();
      await picker.locator('.constraint-table tbody tr').nth(previous.length).waitFor();
      await picker.getByRole('button',{name:'Done',exact:true}).click();
      const applied = await page.evaluate(()=>window.applied);
      assert.equal(applied.length,previous.length+1);
      previous = applied.map(c=>({source:c.ontologyId, iri:c.sourceId, version:c.version?.id??null}));
      assert.equal(previous.at(-1).source,chosen);
      assert.equal(previous.at(-1).iri,hits[rank].termIri);
      assert.deepEqual(previous.slice(0,-1),live.previous);
      assert.equal(previous.at(-1).version,null);
      const decision = JSON.parse((await answers.next()).value);
      const priorSources = new Set(live.previous.map(p=>p.source));
      const expected = priorSources.size === 1 ? displayed.indexOf(live.previous[0].source) : -1;
      assert.equal(decision.index,expected === 3 || expected === 4 ? expected : null);
      assert.notEqual(decision.reason,'comparison error');
      const graduated = decision.graduated;
      assert.notEqual(graduated.reason, 'comparison error');
      assert.ok(graduated.index === null || graduated.index === decision.index);
      const proposedRank = (index) => {
        const order = hits.map((_,i)=>i);
        if (index !== null) order.splice(2,0,...order.splice(index,1));
        assert.deepEqual(order.slice(0,2), [0,1]);
        return order.indexOf(rank)+1;
      };
      results.push({query,chosen,previous:live.previous.map(p=>p.source),control:rank+1,
        shadow:proposedRank(decision.index),graduated:proposedRank(graduated.index),
        reason:graduated.reason,rows:displayed.length,
        ...(fields ? {scenario, field:Object.fromEntries(Object.entries(decision.field).map(
          ([k, index]) => [k, proposedRank(index)]))} : {})});
    }
    assert.equal(requests.length,sequence.length);
    await page.close();
  }
  assert.equal(selectionPosts,0);
  console.log(JSON.stringify({results,selectionPosts},null,2));
} finally {
  worker.stdin.end();
  await browser.close();
}

// Isolated local term-picker study. No selection requests reach the live service.
import {chromium} from '../../../cedar-embeddable-value-constraint-designer/browser/node_modules/playwright/index.mjs';
import {spawn} from 'node:child_process';
import {readFileSync} from 'node:fs';
import {join} from 'node:path';
import {createInterface} from 'node:readline';
import {fileURLToPath} from 'node:url';
import assert from 'node:assert/strict';

const [bundle, store, mode] = process.argv.slice(2);
const interactive = mode === '--interactive';
const fresh = mode === '--fresh';
const rehearse = mode === '--rehearse';
assert.ok(interactive || fresh || rehearse || !mode);
const unseen = [
  ['Time unit','UO',['second','millisecond','decade','century']],
  ['Temperature unit','UO',['kelvin','degree celsius']],
  ['Country','GAZ',['france','spain','australia','india','japan','sweden','ireland']],
  ['Anatomical structure','UBERON',['stomach']],
  ['Cell type','CL',['macrophage','leukocyte','monocyte','lymphocyte','platelet','fibroblast']],
  ['Biological sample','NCIT',['plasma','serum','saliva','tissue']],
].flatMap(([label,source,queries])=>queries.map(query=>[label,[[query,source]]]));
const trials = [
  ['Age unit', [['year', 'UO']]],
  ['Age unit', [['year', 'HL7', 2]]],
  ['Collection location', [['outside', 'PGHD-BP']]],
  ['Collection location', [['outside', 'MEO']]],
  ['Age unit', [['week', 'UO']]],
  ['Age unit', [['week', 'HL7']]],
  ['Biological sex', [['male','PATO'], ['female','PATO']]],
  ['Biological sex', [['male','PATO'], ['female','LOINC']]],
  ['Country', [['brazil','GAZ'], ['germany','GAZ'], ['canada','GAZ']]],
  ['Country', [['brazil','GAZ'], ['germany','GAZ'], ['canada','LOINC']]],
  ['Biological sex', [['male','PATO'], ['female','LOINC'], 1]],
  ['Biological sex', [['male','PATO'], ['female','LOINC']], true],
  ['Age unit', [['year','UO'], 0, ['week','HL7']]],
  ['Observation', [['hour','UO'], ['canada','GAZ']]],
];
const origin = 'http://127.0.0.1:9004';
const main = readFileSync(join(bundle, 'main.js'));
const browser = await chromium.launch({headless: !interactive});
const worker = spawn('python3', ['-B',fileURLToPath(new URL('prospective.py',import.meta.url)),store],
  {stdio:['pipe','pipe','inherit']});
const answers = createInterface({input:worker.stdout})[Symbol.asyncIterator]();
function send(message) {
  worker.stdin.write(JSON.stringify(message)+'\n');
  return answers.next().then(({value}) => JSON.parse(value));
}
const totals = {};
let intercepted = 0;
async function run(label, actions, cancel = false) {
  await send({op:'start',label});
  const page = await browser.newPage({viewport:{width:1400,height:950},serviceWorkers:'block'});
  page.setDefaultTimeout(10000);
  let pending, response, posted = 0, generation = 0;
  await page.route('**/*',async route => {
    const req = route.request();
    const url = new URL(req.url());
    if (url.origin !== origin) return route.abort();
    if (url.pathname === '/probe') return route.fulfill({contentType:'text/html',
      body:'<body style="height:850px"><script type="module" src="/main.js"></script></body>'});
    if (url.pathname === '/main.js') return route.fulfill({contentType:'text/javascript',body:main});
    if (url.pathname === '/search/selections') {
      const event = req.postDataJSON();
      intercepted++;
      posted++;
      const {displayed,visible} = await page.evaluate(() => window.presentation ?? {});
      pending = send({op:'pick',event,displayed,visible});
      return route.fulfill({status:202,body:''});
    }
    if (url.pathname === '/search/hierarchy' && req.method() === 'GET')
      return route.fulfill({response:await route.fetch({maxRedirects:0})});
    if (url.pathname !== '/search' || req.method() !== 'POST') return route.abort();
    // The term picker can prefetch the next page while the first exact group is still expanded.
    // It must not replace the first-page presentation. Reject a nonzero selection offset.
    if (req.postDataJSON().offset) return route.fulfill({response:await route.fetch({maxRedirects:0})});
    const id = ++generation;
    const live = await route.fetch({maxRedirects:0});
    const data = await live.json();
    if (id === generation) {
      response = data;
      // Lock the decision using only pre-selection data. Rendering never awaits the worker.
      pending = send({op:'show',request:req.postDataJSON(),response:data});
    }
    await route.fulfill({response:live});
  });
  await page.exposeFunction('removed', index => { pending = send({op:'remove',index}); });
  await page.goto(origin+'/probe');
  await page.evaluate(async () => {
    await customElements.whenDefined('cedar-embeddable-term-picker');
    const el = document.createElement('cedar-embeddable-term-picker');
    el.selectionMode = 'constraints';
    el.termTypes = ['class'];
    el.terminologyBaseUrl = '/';
    el.addEventListener('constraintsSelected', e => {
      window.done = e.detail.constraints.map(c=>({source:c.ontologyId,iri:c.sourceId,
        ...(c.version?.id ? {version:c.version.id} : {})}));
    });
    el.addEventListener('cancelled', () => {window.done = null;});
    document.body.append(el);
    function capture(e) {
      const path = e.composedPath();
      const group = path.find(n=>n.matches?.('.children.terms'));
      const root = group || el.shadowRoot;
      const nodes = [...root.querySelectorAll(group ? '.child .who' : '.children.terms .child .who')];
      // Test the acronym's center against clipping and overlays, not just DOM membership.
      const visible = nodes.map(n=>{
        const b = n.getBoundingClientRect();
        return n.contains(n.getRootNode().elementFromPoint(b.x+b.width/2,b.y+b.height/2));
      });
      window.presentation = {displayed:nodes.map(n=>n.textContent),visible};
      if (e.type === 'click' && path.some(n=>n.matches?.('.constraint-row-actions button'))) {
        const row = path.find(n=>n.matches?.('tr'));
        window.removed(row.sectionRowIndex);
      }
    }
    for (const type of ['click','keydown','dblclick']) el.addEventListener(type,capture,true);
  });
  const picker = page.locator('cedar-embeddable-term-picker');
  const table = picker.locator('.constraint-table .constraint-row-actions button');
  let count = 0;
  if (actions) {
    for (const action of actions) {
      if (typeof action === 'number') {
        await table.nth(action).click();
        count--;
        await table.nth(count).waitFor({state:"detached"});
        assert.equal(await table.count(),count);
        await pending;
        continue;
      }
      const [query,source,position] = action;
      const ready = page.waitForResponse(r=>r.url().endsWith('/search') && r.request().postDataJSON().query===query);
      await picker.locator('input[type=search]').first().fill(query);
      assert.deepEqual(await (await ready).json(),response);
      await pending;
      const expected = response.results.class.collection.filter(h=>h.termLabel.toLowerCase()===query);
      if (fresh && !expected.some(h=>h.sourceAcronym===source)) {
        totals.unavailable = (totals.unavailable??0)+1;
        await send({op:'end',applied:null});
        await page.close();
        return;
      }
      await picker.locator('.rowhead .title').filter({hasText:new RegExp('^'+query+'$','i')}).first().click();
      const rows = picker.locator('.children.terms .child');
      await rows.first().waitFor();
      const actual = await rows.locator('.who').allTextContents();
      assert.deepEqual(actual,expected.map(h=>h.sourceAcronym));
      const index = position ?? actual.indexOf(source);
      assert.equal(actual[index],source);
      const event = page.waitForResponse(r=>r.url().endsWith('/search/selections'));
      await rows.nth(index).dblclick();
      assert.equal((await event).status(),202);
      await pending;
      await table.nth(count++).waitFor();
    }
    assert.equal(posted,actions.filter(Array.isArray).length);
    if (cancel) {
      await picker.locator('input[type=search]').first().focus();
      await page.keyboard.press('Escape');
    } else await picker.getByRole('button',{name:'Done',exact:true}).click();
  }
  await page.waitForFunction(()=>window.done !== undefined, null, {timeout:interactive ? 600000 : 10000});
  const applied = await page.evaluate(()=>window.done);
  if (actions) assert.equal(applied === null, cancel);
  await pending;
  const result = await send({op:'end', applied});
  if (actions) assert.ok(!result.excluded, 'unverified trial '+(fresh ? unseen : trials).findIndex(t=>t[1]===actions));
  for (const [k,n] of Object.entries(result)) totals[k]=(totals[k]??0)+n;
  await page.close();
  return result;
}

async function volunteer(ask, actions, cancel) {
  const consent = await ask('Use one new field of your own. Only local searches are sent to the server. ' +
    'The study keeps counts and an optional reason category. No template is saved. ' +
    'Type yes to participate, or press Enter to exit. ');
  if (consent.trim().toLowerCase() !== 'yes') return null;
  const label = await ask('Enter the field label without personal information. ');
  if (!label.trim()) return null;
  const result = await run(label, actions, cancel);
  const switches = (result.applied_switch_present??0) + (result.applied_switch_absent??0);
  if (switches === 1 && !result.prior_removed) {
    const code = await ask('Optional. Why did you choose another source? 1 better meaning, ' +
      '2 previous source unavailable, 3 preferred vocabulary, 4 position, 5 accidental, ' +
      '6 other. Press Enter to skip. ');
    const reasons = ['meaning','unavailable','preference','position','accidental','other'];
    const reason = /^[1-6]$/.test(code) ? reasons[Number(code)-1] : 'skipped';
    result['reported_' + reason] = 1;
  }
  return result;
}

async function rehearsal() {
  // Synthetic answers exercise the same prompts. They must never enter volunteer counts.
  const cases = [
    [['no']],
    [['yes','Age unit'], [['year','UO']]],
    [['yes','Biological sex','1'], [['male','PATO'],['female','LOINC']]],
    [['yes','Observation',''], [['hour','UO'],['canada','GAZ']]],
    [['yes','Biological sex'], [['male','PATO'],['female','LOINC'],1]],
    [['yes','Biological sex'], [['male','PATO'],['female','LOINC']], true],
    [['yes','Biological sex'], [['male','PATO'],['female','LOINC'],0]],
  ];
  const samples = [];
  for (const [answers,actions,cancel] of cases) {
    const sample = await volunteer(async () => {
      assert.ok(answers.length);
      return answers.shift();
    },actions,cancel);
    assert.equal(answers.length,0);
    if (sample) samples.push(sample);
  }
  assert.equal(samples.length,6);
  assert.equal(samples[0].first_gain,1);
  assert.equal(samples[1].retained_switch_visible,1);
  assert.equal(samples[1].reported_meaning,1);
  assert.equal(samples[2].retained_switch_absent,1);
  assert.equal(samples[2].reported_skipped,1);
  assert.equal(samples[3].removed_switch_present,1);
  assert.equal(samples[4].cancelled_switch_present,1);
  assert.equal(samples[5].prior_removed,1);
  return samples;
}

try {
  if (interactive) {
    const input = createInterface({input:process.stdin,output:process.stderr});
    const ask = prompt => new Promise(resolve=>input.question(prompt,resolve));
    try {
      const sample = await volunteer(ask);
      console.log(JSON.stringify({mode:'interactive',sample}));
    } finally {
      input.close();
    }
  } else if (rehearse) {
    console.log(JSON.stringify({mode:'rehearsal',samples:await rehearsal()}));
  } else {
    for (const trial of (fresh ? unseen : trials)) await run(...trial);
    assert.equal(totals.picks,intercepted);
  }
  if (fresh) {
    assert.equal((totals.unavailable??0) + intercepted,unseen.length);
    assert.equal(totals.applied_first,intercepted);
  } else if (!interactive && !rehearse) {
    assert.equal(totals.first_gain,2);
    assert.equal(totals.first_loss,2);
    assert.equal(totals.removed_switch_present,1);
    assert.equal(totals.cancelled_switch_present,1);
    assert.equal(totals.applied_correction,1);
  }
  if (!interactive && !rehearse)
    console.log(JSON.stringify({mode:fresh?'fresh-scripted':'scripted',intercepted,totals},null,2));
} finally {
  worker.stdin.end();
  await browser.close();
}

'use strict';
// 通过实际页面操作验证退款关联。只模拟同步 Android 桥，禁止外部请求。
const assert = require('node:assert/strict');
const path = require('node:path');
const {pathToFileURL} = require('node:url');
const {chromium} = require(process.env.PLAYWRIGHT_MODULE || 'playwright');
const entry = pathToFileURL(path.resolve(__dirname, '../app/src/main/assets/web/index.html')).href;

function installNative(scenario) {
  const now = Date.now();
  const previous = new Date(now);
  previous.setDate(1);
  previous.setMonth(previous.getMonth() - 1);
  const original = {id: 70, uid: 'fixture-70', merchant: '原付款商店', note: '原付款备注', category: '交通',
    amountCents: 10000, direction: 'EXPENSE', occurredAt: ['loaded', 'labels'].includes(scenario) ? now : previous.getTime(),
    state: 'POSTED', source: 'OCR', historyRevision: '1', hasScreenshot: false, hasMerchantIcon: false};
  const pending = {...original, id: 71, uid: 'fixture-71', merchant: '退款商店', note: '', occurredAt: now,
    state: 'REVIEW', amountCents: 3654, refund: {provider: 'wechat', originalAmountCents: 10000, refundedCents: 6346},
    refundCandidateCount: 2};
  if (scenario.startsWith('net')) {
    pending.refundCandidateCount = 0;
    pending.source = 'IMAGE';
    pending.refund.mode = scenario === 'net-single' ? 'single' : 'cumulative';
    if (scenario !== 'net-single') pending.netRefund = {token: 'fixture', account: '测试账户'};
  }
  const income = {...original, id: 72, uid: 'fixture-72', occurredAt: now, direction: 'INCOME', category: '职业收入'};
  const summary = {totals: {expense: 10000, income: 10000, expenseCount: 1, incomeCount: 1},
    previous: {}, categories: [], days: []};
  const json = data => JSON.stringify({ok: true, ...data});
  const calls = [];
  let committed = false;
  let reads = 0;
  window.LedgerNative = {
    calls, remember() {}, statistics: () => json({summary}),
    snapshotFirst(month) {
      const records = [income];
      if (!committed) records.push(pending);
      if (['loaded', 'labels'].includes(scenario)) records.push(original);
      return json({month, records, ledgerView: {hasMore: false, summary}, dataRevision: committed ? '2' : '1',
        viewKey: 'k1', channels: {ocr: {enabled: true, permitted: true}}, accounts: [], bankOptions: [],
        recognitionTasks: [], automatic: {enabled: false, applications: []}, captureHealth: {ready: true},
        categoryTree: {expense: [{name: '交通', icon: 'tag', children: []}],
          income: [{name: '职业收入', icon: 'tag', children: ['薪资']}]}});
    },
    recordDetails(id) {
      const record = [original, pending, income].find(r => r.id === id);
      if (!record || (committed && scenario === 'missing-detail')) return json({ok: false});
      return json({record, rawText: '', history: []});
    },
    refundCandidates(id) {
      reads++;
      if (id !== 71 || committed || scenario === 'empty') return json({candidates: []});
      const candidate = {id: 70, merchant: original.merchant, occurredAt: original.occurredAt,
        amountCents: 10000, originalAmountCents: 10000};
      const candidates = [{...candidate, id: 69, merchant: '另一商户'}];
      if (reads > 1 && scenario === 'changed') candidate.amountCents = 9000;
      if (reads === 1 || scenario !== 'expired') candidates.push(candidate);
      return json({candidates});
    },
    save() { throw Error('确认退款时误触保存账单'); },
    confirmNetRefund(id, token) {
      calls.push([id, token]);
      if (scenario === 'net-stale') return json({ok: false, error: '原付款已出现'});
      pending.state = 'POSTED';
      pending.netRefund = null;
      committed = true;
      return json({id});
    },
    confirmRefund(pendingId, targetId) {
      calls.push([pendingId, targetId]);
      if (scenario === 'rejected') return json({ok: false, error: '原账单已失效'});
      committed = true;
      Object.assign(original, {amountCents: 3654, refund: pending.refund});
      return json({id: original.id, updated: true});
    }
  };
}

async function check(browser, scenario) {
  const page = await browser.newPage({viewport: {width: 390, height: 844}, offline: true, serviceWorkers: 'block'});
  const errors = [];
  page.on('pageerror', error => errors.push(error.message));
  page.setDefaultTimeout(4000);
  const click = selector => page.locator(selector).click();
  const calls = () => page.evaluate(() => window.LedgerNative.calls);
  try {
    await page.route(/^https?:/, route => route.abort());
    await page.addInitScript(installNative, scenario);
    await page.goto(entry);
    if (scenario === 'labels') {
      await click('[data-record="70"]');
      await click('#category');
      await click('#record-more-button');
      await click('#record-more #record-supplement[open] #bill-labels-button');
      await page.locator('#new-label').fill('合成标签');
      await click('#new-label-form button');
      await click('#labels-apply');
      await page.locator('#sheet').waitFor({state: 'hidden'});
      assert.match(await page.locator('#import #bill-labels-value').innerText(), /合成标签/);
      return;
    }
    if (scenario === 'income') {
      await click('[data-filter=income]');
      await click('[data-record="72"]');
      await click('#category');
      await page.locator('#record-more-button').waitFor({state: 'attached'});
      assert.equal(await page.locator('#record-more-button').isVisible(), false);
      return;
    }
    if (scenario === 'net-duplicate') {
      await page.evaluate(() => {
        const task = {origin: 'share', taskId: 27};
        LedgerUI.event('importStatus', {...task, working: true});
        LedgerUI.event('openRecord', {...task, recordId: 71, duplicate: true});
      });
      assert(await page.locator('#import-form [type=submit]').isDisabled());
      assert(await page.locator('#refund-match').isHidden());
      await page.locator('#import-form').evaluate(form => form.requestSubmit());
      assert.equal(await page.locator('#confirm-net-refund').count(), 0);
      assert.deepEqual(await calls(), []);
      return;
    }
    await click('[data-pending="71"]');
    if (scenario.startsWith('net')) {
      const submit = page.locator('#import-form [type=submit]');
      if (scenario === 'net-single') {
        assert(await submit.isHidden());
        assert.match(await page.locator('#refund-summary').innerText(), /无法确定|不能按净额/);
        return;
      }
      assert(await submit.isVisible(), '缺少按净额入账预览');
      await submit.click();
      assert.deepEqual(await calls(), []);
      await page.locator('#confirm-net-refund').waitFor();
      assert.match(await page.locator('#sheet-content').innerText(), /100.*63\.46.*36\.54.*测试账户/s);
      await page.locator('#confirm-net-refund').dblclick();
      assert.deepEqual(await calls(), [[71, 'fixture']]);
      if (scenario === 'net-stale') assert.match(await page.locator('#sheet-content').innerText(), /原付款已出现/);
      else assert.match(await submit.innerText(), /保存修改/);
      return;
    }
    await click('#category');
    await click('#record-more-button');
    await click('#record-more #record-supplement[open] #refund-match');
    if (scenario === 'empty') {
      assert.match(await page.locator('#sheet-content').innerText(), /没有找到可关联的原账单/);
      assert.deepEqual(await calls(), []);
      return;
    }
    await click('[data-refund-target="70"]');
    const confirm = page.locator('#confirm-refund');
    await confirm.waitFor();
    assert.match(await page.locator('#sheet-content').innerText(), /原付款商店[\s\S]*原付 ¥100，累计成功退款 ¥63\.46/);
    if (scenario === 'double') await confirm.dblclick();
    else await confirm.click();
    const expired = ['expired', 'changed'].includes(scenario);
    assert.deepEqual(await calls(), expired ? [] : [[71, 70]]);
    if (expired || scenario === 'rejected') {
      assert.match(await page.locator('#sheet [role=alert]').innerText(), scenario === 'rejected' ? /原账单已失效/ : /过期|已变更/);
      assert.equal(await confirm.count(), 0);
    } else if (scenario === 'missing-detail') {
      await page.waitForFunction(() => !document.querySelector('#record-panel').getClientRects().length);
      assert.match(await page.locator('.toast').innerText(), /退款已处理/);
    } else {
      assert.equal(await page.locator('#amount').inputValue(), '36.54');
      assert.equal(await page.locator('#merchant').inputValue(), '原付款商店');
      assert.equal(await page.locator('#note').inputValue(), '原付款备注');
      assert.match(await page.locator('#refund-summary').innerText(), /63\.46/);
    }
  } finally {
    await page.close();
    assert.deepEqual(errors, []);
  }
}

(async () => {
  const browser = await chromium.launch();
  try {
    const scenarios = process.argv.length > 2 ? process.argv.slice(2) :
      ['loaded', 'cross-month', 'expired', 'changed', 'empty', 'double', 'rejected', 'missing-detail', 'income', 'labels', 'net', 'net-single', 'net-stale', 'net-duplicate'];
    const results = await Promise.allSettled(scenarios.map(name => check(browser, name)));
    results.forEach((result, index) => {
      if (result.status === 'rejected') {
        process.exitCode = 1;
        console.error(scenarios[index], result.reason);
      } else console.log('PASS', scenarios[index]);
    });
  } finally { await browser.close(); }
})();

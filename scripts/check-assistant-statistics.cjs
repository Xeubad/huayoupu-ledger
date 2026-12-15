'use strict';
// 真实 Web 入口，桥、账本和解读响应全部在浏览器内合成。
const assert = require('node:assert/strict');
const path = require('node:path');
const {pathToFileURL} = require('node:url');
const {chromium} = require(process.env.PLAYWRIGHT_MODULE || '../tools/ui-checks/node_modules/playwright');
const entry = pathToFileURL(path.resolve(__dirname, '../app/src/main/assets/web/index.html')).href;

function installNative() {
  Date.now = () => new Date(2024, 2, 30, 12).getTime();
  const json = data => JSON.stringify({ok: true, ...data});
  const summary = (expense = 0, expenseCount = 0) => ({totals: {expense, expenseCount, income: 0, incomeCount: 0},
    categories: [], buckets: [], subcategories: [], top: [], days: [], previous: {}});
  window.LedgerNative = {
    revision: '1', calls: [], stops: [], asks: [], allowed: true, remember() {},
    snapshotFirst(month) {
      if (this.listUnchanged) return json({unchanged: true});
      return json({month, records: [], ledgerView: {hasMore: false, summary: summary()},
        dataRevision: this.revision, viewKey: 'k', channels: {ocr: {enabled: true, permitted: true}},
        accounts: [], recognitionTasks: [], automatic: {enabled: false, applications: []}, captureHealth: {ready: true}});
    },
    statistics: () => json({summary: summary()}),
    statisticsRevision() { return this.revision; },
    statisticsRange(from, through) {
      if (this.half) return json({summary: from === '2024-02-01' ? summary(200, 2) : summary(this.half, 3)});
      if (through === '2024-03-31') return json({summary: summary(10999, 5)});
      if (from === '2024-02-01') return json({summary: this.emptyBase ? summary() : summary(1000, 2)});
      return json({summary: through === '2024-03-29' ? summary(1250, 3) : summary(9999, 4)});
    },
    statisticsRangeRecords(...args) { this.rangeArgs = args; return json({records: [], hasMore: false}); },
    assistantLocalSuggestions(input) {
      const scope = JSON.parse(input);
      this.localScope = scope;
      if (this.localFailure) throw Error('unavailable');
      const change = (name, merchant, amount, prior) => {
        const side = (period, value) => ({amount: value, count: value ? 1 : 0,
          detail: {from: period.from, through: period.through, merchant, reimbursement: scope.reimbursement}});
        return {name, current: side(scope.current, amount), previous: side(scope.previous, this.emptyBase ? 0 : prior)};
      };
      const merchant = change('合成<店>', '合成<店>', 850, 300);
      if (this.badSource) merchant.current.detail.from = scope.previous.from;
      return json({revision: this.staleLocal ? 'old' : scope.revision, budgetCents: this.budget ?? 12000,
        merchant, category: change('餐饮', null, 400, 700)});
    },
    assistantReportRecords(input, grouped, category) {
      const detail = JSON.parse(input);
      this.detailArgs = {detail, grouped, category};
      const prior = detail.from === '2024-02-01';
      const amount = grouped ? (prior ? 700 : 400) : (prior ? 300 : 850);
      return json({records: [{id: 42, merchant: detail.merchant || '合成分类店', direction: 'EXPENSE',
        occurredAt: Date.parse(detail.from), statisticalAmountCents: amount}], count: 1, amount, hasMore: false});
    },
    assistantSnapshot() {
      return json({allowed: this.allowed, runningSession: this.runningSession, model: this.model || 'fake-model', baseUrl: 'https://fake.invalid/v1',
        sessions: ['original', 'other'].map(id => ({id, title: id, updatedAt: Date.now()}))});
    },
    assistantSession(id) { return json({id, turns: this.turns || []}); },
    assistantAsk(input, question) {
      this.asks.push([input, question]);
      this.runningSession = input.startsWith('{') ? JSON.parse(input).sessionId : input;
      return json({});
    },
    assistantChoose(...args) { this.choices = args; return json({}); },
    assistantCancel() { this.cancelled = this.runningSession; this.runningSession = null; return json({}); },
    assistantAnalyze(input) {
      if (this.unavailable) throw Error('offline');
      this.calls.push(JSON.parse(input));
      return json({id: String(this.calls.length)});
    },
    assistantAnalysisResult(id) { return json(this.reply || {id, pending: true}); },
    assistantCancelAnalysis(id) { this.stops.push(id); return json({}); }
  };
}

async function check(browser, scenario) {
  const page = await browser.newPage({viewport: {width: 320, height: 740}, timezoneId: 'Asia/Shanghai',
    offline: true, serviceWorkers: 'block'});
  const errors = [];
  page.on('pageerror', error => errors.push(error.message));
  await page.route(/^https?:/, route => { errors.push(route.request().url()); return route.abort(); });
  page.setDefaultTimeout(2500);
  await page.addInitScript(installNative);
  await page.goto(entry);
  const click = selector => page.locator(selector).click();
  const run = patch => page.evaluate(patch => { Object.assign(LedgerNative, patch); }, patch);
  const calls = () => page.evaluate(() => LedgerNative.calls);
  const panel = page.locator('#stats-assistant');
  const start = async () => {
    await click('#stats-interpret');
    await click('#stats-confirm');
  };
  await click('#ledger [aria-label="统计"]');
  if (scenario === 'revision') {
    await run({revision: 'snapshot-a:9', listUnchanged: true});
    await page.evaluate(() => drawStats());
    await click('#stats-analyze');
    await click('#stats-interpret');
    const oldConfirm = await page.locator('#stats-confirm').elementHandle();
    assert.deepEqual(await calls(), []);
    await run({revision: 'snapshot-b:1'});
    await page.evaluate(() => LedgerUI.event('refresh'));
    assert.equal(await page.locator('#stats-confirm').count(), 0, '独立统计版本变化应立即清除旧授权预览');
    assert.match(await page.locator('#stats-analysis').innerText(), /重新分析/);
    await oldConfirm.evaluate(button => button.click());
    assert.deepEqual(await calls(), []);
    await click('#stats-analyze');
    await click('[data-statistics-source="range"]');
    await run({revision: 'snapshot-c:1'});
    await page.evaluate(() => LedgerUI.event('refresh'));
    await page.locator('#sheet').waitFor({state: 'hidden'});
    await click('#stats-analyze');
    await start();
    assert.deepEqual(await calls(), [{baseUrl: 'https://fake.invalid/v1', model: 'fake-model', consent: true,
      revision: 'snapshot-c:1', metric: 'expense',
      current: {from: '2024-03-01', through: '2024-03-29', amountCents: 1250, count: 3},
      previous: {from: '2024-02-01', through: '2024-02-29', amountCents: 1000, count: 2}}]);
    await run({revision: null});
    await page.evaluate(() => LedgerUI.event('refresh'));
    assert.equal(await page.locator('#stats-analyze').isDisabled(), true);
    assert.deepEqual(await page.evaluate(() => LedgerNative.stops), ['1']);
    assert.deepEqual(errors, []);
    return;
  }
  if (scenario === 'rounding') {
    for (const [half, percent] of [[229, 15], [171, -15]]) {
      await run({half});
      await page.evaluate(() => drawStats());
      await page.waitForFunction(() => document.getElementById('stats-page-status').hidden);
      assert.match(await page.locator('#stats-change').innerText(), /15%/);
      await click('#stats-analyze');
      for (const correct of [false, true]) {
        const id = String((await calls()).length + 1);
        await run({reply: {id, answer: {currentCents: half, previousCents: 200, currentCount: 3,
          previousCount: 2, changePercent: correct ? percent : Math.sign(percent) * 14, focus: 'category'}}});
        await start();
        await panel.getByText(correct ? /分类/ : /仅显示本地/).waitFor();
      }
    }
    assert.deepEqual(errors, []);
    return;
  }
  if (scenario === 'chat') {
    const turns = Array.from({length: 7}, (_, i) => ({question: '旧问' + i, state: 'completed', status: 'ok'}));
    turns[0].explanation = '旧回答 99.00 元';
    turns[1].cards = [{kind: 'compare', metric: 'count', current: 23, base: 20, delta: 3,
      from: '2024-03-01', through: '2024-03-29', baseFrom: '2024-02-01', baseThrough: '2024-02-29', localFallback: true}];
    turns[6].choice = {field: 'merchant', candidates: ['合成<店>']};
    turns.push({question: '失败问句', state: 'failed'});
    await run({turns});
    await click('#stats .assistant-entry');
    const historyText = await page.locator('#asst-log').innerText();
    assert.match(historyText, /旧回答 99.00 元/);
    assert.match(historyText, /历史回答.*未经本地核验/);
    const card = page.locator('.asst-stats-body');
    assert.equal(await card.isVisible(), true);
    assert.match(await card.innerText(), /23 笔/);
    assert.doesNotMatch(await card.innerText(), /¥/);
    await click('.asst-stats-toggle');
    assert.equal(await card.isVisible(), false);
    await page.fill('#asst-question', '新问题<原文>');
    await page.press('#asst-question', 'Enter');
    const asks = () => page.evaluate(() => LedgerNative.asks);
    assert.deepEqual(await asks(), [], '确认前不得发送');
    await page.locator('#asst-confirm').waitFor();
    await page.waitForFunction(() => !document.querySelector('#sheet').classList.contains('fluid-pending'));
    const preview = await page.locator('#sheet-content').innerText();
    for (const text of ['fake.invalid', 'fake-model', '新问题<原文>', '旧问1', '旧问6', '匿名', '笔数']) {
      assert.ok(preview.includes(text), text);
    }
    assert.doesNotMatch(preview, /旧问0|失败问句|合成<店>/);
    const stale = await page.locator('#asst-confirm').elementHandle();
    await click('#asst-decline');
    await stale.evaluate(button => button.click());
    assert.deepEqual(await asks(), []);
    assert.equal(await page.inputValue('#asst-question'), '新问题<原文>');
    await click('#asst-send');
    await run({model: 'changed'});
    await click('#asst-confirm');
    assert.deepEqual(await asks(), []);
    await click('#asst-send');
    turns[2].question = '历史已改';
    await run({turns});
    await click('#asst-confirm');
    assert.deepEqual(await asks(), []);
    await click('.asst-choice');
    await click('#asst-decline');
    assert.equal(await page.evaluate(() => LedgerNative.choices), undefined);
    await click('.asst-choice');
    await click('#asst-confirm');
    const [input, field, value] = await page.evaluate(() => LedgerNative.choices);
    const approval = JSON.parse(input);
    assert.equal(approval.consent, true);
    assert.equal(approval.question, '旧问6');
    assert.deepEqual(approval.history, turns.slice(1, 7).map(turn => [turn.question, 'ok']));
    assert.deepEqual([field, value], ['merchant', '合成<店>']);
    assert.deepEqual(errors, []);
    return;
  }
  assert.equal(await page.evaluate(() => LedgerNative.localScope), undefined);
  await click('#stats-analyze');
  const suggestions = page.locator('#stats-suggestions');
  assert.equal(await suggestions.count(), 1, '分析当前统计应提供本地建议');
  const local = await suggestions.innerText();
  for (const text of ['预算剩余', '10.01', '120.00', '合成<店>', '增加', '5.50', '复核', '餐饮', '减少', '3.00']) {
    assert.ok(local.includes(text), text);
  }
  assert.equal(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth), true);
  await click('[data-suggestion="budget"]');
  assert.deepEqual(await page.evaluate(() => LedgerNative.rangeArgs), ['2024-03-01', '2024-03-31', 'EXPENSE', '[]', 0, 0, '']);
  await page.evaluate(() => closeSheet(false));
  for (const kind of ['merchant', 'category']) {
    for (const side of ['current', 'previous']) {
      await click(`[data-suggestion="${kind}"][data-side="${side}"]`);
      const grouped = kind === 'category';
      assert.deepEqual(await page.evaluate(() => LedgerNative.detailArgs), {grouped, category: grouped ? '餐饮' : '',
        detail: {from: side === 'current' ? '2024-03-01' : '2024-02-01',
          through: side === 'current' ? '2024-03-29' : '2024-02-29', merchant: grouped ? null : '合成<店>', reimbursement: ''}});
      await page.locator('#sheet [data-category-record="42"]').waitFor();
      await page.evaluate(() => closeSheet(false));
    }
  }
  assert.doesNotMatch(JSON.stringify(await page.evaluate(() => AssistantScreen.statisticsContext())), /合成|餐饮|budget/);
  await run({allowed: false});
  await click('#stats-interpret');
  assert.match(await panel.innerText(), /授权/);
  await run({allowed: true});
  await click('#stats-interpret');
  for (const part of ['fake.invalid', 'fake-model', '请解读', '历史 0 条', '12.50', '10.00', '2024-03-29']) {
    assert.ok((await panel.innerText()).includes(part), part);
  }
  const staleConfirm = await page.locator('#stats-confirm').elementHandle();
  await click('#stats-decline');
  await staleConfirm.evaluate(button => button.click());
  assert.deepEqual(await calls(), []);
  await run({unavailable: true});
  await start();
  await panel.getByText(/仅显示本地/).waitFor();
  assert.equal(await suggestions.innerText(), local);
  await run({unavailable: false});
  const facts = {currentCents: 1250, previousCents: 1000, currentCount: 3, previousCount: 2, changePercent: 25, focus: 'category'};
  for (const wrong of [{currentCents: 1251}, {previousCount: 1}, {changePercent: 24}, {changePercent: -25}, {focus: '虚构999元'}, null]) {
    const id = String((await calls()).length + 1);
    await run({reply: {id, answer: wrong && {...facts, ...wrong}}});
    await start();
    await panel.getByText(/仅显示本地/).waitFor();
    assert.doesNotMatch(await panel.innerText(), /分类|999/);
  }
  const first = (await calls())[0];
  assert.equal(first.consent, true);
  assert.deepEqual(Object.keys(first).sort(), ['baseUrl', 'consent', 'current', 'metric', 'model', 'previous', 'revision']);
  assert.deepEqual(first.current, {from: '2024-03-01', through: '2024-03-29', amountCents: 1250, count: 3});
  assert.deepEqual(first.previous, {from: '2024-02-01', through: '2024-02-29', amountCents: 1000, count: 2});
  await run({reply: null});
  await start();
  await click('#stats-stop');
  assert.deepEqual(await page.evaluate(() => LedgerNative.stops), ['7']);
  await run({reply: {id: '7', answer: facts}});
  await start();
  await panel.getByText(/仅显示本地/).waitFor();
  await run({reply: {id: '9', answer: facts}});
  await start();
  await panel.getByText(/分类/).waitFor();
  await click('[data-statistics-source="previous"]');
  await page.evaluate(() => closeSheet(false));
  await run({reply: null});
  await start();
  await run({revision: '2', reply: {id: '10', answer: facts}});
  await page.locator('#stats-analysis').getByText(/重新分析/).waitFor();
  assert.equal(await suggestions.count(), 0);
  assert.equal(await page.evaluate(() => AssistantScreen.statisticsContext()), null);
  await run({emptyBase: true});
  await click('#stats-analyze');
  assert.equal(await panel.count(), 0);
  await click('#stats-analyze');
  assert.doesNotMatch(await suggestions.innerText(), /%/);
  const emptyBase = {...facts, previousCents: 0, previousCount: 0, changePercent: null};
  await run({reply: {id: '11', answer: {...emptyBase, changePercent: 0}}});
  await start();
  await panel.getByText(/仅显示本地/).waitFor();
  await run({reply: {id: '12', answer: emptyBase}});
  await start();
  await panel.getByText(/分类/).waitFor();
  await run({reply: null});
  await start();
  await click('#stats .assistant-entry');
  await run({reply: {id: '13', answer: emptyBase}});
  await click('#asst-history-open');
  await click('.asst-session[data-id="other"]');
  await page.fill('#asst-question', '普通问题');
  await click('#asst-send');
  await click('#asst-confirm');
  const [[raw, sent]] = await page.evaluate(() => LedgerNative.asks);
  assert.deepEqual(JSON.parse(raw), {sessionId: 'other', question: '普通问题', history: [], consent: true,
    model: 'fake-model', baseUrl: 'https://fake.invalid/v1'});
  assert.equal(sent, '普通问题');
  await click('#asst-history-open');
  await click('.asst-session[data-id="original"]');
  assert.equal(await page.evaluate(() => LedgerNative.cancelled), 'other');
  assert.deepEqual(await page.evaluate(() => LedgerNative.stops), ['7', '8', '10', '13']);
  assert.equal(await panel.count(), 0);
  await page.evaluate(() => go('stats'));
  await run({staleLocal: true});
  await click('#stats-analyze');
  assert.equal(await page.locator('[data-suggestion]').count(), 0);
  await run({staleLocal: false, badSource: true, budget: 0});
  await click('#stats-analyze');
  assert.equal(await page.locator('[data-suggestion="merchant"], [data-suggestion="budget"]').count(), 0);
  assert.equal(await page.locator('[data-suggestion="category"]').count(), 2);
  await run({budget: 9800, badSource: false});
  await click('#stats-analyze');
  assert.match(await suggestions.innerText(), /超出预算.*11\.99/s);
  await click('#stats-reimbursement summary');
  await click('#stats-reimbursement [data-reimbursement="required"]');
  await click('#stats-analyze');
  assert.doesNotMatch(await suggestions.innerText(), /预算/);
  await click('[data-suggestion="merchant"][data-side="current"]');
  assert.equal(await page.evaluate(() => LedgerNative.detailArgs.detail.reimbursement), 'required');
  await page.evaluate(() => closeSheet(false));
  await run({localFailure: true});
  await click('#stats-analyze');
  assert.equal(await page.locator('[data-suggestion]').count(), 0);
  assert.equal(await page.locator('[data-statistics-source="range"]').count(), 1);
  await run({localScope: null});
  await click('#stats-type [data-type="income"]');
  await click('#stats-analyze');
  assert.equal(await page.evaluate(() => LedgerNative.localScope), null);
  assert.equal((await calls()).length, 13);
  assert.deepEqual(errors, []);
}

(async () => {
  const browser = await chromium.launch({executablePath: process.env.CHROMIUM_PATH});
  try {
    const results = await Promise.allSettled(['chat', 'rounding', 'statistics', 'revision'].map(key => check(browser, key)));
    const failures = results.filter(result => result.status === 'rejected');
    if (failures.length) throw new AggregateError(failures.map(result => result.reason));
    console.log('通过：离线授权预览、拒绝、两期分/笔/比例、降级、过期与迟到、会话隔离、预算与商户及分类明细。');
  } finally { await browser.close(); }
})().catch(error => { console.error(error); process.exitCode = 1; });

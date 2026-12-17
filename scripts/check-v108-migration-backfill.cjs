'use strict';
const assert = require('node:assert/strict');
const path = require('node:path');
const {launchOfflineBrowser, installNative, root, event, back, ready, calls} = require('./check-entry-categories.cjs');
const origin = 'https://appassets.androidplatform.net';

function migrationBridge() {
  const bridge = window.LedgerNative;
  const group = (name, key, direction, categories, options = {}) => ({name, key: key.repeat(64), direction,
    count: categories.reduce((sum, row) => sum + row.count, 0), multiple: categories.length > 1,
    preserved: false, categories, ...options});
  const category = (path, count, available = true) => ({path, count, available});
  const rows = [group('合成茶室', 'a', 'EXPENSE', [category('餐饮/茶点', 5)]),
    group('合成文具店', 'b', 'EXPENSE', [category('购物', 4), category('学习', 2), category('交通', 1, false)]),
    group('合成工作室', 'c', 'INCOME', [category('职业收入/薪资', 3)], {preserved: true, preservedPath: '职业收入/奖金'}),
    group('合成车站', 'd', 'EXPENSE', [category('交通', 1)]),
    group('合成停用店', 'e', 'EXPENSE', [category('交通', 1, false)])];
  let rev = 'rev-1';
  const applied = new Map();
  const json = data => JSON.stringify(data);
  Object.assign(bridge.calls, {candidateReads: 0, merchantActions: [], applied: 0});
  bridge.migrationMerchantCandidates = () => {
    bridge.calls.candidateReads++;
    return json({ok: true, rev, rows});
  };
  bridge.merchantAction = raw => {
    const payload = JSON.parse(raw);
    bridge.calls.merchantActions.push(payload);
    const row = rows.find(row => row.key === payload.key && row.direction === payload.direction);
    if (applied.has(payload.opId)) {
      const prior = applied.get(payload.opId);
      return prior.raw === raw ? prior.reply : json({ok: false, error: '操作号冲突'});
    }
    if (payload.action !== 'RESTORE_MIGRATED' || payload.expectedRev !== rev || payload.confirmed !== true ||
        !/^[a-f0-9]{32}$/.test(payload.opId) || !row || row.preserved ||
        !row.categories.some(item => item.path === payload.path && item.available)) {
      return json({ok: false, error: '合成拒绝'});
    }
    row.preserved = true;
    row.preservedPath = payload.path;
    rev = `rev-${++bridge.calls.applied + 1}`;
    const reply = json({ok: true, rev, data: {}});
    applied.set(payload.opId, {raw, reply});
    if (bridge.dropWriteReply) { bridge.dropWriteReply = false; return 'missing reply'; }
    return reply;
  };
}

const recoveryTitle = '从迁入旧账恢复商户分类';
const sheet = page => page.locator('#sheet');
const button = (scope, name) => scope.getByRole('button', {name, exact: true});
const row = (page, name) => sheet(page).getByRole('article').filter({has: page.getByRole('heading', {name, exact: true})});

async function openRecovery(page) {
  await button(page, '我的').click();
  await page.locator('#merchant-profiles-entry').click();
  await ready(page, '#sheet');
  await button(sheet(page), recoveryTitle).click();
  await sheet(page).getByRole('heading', {name: recoveryTitle, exact: true}).waitFor();
}

const cases = {
  'M06 逐项确认、单选、已有偏好、忽略与返回': async page => {
    assert.equal((await calls(page)).candidateReads, 0);
    await openRecovery(page);
    const tea = row(page, '合成茶室');
    const stationery = row(page, '合成文具店');
    const studio = row(page, '合成工作室');
    assert.match(await tea.innerText(), /支出.*5 笔[\s\S]*餐饮\/茶点/);
    assert.match(await studio.innerText(), /收入.*3 笔[\s\S]*已保留[\s\S]*职业收入\/奖金/);
    assert.match(await studio.innerText(), /历史分类[\s\S]*职业收入\/薪资 · 3 笔/);
    assert.equal(await studio.getByRole('button').count(), 0);
    assert.equal(await studio.getByRole('radio').count(), 0);
    assert.equal(await button(row(page, '合成停用店'), '确认保存').isDisabled(), true);
    assert.equal(await stationery.getByRole('radio', {checked: true}).count(), 0);
    assert.equal(await stationery.getByRole('radio', {name: /交通.*1 笔/}).isDisabled(), true);
    assert.equal(await button(stationery, '确认保存').isDisabled(), true);
    await button(row(page, '合成车站'), '忽略').click();
    assert.equal(await row(page, '合成车站').count(), 0);
    assert.deepEqual((await calls(page)).merchantActions, []);
    await button(tea, '确认保存').click();
    assert.match(await tea.innerText(), /已恢复/);
    await stationery.getByRole('radio', {name: /学习.*2 笔/}).check();
    await button(stationery, '确认保存').click();
    const result = await calls(page);
    assert.equal(result.applied, 2);
    assert.equal(result.candidateReads, 1);
    const withoutId = result.merchantActions.map(({opId, ...payload}) => {
      assert.match(opId, /^[a-f0-9]{32}$/);
      return payload;
    });
    assert.deepEqual(withoutId, [
      {action: 'RESTORE_MIGRATED', key: 'a'.repeat(64), direction: 'EXPENSE', expectedRev: 'rev-1', path: '餐饮/茶点', confirmed: true},
      {action: 'RESTORE_MIGRATED', key: 'b'.repeat(64), direction: 'EXPENSE', expectedRev: 'rev-2', path: '学习', confirmed: true}
    ]);
    assert.equal(new Set(result.merchantActions.map(payload => payload.opId)).size, 2);
    assert.equal(await back(page), true);
    await sheet(page).getByRole('heading', {name: '商户知识库', exact: true}).waitFor();
    await button(sheet(page), recoveryTitle).click();
    assert.match(await row(page, '合成茶室').innerText(), /已保留/);
    assert.equal(await row(page, '合成车站').count(), 1, '忽略仅在本次打开时生效');
  },
  'M06 回执丢失时同一载荷重试只写一次': async page => {
    await openRecovery(page);
    const tea = row(page, '合成茶室');
    await page.evaluate(() => { LedgerNative.dropWriteReply = true; });
    await button(tea, '确认保存').click();
    assert.match(await tea.getByRole('status').innerText(), /重试/);
    assert.equal((await calls(page)).applied, 1);
    await button(tea, '确认保存').click();
    assert.match(await tea.innerText(), /已恢复/);
    const result = await calls(page);
    assert.deepEqual(result.merchantActions, [result.merchantActions[0], result.merchantActions[0]]);
    assert.equal(result.applied, 1);
  },
  'M06 旧桥缺少确认方法时禁止保存': async page => {
    await page.evaluate(() => { delete LedgerNative.merchantAction; });
    await openRecovery(page);
    assert.match(await sheet(page).innerText(), /当前版本.*暂不支持/);
    assert.equal(await button(sheet(page), '确认保存').count(), 0);
    assert.equal((await calls(page)).candidateReads, 0);
  },
  'M07 手工账有历史时按事件序号展示和放大截图': async page => {
    const entry = page.locator('#entries [data-record="71"]');
    const gallery = page.locator('#capture-gallery');
    await entry.click();
    await ready(page, '#record-panel');
    assert.equal(await gallery.isHidden(), true, '无历史时隐藏图库');
    assert.equal(await back(page), true);
    await page.locator('#record-panel').waitFor({state: 'hidden'});

    await page.evaluate(() => {
      const readDetails = LedgerNative.recordDetails;
      LedgerNative.recordDetails = id => {
        const detail = JSON.parse(readDetails(id));
        if (id === 71) detail.history = [10, 2].map(sequence => ({sequence, at: Date.now(),
          kind: 'payment_supplement', hasScreenshot: true, screenshotUrl: `/record-history/71/${sequence}.jpg`}));
        return JSON.stringify(detail);
      };
    });
    await entry.click();
    await ready(page, '#record-panel');
    assert.equal(await gallery.isVisible(), true, '手工账有历史时显示图库');
    assert.deepEqual(await gallery.locator('[data-history-sequence]').evaluateAll(nodes =>
      nodes.map(node => node.dataset.historySequence)), ['2', '10']);
    await gallery.locator('[data-history-sequence="2"]').click();
    await ready(page, '#sheet');
    assert.equal(await page.locator('#capture-position').textContent(), '1 / 2');
    await page.waitForFunction(() => {
      const image = document.querySelector('#capture-pages img');
      return image?.naturalWidth > 0 && image.src.endsWith('/record-history/71/2.jpg');
    });
    await button(sheet(page), '下一张截图').click();
    await page.waitForFunction(() => document.querySelector('#capture-position')?.textContent === '2 / 2');
    assert.match(await page.locator('#capture-pages img').nth(1).getAttribute('src'), /\/record-history\/71\/10\.jpg$/);
  },
  'M08 成功回执展示完整对账和缺项，保留零与金额精度': async page => {
    await page.evaluate(() => LedgerUI.event('fontScale', 1.5));
    const data = {batchId: 'test-batch', reconciliation: {
      before: {billCount: 0, expenseCount: 0, expenseCents: '0', incomeCount: 0, incomeCents: '0', categoryCount: 12,
        screenshotRefCount: 0, screenshotFileCount: 0, accountCount: 1},
      after: {billCount: 6, expenseCount: 4, expenseCents: '900719925474099312', incomeCount: 2, incomeCents: '56789',
        categoryCount: 15, screenshotRefCount: 3, screenshotFileCount: 2, accountCount: null}
    }};
    await event(page, 'backupMigrationReceipt', {...data, status: 'PREVIEW'});
    assert.equal(await sheet(page).isVisible(), false);
    await event(page, 'backupMigrationReceipt', JSON.stringify({...data, status: 'COMMITTED'}));
    await ready(page, '#sheet');
    const table = sheet(page).getByRole('table', {name: '迁移前后对账'});
    assert.deepEqual(await table.getByRole('row').allTextContents().then(rows => rows.map(row => row.replace(/\s/g, ''))), [
      '项目迁移前迁移后', '账单数06', '支出笔数04', '支出合计¥0.00¥9,007,199,254,740,993.12',
      '收入笔数02', '收入合计¥0.00¥567.89', '分类数1215', '截图引用数03', '截图文件数02', '账户数1未提供'
    ]);
    assert.deepEqual(await table.getByRole('rowheader').allTextContents().then(headers => headers.map(text => text.trim())),
      ['账单数', '支出笔数', '支出合计', '收入笔数', '收入合计', '分类数', '截图引用数', '截图文件数', '账户数']);
    assert.ok(await table.evaluate(el => el.closest('#sheet-content').scrollWidth <= el.closest('#sheet-content').clientWidth));
    await button(sheet(page), '完成').click();
    await sheet(page).waitFor({state: 'hidden'});
    await event(page, 'backupMigrationReceipt', {status: 'COMMITTED', batchId: 'older-batch'});
    await ready(page, '#sheet');
    assert.match(await sheet(page).innerText(), /该回执未提供对账数据/);
    assert.equal((await calls(page)).merchantActions.length, 0);
  }
};

(async () => {
  const browser = await launchOfflineBrowser();
  let failed = 0;
  try {
    for (const [name, run] of Object.entries(cases)) {
      const page = await browser.newPage({viewport: {width: 320, height: 640}, colorScheme: 'dark',
        reducedMotion: 'reduce', offline: true, serviceWorkers: 'block'});
      const errors = [];
      page.on('pageerror', error => errors.push(error.message));
      try {
        await page.route(/^https?:/, route => { errors.push(route.request().url()); return route.abort(); });
        // 本地资源与合成截图使用同源地址，复用 WebView 的 img-src 限制。
        await page.route(`${origin}/web/**`, route => {
          const asset = new URL(route.request().url()).pathname.slice('/web/'.length);
          return route.fulfill({path: path.join(root, asset)});
        });
        await page.route(/^https:\/\/appassets\.androidplatform\.net\/record-history\/71\/(2|10)\.jpg$/, route =>
          route.fulfill({contentType: 'image/svg+xml', body: '<svg xmlns="http://www.w3.org/2000/svg" width="24" height="32"><rect width="24" height="32" fill="tan"/></svg>'}));
        page.setDefaultTimeout(2500);
        await page.addInitScript({content: `(${installNative})({extra: []}); (${migrationBridge})();`});
        await page.goto(`${origin}/web/index.html`);
        await run(page);
        assert.deepEqual(errors, []);
        console.log(`通过：${name}`);
      } catch (error) {
        failed++;
        console.error(`失败：${name}\n${error.stack}`);
      } finally { await page.close(); }
    }
  } finally { await browser.close(); }
  console.log(`${Object.keys(cases).length - failed} 通过，${failed} 失败`);
  process.exitCode = failed ? 1 : 0;
})().catch(error => { console.error(error); process.exitCode = 1; });

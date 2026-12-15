'use strict';
const assert = require('node:assert/strict');
const path = require('node:path');
const {pathToFileURL} = require('node:url');
const {chromium} = require(process.env.PLAYWRIGHT_MODULE || 'playwright');
const {installNative, root, button, grid, manual, amount, detail, sheet, ready, state, event, calls} = require('./check-entry-categories.cjs');

(async () => {
  const browser = await chromium.launch({headless: true, ...(process.env.CHROME_PATH ? {executablePath: process.env.CHROME_PATH} : {})});
  async function open() {
    const page = await browser.newPage({offline: true, viewport: {width: 393, height: 852}});
    page.setDefaultTimeout(4500);
    await page.route(/^https?:/, route => route.abort());
    await page.addInitScript(installNative, {extra: []});
    await page.goto(pathToFileURL(path.join(root, 'index.html')).href);
    await page.evaluate(() => {
      const save = LedgerNative.save;
      LedgerNative.save = raw => {
        save(raw);
        return JSON.stringify({ok: !!window.acceptSave});
      };
    });
    return page;
  }
  try {
    const failures = [];
    function verify(label, actual, expected) {
      try { assert.deepEqual(actual, expected); }
      catch (error) { failures.push(`${label} ${error.message}`); }
    }
    const clean = await open();
    await detail(clean);
    const time = 1783000001234;
    const refreshRecord = async fields => {
      await clean.evaluate(change => LedgerNative.changeRecord(change), fields);
      await event(clean, 'refresh');
    };
    const submitClean = () => clean.locator('#import-form [type=submit]').click();
    await refreshRecord({expectedRev: '8', note: '新备注', occurredAt: time});
    await submitClean();
    const updated = (await calls(clean)).saves[0];
    verify('仅备注时间更新', [updated.expectedRev, updated.note, updated.occurredAt], ['8', '新备注', time]);
    await refreshRecord({expectedRev: '9', category: '餐饮', note: '另一备注', amountCents: 2500});
    await submitClean();
    const latest = (await calls(clean)).saves[1];
    verify('干净草稿', [latest.expectedRev, latest.note, latest.category, latest.amount], ['9', '另一备注', '餐饮', '25']);
    await clean.locator('#note').fill('自己的备注');
    const snapshot = (await state(clean)).draft;
    await refreshRecord({expectedRev: '10', uid: 'fixture-replaced', merchant: '新商户', category: '交通', amountCents: 4500, tags: ['外出']});
    verify('脏草稿整体保留', (await state(clean)).draft, snapshot);
    await submitClean();
    const dirty = (await calls(clean)).saves[2];
    verify('脏草稿提交', [dirty.recordUid, dirty.expectedRev, dirty.note, dirty.category, dirty.amount, dirty.merchant],
      ['fixture-71', '9', '自己的备注', '餐饮', '25', '合成商店']);
    const editor = await open();
    await detail(editor);
    await editor.locator('#category').click();
    await ready(editor, '#sheet');
    await button(sheet(editor), '餐饮').click();
    await editor.evaluate(() => LedgerUI.back());
    await sheet(editor).waitFor({state: 'hidden'});
    await editor.locator('#note').fill('只改备注');
    const submit = editor.locator('#import-form [type=submit]');
    await submit.click();
    const note = (await calls(editor)).saves[0];
    assert.equal(note.intent, undefined);
    assert.ok(note.opId);
    assert.equal(note.recordUid, 'fixture-71');
    assert.equal(String(note.expectedRev), '7');
    await editor.locator('#category').click();
    await ready(editor, '#sheet');
    await button(sheet(editor), '交通').click();
    await sheet(editor).waitFor({state: 'hidden'});
    await submit.click();
    const same = (await calls(editor)).saves[1];
    assert.deepEqual(same.intent.key, {direction: 'EXPENSE', path: '交通'});
    assert.equal(same.intent.recordUid, note.recordUid);
    assert.equal(same.intent.confirmed, true);
    assert.notEqual(same.intent.opId, note.opId);
    assert.equal(String(same.intent.expectedRev), '7');
    const first = await open();
    await manual(first);
    await button(grid(first), '餐饮').click();
    await amount(first);
    const save = page => page.locator('#manual-form [type=submit]').click();
    await save(first);
    assert.equal((await calls(first)).saves[0].intent, undefined);
    await button(grid(first), '仅选本级').click();
    await save(first);
    const original = (await calls(first)).saves[1];
    assert.ok(original.intent.opId);
    assert.equal(original.intent.origin, 'MANUAL');
    assert.equal(original.intent.key.path, '餐饮');
    verify('手记商户留空', original.merchant, '');
    const switchTo = (page, type) => page.locator(`#manual-type [data-type="${type}"]`).click();
    await switchTo(first, 'income');
    const away = await state(first);
    await switchTo(first, 'expense');
    await save(first);
    verify('方向往返原号重试', (await calls(first)).saves[2], original);
    const restored = await open();
    await event(restored, 'restoreState', away);
    await ready(restored, '#manual-panel');
    await switchTo(restored, 'expense');
    await restored.evaluate(() => {window.acceptSave = true;});
    await save(restored);
    verify('恢复后方向往返', (await calls(restored)).saves[0], original);
    await restored.locator('#manual-panel').waitFor({state: 'hidden'});
    await manual(restored);
    await button(grid(restored), '餐饮').click();
    await button(grid(restored), '仅选本级').click();
    await amount(restored);
    await save(restored);
    assert.notEqual((await calls(restored)).saves[1].intent.opId, original.intent.opId);
    assert.equal(failures.length, 0, failures.join('\n'));
    console.log('PASS 刷新快照、取消与展开、备注、同项确认、方向往返、恢复重试、新一笔、占位商户');
  } finally { await browser.close(); }
})().catch(error => { console.error(error); process.exitCode = 1; });

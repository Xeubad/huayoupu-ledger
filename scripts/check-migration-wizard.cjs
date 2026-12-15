'use strict';
const assert = require('node:assert/strict');
const path = require('node:path');
const {pathToFileURL} = require('node:url');
const {launchOfflineBrowser, installNative, root, button, ready, back, calls} = require('./check-entry-categories.cjs');

// 模拟边界只记录 Web 发出的动作。预检、余额裁决和回滚属于原生向导。
function installBackup(mode) {
  const bridge = window.LedgerNative;
  const actions = bridge.calls.actions = [];
  for (const name of ['importBills', 'applyImport', 'merchantAction', 'rebuildMerchantProfiles', 'cloudBackupAction', 'saveCloudBackup']) {
    bridge[name] = (...args) => actions.push([name, ...args]);
  }
  if (mode === 'cloud') {
    const snapshot = bridge.snapshotFirst.bind(bridge);
    bridge.snapshotFirst = (...args) => JSON.stringify({...JSON.parse(snapshot(...args)),
      cloudBackup: {files: [{name: '拾账-20241231-120000-完整备份.zip'}, {name: '合成.zip'}]}});
  }
  if (mode === 'missing') return;
  bridge.backup = (...args) => {
    actions.push(['backup', ...args]);
    if (mode === 'void') return;
    if (mode === 'exception') throw Error('private-source');
    if (mode === 'malformed') return 'private-source';
    return JSON.stringify({ok: mode === 'guide', code: mode, rev: '9007199254740993',
      data: {canApply: true, detail: 'private-source'}});
  };
}

async function openTools(page) {
  await page.locator('#backup').tap();
  await ready(page, '#sheet');
  const rows = page.locator('#sheet-content .sheet-row');
  assert.deepEqual(await rows.locator('b').allTextContents(),
    ['从旧版迁移', '导入账单', '导出账单', '完整备份', '恢复备份', '云端备份']);
  return rows.first();
}

async function wizardFirstRow(page, mode) {
  const first = await openTools(page);
  assert.deepEqual((await calls(page)).actions, []);
  if (mode === 'cloud') {
    await page.locator('#cloud-backup-entry').tap();
    await page.locator('#cloud-dir').fill('合成目录');
    const guide = page.locator('[data-cloud-restore]').first();
    await guide.tap();
    const copy = await page.locator('#sheet').innerText();
    assert.doesNotMatch(copy, /下载并合并|确认恢复/);
    assert.match(copy, /WebDAV.*S3.*原始? ZIP.*本机.*无需解压.*账单与备份 → 从旧版迁移.*原 ZIP.*预览/s);
    assert.equal(await page.locator('#cloud-restore-confirm').count(), 0);
    assert.equal(await page.locator('#cloud-dir').inputValue(), '合成目录');
    assert(await page.locator('#cloud-files').evaluate(el => el.scrollWidth <= el.clientWidth));
    await guide.tap();
    assert.doesNotMatch(await page.locator('#sheet').innerText(), /无需解压/);
    assert.deepEqual((await calls(page)).actions, []);
    return;
  }
  assert.match(await first.innerText(), /仅预览/);
  if (mode === 'guide') await first.dblclick();
  else await first.tap();
  const guide = page.locator('#migration-guide');
  const copy = await guide.innerText();
  for (const text of ['旧版', '账单与备份', '完整备份', '保留', '卸载', '拾账', '原 ZIP', '解压', 'CSV', '截图', '数据库']) {
    assert(copy.includes(text), text);
  }
  assert(await guide.isVisible());
  const status = await guide.getByRole('status').innerText();
  if (mode === 'void') assert.match(status, /未弹出/);
  else if (mode === 'guide') assert.match(status, /仅预览/);
  else assert.match(status, /未写入/);
  assert(!(await page.locator('#sheet').innerText()).includes('private-source'));
  assert.equal(await page.locator('#sheet input[type=file]').count(), 0);
  assert(await page.locator('#sheet-content').evaluate(el => el.scrollWidth <= el.clientWidth));
  await back(page);
  await page.locator('#sheet').waitFor({state:'hidden'});
  const log = await calls(page);
  assert.deepEqual(log.actions, mode === 'missing' ? [] : [['backup', 'migration']]);
  assert.deepEqual(log.saves, []);
  assert.equal(log.imports, 0);
  if (mode === 'guide') {
    await openTools(page);
    assert(await guide.isHidden());
    await page.locator('#restore-backup').tap();
    assert.deepEqual((await calls(page)).actions, [['backup', 'migration'], ['backup', 'restore']]);
  }
}

(async () => {
  const browser = await launchOfflineBrowser();
  try {
    for (const mode of ['cloud', 'guide', 'missing', 'void', 'exception', 'malformed', 'unresolved', 'sourceChanged', 'cancelled', 'rollbackUnavailable']) {
      const small = mode !== 'guide';
      const page = await browser.newPage({offline:true, hasTouch:true, colorScheme:small ? 'dark' : 'light',
        viewport:small ? {width:320,height:568} : {width:393,height:852}});
      const errors = [];
      page.on('pageerror', e => errors.push(e.message));
      page.setDefaultTimeout(3500);
      try {
        await page.route(/^https?:/, route => route.abort());
        await page.addInitScript(installNative, {extra:[]});
        await page.goto(pathToFileURL(path.join(root, 'index.html')).href);
        await page.evaluate(installBackup, mode);
        await button(page, '我的').tap();
        await wizardFirstRow(page, mode);
        assert.deepEqual(errors, []);
        console.log('PASS', mode);
      } finally { await page.close(); }
    }
  } finally { await browser.close(); }
})().catch(error => { console.error(error); process.exitCode = 1; });

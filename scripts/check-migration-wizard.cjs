'use strict';
const assert = require('node:assert/strict');
const path = require('node:path');
const {pathToFileURL} = require('node:url');
const {launchOfflineBrowser, installNative, root, button, ready, back, calls} = require('./check-entry-categories.cjs');

// 模拟桥只发布脱离文件内容的元数据和预览摘要，原生负责选择、校验与提交。
function installBackup(mode) {
  const bridge = window.LedgerNative;
  const actions = bridge.calls.actions = [];
  for (const name of ['importBills', 'applyImport', 'merchantAction', 'rebuildMerchantProfiles', 'cloudBackupAction', 'saveCloudBackup']) {
    bridge[name] = (...args) => actions.push([name, ...args]);
  }
  if (['cloud', 'gate-open', 'gate-malformed', 'restore-preview'].includes(mode)) {
    const snapshot = bridge.snapshotFirst.bind(bridge);
    bridge.snapshotFirst = (...args) => JSON.stringify({
      ...JSON.parse(snapshot(...args)),
      ...(mode === 'cloud' ? {cloudBackup: {files: [{name: '拾账-20241231-120000-完整备份.zip'}, {name: '合成.zip'}]}}
        : {migrationWritesEnabled: mode === 'gate-malformed' ? 'true' : true})
    });
    window.LedgerUI.event('refresh');
  }
  if (['receipt', 'discovery', 'restore-preview'].includes(mode)) {
    for (const name of ['openBackupMigration', 'discoverBackupMigration', 'selectBackupMigrationCandidate',
      'cancelBackupRequest', 'openBackupRestore']) {
      bridge[name] = (...args) => { actions.push([name, ...args]); };
    }
    if (mode === 'receipt') delete bridge.discoverBackupMigration;
  }
  if (mode === 'missing') return;
  bridge.backup = (...args) => {
    actions.push(['backup', ...args]);
    if (mode === 'void') return;
    if (mode === 'exception') throw Error('private-source');
    if (mode === 'malformed') return 'private-source';
    if (mode === 'restore-sync' && args[0] === 'restore') return JSON.stringify({
      status: 'PREVIEW', summary: {version: 2, accountBalances: [{label: '合成账户', balanceCents: 0, status: 'UNVERIFIABLE'}]}
    });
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
  assert.match(await page.locator('#restore-backup').innerText(), /ZIP.*仅预览.*旧版 JSON.*仅预览/);
  if (mode === 'guide') await first.dblclick();
  else await first.tap();
  const guide = page.locator('#migration-guide');
  const copy = await guide.innerText();
  for (const text of ['旧版', '账单与备份', '完整备份', '保留', '卸载', '拾账', '原 ZIP', '解压', 'CSV', '截图', '数据库']) {
    assert(copy.includes(text), text);
  }
  assert(await guide.isVisible());
  assert.match(await page.locator('#migration-manual').innerText(), /手动选择/);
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

const emit = (page, type, data) => page.evaluate(({type, data}) => window.LedgerUI.event(type, data), {type, data});
async function lastRequest(page, method) {
  const action = (await calls(page)).actions.findLast(([name]) => name === method);
  assert(action, method);
  assert.match(action[1], /\S/);
  return action[1];
}
async function confirmNoWebWrites(page) {
  const log = await calls(page);
  assert.deepEqual(log.saves, []);
  assert.equal(log.imports, 0);
  assert(log.actions.every(([name, action]) => name !== 'backup'
    ? ['discoverBackupMigration', 'selectBackupMigrationCandidate', 'cancelBackupRequest', 'openBackupMigration', 'openBackupRestore'].includes(name)
    : ['restore', 'migration'].includes(action)));
}

async function gateLabels(page, mode) {
  const first = await openTools(page);
  const label = mode === 'gate-open' ? '核对后可导入' : '仅预览';
  assert((await first.innerText()).includes(label));
  const restore = page.locator('#restore-backup');
  assert.match(await restore.innerText(), new RegExp(`ZIP.*${label}.*旧版 JSON.*仅预览`));
  if (mode === 'gate-open') {
    await page.evaluate(() => {
      window.LedgerNative.snapshotFirst = () => JSON.stringify({unchanged:true, migrationWritesEnabled:false});
      window.LedgerUI.event('refresh');
    });
    assert.match(await first.innerText(), /仅预览/);
    assert.match(await restore.innerText(), /ZIP.*仅预览/);
  }
  await confirmNoWebWrites(page);
}

async function bridgeReceipt(page) {
  const first = await openTools(page);
  await first.tap();
  const request = await lastRequest(page, 'openBackupMigration');
  const status = page.locator('#migration-status');
  assert.doesNotMatch(await status.innerText(), /已打开|导入成功/);
  await emit(page, 'backupMigrationOpened', {requestId:'wrong-request', ok:true});
  assert.doesNotMatch(await status.innerText(), /已打开/);
  await emit(page, 'backupMigrationOpened', {requestId:request, ok:false, detail:'private-source'});
  assert.match(await status.innerText(), /未打开/);
  await page.locator('#migration-manual').tap();
  const next = await lastRequest(page, 'openBackupMigration');
  assert.notEqual(request, next);
  await emit(page, 'backupMigrationOpened', {requestId:request, ok:true});
  assert.doesNotMatch(await status.innerText(), /已打开/);
  await emit(page, 'backupMigrationOpened', {requestId:next, ok:true, canApply:true});
  assert.match(await status.innerText(), /向导已打开/);
  assert.doesNotMatch(await status.innerText(), /导入成功/);
  await confirmNoWebWrites(page);
}

async function discoveryFlow(page) {
  await (await openTools(page)).tap();
  const list = page.locator('#migration-candidates');
  const status = page.locator('#migration-discovery-status');
  const manual = page.locator('#migration-manual');
  const scan = await lastRequest(page, 'discoverBackupMigration');
  const rows = Array.from({length:35}, (_, i) => ({
    id:`candidate-${i}`, displayName:i ? `合成备份 ${i}.zip` : '<img src=x> 旧账本.json',
    size:i ? 1024 : 0, modifiedAt:i ? 1735689600000 : null,
    source:i % 2 ? 'DOWNLOADS' : 'SAF_TREE', uri:'content://private-source'
  }));
  await emit(page, 'backupDiscovery', {requestId:scan, status:'OK', oldAppVisible:true, rows});
  assert.equal(await list.getByRole('button').count(), 30);
  assert.match(await status.innerText(), /已发现花有谱/);
  assert.match(await list.innerText(), /<img src=x> 旧账本\.json.*0 B.*时间未知.*已授权目录/s);
  assert.match(await list.innerText(), /1\.0 KB.*2025-01-01.*下载/s);
  assert.equal(await list.locator('img').count(), 0);
  assert(!(await list.innerHTML()).includes('content://private-source'));
  assert(await page.locator('#sheet-content').evaluate(el => el.scrollWidth <= el.clientWidth));
  await list.getByRole('button').first().tap();
  const selection = await lastRequest(page, 'selectBackupMigrationCandidate');
  assert.deepEqual((await calls(page)).actions.findLast(([name]) => name === 'selectBackupMigrationCandidate'),
    ['selectBackupMigrationCandidate', selection, scan, 'candidate-0']);
  await emit(page, 'backupRestorePreview', {requestId:selection, status:'CANCELLED'});
  assert.match(await page.locator('#migration-status').innerText(), /已取消/);
  const preview = page.locator('#legacy-json-preview');
  const summary = {version:6, embeddedScreenshotCount:2};
  await list.getByRole('button').first().tap();
  const nextSelection = await lastRequest(page, 'selectBackupMigrationCandidate');
  assert.notEqual(nextSelection, selection);
  await emit(page, 'backupRestorePreview', {requestId:selection, status:'PREVIEW', summary});
  assert(await preview.isHidden());
  await emit(page, 'backupRestorePreview', {requestId:nextSelection, status:'CHECKING'});
  assert.match(await page.locator('#migration-status').innerText(), /正在校验/);
  await emit(page, 'backupRestorePreview', {requestId:nextSelection, status:'PREVIEW', summary});
  assert(await page.locator('#migration-guide #legacy-json-preview').isVisible());
  assert.match(await preview.innerText(), /旧版 JSON.*仅预览.*Base64 历史截图.*2/s);
  await list.getByRole('button').first().tap();
  const lostSelection = await lastRequest(page, 'selectBackupMigrationCandidate');
  await emit(page, 'backupRestorePreview', {requestId:lostSelection, status:'REVOKED'});
  assert.equal(await list.getByRole('button').count(), 29);
  assert.match(await page.locator('#migration-status').innerText(), /授权已失效.*手动选择/);
  await emit(page, 'backupRestorePreview', {requestId:lostSelection, status:'PREVIEW', summary});
  assert(await preview.isHidden());
  assert(await manual.isVisible());
  await list.getByRole('button', {name:/已授权目录/}).first().tap();
  const lostTree = await lastRequest(page, 'selectBackupMigrationCandidate');
  await emit(page, 'backupRestorePreview', {requestId:lostSelection, status:'REVOKED', unavailableSources:['SAF_TREE']});
  assert.equal(await list.getByRole('button').count(), 29);
  await emit(page, 'backupRestorePreview', {requestId:lostTree, status:'REVOKED', errorCode:'E_TREE_REVOKED', unavailableSources:['SAF_TREE']});
  assert.equal(await list.getByRole('button').count(), 15);
  assert.doesNotMatch(await list.innerText(), /已授权目录/);
  assert.match(await status.innerText(), /目录授权已失效/);
  assert(await page.locator('#migration-refresh').isEnabled());
  assert(await manual.isVisible());
  await page.locator('#migration-refresh').tap();
  const cancelled = await lastRequest(page, 'discoverBackupMigration');
  await page.locator('#migration-scan-cancel').tap();
  assert((await calls(page)).actions.some(([name, id]) => name === 'cancelBackupRequest' && id === cancelled));
  await emit(page, 'backupDiscovery', {requestId:cancelled, status:'OK', rows});
  assert.equal(await list.getByRole('button').count(), 0);
  assert.match(await status.innerText(), /已取消.*手动选择/);
  await page.locator('#migration-refresh').tap();
  const revoked = await lastRequest(page, 'discoverBackupMigration');
  await emit(page, 'backupDiscovery', {requestId:revoked, status:'OK', rows});
  await emit(page, 'backupDiscovery', {requestId:revoked, status:'REVOKED', unavailableSources:['SAF_TREE']});
  assert.equal(await list.getByRole('button').count(), 15);
  assert.doesNotMatch(await list.innerText(), /已授权目录/);
  assert.match(await status.innerText(), /授权.*手动选择/);
  await emit(page, 'backupDiscovery', {requestId:revoked, status:'OK', rows});
  assert.equal(await list.getByRole('button').count(), 15);
  assert(await manual.isVisible());
  await page.locator('#migration-refresh').tap();
  const closing = await lastRequest(page, 'discoverBackupMigration');
  await back(page);
  await emit(page, 'backupDiscovery', {requestId:closing, status:'OK', rows});
  await page.locator('#sheet').waitFor({state:'hidden'});
  assert((await calls(page)).actions.some(([name, id]) => name === 'cancelBackupRequest' && id === closing));
  await (await openTools(page)).tap();
  assert.equal(await list.getByRole('button').count(), 0);
  await manual.tap();
  await lastRequest(page, 'openBackupMigration');
  await confirmNoWebWrites(page);
}

async function restorePreview(page, mode) {
  await openTools(page);
  await page.locator('#restore-backup').tap();
  const preview = page.locator('#legacy-json-preview');
  if (mode === 'restore-sync') {
    assert.match(await preview.innerText(), /仅预览.*合成账户.*¥ 0(?:\.00)? · 无法试算/s);
    assert.deepEqual((await calls(page)).actions, [['backup', 'restore']]);
    await confirmNoWebWrites(page);
    return;
  }
  assert.match(await page.locator('#restore-backup').innerText(), /ZIP 核对后可导入/);
  const cancelled = await lastRequest(page, 'openBackupRestore');
  await emit(page, 'backupRestorePreview', {requestId:cancelled, status:'CANCELLED'});
  assert.match(await page.locator('#restore-status').innerText(), /已取消/);
  await page.locator('#restore-backup').tap();
  const merge = await lastRequest(page, 'openBackupRestore');
  await emit(page, 'backupRestorePreview', {requestId:merge, status:'CONFIRM_LEGACY_MERGE'});
  assert.match(await page.locator('#restore-status').innerText(), /确认合并/);
  assert.equal(await page.locator('#restore-cancel').isVisible(), true);
  await emit(page, 'backupRestorePreview', {requestId:merge, status:'MERGING_LEGACY_JSON'});
  assert.match(await page.locator('#restore-status').innerText(), /正在合并/);
  assert.equal(await page.locator('#restore-cancel').isVisible(), false);
  await emit(page, 'backupRestorePreview', {requestId:merge, status:'LEGACY_MERGED'});
  assert.match(await page.locator('#restore-status').innerText(), /合并完成.*采集已暂停/);
  for (const [status, errorCode, copy] of [
    ['ERROR', 'E_BAD_UTF8', /UTF-8/], ['ERROR', 'E_BAD_ZIP', /ZIP.*损坏/],
    ['ERROR', 'E_CSV', /CSV.*完整备份/], ['ERROR', 'E_RAW_DB', /SQLite.*完整备份/],
    ['ERROR', 'E_BAD_IMAGE', /图片.*校验/], ['REVOKED', 'E_REVOKED', /授权已失效/],
    ['ERROR', 'E_LOCKED', /已锁定/], ['BAD_RECEIPT', 'E_BAD_RECEIPT', /回执无法核验/],
    ['PENDING_RECEIPT', 'E_PENDING_RECEIPT', /迁移待恢复/],
    ['ERROR', 'E_UNAVAILABLE', /暂时无法核验迁移回执/],
    ['ERROR', 'E_INVALID', /备份无法校验/],
    ['LEGACY_MERGED_PAUSE_FAILED', null, /合并完成.*请勿重复导入/],
    ['HISTORICAL_COMMITTED', null, /历史对账回执.*本次未写入/], ['ZIP_PREVIEW', null, /ZIP.*核对/],
    ['ERROR', 'constructor', /无法预览这个备份/]
  ]) {
    await page.locator('#restore-backup').tap();
    const id = await lastRequest(page, 'openBackupRestore');
    await emit(page, 'backupRestorePreview', {requestId:id, status, errorCode, message:'private-source'});
    const text = await page.locator('#restore-status').innerText();
    assert.match(text, copy);
    assert.doesNotMatch(text, /private-source/);
  }
  await page.locator('#restore-backup').tap();
  const requestId = await lastRequest(page, 'openBackupRestore');
  const summary = {
    version: 6,
    accountBalances: [
      {label:'合成账户', balanceCents:-12345, status:'UNVERIFIABLE'},
      {label:'无余额账户', balanceCents:null, status:'NOT_PROVIDED'},
      {label:'零余额账户', balanceCents:0, status:'VERIFIED', projectedBalanceCents:0},
      {label:'有差额的账户', balanceCents:100, status:'UNVERIFIABLE', projectedBalanceCents:300}
    ],
    conflicts:['<img src=x> 同名账户'],
    missing:['渠道设置'],
    notApplicable:['转账'],
    embeddedScreenshotCount:2, reimbursementMarkedCount:3, reimbursementDeclarationCount:4,
    reimbursementMissingOriginalCount:4, reimbursementVerifiedOriginalCount:0,
    reimbursementOriginals:[{ordinal:2, status:'MISSING', affectedEntityCount:4,
      affectedAccounts:['合成账户 <img src=x>'], path:'private-source'}],
    raw:'private-source'
  };
  await emit(page, 'backupRestorePreview', {requestId:cancelled, status:'PREVIEW', summary});
  assert(await preview.isHidden());
  await emit(page, 'backupRestorePreview', {requestId, status:'PREVIEW', summary});
  const copy = await preview.innerText();
  assert.match(copy, /旧版 JSON.*仅预览/s);
  assert.match(copy, /合成账户.*-123\.45.*无法试算.*无余额账户.*备份未提供.*零余额账户.*试算期末 ¥ 0(?:\.00)?.*试算与来源余额一致.*有差额的账户.*试算期末 ¥ 3(?:\.00)?.*来源余额有差额.*尚未核实/s);
  assert.match(copy, /冲突.*<img src=x> 同名账户.*备份未提供.*渠道设置.*版本不适用.*转账/s);
  assert.match(copy, /Base64 历史截图.*2.*报销标记.*3.*报销附件声明.*4.*缺原件.*4.*已核验报销原件.*0/s);
  assert.match(copy, /附件声明 2.*缺原件.*影响 4 项.*合成账户 <img src=x>/s);
  assert.doesNotMatch(copy, /private-source/);
  assert.equal(await preview.locator('img, button').count(), 0);
  assert(await page.locator('#sheet-content').evaluate(el => el.scrollWidth <= el.clientWidth));
  await confirmNoWebWrites(page);
}

(async () => {
  const browser = await launchOfflineBrowser();
  try {
    for (const mode of ['gate-open', 'gate-malformed', 'receipt', 'discovery', 'restore-preview', 'restore-sync',
      'cloud', 'guide', 'missing', 'void', 'exception', 'malformed', 'unresolved', 'sourceChanged', 'cancelled', 'rollbackUnavailable']) {
      const small = mode !== 'guide';
      const page = await browser.newPage({offline:true, hasTouch:true, timezoneId:'Asia/Shanghai', colorScheme:small ? 'dark' : 'light',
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
        if (mode.startsWith('gate-')) await gateLabels(page, mode);
        else if (mode === 'receipt') await bridgeReceipt(page);
        else if (mode === 'discovery') await discoveryFlow(page);
        else if (mode.startsWith('restore-')) await restorePreview(page, mode);
        else await wizardFirstRow(page, mode);
        assert.deepEqual(errors, []);
        console.log('PASS', mode);
      } finally { await page.close(); }
    }
  } finally { await browser.close(); }
})().catch(error => { console.error(error); process.exitCode = 1; });

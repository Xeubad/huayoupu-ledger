'use strict';
const assert = require('node:assert/strict');
const path = require('node:path');
const {pathToFileURL} = require('node:url');
const {chromium} = require(process.env.PLAYWRIGHT_MODULE || '../tools/ui-checks/node_modules/playwright');
const index = pathToFileURL(path.resolve(__dirname, '../app/src/main/assets/web/index.html')).href;

// 仅模拟 Android 同步桥。快照与重建共用档案，重开面板时核对实际展示。
function installNative() {
  const profiles = [{key: 'old', name: '原有商户', category: '餐饮', direction: 'EXPENSE'}];
  let revision = 1;
  window.LedgerNative = {
    remember() {},
    calls: [], actions: [],
    merchantAction(raw) {
      const request = JSON.parse(raw);
      this.actions.push(request);
      if (request.expectedRev !== String(revision)) return JSON.stringify({ok:false});
      const profile = profiles.find(item => item.key === request.key);
      profile.mode = request.action;
      profile.category = request.path || '';
      revision++;
      return JSON.stringify({ok:true,rev:String(revision),data:profile});
    },
    snapshotFirst(month, query, direction, known) {
      const viewKey = String(revision);
      if (known === viewKey) return JSON.stringify({ok: true, unchanged: true});
      return JSON.stringify({ok: true, month, viewKey, dataRevision: viewKey, channels: {},
        accounts: [], records: [], merchantProfiles: profiles, merchantRev:viewKey, categoryTree:{expense:[{name:"交通"}]}});
    },
    rebuildMerchantProfiles() {
      const sheet = document.getElementById('sheet');
      this.calls.push(sheet.open && sheet.classList.contains('fluid-active'));
      if (this.calls.length === 3) return JSON.stringify({ok: false, error: '商户档案写入失败'});
      if (this.calls.length === 4) throw new Error('模拟桥调用异常');
      const added = profiles.length === 1 ? 1 : 0;
      if (added) profiles.push({key: 'new', name: '新增商户', category: '购物', direction: 'EXPENSE'});
      revision++;
      return JSON.stringify({ok: true, added});
    },
  };
}

async function check(browser, reducedMotion) {
  const page = await browser.newPage({offline: true, reducedMotion, viewport: {width: 390, height: 844}});
  const errors = [];
  page.on('pageerror', error => errors.push(error.message));
  page.setDefaultTimeout(4500);
  try {
    await page.addInitScript(installNative);
    await page.goto(index);
    await page.getByRole('button', {name: '我的', exact: true}).click();
    const entry = page.locator('#merchant-profiles-entry');
    const sheet = page.locator('#sheet');
    const expected = ['原有商户'];
    async function openProfiles() {
      await entry.click();
      await page.locator('#sheet:not(.fluid-active):not(.fluid-pending) #merchant-profiles-rebuild').waitFor();
      assert.deepEqual(await sheet.locator('.merchant-profile-copy b').allInnerTexts(), expected);
    }
    await openProfiles();
    await sheet.getByRole('button', {name: '重新分析历史账单'}).click();
    await sheet.getByRole('button', {name: '取消', exact: true}).click();
    await sheet.waitFor({state: 'hidden'});
    assert.equal(await page.evaluate(() => LedgerNative.calls.length), 0);
    await openProfiles();
    assert.deepEqual(errors, []);
    console.log('PASS', reducedMotion, '取消后未调用重建，重开后 1 个档案');
    const messages = ['已补充 1 个商户档案', '没有需要补充的商户', '商户档案写入失败', '重新分析失败，请重试'];
    for (const [i, message] of messages.entries()) {
      await sheet.getByRole('button', {name: '重新分析历史账单'}).click();
      const confirm = sheet.getByRole('button', {name: '开始分析'});
      await confirm.waitFor();
      assert.equal(await page.evaluate(() => LedgerNative.calls.length), i);
      await confirm.click();
      await sheet.waitFor({state: 'hidden'});
      const calls = await page.evaluate(() => LedgerNative.calls);
      assert.equal(calls.length, i + 1);
      assert.equal(calls[i], reducedMotion === 'no-preference', '关闭动画应符合系统设置');
      assert.equal(await page.locator('.toast.show').innerText(), message);
      if (i === 0) expected.push('新增商户');
      assert.equal(await page.locator('#merchant-profiles-entry-state').innerText(), '2 个');
      await openProfiles();
      assert.deepEqual(errors, []);
      console.log('PASS', reducedMotion, message, '重开后 2 个档案');
    }
    const row = sheet.locator('.merchant-profile').first();
    assert.equal(await row.locator('[data-action="SET"]').count(), 1);
    await row.locator('select').first().selectOption('交通');
    await row.locator('[data-action="SET"]').click();
    assert.match(await row.innerText(), /交通.*手选/);
    await row.locator('[data-action="AUTO"]').click();
    await row.locator('[data-action="FORGET"]').click();
    await row.getByText('取消', {exact:true}).click();
    assert.equal(await page.evaluate(() => LedgerNative.actions.length), 2);
    await row.locator('[data-action="FORGET"]').click();
    await row.getByText('确认忘记', {exact:true}).click();
    assert.match(await row.innerText(), /已忘记/);
    const actions = await page.evaluate(() => LedgerNative.actions);
    assert.deepEqual(actions.map(item => item.action), ['SET','AUTO','FORGET']);
    assert.equal(actions[0].path,'交通');
    assert(actions.every(item => item.key === 'old' && item.direction === 'EXPENSE' && item.opId));
    assert.deepEqual(errors, []);
    console.log('PASS', reducedMotion, '商户默认、自动和遗忘确认');
  } catch (error) {
    console.error('FAIL', reducedMotion, error, errors);
    process.exitCode = 1;
  } finally {
    await page.close();
  }
}

(async () => {
  const browser = await chromium.launch({executablePath: process.env.CHROME_PATH});
  try {
    for (const mode of ['no-preference', 'reduce']) await check(browser, mode);
  } finally {
    await browser.close();
  }
})();

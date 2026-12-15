'use strict';
// CHROME_PATH=... node scripts/check-account-edit-concurrency.cjs
const assert = require('node:assert/strict');
const path = require('node:path');
const {pathToFileURL} = require('node:url');
const {chromium} = require(process.env.PLAYWRIGHT_MODULE || '../tools/ui-checks/node_modules/playwright');
const index = pathToFileURL(path.resolve(__dirname, '../app/src/main/assets/web/index.html')).href;

// 仅替换同步 Android 边界。支出在表单打开后入账，模拟尚未收到快照通知的窗口。
function installNative() {
  const account = {id: 1, uid: '00000000-0000-4000-8000-000000000001', name: '合成钱包',
    amountCents: 10000, kind: 'cash', type: 'ASSET', description: '', includedInAssets: true};
  const expenses = [];
  const json = data => JSON.stringify({ok: true, ...data});
  window.LedgerNative = {
    account, expenses, calls: [], remember() {},
    postExpense() {
      expenses.push({id: 2, amountCents: 2000, direction: 'EXPENSE', merchant: '合成商店',
        category: '餐饮', occurredAt: Date.now(), state: 'POSTED', source: 'MANUAL', accountUid: account.uid});
      account.amountCents -= 2000;
    },
    snapshotFirst(month) {
      return json({month, accounts: [account], records: expenses, channels: {}, bankOptions: [],
        dataRevision: String(1 + expenses.length + this.calls.length)});
    },
    accountDetails: () => json({rows: expenses, expenseCents: expenses.length * 2000, incomeCents: 0}),
    saveAccount(raw) {
      const edit = JSON.parse(raw);
      this.calls.push(edit);
      const cents = Math.round(Number(edit.amount) * 100);
      // 旧调用直接设值。带基准的请求按分判断是否校准余额。
      if (edit.expectedAmountCents !== cents) {
        if (edit.expectedAmountCents !== undefined && edit.expectedAmountCents !== account.amountCents) {
          return json({ok: false, balanceConflict: true, error: '账户余额已变动，请重新打开编辑并核对余额'});
        }
        account.amountCents = cents;
      }
      account.name = edit.name;
      return json({id: account.id});
    },
  };
}

async function check(browser, {label, spend, amount, expected, conflict}) {
  const page = await browser.newPage({offline: true, viewport: {width: 390, height: 844}});
  page.setDefaultTimeout(4500);
  const errors = [];
  page.on('pageerror', error => errors.push(error.message));
  try {
    await page.addInitScript(installNative);
    await page.goto(index);
    await page.getByRole('button', {name: '资产', exact: true}).click();
    await page.getByRole('button', {name: '查看账户 合成钱包'}).click();
    await page.locator('#account-overflow').click();
    await page.locator('#sheet:not(.fluid-active):not(.fluid-pending) #account-edit-action').waitFor();
    await page.locator('#account-edit-action').click();
    const balance = page.locator('#account-amount');
    assert.equal(await balance.inputValue(), '100');
    if (spend) await page.evaluate(() => window.LedgerNative.postExpense());
    await page.locator('#account-name').fill('日常钱包');
    if (amount) await balance.fill(amount);
    await page.locator('#save-account').click();
    const state = await page.evaluate(() => window.LedgerNative);
    assert.equal(state.calls.length, 1);
    assert.equal(state.account.amountCents, expected, `实际余额 ${state.account.amountCents} 分，应为 ${expected} 分`);
    assert.equal(state.account.name, conflict ? '合成钱包' : '日常钱包');
    assert.deepEqual(state.expenses.map(row => row.amountCents), spend ? [2000] : []);
    assert.equal(state.calls[0].expectedAmountCents, 10000);
    assert.equal(state.calls[0].uid, state.account.uid);
    if (conflict) {
      const alert = page.locator('#account-amount-error');
      await alert.waitFor();
      assert.match(await alert.innerText(), /余额已变动.*重新打开/);
      assert.equal(await balance.inputValue(), amount);
      assert.equal(await page.locator('#account-name').inputValue(), '日常钱包');
      await page.locator('#sheet .sheet-heading button').click();
      await page.locator('#sheet').waitFor({state: 'hidden'});
      await page.locator('#account-calibrate').click();
      assert.equal(await balance.inputValue(), '80');
    } else {
      await page.locator('#sheet').waitFor({state: 'hidden'});
      assert.equal(await page.locator('#account-detail h1').innerText(), '日常钱包');
      assert.equal(await page.locator('.account-balance-line strong').innerText(), `¥ ${expected / 100}`);
    }
    assert.deepEqual(errors, []);
    console.log('通过', label);
  } catch (error) {
    console.error('失败', label, error.message, errors);
    process.exitCode = 1;
  } finally {
    await page.close();
  }
}

(async () => {
  const browser = await chromium.launch({executablePath: process.env.CHROME_PATH});
  try {
    await check(browser, {label: '支出后仅改名', spend: true, expected: 8000});
    await check(browser, {label: '支出后主动校准', spend: true, amount: '125', expected: 8000, conflict: true});
    await check(browser, {label: '正常校准', amount: '125.01', expected: 12501});
    await check(browser, {label: '等值格式变化', spend: true, amount: '100.00', expected: 8000});
  } finally {
    await browser.close();
  }
})();

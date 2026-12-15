'use strict';
require('./check-popup-isolation.cjs');
const assert = require('node:assert/strict');
const path = require('node:path');
const {pathToFileURL} = require('node:url');
const {chromium} = require(process.env.PLAYWRIGHT_MODULE || 'playwright');

async function check(browser, width, colorScheme, scale) {
  const page = await browser.newPage({offline: true, colorScheme, viewport: {width, height: 680}});
  const errors = [];
  page.on('pageerror', error => errors.push(error.message));
  await page.route(/^https?:/, route => {
    errors.push(route.request().url());
    return route.abort();
  });
  await page.addInitScript(() => {
    window.calls = [];
    window.LedgerNative = {
      snapshotFirst: () => JSON.stringify({ok: true, records: [], channels: {}, accounts: []}),
      remember() {},
    };
  });
  const webRoot = process.env.LEDGER_WEB_ROOT || path.resolve(__dirname, '../app/src/main/assets/web');
  await page.goto(pathToFileURL(path.join(webRoot, 'index.html')).href);
  await page.evaluate(scale => {
    go('settings');
    LedgerUI.event('fontScale', scale);
    // 记录入口触发的所有桥调用，包括未列入白名单的调用。
    Object.setPrototypeOf(window.LedgerNative, new Proxy({}, {
      get: (_, name) => (...args) => window.calls.push([name, ...args]),
    }));
    delete window.LedgerNative.snapshotFirst;
    delete window.LedgerNative.remember;
  }, scale);
  const settings = page.locator('#settings');
  const group = settings.getByRole('region', {name: '个性化'});
  assert.equal(await group.count(), 1, '我的应有个性化分组');
  assert.equal(await group.getByRole('heading', {name: '个性化'}).count(), 1);
  assert.equal(await group.getByText('Debug · 启动弹窗').count(), 0, 'Debug 应有独立入口');
  for (const [root, label, method] of [
    [group, '自动记账弹窗', 'openPopupEditor'],
    [settings, 'Debug · 启动弹窗', 'previewSavedPopup'],
  ]) {
    const button = root.getByRole('button', {name: label, exact: true});
    assert.equal(await button.count(), 1, label);
    await button.evaluate((element, scale) => {
      element.style.fontSize = `${14 * scale}px`;
      element.scrollIntoView({block: 'center'});
    }, scale);
    assert.ok(await button.evaluate(el => el.scrollWidth <= el.clientWidth + 1 && el.offsetHeight >= 48), label);
    await button.click({timeout: 3000});
    assert.deepEqual(await page.evaluate(() => window.calls.splice(0)), [[method]]);
    assert.ok(await settings.isVisible());
  }
  assert.deepEqual(errors, []);
  await page.close();
}

(async () => {
  const browser = await chromium.launch({headless: true, executablePath: process.env.CHROME_PATH});
  try {
    await check(browser, 406, 'light', 1);
    await check(browser, 320, 'dark', 1.6);
    console.log('拾账弹窗入口通过 · 亮色、窄屏深色大字 · 各一次无参调用');
  } finally {
    await browser.close();
  }
})().catch(error => { console.error(error); process.exitCode = 1; });

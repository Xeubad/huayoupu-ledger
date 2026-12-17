'use strict';
// PLAYWRIGHT_MODULE=.../playwright node scripts/check-entry-categories.cjs
// Real WebView assets and normal motion. Only the synchronous Android boundary is fake.
const assert = require('node:assert/strict');
const path = require('node:path');
const {pathToFileURL} = require('node:url');
const {channel} = require('node:diagnostics_channel');
const {chromium} = require(process.env.PLAYWRIGHT_MODULE || '../tools/ui-checks/node_modules/playwright');
const root = process.env.LEDGER_WEB_ROOT || path.resolve(__dirname, '../app/src/main/assets/web');
const extra = Array.from({length: 20}, (_, i) => `合成组${i + 1}`);
const rejection = '合成分类写入失败';

async function launchOfflineBrowser() {
  const executablePath = process.env.CHROMIUM_PATH || process.env.CHROME_PATH;
  const spawn = channel('tracing:child_process.spawn:start');
  function closeInheritedPipes({process: child}) {
    if (child.spawnfile !== executablePath || !child.spawnargs.includes('--remote-debugging-pipe')) return;
    // macOS 的 Chrome 后代进程可能继续持有输出管道，导致主进程退出后 Node 仍等待 close。
    child.once('exit', () => {
      child.stdout?.destroy();
      child.stderr?.destroy();
    });
  }
  const watch = process.platform === 'darwin' && executablePath;
  if (watch) spawn.subscribe(closeInheritedPipes);
  try {
    return await chromium.launch({headless: true, executablePath});
  } finally {
    if (watch) spawn.unsubscribe(closeInheritedPipes);
  }
}

function installNative({extra, fail, slash, failRefresh}) {
  const at = Date.now();
  const record = {id: 71, uid: 'fixture-71', expectedRev: '7', merchant: '合成商店', note: '旧备注', category: '交通',
    amountCents: 1800, direction: 'EXPENSE', occurredAt: at, state: 'POSTED', source: 'MANUAL',
    historyRevision: '1', hasScreenshot: false, hasMerchantIcon: false};
  const summary = {totals: {expense: 1800, income: 0, expenseCount: 1, incomeCount: 0},
    previous: {}, categories: [], days: []};
  const group = (name, custom = false) => ({name, custom, icon: 'tag', children: [], childOrder: []});
  // The bridge sends built-in children separately from custom ones. childOrder spans both.
  const food = {...group('餐饮'), children: ['三餐', '外卖', '夜宵'], childOrder: ['三餐', '茶点', '外卖', '夜宵']};
  const tops = [food, group('花艺', true), group('购物'), group('交通'), ...extra.map(n => group(n, true))];
  // The shorter custom prefix must not capture the built-in parent or its children.
  if (slash) tops.unshift(group('会员', true), {...group('会员/通讯'), icon: 'phone',
    children: ['视频会员', '购物会员', '话费', '宽带']});
  const custom = [{name: '茶点', parent: '餐饮'}, ...tops.filter(t => t.custom).map(t => ({name: t.name, parent: ''}))];
  const image = {...record, id: 72, uid: 'fixture-72', source: 'IMAGE', merchant: '合成超市', state: 'REVIEW'};
  const calls = {imports: 0, adds: [], saves: [], orders: [], failedSnapshots: 0};
  const disabled = ['购物', '餐饮/夜宵'];
  calls.disabled = [];
  let revision = 1;
  const json = data => JSON.stringify({ok: true, ...data});
  window.LedgerNative = {
    changeRecord(fields) { Object.assign(record, fields); revision++; },
    calls, remember() {}, importImage() { calls.imports++; },
    snapshotFirst(month) {
      // Fail only the first read after the native mutation has committed.
      if (failRefresh && revision > 1 && !calls.failedSnapshots) {
        calls.failedSnapshots++;
        return json({ok: false, error: '账本读取失败，请重试', dataRevision: String(revision)});
      }
      return json({month, records: [record], ledgerView: {hasMore: false, summary},
        dataRevision: String(revision), viewKey: `k${revision}`, channels: {ocr: {enabled: true, permitted: true}},
        accounts: [], bankOptions: [], recognitionTasks: [], automatic: {enabled: false, applications: []},
        captureHealth: {ready: true}, categoryTree: {expense: tops, income: [{...group('职业收入'), children: ['薪资', '公积金', '奖金']}]},
        customCategories: {expense: custom, income: []}, categoryDisabled: {expense: disabled, income: []},
        categoryIcons: {expense: {}, income: {}}, categoryNames: {expense: {}, income: {}}, categoryIconChoices: [],
        screenshotStorage: {}, visionAi: {}, cloudBackup: {}, merchantProfiles: [], monthlyBudgetCents: 0});
    },
    statistics: () => json({summary}), recordDetails: id => json({record: id === 72 ? image : record, history: [], rawText: ''}),
    accountDetails: () => json({accounts: [], bankOptions: []}), assets: () => json({accounts: [], totalCents: 0}),
    addCategory(name, direction, parent) {
      calls.adds.push({name, direction, parent});
      if (fail) return json({ok: false, error: fail});
      custom.push({name, parent});
      if (!parent) tops.push(group(name, true));
      revision++;
      return json({added: true});
    },
    setCategoryDisabled(direction, path, off) {
      calls.disabled.push({direction, path, off});
      if (off) disabled.push(path);
      else disabled.splice(disabled.indexOf(path), 1);
      revision++;
      return json({});
    },
    saveCategoryOrder(direction, parent, names) {
      calls.orders.push({direction, parent, names: JSON.parse(names)});
      const order = JSON.parse(names);
      if (parent) tops.find(t => t.name === parent).childOrder = order;
      else tops.sort((a,b) => order.indexOf(a.name) - order.indexOf(b.name));
      revision++;
      return json({});
    },
    save(raw) {
      const data = JSON.parse(raw);
      calls.saves.push(data);
      if (data.id === image.id) image.state = 'POSTED';
      return json({});
    },
  };
}

const button = (scope, name) => scope.getByRole('button', {name, exact: typeof name === 'string'});
const calls = page => page.evaluate(() => window.LedgerNative.calls);
const grid = page => page.locator('#category-grid');
const sheet = page => page.locator('#sheet');
const top = (page, name) => button(grid(page), name);
async function ready(page, selector) {
  await page.locator(selector).waitFor();
  await page.waitForFunction(s => {
    const el = document.querySelector(s);
    return el && !el._morph && !el.classList.contains('fluid-pending');
  }, selector);
}
async function manual(page) {
  await button(page, '添加记账').click();
  await ready(page, '#manual-panel');
  await top(page, '餐饮').waitFor();
}
async function detail(page) {
  await page.locator('#entries [data-record="71"]').click();
  await ready(page, '#record-panel');
  assert.equal(await page.locator('#merchant').inputValue(), '合成商店');
}
async function amount(page) {
  const pad = page.locator('#manual-panel [aria-label="金额数字键盘"]');
  if (!await pad.isVisible()) await page.locator('#manual-amount').click();
  for (const key of '23.5') await button(pad, key).click();
  assert.equal(await page.locator('#manual-amount').inputValue(), '23.5');
}
async function saveBill(page, isManual, category, edited = {}) {
  assert.deepEqual((await calls(page)).saves, [], '账单在明确提交前不应写入');
  await page.locator(isManual ? '#manual-form [type=submit]' : '#import-form [type=submit]').click();
  const {saves} = await calls(page);
  assert.equal(saves.length, 1);
  const expected = {id: isManual ? 0 : 71, direction: 'EXPENSE', category, amount: '23.5', ...edited};
  for (const [key, value] of Object.entries(expected)) assert.equal(saves[0][key], value, `保存字段 ${key}`);
}
const back = page => page.evaluate(() => LedgerUI.back());
const state = page => page.evaluate(() => LedgerUI.getState());
const event = (page, type, data) => page.evaluate(([t, d]) => LedgerUI.event(t, d), [type, data]);
async function keyboard(page) {
  await manual(page);
  const pad = page.locator('#manual .entry-keyboard');
  const save = page.locator('#manual-form [type=submit]');
  assert(await pad.isHidden(), '初入不应显示数字键盘');
  assert.equal((await calls(page)).imports, 0);
  assert(await save.isDisabled());
  assert(await page.locator('#manual-form').getByText(/请输入.*金额/).isVisible());
  await top(page, '餐饮').click();
  assert(await pad.isHidden());
  await button(grid(page), '仅选本级').click();
  assert(await pad.isVisible());
  await amount(page);
  assert(await save.isEnabled());
  assert(await back(page));
  assert(await pad.isHidden());
  assert.equal((await state(page)).manual.amount, '23.5');
  await top(page, '交通').click();
  assert(await pad.isVisible());
  await button(page.locator('#manual-type'), '收入').click();
  assert(await pad.isHidden());
  assert(await page.locator('#manual .entry-import').isHidden());
  await button(page.locator('#manual-type'), '支出').click();
  await page.locator('#manual-amount').click();
  assert(await pad.isVisible());
  await page.locator('#manual .back').click();
  assert(await pad.isHidden());
  await save.evaluate(b => { b.click(); b.click(); });
  assert.equal((await calls(page)).saves.length, 1);
}
async function screenshotReview(page) {
  await manual(page);
  await top(page, '餐饮').click();
  await button(grid(page), '三餐').click();
  await amount(page);
  await page.locator('#manual-note').fill('午餐');
  await page.locator('#manual-time').fill('2026-01-02T12:30');
  const original = await state(page);
  const verify = async () => {
    await ready(page, '#manual-panel');
    const current = await state(page);
    assert.deepEqual(current.manual, original.manual);
    assert.deepEqual(current.manualSelection, original.manualSelection);
    assert.equal(current.page, original.page);
    assert.equal(current.recordPanel, false);
    assert.deepEqual(current.draft, original.draft);
  };
  const pick = button(page.locator('#manual'), '导入账单截图');
  assert(await pick.isVisible(), '支出应有独立截图按钮');
  assert((await pick.boundingBox()).width > 240);
  await pick.click(); // 系统取消，无回调
  await verify();
  const start = async taskId => {
    await pick.click();
    await event(page, 'importStatus', {origin: 'image', working: true, taskId});
    await event(page, 'refresh');
    await verify();
  };
  await start(11);
  const result = (taskId, recordId = 72) => event(page, 'openRecord', {origin: 'image', taskId, recordId});
  await event(page, 'importError', {origin: 'image', taskId: 11, error: '合成识别失败'});
  await verify();
  await start(12);
  await result(11);
  await verify();
  await result(12, 71);
  await ready(page, '#record-panel');
  assert.equal((await calls(page)).saves.length, 0);
  assert(await page.locator('#import-form [type=submit]').isDisabled());
  assert(await page.locator('#delete-record').isHidden());
  await back(page);
  await verify();
  await start(18);
  await event(page, 'openRecord', {origin: 'image', taskId: 18, recordId: 72, duplicate: true});
  await ready(page, '#record-panel');
  assert(await page.locator('#import-form [type=submit]').isDisabled(), '重复命中待核原单只展示');
  assert(await page.locator('#merchant').isDisabled());
  await back(page);
  await verify();
  for (const id of [13, 14]) {
    await start(id);
    if (id === 13) {
      await event(page, 'restoreState', await state(page));
      await verify();
    }
    await result(id);
    await ready(page, '#record-panel');
    assert.equal(await page.locator('#merchant').inputValue(), '合成超市');
    assert.equal(await page.locator('#amount').inputValue(), '18');
    assert.equal(await page.locator('#category').getAttribute('data-value'), '交通');
    assert(await page.locator('#occurred-at').inputValue());
    assert.equal((await calls(page)).saves.length, 0);
    if (id === 13) await back(page);
    else {
      await page.locator('#merchant').fill('已核对');
      await result(id);
      assert.equal(await page.locator('#merchant').inputValue(), '已核对');
      await page.locator('#import-form [type=submit]').evaluate(b => { b.click(); b.click(); });
    }
    await verify();
  }
  assert.deepEqual((await calls(page)).saves.map(x => x.id), [72]);
  assert.equal((await calls(page)).imports, 6);
  await start(15);
  await page.locator('#manual-note').fill('后续操作');
  await result(15);
  assert((await state(page)).manualPanel);
  assert.equal((await state(page)).manual.note, '后续操作');
  await pick.click();
  await result(15);
  assert((await state(page)).manualPanel, '上一任务回调不得接管新选图');
  const task = {origin: 'share', taskId: 16};
  await event(page, 'importStatus', {...task, working: true});
  await event(page, 'preview', {...task, url: 'data:,'});
  await event(page, 'openRecord', {...task, recordId: 71, duplicate: true});
  assert((await state(page)).manualPanel);
  assert.equal((await state(page)).manual.note, '后续操作');
}
async function shareEdit(page, after) {
  const task = {origin: 'share', taskId: 21};
  const start = () => event(page, 'importStatus', {...task, working: true});
  if (after) {
    await start();
    assert.equal((await state(page)).page, 'import');
    await back(page);
  }
  await detail(page);
  await page.locator('#merchant').fill('保留编辑');
  await start();
  await event(page, 'preview', {...task, url: 'data:,'});
  await event(page, 'openRecord', {...task, recordId: 72});
  await event(page, 'importError', {...task, error: '迟到错误'});
  await event(page, 'importStatus', {working: true});
  await event(page, 'preview', {url: 'data:,'});
  assert.equal((await state(page)).draft.id, 71);
  assert.equal(await page.locator('#merchant').inputValue(), '保留编辑');
}
async function shareReview(page) {
  const task = {origin: 'share', taskId: 25};
  await event(page, 'importStatus', {...task, taskId: 24, working: true});
  await event(page, 'importStatus', {...task, working: true});
  await event(page, 'openRecord', {...task, taskId: 24, recordId: 71});
  await event(page, 'preview', {...task, url: 'data:,'});
  await event(page, 'openRecord', {...task, recordId: 72});
  await ready(page, '#record-panel');
  await page.locator('#merchant').fill('正常分享核对');
  await event(page, 'importStatus', {...task, working: true});
  await event(page, 'openRecord', {...task, recordId: 71});
  await event(page, 'importError', {...task, taskId: 24, error: '迟到错误'});
  assert.deepEqual((await calls(page)).saves, []);
  await page.locator('#import-form [type=submit]').click();
  const saves = (await calls(page)).saves;
  assert.deepEqual(saves.map(x => [x.id, x.shareTaskId, x.merchant]), [[72, 25, '正常分享核对']]);
}
async function shareManual(page) {
  const task = {origin: 'share', taskId: 26};
  await event(page, 'importStatus', {...task, working: true});
  await back(page);
  await manual(page);
  await page.locator('#manual-note').fill('识别期间新增手记');
  await event(page, 'preview', {...task, url: 'data:,'});
  await event(page, 'openRecord', {...task, recordId: 72});
  assert((await state(page)).manualPanel);
  assert.equal((await state(page)).manual.note, '识别期间新增手记');
}
async function duplicateImage(page, origin, recordId) {
  const task = {origin, taskId: 22};
  if (origin === 'share') await event(page, 'importStatus', {...task, working: true});
  await event(page, 'openRecord', {...task, recordId, duplicate: true});
  await ready(page, '#record-panel');
  assert(await page.locator('#merchant').isDisabled());
  assert(await page.locator('#delete-record').isHidden());
  await page.locator('#import-form').evaluate(form => form.requestSubmit());
  assert.deepEqual((await calls(page)).saves, []);
  await back(page);
  await page.locator('#record-panel').waitFor({state: 'hidden'});
  await event(page, 'openRecord', recordId);
  await ready(page, '#record-panel');
  assert(await page.locator('#merchant').isEnabled());
  assert(await page.locator('#import-form [type=submit]').isEnabled());
}
async function lateImage(page) {
  await manual(page);
  await page.locator('#manual .entry-import').click();
  const task = {origin: 'image', taskId: 17};
  await event(page, 'importStatus', {...task, working: true});
  await back(page);
  await page.locator('#manual-panel').waitFor({state: 'hidden'});
  await detail(page);
  await page.locator('#merchant').fill('后续编辑');
  await event(page, 'refresh');
  await event(page, 'openRecord', {...task, recordId: 72});
  assert.equal(await page.locator('#merchant').inputValue(), '后续编辑');
  assert.equal((await state(page)).draft.id, 71);
}
async function singlePage(page) {
  await manual(page);
  const selectors = ['#manual-amount', '#manual-note', '#manual-account', '#manual-date-label',
    '#category-grid', '#manual-form [type=submit]'];
  const audit = async (visible = true) => {
    assert.equal(await page.locator('#manual .entry-keyboard').isVisible(), visible);
    const hidden = [];
    for (const s of selectors) if (!await page.locator(`#manual-panel ${s}`).isVisible()) hidden.push(s);
    assert.deepEqual(hidden, [], '单页不可见的控件: ' + hidden.join(', '));
    const wide = await page.locator('html, body, #manual-panel, #manual, #manual-form, #category-grid, [aria-label="金额数字键盘"]').evaluateAll(nodes =>
      nodes.filter(n => n.scrollWidth > n.clientWidth + 1 || n.getBoundingClientRect().right > innerWidth + 1 || n.getBoundingClientRect().left < -1)
        .map(n => [n.id || n.tagName, n.clientWidth, n.scrollWidth]));
    assert.deepEqual(wide, [], '横向溢出 ' + JSON.stringify(wide));
  };
  await audit(false);
  await amount(page);
  await page.locator('#manual-note').fill('先填金额');
  const last = top(page, extra.at(-1));
  await last.click({trial: true}); // let Playwright scroll and verify the target is unobstructed
  assert(await last.evaluate(el => {
    let scrolled = false;
    for (let p = el.parentElement; p; p = p.parentElement) {
      if (p.scrollTop <= 0) continue;
      if (!/auto|scroll/.test(getComputedStyle(p).overflowY)) return false;
      scrolled = true;
    }
    return scrolled;
  }), '小屏末组必须能滚动到达');
  await last.click(); // check actual hit testing before returning to the first group
  await top(page, '餐饮').click();
  await audit();
  await button(grid(page), '茶点').click();
  await audit();
  assert.equal(await page.locator('#manual-amount').inputValue(), '23.5');
  await saveBill(page, true, '餐饮/茶点', {note: '先填金额'});
}
async function checkChoices(scope) {
  const choices = await scope.getByRole('button').evaluateAll(nodes => nodes
    .filter(n => !n.matches(':disabled,[aria-disabled=true]') && !n.innerText.includes('仅选本级'))
    .map(n => n.dataset.categoryParent || n.dataset.category || n.innerText.trim()));
  assert(!choices.some(t => /购物|夜宵/.test(t)), '封存分类仍可选: ' + choices.join(','));
  for (const names of [['餐饮', '花艺', '交通'], ['餐饮/三餐', '餐饮/茶点', '餐饮/外卖']]) {
    const found = choices.filter(path => names.includes(path));
    assert.deepEqual(found, names, `混排应为 ${names}，实际 ${found}`);
  }
}
async function expandFood(scope) {
  const food = button(scope, '餐饮');
  assert.equal(await food.getAttribute('aria-expanded'), 'false');
  await food.click();
  assert.equal(await food.getAttribute('aria-expanded'), 'true');
  await scope.getByRole('group', {name: '餐饮二级分类'}).waitFor();
}
async function choices(page, isManual) {
  if (isManual) {
    await manual(page);
    await top(page, '餐饮').click();
    await checkChoices(grid(page));
  } else {
    await detail(page);
    await page.locator('#category').click();
    await ready(page, '#sheet');
    await expandFood(sheet(page));
    await checkChoices(sheet(page));
  }
}
async function parentOnly(page) {
  await manual(page);
  await top(page, '餐饮').click();
  const parent = button(grid(page), /仅选本级/);
  assert.equal(await parent.count(), 1, '餐饮展开后应有仅选本级按钮');
  await button(grid(page), '外卖').click();
  if (!await parent.isVisible()) await top(page, '餐饮').click();
  await parent.click();
  await amount(page);
  await saveBill(page, true, '餐饮');
}

async function quickCreate(page, isManual, outcome, child, failRefresh = false) {
  const name = '合成新类', parent = child ? '餐饮' : '';
  const original = '交通', created = parent ? `${parent}/${name}` : name;
  const expected = outcome === '成功' ? created : original;
  const note = '未保存备注', merchant = '改名未提交';
  if (isManual) {
    await manual(page);
    await top(page, original).click();
    await amount(page);
    await page.locator('#manual-note').fill(note);
  } else {
    await detail(page);
    await page.locator('#merchant').fill(merchant);
    await page.locator('#amount').fill('23.5');
    await page.locator('#note').fill(note);
    await page.locator('#category').click();
    await ready(page, '#sheet');
  }
  const time = page.locator(isManual ? '#manual-time' : '#occurred-at');
  const initialTime = await time.inputValue();
  assert(initialTime, '编辑时间缺失');
  const scope = isManual ? page.locator('#manual-panel') : sheet(page);
  await expandFood(scope);
  assert.equal(await button(scope, original).getAttribute('aria-pressed'), 'true', '展开不应替换选择');
  const quick = button(scope, child ? '在餐饮下新增二级' : /新增分类/);
  assert.equal(await quick.count(), 1, '缺少独立快捷新建分类按钮');
  await quick.click();
  await ready(page, '#sheet');
  assert.equal(await page.locator('#category-manager').isVisible(), false, '快捷入口不应跳到管理列表');
  const input = page.locator('#new-category-name');
  const owner = page.locator('#new-category-parent');
  assert.equal(await owner.inputValue(), parent, '新建必须自动带对归属，不手选纠正');
  assert.equal(await owner.locator('option[value="购物"]').count(), 0, '封存一级不可作为归属');
  await input.fill(name);
  if (outcome !== '取消') await page.locator('#save-category').click();
  if (outcome === '失败') {
    await sheet(page).getByText(rejection, {exact: true}).waitFor();
    assert.equal(await input.inputValue(), name);
    assert.deepEqual((await calls(page)).saves, []);
  }
  if (outcome !== '成功') {
    await button(sheet(page), /^(取消|返回)$/).click();
    await input.waitFor({state: 'hidden'});
    // A detail editor may return to the original picker on cancel.
    if (!isManual && await sheet(page).locator('[data-category="交通"]').isVisible()) {
      await button(sheet(page), '关闭').click();
    }
  }
  await sheet(page).waitFor({state: 'hidden'});
  const expectedAdds = outcome === '取消' ? [] : [{name, direction: 'expense', parent}];
  const writes = await calls(page);
  assert.deepEqual(writes.adds, expectedAdds);
  assert.deepEqual(writes.saves, [], '新增分类不允许自动记账');
  if (failRefresh) {
    assert.equal(writes.failedSnapshots, 1, '未覆盖写入成功后快照失败');
    await page.getByRole('status').filter({hasText: /已创建.*待刷新.*无需重复添加/}).waitFor();
    assert.equal(await input.count(), 0, '不得留在可重复提交的创建表单');
  }
  assert.equal(await time.inputValue(), initialTime, '分类操作不可重置原编辑时间');
  assert.equal(await page.locator(isManual ? '#manual-note' : '#note').inputValue(), note);
  assert.equal(await page.locator(isManual ? '#manual-amount' : '#amount').inputValue(), '23.5');
  if (isManual) {
    const selected = grid(page).locator(`[data-category="${expected}"][aria-pressed="true"]`);
    assert(await selected.isVisible(), `未回填手动分类 ${expected}`);
  } else {
    assert.equal(await page.locator('#merchant').inputValue(), merchant);
    assert.equal(await page.locator('#category').getAttribute('data-value'), expected);
  }
  // No extra category click: the actual submitted draft must reflect success or rollback.
  await saveBill(page, isManual, expected, isManual ? {note} : {note, merchant});
  assert.deepEqual((await calls(page)).adds, expectedAdds, '明确保存账单也不得重复创建分类');
}

async function switchDirection(page, action) {
  await detail(page);
  const note = '切换前的未保存备注';
  await page.locator('#amount').fill('23.5');
  await page.locator('#note').fill(note);
  const assertPair = async (direction, category) => {
    assert.equal(await page.locator('#direction').getAttribute('data-value'), direction);
    assert.equal(await page.locator('#category').getAttribute('data-value'), category);
    assert.equal((await page.locator('#category').innerText()).trim(), category);
  };
  await assertPair('EXPENSE', '交通');
  await page.locator('#category').click();
  await ready(page, '#sheet');
  const picker = sheet(page);
  await button(picker, '收入').click();
  assert.equal(await button(picker, '收入').getAttribute('aria-pressed'), 'true');
  assert.equal(await button(picker, '交通').count(), 0);
  await assertPair('EXPENSE', '交通'); // only the sheet is previewing income
  const confirm = action === '确认';
  if (confirm) {
    await button(picker, '职业收入').click();
    await button(picker, '薪资').click();
  } else if (action === '新增后取消') {
    await button(picker, /新增分类/).click();
    await page.locator('#new-category-name').fill('待取消的收入分类');
    await page.locator('#category-editor-back').click();
  } else {
    await button(picker, '关闭').click();
  }
  await picker.waitFor({state: 'hidden'});
  const direction = confirm ? 'INCOME' : 'EXPENSE', category = confirm ? '职业收入/薪资' : '交通';
  await assertPair(direction, category);
  assert.deepEqual((await calls(page)).adds, []);
  await saveBill(page, false, category, {direction, note, merchant: '合成商店'});
}

async function slashParent(page, isManual, create) {
  const parent = '会员/通讯', name = create ? '合成流量包' : '话费', path = `${parent}/${name}`;
  if (isManual) {
    await manual(page);
    await amount(page);
  } else {
    await detail(page);
    await page.locator('#amount').fill('23.5');
    await page.locator('#category').click();
    await ready(page, '#sheet');
  }
  const scope = isManual ? page.locator('#manual-panel') : sheet(page);
  await button(scope, '会员').waitFor();
  await button(scope, parent).click();
  const children = scope.getByRole('group', {name: `${parent}二级分类`, exact: true});
  await button(children, '话费').waitFor();
  if (create) {
    await button(scope, `在${parent}下新增二级`).click();
    await ready(page, '#sheet');
    assert.equal(await page.locator('#new-category-parent').inputValue(), parent);
    await page.locator('#new-category-name').fill(name);
    await page.locator('#save-category').click();
  } else {
    await button(children, name).click();
  }
  await sheet(page).waitFor({state: 'hidden'});
  assert.deepEqual((await calls(page)).adds, create ? [{name, parent, direction: 'expense'}] : []);
  if (isManual) {
    assert.equal(await button(children, name).getAttribute('aria-pressed'), 'true');
    assert.equal(await button(scope, '会员').getAttribute('aria-pressed'), 'false');
  } else {
    assert.equal((await page.locator('#category').innerText()).trim(), path);
  }
  await saveBill(page, isManual, path);
}

async function manager(page, fromManual) {
  if (fromManual) await manual(page);
  else await button(page, '我的').click();
  await page.locator(fromManual ? '#manage-category' : '#category-management-entry').click();
  await ready(page, '#sheet');
  await page.locator('#category-manager #category-create').waitFor();
}
async function managerActions(page) {
  await manager(page, false);
  const list = page.locator('#category-manager');
  assert.equal(await list.locator('#category-bulk,#category-order-reset,#category-show-stored').count(), 0);
  assert.equal(await list.locator('.category-manager-row').getByRole('button', {name:/编辑|封存/}).count(), 0);
  const food = page.locator('[data-category-open="餐饮"]');
  const expand = page.locator('[data-category-expand="餐饮"]');
  await food.click();
  await page.getByText(/一级分类.*4 个子分类/).waitFor();
  await page.getByRole('switch', {name:'启用分类'}).click();
  await back(page);
  assert.deepEqual((await calls(page)).disabled, []);
  assert(await food.evaluate(el => el === document.activeElement));
  assert.equal(await expand.getAttribute('aria-expanded'), 'false');
  await expand.click();
  await page.locator('[data-category-open="餐饮/茶点"]').click();
  await page.getByText(/二级分类.*餐饮/).waitFor();
  await back(page);
  await page.locator('[data-category-child="餐饮"]').click();
  assert.equal(await page.locator('#new-category-parent').inputValue(), '餐饮');
  assert(await page.locator('#new-category-parent').isDisabled());
  await back(page);
  await list.locator('#category-create').click();
  assert.equal(await page.locator('#new-category-parent').inputValue(), '');
  await back(page);
  assert.deepEqual((await calls(page)).adds, []);
  await button(list, '收入').click();
  await list.locator('[data-category-open="职业收入"]').waitFor();
  await button(list, '支出').click();
  const stored = page.locator('#category-stored');
  assert.equal(await stored.getAttribute('aria-expanded'), 'false');
  await food.click();
  await page.getByRole('switch', {name:'启用分类'}).click();
  await button(sheet(page), '保存').click();
  await stored.click();
  await list.getByText(/因父级封存/).first().waitFor();
  await food.click();
  await page.getByRole('switch', {name:'启用分类'}).click();
  await button(sheet(page), '保存').click();
  assert.deepEqual((await calls(page)).disabled.map(x => x.off), [true, false]);
  await list.locator('[data-category-open="餐饮/夜宵"]').waitFor();
  await list.locator('[data-drag-path="餐饮/三餐"]').waitFor();
}
async function cancelSort(page) {
  await manager(page, false);
  await page.locator('[data-category-open="花艺"]').click();
  await button(sheet(page), '同级排序').click();
  await button(sheet(page), '上移花艺').click();
  await button(sheet(page), '取消').click();
  assert.equal(await page.locator('[data-drag-path]').first().getAttribute('data-drag-path'), '餐饮');
  assert.deepEqual((await calls(page)).orders, []);
}
async function drag(page, child, cancel, wrap) {
  await manager(page, false);
  await page.locator('[data-category-expand="餐饮"]').click();
  const list = page.locator('#category-manager');
  const paths = () => list.locator('[data-drag-path]').evaluateAll(rows => rows.map(r => r.dataset.dragPath));
  const before = await paths();
  const kids = ['三餐', '茶点', '外卖'].map(n => `餐饮/${n}`);
  assert.deepEqual(before, ['餐饮', ...kids, '花艺', '交通']);
  const from = child ? kids[0] : '餐饮';
  const to = child ? kids[wrap ? 2 : 1] : wrap ? '交通' : '花艺';
  const row = name => list.locator(`[data-drag-path="${name}"]`);
  const a = await row(from).boundingBox(), b = await row(to).boundingBox();
  assert(b.y >= a.y + a.height);
  for (const rect of [a, b]) assert(rect.y >= 0 && rect.y + rect.height <= page.viewportSize().height);
  await page.mouse.move(a.x + 25, a.y + a.height / 2);
  await page.mouse.down();
  try {
    await row(from).and(page.locator('.dragging')).waitFor();
    await page.mouse.move(b.x + 25, b.y + b.height / 2);
    const movedKids = wrap ? [kids[1], kids[2], kids[0]] : [kids[1], kids[0], kids[2]];
    const moved = child ? ['餐饮', ...movedKids, '花艺', '交通'] :
      wrap ? ['花艺', '交通', '餐饮', ...kids] : ['花艺', '餐饮', ...kids, '交通'];
    assert.deepEqual(await paths(), moved, '拖动必须真实换位，展开子树跟随父级所在行');
    assert.deepEqual((await calls(page)).orders, []);
    if (cancel) await row(from).dispatchEvent('pointercancel', {pointerId: 1, pointerType: 'mouse', bubbles: true});
  } finally { await page.mouse.up(); }
  assert.deepEqual((await calls(page)).orders, [], '未点完成不得持久化');
  if (cancel) {
    assert.deepEqual(await paths(), before);
  } else {
    const names = child ? (wrap ? ['茶点', '外卖', '三餐', '夜宵'] : ['茶点', '三餐', '外卖', '夜宵']) :
      (wrap ? ['花艺', '交通', '购物', '餐饮'] : ['花艺', '餐饮', '购物', '交通']);
    await button(list, '完成').click();
    assert.deepEqual((await calls(page)).orders, [{direction: 'expense', parent: child ? '餐饮' : '', names}]);
    await back(page);
    await sheet(page).waitFor({state:'hidden'});
    await page.locator('#category-management-entry').click();
    await ready(page, '#sheet');
    if (child) await page.locator('[data-category-expand="餐饮"]').click();
    const expected = names.filter(n => !['购物','夜宵'].includes(n));
    assert.deepEqual(child ? (await paths()).slice(1,4).map(n => n.split('/')[1]) : await paths(), expected);
  }
}

module.exports = {launchOfflineBrowser, manager, back, installNative, root, button, grid, manual, amount, detail, sheet, ready, state, event, calls};
if (require.main === module) (async () => {
  const browser = await launchOfflineBrowser();
  let total = 0, failed = 0;
  async function run(label, test, {small = false, fail = '', slash = false, failRefresh = false} = {}) {
    if (process.argv[2] && !new RegExp(process.argv[2]).test(label)) return;
    total++;
    const page = await browser.newPage({offline: true, viewport: small ? {width: 320, height: 568} : {width: 393, height: 852}});
    const errors = [];
    page.on('pageerror', e => errors.push(e.message));
    page.setDefaultTimeout(3000);
    try {
      await page.route(/^https?:/, route => route.abort());
      await page.addInitScript(installNative, {extra: small ? extra : [], fail, slash, failRefresh});
      await page.goto(pathToFileURL(path.join(root, 'index.html')).href);
      await test(page);
      assert.deepEqual(errors, []);
      console.log('PASS', label);
    } catch (e) {
      failed++;
      console.error('FAIL', label, e.message, e.actual === undefined ? '' : JSON.stringify(e.actual), errors.join('; '));
    } finally { await page.close(); }
  }
  try {
    await run('手记按需键盘、分层返回和单次保存', keyboard);
    await run('系统取消、失败、重复、待核撤销与确认保留午餐草稿', screenshotReview);
    await run('迟到的截图结果不接管其他详情', lateImage);
    await run('正常分享核对保存与终态重放', shareReview);
  await run('分享识别期间手记', shareManual);
  await run('分享前编辑', p => shareEdit(p, false));
    await run('分享后编辑', p => shareEdit(p, true));
    for (const origin of ['share', 'image']) for (const id of [71, 72]) {
      await run(`重复定位 ${origin} ${id}`, p => duplicateImage(p, origin, id));
    }
    for (const action of ['取消', '新增后取消', '确认']) {
      await run(`详情切换收入${action}，方向与分类一致`, p => switchDirection(p, action), {small: true});
    }
    for (const manual of [true, false]) {
      const source = manual ? '手动' : '详情';
      for (const create of [false, true]) {
        await run(`${source}会员/通讯${create ? '准确带父级新增' : '选择话费'}`,
          p => slashParent(p, manual, create), {slash: true, small: manual});
      }
      for (const child of [false, true]) {
        await run(`${source}新增${child ? '二' : '一'}级成功后快照失败，单次创建且不自动记账`,
          p => quickCreate(p, manual, '成功', child, true), {failRefresh: true, small: child});
      }
    }
    await run('320×568 单页金额先填、滚动、混排子类保存', singlePage, {small: true});
    await run('手动已有二级分类可保存', async page => {
      await manual(page);
      await top(page, '餐饮').click();
      await button(grid(page), '茶点').click();
      await amount(page);
      await saveBill(page, true, '餐饮/茶点');
    });
    await run('详情已有分类可修改并保存', async page => {
      await detail(page);
      await page.locator('#amount').fill('23.5');
      await page.locator('#category').click();
      await ready(page, '#sheet');
      await expandFood(sheet(page));
      await button(sheet(page), '茶点').click();
      await sheet(page).waitFor({state: 'hidden'});
      await saveBill(page, false, '餐饮/茶点', {merchant: '合成商店', note: '旧备注'});
    });
    await run('手动仅选本级', parentOnly);
    await run('320×568 详情仅选本级', async page => {
      await detail(page);
      await page.locator('#amount').fill('23.5');
      await page.locator('#category').click();
      await ready(page, '#sheet');
      await expandFood(sheet(page));
      await button(sheet(page), '仅选本级').click();
      await sheet(page).waitFor({state: 'hidden'});
      assert.equal(await page.locator('#category').getAttribute('data-value'), '餐饮');
      await saveBill(page, false, '餐饮', {merchant: '合成商店', note: '旧备注'});
    }, {small: true});
    for (const manual of [true, false]) {
      const source = manual ? '手动' : '详情';
      await run(`${source}混排与封存`, p => choices(p, manual));
      for (const child of [false, true]) for (const outcome of ['成功', '取消', '失败']) {
        await run(`${source}快捷新增${child ? '二' : '一'}级${outcome}`, p => quickCreate(p, manual, outcome, child),
          {small: child !== manual, fail: outcome === '失败' ? rejection : ''});
      }
    }
    await run('managerActions', managerActions, {small:true});
    await run('cancelSort', cancelSort);
    await run('手动管理入口', p => manager(p, true));
    await run('我的管理入口', p => manager(p, false));
    for (const child of [false, true]) for (const wrap of [false, true]) for (const cancel of [true, false]) {
      await run(`${child ? '二' : '一'}级${wrap ? '跨行' : '相邻'}${cancel ? '取消还原' : '封存锁位'}`,
        p => drag(p, child, cancel, wrap));
    }
  } finally { await browser.close(); }
  console.log(`${total - failed}/${total} PASS, ${failed} FAIL`);
  if (failed) process.exitCode = 1;
})().catch(e => { console.error(e); process.exitCode = 1; });

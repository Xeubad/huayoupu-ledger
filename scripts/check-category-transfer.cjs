'use strict';
// 本地页面、合成目录及同步桥，检查用户交互和桥上传递的计划边界。
const assert = require('node:assert/strict');
const path = require('node:path');
const {pathToFileURL} = require('node:url');
const {launchOfflineBrowser, root, installNative, manager, back, button, calls, sheet, manual, amount, state} = require('./check-entry-categories.cjs');

function plans(mode) {
  const bridge = window.LedgerNative;
  const snapshot = bridge.snapshotFirst;
  const {calls} = bridge;
  let draftChange;
  const aliases = {交通:'出行'};
  Object.assign(calls, {requests: [], applied: [], edits: [], legacy: 0});
  bridge.deleteCategory = () => { calls.legacy++; throw Error('禁止旧级联'); };
  bridge.editCategory = (...args) => {
    calls.edits.push(args);
    const [path,,name] = args;
    if (name) aliases[path] = name;
    return '{"ok":true}';
  };
  bridge.snapshotFirst = (...args) => {
    const data = JSON.parse(snapshot(...args));
    if (draftChange) {
      const other = item => item.name !== '花艺';
      data.categoryTree.expense = data.categoryTree.expense.filter(other);
      data.customCategories.expense = data.customCategories.expense.filter(other);
      if (draftChange.kind === 'DEMOTE') {
        data.customCategories.expense.push({name:'花艺',parent:draftChange.targetParent.path});
      } else if (draftChange.kind === 'RENAME') {
        data.customCategories.expense.push({name:draftChange.newName,parent:''});
      }
    }
    data.categoryTree.expense.push({name:'其他支出'}, {name:'园艺', custom:true, children:['盆栽']});
    data.customCategories.expense.push({name:'园艺',parent:''}, {name:'盆栽',parent:'园艺'});
    if (mode === 'ambiguous') {
      data.categoryTree.expense.find(item => item.name === '会员').children = ['通讯'];
      data.customCategories.expense.push({name:'通讯',parent:'会员'});
    }
    data.categoryDisabled.expense.push('园艺/盆栽');
    data.categoryTree.income.push({name:'餐饮'}, {name:'其他收益'});
    Object.assign(data.categoryNames.expense, aliases);
    data.categoryIconChoices = [{id:'bus', label:'公交'}];
    return JSON.stringify(data);
  };
  if (mode === 'missing') return;
  const rev = '9223372036854775806';
  function preview(kind, raw) {
    const request = JSON.parse(raw);
    calls.requests.push(request);
    const sourceKey = request.sourceKey || request.fromKey || request;
    const from = sourceKey.path;
    const leaf = from.split('/').pop();
    const to = request.newName || request.toKey?.path || (request.targetParent ? `${request.targetParent.path}/${leaf}` : leaf);
    const targetKey = kind === 'DELETE' ? null : {direction:mode === 'wrong' ? 'INCOME' : 'EXPENSE',path:to};
    const mapping = kind === 'DELETE' ? {} : {[from]:to};
    const data = {planId:'p1', kind, sourceKey, targetKey, mapping, countsByState:{}, references:{}, blockers:{}};
    if (kind === 'DELETE') {
      if (from === '园艺') data.blockers = {CHILDREN:1, REVIEW:2, TRASH:3, MERCHANT:4, CHANNEL:1};
    } else if (kind === 'BILLS') {
      data.items = [{path:from,count:1,amountCents:'-2380'}];
      if (request.includeChildren) data.items.push({path:'餐饮/茶点',count:1,amountCents:'-9007199254740993'});
      data.countsByState = {POSTED:mode === 'badCount' ? 99 : data.items.length};
    } else {
      if (from === '园艺' && mode !== 'partial') mapping['园艺/盆栽'] = `${to}/盆栽`;
      data.countsByState = {POSTED:3,REVIEW:1,TRASH:2};
      data.references = {MERCHANT:1,CHANNEL:2};
    }
    return JSON.stringify({ok:true,code:'OK',rev,data});
  }
  bridge.previewChange = raw => preview(JSON.parse(raw).kind, raw);
  bridge.previewBills = raw => preview('BILLS', raw);
  bridge.deleteBlockers = raw => preview('DELETE', raw);
  bridge.applyChange = raw => {
    calls.applied.push(JSON.parse(raw));
    if (mode.startsWith('draft')) draftChange = calls.requests.at(-1);
    return JSON.stringify(mode === 'stale' ? {ok:false,code:'STALE',error:'请重新预览',rev,data:{}} : {ok:true,code:'OK',rev,data:{}});
  };
}
const key = path => ({direction:'EXPENSE',path});
const click = (page, text) => button(sheet(page), text).click();
async function historicalAmbiguity(page) {
  const nodes = page.locator('[data-category-open="会员/通讯"]');
  await page.locator('[data-category-expand="会员"]').click();
  assert.equal(await nodes.count(), 2);
  assert.deepEqual(await nodes.evaluateAll(items => items.map(el => el.disabled)), [true, true]);
  assert.equal(await page.locator('[data-drag-path="会员/通讯"], [data-category-child="会员/通讯"]').count(), 0);
  await page.locator('[data-category-expand="会员/通讯"]').click();
  assert.equal(await page.locator('[data-category-open="会员/通讯/话费"]').count(), 1);
  assert.equal(await page.locator('[data-drag-path="会员/通讯/话费"]').count(), 0);
  await open(page, '交通');
  await click(page, '迁移账单');
  assert.equal(await page.locator('#category-target option[value="会员/通讯"]').count(), 0);
}
async function open(page, name) {
  if (name === '餐饮/茶点') await page.locator('[data-category-expand="餐饮"]').click();
  await page.locator(`[data-category-open="${name}"]`).click();
}
async function once(page) {
  await page.locator('#category-confirm').evaluate(el => { el.click(); el.click(); });
  assert.deepEqual((await calls(page)).applied, [{planId:'p1',expectedRev:'9223372036854775806'}]);
}
async function manualDraft(page, mode) {
  await back(page);
  await sheet(page).waitFor({state:'hidden'});
  await manual(page);
  await button(page.locator('#category-grid'),'花艺').click();
  await amount(page);
  await page.locator('#manual-note').fill('插花');
  const save = page.locator('#manual-form [type=submit]');
  await page.evaluate(() => {
    const submit = LedgerNative.save;
    LedgerNative.save = raw => {
      LedgerNative.save = submit;
      LedgerNative.calls.saves.push(JSON.parse(raw));
      return '{"ok":false}';
    };
  });
  await save.click();
  const original = (await state(page)).manual.operation;
  assert.ok(original.opId && original.payload);
  assert.deepEqual(original.choice, key('花艺'));
  const cached = mode === 'draftCached';
  const deleting = mode === 'draftDelete';
  const explicit = mode === 'draft' || cached;
  if (!explicit && !deleting) {
    const restored = await state(page);
    const choice = {draftWrongPath:key('交通'), draftWrongDirection:{direction:'INCOME',path:'花艺'}}[mode];
    restored.manual.operation = {...original, choice};
    await page.evaluate(data => LedgerUI.event('restoreState',data), restored);
  }
  const direction = type => page.locator(`#manual-type [data-type="${type}"]`).click();
  if (cached) await direction('income');
  await page.locator('#manage-category').click();
  if (cached) await page.locator('#category-manager [data-kind="expense"]').click();
  await open(page,'花艺');
  const path = cached ? '会员/通讯/花艺' : '花材';
  if (deleting) {
    await click(page,'删除分类');
    await click(page,'确认删除');
  } else {
    if (cached) {
      await click(page,'转为子分类');
      await page.locator('#category-target').selectOption('会员/通讯');
    } else {
      await click(page,'修改名称');
      await page.locator('#new-category-name').fill('花材');
      await click(page,'预览变更');
      await click(page,'取消');
      assert.deepEqual((await calls(page)).applied, []);
      assert.equal(await page.locator('#new-category-name').inputValue(), '花材');
    }
    await click(page,'预览变更');
    await click(page,'确认变更');
    await page.locator(`[data-category-open="${path}"]`).waitFor();
  }
  await back(page);
  await sheet(page).waitFor({state:'hidden'});
  if (cached) {
    const away = (await state(page)).manual;
    assert.equal(away.type,'income');
    assert.equal(away.categories.expense,path);
    assert.deepEqual(away.operation,{});
    await direction('expense');
  }
  const draft = (await state(page)).manual;
  if (deleting) assert.notEqual(draft.category,'花艺');
  else assert.equal(draft.category, path);
  assert.equal(draft.amount, '23.5');
  assert.equal(draft.note, '插花');
  assert.equal((await calls(page)).applied.length, 1);
  assert.equal((await calls(page)).saves.length, 1);
  await save.click();
  const saved = (await calls(page)).saves[1];
  assert.equal(saved.category,draft.category);
  assert.ok(saved.opId && saved.opId !== original.opId);
  if (explicit) {
    assert.equal(saved.intent?.origin,'MANUAL');
    assert.deepEqual(saved.intent.key,key(path));
    assert.equal(saved.intent.opId,saved.opId);
  } else assert.equal(saved.intent,undefined);
  assert.deepEqual(draft.operation,explicit ? {choice:key(path)} : {});
}
async function slashAlias(page) {
  const path = '会员/通讯';
  for (const [before,after] of [[path,'通信'],['通信',path]]) {
    const row = page.locator(`[data-category-open="${path}"]`);
    assert.equal((await row.innerText()).trim(),before);
    await open(page,path);
    await click(page,'修改名称');
    const field = page.locator('#new-category-name');
    for (const invalid of ['会员/通信','会员／通讯']) {
      await field.fill(invalid);
      await click(page,'保存');
      assert.match(await page.locator('#category-error').innerText(),/斜杠/);
    }
    await field.fill(after);
    await click(page,'保存');
    assert.deepEqual((await calls(page)).edits.at(-1),[path,'expense',after,'']);
    assert.equal((await row.innerText()).trim(),after);
  }
  assert.equal((await calls(page)).edits.length,2);
  await open(page,'交通');
  await click(page,'修改名称');
  await page.locator('#new-category-name').fill(path);
  await click(page,'保存');
  assert.match(await page.locator('#category-error').innerText(),/斜杠/);
  assert.equal((await calls(page)).edits.length,2);
}
async function iconOnly(page) {
  await open(page,'花艺');
  await click(page,'修改图标');
  await click(page,'公交');
  await click(page,'取消');
  assert.deepEqual((await calls(page)).edits, []);
  await click(page,'修改图标');
  await click(page,'公交');
  await click(page,'保存');
  assert.deepEqual((await calls(page)).edits, [['花艺','expense','','bus']]);
  assert.deepEqual((await calls(page)).requests, []);
}
async function separateControls(page) {
  const child = page.locator('[data-category-child="餐饮"]');
  const isDistinct = await child.evaluate(el => getComputedStyle(el).backgroundColor !==
    getComputedStyle(el.parentElement.querySelector('[data-category-open]')).backgroundColor);
  assert(isDistinct, '子分类入口需要独立底色');
  await child.click();
  await page.locator('#new-category-name').fill('夜宵');
  await click(page,'保存');
  assert.deepEqual((await calls(page)).adds, []);
  await page.locator('#new-category-name').fill('点心');
  await click(page,'保存');
  await page.locator('[data-category-open="餐饮/点心"]').waitFor();
  assert.deepEqual((await calls(page)).adds, [{direction:'expense',name:'点心',parent:'餐饮'}]);
  await open(page,'花艺');
  assert(await page.locator('#category-delete').evaluate(el => getComputedStyle(el).color !==
    getComputedStyle(document.getElementById('category-bills')).color), '删除需要独立警示色');
}
async function missingBridge(page) {
  await open(page,'花艺');
  await click(page,'删除分类');
  await page.locator('#category-error:not(:empty)').waitFor();
  await click(page,'迁移账单');
  await page.locator('#category-target').selectOption('交通');
  await click(page,'预览迁移');
  await page.locator('#category-error:not(:empty)').waitFor();
  assert.equal(await page.locator('#category-confirm').count(), 0);
  assert.deepEqual((await calls(page)).applied, []);
}
async function touchSort(page) {
  const session = await page.context().newCDPSession(page);
  const rect = async name => page.locator(`[data-category-open="${name}"]`).boundingBox();
  const point = box => ({x:box.x + 20, y:box.y + box.height / 2});
  const from = point(await rect('会员')), to = point(await rect('会员/通讯'));
  const touch = (type, ...touchPoints) => session.send('Input.dispatchTouchEvent',{type,touchPoints});
  await touch('touchStart',from);
  await page.locator('.dragging').waitFor();
  await touch('touchMove',to);
  await touch('touchEnd');
  assert.deepEqual((await calls(page)).orders, []);
  await click(page,'完成');
  assert.deepEqual((await calls(page)).orders[0].names.slice(0,2), ['会员/通讯','会员']);
}
async function directOnly(page, mode) {
  await open(page,'餐饮');
  await click(page,'迁移账单');
  const target = page.locator('#category-target');
  for (const name of ['购物','餐饮','园艺/盆栽','职业收入']) assert.equal(await target.locator(`option[value="${name}"]`).count(), 0);
  await target.selectOption('交通');
  await click(page,'预览迁移');
  const direct = {fromKey:key('餐饮'),toKey:key('交通'),fromDate:null,throughDate:null,includeChildren:false,states:['POSTED']};
  assert.deepEqual((await calls(page)).requests, [direct]);
  if (mode) {
    assert.equal(await page.locator('#category-confirm:enabled').count(), 0);
    await page.locator('#category-error:not(:empty)').waitFor();
    return;
  }
  assert.match(await sheet(page).innerText(), /23\.80/);
  await back(page);
  await page.locator('#category-children').check();
  await page.locator('#category-period').selectOption('range');
  await page.locator('#category-from').fill('2026-12-14');
  await page.locator('#category-through').fill('2026-12-13');
  await click(page,'预览迁移');
  assert.equal((await calls(page)).requests.length, 1);
  await page.locator('#category-through').fill('2026-12-15');
  await click(page,'预览迁移');
  assert.deepEqual((await calls(page)).requests[1], {...direct,fromDate:'2026-12-14',throughDate:'2026-12-15',includeChildren:true});
  assert.match((await sheet(page).innerText()).replaceAll(',',''), /90071992547409\.93/);
  assert.deepEqual((await calls(page)).applied, []);
  await once(page);
}
async function archivedChildBlocksDelete(page) {
  await open(page,'园艺');
  assert.equal(await button(sheet(page),'转为子分类').count(), 0);
  await click(page,'删除分类');
  assert.deepEqual((await calls(page)).requests, [key('园艺')]);
  const text = await sheet(page).innerText();
  for (const name of ['子分类','待核','回收站','商户','默认']) assert(text.includes(name), text);
  assert.equal(await page.locator('#category-confirm:enabled').count(), 0);
  await back(page);
  await back(page);
  await open(page,'花艺');
  await click(page,'删除分类');
  await once(page);
}
async function rename(page, mode) {
  await open(page,'园艺');
  await click(page,'修改名称');
  await page.locator('#new-category-name').fill('出行');
  await click(page,'预览变更');
  assert.deepEqual((await calls(page)).requests, []);
  await page.locator('#new-category-name').fill('种植');
  await click(page,'预览变更');
  if (mode === 'missing' || mode === 'partial') {
    await page.locator('#category-error:not(:empty)').waitFor();
    assert.equal(await page.locator('#category-confirm:enabled').count(), 0);
    return;
  }
  assert.deepEqual((await calls(page)).requests, [{kind:'RENAME',sourceKey:key('园艺'),newName:'种植'}]);
  const text = await sheet(page).innerText();
  for (const value of ['园艺/盆栽','种植/盆栽','待核','回收站','商户','默认']) assert(text.includes(value), text);
  await once(page);
  if (mode === 'stale') {
    await page.getByText(/请重新预览/).first().waitFor();
    assert.equal(await page.locator('#category-confirm:enabled').count(), 0);
  }
}
async function rejectThirdLevel(page) {
  for (const name of ['会员/通讯','其他支出']) {
    await open(page,name);
    assert.equal(await sheet(page).getByRole('button',{name:/转为子分类|升为一级分类|更换父级|删除分类/}).count(), 0);
    if (name === '其他支出') assert(await sheet(page).getByRole('switch').isDisabled());
    await back(page);
  }
  await open(page,'交通');
  await click(page,'修改名称');
  await page.locator('#new-category-name').fill('通勤');
  await click(page,'保存');
  assert.deepEqual((await calls(page)).edits, [['交通','expense','通勤','']]);
  assert.deepEqual((await calls(page)).requests, []);
}
async function changeLevel(page, kind) {
  const path = kind === 'DEMOTE' ? '花艺' : '餐饮/茶点';
  await open(page,path);
  await click(page,{DEMOTE:'转为子分类',PROMOTE:'升为一级分类',REPARENT:'更换父级'}[kind]);
  if (kind !== 'PROMOTE') {
    const target = page.locator('#category-target');
    for (const value of ['购物','餐饮/三餐',path,'职业收入']) assert.equal(await target.locator(`option[value="${value}"]`).count(), 0);
    await target.selectOption('会员/通讯');
    await click(page,'预览变更');
  }
  assert.deepEqual((await calls(page)).requests, [{kind,sourceKey:key(path),targetParent:kind === 'PROMOTE' ? null : key('会员/通讯')}]);
  await once(page);
}
(async () => {
  const browser = await launchOfflineBrowser();
  let failures = 0;
  async function run(test, mode = '') {
    const label = `${test.name} ${mode}`;
    if (process.argv[2] && !new RegExp(process.argv[2]).test(label)) return;
    const page = await browser.newPage({offline:true,hasTouch:true,viewport:{width:320,height:568},colorScheme:'dark'});
    const errors = [];
    page.on('pageerror', e => errors.push(e.message));
    page.setDefaultTimeout(2500);
    try {
      await page.route(/^https?:/, r => r.abort());
      await page.addInitScript(installNative,{extra:[],slash:true});
      await page.goto(pathToFileURL(path.join(root,'index.html')).href);
      await page.evaluate(plans, mode);
      await page.evaluate(() => LedgerUI.event('refresh'));
      await manager(page,false);
      const fits = () => page.locator('#category-manager, .cat-scroll').evaluateAll(elements =>
        elements.every(el => el.clientWidth >= el.scrollWidth && el.getBoundingClientRect().bottom <= innerHeight + 1));
      assert(await fits(), '窄屏列表溢出');
      await test(page,mode);
      assert(await fits(), '窄屏操作页溢出');
      const log = await calls(page);
      assert.equal(log.legacy,0);
      assert.equal(log.saves.length,test === manualDraft ? 2 : 0);
      assert.deepEqual(errors,[]);
      console.log('PASS', label);
    } catch (error) {
      failures++;
      console.error('FAIL', label, error.message, errors);
    } finally { await page.close(); }
  }
  try {
    await run(separateControls);
    for (const mode of ['draft','draftCached','draftDelete','draftImplicit','draftWrongPath','draftWrongDirection']) await run(manualDraft,mode);
    await run(slashAlias);
    await run(historicalAmbiguity,'ambiguous');
    await run(iconOnly);
    await run(missingBridge,'missing');
    await run(touchSort);
    for (const mode of ['', 'wrong', 'badCount']) await run(directOnly,mode);
    await run(archivedChildBlocksDelete);
    for (const mode of ['', 'missing','partial','stale']) await run(rename,mode);
    await run(rejectThirdLevel);
    for (const kind of ['DEMOTE','PROMOTE','REPARENT']) await run(changeLevel,kind);
  } finally { await browser.close(); }
  if (failures) process.exitCode = 1;
})().catch(e => { console.error(e); process.exitCode = 1; });

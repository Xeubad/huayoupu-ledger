'use strict';
const assert = require('node:assert/strict');
const path = require('node:path');
const {pathToFileURL} = require('node:url');
const {chromium} = require(process.env.PLAYWRIGHT_MODULE || '../tools/ui-checks/node_modules/playwright');

async function main() {
  const browser = await chromium.launch({executablePath: process.env.CHROME_PATH, headless:true});
  try {
    const page = await browser.newPage({offline:true,viewport:{width:320,height:568},colorScheme:'dark'});
    page.setDefaultTimeout(4000);
    const keys = ['1','2'].map(n => 'a'.repeat(31) + n + 'b'.repeat(32));
    await page.addInitScript(keys => {
      const branch = {key:'east',name:'合成茶坊东店',direction:'EXPENSE',mode:'AUTO',path:'购物'};
      const profiles = [branch,{key:'tea',name:'合成茶坊',direction:'EXPENSE',mode:'SET',path:'餐饮'},
        ...keys.map(key => ({key,name:'',keyOnly:true,direction:'EXPENSE',mode:'SET',path:'餐饮'})),
        {key:'income',name:'异向商户',direction:'INCOME',mode:'SET',path:'工资'}];
      let rev = 1;
      window.LedgerNative = {
        calls:[],remember(){},
        snapshotFirst(month){return JSON.stringify({ok:true,month,viewKey:String(rev),dataRevision:String(rev),
          accounts:[],records:[],channels:{},merchantRev:String(rev),merchantProfiles:profiles})},
        merchantAction(raw){
          const input = JSON.parse(raw);
          this.calls.push(input);
          if (input.action === 'FORGET') {
            const index = profiles.findIndex(p => p.key === input.key && p.direction === input.direction);
            if (index < 0 || !input.confirmed) return '{"ok":false}';
            const [removed] = profiles.splice(index,1);
            return JSON.stringify({ok:true,rev:String(++rev),data:removed});
          }
          const linked = input.action === 'LINK';
          Object.assign(branch,linked ? {brandKey:'tea',brandName:'合成茶坊',source:'BRAND',path:'餐饮'} :
            {brandKey:'',brandName:'',source:'auto',path:'购物'});
          return JSON.stringify({ok:true,rev:String(++rev),data:branch});
        }
      };
    },keys);
    await page.goto(pathToFileURL(path.resolve(__dirname,'../app/src/main/assets/web/index.html')).href);
    await page.getByRole('button',{name:'我的',exact:true}).click();
    await page.locator('#merchant-profiles-entry').click();
    const row = page.locator('[data-profile-key="east"]');
    await row.waitFor();
    const unnamed = keys.map(key => page.locator(`[data-profile-key="${key}"]`));
    const names = await Promise.all(unnamed.map(item => item.locator('b').innerText()));
    assert.notEqual(names[0],names[1],'首尾相同的无名商户必须可区分');
    for (const [i,item] of unnamed.entries()) {
      assert.match(names[i],/无名商户.*[a-f0-9]{4}/);
      assert(names[i].length < 30);
      assert.match(await item.innerText(),/支出.*餐饮/);
      assert(await item.locator('b').evaluate(el => el.scrollWidth <= el.clientWidth));
      assert.deepEqual(await item.locator('button,select').allTextContents(),['忘记']);
      await item.getByText('忘记',{exact:true}).click();
      const prompt = await item.locator('.merchant-detail').innerText();
      assert(prompt.includes(names[i]) && prompt.includes('支出') && !prompt.includes(names[1-i]));
      await item.getByText('取消',{exact:true}).click();
      assert.equal(await page.evaluate(()=>LedgerNative.calls.length),0);
    }
    const link = row.locator('[data-action=LINK]');
    assert.equal(await link.count(),1);
    for (const button of ['取消','确认关联']) {
      await link.click();
      const brands = row.locator('select[aria-label="选择品牌"]');
      assert.deepEqual(await brands.locator('option').evaluateAll(items => items.map(o => o.value)),['','tea']);
      await brands.selectOption('tea');
      const prompt = await row.locator('.merchant-detail').innerText();
      assert.match(prompt,/合成茶坊东店.*合成茶坊.*支出.*门店.*优先/);
      assert.equal(await page.evaluate(()=>LedgerNative.calls.length),0);
      await row.getByText(button,{exact:true}).click();
    }
    assert.match(await row.innerText(),/餐饮.*品牌.*合成茶坊/);
    await row.locator('[data-action=UNLINK]').click();
    assert.equal(await page.evaluate(()=>LedgerNative.calls.length),1);
    await row.getByText('确认解除',{exact:true}).click();
    assert.match(await row.innerText(),/购物.*自动/);
    const calls = await page.evaluate(()=>LedgerNative.calls);
    assert.deepEqual(calls.map(c=>[c.action,c.expectedRev]),[['LINK','1'],['UNLINK','2']]);
    assert(calls.every(c=>c.key==='east' && c.brandKey==='tea' && c.direction==='EXPENSE' && c.confirmed===true && c.opId));
    console.log('PASS 关联预览、取消、显式确认、品牌来源、异向隔离和解除');
    await unnamed[1].getByText('忘记',{exact:true}).click();
    await unnamed[1].getByText('确认忘记',{exact:true}).click();
    const after = await page.evaluate(()=>LedgerNative.calls);
    assert.equal(after.length,3);
    const {opId,...payload} = after[2];
    assert(opId && !calls.some(c => c.opId === opId));
    assert.deepEqual(payload,{action:'FORGET',key:keys[1],direction:'EXPENSE',expectedRev:'3',confirmed:true});
    assert.equal(await unnamed[1].count(),0);
    assert.equal(await unnamed[0].count(),1);
    console.log('PASS 同向同分类无名商户短键、候选隔离、取消与精确忘记第二条');
  } finally {await browser.close()}
}
main().catch(error=>{console.error(error);process.exitCode=1});

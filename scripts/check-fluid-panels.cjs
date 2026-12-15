'use strict';
// Synthetic browser-only data; no device financial data is read or changed.
const assert=require('node:assert/strict'),path=require('node:path');
const {chromium}=require(process.env.PLAYWRIGHT_MODULE||'playwright');
const webRoot=path.resolve(process.env.FLUID_WEB_ROOT||path.join(__dirname,'../app/src/main/assets/web'));
const origin='https://appassets.androidplatform.net';
(async()=>{
 const browser=await chromium.launch({headless:true,...(process.env.CHROME_PATH?{executablePath:process.env.CHROME_PATH}:{})});
 try{
  for(const viewport of [{width:320,height:640},{width:393,height:852},{width:740,height:393}])for(const reducedMotion of ['no-preference','reduce']){
   const page=await browser.newPage({viewport,reducedMotion,offline:true}),errors=[];page.on('pageerror',e=>errors.push(e.message));
   // 与 WebView 一样从同一来源提供本地资源和截图，遵守页面的 img-src 'self'。
   await page.route(`${origin}/web/**`,route=>{
    const asset=new URL(route.request().url()).pathname.slice('/web/'.length);
    return route.fulfill({path:path.join(webRoot,asset)});
   });
   await page.route(`${origin}/record-history/1/1.jpg`,route=>route.fulfill({
    contentType:'image/svg+xml',body:'<svg xmlns="http://www.w3.org/2000/svg" width="240" height="320"><text x="20" y="60">合成商户 12.34</text></svg>'
   }));
   await page.goto(`${origin}/web/index.html`);
   await page.evaluate(()=>{
    document.body.classList.add('native-app');refresh=()=>render();
    bankOptions=[{kind:'bank_icbc',label:'工商银行',icon:'banks/icbc.png'}];
    accounts=[{id:1,uid:'test-bank',kind:'bank_icbc',name:'测试银行卡',amountCents:10000,type:'ASSET'}];
    records=[{id:1,state:'POSTED',source:'OCR',amountCents:1234,occurredAt:Date.now(),direction:'EXPENSE',merchant:'合成商户',category:'餐饮',
     history:[{sequence:1,hasScreenshot:true,screenshotUrl:'/record-history/1/1.jpg',kind:'payment',at:Date.now()}]}];
    render();go('assets');
   });
   const ime=await page.evaluate(async()=>{
    showSheet('合成面板','<input id="ime-probe">',{panel:true});
    await new Promise(requestAnimationFrame);
    $('sheet-handle').dispatchEvent(new KeyboardEvent('keydown',{key:'Enter',bubbles:true}));
    const moving=!!$('sheet')._morph;
    $('ime-probe').focus();
    const height=innerHeight-140;
    Object.defineProperty(visualViewport,'height',{configurable:true,value:height});
    visualViewport.dispatchEvent(new Event('resize'));
    await new Promise(requestAnimationFrame);
    const bounds=$('sheet').getBoundingClientRect();
    delete visualViewport.height;visualViewport.dispatchEvent(new Event('resize'));
    closeSheet(false);
    return {moving,top:bounds.top,bottom:bounds.bottom,height};
   });
   assert(!ime.moving&&ime.top>=-1&&Math.abs(ime.bottom-ime.height)<2,`面板操作应接管入场并适应软键盘 ${JSON.stringify(ime)}`);
   await page.locator('#add-account').click();
   if(reducedMotion==='no-preference'){
    await page.evaluate(async()=>{await new Promise(requestAnimationFrame);const panel=$('sheet');[panel._morph,panel._shape,...(panel._contentAnimations||[])].filter(Boolean).forEach(a=>{a.pause();a.currentTime=a.effect.getTiming().duration*.35})});
    assert.equal(await page.locator('#sheet-content').evaluate(e=>Number(getComputedStyle(e).opacity)),0,'Account fields must not show clipped text before the surface has expanded');
    await page.evaluate(()=>$('sheet')._morph.finish());
   }
   const bank=page.getByRole('group',{name:'账户类别'}).getByRole('button',{name:'银行卡'});
   assert(await page.locator('#account-bank-field').isHidden());
   await bank.click();
   assert.equal(await page.locator('#account-kind').inputValue(),'bank');
   assert.equal(await page.locator('#account-form [data-account-kind].selected').textContent(),'银行卡');
   assert(await page.locator('#account-bank').isVisible());
   assert(await page.locator('#account-type').isVisible());
   assert.equal(await page.locator('#account-name').inputValue(),'工商银行');
   // 在高屏也通过真实表单交互产生溢出，避免只检查短表单的初始位置。
   await page.locator('#account-amount').fill('1.234');
   await page.locator('#account-amount').press('Tab');
   assert(await page.locator('#account-amount-error').isVisible());
   await page.locator('.account-advanced summary').click();
   assert(await page.locator('#account-description').isVisible());
   const close=await page.evaluate(()=>{const body=$('sheet-content');body.scrollTop=body.scrollHeight;$('sheet').scrollTop=$('sheet').scrollHeight;const r=$('sheet').querySelector('.sheet-heading button').getBoundingClientRect();return {top:r.top,bottom:r.bottom,height:innerHeight,scroll:body.scrollTop,scrollHeight:body.scrollHeight,clientHeight:body.clientHeight}});
   assert(close.top>=0&&close.bottom>close.top&&close.bottom<=close.height,`Bank editor close must remain visible after scrolling: ${JSON.stringify(close)}`);
   assert(close.scroll>0&&Math.abs(close.scrollHeight-close.clientHeight-close.scroll)<=1,`Bank form must scroll to the bottom: ${JSON.stringify(close)}`);
   await page.locator('#sheet .sheet-heading button').click();await page.waitForFunction(()=>!document.querySelector('#sheet').open);
   await page.locator('[data-account="1"]').click();
   await page.getByRole('button',{name:'账户操作'}).click();
   await page.getByRole('button',{name:'编辑账户'}).click();
   assert.equal(await page.locator('#sheet-title').textContent(),'编辑账户');
   assert.equal(await page.locator('#account-name').inputValue(),'测试银行卡');
   assert.equal(await page.locator('#account-bank').inputValue(),'bank_icbc');
   await page.evaluate(()=>window.LedgerUI.back());await page.waitForFunction(()=>!document.querySelector('#sheet').open);
   await page.evaluate(()=>go('ledger'));
   await page.locator('#ledger .balance').click();await page.waitForTimeout(460);
   assert.match(await page.locator('#sheet-title').textContent(),/每日支出/);
   await page.evaluate(()=>window.LedgerUI.back());await page.waitForFunction(()=>!document.querySelector('#sheet').open);
   await page.locator('[data-record="1"]').click();
   if(reducedMotion==='no-preference'){
    const geometry=await page.evaluate(()=>{const s=$('record-panel')._surface;return s?{first:s.getBoundingClientRect().toJSON(),frames:$('record-panel')._shape.effect.getKeyframes()}:null});
    assert(geometry&&Number.parseFloat(geometry.frames[0].height)<Number.parseFloat(geometry.frames.at(-1).height),'Bill details must expand their surface bounds from the row');
    assert.notEqual(geometry.frames[0].borderRadius,geometry.frames.at(-1).borderRadius,'Morph must interpolate corner radius');
   }
   await page.waitForTimeout(460);
   await page.locator('#record-original').click();await page.waitForTimeout(460);
   assert.match(await page.locator('#sheet-title').textContent(),/付款截图.*1 \/ 1/);
   const image=page.locator('#capture-pages .capture-full');
   assert(await image.isVisible());
   await image.evaluate(img=>img.decode());
   await page.evaluate(()=>window.LedgerUI.back());await page.waitForFunction(()=>!document.querySelector('#sheet').open);
   assert(await page.locator('#record-panel').isVisible(),'Closing a screenshot returns to its bill');
   await page.locator('#record-close').click();await page.waitForFunction(()=>document.querySelector('#record-panel').hidden);
   await page.evaluate(()=>go('stats'));await page.locator('[data-stats-tab="structure"]').click();
   await page.locator('[data-ranking-category="餐饮"]').click();await page.waitForTimeout(460);
   assert.match(await page.locator('#sheet-title').textContent(),/餐饮/);
   await page.evaluate(()=>window.LedgerUI.back());await page.waitForFunction(()=>!document.querySelector('#sheet').open);
   await page.evaluate(()=>go('settings'));await page.locator('#settings-help').click();
   await page.waitForFunction(()=>!document.querySelector('#sheet').classList.contains('fluid-pending'));
   assert.equal(await page.locator('#sheet').evaluate(e=>getComputedStyle(e).boxShadow),'none','The modal backdrop must not be compounded by a dialog shadow');
   if(await page.locator('#sheet .fluid-surface').count())assert.equal(await page.locator('#sheet .fluid-surface').evaluate(e=>getComputedStyle(e).boxShadow),'none','The moving surface must not add a second shadow');
   assert(await page.locator('#sheet-content').evaluate(e=>e.clientHeight>100),'Help text must remain visible');
   await page.waitForTimeout(460);assert(await page.locator('#sheet').isVisible());
   await page.evaluate(()=>window.LedgerUI.back());await page.waitForFunction(()=>!document.querySelector('#sheet').open);
   // Reversing an in-flight sheet must preserve the rendered frame and leave no surface.
   await page.evaluate(()=>{settingsHelp();closeSheet();showDataTools()});await page.waitForTimeout(470);
   assert.equal(await page.locator('#sheet-title').textContent(),'账单与备份');
   await page.evaluate(()=>closeSheet());await page.waitForFunction(()=>!document.querySelector('#sheet').open);
   assert.equal(await page.locator('.fluid-surface').count(),0,'Closing must release all temporary surfaces');
   await page.evaluate(()=>go('ledger'));await page.locator('#ledger [aria-label="添加记账"]').click();
   if(reducedMotion==='no-preference'){
    await page.evaluate(()=>{const panel=$('manual-panel');[panel._morph,panel._shape,panel._fade,...(panel._contentAnimations||[])].filter(Boolean).forEach(a=>{a.pause();a.currentTime=a.effect.getTiming().duration*.35})});
    assert.equal(await page.locator('#manual-panel .fluid-surface').evaluate(e=>getComputedStyle(e).boxShadow),'none','The manual-entry surface must not add a dark halo over the backdrop');
    assert.equal(await page.locator('.manual-panel-content').evaluate(e=>Number(getComputedStyle(e).opacity)),0,'Manual entry content must appear after its surface expands');
    await page.evaluate(()=>$('manual-panel')._morph.finish());
   }
   await page.waitForTimeout(460);
   assert(await page.locator('#manual-shade').evaluate(e=>{const r=e.getBoundingClientRect();return r.width>=innerWidth-1&&r.height>=innerHeight-1}),'The manual-entry shade must cover the viewport');
   assert(await page.locator('#manual-panel').isVisible(),'Plus must expand to a manual-entry panel');
   const keypad=page.locator('#manual-panel [aria-label="金额数字键盘"]');
   assert(await keypad.isHidden());
   await page.locator('#manual-amount').click();
   for(const key of '38.60')await keypad.getByRole('button',{name:key,exact:true}).click();
   await page.locator('#manual-note').fill('旋转前输入');
   await page.evaluate(()=>{const state=getState();go('assets');restoreState(state)});
   await page.waitForTimeout(460);
   assert(await page.locator('#manual-panel').isVisible(),'Restoring Activity state must restore the manual-entry panel');
   assert(await keypad.isHidden(),'恢复后键盘应收起');
   assert.equal(await page.locator('#manual-amount').inputValue(),'38.60','Restoring a manual panel must preserve the typed amount');
   assert.equal(await page.locator('#manual-note').inputValue(),'旋转前输入','Restoring a manual panel must preserve the typed note');
   await page.evaluate(()=>window.LedgerUI.back());await page.waitForFunction(()=>document.querySelector('#manual-panel').hidden);
   assert.deepEqual(errors,[]);console.log(`PASS ${viewport.width}x${viewport.height} ${reducedMotion}: bank close/edit, summary, bill/image, category, help/backup reversal, manual restoration/back`);await page.close();
  }
 }finally{await browser.close()}
})().catch(e=>{console.error(e);process.exitCode=1});

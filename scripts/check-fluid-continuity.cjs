'use strict';
const assert=require('node:assert/strict'),path=require('node:path'),{pathToFileURL}=require('node:url');
const {chromium}=require(process.env.PLAYWRIGHT_MODULE||'playwright');
(async()=>{
 const browser=await chromium.launch({headless:true,...(process.env.CHROME_PATH?{executablePath:process.env.CHROME_PATH}:{})});
 try{for(const viewport of [{width:320,height:640},{width:393,height:852},{width:740,height:393}]){
  const page=await browser.newPage({viewport,offline:true}),errors=[];page.on('pageerror',e=>errors.push(e.message));
  await page.goto(pathToFileURL(path.resolve(process.env.FLUID_WEB_ROOT||path.join(__dirname,'../app/src/main/assets/web'),'index.html')).href);
  await page.evaluate(()=>{document.body.classList.add('native-app');refresh=()=>render();records=[{id:1,state:'POSTED',source:'OCR',amountCents:1234,occurredAt:Date.now(),direction:'EXPENSE',merchant:'合成商户',category:'餐饮'}];render();go('settings')});
  const pending=await page.evaluate(()=>{
   settingsHelp();
   const shade=getComputedStyle($('sheet'),'::backdrop');
   return {opacity:Number(shade.opacity),filter:shade.backdropFilter};
  });
  assert.equal(pending.opacity,0,'Before the first measured morph frame the modal must not flash a fully dimmed backdrop');
  // 在同一帧取样并反转，避免两次跨进程调用之间动画已经结束。
  const frame=await page.waitForFunction(()=>{
   const panel=$('sheet'),shade=getComputedStyle(panel,'::backdrop');
   const before=Number(shade.opacity);
   if(!(before>0&&before<.95))return false;
   const filter=shade.backdropFilter,transition=shade.transitionProperty;
   closeSheet();
   const closing=getComputedStyle(panel,'::backdrop');
   return {before,after:Number(closing.opacity),filter,closingFilter:closing.backdropFilter,transition,closingTransition:closing.transitionProperty};
  });
  const reverse=await frame.jsonValue();
  assert(reverse.before>0&&reverse.before<.95,'Test must interrupt a partially dimmed entrance');
  assert(Math.abs(reverse.before-reverse.after)<.025,`Reversing a sheet must preserve the backdrop frame: ${JSON.stringify(reverse)}`);
  for(const filter of [pending.filter,reverse.filter,reverse.closingFilter]){
   assert.equal(filter,'blur(5px)','The frosted backdrop must keep its fixed blur throughout reversal');
  }
  assert.deepEqual([reverse.transition,reverse.closingTransition],['opacity','opacity'],'Only backdrop opacity may transition');
  await page.waitForFunction(()=>!document.querySelector('#sheet').open);
  for(const kind of ['sheet','record','manual']){
   const result=await page.evaluate(async(kind)=>{
    const panel=kind==='sheet'?$('sheet'):$(kind+'-panel');
    if(kind==='sheet')settingsHelp();else if(kind==='record'){go('ledger');openRecord(1)}else beginManual();
    await new Promise(requestAnimationFrame);
    panel.getAnimations({subtree:true}).forEach(a=>{a.pause();a.currentTime=a.effect.getTiming().duration*(kind==='manual'?.72:.38)});
    const surface=panel._surface;
    const child=panel.querySelector(kind==='sheet'?'.sheet-heading':'.'+kind+'-panel-content');
    const value={rootOpacity:Number(getComputedStyle(panel).opacity),surfaceOpacity:surface?Number(getComputedStyle(surface).opacity):0,contentOpacity:Number(getComputedStyle(child).opacity)};
    FluidMotion.stop(panel);if(kind==='sheet')closeSheet(false);else if(kind==='record')closeRecordPanel(false);else closeManual(false);
    return value;
   },kind);
   assert.equal(result.rootOpacity,1,`${kind}: the shared surface must stay opaque while only contents fade`);
   assert.equal(result.surfaceOpacity,1,`${kind}: moving white surface must not expose the underlying page`);
   assert(result.contentOpacity>0&&result.contentOpacity<1,`${kind}: content should still fade during the morph`);
  }
  const reopened=await page.evaluate(()=>{
   const panel=$('manual-panel');
   beginManual();FluidMotion.stop(panel);closeManual();
   for(const animation of [panel._morph,panel._shape,panel._fade,...panel._contentAnimations]){
    animation.pause();animation.currentTime=animation.effect.getTiming().duration*.18;
   }
   const frame=()=>[panel._surface.getBoundingClientRect().width,Number(getComputedStyle(panel.firstElementChild).opacity),Number(getComputedStyle($('manual-shade')).opacity)];
   const before=frame();beginManual();const after=frame();closeManual(false);
   return {before,after};
  });
  assert(reopened.before.every((value,i)=>Math.abs(value-reopened.after[i])<.04),`重新打开应续接退出帧 ${JSON.stringify(reopened)}`);
  assert(await page.evaluate(()=>{
   window.LedgerNative={reportReduceMotion:()=>true};
   window.dispatchEvent(new Event('pageshow'));
   beginManual();const immediate=!$('manual-panel')._morph;closeManual();
   const hidden=$('manual-panel').hidden;
   delete window.LedgerNative;window.dispatchEvent(new Event('pageshow'));
   return immediate&&hidden;
  }),'仅系统关动画时也应直达终态');
  await page.evaluate(()=>{
   beginManual();closeManual();
   $('manual-panel')._morph.pause();
  });
  await page.emulateMedia({reducedMotion:'reduce'});
  await page.evaluate(()=>new Promise(resolve=>requestAnimationFrame(()=>requestAnimationFrame(resolve))));
  assert(await page.evaluate(()=>$('manual-panel').hidden&&!$('manual-panel')._morph&&!document.querySelector('.fluid-surface')),'中途切换减动效应立即完成返回');
  assert(await page.evaluate(()=>{
   settingsHelp();const sheet=$('sheet');
   const visible=getComputedStyle(sheet).visibility==='visible'&&Number(getComputedStyle(sheet,'::backdrop').opacity)===1;
   closeSheet();return visible&&!sheet.open;
  }),'减动效应同步呈现并关闭面板');
  assert.deepEqual(errors,[]);console.log(`PASS ${viewport.width}x${viewport.height}: backdrop reversal, opaque shared surfaces, fading contents`);await page.close();
 }}finally{await browser.close()}
})().catch(e=>{console.error(e);process.exitCode=1});

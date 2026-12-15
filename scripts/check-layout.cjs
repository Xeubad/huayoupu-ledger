'use strict';
// Layout regression guard: nothing that carries text may be clipped away.
//
// Born from a real defect: the empty account picker collapsed its scroll frame to
// one row's own height, so the hint line under it was sliced in half. Nothing in
// the suite would have caught that, because every fixture had content. This walks
// the empty state and a populated state across three viewports, opens every sheet
// and panel, and fails on any element whose box is cut by an ancestor or whose
// text overflows a non-scrolling clipped container.
// Local browser fixtures only. No Android data or external services are used.
const assert=require('node:assert/strict'),path=require('node:path'),{pathToFileURL}=require('node:url');
const {chromium}=require(process.env.PLAYWRIGHT_MODULE||'playwright');

// Runs in the page: returns the clipped offenders under `root`.
const DETECT=root=>{
 root=root||document.body;
 const label=element=>{
  if(!element||element.nodeType!==1)return '?';
  let name=element.tagName.toLowerCase();
  if(element.id)name+='#'+element.id;
  if(element.className&&typeof element.className==='string')name+='.'+element.className.trim().split(/\s+/).slice(0,2).join('.');
  return name;
 };
 const offenders=[];
 const sawText=element=>{
  if(!element||element.nodeType!==1)return false;
  if(element.closest('.sr-only,[aria-hidden="true"]'))return false;
  return /^(input|textarea|select|option)$/i.test(element.tagName)?false:!element.closest('[hidden]');
 };
 for(const element of root.querySelectorAll('*')){
  const style=getComputedStyle(element);
  if(style.display==='none'||style.visibility==='hidden'||style.position==='fixed')continue;
  if(!sawText(element))continue;
  const clamped=style.webkitLineClamp&&style.webkitLineClamp!=='none';
  // A box pushed past a clipping ancestor is invisible no matter what its text says.
  let clipper=element.parentElement;
  while(clipper&&clipper!==root.parentElement){
   const clipperStyle=getComputedStyle(clipper);
   if(/hidden|clip/.test(clipperStyle.overflowX)||/hidden|clip/.test(clipperStyle.overflowY))break;
   clipper=clipper.parentElement;
  }
  // Content that sits past a scrolling ancestor is reachable by scrolling, so it is
  // not "hidden". Only a non-scrolling clip counts as losing content. This matters for
  // panels whose list is taller than the screen on purpose (the category grid).
  let scrollable=false;
  for(let node=element.parentElement;node&&node!==clipper;node=node.parentElement){
   const s=getComputedStyle(node);
   if(/auto|scroll/.test(s.overflowY)&&node.scrollHeight-node.clientHeight>1){scrollable=true;break}
   if(/auto|scroll/.test(s.overflowX)&&node.scrollWidth-node.clientWidth>1){scrollable=true;break}
  }
  if(clipper&&clipper!==document.documentElement&&!scrollable){
   const box=element.getBoundingClientRect(),clip=clipper.getBoundingClientRect();
   const out=Math.max(0,box.bottom-clip.bottom,clip.top-box.top);
   if(out>2&&box.height)offenders.push({kind:'outside',element:label(element),container:label(clipper),out:Math.round(out),text:(element.textContent||'').trim().slice(0,28)});
  }
  if(clamped)continue;
  const scrolls=/auto|scroll/.test(style.overflowY)&&element.scrollHeight-element.clientHeight>1;
  if(/hidden|clip/.test(style.overflowY)&&element.scrollHeight-element.clientHeight>1&&!scrolls){
   offenders.push({kind:'vertical',element:label(element),out:element.scrollHeight-element.clientHeight,text:(element.textContent||'').trim().slice(0,28)});
  }
  const ellipsis=style.textOverflow==='ellipsis';
  if(/hidden|clip/.test(style.overflowX)&&element.scrollWidth-element.clientWidth>1&&style.whiteSpace==='nowrap'&&!ellipsis){
   offenders.push({kind:'horizontal',element:label(element),out:element.scrollWidth-element.clientWidth,text:(element.textContent||'').trim().slice(0,28)});
  }
 }
 return offenders;
};

// Native bridge fixture. `rows` empty reproduces a brand-new ledger; a positive
// count reproduces the first screen after a few invoices.
const plant=count=>{
 const at=Date.now(),month=new Date(at).toISOString().slice(0,7);
 const all=Array.from({length:count},(_,i)=>({
  id:count-i,uid:'fixture-'+i,merchant:'合成商户'+i,category:'餐饮',amountCents:1500+i*10,direction:'EXPENSE',
  occurredAt:at-i*60000,state:'POSTED',source:'MANUAL',note:i%5?'':'一条足够长的备注用来撑高这一行的高度',historyRevision:'0',hasScreenshot:false,
 }));
 const page=(from,size)=>{const slice=all.slice(from,from+size);return {records:slice,ledgerView:{hasMore:from+size<all.length,nextCursor:slice.length?{occurredAt:slice.at(-1).occurredAt,id:slice.at(-1).id}:null,summary:{totals:{expense:all.length*1500,income:0,expenseCount:all.length,incomeCount:0},previous:{},categories:[],days:[]}}};
 };
 const base={ok:true,channels:{ocr:{enabled:true,permitted:true}},accounts:[],bankOptions:[],recognitionTasks:[],automatic:{enabled:false,applications:[]},captureHealth:{ready:true,shakeReady:true,shakeStatus:'ready',shakeMessage:'摇一摇运行中',lastSuccessfulAt:at},automationRunning:true,month,
  // 记账面板的分类宫格来自 categoryTree；缺了它抽屉是空的，下面点分类那一步就没得点。
  categoryTree:{expense:[{name:'餐饮',icon:'utensils',children:['三餐','外卖']},{name:'交通',icon:'bus',children:['公交地铁']},{name:'购物',icon:'bag-shopping',children:[]}],income:[{name:'职业收入',icon:'briefcase',children:['薪资']}]},
  categoryNames:{expense:{'餐饮':'餐饮'},income:{}},categoryIcons:{expense:{},income:{}},categoryIconChoices:[],customCategories:{expense:[],income:[]},categoryDisabled:{expense:[],income:[]},screenshotStorage:{},visionAi:{},cloudBackup:{},merchantProfiles:[],monthlyBudgetCents:0};
 window.LedgerNative={
  snapshotFirst(){return JSON.stringify({...base,month,...page(0,60),dataRevision:'1',viewKey:'k1'})},
  recordPage(month_,query,direction,beforeAt,beforeId){const from=all.findIndex(r=>r.id===beforeId);return JSON.stringify({ok:true,...page(Math.max(0,from+1),60),dataRevision:'1'})},
  statistics(){return JSON.stringify({ok:true,summary:{totals:{expense:all.length*1500,income:0,expenseCount:all.length,incomeCount:0},previous:{},categories:[],days:[]}})},
  recordDetails(id){return JSON.stringify({ok:true,record:all.find(r=>r.id===id),rawText:'',history:[]})},
  accountDetails(){return JSON.stringify({ok:true,accounts:[],bankOptions:[]})},
  assets(){return JSON.stringify({ok:true,accounts:[],totalCents:0})},
  remember(){},setChannel(){},revokeChannel(){},privacy(){},privacyFrom(){},
 };
};

(async()=>{
 const browser=await chromium.launch({headless:true,...(process.env.CHROME_PATH?{executablePath:process.env.CHROME_PATH}:{})});
 const webRoot=process.env.LEDGER_WEB_ROOT||path.resolve(__dirname,'../app/src/main/assets/web');
 try{
  for(const viewport of [{width:406,height:849},{width:360,height:740},{width:320,height:640}]){
   for(const count of [0,120]){
    const page=await browser.newPage({viewport,offline:true}),errors=[];
    page.on('pageerror',error=>errors.push(error.message));
    await page.route(/^https?:/,route=>route.abort());
    await page.addInitScript(plant,count);
    await page.goto(pathToFileURL(path.join(webRoot,'index.html')).href);
    const where=`${viewport.width}x${viewport.height} rows=${count}`;
    const audit=async label=>{
     const offenders=await page.evaluate(DETECT);
     assert.deepEqual(offenders,[],`${where} ${label}: clipped content ${JSON.stringify(offenders)}`);
    };
    for(const screen of ['ledger','import','settings','stats','assets']){
     await page.evaluate(id=>go(id),screen);
     await page.waitForTimeout(120);
     await audit(screen);
    }
    // Sheets and panels are where content outgrows its box, so they are measured open.
    await page.evaluate(()=>beginManual());
    await page.waitForFunction(()=>!document.querySelector('#manual-panel')._morph);
    await audit('manual');
    // One form, not two stages. A small viewport may scroll vertically; the whole
    // keypad need not fit at once, but every key must be reachable without panning.
    const panel=page.locator('#manual-panel'),grid=panel.locator('#category-grid');
    const pad=panel.locator('.entry-keyboard'),amount=panel.locator('#manual-amount');
    const key=name=>(name==='保存'?panel:pad).getByRole('button',{name,exact:true});
    const onePage=async label=>{
     for(const control of [amount,panel.locator('#manual-note'),grid,pad,key('保存')]){
      assert(await control.isVisible(),`${where} ${label}: hidden ${control}`);
     }
     const wide=await page.locator('html, body, #manual-panel, #manual-panel .manual-panel-content, #manual, #manual-form, #category-grid, #manual-panel .entry-keyboard').evaluateAll(nodes=>
      nodes.filter(n=>{
       const r=n.getBoundingClientRect();
       return n.scrollWidth>n.clientWidth+1||r.left < -1||r.right>innerWidth+1;
      }).map(n=>[n.id||n.className||n.tagName,n.clientWidth,n.scrollWidth]));
     assert.deepEqual(wide,[],`${where} ${label}: horizontal overflow ${JSON.stringify(wide)}`);
    };
    const reachable=async control=>{
     // Trial clicks perform normal scrolling, enabled and hit-target checks without
     // submitting the fixture. Reject scrollIntoView rescue through overflow:hidden.
     await control.scrollIntoViewIfNeeded({timeout:3000});
     await control.click({trial:true,timeout:3000});
     const visible=await control.evaluate(el=>{
      const r=el.getBoundingClientRect();
      if(r.top < -1||r.bottom>innerHeight+1||r.left < -1||r.right>innerWidth+1)return false;
      for(let p=el.parentElement;p;p=p.parentElement){
       const style=getComputedStyle(p),box=p.getBoundingClientRect();
       if(Math.abs(p.scrollLeft)>1||(/hidden|clip/.test(style.overflowY)&&p.scrollTop>1))return false;
       if(style.overflowY!=='visible'&&(r.top<box.top-1||r.bottom>box.bottom+1))return false;
      }
      return true;
     });
     assert(visible,`${where}: clipped or unreachable ${control}`);
    };
    assert(await pad.isHidden());
    assert(await key('保存').isDisabled());
    await amount.click();
    await onePage('before category');
    await reachable(key('8'));
    await key('8').click();
    assert.equal(await amount.inputValue(),'8',`${where}: keypad must work before selection`);
    const shopping=grid.getByRole('button',{name:'购物',exact:true});
    await reachable(shopping);
    await shopping.click();
    assert.equal(await shopping.getAttribute('aria-pressed'),'true',`${where}: category click did not select 购物`);
    await page.waitForTimeout(260);
    await audit('manual amount');
    await onePage('after category');
    const saveBox=await key('保存').boundingBox(),padBox=await pad.boundingBox();
    assert(saveBox.y+saveBox.height<=padBox.y+1&&saveBox.y>=0&&padBox.y+padBox.height<=viewport.height+1,where);
    assert.equal(await amount.inputValue(),'8',`${where}: category reset amount`);
    for(const name of [...'1234567890','00','.','删除一位','保存'])await reachable(key(name));
    await key('2').click();
    assert.equal(await amount.inputValue(),'82',`${where}: keypad stopped responding after selection`);
    await page.evaluate(()=>closeManual(false));

    await page.evaluate(()=>AccountExperience.choose('选择支出账户','',()=>{},true,'不关联账户'));
    await page.waitForFunction(()=>!document.querySelector('#sheet')._morph);
    await audit('account picker');
    // Regression: the empty hint used to be sliced by a 23px frame around 49px of content.
    const picker=await page.evaluate(()=>{
     const frame=document.querySelector('#sheet .ui-scroll'),copy=document.querySelector('#sheet .account-picker .sheet-copy');
     if(!frame||!copy)return {skip:true};
     const frameBox=frame.getBoundingClientRect(),copyBox=copy.getBoundingClientRect();
     return {frame:Math.round(frameBox.height),content:Math.round(frame.scrollHeight),cut:Math.round(copyBox.bottom-frameBox.bottom)};
    });
    if(!picker.skip)assert(picker.cut<=1,`${where} account picker: hint overflows its frame by ${picker.cut}px (frame ${picker.frame}, content ${picker.content})`);
    await page.evaluate(()=>closeSheet(false));

    await page.evaluate(()=>privacy());
    await page.waitForFunction(()=>!document.querySelector('#sheet')._morph);
    await audit('privacy sheet');
    assert.deepEqual(errors,[],`${where}: page errors ${JSON.stringify(errors)}`);
    await page.close();
   }
  }
 }finally{await browser.close()}
 console.log('check-layout: no clipped content in empty or populated states');
})().catch(error=>{console.error(error);process.exitCode=1});

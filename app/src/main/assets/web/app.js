'use strict';
const $=id=>document.getElementById(id);
const native=window.LedgerNative;
// Android 11 may ship an older WebView that supports grid gap but not flex gap.
const gapProbe=document.createElement('div');gapProbe.style.cssText='display:flex;flex-direction:column;row-gap:1px;position:absolute;visibility:hidden';gapProbe.innerHTML='<div style="height:1px"></div><div style="height:1px"></div>';document.body.append(gapProbe);document.body.classList.toggle('no-flex-gap',gapProbe.scrollHeight!==3);gapProbe.remove();
let query='',searching=false;
let ledgerView=null,viewKey='',viewLimit=60,searchTimer,undoTimer;
let dataRevision='',loadedScope='',loadingPage=false,editorBaseline=null,recordReturnControl=null;
let listStampValue='',reconciling=false,hiddenRenderToken=null;
const listScope=()=>JSON.stringify([month,query,filter]);
let recognitionTasks=[],recordPanelOpen=false,recordPanelClosing=false,recordAnchor=null,recordHome=null;
let ledgerTouchActive=false,ledgerRenderPending=false;
let lastControl=null,lastControlAt=0,sheetAnchor=null,sheetClosing=false,manualOpen=false,manualClosing=false,manualHome=null,manualAnchor=null,manualReturnControl=null;
function controlBounds(control){if(!control?.getBoundingClientRect)return null;const r=control.getBoundingClientRect();return {left:r.left,top:r.top,width:r.width,height:r.height,radius:parseFloat(getComputedStyle(control).borderTopLeftRadius)||Math.min(r.width,r.height)/2}}
function clickOrigin(){return Date.now()-lastControlAt<1200?controlBounds(lastControl):null}
function nativeOrigin(control){const r=controlBounds(control);if(!r)return '{}';const left=Math.max(0,r.left),top=Math.max(0,r.top),width=Math.max(0,Math.min(innerWidth,r.left+r.width)-left),height=Math.max(0,Math.min(innerHeight,r.top+r.height)-top);return JSON.stringify({left,top,width,height,radius:Math.min(r.radius,width/2,height/2),viewportWidth:innerWidth})}
document.addEventListener('click',e=>{const control=e.target.closest('button,[role="button"]');if(control){lastControl=control;lastControlAt=Date.now()}},true);
let automatic={enabled:false,applications:[]},screenshotStorage={},captureHealth={enabled:false,ready:false};
/* 系统流程类开关（无障碍授权、确认弹窗）不抢先翻面，只标记处理中，等快照回来说明结果。 */
let updateInfo=null,settingsPending=null,settingsPendingTimer=null,settingsRefreshTimer=null;
let records=[],channels={},accounts=[],bankOptions=[],customCategories={expense:[],income:[]},categoryIcons={},automationRunning=false,filter='expense',page='ledger',month=localMonth(Date.now()),draft=null,working=false,importError='',previewUrl='',timer;
const captureName=r=>r.captureMode==='page'||['page_auto','wechat_auto','payment_auto'].some(origin=>String(r.origin||'').startsWith(origin))||/^(page_auto|wechat_auto|payment_auto)/.test(String(r.diagnostic?.trigger||''))?'自动记账':sourceNames[r.source];
const sourceNames={OCR:'摇一摇',IMAGE:'图片导入',SMS:'自动 · 短信',NOTIFICATION:'自动 · 通知',MANUAL:'手动'};
const categories=['餐饮','交通','购物','娱乐','居住','医疗','教育','服饰','日用','通讯','人情','其他','工资','礼物','其他收入','退款'];
const amountFormatter=new Intl.NumberFormat('en-US',{minimumFractionDigits:0,maximumFractionDigits:2});
const money=cents=>amountFormatter.format(Number(cents||0)/100);
const amountPrefix=income=>`${income?'+':'−'} ¥`;
const signedMoney=(cents,income=false)=>`${amountPrefix(income)} ${money(cents)}`;
function escapeText(value){const e=document.createElement('span');e.textContent=value??'';return e.innerHTML.replace(/"/g,'&quot;').replace(/'/g,'&#39;')}
function localTime(time){const d=new Date(time),pad=n=>String(n).padStart(2,'0');return `${d.getFullYear()}-${pad(d.getMonth()+1)}-${pad(d.getDate())}T${pad(d.getHours())}:${pad(d.getMinutes())}`}
function localMonth(time){const d=new Date(time),value=`${d.getFullYear()}-${String(d.getMonth()+1).padStart(2,'0')}`;return value.length<7?localTime(time).slice(0,7):value.slice(0,7)}
function monthRecords(){return records.filter(r=>r.state==='POSTED'&&localMonth(r.occurredAt)===month)}
function statisticalAmount(r){return Number(r.statisticalAmountCents??r.amountCents??0)}
function sums(list){return list.reduce((a,r)=>{a[r.direction==='INCOME'?'income':'expense']+=statisticalAmount(r);return a},{income:0,expense:0})}
function notify(text){const t=document.querySelector('.toast');t.textContent=text;t.classList.add('show');clearTimeout(timer);timer=setTimeout(()=>t.classList.remove('show'),2600)}
function showUndo(deletion){let bar=$('delete-undo');clearTimeout(undoTimer);if(!deletion||deletion.expiresAt<=Date.now()){bar?.remove();return}if(!bar){bar=document.createElement('div');bar.id='delete-undo';bar.className='delete-undo';bar.setAttribute('role','status');document.body.append(bar)}bar.innerHTML='<span>已删除</span><button type="button">撤销</button>';bar.querySelector('button').onclick=()=>{try{const result=JSON.parse(native.undoDelete(deletion.id));if(!result.ok){notify(result.error||'撤销时间已过');bar.remove();return}bar.remove();viewKey='';refresh();if(page==='stats')drawStats();notify('已恢复账单')}catch(_){notify('恢复失败，请重试')}};undoTimer=setTimeout(()=>bar.remove(),deletion.expiresAt-Date.now())}
function loadedTotals(){return ledgerView?.summary?.totals||sums(monthRecords())}
function loadedCategories(type){return ledgerView?.summary?.categories?.filter(r=>r.direction===(type==='income'?'INCOME':'EXPENSE'))||categoryTotals(monthRecords().filter(r=>r.direction===(type==='income'?'INCOME':'EXPENSE')))}
function remember(){try{native?.remember(JSON.stringify(getState()))}catch(_){}}
function getState(){return {page,recordPanel:recordPanelOpen,manualPanel:manualOpen,accountDetail:AccountExperience.state(),manualSelection:RecordExperience.state(),month,filter,billReport:BillReportUI.state(),editorBaseline,draft:draft?{...draft,...readDraft()}:null,previewUrl,manual:{amount:$('manual-amount').value,note:$('manual-note').value,type:manualType,category:manualCategory},statsType,statsReimbursement,rankingType,assetsHidden}}
function go(id){const from=page;closeSheet(false);$('stats-reimbursement').open=false;if(manualOpen||manualClosing)closeManual(false);if(recordPanelOpen||recordPanelClosing)closeRecordPanel(false);if(id!=='ledger'&&searching)setSearchOpen(false,false);page=id;document.querySelectorAll('.screen').forEach(s=>s.classList.toggle('mobile-active',s.id===id));if(id==='ledger'){MonthlyBudget.open();if(flushHiddenRender())render()}if(id==='import'&&!draft)newDraft();if(id==='manual'){drawCategories();RecordExperience.manualFields()}if(id==='stats')drawStats();if(id==='assets')drawAssets();if(id==='account-detail')AccountExperience.renderDetail();
 /* 我的页不随 render() 刷新，进入时必须自己画一次，否则会停在上一轮快照。 */
 if(id==='settings')drawSettings();
 /* 在设置页走的是轻量快照，账单仍停在旧数据；离开时补一次完整刷新。 */
 if(from==='settings'&&id!=='settings'){refresh();if(flushHiddenRender())render()}
 remember()}
/* 分类记忆：两家成熟 App 都会沿用上次的判断。这里不额外落库——已加载的账单本身
   就是使用历史（render 顺序即时间倒序），所以直接回看最近一笔同商户 / 同方向的分类。 */
function merchantCategory(merchant){const key=String(merchant||'').trim();if(!key)return '';const hit=(records||[]).find(r=>r.merchant===key&&r.category&&r.state==='POSTED');return hit?hit.category:''}
function lastUsedCategory(type){const dir=type==='income'?'INCOME':'EXPENSE';const hit=(records||[]).find(r=>r.state==='POSTED'&&r.direction===dir&&r.category);return hit?hit.category:''}
function categoryStyle(r){return [iconForCategory(r.category),r.direction==='INCOME'?'pink':/交通|停车|高速/.test(r.category)?'blue':/购物|服饰|日用/.test(r.category)?'orange':'green']}
function ledgerIcon(r,pending=false){
 const wechat=r.paymentProvider==='wechat'&&['','其他','其他收入'].includes(String(r.category||'').trim());
 const [icon,color]=wechat?['weixin','green']:pending?['wand-magic-sparkles','blue']:categoryStyle(r);
 const fallback=icon?`<i class="${wechat?'fa-brands':'fa-solid'} fa-${icon}" aria-hidden="true"></i>`:`<span class="category-initial" aria-hidden="true">${escapeText(Array.from(r.category||'其他')[0])}</span>`;
 if(!r.hasMerchantIcon||!/^[a-f0-9]{64}$/.test(r.merchantIconKey||''))return `<span class="category-icon ${color}">${fallback}</span>`;
 return `<span class="category-icon ${color} merchant-icon"><img src="https://appassets.androidplatform.net/merchant-icon/${r.merchantIconKey}.img?v=${r.merchantIconRevision||0}" alt="" decoding="async"/>${fallback}</span>`;
}

function visibleAttempts(){
 const search=query.toLowerCase();
 return recognitionTasks.filter(t=>!t.recordId&&!['SKIPPED','DUPLICATE'].includes(t.status)&&localMonth(t.createdAt)===month&&(!query||[captureName(t),taskNames[t.status],t.message].some(v=>String(v||'').toLowerCase().includes(search))));
}
function rowMarkup(item){
 if(item.task)return recognitionRow(item.task);
 const r=item.record;
 const pending=r.state==='REVIEW',income=r.direction==='INCOME',source=captureName(r)||'手动',aiSource=['OCR','IMAGE'].includes(r.source);
 return swipeRow(`<button class="transaction entry ${pending?'ai-pending-entry':''}" ${pending?'data-pending':'data-record'}="${r.id}" aria-label="${pending?'':'编辑'}${escapeText(r.merchant||'待补全商户')}，${pending?'待确认记账':(income?'收入':'支出')+money(r.amountCents)+'元'}，${escapeText(r.category||'其他')}，${escapeText(source)}">${ledgerIcon(r,pending)}<span class="record-main entry-text"><span class="record-name entry-title">${escapeText(r.merchant||'待补全商户')}</span><span class="record-meta entry-subtitle"><span class="record-time">${localTime(r.occurredAt).slice(11)}</span><span class="record-category">${escapeText(r.category||'其他')}</span>${BillLabels.badge(r)}${r.isReimbursementRepayment?`<span class="tag reimbursement-received">含报销到账 ¥${money(r.reimbursementReceivedCents)}</span>`:""}<span class="tag ${aiSource?'ai':r.source==='MANUAL'?'manual':''}">${escapeText(source)}</span></span></span>${pending?'<span class="pending tag">待确认</span>':`<span class="amount entry-amount ${income?'positive':''}">${signedMoney(r.amountCents,income)}</span>`}<span class="chevron" aria-hidden="true">›</span></button>`,r.id,false,r.merchant||'账单');
}
// The day header carries its date so the paging path can find the tail block and
// extend just that one instead of rebuilding the whole list.
function dayGroupMarkup(key,items){
 const rows=items.filter(item=>item.record).map(item=>item.record),d=new Date(items[0].time),selected=filter==='income'?'income':'expense';
 const now=Date.now(),label=key===localTime(now).slice(0,10)?'今天':key===localTime(now-86400000).slice(0,10)?'昨天':['星期日','星期一','星期二','星期三','星期四','星期五','星期六'][d.getDay()];
 const pending=rows.filter(r=>r.state==='REVIEW').length,dayTotal=dailyTotalFor(d.getDate(),rows,selected);
 return `<div class="date-line day-header" data-day="${key}"><span>${d.getMonth()+1}月${d.getDate()}日　${label}</span><span>${pending?pending+' 笔待确认':rows.some(r=>r.state==='POSTED')?'¥ '+money(dayTotal):'识别记录'}</span></div><section class="card transactions">`+items.map(rowMarkup).join('')+'</section>';
}
function dailyTotalFor(day,rows,selected){
 if(!query&&ledgerView?.summary?.days){const direction=selected==='income'?'INCOME':'EXPENSE';let total=0;for(const row of ledgerView.summary.days)if(row.direction===direction&&row.day===day)total+=row.amount;return total}
 return sums(rows.filter(r=>r.state==='POSTED'))[selected];
}
function bindTimeline(){
 $('entries').querySelectorAll('.merchant-icon img').forEach(img=>{const failed=()=>{img.parentElement.classList.remove('merchant-icon');img.remove()};img.onerror=failed;if(img.complete&&!img.naturalWidth)failed()});
 $('entries').querySelectorAll('[data-record],[data-pending]').forEach(e=>e.onclick=()=>openRecord(Number(e.dataset.record||e.dataset.pending),false,e.getBoundingClientRect()));
 $('entries').querySelectorAll('[data-task]').forEach(e=>e.onclick=()=>openTask(Number(e.dataset.task),e.getBoundingClientRect()));
 bindSwipeRows();
}
function render(){
 const list=monthRecords(),total=loadedTotals(),[y,m]=month.split('-');
 const search=query.toLowerCase();
 const shown=records.filter(r=>(r.state==='POSTED'||r.state==='REVIEW')&&(query||localMonth(r.occurredAt)===month)
  &&(filter==='income'?r.direction==='INCOME':r.direction!=='INCOME')
  &&(!query||amountMatches(r.amountCents,query)||[r.merchant,r.category,r.note,r.transactionId,sourceNames[r.source]].some(v=>String(v||'').toLowerCase().includes(search))));
 const attempts=visibleAttempts();
 const selected=filter==='income'?'income':'expense',direction=selected==='income'?'INCOME':'EXPENSE';
 // A search covers every month, so a month total next to those rows describes a
 // different set of bills than the list does. Show the totals that match the list.
 const posted=shown.filter(r=>r.state==='POSTED'),postedSums=sums(posted);
 const scoped=query?(ledgerView?.summary?.searchTotals||{...postedSums,expenseCount:posted.filter(r=>r.direction!=='INCOME').length,incomeCount:posted.filter(r=>r.direction==='INCOME').length}):null;
 document.querySelector('#month h1').textContent=`${y}年${Number(m)}月`;
 document.querySelector('.balance-title').textContent=scoped?(selected==='income'?'搜索收入':'搜索支出'):(selected==='income'?'本月收入':'本月支出');
 document.querySelector('.balance-number').innerHTML=`<small>¥</small> ${money((scoped||total)[selected])}`;
 $('home-count').textContent=scoped?`共 ${scoped[selected+'Count']??0} 笔${selected==='income'?'收入':'消费'}（全部月份）`:`共 ${total[selected+'Count']??list.filter(r=>r.direction===direction).length} 笔${selected==='income'?'收入':'消费'}`;
 document.querySelector('.totals').innerHTML=`<div>收入 ¥ ${money((scoped||total).income)}</div><div>支出 ¥ ${money((scoped||total).expense)}</div>`;
 drawChart(list,new Date(),ledgerView?.summary?.days);
 const previous=localMonth(new Date(Number(y),Number(m)-2,1).getTime()),before=ledgerView?.summary?.previous?.[selected]??sums(records.filter(r=>r.state==='POSTED'&&localMonth(r.occurredAt)===previous))[selected];
 $('home-change').textContent=scoped?'全部月份合计':before?`较上月 ${total[selected]>=before?'↑':'↓'} ${Math.abs((total[selected]-before)/before*100).toFixed(0)}%`:'本月每日趋势';
 MonthlyBudget.render(total.expense,selected==='income',month);
 // The native revision counts every write, including capture/state noise that
 // cannot change a single row. Rebuilding the markup costs 9ms per 200 rows on
 // desktop and far more in a WebView, so skip it unless a rendered field moved.
 const stamp=listStamp(shown,attempts);
 if(stamp===listStampValue){drawSettings();return}
 listStampValue=stamp;
 const timeline=[...shown.map(record=>({record,time:record.occurredAt,id:record.id})),...attempts.map(task=>({task,time:task.createdAt,id:task.id}))].sort((a,b)=>b.time-a.time||b.id-a.id||Number(!!a.task)-Number(!!b.task));
 const groups=new Map();for(const item of timeline){const key=localTime(item.time).slice(0,10);if(!groups.has(key))groups.set(key,[]);groups.get(key).push(item)}
 const timelineMarkup=[...groups].map(([key,items])=>dayGroupMarkup(key,items)).join('');
 renderTimeline((query?'<p class="search-scope">搜索全部月份</p>':'')+(timelineMarkup||`<div class="empty-state">${query?'未找到匹配的账单':'这个月还没有'+(selected==='income'?'收入':'支出')+'账单'}<br>点击底部 + 手动记账或导入账单截图</div>`)+(ledgerView?.hasMore?'<button type="button" id="load-more-records" class="load-more-records">加载更多账单</button>':''));
 if($('load-more-records'))$('load-more-records').onclick=loadMoreRecords;
 bindTimeline();
 armAutoPage();
 document.querySelectorAll('[data-filter]').forEach(e=>{e.classList.toggle('active',e.dataset.filter===filter);e.setAttribute('aria-pressed',String(e.dataset.filter===filter))});
 drawSettings();
}
// Mirrors LedgerReadView.amountClause: "12" covers 12.00–12.99, "12.5" is exactly 12.50.
// Without this the list would drop the amount matches the database just returned.
function amountMatches(cents,search){
 const text=String(search||'').trim().replace(/^[¥￥]/,'').replace(/,/g,'');
 const match=/^([0-9]{1,7})(?:\.([0-9]{1,2}))?$/.exec(text);
 if(!match||!Number.isFinite(cents))return false;
 const base=Number(match[1])*100,rest=match[2];
 return rest?cents===base+Number(rest.padEnd(2,'0')):cents>=base&&cents<base+100;
}
function listStamp(shown,attempts){
 let h=2166136261>>>0;
 const mix=v=>{h=(h^v)>>>0;h=Math.imul(h,16777619)>>>0};
 const text=s=>{let c=0;for(let i=0;i<s.length;i++)c=(Math.imul(c,31)+s.charCodeAt(i))|0;mix(c>>>0)};
 mix(shown.length);mix(attempts.length);mix(filter==='income'?1:2);mix(ledgerView?.hasMore?1:0);
 text(String(month)+'|'+String(query)+'|'+new Date().toDateString());
 for(const r of shown){
  mix(r.id);mix(r.amountCents|0);mix(r.occurredAt|0);mix(r.reimbursementReceivedCents|0);
  mix(r.hasScreenshot?1:0);mix(r.isReimbursementRepayment?1:0);mix((r.tags||[]).length);
  text(String(r.state)+'\u0001'+(r.merchant||'')+'\u0001'+(r.category||'')+'\u0001'+(r.note||'')+'\u0001'+(r.source||'')+'\u0001'+(r.paymentProvider||''));
 }
 for(const t of attempts){mix(t.id);text(String(t.status)+'\u0001'+(t.message||''))}
 return h.toString(36);
}
// Keep unchanged rows alive across native snapshot updates. Replacing a button
// between touch-down and touch-up cancels its click in Android WebView.
function renderTimeline(markup){
 if(ledgerTouchActive){ledgerRenderPending=true;return}
 if($('entries')._timelineMarkup===markup)return;
 const existing=new Map(Array.from($('entries').querySelectorAll('.swipe-row')).map(row=>[row.dataset.swipeKey,row]));
 const template=document.createElement('template');template.innerHTML=markup;
 template.content.querySelectorAll('.swipe-row').forEach(row=>{const previous=existing.get(row.dataset.swipeKey),html=row.outerHTML;if(previous&&previous._timelineMarkup===html)row.replaceWith(previous);else row._timelineMarkup=html});
 // Avoid detaching the touch target at all when the timeline has not changed.
 $('entries').textContent='';$('entries').appendChild(template.content);$('entries')._timelineMarkup=markup;
}
const taskNames={QUEUED:'等待识别',CAPTURING:'正在截图',RECOGNIZING:'AI 识别中',FAILED:'识别失败',NO_BILL:'未识别到账单',DUPLICATE:'已跳过重复',CANCELLED:'已停止',REVIEW:'待确认',SUCCEEDED:'已记账'};
function recognitionRow(t){const running=['CAPTURING','QUEUED','RECOGNIZING'].includes(t.status),label=taskNames[t.status]||'识别记录';return swipeRow(`<button class="entry recognition-entry ${running?'is-recognizing':'is-failed'}" data-task="${t.id}" aria-label="${escapeText(captureName(t)||'图片识别')}，${label}"><span class="category-icon">${running?'<span class="recognition-spinner" aria-hidden="true"></span>':'<i class="fa-regular fa-image" aria-hidden="true"></i>'}</span><span class="entry-text"><span class="entry-title">${label}</span><span class="entry-subtitle">${localTime(t.createdAt).slice(11)} · ${escapeText(captureName(t)||'图片识别')}</span></span><span class="recognition-state">${running?'处理中':'未入账'}</span><span class="chevron" aria-hidden="true">›</span></button>`,t.id,true,'识别记录',running)}
function swipeRow(content,id,task,label,busy=false){return `<div class="swipe-row" data-swipe-key="${task?'task':'record'}:${id}"><button class="swipe-delete" type="button" tabindex="-1" aria-hidden="true" aria-label="删除${escapeText(label)}" data-delete-id="${id}" data-delete-task="${task}" ${busy?'disabled':''}><i class="fa-regular fa-trash-can" aria-hidden="true"></i><span>${busy?'识别中':'删除'}</span></button>${content}</div>`}
function setSwipeOpen(row,open){row.classList.toggle('swipe-open',open);row.classList.remove('swipe-dragging');row.querySelector('.swipe-delete').tabIndex=open?0:-1;row.querySelector('.swipe-delete').setAttribute('aria-hidden',String(!open));row.querySelector('.entry').style.removeProperty('transform')}
function closeSwipeRows(except=null){$('entries').querySelectorAll('.swipe-open').forEach(row=>{if(row!==except)setSwipeOpen(row,false)})}
function bindSwipeRows(){
 $('entries').querySelectorAll('.swipe-row').forEach(row=>{
  if(row._swipeBound)return;row._swipeBound=true;
  const entry=row.querySelector('.entry'),remove=row.querySelector('.swipe-delete');let gesture=null,suppressUntil=0;
  entry.addEventListener('pointerdown',e=>{if(e.isPrimary===false||e.button>0)return;closeSwipeRows(row);gesture={id:e.pointerId,x:e.clientX,y:e.clientY,base:row.classList.contains('swipe-open')?-80:0,axis:''}});
  entry.addEventListener('pointermove',e=>{if(!gesture||e.pointerId!==gesture.id)return;const dx=e.clientX-gesture.x,dy=e.clientY-gesture.y;if(!gesture.axis&&Math.max(Math.abs(dx),Math.abs(dy))>10){gesture.axis=Math.abs(dx)>Math.abs(dy)*1.3?'x':'y';if(gesture.axis==='x')try{entry.setPointerCapture(e.pointerId)}catch(_){}}if(gesture.axis!=='x')return;row.classList.add('swipe-dragging');e.preventDefault();entry.style.transform=`translateX(${Math.max(-80,Math.min(0,gesture.base+dx))}px)`;suppressUntil=Date.now()+400});
  const finish=e=>{if(!gesture||e.pointerId!==gesture.id)return;if(gesture.axis==='x'){const open=e.type!=='pointercancel'&&gesture.base+e.clientX-gesture.x<-36;setSwipeOpen(row,open);suppressUntil=Date.now()+400}gesture=null};
  // Android implicitly captures the original text/icon target. Its release bubbles
  // when capture moves to this button; that is not cancellation of our gesture.
  entry.addEventListener('pointerup',finish);entry.addEventListener('pointercancel',finish);entry.addEventListener('lostpointercapture',e=>{if(e.target===entry&&gesture){row.classList.remove('swipe-dragging');entry.style.removeProperty('transform');gesture=null}});
  entry.addEventListener('click',e=>{if(Date.now()<suppressUntil||row.classList.contains('swipe-open')){e.preventDefault();e.stopImmediatePropagation();if(Date.now()>=suppressUntil)setSwipeOpen(row,false)}},true);
  row.addEventListener('keydown',e=>{if(e.key==='Escape')setSwipeOpen(row,false)});
  const activateDelete=()=>{if(row.classList.contains('swipe-open')&&!remove.disabled)deleteEntry(Number(remove.dataset.deleteId),remove.dataset.deleteTask==='true')};
  let deletePress=null,pointerHandled=false;
  remove.addEventListener('pointerdown',e=>{pointerHandled=true;if(e.isPrimary===false||e.button>0||remove.disabled||!row.classList.contains('swipe-open'))return;deletePress={id:e.pointerId,x:e.clientX,y:e.clientY,moved:false};try{remove.setPointerCapture(e.pointerId)}catch(_){}});
  remove.addEventListener('pointermove',e=>{if(deletePress?.id===e.pointerId&&Math.hypot(e.clientX-deletePress.x,e.clientY-deletePress.y)>10)deletePress.moved=true});
  remove.addEventListener('pointercancel',()=>{deletePress=null});
  // Recent Android WebViews can omit click immediately after a swipe. Activate
  // a genuine tap on pointer-up; ignore its later compatibility click.
  remove.addEventListener('pointerup',e=>{if(deletePress?.id!==e.pointerId)return;const press=deletePress;deletePress=null;const r=remove.getBoundingClientRect();if(press.moved||Math.hypot(e.clientX-press.x,e.clientY-press.y)>10||e.clientX<r.left||e.clientX>r.right||e.clientY<r.top||e.clientY>r.bottom)return;e.preventDefault();activateDelete()});
  remove.onclick=e=>{if(!pointerHandled||e.detail===0)activateDelete()};
 });
}
$('entries').addEventListener('pointerdown',e=>{if(!e.target.closest('.swipe-row'))closeSwipeRows()});
$('entries').addEventListener('pointerdown',e=>{if(e.isPrimary!==false)ledgerTouchActive=true},true);
function finishLedgerTouch(){ledgerTouchActive=false;if(ledgerRenderPending){ledgerRenderPending=false;setTimeout(()=>render(),80)}}
document.addEventListener('pointerup',finishLedgerTouch,true);document.addEventListener('pointercancel',finishLedgerTouch,true);window.addEventListener('blur',finishLedgerTouch);
function openTask(id,anchor=null){if(recordPanelClosing)closeRecordPanel(false);recordReturnControl=document.activeElement;editorBaseline=null;const t=recognitionTasks.find(t=>t.id===id);if(!t){notify('识别记录已不存在');return}if(t.recordId){openRecord(t.recordId,false,anchor);return}draft={id:0,recognitionTaskId:t.id,taskStatus:t.status,source:t.source,captureMode:/^(page_auto|wechat_auto|payment_auto)/.test(String(t.origin||''))?'page':'',amount:'',merchant:'',category:'其他',direction:'EXPENSE',occurredAt:t.createdAt,note:'',reason:t.message,state:'REVIEW',rawText:''};working=['CAPTURING','QUEUED','RECOGNIZING'].includes(t.status);importError=t.status==='FAILED'?t.message:'';previewUrl=t.hasScreenshot?'https://appassets.androidplatform.net/task-capture/'+t.id+'.jpg':'';updateEditor();showRecordPanel(anchor);remember()}
function syncTaskEditor(){if((!recordPanelOpen&&page!=='import')||!draft?.recognitionTaskId)return;const t=recognitionTasks.find(t=>t.id===draft.recognitionTaskId);if(!t)return;if(t.recordId&&working){const r=records.find(r=>r.id===t.recordId);if(r){applyRecord(r);remember()}return}if(t.status!==draft.taskStatus||(!previewUrl&&t.hasScreenshot)){draft={...draft,...readDraft(),taskStatus:t.status,reason:t.message};working=['CAPTURING','QUEUED','RECOGNIZING'].includes(t.status);importError=t.status==='FAILED'?t.message:'';if(t.hasScreenshot)previewUrl='https://appassets.androidplatform.net/task-capture/'+t.id+'.jpg';updateEditor();remember()}}
function capsuleBounds(){return {left:innerWidth/2-80,top:innerHeight-90,width:160,height:52}}
function fluidPanel(panel,origin,reverse=false,done=()=>{}){
 FluidMotion.run(panel,origin,reverse,done,$('record-shade'));
}
function showRecordPanel(origin){if(page==='import')go('ledger');if(recordPanelOpen)return;closeSheet(false);const panel=$('record-panel');recordAnchor=origin?{left:origin.left,top:origin.top,width:origin.width,height:origin.height}:capsuleBounds();recordHome=document.createComment('record-editor-home');$('import').before(recordHome);panel.querySelector('.record-panel-content').append($('import'));recordPanelOpen=true;panel.hidden=false;panel.open=true;$('record-shade').hidden=false;PanelFocus.activate(panel,recordReturnControl);fluidPanel(panel,recordAnchor);remember()}
function closeRecordPanel(animate=true,done=()=>{}){const panel=$('record-panel');if(!panel.open){done();return}recordPanelOpen=false;recordPanelClosing=true;const finish=()=>{FluidMotion.stop(panel);panel.removeAttribute('style');panel.classList.remove('morphing');panel._fade?.cancel();panel._fade=null;panel.querySelector('.record-panel-content').style.opacity='1';panel.hidden=true;panel.open=false;$('capture-preview').removeAttribute('src');$('capture-gallery').innerHTML='';$('record-shade').hidden=true;document.querySelector('.workspace').removeAttribute('aria-hidden');if(recordHome){recordHome.replaceWith($('import'));recordHome=null}PanelFocus.release(panel);recordPanelClosing=false;remember();done()};if(animate)fluidPanel(panel,recordAnchor,true,finish);else finish()}
function settingsHelp(){showSheet('如何记账',`<div class="settings-help"><h3>支付成功，自动记支出</h3><p>开启微信或支付宝开关，按步骤开启页面识别权限。看到支付成功页面时会自动截图，识别成功后直接入账。</p><h3>没抓到，摇一摇补录</h3><p>打开单笔支付结果或账单详情，摇动手机补录。红包、快速返回等没有停留在成功页的交易，也可以用这个方式记录。</p><h3>收入由你主动记录</h3><p>自动识别只记录支出；收入可手动记账、导入截图或摇一摇记录。</p><h3>记录保存在本机</h3><p>识别在本机完成，无需配置，截图不上传。账单和商户图标保存在本机。截图由应用自动压缩和定期清理，清理截图不会删除账单。</p></div>`)}
/* 通道的布尔组合要同时驱动开关、状态胶囊和 aria-label 三处文案，
   映射集中在这里，避免三处各写一套 if 越改越不一致。 */
function channelCopy(key,state){
 const enabled=!!state?.enabled,permitted=!!state?.permitted;
 let label=enabled?'已开启':'已关闭';
 if(enabled&&!permitted)label='等待授权';
 else if(enabled&&permitted)label=key==='ocr'?(captureHealth.shakeMessage||'正在启动摇动监听'):key==='sms'?'等待交易短信':state.connected?'已连接':'等待连接';
 const detail=!enabled&&permitted?'系统仍授权':key==='ocr'?(enabled?'检查后台设置':'截图识别'):key==='sms'?'银行交易短信':'交易通知';
 return {label,detail,tone:!enabled?'off':permitted?'on':'wait'};
}
/* 这些开关启动的是系统流程（无障碍授权页、关闭确认框），本地抢先翻面会撒谎；
   所以点下去只标记"处理中"，下一次快照回来才以真实状态收尾。 */
function markPending(key,label){
 settingsPending={key,label,until:Date.now()+12000};
 clearTimeout(settingsPendingTimer);
 settingsPendingTimer=setTimeout(()=>{settingsPending=null;drawSettings()},12200);
 drawSettings();
}
function clearPending(){
 clearTimeout(settingsPendingTimer);settingsPendingTimer=null;
 if(!settingsPending)return false;
 settingsPending=null;return true;
}
function drawSettings(){
 const pending=settingsPending;
 // 版本与更新：离线构建点开是"导入更新包"，联网构建点开才是"检查更新"；标签直接显示当前版本，
 // 省得用户为了看版本号再进一层。
 const entry=$('update-entry');
 if(entry){
  // 版本号只在第一次渲染时问一次原生：这一行每次切页都要画，不能为此多一次往返。
  if(!updateInfo&&native?.updateInfo){try{updateInfo=JSON.parse(native.updateInfo())}catch(_){updateInfo={ok:false}}}
  const label=$('update-entry-version');
  if(label)label.textContent=updateInfo?.version||'';
  entry.onclick=()=>{
   // 和「关于」一样，先量一下这一行的位置，原生页就能从这一行展开，而不是凭空盖住整屏。
   const origin=nativeOrigin(entry);
   if(native?.updateEntryFrom&&origin)native.updateEntryFrom(origin);
   else if(native?.updateEntry)native.updateEntry();
   else notify('当前版本 '+(updateInfo?.version||'未知'));
  };
 }
 for(const toggle of document.querySelectorAll('[data-payment-app]')) {
  const app=(automatic.applications||[]).find(a=>a.packageName===toggle.dataset.paymentApp);
  const busy=!!pending&&pending.key===toggle.dataset.paymentApp;
  toggle.setAttribute('aria-checked',String(!!(automatic.enabled&&app?.selected)));
  toggle.setAttribute('aria-busy',String(busy));
  toggle.disabled=!!app&&!app.installed&&!app.selected;
  toggle.title=app&&!app.installed?'请先安装'+app.label:busy?pending.label:'';
 }
 $('automatic-status-label').textContent=automatic.enabled?(channels.ocr?.permitted?(automationRunning?'已开启 · 仅识别所选应用的支付成功页':'正在启动识别服务'):'等待页面识别授权'):'首次开启，将引导完成页面识别授权';
 for(const toggle of document.querySelectorAll('[data-channel]')){
  const key=toggle.dataset.channel,state=channels[key]||{enabled:false,permitted:false},copy=channelCopy(key,state);
  const busy=!!pending&&pending.key===key;
  const text=`${busy?pending.label:copy.label} · ${copy.detail}`;
  toggle.setAttribute('aria-checked',String(!!state.enabled));
  toggle.setAttribute('aria-busy',String(busy));
  const info=key==='ocr'?document.querySelector('[data-channel-info=ocr]'):toggle.parentElement.querySelector('.setting-copy');
  if(!info)continue;
  info.querySelector('.permission').textContent=text;
  info.setAttribute('aria-label',`${toggle.getAttribute('aria-label')}，${text}`);
 }
}
function drawChart(list,now=new Date(),aggregated=null){
 const [year,mo]=month.split('-').map(Number),days=new Date(year,mo,0).getDate(),current=localMonth(now.getTime());
 const eligible=list.filter(r=>r.state==='POSTED'&&localMonth(r.occurredAt)===month&&Number.isSafeInteger(r.amountCents)&&r.amountCents>0&&['INCOME','EXPENSE'].includes(r.direction));
 // Current months stop at today, except explicitly dated future records. Past months use the full month.
 const lastDay=month<current?days:Math.max(month===current?now.getDate():1,...(aggregated?aggregated.map(r=>r.day):eligible.map(r=>new Date(r.occurredAt).getDate())));
 const mode=filter==='income'?'income':'expense',name=mode==='income'?'累计收入':'累计支出',values=Array(lastDay).fill(0);
 if(aggregated)aggregated.filter(r=>r.direction===(mode==='income'?'INCOME':'EXPENSE')).forEach(r=>values[r.day-1]+=r.amount);else eligible.filter(r=>r.direction===(mode==='income'?'INCOME':'EXPENSE')).forEach(r=>values[new Date(r.occurredAt).getDate()-1]+=statisticalAmount(r));
 let sum=0;const cumulative=[0,...values.map(v=>sum+=v)];
 // A simple sparkline: zero at the beginning, cumulative values with a little headroom.
 const max=Math.max(sum,100)*1.08,y=v=>54-v/max*46,points=cumulative.map((v,i)=>[i*250/lastDay,y(v)]),zero=y(0);
 const path=points.map(([x,y],i)=>`${i?'L':'M'}${x.toFixed(2)} ${y.toFixed(2)}`).join(' '),svg=document.querySelector('.chart svg');
 svg.querySelectorAll('path')[0].setAttribute('d',`${path} V${zero} H0Z`);svg.querySelectorAll('path')[1].setAttribute('d',path);
 svg.querySelector('g').innerHTML=[0,lastDay].map(d=>`<circle cx="${points[d][0]}" cy="${points[d][1]}" r="1.5"/>`).join('');
 svg.setAttribute('role','img');svg.setAttribute('aria-label',`${year}年${mo}月每日${name}，月初从零开始，截至${mo}月${lastDay}日，${name}${money(sum)}元。仅计入已确认账单。`);
 let caption=document.querySelector('.trend-caption');if(!caption){caption=document.createElement('button');caption.className='trend-caption';caption.type='button';document.querySelector('.chart').prepend(caption)}caption.textContent=`每日${name} · 查看明细`;caption.onclick=showTrendDetails;caption.setAttribute('aria-label',`查看每日${name}明细`);
 const buckets=Array(8).fill(0);values.forEach((v,i)=>buckets[Math.min(7,Math.floor(i/lastDay*8))]+=v);const peak=Math.max(1,...buckets);
 $('home-bars').innerHTML=buckets.map((v,i)=>`<i style="height:${v?Math.max(6,v/peak*51):3}px;--bar-index:${i}" aria-hidden="true"></i>`).join('');
 $('home-bars').setAttribute('aria-label',`${name}${money(sum)}元，按日期分为八段`);
 svg.dataset.endDay=lastDay;svg.dataset.endCents=sum;svg.dataset.maxCents=max;svg.dataset.dailyCents=JSON.stringify(cumulative);
}
function showTrendDetails(){
 const svg=document.querySelector('.chart svg'),last=Number(svg.dataset.endDay),[year,mo]=month.split('-').map(Number),list=monthRecords(),mode=filter==='income'?'income':'expense',label=mode==='income'?'收入':'支出';let cumulative=0;
 const rows=Array.from({length:last},(_,i)=>{const day=i+1,total=ledgerView?.summary?.days?ledgerView.summary.days.filter(r=>r.day===day&&r.direction===(mode==='income'?'INCOME':'EXPENSE')).reduce((s,r)=>s+r.amount,0):sums(list.filter(r=>new Date(r.occurredAt).getDate()===day))[mode];cumulative+=total;return `<tr><th scope="row">${mo}/${day}</th><td>${money(total)}</td><td>${money(cumulative)}</td></tr>`}).join('');
 showSheet(`${year}年${mo}月每日${label}`,`<div class="trend-curve">${svg.outerHTML}</div><p class="sheet-copy">仅计入已确认${label}账单。月初从 0 开始，逐日累加${label}金额；待确认及失败的识别不计入。</p><div class="trend-table-wrap"><table class="trend-table"><thead><tr><th scope="col">日期</th><th scope="col">当日${label}（元）</th><th scope="col">累计${label}（元）</th></tr></thead><tbody>${rows}</tbody></table></div>`);
}

function refresh(){
 if(!native){render();return true}
 try{
  const scope=listScope();
  const result=JSON.parse(native.snapshotFirst?native.snapshotFirst(month,query,filter==='income'?'INCOME':'EXPENSE',viewKey):native.snapshotView?native.snapshotView(month,query,viewLimit,filter==='income'?'INCOME':'EXPENSE',viewKey):native.snapshot());
  if(result.error||result.ok===false)throw Error(result.error);
  if(result.unchanged)return false;
  // History already pulled by "加载更多" must survive an unrelated revision bump:
  // keeping the tail keyed on dataRevision made any capture/state change collapse
  // the list back to the first page while the scroll offset stayed put.
  const fresh=result.records||[];
  const previousView=ledgerView,previousRevision=dataRevision;
  const keepTail=!!native.snapshotFirst&&loadedScope===scope&&fresh.length>0&&records.length>fresh.length;
  records=keepTail?[...fresh,...records.slice(fresh.length)]:fresh;
  viewKey=result.viewKey||'';dataRevision=result.dataRevision||'';loadedScope=scope;
  ledgerView=result.ledgerView||null;
  if(keepTail&&ledgerView){
   const freshCursor=ledgerView.nextCursor;
   ledgerView.hasMore=previousView.hasMore;ledgerView.nextCursor=previousView.nextCursor;
   if(previousRevision&&previousRevision!==dataRevision)reconcileTail(fresh.length,freshCursor,records.length)}
  clearPending();
  recognitionTasks=result.recognitionTasks||[];channels=result.channels;accounts=result.accounts||[];bankOptions=result.bankOptions||[];customCategories=result.customCategories||{expense:[],income:[]};categoryIcons=result.categoryIcons||{};automationRunning=!!result.automationRunning;automatic=result.automatic||{enabled:false,applications:[]};screenshotStorage=result.screenshotStorage||{};captureHealth=result.captureHealth||{enabled:false,ready:false};
  MonthlyBudget.update(result.monthlyBudgetCents);
  showUndo(result.pendingDeletion);
  // Rebuilding the ledger while another screen is on top wastes the frame that
  // screen is using. Repaint it on an idle slot instead, and still make sure it
  // has happened before the ledger becomes visible again.
  if(page==='ledger')render();else queueHiddenRender();
  syncTaskEditor();syncRecordHistory();return true;
 }catch(_){notify('账本读取失败，请重试');return false}
}
function queueHiddenRender(){
 if(hiddenRenderToken!=null)return;
 const run=()=>{hiddenRenderToken=null;render()};
 hiddenRenderToken=window.requestIdleCallback?requestIdleCallback(run,{timeout:500}):setTimeout(run,150);
}
function flushHiddenRender(){
 if(hiddenRenderToken==null)return false;
 if(window.cancelIdleCallback)cancelIdleCallback(hiddenRenderToken);else clearTimeout(hiddenRenderToken);
 hiddenRenderToken=null;return true;
}
// The sentinel the markup already carries doubles as the trigger: observing it adds
// no node and no stylesheet rule, it only continues paging before the user reaches
// the bottom. With accessibility on, every extra row is an extra node the service
// walks on each content change, so small pages are what keeps switching cheap.
let pageObserver=null;
function armAutoPage(){
 if(pageObserver){pageObserver.disconnect();pageObserver=null}
 const button=$('load-more-records'),root=document.querySelector('.app');
 if(!button||!root||loadingPage||!ledgerView?.hasMore||!('IntersectionObserver'in window))return;
 // 一次补页会移动按钮位置，观察器可能紧接着再报一次"已进入预载带"，
 // 于是点一次「加载更多」会连着补两页。400ms 内的重复触发直接忽略。
 pageObserver=new IntersectionObserver(entries=>{
  if(!entries.some(e=>e.isIntersecting))return;
  if(loadingPage||reconciling||performance.now()-lastPageAt<400)return;
  loadMoreRecords();
 },{root,rootMargin:'0px 0px 320px 0px'});
 pageObserver.observe(button);
}
let lastPageAt=0;
function loadMoreRecords(){
 if(loadingPage||reconciling)return;
 lastPageAt=performance.now();
 if(!native?.recordPage){viewLimit+=60;refresh();return}
 const cursor=ledgerView?.nextCursor;if(!cursor)return;
 loadingPage=true;
 try{
  const result=JSON.parse(native.recordPage(month,query,filter==='income'?'INCOME':'EXPENSE',cursor.occurredAt,cursor.id,dataRevision));
  if(!result.ok)throw Error(result.error);
  if(result.reset){viewKey='';refresh();notify('账本已更新，请继续加载');return}
  const knownIds=new Set(records.map(r=>r.id)),added=result.records.filter(r=>!knownIds.has(r.id));
  records.push(...added);
  ledgerView.hasMore=result.ledgerView.hasMore;ledgerView.nextCursor=result.ledgerView.nextCursor;
  if(!appendTimeline(added))render();
 }catch(_){notify('更多账单读取失败，请重试')}finally{loadingPage=false;armAutoPage()}
}
// A page bump must not repaint the pages already on screen: 800 rows of markup is
// 17ms of string building plus a full list reflow, which is what made paging feel
// like a jump. When the new page continues the tail day, only that day's block is
// recomputed; every other row keeps its node and the scroll offset holds.
function appendTimeline(added){
 if(!added.length||query||ledgerTouchActive||!$('entries').childElementCount)return false;
 const container=$('entries'),direction=filter==='income'?'INCOME':'EXPENSE';
 const items=added.filter(r=>(r.state==='POSTED'||r.state==='REVIEW')&&localMonth(r.occurredAt)===month&&(direction==='INCOME'?r.direction==='INCOME':r.direction!=='INCOME')).map(record=>({record,time:record.occurredAt,id:record.id}));
 const groups=[];for(const item of items){const key=localTime(item.time).slice(0,10);if(!groups.length||groups[groups.length-1][0]!==key)groups.push([key,[]]);groups[groups.length-1][1].push(item)}
 // Same order render() builds: newest first, id descending on equal times.
 for(const group of groups)group[1].sort((a,b)=>b.time-a.time||b.id-a.id);
 const headers=container.querySelectorAll('.day-header'),tail=headers[headers.length-1],tailSection=tail?tail.nextElementSibling:null;
 if(!tail||!groups.length)return false;
 if(!tailSection||!tailSection.classList.contains('transactions'))return false;
 // Keyset paging is descending, so a page can only extend the tail day or move on
 // to older ones. Anything else (a newer day showing up) needs the full rebuild.
 if(groups[0][0]>tail.dataset.day)return false;
 // A page may only extend the tail day or move on to older ones. Rows landing on
 // a day the list already shows in the middle would need a merge, so bail out.
 const shown=new Set(Array.from(headers,d=>d.dataset.day));
 if(groups.some(([key])=>key!==tail.dataset.day&&shown.has(key)))return false;
 // Recognition rows sort in with records by time, so a day that also carries a
 // pending task cannot be extended with plain rows.
 const touched=new Set([tail.dataset.day,...groups.map(([key])=>key)]);
 if(visibleAttempts().some(t=>touched.has(localTime(t.createdAt).slice(0,10))))return false;
 if(groups[0][0]===tail.dataset.day){
  const [key]=groups.shift();
  const day=records.filter(r=>(r.state==='POSTED'||r.state==='REVIEW')&&localMonth(r.occurredAt)===month&&localTime(r.occurredAt).slice(0,10)===key&&(direction==='INCOME'?r.direction==='INCOME':r.direction!=='INCOME')).map(record=>({record,time:record.occurredAt,id:record.id})).sort((a,b)=>b.time-a.time||b.id-a.id);
  container.insertBefore(timelineFragment(dayGroupMarkup(key,day)),tail);
  tail.remove();tailSection.remove();
 }
 const rest=groups.map(([key,its])=>dayGroupMarkup(key,its)).join('');
 if(rest){const button=$('load-more-records');if(button)container.insertBefore(timelineFragment(rest),button);else container.appendChild(timelineFragment(rest))}
 if($('load-more-records'))$('load-more-records').remove();
 if(ledgerView?.hasMore)container.insertAdjacentHTML('beforeend','<button type="button" id="load-more-records" class="load-more-records">加载更多账单</button>');
 if($('load-more-records'))$('load-more-records').onclick=loadMoreRecords;
 bindTimeline();
 return true;
}
function timelineFragment(markup){const template=document.createElement('template');template.innerHTML=markup;return template.content}
// The fresh snapshot only carries the first page. Rebuild the pages already on
// screen from the top so rows edited or deleted elsewhere are picked up, then
// swap the list in place with the same length: the scroll offset holds and the
// history the user pulled with "加载更多" is never thrown away.
function reconcileTail(seed,from,target){
 if(reconciling||!native?.recordPage||!records.length||!from)return;
 const direction=filter==='income'?'INCOME':'EXPENSE';
 const built=records.slice(0,Math.min(Math.max(seed|0,0),records.length)),seen=new Set(built.map(row=>row.id));
 const cap=Math.max(target|0,built.length),pages=Math.ceil(cap/48)+2;
 let cursor=from,guard=0;
 reconciling=true;
 // Anything past `cap` arrived after this pass started, so leave it alone: rewriting
 // the whole array would delete a page the user loaded while the tail was re-read.
 const commit=()=>{reconciling=false;if(built.length){records=built.slice(0,cap).concat(records.slice(cap));render()}};
 const step=()=>{
  if(!cursor||built.length>=cap||guard++>pages){commit();return}
  let result;
  try{result=JSON.parse(native.recordPage(month,query,direction,cursor.occurredAt,cursor.id,dataRevision))}catch(_){reconciling=false;return}
  if(!result.ok||result.reset||!Array.isArray(result.records)){reconciling=false;return}
  for(const row of result.records)if(!seen.has(row.id)){seen.add(row.id);built.push(row)}
  const view=result.ledgerView||{};
  cursor=view.hasMore?view.nextCursor:null;
  requestAnimationFrame(step);
 };
 requestAnimationFrame(step);
}
function newDraft(){editorBaseline=null;draft={id:0,amount:'',direction:'EXPENSE',merchant:'',category:'餐饮',occurredAt:Date.now(),note:'',state:'REVIEW',source:'MANUAL',reason:'',rawText:''};previewUrl='';importError='';updateEditor()}
function recordWithDetails(record){
 if(record._detailsLoaded||!native?.recordDetails)return {...record};
 try{const details=JSON.parse(native.recordDetails(record.id));if(!details.ok)throw Error(details.error);return {...record,...details.record,rawText:details.rawText,history:details.history}}
 catch(_){notify('详情读取失败，请重新打开');return {...record,history:[],rawText:''}}
}
function syncRecordHistory(){
 if(!draft?.id||(!recordPanelOpen&&page!=='import'))return;
 const current=records.find(r=>r.id===draft.id);if(!current)return;
 const revision=r=>JSON.stringify([r.refund,r.historyRevision,r.hasScreenshot,r._storedMerchant??r.merchant,r.hasMerchantIcon,r.merchantIconKey,r.merchantIconRevision,r.iconStatus,r.paymentProvider,r.tags,r.requiresReimbursement]);
 if(revision(current)===revision(draft))return;
 const wasDirty=editorDirty(),edits=readDraft(),financialChanged=current.amountCents!==draft.amountCents;
 const merchant=edits.merchant===(draft._storedMerchant??draft.merchant)?current.merchant:edits.merchant;
 const tags=JSON.stringify(edits.tags)===JSON.stringify(draft.tags||[])?current.tags:edits.tags;
 const requiresReimbursement=edits.requiresReimbursement===!!draft.requiresReimbursement?!!current.requiresReimbursement:edits.requiresReimbursement;
 draft={...draft,...recordWithDetails(current),...edits,merchant,tags,requiresReimbursement,_storedMerchant:current.merchant,amount:financialChanged?String(current.amountCents/100):edits.amount};
 updateEditor();if(!wasDirty)editorBaseline=JSON.stringify(readDraft());remember();
}
function readDraft(){return {merchant:$('merchant').value,category:$('category').textContent,amount:$('amount').value,direction:$('direction').dataset.value,occurredAt:draft&&(draft.refund||localTime(draft.occurredAt)===$('occurred-at').value)?draft.occurredAt:new Date($('occurred-at').value).getTime(),note:$('note').value,tags:BillLabels.read(),requiresReimbursement:$('reimbursement-yes').getAttribute('aria-pressed')==='true',...(draft?.accountSelectionSpecified?{accountUid:draft.accountUid}:{} )}}
function updateEditor(){if(!draft)return;$('merchant').value=draft.merchant||'';$('category').textContent=draft.category||'其他';$('occurred-at').value=localTime(draft.occurredAt||Date.now());updateTimeChip();$('amount').parentElement.classList.remove('error-field');$('amount').value=draft.amount??(draft.amountCents!=null?String(draft.amountCents/100):'');$('note').value=draft.note||'';$('direction').dataset.value=draft.direction||'EXPENSE';$('direction').textContent=draft.direction==='INCOME'?'收入':'支出';updateAmountSign();$('source-label').textContent=draft.captureMode==='page'?'交易自动识别':({OCR:'摇一摇识别',IMAGE:'截图识别',SMS:'短信记账',NOTIFICATION:'通知记账',MANUAL:'手动记账'})[draft.source]||'';
 BillLabels.renderEditor(draft,working);
 document.querySelectorAll('#bill-reimbursement-editor [data-reimbursement]').forEach(button=>{button.setAttribute('aria-pressed',String((button.dataset.reimbursement==='true')===!!draft.requiresReimbursement));button.disabled=working});
 const posted=draft.state==='POSTED';
 const editor=$('import'),automatic=['SMS','NOTIFICATION'].includes(draft.source),aiRecord=['OCR','IMAGE'].includes(draft.source);
 editor.classList.toggle('standard-record',!!draft.id&&(automatic||draft.source==='MANUAL'));editor.classList.toggle('ai-record',aiRecord);editor.classList.toggle('posted-record',posted);
 editor.classList.toggle('compact-record',!!(draft.id||draft.recognitionTaskId));
 const hero=editor.querySelector('.record-hero');hero.hidden=!draft.id;hero.innerHTML=draft.id?ledgerIcon(draft):'';
 const original=$('original-message');original.hidden=true;original.querySelector('p').textContent=draft.rawText||'';
document.querySelector('#import .pending').textContent=draft.recognitionTaskId?(taskNames[draft.taskStatus]||'识别记录'):(posted?'已入账':'待确认');$('editor-title').textContent=captureName(draft)||'手动记账';$('delete-record').hidden=(!draft.id&&!draft.recognitionTaskId)||working;$('delete-record').textContent=draft.recognitionTaskId?'删除识别记录':'删除账单';$('raw-text-button').hidden=!draft.rawText;document.querySelector('.editor-tools').style.display=draft.rawText?'flex':'none';$('review-reason').hidden=posted||!draft.reason;$('review-reason').textContent=draft.reason||'';
 const scanner=document.querySelector('.scanner');scanner.hidden=draft.source==='MANUAL'&&!!draft.id;const canPick=!working&&!draft.id&&!draft.recognitionTaskId,canView=!!previewUrl&&!working;scanner.setAttribute('aria-disabled',String(!canPick&&!canView));scanner.setAttribute('aria-label',canView?'查看原始截图':canPick?'选择支付截图':'暂无原始截图');scanner.tabIndex=canPick||canView?0:-1;scanner.classList.toggle('placeholder',!previewUrl);scanner.classList.toggle('has-preview',!!previewUrl);$('capture-preview').hidden=!previewUrl;if(previewUrl)$('capture-preview').src=previewUrl;else $('capture-preview').removeAttribute('src');
 document.querySelector('.scanning').textContent=working?(draft.taskStatus==='CAPTURING'?'正在获取账单截图…':draft.taskStatus==='QUEUED'?'已获取截图，等待识别…':'正在识别账单…'):importError||(previewUrl?'本次识别截图 · 请核对记账信息':draft.id?(draft.source==='OCR'||draft.source==='IMAGE'?'这笔历史记录未保存原始截图，可查看识别原文并核对字段':'此记录来自'+(captureName(draft)||'手动记账')+'，没有截图'):'点击上方选择支付截图，自动识别');
 document.querySelector('.scanner').classList.toggle('no-record-image',!!(draft.id||draft.recognitionTaskId)&&!previewUrl);
 document.querySelector('#import .page-title h1').textContent=draft.recognitionTaskId?'识别记录':draft.id?'账单详情':'截图智能导入';
 document.querySelector('#import .subtitle').textContent=draft.id?(posted?'已自动入账，可编辑或删除':'请补全提示项后保存'):'主动选择支付截图，自动识别后本地记账';
 document.querySelector('#import .subtitle').hidden=!!draft.id;
 document.querySelector('.scanning').classList.toggle('recognition-error',!!importError);document.querySelector('.scanning').hidden=!!draft.id||!!draft.recognitionTaskId&&!working;document.querySelector('.dots').hidden=!!draft.id;
 document.querySelectorAll('.dots span').forEach((e,i)=>e.classList.toggle('active',working?i===0:i===1));scanner.classList.toggle('working',working);
 const refundPending=!!draft.refund&&!posted;
 document.querySelector('#import-form .primary').disabled=working;document.querySelector('#import-form .primary').hidden=refundPending;document.querySelector('#import-form .primary').textContent=working?'识别中，请稍候':posted?'保存修改':'确认记账';document.querySelectorAll('#merchant,#amount,#note,#category,#time-label').forEach(e=>e.disabled=working);
 $('amount').readOnly=!!draft.refund;$('amount').min=posted&&draft.refund?'0':'0.01';$('merchant').readOnly=!!draft.refund;$('time-label').disabled=working||!!draft.refund;
 $('category').setAttribute('aria-label',draft.refund?'修改分类':'修改分类与收支方向');
 $('refund-match').hidden=!refundPending||!(draft.refundCandidateCount>0);$('refund-match').disabled=working;
 $('refund-summary').hidden=!draft.refund;
 if(draft.refund){const r=draft.refund;$('refund-summary').textContent=refundPending?`原付 ¥${money(r.originalAmountCents)} · ${r.mode==='single'?'本次':'累计'}成功退款 ¥${money(r.refundedCents)}`:`${r.refundedCents===r.originalAmountCents?'已全额退款 · ':''}原付 ¥${money(r.originalAmountCents)} · 已退 ¥${money(r.refundedCents)} · 实付 ¥${money(draft.amountCents)}`}
 renderCaptureGallery();RecordExperience.render();
}
function historyKind(item){return ({payment:'付款截图',payment_supplement:'补充截图',refund_pending:'退款截图',partial_refund:'退款截图',full_refund:'退款截图',refund_supplement:'退款补图'})[item.kind]||'账单截图'}
function renderCaptureGallery(){
 const history=draft?.history||[],section=$('capture-gallery'),scroll=section.querySelector('.capture-thumbnails')?.scrollLeft||0;
 section.hidden=!draft?.id||history.length===0||draft.source==='MANUAL';
 if(section.hidden){section.innerHTML='';return}
 document.querySelector('.scanner').hidden=true;
 const available=history.filter(item=>item.hasScreenshot).length;
 section.innerHTML=`<div class="capture-gallery-heading"><b>原始截图 <span>${available} 张</span></b><small>${history.length>2?'左右滑动 · 点击放大':'点击放大'}</small></div><div class="capture-thumbnails" tabindex="0" aria-label="账单截图，可左右滑动">${history.map(item=>`<button type="button" class="history-image${item.hasScreenshot?'':' missing-image'}" data-history-sequence="${item.sequence}" aria-label="查看${historyKind(item)}，第 ${item.sequence} 张">${item.hasScreenshot?`<img loading="lazy" src="https://appassets.androidplatform.net${escapeText(item.screenshotUrl)}" alt="${historyKind(item)}"/>`:'<i class="fa-regular fa-image" aria-hidden="true"></i>'}<span><b>${historyKind(item)}</b><small>${item.hasScreenshot?'点击查看':'未保存或已清理'}</small></span></button>`).join('')}</div>`;
 section.querySelector('.capture-thumbnails').scrollLeft=scroll;
 section.querySelectorAll('[data-history-sequence]').forEach(button=>button.onclick=()=>viewHistory(Number(button.dataset.historySequence)));
}
function viewHistory(sequence){
 const history=draft?.history||[],index=history.findIndex(item=>item.sequence===sequence);if(index<0)return;
 showSheet('原始截图',`<div id="capture-pages" class="capture-pages" tabindex="0" aria-label="左右滑动切换截图">${history.map(item=>`<figure class="capture-page">${item.hasScreenshot?`<img class="capture-full" loading="lazy" src="https://appassets.androidplatform.net${escapeText(item.screenshotUrl)}" alt="${historyKind(item)}，第 ${item.sequence} 张"/>`:'<p class="sheet-copy">本次截图未保存或已清理。</p>'}</figure>`).join('')}</div><div class="capture-navigation"><button type="button" id="capture-previous" aria-label="上一张截图">‹</button><span id="capture-position" role="status" aria-live="polite"></span><button type="button" id="capture-next" aria-label="下一张截图">›</button></div><div id="capture-description"></div>`);
 $('sheet').classList.add('capture-viewer');
 const pages=$('capture-pages');let current=index;
 const describe=()=>{const item=history[current];$('sheet-title').textContent=`${historyKind(item)} · ${current+1} / ${history.length}`;$('capture-position').textContent=`${current+1} / ${history.length}`;$('capture-previous').disabled=current===0;$('capture-next').disabled=current===history.length-1;$('capture-description').innerHTML=`<p class="capture-caption">${localTime(item.at).replace('T',' ')}${item.refundedCents?` · 已退 ¥${money(item.refundedCents)} · 实付 ¥${money(item.amountCents)}`:''}</p>${item.rawText?`<details class="capture-original"><summary>查看识别原文</summary><div class="raw-text">${escapeText(item.rawText)}</div></details>`:''}`};
 const move=delta=>pages.scrollTo({left:Math.max(0,Math.min(history.length-1,current+delta))*pages.clientWidth,behavior:matchMedia('(prefers-reduced-motion: reduce)').matches?'auto':'smooth'});
 $('capture-previous').onclick=()=>move(-1);$('capture-next').onclick=()=>move(1);
 pages.onkeydown=e=>{if(e.key==='ArrowLeft'||e.key==='ArrowRight'){e.preventDefault();move(e.key==='ArrowLeft'?-1:1)}};
 pages.onscroll=()=>{const next=Math.max(0,Math.min(history.length-1,Math.round(pages.scrollLeft/Math.max(1,pages.clientWidth))));if(next!==current){current=next;describe()}};
 pages.scrollLeft=index*pages.clientWidth;describe();
}
function chooseRefundTarget(){if(!native||!draft?.id)return;try{const result=JSON.parse(native.refundCandidates(draft.id));if(!result.ok){notify(result.error||'无法读取原账单');return}showSheet('选择退款对应的原账单',`<p class="sheet-copy">核对商户、原付款金额和时间，确认后将更新原账单，并保留两次识别截图。</p>${result.candidates.map(r=>`<button type="button" class="sheet-row" data-refund-target="${r.id}"><span>${escapeText(r.merchant)}<br><small>${localTime(r.occurredAt).replace('T',' ')} · 原付 ¥${money(r.originalAmountCents)}</small></span><span>选择 ›</span></button>`).join('')||'<p class="sheet-copy">没有找到可关联的原账单。请先记录原付款，或核对支付平台和原付款金额后重新识别。</p>'}`);document.querySelectorAll('[data-refund-target]').forEach(button=>button.onclick=()=>confirmRefundTarget(Number(button.dataset.refundTarget)))}catch(_){notify('读取失败，请稍后重试')}}
function confirmRefundTarget(targetId){const target=records.find(r=>r.id===targetId);if(!draft?.refund||!target)return;const pendingId=draft.id;showSheet('确认更新原账单？',`<p class="sheet-copy">${escapeText(target.merchant)} · ${localTime(target.occurredAt).replace('T',' ')}<br>原付 ¥${money(draft.refund.originalAmountCents)}，${draft.refund.mode==='single'?'本次':'累计'}成功退款 ¥${money(draft.refund.refundedCents)}。将按原账单已记录的退款核算实付金额，重复退款不会再次扣减，原分类和备注继续保留。</p><div class="sheet-actions"><button type="button" id="refund-back">返回选择</button><button type="button" id="confirm-refund" class="primary">确认更新原账单</button></div>`);$('refund-back').onclick=chooseRefundTarget;$('confirm-refund').onclick=()=>{try{const result=JSON.parse(native.confirmRefund(pendingId,targetId));if(!result.ok){notify(result.error||'退款更新失败，请重新核对');return}closeSheet();refresh();const updated=records.find(r=>r.id===result.id);if(updated){applyRecord(updated);remember()}notify(result.updated?'退款已更新，原账单截图已保留':'该退款已记录，无需重复扣减')}catch(_){notify('退款更新失败，请重试')}}}
function updateTimeChip(){$('time-label').textContent=$('occurred-at').value.replace('T',' ').replace(/-/g,'/');$('time-label').title='修改交易时间：'+$('time-label').textContent}
function updateAmountSign(){$('amount-sign').textContent=amountPrefix($('direction').dataset.value==='INCOME')}
function applyRecord(r,keepPreview=false){draft={...recordWithDetails(r),_storedMerchant:r.merchant};if(draft.state==='REVIEW'&&(!draft.category||draft.category==='其他')){const guess=merchantCategory(draft.merchant);if(guess&&guess!==draft.category)draft.category=guess}previewUrl=r.hasScreenshot?'https://appassets.androidplatform.net/record-capture/'+r.id+'.jpg':'';working=false;importError='';updateEditor();editorBaseline=JSON.stringify(readDraft())}
function openRecord(id,keepPreview=false,anchor=null){
 if(recordPanelClosing)closeRecordPanel(false);
 const control=document.querySelector(`[data-pending="${id}"],[data-record="${id}"]`),origin=anchor||controlBounds(control);
 let r=records.find(x=>x.id===id);
 if(!r&&native?.recordDetails){try{const detail=JSON.parse(native.recordDetails(id));if(detail.ok)r={...detail.record,rawText:detail.rawText,history:detail.history,_detailsLoaded:true}}catch(_){}}
 if(!r){notify('账单已不存在');return}
 const targetMonth=localMonth(r.occurredAt),targetFilter=r.direction==='INCOME'?'income':'expense';
 if(month!==targetMonth||filter!==targetFilter){month=targetMonth;filter=targetFilter;viewLimit=60;viewKey='';refresh()}
 if(page!=='ledger'&&page!=='stats'&&page!=='account-detail')go('ledger');
 recordReturnControl=control||document.activeElement;applyRecord(records.find(x=>x.id===id)||r,keepPreview);showRecordPanel(origin);remember();
}
function pickImage(){if(draft?.id||draft?.recognitionTaskId){notify('原始截图仅供核对，不能替换；请从新增入口导入新截图');return}if(working){notify('正在识别，请稍候');return}if(native)native.importImage();else notify('请在 Android 应用中导入截图')}
function viewOrPickImage(){if(previewUrl&&!working){showSheet('原始截图',`<img class="capture-full" src="${escapeText(previewUrl)}" alt="本笔账单的原始截图"/><p class="sheet-copy">仅供查看，原始截图不可替换。</p>`);$('sheet').classList.add('capture-viewer');return}pickImage()}
function editorDirty(){return !!draft?.id&&editorBaseline!==null&&JSON.stringify(readDraft())!==editorBaseline}
function cancelEditor(force=false){
 if(!force&&editorDirty()){
  showSheet('保留这次修改？','<p class="sheet-copy">账单内容已修改，还没有保存。</p><div class="sheet-actions"><button type="button" id="keep-editing">继续编辑</button><button type="button" id="discard-edits">放弃修改</button></div>');
  $('keep-editing').onclick=()=>closeSheet();$('discard-edits').onclick=()=>{closeSheet(false);cancelEditor(true)};return;
 }
 const returnPage=recordPanelOpen?page:'ledger',done=()=>{draft=null;editorBaseline=null;working=false;previewUrl='';go(returnPage)};
 if(recordPanelOpen)closeRecordPanel(true,done);else done();
}
/* 原生改完状态自己会 push（revision 变化）；这里的兜底只留一次防抖，
   连点两个开关不会再各打一枪全量快照。 */
function refreshSoon(delay=200){
 clearTimeout(settingsRefreshTimer);
 settingsRefreshTimer=setTimeout(()=>{settingsRefreshTimer=null;syncState()},delay);
}
function applySettingsPayload(payload){
 if(!payload||payload.ok===false)return false;
 if(payload.channels)channels=payload.channels;
 if(payload.automatic)automatic=payload.automatic;
 if(payload.captureHealth)captureHealth=payload.captureHealth;
 if(typeof payload.automationRunning==='boolean')automationRunning=payload.automationRunning;
 return true;
}
/* 停在我的页时只读 channels/automatic/captureHealth 这几个字段就够，
   读整本账（60 条账单 + 账户 + 分类）纯属浪费。离开设置页时才整体刷新。 */
function syncState(){
 if(page==='settings'&&native?.settingsSnapshot){
  try{
   if(applySettingsPayload(JSON.parse(native.settingsSnapshot()))){clearPending();drawSettings();return true}
  }catch(_){}
 }
 const changed=refresh();
 if(changed&&page==='settings')drawSettings();
 return changed;
}
function setChannel(key,enabled){
 if(!native){notify('系统权限需要在 Android 应用中开启');return}
 markPending(key,enabled?'正在打开系统设置…':'正在关闭…');
 native.setChannel(key,enabled);
 refreshSoon();
}
function revokeChannel(key){
 if(!native){notify('请在 Android 应用中管理系统授权');return}
 markPending(key,'正在关闭…');
 native.revokeChannel(key);
 refreshSoon();
}
function privacy(){if(native?.privacyFrom)native.privacyFrom(nativeOrigin(document.querySelector('.privacy-banner')));else if(native)native.privacy();else showSheet('截图与账本保存在本机','<p class="sheet-copy">账单、账户、分类和备注，以及新增、修改、删除操作，均在本机完成和保存。</p><p class="sheet-copy">开启自动识别后，仅在所选应用能明确读取付款成功状态和金额、通过隐私检查后截图记录支出；密码、验证和无法确认的页面跳过。摇一摇也须通过隐私检查。识别在本机完成，截图和账本不上传。</p><p class="sheet-copy">你可随时移除允许识别的应用、暂停识别，或撤销系统授权。</p>')}
function showSheet(title,html){
 if(title!=='账单汇总'&&document.getElementById('report-root'))BillReportUI.closed();
 const panel=$('sheet'),wasOpen=panel.open,wasClosing=sheetClosing;sheetClosing=false;panel.classList.remove('sheet-closing','capture-viewer','native-picker-sheet','account-editor-sheet','account-picker-sheet');delete panel.dataset.fileOperation;
 RecordExperience.restoreSupplement();UiScroll.clear($('sheet-content'));$('sheet-title').textContent=title;$('sheet-content').innerHTML=html;$('sheet-content').scrollTop=0;
 if(wasOpen){if(wasClosing||panel._morph)FluidMotion.run(panel,sheetAnchor,false,()=>{},null);return}
 sheetAnchor=clickOrigin()||capsuleBounds();panel._returnControl=lastControl;panel.classList.add('fluid-pending');panel.showModal();
 // Establish the transparent backdrop before removing the pending state.
 getComputedStyle(panel,'::backdrop').opacity;
 // Delay one frame so callers can finish bank fields, image-viewer class and title.
 requestAnimationFrame(()=>{if(panel.open&&!sheetClosing){if(panel.classList.contains('bill-receipt-screen'))FluidMotion.stop(panel);else FluidMotion.run(panel,sheetAnchor,false,()=>{},null)}});
}
function closeSheet(animate=true){
 const panel=$('sheet');if(!panel?.open)return;if(sheetClosing&&animate)return;if(panel.classList.contains('bill-receipt-screen'))animate=false;BillReportUI.closed();sheetClosing=true;panel.classList.add('sheet-closing');
 const finish=()=>{FluidMotion.stop(panel);panel.close();RecordExperience.restoreSupplement();UiScroll.clear($('sheet-content'));$('sheet-content').textContent='';panel.classList.remove('capture-viewer','sheet-closing','native-picker-sheet');sheetClosing=false;if(panel._returnControl?.isConnected)panel._returnControl.focus({preventScroll:true})};
 if(animate)FluidMotion.run(panel,sheetAnchor,true,finish,null);else finish();
}
$('sheet').addEventListener('cancel',e=>{e.preventDefault();if(!BillReportUI.back())closeSheet()});
$('sheet').addEventListener('click',e=>{if(e.target===$('sheet')){const r=$('sheet').getBoundingClientRect();if(e.clientX<r.left||e.clientX>r.right||e.clientY<r.top||e.clientY>r.bottom)closeSheet()}});
function about(){if(native?.aboutFrom)native.aboutFrom(nativeOrigin(document.querySelector('.about-app')));else if(native)native.about();else showSheet('关于花有谱','<p class="sheet-copy">花有谱 · 少点手动，收支有谱</p>')}
function submitDraft(confirmDuplicate=false){if(draft?.refund&&draft.state!=='POSTED'){chooseRefundTarget();return}if(working){notify('正在识别，请稍候');return}const values=readDraft();$('amount').parentElement.classList.remove('error-field');if(!/^\d+(\.\d{1,2})?$/.test(values.amount)||(Number(values.amount)<0||(Number(values.amount)===0&&!(draft?.refund&&draft.state==='POSTED'&&draft.amountCents===0)))){$('amount').parentElement.classList.add('error-field');$('amount').focus();notify('请输入大于零、最多两位小数的金额');return}if(!Number.isFinite(values.occurredAt)){$('occurred-at').focus();notify('请选择有效交易时间');return}if(!native){notify('请在 Android 应用中保存账单');return}const result=JSON.parse(native.save(JSON.stringify({...values,id:draft?.id||0,recognitionTaskId:draft?.recognitionTaskId||0,confirmDuplicate})));if(result.duplicateRequired){showSheet('疑似重复，仍然保存？','<p class="sheet-copy">这笔账单可能已从其他渠道记录，请核对后再确认。</p><div class="sheet-actions"><button onclick="closeSheet()">返回核对</button><button class="primary" id="confirm-duplicate">仍然保存</button></div>');$('confirm-duplicate').onclick=()=>submitDraft(true);return}if(!result.ok){notify(result.error||'保存失败，请重试');return}const edited=draft?.state==='POSTED';filter=values.direction==='INCOME'?'income':'expense';refresh();cancelEditor(true);notify(edited?'修改已保存':'记账成功')}
function restoreState(state){if(!state)return;month=/^\d{4}-\d{2}$/.test(state.month)?state.month:month;filter=state.filter==='income'?'income':'expense';draft=state.draft||null;editorBaseline=typeof state.editorBaseline==='string'?state.editorBaseline:null;if(draft)updateEditor();previewUrl=state.previewUrl||'';if(state.manual){manualType=state.manual.type==='income'?'income':'expense';manualCategory=state.manual.category||'餐饮';$('manual-amount').value=state.manual.amount||'';$('manual-note').value=state.manual.note||'';$('manual-note-count').textContent=$('manual-note').value.length+'/500'}statsType=['expense','income','all'].includes(state.statsType)?state.statsType:'expense';statsReimbursement=['','required','notRequired'].includes(state.statsReimbursement)?state.statsReimbursement:'';rankingType=state.rankingType==='income'?'income':'expense';assetsHidden=!!state.assetsHidden;go(['ledger','import','settings','manual','stats','assets','account-detail'].includes(state.page)?state.page:'ledger');refresh();if(draft){updateEditor();if(state.recordPanel)showRecordPanel(null)}if(state.manualPanel)beginManual(false);RecordExperience.restore(state.manualSelection);AccountExperience.restore(state.accountDetail);BillReportUI.restore(state.billReport);remember()}
window.LedgerUI={getState,back(){if(BillReportUI.back())return true;if($('stats-reimbursement').open){$('stats-reimbursement').open=false;$('stats-reimbursement').querySelector('summary').focus();return true}if(window.LedgerSetup?.isOpen()){window.LedgerSetup.close();return true}if($('sheet').open){closeSheet();return true}if(manualOpen||manualClosing){if(!manualClosing)closeManual();return true}if(recordPanelOpen||recordPanelClosing){if(!recordPanelClosing)cancelEditor();return true}if(searching){setSearchOpen(false);return true}if(page==='account-detail'){go('assets');return true}if(page!=='ledger'){go('ledger');return true}return false},event(type,data){switch(type){case'billReport':BillReportUI.result(data);break;case'reportExport':BillReportUI.exportResult(data);break;case'fileOperation':if(data){showSheet('文件处理中',`<div class="export-progress" role="status"><span class="recognition-spinner" aria-hidden="true"></span><p>${escapeText(data)}…</p></div>`);$('sheet').dataset.fileOperation='true'}else if($('sheet').dataset.fileOperation){closeSheet();delete $('sheet').dataset.fileOperation}break;case'permissionSetup':window.LedgerSetup?.render(data);break;case'fontScale':document.body.classList.toggle('large-text',data>=1.4);document.body.style.setProperty('--scaled-fab-font',`${35/Math.max(1,data)}px`);break;case'refresh':if(syncState()){if(page==='stats')drawStats();if(page==='assets')drawAssets();if(page==='account-detail')AccountExperience.renderDetail();if(page==='manual')drawCategories()}break;case'navigate':go(data);break;case'message':notify(data);break;case'restoreState':restoreState(data);break;case'openRecord':openRecord(data,true);break;case'preview':previewUrl=data.url;updateEditor();break;case'importStatus':working=!!data.working;if(working){newDraft();if(data.taskId){draft.recognitionTaskId=data.taskId;draft.taskStatus='CAPTURING'}go('import')}if(data.error)importError=String(data.error);updateEditor();break;case'importError':working=false;importError=typeof data==='string'?data:String(data?.error||'识别失败，请重新选择截图重试');updateEditor();break}}};
document.querySelectorAll('[data-filter]').forEach(b=>b.onclick=()=>{filter=b.dataset.filter;viewLimit=60;refresh();remember()});
document.querySelectorAll('[data-channel]').forEach(s=>s.onclick=()=>setChannel(s.dataset.channel,s.getAttribute('aria-checked')!=='true'));
$('month').onclick=()=>{showSheet('选择账本月份',`<input id="month-picker" class="month-input" type="month" value="${month}" min="2000-01" max="2100-12"/><div class="sheet-actions"><button id="month-prev">上个月</button><button id="month-next">下个月</button><button class="primary" id="month-apply">确定</button></div>`);$('sheet').classList.add('native-picker-sheet');const move=delta=>{const [y,m]=$('month-picker').value.split('-').map(Number),d=new Date(y,m-1+delta,1);const value=localTime(d.getTime()).slice(0,7);if(value>='2000-01'&&value<='2100-12')$('month-picker').value=value};$('month-prev').onclick=()=>move(-1);$('month-next').onclick=()=>move(1);$('month-apply').onclick=()=>{const value=$('month-picker').value;if(value&&$('month-picker').checkValidity()){month=value;viewLimit=60;refresh();drawStats();closeSheet();remember()}}};
$('category').onclick=()=>{showSheet(draft?.refund?'分类':'分类与收支方向',(draft?.refund?'':`<div class="direction-choices"><button type="button" data-direction="EXPENSE" class="${$('direction').dataset.value==='EXPENSE'?'active':''}">支出</button><button type="button" data-direction="INCOME" class="${$('direction').dataset.value==='INCOME'?'active':''}">收入</button></div>`)+[...new Set([...categories,...(customCategories.expense||[]),...(customCategories.income||[])])].map(c=>`<button class="sheet-row" data-category="${escapeText(c)}">${escapeText(c)}<span>${$('category').textContent===c?'✓':''}</span></button>`).join(''));document.querySelectorAll('[data-direction]').forEach(b=>b.onclick=()=>{$('direction').dataset.value=b.dataset.direction;updateAmountSign();RecordExperience.render();if($('record-more-button'))$('record-more-button').hidden=b.dataset.direction==='INCOME';document.querySelectorAll('[data-direction]').forEach(e=>e.classList.toggle('active',e===b));remember()});document.querySelectorAll('[data-category]').forEach(b=>b.onclick=()=>{$('category').textContent=b.dataset.category;RecordExperience.render();closeSheet();remember()});if(draft?.id){const more=document.createElement('button');more.type='button';more.id='record-more-button';more.className='sheet-row';more.hidden=$('direction').dataset.value==='INCOME';more.textContent='标签与更多信息 ›';more.onclick=()=>RecordExperience.showSupplement();$('sheet-content').append(more)}};
$('direction').onclick=()=>{if(draft?.refund)return;const income=$('direction').dataset.value!=='INCOME';$('direction').dataset.value=income?'INCOME':'EXPENSE';$('direction').textContent=income?'收入':'支出';updateAmountSign();remember()};
$('time-label').onclick=()=>{showSheet('修改交易时间',`<input id="time-picker" class="month-input" type="datetime-local" value="${$('occurred-at').value}"/><div class="sheet-actions"><button onclick="closeSheet()">取消</button><button class="primary" id="time-apply">确定</button></div>`);$('sheet').classList.add('native-picker-sheet');$('time-apply').onclick=()=>{const value=$('time-picker').value;if(value&&$('time-picker').checkValidity()){$('occurred-at').value=value;updateTimeChip();closeSheet();remember()}}};
$('import-form').onsubmit=e=>{e.preventDefault();submitDraft()};$('import-form').oninput=remember;
$('refund-match').onclick=chooseRefundTarget;
function merchantIconExplanation(record){
const reason=record?.iconDetails?.match(/(?:^|;\s*)reason=(\w+)/)?.[1];
const cropReason={image_size:'截图大小不符合裁剪要求',image_dimensions:'截图尺寸无效',out_of_bounds:'图标位置超出截图范围',too_small:'图标区域太小',aspect_ratio:'区域比例不符合图标要求',too_large:'图标区域过大',decode_failed:'截图无法读取',no_detail:'定位区域接近纯色，未保存为图标',encode_failed:'图标保存失败',processing_failed:'图标处理失败'}[reason];
return record?.iconStatus==='crop_rejected'&&cropReason?cropReason:{cached:'已使用本机商家图标',saved:'已提取并保存',missing_field:'未找到图标位置',not_visible:'未找到明确的商家图标',invalid_metadata:'图标位置信息无效',wrong_kind:'区域内容不是商家图标',confidence_low:'图标位置不够明确',invalid_box_or_confidence:'图标坐标、单位或置信度无效',crop_rejected:'定位区域未通过图片校验'}[record?.iconStatus];
}
$('raw-text-button').onclick=()=>{const status=merchantIconExplanation(draft);showSheet('识别原文',`${status?`<p class="sheet-copy">商家图标：${escapeText(status)}</p>`:''}<div class="raw-text">${escapeText(draft?.rawText||'')}</div>`)};
function requestDelete(id,task=false){
 if(!Number.isSafeInteger(id)||id<=0){notify('记录编号无效');return}
 const record=task?recognitionTasks.find(t=>t.id===id):records.find(r=>r.id===id);
 if(task&&['CAPTURING','QUEUED','RECOGNIZING'].includes(record?.status)){notify('正在识别，请稍后再删除');return}
 showSheet(task?'删除这次识别记录？':'删除这笔账单？',`<p class="sheet-copy">${task?'删除这次未入账的识别记录及本机截图，不影响其他账单。':`${escapeText(record?.merchant||'这笔账单')}${record?' · ¥ '+money(record.amountCents):''}，删除后将重新计算收支汇总。`}</p><div class="sheet-actions"><button onclick="closeSheet()">取消</button><button class="danger" id="confirm-delete">确认删除</button></div>`);
 $('confirm-delete').onclick=()=>deleteEntry(id,task);
}
function deleteEntry(id,task=false){
 if(!Number.isSafeInteger(id)||id<=0){notify('记录编号无效');return}
 if(task&&['CAPTURING','QUEUED','RECOGNIZING'].includes(recognitionTasks.find(t=>t.id===id)?.status)){notify('正在识别，请稍后再删除');return}
 if(!native){notify('请在 Android 应用中删除记录');return}
 try{const result=JSON.parse(task?native.deleteTask(id):native.delete(id));if(!result.ok){notify(result.error||'删除失败');return}closeSheet();closeSwipeRows();viewKey='';refresh();if(page==='stats')drawStats();if(recordPanelOpen&&(task?draft?.recognitionTaskId===id:draft?.id===id))cancelEditor(true);if(!task&&result.expiresAt)showUndo({id,expiresAt:result.expiresAt});else notify('已删除')}catch(_){notify('删除失败，请重试')}
}
$('delete-record').onclick=()=>requestDelete(draft?.recognitionTaskId||draft?.id,!!draft?.recognitionTaskId);
function showDataTools(){
 showSheet('账单与备份',`<button class="sheet-row" id="import-bills"><span><b>导入账单</b><small>通用 CSV / 钱迹模板 · 预览后导入</small></span><span aria-hidden="true">›</span></button><button class="sheet-row" id="export-bills"><span><b>导出全部账单</b><small>CSV 表格 · 查看或迁移到其他记账应用</small></span><span aria-hidden="true">›</span></button><button class="sheet-row" id="export-backup"><span><b>完整备份</b><small>ZIP · 账单、截图、商户图标及账户</small></span><span aria-hidden="true">›</span></button><button class="sheet-row" id="restore-backup"><span><b>恢复备份</b><small>支持 ZIP 与旧版 JSON，保留已有编辑</small></span><span aria-hidden="true">›</span></button>`);
 $('import-bills').onclick=()=>{closeSheet();native?.importBills?.()};
 $('export-bills').onclick=showBillExport;
 $('export-backup').onclick=()=>{closeSheet();native?.backup('export')};
 $('restore-backup').onclick=()=>{closeSheet();native?.backup('restore')};
}
function showBillExport(){
 const count=ledgerView?.summary?.postedCount??records.filter(r=>r.state==='POSTED').length;
 showSheet('导出全部账单',`<p class="sheet-copy export-scope">所有月份 · 全部已入账收支，共 ${count} 笔</p><fieldset class="export-formats"><legend>选择格式</legend><label class="export-format"><input type="radio" name="export-format" value="general" checked/><span><b>通用账单 CSV</b><small>保留商户、订单号、备注及退款金额</small></span></label><label class="export-format"><input type="radio" name="export-format" value="qianji"/><span><b>钱迹导入模板</b><small>按钱迹官方模板整理，商户保留在备注</small></span></label></fieldset><p class="sheet-copy export-hint">可用 Excel / WPS 打开。金额为最终入账金额；截图请使用完整备份保存。</p><div class="sheet-actions"><button type="button" id="export-return">返回</button><button type="button" class="primary" id="export-start">选择保存位置</button></div>`);
 $('export-return').onclick=showDataTools;
 const formatChoices=document.querySelectorAll('input[name="export-format"]');
 const syncFormat=()=>formatChoices.forEach(input=>input.closest('.export-format').classList.toggle('is-selected',input.checked));
 formatChoices.forEach(input=>input.addEventListener('change',syncFormat));syncFormat();
 $('export-start').onclick=()=>{if(!native?.exportBills){notify('请在 Android 应用中导出');return}const format=document.querySelector('input[name="export-format"]:checked').value;closeSheet();native.exportBills(format)};
}
$('backup').onclick=showDataTools;
document.querySelectorAll('[data-payment-app]').forEach(button=>button.onclick=()=>{if(!native?.setPaymentApplication){notify('请在 Android 应用中设置支付自动识别');return}markPending(button.dataset.paymentApp,button.getAttribute('aria-checked')!=='true'?'正在打开授权…':'正在关闭…');
native.setPaymentApplication(button.dataset.paymentApp,button.getAttribute('aria-checked')!=='true');refreshSoon()});
document.querySelectorAll('[data-channel-info]').forEach(b=>b.onclick=()=>{const key=b.dataset.channelInfo,state=channels[key]||{};if(key==='ocr'&&state.enabled&&captureHealth.enabled&&!captureHealth.ready&&native?.repairCapture){native.repairCapture();return}if(key==='ocr'&&state.enabled&&native?.shakeStatus){native.shakeStatus();return}if(!state.enabled&&state.permitted)revokeChannel(key);else setChannel(key,!state.enabled)});
document.querySelector('.scanner').onkeydown=e=>{if(e.key==='Enter'||e.key===' '){e.preventDefault();viewOrPickImage()}};
document.querySelectorAll('i').forEach(i=>i.setAttribute('aria-hidden','true'));

// The second reference adds dedicated manual entry, statistics and local asset accounts.
let manualStage='category';
let manualType='expense',manualCategory='餐饮',statsType='expense',rankingType='expense',assetsHidden=false,statsReimbursement='',statsSummary=null;
/* 支出分类：按"吃 / 行 / 居家 / 买东西 / 健康文娱 / 人情"铺开 24 个，和小青账、鲨鱼记账
   的默认一级分类密度对齐（两家都是十几到二十几个一级类，再往下挂二级）。
   顺序即默认展示顺序，最常用的几类排在前面；图标全部取自随包的 FA6 Free Solid。 */
const expenseCategories=[['餐饮','utensils'],['买菜','carrot'],['零食','cookie-bite'],['饮品','mug-hot'],['交通','bus'],['打车','taxi'],['加油','gas-pump'],['停车','square-parking'],['购物','bag-shopping'],['服饰','shirt'],['数码','mobile-screen'],['日用','basket-shopping'],['居住','house'],['水电','bolt'],['物业','building'],['通讯','phone'],['医疗','kit-medical'],['健身','dumbbell'],['娱乐','gamepad'],['旅行','plane'],['教育','graduation-cap'],['人情','gift'],['宠物','paw'],['其他','ellipsis']];
const incomeCategories=[['工资','briefcase'],['奖金','trophy'],['兼职外快','laptop'],['销售所得','store'],['稿费','pen-nib'],['补贴','coins'],['红包','envelope-open-text'],['礼物','gift'],['退款','rotate-left'],['理财收益','chart-line'],['报销入账','file-invoice'],['其他收入','ellipsis']];
const chartColors=['#48b99c','#87baff','#a6d0ff','#a8e4d6','#c5b9ff','#d9deeb'];
/* 常用前置：两家成熟 App 都把高频分类放前面。这里用已加载账单里的出现次数推导，
   每次打开面板算一次（不在按键过程中重排，避免宫格跳动）。 */
let categoryRank=null;
function rankCategories(){const counts=new Map();for(const r of records||[])counts.set(r.category,(counts.get(r.category)||0)+1);categoryRank=counts}
function categoryOptions(){const base=[...(manualType==='income'?incomeCategories:expenseCategories),...(customCategories[manualType]||[]).map(name=>[name,categoryIcons[name]||'tag'])];
 if(!categoryRank)return base;
 const used=base.filter(c=>categoryRank.get(c[0])).sort((a,b)=>categoryRank.get(b[0])-categoryRank.get(a[0])).slice(0,8).map(c=>c[0]);
 return used.length<2?base:[...used.map(name=>base.find(c=>c[0]===name)),...base.filter(c=>!used.includes(c[0]))]}
/* 两步式：先选分类，再进金额与键盘。分类页里金额框和键盘都不出现，
   选完分类才把金额、账户/日期、备注、键盘交给用户；顶部胶囊可以退回分类页换一个。 */
function renderManualStage(){
 const screen=$('manual'),panel=$('manual-panel');if(!screen)return;
 for(const node of [screen,panel]){if(!node)continue;node.classList.toggle('stage-category',manualStage==='category');node.classList.toggle('stage-amount',manualStage==='amount')}
 const title=$('manual-sheet-category');if(title)title.textContent=manualCategory;
}
function enterManualAmount(){manualStage='amount';renderManualStage();remember()}
/* 返回第一步不是关面板：卡片收起、分类页留着，用户还能改分类再进来。 */
function backToManualCategories(){manualStage='category';renderManualStage();remember()}
function beginManual(reset=true){
 if(manualOpen)return;if(manualClosing)closeManual(false);closeSheet(false);if(recordPanelOpen)closeRecordPanel(false);
 rankCategories();
 if(reset){manualType='expense';manualCategory=lastUsedCategory('expense')||'餐饮';manualStage='category';$('manual-form').reset();$('manual-note-count').textContent='0/500';const noteRow=$('manual-note-row');if(noteRow)noteRow.hidden=true;const noteToggle=$('manual-note-toggle');if(noteToggle)noteToggle.setAttribute('aria-expanded','false')}drawCategories();renderManualStage();
 manualReturnControl=lastControl;manualAnchor=clickOrigin()||capsuleBounds();manualHome=document.createComment('manual-home');$('manual').before(manualHome);$('manual-panel').querySelector('.manual-panel-content').append($('manual'));
 RecordExperience.manualFields(reset);manualOpen=true;$('manual-panel').hidden=false;$('manual-shade').hidden=false;PanelFocus.activate($('manual-panel'),manualReturnControl);
 FluidMotion.run($('manual-panel'),manualAnchor,false,()=>{$('manual-panel').focus({preventScroll:true})},$('manual-shade'));remember();
}
function closeManual(animate=true){
 if(!manualOpen&&!manualClosing)return;manualOpen=false;manualClosing=true;
 const finish=()=>{FluidMotion.stop($('manual-panel'));$('manual-panel').hidden=true;$('manual-shade').hidden=true;if(manualHome){manualHome.replaceWith($('manual'));manualHome=null}manualClosing=false;PanelFocus.release($('manual-panel'));remember()};
 if(animate)FluidMotion.run($('manual-panel'),manualAnchor,true,finish,$('manual-shade'));else finish();
}
$('manual-shade').onclick=()=>closeManual();
$('manual').querySelector('.back').onclick=()=>{if(!manualOpen){go('ledger');return}if(manualStage==='amount'){backToManualCategories();return}closeManual()};
$('manual-sheet-close').onclick=()=>backToManualCategories();
/* 日期选择：原生 datetime-local 在 HyperOS 上是一个蓝灰系统弹窗，和主题完全两个世界。
   这里换成自带日历：今天/昨天/前天快选 + 周一为首列的一个月网格，选中态用主题绿。 */
function openManualDatePicker(current){
 const saved=Number.isFinite(current)?new Date(current):new Date();
 const picked=new Date(saved);let view=new Date(saved.getFullYear(),saved.getMonth(),1);
 const sameDay=(a,b)=>a.getFullYear()===b.getFullYear()&&a.getMonth()===b.getMonth()&&a.getDate()===b.getDate();
 showSheet('选择日期','<div class="date-picker" id="date-picker"></div>');
 function draw(){
  const first=new Date(view.getFullYear(),view.getMonth(),1);
  const offset=(first.getDay()+6)%7;
  const start=new Date(first);start.setDate(1-offset);
  const today=new Date();let cells='';
  for(let i=0;i<42;i++){
   const day=new Date(start);day.setDate(start.getDate()+i);
   const classes=['date-cell'];
   if(day.getMonth()!==view.getMonth())classes.push('other');
   if(sameDay(day,today))classes.push('today');
   if(sameDay(day,picked))classes.push('picked');
   cells+=`<button type="button" class="${classes.join(' ')}" data-date="${new Date(day.getFullYear(),day.getMonth(),day.getDate()).getTime()}">${day.getDate()}</button>`;
  }
  const grid=$('date-picker');
  grid.innerHTML=`<div class="date-picker-head"><button type="button" aria-label="上个月" data-shift="-1"><i class="fa-solid fa-chevron-left" aria-hidden="true"></i></button><b>${view.getFullYear()}年${view.getMonth()+1}月</b><button type="button" aria-label="下个月" data-shift="1"><i class="fa-solid fa-chevron-right" aria-hidden="true"></i></button></div><div class="date-week">${['一','二','三','四','五','六','日'].map(w=>`<span>${w}</span>`).join('')}</div><div class="date-grid">${cells}</div><div class="date-quick"><button type="button" data-days="0">今天</button><button type="button" data-days="1">昨天</button><button type="button" data-days="2">前天</button></div><div class="sheet-actions"><button type="button" data-cancel>取消</button><button class="primary" type="button" data-ok>选好了</button></div>`;
  // 一个月最多跨 6 周；最后一整周都不属于本月时删掉，日历不会拖出一条空行。
  const lastWeek=[...grid.querySelectorAll('.date-grid .date-cell')].slice(-7);
  if(lastWeek.every(cell=>cell.classList.contains('other')))lastWeek.forEach(cell=>cell.remove());
  grid.querySelectorAll('[data-shift]').forEach(b=>b.onclick=()=>{view=new Date(view.getFullYear(),view.getMonth()+Number(b.dataset.shift),1);draw()});
  grid.querySelectorAll('[data-date]').forEach(b=>b.onclick=()=>{const d=new Date(Number(b.dataset.date));picked.setFullYear(d.getFullYear(),d.getMonth(),d.getDate());view=new Date(d.getFullYear(),d.getMonth(),1);draw()});
  grid.querySelectorAll('[data-days]').forEach(b=>b.onclick=()=>{const d=new Date();d.setDate(d.getDate()-Number(b.dataset.days));picked.setFullYear(d.getFullYear(),d.getMonth(),d.getDate());view=new Date(d.getFullYear(),d.getMonth(),1);draw()});
  grid.querySelector('[data-cancel]').onclick=()=>closeSheet();
  grid.querySelector('[data-ok]').onclick=()=>{const next=new Date(picked.getFullYear(),picked.getMonth(),picked.getDate(),saved.getHours(),saved.getMinutes());RecordExperience.setManualDate(next.getTime());closeSheet();remember()};
  grid.querySelector('.date-cell.picked')?.focus({preventScroll:true});
 }
 draw();
}
function clearManualAmount(){$('manual-amount').value='';remember()}
function manualKey(key){const input=$('manual-amount');let value=input.value;if(key==='backspace')value=value.slice(0,-1);else if(key==='.') {if(value.includes('.'))return;value=(value||'0')+'.'}else{const next=value+key;if(next.length>14||next.includes('.')&&next.split('.')[1].length>2)return;value=next.replace(/^0+(?=\d)/,'')}input.value=value;remember()}

// 折叠态只渲染 8 个分类：DOM 节点数就是无障碍树的规模，12 个 × 4 节点在开启读屏后
// 每次重建都要重新物化。展开时再补全，选中项始终保留在可见范围内。
function drawCategories(){const options=categoryOptions();if(!options.some(c=>c[0]===manualCategory))manualCategory=options[0][0];
 const visible=options,grid=$('category-grid');
 // 分类少于一屏（收入 12 项）时把宫格在剩余高度里居中，否则页面下半截是空白的；
 // 视口太矮就不居中，免得居中的内容顶出可滚动区域。

 grid.innerHTML=visible.map(([name,icon])=>`<button type="button" class="category-choice ${name===manualCategory?'active':''}" data-category="${escapeText(name)}" aria-pressed="${name===manualCategory}"><span><i class="fa-solid fa-${icon}" aria-hidden="true"></i></span>${escapeText(name)}</button>`).join('');grid.querySelectorAll('button').forEach(b=>b.onclick=()=>{manualCategory=b.dataset.category;drawCategories();if(manualStage==='amount'){renderManualStage();return}enterManualAmount();$('manual-amount').focus({preventScroll:true})});
 document.querySelectorAll('#manual-type button').forEach(b=>b.classList.toggle('active',b.dataset.type===manualType))}
document.querySelectorAll('#manual-type button').forEach(b=>b.onclick=()=>{manualType=b.dataset.type;manualCategory=lastUsedCategory(manualType)||(manualType==='income'?'工资':'餐饮');drawCategories();RecordExperience.manualFields();renderManualStage();remember()});
$('manual-form').oninput=()=>{$('manual-note-count').textContent=$('manual-note').value.length+'/500';remember()};
$('manual-form').onsubmit=e=>{e.preventDefault();const amount=$('manual-amount').value;if(!/^\d+(\.\d{1,2})?$/.test(amount)||Number(amount)<=0){notify('请输入大于零、最多两位小数的金额');$('manual-amount').focus();return}if(!native){notify('请在 Android 应用中保存账单');return}const result=JSON.parse(native.save(JSON.stringify({id:0,amount,direction:manualType==='income'?'INCOME':'EXPENSE',merchant:manualCategory,category:manualCategory,...RecordExperience.manualValues(),note:$('manual-note').value,confirmDuplicate:false})));if(!result.ok){notify(result.error||'保存失败');return}month=localMonth(RecordExperience.manualValues().occurredAt);filter=manualType;$('manual-form').reset();refresh();go('ledger');notify('保存成功')};
$('manual-note-toggle').onclick=()=>{const row=$('manual-note-row'),open=row.hidden;row.hidden=!open;$('manual-note-toggle').setAttribute('aria-expanded',String(open));if(open)$('manual-note').focus({preventScroll:true});remember()};
$('manual-import-chip').onclick=()=>{newDraft();go('import');pickImage()};
$('manage-category').onclick=()=>{showSheet('管理分类',`<label class="sheet-copy" for="new-category-name">新增${manualType==='income'?'收入':'支出'}分类</label><input class="month-input" id="new-category-name" maxlength="20" placeholder="分类名称"/><div class="sheet-actions"><button onclick="closeSheet()">取消</button><button class="primary" id="save-category">添加分类</button></div><div id="custom-category-list"></div>`);$('save-category').onclick=()=>{const name=$('new-category-name').value.trim();if(!name){notify('请输入分类名称');return}if(!native){notify('请在 Android 应用中管理分类');return}const result=JSON.parse(native.addCategory(name,manualType,'tag'));if(!result.ok){notify(result.error||'添加失败');return}manualCategory=name;refresh();drawCategories();closeSheet();remember()};$('custom-category-list').innerHTML=(customCategories[manualType]||[]).map(name=>`<div class="sheet-row custom-category-row"><span class="custom-category-name"><i class="fa-solid fa-${escapeText(categoryIcons[name]||'tag')}" aria-hidden="true"></i>${escapeText(name)}</span><span class="custom-category-actions"><button data-pick-icon="${escapeText(name)}">图标</button><button data-remove-category="${escapeText(name)}">删除</button></span></div>`).join('');
 $('custom-category-list').querySelectorAll('[data-remove-category]').forEach(b=>b.onclick=()=>{const result=JSON.parse(native.deleteCategory(b.dataset.removeCategory,manualType));if(result.ok){refresh();drawCategories();closeSheet()}else notify(result.error||'删除失败')});
 $('custom-category-list').querySelectorAll('[data-pick-icon]').forEach(b=>b.onclick=()=>showIconPicker(b.dataset.pickIcon))};
const categoryAliases=[
 [/停车|泊车/,'square-parking'],[/高速|路桥|过路|通行/,'road'],[/母婴|亲子|育儿|奶粉|宝宝/,'baby'],[/宠物/,'paw'],
 [/咖啡|茶饮|奶茶/,'mug-saucer'],[/餐|美食|饮食|食品|外卖|零食|吃饭/,'utensils'],[/交通|打车|公交|地铁|出行|车费/,'bus'],
 [/汽车|加油|充电|养车/,'car'],[/购物|网购|数码|电器|淘宝|拼多多/,'bag-shopping'],[/日用|生活用品|超市/,'basket-shopping'],
 [/服饰|衣|鞋|包|配饰/,'shirt'],[/医疗|药|健康|看病/,'briefcase-medical'],[/教育|学习|培训|书/,'graduation-cap'],
 [/居住|住房|房租|物业|家居/,'house'],[/生活缴费|水电|燃气|电费/,'bolt'],[/通讯|通信|话费|网络/,'phone'],[/娱乐|游戏|电影/,'gamepad'],
 [/运动|健身/,'dumbbell'],[/旅行|旅游|酒店/,'suitcase'],[/美容|护肤|美妆/,'spa'],[/红包/,'envelope'],
 [/人情|礼物|礼品|赠/,'gift'],[/转账/,'money-bill-transfer'],[/工资|薪资/,'wallet'],[/奖金|奖励/,'award'],[/退款|退货/,'rotate-left'],
 [/投资|理财|利息/,'chart-line'],[/办公|工作/,'briefcase']
];
function iconForCategory(name){const picked=categoryIcons[String(name||'').trim()];if(picked)return picked;const value=String(name||'其他').trim(),parent=value.split(/\s*[/／]\s*/)[0];return [...expenseCategories,...incomeCategories].find(c=>c[0]===parent)?.[1]||categoryAliases.find(([pattern])=>pattern.test(parent))?.[1]||categoryAliases.find(([pattern])=>pattern.test(value))?.[1]||''}
/* 自定义分类的图标选择：只列出随包 FA6 Free Solid 里确认有字形的类名，
   避免出现空白方块。图标写进 custom_categories.icon（v15 迁移新增列）。 */
const PICKABLE_ICONS=['tag','utensils','cake','coffee','cookie-bite','carrot','fish','bone','seedling','water','bus','taxi','car','train','subway','gas-pump','square-parking','bag-shopping','basket-shopping','shirt','glasses','mobile-screen','tv','house','bolt','building','phone','kit-medical','dumbbell','gamepad','plane','guitar','ticket','theater-masks','graduation-cap','book','gift','paw','heart','star','wallet','store','briefcase','trophy','chart-line','coins','receipt','credit-card'];
function showIconPicker(name){
 const current=categoryIcons[name]||'tag';
 showSheet(`「${escapeText(name)}」的图标`,`<div class="icon-picker">${PICKABLE_ICONS.map(icon=>`<button type="button" class="icon-choice ${icon===current?'active':''}" data-icon="${icon}" aria-label="${icon}" aria-pressed="${icon===current}"><i class="fa-solid fa-${icon}" aria-hidden="true"></i></button>`).join('')}</div>`);
 document.querySelectorAll('.icon-choice').forEach(b=>b.onclick=()=>{
  if(!native){notify('请在 Android 应用中修改图标');return}
  const result=JSON.parse(native.setCategoryIcon(name,manualType,b.dataset.icon));
  if(!result.ok){notify(result.error||'图标保存失败');return}
  categoryIcons[name]=b.dataset.icon;refresh();drawCategories();closeSheet();notify('图标已更新');
  if($('manage-category'))$('manage-category').onclick();
 });
}
function categoryBadge(name){const icon=iconForCategory(name),key=icon||String(name||'其他'),tone=Array.from(key).reduce((sum,c)=>sum+c.codePointAt(0),0)%5;return `<span class="circle category-icon category-tone-${tone}">${icon?`<i class="fa-solid fa-${icon}" aria-hidden="true"></i>`:`<span class="category-initial" aria-hidden="true">${escapeText(Array.from(String(name||'其他'))[0])}</span>`}</span>`}

function categoryTotals(list){const groups={};list.forEach(r=>groups[r.category]=(groups[r.category]||0)+statisticalAmount(r));return Object.entries(groups).sort((a,b)=>b[1]-a[1]).map(([name,amount])=>({name,amount}))}
function statsRecords(){return monthRecords().filter(r=>!statsReimbursement||!!r.requiresReimbursement===(statsReimbursement==='required'))}
function statsCategories(type){return statsSummary?.categories?.filter(r=>r.direction===(type==='income'?'INCOME':'EXPENSE'))||categoryTotals(statsRecords().filter(r=>r.direction===(type==='income'?'INCOME':'EXPENSE')))}
function drawStats(){
 let failed=false;statsSummary=null;
 if(native?.statistics){try{const result=JSON.parse(native.statistics(month,statsReimbursement));if(!result.ok)throw Error(result.error);statsSummary=result.summary}catch(_){failed=true;statsSummary={totals:{income:0,expense:0,incomeCount:0,expenseCount:0},categories:[],previous:{income:0,expense:0}}}}
 const list=statsRecords(),subset=statsType==='all'?list:list.filter(r=>r.direction===(statsType==='income'?'INCOME':'EXPENSE')),totals=statsSummary?.totals||sums(list),total=statsType==='all'?totals.income+totals.expense:totals[statsType],count=statsSummary?(statsType==='all'?totals.incomeCount+totals.expenseCount:totals[statsType+'Count']):subset.length;
 let data=statsType==='all'?[{name:'支出',amount:totals.expense},{name:'收入',amount:totals.income}].filter(d=>d.amount):statsCategories(statsType);
 const [y,m]=month.split('-'),name=statsType==='income'?'收入':statsType==='all'?'收支':'支出';$('stats-month').textContent=`${y}年${Number(m)}月`;
 $('stats-label').textContent='总'+name;$('analysis-label').textContent='本月'+name+'总计';$('stats-total').textContent='¥ '+money(total);$('analysis-total').innerHTML='<small>¥</small> '+money(total);$('stats-count').textContent=`共 ${count} 笔`;
 const previous=localMonth(new Date(Number(y),Number(m)-2,1).getTime()),previousTotals=statsSummary?.previous,prior=previousTotals?(statsType==='all'?previousTotals.income+previousTotals.expense:previousTotals[statsType]):records.filter(r=>r.state==='POSTED'&&localMonth(r.occurredAt)===previous&&(!statsReimbursement||!!r.requiresReimbursement===(statsReimbursement==='required'))&&(statsType==='all'||r.direction===(statsType==='income'?'INCOME':'EXPENSE'))).reduce((s,r)=>s+statisticalAmount(r),0);
 $('stats-change').textContent=failed?'统计读取失败，请重新切换筛选重试':prior?`较上月${total>=prior?'增加':'减少'} ${Math.abs((total-prior)/prior*100).toFixed(0)}%`:'暂无上月数据可比较';
 const labels=data.length>6?[...data.slice(0,5),{name:'其他分类',amount:data.slice(5).reduce((s,d)=>s+d.amount,0)}]:data;let end=0;
 $('donut').style.background=total?'conic-gradient('+labels.map((d,i)=>{const start=end;end+=d.amount/total*100;return `${chartColors[i%chartColors.length]} ${start}% ${end}%`}).join(',')+')':'#e6edf2';
 $('chart-labels').innerHTML=labels.map((d,i)=>`<div class="legend-row"><i class="dot" style="background:${chartColors[i%chartColors.length]}" aria-hidden="true"></i><span>${escapeText(d.name)}</span><span>${(d.amount/(total||1)*100).toFixed(0)}%</span></div>`).join('')||'<span class="muted small">暂无分类数据</span>';
 const ranked=statsCategories(rankingType),rankTotal=ranked.reduce((s,d)=>s+d.amount,0);
 $('ranking').innerHTML=ranked.map((d,i)=>`<button type="button" data-ranking-category="${escapeText(d.name)}" class="category-row ranking-row" aria-label="查看${escapeText(d.name)}${rankingType==='income'?'收入':'支出'}明细">${categoryBadge(d.name)}<span class="category-middle ranking-info"><span class="category-name">${escapeText(d.name)}</span><span class="progress-row"><span class="progress"><i style="width:${d.amount/(rankTotal||1)*100}%;background:${chartColors[i%chartColors.length]}"></i></span><span class="percentage">${(d.amount/(rankTotal||1)*100).toFixed(0)}%</span></span></span><span class="category-amount">¥ ${money(d.amount)}</span><span class="chevron" aria-hidden="true">›</span></button>`).join('')||'<div class="empty-state">本月暂无这类账单</div>';
 $('ranking').querySelectorAll('[data-ranking-category]').forEach(b=>b.onclick=()=>showCategoryDetails(b.dataset.rankingCategory,rankingType));
 document.querySelectorAll('#stats-type button').forEach(b=>{b.classList.toggle('active',b.dataset.type===statsType);b.setAttribute('aria-pressed',String(b.dataset.type===statsType))});
 document.querySelectorAll('#stats-reimbursement button').forEach(b=>b.setAttribute('aria-pressed',String(b.dataset.reimbursement===statsReimbursement)));
 $('stats-reimbursement-value').textContent=statsReimbursement==='required'?'需要报销':statsReimbursement==='notRequired'?'不需要报销':'报销：全部';
 document.querySelectorAll('#ranking-type button').forEach(b=>{b.classList.toggle('active',b.dataset.type===rankingType);b.setAttribute('aria-pressed',String(b.dataset.type===rankingType))});
}
function showCategoryDetails(category,type){
 let list=[],more=false;
 function load(){if(native?.statisticsRecords){try{const result=JSON.parse(native.statisticsRecords(month,category,type==='income'?'INCOME':'EXPENSE',list.length,statsReimbursement));if(!result.ok)throw Error();list.push(...result.records.filter(r=>r.state==='POSTED'));more=result.hasMore}catch(_){notify('明细读取失败');return}}else list=statsRecords().filter(r=>r.category===category&&r.direction===(type==='income'?'INCOME':'EXPENSE')).sort((a,b)=>b.occurredAt-a.occurredAt||b.id-a.id);draw()}
 function draw(){const summary=statsCategories(type).find(r=>r.name===category);showSheet(`${category} · ${type==='income'?'收入':'支出'}明细`,`<p class="sheet-copy">${month.replace('-','年')}月 · ${summary?.count??list.length} 笔 · 合计 ¥ ${money(summary?.amount??list.reduce((sum,r)=>sum+statisticalAmount(r),0))}</p><div class="category-detail-list">${list.map(r=>`<button type="button" class="category-detail-row" data-category-record="${r.id}">${ledgerIcon(r)}<span><b>${escapeText(r.merchant||'待补全商户')}</b><small>${localTime(r.occurredAt).replace('T',' ')}</small></span><strong>${signedMoney(statisticalAmount(r),type==='income')}</strong><span class="chevron" aria-hidden="true">›</span></button>`).join('')||'<p class="empty-state">暂无账单</p>'}</div>${more?'<button id="category-more" class="load-more-records">加载更多</button>':''}`);$('sheet-content').querySelectorAll('[data-category-record]').forEach(b=>b.onclick=()=>{const anchor=b.getBoundingClientRect();closeSheet();openRecord(Number(b.dataset.categoryRecord),false,anchor)});if($('category-more'))$('category-more').onclick=load}
 load();
}
document.querySelectorAll('#stats-reimbursement button').forEach(button=>button.onclick=()=>{statsReimbursement=button.dataset.reimbursement;$('stats-reimbursement').open=false;drawStats();remember();$('stats-reimbursement').querySelector('summary').focus({preventScroll:true})});
$('stats-reimbursement').onkeydown=e=>{if(e.key==='Escape'){e.preventDefault();e.stopPropagation();$('stats-reimbursement').open=false;$('stats-reimbursement').querySelector('summary').focus({preventScroll:true})}};
document.addEventListener('click',e=>{if(!e.target.closest('#stats-reimbursement'))$('stats-reimbursement').open=false});
document.querySelectorAll('#bill-reimbursement-editor [data-reimbursement]').forEach(button=>button.onclick=()=>{document.querySelectorAll('#bill-reimbursement-editor [data-reimbursement]').forEach(item=>item.setAttribute('aria-pressed',String(item===button)));document.getElementById('bill-reimbursement-editor').dispatchEvent(new Event('input',{bubbles:true}));remember()});
document.querySelectorAll('#stats-type button').forEach(b=>b.onclick=()=>{statsType=b.dataset.type;if(statsType!=='all')rankingType=statsType;drawStats();remember()});document.querySelectorAll('#ranking-type button').forEach(b=>b.onclick=()=>{rankingType=b.dataset.type;drawStats();remember()});
function chooseStatsMonth(){$('month').click()}
// The same month selector drives the ledger and statistics from one real data set.
const accountStyles={bank:['credit-card','#fa5469','#ffe8eb'],alipay:['alipay','#fff','#2199ff'],wechat:['weixin','#fff','#22cc86'],cash:['wallet','#fa6b32','#ffeadf'],custom:['wallet','#2488ed','#e6f1ff']};
function accountBank(kind){return bankOptions.find(bank=>bank.kind===kind)}
function accountSymbol(kind){
 const bank=accountBank(kind);if(bank)return `<img class="account-bank-logo" src="${escapeText(bank.icon)}" alt="" width="36" height="36"/>`;
 if(kind==='wechat'||kind==='alipay')return `<img class="account-bank-logo" src="payment-brands/${kind==='alipay'?'alipay-square':kind}.png" alt="" width="36" height="36"/>`;
 const [icon,color,bg]=accountStyles[kind]||accountStyles.custom;
 return `<i class="fa-solid fa-${icon}" style="color:${color}" aria-hidden="true"></i>`;
}
function accountDefaultRoles(account){return [account.isDefault?'通用默认':'',account.isWechatDefault?'微信默认':'',account.isAlipayDefault?'支付宝默认':''].filter(Boolean)}
function drawAssets(){AccountExperience.assets()}
$('hide-assets').onclick=()=>{assetsHidden=!assetsHidden;drawAssets();remember()};
$('add-account').onclick=()=>editAccount();
function editAccount(id=0){AccountExperience.edit(id)}

function applySearch(){clearTimeout(searchTimer);query=$('ledger-search').value.slice(0,200);viewLimit=60;refresh()}
function setSearchOpen(open,returnFocus=true){
 clearTimeout(searchTimer);searching=open;
 const header=$('search-toggle').closest('header');
 header.classList.toggle('is-searching',open);$('ledger-search-form').hidden=!open;
 $('search-toggle').setAttribute('aria-expanded',String(open));
 if(open){$('ledger-search').focus();return}
 $('ledger-search').blur();$('ledger-search').value='';$('search-clear').hidden=true;
 query='';viewLimit=60;refresh();
 if(returnFocus)$('search-toggle').focus({preventScroll:true});
}
$('search-toggle').onclick=()=>setSearchOpen(true);
$('search-cancel').onclick=()=>setSearchOpen(false);
$('search-clear').onclick=()=>{$('ledger-search').value='';$('search-clear').hidden=true;applySearch();$('ledger-search').focus()};
$('ledger-search').oninput=()=>{$('search-clear').hidden=!$('ledger-search').value;clearTimeout(searchTimer);searchTimer=setTimeout(applySearch,180)};
$('ledger-search-form').onsubmit=e=>{e.preventDefault();applySearch();$('ledger-search').blur()};
$('ledger-search-form').onkeydown=e=>{if(e.key==='Escape'){e.preventDefault();setSearchOpen(false)}};
refresh();drawCategories();drawStats();drawAssets();RecordExperience.init();AccountExperience.init();
const summaryCard=document.querySelector('#ledger .balance');if(summaryCard){summaryCard.setAttribute('role','button');summaryCard.tabIndex=0;summaryCard.onclick=e=>{if(!e.target.closest('button')){lastControl=summaryCard;lastControlAt=Date.now();showTrendDetails()}};summaryCard.onkeydown=e=>{if((e.key==='Enter'||e.key===' ')&&e.target===summaryCard){e.preventDefault();lastControl=summaryCard;lastControlAt=Date.now();showTrendDetails()}}}

$('record-shade').onclick=()=>cancelEditor();

BillLabels.bind();

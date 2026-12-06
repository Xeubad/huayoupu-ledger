'use strict';
window.LedgerExport=(()=>{
 function prepare(mode,from='',through=''){
  if(mode==='all'||(mode==='range'&&from&&through&&from<=through)){
   if(!window.LedgerNative?.prepareCsvExport){window.LedgerUI.event('csvExportError',{message:'请在 Android 应用中导出',mode,from,through});return}
   LedgerNative.prepareCsvExport(mode,from,through);return
  }
  window.LedgerUI.event('csvExportError',{message:'开始日期不能晚于结束日期',mode,from,through});
 }
 function result(value){
  const preview=typeof value==='string'?JSON.parse(value):value;
  if(!preview?.ok){window.LedgerUI.event('csvExportError',{message:preview?.error||'账单导出失败',mode:preview?.mode,from:preview?.from,through:preview?.through});return}
  window.showCsvExportPreview(preview);
 }
 return {prepare,result};
})();

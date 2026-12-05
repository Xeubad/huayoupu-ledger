'use strict';
// Custom sheets retain their existing geometry and motion. This also covers
// Android 11 WebViews without native inert support.
window.PanelFocus=(()=>{
 let active=null,trigger=null,generation=0;
 // The panel's open morph runs 420ms; the workspace freeze lands after it.
 const FREEZE_DELAY=520;
 const workspace=()=>document.querySelector('.workspace');
 const controls=()=>active?[...active.querySelectorAll('button,input,select,textarea,a[href],[tabindex]')].filter(e=>!e.disabled&&e.tabIndex>=0&&e.getClientRects().length&&getComputedStyle(e).visibility!=='hidden'):[];
 const nestedDialog=()=>!!document.querySelector('dialog[open]');
 function focus(){if(active&&!nestedDialog())active.focus({preventScroll:true})}
 document.addEventListener('focusin',e=>{if(active&&!nestedDialog()&&!active.contains(e.target))focus()},true);
 document.addEventListener('keydown',e=>{
  if(!active||nestedDialog())return;
  if(e.key==='Escape'){e.preventDefault();window.LedgerUI?.back();return}
  if(e.key!=='Tab')return;
  const list=controls(),first=list[0],last=list[list.length-1];
  if(!first){e.preventDefault();focus();return}
  if(e.shiftKey&&(document.activeElement===first||document.activeElement===active)){e.preventDefault();last.focus()}
  else if(!e.shiftKey&&(document.activeElement===last||!active.contains(document.activeElement))){e.preventDefault();first.focus()}
 },true);
 // Freezing the page behind the panel means `inert` plus aria-hidden on every
 // row of the visible list. That write is cheap on its own, but it invalidates
 // the whole subtree: measured 28ms of style work on desktop at 20x CPU
 // throttle, and with an accessibility service bound the WebView must also
 // re-walk the node tree it just froze. Paid synchronously it delayed the
 // panel's first frame by 167ms, which is the stall felt when tapping +.
 // The page stays unreachable either way: the focus trap below redirects any
 // focus that lands outside the panel while the freeze is still pending.
 function freeze(panel){
  const token=++generation,element=workspace();
  const apply=()=>{
   if(token!==generation||active!==panel)return;
   element.inert=true;element.setAttribute('aria-hidden','true');
  };
  // An idle callback alone is not enough: the thread goes idle between two
  // animation frames, so the freeze landed in the middle of the morph and
  // stretched that frame instead. Wait for the morph itself to finish.
  const morph=typeof panel.getAnimations==='function'?panel.getAnimations()[0]:null;
  if(morph?.finished)morph.finished.then(apply,apply);
  else setTimeout(apply,FREEZE_DELAY);
 }
 return {
  activate(panel,control){
   active=panel;trigger=control?.isConnected?control:document.activeElement;
   focus();freeze(panel);
  },
  release(panel){
   if(active!==panel)return;
   const previous=trigger;active=null;trigger=null;generation++;
   workspace().inert=false;workspace().removeAttribute('aria-hidden');
   if(previous?.isConnected&&previous.getClientRects().length)previous.focus({preventScroll:true});
  },
 };
})();

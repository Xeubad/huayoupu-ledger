/* One place that keeps bottom panels inside the *visual* viewport.
 *
 * Android runs this WebView with windowSoftInputMode="adjustResize", so the IME
 * shrinks the layout viewport while sheets keep their authored 88dvh/92% caps.
 * A percentage cap resolves against the initial containing block, which some
 * WebView builds never shrink for the keyboard, so a panel can end up taller than
 * the visible area and its last fields look missing. Publishing --vvh from
 * visualViewport lets the stylesheet cap with min(…, var(--vvh, 100dvh)) instead
 * of guessing, and the focusin hook scrolls the field the user is typing in back
 * into view when the panel is too short to show everything.
 */
const ViewportFit=(()=>{
 const SHELLS='#record-panel,#manual-panel,#sheet';
 function visualHeight(){const vv=window.visualViewport;const h=vv&&vv.height?vv.height:innerHeight;return Number.isFinite(h)&&h>0?Math.round(h):0}
 function sync(){
  const height=visualHeight();if(!height)return;
  document.documentElement.style.setProperty('--vvh',height+'px');
 }
 // Breathing room so the field is not flush against the keyboard edge.
 const MARGIN=12;
 function reveal(target){
  if(!(target instanceof HTMLElement)||target.type==='hidden')return;
  const shell=target.closest(SHELLS);if(!shell)return;
  // A shell that already fits needs nothing; scrolling it here would fight the
  // user's own scrolling and could hide the field they just tapped.
  if(shell.scrollHeight-shell.clientHeight<1)return;
  const box=shell.getBoundingClientRect();
  const rect=target.getBoundingClientRect();
  const bottom=box.bottom-MARGIN,top=box.top+MARGIN;
  if(rect.bottom<=bottom&&rect.top>=top)return;
  const delta=rect.bottom>bottom?rect.bottom-bottom:rect.top-top;
  shell.scrollTop+=delta;
 }
 function install(){
  sync();
  const vv=window.visualViewport;
  if(vv){vv.addEventListener('resize',sync,{passive:true});vv.addEventListener('scroll',sync,{passive:true})}
  addEventListener('orientationchange',sync,{passive:true});
  addEventListener('pageshow',sync,{passive:true});
  // Deferred one frame: the browser updates visualViewport after the IME finishes
  // animating, so measuring synchronously still sees the pre-keyboard geometry.
  document.addEventListener('focusin',event=>{const target=event.target;requestAnimationFrame(()=>requestAnimationFrame(()=>reveal(target)))},true);
 }
 if(document.readyState==='loading')addEventListener('DOMContentLoaded',install,{once:true});else install();
 return {sync,reveal};
})();

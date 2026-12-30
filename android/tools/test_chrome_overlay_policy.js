// Tests actual page-side policy with deterministic DOM fixtures (not rendered UI).
const fs=require('node:fs'),vm=require('node:vm'),assert=require('node:assert/strict');
const code=fs.readFileSync('android/app/src/main/assets/kinox_chrome_overlay.js','utf8');
class Style {
  constructor(){this.p=new Map();this.cssText='';}
  getPropertyValue(k){return this.p.get(k)?.[0]||'';}
  getPropertyPriority(k){return this.p.get(k)?.[1]||'';}
  setProperty(k,v,p=''){this.p.set(k,[v,p]);}
  removeProperty(k){this.p.delete(k);}
}
function test(supports) {
  const W=390,H=780,all=[];
  function node(tag){ const n={tagName:tag,style:new Style(),attrs:{},isConnected:true,nodeType:1,parentElement:null,
    setAttribute(k,v){this.attrs[k]=v},hasAttribute(k){return k in this.attrs},append(...ns){ns.forEach(x=>{x.parentElement=this;x.isConnected=true})},
    remove(){this.isConnected=false},getBoundingClientRect(){let t=0;if(tag==='footer')t=H-36-(parseFloat(this.style.getPropertyValue('bottom'))||0);else if(tag==='header')t=parseFloat(this.style.getPropertyValue('top'))||0; return {top:t,bottom:t+36,width:W,height:36};}};all.push(n);return n; }
  const html=node('html'),body=node('body'),header=node('header'),footer=node('footer'); html.append(body);body.append(header,footer);
  header.style.setProperty('top','0px');footer.style.setProperty('bottom','0px');
  const document={body,documentElement:html,createElement:node,createElementNS:(_,t)=>node(t),elementsFromPoint(x,y){return [header,footer].filter(n=>{const r=n.getBoundingClientRect();return y>=r.top&&y<=r.bottom})}};
  const window={innerWidth:W,innerHeight:H};
  const ctx={window,document,CSS:{supports:()=>supports},getComputedStyle(n){return {position:['header','footer'].includes(n.tagName)?'fixed':'static',top:n.tagName==='header'?n.style.getPropertyValue('top'):'auto', bottom:n.tagName==='footer'?n.style.getPropertyValue('bottom'):'auto',paddingTop:n.style.getPropertyValue('padding-top')||'0px',paddingBottom:n.style.getPropertyValue('padding-bottom')||'0px',visibility:'visible',display:'block'}},MutationObserver:class{observe(){}disconnect(){}},setTimeout(){return 1},clearTimeout(){},Date};
  vm.runInNewContext(code,ctx);
  const c={enabled:true,width:W,top:58,bottom:70,optical:true,topRect:[12,4,366,48],bottomRect:[16,718,358,54]};
  const optical=()=>all.filter(n=>n.tagName==='div'&&n.isConnected&&n.hasAttribute('data-kinox-chrome-optical'));
  window.__kinoxChromeOverlay(c);
  assert.equal(header.style.getPropertyValue('top'),'58px');
  assert.equal(footer.style.getPropertyValue('bottom'),'70px');
  assert.equal(body.style.getPropertyValue('padding-top'),'58px');
  assert.equal(body.style.getPropertyValue('padding-bottom'),'70px');
  assert.equal(optical().length,supports?2:0);
  if(supports)assert(optical().every(n=>n.style.cssText.includes('pointer-events:none!important')&&n.style.cssText.includes('backdrop-filter:url(#')));
  window.__kinoxChromeOverlay({...c,optical:false});assert.equal(optical().length,0);
  window.__kinoxChromeOverlay({...c,optical:false,bottom:0});
  assert.equal(footer.style.getPropertyValue('bottom'),'0px');assert.equal(body.style.getPropertyValue('padding-bottom'),'0px');
  window.__kinoxChromeOverlay({enabled:false});
  assert.equal(header.style.getPropertyValue('top'),'0px');assert.equal(footer.style.getPropertyValue('bottom'),'0px');
  assert.equal(body.style.getPropertyValue('padding-top'),'');
}
test(true);test(false);
console.log('PASS actual chrome overlay policy: edge controls, page insets, optical fallback and fullscreen cleanup');

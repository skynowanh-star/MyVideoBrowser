// Edge-to-edge browser chrome. No screenshots, pixel copies, or input interception.
// The page is the real backdrop. The optional filter only affects the two small
// visible capsules, and is removed during scroll/video/low-resource use.
(function () {
  if (window.__kinoxChromeOverlay) return;
  const NS = 'http://www.w3.org/2000/svg';
  const ID = 'kinox-chrome-refraction-v2';
  let current = null, nodes = [], svg = null, bodyState = null, htmlState = null;
  let moved = new Map(), observer = null, timer = 0, lastGuard = 0, lastGeometry = "";
  function set(el, key, val) { el.style.setProperty(key, val, 'important'); }
  function save(el, key) { return [el.style.getPropertyValue(key), el.style.getPropertyPriority(key)]; }
  function restore(el, key, val) {
    if (val[0]) el.style.setProperty(key, val[0], val[1]); else el.style.removeProperty(key);
  }
  function restoreMoved() {
    moved.forEach((record, el) => {
      if (el.style.getPropertyValue(record.key) === record.applied)
        restore(el, record.key, record.original);
    }); moved.clear();
  }
  function restoreBody() {
    if (bodyState) {
      for (const key of ['padding-top','padding-bottom'])
        if (bodyState.el.style.getPropertyValue(key)===bodyState[key+'-applied']) restore(bodyState.el,key,bodyState[key]);
      bodyState = null;
    }
    if (htmlState) {
      for (const key of ['scroll-padding-top','scroll-padding-bottom'])
        if (htmlState.el.style.getPropertyValue(key)===htmlState[key+'-applied']) restore(htmlState.el,key,htmlState[key]);
      htmlState = null;
    }
  }
  function removeOptics() {
    nodes.forEach(n => n.remove()); nodes = [];
    if (svg) { svg.remove(); svg = null; }
  }
  function disable() {
    current = null; lastGeometry=""; clearTimeout(timer); timer=0;
    if (observer) { observer.disconnect(); observer=null; }
    restoreMoved(); restoreBody(); removeOptics();
  }
  function cssScale(c) {
    const vw = window.visualViewport ? window.visualViewport.width : window.innerWidth;
    return c.width > 0 ? vw/c.width : 1;
  }
  function reserve(c) {
    if (!document.body || !document.documentElement) return;
    if (!bodyState || bodyState.el !== document.body) {
      restoreBody(); const el=document.body, cs=getComputedStyle(el);
      bodyState={el,'padding-top':save(el,'padding-top'),'padding-bottom':save(el,'padding-bottom'),
        baseTop:parseFloat(cs.paddingTop)||0, baseBottom:parseFloat(cs.paddingBottom)||0};
      const html=document.documentElement;
      htmlState={el:html,'scroll-padding-top':save(html,'scroll-padding-top'),'scroll-padding-bottom':save(html,'scroll-padding-bottom')};
    }
    const k=cssScale(c);
    set(bodyState.el,'padding-top',(bodyState.baseTop+c.top*k)+'px');
    set(bodyState.el,'padding-bottom',(bodyState.baseBottom+c.bottom*k)+'px');
    set(htmlState.el,'scroll-padding-top',(c.top*k)+'px');
    set(htmlState.el,'scroll-padding-bottom',(c.bottom*k)+'px');
    for (const key of ['padding-top','padding-bottom']) bodyState[key+'-applied']=bodyState.el.style.getPropertyValue(key);
    for (const key of ['scroll-padding-top','scroll-padding-bottom']) htmlState[key+'-applied']=htmlState.el.style.getPropertyValue(key);
  }
  // Bounded hit testing, not a document-wide scan. Move only edge-anchored
  // fixed/sticky bars that would overlap the native controls, not dialogs/video.
  function guard(c) {
    if (!current || !document.body) return;
    const k=cssScale(c), vv=window.visualViewport;
    const left=vv?vv.offsetLeft:0, top=vv?vv.offsetTop:0;
    const width=vv?vv.width:window.innerWidth,height=vv?vv.height:window.innerHeight;
    const topReserve=c.top*k,bottomReserve=c.bottom*k;
    restoreMoved();
    const found=new Set(), seen=new Set(), updates=[];
    for (const side of ['top','bottom']) {
      const reserve=side==='top'?topReserve:bottomReserve;
      if (reserve<1) continue;
      seen.clear();
      const ys=side==='top'?[top+2,top+reserve*.6]:[top+height-2,top+height-reserve*.6];
      for (const y of ys) for (const frac of [.12,.5,.88]) {
        const x=left+width*frac;
        for (const hit of document.elementsFromPoint(x,y).slice(0,12)) {
          let el=hit, hops=0;
          while (el && hops++<6 && el!==document.body && el!==document.documentElement) {
            if (!found.has(el) && !seen.has(el) && seen.size<80 &&
                !el.hasAttribute('data-kinox-chrome-optical')) {
              seen.add(el);
              const cs=getComputedStyle(el), r=el.getBoundingClientRect();
              const anchored=(cs.position==='fixed'||cs.position==='sticky') && cs[side]!=='auto';
              const overlapping=side==='top'?r.top<top+reserve&&r.bottom>top:
                r.bottom>top+height-reserve&&r.top<top+height;
              // Skip huge full-screen/modal surfaces and non-visible elements.
              if (anchored && overlapping && r.width>20 && r.height>5 && r.height<height*.45 &&
                  cs.visibility!=='hidden' && cs.display!=='none') {
                const base=parseFloat(cs[side])||0;
                const value=Math.max(base,reserve)+'px';
                found.add(el); updates.push([el,side,value,save(el,side)]);
              }
            }
            el=el.parentElement;
          }
        }
      }
    }
    updates.forEach(([el,key,value,original])=>{
      set(el,key,value); moved.set(el,{key,original,applied:el.style.getPropertyValue(key)});
    });
    lastGuard=Date.now();
  }
  function scheduleGuard() {
    if (!current || current.busy || timer) return;
    timer=setTimeout(()=>{timer=0;if(current&&!current.busy){reserve(current);guard(current);}},Math.max(250,550-(Date.now()-lastGuard)));
  }
  function makeSvg() {
    const s=document.createElementNS(NS,'svg');
    s.setAttribute('aria-hidden','true'); s.setAttribute('data-kinox-chrome-optical','1');
    s.style.cssText='position:fixed;width:0;height:0;pointer-events:none;overflow:hidden';
    const defs=document.createElementNS(NS,'defs'), f=document.createElementNS(NS,'filter');
    f.setAttribute('id',ID); f.setAttribute('x','-5%');f.setAttribute('y','-15%');
    f.setAttribute('width','110%');f.setAttribute('height','130%');
    // Static optical distortion of the actual backdrop; no animation or bitmap.
    const noise=document.createElementNS(NS,'feTurbulence');
    noise.setAttribute('type','fractalNoise');noise.setAttribute('baseFrequency','0.014 0.045');
    noise.setAttribute('numOctaves','1');noise.setAttribute('seed','7');noise.setAttribute('result','lens');
    const warp=document.createElementNS(NS,'feDisplacementMap');
    warp.setAttribute('in','SourceGraphic');warp.setAttribute('in2','lens');
    warp.setAttribute('scale','5');warp.setAttribute('xChannelSelector','R');warp.setAttribute('yChannelSelector','G');
    const blur=document.createElementNS(NS,'feGaussianBlur');blur.setAttribute('stdDeviation','0.8');
    f.append(noise,warp,blur);defs.append(f);s.append(defs);document.documentElement.append(s);return s;
  }
  function optics(c) {
    if (!c.optical || !document.body || typeof CSS==='undefined' ||
        !CSS.supports('backdrop-filter','blur(1px)')) { removeOptics();return; }
    const k=cssScale(c), vv=window.visualViewport, x=vv?vv.offsetLeft:0,y=vv?vv.offsetTop:0;
    if (!svg || !svg.isConnected) { removeOptics();svg=makeSvg(); }
    const filter=CSS.supports('backdrop-filter','url(#'+ID+')')
      ? 'url(#'+ID+') saturate(1.12)' : 'blur(2px) saturate(1.12)';
    while(nodes.length<2) {
      const n=document.createElement('div');n.setAttribute('aria-hidden','true');
      n.setAttribute('data-kinox-chrome-optical','1');document.documentElement.append(n);nodes.push(n);
    }
    [c.topRect,c.bottomRect].forEach((r,i)=>{
      const n=nodes[i];
      if(!r || r[2]<=0 || r[3]<=0) {n.style.display='none';return;}
      n.style.cssText='position:fixed!important;display:block!important;pointer-events:none!important;'+
        'z-index:2147483645!important;background:transparent!important;overflow:hidden!important;'+
        'border-radius:999px!important;left:'+(x+r[0]*k)+'px!important;top:'+(y+r[1]*k)+'px!important;'+
        'width:'+(r[2]*k)+'px!important;height:'+(r[3]*k)+'px!important;backdrop-filter:'+filter+'!important';
    });
  }
  window.__kinoxChromeOverlay=function(c) {
    if (!c || !c.enabled) {disable();return;}
    const previous=current; current=c;
    // Reuse existing nodes and saved style state, including when automatic
    // toolbar visibility changes; only reconcile when configuration changes.
    if (!document.body) return;
    const geometry=[c.width,c.top,c.bottom,cssScale(c)].join(':');
    if(geometry!==lastGeometry || !bodyState || bodyState.el!==document.body) {
      lastGeometry=geometry;reserve(c);guard(c);
    } else if (previous && ((previous.busy && !c.busy) || (!previous.optical && c.optical))) scheduleGuard();
    optics(c);
    if(!observer) {
      observer=new MutationObserver(records=>{
        if(records.some(r=>Array.from(r.addedNodes).some(n=>n.nodeType===1 &&
          !n.hasAttribute('data-kinox-chrome-optical')))) scheduleGuard();
      });
      observer.observe(document.body,{childList:true,subtree:true});
    }
  };
})();

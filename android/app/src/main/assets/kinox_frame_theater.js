// In-place Theater controller: injected at document start, inert until the
// user opens playback. Only parent/selected-child messages on the current
// token are accepted. Never navigate/reload, change src, or transmit media.
(function(){
  if(window.__kinoxFrameAgent) return;
  window.__kinoxFrameAgent=true;
  const TYPE='KINOX_INPLACE_THEATER_V1';
  let session=null;
  function origin(frame){try{return new URL(frame.src,location.href).origin;}catch(e){return '';}}
  function send(target,where,msg){try{target.postMessage(Object.assign({type:TYPE},msg),where);}catch(e){}}
  function parentSend(s,msg){send(window.parent,s.parentOrigin,msg);}
  function childSend(s,msg){if(s.child&&s.child.isConnected)send(s.child.contentWindow,s.childOrigin,msg);}
  function candidates(){
    return Array.from(document.querySelectorAll('video')).filter(v=>{
      const r=v.getBoundingClientRect(),src=(v.currentSrc||v.src||'').toLowerCase();
      return r.width>=100&&r.height>=60&&(v.currentSrc||v.src||v.readyState>=2||v.querySelector('source'))&&
        !(v.muted&&v.loop)&&!(/(banner|advert|doubleclick|vast|promo)/.test(src))&&
        !(Number.isFinite(v.duration)&&v.duration>0&&v.duration<30);
    }).sort((a,b)=>score(b)-score(a));
  }
  function score(v){const r=v.getBoundingClientRect();return (!v.paused&&!v.ended?1e9:0)+(v.readyState>=2?1e8:0)+r.width*r.height;}
  function frames(){
    return Array.from(document.querySelectorAll('iframe')).filter(f=>{
      const r=f.getBoundingClientRect();return f.isConnected&&r.width>=120&&r.height>=68&&/^https?:/.test(f.src)&&
        !/(google|doubleclick|chat|advert)/i.test(f.src);
    }).sort((a,b)=>{const x=a.getBoundingClientRect(),y=b.getBoundingClientRect();return y.width*y.height-x.width*x.height;});
  }
  function full(s,el){
    s.saved.push({el,style:el.getAttribute('style'),controls:el.tagName==='VIDEO'?el.controls:null});
    el.style.setProperty('position','fixed','important');
    el.style.setProperty('inset','0','important');
    el.style.setProperty('width','100vw','important');el.style.setProperty('height','100vh','important');
    el.style.setProperty('max-width','100vw','important');el.style.setProperty('max-height','100vh','important');
    el.style.setProperty('margin','0','important');el.style.setProperty('border','0','important');
    el.style.setProperty('z-index','2147483647','important');el.style.setProperty('background','#000','important');
    if(el.tagName==='VIDEO'){el.controls=false;el.style.setProperty('object-fit','contain','important');}
  }
  function cleanup(s){
    if(!s)return;
    if(s.child)childSend(s,{op:'exit',token:s.token});
    if(s.timer)clearInterval(s.timer);
    if(s.wait)clearTimeout(s.wait);
    if(s.video&&s.frameCallback!=null&&s.video.cancelVideoFrameCallback)try{s.video.cancelVideoFrameCallback(s.frameCallback);}catch(e){}
    if(s.css)s.css.remove();
    if(s.watch){try{s.video.volume=s.watch.volume;if(s.watch.filter)s.video.style.setProperty('filter',s.watch.filter,s.watch.priority);else s.video.style.removeProperty('filter');}catch(e){}}
    s.saved.reverse().forEach(r=>{if(r.style===null)r.el.removeAttribute('style');else r.el.setAttribute('style',r.style);if(r.controls!==null)r.el.controls=r.controls;});
    if(session===s)session=null;
  }
  function create(token,parentOrigin,attempt,start){
    return {token,parentOrigin,attempt,start,saved:[],video:null,child:null,childOrigin:'',timer:0,wait:0,ready:false,frameCallback:null,at:0,lastTime:0,watch:null};
  }
  function ack(s){parentSend(s,{op:'ack',token:s.token});}
  function report(s){
    if(session!==s||!s.video||!s.video.isConnected)return;
    const v=s.video,t=Number.isFinite(v.currentTime)?v.currentTime:0;
    if(!s.ready&&Date.now()-s.at>=100&&v.readyState>=2&&v.videoWidth>0&&!v.paused&&!v.seeking&&t>s.lastTime+.08)s.ready=true;
    parentSend(s,{op:'state',token:s.token,time:t,duration:Number.isFinite(v.duration)?v.duration:0,paused:!!v.paused,ready:s.ready&&v.readyState>=2&&v.videoWidth>0});
  }
  function attachVideo(s,v){
    s.video=v;full(s,v);
    const st=document.createElement('style');
    st.textContent='.ytp-chrome-top,.ytp-chrome-bottom,.jw-controls,.vjs-control-bar,.vjs-big-play-button,.plyr__controls,.art-controls,.dplayer-controller,video::-webkit-media-controls{display:none!important;pointer-events:none!important}';
    (document.head||document.documentElement).appendChild(st);s.css=st;
    // Do not restart a playing/decoded video or seek it to a stale parent time.
    const t=v.currentTime||0;
    if(v.paused&&t<1&&s.start>0&&Number.isFinite(v.duration)&&s.start<v.duration-1)try{v.currentTime=s.start;}catch(e){}
    if(v.paused&&!v.ended)try{const p=v.play();if(p&&p.catch)p.catch(()=>{});}catch(e){}
    s.lastTime=v.currentTime||0;s.at=Date.now();
    ack(s);
    if(v.requestVideoFrameCallback)try{s.frameCallback=v.requestVideoFrameCallback(()=>{if(session===s&&v.isConnected&&!v.seeking){s.ready=true;report(s);}});}catch(e){}
    s.timer=setInterval(()=>report(s),250);report(s);
  }
  function attachChild(s,f,depth){
    const o=origin(f);if(!o||o==='null')return false;
    s.child=f;s.childOrigin=o;full(s,f);
    childSend(s,{op:'enter',token:s.token,attempt:s.attempt,start:s.start,depth});
    return true;
  }
  function select(s,depth){
    if(session!==s)return;
    const v=candidates()[0];
    if(v){attachVideo(s,v);return;}
    const f=depth<3?frames()[0]:null;
    if(f&&attachChild(s,f,depth+1))return;
    // One short retry for a player that is finishing DOM creation.
    if(!s.wait)s.wait=setTimeout(()=>{s.wait=0;if(session===s){const q=candidates()[0];if(q)attachVideo(s,q);}},350);
  }
  function command(s,m){
    if(s.child){childSend(s,{op:'cmd',token:s.token,kind:m.kind,value:m.value});return;}
    const v=s.video;if(!v||!v.isConnected)return;
    const x=Number(m.value);if(!Number.isFinite(x))return;
    try{
      if(m.kind==='playpause'){if(v.paused)v.play().catch(()=>{});else v.pause();}
      else if(m.kind==='play')v.play().catch(()=>{});
      else if(m.kind==='pause')v.pause();
      else if(m.kind==='seekto')v.currentTime=Math.max(0,Math.min(v.duration||x,x));
      else if(m.kind==='seekby')v.currentTime=Math.max(0,Math.min(v.duration||1e9,v.currentTime+x));
      else if(m.kind==='rate'&&x>=.25&&x<=4)v.playbackRate=x;
      else if(m.kind==='loop')v.loop=!!x;
      else if(m.kind==='aspect')v.style.setProperty('object-fit',x?'cover':'contain','important');
      report(s);
    }catch(e){}
  }
  function profile(s,m){
    if(s.child){childSend(s,{op:'profile',token:s.token,vivid:!!m.vivid,volume:m.volume});return;}
    const v=s.video;if(!v)return;
    const volume=Number(m.volume);
    if(!s.watch)s.watch={volume:v.volume,filter:v.style.getPropertyValue('filter'),priority:v.style.getPropertyPriority('filter'),computed:getComputedStyle(v).filter};
    if(m.vivid===true){const old=s.watch.computed&&s.watch.computed!=='none'?s.watch.computed+' ':'';v.style.setProperty('filter',old+'saturate(1.18) contrast(1.04)','important');}
    else if(s.watch.filter)v.style.setProperty('filter',s.watch.filter,s.watch.priority);else v.style.removeProperty('filter');
    if(Number.isFinite(volume)&&volume>=0)v.volume=Math.min(1,volume/100);else v.volume=s.watch.volume;
  }
  window.addEventListener('message',e=>{
    const m=e.data;if(!m||m.type!==TYPE||typeof m.token!=='string'||m.token.length>80)return;
    if(window!==window.top&&e.source===window.parent){
      if(m.op==='enter'&&Number.isSafeInteger(m.attempt)&&Number.isInteger(m.depth)&&m.depth>=0&&m.depth<=3&&/^https?:\/\//.test(e.origin)){
        cleanup(session);session=create(m.token,e.origin,m.attempt,Number(m.start)||0);select(session,m.depth);
      }else if(session&&m.token===session.token&&e.origin===session.parentOrigin){
        if(m.op==='exit')cleanup(session);
        else if(m.op==='cmd')command(session,m);
        else if(m.op==='profile')profile(session,m);
      }
      return;
    }
    const s=session;
    if(!s||!s.child||m.token!==s.token||e.source!==s.child.contentWindow||e.origin!==s.childOrigin)return;
    if(m.op==='ack'){
      if(window===window.top){try{KinoXTheaterBridge.frameAttached(s.attempt,s.token);}catch(e){}}
      else ack(s);
    }else if(m.op==='state'&&Number.isFinite(m.time)&&Number.isFinite(m.duration)&&typeof m.paused==='boolean'&&typeof m.ready==='boolean'){
      if(window===window.top){try{KinoXTheaterBridge.frameState(s.attempt,s.token,m.time,m.duration,m.paused,m.ready);}catch(e){}}
      else parentSend(s,{op:'state',token:s.token,time:m.time,duration:m.duration,paused:m.paused,ready:m.ready});
    }
  });
  if(window===window.top){
    window.__kinoxEnterFrameTheater=function(attempt,token,start,src){
      cleanup(session);
      const f=frames().find(q=>q.src===src);if(!f)return false;
      const s=create(token,'',attempt,start);session=s;
      if(!attachChild(s,f,0)){cleanup(s);return false;}
      window.__kinoxCmd=(kind,value)=>{if(session===s)command(s,{kind,value});};
      window.__kinoxWatchProfile=(vivid,volume)=>{if(session===s)profile(s,{vivid,volume});};
      window.__kinoxRestoreTheater=()=>{cleanup(s);window.__kinoxRestoreTheater=null;window.__kinoxCmd=null;window.__kinoxWatchProfile=null;};
      return true;
    };
  }
})();

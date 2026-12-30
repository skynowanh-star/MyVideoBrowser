// Deterministic execution of exact injected script; mock frame boundary and
// media clock. Emulator/device separately validate actual rendering.
const fs=require('node:fs'),vm=require('node:vm'),assert=require('node:assert/strict');
const code=fs.readFileSync('android/app/src/main/assets/kinox_frame_theater.js','utf8');
const rect={width:360,height:200};
function elem(tag,props={}){
 const attrs=new Map(),style={setProperty(k,v){attrs.set('s-'+k,v)},getPropertyValue(k){return attrs.get('s-'+k)||''},getPropertyPriority(){return ''},removeProperty(k){attrs.delete('s-'+k)}};
 return Object.assign({tagName:tag,style,isConnected:true,getAttribute(k){return attrs.get(k)||null},setAttribute(k,v){attrs.set(k,v)},removeAttribute(k){attrs.delete(k)},getBoundingClientRect(){return rect},querySelector(){return null}},props);
}
const topOrigin='https://parent.test',childOrigin='https://player.test',token='test-token';
function env(origin,top){
 const events={},intervals=[],timeouts=[],bridge=[];
 const win={addEventListener(n,f){events[n]=f}};
 const root={appendChild(){},};
 const video=elem('VIDEO',{src:childOrigin+'/movie.mp4',currentSrc:childOrigin+'/movie.mp4',duration:120,currentTime:8,paused:false,ended:false,readyState:4,videoWidth:640,controls:true,volume:1,play(){this.paused=false;return Promise.resolve()},pause(){this.paused=true}});
 const frame=elem('IFRAME',{src:childOrigin+'/embed',contentWindow:null});
 let now=1000;
 const ctx={window:win,location:{href:origin+'/'},URL,document:{documentElement:root,head:root,addEventListener(n,f){events[n]=f},querySelectorAll(s){return s==='video'&&!top?[video]:s==='iframe'&&top?[frame]:[]},createElement(){return {textContent:'',remove(){}}}},getComputedStyle(){return{filter:'none'}},Date:{now:()=>now},setInterval(f){intervals.push(f);return intervals.length},clearInterval(){},setTimeout(f){timeouts.push(f);return timeouts.length},clearTimeout(){},KinoXTheaterBridge:{frameAttached(a,t){bridge.push(['ack',a,t])},frameState(...a){bridge.push(['state',...a])}}};
 win.top=top?win:{};
 return{win,frame,video,bridge,ctx,run(){vm.runInNewContext(code,ctx)},fire(e){events.message(e)},event(name){events[name]?.({target:video})},tick(){now+=250;intervals.forEach(f=>f())}};
}
(async()=>{
 const t=env(topOrigin,true),c=env(childOrigin,false);
 const childProxy={postMessage(data,where){assert.equal(where,childOrigin);c.fire({data,origin:topOrigin,source:parentProxy})}};
 const parentProxy={postMessage(data,where){assert.ok(where===topOrigin||where==='*');t.fire({data,origin:childOrigin,source:childProxy})}};
 t.frame.contentWindow=childProxy;c.win.parent=parentProxy;
 t.run();
 assert.equal(t.win.__kinoxVerifiedFrame(),null,'iframe without decoded-media proof cannot expose button');
 c.run();
 assert.equal(t.win.__kinoxVerifiedFrame().frame,t.frame,'actual iframe from a valid decoded video');
 assert.equal(t.win.__kinoxVerifiedFrame().playing,true);
 t.fire({data:{type:'KINOX_FRAME_MEDIA_V1',present:true,playing:false},origin:'https://ad.test',source:childProxy});
 assert.equal(t.win.__kinoxVerifiedFrame().playing,true,'wrong origin ignored');
 t.fire({data:{type:'KINOX_FRAME_MEDIA_V1',present:false,playing:false},origin:childOrigin,source:{postMessage(){}}});
 assert.equal(t.win.__kinoxVerifiedFrame().frame,t.frame,'unrelated window ignored');
 const prior=t.frame.src;t.frame.src=childOrigin+'/next';
 assert.equal(t.win.__kinoxVerifiedFrame(),null,'stale frame navigation proof rejected');
 t.frame.src=prior;
 assert.equal(t.win.__kinoxEnterFrameTheater(7,token,2,t.frame.src),true);
 assert.equal(c.video.currentTime,8,'existing playback position preserved; no destructive seek');
 assert.equal(c.video.src,childOrigin+'/movie.mp4','source not replaced');
 assert.equal(t.frame.src,childOrigin+'/embed','iframe not reloaded');
 assert(t.bridge.some(b=>b[0]==='ack'&&b[1]===7));
 c.video.currentTime=8.25;c.tick();assert(t.bridge.some(b=>b[0]==='state'&&b[6]===true),'moving frame evidence');
 t.win.__kinoxCmd('pause',0);assert.equal(c.video.paused,true);
 t.win.__kinoxCmd('play',0);assert.equal(c.video.paused,false);
 const before=t.bridge.length;
 t.fire({data:{type:'KINOX_INPLACE_THEATER_V1',op:'state',token:'wrong',time:10,duration:120,paused:false,ready:true},origin:childOrigin,source:childProxy});
 assert.equal(t.bridge.length,before);
 t.win.__kinoxRestoreTheater();assert.equal(c.video.controls,true);
 assert.equal(t.frame.src,childOrigin+'/embed');assert.equal(c.video.src,childOrigin+'/movie.mp4');
 console.log('PASS in-place iframe: existing clock, unchanged frame/src, validated state, controls and cleanup');
})().catch(e=>{console.error(e);process.exitCode=1});

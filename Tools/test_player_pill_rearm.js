// Execute the actual injected Swift raw JavaScript in deterministic mock DOMs.
// Real WKWebView/device verification still required.
const fs = require('node:fs');
const vm = require('node:vm');
const assert = require('node:assert/strict');
const swift = fs.readFileSync('MyVideoBrowser/VideoBridgeScript.swift', 'utf8');
const script = name => {
  const start = swift.indexOf('static let ' + name + ': String = #"""');
  assert(start >= 0); const body = swift.indexOf('\n', start) + 1;
  return swift.slice(body, swift.indexOf('"""#', body));
};
const rect = {left:10,top:120,right:370,bottom:330,width:360,height:210};
function el(tag, props={}) {
  return Object.assign({tagName:tag, isConnected:true, style:{}, id:'', className:'',
    paused:false, ended:false, readyState:4, currentTime:10, duration:180,
    currentSrc:'https://example.test/video.mp4', src:'https://example.test/video.mp4',
    append(){},appendChild(n){n.isConnected=true;},setAttribute(){},addEventListener(){},
    attachShadow(){return {appendChild(){}};},getBoundingClientRect(){return rect;},
    closest(s){return s === 'video' && tag === 'VIDEO' ? this : null;},
    offsetWidth:100,offsetHeight:40}, props);
}
function env({videos=[],frames=[],child=false}={}) {
  let now=1000, seq=1, host=null;
  const tasks=new Map(), dEvents={}, wEvents={}, messages=[];
  const doc={ documentElement:el('HTML'),hidden:false,
    createElement(tag){const n=el(tag.toUpperCase()); if(tag==='div'&&!host)host=n;return n;},
    querySelectorAll(s){if(s==='video, iframe')return [...videos,...frames];if(s==='iframe')return frames;if(s==='video')return videos;return [];},
    addEventListener(n,f){(dEvents[n]??=[]).push(f);}};
  const win={innerWidth:400,innerHeight:800,scrollX:0,scrollY:0,
    getComputedStyle(){return {display:'block',visibility:'visible'};},
    addEventListener(n,f){(wEvents[n]??=[]).push(f);},
    parent:{postMessage(m){messages.push(m);}}};
  win.top=child?{}:win;
  const ctx={window:win,document:doc,location:{hostname:'example.test',href:'https://example.test/'},
    getComputedStyle:win.getComputedStyle,
    Date:{now:()=>now},console, setTimeout(fn,delay){const id=seq++;tasks.set(id,{at:now+delay,fn});return id;},
    clearTimeout(id){tasks.delete(id);},setInterval(){return 0;},
    requestAnimationFrame(fn){fn();return 1;},MutationObserver:class{observe(){}}};
  const fire=(group,n,event)=>{for(const fn of group[n]||[])fn(event);};
  return {run(name){vm.runInNewContext(script(name),ctx);},
    advance(ms){const until=now+ms;while(true){const next=[...tasks.entries()].sort((a,b)=>a[1].at-b[1].at)[0];if(!next||next[1].at>until)break;now=next[1].at;tasks.delete(next[0]);next[1].fn();}now=until;},
    doc(n,e){fire(dEvents,n,e);},win(n,e){fire(wEvents,n,e);},host(){return host;},messages};
}
const tap={isTrusted:true,clientX:150,clientY:200};
const v=el('VIDEO');
const direct=env({videos:[v]});direct.run('stickyPlayerSource');
assert.equal(direct.host().style.visibility,'visible');
direct.advance(3000);assert.equal(direct.host().style.opacity,'0.45');
direct.advance(3000);assert.equal(direct.host().style.visibility,'hidden');
direct.doc('pointerdown',{...tap,target:v});
assert.equal(direct.host().style.visibility,'visible','direct rearm');
direct.advance(6000);assert.equal(direct.host().style.visibility,'hidden');
direct.doc('click',{isTrusted:true,clientX:5,clientY:5});assert.equal(direct.host().style.visibility,'hidden');
direct.advance(300);direct.doc('touchstart',{isTrusted:true,touches:[tap]});assert.equal(direct.host().style.visibility,'visible');
direct.advance(6000);direct.doc('click',{...tap,isTrusted:false});assert.equal(direct.host().style.visibility,'hidden');
const frame=el('IFRAME',{contentWindow:{},src:'https://player.test/embed',currentSrc:''});
const top=env({frames:[frame]});top.run('stickyPlayerSource');
const msg={type:'KINOX_PILL_WAKE',reason:'touch',playing:true};
top.win('message',{data:msg,source:frame.contentWindow});
top.advance(6000);assert.equal(top.host().style.visibility,'hidden');
top.win('message',{data:msg,source:{}});assert.equal(top.host().style.visibility,'hidden','unrelated source cannot wake');
top.win('message',{data:msg,source:frame.contentWindow});assert.equal(top.host().style.visibility,'visible','iframe rearm');
top.advance(6000);assert.equal(top.host().style.visibility,'hidden');
top.win('message',{data:{...msg,reason:'pause',playing:false},source:frame.contentWindow});assert.equal(top.host().style.visibility,'visible');top.advance(6000);assert.equal(top.host().style.visibility,'visible');
const child=env({videos:[v],child:true});child.run('frameKickerSource');child.doc('touchstart',{isTrusted:true,touches:[tap],target:v});
assert.equal(child.messages.length,1);assert.equal(child.messages[0].type,'KINOX_PILL_WAKE');assert.equal(child.messages[0].playing,true);
child.advance(300);child.doc('pointerdown',{isTrusted:true,clientX:5,clientY:5,target:v});assert.equal(child.messages.length,1,'outside video not relayed');
const nested=env({frames:[frame],child:true});nested.run('frameKickerSource');nested.win('message',{data:msg,source:{}});assert.equal(nested.messages.length,0);nested.win('message',{data:msg,source:frame.contentWindow});assert.equal(nested.messages.length,1);
console.log('PASS direct, iframe, nested-frame, untrusted rejection, pause and 3+3 cycle');

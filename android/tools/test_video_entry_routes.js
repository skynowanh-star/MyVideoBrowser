// Test actual reporting fragment, not a duplicate implementation, on a
// decoded cross-origin iframe with no detectable direct media URL.
const fs=require('node:fs'),vm=require('node:vm'),assert=require('node:assert/strict');
const source=fs.readFileSync('android/app/src/main/java/com/phuc/kinox/MainActivity.kt','utf8');
const start=source.indexOf("var lastRectKey=''"),end=source.indexOf('var lastRectAt=0;',start);
assert.ok(start>0&&end>start);
const calls=[],rect={left:20,top:100,right:340,bottom:300,width:320,height:200};
const frame={isConnected:true,src:'https://player.test/frame',getBoundingClientRect:()=>rect};
let proof=null;
const ctx={URL,location:{pathname:'/watch',search:''},Date,
  window:{innerWidth:360,innerHeight:600,__kinoxVerifiedFrame:()=>proof},innerHeight:600,
  document:{querySelectorAll(s){return s==='video'?[]:[]}},
  IS_YT:false,IS_FB:false,COMPAT:false,isAdBanner:()=>false,scoreVideo:()=>0,fbWatchPage:()=>false,
  ytWatchPage:()=>true,srcOf:v=>v.src||'',
  KinoXBridge:{videoRect(...a){calls.push(a)},videoRectGone(){calls.push('gone')}}
};
vm.runInNewContext(source.slice(start,end),ctx);
ctx.window.__kinoxRect();assert.equal(calls.pop(),'gone');
proof={frame,playing:false};
ctx.window.__kinoxRect();let a=calls.pop();
assert.equal(a[6],false);assert.equal(a[8],true);assert.equal(a[9],false);assert.equal(a[10],true,'verified paused frame independent of direct stream');
ctx.window.__kinoxRectAt(180,200);a=calls.pop();assert.equal(a[9],true,'tap inside frame rearms native cycle');
ctx.window.__kinoxRectAt(10,400);assert.equal(calls.length,0,'tap outside frame must not rearm');
proof={frame,playing:true};ctx.window.__kinoxRect();a=calls.pop();assert.equal(a[6],true);
proof=null;ctx.window.__kinoxRect();assert.equal(calls.pop(),'gone');
// Preserve web fullscreen ownership; no theater flag or JS takeover.
const show=source.slice(source.lastIndexOf('override fun onShowCustomView'),source.indexOf('override fun onHideCustomView'));
assert.match(show,/if \(!theater\) \{[\s\S]*theaterOverlay\.hide\(\)/);
assert.doesNotMatch(show,/theater\s*=\s*true|theaterJs\(/);
assert.match(source,/if \(frame && !verifiedFrame && detectedVideos\.isEmpty\(\)\) return@runOnUiThread/);
console.log('PASS: decoded iframe button and tap rearm; Web fullscreen separate from KinoX');

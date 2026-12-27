// Run on Node without Android or network; exercise the actual bridge functions.
'use strict';
const fs = require('node:fs');
const vm = require('node:vm');
const assert = require('node:assert/strict');
const source = fs.readFileSync('android/app/src/main/java/com/phuc/kinox/MainActivity.kt','utf8');
const start = source.indexOf('var IS_YT=');
const end = source.indexOf('function visibleRatio(v)',start);
assert.ok(start>0 && end>start);
const fragment=source.slice(start,end);
const ctx=vm.createContext({
  URL, location:{hostname:'www.facebook.com',pathname:'/watch/',href:'https://www.facebook.com/watch/'},
  innerWidth:360, innerHeight:720, window:{addEventListener(){}},
  getComputedStyle:v=>({objectFit:v.fit||'contain',objectPosition:'50% 50%'}),
  srcOf:v=>v.currentSrc||'', adUrl:s=>/advert|promo|banner/.test(s)
});
vm.runInContext(fragment,ctx);
const video=(opts={})=>({
  isConnected:true,readyState:4,videoWidth:1920,videoHeight:1080,paused:false,
  currentTime:1,duration:12,muted:true,loop:true,currentSrc:'blob:https://www.facebook.com/id',
  getBoundingClientRect:()=>({left:0,top:80,right:360,bottom:680,width:360,height:600}),
  ...opts
});
const v=video();
assert.equal(ctx.fbEligible(v),true,'Playing muted loop clip on Watch');
assert.equal(ctx.isAdBanner(v,4),false,'Short playing FB clip is not rejected as banner');
assert.equal(ctx.fbContentRect(v).height,202.5,'Use visible letterboxed content');
assert.equal(ctx.fbEligible(video({readyState:1})),false,'Poster/loading only');
assert.equal(ctx.fbEligible(video({isConnected:false})),false,'Detached previous Reel');
assert.equal(ctx.fbEligible(video({paused:true,currentTime:0})),false,'Untouched paused preview');
assert.equal(ctx.fbEligible(video({currentSrc:'',readyState:4})),true,'Rendered MSE frame with no direct URL');
assert.equal(ctx.fbEligible(video({currentSrc:'https://example.org/advert.mp4'})),false,'Reject explicit third-party ad');
assert.equal(ctx.fbEligible(video({getBoundingClientRect:()=>({left:0,top:800,right:360,bottom:1400,width:360,height:600})})),false,'Offscreen Reel');
ctx.location.pathname='/reel/123'; assert.equal(ctx.fbEligible(v),true);
ctx.location.pathname='/reels/'; assert.equal(ctx.fbEligible(v),true);
ctx.location.pathname='/page/videos/123/'; assert.equal(ctx.fbEligible(v),true);
ctx.location.pathname='/'; assert.equal(ctx.fbEligible(v),false,'Do not globally relax feed filters');
ctx.location.hostname='facebook.com.example.org';ctx.location.pathname='/watch/';
// Host flag is fixed per document, as in an actual navigation; initialize a new context.
vm.runInContext(fragment,ctx); assert.equal(ctx.fbEligible(v),false,'No lookalike domain exemption');
console.log('PASS: Facebook Watch/Reels bridge policy');

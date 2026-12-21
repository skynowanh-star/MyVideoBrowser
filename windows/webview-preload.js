'use strict';
// Runs inside every guest page (webview preload). Anti-clickjacking, floating-ad
// cleanup, smart multi-video scoring (v3.4.2) and next-episode scanning.
const { ipcRenderer } = require('electron');

const CLEAN_HOSTS = ['youtube.com', 'google.com', 'facebook.com', 'x.com', 'github.com'];
const AD_WORDS = /(banner|advert|promo|sponsor|popup|doubleclick|exoclick|preview|short_ad|vast|vpaid|\.gif(\?|$))/i;
const host = location.hostname.replace(/^www\./, '');
const isClean = CLEAN_HOSTS.some((h) => host === h || host.endsWith('.' + h));
if (typeof window.__kinoxAdblock === 'undefined') window.__kinoxAdblock = true;

function adblockOn() { return window.__kinoxAdblock !== false; }

try { window.open = function () { return null; }; } catch (_) {}

const nativeAnchorClick = HTMLAnchorElement.prototype.click;
HTMLAnchorElement.prototype.click = function () {
  try {
    if (adblockOn() && this.hostname && this.hostname !== location.hostname && !window.__kinoxUserGesture) return;
  } catch (_) {}
  return nativeAnchorClick.call(this);
};
document.addEventListener('pointerdown', () => {
  window.__kinoxUserGesture = true;
  setTimeout(() => { window.__kinoxUserGesture = false; }, 800);
}, true);

document.addEventListener('click', (e) => {
  if (!adblockOn() || isClean) return;
  const t = e.target;
  if (!t || !t.closest) return;
  const a = t.closest('a');
  const style = getComputedStyle(t);
  const rect = t.getBoundingClientRect ? t.getBoundingClientRect() : { width: 0, height: 0 };
  const transparentOverlay = (style.opacity === '0' || style.backgroundColor === 'rgba(0, 0, 0, 0)') &&
    rect.width >= innerWidth * 0.5 && rect.height >= innerHeight * 0.4 && style.position === 'fixed';
  const blankOutside = a && a.target === '_blank' && a.hostname && a.hostname !== location.hostname;
  if (transparentOverlay || blankOutside) {
    e.preventDefault();
    e.stopImmediatePropagation();
    const trap = transparentOverlay ? t : a;
    if (trap && trap.remove) trap.remove();
    ipcRenderer.sendToHost('kinox-blocked-ad');
  }
}, true);

function cleanupFloatingAds() {
  if (!adblockOn() || isClean || !document.body) return;
  const mainVideo = window.__kinoxLastPlayedVideo;
  document.querySelectorAll('div, a, iframe, ins').forEach((el) => {
    try {
      const style = getComputedStyle(el);
      if (style.position !== 'fixed' && style.position !== 'sticky') return;
      const z = parseInt(style.zIndex, 10) || 0;
      const rect = el.getBoundingClientRect();
      const idClass = ((el.id || '') + ' ' + (el.className || '')).toString();
      const hasOutsideLink = [...el.querySelectorAll('a')].some((a) => a.hostname && a.hostname !== location.hostname);
      const hasGif = !!el.querySelector('img[src$=".gif"], img[src*=".gif?"]');
      const hasBannerVideo = [...el.querySelectorAll('video')].some((v) => v.autoplay && v.muted && v.loop);
      const adClass = /(float|sticky-ad|catfish|balloon|popup|overlay-ad|banner-ad|ad-box|quangcao|qc-)/i.test(idClass);
      const emptyCover = rect.width >= innerWidth * 0.7 && rect.height >= innerHeight * 0.5 &&
        !el.querySelector('video') && (el.textContent || '').trim().length < 20;
      if (mainVideo && el.contains(mainVideo)) return;
      if ((z >= 99 && (hasOutsideLink || hasGif || hasBannerVideo || adClass)) || emptyCover) {
        el.style.setProperty('display', 'none', 'important');
        el.style.setProperty('pointer-events', 'none', 'important');
        el.remove();
      }
    } catch (_) {}
  });
}
let cleanupTimer = null;
function scheduleCleanup() {
  clearTimeout(cleanupTimer);
  cleanupTimer = setTimeout(cleanupFloatingAds, 300);
}
window.addEventListener('DOMContentLoaded', () => {
  scheduleCleanup();
  try {
    new MutationObserver(scheduleCleanup).observe(document.documentElement, { childList: true, subtree: true });
  } catch (_) {}
});

// ---- Smart multi-video sniffer ----
function isAdBannerVideo(v) {
  const src = v.currentSrc || v.src || '';
  if (AD_WORDS.test(src)) return true;
  if (v.loop && v.muted) return true;
  const rect = v.getBoundingClientRect();
  if (rect.width > 0 && (rect.width < 220 || rect.height < 130 || rect.width / Math.max(rect.height, 1) > 3.2)) return true;
  if (v.duration > 0 && v.duration < 30) {
    const all = [...document.querySelectorAll('video')];
    const onlyOne = all.length === 1;
    const bigWithSound = rect.width >= 480 && !v.muted;
    if (!(onlyOne && bigWithSound && window.__kinoxLastPlayedVideo === v)) return true;
  }
  return false;
}
function visibleRatio(v) {
  const r = v.getBoundingClientRect();
  if (r.height <= 0) return 0;
  const visible = Math.max(0, Math.min(r.bottom, innerHeight) - Math.max(r.top, 0));
  return visible / r.height;
}
function scoreVideo(v) {
  const ratio = visibleRatio(v);
  const src = v.currentSrc || v.src || '';
  let score = 0;
  if (!v.paused && v.currentTime > 0 && ratio > 0.3) score += 200;
  if (window.__kinoxLastPlayedVideo === v && ratio > 0.2) score += 150;
  if (ratio >= 0.5) score += 100;
  if (/\.m3u8(\?|#|$)/i.test(src)) score += 60;
  if (v.duration >= 120) score += 40; else if (v.duration >= 30) score += 20;
  if (ratio <= 0.05) score -= 200;
  return score;
}
function collectCandidates() {
  return [...document.querySelectorAll('video')]
    .filter((v) => !isAdBannerVideo(v))
    .map((v) => ({
      url: (v.currentSrc && !v.currentSrc.startsWith('blob:')) ? v.currentSrc : '',
      isBlob: !v.currentSrc || v.currentSrc.startsWith('blob:'),
      duration: isFinite(v.duration) ? v.duration : 0,
      currentTime: v.currentTime || 0,
      paused: v.paused,
      score: scoreVideo(v),
      isLastPlayed: window.__kinoxLastPlayedVideo === v,
      title: document.title || '',
    }))
    .sort((a, b) => b.score - a.score);
}
function scanNextEpisode() {
  const links = [...document.querySelectorAll('a[href]')];
  const hit = links.find((a) => /(tập tiếp|tập sau|next|tiếp theo)/i.test(a.textContent || ''));
  if (hit) return hit.href;
  const active = document.querySelector('.active a[href], a.active[href], .current a[href], a.current[href]');
  if (active) {
    const item = active.closest('li, div');
    const next = item && item.nextElementSibling && item.nextElementSibling.querySelector('a[href]');
    if (next) return next.href;
  }
  return '';
}
function report() {
  try {
    ipcRenderer.sendToHost('kinox-videos', {
      candidates: collectCandidates(),
      nextEpisodeUrl: scanNextEpisode(),
      pageUrl: location.href,
      title: document.title || '',
    });
  } catch (_) {}
}
document.addEventListener('play', (e) => {
  const v = e.target;
  if (v && v.tagName === 'VIDEO' && !isAdBannerVideo(v)) {
    window.__kinoxLastPlayedVideo = v;
    report();
  }
}, true);
setInterval(report, 1000);

// ---- Commands from the host renderer (Theater mode) ----
window.__kinoxForceDark = function (on) {
  const id = 'kinox-force-dark';
  document.getElementById(id)?.remove();
  if (!on) return;
  const style = document.createElement('style');
  style.id = id;
  style.textContent = 'html{filter:invert(0.9) hue-rotate(180deg)!important;background:#111!important}' +
    'img,video,iframe,canvas{filter:invert(1) hue-rotate(180deg)!important}';
  document.documentElement.appendChild(style);
};
window.__kinoxTheater = function (on) {
  const id = 'kinox-theater-style';
  document.getElementById(id)?.remove();
  const v = window.__kinoxLastPlayedVideo || document.querySelector('video');
  if (!on) { if (v) v.controls = true; return; }
  window.__kinoxForceDark(false);
  const style = document.createElement('style');
  style.id = id;
  style.textContent = 'html,body{background:#000!important;overflow:hidden!important;margin:0!important}' +
    'video{position:fixed!important;inset:0!important;width:100vw!important;height:100vh!important;object-fit:contain!important;z-index:2147483646!important;background:#000!important}' +
    '.ytp-chrome-top,.ytp-chrome-bottom,.ytp-gradient-top,.ytp-gradient-bottom,.jw-controls,.vjs-control-bar,.plyr__controls{display:none!important}';
  document.documentElement.appendChild(style);
  if (v) { v.controls = false; v.play().catch(() => {}); }
};
window.__kinoxCmd = function (cmd, value) {
  const v = window.__kinoxLastPlayedVideo || document.querySelector('video');
  if (!v) return null;
  if (cmd === 'play') v.play().catch(() => {});
  else if (cmd === 'pause') v.pause();
  else if (cmd === 'toggle') v.paused ? v.play().catch(() => {}) : v.pause();
  else if (cmd === 'seekBy') v.currentTime = Math.max(0, Math.min((v.duration || 1e9) - 1, v.currentTime + value));
  else if (cmd === 'seekTo') v.currentTime = value;
  else if (cmd === 'rate') v.playbackRate = value;
  else if (cmd === 'volume') v.volume = Math.max(0, Math.min(1, value));
  else if (cmd === 'mute') v.muted = !v.muted;
  else if (cmd === 'loop') v.loop = !v.loop;
  else if (cmd === 'fit') v.style.objectFit = value;
  return { currentTime: v.currentTime, duration: isFinite(v.duration) ? v.duration : 0, paused: v.paused, rate: v.playbackRate, volume: v.volume, muted: v.muted, loop: v.loop };
};

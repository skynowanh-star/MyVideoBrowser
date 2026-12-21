'use strict';
// KinoX glass player: hls.js layer + Theater fallback layer (webview stays
// fullscreen underneath, glass controls on top). SVG icons only, no emoji.
window.KinoPlayer = (() => {
  const svg = {
    close: '<svg viewBox="0 0 24 24" width="18" height="18" fill="none" stroke="currentColor" stroke-width="2.2"><path d="M5 5l14 14M19 5L5 19"/></svg>',
    play: '<svg viewBox="0 0 24 24" width="30" height="30" fill="currentColor"><path d="M7 4l13 8-13 8z"/></svg>',
    pause: '<svg viewBox="0 0 24 24" width="28" height="28" fill="currentColor"><rect x="6" y="4" width="4" height="16" rx="1"/><rect x="14" y="4" width="4" height="16" rx="1"/></svg>',
    back: '<svg viewBox="0 0 24 24" width="22" height="22" fill="none" stroke="currentColor" stroke-width="2"><path d="M4 10a8 8 0 1 1 2 6"/><path d="M4 16v-6h6"/></svg>',
    fwd: '<svg viewBox="0 0 24 24" width="22" height="22" fill="none" stroke="currentColor" stroke-width="2"><path d="M20 10a8 8 0 1 0-2 6"/><path d="M20 16v-6h-6"/></svg>',
    pin: '<svg viewBox="0 0 24 24" width="16" height="16" fill="none" stroke="currentColor" stroke-width="2"><rect x="3" y="5" width="18" height="14" rx="2"/><rect x="12" y="12" width="7" height="5" rx="1" fill="currentColor" stroke="none"/></svg>',
    aspect: '<svg viewBox="0 0 24 24" width="16" height="16" fill="none" stroke="currentColor" stroke-width="2"><path d="M4 9V5a1 1 0 0 1 1-1h4M15 4h4a1 1 0 0 1 1 1v4M20 15v4a1 1 0 0 1-1 1h-4M9 20H5a1 1 0 0 1-1-1v-4"/></svg>',
    loop: '<svg viewBox="0 0 24 24" width="17" height="17" fill="none" stroke="currentColor" stroke-width="2"><path d="M17 3l4 4-4 4"/><path d="M21 7H8a4 4 0 0 0-4 4"/><path d="M7 21l-4-4 4-4"/><path d="M3 17h13a4 4 0 0 0 4-4"/></svg>',
    next: '<svg viewBox="0 0 24 24" width="15" height="15" fill="currentColor"><path d="M5 5l9 7-9 7z"/><rect x="16" y="5" width="3" height="14"/></svg>',
    download: '<svg viewBox="0 0 24 24" width="16" height="16" fill="none" stroke="currentColor" stroke-width="2"><path d="M12 4v11M7 11l5 5 5-5"/><path d="M4 20h16"/></svg>',
    timer: '<svg viewBox="0 0 24 24" width="16" height="16" fill="none" stroke="currentColor" stroke-width="2"><circle cx="12" cy="13" r="8"/><path d="M12 9v4l3 2M9 2h6"/></svg>',
    gauge: '<svg viewBox="0 0 24 24" width="16" height="16" fill="none" stroke="currentColor" stroke-width="2"><path d="M4 14a8 8 0 1 1 16 0"/><path d="M12 14l4-4"/></svg>',
  };
  const fmt = (s) => {
    if (!isFinite(s) || s < 0) s = 0;
    const h = Math.floor(s / 3600), m = Math.floor((s % 3600) / 60), sec = Math.floor(s % 60);
    return (h ? h + ':' + String(m).padStart(2, '0') : m) + ':' + String(sec).padStart(2, '0');
  };

  function create(opts) {
    // opts: { root, prefs, toast, onClose, onTheater, theaterCmd, onNextEpisode, onDownload, onPip, onProgress }
    const root = opts.root;
    let hls = null, video = null, mode = 'native'; // native | theater
    let source = null, idleTimer = null, sleepTimer = null, stateTimer = null;
    let fit = 'contain', scrubbing = false, holdRate = null, destroyed = false;
    let theaterState = { currentTime: 0, duration: 0, paused: true, rate: 1, volume: 1, muted: false, loop: false };

    root.innerHTML = `
      <video class="main-video" playsinline></video>
      <div class="player-ui">
        <div class="player-top">
          <button class="glass-btn" data-act="close" title="Thoát (Esc)">${svg.close}</button>
          <div class="player-title"></div>
          <div class="capsule">
            <button data-act="pip" title="Ghim PiP (P)">${svg.pin}<span>Ghim</span></button>
            <button data-act="fit" title="Tỷ lệ">${svg.aspect}<span>Tỷ lệ</span></button>
            <button data-act="rate" title="Tốc độ"><span class="rate-label">1x</span></button>
          </div>
          <button class="glass-btn" data-act="menu" title="Menu">•••</button>
        </div>
        <div class="player-center">
          <button class="center-btn" data-act="back">${svg.back}<span class="seek-label"></span></button>
          <button class="center-btn play" data-act="toggle"></button>
          <button class="center-btn" data-act="fwd">${svg.fwd}<span class="seek-label"></span></button>
        </div>
        <div class="player-bottom">
          <div class="seek-row">
            <span class="time cur">0:00</span>
            <input class="seek-bar" type="range" min="0" max="1000" value="0">
            <span class="time dur">0:00</span>
          </div>
          <div class="bottom-row">
            <button class="pill hidden" data-act="next">${svg.next}<span>Tập sau</span></button>
            <button class="pill" data-act="intro">${svg.next}<span class="intro-label"></span></button>
            <div style="flex:1"></div>
            <button class="glass-btn" data-act="loop" title="Lặp lại">${svg.loop}</button>
            <button class="glass-btn" data-act="fullscreen" title="Toàn màn hình (F)">${svg.aspect}</button>
          </div>
        </div>
        <div class="player-menu hidden"></div>
        <div class="hud hidden"></div>
      </div>`;
    video = root.querySelector('video.main-video');
    const ui = root.querySelector('.player-ui');
    const $ = (sel) => root.querySelector(sel);
    const prefs = () => opts.prefs();

    function hud(text) {
      const el = $('.hud'); el.textContent = text; el.classList.remove('hidden');
      clearTimeout(hud._t); hud._t = setTimeout(() => el.classList.add('hidden'), 900);
    }
    function poke() {
      ui.classList.remove('idle');
      clearTimeout(idleTimer);
      idleTimer = setTimeout(() => { if (!isPaused()) ui.classList.add('idle'); }, 3000);
    }
    function cur() { return mode === 'theater' ? theaterState.currentTime : video.currentTime; }
    function dur() { return mode === 'theater' ? theaterState.duration : (isFinite(video.duration) ? video.duration : 0); }
    function isPaused() { return mode === 'theater' ? theaterState.paused : video.paused; }
    function rate() { return mode === 'theater' ? theaterState.rate : video.playbackRate; }

    function render() {
      $('.player-title').textContent = (source && source.title) || 'KinoX';
      $('.rate-label').textContent = (Math.round(rate() * 100) / 100) + 'x';
      root.querySelectorAll('.seek-label').forEach((el) => { el.textContent = prefs().seekSeconds + 's'; });
      $('.intro-label').textContent = '+' + prefs().introSkip + 's';
      $('[data-act="toggle"]').innerHTML = isPaused() ? svg.play : svg.pause;
      $('[data-act="next"]').classList.toggle('hidden', !(source && source.nextEpisodeUrl));
      const loopOn = mode === 'theater' ? theaterState.loop : video.loop;
      $('[data-act="loop"]').classList.toggle('active', !!loopOn);
      if (!scrubbing) {
        const d = dur(), c = cur();
        $('.time.cur').textContent = fmt(c);
        $('.time.dur').textContent = fmt(d);
        const bar = $('.seek-bar');
        bar.value = d > 0 ? Math.round((c / d) * 1000) : 0;
        bar.style.setProperty('--fill', (d > 0 ? (c / d) * 100 : 0) + '%');
      }
    }
    async function syncTheater() {
      if (mode !== 'theater' || destroyed) return;
      const st = await opts.theaterCmd('state');
      if (st) { theaterState = { ...theaterState, ...st }; render(); }
    }
    function cmd(name, value) {
      if (mode === 'theater') {
        opts.theaterCmd(name, value).then((st) => { if (st) { theaterState = { ...theaterState, ...st }; render(); } });
        return;
      }
      if (name === 'toggle') video.paused ? video.play().catch(() => {}) : video.pause();
      else if (name === 'play') video.play().catch(() => {});
      else if (name === 'pause') video.pause();
      else if (name === 'seekBy') video.currentTime = Math.max(0, Math.min((dur() || 1e9) - 1, video.currentTime + value));
      else if (name === 'seekTo') video.currentTime = value;
      else if (name === 'rate') video.playbackRate = value;
      else if (name === 'volume') video.volume = Math.max(0, Math.min(1, value));
      else if (name === 'mute') video.muted = !video.muted;
      else if (name === 'loop') video.loop = !video.loop;
      else if (name === 'fit') video.style.objectFit = value;
      render();
    }

    function attachNative(src) {
      mode = 'native';
      root.classList.remove('theater');
      video.classList.remove('hidden');
      if (hls) { hls.destroy(); hls = null; }
      video.removeAttribute('src'); video.load();
      const startAt = src.startAt || 0;
      let settled = false;
      const failTimer = setTimeout(() => { if (!settled) fallbackToTheater('Không kéo được luồng sau 5 giây'); }, 5000);
      const onReady = () => {
        settled = true; clearTimeout(failTimer);
        if (startAt > 3 && startAt < dur() - 5) video.currentTime = startAt;
        video.play().catch(() => {});
        render(); poke();
      };
      video.oncanplay = onReady;
      video.onerror = () => { if (!settled) { clearTimeout(failTimer); fallbackToTheater('Lỗi phát luồng'); } };
      if (src.isHLS && window.Hls && Hls.isSupported()) {
        hls = new Hls({ enableWorker: true });
        hls.loadSource(src.url);
        hls.attachMedia(video);
        hls.on(Hls.Events.ERROR, (_e, data) => {
          if (data.fatal && !settled) { clearTimeout(failTimer); fallbackToTheater('Lỗi HLS'); }
        });
      } else {
        video.src = src.url;
      }
    }
    function fallbackToTheater(reason) {
      if (!source || !source.canTheater) { opts.toast(reason + ' — không có Theater dự phòng'); return; }
      mode = 'theater';
      if (hls) { hls.destroy(); hls = null; }
      video.pause(); video.classList.add('hidden');
      root.classList.add('theater');
      opts.onTheater(true);
      opts.toast('Chuyển Theater: ' + reason);
      clearInterval(stateTimer);
      stateTimer = setInterval(syncTheater, 500);
      syncTheater(); render(); poke();
    }
    function open(src) {
      source = src;
      root.classList.remove('hidden');
      const isYouTube = /youtube\.com|youtu\.be/i.test(src.pageUrl || src.url || '');
      if (!src.url || src.isBlob || isYouTube) {
        mode = 'native'; // so fallback path runs cleanly
        fallbackToTheater(isYouTube ? 'YouTube' : 'Luồng blob/MSE');
      } else {
        attachNative(src);
      }
      render(); poke();
    }
    function close() {
      destroyed = true;
      clearInterval(stateTimer); clearTimeout(sleepTimer); clearTimeout(idleTimer);
      if (source && opts.onProgress) opts.onProgress(cur(), dur());
      if (hls) { hls.destroy(); hls = null; }
      video.pause(); video.removeAttribute('src'); video.load();
      if (mode === 'theater') opts.onTheater(false);
      root.classList.add('hidden'); root.classList.remove('theater');
      document.removeEventListener('keydown', onKey, true);
      document.removeEventListener('keyup', onKeyUp, true);
      opts.onClose();
    }

    function openMenu() {
      const menu = $('.player-menu');
      const p = prefs();
      menu.innerHTML = `
        <button class="menu-item" data-menu="sleep">${svg.timer}<span class="grow">Hẹn giờ tắt</span><span class="sub"></span></button>
        <button class="menu-item" data-menu="rate">${svg.gauge}<span class="grow">Tốc độ phát</span><span class="sub">${rate()}x</span></button>
        <button class="menu-item" data-menu="hold">${svg.gauge}<span class="grow">Tốc độ nhấn giữ</span><span class="sub">${p.holdSpeed}x</span></button>
        <button class="menu-item" data-menu="seek">${svg.fwd}<span class="grow">Thời gian tua</span><span class="sub">${p.seekSeconds}s</span></button>
        <button class="menu-item" data-menu="download">${svg.download}<span class="grow">Tải phim về máy</span></button>`;
      menu.classList.remove('hidden');
      menu.querySelectorAll('[data-menu]').forEach((btn) => btn.addEventListener('click', () => {
        const kind = btn.dataset.menu;
        menu.classList.add('hidden');
        if (kind === 'download') { if (source && source.url) opts.onDownload(source); else opts.toast('Không có link stream để tải'); }
        else if (kind === 'sleep') cycleSleep();
        else if (kind === 'rate') cycleRate();
        else if (kind === 'hold') { opts.cyclePref('holdSpeed', [1.5, 2, 2.5, 3]); hud('Nhấn giữ ' + prefs().holdSpeed + 'x'); }
        else if (kind === 'seek') { opts.cyclePref('seekSeconds', [5, 10, 15, 30, 60, 90]); render(); hud('Tua ' + prefs().seekSeconds + 's'); }
      }));
    }
    let sleepMinutes = 0;
    function cycleSleep() {
      const options = [0, 15, 30, 45, 60, 90];
      sleepMinutes = options[(options.indexOf(sleepMinutes) + 1) % options.length];
      clearTimeout(sleepTimer);
      if (sleepMinutes > 0) {
        sleepTimer = setTimeout(() => { cmd('pause'); hud('Hẹn giờ: đã tạm dừng'); }, sleepMinutes * 60000);
        hud('Tắt sau ' + sleepMinutes + ' phút');
      } else hud('Hẹn giờ tắt: Tắt');
    }
    function cycleRate() {
      const options = [0.75, 1, 1.25, 1.5, 2];
      const next = options[(options.indexOf(rate()) + 1) % options.length] || 1;
      cmd('rate', next); hud(next + 'x');
    }

    root.addEventListener('click', (e) => {
      const btn = e.target.closest('[data-act]');
      poke();
      if (!btn) { if (!e.target.closest('.player-menu')) $('.player-menu').classList.add('hidden'); return; }
      const act = btn.dataset.act;
      if (act === 'close') close();
      else if (act === 'toggle') cmd('toggle');
      else if (act === 'back') cmd('seekBy', -prefs().seekSeconds);
      else if (act === 'fwd') cmd('seekBy', prefs().seekSeconds);
      else if (act === 'intro') { cmd('seekBy', prefs().introSkip); hud('+' + prefs().introSkip + 's'); }
      else if (act === 'next') { if (source && source.nextEpisodeUrl) opts.onNextEpisode(source.nextEpisodeUrl); }
      else if (act === 'loop') cmd('loop');
      else if (act === 'rate') cycleRate();
      else if (act === 'fit') { fit = fit === 'contain' ? 'cover' : 'contain'; cmd('fit', fit); hud(fit === 'cover' ? 'Lấp đầy' : 'Vừa khung'); }
      else if (act === 'menu') $('.player-menu').classList.contains('hidden') ? openMenu() : $('.player-menu').classList.add('hidden');
      else if (act === 'pip') {
        if (source && source.url) opts.onPip({ url: source.url, headers: source.headers, time: cur(), rate: rate(), title: source.title });
        else opts.toast('PiP cần link stream trực tiếp');
      }
      else if (act === 'fullscreen') toggleFullscreen();
      render();
    });
    function toggleFullscreen() {
      if (document.fullscreenElement) document.exitFullscreen().catch(() => {});
      else root.requestFullscreen().catch(() => {});
    }
    const bar = $('.seek-bar');
    bar.addEventListener('input', () => {
      scrubbing = true;
      const d = dur();
      $('.time.cur').textContent = fmt((bar.value / 1000) * d);
      bar.style.setProperty('--fill', (bar.value / 10) + '%');
    });
    bar.addEventListener('change', () => { cmd('seekTo', (bar.value / 1000) * dur()); scrubbing = false; });
    video.addEventListener('timeupdate', render);
    video.addEventListener('play', render);
    video.addEventListener('pause', render);
    video.addEventListener('loadedmetadata', render);
    root.addEventListener('mousemove', poke);

    // Hold-to-speed: hold mouse on video or hold ArrowRight.
    function startHold() {
      if (holdRate !== null || isPaused()) return;
      holdRate = rate();
      cmd('rate', prefs().holdSpeed);
      hud(prefs().holdSpeed + 'x');
    }
    function endHold() {
      if (holdRate === null) return;
      cmd('rate', holdRate);
      holdRate = null;
      hud('1x');
    }
    video.addEventListener('mousedown', () => { video._holdT = setTimeout(startHold, 350); });
    video.addEventListener('mouseup', () => { clearTimeout(video._holdT); endHold(); });
    video.addEventListener('dblclick', toggleFullscreen);

    function onKey(e) {
      if (root.classList.contains('hidden')) return;
      const tag = (document.activeElement || {}).tagName;
      if (tag === 'INPUT' && document.activeElement !== bar) return;
      const k = e.key;
      if (k === ' ' || k === 'Spacebar') { e.preventDefault(); if (!e.repeat) cmd('toggle'); }
      else if (k === 'ArrowLeft') { e.preventDefault(); cmd('seekBy', -prefs().seekSeconds); }
      else if (k === 'ArrowRight') {
        e.preventDefault();
        if (e.repeat) startHold();
        else { cmd('seekBy', prefs().seekSeconds); }
      }
      else if (k === 'ArrowUp') { e.preventDefault(); cmd('volume', (mode === 'theater' ? theaterState.volume : video.volume) + 0.1); }
      else if (k === 'ArrowDown') { e.preventDefault(); cmd('volume', (mode === 'theater' ? theaterState.volume : video.volume) - 0.1); }
      else if (k === 's' || k === 'S') { cmd('seekBy', prefs().introSkip); hud('+' + prefs().introSkip + 's'); }
      else if (k === 'f' || k === 'F') toggleFullscreen();
      else if (k === 'p' || k === 'P') $('[data-act="pip"]').click();
      else if (k === 'm' || k === 'M') cmd('mute');
      else if (k === 'Escape') { if (document.fullscreenElement) document.exitFullscreen().catch(() => {}); else close(); }
      poke(); render();
    }
    function onKeyUp(e) { if (e.key === 'ArrowRight') endHold(); }
    document.addEventListener('keydown', onKey, true);
    document.addEventListener('keyup', onKeyUp, true);

    return { open, close, isOpen: () => !root.classList.contains('hidden'), currentTime: cur, duration: dur };
  }
  return { create, fmt };
})();

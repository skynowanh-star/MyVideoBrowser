'use strict';
(function () {
  const $ = (sel) => document.querySelector(sel);
  // Defensive stub: if the preload ever fails, the UI must still boot with a
  // first tab + Home instead of a black empty window.
  const api = window.kinoxAPI || {
    webviewPreload: '', getSettings: async () => ({}), setSettings: async () => {},
    windowAction: () => {}, clearPartition: async () => {}, download: async () => {},
    listDownloads: async () => [], deleteDownload: async () => {},
    openDownloadsFolder: async () => {}, openPip: async () => {}, closePip: () => {},
    onVideoDetected: () => {}, onToast: () => {}, onNewTab: () => {},
    onDownloadProgress: () => {}, onWindowState: () => {},
  };
  const params = new URLSearchParams(location.search);

  // ---------- PiP window mode ----------
  if (params.get('pip') === '1') {
    document.getElementById('app').classList.add('hidden');
    const root = $('#pip-root');
    root.classList.remove('hidden');
    root.innerHTML = `<div class="pip-bar"><span class="grow"></span>
      <button id="pip-toggle" title="Phát/Dừng">❚❚</button><button id="pip-close" title="Đóng">✕</button></div>
      <video autoplay playsinline></video>`;
    root.querySelector('.grow').textContent = params.get('title') || 'KinoX PiP';
    const video = root.querySelector('video');
    const url = params.get('url');
    const startAt = Number(params.get('time') || 0);
    video.playbackRate = Number(params.get('rate') || 1);
    video.addEventListener('loadedmetadata', () => { if (startAt > 0) video.currentTime = startAt; });
    if (/\.m3u8(\?|#|$)/i.test(url) && window.Hls && Hls.isSupported()) {
      const hls = new Hls(); hls.loadSource(url); hls.attachMedia(video);
    } else video.src = url;
    video.play().catch(() => {});
    root.querySelector('#pip-toggle').addEventListener('click', () => video.paused ? video.play() : video.pause());
    video.addEventListener('click', () => video.paused ? video.play() : video.pause());
    root.querySelector('#pip-close').addEventListener('click', () => api.closePip());
    document.addEventListener('keydown', (e) => {
      if (e.key === ' ') { e.preventDefault(); video.paused ? video.play() : video.pause(); }
      if (e.key === 'Escape') api.closePip();
    });
    return;
  }

  // ---------- State ----------
  const store = {
    get(key, fallback) { try { return JSON.parse(localStorage.getItem(key)) ?? fallback; } catch (_) { return fallback; } },
    set(key, value) { try { localStorage.setItem(key, JSON.stringify(value)); } catch (_) {} },
  };
  let prefs = {
    theme: 'dark', introSkip: 90, holdSpeed: 2, seekSeconds: 10,
    forceDark: false, desktop: false, adblock: true, bypass: 'off', proxyRules: '',
    ...store.get('kinox_prefs', {}),
  };
  function savePrefs() {
    store.set('kinox_prefs', prefs);
    api.setSettings({ adblock: prefs.adblock, bypass: prefs.bypass, proxyRules: prefs.proxyRules });
  }
  let history = store.get('kinox_history', []);          // {url,title,ts}
  let watchHistory = store.get('kinox_watch', []);       // {url,title,time,duration,ts}
  let speedDial = store.get('kinox_dial', [
    { name: 'YouTube', url: 'https://m.youtube.com' },
    { name: 'Google', url: 'https://www.google.com' },
    { name: 'Facebook', url: 'https://m.facebook.com' },
  ]);
  let pinned = store.get('kinox_pinned', []);
  let lastVisited = store.get('kinox_last', null);

  const DESKTOP_UA = 'Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36';
  const MOBILE_UA = 'Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Mobile Safari/537.36';

  let tabs = [];       // {id, webview, incognito, partition, title, url, detected:[], candidates:[], nextEpisodeUrl}
  let activeId = null;
  let tabSeq = 0;
  let player = null;
  let playerTabId = null;

  function toast(msg) {
    const el = $('#toast');
    el.textContent = msg;
    el.classList.remove('hidden');
    clearTimeout(toast._t);
    toast._t = setTimeout(() => el.classList.add('hidden'), 2600);
  }
  function activeTab() { return tabs.find((t) => t.id === activeId) || null; }
  function isHome(tab) { return !tab || !tab.url || tab.url === 'about:blank'; }
  function normalizeUrl(input) {
    const text = (input || '').trim();
    if (!text) return '';
    if (/^https?:\/\//i.test(text)) return text;
    if (/^[\w-]+(\.[\w-]+)+(\/\S*)?$/.test(text) && !text.includes(' ')) return 'https://' + text;
    return 'https://www.google.com/search?q=' + encodeURIComponent(text);
  }
  function hostOf(u) { try { return new URL(u).hostname.replace(/^www\./, ''); } catch (_) { return ''; } }
  const fmtTime = (s) => window.KinoPlayer.fmt(s);

  // ---------- Tabs ----------
  function createTab(url, incognito) {
    const id = ++tabSeq;
    const partition = incognito ? 'incognito-' + id + '-' + Date.now() : 'persist:kinox';
    const webview = document.createElement('webview');
    webview.setAttribute('partition', partition);
    if (api.webviewPreload) webview.setAttribute('preload', api.webviewPreload);
    webview.setAttribute('allowpopups', '');
    webview.setAttribute('useragent', prefs.desktop ? DESKTOP_UA : MOBILE_UA);
    const tab = { id, webview, incognito: !!incognito, partition, title: incognito ? 'Ẩn danh' : 'Tab mới',
      url: '', detected: [], candidates: [], nextEpisodeUrl: '', ready: false };
    tabs.push(tab);
    $('#webviews').appendChild(webview);
    wireWebview(tab);
    activateTab(id);
    if (url) navigate(tab, url);
    else renderAll();
    return tab;
  }
  function navigate(tab, url) {
    const target = normalizeUrl(url);
    if (!target) return;
    tab.url = target;
    tab.detected = []; tab.candidates = []; tab.nextEpisodeUrl = '';
    if (tab.ready) tab.webview.loadURL(target).catch(() => {});
    else tab.pendingUrl = target;
    renderAll();
  }
  function closeTab(id) {
    const idx = tabs.findIndex((t) => t.id === id);
    if (idx < 0) return;
    const [tab] = tabs.splice(idx, 1);
    tab.webview.remove();
    if (tab.incognito) api.clearPartition(tab.partition);
    if (activeId === id) {
      const next = tabs[Math.min(idx, tabs.length - 1)];
      if (next) activateTab(next.id);
      else createTab('', false);
    }
    renderAll();
  }
  function activateTab(id) {
    activeId = id;
    tabs.forEach((t) => t.webview.classList.toggle('active', t.id === id));
    renderAll();
  }
  function wireWebview(tab) {
    const wv = tab.webview;
    wv.addEventListener('dom-ready', () => {
      tab.ready = true;
      wv.executeJavaScript('window.__kinoxAdblock = ' + (prefs.adblock ? 'true' : 'false')).catch(() => {});
      if (prefs.forceDark) wv.executeJavaScript('window.__kinoxForceDark && window.__kinoxForceDark(true)').catch(() => {});
      if (tab.pendingUrl) { const u = tab.pendingUrl; tab.pendingUrl = null; wv.loadURL(u).catch(() => {}); }
    });
    wv.addEventListener('did-start-navigation', (e) => {
      if (e.isMainFrame) { tab.detected = []; tab.candidates = []; }
    });
    wv.addEventListener('did-navigate', (e) => onNavigated(tab, e.url));
    wv.addEventListener('did-navigate-in-page', (e) => { if (e.isMainFrame) onNavigated(tab, e.url, true); });
    wv.addEventListener('page-title-updated', (e) => { tab.title = e.title || tab.title; renderTabs(); });
    wv.addEventListener('did-finish-load', () => {
      if (prefs.forceDark) wv.executeJavaScript('window.__kinoxForceDark && window.__kinoxForceDark(true)').catch(() => {});
      renderNav();
    });
    wv.addEventListener('ipc-message', (e) => {
      if (e.channel === 'kinox-videos') {
        tab.candidates = e.args[0].candidates || [];
        tab.nextEpisodeUrl = e.args[0].nextEpisodeUrl || '';
        if (tab.id === activeId) renderFloating();
      } else if (e.channel === 'kinox-blocked-ad') {
        toast('Đã chặn 1 trang quảng cáo');
      }
    });
  }
  function onNavigated(tab, url, inPage) {
    if (!url || url === 'about:blank') return;
    tab.url = url;
    if (!tab.incognito && !inPage) {
      history = [{ url, title: tab.title || hostOf(url), ts: Date.now() },
        ...history.filter((h) => h.url !== url)].slice(0, 300);
      store.set('kinox_history', history);
      lastVisited = { url, title: tab.title || hostOf(url), ts: Date.now() };
      store.set('kinox_last', lastVisited);
    }
    if (tab.id === activeId) renderAll();
  }

  // ---------- Rendering ----------
  function renderTabs() {
    const wrap = $('#tabs');
    wrap.innerHTML = '';
    tabs.forEach((tab) => {
      const el = document.createElement('div');
      el.className = 'tab' + (tab.id === activeId ? ' active' : '') + (tab.incognito ? ' incognito' : '');
      el.innerHTML = `<span class="tab-title"></span><button class="tab-close" title="Đóng tab">✕</button>`;
      el.querySelector('.tab-title').textContent = (tab.incognito ? 'Ẩn danh · ' : '') + (tab.title || 'Tab mới');
      el.addEventListener('click', (e) => { if (!e.target.closest('.tab-close')) activateTab(tab.id); });
      el.querySelector('.tab-close').addEventListener('click', () => closeTab(tab.id));
      wrap.appendChild(el);
    });
  }
  function renderNav() {
    const tab = activeTab();
    const home = isHome(tab);
    $('#home').classList.toggle('hidden', !home);
    $('#webviews').classList.toggle('hidden', home);
    if (home) renderHome();
    const address = $('#address');
    if (document.activeElement !== address) address.value = home ? '' : (tab.url || '');
    $('#address-wrap').classList.toggle('incognito', !!(tab && tab.incognito));
    $('#incognito-badge').classList.toggle('hidden', !(tab && tab.incognito));
    $('#btn-pin').classList.toggle('hidden', home);
    $('#btn-pin').classList.toggle('pinned', !!(tab && pinned.some((p) => p.url === tab.url)));
    const dot = $('#bypass-dot');
    dot.className = prefs.bypass === 'off' ? 'hidden' : prefs.bypass;
    let canBack = false, canFwd = false;
    try { canBack = tab && tab.ready && tab.webview.canGoBack(); canFwd = tab && tab.ready && tab.webview.canGoForward(); } catch (_) {}
    $('#btn-back').disabled = !canBack;
    $('#btn-forward').disabled = !canFwd;
    renderFloating();
  }
  function bestSource(tab) {
    if (!tab) return null;
    const streams = [...tab.detected].sort((a, b) => {
      const score = (s) => (s.isHLS ? 100 : 40) + (s.timestamp / 1e13);
      return score(b) - score(a);
    });
    const topCandidate = tab.candidates[0] || null;
    if (topCandidate && topCandidate.url) {
      const match = streams.find((s) => s.url === topCandidate.url);
      return { url: topCandidate.url, isHLS: /\.m3u8/i.test(topCandidate.url),
        headers: match ? match.headers : {}, duration: topCandidate.duration,
        currentTime: topCandidate.currentTime, score: topCandidate.score };
    }
    if (streams.length) {
      const s = streams[0];
      const cand = tab.candidates.find((c) => c.url === s.url);
      return { url: s.url, isHLS: s.isHLS, headers: s.headers,
        duration: cand ? cand.duration : 0, currentTime: cand ? cand.currentTime : 0, score: cand ? cand.score : 0 };
    }
    if (topCandidate) return { url: '', isBlob: true, duration: topCandidate.duration, currentTime: topCandidate.currentTime, score: topCandidate.score };
    return null;
  }
  function renderFloating() {
    const tab = activeTab();
    const show = tab && !isHome(tab) && !!bestSource(tab) && !(player && player.isOpen());
    $('#floating-player').classList.toggle('hidden', !show);
  }
  function renderHome() {
    const home = $('#home');
    const dials = speedDial.map((d, i) => `
      <div class="dial" data-dial="${i}">
        <div class="dial-icon">${d.name === 'YouTube' ? '<span style="color:#FF3B30">▶</span>' :
          d.name === 'Google' ? '<span style="color:#4285F4">G</span>' :
          d.name === 'Facebook' ? '<span style="color:#1877F2">f</span>' : d.name.slice(0, 1).toUpperCase()}</div>
        <span>${d.name}</span>
      </div>`).join('');
    const last = lastVisited ? `
      <div class="home-section"><h3>Lần duyệt web trước</h3>
        <div class="home-card" id="home-last"><div class="grow">
          <div class="title"></div><div class="sub"></div></div><span>›</span></div></div>` : '';
    const watching = watchHistory.slice(0, 5).map((w, i) => `
      <div class="home-card" data-watch="${i}"><div class="grow">
        <div class="title"></div>
        <div class="sub">Xem tiếp từ ${fmtTime(w.time)}${w.duration ? ' / ' + fmtTime(w.duration) : ''}</div>
        <div class="progress-track"><div class="progress-fill" style="width:${w.duration ? Math.min(100, w.time / w.duration * 100) : 0}%"></div></div>
      </div><span>▶</span></div>`).join('');
    home.innerHTML = `
      <div class="home-logo">
        <div class="play-badge"><svg viewBox="0 0 24 24" width="42" height="42" preserveAspectRatio="xMidYMid meet" aria-label="KinoX"><path d="M5.5 5.2v13.6c0 .8.9 1.3 1.6.9l10-6.8c.6-.4.6-1.4 0-1.8l-10-6.8c-.7-.4-1.6.1-1.6.9z" fill="rgba(190,205,230,.55)"/><path d="M9 5.2v13.6c0 .8.9 1.3 1.6.9l10-6.8c.6-.4.6-1.4 0-1.8l-10-6.8c-.7-.4-1.6.1-1.6.9z" fill="#fff"/></svg></div>
        <h1>KinoX</h1><p>Trình duyệt xem phim không quảng cáo</p>
      </div>
      <div class="speed-dial">${dials}
        <div class="dial" id="dial-add"><div class="dial-icon add">+</div><span>Thêm</span></div>
      </div>
      ${last}
      ${watching ? `<div class="home-section"><h3>Đang xem dở</h3>${watching}</div>` : ''}`;
    home.querySelectorAll('[data-dial]').forEach((el) => {
      const d = speedDial[Number(el.dataset.dial)];
      el.addEventListener('click', () => navigate(activeTab(), d.url));
      el.addEventListener('contextmenu', (e) => {
        e.preventDefault();
        if (confirm('Xoá lối tắt "' + d.name + '"?')) {
          speedDial = speedDial.filter((x) => x !== d);
          store.set('kinox_dial', speedDial); renderHome();
        }
      });
    });
    $('#dial-add').addEventListener('click', () => {
      const root = openPanel(`<div class="glass-dialog"><h2>Thêm lối tắt</h2>
        <div class="setting-row"><span class="grow">Tên</span><input type="text" id="dial-name" placeholder="Ví dụ: Netflix"></div>
        <div class="setting-row"><span class="grow">Địa chỉ web</span><input type="text" id="dial-url" placeholder="netflix.com" style="width:220px"></div>
        <div style="display:flex;gap:10px;justify-content:flex-end;margin-top:18px">
          <button class="btn" id="dial-cancel">Huỷ</button><button class="btn primary" id="dial-save">Thêm</button>
        </div></div>`);
      root.querySelector('#dial-cancel').addEventListener('click', closePanel);
      root.querySelector('#dial-save').addEventListener('click', () => {
        const name = root.querySelector('#dial-name').value.trim();
        const url = root.querySelector('#dial-url').value.trim();
        if (!name || !url) { toast('Nhập đủ tên và địa chỉ'); return; }
        speedDial.push({ name, url: normalizeUrl(url) });
        store.set('kinox_dial', speedDial);
        closePanel(); renderHome();
      });
    });
    if (lastVisited) {
      const card = $('#home-last');
      card.querySelector('.title').textContent = lastVisited.title || lastVisited.url;
      card.querySelector('.sub').textContent = lastVisited.url;
      card.addEventListener('click', () => navigate(activeTab(), lastVisited.url));
    }
    home.querySelectorAll('[data-watch]').forEach((el) => {
      const w = watchHistory[Number(el.dataset.watch)];
      el.querySelector('.title').textContent = w.title || w.url;
      el.addEventListener('click', () => {
        const tab = activeTab();
        tab.resumeAt = w.time;
        navigate(tab, w.url);
        toast('Mở lại phim, bấm TRÌNH PHÁT để xem tiếp từ ' + fmtTime(w.time));
      });
    });
  }
  function renderAll() { renderTabs(); renderNav(); }

  // ---------- Panels / menu ----------
  function closePanel() { $('#panel-root').classList.add('hidden'); $('#panel-root').innerHTML = ''; }
  function openPanel(html) {
    const root = $('#panel-root');
    root.innerHTML = `<div class="panel-backdrop"></div>${html}`;
    root.classList.remove('hidden');
    root.querySelector('.panel-backdrop').addEventListener('click', closePanel);
    return root;
  }
  const menuIcons = {
    settings: '<svg viewBox="0 0 24 24" width="20" height="20" fill="none" stroke="currentColor" stroke-width="1.8"><circle cx="12" cy="12" r="3.2"/><path d="M12 2v3M12 19v3M2 12h3M19 12h3M4.5 4.5l2 2M17.5 17.5l2 2M19.5 4.5l-2 2M6.5 17.5l-2 2"/></svg>',
    moon: '<svg viewBox="0 0 24 24" width="20" height="20" fill="none" stroke="currentColor" stroke-width="1.8"><path d="M20 14A8.5 8.5 0 1 1 10 4a7 7 0 0 0 10 10z"/></svg>',
    monitor: '<svg viewBox="0 0 24 24" width="20" height="20" fill="none" stroke="currentColor" stroke-width="1.8"><rect x="3" y="4" width="18" height="12" rx="2"/><path d="M9 20h6M12 16v4"/></svg>',
    shield: '<svg viewBox="0 0 24 24" width="20" height="20" fill="none" stroke="currentColor" stroke-width="1.8"><path d="M12 3l7 3v6c0 4.5-3 7.5-7 9-4-1.5-7-4.5-7-9V6z"/></svg>',
    download: '<svg viewBox="0 0 24 24" width="20" height="20" fill="none" stroke="currentColor" stroke-width="1.8"><circle cx="12" cy="12" r="9"/><path d="M12 7v8M8.5 12L12 15.5 15.5 12"/></svg>',
    history: '<svg viewBox="0 0 24 24" width="20" height="20" fill="none" stroke="currentColor" stroke-width="1.8"><path d="M4 12a8 8 0 1 1 2.3 5.6M4 20v-5h5"/><path d="M12 8v4l3 2"/></svg>',
  };
  function bypassLabel() {
    return prefs.bypass === 'doh' ? 'Tầng 1: DNS 1.1.1.1 (DoH)' : prefs.bypass === 'proxy' ? 'Tầng 2: Proxy' : 'Tắt';
  }
  function openMenu() {
    const root = openPanel(`<div class="glass-menu">
      <button class="menu-item" data-m="settings">${menuIcons.settings}<span class="grow">Cài đặt</span></button>
      <button class="menu-item" data-m="dark">${menuIcons.moon}<span class="grow">Ép nền tối web</span>${prefs.forceDark ? '<span class="tick">✓</span>' : ''}</button>
      <button class="menu-item" data-m="desktop">${menuIcons.monitor}<span class="grow">${prefs.desktop ? 'Chế độ Di động' : 'Chế độ Máy tính'}</span>${prefs.desktop ? '<span class="tick">✓</span>' : ''}</button>
      <button class="menu-item" data-m="bypass">${menuIcons.shield}<span class="grow">Vượt chặn mạng<span class="sub">${bypassLabel()}</span></span></button>
      <button class="menu-item" data-m="downloads">${menuIcons.download}<span class="grow">Phim đã tải</span></button>
      <button class="menu-item" data-m="history">${menuIcons.history}<span class="grow">Lịch sử xem</span></button>
    </div>`);
    root.querySelectorAll('[data-m]').forEach((btn) => btn.addEventListener('click', () => {
      const kind = btn.dataset.m;
      if (kind === 'settings') openSettings();
      else if (kind === 'dark') { closePanel(); setForceDark(!prefs.forceDark); }
      else if (kind === 'desktop') { closePanel(); setDesktop(!prefs.desktop); }
      else if (kind === 'bypass') openBypass();
      else if (kind === 'downloads') openDownloads();
      else if (kind === 'history') openHistory();
    }));
  }
  function setForceDark(on) {
    prefs.forceDark = on; savePrefs();
    const tab = activeTab();
    if (tab && tab.ready) tab.webview.executeJavaScript(`window.__kinoxForceDark && window.__kinoxForceDark(${on})`).catch(() => {});
    toast(on ? 'Ép nền tối: Bật' : 'Ép nền tối: Tắt');
  }
  function setDesktop(on) {
    prefs.desktop = on; savePrefs();
    tabs.forEach((t) => { try { t.webview.setUserAgent(on ? DESKTOP_UA : MOBILE_UA); } catch (_) {} });
    const tab = activeTab();
    if (tab && tab.ready && !isHome(tab)) tab.webview.reload();
    toast(on ? 'Chế độ Máy tính' : 'Chế độ Di động');
  }
  function openBypass() {
    const root = openPanel(`<div class="glass-menu">
      <button class="menu-item" data-b="off"><span class="grow">Tắt</span>${prefs.bypass === 'off' ? '<span class="tick">✓</span>' : ''}</button>
      <button class="menu-item" data-b="doh"><span class="grow">Tầng 1: DNS 1.1.1.1 (DoH)</span>${prefs.bypass === 'doh' ? '<span class="tick">✓</span>' : ''}</button>
      <button class="menu-item" data-b="proxy"><span class="grow">Tầng 2: Proxy<span class="sub">${prefs.proxyRules || 'Chưa nhập proxy — vào Cài đặt'}</span></span>${prefs.bypass === 'proxy' ? '<span class="tick">✓</span>' : ''}</button>
    </div>`);
    root.querySelectorAll('[data-b]').forEach((btn) => btn.addEventListener('click', () => {
      prefs.bypass = btn.dataset.b;
      savePrefs(); closePanel(); renderNav();
      toast('Vượt chặn: ' + bypassLabel());
      const tab = activeTab();
      if (tab && tab.ready && !isHome(tab)) tab.webview.reload();
    }));
  }
  function selectRow(label, key, options) {
    return `<div class="setting-row"><span class="grow">${label}</span>
      <select data-pref="${key}">${options.map((o) =>
        `<option value="${o.v}" ${String(prefs[key]) === String(o.v) ? 'selected' : ''}>${o.t}</option>`).join('')}</select></div>`;
  }
  function openSettings() {
    const root = openPanel(`<div class="glass-dialog"><h2>Cài đặt</h2>
      ${selectRow('Giao diện', 'theme', [{ v: 'dark', t: 'Tối' }, { v: 'light', t: 'Sáng' }])}
      ${selectRow('Nhảy Intro', 'introSkip', [60, 85, 90, 120].map((v) => ({ v, t: '+' + v + 's' })))}
      ${selectRow('Tốc độ nhấn giữ', 'holdSpeed', [1.5, 2, 2.5, 3].map((v) => ({ v, t: v + 'x' })))}
      ${selectRow('Bước nhảy tua', 'seekSeconds', [5, 10, 15, 30, 60, 90].map((v) => ({ v, t: v + 's' })))}
      <div class="setting-row"><span class="grow">Chặn quảng cáo &amp; Pop-up</span>
        <button class="switch ${prefs.adblock ? 'on' : ''}" id="set-adblock"></button></div>
      <div class="setting-row"><span class="grow">Proxy (Tầng 2)<span class="sub" style="display:block;color:var(--muted);font-size:11.5px">Ví dụ: socks5://127.0.0.1:1080 hoặc http://host:port</span></span>
        <input type="text" id="set-proxy" value="${prefs.proxyRules || ''}" placeholder="socks5://…" style="width:190px"></div>
      <div class="setting-row"><span class="grow">Xoá lịch sử duyệt web</span>
        <select id="set-clear">
          <option value="">Chọn mốc…</option><option value="1800000">30 phút qua</option>
          <option value="86400000">1 ngày qua</option><option value="604800000">7 ngày qua</option>
          <option value="2592000000">30 ngày qua</option><option value="all">Tất cả</option>
        </select></div>
      <div style="display:flex;gap:10px;justify-content:flex-end;margin-top:18px">
        <button class="btn" id="set-close">Đóng</button>
      </div></div>`);
    root.querySelectorAll('[data-pref]').forEach((sel) => sel.addEventListener('change', () => {
      const key = sel.dataset.pref;
      prefs[key] = key === 'theme' ? sel.value : Number(sel.value);
      savePrefs(); applyTheme();
    }));
    root.querySelector('#set-adblock').addEventListener('click', (e) => {
      prefs.adblock = !prefs.adblock; savePrefs();
      e.currentTarget.classList.toggle('on', prefs.adblock);
      tabs.forEach((t) => { if (t.ready) t.webview.executeJavaScript('window.__kinoxAdblock = ' + prefs.adblock).catch(() => {}); });
    });
    root.querySelector('#set-proxy').addEventListener('change', (e) => {
      prefs.proxyRules = e.target.value.trim(); savePrefs();
      toast(prefs.proxyRules ? 'Đã lưu proxy' : 'Đã xoá proxy');
    });
    root.querySelector('#set-clear').addEventListener('change', (e) => {
      const v = e.target.value; if (!v) return;
      const cutoff = v === 'all' ? Infinity : Date.now() - Number(v);
      history = history.filter((h) => h.ts < Date.now() - cutoff && v !== 'all');
      if (v === 'all') { history = []; watchHistory = []; lastVisited = null; }
      store.set('kinox_history', history); store.set('kinox_watch', watchHistory); store.set('kinox_last', lastVisited);
      toast('Đã xoá lịch sử');
      e.target.value = '';
    });
    root.querySelector('#set-close').addEventListener('click', closePanel);
  }
  async function openDownloads() {
    const files = await api.listDownloads();
    const rows = files.length ? files.map((f, i) => `
      <div class="list-row"><div class="grow"><div class="title"></div>
        <div class="sub">${(f.size / 1048576).toFixed(1)} MB · ${new Date(f.mtime).toLocaleString('vi-VN')}</div></div>
        <button class="btn primary" data-play="${i}">Phát</button>
        <button class="btn danger" data-del="${i}">Xoá</button></div>`).join('')
      : '<p style="color:var(--muted)">Chưa có phim nào. Mở trình phát → menu ••• → Tải phim về máy.</p>';
    const root = openPanel(`<div class="glass-dialog"><h2>Phim đã tải</h2>${rows}
      <div style="display:flex;gap:10px;justify-content:flex-end;margin-top:18px">
        <button class="btn" id="dl-folder">Mở thư mục</button><button class="btn" id="dl-close">Đóng</button>
      </div></div>`);
    root.querySelectorAll('.list-row .title').forEach((el, i) => { el.textContent = files[i].name; });
    root.querySelectorAll('[data-play]').forEach((btn) => btn.addEventListener('click', () => {
      const f = files[Number(btn.dataset.play)];
      closePanel();
      openPlayer({ url: 'file:///' + f.path.replace(/\\/g, '/'), isHLS: false, headers: {},
        title: f.name, canTheater: false, startAt: 0 });
    }));
    root.querySelectorAll('[data-del]').forEach((btn) => btn.addEventListener('click', async () => {
      await api.deleteDownload(files[Number(btn.dataset.del)].path);
      openDownloads();
    }));
    root.querySelector('#dl-folder').addEventListener('click', () => api.openDownloadsFolder());
    root.querySelector('#dl-close').addEventListener('click', closePanel);
  }
  function openHistory() {
    const rows = watchHistory.length ? watchHistory.map((w, i) => `
      <div class="list-row"><div class="grow"><div class="title"></div>
        <div class="sub">${fmtTime(w.time)}${w.duration ? ' / ' + fmtTime(w.duration) : ''} · ${new Date(w.ts).toLocaleString('vi-VN')}</div></div>
        <button class="btn primary" data-open="${i}">Mở</button>
        <button class="btn danger" data-del="${i}">Xoá</button></div>`).join('')
      : '<p style="color:var(--muted)">Chưa có lịch sử xem.</p>';
    const root = openPanel(`<div class="glass-dialog"><h2>Lịch sử xem</h2>${rows}
      <div style="display:flex;gap:10px;justify-content:flex-end;margin-top:18px">
        <button class="btn danger" id="hist-clear">Xoá tất cả</button>
        <button class="btn" id="hist-close">Đóng</button>
      </div></div>`);
    root.querySelectorAll('.list-row .title').forEach((el, i) => { el.textContent = watchHistory[i].title || watchHistory[i].url; });
    root.querySelectorAll('[data-open]').forEach((btn) => btn.addEventListener('click', () => {
      const w = watchHistory[Number(btn.dataset.open)];
      closePanel();
      const tab = activeTab(); tab.resumeAt = w.time;
      navigate(tab, w.url);
    }));
    root.querySelectorAll('[data-del]').forEach((btn) => btn.addEventListener('click', () => {
      watchHistory.splice(Number(btn.dataset.del), 1);
      store.set('kinox_watch', watchHistory);
      openHistory();
    }));
    root.querySelector('#hist-clear').addEventListener('click', () => {
      watchHistory = []; store.set('kinox_watch', watchHistory); openHistory();
    });
    root.querySelector('#hist-close').addEventListener('click', closePanel);
  }

  // ---------- Player wiring ----------
  function ensurePlayer() {
    if (player) return player;
    player = window.KinoPlayer.create({
      root: $('#player-root'),
      prefs: () => prefs,
      toast,
      cyclePref: (key, options) => {
        const idx = options.indexOf(prefs[key]);
        prefs[key] = options[(idx + 1) % options.length];
        savePrefs();
      },
      theaterCmd: async (cmd, value) => {
        const tab = tabs.find((t) => t.id === playerTabId) || activeTab();
        if (!tab || !tab.ready) return null;
        try {
          if (cmd === 'state') return await tab.webview.executeJavaScript('window.__kinoxCmd && window.__kinoxCmd("state")');
          return await tab.webview.executeJavaScript(
            `window.__kinoxCmd && window.__kinoxCmd(${JSON.stringify(cmd)}, ${JSON.stringify(value ?? null)})`);
        } catch (_) { return null; }
      },
      onTheater: (on) => {
        const tab = tabs.find((t) => t.id === playerTabId) || activeTab();
        if (tab && tab.ready) {
          tab.webview.executeJavaScript(`window.__kinoxTheater && window.__kinoxTheater(${on})`).catch(() => {});
          if (!on && prefs.forceDark) {
            tab.webview.executeJavaScript('window.__kinoxForceDark && window.__kinoxForceDark(true)').catch(() => {});
          }
        }
      },
      onNextEpisode: (url) => {
        const tab = tabs.find((t) => t.id === playerTabId) || activeTab();
        player.close();
        if (tab) navigate(tab, url);
        toast('Đang mở tập sau…');
      },
      onDownload: async (source) => {
        toast('Đang tải phim…');
        await api.download({ url: source.url, headers: source.headers || {}, title: source.title || 'KinoX' });
      },
      onPip: (payload) => api.openPip(payload),
      onProgress: (time, duration) => {
        const tab = tabs.find((t) => t.id === playerTabId);
        if (!tab || tab.incognito || !tab.url || time < 5) return;
        watchHistory = [{ url: tab.url, title: tab.title || hostOf(tab.url), time, duration, ts: Date.now() },
          ...watchHistory.filter((w) => w.url !== tab.url)].slice(0, 100);
        store.set('kinox_watch', watchHistory);
      },
      onClose: () => { renderFloating(); if (isHome(activeTab())) renderHome(); },
    });
    return player;
  }
  function openPlayer(source) {
    const tab = activeTab();
    playerTabId = tab ? tab.id : null;
    ensurePlayer().open({
      ...source,
      pageUrl: source.pageUrl || (tab ? tab.url : ''),
      title: source.title || (tab ? tab.title : 'KinoX'),
      nextEpisodeUrl: source.nextEpisodeUrl || (tab ? tab.nextEpisodeUrl : ''),
      canTheater: source.canTheater !== false && !!tab && !isHome(tab),
      startAt: source.startAt ?? (tab && tab.resumeAt) ?? source.currentTime ?? 0,
    });
    if (tab) tab.resumeAt = null;
    renderFloating();
  }
  function openBestVideo() {
    const tab = activeTab();
    const best = bestSource(tab);
    if (!best) { toast('Chưa bắt được video nào trên trang này'); return; }
    openPlayer(best);
  }
  function openVideoPicker() {
    const tab = activeTab();
    if (!tab) return;
    const items = [];
    const seen = new Set();
    [...tab.candidates].forEach((c) => {
      const key = c.url || ('blob-' + c.duration);
      if (seen.has(key)) return; seen.add(key);
      const match = tab.detected.find((s) => s.url === c.url);
      items.push({ url: c.url, isBlob: c.isBlob, isHLS: /\.m3u8/i.test(c.url || ''),
        headers: match ? match.headers : {}, duration: c.duration, currentTime: c.currentTime,
        label: (c.isLastPlayed ? '(Đang xem) ' : '') + (c.isBlob ? 'Video trên trang (Theater)' : hostOf(c.url)) +
          (c.duration ? ' · ' + fmtTime(c.duration) : '') + (/\.m3u8/i.test(c.url || '') ? ' · HLS' : '') });
    });
    tab.detected.forEach((s) => {
      if (seen.has(s.url)) return; seen.add(s.url);
      items.push({ url: s.url, isHLS: s.isHLS, headers: s.headers, duration: 0, currentTime: 0,
        label: hostOf(s.url) + (s.isHLS ? ' · HLS' : ' · MP4') });
    });
    if (items.length < 2) { openBestVideo(); return; }
    const root = openPanel(`<div class="glass-dialog"><h2>Chọn video</h2>${
      items.map((it, i) => `<div class="list-row"><div class="grow"><div class="title"></div></div>
        <button class="btn primary" data-pick="${i}">Phát</button></div>`).join('')}
      <div style="display:flex;justify-content:flex-end;margin-top:16px"><button class="btn" id="pick-close">Đóng</button></div></div>`);
    root.querySelectorAll('.list-row .title').forEach((el, i) => { el.textContent = items[i].label; });
    root.querySelectorAll('[data-pick]').forEach((btn) => btn.addEventListener('click', () => {
      closePanel();
      openPlayer(items[Number(btn.dataset.pick)]);
    }));
    root.querySelector('#pick-close').addEventListener('click', closePanel);
  }

  // ---------- Chrome events ----------
  function applyTheme() { document.body.classList.toggle('light', prefs.theme === 'light'); }
  $('#btn-new-tab').addEventListener('click', () => createTab('', false));
  $('#btn-new-incognito').addEventListener('click', () => createTab('', true));
  $('#win-min').addEventListener('click', () => api.windowAction('minimize'));
  $('#win-max').addEventListener('click', () => api.windowAction('maximize'));
  $('#win-close').addEventListener('click', () => api.windowAction('close'));
  $('#btn-back').addEventListener('click', () => { const t = activeTab(); if (t && t.ready && t.webview.canGoBack()) t.webview.goBack(); });
  $('#btn-forward').addEventListener('click', () => { const t = activeTab(); if (t && t.ready && t.webview.canGoForward()) t.webview.goForward(); });
  $('#btn-reload').addEventListener('click', () => { const t = activeTab(); if (t && t.ready && !isHome(t)) t.webview.reload(); });
  $('#btn-home').addEventListener('click', () => {
    const t = activeTab();
    if (t) { t.url = ''; t.detected = []; t.candidates = []; renderAll(); }
  });
  $('#btn-pin').addEventListener('click', () => {
    const t = activeTab();
    if (!t || isHome(t)) return;
    if (pinned.some((p) => p.url === t.url)) pinned = pinned.filter((p) => p.url !== t.url);
    else pinned.push({ url: t.url, title: t.title });
    store.set('kinox_pinned', pinned);
    renderNav();
    toast(pinned.some((p) => p.url === t.url) ? 'Đã ghim trang' : 'Đã bỏ ghim');
  });
  $('#btn-menu').addEventListener('click', openMenu);
  const address = $('#address');
  address.addEventListener('keydown', (e) => {
    if (e.key === 'Enter') { navigate(activeTab(), address.value); address.blur(); }
    if (e.key === 'Escape') { address.blur(); renderNav(); }
  });
  address.addEventListener('focus', () => address.select());
  $('#floating-player').addEventListener('click', openBestVideo);
  $('#floating-player').addEventListener('contextmenu', (e) => { e.preventDefault(); openVideoPicker(); });
  document.addEventListener('keydown', (e) => {
    if (player && player.isOpen()) return;
    if ((e.ctrlKey || e.metaKey) && e.key.toLowerCase() === 't') { e.preventDefault(); createTab('', e.shiftKey); }
    else if ((e.ctrlKey || e.metaKey) && e.key.toLowerCase() === 'w') { e.preventDefault(); if (activeId) closeTab(activeId); }
    else if ((e.ctrlKey || e.metaKey) && e.key.toLowerCase() === 'l') { e.preventDefault(); address.focus(); }
    else if (e.key === 'Escape') closePanel();
  });

  api.onToast(toast);
  api.onNewTab(({ url }) => createTab(url, false));
  api.onVideoDetected(({ webContentsId, url, isHLS, headers, timestamp }) => {
    const tab = tabs.find((t) => { try { return t.ready && t.webview.getWebContentsId() === webContentsId; } catch (_) { return false; } })
      || activeTab();
    if (!tab) return;
    if (!tab.detected.some((s) => s.url === url)) {
      tab.detected.push({ url, isHLS, headers, timestamp });
      if (tab.detected.length > 40) tab.detected.shift();
    }
    if (tab.id === activeId) renderFloating();
  });
  api.onDownloadProgress(({ done, total, segments }) => {
    if (total > 0) toast('Đang tải ' + Math.round(done / total * 100) + '%' + (segments ? ' (' + done + '/' + total + ' đoạn)' : ''));
  });

  // ---------- Boot ----------
  // First tab + Home render synchronously, before any IPC round-trip, so the
  // window never opens black/empty even if settings load slowly or fails.
  applyTheme();
  createTab('', false);
  renderAll();
  (async () => {
    try {
      const main = await api.getSettings();
      if (main && typeof main === 'object') {
        if (typeof main.adblock === 'boolean') prefs.adblock = main.adblock;
        if (main.bypass) prefs.bypass = main.bypass;
        prefs.proxyRules = main.proxyRules || prefs.proxyRules;
        renderNav();
      }
    } catch (_) {}
  })();
})();

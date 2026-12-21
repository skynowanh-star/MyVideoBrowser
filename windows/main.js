'use strict';
const { app, BrowserWindow, ipcMain, session, shell } = require('electron');
const fs = require('fs');
const path = require('path');
const { Readable } = require('stream');
const { pipeline } = require('stream/promises');

const AD_PATTERNS = ['popads','popcash','adsterra','propellerads','exoclick','clickadu','hilltopads','juicyads','mgid','tsyndicate','acscdn','onclkds','monetag','trafficjunky','doubleclick','googlesyndication','adserver','vast','banner','popunder','adnxs','criteo','taboola','outbrain'];
const AD_URL_RE = new RegExp('(^|[./_-])(' + AD_PATTERNS.join('|') + ')([./_-]|$)', 'i');
const STREAM_RE = /\.(m3u8|mp4)(\?|#|$)/i;
const BANNER_WORDS = /(banner|advert|promo|sponsor|popup|doubleclick|exoclick|preview|short_ad|vast|vpaid|\.gif(\?|$))/i;

let mainWindow = null;
let pipWindow = null;
let settings = { adblock: true, bypass: 'off', proxyRules: '' };
const attachedSessions = new Set();
const streamHeaders = new Map(); // url -> headers captured from the page request
const hostHeaders = new Map();   // stream host -> last headers (for hls.js segments)

function settingsFile() { return path.join(app.getPath('userData'), 'settings.json'); }
function loadSettings() {
  try { settings = { ...settings, ...JSON.parse(fs.readFileSync(settingsFile(), 'utf8')) }; } catch (_) {}
}
function saveSettings() {
  try { fs.mkdirSync(path.dirname(settingsFile()), { recursive: true }); fs.writeFileSync(settingsFile(), JSON.stringify(settings)); } catch (_) {}
}
function applyHostResolver() {
  try {
    if (settings.bypass === 'doh' || settings.bypass === 'proxy') {
      app.configureHostResolver({ enableBuiltInResolver: true, secureDnsMode: 'secure', secureDnsServers: ['https://cloudflare-dns.com/dns-query'] });
    } else {
      app.configureHostResolver({ enableBuiltInResolver: true, secureDnsMode: 'off' });
    }
  } catch (_) {}
}
async function applyProxy() {
  const rules = settings.bypass === 'proxy' && settings.proxyRules ? settings.proxyRules : 'direct://';
  for (const ses of [session.defaultSession, session.fromPartition('persist:kinox')]) {
    try { await ses.setProxy({ proxyRules: rules }); } catch (_) {}
  }
}
function send(channel, payload) {
  if (mainWindow && !mainWindow.isDestroyed()) mainWindow.webContents.send(channel, payload);
}
function hostOf(u) { try { return new URL(u).hostname.replace(/^www\./, ''); } catch (_) { return ''; } }
function sameSite(a, b) {
  const ha = hostOf(a), hb = hostOf(b);
  return ha && hb && (ha === hb || ha.endsWith('.' + hb) || hb.endsWith('.' + ha));
}
function isAdUrl(u) { return AD_URL_RE.test(u || ''); }

function attachSession(ses) {
  if (!ses || attachedSessions.has(ses)) return;
  attachedSessions.add(ses);
  ses.webRequest.onBeforeRequest((details, callback) => {
    if (settings.adblock && details.resourceType !== 'mainFrame' && isAdUrl(details.url)) {
      return callback({ cancel: true });
    }
    callback({});
  });
  ses.webRequest.onBeforeSendHeaders((details, callback) => {
    const headers = { ...details.requestHeaders };
    const url = details.url;
    // Inject captured Referer/Origin/Cookie/UA for player (hls.js) requests so
    // CDNs that check them do not answer 403; this also sidesteps CORS preflight
    // header restrictions because it happens at the network layer.
    let known = streamHeaders.get(url);
    if (!known && (STREAM_RE.test(url) || /\.(ts|m4s|aac|key)(\?|#|$)/i.test(url))) {
      known = hostHeaders.get(hostOf(url));
    }
    if (known) {
      for (const k of ['Referer', 'Origin', 'Cookie', 'User-Agent']) {
        if (known[k] && !headers[k]) headers[k] = known[k];
      }
    }
    if (STREAM_RE.test(url) && !BANNER_WORDS.test(url) && details.webContentsId) {
      const captured = {};
      for (const k of ['Referer', 'Origin', 'Cookie', 'User-Agent']) {
        const found = Object.keys(details.requestHeaders).find((h) => h.toLowerCase() === k.toLowerCase());
        if (found) captured[k] = details.requestHeaders[found];
      }
      streamHeaders.set(url, captured);
      hostHeaders.set(hostOf(url), captured);
      if (streamHeaders.size > 300) streamHeaders.delete(streamHeaders.keys().next().value);
      send('kinox:video-detected', {
        webContentsId: details.webContentsId,
        url,
        isHLS: /\.m3u8(\?|#|$)/i.test(url),
        headers: captured,
        timestamp: Date.now(),
      });
    }
    callback({ requestHeaders: headers });
  });
}

function downloadsDir() {
  const portableDir = process.env.PORTABLE_EXECUTABLE_DIR;
  const base = portableDir ? path.join(portableDir, 'KinoXDownloads') : path.join(app.getPath('downloads'), 'KinoX');
  fs.mkdirSync(base, { recursive: true });
  return base;
}
function safeName(name) {
  return (name || 'kinox-video').replace(/[\\/:*?"<>|]/g, ' ').replace(/\s+/g, ' ').trim().slice(0, 80) || 'kinox-video';
}
async function fetchWithHeaders(url, headers) {
  const res = await fetch(url, { headers: headers || {}, redirect: 'follow' });
  if (!res.ok) throw new Error('HTTP ' + res.status);
  return res;
}
async function downloadVideo({ url, headers, title }) {
  const dir = downloadsDir();
  const isHLS = /\.m3u8(\?|#|$)/i.test(url);
  const file = path.join(dir, safeName(title) + (isHLS ? '.ts' : '.mp4'));
  if (!isHLS) {
    const res = await fetchWithHeaders(url, headers);
    const total = Number(res.headers.get('content-length') || 0);
    let done = 0;
    const src = Readable.fromWeb(res.body);
    src.on('data', (chunk) => { done += chunk.length; send('kinox:download-progress', { file, done, total }); });
    await pipeline(src, fs.createWriteStream(file));
    return file;
  }
  // HLS: pick best variant, then append segments sequentially into one .ts.
  let playlistUrl = url;
  let text = await (await fetchWithHeaders(playlistUrl, headers)).text();
  if (text.includes('#EXT-X-STREAM-INF')) {
    let best = null, bestBw = -1;
    const lines = text.split(/\r?\n/);
    for (let i = 0; i < lines.length; i++) {
      if (lines[i].startsWith('#EXT-X-STREAM-INF')) {
        const bw = Number((lines[i].match(/BANDWIDTH=(\d+)/) || [])[1] || 0);
        const next = (lines[i + 1] || '').trim();
        if (next && bw >= bestBw) { bestBw = bw; best = next; }
      }
    }
    if (best) {
      playlistUrl = new URL(best, playlistUrl).href;
      text = await (await fetchWithHeaders(playlistUrl, headers)).text();
    }
  }
  if (/#EXT-X-KEY:[^\n]*METHOD=(AES-128|SAMPLE-AES)/i.test(text)) {
    throw new Error('Luồng HLS mã hoá AES — chưa tải offline được, hãy xem trực tiếp.');
  }
  const segments = text.split(/\r?\n/).map((l) => l.trim()).filter((l) => l && !l.startsWith('#'))
    .map((l) => new URL(l, playlistUrl).href);
  if (!segments.length) throw new Error('Không tìm thấy segment trong playlist.');
  const out = fs.createWriteStream(file);
  try {
    for (let i = 0; i < segments.length; i++) {
      const res = await fetchWithHeaders(segments[i], headers);
      await pipeline(Readable.fromWeb(res.body), out, { end: false });
      send('kinox:download-progress', { file, done: i + 1, total: segments.length, segments: true });
    }
  } finally { out.end(); }
  return file;
}

function createWindow() {
  mainWindow = new BrowserWindow({
    width: 1280, height: 820, minWidth: 900, minHeight: 560,
    frame: false, backgroundColor: '#090C12', show: false,
    icon: path.join(__dirname, 'assets', 'icon.png'),
    webPreferences: {
      preload: path.join(__dirname, 'preload.js'),
      contextIsolation: true, nodeIntegration: false, webviewTag: true,
    },
  });
  mainWindow.loadFile(path.join(__dirname, 'renderer', 'index.html'));
  mainWindow.once('ready-to-show', () => mainWindow.show());
  mainWindow.on('maximize', () => send('kinox:window-state', { maximized: true }));
  mainWindow.on('unmaximize', () => send('kinox:window-state', { maximized: false }));
}

app.on('web-contents-created', (_event, contents) => {
  if (contents.getType() === 'webview') {
    attachSession(contents.session);
    contents.setWindowOpenHandler(({ url }) => {
      const current = contents.getURL();
      if (settings.adblock && !sameSite(url, current)) {
        send('kinox:toast', 'Đã chặn 1 trang quảng cáo');
        return { action: 'deny' };
      }
      send('kinox:new-tab', { url, incognito: false });
      return { action: 'deny' };
    });
    contents.on('will-navigate', (event, url) => {
      if (settings.adblock && isAdUrl(url) && !sameSite(url, contents.getURL())) {
        event.preventDefault();
        send('kinox:toast', 'Đã chặn 1 trang quảng cáo');
      }
    });
  }
});

ipcMain.handle('kinox:get-settings', () => settings);
ipcMain.handle('kinox:set-settings', async (_e, patch) => {
  settings = { ...settings, ...patch };
  saveSettings(); applyHostResolver(); await applyProxy();
  return settings;
});
ipcMain.on('kinox:window', (_e, action) => {
  if (!mainWindow) return;
  if (action === 'minimize') mainWindow.minimize();
  else if (action === 'maximize') mainWindow.isMaximized() ? mainWindow.unmaximize() : mainWindow.maximize();
  else if (action === 'close') mainWindow.close();
});
ipcMain.handle('kinox:clear-partition', async (_e, partition) => {
  try {
    const ses = session.fromPartition(partition);
    await ses.clearStorageData();
    await ses.clearCache();
  } catch (_) {}
  return true;
});
ipcMain.handle('kinox:download', async (_e, payload) => {
  try {
    const file = await downloadVideo(payload);
    send('kinox:toast', 'Đã tải xong: ' + path.basename(file));
    return { ok: true, file };
  } catch (err) {
    send('kinox:toast', 'Tải lỗi: ' + err.message);
    return { ok: false, error: err.message };
  }
});
ipcMain.handle('kinox:list-downloads', () => {
  const dir = downloadsDir();
  return fs.readdirSync(dir)
    .filter((f) => /\.(mp4|ts|mkv|webm)$/i.test(f))
    .map((f) => { const p = path.join(dir, f); const st = fs.statSync(p); return { name: f, path: p, size: st.size, mtime: st.mtimeMs }; })
    .sort((a, b) => b.mtime - a.mtime);
});
ipcMain.handle('kinox:delete-download', (_e, file) => {
  try { if (file.startsWith(downloadsDir())) fs.unlinkSync(file); return true; } catch (_) { return false; }
});
ipcMain.handle('kinox:open-downloads-folder', () => shell.openPath(downloadsDir()));
ipcMain.handle('kinox:open-pip', (_e, payload) => {
  if (payload && payload.url) {
    const known = streamHeaders.get(payload.url) || {};
    streamHeaders.set(payload.url, { ...known, ...(payload.headers || {}) });
    hostHeaders.set(hostOf(payload.url), streamHeaders.get(payload.url));
  }
  if (pipWindow && !pipWindow.isDestroyed()) pipWindow.close();
  pipWindow = new BrowserWindow({
    width: 480, height: 270, frame: false, alwaysOnTop: true, resizable: true,
    backgroundColor: '#000000',
    webPreferences: { preload: path.join(__dirname, 'preload.js'), contextIsolation: true, nodeIntegration: false },
  });
  const q = new URLSearchParams({
    pip: '1', url: payload.url || '', time: String(payload.time || 0),
    rate: String(payload.rate || 1), title: payload.title || 'KinoX PiP',
  });
  pipWindow.loadFile(path.join(__dirname, 'renderer', 'index.html'), { search: q.toString() });
  pipWindow.on('closed', () => { pipWindow = null; });
  return true;
});
ipcMain.on('kinox:pip-close', () => { if (pipWindow && !pipWindow.isDestroyed()) pipWindow.close(); });

loadSettings();
applyHostResolver();
app.whenReady().then(async () => {
  attachSession(session.defaultSession);
  attachSession(session.fromPartition('persist:kinox'));
  await applyProxy();
  createWindow();
  app.on('activate', () => { if (BrowserWindow.getAllWindows().length === 0) createWindow(); });
});
app.on('window-all-closed', () => { if (process.platform !== 'darwin') app.quit(); });

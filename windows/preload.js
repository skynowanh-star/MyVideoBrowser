'use strict';
// NOTE: this preload runs sandboxed (Electron default). Sandboxed preloads may
// only require 'electron' (+ events/timers/url) — requiring 'path' throws and
// the whole preload dies, leaving window.kinoxAPI undefined. Build the
// webview preload URL with plain string ops instead.
const { contextBridge, ipcRenderer } = require('electron');

const dir = String(__dirname || '').replace(/\\/g, '/');
const webviewPreload = 'file:///' + dir.replace(/^\/+/, '') + '/webview-preload.js';

contextBridge.exposeInMainWorld('kinoxAPI', {
  webviewPreload,
  getSettings: () => ipcRenderer.invoke('kinox:get-settings'),
  setSettings: (patch) => ipcRenderer.invoke('kinox:set-settings', patch),
  windowAction: (action) => ipcRenderer.send('kinox:window', action),
  clearPartition: (partition) => ipcRenderer.invoke('kinox:clear-partition', partition),
  download: (payload) => ipcRenderer.invoke('kinox:download', payload),
  listDownloads: () => ipcRenderer.invoke('kinox:list-downloads'),
  deleteDownload: (file) => ipcRenderer.invoke('kinox:delete-download', file),
  openDownloadsFolder: () => ipcRenderer.invoke('kinox:open-downloads-folder'),
  openPip: (payload) => ipcRenderer.invoke('kinox:open-pip', payload),
  closePip: () => ipcRenderer.send('kinox:pip-close'),
  onVideoDetected: (fn) => ipcRenderer.on('kinox:video-detected', (_e, p) => fn(p)),
  onToast: (fn) => ipcRenderer.on('kinox:toast', (_e, msg) => fn(msg)),
  onNewTab: (fn) => ipcRenderer.on('kinox:new-tab', (_e, p) => fn(p)),
  onDownloadProgress: (fn) => ipcRenderer.on('kinox:download-progress', (_e, p) => fn(p)),
  onWindowState: (fn) => ipcRenderer.on('kinox:window-state', (_e, p) => fn(p)),
});

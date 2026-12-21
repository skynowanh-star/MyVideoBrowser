'use strict';
const { contextBridge, ipcRenderer } = require('electron');
const path = require('path');
const { pathToFileURL } = require('url');

contextBridge.exposeInMainWorld('kinoxAPI', {
  webviewPreload: pathToFileURL(path.join(__dirname, 'webview-preload.js')).href,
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

'use strict';
// Runs in every page of the window. The local PC list page gets the client API;
// a PC's viewer page only gets "change PC" (the main process checks the sender).
const { contextBridge, ipcRenderer } = require('electron');

// On macOS the app reads controllers itself (Chromium misses some Bluetooth
// pads); the latest state arrives from the main process.
const nativePads = ipcRenderer.sendSync('gamepads:native') === true;
let padsJson = '[]';
let padListener = null;
if (nativePads) ipcRenderer.on('gamepads', (_e, json) => {
  padsJson = typeof json === 'string' ? json : '[]';
  padListener?.();
});
const padApi = nativePads ? { gamepads: () => padsJson, onGamepads: (fn) => { padListener = typeof fn === 'function' ? fn : null; }, rumble: (index, strong, weak) => {
  // Whether this pad can vibrate comes with its state.
  let pad;
  try { pad = JSON.parse(padsJson).find((p) => p.index === index); } catch { /* not a pad list */ }
  if (!pad || pad.rumble !== true) return false;
  ipcRenderer.send('gamepads:rumble', index, strong, weak);
  return true;
} } : {};

if (location.protocol === 'file:') {
  contextBridge.exposeInMainWorld('tailremoteDesktop', {
    state: () => ipcRenderer.invoke('home:state'),
    connect: (url, name) => ipcRenderer.invoke('home:connect', url, name),
    forget: (url) => ipcRenderer.invoke('home:forget', url),
    checkUpdate: () => ipcRenderer.invoke('home:checkUpdate'),
    onHosts: (fn) => ipcRenderer.on('hosts', (_e, hosts) => fn(hosts)),
    ...padApi,
  });
} else {
  contextBridge.exposeInMainWorld('tailremoteDesktop', {
    changeHost: () => ipcRenderer.send('viewer:changeHost'),
    ...padApi,
  });
}

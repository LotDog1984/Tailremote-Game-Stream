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
    connect: (name, kind) => ipcRenderer.invoke('home:connect', name, kind),
    connectAddress: (address) => ipcRenderer.invoke('home:connectAddress', address),
    checkUpdate: () => ipcRenderer.invoke('home:checkUpdate'),
    onPcs: (fn) => ipcRenderer.on('pcs', (_e, pcs) => fn(pcs)),
    ...padApi,
  });
} else {
  contextBridge.exposeInMainWorld('tailremoteDesktop', {
    changeHost: () => ipcRenderer.send('viewer:changeHost'),
    ...padApi,
  });
}

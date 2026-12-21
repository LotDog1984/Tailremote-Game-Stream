'use strict';
// Runs in every page of the window. The local PC list page gets the client API;
// a PC's viewer page only gets "change PC" (the main process checks the sender).
const { contextBridge, ipcRenderer } = require('electron');

if (location.protocol === 'file:') {
  contextBridge.exposeInMainWorld('tailremoteDesktop', {
    state: () => ipcRenderer.invoke('home:state'),
    connect: (url, name) => ipcRenderer.invoke('home:connect', url, name),
    forget: (url) => ipcRenderer.invoke('home:forget', url),
    checkUpdate: () => ipcRenderer.invoke('home:checkUpdate'),
    onHosts: (fn) => ipcRenderer.on('hosts', (_e, hosts) => fn(hosts)),
  });
} else {
  contextBridge.exposeInMainWorld('tailremoteDesktop', {
    changeHost: () => ipcRenderer.send('viewer:changeHost'),
  });
}

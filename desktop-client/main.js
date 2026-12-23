'use strict';
// Tailremote Game Stream desktop client (macOS and Linux).
//
// A small Chromium shell around the host's own viewer: it finds PCs on the
// network, remembers them, opens the viewer full window, and lets the
// viewer use pointer lock, keyboard lock, fullscreen and controllers. All
// streaming features (app list, codec, HDR, frame rate, bitrate, resolution)
// come from the viewer the PC serves, so they always match the host version.
const { app, BrowserWindow, Menu, dialog, ipcMain, net, session, shell } = require('electron');
const os = require('os');
const path = require('path');
const { createStore, normalizeHostUrl } = require('./store');
const { startDiscovery } = require('./discovery');
const { pcFromAddress, probe } = require('./pcs');
const updater = require('./updater');
const { startNativePads } = require('./native-pads');

// Hardware HEVC/AV1 decode for WebRTC where the platform has it; keep the
// stream running at full rate when the window is in the background.
app.commandLine.appendSwitch('enable-features', 'WebRtcAllowH265Receive,PlatformHEVCDecoderSupport');
app.commandLine.appendSwitch('disable-renderer-backgrounding');
app.commandLine.appendSwitch('disable-background-timer-throttling');
app.commandLine.appendSwitch('disable-backgrounding-occluded-windows');
app.commandLine.appendSwitch('autoplay-policy', 'no-user-gesture-required');

const PROBE_EVERY_MS = 4000;
const HOME = path.join(__dirname, 'home', 'index.html');
const ALLOWED_PERMISSIONS = new Set([
  'pointerLock',
  'keyboardLock',
  'fullscreen',
  'clipboard-read',
  'clipboard-sanitized-write',
]);

let win = null;
let store = null;
let hostOrigin = null; // origin of the PC being viewed; only it gets permissions
let hostName = '';
let stopDiscovery = null;
const reachable = new Map(); // address -> whether it answered last time
let probeTimer = null;
let updateBusy = false;
let nativePads = null;

function isHomeUrl(url) {
  return url.startsWith('file:') && decodeURIComponent(new URL(url).pathname).endsWith('/home/index.html');
}

function originOf(url) {
  try {
    return new URL(url).origin;
  } catch {
    return null;
  }
}

function fromHome(event) {
  const url = event.senderFrame?.url || '';
  return isHomeUrl(url);
}

function goHome(error) {
  hostOrigin = null;
  hostName = '';
  if (win?.isFullScreen()) win.setFullScreen(false);
  win?.loadFile(HOME, error ? { query: { error } } : undefined);
  if (!stopDiscovery) stopDiscovery = startDiscovery(onFound);
  checkAll();
}

function onHome() {
  return Boolean(win) && !win.isDestroyed() && !hostOrigin;
}

// What the connection screen shows: names and lights, no addresses.
// A light is null until the first check is done.
function pcList() {
  const light = (url) => (url ? reachable.get(url) ?? null : false);
  return store.pcs().map((pc) => ({ name: pc.name, lan: light(pc.lan), tailscale: light(pc.tailscale) }));
}

function sendPcs() {
  if (onHome()) win.webContents.send('pcs', pcList());
}

async function check(url) {
  const ok = await probe(net.fetch.bind(net), url);
  if (reachable.get(url) !== ok) {
    reachable.set(url, ok);
    sendPcs();
  }
  return ok;
}

// Keeps the lights right while the connection screen is open.
async function checkAll() {
  clearTimeout(probeTimer);
  if (!onHome()) return;
  const urls = store.pcs().flatMap((pc) => [pc.lan, pc.tailscale]).filter(Boolean);
  await Promise.all(urls.map(check));
  clearTimeout(probeTimer);
  probeTimer = setTimeout(checkAll, PROBE_EVERY_MS);
}

function onFound(pc) {
  store.addPc(pc);
  sendPcs();
  checkAll();
}

function openPc(url, name) {
  hostOrigin = originOf(url);
  hostName = name;
  clearTimeout(probeTimer);
  if (stopDiscovery) {
    stopDiscovery();
    stopDiscovery = null;
  }
  win.loadURL(url);
}

// Opens a PC over 'lan' or 'tailscale'. False when it doesn't answer there.
async function connectTo(name, kind) {
  if (kind !== 'lan' && kind !== 'tailscale') return false;
  const pc = store.pcs().find((p) => p.name === name);
  const url = pc?.[kind];
  if (!url || !(await check(url)) || !onHome()) return false;
  store.addPc(pc, { first: true });
  openPc(url, pc.name);
  return true;
}

function connectAddress(address) {
  const url = normalizeHostUrl(address);
  if (!url) return false;
  store.addPc(pcFromAddress(url), { first: true });
  openPc(url, store.pcs()[0].name);
  return true;
}

function createWindow() {
  win = new BrowserWindow({
    width: 1280,
    height: 800,
    minWidth: 640,
    minHeight: 420,
    backgroundColor: '#0b0f14',
    title: 'Tailremote Game Stream',
    autoHideMenuBar: process.platform === 'linux',
    webPreferences: {
      preload: path.join(__dirname, 'preload.js'),
      contextIsolation: true,
      sandbox: true,
      nodeIntegration: false,
      backgroundThrottling: false,
      spellcheck: false,
    },
  });

  const wc = win.webContents;
  // Stay on the chosen PC; anything else opens in the normal browser.
  wc.on('will-navigate', (event, url) => {
    if (isHomeUrl(url)) return;
    if (hostOrigin && originOf(url) === hostOrigin) return;
    event.preventDefault();
    if (/^https?:/.test(url)) shell.openExternal(url);
  });
  wc.setWindowOpenHandler(({ url }) => {
    if (/^https?:/.test(url)) shell.openExternal(url);
    return { action: 'deny' };
  });
  wc.on('did-fail-load', (_e, code, desc, url, isMainFrame) => {
    if (!isMainFrame || code === -3 || isHomeUrl(url)) return; // -3: aborted by a newer load
    goHome(`Could not reach ${hostName}: ${desc}`);
  });
  wc.on('render-process-gone', () => goHome('The viewer stopped unexpectedly. Connect again.'));
  wc.on('page-title-updated', (event, title) => {
    event.preventDefault();
    win.setTitle(hostOrigin ? `${title} · Tailremote Game Stream` : 'Tailremote Game Stream');
  });
  goHome();
}

function installPermissions() {
  const ses = session.defaultSession;
  const allowed = (wc, permission, requestingUrl) => {
    const origin = originOf(requestingUrl || wc?.getURL() || '');
    return Boolean(hostOrigin) && origin === hostOrigin && ALLOWED_PERMISSIONS.has(permission);
  };
  ses.setPermissionRequestHandler((wc, permission, callback, details) => {
    callback(allowed(wc, permission, details?.requestingUrl));
  });
  ses.setPermissionCheckHandler((wc, permission, requestingOrigin) => allowed(wc, permission, requestingOrigin));
}

function installIpc() {
  ipcMain.handle('home:state', (event) => {
    if (!fromHome(event)) return null;
    return {
      version: app.getVersion(),
      platform: process.platform,
      pcs: pcList(),
    };
  });
  ipcMain.handle('home:connect', (event, name, kind) => fromHome(event) && connectTo(name, kind));
  ipcMain.handle('home:connectAddress', (event, address) => fromHome(event) && connectAddress(address));
  ipcMain.handle('home:checkUpdate', (event) => fromHome(event) && checkForUpdates(true));
  // The viewer page may ask to go back to the PC list (no other access).
  ipcMain.on('viewer:changeHost', (event) => {
    if (hostOrigin && originOf(event.senderFrame?.url || '') === hostOrigin) goHome();
  });
}

async function checkForUpdates(manual) {
  if (updateBusy) return false;
  const key = updater.platformKey();
  updateBusy = true;
  try {
    const manifest = await updater.fetchManifest(net.fetch.bind(net));
    const entry = key ? updater.pickEntry(manifest, key) : null;
    // This platform's own entry decides: a build carried over from an older
    // release keeps its version, so it isn't offered again.
    const latest = entry ? entry.version : String(manifest?.version || '');
    if (!latest || updater.compareVersions(latest, app.getVersion()) <= 0) {
      if (manual) dialog.showMessageBox(win, { type: 'info', message: 'Tailremote Game Stream is up to date.', detail: `Version ${app.getVersion()}` });
      return false;
    }
    if (!manual && store.get('skippedVersion') === latest) return false;
    if (!entry) {
      // .deb installs and source runs: point to the release page.
      const { response } = await dialog.showMessageBox(win, {
        type: 'info',
        message: `Version ${latest} is available`,
        detail: 'Download it from the release page and install it over this copy.',
        buttons: ['Open release page', 'Later'],
        defaultId: 0,
        cancelId: 1,
      });
      if (response === 0) shell.openExternal(updater.RELEASES_PAGE);
      else store.set('skippedVersion', latest);
      return false;
    }
    const { response } = await dialog.showMessageBox(win, {
      type: 'info',
      message: `Version ${entry.version} is available`,
      detail: `You have ${app.getVersion()}. The update is downloaded from GitHub, checked against its SHA-256, and the app restarts.`,
      buttons: ['Install update', 'Later'],
      defaultId: 0,
      cancelId: 1,
    });
    if (response !== 0) {
      store.set('skippedVersion', latest);
      return false;
    }
    const dest = path.join(os.tmpdir(), path.basename(new URL(entry.url).pathname));
    win.setProgressBar(0);
    await updater.download(net.fetch.bind(net), entry, dest, (p) => win?.setProgressBar(p));
    win.setProgressBar(-1);
    if (process.platform === 'darwin') {
      const appPath = path.resolve(process.execPath, '..', '..', '..');
      if (!updater.installMac(dest, appPath, () => app.quit())) {
        await dialog.showMessageBox(win, {
          type: 'info',
          message: 'Update downloaded',
          detail: 'This copy is in a folder the app cannot change. Open the downloaded app and move it to Applications.',
        });
        shell.showItemInFolder(dest);
      }
    } else {
      updater.installAppImage(dest, process.env.APPIMAGE, (target) => {
        app.relaunch({ execPath: target, args: process.argv.slice(1) });
        app.exit(0);
      });
    }
    return true;
  } catch (err) {
    win?.setProgressBar(-1);
    if (manual) dialog.showMessageBox(win, { type: 'error', message: 'Update failed', detail: String(err?.message || err) });
    return false;
  } finally {
    updateBusy = false;
  }
}

function buildMenu() {
  const isMac = process.platform === 'darwin';
  const template = [
    ...(isMac
      ? [{
          label: app.name,
          submenu: [
            { role: 'about' },
            { label: 'Check for Updates…', click: () => checkForUpdates(true) },
            { type: 'separator' },
            { role: 'hide' },
            { role: 'hideOthers' },
            { role: 'unhide' },
            { type: 'separator' },
            { role: 'quit' },
          ],
        }]
      : []),
    {
      label: 'Connection',
      submenu: [
        { label: 'Change PC', accelerator: 'CmdOrCtrl+Shift+H', click: () => goHome() },
        { label: 'Reconnect', accelerator: 'CmdOrCtrl+R', click: () => win?.webContents.reload() },
        { type: 'separator' },
        { role: 'togglefullscreen' },
        ...(isMac ? [] : [{ label: 'Check for Updates…', click: () => checkForUpdates(true) }, { type: 'separator' }, { role: 'quit' }]),
      ],
    },
    { role: 'editMenu' },
    {
      label: 'View',
      submenu: [{ role: 'resetZoom' }, { role: 'zoomIn' }, { role: 'zoomOut' }, { type: 'separator' }, { role: 'toggleDevTools' }],
    },
    { role: 'windowMenu' },
  ];
  Menu.setApplicationMenu(Menu.buildFromTemplate(template));
}

if (!app.requestSingleInstanceLock()) {
  app.quit();
} else {
  app.on('second-instance', () => {
    if (!win) return;
    if (win.isMinimized()) win.restore();
    win.focus();
  });
  app.whenReady().then(() => {
    store = createStore(app.getPath('userData'));
    nativePads = startNativePads(app, (json) => {
      if (win && !win.isDestroyed()) win.webContents.send('gamepads', json);
    });
    ipcMain.on('gamepads:native', (event) => {
      event.returnValue = Boolean(nativePads);
    });
    ipcMain.on('gamepads:rumble', (event, index, strong, weak) => {
      if (win && event.sender === win.webContents) nativePads?.rumble(index, strong, weak);
    });
    installPermissions();
    installIpc();
    buildMenu();
    createWindow();
    setTimeout(() => checkForUpdates(false), 8000);
  });
  app.on('window-all-closed', () => app.quit());
  app.on('will-quit', () => nativePads?.stop());
}

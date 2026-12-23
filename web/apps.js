// Apollo-style app list: Desktop first, then the apps set up on the host
// (tailremote apps). Works with a mouse, touch, a keyboard, a TV remote's
// D-pad (arrow keys + Enter) and a game controller (D-pad/stick + A).
import { defaultGetGamepads } from './gamepad.js';

// Moves a grid selection for an arrow key. Rows wrap left/right; up/down stop at the edges.
export function gridMove(index, key, count, columns) {
  if (count <= 0) return -1;
  const cols = Math.max(1, columns | 0);
  let next = index;
  if (key === 'ArrowRight') next = index + 1;
  else if (key === 'ArrowLeft') next = index - 1;
  else if (key === 'ArrowDown') next = index + cols < count ? index + cols : (Math.floor(index / cols) < Math.floor((count - 1) / cols) ? count - 1 : index);
  else if (key === 'ArrowUp') next = index - cols >= 0 ? index - cols : index;
  return Math.max(0, Math.min(count - 1, next));
}

// Turns controller input into the same key names, with a repeat delay so a held stick
// moves one tile at a time.
export function createPadNavigator({ onKey, getGamepads = defaultGetGamepads, now = () => performance.now() }) {
  let last = '';
  let nextRepeat = 0;
  let primed = false;
  return function poll() {
    let key = '';
    for (const pad of Array.from(getGamepads() || [])) {
      if (!pad || pad.mapping !== 'standard') continue;
      const b = (i) => Boolean(pad.buttons?.[i]?.pressed);
      const ax = pad.axes?.[0] || 0;
      const ay = pad.axes?.[1] || 0;
      if (b(0)) key = 'Enter';
      else if (b(1)) key = 'Escape';
      else if (b(12) || ay < -0.6) key = 'ArrowUp';
      else if (b(13) || ay > 0.6) key = 'ArrowDown';
      else if (b(14) || ax < -0.6) key = 'ArrowLeft';
      else if (b(15) || ax > 0.6) key = 'ArrowRight';
      if (key) break;
    }
    const t = now();
    // A button still held from the game must not pick a tile when the list opens.
    if (!primed) {
      primed = true;
      last = key;
      nextRepeat = Infinity;
      return;
    }
    if (!key) {
      last = '';
      return;
    }
    const isMove = key.startsWith('Arrow');
    if (key !== last) {
      last = key;
      nextRepeat = t + 380;
      onKey(key);
    } else if (isMove && t >= nextRepeat) {
      nextRepeat = t + 160;
      onKey(key);
    }
  };
}

// Returns what goes back to the connection screen of the TV, phone, Mac or Linux app,
// or null in a browser, which has no such screen.
export function connectionScreen(win = typeof window !== 'undefined' ? window : null) {
  for (const app of [win?.TailRemoteAndroid, win?.tailremoteDesktop]) {
    if (typeof app?.changeHost === 'function') return () => app.changeHost();
  }
  return null;
}

const DESKTOP_ICON =
  '<svg viewBox="0 0 48 48" fill="none" stroke="currentColor" stroke-width="2.4" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">' +
  '<rect x="6" y="9" width="36" height="24" rx="3"/><path d="M17 40h14M24 33v7"/></svg>';

export function createAppPicker({ root, t, api, getHostName, onStart, onBack = null, showToast }) {
  const title = root.querySelector('#appPickerTitle');
  const grid = root.querySelector('#appGrid');
  const notice = root.querySelector('#appPickerNotice');
  const quitButton = root.querySelector('#appQuitButton');
  const backButton = root.querySelector('#appBackButton');
  backButton.hidden = !onBack;
  backButton.onclick = () => onBack?.();
  let apps = [];
  let running = null;
  let busy = false;
  let padTimer = null;
  let quitPoll = null;

  const tiles = () => Array.from(grid.querySelectorAll('.appTile'));
  const columns = () => {
    const list = tiles();
    if (list.length < 2) return 1;
    const top = list[0].offsetTop;
    const n = list.findIndex((el) => el.offsetTop !== top);
    return n === -1 ? list.length : n;
  };
  const focusIndex = (i) => tiles()[i]?.focus({ preventScroll: false });
  const focusedIndex = () => tiles().indexOf(document.activeElement);

  function setNotice(text) {
    notice.textContent = text || '';
    notice.hidden = !text;
  }

  function render() {
    title.textContent = t('apps.title', { name: getHostName() || 'PC' });
    grid.replaceChildren();
    for (const app of apps) {
      const tile = document.createElement('button');
      tile.type = 'button';
      tile.className = 'appTile';
      tile.dataset.app = app.id;
      const art = document.createElement('span');
      art.className = 'appArt';
      if (app.desktop) {
        art.innerHTML = DESKTOP_ICON;
      } else {
        const letter = document.createElement('span');
        letter.className = 'appLetter';
        letter.textContent = (app.name || '?').trim().charAt(0).toUpperCase();
        art.append(letter);
        const img = document.createElement('img');
        img.alt = '';
        img.decoding = 'async';
        img.onload = () => letter.remove();
        img.onerror = () => img.remove();
        img.src = '/api/apps/' + encodeURIComponent(app.id) + '/icon';
        art.append(img);
      }
      const name = document.createElement('span');
      name.className = 'appName';
      name.textContent = app.desktop ? t('apps.desktop') : app.name;
      tile.append(art, name);
      if (running?.id === app.id) {
        tile.classList.add('running');
        const badge = document.createElement('span');
        badge.className = 'appBadge';
        badge.textContent = t('apps.running');
        tile.append(badge);
      }
      tile.onclick = () => start(app);
      grid.append(tile);
    }
    quitButton.hidden = !running;
    if (running) quitButton.textContent = t('apps.quit', { name: running.name });
  }

  async function start(app) {
    if (busy) return;
    if (!app.desktop && running && running.id !== app.id) {
      setNotice(t('apps.quitFirst', { name: running.name }));
      quitButton.focus();
      return;
    }
    busy = true;
    root.classList.add('busy');
    setNotice(app.desktop ? '' : t('apps.starting', { name: app.name }));
    try {
      if (!app.desktop) await api('/api/apps/' + encodeURIComponent(app.id) + '/launch', 'POST', {});
      hide();
      onStart(app);
    } catch (error) {
      setNotice(error.detail || error.message || String(error));
      if (error.code === 'app-running') await refresh();
    } finally {
      busy = false;
      root.classList.remove('busy');
    }
  }

  async function refresh() {
    const info = await api('/api/apps');
    apps = Array.isArray(info?.apps) ? info.apps : [];
    running = info?.running || null;
    const keep = document.activeElement?.dataset?.app;
    render();
    const idx = Math.max(0, apps.findIndex((a) => a.id === (keep || running?.id)));
    if (!root.hidden) focusIndex(idx);
    return info;
  }

  quitButton.onclick = async () => {
    if (!running) return;
    const name = running.name;
    quitButton.disabled = true;
    setNotice(t('apps.quitting', { name }));
    try {
      await api('/api/apps/quit', 'POST', {});
    } catch {}
    clearInterval(quitPoll);
    let tries = 0;
    quitPoll = setInterval(async () => {
      tries++;
      let info = null;
      try {
        info = await refresh();
      } catch {}
      if (!info?.running || tries >= 15) {
        clearInterval(quitPoll);
        quitButton.disabled = false;
        setNotice(info?.running ? t('apps.quitSlow', { name }) : '');
        focusIndex(0);
      }
    }, 700);
  };

  function onKey(key) {
    if (root.hidden) return false;
    const list = tiles();
    if (!list.length && !backButton.hidden && document.activeElement !== backButton) {
      backButton.focus();
      return true;
    }
    if (key === 'Enter') {
      const el = document.activeElement;
      if (el === quitButton || el === backButton || list.includes(el)) {
        el.click();
        return true;
      }
      focusIndex(0);
      return true;
    }
    if (!key.startsWith('Arrow')) return false;
    if (document.activeElement === quitButton) {
      if (key === 'ArrowUp') focusIndex(list.length - 1);
      return true;
    }
    if (document.activeElement === backButton) {
      if (key === 'ArrowDown') focusIndex(0);
      return true;
    }
    const i = focusedIndex();
    if (i === -1) {
      focusIndex(0);
      return true;
    }
    if (key === 'ArrowUp' && !backButton.hidden && i < columns()) {
      backButton.focus();
      return true;
    }
    if (key === 'ArrowDown' && !quitButton.hidden && Math.floor(i / columns()) === Math.floor((list.length - 1) / columns())) {
      quitButton.focus();
      return true;
    }
    focusIndex(gridMove(i, key, list.length, columns()));
    return true;
  }

  root.addEventListener('keydown', (e) => {
    if (onKey(e.key)) e.preventDefault();
  });

  async function show({ exitedName } = {}) {
    root.hidden = false;
    document.body.classList.add('app-picker-open');
    setNotice('');
    clearInterval(padTimer);
    padTimer = setInterval(createPadNavigator({ onKey }), 50);
    try {
      await refresh();
      if (exitedName) showToast?.(t('apps.closed', { name: exitedName }), 4000);
    } catch (error) {
      setNotice(error.detail || error.message || String(error));
    }
    if (!apps.length) backButton.focus();
    else if (focusedIndex() === -1) focusIndex(Math.max(0, apps.findIndex((a) => a.id === running?.id)));
  }

  function hide() {
    root.hidden = true;
    document.body.classList.remove('app-picker-open');
    clearInterval(padTimer);
    clearInterval(quitPoll);
    padTimer = null;
  }

  return {
    show,
    hide,
    get open() {
      return !root.hidden;
    },
    appName: (id) => apps.find((a) => a.id === id)?.name || '',
  };
}

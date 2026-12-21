// TV mode (the TailRemote TV app on Google TV / Android TV): everything works
// with a remote's D-pad, OK and Back.
//  - Back during a stream opens a menu with big buttons (Resume, Apps, Stream
//    settings, Disconnect, Change PC); Back again closes it.
//  - Select + Start on a controller opens the same menu.
//  - Arrow keys move focus between controls in menus and the settings panel.

import { createPadNavigator } from './apps.js';

const FOCUSABLE = 'button:not([disabled]), select:not([disabled]), input:not([disabled]), [tabindex]:not([tabindex="-1"])';

export function isTvApp(win = typeof window !== 'undefined' ? window : null) {
  const bridge = win?.TailRemoteAndroid;
  if (!bridge || typeof bridge.gamepads !== 'function') return false;
  // The same Android app runs on phones; only TVs get the D-pad TV layout.
  return typeof bridge.isTv === 'function' ? bridge.isTv() !== false : true;
}

// Picks the candidate nearest in the arrow's direction from `from` (DOMRect-like);
// returns its index or -1. Candidates mostly in line with the move win over closer
// but diagonal ones.
export function pickSpatial(from, rects, key) {
  const cx = from.left + from.width / 2;
  const cy = from.top + from.height / 2;
  let best = -1;
  let bestScore = Infinity;
  rects.forEach((r, i) => {
    const x = r.left + r.width / 2;
    const y = r.top + r.height / 2;
    const dx = x - cx;
    const dy = y - cy;
    let along;
    let across;
    if (key === 'ArrowDown') [along, across] = [dy, dx];
    else if (key === 'ArrowUp') [along, across] = [-dy, dx];
    else if (key === 'ArrowRight') [along, across] = [dx, dy];
    else if (key === 'ArrowLeft') [along, across] = [-dx, dy];
    else return;
    if (along <= 1) return;
    const score = along + Math.abs(across) * 2;
    if (score < bestScore) {
      bestScore = score;
      best = i;
    }
  });
  return best;
}

function visible(el) {
  const r = el.getBoundingClientRect();
  return r.width > 0 && r.height > 0 && !el.closest('[hidden]');
}

export function moveFocus(container, key) {
  const items = [...container.querySelectorAll(FOCUSABLE)].filter(visible);
  if (!items.length) return false;
  const active = document.activeElement;
  if (!container.contains(active)) {
    items[0].focus();
    return true;
  }
  // Sliders keep left/right for their value; menus keep up/down while open.
  const sideways = key === 'ArrowLeft' || key === 'ArrowRight';
  if (sideways && active.matches('input[type="range"], input[type="text"], input[type="password"], input:not([type])')) return false;
  const idx = pickSpatial(active.getBoundingClientRect(), items.map((el) => el.getBoundingClientRect()), key);
  if (idx === -1) return true;
  items[idx].focus();
  items[idx].scrollIntoView?.({ block: 'nearest' });
  return true;
}

export function installTvMode({ t, panel, getCurrent, isPickerOpen, appsEnabled, openApps, openStreamSettings, openDisplaySettings, disconnect, closePanel }) {
  document.body.classList.add('tv-mode');
  const menu = document.createElement('div');
  menu.id = 'tvMenu';
  menu.hidden = true;
  menu.setAttribute('role', 'dialog');
  menu.setAttribute('aria-modal', 'true');
  const card = document.createElement('div');
  card.className = 'tvMenuCard';
  menu.append(card);
  document.getElementById('viewer')?.append(menu);
  let returnFocus = null;

  const actions = () => [
    ['resume', t('tv.resume'), () => close()],
    ...(appsEnabled() ? [['apps', t('tv.apps'), () => { close(); openApps(); }]] : []),
    ...(getCurrent() && openDisplaySettings ? [['display', t('tv.display'), () => { close(); openDisplaySettings(); focusPanelSoon(); }]] : []),
    ...(getCurrent() ? [['settings', t('tv.settings'), () => { close(); openStreamSettings(); focusPanelSoon(); }]] : []),
    ['disconnect', t('tv.disconnect'), () => { close(); disconnect(); }],
    ['host', t('tv.changePc'), () => { close(); window.TailRemoteAndroid?.changeHost?.(); }],
  ];

  function open() {
    returnFocus = document.activeElement;
    card.replaceChildren();
    const title = document.createElement('h2');
    title.textContent = t('tv.menuTitle');
    card.append(title);
    for (const [id, label, run] of actions()) {
      const b = document.createElement('button');
      b.type = 'button';
      b.dataset.action = id;
      b.textContent = label;
      b.onclick = run;
      card.append(b);
    }
    menu.hidden = false;
    card.querySelector('button')?.focus();
  }
  function close() {
    menu.hidden = true;
    if (returnFocus?.isConnected) returnFocus.focus?.({ preventScroll: true });
    else document.getElementById('stage')?.focus({ preventScroll: true });
  }
  function focusPanelSoon() {
    requestAnimationFrame(() => {
      if (panel.open) moveFocus(panel, 'ArrowDown');
    });
  }

  // Arrow keys inside the menu and the settings panel move focus instead of
  // reaching the PC.
  document.addEventListener(
    'keydown',
    (e) => {
      if (!e.key.startsWith('Arrow')) return;
      const connection = document.getElementById('connection');
      const box = !menu.hidden ? menu : panel.open ? panel : connection && !connection.hidden ? connection : null;
      if (!box) return;
      if (moveFocus(box, e.key)) {
        e.preventDefault();
        e.stopPropagation();
      }
    },
    true,
  );

  // A controller drives the menu and the settings panel too: D-pad/stick moves,
  // A presses, B goes back.
  let padNav = null;
  setInterval(() => {
    const box = !menu.hidden ? menu : panel.open ? panel : null;
    if (!box) {
      padNav = null;
      return;
    }
    padNav ??= createPadNavigator({
      onKey: (key) => {
        if (key === 'Escape') api.back();
        else if (key === 'Enter') document.activeElement?.click?.();
        else if (!moveFocus(box, key) && document.activeElement?.matches?.('input[type="range"]')) {
          const r = document.activeElement;
          r.value = String(Number(r.value) + (key === 'ArrowRight' ? 1 : -1));
          r.dispatchEvent(new Event('input', { bubbles: true }));
          r.dispatchEvent(new Event('change', { bubbles: true }));
        }
      },
    });
    padNav();
  }, 50);

  const api = {
    // Called by the TV app for the remote's Back button. false = not handled here
    // (the app then offers to change the PC).
    back() {
      if (!menu.hidden) {
        close();
        return true;
      }
      if (panel.open) {
        closePanel();
        document.getElementById('stage')?.focus({ preventScroll: true });
        return true;
      }
      if (isPickerOpen()) return false;
      open();
      return true;
    },
    menu() {
      if (menu.hidden) open();
      else close();
      return true;
    },
    get menuOpen() {
      return !menu.hidden;
    },
  };
  window.tailremoteTv = api;
  return api;
}

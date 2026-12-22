'use strict';
// Games & settings page for the PC itself. Everything saves as soon as it changes.
(() => {
  const $ = (id) => document.getElementById(id);
  let games = [];
  let installed = null;
  let status = null;

  async function api(path, method = 'GET', body) {
    const res = await fetch(path, {
      method,
      headers: body === undefined ? {} : { 'Content-Type': 'application/json' },
      body: body === undefined ? undefined : JSON.stringify(body),
      cache: 'no-store',
      credentials: 'same-origin',
    });
    const text = await res.text();
    let data = null;
    try { data = text ? JSON.parse(text) : null; } catch {}
    if (!res.ok) {
      if (res.status === 403) showToast('This page has expired. Open Games & settings again from the tray icon.', true);
      throw new Error((data && data.error) || `Request failed (${res.status})`);
    }
    return data;
  }

  let toastTimer = 0;
  function showToast(text, error = false) {
    const t = $('toast');
    t.textContent = text;
    t.classList.toggle('error', error);
    t.hidden = false;
    clearTimeout(toastTimer);
    toastTimer = setTimeout(() => { t.hidden = true; }, error ? 6000 : 2200);
  }

  function el(tag, cls, text) {
    const n = document.createElement(tag);
    if (cls) n.className = cls;
    if (text !== undefined) n.textContent = text;
    return n;
  }

  function button(label, cls, onClick, title) {
    const b = el('button', cls, label);
    b.type = 'button';
    if (title) { b.title = title; b.setAttribute('aria-label', title); }
    b.addEventListener('click', onClick);
    return b;
  }

  // ---- Tabs ----
  for (const tab of document.querySelectorAll('[data-tab]')) {
    tab.addEventListener('click', () => {
      for (const t of document.querySelectorAll('[data-tab]')) t.setAttribute('aria-selected', String(t === tab));
      for (const s of document.querySelectorAll('.tab')) s.hidden = s.id !== 'tab-' + tab.dataset.tab;
      if (tab.dataset.tab === 'controllers') refreshDrivers();
      if (tab.dataset.tab === 'connect' || tab.dataset.tab === 'general') refreshStatus();
    });
  }

  // ---- Games ----
  function iconUrl(g) {
    if (g.id && !g.unsaved) return `/api/apps/${encodeURIComponent(g.id)}/icon?v=${encodeURIComponent(g.image || g.cmd)}`;
    return `/api/manage/icon?path=${encodeURIComponent(g.image || g.cmd)}`;
  }

  function describe(g) {
    if (/^steam:\/\//i.test(g.cmd)) return 'Steam';
    if (/^com\.epicgames\.launcher:\/\//i.test(g.cmd)) return 'Epic Games';
    return g.cmd.replace(/^"|"$/g, '');
  }

  function renderGames() {
    const list = $('gameList');
    list.replaceChildren();
    $('noGames').hidden = games.length > 0;
    games.forEach((g, i) => {
      const li = el('li', 'game');
      const img = el('img', 'gameIcon');
      img.alt = '';
      img.src = iconUrl(g);
      img.addEventListener('error', () => { img.src = '/icon.svg'; }, { once: true });
      const info = el('div', 'gameInfo');
      const name = el('input', 'gameName');
      name.value = g.name;
      name.maxLength = 80;
      name.setAttribute('aria-label', 'Name');
      name.addEventListener('change', () => {
        const v = name.value.trim();
        if (!v) { name.value = g.name; return; }
        g.name = v;
        save();
      });
      info.append(name, el('div', 'gameCmd', describe(g)));
      const keep = el('label', 'check small');
      const keepBox = el('input');
      keepBox.type = 'checkbox';
      keepBox.checked = !g.detached;
      keepBox.addEventListener('change', () => { g.detached = !keepBox.checked; save(); });
      keep.append(keepBox, document.createTextNode(' End the stream when it closes'));
      info.append(keep);
      const tools = el('div', 'gameTools');
      const up = button('↑', 'ghost', () => move(i, -1), 'Move up');
      const down = button('↓', 'ghost', () => move(i, 1), 'Move down');
      up.disabled = i === 0;
      down.disabled = i === games.length - 1;
      tools.append(up, down, button('Remove', 'ghost danger', () => {
        games.splice(i, 1);
        save();
      }));
      li.append(img, info, tools);
      list.append(li);
    });
  }

  function move(i, d) {
    const j = i + d;
    if (j < 0 || j >= games.length) return;
    [games[i], games[j]] = [games[j], games[i]];
    save();
  }

  async function loadGames() {
    try {
      const data = await api('/api/manage/apps');
      games = data.apps || [];
      const w = $('gameWarnings');
      w.hidden = !(data.warnings || []).length;
      w.textContent = (data.warnings || []).join(' · ');
    } catch (e) {
      showToast(e.message, true);
    }
    renderGames();
  }

  let saving = Promise.resolve();
  function save() {
    renderGames();
    const body = {
      apps: games.map((g) => {
        const out = { name: g.name, cmd: g.cmd };
        if (g.id && !g.unsaved) out.id = g.id;
        for (const k of ['workingDir', 'image', 'waitFor', 'installDir']) if (g[k]) out[k] = g[k];
        if (g.detached) out.detached = true;
        return out;
      }),
    };
    saving = saving.then(async () => {
      try {
        await api('/api/manage/apps', 'POST', body);
        await loadGames();
        showToast('Saved');
      } catch (e) {
        showToast(e.message, true);
        await loadGames();
      }
    });
    return saving;
  }

  function sameGame(a, b) {
    return a.cmd.toLowerCase() === b.cmd.toLowerCase();
  }

  function renderInstalled() {
    const ul = $('installed');
    ul.replaceChildren();
    if (!installed) { ul.append(el('li', 'sub', 'Looking for games…')); return; }
    const q = $('addSearch').value.trim().toLowerCase();
    const rows = installed.filter((a) => !q || a.name.toLowerCase().includes(q));
    if (!rows.length) {
      ul.append(el('li', 'sub', q ? 'Nothing matches. Try another name, or add it under "Another program".' : 'No games found. Add one under "Another program".'));
      return;
    }
    let lastSource = '';
    for (const a of rows) {
      if (a.source !== lastSource) {
        ul.append(el('li', 'groupHead', a.source));
        lastSource = a.source;
      }
      const li = el('li', 'pick');
      const img = el('img', 'pickIcon');
      img.alt = '';
      img.loading = 'lazy';
      img.src = `/api/manage/icon?path=${encodeURIComponent(a.image || a.cmd)}`;
      img.addEventListener('error', () => { img.src = '/icon.svg'; }, { once: true });
      const added = games.some((g) => sameGame(g, a));
      const b = button(added ? 'Added' : 'Add', added ? 'ghost' : 'primary', async () => {
        games.push({ name: a.name, cmd: a.cmd, image: a.image, installDir: a.installDir, waitFor: a.waitFor, unsaved: true });
        b.textContent = 'Added';
        b.disabled = true;
        b.className = 'ghost';
        await save();
      });
      b.disabled = added;
      li.append(img, el('span', 'pickName', a.name), b);
      ul.append(li);
    }
  }

  $('addGame').addEventListener('click', async () => {
    $('addSearch').value = '';
    $('otherError').hidden = true;
    $('addDialog').showModal();
    $('addSearch').focus();
    renderInstalled();
    if (!installed) {
      try {
        installed = (await api('/api/manage/installed')).apps || [];
      } catch (e) {
        installed = [];
        showToast(e.message, true);
      }
      renderInstalled();
    }
  });
  $('addSearch').addEventListener('input', renderInstalled);
  $('otherAdd').addEventListener('click', async () => {
    let p = $('otherPath').value.trim();
    if (p.startsWith('"') && p.endsWith('"')) p = p.slice(1, -1);
    const err = $('otherError');
    err.hidden = true;
    if (!p) return;
    try {
      const check = await api('/api/manage/check?path=' + encodeURIComponent(p));
      if (!check.exists) {
        err.textContent = "That file wasn't found on this PC. Check the path and try again.";
        err.hidden = false;
        return;
      }
    } catch (e) {
      err.textContent = e.message;
      err.hidden = false;
      return;
    }
    const base = p.split(/[\\/]/).pop().replace(/\.(exe|lnk|url|bat|cmd)$/i, '');
    const isUrl = /^[a-z][a-z0-9+.-]+:\/\//i.test(p);
    games.push({ name: base || 'Game', cmd: isUrl ? p : `"${p}"`, image: isUrl ? '' : p, unsaved: true });
    $('otherPath').value = '';
    $('addDialog').close();
    await save();
  });

  // ---- Controllers ----
  let driverPoll = 0;
  async function refreshDrivers() {
    try {
      const d = await api('/api/manage/drivers');
      const ok = d.vigem && d.vigem.installed;
      $('vigemStatus').textContent = ok ? '✓ Controller driver (ViGEmBus) is installed. Controllers are ready.' : 'Controller driver (ViGEmBus) is not installed yet.';
      $('vigemStatus').className = 'status ' + (ok ? 'ok' : 'bad');
      $('vigemInstall').hidden = ok;
      if (ok) { $('vigemHint').hidden = true; clearInterval(driverPoll); driverPoll = 0; }
      const n = Number(d.controllers) || 0;
      $('padsStatus').hidden = !ok;
      $('padsStatus').className = 'status ' + (n ? 'ok' : '');
      $('padsStatus').textContent = n
        ? `🎮 ${n} controller${n === 1 ? '' : 's'} connected from your devices right now.`
        : 'No controller connected right now. Connect from a device, then press a button on its controller: it shows up here.';
      // Where it stops: nothing arriving from the device, or the PC failing to add it.
      const count = Number(d.padMessages) || 0;
      const ago = Number(d.padSecondsAgo);
      let note = 'Nothing has arrived from any device\u2019s controller since this PC app started.';
      if (count) note = `Last controller data from a device: ${ago < 2 ? 'just now' : ago + ' seconds ago'}.`;
      if (d.padProblem === 'driver') note += ' This PC could not open the controller driver: restart the PC, then try again.';
      if (d.padProblem === 'add') note += ' This PC could not add the virtual controller: restart the PC, then try again.';
      const rumbles = Number(d.padRumbles) || 0;
      if (n) note += rumbles ? ` Games have sent ${rumbles} vibration commands.` : ' No game has asked for vibration yet.';
      $('padsRumble').hidden = !n;
      if (!n) $('padsRumbleNote').hidden = true;
      $('padsData').textContent = note;
      $('padsData').hidden = !ok;
    } catch (e) {
      $('vigemStatus').textContent = e.message;
    }
  }
  $('padsRumble').addEventListener('click', async () => {
    const b = $('padsRumble');
    b.disabled = true;
    const note = $('padsRumbleNote');
    try {
      const d = await api('/api/manage/rumble', 'POST', {});
      note.textContent = d.controllers
        ? 'Sent. Did the controller vibrate? If not, look at the device you play from: it says when a controller has no vibration there.'
        : 'No controller is connected right now.';
    } catch (e) {
      note.textContent = e.message;
    }
    note.hidden = false;
    b.disabled = false;
  });
  $('vigemInstall').addEventListener('click', async () => {
    const b = $('vigemInstall');
    b.disabled = true;
    b.textContent = 'Downloading…';
    try {
      await api('/api/manage/drivers/vigem', 'POST', {});
      $('vigemHint').hidden = false;
      b.textContent = 'Installer started';
      clearInterval(driverPoll);
      let n = 0;
      driverPoll = setInterval(() => {
        if (++n > 100) { clearInterval(driverPoll); b.disabled = false; b.textContent = 'Install controller driver'; }
        refreshDrivers();
  // Keep the live controller count fresh while the Controllers tab is open.
  setInterval(() => { if (!$('tab-controllers').hidden) refreshDrivers(); }, 2000);
      }, 3000);
    } catch (e) {
      showToast(e.message, true);
      b.disabled = false;
      b.textContent = 'Install controller driver';
    }
  });

  // ---- Connect / General ----
  function copyRow(label, value) {
    const li = el('li', 'addrRow');
    const text = el('code', null, value);
    li.append(el('span', 'addrLabel', label), text, button('Copy', 'ghost', async () => {
      try {
        await navigator.clipboard.writeText(value);
        showToast('Copied');
      } catch {
        showToast('Select the address and copy it with Ctrl+C.', true);
      }
    }));
    return li;
  }

  async function refreshStatus() {
    try {
      status = await api('/api/status');
    } catch (e) {
      showToast(e.message, true);
      return;
    }
    const u = status.update || {};
    $('hostLine').textContent = `${status.name || 'This PC'} · version ${u.current || '?'}`;
    const ts = $('tsAddr');
    ts.replaceChildren();
    if (status.url) {
      const ul = el('ul', 'addrs');
      ul.append(copyRow('Address', status.url));
      ts.append(ul);
    } else {
      ts.textContent = status.networkError || 'Not available: install Tailscale on this PC and sign in.';
    }
    const d = status.direct || {};
    $('lanOn').checked = Boolean(d.enabled);
    $('lanPort').value = d.port || 7454;
    const addrs = $('lanAddrs');
    addrs.replaceChildren();
    if (d.enabled) {
      for (const a of d.addresses || []) addrs.append(copyRow(a.label || 'Link', a.shareUrl || a.url));
      if (d.error) addrs.append(el('li', 'warn', d.error));
    }
    $('lanNewCode').hidden = !d.enabled;
    $('startWithWindows').checked = Boolean(status.launchAtLogin);
    const state = u.state || 'idle';
    $('updateInstall').hidden = state !== 'available' && state !== 'error';
    $('updateLine').textContent =
      state === 'available' ? `Version ${u.available} is ready to install.` :
      state === 'downloading' || state === 'verifying' || state === 'installing' ? 'Installing the update…' :
      state === 'error' ? 'The last update attempt failed. Try again.' :
      `You have version ${u.current || '?'}.`;
  }

  async function direct(body) {
    try {
      await api('/api/direct', 'POST', body);
      showToast('Saved');
    } catch (e) {
      showToast(e.message, true);
    }
    refreshStatus();
  }
  $('lanOn').addEventListener('change', () => direct({ enabled: $('lanOn').checked }));
  $('lanPortSave').addEventListener('click', () => {
    const p = Number($('lanPort').value);
    if (!Number.isInteger(p) || p < 1024 || p > 65535) return showToast('Use a port from 1024 to 65535.', true);
    direct({ port: p });
  });
  $('lanNewCode').addEventListener('click', () => direct({ rotateToken: true }));
  $('startWithWindows').addEventListener('change', async () => {
    try {
      await api('/api/settings', 'POST', { launchAtLogin: $('startWithWindows').checked });
      showToast('Saved');
    } catch (e) {
      showToast(e.message, true);
    }
  });
  $('updateCheck').addEventListener('click', async () => {
    $('updateLine').textContent = 'Checking…';
    try {
      await api('/api/update/check', 'POST', { manual: true });
    } catch (e) {
      showToast(e.message, true);
    }
    refreshStatus();
  });
  $('updateInstall').addEventListener('click', async () => {
    try {
      await api('/api/update/install', 'POST', { manual: true });
      $('updateLine').textContent = 'Installing the update. This page reconnects when it is done.';
    } catch (e) {
      showToast(e.message, true);
    }
  });

  // ---- Stream defaults ----
  async function loadDefaults() {
    try {
      const d = (await api('/api/manage/defaults')).streamDefaults || {};
      $('dCodec').value = d.codec || 'auto';
      $('dResolution').value = d.resolution || 'auto';
      $('dFps').value = String(d.fpsCap ?? 'auto');
      $('dBitrate').value = String(d.bitrate ?? 'auto');
      $('dHdr').checked = Boolean(d.hdr);
      $('dGame').checked = d.gameMode !== false;
    } catch (e) {
      showToast(e.message, true);
    }
  }
  async function saveDefaults() {
    try {
      await api('/api/manage/defaults', 'POST', {
        codec: $('dCodec').value,
        resolution: $('dResolution').value,
        fpsCap: $('dFps').value,
        bitrate: $('dBitrate').value,
        hdr: $('dHdr').checked,
        gameMode: $('dGame').checked,
      });
      showToast('Saved');
    } catch (e) {
      showToast(e.message, true);
    }
  }
  for (const id of ['dCodec', 'dResolution', 'dFps', 'dBitrate', 'dHdr', 'dGame']) $(id).addEventListener('change', saveDefaults);

  loadGames();
  loadDefaults();
  refreshStatus();
  refreshDrivers();
})();

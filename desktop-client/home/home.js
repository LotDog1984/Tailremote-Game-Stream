'use strict';
const api = window.tailremoteDesktop;
const $ = (id) => document.getElementById(id);

function hostRow(host, { forget } = {}) {
  const li = document.createElement('li');
  const b = document.createElement('button');
  b.type = 'button';
  b.className = 'host';
  const name = document.createElement('span');
  name.textContent = host.name || host.url;
  const url = document.createElement('span');
  url.className = 'url';
  url.textContent = host.url.replace(/\/t\/[^/?#]+/, '/t/…');
  b.append(name, url);
  b.addEventListener('click', () => connect(host.url, host.name));
  li.append(b);
  if (forget) {
    const x = document.createElement('button');
    x.type = 'button';
    x.className = 'forget';
    x.textContent = 'Forget';
    x.title = 'Remove from Recent';
    x.addEventListener('click', async () => renderRecent(await api.forget(host.url)));
    li.append(x);
  }
  return li;
}

function renderFound(hosts) {
  $('found').replaceChildren(...hosts.map((h) => hostRow(h)));
  $('searching').hidden = hosts.length > 0;
}

function renderRecent(recent) {
  $('recent').replaceChildren(...recent.map((h) => hostRow(h, { forget: true })));
  $('recentSection').hidden = recent.length === 0;
}

async function connect(url, name) {
  const ok = await api.connect(url, name);
  if (!ok) showError('Enter an address that starts with http:// or https://');
}

function showError(text) {
  $('error').textContent = text;
  $('error').hidden = !text;
}

async function init() {
  const state = await api.state();
  if (!state) return;
  $('version').textContent = 'Version ' + state.version;
  if (state.platform === 'darwin') $('hk').textContent = '⌘⇧H';
  renderFound(state.hosts || []);
  renderRecent(state.recent || []);
  api.onHosts(renderFound);
  const err = new URLSearchParams(location.search).get('error');
  if (err) showError(err);
  $('manual').addEventListener('submit', (e) => {
    e.preventDefault();
    connect($('address').value);
  });
  $('update').addEventListener('click', () => api.checkUpdate());
  (document.querySelector('.host') || $('address')).focus();
}

init();

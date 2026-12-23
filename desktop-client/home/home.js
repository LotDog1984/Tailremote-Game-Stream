'use strict';
const api = window.tailremoteDesktop;
const $ = (id) => document.getElementById(id);

const WAYS = [
  { kind: 'lan', label: 'Local Network' },
  { kind: 'tailscale', label: 'Tailscale' },
];
const OFF_HINT = {
  lan: 'The PC doesn’t answer on this network. Check that it is on and that LAN mode is on (Games & settings → Connect on the PC).',
  tailscale: 'Tailscale isn’t connected. Open Tailscale on this computer and on the PC, signed in to the same account.',
};
const SEARCHING = 'Looking for your PC… Check that it is on and that Tailremote Game Stream is running there.';

let busy = false;

function wayButton(pc, { kind, label }) {
  const on = pc?.[kind];
  const b = document.createElement('button');
  b.type = 'button';
  b.className = 'way';
  b.dataset.key = `${kind} ${pc?.name || ''}`;
  b.disabled = !pc;
  const light = document.createElement('span');
  light.className = on ? 'light on' : 'light';
  const text = document.createElement('span');
  const state = document.createElement('small');
  state.textContent = on ? 'Available' : on === null ? 'Checking…' : 'Not available';
  text.append(label, state);
  b.append(light, text);
  b.addEventListener('click', () => connect(pc.name, kind));
  return b;
}

function pcCard(pc) {
  const card = document.createElement('div');
  card.className = 'pc';
  if (pc) {
    const name = document.createElement('h2');
    // A PC added by its address has no name until it is found on the network.
    name.textContent = /^[\d.]+$|^\[/.test(pc.name) ? 'Gaming PC' : pc.name;
    card.append(name);
  }
  const ways = document.createElement('div');
  ways.className = 'ways';
  ways.append(...WAYS.map((way) => wayButton(pc, way)));
  card.append(ways);
  return card;
}

function render(pcs) {
  const focused = document.activeElement?.dataset?.key;
  $('pcs').replaceChildren(...(pcs.length ? pcs : [null]).map(pcCard));
  if (focused) [...document.querySelectorAll('.way')].find((b) => b.dataset.key === focused)?.focus();
  if (!pcs.length) $('hint').textContent = SEARCHING;
  else if ($('hint').textContent === SEARCHING) $('hint').textContent = '';
}

async function connect(name, kind) {
  if (busy) return;
  busy = true;
  showError('');
  $('hint').textContent = 'Connecting…';
  const ok = await api.connect(name, kind);
  busy = false;
  $('hint').textContent = ok ? '' : OFF_HINT[kind];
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
  render(state.pcs || []);
  api.onPcs(render);
  const err = new URLSearchParams(location.search).get('error');
  if (err) showError(err);
  $('manual').addEventListener('submit', async (e) => {
    e.preventDefault();
    if (!(await api.connectAddress($('address').value))) showError('That is not a PC address. Copy it from Games & settings → Connect on the PC.');
  });
  $('update').addEventListener('click', () => api.checkUpdate());
  document.querySelector('.way:not(:disabled)')?.focus();
}

// Live controller test: shows what this app can read, before connecting.
function watchPads() {
  const out = $('pads');
  const render = () => {
    let pads;
    if (typeof window.tailremoteDesktop?.gamepads === 'function') {
      try {
        pads = JSON.parse(window.tailremoteDesktop.gamepads()).map((p) => ({
          id: p.id || 'Controller',
          mapping: 'standard',
          buttons: (p.buttons || []).map((v) => ({ pressed: v > 0.5 })),
        }));
      } catch {
        pads = [];
      }
    } else {
      pads = Array.from(navigator.getGamepads ? navigator.getGamepads() : []).filter(Boolean);
    }
    if (!pads.length) {
      out.textContent = 'No controller seen yet. Press any button on your controller to test it here.';
      return;
    }
    out.textContent = pads
      .map((p) => {
        const pressed = p.buttons.map((b, i) => (b.pressed ? i : -1)).filter((i) => i >= 0);
        const ok = !p.mapping || p.mapping === 'standard';
        return `${p.id} — ${ok ? 'ready' : 'not supported (' + p.mapping + ')'}${pressed.length ? ' — pressed ' + pressed.join(', ') : ''}`;
      })
      .join('\n');
  };
  window.addEventListener('gamepadconnected', render);
  window.addEventListener('gamepaddisconnected', render);
  setInterval(render, 250);
  render();
}

init();
watchPads();

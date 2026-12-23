// Controller forwarding for game streaming.
//
// Reads pads through the browser Gamepad API and sends their full state to the
// host, which drives one virtual Xbox 360 controller per pad (ViGEmBus on
// Windows). Every packet carries the whole state, so a lost packet is repaired
// by the next one; idle pads are resent as a heartbeat.
//
// Wire format (17 bytes, little endian):
//   type(u8=0x0a) index(u8 0..3) flags(u8: bit0=connected) seq(u16)
//   buttons(u16, XUSB bitmask) lt(u8) rt(u8) lx(i16) ly(i16) rx(i16) ry(i16)

export const BIN_GAMEPAD = 0x0a;
export const GAMEPAD_PACKET_SIZE = 17;
export const MAX_GAMEPADS = 4;
export const GAMEPAD_POLL_MS = 4;
export const GAMEPAD_HEARTBEAT_MS = 100;
// When the app sends the input itself, the page only watches for notes to show.
export const GAMEPAD_WATCH_MS = 50;

export const XUSB = Object.freeze({
  DPAD_UP: 0x0001,
  DPAD_DOWN: 0x0002,
  DPAD_LEFT: 0x0004,
  DPAD_RIGHT: 0x0008,
  START: 0x0010,
  BACK: 0x0020,
  LEFT_THUMB: 0x0040,
  RIGHT_THUMB: 0x0080,
  LEFT_SHOULDER: 0x0100,
  RIGHT_SHOULDER: 0x0200,
  GUIDE: 0x0400,
  A: 0x1000,
  B: 0x2000,
  X: 0x4000,
  Y: 0x8000,
});

// W3C "standard" mapping button index -> XUSB bit (6 and 7 are the analog triggers).
const STANDARD_BUTTONS = [
  XUSB.A, XUSB.B, XUSB.X, XUSB.Y,
  XUSB.LEFT_SHOULDER, XUSB.RIGHT_SHOULDER, 0, 0,
  XUSB.BACK, XUSB.START, XUSB.LEFT_THUMB, XUSB.RIGHT_THUMB,
  XUSB.DPAD_UP, XUSB.DPAD_DOWN, XUSB.DPAD_LEFT, XUSB.DPAD_RIGHT,
  XUSB.GUIDE,
];

const pressed = (b) => Boolean(b && (typeof b === 'object' ? b.pressed || b.value > 0.5 : b > 0.5));
const analog = (b) => {
  const v = b && typeof b === 'object' ? b.value : b;
  return Number.isFinite(v) ? Math.max(0, Math.min(1, v)) : 0;
};
const axis = (v) => (Number.isFinite(v) ? Math.max(-32768, Math.min(32767, Math.round(Math.max(-1, Math.min(1, v)) * 32767))) : 0);

// Nintendo pads print A/B and X/Y the other way round. Which controllers the person
// wants swapped is remembered by name.
const SWAP_KEY = 'tailremote.swapFaces';
let swapped = null;
const swappedNames = () => {
  if (!swapped) {
    swapped = new Set();
    try {
      for (const name of JSON.parse(localStorage.getItem(SWAP_KEY) || '[]')) swapped.add(String(name));
    } catch {}
  }
  return swapped;
};
export const facesSwapped = (name) => swappedNames().has(name);
export function setFacesSwapped(name, on) {
  if (on) swappedNames().add(name);
  else swappedNames().delete(name);
  try {
    localStorage.setItem(SWAP_KEY, JSON.stringify([...swappedNames()]));
  } catch {}
}
export function swapFaceButtons(bits) {
  const pair = (a, b) => (bits & a ? b : 0) | (bits & b ? a : 0);
  return (bits & ~(XUSB.A | XUSB.B | XUSB.X | XUSB.Y)) | pair(XUSB.A, XUSB.B) | pair(XUSB.X, XUSB.Y);
}

export function readGamepadState(pad) {
  const buttons = pad?.buttons || [];
  const axes = pad?.axes || [];
  let bits = 0;
  for (let i = 0; i < STANDARD_BUTTONS.length; i++) {
    if (STANDARD_BUTTONS[i] && pressed(buttons[i])) bits |= STANDARD_BUTTONS[i];
  }
  return {
    buttons: bits,
    lt: Math.round(analog(buttons[6]) * 255),
    rt: Math.round(analog(buttons[7]) * 255),
    // Browser Y axes grow downward; XInput Y axes grow upward.
    lx: axis(axes[0]),
    ly: axis(-(axes[1] ?? 0)),
    rx: axis(axes[2]),
    ry: axis(-(axes[3] ?? 0)),
  };
}

export function encodeGamepad(index, seq, state, connected = true) {
  const bytes = new Uint8Array(GAMEPAD_PACKET_SIZE);
  const view = new DataView(bytes.buffer);
  const s = connected ? state : { buttons: 0, lt: 0, rt: 0, lx: 0, ly: 0, rx: 0, ry: 0 };
  view.setUint8(0, BIN_GAMEPAD);
  view.setUint8(1, index);
  view.setUint8(2, connected ? 1 : 0);
  view.setUint16(3, seq & 0xffff, true);
  view.setUint16(5, s.buttons & 0xffff, true);
  view.setUint8(7, s.lt);
  view.setUint8(8, s.rt);
  view.setInt16(9, s.lx, true);
  view.setInt16(11, s.ly, true);
  view.setInt16(13, s.rx, true);
  view.setInt16(15, s.ry, true);
  return bytes;
}

const sameState = (a, b) =>
  a && b && a.buttons === b.buttons && a.lt === b.lt && a.rt === b.rt &&
  a.lx === b.lx && a.ly === b.ly && a.rx === b.rx && a.ry === b.ry;

// The Android TV app reads controllers natively and exposes them as
// window.TailRemoteAndroid, because the Gamepad API is unreliable in a WebView
// and missing on plain-HTTP (LAN mode) pages.
// Apps that read controllers natively expose them here: the Android app
// (TailRemoteAndroid) and the Mac app (tailremoteDesktop).
function nativeBridge() {
  if (typeof window === 'undefined') return null;
  for (const bridge of [window.TailRemoteAndroid, window.tailremoteDesktop]) {
    if (bridge && typeof bridge.gamepads === 'function') return bridge;
  }
  return null;
}

export function readNativeGamepads(bridge = nativeBridge()) {
  if (!bridge) return [];
  let list;
  try {
    list = JSON.parse(bridge.gamepads());
  } catch {
    return [];
  }
  if (!Array.isArray(list)) return [];
  return list.map((p) => ({
    index: p.index,
    id: typeof p.id === 'string' ? p.id : 'Controller',
    connected: true,
    mapping: 'standard',
    native: true,
    source: typeof p.source === 'string' ? p.source : 'app',
    vibration: typeof p.rumble === 'boolean' ? p.rumble : null,
    buttons: (p.buttons || []).map((v) => ({ pressed: v > 0.5, value: v })),
    axes: p.axes || [],
  }));
}

export function defaultGetGamepads() {
  if (nativeBridge()) return readNativeGamepads();
  return typeof navigator !== 'undefined' && navigator.getGamepads ? navigator.getGamepads() : [];
}

// Pads are packed into host slots 0..3 in the order they appear, so a pad
// that shows up as browser index 2 still becomes the host's first controller.
export function createGamepadBridge({
  send,
  onFound = null, // (pad, supported) once per pad, for an on-screen note
  onPress = null, // (pad) on its first button press, when the picture is up
  direct = false, // the app sends the input itself; only track pads for notes and rumble
  getGamepads = defaultGetGamepads,
  now = () => (typeof performance !== 'undefined' ? performance.now() : Date.now()),
} = {}) {
  const slots = new Map(); // browser pad index -> { slot, seq, last, sentAt, pad }
  const announced = new Set(); // pad ids already reported through onFound
  const pressedSeen = new Set(); // pad indexes already reported through onPress
  const announce = (pad, supported) => {
    const key = `${pad.index}:${pad.id || ''}`;
    if (!onFound || announced.has(key)) return;
    announced.add(key);
    try {
      onFound(pad, supported);
    } catch {}
  };
  let enabled = true;

  const freeSlot = () => {
    const used = new Set([...slots.values()].map((s) => s.slot));
    for (let i = 0; i < MAX_GAMEPADS; i++) if (!used.has(i)) return i;
    return -1;
  };

  // How steadily each controller's input leaves this device, for the diagnostics.
  function measure(entry, state) {
    if (sameState(state, entry.last)) return;
    const at = now();
    entry.changes.push(at);
    while (entry.changes[0] < at - 2000) entry.changes.shift();
  }

  function rate(changes) {
    const recent = changes.filter((at) => at >= now() - 2000);
    if (recent.length < 10) return null;
    let longestGapMs = 0;
    for (let i = 1; i < recent.length; i++) longestGapMs = Math.max(longestGapMs, recent[i] - recent[i - 1]);
    const span = recent[recent.length - 1] - recent[0];
    return { perSecond: span > 0 ? Math.round(((recent.length - 1) * 1000) / span) : 0, longestGapMs: Math.round(longestGapMs) };
  }

  function emit(entry, state, connected) {
    if (connected) measure(entry, state);
    entry.seq = (entry.seq + 1) & 0xffff;
    entry.last = state;
    entry.sentAt = now();
    if (direct) return true;
    return send({ type: 'gamepad', bytes: encodeGamepad(entry.slot, entry.seq, state, connected) });
  }

  function poll() {
    if (!enabled) return;
    const pads = Array.from(getGamepads() || []);
    const seen = new Set();
    for (const pad of pads) {
      if (!pad || pad.connected === false) continue;
      if (pad.mapping && pad.mapping !== 'standard') {
        announce(pad, false);
        continue;
      }
      announce(pad, true);
      seen.add(pad.index);
      if (onPress && !pressedSeen.has(pad.index) && pad.buttons?.some((b) => b?.pressed)) {
        pressedSeen.add(pad.index);
        try {
          onPress(pad);
        } catch {}
      }
      let entry = slots.get(pad.index);
      if (!entry) {
        const slot = direct ? pad.index : freeSlot();
        if (slot < 0) continue;
        entry = { slot, seq: 0, last: null, sentAt: -Infinity, pad, changes: [] };
        slots.set(pad.index, entry);
      }
      entry.pad = pad;
      const state = readGamepadState(pad);
      const swap = facesSwapped(String(pad.id || 'Controller'));
      // The Android app swaps at its end, since it also sends the input itself.
      const app = pad.native ? nativeBridge() : null;
      if (app?.swapFaces) {
        if (entry.swapTold !== swap) app.swapFaces(pad.index, swap);
        entry.swapTold = swap;
      } else if (swap) {
        state.buttons = swapFaceButtons(state.buttons);
      }
      if (!sameState(state, entry.last) || now() - entry.sentAt >= GAMEPAD_HEARTBEAT_MS) {
        emit(entry, state, true);
      }
    }
    for (const [index, entry] of slots) {
      if (seen.has(index)) continue;
      emit(entry, null, false);
      slots.delete(index);
    }
  }

  function disconnectAll() {
    for (const entry of slots.values()) emit(entry, null, false);
    slots.clear();
  }

  function rumble({ index, strong, weak }) {
    for (const entry of slots.values()) {
      if (entry.slot !== index) continue;
      if (entry.pad?.native) {
        try {
          return Boolean(nativeBridge()?.rumble?.(entry.pad.index, strong, weak));
        } catch {
          return false;
        }
      }
      const actuator = entry.pad?.vibrationActuator;
      if (!actuator?.playEffect) return false;
      if (strong <= 0 && weak <= 0) {
        actuator.reset?.()?.catch?.(() => {});
        return true;
      }
      // XInput rumble lasts until the game changes it; a new effect replaces this one.
      actuator.playEffect('dual-rumble', { duration: 5000, strongMagnitude: strong, weakMagnitude: weak })?.catch?.(() => {});
      return true;
    }
    return false;
  }

  return {
    poll,
    rumble,
    // Each controller's current input. `sends` is left out when the app, not this page, sends it.
    snapshot() {
      return [...slots.values()].map(({ slot, last, changes, pad }) => ({
        slot,
        name: String(pad.id || 'Controller'),
        source: pad.source || (pad.native ? 'app' : 'browser'),
        vibration: pad.native ? pad.vibration : Boolean(pad.vibrationActuator),
        state: last,
        sends: direct ? null : rate(changes),
      })).sort((x, y) => x.slot - y.slot);
    },
    get activeCount() {
      return slots.size;
    },
    setEnabled(next) {
      if (enabled && !next) disconnectAll();
      enabled = Boolean(next);
    },
    stop() {
      // Leave no motor running after the stream ends.
      for (const { slot, pad } of slots.values()) if (pad?.native) rumble({ index: slot, strong: 0, weak: 0 });
      disconnectAll();
      enabled = false;
    },
  };
}

// Starts polling and stops on stop(). While the page is hidden the browser
// stops reporting pads, so they are unplugged on the host instead of being
// left holding their last state.
export function startGamepadBridge(options) {
  const bridge = createGamepadBridge(options);
  if (typeof setInterval !== 'function') return bridge;
  const timer = setInterval(() => {
    const hidden = typeof document !== 'undefined' && document.hidden;
    bridge.setEnabled(!hidden);
    bridge.poll();
  }, options.direct ? GAMEPAD_WATCH_MS : GAMEPAD_POLL_MS);
  // The Mac app says when its controllers change, so that goes out without waiting for the timer.
  const desktop = options.direct || typeof window === 'undefined' ? null : window.tailremoteDesktop;
  desktop?.onGamepads?.(() => bridge.poll());
  const stop = bridge.stop;
  bridge.stop = () => {
    desktop?.onGamepads?.(null);
    clearInterval(timer);
    stop();
  };
  return bridge;
}

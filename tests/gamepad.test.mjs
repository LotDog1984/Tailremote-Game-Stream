import test from 'node:test';
import assert from 'node:assert/strict';
import { XUSB, createGamepadBridge, readNativeGamepads, encodeGamepad, readGamepadState, GAMEPAD_PACKET_SIZE, GAMEPAD_HEARTBEAT_MS } from '../web/gamepad.js';
import { inputSender, decodeHostMessage } from '../web/input-sender.js';

const btn = (pressed, value = pressed ? 1 : 0) => ({ pressed, value });
function pad(index, { buttons = {}, axes = [0, 0, 0, 0] } = {}) {
  const list = Array.from({ length: 17 }, (_, i) => buttons[i] ?? btn(false));
  return { index, connected: true, mapping: 'standard', buttons: list, axes };
}
const decode = (bytes) => {
  const v = new DataView(bytes.buffer, bytes.byteOffset, bytes.byteLength);
  return {
    tag: v.getUint8(0), index: v.getUint8(1), connected: v.getUint8(2) === 1, seq: v.getUint16(3, true),
    buttons: v.getUint16(5, true), lt: v.getUint8(7), rt: v.getUint8(8),
    lx: v.getInt16(9, true), ly: v.getInt16(11, true), rx: v.getInt16(13, true), ry: v.getInt16(15, true),
  };
};

test('readGamepadState maps the standard layout to XInput buttons, triggers and axes', () => {
  const state = readGamepadState(pad(0, {
    buttons: { 0: btn(true), 3: btn(true), 5: btn(true), 6: btn(false, 0.5), 7: btn(true, 1), 9: btn(true), 12: btn(true), 16: btn(true) },
    axes: [1, -1, -0.5, 0.25],
  }));
  assert.equal(state.buttons, XUSB.A | XUSB.Y | XUSB.RIGHT_SHOULDER | XUSB.START | XUSB.DPAD_UP | XUSB.GUIDE);
  assert.equal(state.lt, 128);
  assert.equal(state.rt, 255);
  assert.equal(state.lx, 32767);
  assert.equal(state.ly, 32767, 'browser up (-1) becomes XInput up (+)');
  assert.equal(state.rx, -16383);
  assert.equal(state.ry, -8192);
});

test('encodeGamepad writes a 17-byte packet and neutral state when disconnected', () => {
  const bytes = encodeGamepad(2, 0x1234, { buttons: XUSB.B, lt: 1, rt: 2, lx: -32768, ly: 3, rx: 4, ry: 5 });
  assert.equal(bytes.byteLength, GAMEPAD_PACKET_SIZE);
  assert.deepEqual(decode(bytes), { tag: 0x0a, index: 2, connected: true, seq: 0x1234, buttons: XUSB.B, lt: 1, rt: 2, lx: -32768, ly: 3, rx: 4, ry: 5 });
  const off = decode(encodeGamepad(1, 7, null, false));
  assert.equal(off.connected, false);
  assert.equal(off.buttons | off.lt | off.rt | off.lx | off.ly | off.rx | off.ry, 0);
});

test('bridge sends on change, heartbeats when idle, packs slots and unplugs removed pads', () => {
  let t = 0;
  let pads = [null, null, pad(2)];
  const sent = [];
  const bridge = createGamepadBridge({ send: (e) => sent.push(decode(e.bytes)), getGamepads: () => pads, now: () => t });
  bridge.poll();
  assert.equal(sent.length, 1);
  assert.equal(sent[0].index, 0, 'first pad takes host slot 0 whatever its browser index');
  bridge.poll();
  assert.equal(sent.length, 1, 'unchanged state is not resent before the heartbeat');
  t += GAMEPAD_HEARTBEAT_MS;
  bridge.poll();
  assert.equal(sent.length, 2);
  pads = [null, null, pad(2, { buttons: { 0: btn(true) } })];
  bridge.poll();
  assert.equal(sent.at(-1).buttons, XUSB.A);
  assert.ok(sent.at(-1).seq > sent.at(-2).seq);
  pads = [];
  bridge.poll();
  assert.equal(sent.at(-1).connected, false);
  assert.equal(bridge.activeCount, 0);
});

test('bridge ignores non-standard mappings and caps at four pads', () => {
  const pads = [0, 1, 2, 3, 4].map((i) => pad(i));
  pads.push({ ...pad(5), mapping: '' });
  pads[5].mapping = 'weird';
  const sent = [];
  const bridge = createGamepadBridge({ send: (e) => sent.push(decode(e.bytes)), getGamepads: () => pads, now: () => 0 });
  bridge.poll();
  assert.deepEqual(sent.map((p) => p.index), [0, 1, 2, 3]);
});

test('stop and disabling unplug every pad', () => {
  const sent = [];
  const bridge = createGamepadBridge({ send: (e) => sent.push(decode(e.bytes)), getGamepads: () => [pad(0), pad(1)], now: () => 0 });
  bridge.poll();
  bridge.setEnabled(false);
  assert.deepEqual(sent.slice(2).map((p) => [p.index, p.connected]), [[0, false], [1, false]]);
  bridge.poll();
  assert.equal(sent.length, 4, 'disabled bridge sends nothing');
});

test('rumble drives the matching pad vibration actuator', () => {
  const effects = [];
  const p = pad(0);
  p.vibrationActuator = { playEffect: (type, params) => { effects.push([type, params]); return Promise.resolve(); }, reset: () => { effects.push(['reset']); return Promise.resolve(); } };
  const bridge = createGamepadBridge({ send: () => true, getGamepads: () => [p], now: () => 0 });
  bridge.poll();
  assert.equal(bridge.rumble({ index: 0, strong: 1, weak: 0.5 }), true);
  assert.equal(effects[0][0], 'dual-rumble');
  assert.equal(effects[0][1].strongMagnitude, 1);
  bridge.rumble({ index: 0, strong: 0, weak: 0 });
  assert.deepEqual(effects[1], ['reset']);
  assert.equal(bridge.rumble({ index: 3, strong: 1, weak: 1 }), false);
});

function channelPair() {
  const reliable = [];
  const unreliable = [];
  const channel = { readyState: 'open', bufferedAmount: 0, send: (d) => reliable.push(new Uint8Array(d.buffer ?? d)) };
  const mouseChannel = { readyState: 'open', bufferedAmount: 0, send: (d) => unreliable.push(new Uint8Array(d.buffer ?? d)) };
  return { reliable, unreliable, send: inputSender(channel, mouseChannel) };
}

test('inputSender routes gamepad state to the unordered channel', () => {
  const { reliable, unreliable, send } = channelPair();
  assert.equal(send({ type: 'gamepad', bytes: encodeGamepad(0, 1, readGamepadState(pad(0))) }), true);
  assert.equal(unreliable.length, 1);
  assert.equal(unreliable[0][0], 0x0a);
  assert.equal(reliable.length, 0);
});

test('inputSender sends relative mouse deltas reliably and splits oversized moves', () => {
  const { reliable, send } = channelPair();
  send({ type: 'relmove', dx: 5, dy: -7, modifiers: 2 });
  send({ type: 'relmove', dx: 40000, dy: 0, modifiers: 0 });
  const frames = reliable.map((f) => {
    const v = new DataView(f.buffer, f.byteOffset, f.byteLength);
    return [f.byteLength, v.getUint8(0), v.getUint8(1), v.getInt16(2, true), v.getInt16(4, true)];
  });
  assert.deepEqual(frames, [[6, 0x09, 2, 5, -7], [6, 0x09, 0, 32767, 0], [6, 0x09, 0, 7233, 0]]);
});

test('decodeHostMessage decodes gamepad rumble and driver status', () => {
  assert.deepEqual(decodeHostMessage(new Uint8Array([0x17, 1, 255, 0]).buffer), { type: 'gamepad-rumble', index: 1, strong: 1, weak: 0 });
  assert.equal(decodeHostMessage(new Uint8Array([0x17, 9, 1, 1]).buffer), null);
  assert.deepEqual(decodeHostMessage(new Uint8Array([0x18, 0]).buffer), { type: 'gamepad-status', available: false });
  assert.deepEqual(decodeHostMessage(new Uint8Array([0x18, 1, 1, 2, 1]).buffer), { type: 'gamepad-plug', index: 2, ok: true });
  assert.deepEqual(decodeHostMessage(new Uint8Array([0x18, 1, 1, 0, 0]).buffer), { type: 'gamepad-plug', index: 0, ok: false });
  assert.equal(decodeHostMessage(new Uint8Array([0x18, 1, 1, 7, 1]).buffer), null);
});

test('native Android bridge pads are read and rumbled through window.TailRemoteAndroid', () => {
  const calls = [];
  const native = {
    gamepads: () => JSON.stringify([{ index: 1, buttons: [1, 0, 0, 0, 0, 0, 0.25, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0], axes: [0, -1, 0, 0] }]),
    rumble: (...args) => { calls.push(args); return true; },
  };
  const pads = readNativeGamepads(native);
  assert.equal(pads.length, 1);
  const state = readGamepadState(pads[0]);
  assert.equal(state.buttons, XUSB.A);
  assert.equal(state.lt, 64);
  assert.equal(state.ly, 32767);
  assert.deepEqual(readNativeGamepads({ gamepads: () => 'not json' }), []);

  globalThis.window = { TailRemoteAndroid: native };
  try {
    const sent = [];
    const bridge = createGamepadBridge({ send: (e) => sent.push(decode(e.bytes)), now: () => 0 });
    bridge.poll();
    assert.equal(sent.length, 1);
    assert.equal(sent[0].index, 0, 'native pad 1 takes host slot 0');
    assert.equal(bridge.rumble({ index: 0, strong: 0.5, weak: 0 }), true);
    assert.deepEqual(calls, [[1, 0.5, 0]]);
  } finally {
    delete globalThis.window;
  }
});

test('onFound reports each pad once, and non-standard pads as unsupported', () => {
  const found = [];
  const sent = [];
  const pads = [
    { index: 0, id: 'Xbox Wireless Controller (STANDARD GAMEPAD)', mapping: 'standard', connected: true, buttons: Array.from({ length: 17 }, () => ({ value: 0, pressed: false })), axes: [0, 0, 0, 0] },
    { index: 1, id: 'Odd Pad', mapping: 'xr-standard', connected: true, buttons: [], axes: [] },
  ];
  const bridge = createGamepadBridge({ send: (e) => { sent.push(e); return true; }, getGamepads: () => pads, onFound: (pad, ok) => found.push([pad.id, ok]), now: () => 0 });
  bridge.poll();
  bridge.poll();
  assert.deepEqual(found, [['Xbox Wireless Controller (STANDARD GAMEPAD)', true], ['Odd Pad', false]]);
  assert.equal(sent.length, 1);
});

test('the controller report lists each pad with what the PC received', async () => {
  const { controllerReport } = await import('../web/panel-stream.js');
  const pads = [{
    slot: 0, name: 'Pro Controller', source: 'app', vibration: true,
    state: { buttons: 0x1000 | 0x0001, lt: 255, rt: 0, lx: 32767, ly: -32768, rx: 0, ry: 0 },
    sends: { perSecond: 120, longestGapMs: 12 },
  }, { slot: 1, name: 'Pad two', source: 'android', vibration: null, state: null, sends: null }];
  const text = controllerReport(pads, new Map([[0, { changesPerSecond: 90, longestGapMs: 40, missing: 3, perSecond: 100, lx: 16384, ly: 0, rx: 0, ry: 0 }]]));
  assert.match(text, /^1\. Pro Controller \(read by the app, vibrates\)/);
  assert.match(text, /Left 100 , -100 · Right 0 , 0 · LT 100 RT 0/);
  assert.match(text, /Buttons: A Up/);
  assert.match(text, /Sends 120 changes\/s · longest gap 12 ms/);
  assert.match(text, /PC gets 90 changes\/s · longest gap 40 ms · lost 3/);
  assert.match(text, /2\. Pad two \(read by Android\)\nPC: nothing received yet/);
});

test('Nintendo Switch mode swaps A with B and X with Y, per controller', async () => {
  const { setFacesSwapped, swapFaceButtons } = await import('../web/gamepad.js');
  assert.equal(swapFaceButtons(XUSB.A | XUSB.Y | XUSB.START), XUSB.B | XUSB.X | XUSB.START);
  const button = (on) => ({ pressed: on, value: on ? 1 : 0 });
  const pad = (index, id) => ({ index, id, connected: true, mapping: 'standard', axes: [0, 0, 0, 0],
    buttons: Array.from({ length: 17 }, (_, i) => button(i === 0)) });
  const sent = [];
  const bridge = createGamepadBridge({
    send: (event) => sent.push(event.bytes) > 0,
    getGamepads: () => [pad(0, 'Nintendo'), pad(1, 'Other')],
  });
  setFacesSwapped('Nintendo', true);
  bridge.poll();
  setFacesSwapped('Nintendo', false);
  bridge.poll();
  const buttons = sent.map((b) => [b[1], b[5] | (b[6] << 8)]);
  assert.deepEqual(buttons, [[0, XUSB.B], [1, XUSB.A], [0, XUSB.A]]);
});

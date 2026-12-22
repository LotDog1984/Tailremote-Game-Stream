import { test } from 'node:test';
import assert from 'node:assert/strict';
import { installNativeVideo } from '../web/native-video.js';
import { createGamepadBridge } from '../web/gamepad.js';

function fakeWindow() {
  const classList = () => {
    const set = new Set();
    return { set, toggle: (name, on) => (on ? set.add(name) : set.delete(name)) };
  };
  const video = new EventTarget();
  const calls = [];
  const bridge = new Proxy({}, {
    get: (_, name) => (...args) => {
      calls.push([name, ...args]);
      if (name === 'available' || name === 'create' || name === 'send') return true;
      if (name === 'capabilities') return JSON.stringify([{ index: 0, mimeType: 'video/H264' }, { index: 1, mimeType: 'video/H265' }]);
      if (name === 'supports') return args[0] !== 'video/AV1';
      return 0;
    },
  });
  const win = {
    Event,
    TailRemoteRtc: bridge,
    navigator: {},
    localStorage: { removeItem() {} },
    document: {
      documentElement: { classList: classList() },
      body: { classList: classList() },
      getElementById: (id) => (id === 'screen' ? video : null),
    },
  };
  return { win, video, calls };
}

test('does nothing outside the TV app', () => {
  assert.equal(installNativeVideo({}), false);
});

test('a session runs over the app bridge', async () => {
  const { win, video, calls } = fakeWindow();
  assert.equal(installNativeVideo(win), true);
  const event = (message) => win.__tailremoteRtc(message);
  const pc = new win.RTCPeerConnection({ iceServers: [] });
  const input = pc.createDataChannel('input');
  const transceiver = pc.addTransceiver('video', { direction: 'recvonly' });
  const codecs = win.RTCRtpReceiver.getCapabilities('video').codecs;
  transceiver.setCodecPreferences([...codecs].reverse());
  pc.addTransceiver('audio', { direction: 'recvonly' });

  const offering = pc.createOffer();
  const offer = calls.at(-1);
  assert.deepEqual(offer.slice(0, 1).concat(offer.slice(3)), ['createOffer', true, '[1,0]']);
  event({ type: 'result', pc: pc.id, request: offer[2], ok: true, sdp: 'v=0' });
  assert.deepEqual(await offering, { type: 'offer', sdp: 'v=0' });

  let opened = 0;
  const messages = [];
  input.addEventListener('open', () => opened++);
  input.onmessage = ({ data }) => messages.push(data);
  assert.throws(() => input.send('early'));
  event({ type: 'channel-state', pc: pc.id, label: 'input', state: 'open' });
  input.send('video-ready');
  input.send(new Uint8Array([1, 2, 255]));
  assert.deepEqual(calls.at(-1), ['send', pc.id, 'input', 'AQL/', true]);
  event({ type: 'message', pc: pc.id, label: 'input', binary: true, data: 'AQL/' });
  event({ type: 'message', pc: pc.id, label: 'input', binary: false, data: 'app-exited' });
  assert.equal(opened, 1);
  assert.deepEqual([...new Uint8Array(messages[0])], [1, 2, 255]);
  assert.equal(messages[1], 'app-exited');

  const stream = new win.MediaStream();
  pc.ontrack = ({ track }) => {
    stream.addTrack(track);
    video.srcObject = stream;
  };
  let playing = 0;
  video.addEventListener('playing', () => playing++);
  event({ type: 'track', pc: pc.id, kind: 'video' });
  event({ type: 'video-size', pc: pc.id, width: 2560, height: 1440 });
  assert.equal(video.videoWidth, 0, 'no size until a frame is on screen');
  assert.equal(win.document.body.classList.set.has('native-video'), false);
  event({ type: 'first-frame', pc: pc.id });
  assert.equal(playing, 1);
  assert.equal(video.videoWidth, 2560);
  assert.equal(video.videoHeight, 1440);
  assert.ok(win.document.body.classList.set.has('native-video'));

  const stats = pc.getStats();
  event({ type: 'result', pc: pc.id, request: calls.at(-1)[2], ok: true, stats: [{ id: 'a', type: 'inbound-rtp' }] });
  assert.equal((await stats).get('a').type, 'inbound-rtp');

  video.srcObject = null;
  assert.equal(win.document.body.classList.set.has('native-video'), false, 'page is opaque without a stream');

  const waiting = pc.getStats();
  pc.close();
  await assert.rejects(waiting);
  assert.equal(pc.connectionState, 'closed');
});

test('codec support is answered for the app decoder', async () => {
  const { win } = fakeWindow();
  installNativeVideo(win);
  const ask = (contentType) => win.navigator.mediaCapabilities.decodingInfo({ video: { contentType, width: 2560, height: 1440, framerate: 120 } });
  assert.equal((await ask('video/H265;profile-id=1;level-id=156')).powerEfficient, true);
  assert.equal((await ask('video/mp4; codecs="av01.0.13M.10.0.110.09.16.09.0"')).supported, false);
});

test('controllers: the page stays out of the way when the app sends the input', () => {
  const sent = [];
  const presses = [];
  const pad = { index: 2, id: 'Pad', connected: true, mapping: 'standard', buttons: [{ pressed: true, value: 1 }], axes: [0, 0, 0, 0] };
  const pads = createGamepadBridge({ direct: true, send: (e) => sent.push(e), onPress: (p) => presses.push(p.id), getGamepads: () => [pad] });
  pads.poll();
  pads.stop();
  assert.deepEqual(sent, []);
  assert.deepEqual(presses, ['Pad']);
});

test('a TV that falls behind gets fewer bits before fewer frames', async () => {
  const { easierRates } = await import('../web/native-video.js');
  const steps = [];
  let rates = { fps: 120, mbps: 150 };
  while (rates) {
    steps.push(`${rates.fps}@${rates.mbps}`);
    rates = easierRates(rates, 120);
  }
  assert.deepEqual(steps, ['120@150', '120@40', '120@25', '90@25', '60@25']);
  // Frames above the screen's own rate are never seen, so those go at once.
  assert.deepEqual(easierRates({ fps: 144, mbps: 20 }, 60), { fps: 60, mbps: 20 });
});

test('the whole PC to TV delay is measured on the PC clock, across its wrap', async () => {
  const { totalDelayMs } = await import('../web/panel-stream.js');
  const clock = { media: 5000, at: 100000, took: 4 };
  assert.equal(totalDelayMs({ shownAt: 101000, shownCaptureMs: 5960 }, clock), 40);
  const wrap = 2 ** 32 / 90;
  assert.ok(Math.abs(totalDelayMs({ shownAt: 100010, shownCaptureMs: wrap - 25 }, clock ? { media: 5, at: 100000 } : null) - 40) < 0.001);
  assert.ok(Number.isNaN(totalDelayMs({ shownAt: 1 }, clock)));
});

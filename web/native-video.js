// The TV app plays the stream itself: its hardware decoder draws straight to the
// screen behind this page, which the web view could not do fast enough. This file
// gives the rest of the page the same interfaces a browser would (the peer
// connection, its data channels and the <video> element), backed by the app's
// window.TailRemoteRtc bridge (android-tv NativeRtc.java).

const CHUNK = 0x8000;

function toBase64(data) {
  const bytes = ArrayBuffer.isView(data)
    ? new Uint8Array(data.buffer, data.byteOffset, data.byteLength)
    : new Uint8Array(data);
  let text = '';
  for (let i = 0; i < bytes.length; i += CHUNK) text += String.fromCharCode.apply(null, bytes.subarray(i, i + CHUNK));
  return btoa(text);
}

function fromBase64(text) {
  const raw = atob(text);
  const bytes = new Uint8Array(raw.length);
  for (let i = 0; i < raw.length; i++) bytes[i] = raw.charCodeAt(i);
  return bytes.buffer;
}

// What to try next when a TV can't decode the stream in time. Fewer bits first, since
// the frame rate is what people notice; frames only once that did not help, and then to
// what the screen shows, or one step down. Null when there is nothing easier left.
export function easierRates({ fps, mbps }, screenHz) {
  if (mbps > 40) return { fps, mbps: 40 };
  if (mbps > 25) return { fps, mbps: 25 };
  const lower = [60, 90, 120, 144, 165, 240].filter((rate) => rate < fps);
  const shown = lower.filter((rate) => rate <= screenHz + 1);
  const next = (screenHz + 1 < fps && shown.at(-1)) || lower.at(-1);
  return next ? { fps: next, mbps } : null;
}

// An EventTarget whose on<name> properties also fire, like the browser's objects.
class Emitter extends EventTarget {
  emit(type, fields = {}) {
    const event = Object.assign(new Event(type), fields);
    this['on' + type]?.(event);
    this.dispatchEvent(event);
  }
}

class NativeDataChannel extends Emitter {
  constructor(bridge, pc, label) {
    super();
    this.bridge = bridge;
    this.pc = pc;
    this.label = label;
    this.readyState = 'connecting';
    this.binaryType = 'arraybuffer';
    this.bufferedAmountLowThreshold = 0;
  }

  get bufferedAmount() {
    return this.readyState === 'open' ? this.bridge.bufferedAmount(this.pc, this.label) : 0;
  }

  send(data) {
    const text = typeof data === 'string';
    if (this.readyState !== 'open' || !this.bridge.send(this.pc, this.label, text ? data : toBase64(data), !text)) {
      throw new Error('Data channel is not open');
    }
  }

  close() {
    this.readyState = 'closed';
  }
}

// The stand-in for the <video> element: what the page reads and writes on it.
function adaptVideo(win, video, bridge) {
  const state = { src: null, width: 0, height: 0, shown: false, paused: true, muted: true };
  const root = win.document.documentElement;
  const body = win.document.body;
  // Android paints a big grey play icon over a video element that has no source of
  // its own, which would cover the real picture. Keep the element for layout only.
  video.style?.setProperty('visibility', 'hidden', 'important');
  // The page is see-through only while there is a picture behind it.
  const reveal = () => {
    const on = Boolean(state.src && state.shown);
    root.classList.toggle('native-video', on);
    body.classList.toggle('native-video', on);
  };
  const fire = (...types) => {
    for (const type of types) video.dispatchEvent(new win.Event(type));
  };
  const announce = () => {
    reveal();
    if (state.src && state.shown) fire('loadedmetadata', 'resize', 'loadeddata', 'playing');
  };
  const define = (name, descriptor) => Object.defineProperty(video, name, { configurable: true, ...descriptor });
  define('srcObject', {
    get: () => state.src,
    set: (value) => {
      const changed = state.src !== value;
      state.src = value || null;
      if (!value) state.paused = true;
      if (changed) announce();
    },
  });
  define('videoWidth', { get: () => (state.shown ? state.width : 0) });
  define('videoHeight', { get: () => (state.shown ? state.height : 0) });
  define('readyState', { get: () => (state.src && state.shown ? 4 : 0) });
  define('paused', { get: () => state.paused });
  define('muted', {
    get: () => state.muted,
    set: (value) => {
      state.muted = Boolean(value);
      bridge.setMuted(state.muted);
      fire('volumechange');
    },
  });
  define('play', {
    value: () => {
      state.paused = false;
      return Promise.resolve();
    },
  });
  define('pause', {
    value: () => {
      state.paused = true;
    },
  });
  // There are no presented-frame callbacks to watch; the app's decoder recovers on its own.
  define('requestVideoFrameCallback', { value: undefined });
  return {
    reset() {
      state.shown = false;
      state.width = 0;
      state.height = 0;
      reveal();
    },
    size(width, height) {
      if (width === state.width && height === state.height) return;
      state.width = width;
      state.height = height;
      if (state.shown) fire('resize');
    },
    firstFrame() {
      state.shown = true;
      announce();
    },
  };
}

export function installNativeVideo(win = typeof window !== 'undefined' ? window : null) {
  const bridge = win?.TailRemoteRtc;
  if (!bridge?.available?.()) return false;
  const element = win.document.getElementById('screen');
  if (!element) return false;
  const video = adaptVideo(win, element, bridge);
  let counter = 0;
  let requests = 0;
  let active = null;
  let codecs = null;

  class NativePeerConnection extends Emitter {
    constructor() {
      super();
      this.id = ++counter;
      this.connectionState = 'new';
      this.iceConnectionState = 'new';
      this.localDescription = null;
      this.channels = new Map();
      this.pending = new Map();
      this.codecOrder = [];
      this.audio = false;
      video.reset();
      if (!bridge.create(this.id)) throw new Error('The TV could not start the video player');
      active = this;
    }

    createDataChannel(label, options = {}) {
      const channel = new NativeDataChannel(bridge, this.id, label);
      this.channels.set(label, channel);
      bridge.createChannel(this.id, label, options.ordered !== false, options.maxRetransmits ?? -1);
      return channel;
    }

    addTransceiver(kind) {
      if (kind === 'audio') this.audio = true;
      return {
        setCodecPreferences: (list) => {
          this.codecOrder = list.map((codec) => codec.index).filter(Number.isInteger);
        },
      };
    }

    request(start) {
      return new Promise((resolve, reject) => {
        if (this.connectionState === 'closed') {
          reject(new Error('Connection closed'));
          return;
        }
        const id = ++requests;
        this.pending.set(id, { resolve, reject });
        start(id);
      });
    }

    async createOffer() {
      const result = await this.request((id) => bridge.createOffer(this.id, id, this.audio, JSON.stringify(this.codecOrder)));
      return { type: 'offer', sdp: result.sdp };
    }

    async setLocalDescription(description) {
      try {
        await this.request((id) => bridge.setLocalDescription(this.id, id, description.sdp));
      } catch (error) {
        // codec.js retries with a plainer offer on this error, as in a browser.
        error.name = 'InvalidModificationError';
        throw error;
      }
      this.localDescription = { type: description.type, sdp: description.sdp };
    }

    async setRemoteDescription(description) {
      await this.request((id) => bridge.setRemoteDescription(this.id, id, description.sdp));
    }

    async getStats() {
      const result = await this.request((id) => bridge.getStats(this.id, id));
      return new Map(result.stats.map((report) => [report.id, report]));
    }

    // The app sends controller input itself (no page in between). False on older apps.
    startPads() {
      return typeof bridge.startPads === 'function' && bridge.startPads(this.id) === true;
    }

    // Lets the app put the screen in a mode that shows this frame rate.
    setFrameRate(fps, exact) {
      bridge.setFrameRate?.(fps, exact);
    }

    // Asks again for a USB controller the person refused earlier.
    retryUsb() {
      bridge.retryUsb?.();
    }

    getReceivers() {
      return [];
    }

    close() {
      if (this.connectionState === 'closed') return;
      this.connectionState = 'closed';
      this.iceConnectionState = 'closed';
      for (const channel of this.channels.values()) channel.readyState = 'closed';
      for (const { reject } of this.pending.values()) reject(new Error('Connection closed'));
      this.pending.clear();
      bridge.close(this.id);
      if (active === this) active = null;
    }

    handle(message) {
      const channel = message.label ? this.channels.get(message.label) : null;
      switch (message.type) {
        case 'result': {
          const waiting = this.pending.get(message.request);
          this.pending.delete(message.request);
          if (message.ok) waiting?.resolve(message);
          else waiting?.reject(new Error(message.error || 'Video player error'));
          break;
        }
        case 'connection':
          this.connectionState = message.state;
          this.emit('connectionstatechange');
          break;
        case 'ice':
          this.iceConnectionState = message.state;
          this.emit('iceconnectionstatechange');
          break;
        case 'track':
          this.emit('track', { track: { kind: message.kind, onunmute: null }, receiver: {} });
          break;
        case 'channel-state':
          if (!channel) break;
          channel.readyState = message.state;
          if (message.state === 'open') channel.emit('open');
          else if (message.state === 'closed') channel.emit('close');
          break;
        case 'channel-drained':
          channel?.emit('bufferedamountlow');
          break;
        case 'message':
          channel?.emit('message', { data: message.binary ? fromBase64(message.data) : message.data });
          break;
        case 'video-size':
          video.size(message.width, message.height);
          break;
        case 'first-frame':
          video.firstFrame();
          break;
        case 'behind':
          this.emit('behind', { inARow: message.inARow, screenHz: message.screenHz });
          break;
      }
    }
  }

  win.__tailremoteRtc = (message) => {
    if (active && message.pc === active.id) active.handle(message);
  };

  const receiverCodecs = () => {
    codecs ??= JSON.parse(bridge.capabilities());
    return codecs;
  };
  win.RTCPeerConnection = NativePeerConnection;
  win.RTCRtpReceiver = class {
    static getCapabilities(kind) {
      return kind === 'video' ? { codecs: receiverCodecs().slice(), headerExtensions: [] } : null;
    }
  };
  win.MediaStream = class {
    constructor() {
      this.tracks = [];
    }

    addTrack(track) {
      this.tracks.push(track);
    }

    getVideoTracks() {
      return this.tracks.filter((track) => track.kind === 'video');
    }
  };

  // Codec choice asks what decodes well; answer for the app's decoder, not the web view's.
  const decodingInfo = async ({ video: wanted }) => {
    const type = String(wanted.contentType);
    const av1File = /av01/i.test(type);
    const mime = av1File ? 'video/AV1' : type.split(';')[0].trim();
    const tenBit = /profile-id=2(?:;|$)/.test(type) || /av01\.\d\.\d+[MH]\.10/.test(type);
    const ok = bridge.supports(mime, wanted.width, wanted.height, wanted.framerate, tenBit);
    return { supported: ok, smooth: ok, powerEfficient: ok };
  };
  if (!win.navigator.mediaCapabilities) Object.defineProperty(win.navigator, 'mediaCapabilities', { configurable: true, value: {} });
  Object.defineProperty(win.navigator.mediaCapabilities, 'decodingInfo', { configurable: true, value: decodingInfo });
  try {
    // Answers remembered from the web view's own decoder no longer apply.
    win.localStorage.removeItem('tr.mc.v1');
  } catch {}
  win.__tailremoteNativeVideo = true;
  return true;
}

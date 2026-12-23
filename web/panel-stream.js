import { api } from './api.js';
import { copyTextToClipboard } from './clipboard-data.js';
import { t } from './i18n.js';
import { canSwapCtrlCmd } from './input.js';
import { facesSwapped, setFacesSwapped } from './gamepad.js';
import { RESOLUTION_CHOICES } from './display-mode.js';

export function formatNetworkPath(path) {
  if (!path) return '';
  if (path === 'direct') return 'Direct';
  if (path.startsWith('relay:')) {
    const region = path.slice(6).trim();
    return region ? 'DERP (' + region + ')' : 'DERP';
  }
  return '';
}

export function el(tag, text, css) {
  const n = document.createElement(tag);
  if (text) n.textContent = text;
  if (css) n.className = css;
  return n;
}

export function segmentedField(parent, label, choices, selected, onChange) {
  const row = el('div', null, 'field');
  const group = el('div', null, 'segmented');
  group.setAttribute('role', 'group');
  group.setAttribute('aria-label', label);
  const buttons = [];
  for (const [value, title] of choices) {
    const button = el('button', title);
    button.type = 'button';
    button.setAttribute('aria-pressed', String(value === selected));
    button.onclick = () => {
      for (const item of buttons) item.setAttribute('aria-pressed', String(item === button));
      onChange(value);
    };
    buttons.push(button);
    group.append(button);
  }
  row.append(el('span', label), group);
  parent.append(row);
  return row;
}

// Bitrate steps for the slider; index 0 is Auto. Finer steps at the low end, where
// each Mbps is visible.
export const BITRATE_STEPS = ['auto', 2, 3, 4, 5, 6, 8, 10, 12, 15, 20, 25, 30, 40, 50, 60, 80, 100, 120, 150];

export function bitrateStepIndex(value) {
  if (!Number.isFinite(value)) return 0;
  let best = 1;
  for (let i = 1; i < BITRATE_STEPS.length; i++) {
    if (Math.abs(BITRATE_STEPS[i] - value) < Math.abs(BITRATE_STEPS[best] - value)) best = i;
  }
  return best;
}

function bitrateField(parent, prefs, onChange) {
  const row = el('label', null, 'field bitrateField');
  const value = el('span', '', 'bitrateValue');
  const slider = el('input');
  slider.type = 'range';
  slider.min = '0';
  slider.max = String(BITRATE_STEPS.length - 1);
  slider.step = '1';
  slider.value = String(bitrateStepIndex(prefs.bitrate));
  slider.setAttribute('aria-label', t('panel.bitrate'));
  const show = () => {
    const step = BITRATE_STEPS[Number(slider.value)];
    value.textContent = step === 'auto' ? t('panel.bitrateAuto') : t('panel.bitrateMbps', { mbps: step });
    slider.setAttribute('aria-valuetext', value.textContent);
  };
  show();
  slider.oninput = show;
  // Apply when the slider is released (or after each remote/arrow-key step).
  slider.onchange = () => onChange(BITRATE_STEPS[Number(slider.value)]);
  const head = el('span', null, 'bitrateHead');
  head.append(el('span', t('panel.bitrate')), value);
  row.append(head, slider);
  parent.append(row);
  parent.append(el('p', t('panel.bitrateDesc'), 'sub'));
  return {
    setDisabled(disabled) {
      slider.disabled = disabled;
      row.classList.toggle('disabled', disabled);
    },
  };
}

// Frame timestamps are 90 kHz in 32 bits, so the PC's capture clock starts over here.
const MEDIA_CLOCK_WRAP_MS = 2 ** 32 / 90;

// Whole delay from the PC's screen to the TV's: when a frame was shown, against when
// it was captured, on the PC's clock. `clock` is a reading of that clock and when it
// was taken here.
export function totalDelayMs(device, clock) {
  if (!clock || !Number.isFinite(device?.shownAt) || !Number.isFinite(device?.shownCaptureMs)) return NaN;
  const shownOnPc = clock.media + (device.shownAt - clock.at);
  let delay = (shownOnPc - device.shownCaptureMs) % MEDIA_CLOCK_WRAP_MS;
  if (delay < -MEDIA_CLOCK_WRAP_MS / 2) delay += MEDIA_CLOCK_WRAP_MS;
  else if (delay > MEDIA_CLOCK_WRAP_MS / 2) delay -= MEDIA_CLOCK_WRAP_MS;
  return delay;
}

const BUTTON_NAMES = [
  [0x1000, 'A'], [0x2000, 'B'], [0x4000, 'X'], [0x8000, 'Y'], [0x0100, 'LB'], [0x0200, 'RB'],
  [0x0020, 'View'], [0x0010, 'Menu'], [0x0040, 'LS'], [0x0080, 'RS'], [0x0400, 'Guide'],
  [0x0001, 'Up'], [0x0002, 'Down'], [0x0004, 'Left'], [0x0008, 'Right'],
];
const SOURCES = { usb: 'read over USB', android: 'read by Android', app: 'read by the app', browser: 'read by the browser' };
const percent = (value) => Math.round((value / 32767) * 100);
const stickText = (label, x, y) => `${label} ${percent(x)} , ${percent(y)}`;

// What each connected controller is doing, here and as the PC receives it. Sticks and
// triggers are in percent of their travel, up and right positive.
export function controllerReport(pads, pcPads) {
  return pads.map((pad) => {
    const lines = [`${pad.slot + 1}. ${pad.name} (${SOURCES[pad.source] || pad.source}${
      pad.vibration === true ? ', vibrates' : pad.vibration === false ? ', no vibration' : ''})`];
    const s = pad.state;
    if (s) {
      lines.push(`${stickText('Left', s.lx, s.ly)} · ${stickText('Right', s.rx, s.ry)} · LT ${Math.round(s.lt / 2.55)} RT ${Math.round(s.rt / 2.55)}`);
      const pressed = BUTTON_NAMES.filter(([bit]) => s.buttons & bit).map(([, name]) => name);
      lines.push(`Buttons: ${pressed.join(' ') || 'none'}`);
    }
    if (pad.sends) lines.push(`Sends ${pad.sends.perSecond} changes/s · longest gap ${pad.sends.longestGapMs} ms`);
    const pc = pcPads.get(pad.slot);
    if (pc && pc.perSecond !== null && pc.perSecond !== undefined) {
      lines.push(`PC gets ${pc.changesPerSecond} changes/s · longest gap ${pc.longestGapMs} ms · lost ${pc.missing}`);
      lines.push(`PC sees ${stickText('Left', pc.lx, pc.ly)} · ${stickText('Right', pc.rx, pc.ry)}`);
    } else {
      lines.push('PC: nothing received yet');
    }
    return lines.join('\n');
  }).join('\n\n');
}

function selectField(parent, label, choices, selected, onChange) {
  const row = el('label', null, 'field');
  const select = el('select');
  for (const [value, title] of choices) select.add(new Option(title, value));
  select.value = selected;
  select.onchange = () => onChange(select.value);
  row.append(el('span', label), select);
  parent.append(row);
  return row;
}

export function renderStreamPanel({
  panel,
  content,
  touchViewer,
  input,
  getHost,
  getDisplay,
  getPrefs,
  getSwapCtrlCmd,
  setSwapCtrlCmd,
  getCurrent,
  save,
  codecName,
  availableFps,
  autoFps,
  preference,
  setDataSaver,
  setBitrate,
  setResolution,
  refreshHud,
  subscribeRtcStats,
  getLatestRtcStats,
  closePanel,
  showToast,
}) {
  const prefs = getPrefs();
  const modeRow = segmentedField(
    content,
    t('panel.streamMode'),
    [
      ['auto', t('panel.auto')],
      ['saver', t('panel.dataSaver')],
    ],
    prefs.dataSaver ? 'saver' : 'auto',
    (value) => setDataSaver(value === 'saver'),
  );
  const modeButtons = [...modeRow.querySelectorAll('.segmented button')];
  const bitrate = bitrateField(content, prefs, setBitrate);
  selectField(
    content,
    t('panel.resolution'),
    RESOLUTION_CHOICES.map((value) => [value, t('panel.resolution.' + value)]),
    prefs.resolution || 'auto',
    (value) => setResolution?.(value),
  );
  content.append(el('p', t('panel.resolutionDesc'), 'sub'));
  const syncDataSaverUi = (isSaver) => {
    if (modeButtons[0]) modeButtons[0].setAttribute('aria-pressed', String(!isSaver));
    if (modeButtons[1]) modeButtons[1].setAttribute('aria-pressed', String(Boolean(isSaver)));
    bitrate.setDisabled(Boolean(isSaver));
  };
  bitrate.setDisabled(Boolean(prefs.dataSaver));
  content.append(el('p', t('panel.streamModeDesc'), 'sub'));
  segmentedField(
    content,
    t('panel.statsHud'),
    [
      ['off', t('panel.off')],
      ['on', t('panel.on')],
    ],
    prefs.hud ? 'on' : 'off',
    (v) => {
      const currentPrefs = getPrefs();
      if (!currentPrefs) return;
      currentPrefs.hud = v === 'on';
      save();
      refreshHud();
    },
  );
  if (getHost()?.platform === 'windows') {
    const cadBtn = el('button', t('panel.sendCad'), 'panelActionBtn');
    cadBtn.type = 'button';
    cadBtn.onclick = () => {
      input?.sendSas?.();
      closePanel();
    };
    content.append(cadBtn);
  }
  for (const pad of getCurrent()?.gamepads?.snapshot?.() || []) {
    segmentedField(content, t('panel.swapFaces', { name: pad.name }), [['off', t('panel.off')], ['on', t('panel.on')]],
      facesSwapped(pad.name) ? 'on' : 'off', (v) => setFacesSwapped(pad.name, v === 'on'));
  }
  const details = el('details');
  const summary = el('summary', t('panel.advanced'));
  details.append(summary);
  const browserCodecs = window.RTCRtpReceiver?.getCapabilities?.('video')?.codecs;
  const supported = (getHost().codecs || []).filter(
    (c) => !browserCodecs || browserCodecs.some((b) => codecName(b.mimeType) === codecName(c)),
  );
  const codecRow = selectField(
    details,
    t('panel.codec'),
    [['auto', t('panel.automatic')], ...supported.map((c) => [c, c])],
    prefs.codec,
    (v) => preference('codec', v),
  );
  const codecSelect = codecRow.querySelector('select');
  if (getDisplay()?.hdr === true) {
    segmentedField(details, t('panel.hdr'), [['off', t('panel.off')], ['on', t('panel.on')]],
      prefs.hdr ? 'on' : 'off', (v) => preference('hdr', v === 'on'));
  }
  // Frame rate: Auto takes the highest rate both screens support; a fixed
  // rate (e.g. 60) is kept for games that are locked to it or to save bandwidth.
  const tiers = availableFps?.() || [];
  if (tiers.length > 1) {
    const pcHz = Math.round(Number(getDisplay()?.refreshRate) || 0);
    // The PC draws no more frames than its own screen shows, so say when that is the limit.
    const rate = (f) => (pcHz && f > pcHz + 1 ? t('panel.frameRateAbovePc', { fps: f, hz: pcHz }) : f + ' fps');
    const top = autoFps?.() || tiers[tiers.length - 1];
    selectField(
      details,
      t('panel.frameRate'),
      [['auto', t('panel.frameRateAuto', { fps: top })], ...tiers.filter((f) => f >= 30).map((f) => [String(f), rate(f)])],
      prefs.fpsCap === 'auto' || !tiers.includes(prefs.fpsCap) ? 'auto' : String(prefs.fpsCap),
      (v) => preference('fpsCap', v === 'auto' ? 'auto' : Number(v)),
    );
  }
  // Game mode: the host encoder caps each frame's size so no single frame
  // (a scene cut, an explosion) can queue behind itself on the network.
  segmentedField(details, t('panel.gameMode'), [['off', t('panel.off')], ['on', t('panel.on')]],
    prefs.gameMode ? 'on' : 'off', (v) => preference('gameMode', v === 'on'));
  segmentedField(details, t('panel.showPointer'), [['off', t('panel.off')], ['on', t('panel.on')]],
    prefs.showPointer ? 'on' : 'off', (v) => preference('showPointer', v === 'on'));
  if (canSwapCtrlCmd(getHost()?.platform, touchViewer)) {
    segmentedField(details, t('panel.swapCtrlCmd'), [['off', t('panel.off')], ['on', t('panel.on')]],
      getSwapCtrlCmd?.() ? 'on' : 'off', (v) => setSwapCtrlCmd?.(v === 'on'));
  }
  const readings = el('dl', null, 'readings');
  function reading(label) {
    const value = el('dd', 'Waiting for media…');
    readings.append(el('dt', label), value);
    return value;
  }
  const sender = reading('Host Encoder');
  const receiver = reading(window.__tailremoteNativeVideo ? 'TV Decoder' : 'Browser Decoder');
  const device = window.__tailremoteNativeVideo ? reading('TV Delay') : null;
  const usb = device ? reading('TV Controller') : null;
  const controllers = el('dd', null, 'controller-data');
  readings.append(el('dt', 'Controllers'), controllers);
  let pcPads = new Map();
  let controllerTimer = null;
  const renderControllers = () => {
    const pads = getCurrent()?.gamepads?.snapshot?.() || [];
    controllers.textContent = controllerReport(pads, pcPads) || 'No controller. Press a button on it.';
  };
  // Keeps each controller's totals from the PC and turns them into rates.
  const takePcPads = (list) => {
    const at = Date.now();
    const next = new Map();
    for (const pad of Array.isArray(list) ? list : []) {
      const before = pcPads.get(pad.index);
      const seconds = before ? (at - before.at) / 1000 : 0;
      const per = (key) => (seconds > 0 && pad[key] >= before[key] ? Math.round((pad[key] - before[key]) / seconds) : null);
      next.set(pad.index, { ...pad, at, perSecond: per('received'), changesPerSecond: per('changes') });
    }
    pcPads = next;
  };
  const network = reading('Connection');
  const relayFixRow = el('dd', null, 'relay-fix-row');
  relayFixRow.hidden = true;
  const relayFixBtn = el('button', t('panel.relayFixAction'), 'relay-fix-btn');
  relayFixBtn.type = 'button';
  let relayCopyTimer = null;
  let stopStats = null;
  let previousSession, previousSender, previousReceiver, samplingSender;
  let lastNetworkPath = '';
  let lastRttText = '';
  let lastMbpsText = '';
  let pcClock = null;

  relayFixBtn.onclick = async () => {
    const path = formatNetworkPath(lastNetworkPath) || 'DERP';
    const detail = lastRttText ? ' (' + lastRttText + ')' : '';
    const host = getHost().name || 'this host';
    const prompt = t('panel.relayFixPrompt', { path, detail, host });
    await copyTextToClipboard(prompt);
    relayFixBtn.textContent = t('panel.relayFixCopied');
    clearTimeout(relayCopyTimer);
    relayCopyTimer = setTimeout(() => {
      relayCopyTimer = null;
      relayFixBtn.textContent = t('panel.relayFixAction');
    }, 1800);
  };
  relayFixRow.append(relayFixBtn);
  readings.append(relayFixRow);
  details.append(readings);
  content.append(details);

  const wakeablePeers = getHost()?.wakeablePeers;
  if (Array.isArray(wakeablePeers) && wakeablePeers.length > 0) {
    const wolSection = el('div', null, 'wolSection');
    wolSection.append(el('div', t('wol.section'), 'wolTitle'));
    const wolList = el('div', null, 'wolList');
    const formatLastSeen = (raw) => {
      if (!raw || typeof raw !== 'string') return '';
      const ts = Date.parse(raw);
      if (!Number.isFinite(ts) || new Date(ts).getUTCFullYear() < 2000) return '';
      const elapsed = Math.max(0, Math.floor((Date.now() - ts) / 1000));
      if (elapsed < 60) return t('time.justNow');
      if (elapsed < 3600) return t('time.minAgo', { n: Math.floor(elapsed / 60) });
      if (elapsed < 86400) return t('time.hourAgo', { n: Math.floor(elapsed / 3600) });
      return t('time.dayAgo', { n: Math.floor(elapsed / 86400) });
    };
    for (const peer of wakeablePeers) {
      if (!peer?.mac) continue;
      const row = el('div', null, 'wolRow');
      const info = el('div', null, 'wolInfo');
      const rel = formatLastSeen(peer.lastSeen);
      const meta = rel ? `${t('wol.offline')} · ${rel}` : t('wol.offline');
      info.append(el('span', peer.name || peer.mac, 'wolName'), el('span', meta, 'wolMeta'));
      const btn = el('button', t('wol.wake'), 'wolBtn');
      btn.type = 'button';
      btn.onclick = async () => {
        btn.disabled = true;
        try {
          const payload = { mac: peer.mac };
          if (peer.broadcast) payload.broadcast = peer.broadcast;
          const res = await api('/api/wake', 'POST', payload);
          const via = res?.via || getHost()?.name || '';
          if (showToast) showToast(t('wol.sentVia', { host: via }), 4000);
        } catch (error) {
          if (showToast) showToast(error?.message || t('wol.failed'), 5000);
        } finally {
          btn.disabled = false;
        }
      };
      row.append(info, btn);
      wolList.append(row);
    }
    if (wolList.childElementCount > 0) {
      wolSection.append(wolList);
      content.append(wolSection);
    }
  }

  const join = (...values) => values.filter(Boolean).join(' · ');
  const renderNetwork = () => {
    network.textContent = join(formatNetworkPath(lastNetworkPath), lastRttText, lastMbpsText) || 'Waiting for network…';
    relayFixRow.hidden = !lastNetworkPath.startsWith('relay:');
  };
  const isVisible = (session) =>
    document.visibilityState === 'visible' &&
    session === getCurrent() &&
    panel.open &&
    details.open &&
    details.isConnected;

  function mediaReadout(record, implementation, efficient, timeKey, frameKey, previous) {
    const count = record[frameKey] - (previous?.[frameKey] ?? 0);
    const seconds = record[timeKey] - (previous?.[timeKey] ?? 0);
    return join(
      record[implementation],
      record[efficient] === true && 'HW',
      record.frameWidth && record.frameHeight && record.frameWidth + ' × ' + record.frameHeight,
      Number.isFinite(record.framesPerSecond) && Math.round(record.framesPerSecond) + ' fps',
      count > 0 && seconds >= 0 && `${((seconds * 1000) / count).toFixed(1)} ms/f`,
    );
  }
  async function readSender(session) {
    if (samplingSender || !session?.id || !isVisible(session)) return;
    samplingSender = true;
    try {
      const asked = Date.now();
      const record = await api('/api/sessions/' + encodeURIComponent(session.id) + '/stats');
      const took = Date.now() - asked;
      // The quickest answer gives the best reading; replace it once it is a minute old.
      if (Number.isFinite(record.mediaClockMs) && (!pcClock || took <= pcClock.took || asked - pcClock.at > 60000)) {
        pcClock = { media: record.mediaClockMs, at: asked + took / 2, took };
      }
      if (!isVisible(session)) return;
      sender.textContent =
        mediaReadout(
          record,
          'encoderImplementation',
          'powerEfficientEncoder',
          'totalEncodeTime',
          'framesEncoded',
          previousSender,
        ) || 'Waiting for encoder…';
      lastNetworkPath = record.networkPath || '';
      takePcPads(record.gamepads);
      renderNetwork();
      previousSender = record;
    } catch (error) {
      if (isVisible(session)) sender.textContent = error?.message || String(error);
    } finally {
      samplingSender = false;
    }
  }
  function applyReceiverReport(session, report) {
    if (session !== getCurrent() || !panel.open || !details.isConnected || !report) return;
    const inbound = [...report.values()].find(
      (r) => r.type === 'inbound-rtp' && r.kind === 'video',
    );
    if (!inbound) return;
    const codec = report.get(inbound.codecId)?.mimeType?.split('/')[1];
    if (codec && getPrefs()?.codec === 'auto')
      codecSelect.options[0].text = t('panel.automaticCodec', { codec });
    if (!details.open) return;
    const pair = report.get(report.get(inbound.transportId)?.selectedCandidatePairId);
    const dt = previousReceiver ? (inbound.timestamp - previousReceiver.timestamp) / 1000 : 0;
    const bits = (inbound.bytesReceived - previousReceiver?.bytesReceived) * 8;
    receiver.textContent = join(
      codec,
      mediaReadout(
        inbound,
        'decoderImplementation',
        'powerEfficientDecoder',
        'totalDecodeTime',
        'framesDecoded',
        previousReceiver,
      ),
      Number.isFinite(inbound.framesDropped) && `dropped ${inbound.framesDropped}`,
    );
    if (device) {
      const own = report.get('tailremote-device');
      const frames = inbound.jitterBufferEmittedCount - (previousReceiver?.jitterBufferEmittedCount ?? 0);
      const waited = (inbound.jitterBufferDelay - (previousReceiver?.jitterBufferDelay ?? 0)) * 1000;
      const ms = (value, label) => Number.isFinite(value) && `${label} ${value.toFixed(value < 10 ? 1 : 0)} ms`;
      device.textContent = join(
        ms(totalDelayMs(own, pcClock), 'PC to TV'),
        frames > 0 && ms(waited / frames, 'buffer'),
        ms(own?.toScreenMs, 'decode to screen'),
        ms(own?.controllerMs, 'controller'),
        own?.catchUps > 0 && `caught up ${own.catchUps}×`,
        own?.screenHz && `TV at ${own.screenHz} Hz (offers ${own.modes || 'unknown'})`,
        own?.app && `app ${own.app}`,
      );
      if (own?.usb) usb.textContent = own.usb;
    }
    lastRttText = Number.isFinite(pair?.currentRoundTripTime)
      ? `${Math.round(pair.currentRoundTripTime * 1000)} ms RTT`
      : '';
    lastMbpsText = dt > 0 && bits >= 0 ? (bits / 1e6 / dt).toFixed(1) + ' Mbps' : '';
    renderNetwork();
    previousReceiver = inbound;
  }
  const resetSessionStats = (session) => {
    if (session === previousSession) return;
    previousSession = session;
    previousReceiver = previousSender = pcClock = null;
    lastNetworkPath = lastRttText = lastMbpsText = '';
    pcPads = new Map();
  };
  const onStatsTick = (session, report, error) => {
    if (!session?.id || !isVisible(session)) return;
    resetSessionStats(session);
    if (error) receiver.textContent = error?.message || String(error);
    else if (report) applyReceiverReport(session, report);
    void readSender(session);
  };
  details.ontoggle = () => {
    stopStats?.();
    stopStats = null;
    clearInterval(controllerTimer);
    controllerTimer = null;
    if (!details.open) return;
    renderControllers();
    controllerTimer = setInterval(renderControllers, 200);
    const session = getCurrent();
    session?.pc?.retryUsb?.();
    if (session?.id && isVisible(session)) {
      resetSessionStats(session);
      const cached = getLatestRtcStats?.(session);
      if (cached) applyReceiverReport(session, cached);
      void readSender(session);
    }
    if (subscribeRtcStats) {
      stopStats = subscribeRtcStats(onStatsTick);
    }
  };
  const current = getCurrent();
  if (current) {
    const cached = getLatestRtcStats?.(current);
    if (cached) applyReceiverReport(current, cached);
    else current.pc.getStats().then((report) => applyReceiverReport(current, report)).catch((error) => {
      if (current === getCurrent() && panel.open && details.isConnected) receiver.textContent = error.message;
    });
  }

  return {
    syncDataSaverUi,
    dispose() {
      stopStats?.();
      stopStats = null;
      clearInterval(controllerTimer);
      controllerTimer = null;
      clearTimeout(relayCopyTimer);
      relayCopyTimer = null;
    },
  };
}

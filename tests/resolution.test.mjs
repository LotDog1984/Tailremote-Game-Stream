import test from 'node:test';
import assert from 'node:assert/strict';
import { normalizeResolution, resolveOfferMaxSize } from '../web/display-mode.js';

const landscape = { pixelWidth: 3840, pixelHeight: 2160 };
const portrait = { pixelWidth: 1440, pixelHeight: 2560 };

test('resolution presets cap the stream size', () => {
  assert.deepEqual(resolveOfferMaxSize(false, landscape, false, '720p'), { maxWidth: 1280, maxHeight: 720 });
  assert.deepEqual(resolveOfferMaxSize(false, landscape, false, '1080p'), { maxWidth: 1920, maxHeight: 1080 });
  assert.deepEqual(resolveOfferMaxSize(true, landscape, false, '1440p'), { maxWidth: 2560, maxHeight: 1440 });
  assert.deepEqual(resolveOfferMaxSize(false, landscape, false, '2160p'), { maxWidth: 3840, maxHeight: 2160 });
});

test('presets follow a portrait host', () => {
  assert.deepEqual(resolveOfferMaxSize(false, portrait, false, '1080p'), { maxWidth: 1080, maxHeight: 1920 });
});

test('native sends no cap unless Data Saver is on', () => {
  assert.equal(resolveOfferMaxSize(false, landscape, false, 'native'), null);
  assert.deepEqual(resolveOfferMaxSize(true, landscape, true, 'native'), { maxWidth: 1920, maxHeight: 1080 });
});

test('Data Saver still caps presets at 1080p', () => {
  assert.deepEqual(resolveOfferMaxSize(false, landscape, true, '2160p'), { maxWidth: 1920, maxHeight: 1080 });
  assert.deepEqual(resolveOfferMaxSize(false, landscape, true, '720p'), { maxWidth: 1280, maxHeight: 720 });
});

test('auto keeps the old fit-to-screen behaviour', () => {
  assert.deepEqual(resolveOfferMaxSize(true, landscape, false, 'auto'), resolveOfferMaxSize(true, landscape, false));
  assert.equal(normalizeResolution('1080p'), '1080p');
  assert.equal(normalizeResolution('8k'), 'auto');
  assert.equal(normalizeResolution(undefined), 'auto');
});

test('Match this screen uses the device pixels in the current orientation', () => {
  const saved = { screen: globalThis.screen, window: globalThis.window };
  try {
    globalThis.window = { devicePixelRatio: 3, innerWidth: 390, innerHeight: 844 };
    globalThis.screen = { width: 390, height: 844, orientation: { type: 'portrait-primary' } };
    assert.deepEqual(resolveOfferMaxSize(true, landscape, false, 'screen'), { maxWidth: 1170, maxHeight: 2532 });
    globalThis.screen = { width: 390, height: 844, orientation: { type: 'landscape-primary' } };
    assert.deepEqual(resolveOfferMaxSize(true, landscape, false, 'screen'), { maxWidth: 2532, maxHeight: 1170 });
    const saver = resolveOfferMaxSize(true, landscape, true, 'screen');
    assert.ok(saver.maxWidth <= 1920 && saver.maxHeight <= 1080, JSON.stringify(saver));
  } finally {
    globalThis.screen = saved.screen;
    globalThis.window = saved.window;
  }
});

test('phones default to Match this screen', async () => {
  const { defaultResolution } = await import('../web/display-mode.js');
  assert.equal(defaultResolution(true), 'screen');
  assert.equal(defaultResolution(false), 'auto');
  assert.equal(normalizeResolution('screen'), 'screen');
});

test('host stream defaults are filtered to known values', async () => {
  const { hostStreamDefaults } = await import('../web/display-mode.js');
  assert.deepEqual(hostStreamDefaults(null), {});
  assert.deepEqual(
    hostStreamDefaults({ streamDefaults: { codec: 'AV1', hdr: true, gameMode: false, fpsCap: 60, bitrate: 'auto', resolution: '1080p' } }),
    { codec: 'AV1', hdr: true, gameMode: false, fpsCap: 60, bitrate: 'auto', resolution: '1080p' },
  );
  assert.deepEqual(hostStreamDefaults({ streamDefaults: { codec: 'VP9', fpsCap: 5000, bitrate: '40' } }), {});
});

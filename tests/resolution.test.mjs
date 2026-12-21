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

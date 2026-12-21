import test from 'node:test';
import assert from 'node:assert/strict';
import { isTvApp, pickSpatial } from '../web/tv.js';

const rect = (left, top, width = 100, height = 40) => ({ left, top, width, height });

test('pickSpatial moves to the nearest control in the arrow direction', () => {
  const from = rect(0, 100);
  const others = [rect(0, 0), rect(0, 200), rect(0, 300), rect(300, 100), rect(300, 160)];
  assert.equal(pickSpatial(from, others, 'ArrowDown'), 1);
  assert.equal(pickSpatial(from, others, 'ArrowUp'), 0);
  assert.equal(pickSpatial(from, others, 'ArrowRight'), 3, 'in-line beats diagonal');
  assert.equal(pickSpatial(from, others, 'ArrowLeft'), -1);
  assert.equal(pickSpatial(from, [], 'ArrowDown'), -1);
});

test('isTvApp only when the TV app bridge is present', () => {
  assert.equal(isTvApp({}), false);
  assert.equal(isTvApp({ TailRemoteAndroid: { gamepads() {} } }), true);
  assert.equal(isTvApp({ TailRemoteAndroid: { gamepads() {}, isTv: () => false } }), false);
  assert.equal(isTvApp({ TailRemoteAndroid: { gamepads() {}, isTv: () => true } }), true);
  assert.equal(isTvApp(null), false);
});

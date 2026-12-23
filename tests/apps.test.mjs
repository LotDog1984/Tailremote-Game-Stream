import test from 'node:test';
import assert from 'node:assert/strict';
import { connectionScreen, createPadNavigator, gridMove } from '../web/apps.js';

test('gridMove walks a 4-column grid of 6 tiles', () => {
  assert.equal(gridMove(0, 'ArrowRight', 6, 4), 1);
  assert.equal(gridMove(3, 'ArrowRight', 6, 4), 4);
  assert.equal(gridMove(5, 'ArrowRight', 6, 4), 5);
  assert.equal(gridMove(0, 'ArrowLeft', 6, 4), 0);
  assert.equal(gridMove(1, 'ArrowDown', 6, 4), 5);
  assert.equal(gridMove(3, 'ArrowDown', 6, 4), 5, 'short last row: go to its last tile');
  assert.equal(gridMove(5, 'ArrowDown', 6, 4), 5);
  assert.equal(gridMove(5, 'ArrowUp', 6, 4), 1);
  assert.equal(gridMove(2, 'ArrowUp', 6, 4), 2);
  assert.equal(gridMove(0, 'ArrowUp', 0, 4), -1);
});

test('createPadNavigator maps a controller to keys, ignores a held button on open, repeats moves', () => {
  let pads = [];
  let clock = 0;
  const keys = [];
  const pad = (buttons = {}, axes = [0, 0]) => ({
    mapping: 'standard',
    buttons: Array.from({ length: 17 }, (_, i) => ({ pressed: Boolean(buttons[i]) })),
    axes,
  });
  const poll = createPadNavigator({ onKey: (k) => keys.push(k), getGamepads: () => pads, now: () => clock });
  pads = [pad({ 0: true })];
  poll();
  poll();
  assert.deepEqual(keys, [], 'A held from the game does not select');
  pads = [pad()];
  poll();
  pads = [pad({ 15: true })];
  poll();
  clock = 200;
  poll();
  clock = 400;
  poll();
  clock = 570;
  poll();
  assert.deepEqual(keys, ['ArrowRight', 'ArrowRight', 'ArrowRight']);
  pads = [pad({}, [0, 0.9])];
  poll();
  pads = [pad({ 0: true })];
  poll();
  clock = 5000;
  poll();
  assert.deepEqual(keys.slice(3), ['ArrowDown', 'Enter'], 'Enter does not repeat');
});

test('the Back button exists only in the apps, which have a connection screen', () => {
  assert.equal(connectionScreen({}), null, 'plain browser');
  assert.equal(connectionScreen({ TailRemoteAndroid: {}, tailremoteDesktop: {} }), null, 'older app without changeHost');
  for (const name of ['TailRemoteAndroid', 'tailremoteDesktop']) {
    let left = 0;
    const back = connectionScreen({ [name]: { changeHost() { left++; } } });
    back();
    assert.equal(left, 1, name);
  }
});

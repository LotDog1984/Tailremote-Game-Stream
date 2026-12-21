import test from 'node:test';
import assert from 'node:assert/strict';
import { BITRATE_STEPS, bitrateStepIndex } from '../web/panel-stream.js';

test('bitrate slider steps run from Auto through 2 to 150 Mbps', () => {
  assert.equal(BITRATE_STEPS[0], 'auto');
  assert.equal(BITRATE_STEPS[1], 2);
  assert.equal(BITRATE_STEPS.at(-1), 150);
  assert.equal(bitrateStepIndex('auto'), 0);
  assert.equal(bitrateStepIndex(undefined), 0);
  assert.equal(BITRATE_STEPS[bitrateStepIndex(40)], 40);
  assert.equal(BITRATE_STEPS[bitrateStepIndex(45)], 40);
  assert.equal(BITRATE_STEPS[bitrateStepIndex(1)], 2);
  assert.equal(BITRATE_STEPS[bitrateStepIndex(500)], 150);
});

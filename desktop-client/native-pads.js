'use strict';
// macOS controller reader: runs the small GameController helper
// (native/gamepads.swift, built into Resources/gamepads) and keeps the latest
// pad state for the window. Chromium inside the app misses some Bluetooth
// controllers that macOS itself handles fine (Switch Pro, GameSir...).
const { spawn } = require('child_process');
const fs = require('fs');
const path = require('path');

function helperPath(app) {
  const candidates = [
    path.join(process.resourcesPath || '', 'gamepads'),
    path.join(app.getAppPath(), 'native', 'build', 'gamepads'),
  ];
  return candidates.find((p) => {
    try {
      fs.accessSync(p, fs.constants.X_OK);
      return true;
    } catch {
      return false;
    }
  });
}

// Starts the helper; onPads(json) gets each new state line. Returns null when
// there is no helper (not macOS, or not built), so Chromium's own pads are used.
function startNativePads(app, onPads) {
  if (process.platform !== 'darwin') return null;
  const exe = helperPath(app);
  if (!exe) return null;
  let child;
  let stopped = false;
  let restarts = 0;
  const run = () => {
    child = spawn(exe, [], { stdio: ['pipe', 'pipe', 'ignore'] });
    let buf = '';
    child.stdout.setEncoding('utf8');
    child.stdout.on('data', (chunk) => {
      buf += chunk;
      let nl;
      while ((nl = buf.indexOf('\n')) >= 0) {
        const line = buf.slice(0, nl).trim();
        buf = buf.slice(nl + 1);
        if (line.startsWith('[')) onPads(line);
      }
      if (buf.length > 65536) buf = '';
    });
    child.on('error', () => {});
    child.stdin.on('error', () => {});
    child.on('exit', () => {
      onPads('[]');
      if (!stopped && restarts++ < 5) setTimeout(run, 1000);
    });
  };
  run();
  return {
    // Vibrates a pad until the next call: strengths from 0 to 1.
    rumble(index, strong, weak) {
      if (![index, strong, weak].every(Number.isFinite)) return;
      try {
        child.stdin.write(`rumble ${Math.trunc(index)} ${strong.toFixed(3)} ${weak.toFixed(3)}\n`);
      } catch {}
    },
    stop() {
      stopped = true;
      try {
        child.kill();
      } catch {}
    },
  };
}

module.exports = { startNativePads };

'use strict';
// In-app updates from the repository's "latest" GitHub release.
//
// Safety rules: the manifest and the download are HTTPS only and must come
// from this repository's release downloads; the file is checked against the
// SHA-256 in latest.json before anything uses it; nothing installs without
// the user choosing "Install update".
const crypto = require('crypto');
const fs = require('fs');
const os = require('os');
const path = require('path');
const { spawn, spawnSync } = require('child_process');

const REPO = 'LotDog1984/Tailremote-Game-Stream';
const MANIFEST_URL = `https://github.com/${REPO}/releases/download/latest/latest.json`;
const DOWNLOAD_PREFIX = `https://github.com/${REPO}/releases/download/`;
const RELEASES_PAGE = `https://github.com/${REPO}/releases/latest`;
const MAX_DOWNLOAD = 700 * 1024 * 1024;

function parseVersion(v) {
  return String(v || '')
    .replace(/^v/, '')
    .split(/[.+-]/)
    .slice(0, 3)
    .map((n) => Number.parseInt(n, 10) || 0);
}

function compareVersions(a, b) {
  const x = parseVersion(a);
  const y = parseVersion(b);
  for (let i = 0; i < 3; i++) {
    if ((x[i] || 0) !== (y[i] || 0)) return (x[i] || 0) < (y[i] || 0) ? -1 : 1;
  }
  return 0;
}

// Which latest.json entry this copy updates from; null when it can't update
// itself (a .deb install, or running from source).
function platformKey(platform = process.platform, arch = process.arch, env = process.env) {
  if (platform === 'darwin') return arch === 'arm64' ? 'mac-arm64' : 'mac-x64';
  if (platform === 'linux' && env.APPIMAGE) return 'linux-x64-appimage';
  return null;
}

function pickEntry(manifest, key) {
  const entry = manifest?.platforms?.[key];
  if (!entry || typeof entry !== 'object') return null;
  const url = String(entry.url || '');
  const sha256 = String(entry.sha256 || '').toLowerCase();
  const version = String(entry.version || manifest.version || '');
  if (!url.startsWith(DOWNLOAD_PREFIX)) return null;
  if (!/^[0-9a-f]{64}$/.test(sha256)) return null;
  if (!version) return null;
  return { url, sha256, version, notes: String(manifest.notes || '') };
}

async function fetchManifest(fetchImpl) {
  const res = await fetchImpl(MANIFEST_URL, { cache: 'no-store' });
  if (!res.ok) throw new Error(`Update check failed (HTTP ${res.status})`);
  return res.json();
}

async function download(fetchImpl, entry, dest, onProgress) {
  const res = await fetchImpl(entry.url);
  if (!res.ok || !res.body) throw new Error(`Download failed (HTTP ${res.status})`);
  if (!String(res.url || entry.url).startsWith('https://')) throw new Error('Download was redirected away from HTTPS');
  const total = Number(res.headers.get('content-length')) || 0;
  if (total > MAX_DOWNLOAD) throw new Error('Update file is too large');
  const hash = crypto.createHash('sha256');
  const out = fs.createWriteStream(dest, { mode: 0o600 });
  let got = 0;
  try {
    const reader = res.body.getReader();
    for (;;) {
      const { done, value } = await reader.read();
      if (done) break;
      got += value.length;
      if (got > MAX_DOWNLOAD) throw new Error('Update file is too large');
      hash.update(value);
      if (!out.write(value)) await new Promise((r) => out.once('drain', r));
      if (onProgress && total) onProgress(got / total);
    }
  } finally {
    await new Promise((r) => out.end(r));
  }
  const digest = hash.digest('hex');
  if (digest !== entry.sha256) {
    fs.rmSync(dest, { force: true });
    throw new Error('The download did not match its checksum, so it was not installed');
  }
  return dest;
}

// macOS: unpack the verified zip, then swap the .app once this process exits
// and open the new copy. Returns false when the app folder isn't writable (the
// caller then shows the file instead).
function installMac(zipPath, appPath, quit) {
  if (!appPath.endsWith('.app')) return false;
  try {
    fs.accessSync(path.dirname(appPath), fs.constants.W_OK);
  } catch {
    return false;
  }
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'tailremote-update-'));
  const unzip = spawnSync('/usr/bin/ditto', ['-x', '-k', zipPath, dir]);
  if (unzip.status !== 0) throw new Error('Could not unpack the update');
  const newApp = fs.readdirSync(dir).find((n) => n.endsWith('.app'));
  if (!newApp) throw new Error('The update did not contain an app');
  const script =
    'while kill -0 "$1" 2>/dev/null; do sleep 0.2; done; ' +
    'rm -rf "$2" && mv "$3" "$2" && xattr -dr com.apple.quarantine "$2" 2>/dev/null; open "$2"';
  spawn('/bin/sh', ['-c', script, 'sh', String(process.pid), appPath, path.join(dir, newApp)], {
    detached: true,
    stdio: 'ignore',
  }).unref();
  quit();
  return true;
}

// Linux AppImage: replace the file in place and start the new one.
function installAppImage(filePath, target, relaunch) {
  const tmp = target + '.new';
  fs.copyFileSync(filePath, tmp);
  fs.chmodSync(tmp, 0o755);
  fs.renameSync(tmp, target);
  relaunch(target);
  return true;
}

module.exports = {
  MANIFEST_URL,
  DOWNLOAD_PREFIX,
  RELEASES_PAGE,
  compareVersions,
  platformKey,
  pickEntry,
  fetchManifest,
  download,
  installMac,
  installAppImage,
};

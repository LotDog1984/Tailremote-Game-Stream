'use strict';
const test = require('node:test');
const assert = require('node:assert/strict');
const os = require('os');
const fs = require('fs');
const path = require('path');
const crypto = require('crypto');
const updater = require('../updater');
const { normalizeHostUrl, createStore } = require('../store');
const { urlFor, lanUrlFor } = require('../discovery');

const sha = 'a'.repeat(64);
const url = updater.DOWNLOAD_PREFIX + 'latest/TailremoteGameStream-mac-arm64.zip';

test('versions compare numerically', () => {
  assert.equal(updater.compareVersions('3.0.10', '3.0.9'), 1);
  assert.equal(updater.compareVersions('3.0.3', '3.0.3'), 0);
  assert.equal(updater.compareVersions('v3.0.2', '3.0.3'), -1);
  assert.equal(updater.compareVersions('3.1.0', '3.0.99'), 1);
});

test('platform keys', () => {
  assert.equal(updater.platformKey('darwin', 'arm64', {}), 'mac-arm64');
  assert.equal(updater.platformKey('darwin', 'x64', {}), 'mac-x64');
  assert.equal(updater.platformKey('linux', 'x64', { APPIMAGE: '/a/b.AppImage' }), 'linux-x64-appimage');
  assert.equal(updater.platformKey('linux', 'x64', {}), null);
});

test('manifest entries must be HTTPS from this repo with a SHA-256', () => {
  const m = (entry) => ({ version: '3.0.9', platforms: { 'mac-arm64': entry } });
  assert.deepEqual(updater.pickEntry(m({ version: '3.0.9', url, sha256: sha }), 'mac-arm64'), { url, sha256: sha, version: '3.0.9', notes: '' });
  assert.equal(updater.pickEntry(m({ url: 'http://github.com/x.zip', sha256: sha }), 'mac-arm64'), null);
  assert.equal(updater.pickEntry(m({ url: 'https://evil.example/LotDog1984/x.zip', sha256: sha }), 'mac-arm64'), null);
  assert.equal(updater.pickEntry(m({ url, sha256: 'xyz' }), 'mac-arm64'), null);
  assert.equal(updater.pickEntry(m({ url, sha256: sha }), 'mac-x64'), null);
});

function fakeFetch(body) {
  return async () => new Response(body, { status: 200, headers: { 'content-length': String(body.length) } });
}

test('download keeps a file only when its checksum matches', async () => {
  const body = Buffer.from('update bytes');
  const good = crypto.createHash('sha256').update(body).digest('hex');
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'trtest-'));
  const dest = path.join(dir, 'u.zip');
  await updater.download(fakeFetch(body), { url, sha256: good }, dest);
  assert.equal(fs.readFileSync(dest, 'utf8'), 'update bytes');
  await assert.rejects(updater.download(fakeFetch(body), { url, sha256: sha }, dest), /checksum/);
  assert.equal(fs.existsSync(dest), false);
});

test('host addresses are normalized', () => {
  assert.equal(normalizeHostUrl('my-pc.tail1.ts.net:7453'), 'https://my-pc.tail1.ts.net:7453/');
  assert.equal(normalizeHostUrl('192.168.1.20:7454/t/ABC'), 'http://192.168.1.20:7454/t/ABC');
  assert.equal(normalizeHostUrl('ftp://x'), null);
  assert.equal(normalizeHostUrl('https://user:pw@x/'), null);
  assert.equal(normalizeHostUrl(''), null);
});

test('recent PCs are remembered newest first, without duplicates', () => {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'trstore-'));
  const s = createStore(dir);
  s.addRecent('https://a/', 'A');
  s.addRecent('https://b/', 'B');
  s.addRecent('https://a/', 'A');
  assert.deepEqual(createStore(dir).recent().map((r) => r.url), ['https://a/', 'https://b/']);
});

test('discovered hosts become viewer URLs', () => {
  assert.equal(urlFor({ txt: { url: 'https://pc.ts.net:7453/' } }), 'https://pc.ts.net:7453/');
  assert.equal(lanUrlFor({ txt: { url: 'https://pc.ts.net:7453/', lan: 'http://192.168.1.5:7454/' } }), 'http://192.168.1.5:7454/');
  assert.equal(lanUrlFor({ txt: { url: 'https://pc.ts.net:7453/' } }), null);
  assert.equal(lanUrlFor({ txt: { lan: 'javascript:alert(1)' } }), null);
  assert.equal(urlFor({ txt: {}, addresses: ['fe80::1', '192.168.1.5'], port: 7454 }), 'http://192.168.1.5:7454/');
  assert.equal(urlFor({ txt: { scheme: 'https', host: 'pc', port: '7453' }, port: 1 }), 'https://pc:7453/');
});

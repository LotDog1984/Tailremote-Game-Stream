'use strict';
const test = require('node:test');
const assert = require('node:assert/strict');
const os = require('os');
const fs = require('fs');
const path = require('path');
const crypto = require('crypto');
const updater = require('../updater');
const { normalizeHostUrl, createStore } = require('../store');
const { urlFor, lanUrlFor, pcFor } = require('../discovery');
const { kindOf, mergePc, pcFromAddress, pcsFromRecent, probe } = require('../pcs');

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

const TS = 'https://my-pc.tail1.ts.net:7453/';
const LAN = 'http://192.168.1.5:7454/';

test('addresses are sorted into home network and Tailscale', () => {
  assert.equal(kindOf(TS), 'tailscale');
  assert.equal(kindOf(LAN), 'lan');
  assert.equal(kindOf('http://100.64.0.1:7454/'), 'tailscale');
  assert.equal(kindOf('http://100.20.0.1:7454/'), 'lan');
  assert.equal(kindOf('nonsense'), null);
});

test('a discovered PC carries both ways in', () => {
  assert.deepEqual(pcFor({ txt: { name: 'DEN', url: TS, lan: LAN } }), { name: 'DEN', lan: LAN, tailscale: TS });
  assert.deepEqual(pcFor({ txt: { name: 'DEN', host: '192.168.1.5', port: '7454', scheme: 'http' } }), { name: 'DEN', lan: LAN, tailscale: null });
  assert.equal(pcFor({ txt: {} }), null);
});

test('two typed addresses become one PC once it is found', () => {
  let list = mergePc([], pcFromAddress(LAN + 't/CODE'));
  list = mergePc(list, pcFromAddress(TS));
  assert.deepEqual(list.map((p) => p.name), ['my-pc', '192.168.1.5']);
  list = mergePc(list, { name: 'DEN', lan: LAN, tailscale: TS });
  assert.deepEqual(list, [{ name: 'DEN', lan: LAN + 't/CODE', tailscale: TS }], 'and the passcode link is kept');
});

test('a PC keeps its Tailscale address while only LAN is announced', () => {
  const list = mergePc([{ name: 'DEN', lan: LAN, tailscale: TS }], { name: 'DEN', lan: 'http://192.168.1.9:7454/', tailscale: null });
  assert.deepEqual(list, [{ name: 'DEN', lan: 'http://192.168.1.9:7454/', tailscale: TS }]);
});

test('a home address that moved to another PC leaves the first one', () => {
  const other = { name: 'OFFICE', lan: LAN, tailscale: 'https://office.tail1.ts.net:7453/' };
  assert.deepEqual(mergePc([{ name: 'DEN', lan: LAN, tailscale: TS }], other), [other, { name: 'DEN', lan: null, tailscale: TS }]);
});

test('known PCs keep their place unless opened', () => {
  const a = { name: 'A', lan: 'http://10.0.0.1:7454/', tailscale: null };
  const b = { name: 'B', lan: 'http://10.0.0.2:7454/', tailscale: null };
  assert.deepEqual(mergePc([a, b], b).map((p) => p.name), ['A', 'B']);
  assert.deepEqual(mergePc([a, b], b, { first: true }).map((p) => p.name), ['B', 'A']);
});

test('the address list of older versions becomes PCs', () => {
  const recent = [
    { url: LAN, name: 'DEN (home network)' },
    { url: TS, name: 'DEN' },
    { url: 'https://office.tail1.ts.net:7453/', name: 'office.tail1.ts.net' },
  ];
  const expected = [
    { name: 'DEN', lan: LAN, tailscale: TS },
    { name: 'office', lan: null, tailscale: 'https://office.tail1.ts.net:7453/' },
  ];
  assert.deepEqual(pcsFromRecent(recent), expected);
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'trstore-'));
  fs.writeFileSync(path.join(dir, 'settings.json'), JSON.stringify({ recent, skippedVersion: '3.0.9' }));
  const s = createStore(dir);
  s.addPc(expected[1], { first: true });
  assert.deepEqual(createStore(dir).pcs(), [expected[1], expected[0]]);
  assert.equal(createStore(dir).get('skippedVersion'), '3.0.9');
});

test('the light is on only when the PC lets this computer in', async () => {
  const seen = [];
  const answer = (status) => async (u) => { seen.push(u); return { status }; };
  assert.equal(await probe(answer(200), LAN + 't/CODE'), true);
  assert.deepEqual(seen, [LAN], 'the passcode is not sent');
  assert.equal(await probe(answer(401), LAN), true, 'asks for the passcode');
  assert.equal(await probe(answer(403), TS), false, 'refused');
  assert.equal(await probe(answer(502), TS), false, 'Tailscale answers, the app does not');
  assert.equal(await probe(async () => { throw new Error('offline'); }, TS), false);
  assert.equal(await probe(answer(200), null), false);
});

test('discovered hosts become viewer URLs', () => {
  assert.equal(urlFor({ txt: { url: 'https://pc.ts.net:7453/' } }), 'https://pc.ts.net:7453/');
  assert.equal(lanUrlFor({ txt: { url: 'https://pc.ts.net:7453/', lan: 'http://192.168.1.5:7454/' } }), 'http://192.168.1.5:7454/');
  assert.equal(lanUrlFor({ txt: { url: 'https://pc.ts.net:7453/' } }), null);
  assert.equal(lanUrlFor({ txt: { lan: 'javascript:alert(1)' } }), null);
  assert.equal(urlFor({ txt: {}, addresses: ['fe80::1', '192.168.1.5'], port: 7454 }), 'http://192.168.1.5:7454/');
  assert.equal(urlFor({ txt: { scheme: 'https', host: 'pc', port: '7453' }, port: 1 }), 'https://pc:7453/');
});

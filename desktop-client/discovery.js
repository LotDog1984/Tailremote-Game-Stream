'use strict';
// Finds Tailremote hosts on the local network (mDNS _tailremote-gs._tcp), the
// same way the Google TV app does.
const { Bonjour } = require('bonjour-service');

function urlFor(service) {
  const txt = service.txt || {};
  const url = String(txt.url || '').trim();
  if (url.startsWith('https://') || url.startsWith('http://')) return url;
  let host = String(txt.host || '').trim();
  if (!host) {
    const addrs = service.addresses || [];
    host = addrs.find((a) => /^\d+\.\d+\.\d+\.\d+$/.test(a)) || addrs[0] || '';
  }
  if (!host) return null;
  if (host.includes(':') && !host.startsWith('[')) host = '[' + host + ']';
  const scheme = String(txt.scheme || '') === 'https' ? 'https' : 'http';
  const port = Number.parseInt(String(txt.port || ''), 10) || service.port;
  if (!port) return null;
  return `${scheme}://${host}:${port}/`;
}

// The PC's LAN address, sent next to its Tailscale address when LAN mode is on.
function lanUrlFor(service) {
  const lan = String((service.txt || {}).lan || '').trim();
  return lan.startsWith('http://') ? lan : null;
}

function nameFor(service) {
  const txt = service.txt || {};
  return String(txt.name || '').trim() || service.name || 'PC';
}

function startDiscovery(onChange) {
  let bonjour;
  try {
    bonjour = new Bonjour();
  } catch {
    return () => {};
  }
  const hosts = new Map();
  const emit = () => onChange([...hosts.values()]);
  const browser = bonjour.find({ type: 'tailremote-gs' });
  browser.on('up', (service) => {
    const key = service.fqdn || service.name;
    const url = urlFor(service);
    const lan = lanUrlFor(service);
    if (!url && !lan) return;
    if (url) hosts.set(key, { name: nameFor(service), url });
    if (lan) hosts.set(key + '#lan', { name: `${nameFor(service)} (home network)`, url: lan });
    emit();
  });
  browser.on('down', (service) => {
    const key = service.fqdn || service.name;
    const a = hosts.delete(key);
    const b = hosts.delete(key + '#lan');
    if (a || b) emit();
  });
  // Ask again now and then: hosts that start later answer the next query.
  const timer = setInterval(() => browser.update(), 10000);
  return () => {
    clearInterval(timer);
    try {
      browser.stop();
      bonjour.destroy();
    } catch {}
  };
}

module.exports = { startDiscovery, urlFor, lanUrlFor, nameFor };

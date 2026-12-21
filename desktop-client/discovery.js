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
    const url = urlFor(service);
    if (!url) return;
    hosts.set(service.fqdn || service.name, { name: nameFor(service), url });
    emit();
  });
  browser.on('down', (service) => {
    if (hosts.delete(service.fqdn || service.name)) emit();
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

module.exports = { startDiscovery, urlFor, nameFor };

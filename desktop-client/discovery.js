'use strict';
// Finds Tailremote hosts on the local network (mDNS _tailremote-gs._tcp), the
// same way the Google TV app does.
const { Bonjour } = require('bonjour-service');
const { pcFromAddress } = require('./pcs');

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

// { name, lan, tailscale }, or null for a service without a usable address.
function pcFor(service) {
  const url = urlFor(service);
  const pc = url ? pcFromAddress(url, nameFor(service)) : { name: nameFor(service), lan: null, tailscale: null };
  pc.lan = lanUrlFor(service) || pc.lan;
  return pc.lan || pc.tailscale ? pc : null;
}

// Calls onFound for every PC found, and again when its addresses change.
function startDiscovery(onFound) {
  let bonjour;
  try {
    bonjour = new Bonjour();
  } catch {
    return () => {};
  }
  const browser = bonjour.find({ type: 'tailremote-gs' });
  const found = (service) => {
    const pc = pcFor(service);
    if (pc) onFound(pc);
  };
  browser.on('up', found);
  // The PC's address changed, or LAN mode or Tailscale was turned on.
  browser.on('txt-update', found);
  browser.on('srv-update', found);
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

module.exports = { startDiscovery, urlFor, lanUrlFor, pcFor };
